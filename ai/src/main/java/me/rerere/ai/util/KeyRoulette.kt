package me.rerere.ai.util

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

interface KeyRoulette {
    /**
     * 选择一个 API Key。
     *
     * 当传入非空 [stickyKey]（如会话 ID）且配置了多个 Key 时，同一会话始终粘性绑定到同一个健康 Key，
     * 避免多 Key 轮询把各厂商按账号/组织隔离的 Prompt Cache 打碎；仅在 [markFailed] 标记该 Key 失败后
     * 才在冷却期内故障转移到下一个 Key。未传 [stickyKey] 时保持原有轮询逻辑。
     */
    fun next(keys: String, providerId: String = "", stickyKey: String? = null): String

    /** 标记某个 Key 在本进程内短暂故障（见 [shouldMarkKeyFailed]），冷却期内粘性选择会自动切到下一个 Key */
    fun markFailed(providerId: String, key: String) {}

    companion object {
        fun default(): KeyRoulette = DefaultKeyRoulette()

        /**
         * LRU 轮询，持久化存储到 cacheDir/lru_key_roulette.json
         * 通过 providerId 区分同类型的多个 provider 实例，在 next() 调用时传入
         */
        fun lru(context: Context): KeyRoulette = LruKeyRoulette(context)
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex() // 空格换行和逗号
private const val FAILED_KEY_COOLDOWN_MS = 5 * 60 * 1000L

private fun splitKey(key: String): List<String> {
    return key
        .split(SPLIT_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
}

internal fun selectStickyKey(
    keyList: List<String>,
    providerId: String,
    stickyKey: String,
    isCoolingDown: (String) -> Boolean,
): String {
    if (keyList.size == 1) return keyList.first()
    val startIndex = stableKeyIndex("$providerId|$stickyKey", keyList.size)
    for (offset in keyList.indices) {
        val candidate = keyList[(startIndex + offset) % keyList.size]
        if (!isCoolingDown(candidate)) return candidate
    }
    return keyList[startIndex]
}

private fun stableKeyIndex(seed: String, size: Int): Int {
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
    val value = ((digest[0].toInt() and 0x7F) shl 24) or
        ((digest[1].toInt() and 0xFF) shl 16) or
        ((digest[2].toInt() and 0xFF) shl 8) or
        (digest[3].toInt() and 0xFF)
    return value % size
}

// 有些厂商把 Key 无效、过期或欠费报成 400，只能从错误内容里认：前三个是 Gemini，最后一个是 Anthropic
private val KEY_FAILURE_MARKERS = listOf(
    "API_KEY_INVALID",
    "API key not valid",
    "API key expired",
    "credit balance is too low",
)

/**
 * 这次 HTTP 失败换一个 Key 是否可能成功。粘性选择每次都会选中同一个 Key，漏判会让会话一直卡在坏 Key 上；
 * 普通的 400（参数错误）和 Key 无关，不能算，否则会无谓地打碎缓存。
 */
internal fun shouldMarkKeyFailed(httpStatus: Int, errorBody: String? = null): Boolean = when (httpStatus) {
    401, 402, 403, 429 -> true
    400 -> errorBody != null && KEY_FAILURE_MARKERS.any { errorBody.contains(it, ignoreCase = true) }
    else -> httpStatus >= 500
}

private class StickyFailureTracker(
    private val cooldownMs: Long = FAILED_KEY_COOLDOWN_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val failedAt = ConcurrentHashMap<Pair<String, String>, Long>()

    fun markFailed(providerId: String, key: String) {
        if (key.isBlank()) return
        failedAt[providerId to key] = clockMs()
    }

    fun isCoolingDown(providerId: String, key: String): Boolean {
        val ts = failedAt[providerId to key] ?: return false
        if (clockMs() - ts >= cooldownMs) {
            failedAt.remove(providerId to key, ts)
            return false
        }
        return true
    }
}

private class DefaultKeyRoulette : KeyRoulette {
    private val failures = StickyFailureTracker()

    override fun next(keys: String, providerId: String, stickyKey: String?): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys
        if (!stickyKey.isNullOrBlank()) {
            return selectStickyKey(keyList, providerId, stickyKey) { failures.isCoolingDown(providerId, it) }
        }
        return keyList.random()
    }

    override fun markFailed(providerId: String, key: String) {
        failures.markFailed(providerId, key)
    }
}

private const val LRU_CACHE_FILE = "lru_key_roulette.json"
private const val EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L // 1 天

// 全局文件锁，防止多个 provider 实例并发读写同一文件
private object LruFileLock

// 文件结构: Map<providerId, Map<apiKey, lastUsedTimestamp>>
private typealias LruCache = Map<String, Map<String, Long>>

private class LruKeyRoulette(
    private val context: Context,
) : KeyRoulette {
    private val failures = StickyFailureTracker()

    override fun next(keys: String, providerId: String, stickyKey: String?): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys
        if (!stickyKey.isNullOrBlank()) {
            return selectStickyKey(keyList, providerId, stickyKey) { failures.isCoolingDown(providerId, it) }
        }

        synchronized(LruFileLock) {
            val now = System.currentTimeMillis()
            val allCache = loadCache().toMutableMap()

            // 取本 provider 的记录，过滤掉已过期条目和不在当前 key 列表中的条目
            val providerCache = (allCache[providerId] ?: emptyMap())
                .filter { (k, lastUsed) -> k in keyList && now - lastUsed < EXPIRE_DURATION_MS }
                .toMutableMap()

            // 优先选从未使用的 key，否则选最久未使用的
            val selected = keyList.firstOrNull { it !in providerCache }
                ?: providerCache.minByOrNull { it.value }!!.key

            providerCache[selected] = now
            allCache[providerId] = providerCache

            // 清理整个 provider 条目均已过期的记录
            allCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }

            saveCache(allCache)
            return selected
        }
    }

    override fun markFailed(providerId: String, key: String) {
        failures.markFailed(providerId, key)
    }

    private fun loadCache(): LruCache {
        return try {
            val file = File(context.cacheDir, LRU_CACHE_FILE)
            if (!file.exists()) return emptyMap()
            Json.decodeFromString(file.readText())
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun saveCache(cache: LruCache) {
        try {
            File(context.cacheDir, LRU_CACHE_FILE).writeText(Json.encodeToString(cache))
        } catch (_: Exception) {
        }
    }
}
