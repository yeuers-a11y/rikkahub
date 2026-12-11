package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/**
 * 可暂停执行预算计时器：等待用户审批时调用 [pause] 冻结剩余时间，审批完成后 [resume] 继续计时，
 * 避免用户阅读审批卡片期间误触发脚本超时。支持并发重入（引用计数）。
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

    fun isPaused(): Boolean = synchronized(lock) { pauseDepth > 0 }

    suspend fun awaitExpiration() {
        while (true) {
            val (paused, signal, remaining) = synchronized(lock) {
                val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
                val rem = (budgetMillis - (activeElapsedMs + running)).coerceAtLeast(0L)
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
