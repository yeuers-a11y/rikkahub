package me.rerere.rikkahub.service

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpElicitation
import me.rerere.rikkahub.data.ai.tools.CALL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.PendingCodeModeApproval
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class UserRequestTest {
    private val events = mutableListOf<String>()
    private val alerts = UserRequestAlerts(
        show = { request, silent -> events += "${if (silent) "quiet" else "alert"} ${request.id}" },
        cancel = { tag -> events += "cancel ${names.getValue(tag)}" },
    )
    private val names = mutableMapOf<String, String>()
    private val chatA = conversation("A")
    private val chatB = conversation("B")

    // ---- 什么时候发、什么时候收 ----

    @Test
    fun alertsForRequestsTheUserCannotSee() = runTest {
        alerts.update(listOf(approval(chatA, "a1"), approval(chatB, "b1"))) { it.conversationId == chatB }

        assertEquals(listOf("alert a1"), takeEvents())
    }

    @Test
    fun conversationsDoNotReplaceEachOther() = runTest {
        alerts.update(listOf(approval(chatA, "a1"))) { false }
        alerts.update(listOf(approval(chatA, "a1"), approval(chatB, "b1"))) { false }
        assertEquals(listOf("alert a1", "alert b1"), takeEvents())

        alerts.update(listOf(approval(chatB, "b1"))) { false }
        assertEquals(listOf("cancel A"), takeEvents())
    }

    @Test
    fun doesNotPostTheSameRequestTwice() = runTest {
        repeat(3) { alerts.update(listOf(approval(chatA, "a1"))) { false } }

        assertEquals(listOf("alert a1"), takeEvents())
    }

    @Test
    fun withdrawsTheAlertWhileTheConversationIsOnScreen() = runTest {
        val pending = listOf(approval(chatA, "a1"))
        alerts.update(pending) { false }
        alerts.update(pending) { true }
        assertEquals(listOf("alert a1", "cancel A"), takeEvents())

        // 看过但没处理就离开：留一条不出声的
        alerts.update(pending) { false }
        assertEquals(listOf("quiet a1"), takeEvents())

        alerts.update(emptyList()) { false }
        assertEquals(listOf("cancel A"), takeEvents())
    }

    @Test
    fun nextToolInTheSameTurnAlertsAgain() = runTest {
        alerts.update(listOf(approval(chatA, "a1", others = 1))) { false }
        alerts.update(listOf(approval(chatA, "a2"))) { false }

        assertEquals(listOf("alert a1", "alert a2"), takeEvents())
    }

    // ---- 会话停下来在等什么 ----

    @Test
    fun describesTheFirstPendingToolAndCountsTheRest() {
        val conversation = conversationWith(
            tool("t0", "workspace_shell", """{"command":"ls"}""", ToolApprovalState.Approved),
            tool("t1", "workspace_shell", """{"command":"rm -rf build","cwd":"/workspace"}"""),
            tool("t2", "mcp__github__create_issue", """{"title":"Bug"}"""),
        )

        assertEquals(
            UserRequest.Approval(
                id = "t1",
                conversationId = conversation.id,
                toolName = "workspace_shell",
                detail = "command: rm -rf build\ncwd: /workspace",
                others = 1,
            ),
            conversation.pendingUserRequest(),
        )
    }

    @Test
    fun namesTheToolBehindAnOnDemandCall() {
        val single = conversationWith(
            tool("t1", CALL_TOOL_NAME, """{"name":"mcp__github__create_issue","arguments":{"title":"Bug"}}"""),
        ).pendingUserRequest() as UserRequest.Approval
        assertEquals("github / create_issue", single.toolName)
        assertEquals("Bug", single.detail)

        val batch = conversationWith(
            tool(
                "t1",
                CALL_TOOL_NAME,
                """{"calls":[{"name":"mcp__a__x","arguments":{"k":1}},{"name":"mcp__b__y","arguments":{}}]}""",
            ),
        ).pendingUserRequest() as UserRequest.Approval
        assertEquals("a / x, b / y", batch.toolName)
        assertEquals("a / x: 1\nb / y", batch.detail)
    }

    @Test
    fun askUserIsAQuestionRatherThanAnApproval() {
        val conversation = conversationWith(
            tool("t1", ASK_USER_TOOL_NAME, """{"questions":[{"question":"用哪个分支？"},{"question":"要不要推送？"}]}"""),
        )

        assertEquals(
            UserRequest.Question("t1", conversation.id, "用哪个分支？\n要不要推送？"),
            conversation.pendingUserRequest(),
        )
    }

    @Test
    fun nothingIsPendingOnceEveryToolIsDecided() {
        val conversation = conversationWith(
            tool("t1", "workspace_shell", "{}", ToolApprovalState.Approved),
            tool("t2", "workspace_shell", "{}", ToolApprovalState.Denied("no")),
        )

        assertNull(conversation.pendingUserRequest())
    }

    @Test
    fun tagsRequestsByConversationUnlessThereIsNone() {
        val script = PendingCodeModeApproval(
            id = "approval-1",
            conversationId = chatA,
            toolName = "workspace_shell",
            arguments = buildJsonObject { put("command", "make") },
        ).toUserRequest() as UserRequest.Approval
        assertEquals(chatA.toString(), script.tag)
        assertEquals("make", script.detail)
        assertEquals(true, script.fromScript)

        val elicitation = McpElicitation(
            serverId = Uuid.random(),
            serverName = "github",
            message = "Sign in",
            mode = McpElicitation.Mode.Url("https://example.com"),
        )
        assertEquals(elicitation.id.toString(), UserRequest.Elicitation(elicitation).tag)
    }

    private fun takeEvents(): List<String> = events.toList().also { events.clear() }

    private fun conversation(name: String): Uuid = Uuid.random().also { names[it.toString()] = name }

    private fun approval(conversationId: Uuid, id: String, others: Int = 0) =
        UserRequest.Approval(id, conversationId, toolName = "workspace_shell", detail = "ls", others = others)

    private fun tool(
        id: String,
        name: String,
        input: String,
        approvalState: ToolApprovalState = ToolApprovalState.Pending,
    ) = UIMessagePart.Tool(toolCallId = id, toolName = name, input = input, approvalState = approvalState)

    private fun conversationWith(vararg tools: UIMessagePart.Tool): Conversation = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = tools.toList()).toMessageNode()),
    )
}
