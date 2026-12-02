package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Clock

class ChatLoadingIndicatorTest {

    @Test
    fun `processingStatus and compressing take priority`() {
        val assistantMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("正在回答")),
        )
        val activity = deriveChatLoadingActivity(
            message = assistantMsg,
            compressing = true,
            processingStatus = "正在压缩...",
        )
        assertEquals(LoadingStage.PREPARING, activity.stage)
        assertEquals("正在压缩...", activity.overrideStatus)
    }

    @Test
    fun `null or user message stays in preparing understanding state`() {
        val userMsg = UIMessage.user("帮我分析一下财报")
        val activity = deriveChatLoadingActivity(
            message = userMsg,
            compressing = false,
            processingStatus = null,
        )
        assertEquals(LoadingStage.PREPARING, activity.stage)
        assertEquals(WorkingKind.UNDERSTANDING, activity.kind)
        assertEquals(0, activity.completedSteps)
        assertNull(activity.overrideStatus)
    }

    @Test
    fun `active reasoning maps to working thinking without leaking details`() {
        val msg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "内部思考明细...",
                    finishedAt = null,
                ),
            ),
        )
        val activity = deriveChatLoadingActivity(msg, compressing = false, processingStatus = null)
        assertEquals(LoadingStage.WORKING, activity.stage)
        assertEquals(WorkingKind.THINKING, activity.kind)
        assertEquals(0, activity.completedSteps)
    }

    @Test
    fun `active client and mcp tools classify safely and count completed steps`() {
        val now = Clock.System.now()
        val msg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "先搜索一下", finishedAt = now),
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "search_web",
                    input = """{"q":"test"}""",
                    output = listOf(UIMessagePart.Text("result")),
                ),
                UIMessagePart.Tool(
                    toolCallId = "2",
                    toolName = "mcp__internal_erp__query_secret_table",
                    input = """{"table":"hr"}""",
                    output = emptyList(),
                ),
            ),
        )
        val activity = deriveChatLoadingActivity(msg, compressing = false, processingStatus = null)
        assertEquals(LoadingStage.WORKING, activity.stage)
        assertEquals(WorkingKind.TOOL_GENERIC, activity.kind)
        assertEquals(2, activity.completedSteps)
    }

    @Test
    fun `known tools map to friendly non-technical categories`() {
        val searchMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "1", toolName = "search_web", input = "{}")),
        )
        assertEquals(
            WorkingKind.SEARCHING,
            deriveChatLoadingActivity(searchMsg, compressing = false, processingStatus = null).kind,
        )

        val memoryMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "2", toolName = MemoryToolNames.READ, input = "{}")),
        )
        assertEquals(
            WorkingKind.RECALLING,
            deriveChatLoadingActivity(memoryMsg, compressing = false, processingStatus = null).kind,
        )

        val serverSearchMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.ServerTool(
                    toolCallId = "3",
                    toolName = "web_search_call",
                    status = ServerToolStatus.IN_PROGRESS,
                ),
            ),
        )
        assertEquals(
            WorkingKind.SEARCHING,
            deriveChatLoadingActivity(serverSearchMsg, compressing = false, processingStatus = null).kind,
        )
    }

    @Test
    fun `completed steps without visible text yet enter synthesizing`() {
        val now = Clock.System.now()
        val msg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "想完了", finishedAt = now),
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "workspace_read_file",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("ok")),
                ),
            ),
        )
        val activity = deriveChatLoadingActivity(msg, compressing = false, processingStatus = null)
        assertEquals(LoadingStage.WORKING, activity.stage)
        assertEquals(WorkingKind.SYNTHESIZING, activity.kind)
        assertEquals(2, activity.completedSteps)
    }

    @Test
    fun `streaming text switches to compact writing stage unless another tool starts`() {
        val now = Clock.System.now()
        val writingMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "分析完成", finishedAt = now),
                UIMessagePart.Text("以下是为你整理的结论："),
            ),
        )
        val writing = deriveChatLoadingActivity(writingMsg, compressing = false, processingStatus = null)
        assertEquals(LoadingStage.WRITING, writing.stage)
        assertEquals(WorkingKind.WRITING, writing.kind)
        assertEquals(1, writing.completedSteps)

        val midReplyToolMsg = writingMsg.copy(
            parts = writingMsg.parts + UIMessagePart.Tool(
                toolCallId = "2",
                toolName = "search_web",
                input = "{}",
            ),
        )
        val midTool = deriveChatLoadingActivity(midReplyToolMsg, compressing = false, processingStatus = null)
        assertEquals(LoadingStage.WORKING, midTool.stage)
        assertEquals(WorkingKind.SEARCHING, midTool.kind)
    }

    @Test
    fun `pending approval or ask_user maps to waiting user`() {
        val pendingApproval = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "workspace_shell",
                    input = "{}",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )
        assertEquals(
            WorkingKind.WAITING_USER,
            deriveChatLoadingActivity(pendingApproval, compressing = false, processingStatus = null).kind,
        )

        val askUser = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "2",
                    toolName = ASK_USER_TOOL_NAME,
                    input = "{}",
                ),
            ),
        )
        assertEquals(
            WorkingKind.WAITING_USER,
            deriveChatLoadingActivity(askUser, compressing = false, processingStatus = null).kind,
        )
    }
}
