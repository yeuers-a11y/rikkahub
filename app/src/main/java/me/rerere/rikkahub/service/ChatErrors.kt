package me.rerere.rikkahub.service

import android.content.Context
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.StreamTimeoutException
import me.rerere.ai.agent.StreamTimeoutPhase
import me.rerere.ai.agent.isContextLengthExceededError
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.R
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.uuid.Uuid

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

/** 自动重试后仍然失败时，写进助手错误反馈里的原因说明 */
internal fun formatChatErrorDetail(context: Context, error: Throwable): String = when {
    isContextLengthExceededError(error) ->
        "当前对话或单次附件内容已超出模型上下文上限，请精简文字、减少图片/文件或开启新对话后重试"

    else -> when (error) {
        is HttpException -> {
            val message = error.message?.trim().orEmpty()
            val code = error.statusCode
            val detail = when {
                code != null && message.isNotEmpty() && !message.startsWith("HTTP $code") -> "HTTP $code: $message"
                message.isNotEmpty() -> message
                code != null -> "HTTP $code"
                else -> context.getString(R.string.chat_generation_error_service)
            }
            // 服务端要求等很久时没有自动重试，告诉用户大概多久后再试
            val waitSeconds = error.retryAfterMs?.let { (it + 999) / 1000 }?.takeIf { it > 0 }
            if (waitSeconds != null) {
                detail + context.getString(R.string.chat_generation_retry_after_hint, waitSeconds)
            } else {
                detail
            }
        }

        is UnknownHostException -> {
            val reason = context.getString(R.string.chat_generation_network_unknown_host)
            error.message?.takeIf { it.isNotBlank() }?.let { "$reason ($it)" } ?: reason
        }

        is StreamTimeoutException -> {
            val reason = streamTimeoutReason(context, error.phase)
            context.getString(
                R.string.chat_generation_stream_timeout_detail,
                reason,
                error.timeout.inWholeSeconds.coerceAtLeast(1L),
            )
        }

        is SocketTimeoutException, is TimeoutCancellationException -> {
            val reason = context.getString(R.string.chat_generation_network_timeout)
            error.message?.takeIf { it.isNotBlank() }?.let { "$reason ($it)" } ?: reason
        }

        is ConnectException, is NoRouteToHostException -> {
            val reason = context.getString(R.string.chat_generation_network_unreachable)
            error.message?.takeIf { it.isNotBlank() }?.let { "$reason ($it)" } ?: reason
        }

        else -> error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error.javaClass.simpleName
    }
}

private const val LONG_RETRY_WAIT_SECONDS = 5L

/** 自动重试等待期间显示在聊天页的状态文字 */
internal fun chatRetryStatus(context: Context, attempt: RetryAttempt): String {
    if (attempt.waitingForNetwork) return context.getString(R.string.chat_generation_waiting_for_network)
    val reason = when (val cause = attempt.cause) {
        is UnknownHostException -> context.getString(R.string.chat_generation_network_unknown_host)
        is StreamTimeoutException -> streamTimeoutReason(context, cause.phase)
        is SocketTimeoutException, is TimeoutCancellationException ->
            context.getString(R.string.chat_generation_network_timeout)
        is ConnectException, is NoRouteToHostException ->
            context.getString(R.string.chat_generation_network_unreachable)
        is SerializationException -> context.getString(R.string.chat_generation_error_stream_parse)
        is HttpException -> when (val code = cause.statusCode) {
            429 -> context.getString(R.string.chat_generation_error_rate_limited)
            in 500..599 -> context.getString(R.string.chat_generation_error_server, code)
            408 -> context.getString(R.string.chat_generation_network_timeout)
            else -> context.getString(R.string.chat_generation_error_service)
        }
        else -> context.getString(R.string.chat_generation_network_disconnected)
    }
    val waitSeconds = attempt.delay.inWholeSeconds
    // 按服务端要求等得比较久时把秒数写出来，免得用户以为卡住了
    return if (waitSeconds >= LONG_RETRY_WAIT_SECONDS) {
        context.getString(
            R.string.chat_generation_network_retrying_after,
            reason,
            attempt.retry,
            attempt.maxRetries,
            waitSeconds,
        )
    } else {
        context.getString(
            R.string.chat_generation_network_retrying,
            reason,
            attempt.retry,
            attempt.maxRetries,
        )
    }
}

private fun streamTimeoutReason(context: Context, phase: StreamTimeoutPhase): String = when (phase) {
    StreamTimeoutPhase.FIRST_CHUNK,
    StreamTimeoutPhase.NON_STREAMING,
    -> context.getString(R.string.chat_generation_stream_first_chunk_timeout)

    StreamTimeoutPhase.CHUNK_IDLE ->
        context.getString(R.string.chat_generation_stream_idle_timeout)

    StreamTimeoutPhase.SERVER_TOOL ->
        context.getString(R.string.chat_generation_stream_server_tool_timeout)
}
