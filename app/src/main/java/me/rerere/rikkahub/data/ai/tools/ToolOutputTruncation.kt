package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

internal const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
internal const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
internal const val NO_WORKSPACE_HEAD_CHARS = 6 * 1024
internal const val NO_WORKSPACE_TAIL_CHARS = 2 * 1024

private const val STRUCTURED_ARRAY_HEAD = 3
private const val STRUCTURED_ARRAY_TAIL = 1

/**
 * 无工作区环境下的大输出截断：
 * - 合法 JSON 对象/数组走结构化采样截断（保留顶层 keys、数组总数、前 3 项 + 末 1 项），保证输出仍是合法 JSON；
 * - 普通文本保留头 6KB + 尾 2KB，并显式标注总字符数与省略范围。
 * - 保留所有非文本 part（如 Image / Document）。
 */
internal fun truncateToolOutputForNoWorkspace(
    output: List<UIMessagePart>,
    maxChars: Int = MAX_TOOL_OUTPUT_CHARS,
): List<UIMessagePart> {
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    val totalChars = textParts.sumOf { it.text.length }
    if (totalChars <= maxChars) return output

    val fullText = textParts.joinToString("\n") { it.text }
    val trimmed = fullText.trim()
    val parsedJson = if (
        (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
        (trimmed.startsWith("[") && trimmed.endsWith("]"))
    ) {
        runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
            ?.takeIf { it is JsonObject || it is JsonArray }
    } else {
        null
    }

    val truncatedText = if (parsedJson != null) {
        truncateStructuredJson(parsedJson, originalChars = totalChars, maxChars = maxChars)
    } else {
        truncatePlainText(fullText)
    }

    return listOf(UIMessagePart.Text(truncatedText)) + output.filter { it !is UIMessagePart.Text }
}

/**
 * 对超大 JSON 做多档位结构化采样截断，保留数据结构与统计信息，输出必为合法 JSON 且长度不超过 [maxChars]。
 */
internal fun truncateStructuredJson(
    element: JsonElement,
    originalChars: Int = element.toString().length,
    maxChars: Int = MAX_TOOL_OUTPUT_CHARS,
): String {
    data class Budget(
        val maxDepth: Int,
        val maxStringChars: Int,
        val maxObjectKeys: Int,
        val headItems: Int,
        val tailItems: Int,
    )

    val tiers = listOf(
        Budget(
            maxDepth = 6,
            maxStringChars = 1200,
            maxObjectKeys = 80,
            headItems = STRUCTURED_ARRAY_HEAD,
            tailItems = STRUCTURED_ARRAY_TAIL
        ),
        Budget(maxDepth = 4, maxStringChars = 400, maxObjectKeys = 40, headItems = 2, tailItems = 1),
        Budget(maxDepth = 3, maxStringChars = 160, maxObjectKeys = 20, headItems = 1, tailItems = 1),
        Budget(maxDepth = 2, maxStringChars = 80, maxObjectKeys = 12, headItems = 1, tailItems = 0),
    )

    for (tier in tiers) {
        val sampled = sampleJsonElement(
            element = element,
            depth = 0,
            maxDepth = tier.maxDepth,
            maxStringChars = tier.maxStringChars,
            maxObjectKeys = tier.maxObjectKeys,
            headItems = tier.headItems,
            tailItems = tier.tailItems,
        )
        val wrapped = wrapTruncatedJsonEnvelope(sampled, originalChars)
        val encoded = wrapped.toString()
        if (encoded.length <= maxChars) {
            return encoded
        }
    }

    // 极端兜底：仅保留顶层键摘要或数组长度，确保绝不超出 maxChars 且仍是合法 JSON
    val fallback = buildJsonObject {
        put("_truncated", true)
        put("_originalChars", originalChars)
        when (element) {
            is JsonObject -> {
                put("topLevelKeyCount", element.size)
                put(
                    "topLevelKeys",
                    buildJsonArray {
                        element.keys.take(30).forEach { add(JsonPrimitive(it)) }
                    }
                )
            }
            is JsonArray -> {
                put("totalCount", element.size)
            }
            else -> Unit
        }
        put("_note", "Truncated > $maxChars chars; summarized.")
    }
    val encoded = fallback.toString()
    if (encoded.length <= maxChars) return encoded
    val minimal = buildJsonObject {
        put("_truncated", true)
        put("_originalChars", originalChars)
    }.toString()
    if (minimal.length <= maxChars) return minimal
    return when {
        maxChars >= 2 -> "{}"
        else -> ""
    }
}

private fun wrapTruncatedJsonEnvelope(sampled: JsonElement, originalChars: Int): JsonObject = when (sampled) {
    is JsonObject -> buildJsonObject {
        put("_truncated", true)
        put("_originalChars", originalChars)
        put(
            "_note",
            "Truncated; [+N] = omitted chars; arrays keep first $STRUCTURED_ARRAY_HEAD + last $STRUCTURED_ARRAY_TAIL."
        )
        sampled.forEach { (k, v) ->
            if (k != "_truncated" && k != "_originalChars" && k != "_note") {
                put(k, v)
            }
        }
    }
    else -> buildJsonObject {
        put("_truncated", true)
        put("_originalChars", originalChars)
        put(
            "_note",
            "Truncated; [+N] = omitted chars; payload sampled."
        )
        put("data", sampled)
    }
}

private fun sampleJsonElement(
    element: JsonElement,
    depth: Int,
    maxDepth: Int,
    maxStringChars: Int,
    maxObjectKeys: Int,
    headItems: Int,
    tailItems: Int,
): JsonElement = when (element) {
    is JsonNull -> JsonNull
    is JsonPrimitive -> {
        if (element.isString && element.content.length > maxStringChars) {
            val omitted = element.content.length - maxStringChars
            JsonPrimitive(element.content.take(maxStringChars) + "…[+$omitted]")
        } else {
            element
        }
    }
    is JsonArray -> {
        if (depth >= maxDepth) {
            buildJsonObject {
                put("_truncatedArray", true)
                put("totalCount", element.size)
            }
        } else if (element.size <= headItems + tailItems) {
            buildJsonArray {
                element.forEach {
                    add(sampleJsonElement(it, depth + 1, maxDepth, maxStringChars, maxObjectKeys, headItems, tailItems))
                }
            }
        } else {
            val kept = buildList {
                element.take(headItems).forEach { add(it) }
                if (tailItems > 0) {
                    element.takeLast(tailItems).forEach { add(it) }
                }
            }
            buildJsonObject {
                put("_truncatedArray", true)
                put("totalCount", element.size)
                put("omittedCount", element.size - kept.size)
                put(
                    "sample",
                    buildJsonArray {
                        kept.forEach {
                            add(
                                sampleJsonElement(
                                    it,
                                    depth + 1,
                                    maxDepth,
                                    maxStringChars,
                                    maxObjectKeys,
                                    headItems,
                                    tailItems,
                                )
                            )
                        }
                    }
                )
            }
        }
    }
    is JsonObject -> {
        if (depth >= maxDepth) {
            buildJsonObject {
                put("_truncatedObject", true)
                put("keyCount", element.size)
                put(
                    "keys",
                    buildJsonArray {
                        element.keys.take(10).forEach { add(JsonPrimitive(it)) }
                    }
                )
            }
        } else {
            val entries = element.entries.toList()
            buildJsonObject {
                entries.take(maxObjectKeys).forEach { (k, v) ->
                    put(
                        k,
                        sampleJsonElement(v, depth + 1, maxDepth, maxStringChars, maxObjectKeys, headItems, tailItems),
                    )
                }
                if (entries.size > maxObjectKeys) {
                    put("_omittedKeys", entries.size - maxObjectKeys)
                }
            }
        }
    }
}

internal fun truncatePlainText(
    text: String,
    headChars: Int = NO_WORKSPACE_HEAD_CHARS,
    tailChars: Int = NO_WORKSPACE_TAIL_CHARS,
): String {
    if (text.length <= headChars + tailChars) return text
    val omitted = text.length - headChars - tailChars
    return buildString {
        appendLine("[Tool output truncated: ${text.length} chars, omitted $omitted]")
        append(text.take(headChars))
        appendLine()
        appendLine("... [$omitted omitted] ...")
        append(text.takeLast(tailChars))
    }
}
