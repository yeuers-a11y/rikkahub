package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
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
