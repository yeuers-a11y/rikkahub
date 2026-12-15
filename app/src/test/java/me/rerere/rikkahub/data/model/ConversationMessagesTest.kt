package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant
import kotlin.uuid.Uuid

class ConversationMessagesTest {
    @Test
    fun `deleting the only message of a node removes the node`() {
        val user = UIMessage.user("hi")
        val reply = UIMessage.assistant("hello")
        val conversation = conversationOf(user.toMessageNode(), reply.toMessageNode())

        val updated = conversation.deleteMessage(reply.id)!!

        assertEquals(listOf(user.id), updated.currentMessages.map { it.id })
    }

    @Test
    fun `deleting the selected last branch selects the previous one`() {
        val first = UIMessage.assistant("first")
        val second = UIMessage.assistant("second")
        val conversation = conversationOf(MessageNode(messages = listOf(first, second), selectIndex = 1))

        val updated = conversation.deleteMessage(second.id)!!

        assertEquals(listOf(first.id), updated.currentMessages.map { it.id })
    }

    @Test
    fun `deleting a missing message returns null`() {
        assertNull(conversationOf(UIMessage.user("hi").toMessageNode()).deleteMessage(Uuid.random()))
    }

    @Test
    fun `editing a message adds a branch that keeps its model`() {
        val modelId = Uuid.random()
        val reply = UIMessage.assistant("old").copy(modelId = modelId)
        val conversation = conversationOf(reply.toMessageNode())

        val node = conversation.editMessage(reply.id, listOf(UIMessagePart.Text("new"))).messageNodes.single()

        assertEquals(2, node.messages.size)
        assertEquals(1, node.selectIndex)
        assertNotEquals(reply.id, node.currentMessage.id)
        assertEquals("new", node.currentMessage.toText())
        assertEquals(MessageRole.ASSISTANT, node.currentMessage.role)
        assertEquals(modelId, node.currentMessage.modelId)
    }

    @Test
    fun `editing a checkpoint rewrites it in place`() {
        val checkpoint = UIMessage.user("summary").copy(isContextCheckpoint = true)
        val conversation = conversationOf(checkpoint.toMessageNode())

        val node = conversation.editMessage(checkpoint.id, listOf(UIMessagePart.Text("edited"))).messageNodes.single()

        assertEquals(listOf(checkpoint.id), node.messages.map { it.id })
        assertTrue(node.currentMessage.isContextCheckpoint)
        assertEquals("edited", node.currentMessage.toText())
    }

    @Test
    fun `translation is set on the matching message without switching branches`() {
        val first = UIMessage.assistant("first")
        val second = UIMessage.assistant("second")
        val conversation = conversationOf(MessageNode(messages = listOf(first, second), selectIndex = 1))

        val node = conversation.withTranslation(first.id, "翻译").messageNodes.single()

        assertEquals(1, node.selectIndex)
        assertEquals("翻译", node.messages[0].translation)
        assertNull(node.messages[1].translation)
    }

    @Test
    fun `approval is recorded on the pending tool`() {
        val reply = toolReply(ToolApprovalState.Pending)
        val toolCallId = reply.getTools().single().toolCallId
        val conversation = conversationOf(reply.toMessageNode())

        val updated = conversation.withToolApproval(toolCallId, ToolApprovalState.Approved)!!

        assertEquals(ToolApprovalState.Approved, updated.currentMessages.single().getTools().single().approvalState)
    }

    @Test
    fun `approval for a tool that is no longer pending is ignored`() {
        val reply = toolReply(ToolApprovalState.Approved)
        val toolCallId = reply.getTools().single().toolCallId
        val conversation = conversationOf(reply.toMessageNode())

        assertNull(conversation.withToolApproval(toolCallId, ToolApprovalState.Denied("no")))
    }

    @Test
    fun `approval for a tool on an unselected branch is ignored`() {
        val pending = toolReply(ToolApprovalState.Pending)
        val toolCallId = pending.getTools().single().toolCallId
        val conversation = conversationOf(
            MessageNode(messages = listOf(pending, UIMessage.assistant("other")), selectIndex = 1)
        )

        assertNull(conversation.withToolApproval(toolCallId, ToolApprovalState.Approved))
    }

    @Test
    fun `interrupted tools on the last message get a cancelled result`() {
        val conversation = conversationOf(
            UIMessage.user("run it").toMessageNode(),
            toolReply(ToolApprovalState.Approved).toMessageNode(),
        )

        val tool = conversation.cancelInterruptedTools()!!.currentMessages.last().getTools().single()

        assertTrue(tool.isExecuted)
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("cancelled"))
    }

    @Test
    fun `nothing to cancel returns null`() {
        val conversation =
            conversationOf(UIMessage.user("hi").toMessageNode(), UIMessage.assistant("done").toMessageNode())

        assertNull(conversation.cancelInterruptedTools())
        assertNull(Conversation.ofId(Uuid.random()).cancelInterruptedTools())
    }

    @Test
    fun `appendAssistantErrorFeedback creates assistant reply when no partial message exists`() {
        val conversation = conversationOf(UIMessage.user("发文件给我").toMessageNode())
        val replyNodeId = Uuid.random()
        val modelId = Uuid.random()

        val (updated, feedbackMessage) = conversation.appendAssistantErrorFeedback(
            replyNodeId = replyNodeId,
            targetMessageId = null,
            modelId = modelId,
            errorFeedback = "抱歉，已自动重试 2 次仍未成功。",
            toolFailureReason = "HTTP 502",
        )

        assertEquals(2, updated.messageNodes.size)
        assertEquals(replyNodeId, updated.messageNodes.last().id)
        assertEquals(MessageRole.ASSISTANT, feedbackMessage.role)
        assertEquals(modelId, feedbackMessage.modelId)
        assertEquals("抱歉，已自动重试 2 次仍未成功。", feedbackMessage.toText())
    }

    @Test
    fun `appendAssistantErrorFeedback marks pending tools as failed instead of cancelled by user`() {
        val partialReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("正在为你发送文件"),
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "workspace_send_file",
                    input = """{"path":"/workspace/report.pdf"}""",
                ),
            ),
        )
        val replyNode = partialReply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("发文件给我").toMessageNode(), replyNode)

        val (updated, feedbackMessage) = conversation.appendAssistantErrorFeedback(
            replyNodeId = replyNode.id,
            targetMessageId = partialReply.id,
            modelId = null,
            errorFeedback = "抱歉，本次回复未能完成。",
            toolFailureReason = "HTTP 503: Service Unavailable",
        )

        assertEquals(2, updated.messageNodes.size)
        assertEquals(1, updated.messageNodes.last().messages.size)
        val tool = feedbackMessage.getTools().single()
        assertTrue(tool.isExecuted)
        val toolOutput = (tool.output.single() as UIMessagePart.Text).text
        assertTrue(toolOutput.contains(""""status":"failed""""))
        assertTrue(toolOutput.contains("HTTP 503"))
        assertTrue(!toolOutput.contains("cancelled by user"))
        assertTrue(feedbackMessage.toText().contains("正在为你发送文件"))
        assertTrue(feedbackMessage.toText().contains("抱歉，本次回复未能完成。"))
    }

    @Test
    fun `appendAssistantErrorFeedback adds a new branch when regenerating an existing assistant node`() {
        val previousReply = UIMessage.assistant("旧回复")
        val replyNode = previousReply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode(), replyNode)

        val (updated, feedbackMessage) = conversation.appendAssistantErrorFeedback(
            replyNodeId = replyNode.id,
            targetMessageId = null,
            modelId = null,
            errorFeedback = "重试失败反馈",
            toolFailureReason = "timeout",
        )

        val updatedNode = updated.messageNodes.last()
        assertEquals(2, updatedNode.messages.size)
        assertEquals(1, updatedNode.selectIndex)
        assertEquals(previousReply.id, updatedNode.messages[0].id)
        assertEquals(feedbackMessage.id, updatedNode.currentMessage.id)
    }

    @Test
    fun `error feedback is kept as its own part instead of merged into model text`() {
        val partialReply = UIMessage.assistant("半截回答")
        val replyNode = partialReply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode(), replyNode)

        val (_, feedbackMessage) = conversation.appendAssistantErrorFeedback(
            replyNodeId = replyNode.id,
            targetMessageId = partialReply.id,
            modelId = null,
            errorFeedback = "生成失败：网络超时",
            toolFailureReason = "timeout",
        )

        val texts = feedbackMessage.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(listOf("半截回答", "生成失败：网络超时"), texts.map { it.text })
        assertTrue(!texts[0].isErrorFeedback())
        assertTrue(texts[1].isErrorFeedback())
    }

    @Test
    fun `error feedback is stripped from messages sent to the model`() {
        val user = UIMessage.user("hi")
        val conversation = conversationOf(user.toMessageNode())
        val partial = UIMessage.assistant("半截回答")
        val withPartial = conversation.copy(messageNodes = conversation.messageNodes + partial.toMessageNode())

        val (afterPartial, _) = withPartial.appendAssistantErrorFeedback(
            replyNodeId = withPartial.messageNodes.last().id,
            targetMessageId = partial.id,
            modelId = null,
            errorFeedback = "生成失败",
            toolFailureReason = "x",
        )
        val (afterOnlyFeedback, _) = afterPartial.copy(
            messageNodes = afterPartial.messageNodes + UIMessage.user("again").toMessageNode()
        ).appendAssistantErrorFeedback(
            replyNodeId = Uuid.random(),
            targetMessageId = null,
            modelId = null,
            errorFeedback = "又失败了",
            toolFailureReason = "x",
        )

        val sent = afterOnlyFeedback.currentMessages.withoutErrorFeedback()

        assertEquals(listOf("hi", "半截回答", "again"), sent.map { it.toText() })
        assertTrue(sent.none { message -> message.parts.any { it.isErrorFeedback() } })
    }

    @Test
    fun `continuing after an error resumes after the last executed tool`() {
        val done = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            input = """{"command":"make"}""",
            output = listOf(UIMessagePart.Text("ok")),
        )
        val halfStreamed = UIMessagePart.Tool(
            toolCallId = "call-2",
            toolName = "workspace_shell",
            input = """{"command":"mak""",
        )
        val partialReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("先编译"), done, UIMessagePart.Text("编译通过，接下来"), halfStreamed),
        )
        val replyNode = partialReply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("构建一下").toMessageNode(), replyNode)
        val (_, failed) = conversation.appendAssistantErrorFeedback(
            replyNodeId = replyNode.id,
            targetMessageId = partialReply.id,
            modelId = null,
            errorFeedback = "抱歉，本次回复未能完成。",
            toolFailureReason = "HTTP 503",
        )

        val resumed = checkNotNull(failed.resumedAfterError())

        // 已执行的工具保留，没执行的半截调用、它前面半截的正文和错误反馈都去掉
        assertEquals(listOf("call-1"), resumed.getTools().map { it.toolCallId })
        assertEquals(UIMessagePart.Text("先编译"), resumed.parts.first())
        assertTrue(resumed.parts.last() is UIMessagePart.Tool)
        assertTrue(resumed.parts.none { it.isErrorFeedback() })
        assertNull(resumed.finishedAt)
    }

    @Test
    fun `failure in the first step cannot be continued`() {
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode())
        val (_, failed) = conversation.appendAssistantErrorFeedback(
            replyNodeId = Uuid.random(),
            targetMessageId = null,
            modelId = null,
            errorFeedback = "失败了",
            toolFailureReason = "x",
        )

        assertTrue(failed.hasErrorFeedback())
        assertNull(failed.resumedAfterError())
        assertNull(UIMessage.assistant("正常回复").resumedAfterError())
    }

    @Test
    fun `interrupted reply can be continued and tells the model which tool was running`() {
        fun tool(id: String, output: String? = null, startedAt: Instant? = null) = UIMessagePart.Tool(
            toolCallId = id,
            toolName = "workspace_shell",
            input = "{}",
            output = listOfNotNull(output?.let { UIMessagePart.Text(it) }),
            startedAt = startedAt,
        )
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                tool("done", output = "ok", startedAt = Instant.fromEpochSeconds(1)),
                tool("running", startedAt = Instant.fromEpochSeconds(2)),
                tool("waiting"),
            ),
        )
        val node = reply.toMessageNode()
        val conversation = conversationOf(UIMessage.user("部署").toMessageNode(), node)

        val marked = conversation.markReplyInterrupted(node.id, reply.id, "应用被关闭")!!.currentMessages.last()
        assertTrue(marked.hasErrorFeedback())
        assertTrue(marked.getTools().all { it.isExecuted })

        // 执行到一半的留给模型判断，还没开始的直接去掉，由模型重新发起
        val resumed = checkNotNull(marked.resumedAfterError())
        assertEquals(listOf("done", "running"), resumed.getTools().map { it.toolCallId })
        assertTrue("interrupted" in (resumed.getTools().last().output.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `interrupted reply without saved content gets a reply of its own`() {
        val conversation = conversationOf(UIMessage.user("hi").toMessageNode())

        val marked = conversation.markReplyInterrupted(Uuid.random(), replyMessageId = null, feedback = "应用被关闭")!!

        assertEquals(2, marked.messageNodes.size)
        assertEquals("应用被关闭", marked.currentMessages.last().toText())
        assertTrue(marked.currentMessages.last().hasErrorFeedback())
    }

    @Test
    fun `interruption is ignored when the conversation has moved on`() {
        val conversation = conversationOf(
            UIMessage.user("hi").toMessageNode(),
            UIMessage.assistant("后来的回复").toMessageNode(),
        )

        assertNull(conversation.markReplyInterrupted(Uuid.random(), replyMessageId = null, feedback = "应用被关闭"))
    }

    private fun conversationOf(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())

    private fun toolReply(approvalState: ToolApprovalState) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = Uuid.random().toString(),
                toolName = "workspace_shell",
                input = "{}",
                approvalState = approvalState,
            )
        ),
    )
}
