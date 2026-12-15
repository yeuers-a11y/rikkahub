package me.rerere.rikkahub.data.model

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * 删除一条消息：节点里没有别的分支时整个节点一起删掉，否则选中的分支向前收拢。
 * 消息不存在时返回 null。
 */
internal fun Conversation.deleteMessage(messageId: Uuid): Conversation? {
    val targetNodeIndex = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (targetNodeIndex == -1) return null

    val updatedNodes = messageNodes.mapIndexedNotNull { index, node ->
        if (index != targetNodeIndex) return@mapIndexedNotNull node
        val nextMessages = node.messages.filterNot { it.id == messageId }
        if (nextMessages.isEmpty()) return@mapIndexedNotNull null
        node.copy(messages = nextMessages, selectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex))
    }
    return copy(messageNodes = updatedNodes)
}

/**
 * 用 [parts] 替换消息的内容，作为原节点的新分支；压缩检查点原地改写。消息不存在时原样返回。
 */
internal fun Conversation.editMessage(messageId: Uuid, parts: List<UIMessagePart>): Conversation {
    val node = getMessageNodeByMessageId(messageId) ?: return this
    val original = node.messages.first { it.id == messageId }
    val edited = if (original.isContextCheckpoint) {
        // 摘要原地改写：新建分支会丢掉检查点标记，删除摘要时还会露出旧版本。
        original.copy(parts = parts)
    } else {
        UIMessage(
            role = node.role,
            parts = parts,
            // 编辑的是原消息的内容，来源仍是生成它的模型
            modelId = original.modelId,
            modelSnapshot = original.modelSnapshot,
        )
    }
    return upsertMessage(node.id, edited)
}

/** 设置消息的翻译，[translation] 为 null 时清除；消息不存在时原样返回 */
internal fun Conversation.withTranslation(messageId: Uuid, translation: String?): Conversation {
    val node = getMessageNodeByMessageId(messageId) ?: return this
    return upsertMessage(node.id, node.messages.first { it.id == messageId }.copy(translation = translation))
}

/** 切换节点选中的分支，调用方负责校验节点和下标 */
internal fun Conversation.selectBranch(nodeId: Uuid, selectIndex: Int): Conversation = copy(
    messageNodes = messageNodes.map { node ->
        if (node.id == nodeId) node.copy(selectIndex = selectIndex) else node
    }
)

internal fun Conversation.withNodeFavorite(nodeId: Uuid, favorite: Boolean): Conversation = copy(
    messageNodes = messageNodes.map { node ->
        if (node.id == nodeId) node.copy(isFavorite = favorite) else node
    }
)

/**
 * 记录用户对工具调用的审批结果。
 * 当前分支里没有这个还在等待审批的工具调用时返回 null，用来忽略重复点击和对已完成或非当前分支工具的过期审批。
 */
internal fun Conversation.withToolApproval(toolCallId: String, approvalState: ToolApprovalState): Conversation? {
    if (currentMessages.none { message ->
            message.getTools().any { it.toolCallId == toolCallId && it.isPending }
        }) {
        return null
    }
    return copy(
        messageNodes = messageNodes.map { node ->
            node.copy(messages = node.messages.map { message ->
                message.copy(parts = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                        part.copy(approvalState = approvalState)
                    } else {
                        part
                    }
                })
            })
        }
    )
}

/**
 * 生成被停止时，最后一条消息里还没执行的工具补上取消的结果，否则这条消息之后没法继续发给模型。
 * 没有需要补的工具时返回 null。
 */
internal fun Conversation.cancelInterruptedTools(): Conversation? {
    val lastNode = messageNodes.lastOrNull() ?: return null
    val updatedMessage = lastNode.currentMessage.finishPendingTools(::cancelToolByUser)
    if (updatedMessage === lastNode.currentMessage) return null
    return upsertMessage(lastNode.id, updatedMessage)
}

private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool = tool.copy(
    output = listOf(
        UIMessagePart.Text(
            """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
        )
    ),
    // 执行到一半被停止的工具，耗时算到取消为止
    finishedAt = tool.finishedAt ?: tool.startedAt?.let { Clock.System.now() },
)

/**
 * 回复在重试后仍失败时，不直接中断并弹窗报错，而是由助手消息向用户反馈错误详情：
 * - 若本轮已经生成了部分内容或工具调用，保留已完成部分、把未执行完的工具标记为 failed（而不是误标为用户取消），
 *   并在末尾追加错误反馈文本；
 * - 若本轮尚未产出助手消息，在 [replyNodeId] 下新建一条助手错误反馈消息（重新生成时作为该节点的新分支）。
 */
internal fun Conversation.appendAssistantErrorFeedback(
    replyNodeId: Uuid,
    targetMessageId: Uuid?,
    modelId: Uuid?,
    errorFeedback: String,
    toolFailureReason: String,
): Pair<Conversation, UIMessage> {
    val existing = targetMessageId?.let { id ->
        messageNodes.firstOrNull { it.id == replyNodeId }
            ?.messages
            ?.firstOrNull { it.id == id && it.role == MessageRole.ASSISTANT }
    }
    val finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    val updatedMessage = if (existing != null) {
        val cleaned = existing
            .finishPendingTools { failToolByError(it, toolFailureReason) }
            .finishReasoning()
        val updatedParts = cleaned.parts.appendFeedbackText(errorFeedback)
        cleaned.copy(
            parts = updatedParts,
            modelId = cleaned.modelId ?: modelId,
            finishedAt = finishedAt,
        )
    } else {
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(errorFeedbackPart(errorFeedback)),
            modelId = modelId,
            finishedAt = finishedAt,
        )
    }
    return upsertMessage(replyNodeId, updatedMessage) to updatedMessage
}

/**
 * 生成到一半应用被杀：在那条回复末尾说明没有完成，之后和生成失败一样可以「继续」或重新生成。
 *
 * [replyMessageId] 为 null 表示这条回复还没有内容存下来，这时新建一条只有说明的回复。
 * 回复该在的位置已经接着别的内容时返回 null。
 */
internal fun Conversation.markReplyInterrupted(
    replyNodeId: Uuid,
    replyMessageId: Uuid?,
    feedback: String,
): Conversation? {
    val node = messageNodes.find { it.id == replyNodeId }
    if (node == null && messageNodes.lastOrNull()?.role != MessageRole.USER) return null
    val reply = node?.messages?.find { it.id == replyMessageId }
    val conversation = if (reply == null) {
        this
    } else {
        upsertMessage(replyNodeId, reply.finishPendingTools(::interruptRunningTool))
    }
    return conversation.appendAssistantErrorFeedback(
        replyNodeId = replyNodeId,
        targetMessageId = replyMessageId,
        modelId = null,
        errorFeedback = feedback,
        toolFailureReason = "the app was closed",
    ).first
}

// 已经开始执行的工具不知道做到了哪一步，「继续」时保留它，让模型先确认再决定要不要重做
private fun interruptRunningTool(tool: UIMessagePart.Tool): UIMessagePart.Tool {
    val startedAt = tool.startedAt ?: return tool
    return tool.copy(
        output = listOf(
            UIMessagePart.Text(
                """{"status":"interrupted","error":"The app was closed while this tool was running, so its result """ +
                    """is lost. It may have partially or fully taken effect; check before running it again."}"""
            )
        ),
        finishedAt = tool.finishedAt ?: startedAt,
    )
}

/** 标记「这段文本是生成失败的错误反馈」的 metadata 键：只给用户看，组装请求时会被剔除 */
private const val ERROR_FEEDBACK_METADATA_KEY = "rikkahub_error_feedback"

/**
 * 错误反馈单独成一个带标记的 Text part，不拼进模型已经输出的正文：
 * 拼进去之后就分不清哪段是模型说的，下一轮会被当成助手自己的话发回给模型。
 */
private fun List<UIMessagePart>.appendFeedbackText(feedback: String): List<UIMessagePart> =
    this + errorFeedbackPart(feedback)

private fun errorFeedbackPart(feedback: String) = UIMessagePart.Text(
    text = feedback,
    metadata = buildJsonObject { put(ERROR_FEEDBACK_METADATA_KEY, true) },
)

internal fun UIMessagePart.isErrorFeedback(): Boolean =
    this is UIMessagePart.Text &&
        (metadata?.get(ERROR_FEEDBACK_METADATA_KEY) as? JsonPrimitive)?.booleanOrNull == true

/**
 * 去掉发给模型的消息里的错误反馈文本；只剩错误反馈的助手消息整条去掉。
 * 错误反馈是客户端写给用户看的，不是模型的输出，留在上下文里会让模型复述或围绕报错推理。
 */
internal fun List<UIMessage>.withoutErrorFeedback(): List<UIMessage> = mapNotNull { message ->
    if (message.parts.none { it.isErrorFeedback() }) return@mapNotNull message
    val remaining = message.parts.filterNot { it.isErrorFeedback() }
    if (remaining.isEmpty()) null else message.copy(parts = remaining)
}

private fun failToolByError(tool: UIMessagePart.Tool, reason: String): UIMessagePart.Tool = tool.copy(
    output = listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("status", "failed")
                put("error", "$GENERATION_FAILED_TOOL_ERROR: $reason")
            }.toString(),
            metadata = buildJsonObject { put(GENERATION_FAILED_METADATA_KEY, true) },
        )
    ),
    finishedAt = tool.finishedAt ?: tool.startedAt?.let { Clock.System.now() },
)

private const val GENERATION_FAILED_TOOL_ERROR = "Tool execution did not complete because generation failed"

/** 标记「这个工具没执行是因为生成失败」的 metadata 键，「继续」时据此去掉这些调用 */
private const val GENERATION_FAILED_METADATA_KEY = "rikkahub_generation_failed"

private fun UIMessagePart.Tool.failedByGeneration(): Boolean = output.any { part ->
    part is UIMessagePart.Text && (
        (part.metadata?.get(GENERATION_FAILED_METADATA_KEY) as? JsonPrimitive)?.booleanOrNull == true ||
            // 旧版本写入的没有 metadata，按固定文案识别
            GENERATION_FAILED_TOOL_ERROR in part.text
        )
}

/** 这条助手消息末尾带着生成失败的错误反馈 */
internal fun UIMessage.hasErrorFeedback(): Boolean =
    role == MessageRole.ASSISTANT && parts.any { it.isErrorFeedback() }

/**
 * 自动重试用完、回复失败后「继续」：从最后一个成功执行的工具接着往下跑，不重新执行已经完成的步骤。
 *
 * 去掉错误反馈、失败那一步没执行的工具调用（参数可能只流式输出了一半，发回去会被服务端拒绝），
 * 以及最后一个工具之后半截的正文和思考；之后插进来的通知保留。
 * 消息里没有成功执行的工具时（第一步就失败了）没有可以接着的地方，返回 null，这时只能重新生成。
 */
internal fun UIMessage.resumedAfterError(): UIMessage? {
    if (!hasErrorFeedback()) return null
    val kept = parts.filterNot { it.isErrorFeedback() || (it is UIMessagePart.Tool && it.failedByGeneration()) }
    val lastTool = kept.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
    if (lastTool < 0) return null
    val trailingNotices = kept.drop(lastTool + 1).filterIsInstance<UIMessagePart.Notice>()
    return copy(parts = kept.take(lastTool + 1) + trailingNotices, finishedAt = null)
}
