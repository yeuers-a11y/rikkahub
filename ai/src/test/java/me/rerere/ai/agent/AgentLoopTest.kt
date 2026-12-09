package me.rerere.ai.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AgentLoopTest {
    private val model = Model(modelId = "test-model")
    private val provider = FakeProvider()
    private val hooks = RecordingHooks(model)

    private fun request(
        messages: List<UIMessage> = listOf(UIMessage.user("hi")),
        tools: List<Tool> = emptyList(),
        stream: Boolean = true,
        maxSteps: Int = 256,
        retry: RetryPolicy = RetryPolicy.NONE,
        timeouts: AgentTimeouts = AgentTimeouts(),
    ) = AgentRequest(
        provider = provider,
        providerSetting = ProviderSetting.OpenAI(),
        messages = messages,
        tools = tools,
        stream = stream,
        maxSteps = maxSteps,
        retry = retry,
        timeouts = timeouts,
    )

    private suspend fun runToEnd(
        request: AgentRequest = request(),
        hooks: AgentHooks = this.hooks,
    ) = runAgent(request, hooks).toList()

    // 模拟会改内容的输出转换：给这一步新增的文本加后缀，之前步骤的文本不能被重复处理，也不能漏掉
    private val suffixHooks = object : AgentHooks by hooks {
        override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message.copy(
            parts = message.parts.mapIndexed { index, part ->
                if (index >= newPartsFrom && part is UIMessagePart.Text) part.copy(text = part.text + "!") else part
            }
        )
    }

    @Test
    fun `reply without tool calls completes after one request`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val events = runToEnd()

        val finished = events.finished()
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("hello"), finished.message.texts())
        assertEquals(MessageRole.ASSISTANT, finished.message.role)
        assertEquals(model.id, finished.message.modelId)
        assertNotNull(finished.message.finishedAt)
        assertEquals(1, provider.requests.size)
        // 第一步还没有内容的助手消息不能发给模型
        assertEquals(listOf(MessageRole.USER), hooks.prepared.single().map { it.role })
        assertEquals(setOf(finished.message.id), events.messageIds())
    }

    @Test
    fun `tool results go back to the model inside the same assistant message`() = runTest {
        val received = mutableListOf<JsonElement>()
        val search = tool("search") { args ->
            received += args
            listOf(UIMessagePart.Text("result"))
        }
        provider.stream {
            toolCall("call-1", "search", """{"q":"kotlin"}""")
            finish()
        }
        provider.stream {
            text("answer")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(search))).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("kotlin", received.single().jsonObject["q"]?.jsonPrimitive?.content)
        assertEquals("result", finished.message.tool("call-1").outputText())
        assertEquals(listOf("answer"), finished.message.texts())
        // 第二步发给模型的是带工具结果的同一条助手消息，工具声明来自 AgentRequest
        val second = provider.requests[1]
        assertEquals(finished.message.id, second.messages.last().id)
        assertTrue(second.messages.last().tool("call-1").isExecuted)
        assertEquals(listOf("search"), second.params.tools.map { it.name })
        // 第二步新生成的 part 从工具调用之后开始
        assertEquals(listOf(0, 1), hooks.newPartsFrom)
    }

    @Test
    fun `a tool needing approval holds back the whole batch`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertEquals(ToolApprovalState.Pending, finished.message.tool("call-1").approvalState)
        assertEquals(ToolApprovalState.Auto, finished.message.tool("call-2").approvalState)
        assertTrue(executed.isEmpty())
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `resuming after approval runs every remaining tool in call order`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        val user = UIMessage.user("hi")
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }
        val waiting = runToEnd(request(messages = listOf(user), tools = tools)).finished().message

        provider.stream {
            text("done")
            finish()
        }
        val approved = waiting.withApproval("call-1", ToolApprovalState.Approved)
        val finished = runToEnd(request(messages = listOf(user, approved), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("write", "read"), executed)
        assertEquals(waiting.id, finished.message.id)
        assertTrue(provider.requests[1].messages.last().getTools().all { it.isExecuted })
    }

    @Test
    fun `resuming re-checks approval for tools that have not been decided`() = runTest {
        var executed = false
        val tools = listOf(tool("shell", needsApproval = true) {
            executed = true
            ok()
        })
        val message = assistant(UIMessagePart.Tool("call-1", "shell", "{}"))

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertFalse(executed)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `denied and answered tools get outputs without executing`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("ask_user", needsApproval = true) {
                executed += "ask_user"
                ok()
            },
            tool("delete", needsApproval = true) {
                executed += "delete"
                ok()
            },
        )
        val message = assistant(
            UIMessagePart.Tool("call-1", "ask_user", "{}", approvalState = ToolApprovalState.Answered("blue")),
            UIMessagePart.Tool("call-2", "delete", "{}", approvalState = ToolApprovalState.Denied("too risky")),
        )
        provider.stream {
            text("ok")
            finish()
        }

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("blue", finished.message.tool("call-1").outputText())
        assertTrue(finished.message.tool("call-2").outputText().contains("too risky"))
        assertTrue(executed.isEmpty())
        // 没有真正运行的工具不计时
        assertNull(finished.message.tool("call-1").startedAt)
        assertNull(finished.message.tool("call-2").startedAt)
    }

    @Test
    fun `stopping during tool execution keeps results of tools that already ran`() = runTest {
        val secondStarted = CompletableDeferred<Unit>()
        val tools = listOf(
            tool("first") { listOf(UIMessagePart.Text("first done")) },
            tool("second") {
                secondStarted.complete(Unit)
                awaitCancellation()
            },
        )
        provider.stream {
            toolCall("call-1", "first")
            toolCall("call-2", "second")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch { runAgent(request(tools = tools), hooks).toList(events) }
        secondStarted.await()
        job.cancelAndJoin()

        val last = (events.last() as AgentEvent.MessageUpdated).message
        assertEquals("first done", last.tool("call-1").outputText())
        assertNotNull(last.tool("call-1").startedAt)
        assertNotNull(last.tool("call-1").finishedAt)
        assertFalse(last.tool("call-2").isExecuted)
        // 开始执行时就写入了 startedAt，界面能实时计时
        assertNotNull(last.tool("call-2").startedAt)
        assertNull(last.tool("call-2").finishedAt)
    }

    @Test
    fun `tool failures are reported to the model and the run continues`() = runTest {
        val tools = listOf(tool("broken") { throw IllegalStateException("disk full") })
        provider.stream {
            toolCall("call-1", "broken")
            finish()
        }
        provider.stream {
            text("sorry")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        val output = finished.message.tool("call-1").outputText()
        assertTrue(output.contains("IllegalStateException"))
        assertTrue(output.contains("disk full"))
        assertEquals(AgentFinishReason.Completed, finished.reason)
    }

    @Test
    fun `invalid arguments and unknown tools are reported instead of executed`() = runTest {
        var executed = false
        val tools = listOf(tool("search") {
            executed = true
            ok()
        })
        provider.stream {
            toolCall("call-1", "search", "{bad")
            toolCall("call-2", "missing")
            finish()
        }
        provider.stream {
            text("ok")
            finish()
        }

        val message = runToEnd(request(tools = tools)).finished().message

        assertTrue(message.tool("call-1").outputText().contains("Invalid tool arguments JSON for search"))
        assertTrue(message.tool("call-2").outputText().contains("Tool missing not found"))
        assertFalse(executed)
    }

    @Test
    fun `a tool returning nothing still counts as executed and does not run again`() = runTest {
        var runs = 0
        val tools = listOf(tool("silent") {
            runs++
            emptyList()
        })
        provider.stream {
            toolCall("call-1", "silent")
            finish()
        }
        provider.stream {
            toolCall("call-2", "silent")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = tools)).finished().message

        assertEquals(2, runs)
        assertTrue(message.getTools().all { it.isExecuted })
    }

    @Test
    fun `pausing after tools ends the run before the next request and a rerun continues`() = runTest {
        val pausing = object : AgentHooks by hooks {
            val asked = mutableListOf<UIMessage>()

            override suspend fun shouldPause(message: UIMessage): Boolean {
                asked += message
                return true
            }
        }
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val paused = runToEnd(request(tools = listOf(tool("search"))), pausing).finished()

        assertEquals(AgentFinishReason.Paused, paused.reason)
        assertTrue(paused.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
        assertTrue(pausing.asked.single().tool("call-1").isExecuted)

        // 接着这条消息再运行：工具已经执行完，不会还没请求模型就再次暂停
        provider.stream {
            text("done")
            finish()
        }
        val finished = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), paused.message), tools = listOf(tool("search"))),
            pausing,
        ).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("done"), finished.message.texts())
        assertEquals(1, pausing.asked.size)
    }

    @Test
    fun `step limit ends the run after the last request's tools are executed`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(tool("search")), maxSteps = 1)).finished()

        assertEquals(AgentFinishReason.StepLimitReached, finished.reason)
        assertTrue(finished.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `finishStep only has to process the parts produced by the current step`() = runTest {
        provider.stream {
            text("checking")
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), suffixHooks).finished().message

        assertEquals(listOf("checking!", "done!"), message.texts())
        // 下一步发给模型的是处理后的内容
        assertEquals(listOf("checking!"), provider.requests[1].messages.last().texts())
    }

    @Test
    fun `preview output is only emitted and never merged back into the step`() = runTest {
        val previewHooks = object : AgentHooks by hooks {
            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Text) part.copy(text = part.text.uppercase()) else part
                }
            )
        }
        provider.stream {
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", "hel"))
            // 分开到达的分片各自预览一次；同时到达的会合批，见下面的测试
            delay(10.milliseconds)
            emit(StreamChunk.TextDelta("text", "lo"))
            emit(StreamChunk.TextEnd("text"))
            finish()
        }

        val events = runToEnd(hooks = previewHooks)

        val previews = events.filterIsInstance<AgentEvent.MessageUpdated>().dropLast(1).map { it.message.texts() }
        assertTrue(listOf("HEL") in previews)
        assertTrue(listOf("HELLO") in previews)
        // 这一步结束时拿到的是原始内容，预览时的改动不会混进去
        assertEquals(listOf("hello"), events.finished().message.texts())
    }

    @Test
    fun `chunks that arrive together are merged into one preview with the same result`() = runTest {
        var previews = 0
        val countingHooks = object : AgentHooks by hooks {
            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int): UIMessage {
                previews++
                return message
            }
        }
        provider.stream {
            emit(StreamChunk.ReasoningStart("r"))
            repeat(100) { emit(StreamChunk.ReasoningDelta("r", "t")) }
            emit(StreamChunk.ReasoningEnd("r"))
            emit(StreamChunk.TextStart("text"))
            repeat(100) { emit(StreamChunk.TextDelta("text", "a")) }
            emit(StreamChunk.TextEnd("text"))
            emit(StreamChunk.ToolCallStart("call-1", "search"))
            """{"q":"kotlin"}""".forEach { emit(StreamChunk.ToolCallDelta("call-1", inputDelta = it.toString())) }
            emit(StreamChunk.ToolCallEnd("call-1"))
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), countingHooks).finished().message

        val reasoning = message.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("t".repeat(100), reasoning.reasoning)
        assertNotNull(reasoning.finishedAt)
        assertEquals(listOf("a".repeat(100), "done"), message.texts())
        assertEquals("""{"q":"kotlin"}""", message.tool("call-1").input)
        // 两百多个分片同时就绪，不能每个分片都跑一次预览转换
        assertTrue("previews = $previews", previews < 20)
    }

    @Test
    fun `coalescing deltas matches merging them one by one`() {
        val meta = kotlinx.serialization.json.buildJsonObject { put("sig", "x") }
        val chunks = listOf(
            StreamChunk.TextStart("a"),
            StreamChunk.TextDelta("a", "he"),
            StreamChunk.TextDelta("a", "l", metadata = meta),
            StreamChunk.TextDelta("a", "lo"),
            StreamChunk.TextDelta("b", "other"),
            StreamChunk.TextDelta("a", "!"),
            StreamChunk.ReasoningDelta("r", "x"),
            StreamChunk.ReasoningDelta("r", "y", reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT),
            StreamChunk.ToolCallStart("c", "to"),
            StreamChunk.ToolCallDelta("c", toolNameDelta = "ol", inputDelta = "{"),
            StreamChunk.ToolCallDelta("c", inputDelta = "}"),
            StreamChunk.ToolCallDelta("missing", inputDelta = "dropped"),
        )
        val coalesced = chunks.coalesceDeltas()
        assertTrue(coalesced.size < chunks.size)

        fun mergeAll(list: List<StreamChunk>): UIMessage {
            val handler = me.rerere.ai.ui.StreamChunkHandler(model)
            var message = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
            list.forEach { message = handler.handle(listOf(message), it).single() }
            return message
        }

        val one = mergeAll(chunks)
        val merged = mergeAll(coalesced)

        // Reasoning 的 createdAt 取当前时间，比较时去掉
        fun UIMessage.comparable() = parts.map {
            if (it is UIMessagePart.Reasoning) {
                it.copy(
                    createdAt = kotlin.time.Instant.DISTANT_PAST
                )
            } else {
                it
            }
        }
        assertEquals(one.comparable(), merged.comparable())
    }

    @Test
    fun `concurrency safe tools in the same batch run in parallel and keep their order`() = runTest {
        val running = mutableSetOf<String>()
        var maxRunning = 0
        val order = mutableListOf<String>()
        fun reader(name: String, wait: Long) = Tool(
            name = name,
            description = name,
            concurrencySafe = { true },
            execute = {
                running += name
                maxRunning = maxOf(maxRunning, running.size)
                delay(wait)
                running -= name
                order += name
                listOf(UIMessagePart.Text("$name done"))
            },
        )
        val writer = tool("write") {
            order += "write"
            assertTrue("write must not overlap the readers", running.isEmpty())
            ok()
        }
        provider.stream {
            toolCall("call-1", "slow")
            toolCall("call-2", "fast")
            toolCall("call-3", "write")
            toolCall("call-4", "slow")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val start = testScheduler.currentTime
        val message = runToEnd(
            request(tools = listOf(reader("slow", 100), reader("fast", 10), writer))
        ).finished().message
        val elapsed = testScheduler.currentTime - start

        assertEquals(2, maxRunning)
        // fast 先完成；写入要等前面的读取都结束，之后的读取要等写入
        assertEquals(listOf("fast", "slow", "write", "slow"), order)
        assertEquals(listOf("call-1", "call-2", "call-3", "call-4"), message.getTools().map { it.toolCallId })
        assertEquals("slow done", message.tool("call-1").outputText())
        assertEquals("fast done", message.tool("call-2").outputText())
        assertTrue(message.getTools().all { it.isExecuted && it.startedAt != null && it.finishedAt != null })
        // 并发执行：第一组只等最慢的那个
        assertEquals(200L, elapsed)
    }

    @Test
    fun `stopping during parallel tools keeps results that already finished`() = runTest {
        val slowStarted = CompletableDeferred<Unit>()
        val tools = listOf(
            Tool(
                name = "fast",
                description = "",
                concurrencySafe = { true },
                execute = { listOf(UIMessagePart.Text("fast done")) }
            ),
            Tool(name = "slow", description = "", concurrencySafe = { true }, execute = {
                slowStarted.complete(Unit)
                awaitCancellation()
            }),
        )
        provider.stream {
            toolCall("call-1", "slow")
            toolCall("call-2", "fast")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch { runAgent(request(tools = tools), hooks).toList(events) }
        slowStarted.await()
        testScheduler.advanceUntilIdle()
        job.cancelAndJoin()

        val last = (events.last() as AgentEvent.MessageUpdated).message
        assertEquals("fast done", last.tool("call-2").outputText())
        assertFalse(last.tool("call-1").isExecuted)
        assertNotNull(last.tool("call-1").startedAt)
    }

    @Test
    fun `unexpected tool errors are reported without the whole stack trace`() = runTest {
        fun deep(n: Int): Nothing = if (n ==
            0) {
            throw IllegalStateException("boom", IOException("socket closed"))
        } else {
            deep(n - 1)
        }
        val tools = listOf(tool("broken") { deep(100) })
        provider.stream {
            toolCall("call-1", "broken")
            finish()
        }
        provider.stream {
            text("sorry")
            finish()
        }

        val output = runToEnd(request(tools = tools)).finished().message.tool("call-1").outputText()

        assertTrue(output.contains("boom"))
        assertTrue(output.contains("Caused by: [java.io.IOException] socket closed"))
        assertTrue("output = $output", output.split("\\tat ").size - 1 <= 5)
    }

    @Test
    fun `unknown tool error lists the tools that are available`() = runTest {
        provider.stream {
            toolCall("call-1", "serch")
            finish()
        }
        provider.stream {
            text("ok")
            finish()
        }

        val output = runToEnd(request(tools = listOf(tool("search"), tool("read")))).finished()
            .message.tool("call-1").outputText()

        assertTrue(output.contains("Tool serch not found"))
        assertTrue(output.contains("Available tools: search, read"))
    }

    @Test
    fun `usage accumulates across steps while context tokens follow the last request`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            usage(100, 10)
            finish()
        }
        provider.stream {
            text("answer")
            usage(150, 20)
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search")))).finished().message

        assertEquals(250, message.usage?.promptTokens)
        assertEquals(30, message.usage?.completionTokens)
        assertEquals(TokenUsage(promptTokens = 150, completionTokens = 20, totalTokens = 170), message.lastUsage)
        assertEquals(2, message.stepCount)
        assertNotNull(message.generationTimeMs)
    }

    @Test
    fun `stream retry starts the step over and keeps the message id`() = runTest {
        provider.stream {
            text("partial")
            throw IOException("connection reset")
        }
        provider.stream {
            text("full")
            finish()
        }

        val events = runToEnd(request(retry = RetryPolicy.NETWORK))

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        assertEquals(1, retrying.attempt.retry)
        assertEquals(3, retrying.attempt.maxRetries)
        val finished = events.finished()
        assertEquals(listOf("full"), finished.message.texts())
        assertEquals(setOf(finished.message.id), events.messageIds())
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `failures in the collector are not retried as network errors`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { event ->
                if (event is AgentEvent.MessageUpdated) throw IOException("ui failed")
            }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("ui failed", error?.message)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `errors other than network failures are not retried`() = runTest {
        provider.stream { throw IllegalArgumentException("bad request") }

        val error = runCatching { runToEnd(request(retry = RetryPolicy.NETWORK)) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `non-streaming steps merge into the same message`() = runTest {
        provider.result(
            assistant(UIMessagePart.Text("let me search"), UIMessagePart.Tool("call-1", "search", "{}")),
            usage = TokenUsage(promptTokens = 10, completionTokens = 2),
        )
        provider.result(
            UIMessage.assistant("answer"),
            usage = TokenUsage(promptTokens = 20, completionTokens = 3),
        )

        val events = runToEnd(request(tools = listOf(tool("search")), stream = false))

        val finished = events.finished()
        val message = finished.message
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertTrue(message.tool("call-1").isExecuted)
        assertEquals(listOf("let me search", "answer"), message.texts())
        assertEquals(30, message.usage?.promptTokens)
        assertEquals(TokenUsage(promptTokens = 20, completionTokens = 3), message.lastUsage)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `non-streaming text after a step that ended with text is still transformed`() = runTest {
        provider.result(assistant(UIMessagePart.Tool("call-1", "search", "{}"), UIMessagePart.Text("before")))
        provider.result(UIMessage.assistant("after"))

        val message = runToEnd(request(tools = listOf(tool("search")), stream = false), suffixHooks)
            .finished().message

        assertEquals(listOf("before!", "after!"), message.texts())
    }

    @Test
    fun `pending parts start a new turn and go out with the first request`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text("seen")
            finish()
        }

        val events = runToEnd(hooks = noticeHooks)

        val message = events.finished().message
        assertEquals(notice("a"), message.parts.first())
        assertEquals(listOf("seen"), message.texts())
        assertEquals(model.id, message.modelId)
        assertEquals(notice("a"), provider.requests.single().messages.last().parts.single())
        // 追加的 part 不算这一步生成的
        assertEquals(listOf(1), hooks.newPartsFrom)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `pending parts are appended after executed tools`() = runTest {
        val noticeHooks = PendingHooks(hooks, emptyList(), listOf(notice("a")))
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), noticeHooks).finished().message

        assertEquals(
            listOf(UIMessagePart.Tool::class, UIMessagePart.Notice::class, UIMessagePart.Text::class),
            message.parts.map { it::class },
        )
        assertEquals(notice("a"), provider.requests[1].messages.last().parts.last())
    }

    @Test
    fun `a message ending with a notice is answered as a new turn`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("b")))
        provider.stream {
            text("handled")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(notice("a")))),
            noticeHooks,
        ).finished().message

        assertEquals(listOf(notice("a"), notice("b")), message.parts.take(2))
        assertEquals(listOf("handled"), message.texts())
        assertEquals(model.id, message.modelId)
    }

    @Test
    fun `continuing a reply does not ask for pending parts`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text(" more", id = "more")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(UIMessagePart.Text("partial")))),
            noticeHooks,
        ).finished().message

        assertEquals(0, noticeHooks.calls)
        assertTrue(message.parts.none { it is UIMessagePart.Notice })
    }

    @Test
    fun `internal timeout cancellation inside a tool is returned as tool error instead of cancelling loop`() = runTest {
        provider.stream {
            toolCall("call-1", "workspace_send_file", """{"path":"/workspace/a.pdf"}""")
            finish()
        }
        provider.stream {
            text("发送文件超时，请稍后再试。")
            finish()
        }
        val slowTool = Tool(
            name = "workspace_send_file",
            description = "send file",
            execute = {
                kotlinx.coroutines.withTimeout(10) {
                    kotlinx.coroutines.delay(100)
                }
                emptyList()
            },
        )

        val finished = runToEnd(request(tools = listOf(slowTool))).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        val tool = finished.message.tool("call-1")
        assertTrue(tool.isExecuted)
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("TimeoutCancellationException"))
        assertEquals(listOf("发送文件超时，请稍后再试。"), finished.message.texts())
    }

    @Test
    fun `stream stall before first chunk times out, retries, and recovers`() = runTest {
        var firstAttemptCancelled = false
        provider.stream {
            try {
                awaitCancellation()
            } finally {
                firstAttemptCancelled = true
            }
        }
        provider.stream {
            text("recovered")
            finish()
        }

        val events = runToEnd(
            request(
                retry = RetryPolicy.CHAT,
                timeouts = AgentTimeouts(firstChunk = 5.seconds, chunkIdle = 2.seconds),
            )
        )

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        val cause = retrying.attempt.cause as StreamTimeoutException
        assertEquals(StreamTimeoutPhase.FIRST_CHUNK, cause.phase)
        assertEquals(5.seconds, cause.timeout)
        assertTrue(firstAttemptCancelled)
        assertEquals(listOf("recovered"), events.finished().message.texts())
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `mid-stream stall times out, retries from step start, and does not keep partial text`() = runTest {
        var stalledCancelled = false
        provider.stream {
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", "partial"))
            try {
                awaitCancellation()
            } finally {
                stalledCancelled = true
            }
        }
        provider.stream {
            text("complete")
            finish()
        }

        val events = runToEnd(
            request(
                retry = RetryPolicy.CHAT,
                timeouts = AgentTimeouts(firstChunk = 10.seconds, chunkIdle = 3.seconds),
            )
        )

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        val cause = retrying.attempt.cause as StreamTimeoutException
        assertEquals(StreamTimeoutPhase.CHUNK_IDLE, cause.phase)
        assertEquals(3.seconds, cause.timeout)
        assertTrue(stalledCancelled)
        assertEquals(listOf("complete"), events.finished().message.texts())
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `repeated empty deltas do not reset stream idle timeout`() = runTest {
        provider.stream {
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", "hi"))
            while (true) {
                delay(500.milliseconds)
                emit(StreamChunk.TextDelta("text", ""))
            }
        }

        val error = runCatching {
            runToEnd(
                request(
                    retry = RetryPolicy.NONE,
                    timeouts = AgentTimeouts(firstChunk = 10.seconds, chunkIdle = 2.seconds),
                )
            )
        }.exceptionOrNull()

        assertTrue(error is StreamTimeoutException)
        assertEquals(StreamTimeoutPhase.CHUNK_IDLE, (error as StreamTimeoutException).phase)
    }

    @Test
    fun `server tool execution uses serverToolIdle timeout instead of shorter chunkIdle`() = runTest {
        provider.stream {
            emit(StreamChunk.ServerToolStart("st-1", "web_search"))
            delay(4.seconds)
            emit(StreamChunk.ServerToolEnd("st-1", status = ServerToolStatus.COMPLETED))
            text("found it")
            finish()
        }

        val finished = runToEnd(
            request(
                retry = RetryPolicy.NONE,
                timeouts = AgentTimeouts(
                    firstChunk = 10.seconds,
                    chunkIdle = 2.seconds,
                    serverToolIdle = 6.seconds,
                ),
            )
        ).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("found it"), finished.message.texts())
    }

    @Test
    fun `stalled non-streaming request times out and retries`() = runTest {
        provider.resultAction { awaitCancellation() }
        provider.result(UIMessage.assistant("ok"))

        val events = runToEnd(
            request(
                stream = false,
                retry = RetryPolicy.CHAT,
                timeouts = AgentTimeouts(nonStreaming = 3.seconds),
            )
        )

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        val cause = retrying.attempt.cause as StreamTimeoutException
        assertEquals(StreamTimeoutPhase.NON_STREAMING, cause.phase)
        assertEquals(listOf("ok"), events.finished().message.texts())
        assertEquals(2, provider.requests.size)
    }
}

/** 按调用顺序依次返回预设的响应，并记录每次请求 */
private class FakeProvider : Provider<ProviderSetting> {
    data class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

    val requests = mutableListOf<Request>()
    private val streams = ArrayDeque<suspend FlowCollector<StreamChunk>.() -> Unit>()
    private val results = ArrayDeque<suspend () -> TextGenerationResult>()

    fun stream(block: suspend FlowCollector<StreamChunk>.() -> Unit) {
        streams += block
    }

    fun result(message: UIMessage, usage: TokenUsage? = null) {
        results += { TextGenerationResult(id = "result", model = "test-model", message = message, usage = usage) }
    }

    fun resultAction(block: suspend () -> TextGenerationResult) {
        results += block
    }

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        requests += Request(messages, params)
        return results.removeFirst().invoke()
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        requests += Request(messages, params)
        val block = streams.removeFirst()
        return flow { block() }
    }
}

private class RecordingHooks(private val model: Model) : AgentHooks {
    val prepared = mutableListOf<List<UIMessage>>()
    val newPartsFrom = mutableListOf<Int>()

    override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
        prepared += messages
        return StepRequest(messages, TextGenerationParams(model = model))
    }

    override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
        this.newPartsFrom += newPartsFrom
        return message
    }
}

/** 依次返回预设的 pending parts，用完后返回空 */
private class PendingHooks(
    delegate: AgentHooks,
    vararg batches: List<UIMessagePart>,
) : AgentHooks by delegate {
    private val batches = ArrayDeque(batches.toList())
    var calls = 0

    override suspend fun pendingParts(): List<UIMessagePart> {
        calls++
        return batches.removeFirstOrNull().orEmpty()
    }
}

private fun notice(name: String) = UIMessagePart.Notice(title = name, text = "<notice>$name</notice>")

private suspend fun FlowCollector<StreamChunk>.text(text: String, id: String = "text") {
    emit(StreamChunk.TextStart(id))
    emit(StreamChunk.TextDelta(id, text))
    emit(StreamChunk.TextEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.toolCall(id: String, name: String, input: String = "{}") {
    emit(StreamChunk.ToolCallStart(id, name))
    emit(StreamChunk.ToolCallDelta(id, inputDelta = input))
    emit(StreamChunk.ToolCallEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.usage(prompt: Int, completion: Int) {
    emit(StreamChunk.Usage(TokenUsage(promptTokens = prompt, completionTokens = completion)))
}

private suspend fun FlowCollector<StreamChunk>.finish() {
    emit(StreamChunk.Finish(finishReason = "stop"))
}

private fun tool(
    name: String,
    needsApproval: Boolean = false,
    execute: suspend (JsonElement) -> List<UIMessagePart> = { ok() },
) = Tool(name = name, description = name, needsApproval = { needsApproval }, execute = execute)

private fun ok() = listOf(UIMessagePart.Text("ok"))

private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

private fun UIMessage.tool(id: String) = getTools().single { it.toolCallId == id }

private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

private fun UIMessage.withApproval(id: String, state: ToolApprovalState) = copy(
    parts = parts.map { part ->
        if (part is UIMessagePart.Tool && part.toolCallId == id) part.copy(approvalState = state) else part
    }
)

private fun UIMessagePart.Tool.outputText() =
    output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

private fun List<AgentEvent>.finished() = last() as AgentEvent.Finished

private fun List<AgentEvent>.messageIds() =
    filterIsInstance<AgentEvent.MessageUpdated>().map { it.message.id }.toSet()
