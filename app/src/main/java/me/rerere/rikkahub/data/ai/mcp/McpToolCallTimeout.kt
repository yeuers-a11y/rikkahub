package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 工具调用空闲超时的默认值与取值范围（秒），下发配置 toolHarness.mcpToolIdleTimeoutSeconds 可覆盖 */
internal const val DEFAULT_MCP_TOOL_IDLE_TIMEOUT_SECONDS = 120
internal const val MIN_MCP_TOOL_IDLE_TIMEOUT_SECONDS = 10
internal const val MAX_MCP_TOOL_IDLE_TIMEOUT_SECONDS = 3_600

/** 单次工具调用的总时长上限（秒），下发配置 toolHarness.mcpToolMaxTimeoutSeconds 可覆盖 */
internal const val DEFAULT_MCP_TOOL_MAX_TIMEOUT_SECONDS = 1_800
internal const val MAX_MCP_TOOL_MAX_TIMEOUT_SECONDS = 86_400

/** 工具调用的两级超时：[idle] 内没有任何进度就取消，持续有进度也不能超过 [max] */
internal data class McpToolTimeouts(val idle: Duration, val max: Duration) {
    companion object {
        val Default = of(DEFAULT_MCP_TOOL_IDLE_TIMEOUT_SECONDS, DEFAULT_MCP_TOOL_MAX_TIMEOUT_SECONDS)

        /** 把配置里的秒数收拢到合法范围，总上限不小于空闲超时 */
        fun of(idleSeconds: Int, maxSeconds: Int): McpToolTimeouts {
            val idle = idleSeconds.coerceIn(MIN_MCP_TOOL_IDLE_TIMEOUT_SECONDS, MAX_MCP_TOOL_IDLE_TIMEOUT_SECONDS)
            val max = maxSeconds.coerceIn(idle, MAX_MCP_TOOL_MAX_TIMEOUT_SECONDS)
            return McpToolTimeouts(idle = idle.seconds, max = max.seconds)
        }
    }
}

/** 空闲超时触发时用来取消调用的异常，消息里带 "timed out"，上层据此归类为 timeout */
internal class McpToolIdleTimeoutException(idleTimeout: Duration) :
    CancellationException("No progress from the MCP server for ${idleTimeout.inWholeSeconds}s, request timed out")

/**
 * 运行 [block]，连续 [idleTimeout] 没有动静就取消它并抛出 [McpToolIdleTimeoutException]。
 *
 * [block] 拿到的 touch 回调每调用一次就重新计时（收到 notifications/progress 时调用）；
 * [isPaused] 为 true 的期间（例如正在等用户填写 elicitation 表单）不计入空闲时间。
 * [clockMillis] 是单调时钟，单测里换成虚拟时间。
 */
internal suspend fun <T> withIdleTimeout(
    idleTimeout: Duration,
    isPaused: () -> Boolean = { false },
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    block: suspend (touch: () -> Unit) -> T,
): T = coroutineScope {
    val lastActivity = AtomicLong(clockMillis())
    val work = async { block { lastActivity.set(clockMillis()) } }
    val watchdog = launch {
        while (true) {
            if (isPaused()) {
                lastActivity.set(clockMillis())
                delay(minOf(idleTimeout, PAUSED_POLL_INTERVAL))
                continue
            }
            val remaining = idleTimeout - (clockMillis() - lastActivity.get()).milliseconds
            if (remaining <= Duration.ZERO) {
                work.cancel(McpToolIdleTimeoutException(idleTimeout))
                return@launch
            }
            delay(remaining)
        }
    }
    try {
        work.await()
    } finally {
        watchdog.cancel()
    }
}

private val PAUSED_POLL_INTERVAL = 1.seconds
