package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class McpToolCallTimeoutTest {
    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    @Test
    fun finishesNormallyWithinIdleTimeout() = runTest {
        val result = withIdleTimeout(10.seconds, clockMillis = clock()) {
            delay(5_000)
            "done"
        }
        assertEquals("done", result)
    }

    @Test
    fun cancelsWhenNoProgressArrives() = runTest {
        try {
            withIdleTimeout(10.seconds, clockMillis = clock()) {
                delay(60_000)
                "late"
            }
            fail("expected idle timeout")
        } catch (e: McpToolIdleTimeoutException) {
            assertTrue(e.message!!.contains("timed out"))
        }
        assertEquals(10_000L, testScheduler.currentTime)
    }

    @Test
    fun progressKeepsLongCallAlive() = runTest {
        val result = withIdleTimeout(10.seconds, clockMillis = clock()) { touch ->
            repeat(6) {
                delay(8_000)
                touch()
            }
            "finished after 48s"
        }
        assertEquals("finished after 48s", result)
    }

    @Test
    fun pausedTimeDoesNotCount() = runTest {
        var paused = true
        val result = withIdleTimeout(10.seconds, isPaused = { paused }, clockMillis = clock()) {
            delay(30_000) // 用户填写表单
            paused = false
            delay(5_000)
            "answered"
        }
        assertEquals("answered", result)
    }

    @Test
    fun idleAfterLastProgressStillTimesOut() = runTest {
        val started = CompletableDeferred<Unit>()
        try {
            withIdleTimeout(10.seconds, clockMillis = clock()) { touch ->
                delay(8_000)
                touch()
                started.complete(Unit)
                delay(60_000)
            }
            fail("expected idle timeout")
        } catch (_: McpToolIdleTimeoutException) {
        }
        assertTrue(started.isCompleted)
        assertEquals(18_000L, testScheduler.currentTime)
    }

    @Test
    fun timeoutsAreClampedAndMaxNeverBelowIdle() {
        assertEquals(McpToolTimeouts(120.seconds, 1_800.seconds), McpToolTimeouts.Default)
        assertEquals(McpToolTimeouts(10.seconds, 10.seconds), McpToolTimeouts.of(1, 1))
        assertEquals(McpToolTimeouts(600.seconds, 600.seconds), McpToolTimeouts.of(600, 300))
        assertEquals(McpToolTimeouts(3_600.seconds, 86_400.seconds), McpToolTimeouts.of(99_999, Int.MAX_VALUE))
    }
}
