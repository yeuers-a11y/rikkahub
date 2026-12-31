package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.encodeToString
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

private typealias Status = StagedActionExecutionItemState.Status

class StagedActionExecutorTest {
    private val executor = CodeModeStagedActionExecutor

    private fun tempStateFile(): File =
        Files.createTempDirectory("staged").toFile().resolve("staged_actions.json")

    private fun countingTool(name: String, calls: MutableList<String>, tag: String) = Tool(
        name = name,
        description = "",
        execute = {
            calls += tag
            listOf(UIMessagePart.Text("ok-$tag"))
        },
    )

    private fun action(index: Int, name: String) = StagedToolAction(index = index, name = name, summary = "s$index")

    @Test
    fun `never borrows another conversation's tools`() = runBlocking {
        executor.init(tempStateFile())
        executor.toolLoader = null
        val calls = mutableListOf<String>()
        val other = Uuid.random()
        executor.registerTools(other, mapOf("write_note" to countingTool("write_note", calls, "other")))
        val batchKey = "batch-${Uuid.random()}"

        executor.executeSelected(batchKey, Uuid.random(), listOf(action(0, "write_note")), setOf(0))

        assertTrue(calls.isEmpty())
        assertEquals(Status.FAILED, executor.executionResults.value[batchKey]!![0]!!.status)
    }

    @Test
    fun `loads conversation tools through the loader when not registered`() = runBlocking {
        executor.init(tempStateFile())
        val calls = mutableListOf<String>()
        val conversation = Uuid.random()
        executor.toolLoader = { id ->
            executor.registerTools(id, mapOf("write_note" to countingTool("write_note", calls, "mine")))
        }
        val batchKey = "batch-${Uuid.random()}"
        try {
            executor.executeSelected(batchKey, conversation, listOf(action(0, "write_note")), setOf(0))
        } finally {
            executor.toolLoader = null
            executor.releaseConversation(conversation)
        }

        assertEquals(listOf("mine"), calls)
        assertEquals(Status.SUCCEEDED, executor.executionResults.value[batchKey]!![0]!!.status)
    }

    @Test
    fun `persists state and does not rerun succeeded actions after restart`() = runBlocking {
        val file = tempStateFile()
        executor.init(file)
        val calls = mutableListOf<String>()
        val conversation = Uuid.random()
        executor.registerTools(conversation, mapOf("write_note" to countingTool("write_note", calls, "x")))
        val batchKey = "batch-${Uuid.random()}"
        val actions = listOf(action(0, "write_note"))

        executor.executeSelected(batchKey, conversation, actions, setOf(0))
        // 模拟重启：从文件读回状态
        executor.init(file)
        executor.executeSelected(batchKey, conversation, actions, setOf(0))
        executor.releaseConversation(conversation)

        assertEquals(1, calls.size)
        assertEquals(Status.SUCCEEDED, executor.executionResults.value[batchKey]!![0]!!.status)
    }

    @Test
    fun `running items become interrupted after restart`() {
        val file = tempStateFile()
        val batchKey = "batch-${Uuid.random()}"
        file.parentFile!!.mkdirs()
        file.writeText(
            JsonInstant.encodeToString(
                mapOf(batchKey to mapOf(0 to StagedActionExecutionItemState(index = 0, status = Status.RUNNING)))
            )
        )

        executor.init(file)

        assertEquals(Status.INTERRUPTED, executor.executionResults.value[batchKey]!![0]!!.status)
    }

    @Test
    fun `same batch cannot run twice at the same time`() = runBlocking {
        executor.init(tempStateFile())
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val conversation = Uuid.random()
        executor.registerTools(
            conversation,
            mapOf(
                "slow" to Tool(name = "slow", description = "", execute = {
                    calls++
                    gate.await()
                    listOf(UIMessagePart.Text("done"))
                })
            )
        )
        val batchKey = "batch-${Uuid.random()}"
        val actions = listOf(action(0, "slow"))

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            executor.executeSelected(batchKey, conversation, actions, setOf(0))
        }
        yield()
        val second = executor.executeSelected(batchKey, conversation, actions, setOf(0))
        gate.complete(Unit)

        assertFalse(second)
        assertTrue(first.await())
        assertEquals(1, calls)
        executor.releaseConversation(conversation)
    }

    @Test
    fun `reports results back to the conversation`() = runBlocking {
        executor.init(tempStateFile())
        val calls = mutableListOf<String>()
        val conversation = Uuid.random()
        executor.registerTools(conversation, mapOf("write_note" to countingTool("write_note", calls, "x")))
        val batchKey = "batch-${Uuid.random()}"
        val notice = async(start = CoroutineStart.UNDISPATCHED) {
            executor.notices.first { it.batchKey == batchKey }
        }

        executor.executeSelected(
            batchKey,
            conversation,
            listOf(action(0, "write_note"), action(1, "write_note")),
            setOf(0)
        )
        executor.releaseConversation(conversation)

        val received = notice.await()
        assertEquals(conversation, received.conversationId)
        assertTrue(received.notice.text.contains("#0 `write_note`"))
        assertFalse(received.notice.text.contains("#1"))
    }

    @Test
    fun `unselected interrupted item keeps unknown status`() = runBlocking {
        val file = tempStateFile()
        val batchKey = "batch-${Uuid.random()}"
        file.parentFile!!.mkdirs()
        file.writeText(
            JsonInstant.encodeToString(
                mapOf(batchKey to mapOf(0 to StagedActionExecutionItemState(index = 0, status = Status.RUNNING)))
            )
        )
        executor.init(file)
        val conversation = Uuid.random()
        executor.registerTools(conversation, mapOf("write_note" to Tool("write_note", "", execute = { emptyList() })))

        executor.executeSelected(batchKey, conversation, listOf(action(0, "write_note")), emptySet())
        executor.releaseConversation(conversation)

        assertEquals(Status.INTERRUPTED, executor.executionResults.value[batchKey]!![0]!!.status)
    }

    @Test
    fun `notice keeps statuses distinct and normalizes fields`() {
        val notice = buildStagedActionNotice(
            listOf(
                StagedToolAction(
                    index = 0,
                    name = "write_file",
                    summary = "first\n  action",
                ) to StagedActionExecutionItemState(
                    index = 0,
                    status = Status.SUCCEEDED,
                    outputPreview = "ok\nline",
                ),
                StagedToolAction(
                    index = 1,
                    name = "delete_file",
                    summary = "second\tstaged",
                ) to StagedActionExecutionItemState(
                    index = 1,
                    status = Status.FAILED,
                    error = "boom\nstack",
                ),
                StagedToolAction(
                    index = 2,
                    name = "apply_patch",
                    summary = "third\nline",
                ) to StagedActionExecutionItemState(
                    index = 2,
                    status = Status.INTERRUPTED,
                    error = "result\nunknown",
                ),
            )
        )

        val text = notice.text
        assertTrue(text.contains("User confirmed 3 staged action(s): 1 succeeded, 1 failed, 1 interrupted."))
        assertTrue(text.contains("- #0 `write_file` (first action) succeeded: ok line"))
        assertTrue(text.contains("- #1 `delete_file` (second staged) failed: boom stack"))
        assertTrue(text.contains("- #2 `apply_patch` (third line) interrupted: result unknown"))
        assertFalse(text.contains("failed: result unknown"))
        assertFalse(text.contains("Details omitted"))
        assertTrue(text.contains("Unselected staged actions were not run. Do not repeat succeeded actions."))
    }

    @Test
    fun `notice budget prioritizes failures and truncates large fields`() {
        val huge = "x".repeat(12_000)
        val executed = buildList {
            repeat(120) { index ->
                add(
                    StagedToolAction(
                        index = index,
                        name = "tool_$index",
                        summary = "summary $huge",
                    ) to StagedActionExecutionItemState(
                        index = index,
                        status = Status.SUCCEEDED,
                        outputPreview = huge,
                    )
                )
            }
            add(
                StagedToolAction(
                    index = 120,
                    name = "critical_write",
                    summary = huge,
                ) to StagedActionExecutionItemState(
                    index = 120,
                    status = Status.FAILED,
                    error = "root cause $huge",
                )
            )
            add(
                StagedToolAction(
                    index = 121,
                    name = "uncertain_delete",
                    summary = huge,
                ) to StagedActionExecutionItemState(
                    index = 121,
                    status = Status.INTERRUPTED,
                    error = "result unknown $huge",
                )
            )
        }

        val first = buildStagedActionNotice(executed)
        val second = buildStagedActionNotice(executed)

        assertEquals(first.text, second.text)
        assertTrue(first.text.length <= STAGED_ACTION_NOTICE_BUDGET_CHARS)
        assertTrue(
            first.text.contains(
                "User confirmed 122 staged action(s): 120 succeeded, 1 failed, 1 interrupted."
            )
        )
        assertTrue(first.text.contains("`critical_write`"))
        assertTrue(first.text.contains("`uncertain_delete`"))
        assertTrue(first.text.contains("root cause x"))
        assertTrue(first.text.contains("result unknown x"))
        assertTrue(first.text.contains("Details omitted for"))
        assertTrue(first.text.contains("…"))
        assertFalse(first.text.contains(huge))
    }

    @Test
    fun `marks mcp structured soft error response as failed and allows retry`() = runBlocking {
        executor.init(tempStateFile())
        val conversation = Uuid.random()
        var attempt = 0
        val softErrorTool = Tool(
            name = "mcp__finance__post_voucher",
            description = "Post voucher",
            execute = {
                attempt++
                if (attempt == 1) {
                    listOf(
                        UIMessagePart.Text(
                            """{"ok":false,"code":"period_closed","error":"期间已结账","hint":"请先反结账"}"""
                        )
                    )
                } else {
                    listOf(UIMessagePart.Text("""{"ok":true,"voucher_id":"V001"}"""))
                }
            },
        )
        executor.registerTools(conversation, mapOf(softErrorTool.name to softErrorTool))
        val batchKey = "batch-${Uuid.random()}"
        val actions = listOf(action(0, softErrorTool.name))
        val firstNotice = async(start = CoroutineStart.UNDISPATCHED) {
            executor.notices.first { it.batchKey == batchKey }
        }
        try {
            executor.executeSelected(batchKey, conversation, actions, setOf(0))

            val firstState = executor.currentStatesFor(batchKey)[0]!!
            assertEquals(Status.FAILED, firstState.status)
            val errText = firstState.error.orEmpty()
            assertTrue("Expected error code & message, got: $errText", errText.contains("[period_closed] 期间已结账"))
            assertTrue("Expected hint preserved, got: $errText", errText.contains("请先反结账"))
            val received = firstNotice.await()
            assertTrue(received.notice.text.contains("1 failed"))
            assertFalse(received.notice.text.contains("1 succeeded"))

            // 失败状态不会被锁死，再次勾选可重试成功
            executor.executeSelected(batchKey, conversation, actions, setOf(0))
            assertEquals(Status.SUCCEEDED, executor.currentStatesFor(batchKey)[0]!!.status)
            assertEquals(2, attempt)
        } finally {
            executor.releaseConversation(conversation)
        }
    }

    @Test
    fun `reconcileStagedActionCheckedStates unchecks interrupted items after async load while preserving user overrides`() {
        val actions = listOf(
            action(0, "mcp__fin__create"),
            action(1, "mcp__fin__update"),
            action(2, "mcp__fin__delete"),
        )
        val checkedMap = mutableMapOf<Int, Boolean>()
        val userToggled = mutableSetOf<Int>()

        // 1. 首帧异步状态尚未加载完成（emptyMap）
        reconcileStagedActionCheckedStates(actions, emptyMap(), checkedMap, userToggled)
        assertEquals(mapOf(0 to true, 1 to true, 2 to true), checkedMap)

        // 2. 异步读盘完成后到达真实状态：#0 INTERRUPTED，#1 FAILED
        val loadedStates = mapOf(
            0 to StagedActionExecutionItemState(index = 0, status = Status.INTERRUPTED),
            1 to StagedActionExecutionItemState(index = 1, status = Status.FAILED, error = "timeout"),
        )
        reconcileStagedActionCheckedStates(actions, loadedStates, checkedMap, userToggled)
        assertEquals(false, checkedMap[0])
        assertEquals(true, checkedMap[1])
        assertEquals(true, checkedMap[2])

        // 3. 用户核对后手动勾回 #0，并手动取消勾选 #2，后续状态刷新不得覆盖用户决定
        userToggled.add(0)
        checkedMap[0] = true
        userToggled.add(2)
        checkedMap[2] = false
        reconcileStagedActionCheckedStates(actions, loadedStates, checkedMap, userToggled)
        assertEquals(true, checkedMap[0])
        assertEquals(true, checkedMap[1])
        assertEquals(false, checkedMap[2])
    }
}
