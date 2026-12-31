package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import me.rerere.ai.util.HttpException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// 系统有时会误报断网，等网络恢复期间隔这么久也试一次，不会一直等下去
private val OfflineProbeInterval = 1.minutes

/** 模型请求超时所处的阶段 */
enum class StreamTimeoutPhase {
    /** 等待流式首个有效分片 */
    FIRST_CHUNK,

    /** 流式输出中途长时间未收到新分片 */
    CHUNK_IDLE,

    /** 服务端内置工具（如联网搜索、代码执行）长时间未返回结果 */
    SERVER_TOOL,

    /** 非流式单次请求超时 */
    NON_STREAMING,
}

/**
 * 模型请求在等待首包、流式后续分片或非流式响应时超时。
 * 继承 [SocketTimeoutException] 以便复用网络超时重试与诊断逻辑，且不会被协程误判为外部取消。
 */
class StreamTimeoutException(
    val phase: StreamTimeoutPhase,
    val timeout: Duration,
    message: String = formatStreamTimeoutMessage(phase, timeout),
    cause: Throwable? = null,
) : SocketTimeoutException(message) {
    init {
        if (cause != null) initCause(cause)
    }
}

private fun formatStreamTimeoutMessage(phase: StreamTimeoutPhase, timeout: Duration): String {
    val seconds = timeout.inWholeSeconds
    return when (phase) {
        StreamTimeoutPhase.FIRST_CHUNK -> "Timed out after ${seconds}s waiting for the first response chunk"
        StreamTimeoutPhase.CHUNK_IDLE -> "Response stream stalled with no new content for ${seconds}s"
        StreamTimeoutPhase.SERVER_TOOL -> "Timed out after ${seconds}s waiting for server tool response"
        StreamTimeoutPhase.NON_STREAMING -> "Timed out after ${seconds}s waiting for model response"
    }
}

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

/** 账户层面的配额/计费问题：状态码虽然是 429，但等多久都不会好 */
private val NON_RETRYABLE_ERROR_CODES = setOf(
    "insufficient_quota",
    "billing_hard_limit_reached",
    "billing_not_active",
    "access_terminated",
)

private val CONTEXT_LENGTH_ERROR_CODES = setOf(
    "context_length_exceeded",
    "prompt_too_long",
    "model_context_window_exceeded",
)

private val CONTEXT_LENGTH_MESSAGE_PATTERNS = listOf(
    "context_length_exceeded",
    "maximum context length",
    "prompt is too long",
    "input is too long",
    "exceeds the maximum number of tokens",
    "exceeds the context window",
    "exceeds the model's maximum context",
    "maximum prompt length",
    "too many tokens",
    "string_above_max_length",
)

private val FALLBACK_ELIGIBLE_HTTP_STATUS_CODES =
    setOf(401, 403, 404, 408, 409, 425, 429) + (500..599)

private val FALLBACK_ELIGIBLE_ERROR_CODES = NON_RETRYABLE_ERROR_CODES + setOf(
    "model_not_found",
    "overloaded_error",
    "rate_limit_error",
    "authentication_error",
    "permission_error",
)

/**
 * 判断错误是否为“请求上下文超过模型窗口上限”。
 * 命中后可由调用方自动触发历史压缩并无感重试，避免直接报错打断用户。
 * 注意排除仅因输出参数 `max_tokens` 填超限导致的 400 参数校验错误。
 */
fun isContextLengthExceededError(error: Throwable): Boolean {
    val visited = HashSet<Throwable>()
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6 && visited.add(current)) {
        if (current is HttpException) {
            val code = current.statusCode
            if (code == null || code == 400 || code == 413 || code == 422) {
                val errCode = current.errorCode?.lowercase().orEmpty()
                if (errCode in CONTEXT_LENGTH_ERROR_CODES) return true
                val msg = current.message?.lowercase().orEmpty()
                val looksLikeOutputMaxTokensParamError =
                    ("max_tokens" in msg || "max_output_tokens" in msg || "max_completion_tokens" in msg) &&
                        "context" !in msg &&
                        "prompt" !in msg &&
                        "input" !in msg
                if (!looksLikeOutputMaxTokensParamError) {
                    if (CONTEXT_LENGTH_MESSAGE_PATTERNS.any { it in msg }) return true
                    if ("context window" in msg &&
                        ("exceed" in msg || "limit" in msg || "too long" in msg || "full" in msg)
                    ) {
                        return true
                    }
                    if ("input token count" in msg && "exceed" in msg) return true
                    if ("token limit" in msg && ("exceed" in msg || "maximum" in msg || "too long" in msg)) {
                        return true
                    }
                    if (code == 413 && ("too large" in msg || "token" in msg || "length" in msg)) {
                        return true
                    }
                }
            }
        }
        current = current.cause
        depth++
    }
    return false
}

/**
 * 判断错误在自动重试耗尽后，是否适合静默切换到备用对话模型重试：
 * 覆盖网络/超时/流解析异常、429/5xx 过载、配额耗尽、鉴权/模型不可用等上游故障；
 * 排除协程主动取消与上下文超限（后者应优先走自动压缩）。
 */
fun isFallbackEligibleError(error: Throwable): Boolean {
    if (error is CancellationException && error !is TimeoutCancellationException) return false
    if (isContextLengthExceededError(error)) return false
    val visited = HashSet<Throwable>()
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6 && visited.add(current)) {
        when (current) {
            is IOException,
            is TimeoutCancellationException,
            is SerializationException,
            -> return true

            is HttpException -> {
                val code = current.statusCode
                if (code != null && code in FALLBACK_ELIGIBLE_HTTP_STATUS_CODES) return true
                val errCode = current.errorCode?.lowercase().orEmpty()
                if (errCode in FALLBACK_ELIGIBLE_ERROR_CODES) return true
                if (code == null) {
                    val msg = current.message?.lowercase().orEmpty()
                    if (
                        "overloaded" in msg ||
                        "rate limit" in msg ||
                        "insufficient_quota" in msg ||
                        "model_not_found" in msg ||
                        "invalid_api_key" in msg ||
                        "temporarily unavailable" in msg
                    ) {
                        return true
                    }
                }
                return false
            }
        }
        current = current.cause
        depth++
    }
    return false
}

/** 手机的网络状况，失败后据此决定什么时候重试 */
interface DeviceNetwork {
    /** 有没有网；有网不代表能连上某台服务器 */
    val online: StateFlow<Boolean>

    /** 断网后恢复、换到另一个网络时加一，之前建立的连接多半都不能用了 */
    val generation: StateFlow<Int>
}

/**
 * 请求模型失败时的重试策略：最多重试 [maxRetries] 次，等待时间从 [initialDelay] 开始翻倍，最高不超过 [maxDelay]。
 *
 * 默认只重试 [IOException]，也就是连不上、超时、读到一半断开这类网络故障。
 *
 * @param jitter 每次退避随机缩短的最大比例（0.25 表示等待 75%~100%），避免多个会话、多个请求在同一时刻一起重发
 * @param maxServerDelay 服务端通过 Retry-After 等指定的等待时间不超过它时照办（不受 [maxDelay] 限制）；
 *        超过它说明短时间内不会恢复，不再重试，直接把错误交给调用方
 * @param maxConnectRetries 连接都没建立起来时的重试次数，和其他失败分开计：请求没发出去，再试不会重复计费
 * @param network 手机的网络状况，由应用提供。断网时一直等到恢复再试，恢复或换网之后重新计次；为空时只按次数重试
 */
data class RetryPolicy(
    val maxRetries: Int,
    val initialDelay: Duration = 1.seconds,
    val maxDelay: Duration = 8.seconds,
    val jitter: Double = 0.0,
    val maxServerDelay: Duration = 60.seconds,
    val maxConnectRetries: Int = maxRetries,
    val network: DeviceNetwork? = null,
    val retryOn: (Throwable) -> Boolean = { it is IOException },
) {
    init {
        require(jitter in 0.0..1.0) { "jitter must be in 0..1" }
    }

    companion object {
        val NONE = RetryPolicy(maxRetries = 0)

        /** 网络自动重试：最多 3 次，间隔 1s、2s、4s */
        val NETWORK = RetryPolicy(maxRetries = 3)

        /**
         * 对话模型请求自动重试：最多 2 次，覆盖网络故障、超时、429/5xx、SSE 瞬时错误和流解析异常。
         * 退避 1s、2s（上限 8s，带 25% 抖动）；服务端要求等待 60 秒以内时按服务端的时间等，与官方 SDK 一致。
         * 连不上服务器时最多 5 次，一共二十来秒：手机没信号、正在换网时，系统往往要过十几秒才报告断网
         */
        val CHAT = RetryPolicy(
            maxRetries = 2,
            initialDelay = 1.seconds,
            maxDelay = 8.seconds,
            jitter = 0.25,
            maxConnectRetries = 5,
            retryOn = ::isRetryableProviderError,
        )

        /** 幂等工具执行自动重试：最多 2 次，覆盖瞬时 I/O、网络/SSH 断连和内部超时 */
        val TOOL = RetryPolicy(
            maxRetries = 2,
            initialDelay = 500.milliseconds,
            maxDelay = 2.seconds,
            jitter = 0.25,
            // 工具调用卡在那里等太久不如把错误交给模型换个办法
            maxServerDelay = 10.seconds,
            retryOn = ::isRetryableToolError,
        )
    }
}

/**
 * 第 [retry] 次重试（共 [maxRetries] 次）将在 [delay] 后开始，[cause] 是上一次失败的原因。
 * [waitingForNetwork] 为 true 时手机断网了，正在等网络恢复，恢复后重新计次。
 */
data class RetryAttempt(
    val cause: Throwable,
    val retry: Int,
    val maxRetries: Int,
    val delay: Duration,
    val waitingForNetwork: Boolean = false,
)

/** 判断模型请求失败是否属于可重试的瞬时故障 */
fun isRetryableProviderError(error: Throwable): Boolean = when (error) {
    is IOException -> true
    is TimeoutCancellationException -> true
    is SerializationException -> true
    is HttpException -> {
        val code = error.statusCode
        when {
            // 服务端用 x-should-retry 明确表态时以它为准
            error.shouldRetry != null -> error.shouldRetry
            error.errorCode?.lowercase()?.let { it in NON_RETRYABLE_ERROR_CODES } == true -> false
            code != null -> code in RETRYABLE_HTTP_STATUS_CODES
            else -> !looksLikeNonRetryableErrorMessage(error.message)
        }
    }

    else -> false
}

/** 服务端要求的等待时间（毫秒）；超过 [RetryPolicy.maxServerDelay] 时不重试，调用方可据此提示用户过多久再试 */
fun Throwable.serverRetryAfterMs(): Long? = (this as? HttpException)?.retryAfterMs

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

/** 连接都没建立起来：域名解析不了、连不上、连接超时 */
private fun isConnectFailure(error: Throwable): Boolean = when (error) {
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> true
    is StreamTimeoutException -> false
    is SocketTimeoutException -> error.message.orEmpty().contains("connect", ignoreCase = true)
    else -> false
}

/** 对方明确拒绝连接说明网络是通的，断网时连本机上没启动的服务也是这样，等网络恢复没有用 */
private fun isConnectionRefused(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { it.message.orEmpty().contains("refused", ignoreCase = true) }

/** 第 [retry] 次重试（从 1 开始）的指数退避时间，按 [RetryPolicy.jitter] 随机缩短 */
internal fun retryBackoff(policy: RetryPolicy, retry: Int, random: Random = Random.Default): Duration {
    val shift = (retry - 1).coerceIn(0, 20)
    val exponential = (policy.initialDelay * (1 shl shift)).coerceAtMost(policy.maxDelay)
    if (policy.jitter <= 0.0) return exponential
    return exponential * (1.0 - policy.jitter * random.nextDouble())
}

private fun looksLikeNonRetryableErrorMessage(message: String?): Boolean {
    val normalized = message?.lowercase() ?: return false
    return NON_RETRYABLE_ERROR_KEYWORDS.any { it in normalized }
}

/**
 * 按 [policy] 执行 [block]：失败且允许重试时先调用 [onRetry]，等待后再执行一次。
 * 手机断网时一直等到网络恢复，取消协程可以随时停下。断网、换网会断开正在进行的请求，之后重新计次。
 */
suspend fun <T> withRetry(
    policy: RetryPolicy,
    onRetry: suspend (RetryAttempt) -> Unit = {},
    block: suspend () -> T,
): T {
    val network = policy.network
    var networkGeneration = network?.generation?.value
    var retries = 0
    var connectRetries = 0
    while (true) {
        try {
            return block()
        } catch (error: Throwable) {
            // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
            // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
            currentCoroutineContext().ensureActive()
            val isInternalTimeout = error is TimeoutCancellationException
            if ((error is CancellationException && !isInternalTimeout) ||
                policy.maxRetries == 0 ||
                !policy.retryOn(error)
            ) {
                throw error
            }
            val serverDelay = error.serverRetryAfterMs()?.coerceAtLeast(0L)?.milliseconds
            // 服务端要等很久（例如按分钟计的配额窗口），短时间内重试只会再被拒绝
            if (serverDelay != null && serverDelay > policy.maxServerDelay) throw error

            val offline = network != null && !network.online.value && !isConnectionRefused(error)
            // 和上次计次时比，不和这次请求开始时比：连接断开往往比系统报告换网更早
            val currentGeneration = network?.generation?.value
            if (offline || currentGeneration != networkGeneration) {
                // 到目前为止的失败多半是断网、换网造成的
                networkGeneration = currentGeneration
                retries = 0
                connectRetries = 0
            }
            if (offline) {
                onRetry(RetryAttempt(error, 0, policy.maxRetries, Duration.ZERO, waitingForNetwork = true))
                withTimeoutOrNull(OfflineProbeInterval) { network.online.first { it } } ?: continue
            }

            val connectFailure = isConnectFailure(error)
            val retry = if (connectFailure) ++connectRetries else ++retries
            val maxRetries = if (connectFailure) policy.maxConnectRetries else policy.maxRetries
            if (retry > maxRetries) throw error
            // Retry-After: 0 这类没有实际意义的值按普通退避处理
            val backoff = serverDelay?.takeIf { it > Duration.ZERO } ?: retryBackoff(policy, retry)
            onRetry(RetryAttempt(error, retry, maxRetries, backoff))
            delay(backoff)
        }
    }
}
