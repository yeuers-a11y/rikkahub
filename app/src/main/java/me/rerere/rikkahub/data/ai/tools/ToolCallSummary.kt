package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private const val MAX_PREVIEW_FIELDS = 4
private const val MAX_PREVIEW_VALUE_LENGTH = 240

/** 给用户看的工具名，MCP 工具写成「服务器 / 工具」 */
internal fun formatDisplayToolName(rawName: String): String {
    if (!rawName.startsWith("mcp__")) return rawName
    val rest = rawName.removePrefix("mcp__")
    val sep = rest.indexOf("__")
    return if (sep > 0) {
        "${rest.substring(0, sep)} / ${rest.substring(sep + 2)}"
    } else {
        rawName
    }
}

/** 审批时给用户看的参数预览：只列前几个顶层字段，长值截断 */
internal fun previewToolArguments(arguments: JsonElement): List<Pair<String, String>> {
    val obj = arguments as? JsonObject ?: return emptyList()
    return obj.entries.take(MAX_PREVIEW_FIELDS).map { (key, value) ->
        val text = when (value) {
            is JsonPrimitive -> value.contentOrNull ?: "null"
            is JsonArray -> if (value.all { it is JsonPrimitive }) {
                value.joinToString(", ") { (it as JsonPrimitive).contentOrNull ?: "null" }
            } else {
                value.toString()
            }

            is JsonObject -> value.toString()
        }
        key to text.take(MAX_PREVIEW_VALUE_LENGTH)
    }
}

/** 一次工具调用的纯文本说明，用在没法显示完整卡片的地方，比如通知 */
internal data class ToolCallSummary(val name: String, val detail: String)

/** 按需加载的工具都经过 [CALL_TOOL_NAME] 调用，说明里写的是真正要执行的那个（或那几个）工具 */
internal fun summarizeToolCall(toolName: String, arguments: JsonElement): ToolCallSummary {
    if (toolName == CALL_TOOL_NAME && arguments is JsonObject) {
        val calls = (arguments["calls"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(arguments)
        val targets = calls.mapNotNull { call ->
            val name = (call["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) null else summarizeToolCall(name, call["arguments"] ?: JsonObject(emptyMap()))
        }
        if (targets.size == 1) return targets.single()
        if (targets.isNotEmpty()) {
            return ToolCallSummary(
                name = targets.joinToString(", ") { it.name },
                detail = targets.joinToString(
                    "\n"
                ) { if (it.detail.isEmpty()) it.name else "${it.name}: ${it.detail}" },
            )
        }
    }
    val fields = previewToolArguments(arguments)
    return ToolCallSummary(
        name = formatDisplayToolName(toolName),
        detail = fields.singleOrNull()?.second ?: fields.joinToString("\n") { (key, value) -> "$key: $value" },
    )
}
