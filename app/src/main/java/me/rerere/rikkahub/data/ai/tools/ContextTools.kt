package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import kotlin.uuid.Uuid

const val CONTEXT_SEARCH_TOOL_NAME = "context_search"
const val CONTEXT_READ_TOOL_NAME = "context_read"

/** 这几个工具本身读写的就是索引，输出不能再进索引 */
internal val CONTEXT_TOOL_NAMES = setOf(CONTEXT_SEARCH_TOOL_NAME, CONTEXT_READ_TOOL_NAME, CONTEXT_INDEX_TOOL_NAME)

private const val SEARCH_DEFAULT_LIMIT = 5
private const val SEARCH_MAX_LIMIT = 10
private const val SEARCH_MAX_QUERIES = 4
private const val SEARCH_OUTPUT_MAX_CHARS = 8_000
private const val READ_MAX_COUNT = 4
private const val READ_OUTPUT_MAX_CHARS = 12_000

/**
 * 读取已索引的大工具输出：context_search 按关键词找块，context_read 按块号读原文。
 * 工具定义固定不变，只要开启索引就常驻，不会因为本会话有没有索引内容而改变 tools 数组、打断 Prompt Cache。
 */
internal fun createContextTools(store: ToolOutputStore, conversationId: Uuid): List<Tool> {
    val conversationKey = conversationId.toString()
    return listOf(
        Tool(
            name = CONTEXT_SEARCH_TOOL_NAME,
            description = """
                Search large tool outputs that were indexed earlier in this conversation instead of being placed in context in full.
                Returns the best matching parts with their source id and chunk number. Call it with no queries to list the indexed sources.
            """.trimIndent().replace("\n", " "),
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("queries") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put(
                                "description",
                                "Keywords or short phrases to look for, up to $SEARCH_MAX_QUERIES. Each query is searched separately."
                            )
                        }
                        putJsonObject("source") {
                            put("type", "string")
                            put("description", "Only search this source id, e.g. \"o1a2b3c4\". Omit to search every source of this conversation.")
                        }
                        putJsonObject("limit") {
                            put("type", "integer")
                            put("description", "Results per query, default $SEARCH_DEFAULT_LIMIT, max $SEARCH_MAX_LIMIT.")
                        }
                    },
                    required = null,
                )
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val queries = when (val raw = params["queries"]) {
                    is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    is JsonPrimitive -> listOfNotNull(raw.contentOrNull)
                    else -> emptyList()
                }.map { it.trim() }.filter { it.isNotEmpty() }.take(SEARCH_MAX_QUERIES)
                val source = (params["source"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val limit = ((params["limit"] as? JsonPrimitive)?.intOrNull ?: SEARCH_DEFAULT_LIMIT)
                    .coerceIn(1, SEARCH_MAX_LIMIT)
                val text = if (queries.isEmpty()) {
                    formatSourceList(store.sources(conversationKey))
                } else {
                    runContextSearch(store, conversationKey, queries, source, limit)
                }
                listOf(UIMessagePart.Text(text))
            },
        ),
        Tool(
            name = CONTEXT_READ_TOOL_NAME,
            description = """
                Read chunks of a large tool output that was indexed earlier in this conversation, in full, by source id and chunk number.
            """.trimIndent().replace("\n", " "),
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("source") {
                            put("type", "string")
                            put("description", "Source id from the indexed output, e.g. \"o1a2b3c4\".")
                        }
                        putJsonObject("chunk") {
                            put("type", "integer")
                            put("description", "First chunk number to read, default 0.")
                        }
                        putJsonObject("count") {
                            put("type", "integer")
                            put("description", "How many consecutive chunks to read, default 1, max $READ_MAX_COUNT.")
                        }
                    },
                    required = listOf("source"),
                )
            },
            execute = { input ->
                val params = coerceArgumentsObject(input)
                val source = (params["source"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: error("source is required")
                val from = ((params["chunk"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
                val count = ((params["count"] as? JsonPrimitive)?.intOrNull ?: 1).coerceIn(1, READ_MAX_COUNT)
                val info = store.sources(conversationKey).firstOrNull { it.id == source }
                    ?: error("Unknown source \"$source\". Call $CONTEXT_SEARCH_TOOL_NAME with no queries to list sources.")
                val chunks = store.read(conversationKey, source, from, count)
                listOf(UIMessagePart.Text(formatReadResult(info, chunks, from)))
            },
        ),
    )
}

internal suspend fun runContextSearch(
    store: ToolOutputStore,
    conversationId: String,
    queries: List<String>,
    source: String?,
    limit: Int,
): String = buildString {
    for (query in queries) {
        val terms = extractQueryTerms(query)
        // 先要求全部命中，找不到再放宽为任一命中，按相关度排序
        val hits = store.search(conversationId, ToolOutputQuery(terms, matchAll = true), source, limit)
            .ifEmpty { store.search(conversationId, ToolOutputQuery(terms, matchAll = false), source, limit) }
        appendLine("Query \"$query\": ${if (hits.isEmpty()) "no matches" else "${hits.size} match(es)"}")
        hits.forEach { hit ->
            appendLine("--- source ${hit.sourceId} chunk ${hit.chunkIndex}: ${hit.title} ---")
            appendLine(snippetFor(hit.text, terms))
        }
        appendLine()
        if (length > SEARCH_OUTPUT_MAX_CHARS) break
    }
    if (length > SEARCH_OUTPUT_MAX_CHARS) {
        setLength(SEARCH_OUTPUT_MAX_CHARS)
        appendLine("…")
    }
    append("Use $CONTEXT_READ_TOOL_NAME(source, chunk) to read a chunk in full.")
}.trimEnd()

internal fun formatSourceList(sources: List<ToolOutputSource>): String {
    if (sources.isEmpty()) return "No tool output has been indexed in this conversation yet."
    return buildString {
        appendLine("Indexed sources in this conversation (newest first):")
        sources.forEach { s ->
            appendLine("- ${s.id}: ${s.label} (${s.totalChars} chars, ${s.chunkCount} chunks, ${Instant.ofEpochMilli(s.createdAt)})")
        }
        val savings = contextIndexSavings(sources)
        if (savings.sources > 0) {
            appendLine(
                "Indexing kept ${savings.savedChars} of ${savings.indexedChars} chars out of context " +
                    "across ${savings.sources} outputs."
            )
        }
    }.trimEnd()
}

internal fun formatReadResult(info: ToolOutputSource, chunks: List<ToolOutputChunk>, from: Int): String {
    if (chunks.isEmpty()) {
        return "Source ${info.id} has chunks 0-${info.chunkCount - 1}; chunk $from does not exist."
    }
    return buildString {
        appendLine("Source ${info.id} (${info.label}), ${info.chunkCount} chunks:")
        chunks.forEach { chunk ->
            appendLine("--- chunk ${chunk.index}: ${chunk.title} ---")
            appendLine(chunk.text)
        }
        if (length > READ_OUTPUT_MAX_CHARS) {
            setLength(READ_OUTPUT_MAX_CHARS)
            appendLine("…")
        }
        val next = chunks.last().index + 1
        if (next < info.chunkCount) append("Next: chunk $next.")
    }.trimEnd()
}
