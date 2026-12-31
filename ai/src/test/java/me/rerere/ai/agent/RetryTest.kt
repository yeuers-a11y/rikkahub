package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
                throw HttpException(
                    "You exceeded your current quota",
                    statusCode = 429,
                    errorCode = "insufficient_quota"
                )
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
    fun `failures to connect get more retries than interrupted responses`() = runTest {
        suspend fun callsWhenFailingWith(error: () -> Exception): Int {
            var calls = 0
            runCatching {
                withRetry(RetryPolicy.CHAT) {
                    calls++
                    throw error()
                }
            }
            return calls
        }

        assertEquals(6, callsWhenFailingWith { UnknownHostException("api.example.com") })
        assertEquals(6, callsWhenFailingWith { ConnectException("Failed to connect to /1.2.3.4:443") })
        assertEquals(6, callsWhenFailingWith { SocketTimeoutException("failed to connect to /1.2.3.4 (port 443)") })
        // 响应到一半断开或超时的，每重来一次都要重新计费
        assertEquals(3, callsWhenFailingWith { IOException("Connection reset") })
        assertEquals(3, callsWhenFailingWith { SocketTimeoutException("timeout") })
        assertEquals(3, callsWhenFailingWith { StreamTimeoutException(StreamTimeoutPhase.FIRST_CHUNK, 90.seconds) })
    }

    @Test
    fun `failures to connect do not use up the retries of other failures`() = runTest {
        var calls = 0
        val result = withRetry(RetryPolicy.CHAT) {
            when (++calls) {
                1, 4 -> throw IOException("Connection reset")
                2, 3, 5 -> throw UnknownHostException("api.example.com")
                else -> "ok"
            }
        }
        assertEquals("ok", result)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `waits for the network as long as it takes without using up retries`() = runTest {
        val network = FakeNetwork()
        val attempts = mutableListOf<RetryAttempt>()
        val restoredAfter = 3.hours + 20.seconds
        launch {
            delay(restoredAfter)
            network.online.value = true
        }
        var succeededAt = 0L

        withRetry(RetryPolicy.CHAT.copy(network = network), onRetry = { attempts += it }) {
            if (currentTime < restoredAfter.inWholeMilliseconds) {
                network.online.value = false
                throw UnknownHostException("api.example.com")
            }
            succeededAt = currentTime
        }

        assertTrue(attempts.dropLast(1).all { it.waitingForNetwork && it.retry == 0 })
        // 恢复后按第一次重试处理，缓一下再连
        assertEquals(1, attempts.last().retry)
        assertEquals(false, attempts.last().waitingForNetwork)
        assertTrue((succeededAt - restoredAfter.inWholeMilliseconds) in 0..1_000)
    }

    @Test
    fun `starts counting retries over after switching networks`() = runTest {
        val network = FakeNetwork()
        var calls = 0
        val switches = 4
        val error = runCatching {
            withRetry(RetryPolicy.CHAT.copy(network = network)) {
                // 一路上换了几次网，每次都断开正在进行的请求，之后网络稳定下来
                if (++calls <= switches) network.generation.value++
                throw SocketException("Software caused connection abort")
            }
        }.exceptionOrNull()
        assertTrue(error is SocketException)
        // 最后一次换网断开的请求，加上之后的 2 次重试
        assertEquals(switches + 2, calls)
    }

    @Test
    fun `notices a switch that is reported after the connection broke`() = runTest {
        val network = FakeNetwork()
        var calls = 0
        val retries = mutableListOf<Int>()
        withRetry(
            RetryPolicy.CHAT.copy(network = network),
            onRetry = {
                retries += it.retry
                // 连接先断开，系统随后才报告换到了另一个网络
                network.generation.value++
            },
        ) {
            if (++calls <= 5) throw SocketException("Software caused connection abort")
        }
        assertEquals(listOf(1, 1, 1, 1, 1), retries)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `keeps probing in case the device is wrongly reported offline`() = runTest {
        var calls = 0
        val result = withRetry(RetryPolicy.CHAT.copy(network = FakeNetwork(online = false))) {
            if (++calls < 4) throw IOException("Connection reset")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3.minutes.inWholeMilliseconds, currentTime)
    }

    @Test
    fun `refused connection is not blamed on the network`() = runTest {
        var calls = 0
        val error = runCatching {
            // 断网时连接本机上没启动的模型服务
            withRetry(RetryPolicy.CHAT.copy(network = FakeNetwork(online = false))) {
                calls++
                throw ConnectException("Failed to connect to /127.0.0.1:11434")
                    .apply { initCause(ConnectException("ECONNREFUSED (Connection refused)")) }
            }
        }.exceptionOrNull()
        assertTrue(error is ConnectException)
        assertEquals(6, calls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `does not wait for the network when retrying is turned off or the error is permanent`() = runTest {
        val offline = FakeNetwork(online = false)
        val disabled = runCatching {
            withRetry(RetryPolicy.NONE.copy(network = offline)) { throw UnknownHostException("api.example.com") }
        }.exceptionOrNull()
        val permanent = runCatching {
            withRetry(RetryPolicy.CHAT.copy(network = offline)) { throw HttpException("bad key", statusCode = 401) }
        }.exceptionOrNull()
        assertTrue(disabled is UnknownHostException)
        assertTrue(permanent is HttpException)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `can be cancelled while waiting for the network`() = runTest {
        val job = launch {
            withRetry(RetryPolicy.CHAT.copy(network = FakeNetwork(online = false))) {
                throw UnknownHostException("api.example.com")
            }
        }
        delay(10.seconds)
        assertTrue(job.isActive)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `jitter shortens backoff by at most the configured ratio`() {
        val policy = RetryPolicy(maxRetries = 3, initialDelay = 1.seconds, maxDelay = 8.seconds, jitter = 0.25)

        assertEquals(750.milliseconds, retryBackoff(policy, retry = 1, random = FixedRandom(1.0)))
        assertEquals(2.seconds, retryBackoff(policy, retry = 2, random = FixedRandom(0.0)))
        assertEquals(7.seconds, retryBackoff(policy, retry = 5, random = FixedRandom(0.5)))
    }

    @Test
    fun `detects context length overflow across major providers without false positives`() {
        assertTrue(
            isContextLengthExceededError(
                HttpException(
                    "This model's maximum context length is 128000 tokens.",
                    statusCode = 400,
                    errorCode = "context_length_exceeded",
                )
            )
        )
        assertTrue(
            isContextLengthExceededError(
                HttpException("prompt is too long: 210000 tokens > 200000 maximum", statusCode = 400)
            )
        )
        assertTrue(
            isContextLengthExceededError(
                HttpException(
                    "The input token count (1050000) exceeds the maximum number of tokens allowed",
                    statusCode = 400
                )
            )
        )
        assertTrue(
            isContextLengthExceededError(
                HttpException("Request payload too large", statusCode = 413)
            )
        )
        // 输出参数 max_tokens 校验错误、限流、鉴权失败不能误判为上下文超限
        assertEquals(
            false,
            isContextLengthExceededError(
                HttpException("max_tokens: 16384 > 8192 is invalid", statusCode = 400)
            )
        )
        assertEquals(
            false,
            isContextLengthExceededError(
                HttpException("rate limit exceeded", statusCode = 429)
            )
        )
        assertEquals(
            false,
            isContextLengthExceededError(
                HttpException("invalid api key", statusCode = 401)
            )
        )
    }

    @Test
    fun `identifies fallback eligible provider failures and excludes cancel or context overflow`() {
        assertTrue(isFallbackEligibleError(HttpException("overloaded", statusCode = 529)))
        assertTrue(isFallbackEligibleError(HttpException("service unavailable", statusCode = 503)))
        assertTrue(isFallbackEligibleError(HttpException("rate limited", statusCode = 429)))
        assertTrue(isFallbackEligibleError(HttpException("quota", statusCode = 429, errorCode = "insufficient_quota")))
        assertTrue(isFallbackEligibleError(HttpException("bad key", statusCode = 401)))
        assertTrue(isFallbackEligibleError(StreamTimeoutException(StreamTimeoutPhase.FIRST_CHUNK, 90.seconds)))
        assertTrue(isFallbackEligibleError(UnknownHostException("api.example.com")))

        assertEquals(false, isFallbackEligibleError(CancellationException("user cancelled")))
        assertEquals(
            false,
            isFallbackEligibleError(
                HttpException("prompt is too long: 210000 tokens > 200000 maximum", statusCode = 400)
            )
        )
        assertEquals(
            false,
            isFallbackEligibleError(HttpException("invalid image format", statusCode = 400))
        )
    }

    private class FakeNetwork(online: Boolean = true) : DeviceNetwork {
        override val online = MutableStateFlow(online)
        override val generation = MutableStateFlow(0)
    }

    private class FixedRandom(private val value: Double) : kotlin.random.Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextDouble(): Double = value
    }
}
