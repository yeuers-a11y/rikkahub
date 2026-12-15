package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    /** 跨会话稳定的静态提示词（放在系统提示词最前面，可跨会话复用缓存） */
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    /** 随工作区、运行时或会话状态变化的提示词（放在静态块之后，变动时不破坏前置静态缓存） */
    val dynamicSystemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
    /**
     * 这次调用能否和同一批里其他同样安全的调用并发执行：只读、不依赖同批其他调用的结果、乱序完成也没有副作用。
     * 默认 false，按调用顺序逐个执行。
     */
    val concurrencySafe: (JsonElement) -> Boolean = { false },
    val execute: suspend (JsonElement) -> List<UIMessagePart>
)

@Serializable
sealed class InputSchema {
    @Serializable
    @SerialName("object")
    data class Obj(
        val properties: JsonObject,
        val required: List<String>? = null,
    ) : InputSchema()
}

/**
 * 工具主动上报的业务或协议错误（例如 MCP `CallToolResult.isError == true` 或连接不可用）。
 *
 * 继承自 [IllegalStateException] 以保持既有调用方/单测兼容，同时允许上层（[me.rerere.ai.agent.AgentLoop]、
 * 代码模式桥接器等）提取结构化错误码与原始载荷，避免在对话输出里附带无意义的 JVM 堆栈。
 */
class ToolExecutionException(
    message: String,
    val code: String = "tool_error",
    val payload: JsonElement? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * 将 [ToolExecutionException] 格式化为给模型阅读的错误消息段，确保不丢失错误信号与文案：
 * - 若 [ToolExecutionException.payload] 本身已是带 `error` 字段的 JSON 对象，直接保留该对象；
 * - 若存在其他非空 `payload`（如 MCP `structuredContent`），包裹为 `{"error": message, "code": code, "details": payload}`；
 * - 否则返回 `{"error": message}`。
 */
fun ToolExecutionException.toErrorMessageParts(maxChars: Int = 0): List<UIMessagePart> {
    val msg = message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
    val raw = when {
        payload is JsonObject && "error" in payload -> payload.toString()
        payload != null -> buildJsonObject {
            put("error", msg)
            if (code.isNotBlank()) put("code", code)
            put("details", payload)
        }.toString()
        else -> buildJsonObject {
            put("error", msg)
            if (code.isNotBlank() && code != "tool_error") put("code", code)
        }.toString()
    }
    val text = if (maxChars > 0 && raw.length > maxChars) {
        raw.take(maxChars) + "\n[Tool error truncated at $maxChars of ${raw.length} chars]"
    } else {
        raw
    }
    return listOf(UIMessagePart.Text(text))
}
