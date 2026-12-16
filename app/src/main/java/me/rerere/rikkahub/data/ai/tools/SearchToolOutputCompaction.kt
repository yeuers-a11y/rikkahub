package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal const val SEARCH_WEB_COMPACT_TARGET_CHARS = 12 * 1024

private const val SEARCH_WEB_COMPACT_MIN_TRIGGER_CHARS = 8 * 1024

private const val SEARCH_WEB_MAX_HIGHLIGHTS = 8

private val SEARCH_COMPACT_WHITESPACE = Regex("\\s+")

private data class SearchCompactBudget(
    val itemTextChars: Int,
    val highlightChars: Int,
    val answerChars: Int,
    val maxImages: Int,
    val titleChars: Int? = null,
    val urlChars: Int? = null,
)

private val SEARCH_COMPACT_BUDGETS = listOf(
    SearchCompactBudget(itemTextChars = 1_200, highlightChars = 1_200, answerChars = 2_000, maxImages = 20),
    SearchCompactBudget(itemTextChars = 600, highlightChars = 600, answerChars = 1_000, maxImages = 12),
    SearchCompactBudget(itemTextChars = 300, highlightChars = 300, answerChars = 500, maxImages = 6),
    SearchCompactBudget(itemTextChars = 120, highlightChars = 120, answerChars = 0, maxImages = 0),
    SearchCompactBudget(itemTextChars = 0, highlightChars = 0, answerChars = 0, maxImages = 0),
    SearchCompactBudget(
        itemTextChars = 0,
        highlightChars = 0,
        answerChars = 0,
        maxImages = 0,
        titleChars = 160,
        urlChars = 800,
    ),
)

/**
 * `search_web` 超过上下文预算时按字段压缩：保留所有结果条目的 id/index/title/url 与引用锚点，
 * 只缩短可重新检索的正文、摘要与图片列表，并在根上标明完整输出已写入的上下文索引。
 * 始终返回合法 JSON，避免破坏来源 UI 与引用跳转。
 */
internal fun searchWebCompactTriggerChars(indexingThreshold: Int?): Int =
    if (indexingThreshold == null) {
        MAX_TOOL_OUTPUT_CHARS
    } else {
        indexingThreshold.coerceIn(SEARCH_WEB_COMPACT_MIN_TRIGGER_CHARS, MAX_TOOL_OUTPUT_CHARS)
    }

/**
 * 搜索结果里的 highlights 经常已经包含在正文中。发送前先去掉这些重复片段和重复 highlight，
 * 既减少模型上下文消耗，也避免压缩阶段因正文截断后又重复保留同一片段。
 */
internal fun dedupeSearchHighlights(payload: JsonObject): JsonObject {
    val items = payload["items"] as? JsonArray ?: return payload
    val updatedItems = buildJsonArray {
        items.forEach { element ->
            val item = element as? JsonObject
            val highlights = item?.get("highlights") as? JsonArray
            if (item == null || highlights == null) {
                add(element)
                return@forEach
            }
            val retainedText = (item["text"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?.takeIf { it.isNotEmpty() }
                ?.normalizeCompactSearchText()
            val seen = HashSet<String>()
            var dropped = false
            val kept = buildJsonArray {
                highlights.forEach { highlight ->
                    val value = highlight as? JsonPrimitive
                    if (value == null || !value.isString) {
                        add(highlight)
                        return@forEach
                    }
                    val comparable = value.content.normalizeCompactSearchText()
                    val redundant = comparable.isEmpty() ||
                        comparable == retainedText ||
                        retainedText?.containsSearchSnippet(comparable) == true ||
                        !seen.add(comparable)
                    if (redundant) {
                        dropped = true
                    } else {
                        add(value)
                    }
                }
            }
            when {
                !dropped -> add(item)
                kept.isNotEmpty() -> add(JsonObject(item + ("highlights" to kept)))
                else -> add(JsonObject(item - "highlights"))
            }
        }
    }
    return if (updatedItems == items) payload else JsonObject(payload + ("items" to updatedItems))
}

internal fun compactSearchWebPayload(
    payload: JsonObject,
    originalChars: Int,
    maxChars: Int,
    sourceId: String?,
): String {
    for (budget in SEARCH_COMPACT_BUDGETS) {
        val encoded = buildCompactedSearchWebPayload(
            payload = payload,
            budget = budget,
            originalChars = originalChars,
            sourceId = sourceId,
        ).toString()
        if (encoded.length <= maxChars) return encoded
    }
    val minimal = buildCompactedSearchWebPayload(
        payload = payload,
        budget = SEARCH_COMPACT_BUDGETS.last(),
        originalChars = originalChars,
        sourceId = sourceId,
    )
    return truncateStructuredJson(minimal, originalChars, maxChars)
}

private fun buildCompactedSearchWebPayload(
    payload: JsonObject,
    budget: SearchCompactBudget,
    originalChars: Int,
    sourceId: String?,
): JsonObject = buildJsonObject {
    payload["answer"]?.let { answer ->
        if (budget.answerChars > 0) {
            val text = answer.searchString()
            if (text.isNotEmpty()) put("answer", JsonPrimitive(limitSearchString(text, budget.answerChars)))
        }
    }
    payload["items"]?.let { items ->
        put("items", compactSearchItems(items, budget))
    }
    payload["images"]?.let { images ->
        if (budget.maxImages > 0) {
            val limited = limitSearchArray(images, budget.maxImages)
            if (limited.isNotEmpty()) put("images", limited)
        }
    }
    payload.forEach { (key, value) ->
        if (key !in SEARCH_RESULT_RESERVED_KEYS) put(key, value)
    }
    if (sourceId != null) {
        put(
            "_indexed",
            buildJsonObject {
                put("source", sourceId)
                put("chars", originalChars)
                put(
                    "hint",
                    "Indexed: $CONTEXT_SEARCH_TOOL_NAME(queries=[\"...\"], source=\"$sourceId\") / " +
                        "$CONTEXT_READ_TOOL_NAME(source=\"$sourceId\", chunk=N)."
                )
            },
        )
    } else {
        put("_truncated", true)
        put("_originalChars", originalChars)
        put("_note", "Search text shortened to fit context; not indexed.")
    }
}

private val SEARCH_RESULT_RESERVED_KEYS = setOf(
    "answer",
    "items",
    "images",
    "retrievedAt",
    "_indexed",
    "_truncated",
    "_originalChars",
    "_note",
)

private fun compactSearchItems(items: JsonElement, budget: SearchCompactBudget): JsonElement {
    val array = items as? JsonArray ?: return items
    return buildJsonArray {
        array.forEach { item ->
            val obj = item as? JsonObject
            if (obj == null) {
                add(item)
            } else {
                val retainedText = if (budget.itemTextChars > 0) {
                    obj["text"]?.searchString()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { limitSearchString(it, budget.itemTextChars) }
                } else {
                    null
                }
                add(
                    buildJsonObject {
                        obj.forEach { (key, value) ->
                            when (key) {
                                "text" -> {
                                    retainedText?.let { put("text", JsonPrimitive(it)) }
                                }
                                "highlights" -> {
                                    if (budget.highlightChars > 0) {
                                        val highlights = compactHighlights(
                                            highlights = value,
                                            maxChars = budget.highlightChars,
                                            retainedText = retainedText,
                                        )
                                        if (highlights.isNotEmpty()) put("highlights", highlights)
                                    }
                                }
                                "title" -> put("title", cappedOptional(value, budget.titleChars))
                                "url" -> put("url", cappedOptional(value, budget.urlChars))
                                else -> put(key, value)
                            }
                        }
                    }
                )
            }
        }
    }
}

private fun compactHighlights(
    highlights: JsonElement,
    maxChars: Int,
    retainedText: String?,
): JsonArray {
    val array = highlights as? JsonArray ?: return JsonArray(emptyList())
    val retainedComparable = retainedText?.normalizeCompactSearchText()
    val seen = HashSet<String>()
    return buildJsonArray {
        array.take(SEARCH_WEB_MAX_HIGHLIGHTS).forEach { highlight ->
            val text = highlight.searchString()
            if (text.isEmpty()) return@forEach
            val limited = limitSearchString(text, maxChars)
            val comparable = limited.normalizeCompactSearchText()
            if (comparable.isEmpty() || comparable == retainedComparable) return@forEach
            if (retainedComparable?.containsSearchSnippet(comparable) == true) return@forEach
            if (seen.add(comparable)) add(JsonPrimitive(limited))
        }
    }
}

private fun String.normalizeCompactSearchText(): String =
    trim().replace(SEARCH_COMPACT_WHITESPACE, " ")

private fun String.containsSearchSnippet(snippet: String): Boolean {
    var start = indexOf(snippet)
    while (start >= 0) {
        val end = start + snippet.length
        val leftBoundary = !snippet.first().isAsciiWordChar() ||
            start == 0 ||
            !this[start - 1].isAsciiWordChar()
        val rightBoundary = !snippet.last().isAsciiWordChar() ||
            end == length ||
            !this[end].isAsciiWordChar()
        if (leftBoundary && rightBoundary) return true
        start = indexOf(snippet, start + 1)
    }
    return false
}

private fun Char.isAsciiWordChar(): Boolean =
    code < 128 && (isLetterOrDigit() || this == '_')

private fun cappedOptional(value: JsonElement, maxChars: Int?): JsonElement {
    if (maxChars == null) return value
    val text = value.searchString()
    return if (text.length <= maxChars) value else JsonPrimitive(text.take(maxChars) + "…")
}

private fun limitSearchArray(value: JsonElement, maxItems: Int): JsonArray {
    val array = value as? JsonArray ?: return JsonArray(emptyList())
    return JsonArray(array.take(maxItems))
}

private fun JsonElement.searchString(): String =
    (this as? JsonPrimitive)?.contentOrNull ?: toString()

private fun limitSearchString(value: String, maxChars: Int): String = when {
    maxChars <= 0 -> if (value.isEmpty()) "" else "…"
    value.length <= maxChars -> value
    else -> value.take(maxChars).trimEnd() + "…"
}
