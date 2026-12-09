package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class TransformedMessageCacheTest {
    private val conversationId = Uuid.random()
    private val cache = TransformedMessageCache()

    // 测试用的转换器不读 ctx：Context 在 JVM 单测里构造不出来，直接调这个入口
    private interface Fake {
        fun applyTo(messages: List<UIMessage>): List<UIMessage>
    }

    /** 给每段文本加后缀，并记录处理过的消息 */
    private class Suffix(val suffix: String, val volatileMarker: String? = null) : MessageLocalTransformer, Fake {
        val seen = mutableListOf<String>()
        var calls = 0

        override fun isCacheable(message: UIMessage) = volatileMarker == null || volatileMarker !in message.toText()

        override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = applyTo(messages)

        override fun applyTo(messages: List<UIMessage>): List<UIMessage> {
            calls++
            return messages.map { message ->
                seen += message.toText()
                message.copy(
                    parts = message.parts.map { if (it is UIMessagePart.Text) it.copy(text = it.text + suffix) else it }
                )
            }
        }
    }

    /** 依赖整个列表的转换：在末尾插入一条提示 */
    private object AppendReminder : InputMessageTransformer, Fake {
        override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = applyTo(messages)

        override fun applyTo(messages: List<UIMessage>) = messages + UIMessage.user("reminder").copy(isSynthetic = true)
    }

    private suspend fun List<UIMessage>.run(
        transformers: List<InputMessageTransformer>,
        fingerprint: Any = "f",
    ) = transformsCached(transformers, cache, conversationId, fingerprint) { transformer, messages ->
        (transformer as Fake).applyTo(messages)
    }

    private fun List<UIMessage>.uncached(transformers: List<InputMessageTransformer>) =
        transformers.fold(this) { acc, transformer -> (transformer as Fake).applyTo(acc) }

    @Test
    fun `history messages are transformed once across steps`() = runTest {
        val a = Suffix("!")
        val b = Suffix("?")
        val transformers = listOf(AppendReminder, a, b)
        val history = listOf(UIMessage.user("hi"), UIMessage.assistant("hello"))

        val first = history.run(transformers)
        a.seen.clear()
        // 下一步：历史不变，末尾多了本轮的回复；历史被复制过也一样命中
        val reply = UIMessage.assistant("working")
        val second = (history.map { it.copy() } + reply).run(transformers)

        assertEquals(listOf("hi!?", "hello!?", "reminder!?"), first.map { it.toText() })
        assertEquals(listOf("hi!?", "hello!?", "working!?", "reminder!?"), second.map { it.toText() })
        // 只有新消息和每次新建的提示要处理，且一起处理一次
        assertEquals(listOf("working", "reminder"), a.seen)
        assertEquals(2, a.calls)
        assertEquals((history + reply).uncached(transformers).map { it.toText() }, second.map { it.toText() })
    }

    @Test
    fun `edited messages and changed context are transformed again`() = runTest {
        val a = Suffix("!")
        val message = UIMessage.user("hi")
        listOf(message).run(listOf(a))

        a.seen.clear()
        listOf(message.copy(parts = listOf(UIMessagePart.Text("edited")))).run(listOf(a))
        assertEquals(listOf("edited"), a.seen)

        a.seen.clear()
        listOf(message).run(listOf(a), fingerprint = "other model")
        assertEquals(listOf("hi"), a.seen)
    }

    @Test
    fun `messages that are not cacheable are always transformed`() = runTest {
        val a = Suffix("!", volatileMarker = "{battery_level}")
        val history = listOf(UIMessage.user("battery {battery_level}"), UIMessage.user("plain"))

        history.run(listOf(a))
        a.seen.clear()
        history.run(listOf(a))

        assertEquals(listOf("battery {battery_level}"), a.seen)
    }

    @Test
    fun `only entries used by the latest request are kept`() = runTest {
        val a = Suffix("!")
        val old = UIMessage.user("old")
        val kept = UIMessage.user("kept")
        listOf(old, kept).run(listOf(a))
        // 上下文裁剪掉了 old
        listOf(kept).run(listOf(a))

        a.seen.clear()
        listOf(old, kept).run(listOf(a))
        assertEquals(listOf("old"), a.seen)
    }

    @Test
    fun `separate local segments are cached independently and keep pipeline order`() = runTest {
        val a = Suffix("1")
        val b = Suffix("2")
        val transformers = listOf(a, AppendReminder, b)
        val history = listOf(UIMessage.user("x"))

        val first = history.run(transformers)
        val second = history.run(transformers)

        // 第二次 a 全部命中不用调用；b 只处理新建的提示
        assertEquals(1, a.calls)
        assertEquals(listOf("x1", "reminder", "reminder"), b.seen)
        assertEquals(history.uncached(transformers).map { it.toText() }, first.map { it.toText() })
        assertEquals(first.map { it.toText() }, second.map { it.toText() })
    }

    @Test
    fun `cache does not leak results between conversations`() = runTest {
        val a = Suffix("!")
        val message = UIMessage.user("hi")
        listOf(message).run(listOf(a))
        a.seen.clear()

        listOf(message).transformsCached(listOf(a), cache, Uuid.random(), "f") { t, m -> (t as Fake).applyTo(m) }

        assertEquals(listOf("hi"), a.seen)
    }
}
