package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationCompressorOverflowTest {
    @Test
    fun `level 0 keeps messages unchanged`() {
        val messages = listOf(UIMessage.user("hello"), UIMessage.assistant("world"))
        assertEquals(messages, shrinkMessagesForOverflowSummary(messages, level = 0))
    }

    @Test
    fun `level 1 replaces media with placeholders and bounds huge texts and tool outputs`() {
        val hugeText = "A".repeat(10_000)
        val hugeToolOut = "B".repeat(10_000)
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text(hugeText),
                    UIMessagePart.Image("file:///receipt.jpg"),
                ),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "query_ledger",
                        input = "{}",
                        output = listOf(UIMessagePart.Text(hugeToolOut)),
                    ),
                ),
            ),
        )

        val shrunk = shrinkMessagesForOverflowSummary(messages, level = 1)
        assertEquals(2, shrunk.size)
        val userTexts = shrunk[0].parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        assertTrue(userTexts[0].length < 2_200)
        assertTrue(userTexts[0].contains("omitted"))
        assertEquals("[Image attachment omitted for compression]", userTexts[1])
        assertTrue(shrunk[0].parts.none { it is UIMessagePart.Image })

        val toolOut = (shrunk[1].parts.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Text
        assertTrue(toolOut.text.length < 2_200)
        assertTrue(toolOut.text.contains("omitted"))
    }

    @Test
    fun `level 2 drops older half of messages and prepends omission notice`() {
        val messages = (1..6).map { i -> UIMessage.user("msg-$i-" + "x".repeat(3_000)) }
        val shrunk = shrinkMessagesForOverflowSummary(messages, level = 2)

        assertEquals(4, shrunk.size)
        assertTrue(shrunk[0].toText().contains("Earlier 3 message(s) were omitted"))
        assertFalse(shrunk.any { it.toText().contains("msg-1-") })
        assertTrue(shrunk.last().toText().contains("msg-6-"))
        assertTrue(shrunk.last().toText().length < 1_200)
    }
}
