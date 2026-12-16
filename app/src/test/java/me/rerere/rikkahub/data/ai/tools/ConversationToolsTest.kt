package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationToolsTest {
    @Test
    fun `recent chats stay an array, cap titles, and fit the output budget`() {
        val items = (1..30).map { index ->
            RecentChatItem(
                title = "T".repeat(300) + index,
                lastChat = "2026-01-01",
            )
        }

        val output = formatRecentChatsOutput(items, maxChars = 2_000)
        val parsed = JsonInstant.parseToJsonElement(output).jsonArray

        assertTrue(output.length <= 2_000)
        assertTrue(parsed.isNotEmpty())
        assertTrue(parsed.size < items.size)
        parsed.forEach { item ->
            assertFalse(item.jsonObject.containsKey("id"))
            assertTrue(item.jsonObject["title"]!!.jsonPrimitive.content.length <= 160)
        }
    }

    @Test
    fun `conversation search stays an array and trims long fields and excess rows`() {
        val items = (1..50).map { index ->
            ConversationSearchItem(
                conversationId = "conversation-$index",
                title = "Title ".repeat(80),
                snippet = "snippet ".repeat(200),
                date = "2026-01-01",
            )
        }

        val output = formatConversationSearchOutput(items, maxChars = 2_500)
        val parsed = JsonInstant.parseToJsonElement(output).jsonArray

        assertTrue(output.length <= 2_500)
        assertTrue(parsed.isNotEmpty())
        assertTrue(parsed.size < items.size)
        parsed.forEach { item ->
            val row = item.jsonObject
            assertTrue(row["title"]!!.jsonPrimitive.content.length <= 160)
            assertTrue(row["snippet"]!!.jsonPrimitive.content.length <= 500)
        }
    }

    @Test
    fun `conversation search groups repeated matches to avoid repeating conversation metadata`() {
        val items = (1..8).map { index ->
            ConversationSearchItem(
                conversationId = "same-conversation",
                title = "Shared title",
                snippet = "different matching snippet $index",
                date = "2026-01-01",
            )
        }

        val output = formatConversationSearchOutput(items, maxChars = 4_000)
        val grouped = JsonInstant.parseToJsonElement(output).jsonArray.single().jsonObject

        assertFalse(grouped.containsKey("conversation_id"))
        assertEquals(8, grouped["matches"]!!.jsonArray.size)
        assertEquals(1, Regex("Shared title").findAll(output).count())
        assertFalse(grouped.containsKey("snippet"))
    }

    @Test
    fun `conversation search omits conversation ids when no read tool uses them`() {
        val items = listOf(
            ConversationSearchItem("c-1", "Shared title", "first snippet", "2026-01-01"),
            ConversationSearchItem("c-1", "Shared title", "second snippet", "2026-01-01"),
            ConversationSearchItem("c-2", "Other title", "third snippet", "2026-01-02"),
        )

        val output = formatConversationSearchOutput(items = items)
        val rows = JsonInstant.parseToJsonElement(output).jsonArray

        assertFalse(output.contains("conversation_id"))
        assertFalse(output.contains("c-1"))
        assertFalse(output.contains("c-2"))
        assertTrue(rows.any { it.jsonObject.containsKey("matches") })
        assertEquals(1, Regex("Shared title").findAll(output).count())
    }
}
