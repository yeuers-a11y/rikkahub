package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.toLocalDate
import kotlin.uuid.Uuid

private const val CONVERSATION_OUTPUT_BUDGET_CHARS = 16 * 1024
private const val MAX_CONVERSATION_TITLE_CHARS = 160
private const val MAX_CONVERSATION_SNIPPET_CHARS = 500

/**
 * Tools that let the assistant query the user's past conversations on demand, instead of
 * statically injecting recent chats into the system prompt (which would break prompt caching).
 */
fun createConversationTools(
    conversationRepo: ConversationRepository,
    assistantId: Uuid,
): List<Tool> = listOf(
    Tool(
        name = "recent_chats",
        // 只读，同一批里可以和其他只读调用并发执行
        concurrencySafe = { true },
        description = """
            List the user's recent conversations with you (pinned first, then newest), returning titles and last activity dates.
            Use for quick context about ongoing topics; use `conversation_search` to look up message content.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Max conversations to return (default 10, max 30)"
                        )
                    })
                }
            )
        },
        execute = {
            val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
            val recent = conversationRepo.getRecentConversations(
                assistantId = assistantId,
                limit = limit,
            )
            val payload = formatRecentChatsOutput(
                recent.map { conversation ->
                    RecentChatItem(
                        title = conversation.title.ifBlank { "Untitled" },
                        lastChat = conversation.updateAt.toLocalDate(),
                    )
                }
            )
            listOf(UIMessagePart.Text(payload))
        }
    ),
    // 和 recent_chats 一样只查当前助手的对话，否则会搜到其他助手的私人聊天 (#2372)
    conversationSearchTool { query ->
        conversationRepo.searchMessages(query, MessageSearchSort.RELEVANCE, assistantId)
    },
)

private fun conversationSearchTool(
    search: suspend (query: String) -> List<MessageSearchResult>,
) = Tool(
    name = "conversation_search",
    // 只读，同一批里可以和其他只读调用并发执行
    concurrencySafe = { true },
    description = """
        Full-text search across the user's past conversations with you.
        Returns conversation title, date, and snippets with matched keywords in [brackets];
        repeated hits from one conversation may be grouped.
        Large pages may be trimmed; run focused searches with more specific keywords as needed.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Keywords to search in past messages")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Max results (default 15, max 50)"
                    )
                })
            },
            required = listOf("query")
        )
    },
    execute = {
        val query = it.jsonObject["query"]?.jsonPrimitive?.contentOrNull
            ?: error("query is required")
        val limit = (it.jsonObject["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 50)
        val results = search(query).take(limit)
        val payload = formatConversationSearchOutput(
            items = results.map { result ->
                ConversationSearchItem(
                    conversationId = result.conversationId,
                    title = result.title.ifBlank { "Untitled" },
                    snippet = result.snippet,
                    date = result.updateAt.toLocalDate(),
                )
            },
        )
        listOf(UIMessagePart.Text(payload))
    }
)

internal data class RecentChatItem(
    val title: String,
    val lastChat: String,
)

internal data class ConversationSearchItem(
    val conversationId: String,
    val title: String,
    val snippet: String,
    val date: String,
)

internal fun formatRecentChatsOutput(
    items: List<RecentChatItem>,
    maxChars: Int = CONVERSATION_OUTPUT_BUDGET_CHARS,
): String {
    val bounded = items.map { item ->
        item.copy(title = item.title.capConversationField(MAX_CONVERSATION_TITLE_CHARS))
    }
    fun render(count: Int): String = buildJsonArray {
        bounded.take(count).forEach { item ->
            add(buildJsonObject {
                put("title", item.title)
                put("last_chat", item.lastChat)
            })
        }
    }.toString()

    for (count in bounded.size downTo 0) {
        val candidate = render(count)
        if (candidate.length <= maxChars) return candidate
    }
    return "[]"
}

internal fun formatConversationSearchOutput(
    items: List<ConversationSearchItem>,
    maxChars: Int = CONVERSATION_OUTPUT_BUDGET_CHARS,
): String {
    val bounded = items.map { item ->
        item.copy(
            title = item.title.capConversationField(MAX_CONVERSATION_TITLE_CHARS),
            snippet = item.snippet.capConversationField(MAX_CONVERSATION_SNIPPET_CHARS),
        )
    }
    fun renderFlat(count: Int): String = buildJsonArray {
        bounded.take(count).forEach { item ->
            add(buildJsonObject {
                put("title", item.title)
                put("snippet", item.snippet)
                put("date", item.date)
            })
        }
    }.toString()

    var flat = "[]"
    for (count in bounded.size downTo 0) {
        val candidate = renderFlat(count)
        if (candidate.length <= maxChars) {
            flat = candidate
            break
        }
    }
    if (bounded.isEmpty()) return flat

    val grouped = LinkedHashMap<String, MutableList<ConversationSearchItem>>()
    bounded.forEach { item ->
        grouped.getOrPut(item.conversationId) { mutableListOf() } += item
    }
    if (grouped.size == bounded.size) return flat

    fun renderGrouped(groupCount: Int, matchesPerGroup: Int): String = buildJsonArray {
        grouped.entries.take(groupCount).forEach { (_, rows) ->
            val first = rows.first()
            add(buildJsonObject {
                put("title", first.title)
                put("date", first.date)
                put("matches", buildJsonArray {
                    rows.take(matchesPerGroup).forEach { add(JsonPrimitive(it.snippet)) }
                })
            })
        }
    }.toString()

    var groupedCandidate: String? = null
    for (matchesPerGroup in listOf(Int.MAX_VALUE, 16, 8, 4, 2, 1)) {
        val candidate = renderGrouped(grouped.size, matchesPerGroup)
        if (candidate.length <= maxChars) {
            groupedCandidate = candidate
            break
        }
    }
    if (groupedCandidate == null) {
        for (groupCount in grouped.size - 1 downTo 1) {
            val candidate = renderGrouped(groupCount, matchesPerGroup = 1)
            if (candidate.length <= maxChars) {
                groupedCandidate = candidate
                break
            }
        }
    }
    return if (groupedCandidate != null && (flat == "[]" || groupedCandidate.length < flat.length)) {
        groupedCandidate
    } else {
        flat
    }
}

private fun String.capConversationField(maxChars: Int): String =
    if (length <= maxChars) this else take(maxChars - 1).trimEnd() + "…"
