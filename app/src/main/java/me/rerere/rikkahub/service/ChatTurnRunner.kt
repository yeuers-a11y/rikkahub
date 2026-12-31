package me.rerere.rikkahub.service

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.isContextLengthExceededError
import me.rerere.ai.agent.isFallbackEligibleError
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.appendAssistantErrorFeedback
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.withoutUnresumableToolCalls
import kotlin.uuid.Uuid

private const val TAG = "ChatTurnRunner"

/**
 * 跑一轮回复：请求模型、执行工具、中途压缩、失败时写错误反馈。
 * 什么时候开一轮、占用任务槽、处理收件箱由 [ChatService] 决定。
 */
internal class ChatTurnRunner(
    private val context: Application,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val requestFactory: ChatRequestFactory,
    private val mcpManager: McpManager,
    private val compressor: ConversationCompressor,
    private val activeTurns: ActiveTurns,
    private val reportError: (error: Throwable, conversationId: Uuid, title: String) -> Unit,
    /** 一轮正常结束（不是等审批）后调用：生成标题与建议 */
    private val onTurnCompleted: (session: ConversationSession, turn: ChatTurnContext) -> Unit,
) {
    private fun addError(error: Throwable, conversationId: Uuid, title: String) =
        reportError(error, conversationId, title)

    /** 一次 agent 运行发给模型的消息，和回复要写进的节点 */
    private class ReplyTarget(val history: List<UIMessage>, val nodeId: Uuid) {
        /** 接着已有的助手消息写时是它的 id，新开回复时为空 */
        val continuedMessageId: Uuid? get() = history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id
    }

    private fun replyTargetOf(conversation: Conversation, regenerateNodeId: Uuid?): ReplyTarget {
        val nodes = conversation.messageNodes
        val history = if (regenerateNodeId != null) {
            val index = nodes.indexOfFirst { it.id == regenerateNodeId }
            check(index != -1) { "Message node $regenerateNodeId not found" }
            conversation.currentMessages.take(index)
        } else {
            conversation.currentMessages
        }
        val nodeId = when {
            history.lastOrNull()?.role == MessageRole.ASSISTANT -> nodes[history.lastIndex].id
            regenerateNodeId != null -> regenerateNodeId
            else -> Uuid.random()
        }
        return ReplyTarget(history, nodeId)
    }

    /** 一轮生成的结果 */
    sealed interface TurnResult {
        data class Finished(val reason: AgentFinishReason) : TurnResult

        /** 重试后仍失败，已由助手消息直接向用户反馈错误详情（反馈文本不会再发给模型） */
        data object ErrorReported : TurnResult
    }

    /**
     * 生成一轮回复：请求模型、执行工具，直到模型不再调用工具、有工具需要审批或达到步数上限。
     *
     * 默认接着当前分支的末尾回复；[regenerateNodeId] 不为空时只发送这个节点之前的消息，回复作为它的新分支。
     * 发送的最后一条是助手消息时从它继续（比如审批之后），回复写回那条消息。
     * 开了自动压缩时，工具执行完发现上下文占用达到阈值就在这里压缩，之后的步骤写进检查点后面新的一条回复。
     * 重试后仍失败时由助手消息直接向用户反馈错误详情并返回 [TurnResult.ErrorReported]；取消时直接抛出。
     */
    suspend fun runTurn(session: ConversationSession, regenerateNodeId: Uuid? = null): TurnResult {
        val conversationId = session.id
        // 先清理上一轮状态；确定历史后，仅为真正的续写恢复消息 ID。
        session.replyMessageId.value = null
        // 生成开始前失败时通知只用来取消 Live Update，用不到发送者名称
        var senderName = ""
        var currentReplyNodeId: Uuid? = regenerateNodeId
        var currentModelId: Uuid? = null
        var stepRetries = 0
        var loopEntered = false
        try {
            val settings = settingsStore.awaitLoaded()
            // 清掉上一轮的建议；没法继续执行的工具调用发给模型会被拒绝，先去掉。
            // 重新生成时只清理要发给模型的节点，被重新生成的节点保持原样，旧回复留作分支
            val conversation = session.update { latest ->
                val untilNode = regenerateNodeId
                    ?.let { nodeId -> latest.messageNodes.indexOfFirst { it.id == nodeId } }
                    ?.takeIf { it != -1 }
                    ?: latest.messageNodes.size
                latest.copy(chatSuggestions = emptyList()).withoutUnresumableToolCalls(untilNode)
            }

            var target = replyTargetOf(conversation, regenerateNodeId)
            currentReplyNodeId = target.nodeId
            // 接着上一条助手消息写时就是它，否则等第一次输出。要在 createContext 之前换掉，
            // 它会挂起也可能失败，期间或失败后不能还指着上一轮的回复
            session.replyMessageId.value = target.continuedMessageId
            // 中途压缩与中途插话都会在当前末尾追加节点；重新生成较早的消息时后面还有别的节点，不中途插队或压缩
            val canCompress = regenerateNodeId == null || conversation.messageNodes.lastOrNull()?.id == regenerateNodeId
            val canSteer = canCompress

            // activeTurns 落盘包含 fsync，与工具/上下文构建并行执行，避免串行拉长首包等待
            var turn = coroutineScope {
                val recordActiveTurn = launch {
                    activeTurns.begin(conversation, target.nodeId, target.continuedMessageId)
                }
                val created = requestFactory.createContext(settings, conversation)
                recordActiveTurn.join()
                created
            }
            val fallbackCandidates = requestFactory.resolveFallbackChatModels(settings, turn.model)
            var fallbackIndex = 0
            var overflowRecoveryAttempted = false

            fun resolveSenderName(ctx: ChatTurnContext): String = if (ctx.assistant.useAssistantAvatar) {
                ctx.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                ctx.model.displayName
            }
            currentModelId = turn.model.id
            senderName = resolveSenderName(turn)
            warnIfToolsUnavailable(turn, conversationId)

            var finishReason: AgentFinishReason? = null
            // 上一段是压缩后新开的；摘要加系统提示词本身就超过阈值时再压也没用，这一轮不再压缩
            var afterCompression = false
            var compressionUseless = false
            loopEntered = true
            while (true) {
                val replyNodeId = target.nodeId
                currentReplyNodeId = replyNodeId
                val freshReply = afterCompression
                // 记录本轮最近一次干净的工具完成边界：若下一步模型请求因超限或上游宕机失败，
                // 恢复前可抹掉半截残余文本，但完整保留前面已经执行好的工具结果。
                var lastStableAssistantMessage: UIMessage? =
                    target.history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                var streamingMessageId: Uuid? = target.continuedMessageId

                val (request, hooks) = requestFactory.createAgent(
                    turn = turn,
                    messages = target.history,
                    processingStatus = session.processingStatus,
                    takePendingParts = session.inbox::takeNotices,
                    pauseAfterTools = pause@{ message ->
                        // 用户主动点击了「立即插话」：本批工具跑完立刻暂停，把插话消息写进对话后继续
                        if (canSteer && session.inbox.hasPendingSteer()) return@pause true
                        if (!canCompress || compressionUseless) return@pause false
                        // 同一条回复只试一次，压缩失败后接着它写时不再重试
                        if (message.id == session.autoCompressedReplyId) return@pause false
                        if (!reachesAutoCompressThreshold(turn.model, message.contextTokens())) return@pause false
                        if (freshReply && (message.stepCount ?: 0) <= 1) {
                            compressionUseless = true
                            return@pause false
                        }
                        true
                    },
                )
                finishReason = null
                val stepError = try {
                    val events = runAgent(request, hooks).flowOn(Dispatchers.IO)
                    events.withCheckpoints { saveTurnCheckpoint(session) }.collect { event ->
                        when (event) {
                            is AgentEvent.MessageUpdated -> {
                                // 生成过程中只有网络重试/降级的提示会留着，收到新内容说明恢复成功
                                session.processingStatus.value = null
                                session.update { it.upsertMessage(replyNodeId, event.message) }
                                session.replyMessageId.value = event.message.id
                                streamingMessageId = event.message.id
                                // 通知等边缘副作用由 ChatNotificationManager 消费；
                                // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                                appEventBus.tryEmit(
                                    AppEvent.ChatGenerationUpdate(conversationId, event.message, senderName)
                                )
                                if (event.message.endsWithExecutedTool()) {
                                    stepRetries = 0
                                    lastStableAssistantMessage = event.message
                                }
                            }

                            is AgentEvent.Retrying -> {
                                stepRetries = event.attempt.retry
                                logRetry(event.attempt)
                                session.processingStatus.value = chatRetryStatus(context, event.attempt)
                            }

                            is AgentEvent.Finished -> {
                                stepRetries = 0
                                Log.i(TAG, "runTurn: finished (${event.reason})")
                                finishReason = event.reason
                            }
                        }
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                }

                if (stepError != null) {
                    // 自愈路径 1：上下文超限 → 自动压缩旧历史后无感重发本步
                    if (isContextLengthExceededError(stepError) && canCompress && !overflowRecoveryAttempted) {
                        overflowRecoveryAttempted = true
                        restoreBeforeRecovery(session, replyNodeId, lastStableAssistantMessage, streamingMessageId)
                        val isMidTurn = lastStableAssistantMessage != null
                        val recovered = recoverFromContextOverflow(
                            session = session,
                            turn = turn,
                            keepRecentMessages = if (isMidTurn) 0 else 1,
                            midTurn = isMidTurn,
                        )
                        if (recovered) {
                            afterCompression = true
                            target = replyTargetOf(session.state.value, regenerateNodeId = null)
                            currentReplyNodeId = target.nodeId
                            session.replyMessageId.value = target.continuedMessageId
                            activeTurns.begin(session.state.value, target.nodeId, target.continuedMessageId)
                            continue
                        }
                    }

                    // 自愈路径 2：主模型在重试耗尽后仍不可用 → 静默切到后台下发的下一个备用模型
                    if (isFallbackEligibleError(stepError) && fallbackIndex < fallbackCandidates.size) {
                        val nextModel = fallbackCandidates[fallbackIndex++]
                        Log.w(
                            TAG,
                            "Model ${turn.model.displayName} failed (${stepError.message}), falling back to ${nextModel.displayName}",
                        )
                        restoreBeforeRecovery(session, replyNodeId, lastStableAssistantMessage, streamingMessageId)
                        turn = requestFactory.createContext(
                            settings = settings,
                            conversation = session.state.value,
                            modelOverride = nextModel,
                        )
                        currentModelId = turn.model.id
                        senderName = resolveSenderName(turn)
                        stepRetries = 0
                        session.processingStatus.value = "当前模型暂不可用，已切换备用模型（${nextModel.displayName}）重试…"
                        target = replyTargetOf(
                            session.state.value,
                            regenerateNodeId = regenerateNodeId.takeIf { lastStableAssistantMessage == null },
                        )
                        currentReplyNodeId = target.nodeId
                        session.replyMessageId.value = target.continuedMessageId
                        activeTurns.begin(session.state.value, target.nodeId, target.continuedMessageId)
                        continue
                    }

                    throw stepError
                }

                if (finishReason != AgentFinishReason.Paused) break

                // 优先消费「中途插话」：把用户补充指令作为真实用户消息追加到末尾，保留已跑出的工具结果与 REPL 状态
                val steeredMessages = if (canSteer) session.inbox.takeSteerMessages() else emptyList()
                if (steeredMessages.isNotEmpty()) {
                    applySteeredMessages(session, turn, steeredMessages)
                    afterCompression = false
                    target = replyTargetOf(session.state.value, regenerateNodeId = null)
                    currentReplyNodeId = target.nodeId
                    session.replyMessageId.value = target.continuedMessageId
                    activeTurns.begin(session.state.value, target.nodeId, target.continuedMessageId)
                    continue
                }

                afterCompression = compressMidTurn(session)
                // 压缩成功：检查点在末尾，新开一条回复；失败：接着刚才那条回复写
                target = replyTargetOf(session.state.value, regenerateNodeId = null)
                currentReplyNodeId = target.nodeId
                session.replyMessageId.value = target.continuedMessageId
                activeTurns.begin(session.state.value, target.nodeId, target.continuedMessageId)
            }

            withContext(NonCancellable) {
                session.processingStatus.value = null
                val finished = session.finishGeneration()
                // 生成结束：取消 Live Update 通知，后台时发送完成通知。
                // 停下来等用户批准工具时还没完成，另由 UserRequestNotifier 提醒
                val awaitingUser = finishReason is AgentFinishReason.AwaitingApproval
                appEventBus.emit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        contentPreview = if (awaitingUser) {
                            null
                        } else {
                            finished.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: ""
                        },
                    )
                )
            }

            val reason = checkNotNull(finishReason)
            // 等待审批时这一轮还没结束，标题和建议等审批之后再做
            if (reason !is AgentFinishReason.AwaitingApproval) {
                onTurnCompleted(session, turn)
            }
            return TurnResult.Finished(reason)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                session.processingStatus.value = null
                if (loopEntered) session.finishGeneration()
                appEventBus.emit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            }
            throw e
        } catch (e: InvalidMcpServerNamesException) {
            val detailError = IllegalStateException(
                context.getString(R.string.error_mcp_invalid_server_name, e.names.joinToString(", "))
            )
            deliverAssistantErrorFeedback(
                session = session,
                replyNodeId = currentReplyNodeId,
                modelId = currentModelId,
                senderName = senderName,
                error = detailError,
                retryCount = 0,
            )
            return TurnResult.ErrorReported
        } catch (e: Exception) {
            e.printStackTrace()
            Logging.log(TAG, "runTurn: $e")
            Logging.log(TAG, e.stackTraceToString())
            deliverAssistantErrorFeedback(
                session = session,
                replyNodeId = currentReplyNodeId,
                modelId = currentModelId,
                senderName = senderName,
                error = e,
                retryCount = stepRetries,
            )
            return TurnResult.ErrorReported
        } catch (e: OutOfMemoryError) {
            // 组装请求体时一次性分配上百 MB（多张大图的 base64）会 OOM。它不是 Exception，
            // 不接住就只会落到 AppScope 打日志，界面看不到任何错误 (#2365)。
            // 抛出后那块大分配已随栈展开释放，可以继续运行
            Log.e(TAG, "runTurn: out of memory", e)
            Logging.log(TAG, "runTurn: $e")
            deliverAssistantErrorFeedback(
                session = session,
                replyNodeId = currentReplyNodeId,
                modelId = currentModelId,
                senderName = senderName,
                error = IllegalStateException(
                    "Out of memory while building the request. The conversation likely contains too many " +
                        "or too large images; remove some of them or start a new conversation.",
                    e
                ),
                retryCount = stepRetries,
            )
            return TurnResult.ErrorReported
        } catch (e: Throwable) {
            // 其余 Error（StackOverflowError、NotImplementedError 等）也要收尾：
            // 否则会话停在「生成中」、本轮内容不落库、Live Update 通知也不会取消
            Log.e(TAG, "runTurn: unexpected error", e)
            Logging.log(TAG, "runTurn: $e")
            Logging.log(TAG, e.stackTraceToString())
            deliverAssistantErrorFeedback(
                session = session,
                replyNodeId = currentReplyNodeId,
                modelId = currentModelId,
                senderName = senderName,
                error = IllegalStateException("${e.javaClass.simpleName}: ${e.message.orEmpty()}".trimEnd(' ', ':'), e),
                retryCount = stepRetries,
            )
            return TurnResult.ErrorReported
        } finally {
            activeTurns.end(conversationId)
        }
    }

    /**
     * 当生成在自动重试后仍然失败时，由助手直接输出错误反馈消息，而不是中断并弹出"消息生成失败"提示。
     */
    private suspend fun deliverAssistantErrorFeedback(
        session: ConversationSession,
        replyNodeId: Uuid?,
        modelId: Uuid?,
        senderName: String,
        error: Throwable,
        retryCount: Int,
    ) {
        withContext(NonCancellable) {
            session.processingStatus.value = null
            if (session.inbox.state.value.messages.isNotEmpty()) {
                session.inbox.pause()
            }
            val detail = formatChatErrorDetail(context, error)
            val feedbackText = if (retryCount > 0) {
                context.getString(R.string.chat_generation_feedback_retried, retryCount, detail)
            } else {
                context.getString(R.string.chat_generation_feedback_failed, detail)
            }
            if (!session.isInitialized) {
                appEventBus.emit(AppEvent.ChatGenerationEnded(session.id, senderName, null))
                return@withContext
            }
            val targetNodeId = replyNodeId ?: Uuid.random()
            val targetMessageId = session.replyMessageId.value
            var feedbackMessage: UIMessage? = null
            session.update { latest ->
                val (updated, message) = latest.appendAssistantErrorFeedback(
                    replyNodeId = targetNodeId,
                    targetMessageId = targetMessageId,
                    modelId = modelId,
                    errorFeedback = feedbackText,
                    toolFailureReason = detail,
                )
                feedbackMessage = message
                updated
            }
            feedbackMessage?.let { session.replyMessageId.value = it.id }
            val finished = session.finishGeneration()
            appEventBus.emit(
                AppEvent.ChatGenerationEnded(
                    conversationId = session.id,
                    senderName = senderName,
                    contentPreview = finished.currentMessages.lastOrNull()
                        ?.toText()?.take(50)?.trim() ?: "",
                )
            )
        }
    }

    // 中途落库只是多一层保险，失败了不影响这一轮继续，结束时还会再存一次
    private suspend fun saveTurnCheckpoint(session: ConversationSession) {
        try {
            session.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save turn checkpoint for ${session.id}", e)
        }
    }

    // 模型不支持工具调用时，搜索和 MCP 工具都不会生效，提醒一下
    private fun warnIfToolsUnavailable(turn: ChatTurnContext, conversationId: Uuid) {
        if (ModelAbility.TOOL in turn.model.abilities) return
        if (shouldUseExternalWebSearch(turn.assistant, turn.model) ||
            mcpManager.getAllAvailableTools(turn.assistant).isNotEmpty()
        ) {
            addError(
                IllegalStateException(context.getString(R.string.tools_warning)),
                conversationId,
                title = context.getString(R.string.error_title_tool_unavailable)
            )
        }
    }

    private fun logRetry(attempt: RetryAttempt) {
        val next = if (attempt.waitingForNetwork) {
            "waiting for the network"
        } else {
            "retrying in ${attempt.delay} (${attempt.retry}/${attempt.maxRetries})"
        }
        Log.w(TAG, "Provider request failed, $next", attempt.cause)
    }

    fun reachesAutoCompressThreshold(model: Model, contextTokens: Int?): Boolean {
        val settings = settingsStore.settingsFlow.value
        if (!settings.enableAutoCompress || contextTokens == null || model.contextLength <= 0) return false
        return contextTokens >= model.contextLength * settings.autoCompressThreshold
    }

    /**
     * 一轮回复的中途压缩上下文：这时回复里的工具都已经执行完，把到它为止的全部消息压成检查点。
     * 在生成任务里直接做，任务槽和前台服务一直占着，停止生成同样能取消。
     *
     * @return 是否压缩成功；失败时报告错误，这一轮照常继续
     */
    /**
     * 恢复或降级重试前，回滚失败那一步产生的半截流式内容：
     * - 若之前步骤已经完成过工具调用，保留到最后一个已执行工具的干净快照；
     * - 否则移除本次失败才新建的残缺助手消息，让重试/备用模型干净重写。
     */
    private fun restoreBeforeRecovery(
        session: ConversationSession,
        replyNodeId: Uuid,
        lastStableAssistantMessage: UIMessage?,
        streamingMessageId: Uuid?,
    ) {
        if (lastStableAssistantMessage != null) {
            session.update { it.upsertMessage(replyNodeId, lastStableAssistantMessage) }
            session.replyMessageId.value = lastStableAssistantMessage.id
        } else if (streamingMessageId != null) {
            session.update { it.deleteMessage(streamingMessageId) ?: it }
            session.replyMessageId.value = null
        }
    }

    /**
     * 把用户中途点击「插话」的消息落成真实 USER 节点：
     * 先收尾前一段已完成工具的助手消息，再追加待发通知和插话消息并落库，下一轮直接接着对话上下文继续。
     */
    private suspend fun applySteeredMessages(
        session: ConversationSession,
        turn: ChatTurnContext,
        steeredMessages: List<QueuedMessage>,
    ) {
        session.finishGeneration()
        val notices = session.inbox.takeNotices()
        val noticeNodes = listOfNotNull(
            notices.takeIf { it.isNotEmpty() }?.let {
                UIMessage(role = MessageRole.USER, parts = it).toMessageNode()
            }
        )
        val userNodes = steeredMessages.map { queued ->
            val processed = queued.parts.replaceUserRegexes(turn.assistant)
            UIMessage(role = MessageRole.USER, parts = processed).toMessageNode()
        }
        session.update { latest ->
            latest.copy(messageNodes = latest.messageNodes + noticeNodes + userNodes)
        }
        session.flush()
    }

    /**
     * 上下文超限报错后的自动压缩自愈：把旧历史压缩为检查点后继续本轮。
     */
    private suspend fun recoverFromContextOverflow(
        session: ConversationSession,
        turn: ChatTurnContext,
        keepRecentMessages: Int,
        midTurn: Boolean,
    ): Boolean {
        session.finishGeneration()
        session.setActivity(SessionActivity.Compressing)
        session.processingStatus.value = "上下文超出上限，正在自动压缩历史…"
        return try {
            compressor.compressForContextOverflow(
                session = session,
                turn = turn,
                keepRecentMessages = keepRecentMessages,
                midTurn = midTurn,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Context overflow auto-compression failed", e)
            false
        } finally {
            session.processingStatus.value = null
            if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
        }
    }

    private suspend fun compressMidTurn(session: ConversationSession): Boolean {
        val reply = session.state.value.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        session.autoCompressedReplyId = reply?.id
        // 压缩前把已经生成的内容存下来
        session.finishGeneration()
        session.setActivity(SessionActivity.Compressing)
        session.processingStatus.value = context.getString(R.string.chat_page_compressing)
        return try {
            compressor.insertCheckpoint(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                clearSuggestions = false,
                midTurn = true,
            )
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Mid-turn compression failed", e)
            addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
            false
        } finally {
            session.processingStatus.value = null
            // 被取消时任务槽可能已经换成别的任务，不能改它的状态
            if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
        }
    }
}

// 一批工具按顺序执行，最后一个有了结果就是都执行完了；模型开始回复后末尾是新内容，不再成立
private fun UIMessage.endsWithExecutedTool(): Boolean =
    (parts.lastOrNull() as? UIMessagePart.Tool)?.isExecuted == true
