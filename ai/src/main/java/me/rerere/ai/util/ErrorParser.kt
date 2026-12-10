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

/**
 * Provider 请求失败。
 *
 * @param retryAfterMs 服务端要求的等待时间（retry-after-ms、Retry-After，或 Gemini 错误体里的 RetryInfo）
 * @param errorCode 错误体里的机器可读错误码，如 OpenAI 的 `insufficient_quota`、Anthropic 的 `overloaded_error`、
 *        Gemini 的 `RESOURCE_EXHAUSTED`
 * @param shouldRetry 服务端通过 `x-should-retry` 明确表态是否该重试；为空表示没有表态
 */
class HttpException(
    message: String,
    val statusCode: Int? = null,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
    val errorCode: String? = null,
    val shouldRetry: Boolean? = null,
) : RuntimeException(message, cause)

fun JsonElement.parseErrorDetail(
    statusCode: Int? = null,
    retryAfterMs: Long? = null,
    cause: Throwable? = null,
    shouldRetry: Boolean? = null,
): HttpException {
    val detail = extractErrorMessage()
    return HttpException(
        message = detail,
        statusCode = statusCode,
        retryAfterMs = retryAfterMs ?: extractRetryInfoDelayMs(),
        cause = cause,
        errorCode = extractErrorCode(),
        shouldRetry = shouldRetry,
    )
}

/**
 * 错误体里的错误码：先看 `error` 对象（没有就看整个对象）的 `code`，再看 `type`、`status`。
 * 数字形式的 code（Gemini 把 HTTP 状态码放在这里）没有额外信息，跳过。
 */
internal fun JsonElement.extractErrorCode(): String? {
    val root = this as? JsonObject ?: return null
    val error = root["error"] as? JsonObject ?: root
    return listOf("code", "type", "status").firstNotNullOfOrNull { key ->
        (error[key] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "error" }
    }
}

/** Gemini 不发 Retry-After 头，等待时间写在错误体 `error.details[]` 的 google.rpc.RetryInfo 里，形如 "34s" */
internal fun JsonElement.extractRetryInfoDelayMs(): Long? {
    val error = (this as? JsonObject)?.get("error") as? JsonObject ?: return null
    val details = error["details"] as? JsonArray ?: return null
    return details.firstNotNullOfOrNull { detail ->
        val obj = detail as? JsonObject ?: return@firstNotNullOfOrNull null
        val type = (obj["@type"] as? JsonPrimitive)?.content.orEmpty()
        if (!type.endsWith("google.rpc.RetryInfo")) return@firstNotNullOfOrNull null
        val delay = (obj["retryDelay"] as? JsonPrimitive)?.content?.trim() ?: return@firstNotNullOfOrNull null
        delay.removeSuffix("s").toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (it * 1000.0).toLong() }
    }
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
    val retryAfterMs = parseRetryAfterMsHeader(response?.header("retry-after-ms"))
        ?: parseRetryAfterMs(response?.header("Retry-After"))
    val shouldRetry = parseShouldRetry(response?.header("x-should-retry"))
    if (!bodyRaw.isNullOrBlank()) {
        val parsed = runCatching {
            json.parseToJsonElement(bodyRaw).parseErrorDetail(
                statusCode = statusCode,
                retryAfterMs = retryAfterMs,
                cause = cause,
                shouldRetry = shouldRetry,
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
            shouldRetry = shouldRetry,
        )
    }
    if (cause != null) return cause
    if (response != null) {
        val reason = response.message.ifBlank { "Request failed" }
        return HttpException(
            message = "HTTP ${response.code}: $reason",
            statusCode = response.code,
            retryAfterMs = retryAfterMs,
            shouldRetry = shouldRetry,
        )
    }
    return IOException("Stream failed unexpectedly")
}

/** OpenAI、Anthropic 额外发送的毫秒级等待时间，比 Retry-After 精确，优先使用 */
internal fun parseRetryAfterMsHeader(header: String?): Long? =
    header?.trim()?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0.0 }
        ?.toLong()

internal fun parseShouldRetry(header: String?): Boolean? = when (header?.trim()?.lowercase()) {
    "true" -> true
    "false" -> false
    else -> null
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
