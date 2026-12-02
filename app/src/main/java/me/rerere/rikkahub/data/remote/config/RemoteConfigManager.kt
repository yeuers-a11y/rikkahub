package me.rerere.rikkahub.data.remote.config

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.uuid.Uuid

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
) {
    /**
     * 拉取并应用远程配置。
     *
     * @param force 版本没变也重新应用一次（用户在界面上点了「立即同步」时用）
     */
    suspend fun sync(force: Boolean = false): RemoteSyncResult {
        val settings = settingsStore.awaitLoaded()
        if (!settings.remoteConfigEnabled) return RemoteSyncResult.NotConfigured
        val endpoint = settings.remoteConfigEndpoint.trim()
        if (endpoint.isEmpty()) return RemoteSyncResult.NotConfigured

        val config = fetchRemoteConfig(httpClient, json, endpoint) ?: return RemoteSyncResult.Failed("配置拉取失败")
        if (config.schemaVersion != REMOTE_CONFIG_SCHEMA_VERSION) {
            return RemoteSyncResult.Failed("配置协议版本不匹配：${config.schemaVersion}")
        }
        if (!force && config.version <= settings.remoteConfigLastVersion) {
            return RemoteSyncResult.UpToDate
        }

        val merged = RemoteConfigMerger.merge(settings, config)
        settingsStore.update {
            merged.settings.copy(
                remoteConfigLastVersion = config.version,
                remoteConfigLastSyncAt = System.currentTimeMillis(),
                remoteConfigManagedKeys = merged.managedKeys,
            )
        }
        Log.i(
            TAG,
            "Applied remote config v${config.version}: " +
                "+${merged.addedProviders} providers, +${merged.addedAssistants} assistants, " +
                "+${merged.addedMcpServers} mcp servers, ${merged.overwrittenItems} overwritten"
        )
        return RemoteSyncResult.Success(
            version = config.version,
            addedProviders = merged.addedProviders,
            addedAssistants = merged.addedAssistants,
            addedMcpServers = merged.addedMcpServers,
            overwrittenItems = merged.overwrittenItems,
            managedKeys = merged.managedKeys,
        )
    }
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
): RemoteConfig? = withContext(Dispatchers.IO) {
    runCatching {
        val request = Request.Builder().url(endpoint).build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("HTTP ${response.code}")
            }
            val body = response.body?.string() ?: error("空响应")
            json.decodeFromString<RemoteConfig>(body)
        }
    }.onFailure {
        // 日志本身失败不能盖掉拉取失败的原因
        runCatching { Log.w(TAG, "Failed to fetch remote config from $endpoint", it) }
    }.getOrNull()
}
