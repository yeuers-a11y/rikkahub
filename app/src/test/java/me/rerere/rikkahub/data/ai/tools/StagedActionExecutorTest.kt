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
}
