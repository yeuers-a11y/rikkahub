package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.core.sum
import me.rerere.ai.core.toErrorMessageParts
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// 输出为空的工具会被当成没执行过，之后每一步都会再执行一次，所以换成占位文本
private const val EMPTY_TOOL_OUTPUT = "(no output)"
private const val MAX_TOOL_ERROR_CHARS = 32 * 1024
private const val MAX_ERROR_FRAMES = 5
private const val MAX_ERROR_CAUSES = 3
private const val MAX_LISTED_TOOLS = 50

// 一次预览最多合并的分片数：服务端持续成批推送时也能定期刷新界面
private const val MAX_CHUNKS_PER_PREVIEW = 256

// 同一组并发执行的工具数上限
private const val MAX_CONCURRENT_TOOLS = 8

private class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

private sealed interface StreamPollResult {
    data class Chunk(val chunk: StreamChunk) : StreamPollResult
    data object Closed : StreamPollResult
}

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    private val events: FlowCollector<AgentEvent>,
) {
    private val history: List<UIMessage>

    // 本轮的助手消息；新的一轮在第一次请求模型时才创建
    private var message: UIMessage?

    init {
        val last = request.messages.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) {
            history = request.messages.dropLast(1)
            message = last
        } else {
            history = request.messages
            message = null
        }
    }

    suspend fun run() {
        var steps = 0
        while (true) {
            val current = message
            var toolsExecuted = false
            if (current != null && current.getTools().any { !it.isExecuted }) {
                val pending = requestApprovals(current)
                if (pending.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(pending))
                executeTools()
                toolsExecuted = true
            } else if (current != null && steps > 0) {
                return finish(AgentFinishReason.Completed)
            }
            if (steps == request.maxSteps) return finish(AgentFinishReason.StepLimitReached)
            // 只在刚执行完工具时问：接着一条已经执行完的消息继续时不问，否则暂停之后再运行又会立刻暂停
            if (toolsExecuted && hooks.shouldPause(checkNotNull(message))) return finish(AgentFinishReason.Paused)
            generateStep()
            steps++
        }
    }

    // 新的工具调用按定义判断是否需要审批，需要的标为 Pending；返回仍在等待审批的调用
    private suspend fun requestApprovals(current: UIMessage): Set<String> {
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted &&
                    part.approvalState == ToolApprovalState.Auto &&
                    findTool(part.toolName)?.needsApproval?.invoke(part.inputAsJson()) == true
                ) {
                    part.copy(approvalState = ToolApprovalState.Pending)
                } else {
                    part
                }
            }
        )
        if (updated != current) update(updated)
        return updated.getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId }
    }

    private suspend fun generateStep() {
        appendPendingParts()
        val current = message
        val step = hooks.prepareStep(if (current == null) history else history + current)
        val params = step.params.copy(tools = request.tools)
        // 只带着追加内容创建的消息还没有模型 id
        val base = current?.let { it.copy(modelId = it.modelId ?: params.model.id) } ?: UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = params.model.id,
        )
        val generated = if (request.stream) {
            stream(step.messages, params, base)
        } else {
            generate(step.messages, params, base)
        }
        update(hooks.finishStep(generated, newPartsFrom = base.parts.size).copy(finishedAt = now()))
    }

    // 续写普通回复时最后一个 part 不是执行完的工具或通知，这时追加会把续写变成新的一轮
    private suspend fun appendPendingParts() {
        val current = message
        if (current != null && !current.parts.lastOrNull().isModelsTurn()) return
        val parts = hooks.pendingParts()
        if (parts.isEmpty()) return
        val base = current ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        update(base.copy(parts = base.parts + parts))
    }

    private suspend fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始（merge 只适合同一次请求内的快照），再与之前的步骤累加。
        val stepStart = base.copy(usage = null, generationTimeMs = null)
        return try {
            withRetry(request.retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
                // 每次重试都从本步开始时的消息重新合并，不会把重试的响应接在已经展示的半截回复后面；
                // 各次尝试共用同一个消息 id，调用方直接覆盖即可。
                val handler = StreamChunkHandler(params.model)
                var attempt = stepStart
                var firstChunk: TimeMark? = null
                val openServerTools = mutableSetOf<String>()
                coroutineScope {
                    val channel = request.provider
                        .streamText(request.providerSetting, messages, params)
                        .produceIn(this)
                    try {
                        while (true) {
                            val phase = when {
                                firstChunk == null -> StreamTimeoutPhase.FIRST_CHUNK
                                openServerTools.isNotEmpty() -> StreamTimeoutPhase.SERVER_TOOL
                                else -> StreamTimeoutPhase.CHUNK_IDLE
                            }
                            val timeout = when (phase) {
                                StreamTimeoutPhase.FIRST_CHUNK -> request.timeouts.firstChunk
                                StreamTimeoutPhase.SERVER_TOOL -> request.timeouts.serverToolIdle
                                StreamTimeoutPhase.CHUNK_IDLE -> request.timeouts.chunkIdle
                                StreamTimeoutPhase.NON_STREAMING -> request.timeouts.nonStreaming
                            }
                            val first = pollNextMeaningfulChunk(channel, timeout, phase) ?: break
                            // 已经到达、还没处理的分片一起合并，只发一次预览：处理跟得上时逐个分片更新，
                            // 跟不上时（长回复、预览转换变慢、服务端成批推送）自动合批，不会越积越慢
                            val batch = drainReadyChunks(channel, first)
                            for (chunk in batch) {
                                when (chunk) {
                                    is StreamChunk.ServerToolStart -> openServerTools += chunk.id
                                    is StreamChunk.ServerToolEnd -> openServerTools -= chunk.id
                                    else -> Unit
                                }
                            }
                            try {
                                val mark = firstChunk ?: TimeSource.Monotonic.markNow().also { firstChunk = it }
                                for (chunk in batch.coalesceDeltas()) {
                                    attempt = handler.handle(listOf(attempt), chunk).single()
                                }
                                preview(attempt.withStepStats(base, mark.elapsedNow()), newPartsFrom = base.parts.size)
                            } catch (e: CancellationException) {
                                if (!currentCoroutineContext().isActive) throw e
                                throw StreamChunkHandlingException(e)
                            } catch (e: Throwable) {
                                // 合并失败或下游处理失败都不是网络故障，不能重放模型请求
                                throw StreamChunkHandlingException(e)
                            }
                        }
                    } finally {
                        channel.cancel()
                    }
                }
                attempt.withStepStats(base, firstChunk?.elapsedNow() ?: Duration.ZERO)
            }
        } catch (e: StreamChunkHandlingException) {
            throw e.cause
        }
    }

    private suspend fun pollNextMeaningfulChunk(
        channel: ReceiveChannel<StreamChunk>,
        timeout: Duration,
        phase: StreamTimeoutPhase,
    ): StreamChunk? {
        val result = if (timeout.isInfinite()) {
            receiveNextMeaningful(channel)
        } else {
            withTimeoutOrNull(timeout) { receiveNextMeaningful(channel) }
                ?: run {
                    channel.cancel()
                    throw StreamTimeoutException(phase = phase, timeout = timeout)
                }
        }
        return when (result) {
            is StreamPollResult.Chunk -> result.chunk
            StreamPollResult.Closed -> null
        }
    }

    // 不挂起地取出通道里已经缓冲的有效分片；通道关闭或出错时停下，留给下一次 poll 处理
    private fun drainReadyChunks(channel: ReceiveChannel<StreamChunk>, first: StreamChunk): List<StreamChunk> {
        var batch: MutableList<StreamChunk>? = null
        while ((batch?.size ?: 1) < MAX_CHUNKS_PER_PREVIEW) {
            val next = channel.tryReceive().getOrNull() ?: break
            if (!next.isMeaningfulProgress()) continue
            (batch ?: mutableListOf(first).also { batch = it }) += next
        }
        return batch ?: listOf(first)
    }

    private suspend fun receiveNextMeaningful(channel: ReceiveChannel<StreamChunk>): StreamPollResult {
        while (true) {
            val received = channel.receiveCatching()
            if (received.isClosed) {
                received.exceptionOrNull()?.let { throw it }
                return StreamPollResult.Closed
            }
            val chunk = received.getOrThrow()
            if (chunk.isMeaningfulProgress()) return StreamPollResult.Chunk(chunk)
        }
    }

    private suspend fun generate(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        val timeout = request.timeouts.nonStreaming
        val result = withRetry(request.retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
            requestMark = TimeSource.Monotonic.markNow()
            if (timeout.isInfinite()) {
                request.provider.generateText(request.providerSetting, messages, params)
            } else {
                withTimeoutOrNull(timeout) {
                    request.provider.generateText(request.providerSetting, messages, params)
                } ?: throw StreamTimeoutException(
                    phase = StreamTimeoutPhase.NON_STREAMING,
                    timeout = timeout,
                )
            }
        }
        val requestTime = requestMark.elapsedNow()
        // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
        // 一次请求只有一份 usage；没有返回时保持为空，累加时沿用之前步骤的统计
        val generated = base.copy(
            parts = base.parts + result.message.parts,
            annotations = result.message.annotations.ifEmpty { base.annotations },
            modelId = params.model.id,
            usage = result.usage,
        ).finishReasoning().withStepStats(base, requestTime)
        preview(generated, newPartsFrom = base.parts.size)
        return generated
    }

    /**
     * 按调用顺序执行，每执行完一个就更新一次，中途取消时已经执行的结果不会丢。
     * 相邻的、声明了 [me.rerere.ai.core.Tool.concurrencySafe] 的调用（只读搜索、读文件这类）并发执行，
     * 每组最多 [MAX_CONCURRENT_TOOLS] 个；其余调用和它们之间保持原来的先后顺序。
     */
    private suspend fun executeTools() {
        val tools = checkNotNull(message).getTools().filter { !it.isExecuted }
        var index = 0
        while (index < tools.size) {
            var end = index
            while (end < tools.size && end - index < MAX_CONCURRENT_TOOLS && canRunConcurrently(tools[end])) end++
            if (end - index >= 2) {
                executeConcurrently(tools.subList(index, end))
                index = end
            } else {
                executeOne(tools[index])
                index++
            }
        }
    }

    private suspend fun executeOne(tool: UIMessagePart.Tool) {
        // 只给真正运行的工具计时；开始时先写一次，界面才能在执行中实时显示耗时
        val runs = tool.approvalState.runs()
        if (runs) updateTools(setOf(tool.toolCallId)) { it.copy(startedAt = Clock.System.now(), finishedAt = null) }
        val output = execute(tool)
        updateTools(setOf(tool.toolCallId)) {
            it.copy(output = output, finishedAt = if (runs) Clock.System.now() else it.finishedAt)
        }
    }

    // 工具在子协程里执行，结果经通道交回当前协程再更新：Flow 只能从收集它的协程发出事件，更新也不会互相覆盖
    private suspend fun executeConcurrently(batch: List<UIMessagePart.Tool>) {
        val startedAt = Clock.System.now()
        updateTools(batch.mapTo(HashSet()) { it.toolCallId }) { it.copy(startedAt = startedAt, finishedAt = null) }
        coroutineScope {
            val results = Channel<Pair<String, List<UIMessagePart>>>(Channel.UNLIMITED)
            for (tool in batch) {
                launch { results.send(tool.toolCallId to runTool(tool)) }
            }
            repeat(batch.size) {
                val (toolCallId, output) = results.receive()
                updateTools(setOf(toolCallId)) { it.copy(output = output, finishedAt = Clock.System.now()) }
            }
        }
    }

    private fun canRunConcurrently(tool: UIMessagePart.Tool): Boolean {
        if (!tool.approvalState.runs()) return false
        val definition = findTool(tool.toolName) ?: return false
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }.getOrNull() ?: return false
        return runCatching { definition.concurrencySafe(args) }.getOrDefault(false)
    }

    private suspend fun updateTools(toolCallIds: Set<String>, transform: (UIMessagePart.Tool) -> UIMessagePart.Tool) {
        val current = checkNotNull(message)
        update(
            current.copy(
                parts = current.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.toolCallId in toolCallIds) transform(part) else part
                }
            )
        )
    }

    private suspend fun execute(tool: UIMessagePart.Tool): List<UIMessagePart> =
        when (val state = tool.approvalState) {
            is ToolApprovalState.Denied -> errorOutput(
                "Tool execution denied by user. Reason: ${state.reason.ifBlank { "No reason provided" }}"
            )

            is ToolApprovalState.Answered -> listOf(UIMessagePart.Text(state.answer))
            ToolApprovalState.Auto, ToolApprovalState.Approved -> runTool(tool)
            ToolApprovalState.Pending -> error("Tool ${tool.toolCallId} is still waiting for approval")
        }

    private suspend fun runTool(tool: UIMessagePart.Tool): List<UIMessagePart> {
        // 名字写错、参数不是 JSON 是模型自己能改正的错误：直接告诉它怎么改，不附堆栈
        val definition = findTool(tool.toolName) ?: return errorOutput(unknownToolMessage(tool.toolName))
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
            .getOrElse {
                return errorOutput(
                    "Invalid tool arguments JSON for ${tool.toolName}: ${it.message}. " +
                        "Call the tool again with a single valid JSON object as its arguments."
                )
            }
        return try {
            definition.execute(args).ifEmpty { listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT)) }
        } catch (e: ToolExecutionException) {
            // 工具主动上报的业务/协议错误：保留错误信号、错误码与原始载荷，并对超大错误体做硬截断保护上下文
            e.toErrorMessageParts(maxChars = MAX_TOOL_ERROR_CHARS)
        } catch (e: CancellationException) {
            // 只有协程本身被取消（如用户主动停止生成）才向上传播；工具内部超时/取消转成工具错误交给助手反馈
            if (!currentCoroutineContext().isActive) throw e
            errorOutput("[${e.javaClass.name}] ${e.message ?: "Tool execution timed out or was cancelled"}")
        } catch (e: Throwable) {
            errorOutput(e.toToolErrorText())
        }
    }

    private fun unknownToolMessage(name: String): String {
        val available = request.tools.map { it.name }
        return buildString {
            append("Tool $name not found.")
            if (available.isEmpty()) {
                append(" No tools are available in this conversation.")
            } else {
                append(" Available tools: ")
                append(available.take(MAX_LISTED_TOOLS).joinToString(", "))
                if (available.size > MAX_LISTED_TOOLS) append(", ... (${available.size - MAX_LISTED_TOOLS} more)")
            }
        }
    }

    private fun findTool(name: String) = request.tools.find { it.name == name }

    private suspend fun update(updated: UIMessage) {
        message = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, newPartsFrom: Int) {
        events.emit(AgentEvent.MessageUpdated(hooks.previewStep(generating, newPartsFrom)))
    }

    private suspend fun finish(reason: AgentFinishReason) {
        events.emit(AgentEvent.Finished(checkNotNull(message), reason))
    }
}

private fun UIMessagePart?.isModelsTurn() =
    (this is UIMessagePart.Tool && isExecuted) || this is UIMessagePart.Notice

private fun StreamChunk.isMeaningfulProgress(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty() || metadata != null
    is StreamChunk.ReasoningDelta -> text.isNotEmpty() || metadata != null
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty() || metadata != null
    is StreamChunk.ImageDelta -> data.isNotEmpty() || metadata != null
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotEmpty()
    else -> true
}

private fun errorOutput(error: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject { put("error", error) }.toString()))

private fun ToolApprovalState.runs() = this == ToolApprovalState.Auto || this == ToolApprovalState.Approved

/**
 * 工具抛出的意外异常写给模型看的内容：类型、消息、cause 链和最上面几帧。
 * 完整堆栈动辄几十上百帧（协程、OkHttp 的调用链），对模型没有帮助，只会占满上下文。
 */
internal fun Throwable.toToolErrorText(): String {
    val error = this
    val text = buildString {
        append('[').append(error.javaClass.name).append("] ").append(error.message.orEmpty())
        val seen = HashSet<Throwable>().apply { add(error) }
        var cause = error.cause
        var depth = 0
        while (cause != null && seen.add(cause) && depth < MAX_ERROR_CAUSES) {
            append("\nCaused by: [").append(cause.javaClass.name).append("] ").append(cause.message.orEmpty())
            cause = cause.cause
            depth++
        }
        error.stackTrace.take(MAX_ERROR_FRAMES).forEach { append("\n\tat ").append(it) }
    }
    return if (text.length > MAX_TOOL_ERROR_CHARS) text.take(MAX_TOOL_ERROR_CHARS) + "\n[truncated]" else text
}

/**
 * 把同一个 part 上连续的增量分片合成一个，结果与逐个交给 [StreamChunkHandler] 完全相同，
 * 但长文本、长工具参数只拼接一次字符串，不必每个分片都复制一遍已有内容。
 * metadata 取最后一个非空值，推理类型取最后一个，与逐个合并的覆盖规则一致。
 */
internal fun List<StreamChunk>.coalesceDeltas(): List<StreamChunk> {
    if (size < 2) return this
    val result = ArrayList<StreamChunk>(size)
    var start = 0
    while (start < size) {
        val first = this[start]
        var end = start + 1
        while (end < size && canCoalesce(first, this[end])) end++
        result += if (end - start == 1) first else mergeDeltas(subList(start, end))
        start = end
    }
    return result
}

private fun canCoalesce(first: StreamChunk, next: StreamChunk): Boolean = when (first) {
    is StreamChunk.TextDelta -> next is StreamChunk.TextDelta && next.id == first.id
    is StreamChunk.ReasoningDelta -> next is StreamChunk.ReasoningDelta && next.id == first.id
    is StreamChunk.ToolCallDelta -> next is StreamChunk.ToolCallDelta && next.id == first.id
    else -> false
}

private fun mergeDeltas(run: List<StreamChunk>): StreamChunk = when (val first = run.first()) {
    is StreamChunk.TextDelta -> {
        val deltas = run.map { it as StreamChunk.TextDelta }
        StreamChunk.TextDelta(
            id = first.id,
            text = deltas.joinToString("") { it.text },
            metadata = deltas.lastOrNull { it.metadata != null }?.metadata,
        )
    }

    is StreamChunk.ReasoningDelta -> {
        val deltas = run.map { it as StreamChunk.ReasoningDelta }
        StreamChunk.ReasoningDelta(
            id = first.id,
            text = deltas.joinToString("") { it.text },
            metadata = deltas.lastOrNull { it.metadata != null }?.metadata,
            reasoningType = deltas.last().reasoningType,
        )
    }

    is StreamChunk.ToolCallDelta -> {
        val deltas = run.map { it as StreamChunk.ToolCallDelta }
        StreamChunk.ToolCallDelta(
            id = first.id,
            toolNameDelta = deltas.joinToString("") { it.toolNameDelta },
            inputDelta = deltas.joinToString("") { it.inputDelta },
            metadata = deltas.lastOrNull { it.metadata != null }?.metadata,
        )
    }

    else -> error("Unsupported chunk for coalescing: $first")
}

// 把本步的 usage 和生成耗时累加到之前步骤的统计上；接收者只带本步的 usage
private fun UIMessage.withStepStats(stepBase: UIMessage, stepTime: Duration): UIMessage = copy(
    usage = stepBase.usage.sum(usage),
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
    // 上下文占用只看最后一次请求，usage 是多步累计值；本步没返回 usage 时沿用之前步骤的
    lastUsage = usage ?: stepBase.lastUsage,
    stepCount = (stepBase.stepCount ?: 0) + 1,
)

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
