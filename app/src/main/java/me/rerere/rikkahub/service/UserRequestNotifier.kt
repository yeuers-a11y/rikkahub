package me.rerere.rikkahub.service

import android.app.Application
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.USER_REQUEST_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.appIntent
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.mcp.ELICITATION_TIMEOUT
import me.rerere.rikkahub.data.ai.mcp.McpElicitation
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.CodeModeApprovalCoordinator
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import kotlin.uuid.Uuid

/**
 * 回复停下来等用户处理（批准工具、回答问题、给 MCP Server 补充信息），而用户此刻在应用里看不到时，发通知提醒。
 * 能直接决定的带「批准 / 拒绝」按钮，处理完自动收回。
 */
class UserRequestNotifier(
    private val context: Application,
    private val conversationRepo: ConversationRepository,
    presence: ChatPresence,
    mcpManager: McpManager,
    appScope: AppScope,
) {
    // 停在审批或提问上的会话；上次运行时停下的，要等打开会话才知道
    private val stoppedTurns = MutableStateFlow<Map<Uuid, UserRequest>>(emptyMap())

    private val alerts = UserRequestAlerts(show = ::show, cancel = ::cancel)

    init {
        @OptIn(FlowPreview::class)
        appScope.launch(Dispatchers.Default) {
            combine(
                stoppedTurns,
                CodeModeApprovalCoordinator.global.pendingByConversation,
                mcpManager.pendingElicitations,
                presence.visibleConversations,
                presence.isForeground,
            ) { stopped, scripts, elicitations, visibleConversations, isForeground ->
                val pending = stopped.values +
                    scripts.values.map { it.toUserRequest() } +
                    elicitations.map { UserRequest.Elicitation(it) }
                // MCP Server 的提问在任何页面都会弹出来，其余的要打开那个会话才看得到
                val isVisible = { request: UserRequest ->
                    request.conversationId?.let { it in visibleConversations } ?: isForeground
                }
                pending to isVisible
            }
                // 切换页面、界面重建时会话会短暂地离开屏幕，等稳定下来再决定
                .debounce(PRESENCE_SETTLE_DELAY)
                .collect { (pending, isVisible) -> alerts.update(pending, isVisible) }
        }
        appScope.launch(Dispatchers.Default) {
            // 上次运行时发出的通知不在 alerts 里，打开会话就收回
            presence.openedConversations.collect { opened -> opened.forEach { cancel(it.toString()) } }
        }
    }

    /** 会话打开或落库后调用：它可能停在了审批或提问上，也可能已经处理完 */
    fun onConversationChanged(conversation: Conversation) {
        val request = conversation.pendingUserRequest()
        stoppedTurns.update { if (request != null) it + (conversation.id to request) else it - conversation.id }
    }

    fun onConversationDeleted(conversationId: Uuid) {
        stoppedTurns.update { it - conversationId }
        cancel(conversationId.toString())
    }

    private fun cancel(tag: String) = context.cancelNotification(USER_REQUEST_NOTIFICATION_ID, tag)

    private suspend fun show(request: UserRequest, silent: Boolean) {
        val conversationId = request.conversationId
        val conversationTitle = conversationId?.let { conversationRepo.getConversationTitle(it) }
        context.sendNotification(
            channelId = USER_REQUEST_NOTIFICATION_CHANNEL_ID,
            notificationId = USER_REQUEST_NOTIFICATION_ID,
            tag = request.tag,
        ) {
            subText = conversationTitle?.takeIf { it.isNotBlank() }
            useBigTextStyle = true
            useDefaults = true
            this.silent = silent
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = PendingIntent.getActivity(
                context,
                conversationId.hashCode(),
                conversationId?.let { conversationIntent(context, it.toString()) } ?: appIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            when (request) {
                is UserRequest.Approval -> {
                    val others = if (request.others > 0) " (+${request.others})" else ""
                    title = context.getString(R.string.notification_request_approval) + others
                    // 收起时只看得到第一行，要让人知道批准的是什么
                    content = listOf(request.toolName, request.detail).filter { it.isNotBlank() }.joinToString(" · ")
                    actions = listOf(
                        UserRequestActionReceiver.action(context, request, approved = false),
                        UserRequestActionReceiver.action(context, request, approved = true),
                    )
                }

                is UserRequest.Question -> {
                    title = context.getString(R.string.notification_request_answer)
                    content = request.text
                }

                is UserRequest.Elicitation -> {
                    val titleRes = when (request.elicitation.mode) {
                        is McpElicitation.Mode.Form -> R.string.mcp_elicitation_title
                        is McpElicitation.Mode.Url -> R.string.mcp_elicitation_url_title
                    }
                    title = context.getString(titleRes, request.elicitation.serverName)
                    content = request.elicitation.message
                    timeoutAfterMillis = ELICITATION_TIMEOUT.inWholeMilliseconds
                }
            }
        }
    }
}

internal const val USER_REQUEST_NOTIFICATION_ID = 3
