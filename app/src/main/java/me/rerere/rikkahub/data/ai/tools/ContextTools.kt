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
import java.util.Locale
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
private const val MAX_LISTED_SOURCES = 50
private const val SOURCE_LIST_MAX_CHARS = 8 * 1024
private val QUERY_INLINE_WHITESPACE = Regex("\\s+")

/**
 * 读取已索引的大工具输出：context_search 按关键词找块，context_read 按块号读原文。
 * 工具定义固定不变，只要开启索引就常驻，不会因为本会话有没有索引内容而改变 tools 数组、打断 Prompt Cache。
 */
internal fun createContextTools(store: ToolOutputStore, conversationId: Uuid): List<Tool> {
    val conversationKey = conversationId.toString()
    return listOf(
        Tool(
            name = CONTEXT_SEARCH_TOOL_NAME,
            description =
            "Search indexed tool outputs; returns snippets with source id + chunk. " +
                "No queries lists sources.",
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("queries") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put(
                                "description",
                                "Keywords/phrases (max $SEARCH_MAX_QUERIES); searched separately."
                            )
                        }
                        putJsonObject("source") {
                            put("type", "string")
                            put(
                                "description",
                                "Source id (e.g. \"o1a2b3c4\"); omit for all."
                            )
                        }
                        putJsonObject("limit") {
                            put("type", "integer")
                            put(
                                "description",
                                "Per query: default $SEARCH_DEFAULT_LIMIT, max $SEARCH_MAX_LIMIT."
                            )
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
            description = "Read indexed output chunks by source id + chunk.",
            concurrencySafe = { true },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("source") {
                            put("type", "string")
                            put("description", "Source id (e.g. \"o1a2b3c4\").")
                        }
                        putJsonObject("chunk") {
                            put("type", "integer")
                            put("description", "First chunk, default 0.")
                        }
                        putJsonObject("count") {
                            put("type", "integer")
                            put("description", "Count, default 1, max $READ_MAX_COUNT.")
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
                    ?: error(
                        "Unknown source \"$source\". Call $CONTEXT_SEARCH_TOOL_NAME with no queries to list sources."
                    )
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
    maxChars: Int = SEARCH_OUTPUT_MAX_CHARS,
): String {
    val footer = "Read chunk: $CONTEXT_READ_TOOL_NAME(source, chunk)."
    val truncationMarker = "… (results truncated; narrow queries)"
    if (maxChars <= 0) return ""
    if (maxChars < footer.length + truncationMarker.length + 3) return footer.take(maxChars)
    val bodyBudget = maxChars - footer.length - truncationMarker.length - 3
    val body = StringBuilder()
    var truncated = false
    var foundAnyHit = false
    val shownSnippets = HashSet<String>()
    val uniqueQueries = queries
        .map { it.trim().replace(QUERY_INLINE_WHITESPACE, " ") }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(Locale.ROOT) }

    for (query in uniqueQueries) {
        val terms = extractQueryTerms(query)
        // 先要求全部命中，找不到再放宽为任一命中，按相关度排序
        val hits = store.search(conversationId, ToolOutputQuery(terms, matchAll = true), source, limit)
            .ifEmpty { store.search(conversationId, ToolOutputQuery(terms, matchAll = false), source, limit) }
        if (hits.isNotEmpty()) foundAnyHit = true
        var repeated = 0
        val freshHits = hits.mapNotNull { hit ->
            val snippet = snippetFor(hit.text, terms)
            val key = "${hit.sourceId}\u0000${hit.chunkIndex}\u0000$snippet"
            if (key in shownSnippets) {
                repeated++
                null
            } else {
                Triple(hit, snippet, key)
            }
        }
        val hitSummary = when (hits.size) {
            0 -> "none"
            1 -> if (repeated == 0) "1 hit" else "1 hit (already shown)"
            else -> if (repeated == 0) {
                "${hits.size} hits"
            } else {
                "${hits.size} hits ($repeated already shown)"
            }
        }
        val block = buildString {
            appendLine("\"${normalizeDisplayedToolQuery(query)}\": $hitSummary")
            freshHits.forEach { (hit, snippet, _) ->
                appendLine("[${hit.sourceId}#${hit.chunkIndex}] ${hit.title}")
                appendLine(snippet)
            }
        }.trimEnd()
        val separator = if (body.isEmpty()) 0 else 2
        if (body.length + separator + block.length > bodyBudget) {
            truncated = true
            break
        }
        freshHits.forEach { (_, _, key) -> shownSnippets += key }
        if (separator > 0) body.append("\n\n")
        body.append(block)
    }

    return buildString {
        if (body.isNotEmpty()) {
            append(body)
            appendLine()
        }
        if (truncated) appendLine(truncationMarker)
        if (foundAnyHit || truncated) append(footer)
    }.trimEnd().take(maxChars)
}

internal fun formatSourceList(
    sources: List<ToolOutputSource>,
    maxChars: Int = SOURCE_LIST_MAX_CHARS,
): String {
    if (sources.isEmpty()) return "No indexed tool output in this conversation."
    val limit = maxChars.coerceAtLeast(1)
    val visible = sources.take(MAX_LISTED_SOURCES)
    val header = "Indexed sources (newest first; chars/chunks):"
    fun sourceDate(source: ToolOutputSource): String =
        Instant.ofEpochMilli(source.createdAt).toString().take(10)

    fun render(shown: Int, includeSavings: Boolean): String = buildString {
        appendLine(header)
        var lastDate: String? = null
        visible.take(shown).forEach { source ->
            val date = sourceDate(source)
            if (date != lastDate) {
                appendLine("$date:")
                lastDate = date
            }
            appendLine("- ${source.id}: ${source.label} (${source.totalChars}/${source.chunkCount})")
        }
        val omitted = sources.size - shown
        if (omitted > 0) {
            appendLine("- … $omitted older; add `queries` or `source` to narrow.")
        }
        if (includeSavings) {
            val savings = contextIndexSavings(sources)
            if (savings.sources > 0) {
                appendLine("Saved ${savings.savedChars}/${savings.indexedChars} chars (${savings.sources} outputs).")
            }
        }
    }.trimEnd()

    var best = -1
    for (shown in 0..visible.size) {
        if (render(shown, includeSavings = false).length <= limit) best = shown
    }
    if (best >= 0) {
        val withSavings = render(best, includeSavings = true)
        return if (withSavings.length <= limit) withSavings else render(best, includeSavings = false)
    }
    val fallback = "Indexed sources: ${sources.size} newest ${sources.first().id}; use queries/source to narrow."
    return fallback.take(limit)
}

internal fun formatReadResult(
    info: ToolOutputSource,
    chunks: List<ToolOutputChunk>,
    from: Int,
    maxChars: Int = READ_OUTPUT_MAX_CHARS,
): String {
    if (chunks.isEmpty()) {
        return "Source ${info.id} chunks 0-${info.chunkCount - 1}; chunk $from missing."
    }
    val limit = maxChars.coerceAtLeast(1)
    val header = "Source ${info.id} (${info.label}), ${info.chunkCount} chunks:"

    fun render(kept: List<ToolOutputChunk>, next: Int?): String = buildString {
        appendLine(header)
        kept.forEach { chunk ->
            appendLine("[${chunk.index}] ${chunk.title}")
            appendLine(chunk.text)
        }
        next?.takeIf { it < info.chunkCount }?.let { append("Next: $it.") }
    }.trimEnd()

    // 只保留完整块，并把 Next 指向第一个未包含的块；否则外层预算裁掉后半段时，
    // 原有的 Next 仍指向被裁掉的块之后，模型会漏读丢失的内容。
    for (count in chunks.size downTo 0) {
        val next = chunks.getOrNull(count)?.index ?: (chunks.last().index + 1)
        val candidate = render(chunks.take(count), next)
        if (candidate.length <= limit) return candidate
    }
    val next = chunks.first().index
    return "$header\nNext: $next.".take(limit)
}
