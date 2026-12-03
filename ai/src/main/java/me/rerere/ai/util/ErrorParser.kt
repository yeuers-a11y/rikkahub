package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class HttpException(
    message: String,
    val statusCode: Int? = null,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

fun JsonElement.parseErrorDetail(
    statusCode: Int? = null,
    retryAfterMs: Long? = null,
    cause: Throwable? = null,
): HttpException {
    val detail = extractErrorMessage()
    return HttpException(
        message = detail,
        statusCode = statusCode,
        retryAfterMs = retryAfterMs,
        cause = cause,
    )
}

private fun JsonElement.extractErrorMessage(): String = when (this) {
    is JsonObject -> {
        // 尝试获取常见的错误字段
        val errorFields = listOf("error", "detail", "message", "description")

        // 查找第一个存在的错误字段
        val foundField = errorFields.firstOrNull { this[it] != null }

        if (foundField != null) {
            // 递归解析找到的字段值
            this[foundField]!!.extractErrorMessage()
        } else {
            // 如果没有找到任何错误字段，序列化整个对象
            Json.encodeToString(JsonElement.serializer(), this)
        }
    }

    is JsonArray -> {
        if (this.isEmpty()) {
            "Unknown error: Empty JSON array"
        } else {
            // 递归解析数组的第一个元素
            this.first().extractErrorMessage()
        }
    }

    is JsonPrimitive -> {
        // 对于基本类型，直接使用其内容
        this.jsonPrimitive.content
    }
}

/**
 * 统一构造 Provider 请求/SSE 失败时的异常，保留 HTTP 状态码与 Retry-After 信息；
 * 当服务端返回 HTML 网关错误页或空响应体时也不会退化为 JsonDecodingException 或静默关闭。
 */
fun buildHttpFailureException(
    response: Response?,
    bodyRaw: String?,
    cause: Throwable? = null,
): Throwable {
    val statusCode = response?.code
    val retryAfterMs = parseRetryAfterMs(response?.header("Retry-After"))
    if (!bodyRaw.isNullOrBlank()) {
        val parsed = runCatching {
            json.parseToJsonElement(bodyRaw).parseErrorDetail(
                statusCode = statusCode,
                retryAfterMs = retryAfterMs,
                cause = cause,
            )
        }.getOrNull()
        if (parsed != null) return parsed
        val snippet = bodyRaw.trim().replace(Regex("\\s+"), " ").take(240)
        val message = if (statusCode != null) "HTTP $statusCode: $snippet" else snippet
        return HttpException(
            message = message,
            statusCode = statusCode,
            retryAfterMs = retryAfterMs,
            cause = cause,
        )
    }
    if (cause != null) return cause
    if (response != null) {
        val reason = response.message.ifBlank { "Request failed" }
        return HttpException(
            message = "HTTP ${response.code}: $reason",
            statusCode = response.code,
            retryAfterMs = retryAfterMs,
        )
    }
    return IOException("Stream failed unexpectedly")
}

internal fun parseRetryAfterMs(header: String?): Long? {
    val trimmed = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    trimmed.toDoubleOrNull()?.let { seconds ->
        if (seconds.isFinite() && seconds >= 0.0) {
            return (seconds * 1000.0).toLong()
        }
    }
    return runCatching {
        val instant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        (instant.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0L)
    }.getOrNull()
}
