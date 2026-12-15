package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.CodeModeApprovalCoordinator
import me.rerere.rikkahub.data.ai.tools.CodeModeApprovalDecision
import me.rerere.rikkahub.utils.cancelNotification
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.uuid.Uuid

/**
 * 通知上的「批准 / 拒绝」按钮。
 * 应用在后台久了进程会被系统回收，这时点按钮会重新拉起进程，从数据库里的会话接着往下走。
 */
class UserRequestActionReceiver : BroadcastReceiver(), KoinComponent {
    private val chatService: ChatService by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)?.let(Uuid::parseOrNull) ?: return
        val approved = intent.getBooleanExtra(EXTRA_APPROVED, false)

        // 加载会话要一会儿，先收回通知，免得看着像没点上
        context.cancelNotification(USER_REQUEST_NOTIFICATION_ID, tag = conversationId.toString())
        if (intent.getBooleanExtra(EXTRA_FROM_SCRIPT, false)) {
            // 进程被回收过的话脚本已经不在了，这里什么也不会发生
            CodeModeApprovalCoordinator.global.respond(
                approvalId = requestId,
                decision = if (approved) CodeModeApprovalDecision.ALLOW_FOR_SCRIPT else CodeModeApprovalDecision.DENY,
            )
        } else {
            chatService.handleToolApproval(conversationId, requestId, approved)
        }
    }

    internal companion object {
        private const val EXTRA_REQUEST_ID = "request_id"
        private const val EXTRA_CONVERSATION_ID = "conversation_id"
        private const val EXTRA_FROM_SCRIPT = "from_script"
        private const val EXTRA_APPROVED = "approved"

        fun action(context: Context, request: UserRequest.Approval, approved: Boolean): NotificationCompat.Action {
            val intent = Intent(context, UserRequestActionReceiver::class.java).apply {
                // 系统比较两个 PendingIntent 时不看 extra，每个请求、每种决定用不同的 data 区分开
                data = Uri.fromParts("user-request", "${request.conversationId}/${request.id}", approved.toString())
                putExtra(EXTRA_REQUEST_ID, request.id)
                putExtra(EXTRA_CONVERSATION_ID, request.conversationId.toString())
                putExtra(EXTRA_FROM_SCRIPT, request.fromScript)
                putExtra(EXTRA_APPROVED, approved)
            }
            val label = if (approved) R.string.chat_message_tool_approve else R.string.chat_message_tool_deny
            return NotificationCompat.Action(
                0,
                context.getString(label),
                PendingIntent.getBroadcast(
                    context,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
    }
}
