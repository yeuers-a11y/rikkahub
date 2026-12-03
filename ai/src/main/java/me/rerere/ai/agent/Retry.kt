package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import me.rerere.ai.util.HttpException
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val RETRYABLE_HTTP_STATUS_CODES = setOf(408, 409, 425, 429) + (500..599)

private val NON_RETRYABLE_ERROR_KEYWORDS = listOf(
    "invalid_api_key",
    "invalid api key",
    "authentication_error",
    "unauthorized",
    "permission_error",
    "permission denied",
    "forbidden",
    "invalid_request_error",
    "context_length_exceeded",
    "maximum context length",
    "model_not_found",
    "insufficient_quota",
    "billing",
)

/**
 * 请求模型失败时的重试策略：最多重试 [maxRetries] 次，等待时间从 [initialDelay] 开始翻倍，最高不超过 [maxDelay]。
 *
 * 默认只重试 [IOException]，也就是连不上、超时、读到一半断开这类网络故障。
 */
data class RetryPolicy(
    val maxRetries: Int,
    val initialDelay: Duration = 1.seconds,
    val maxDelay: Duration = 8.seconds,
    val retryOn: (Throwable) -> Boolean = { it is IOException },
) {
    companion object {
        val NONE = RetryPolicy(maxRetries = 0)

        /** 网络自动重试：最多 3 次，间隔 1s、2s、4s */
        val NETWORK = RetryPolicy(maxRetries = 3)

        /** 对话模型请求自动重试：最多 2 次，覆盖网络故障、超时、429/5xx、SSE 瞬时错误和流解析异常 */
        val CHAT = RetryPolicy(
            maxRetries = 2,
            initialDelay = 1.seconds,
            maxDelay = 4.seconds,
            retryOn = ::isRetryableProviderError,
        )

        /** 幂等工具执行自动重试：最多 2 次，覆盖瞬时 I/O、网络/SSH 断连和内部超时 */
        val TOOL = RetryPolicy(
            maxRetries = 2,
            initialDelay = 500.milliseconds,
            maxDelay = 2.seconds,
            retryOn = ::isRetryableToolError,
        )
    }
}

/** 第 [retry] 次重试（共 [maxRetries] 次）将在 [delay] 后开始，[cause] 是上一次失败的原因 */
data class RetryAttempt(
    val cause: Throwable,
    val retry: Int,
    val maxRetries: Int,
    val delay: Duration,
)

/** 判断模型请求失败是否属于可重试的瞬时故障 */
fun isRetryableProviderError(error: Throwable): Boolean = when (error) {
    is IOException -> true
    is TimeoutCancellationException -> true
    is SerializationException -> true
    is HttpException -> {
        val code = error.statusCode
        if (code != null) {
            code in RETRYABLE_HTTP_STATUS_CODES
        } else {
            !looksLikeNonRetryableErrorMessage(error.message)
        }
    }

    else -> false
}

/** 判断幂等工具执行失败是否属于可重试的瞬时故障 */
fun isRetryableToolError(error: Throwable): Boolean {
    val visited = HashSet<Throwable>()
    var current: Throwable? = error
    while (current != null && visited.add(current)) {
        when (current) {
            is FileNotFoundException,
            is NoSuchFileException,
            is AccessDeniedException,
            -> return false

            is IOException,
            is TimeoutCancellationException,
            -> return true

            is HttpException -> return isRetryableProviderError(current)

            else -> {
                val className = current.javaClass.name
                if (className == "com.jcraft.jsch.JSchException") return true
                if (className == "com.jcraft.jsch.SftpException") {
                    val msg = current.message?.lowercase().orEmpty()
                    val nonRetryable = "no such file" in msg || "permission denied" in msg || "not a file" in msg
                    return !nonRetryable
                }
            }
        }
        current = current.cause
    }
    return false
}

private fun looksLikeNonRetryableErrorMessage(message: String?): Boolean {
    val normalized = message?.lowercase() ?: return false
    return NON_RETRYABLE_ERROR_KEYWORDS.any { it in normalized }
}

/**
 * 按 [policy] 执行 [block]：失败且允许重试时先调用 [onRetry]，等待后再执行一次。
 */
suspend fun <T> withRetry(
    policy: RetryPolicy,
    onRetry: suspend (RetryAttempt) -> Unit = {},
    block: suspend () -> T,
): T {
    var retries = 0
    while (true) {
        try {
            return block()
        } catch (error: Throwable) {
            // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
            // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
            currentCoroutineContext().ensureActive()
            val isInternalTimeout = error is TimeoutCancellationException
            if ((error is CancellationException && !isInternalTimeout) ||
                retries >= policy.maxRetries ||
                !policy.retryOn(error)
            ) {
                throw error
            }
            retries++
            val shift = (retries - 1).coerceAtMost(20)
            val exponential = (policy.initialDelay * (1 shl shift)).coerceAtMost(policy.maxDelay)
            val serverDelay = (error as? HttpException)
                ?.retryAfterMs
                ?.milliseconds
                ?.coerceIn(Duration.ZERO, policy.maxDelay)
            val backoff = maxOf(exponential, serverDelay ?: Duration.ZERO)
            onRetry(RetryAttempt(error, retries, policy.maxRetries, backoff))
            delay(backoff)
        }
    }
}
