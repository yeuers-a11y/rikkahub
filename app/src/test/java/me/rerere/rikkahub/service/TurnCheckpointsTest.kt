package me.rerere.rikkahub.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TurnCheckpointsTest {
    /** 收集 [events]，返回每次保存的时刻和当时消息里执行完的工具数 */
    private suspend fun TestScope.savesDuring(
        cost: Duration = Duration.ZERO,
        events: suspend FlowCollector<AgentEvent>.() -> Unit,
    ): List<Pair<Long, Int>> {
        var latest: UIMessage? = null
        val saves = mutableListOf<Pair<Long, Int>>()
        val checkpointed: Flow<AgentEvent> = flow(events).withCheckpoints(timeSource = testTimeSource) {
            saves += currentTime to (latest?.getTools()?.count { it.isExecuted } ?: 0)
            delay(cost)
        }
        checkpointed.collect { if (it is AgentEvent.MessageUpdated) latest = it.message }
        return saves
    }

    @Test
    fun `saves a finished tool right away even if nothing else happens`() = runTest {
        val saves = savesDuring {
            emit(running(executed = 0))
            delay(2.seconds)
            emit(executed(1))
            // 模型想了很久，期间没有任何输出
            delay(9.seconds)
        }
        assertEquals(listOf(0L to 0, 2_000L to 1), saves)
    }

    @Test
    fun `saves streamed text from time to time`() = runTest {
        val saves = savesDuring {
            repeat(350) {
                emit(text("x".repeat(it)))
                delay(100.milliseconds)
            }
        }
        assertEquals(listOf(10_000L, 20_000L, 30_000L), saves.map { it.first })
    }

    @Test
    fun `updates of a running tool do not trigger saves`() = runTest {
        val saves = savesDuring {
            repeat(90) {
                emit(running(executed = 3))
                delay(100.milliseconds)
            }
        }
        assertEquals(listOf(0L to 3), saves)
    }

    @Test
    fun `slow saves are spread out and still catch up with the last tool`() = runTest {
        val tools = 120
        val saves = savesDuring(cost = 100.milliseconds) {
            repeat(tools) {
                emit(running(executed = it))
                delay(250.milliseconds)
                emit(executed(it + 1))
                delay(250.milliseconds)
            }
            delay(6.seconds)
        }
        // 一分钟里 240 次开始和结束，每次保存要 100 毫秒：隔 5 秒存一次
        assertTrue(saves.toString(), saves.size in 11..15)
        assertEquals(tools, saves.last().second)
    }

    @Test
    fun `stops saving when the generation ends or is stopped`() = runTest {
        var saves = 0
        val job = launch {
            flow<AgentEvent> {
                emit(text("partial"))
                awaitCancellation()
            }.withCheckpoints(timeSource = testTimeSource) { saves++ }.collect {}
        }
        advanceTimeBy(35.seconds)
        assertEquals(3, saves)
        job.cancel()
        job.join()
        advanceTimeBy(5.minutes)
        assertEquals(3, saves)

        val failure = runCatching {
            flow<AgentEvent> { error("boom") }.withCheckpoints(timeSource = testTimeSource) { saves++ }.collect {}
        }.exceptionOrNull()
        assertEquals("boom", failure?.message)
        assertEquals(3, saves)
    }

    private fun text(text: String) = updated(listOf(UIMessagePart.Text(text)))

    private fun executed(count: Int) = updated(List(count) { tool(it, executed = true) })

    private fun running(executed: Int) = updated(
        List(executed) { tool(it, executed = true) } + tool(executed, executed = false)
    )

    private fun tool(index: Int, executed: Boolean) = UIMessagePart.Tool(
        toolCallId = "call-$index",
        toolName = "workspace_shell",
        input = "{}",
        output = if (executed) listOf(UIMessagePart.Text("ok")) else emptyList(),
        startedAt = Clock.System.now(),
        finishedAt = if (executed) Clock.System.now() else null,
    )

    private fun updated(parts: List<UIMessagePart>) =
        AgentEvent.MessageUpdated(UIMessage(role = MessageRole.ASSISTANT, parts = parts))
}
