package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.model.Conversation
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ActiveTurns"

/** 一条还在生成的回复 */
@Serializable
internal data class ActiveTurn(
    val conversationId: Uuid,
    /** 写下这条记录的是哪一次应用运行 */
    val processId: Uuid,
    /** 回复写进的节点 */
    val replyNodeId: Uuid,
    /** 接着已有的助手消息写时是它的 id */
    val continuedMessageId: Uuid?,
    /** 开始时这个节点上已有的分支，重新生成时才有 */
    val otherBranches: Set<Uuid>,
) {
    /** [conversation] 里由这一轮写的那条消息，还没有内容存下来时为 null */
    fun replyMessageIdIn(conversation: Conversation): Uuid? =
        continuedMessageId ?: conversation.messageNodes.find { it.id == replyNodeId }
            ?.messages?.map { it.id }?.find { it !in otherBranches }
}

/**
 * 正在生成的回复，每个会话一条，生成结束就删掉。
 * 应用启动时还留着的，就是上次运行时没生成完、应用就被杀了的那些。
 *
 * 记录只用来在重新打开后提示用户，读写失败不影响生成。
 */
internal class ActiveTurns(dir: File) {
    private val records = JsonRecords(dir, ActiveTurn.serializer()) { it.conversationId.toString() }
    private val processId = Uuid.random()

    suspend fun begin(conversation: Conversation, replyNodeId: Uuid, continuedMessageId: Uuid?) {
        val turn = ActiveTurn(
            conversationId = conversation.id,
            processId = processId,
            replyNodeId = replyNodeId,
            continuedMessageId = continuedMessageId,
            otherBranches = conversation.messageNodes.find { it.id == replyNodeId }
                ?.messages?.mapTo(HashSet()) { it.id }.orEmpty(),
        )
        withContext(Dispatchers.IO) {
            synchronized(this@ActiveTurns) {
                runCatching { records.save(turn) }.onFailure { Log.w(TAG, "Failed to save ${conversation.id}", it) }
            }
        }
    }

    suspend fun end(conversationId: Uuid) = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(this@ActiveTurns) { records.delete(conversationId.toString()) }
    }

    /** 取出上次运行时中断的回复，每条只取一次：处理它们时万一又崩溃，也不会每次启动都崩 */
    suspend fun takeInterrupted(): List<ActiveTurn> = withContext(Dispatchers.IO) {
        synchronized(this@ActiveTurns) {
            records.load().filter { it.processId != processId }.onEach { records.delete(it.conversationId.toString()) }
        }
    }
}
