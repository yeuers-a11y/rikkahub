package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.agent.isContextLengthExceededError
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.tools.ToolOutputSource
import me.rerere.rikkahub.data.ai.tools.ToolOutputStore
import me.rerere.rikkahub.data.ai.tools.formatIndexedSourcesForSummary
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ConversationCompressor"

/**
 * 上下文已触发超限报错时，把要喂给摘要请求的副本逐级瘦身，避免压缩请求自己也因为同样的超限 400 失败：
 * - level 0：原样发送（命中原有提示词缓存概率最高）；
 * - level 1：用占位文字替代历史图片/音视频，并把单条超长文本/工具输出截断为首尾摘录；
 * - level 2：仅保留较近一半消息 + 更紧凑的单段截断，并在开头补一段省略说明。
 */
internal fun shrinkMessagesForOverflowSummary(
    messages: List<UIMessage>,
    level: Int,
): List<UIMessage> {
    if (level <= 0 || messages.isEmpty()) return messages
    val maxPartChars = if (level == 1) 2_000 else 1_000
    val base = if (level >= 2 && messages.size > 2) {
        val kept = messages.takeLast((messages.size / 2).coerceAtLeast(1))
        val omittedCount = messages.size - kept.size
        listOf(
            UIMessage.user("[Earlier $omittedCount message(s) were omitted before summarization due to context limit.]")
        ) + kept
    } else {
        messages
    }
    return base.map { msg ->
        msg.copy(
            parts = msg.parts.map { part ->
                when (part) {
                    is UIMessagePart.Text -> part.copy(text = capForSummary(part.text, maxPartChars))
                    is UIMessagePart.Reasoning -> part.copy(reasoning = capForSummary(part.reasoning, maxPartChars / 2))
                    is UIMessagePart.Image -> UIMessagePart.Text("[Image attachment omitted for compression]")
                    is UIMessagePart.Video -> UIMessagePart.Text("[Video attachment omitted for compression]")
                    is UIMessagePart.Audio -> UIMessagePart.Text("[Audio attachment omitted for compression]")
                    is UIMessagePart.Tool -> part.copy(
                        input = capForSummary(part.input, maxPartChars / 2),
                        output = part.output.map { out ->
                            when (out) {
                                is UIMessagePart.Text -> out.copy(text = capForSummary(out.text, maxPartChars))
                                is UIMessagePart.Image -> UIMessagePart.Text("[Tool image omitted for compression]")
                                else -> out
                            }
                        },
                    )
                    else -> part
                }
            }
        )
    }
}

private fun capForSummary(text: String, maxChars: Int): String {
    if (maxChars <= 0 || text.length <= maxChars) return text
    val head = (maxChars * 7 / 10).coerceAtLeast(1)
    val tail = (maxChars - head).coerceAtLeast(0)
    val omitted = text.length - maxChars
    return buildString {
        append(text, 0, head)
        append("\n...[omitted ")
        append(omitted)
        append(" chars for summary]...\n")
        if (tail > 0) {
            append(text, text.length - tail, text.length)
        }
    }
}

/**
 * 把对话历史压缩成摘要检查点。只负责生成摘要和写入检查点；
 * 什么时候压缩、占用任务槽、报告错误由 [ChatService] 决定。
 */
internal class ConversationCompressor(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val requestFactory: ChatRequestFactory,
    private val toolOutputStore: ToolOutputStore,
) {
    /**
     * 把上一个检查点之后、最近 [keepRecentMessages] 条之前的消息压缩成摘要检查点。
     * 只在占着任务槽的任务里调用：期间别的生成开始时会先取消它，提交时不用再检查是否在生成。
     */
    suspend fun insertCheckpoint(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        midTurn: Boolean = false,
    ) {
        val conversation = session.state.value
        val nodes = conversation.messageNodes
        val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        // 压缩范围是 (checkpointIndex, endIndex)，之后的节点原样保留
        val endIndex = nodes.size - keepRecentMessages.coerceAtLeast(0)
        // 上一个检查点之后没有可压缩的消息
        if (endIndex <= checkpointIndex + 1) {
            throw IllegalStateException(
                context.getString(
                    if (keepRecentMessages > 0) {
                        R.string.chat_page_compress_not_enough_messages
                    } else {
                        R.string.chat_page_compress_nothing_to_compress
                    }
                )
            )
        }
        // 未完成的工具调用没有结果，请求会被服务端拒绝；压到检查点之前也再不会执行。
        // 保留区里的不发给压缩请求，压缩后照常留在检查点之后，不用检查
        check(nodes.subList(checkpointIndex + 1, endIndex).none { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }) { context.getString(R.string.chat_page_compress_handle_pending_tools) }

        // 必须和对话用同一个模型、同一套请求组装，才能命中提示词缓存
        val turn = requestFactory.createContext(settingsStore.awaitLoaded(), conversation)
        val summary = requestFactory.generateCompressionSummary(
            turn = turn,
            messages = conversation.currentMessages.take(endIndex),
            compressPrompt = buildCompressPrompt(
                additionalPrompt = additionalPrompt,
                locale = Locale.getDefault().displayName,
                midTurn = midTurn,
            ),
            onRetry = { session.processingStatus.value = chatRetryStatus(context, it) },
        )

        // 压缩后原来的工具结果不在上下文里了，把仍可检索的大输出列在摘要后面，模型才知道还能取回
        val indexedSources = indexedSourcesForSummary(conversation.id)
        val checkpointText = listOfNotNull(summary, formatIndexedSourcesForSummary(indexedSources))
            .joinToString("\n\n")

        // 原消息原样保留，摘要插在压缩范围的最后一条消息之后。摘要生成期间对话可能已变化，
        // 因此按节点定位插入到最新状态。
        session.update { latest ->
            val updated = latest.insertContextCheckpoint(
                afterNodeId = nodes[endIndex - 1].id,
                summary = checkpointText,
            ) ?: throw IllegalStateException(
                context.getString(R.string.chat_page_compress_conversation_changed)
            )
            if (clearSuggestions) updated.copy(chatSuggestions = emptyList()) else updated
        }
        session.flush()
    }

    /**
     * 上游模型返回「上下文超限」后的自动压缩自愈：
     * 当常规摘要请求也因同样超限被拒时，按 [shrinkMessagesForOverflowSummary] 逐级瘦身重试，
     * 直到把历史历史压成摘要检查点并返回 true；无可压缩旧消息时返回 false（如单条消息本身就超限）。
     */
    suspend fun compressForContextOverflow(
        session: ConversationSession,
        turn: ChatTurnContext,
        keepRecentMessages: Int,
        midTurn: Boolean,
    ): Boolean {
        val conversation = session.state.value
        val nodes = conversation.messageNodes
        val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        val endIndex = nodes.size - keepRecentMessages.coerceAtLeast(0)
        if (endIndex <= checkpointIndex + 1) return false
        val hasPendingTools = nodes.subList(checkpointIndex + 1, endIndex).any { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }
        if (hasPendingTools) return false

        val rawMessages = conversation.currentMessages.take(endIndex)
        val prompt = buildCompressPrompt(
            additionalPrompt = "",
            locale = Locale.getDefault().displayName,
            midTurn = midTurn,
        )
        var summary: String? = null
        var lastOverflow: Throwable? = null
        for (level in 0..2) {
            val candidateMessages = shrinkMessagesForOverflowSummary(rawMessages, level)
            try {
                summary = requestFactory.generateCompressionSummary(
                    turn = turn,
                    messages = candidateMessages,
                    compressPrompt = prompt,
                    onRetry = { session.processingStatus.value = chatRetryStatus(context, it) },
                )
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isContextLengthExceededError(e) && level < 2) {
                    lastOverflow = e
                    Log.w(TAG, "Overflow compression level $level still exceeded context, shrinking further", e)
                    continue
                }
                throw e
            }
        }
        val finalSummary = summary ?: throw (lastOverflow ?: IllegalStateException("Overflow compression failed"))
        val indexedSources = indexedSourcesForSummary(conversation.id)
        val checkpointText = listOfNotNull(finalSummary, formatIndexedSourcesForSummary(indexedSources))
            .joinToString("\n\n")

        session.update { latest ->
            latest.insertContextCheckpoint(
                afterNodeId = nodes[endIndex - 1].id,
                summary = checkpointText,
            ) ?: latest
        }
        session.flush()
        return true
    }

    private suspend fun indexedSourcesForSummary(conversationId: Uuid): List<ToolOutputSource> {
        if (!settingsStore.settingsFlow.value.toolHarnessConfig.contextIndex) return emptyList()
        return try {
            toolOutputStore.sources(conversationId.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list indexed sources for compression summary", e)
            emptyList()
        }
    }
}
