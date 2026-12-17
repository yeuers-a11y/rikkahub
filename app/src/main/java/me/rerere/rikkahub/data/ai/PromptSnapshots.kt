package me.rerere.rikkahub.data.ai

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * 冻结请求前缀里会自己变化的片段（占位符、AGENTS.md、运行时探测、按需工具目录等）。
 *
 * 这些内容放在系统提示词或工具定义里，一变整段提示词缓存就失效。冻结后同一会话在缓存还热的时候一直沿用旧值，
 * 只在缓存反正已经冷了、或者前缀本来就要变（压缩生成了新的检查点）时才重新计算。
 */
interface PromptFreezer {
    suspend fun <T> freeze(key: String, compute: suspend () -> T): T

    companion object {
        /** 不冻结，每次都重新计算 */
        val None: PromptFreezer = object : PromptFreezer {
            override suspend fun <T> freeze(key: String, compute: suspend () -> T): T = compute()
        }
    }
}

/**
 * 按会话保存 [PromptFreezer] 冻结的值。
 *
 * 一个值在下面任一情况下重新计算：
 * - 距这个值上次被用到已超过 [PromptFreezer] 的 ttl：提供商那边的提示词缓存也过期了，这时改前缀不额外损失什么；
 * - epoch 变了：上下文检查点（压缩摘要）换了，请求前缀反正要变。
 *
 * 只要会话一直在用（每一步请求都会读到这些值），值就保持不变。
 */
class ConversationPromptSnapshots(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry(val epoch: String, val value: Any?, @Volatile var lastUsedAt: Long)

    private val entries = ConcurrentHashMap<Uuid, ConcurrentHashMap<String, Entry>>()

    fun freezer(conversationId: Uuid, epoch: String, ttlMillis: Long): PromptFreezer {
        pruneIdleConversations(except = conversationId)
        return createFreezer(conversationId, epoch, ttlMillis)
    }

    /**
     * 很久没用的会话整份丢掉：超过最长的缓存时长后这些值一定会重新计算，留着只占内存（里面可能有整份 AGENTS.md）。
     * 每轮开始时扫一遍，条目很少，开销可以忽略。
     */
    private fun pruneIdleConversations(except: Uuid) {
        val now = nowMillis()
        entries.entries.removeIf { (id, values) ->
            id != except && values.values.all { now - it.lastUsedAt >= IDLE_CONVERSATION_MILLIS }
        }
    }

    private fun createFreezer(conversationId: Uuid, epoch: String, ttlMillis: Long) = object : PromptFreezer {
        override suspend fun <T> freeze(key: String, compute: suspend () -> T): T {
            val values = entries.computeIfAbsent(conversationId) { ConcurrentHashMap() }
            val now = nowMillis()
            val cached = values[key]
            if (cached != null && cached.epoch == epoch && now - cached.lastUsedAt < ttlMillis) {
                cached.lastUsedAt = now
                @Suppress("UNCHECKED_CAST")
                return cached.value as T
            }
            val value = compute()
            // 键里常带着工作目录、配置等，换了之后旧键不会再被读到；顺手清掉已经过期的
            values.entries.removeIf { now - it.value.lastUsedAt >= ttlMillis }
            values[key] = Entry(epoch = epoch, value = value, lastUsedAt = nowMillis())
            return value
        }
    }

    fun release(conversationId: Uuid) {
        entries.remove(conversationId)
    }
}

// 比最长的提示词缓存时长（1 小时）再多留一些
private const val IDLE_CONVERSATION_MILLIS = 2 * 60 * 60 * 1000L
