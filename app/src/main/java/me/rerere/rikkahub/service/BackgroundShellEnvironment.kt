package me.rerere.rikkahub.service

import android.content.Context
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBackgroundCommand
import kotlin.uuid.Uuid

/** [BackgroundShellManager] 对工作区、会话和系统服务的依赖，测试里换成假的 */
internal interface BackgroundShellEnvironment {
    /** 启动命令；抛异常时命令可能启动了也可能没有 */
    suspend fun start(workspaceId: String, command: String, cwd: String, taskId: String): WorkspaceBackgroundCommand

    /**
     * 用工作区当前的配置接上命令，不访问网络。
     * 命令随应用进程一起结束，或者工作区已经不存在时返回 null
     */
    suspend fun attach(workspaceId: String, taskId: String): WorkspaceBackgroundCommand?

    suspend fun conversationExists(conversationId: Uuid): Boolean

    /** 让应用进程留在前台，直到同一个任务 [releaseForeground] */
    fun acquireForeground(taskId: String, conversationId: Uuid)

    fun releaseForeground(taskId: String)

    /** 结束通知的标题，只给界面看，按发出时的语言写入 */
    fun noticeTitle(task: BackgroundShellTask, commandPreview: String): String
}

internal class AndroidBackgroundShellEnvironment(
    private val context: Context,
    private val workspaceRepository: WorkspaceRepository,
    private val conversationRepository: ConversationRepository,
) : BackgroundShellEnvironment {
    override suspend fun start(workspaceId: String, command: String, cwd: String, taskId: String) =
        workspaceRepository.startBackgroundCommand(workspaceId, command, cwd, taskId)

    override suspend fun attach(workspaceId: String, taskId: String) =
        workspaceRepository.attachBackgroundCommand(workspaceId, taskId)

    override suspend fun conversationExists(conversationId: Uuid) =
        conversationRepository.existsConversationById(conversationId)

    override fun acquireForeground(taskId: String, conversationId: Uuid) {
        BackgroundShellForegroundService.acquire(context, taskId, conversationId)
    }

    override fun releaseForeground(taskId: String) = BackgroundShellForegroundService.release(context, taskId)

    override fun noticeTitle(task: BackgroundShellTask, commandPreview: String): String = when {
        task.status == BackgroundShellStatus.KILLED ->
            context.getString(R.string.background_shell_notice_stopped, commandPreview)

        task.exitCode == null -> context.getString(R.string.background_shell_notice_lost, commandPreview)
        else -> context.getString(R.string.background_shell_notice_exited, task.exitCode, commandPreview)
    }
}
