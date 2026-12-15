package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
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
