package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.mcp.McpElicitation
import me.rerere.rikkahub.data.ai.tools.PendingCodeModeApproval
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.summarizeToolCall
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import kotlin.uuid.Uuid

/** 回复停在这里等用户处理的一件事，不处理就不会往下走 */
internal sealed interface UserRequest {
    val id: String

    /** 所属的会话。MCP Server 的提问不知道来自哪个会话，是空的 */
    val conversationId: Uuid?

    /** 通知的标签：每个会话最多一条通知，各会话互不覆盖 */
    val tag: String get() = conversationId?.toString() ?: id

    /** 工具等待批准，不打开应用也能决定 */
    data class Approval(
        override val id: String,
        override val conversationId: Uuid,
        val toolName: String,
        val detail: String,
        /** 同一轮里还有几个工具也在等批准 */
        val others: Int = 0,
        /** 代码模式的脚本里调用的，脚本停在原地等结果 */
        val fromScript: Boolean = false,
    ) : UserRequest

    /** 模型用 ask_user 提的问题，要到会话里作答 */
    data class Question(
        override val id: String,
        override val conversationId: Uuid,
        val text: String,
    ) : UserRequest

    /** MCP Server 要用户补充信息，或者到浏览器里完成一步操作 */
    data class Elicitation(val elicitation: McpElicitation) : UserRequest {
        override val id: String get() = elicitation.id.toString()
        override val conversationId: Uuid? get() = null
    }
}

/** 这一轮停下来在等用户处理什么；没有在等时返回 null */
internal fun Conversation.pendingUserRequest(): UserRequest? {
    val pending = pendingToolCalls
    val tool = pending.firstOrNull() ?: return null
    val arguments = tool.inputAsJson()
    if (tool.toolName == ASK_USER_TOOL_NAME) {
        return UserRequest.Question(id = tool.toolCallId, conversationId = id, text = askedQuestions(arguments))
    }
    val summary = summarizeToolCall(tool.toolName, arguments)
    return UserRequest.Approval(
        id = tool.toolCallId,
        conversationId = id,
        toolName = summary.name,
        detail = summary.detail,
        others = pending.size - 1,
    )
}

internal fun PendingCodeModeApproval.toUserRequest(): UserRequest {
    val summary = summarizeToolCall(toolName, arguments)
    return UserRequest.Approval(
        id = id,
        conversationId = conversationId,
        toolName = summary.name,
        detail = summary.detail,
        fromScript = true,
    )
}

private fun askedQuestions(arguments: JsonElement): String =
    ((arguments as? JsonObject)?.get("questions") as? JsonArray).orEmpty()
        .mapNotNull { ((it as? JsonObject)?.get("question") as? JsonPrimitive)?.contentOrNull }
        .joinToString("\n")

/**
 * 决定通知什么时候发、什么时候收回：在等用户处理、而用户此刻看不到的请求才需要提醒。
 * 同一条通知只发一次，被用户划掉后不再重发，直到等的事情变了。
 */
internal class UserRequestAlerts(
    private val show: suspend (request: UserRequest, silent: Boolean) -> Unit,
    private val cancel: (tag: String) -> Unit,
) {
    private val shown = mutableMapOf<String, UserRequest>()

    // 在应用里已经看到过的请求。用户没处理就离开了，留一条通知就够，不用出声
    private val seen = mutableSetOf<Pair<String, String>>()

    suspend fun update(pending: List<UserRequest>, isVisible: (UserRequest) -> Boolean) {
        val (visible, hidden) = pending.partition(isVisible)
        seen += visible.map { it.tag to it.id }
        seen.retainAll(pending.mapTo(HashSet()) { it.tag to it.id })

        val alerts = hidden.associateBy { it.tag }
        (shown.keys - alerts.keys).forEach { tag ->
            shown.remove(tag)
            cancel(tag)
        }
        alerts.forEach { (tag, request) ->
            if (shown[tag] == request) return@forEach
            shown[tag] = request
            show(request, (tag to request.id) in seen)
        }
    }
}
