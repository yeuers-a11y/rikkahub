package me.rerere.rikkahub.data.remote.config

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillValidator
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

private const val TAG = "RemoteSkillApplier"
private const val MAX_SKILL_FILES = 300
private const val MAX_SKILL_UNPACKED_BYTES = 10 * 1024 * 1024 // 10 MB

/** 落地下发技能的结果 */
data class RemoteSkillApplyResult(
    /** 新下载并安装的技能数量 */
    val added: Int = 0,
    /** 内容变化后覆盖更新的技能数量 */
    val updated: Int = 0,
    /** 后台取消下发后从本地删除的技能数量 */
    val removed: Int = 0,
    /** 下载或校验失败的技能数量（下次同步自动重试） */
    val failed: Int = 0,
    /** 最新受管技能映射（技能名 -> 已落盘 zip 的 sha256） */
    val managedSkills: Map<String, String> = emptyMap(),
    /** 本次同步后本地就绪、应在助手上保持启用的下发技能名 */
    val activeSkillNames: Set<String> = emptySet(),
    /** 本次同步被取消下发、需要从助手 enabledSkills 移除的技能名 */
    val removedSkillNames: Set<String> = emptySet(),
) {
    val hasChanges: Boolean get() = added > 0 || updated > 0 || removed > 0
}

/** 技能目录存储抽象，解耦 Android Context 方便 JVM 单测 */
interface RemoteSkillStorage {
    fun hasLocalSkill(name: String): Boolean
    fun saveSkillFiles(name: String, files: Map<String, ByteArray>): Boolean
    fun deleteLocalSkill(name: String): Boolean
}

class SkillManagerRemoteStorage(
    private val skillManager: SkillManager,
) : RemoteSkillStorage {
    override fun hasLocalSkill(name: String): Boolean = skillManager.hasLocalSkill(name)

    override fun saveSkillFiles(name: String, files: Map<String, ByteArray>): Boolean =
        skillManager.saveSkillFileBytesAtomically(name, files)

    override fun deleteLocalSkill(name: String): Boolean = skillManager.deleteLocalSkillDir(name)
}

/**
 * 把后台下发的技能清单落地到客户端本地技能目录：
 * - 按 sha256 增量下载，摘要没变且本地目录完好时不重复拉取
 * - 后台取消下发的受管技能自动从本地删除，并返回给上层从助手禁用
 * - 单条技能拉取失败不影响其他技能，下次同步自动补齐重试
 */
class RemoteSkillApplier(
    private val storage: RemoteSkillStorage,
    private val downloader: suspend (url: String) -> ByteArray,
    private val endpointBaseUrl: String = REMOTE_CONFIG_ENDPOINT,
) {
    constructor(
        skillManager: SkillManager,
        httpClient: OkHttpClient,
        endpointBaseUrl: String = REMOTE_CONFIG_ENDPOINT,
    ) : this(
        storage = SkillManagerRemoteStorage(skillManager),
        downloader = { url -> downloadSkillBytes(httpClient, url) },
        endpointBaseUrl = endpointBaseUrl,
    )

    suspend fun apply(
        skills: List<RemoteSkill>,
        previousManaged: Map<String, String>,
        userCode: String,
    ): RemoteSkillApplyResult = withContext(Dispatchers.IO) {
        val activeSkills = skills.filter { it.enabled && it.name.isNotBlank() }
        val activeNameSet = activeSkills.mapTo(LinkedHashSet()) { it.name }

        var added = 0
        var updated = 0
        var removed = 0
        var failed = 0
        val nextManaged = LinkedHashMap<String, String>()
        val activeReadyNames = LinkedHashSet<String>()
        val removedNames = LinkedHashSet<String>()

        // 1. 后台取消下发（或删除）的受管技能：自动从本地删除并标记为禁用
        for (oldName in previousManaged.keys) {
            if (oldName !in activeNameSet) {
                if (storage.deleteLocalSkill(oldName)) {
                    removed++
                }
                removedNames += oldName
            }
        }

        // 2. 安装或增量更新当前启用的下发技能
        for (remote in activeSkills) {
            val name = remote.name
            val localExists = storage.hasLocalSkill(name)
            val prevHash = previousManaged[name]

            // 摘要一致且本地文件完好：无需重新下载
            if (localExists && remote.sha256.isNotBlank() && prevHash.equals(remote.sha256, ignoreCase = true)) {
                nextManaged[name] = remote.sha256
                activeReadyNames += name
                continue
            }

            // 未锁定且本地已有非后台下发的同名技能：保留用户本地副本，但仍保持启用
            if (!remote.locked && localExists && prevHash == null) {
                activeReadyNames += name
                continue
            }

            val downloadUrl = resolveSkillDownloadUrl(
                endpointBaseUrl = endpointBaseUrl,
                downloadPath = remote.downloadPath,
                skillName = name,
                userCode = userCode,
            )
            if (downloadUrl == null) {
                failed++
                runCatching { Log.w(TAG, "Invalid download path for skill '$name': ${remote.downloadPath}") }
                if (localExists && prevHash != null) {
                    nextManaged[name] = prevHash
                    activeReadyNames += name
                }
                continue
            }

            val installOutcome = runCatching {
                val zipBytes = downloader(downloadUrl)
                if (remote.sha256.isNotBlank()) {
                    val actualHash = sha256Hex(zipBytes)
                    require(actualHash.equals(remote.sha256, ignoreCase = true)) {
                        "SHA-256 mismatch for skill '$name': expected ${remote.sha256}, got $actualHash"
                    }
                }
                val files = unpackSkillZip(zipBytes, expectedName = name)
                check(storage.saveSkillFiles(name, files)) {
                    "Failed to save skill '$name' atomically"
                }
            }

            if (installOutcome.isSuccess) {
                nextManaged[name] = remote.sha256
                activeReadyNames += name
                if (localExists) updated++ else added++
            } else {
                failed++
                runCatching {
                    Log.w(TAG, "Failed to sync remote skill '$name'", installOutcome.exceptionOrNull())
                }
                // 本次更新失败时保留旧的本地可用副本与旧哈希，下次同步会继续重试
                if (localExists && prevHash != null) {
                    nextManaged[name] = prevHash
                    activeReadyNames += name
                }
            }
        }

        RemoteSkillApplyResult(
            added = added,
            updated = updated,
            removed = removed,
            failed = failed,
            managedSkills = nextManaged,
            activeSkillNames = activeReadyNames,
            removedSkillNames = removedNames,
        )
    }
}

internal fun resolveSkillDownloadUrl(
    endpointBaseUrl: String,
    downloadPath: String,
    skillName: String,
    userCode: String,
): String? {
    val base = runCatching { endpointBaseUrl.trim().toHttpUrl() }.getOrNull() ?: return null
    val encodedName = URLEncoder.encode(skillName, "UTF-8").replace("+", "%20")
    val path = downloadPath.trim().ifBlank { "/skills/$encodedName.zip" }
    val resolved = base.resolve(path) ?: return null
    // 只允许同源下载，避免恶意或写错的 downloadPath 把用户识别码带到外部域名
    if (!resolved.host.equals(base.host, ignoreCase = true) || resolved.port != base.port) {
        return null
    }
    return resolved.newBuilder()
        .setQueryParameter("user", userCode)
        .build()
        .toString()
}

internal fun unpackSkillZip(zipBytes: ByteArray, expectedName: String): Map<String, ByteArray> {
    val files = LinkedHashMap<String, ByteArray>()
    var totalBytes = 0
    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
        val buffer = ByteArray(8192)
        while (true) {
            val entry = zis.nextEntry ?: break
            try {
                if (entry.isDirectory) continue
                val cleanPath = normalizeZipPath(entry.name)
                    ?: error("Unsafe zip entry path: ${entry.name}")
                if (files.size >= MAX_SKILL_FILES) {
                    error("Skill zip exceeds max file count ($MAX_SKILL_FILES)")
                }
                val out = ByteArrayOutputStream()
                while (true) {
                    val read = zis.read(buffer)
                    if (read <= 0) break
                    totalBytes += read
                    if (totalBytes > MAX_SKILL_UNPACKED_BYTES) {
                        error("Skill zip exceeds max unpacked size")
                    }
                    out.write(buffer, 0, read)
                }
                val targetPath = if (cleanPath.equals("SKILL.md", ignoreCase = true)) "SKILL.md" else cleanPath
                files[targetPath] = out.toByteArray()
            } finally {
                zis.closeEntry()
            }
        }
    }

    val skillMdBytes = files["SKILL.md"] ?: error("Skill zip missing SKILL.md")
    val validatedName = SkillValidator.validate(skillMdBytes.toString(Charsets.UTF_8)).getOrThrow()
    require(validatedName == expectedName) {
        "Skill name mismatch: manifest says '$expectedName', SKILL.md says '$validatedName'"
    }
    return files
}

private fun normalizeZipPath(raw: String): String? {
    val parts = raw.replace('\\', '/')
        .trimStart('/')
        .split('/')
        .filter { it.isNotBlank() && it != "." }
    if (parts.isEmpty() || parts.any { it == ".." }) return null
    return parts.joinToString("/")
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private suspend fun downloadSkillBytes(httpClient: OkHttpClient, url: String): ByteArray =
    withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("HTTP ${response.code} downloading skill")
            }
            response.body.bytes()
        }
    }
