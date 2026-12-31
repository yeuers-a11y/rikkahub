package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal class PausableTimeoutException(val timeoutMillis: Long) :
    CancellationException("Operation timed out after ${timeoutMillis}ms")

/**
 * 可暂停执行预算计时器：等待用户审批时调用 [pause] 冻结剩余时间，审批完成后 [resume] 继续计时，
 * 避免用户阅读审批卡片期间误触发脚本或并行子调用超时。支持并发重入（引用计数）。
 */
internal class PausableDeadline(
    private val budgetMillis: Long,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private var activeElapsedMs: Long = 0L
    private var activeSinceMs: Long? = nowMs()
    private var pauseDepth: Int = 0
    private var resumeSignal = CompletableDeferred<Unit>()

    fun pause() {
        synchronized(lock) {
            if (pauseDepth == 0) {
                activeSinceMs?.let { started ->
                    activeElapsedMs += (nowMs() - started).coerceAtLeast(0L)
                }
                activeSinceMs = null
                if (resumeSignal.isCompleted) {
                    resumeSignal = CompletableDeferred()
                }
            }
            pauseDepth++
        }
    }

    fun resume() {
        val toComplete = synchronized(lock) {
            if (pauseDepth <= 0) return
            pauseDepth--
            if (pauseDepth == 0) {
                activeSinceMs = nowMs()
                resumeSignal
            } else {
                null
            }
        }
        toComplete?.complete(Unit)
    }

    fun remainingMillis(): Long = synchronized(lock) {
        val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
        (budgetMillis - (activeElapsedMs + running)).coerceAtLeast(0L)
    }

    internal fun activeElapsedMillis(): Long = synchronized(lock) {
        val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
        activeElapsedMs + running
    }

    fun isPaused(): Boolean = synchronized(lock) { pauseDepth > 0 }

    suspend fun awaitExpiration() {
        awaitActiveTarget(budgetMillis)
    }

    /**
     * 在当前总截止时间与 [childBudgetMillis] 的双重限制下运行 [block]；
     * 若期间其他并行分支触发 [pause]，本子调用计时同步冻结，不会在等待期间被误判超时。
     */
    suspend fun <T> withChildTimeout(childBudgetMillis: Long, block: suspend () -> T): T {
        val normalizedBudget = childBudgetMillis.coerceAtLeast(1L)
        val (startActive, pausedNow) = synchronized(lock) {
            val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
            (activeElapsedMs + running) to (pauseDepth > 0)
        }
        val childTarget = if (Long.MAX_VALUE - startActive < normalizedBudget) {
            Long.MAX_VALUE
        } else {
            startActive + normalizedBudget
        }
        val targetActive = minOf(budgetMillis, childTarget)
        val effectiveBudget = (targetActive - startActive).coerceAtLeast(1L)
        if (!pausedNow && targetActive <= startActive) {
            throw PausableTimeoutException(effectiveBudget)
        }
        val timedOut = AtomicBoolean(false)
        return try {
            coroutineScope {
                val task = async { block() }
                val timer = launch {
                    awaitActiveTarget(targetActive)
                    timedOut.set(true)
                    task.cancel(PausableTimeoutException(effectiveBudget))
                }
                try {
                    task.await()
                } finally {
                    timer.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (timedOut.get() && currentCoroutineContext().isActive) {
                throw PausableTimeoutException(effectiveBudget)
            }
            throw e
        }
    }

    private suspend fun awaitActiveTarget(targetActiveMs: Long) {
        while (true) {
            val (paused, signal, remaining) = synchronized(lock) {
                val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
                val rem = (targetActiveMs - (activeElapsedMs + running)).coerceAtLeast(0L)
                Triple(pauseDepth > 0, resumeSignal, rem)
            }
            if (paused) {
                signal.await()
            } else {
                if (remaining <= 0L) return
                delay(remaining)
            }
        }
    }
}
