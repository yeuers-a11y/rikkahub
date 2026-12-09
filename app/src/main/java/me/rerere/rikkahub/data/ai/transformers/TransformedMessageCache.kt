package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/**
 * 按会话缓存 [MessageLocalTransformer] 对历史消息的转换结果。
 *
 * 每一步请求都要把整段历史重新过一遍输入转换：文档附件要重新解析 PDF/DOCX，远程工作区要重新同步上传文件，
 * 模板要对每段文本重新渲染。历史消息在步骤之间、轮次之间几乎不变，只有本轮的回复和临时插入的提示是新的。
 *
 * 缓存按消息内容（[UIMessage] 的相等性）查找，消息被复制但内容没变时仍然命中；内容改了（编辑、补上工具结果）自然算新消息。
 * 每次组装只保留这次用到的条目，缓存的大小始终等于当前一份请求的历史，不会随步骤累积。
 * 模型、助手、设置或工作目录变了（[fingerprint] 不同）时整份丢弃。
 */
class TransformedMessageCache(private val maxConversations: Int = 4) {
    private class Entry(val fingerprint: Any, val results: Map<Key, UIMessage>)

    // 同一段连续的本地转换器（segment）里的结果；多段时用下标区分
    internal data class Key(val segment: Int, val message: UIMessage)

    private val entries = object : LinkedHashMap<Uuid, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Entry>) = size > maxConversations
    }

    @Synchronized
    internal fun get(conversationId: Uuid, fingerprint: Any): Map<Key, UIMessage> =
        entries[conversationId]?.takeIf { it.fingerprint == fingerprint }?.results.orEmpty()

    @Synchronized
    internal fun put(conversationId: Uuid, fingerprint: Any, results: Map<Key, UIMessage>) {
        entries[conversationId] = Entry(fingerprint, results)
    }

    @Synchronized
    fun release(conversationId: Uuid) {
        entries.remove(conversationId)
    }
}

/**
 * 与 [transforms] 结果相同，但连续的 [MessageLocalTransformer] 对每条消息的结果从 [cache] 里取，
 * 只对没缓存过的消息执行（一起执行一次，文档转换这类先做全局检查的转换器不会按消息重复检查）。
 */
internal suspend fun List<UIMessage>.transformsCached(
    transformers: List<InputMessageTransformer>,
    ctx: TransformerContext,
    cache: TransformedMessageCache,
    conversationId: Uuid,
    fingerprint: Any,
): List<UIMessage> = transformsCached(transformers, cache, conversationId, fingerprint) { transformer, messages ->
    transformer.transform(ctx, messages)
}

internal suspend fun List<UIMessage>.transformsCached(
    transformers: List<InputMessageTransformer>,
    cache: TransformedMessageCache,
    conversationId: Uuid,
    fingerprint: Any,
    apply: suspend (InputMessageTransformer, List<UIMessage>) -> List<UIMessage>,
): List<UIMessage> {
    val previous = cache.get(conversationId, fingerprint)
    val used = HashMap<TransformedMessageCache.Key, UIMessage>()
    var messages = this
    var index = 0
    var segment = 0
    while (index < transformers.size) {
        val transformer = transformers[index]
        if (transformer !is MessageLocalTransformer) {
            messages = apply(transformer, messages)
            index++
            continue
        }
        var end = index
        while (end < transformers.size && transformers[end] is MessageLocalTransformer) end++
        @Suppress("UNCHECKED_CAST")
        val local = transformers.subList(index, end) as List<MessageLocalTransformer>
        messages = applyLocalSegment(messages, local, segment, previous, used, apply)
        index = end
        segment++
    }
    cache.put(conversationId, fingerprint, used)
    return messages
}

private suspend fun applyLocalSegment(
    messages: List<UIMessage>,
    transformers: List<MessageLocalTransformer>,
    segment: Int,
    previous: Map<TransformedMessageCache.Key, UIMessage>,
    used: MutableMap<TransformedMessageCache.Key, UIMessage>,
    apply: suspend (InputMessageTransformer, List<UIMessage>) -> List<UIMessage>,
): List<UIMessage> {
    val result = arrayOfNulls<UIMessage>(messages.size)
    val missIndexes = ArrayList<Int>()
    messages.forEachIndexed { i, message ->
        val key = TransformedMessageCache.Key(segment, message)
        val cached = if (transformers.all { it.isCacheable(message) }) previous[key] ?: used[key] else null
        if (cached != null) {
            result[i] = cached
            used[key] = cached
        } else {
            missIndexes += i
        }
    }
    if (missIndexes.isEmpty()) return result.map { checkNotNull(it) }

    val misses = missIndexes.map { messages[it] }
    val transformed = transformers.fold(misses) { acc, transformer -> apply(transformer, acc) }
    // 约定被违反时不缓存，按原样把整段交给转换器，结果和不缓存时一致
    if (transformed.size != misses.size) {
        return transformers.fold(messages) { acc, transformer -> apply(transformer, acc) }
    }
    missIndexes.forEachIndexed { j, i ->
        val message = messages[i]
        result[i] = transformed[j]
        if (transformers.all { it.isCacheable(message) }) {
            used[TransformedMessageCache.Key(segment, message)] = transformed[j]
        }
    }
    return result.map { checkNotNull(it) }
}
