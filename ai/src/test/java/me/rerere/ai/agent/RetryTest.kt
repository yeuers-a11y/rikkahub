package me.rerere.ai.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RetryTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `io failures are retried with doubling delays`() = runTest {
        var calls = 0
        val attempts = mutableListOf<RetryAttempt>()

        val result = withRetry(RetryPolicy.NETWORK, onRetry = { attempts += it }) {
            calls++
            if (calls < 3) throw IOException("timeout")
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(listOf(1, 2), attempts.map { it.retry })
        assertEquals(listOf(1.seconds, 2.seconds), attempts.map { it.delay })
        assertEquals(3_000L, currentTime)
    }

    @Test
    fun `gives up after max retries`() = runTest {
        var calls = 0

        val error = runCatching {
            withRetry(RetryPolicy.NETWORK) {
                calls++
                throw IOException("offline")
            }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(4, calls)
    }

    @Test
    fun `other errors are thrown without retrying`() = runTest {
        var calls = 0

        val error = runCatching {
            withRetry(RetryPolicy.NETWORK) {
                calls++
                throw IllegalStateException("bad request")
            }
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(1, calls)
    }

    @Test
    fun `io failure caused by cancellation is not retried`() = runTest {
        var calls = 0

        val job = launch {
            withRetry(RetryPolicy(maxRetries = 3, initialDelay = Duration.ZERO)) {
                calls++
                // 停止生成时，底层连接会以 IOException("Canceled") 结束请求
                currentCoroutineContext().cancel()
                throw IOException("Canceled")
            }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, calls)
    }

    @Test
    fun `chat policy retries transient http errors up to two times`() = runTest {
        var calls = 0
        val attempts = mutableListOf<RetryAttempt>()

        val error = runCatching {
            withRetry(RetryPolicy.CHAT, onRetry = { attempts += it }) {
                calls++
                throw HttpException("rate limit", statusCode = 429)
            }
        }.exceptionOrNull()

        assertTrue(error is HttpException)
        assertEquals(3, calls)
        assertEquals(listOf(1, 2), attempts.map { it.retry })
        assertEquals(listOf(2, 2), attempts.map { it.maxRetries })
    }

    @Test
    fun `chat policy does not retry client errors like 401 or 400`() = runTest {
        var calls = 0

        val error = runCatching {
            withRetry(RetryPolicy.CHAT) {
                calls++
                throw HttpException("invalid api key", statusCode = 401)
            }
        }.exceptionOrNull()

        assertTrue(error is HttpException)
        assertEquals(1, calls)
    }

    @Test
    fun `chat policy retries internal timeout and serialization errors`() = runTest {
        var calls = 0

        val result = withRetry(RetryPolicy.CHAT) {
            calls++
            when (calls) {
                1 -> withTimeout(10) { delay(100) }
                2 -> throw SerializationException("truncated chunk")
                else -> "recovered"
            }
        }

        assertEquals("recovered", result)
        assertEquals(3, calls)
    }

    @Test
    fun `chat policy retries stream stall timeout exception`() = runTest {
        var calls = 0

        val result = withRetry(RetryPolicy.CHAT) {
            calls++
            if (calls == 1) {
                throw StreamTimeoutException(StreamTimeoutPhase.CHUNK_IDLE, 45.seconds)
            }
            "recovered"
        }

        assertEquals("recovered", result)
        assertEquals(2, calls)
    }

    @Test
    fun `tool policy retries io errors up to two times but not file not found`() = runTest {
        var ioCalls = 0
        val recovered = withRetry(RetryPolicy.TOOL) {
            ioCalls++
            if (ioCalls < 3) throw IOException("sftp broken pipe")
            "sent"
        }
        assertEquals("sent", recovered)
        assertEquals(3, ioCalls)

        var missingCalls = 0
        val missingError = runCatching {
            withRetry(RetryPolicy.TOOL) {
                missingCalls++
                throw FileNotFoundException("/workspace/missing.pdf")
            }
        }.exceptionOrNull()
        assertTrue(missingError is FileNotFoundException)
        assertEquals(1, missingCalls)
    }

    @Test
    fun `server retry after within limit is honored even above max delay`() = runTest {
        var calls = 0
        val attempts = mutableListOf<RetryAttempt>()

        val result = withRetry(RetryPolicy.CHAT, onRetry = { attempts += it }) {
            calls++
            if (calls == 1) throw HttpException("slow down", statusCode = 429, retryAfterMs = 20_000L)
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(listOf(20.seconds), attempts.map { it.delay })
        assertEquals(20_000L, currentTime)
    }

    @Test
    fun `server retry after beyond limit fails fast`() = runTest {
        var calls = 0

        val error = runCatching {
            withRetry(RetryPolicy.CHAT) {
                calls++
                throw HttpException("quota window", statusCode = 429, retryAfterMs = 120_000L)
            }
        }.exceptionOrNull()

        assertTrue(error is HttpException)
        assertEquals(1, calls)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `insufficient quota is not retried even with 429`() = runTest {
        var calls = 0

        runCatching {
            withRetry(RetryPolicy.CHAT) {
                calls++
                throw HttpException("You exceeded your current quota", statusCode = 429, errorCode = "insufficient_quota")
            }
        }

        assertEquals(1, calls)
    }

    @Test
    fun `x-should-retry overrides status code`() {
        assertEquals(false, isRetryableProviderError(HttpException("busy", statusCode = 503, shouldRetry = false)))
        assertEquals(true, isRetryableProviderError(HttpException("conflict", statusCode = 400, shouldRetry = true)))
    }

    @Test
    fun `jitter shortens backoff by at most the configured ratio`() {
        val policy = RetryPolicy(maxRetries = 3, initialDelay = 1.seconds, maxDelay = 8.seconds, jitter = 0.25)

        assertEquals(750.milliseconds, retryBackoff(policy, retry = 1, random = FixedRandom(1.0)))
        assertEquals(2.seconds, retryBackoff(policy, retry = 2, random = FixedRandom(0.0)))
        assertEquals(7.seconds, retryBackoff(policy, retry = 5, random = FixedRandom(0.5)))
    }

    private class FixedRandom(private val value: Double) : kotlin.random.Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextDouble(): Double = value
    }
}
