package me.rerere.rikkahub.service

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.ui.UIMessage
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * 生成期间用 [save] 把进度存进数据库。平时等这一轮结束才落库，中途进程崩溃或被杀时整轮的操作都没了 (#2377)。
 *
 * 工具开始和结束时尽快存：命令可能已经产生了效果，重新打开后要知道它执行过，「继续」时才不会重做。
 * 其他时候隔 [interval] 存一次，包括生成到一半的内容；真的中断了，重新打开后会说明这条回复没有完成。
 */
internal fun Flow<AgentEvent>.withCheckpoints(
    interval: Duration = 10.seconds,
    timeSource: TimeSource = TimeSource.Monotonic,
    save: suspend () -> Unit,
): Flow<AgentEvent> = flow {
    coroutineScope {
        val toolProgress = Channel<Unit>(Channel.CONFLATED)
        val saving = launch {
            while (true) {
                withTimeoutOrNull(interval) { toolProgress.receive() }
                val cost = timeSource.measureTime { save() }
                // 回复越长存一次越慢，按耗时拉开间隔，工具调用很密时也不拖慢生成；期间的进度等间隔过了一起存
                delay((cost * 50).coerceAtMost(interval))
            }
        }
        var savedProgress = 0
        collect { event ->
            emit(event)
            if (event !is AgentEvent.MessageUpdated) return@collect
            val progress = event.message.toolProgress()
            if (progress == savedProgress) return@collect
            savedProgress = progress
            toolProgress.trySend(Unit)
        }
        saving.cancel()
    }
}

/** 有工具开始或结束时才变：执行期间消息也可能更新，不能每次都存 */
private fun UIMessage.toolProgress(): Int = getTools().sumOf { tool ->
    (if (tool.startedAt != null) 1 else 0) + (if (tool.isExecuted) 1 else 0)
}
