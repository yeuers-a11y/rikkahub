package me.rerere.rikkahub.data.remote.config

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

private const val TAG = "RemoteConfigManager"

/** 支持的协议版本，后台改了结构就升级这里的版本号 */
const val REMOTE_CONFIG_SCHEMA_VERSION = 1

/** 同步结果，供界面展示 */
sealed interface RemoteSyncResult {
    /** 没开开关或没填地址 */
    data object NotConfigured : RemoteSyncResult

    /** 后台配置版本不新于本地，已经是最新的 */
    data object UpToDate : RemoteSyncResult

    /** 拉取或解析失败 */
    data class Failed(val reason: String) : RemoteSyncResult

    /** 拉取成功并已合并 */
    data class Success(
        val version: Int,
        val addedProviders: Int,
        val addedAssistants: Int,
        val addedMcpServers: Int,
        val addedWorkspaces: Int,
        val updatedWorkspaces: Int,
        val addedSkills: Int = 0,
        val updatedSkills: Int = 0,
        val removedSkills: Int = 0,
        val overwrittenItems: Int,
        val managedKeys: Set<String>,
    ) : RemoteSyncResult
}

/**
 * 远程配置下发。
 *
 * 后台放一份 JSON 文件，客户端定期拉取，把公司内部的基线配置（默认助手、AI 提供商和模型、MCP 服务）
 * 合并进本地设置。合并规则见 [RemoteConfigMerger]。
 */
class RemoteConfigManager(
    private val settingsStore: SettingsStore,
    private val httpClient: OkHttpClient,
    private val json: Json,
    private val workspaceApplier: RemoteWorkspaceApplier? = null,
    private val skillApplier: RemoteSkillApplier? = null,
) {
    private val syncMutex = Mutex()

    /** 上次同步拉到了配置，但工作区或技能没有全部落地成功；调度方据此提前补一次同步 */
    @Volatile
    var lastApplyIncomplete: Boolean = false
        private set

    /**
     * 拉取并应用远程配置。
     *
     * @param force 版本没变也重新应用一次（用户在界面上点了「立即同步」时用）
     * @param userCodeOverride 用这个识别码同步，不读设置里的。引导页刚输入完码就用它，
     *        省得等设置写完再读一遍
     */
    suspend fun sync(
        force: Boolean = false,
        userCodeOverride: String? = null,
    ): RemoteSyncResult = syncMutex.withLock {
        val settings = settingsStore.awaitLoaded()
        if (!settings.remoteConfigEnabled) return@withLock RemoteSyncResult.NotConfigured
        val userCode = (userCodeOverride ?: settings.remoteConfigUserCode).trim()
        if (userCode.isEmpty()) return@withLock RemoteSyncResult.Failed("还没有填写用户识别码")

        val config = fetchRemoteConfig(httpClient, json, buildEndpoint(userCode))
            .getOrElse { error -> return@withLock RemoteSyncResult.Failed(error.message ?: "配置拉取失败") }
        if (config.schemaVersion != REMOTE_CONFIG_SCHEMA_VERSION) {
            return@withLock RemoteSyncResult.Failed("配置协议版本不匹配：${config.schemaVersion}")
        }
        val now = System.currentTimeMillis()
        // 后台顺带下发识别码的到期时间，存下来让界面能显示「还剩多少天」
        val codeExpiresAt = config.codeExpiresAt?.let { parseEpochMillis(it) } ?: 0L
        // 先把工作区和技能落地，再合并设置：助手要绑到工作区和技能上，文件必须先就位
        // 落地和版本判断无关：上次落地失败时，版本没变也得再试一次，
        // 摘要一致且本地完好的技能不会重复下载
        val workspaceResult = workspaceApplier?.let { applier ->
            runCatching { applier.apply(config.workspaces) }
                .onFailure { Log.w(TAG, "落地下发的远程工作区失败：${it.message}") }
                .getOrNull()
        }
        val skillResult = skillApplier?.let { applier ->
            runCatching {
                applier.apply(
                    skills = config.skills,
                    previousManaged = settings.remoteConfigManagedSkills,
                    userCode = userCode,
                )
            }
                .onFailure { Log.w(TAG, "落地下发的技能失败：${it.message}") }
                .getOrNull()
        }
        lastApplyIncomplete = (workspaceApplier != null && workspaceResult == null) ||
            (skillApplier != null && skillResult == null) ||
            (skillResult?.failed ?: 0) > 0
        var mergedResult: RemoteMergeResult? = null
        var skillsStateChanged = false
        settingsStore.update { latest ->
            // 换了用户就换了一套配置，版本号不能接着上次算
            val userChanged = userCode != latest.remoteConfigLastUserCode
            val lastVersion = if (userChanged) 0 else latest.remoteConfigLastVersion
            val activeSkills = skillResult?.activeSkillNames.orEmpty()
            val removedSkills = skillResult?.removedSkillNames.orEmpty()
            val nextManagedSkills = skillResult?.managedSkills ?: latest.remoteConfigManagedSkills

            val updated = if (!force && config.version <= lastVersion) {
                // 版本未变化时也要刷新同步时间；若技能有补齐/清理，顺手同步助手的 enabledSkills；
                // toolHarness 属于无客户端配置页的全局下发策略，老版本 APK 升级后版本号相等时也要同步生效
                val patchedAssistants = RemoteConfigMerger.applySkillsToAssistants(
                    assistants = latest.assistants,
                    activeSkillNames = activeSkills,
                    removedSkillNames = removedSkills,
                )
                val nextToolHarness = config.toolHarness?.let(RemoteConfigMerger::resolveToolHarness)
                    ?: latest.toolHarnessConfig
                skillsStateChanged =
                    (skillResult?.hasChanges == true) ||
                    patchedAssistants != latest.assistants ||
                    nextManagedSkills != latest.remoteConfigManagedSkills ||
                    nextToolHarness != latest.toolHarnessConfig
                latest.copy(
                    assistants = patchedAssistants,
                    remoteConfigLastSyncAt = now,
                    remoteConfigManagedSkills = nextManagedSkills,
                    toolHarnessConfig = nextToolHarness,
                )
            } else {
                val merged = RemoteConfigMerger.merge(
                    settings = latest,
                    config = config,
                    activeSkillNames = activeSkills,
                    removedSkillNames = removedSkills,
                )
                mergedResult = merged
                merged.settings.copy(
                    remoteConfigLastVersion = config.version,
                    remoteConfigLastUserCode = userCode,
                    remoteConfigLastSyncAt = now,
                    remoteConfigManagedKeys = merged.managedKeys + workspaceResult?.managedKeys.orEmpty(),
                    remoteConfigManagedSkills = nextManagedSkills,
                )
            }
            // 有效期每次同步都会顺延，所以版本没变时也要更新。
            // 后台没给就写 0（未知）：留着上一个用户的到期时间会误导人
            updated.copy(remoteConfigCodeExpiresAt = codeExpiresAt)
        }
        val merged = mergedResult
        if (merged == null && !skillsStateChanged) {
            return@withLock RemoteSyncResult.UpToDate
        }
        Log.i(
            TAG,
            "Applied remote config v${config.version}: " +
                "+${merged?.addedProviders ?: 0} providers, +${merged?.addedAssistants ?: 0} assistants, " +
                "+${merged?.addedMcpServers ?: 0} mcp servers, ${merged?.overwrittenItems ?: 0} overwritten, " +
                "+${workspaceResult?.added ?: 0} workspaces, " +
                "+${skillResult?.added ?: 0}/~${skillResult?.updated ?: 0}/-${skillResult?.removed ?: 0} skills"
        )
        RemoteSyncResult.Success(
            version = config.version,
            addedProviders = merged?.addedProviders ?: 0,
            addedAssistants = merged?.addedAssistants ?: 0,
            addedMcpServers = merged?.addedMcpServers ?: 0,
            addedWorkspaces = workspaceResult?.added ?: 0,
            updatedWorkspaces = workspaceResult?.updated ?: 0,
            addedSkills = skillResult?.added ?: 0,
            updatedSkills = skillResult?.updated ?: 0,
            removedSkills = skillResult?.removed ?: 0,
            overwrittenItems = merged?.overwrittenItems ?: 0,
            managedKeys = merged?.managedKeys ?: emptySet(),
        )
    }
}

/** 把后台给的 ISO-8601 时间转成毫秒时间戳，认不出来就返回 null */
internal fun parseEpochMillis(iso: String): Long? =
    runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull()

/**
 * 拼出带用户识别码的下发地址。
 *
 * 后台按识别码返回该用户专属的配置，不同用户的 MCP 密钥就是在这里区分开的。
 */
internal fun buildEndpoint(userCode: String): String {
    val base = REMOTE_CONFIG_ENDPOINT.trim()
    val separator = if (base.contains('?')) "&" else "?"
    return "$base$separator" + "user=" + URLEncoder.encode(userCode, "UTF-8")
}

/**
 * 从 [endpoint] 拉取一份远程配置。
 *
 * 单独拆出来是为了能直接测：起一个本地 HTTP 服务，把真实的响应体喂进解析。
 */
internal suspend fun fetchRemoteConfig(
    httpClient: OkHttpClient,
    json: Json,
    endpoint: String,
): Result<RemoteConfig> = withContext(Dispatchers.IO) {
    runCatching {
        val request = Request.Builder().url(endpoint).build()
        httpClient.newCall(request).execute().use { response ->
            when {
                response.code == 401 -> error("用户识别码无效，请向管理员确认")
                response.code == 403 -> error("用户识别码已过期，请联系管理员续期")
                response.code == 429 -> error("尝试次数过多，请稍后再试")
                !response.isSuccessful -> error("配置拉取失败（HTTP ${response.code}）")
            }
            val body = response.body.string()
            if (body.isBlank()) error("配置拉取失败：空响应")
            json.decodeFromString<RemoteConfig>(body)
        }
    }.onFailure {
        // 日志本身失败不能盖掉拉取失败的原因；去掉查询参数避免把用户识别码打进日志
        val safeEndpoint = endpoint.substringBefore('?')
        runCatching { Log.w(TAG, "Failed to fetch remote config from $safeEndpoint", it) }
    }
}
