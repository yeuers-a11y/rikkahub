package me.rerere.rikkahub.service

import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ActiveTurnsTest {
    @get:Rule
    val folder = TemporaryFolder()

    // 应用每启动一次新建一个
    private fun launchApp() = ActiveTurns(folder.root)

    @Test
    fun `only turns cut off in an earlier run are interrupted`() = runTest {
        val interrupted = conversationOf(UIMessage.user("hi").toMessageNode())
        val finished = conversationOf(UIMessage.user("hi").toMessageNode())
        launchApp().apply {
            begin(interrupted, Uuid.random(), continuedMessageId = null)
            begin(finished, Uuid.random(), continuedMessageId = null)
            end(finished.id)
        }

        val app = launchApp()
        // 重新打开后马上又发了一条，这次的还在生成
        val generating = conversationOf(UIMessage.user("hi").toMessageNode())
        app.begin(generating, Uuid.random(), continuedMessageId = null)

        assertEquals(listOf(interrupted.id), app.takeInterrupted().map { it.conversationId })
        assertTrue(app.takeInterrupted().isEmpty())
        assertEquals(listOf(generating.id), launchApp().takeInterrupted().map { it.conversationId })
    }

    @Test
    fun `finds the message written by the interrupted turn`() = runTest {
        val oldBranch = UIMessage.assistant("旧回复")
        val node = oldBranch.toMessageNode()
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode(), node)
        launchApp().begin(conversation, node.id, continuedMessageId = null)
        val turn = launchApp().takeInterrupted().single()

        // 重新生成时应用被杀：新分支还没存下来
        assertNull(turn.replyMessageIdIn(conversation))
        // 已经存过一部分
        val newBranch = UIMessage.assistant("新回复的一半")
        assertEquals(newBranch.id, turn.replyMessageIdIn(conversation.upsertMessage(node.id, newBranch)))
    }

    @Test
    fun `continued reply is found by its own id`() = runTest {
        val reply = UIMessage.assistant("等审批")
        val node = reply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode(), node)
        launchApp().begin(conversation, node.id, continuedMessageId = reply.id)

        assertEquals(reply.id, launchApp().takeInterrupted().single().replyMessageIdIn(conversation))
    }

    private fun conversationOf(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())
}
