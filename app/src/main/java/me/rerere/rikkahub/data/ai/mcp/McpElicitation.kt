package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.BooleanSchema
import io.modelcontextprotocol.kotlin.sdk.types.DoubleSchema
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestFormParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestURLParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.IntegerSchema
import io.modelcontextprotocol.kotlin.sdk.types.LegacyTitledEnumSchema
import io.modelcontextprotocol.kotlin.sdk.types.PrimitiveSchemaDefinition
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.StringSchemaFormat
import io.modelcontextprotocol.kotlin.sdk.types.TitledMultiSelectEnumSchema
import io.modelcontextprotocol.kotlin.sdk.types.TitledSingleSelectEnumSchema
import io.modelcontextprotocol.kotlin.sdk.types.UntitledMultiSelectEnumSchema
import io.modelcontextprotocol.kotlin.sdk.types.UntitledSingleSelectEnumSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** 用户迟迟不处理时自动取消，避免工具调用无限挂起。 */
internal val ELICITATION_TIMEOUT = 10.minutes

/**
 * MCP Server 在工具调用中途请求用户补充信息（elicitation）。
 *
 * 2026-07-28 起通过多轮请求（MRTR）的 `input_required` 结果下发，旧协议则是服务器主动发起的
 * `elicitation/create` 请求；两者在 SDK 里都汇入同一个请求处理器。
 */
data class McpElicitation(
    val id: Uuid = Uuid.random(),
    val serverId: Uuid,
    val serverName: String,
    val message: String,
    val mode: Mode,
) {
    sealed interface Mode {
        /** 表单模式：按服务器给出的扁平 JSON Schema 收集结构化输入。 */
        data class Form(val fields: List<McpElicitationField>) : Mode

        /**
         * 链接模式：需要用户在浏览器里完成的操作（如第三方授权、付款）。
         * 打开前必须向用户展示目标域名并取得同意；内容不经过客户端。
         */
        data class Url(val url: String) : Mode {
            val host: String get() = url.toHttpUrlOrNull()?.host ?: url
        }
    }
}

sealed interface McpElicitationField {
    val key: String
    val title: String
    val description: String?
    val required: Boolean

    data class Text(
        override val key: String,
        override val title: String,
        override val description: String?,
        override val required: Boolean,
        val default: String?,
        val minLength: Int?,
        val maxLength: Int?,
        val format: Format?,
    ) : McpElicitationField {
        enum class Format { EMAIL, URI, DATE, DATE_TIME }
    }

    data class Number(
        override val key: String,
        override val title: String,
        override val description: String?,
        override val required: Boolean,
        val integer: Boolean,
        val default: Double?,
        val minimum: Double?,
        val maximum: Double?,
    ) : McpElicitationField

    data class Toggle(
        override val key: String,
        override val title: String,
        override val description: String?,
        override val required: Boolean,
        val default: Boolean?,
    ) : McpElicitationField

    data class Option(val value: String, val label: String)

    data class SingleSelect(
        override val key: String,
        override val title: String,
        override val description: String?,
        override val required: Boolean,
        val options: List<Option>,
        val default: String?,
    ) : McpElicitationField

    data class MultiSelect(
        override val key: String,
        override val title: String,
        override val description: String?,
        override val required: Boolean,
        val options: List<Option>,
        val default: List<String>,
        val minItems: Int?,
        val maxItems: Int?,
    ) : McpElicitationField
}

/** 用户对一次 elicitation 的回应。 */
sealed interface McpElicitationResponse {
    data class Accept(val content: JsonObject?) : McpElicitationResponse
    data object Decline : McpElicitationResponse
    data object Cancel : McpElicitationResponse
}

/**
 * 待用户处理的 elicitation 队列：工具调用协程在 [request] 中挂起，UI 观察 [pending] 并调用 [respond]。
 */
class McpElicitationBroker(
    private val timeout: Duration = ELICITATION_TIMEOUT,
) {
    private val waiters = ConcurrentHashMap<Uuid, CompletableDeferred<McpElicitationResponse>>()
    private val _pending = MutableStateFlow<List<McpElicitation>>(emptyList())
    val pending: StateFlow<List<McpElicitation>> = _pending.asStateFlow()

    suspend fun request(elicitation: McpElicitation): McpElicitationResponse {
        val waiter = CompletableDeferred<McpElicitationResponse>()
        waiters[elicitation.id] = waiter
        _pending.update { it + elicitation }
        return try {
            withTimeoutOrNull(timeout) { waiter.await() } ?: McpElicitationResponse.Cancel
        } finally {
            waiters.remove(elicitation.id)
            _pending.update { list -> list.filterNot { it.id == elicitation.id } }
        }
    }

    fun respond(id: Uuid, response: McpElicitationResponse) {
        waiters[id]?.complete(response)
    }

    /** 服务器断开或被移除时，取消它所有未处理的请求。 */
    fun cancelAll(serverId: Uuid) {
        _pending.value.filter { it.serverId == serverId }.forEach { respond(it.id, McpElicitationResponse.Cancel) }
    }
}

internal fun ElicitRequest.toMcpElicitation(serverId: Uuid, serverName: String): McpElicitation {
    val mode = when (val params = params) {
        is ElicitRequestFormParams -> McpElicitation.Mode.Form(
            fields = params.requestedSchema.properties.map { (key, schema) ->
                schema.toField(key, required = key in params.requestedSchema.required.orEmpty())
            }
        )

        is ElicitRequestURLParams -> McpElicitation.Mode.Url(params.url)
    }
    return McpElicitation(serverId = serverId, serverName = serverName, message = message, mode = mode)
}

internal fun McpElicitationResponse.toElicitResult(): ElicitResult = when (this) {
    is McpElicitationResponse.Accept -> ElicitResult(action = ElicitResult.Action.Accept, content = content)
    McpElicitationResponse.Decline -> ElicitResult(action = ElicitResult.Action.Decline)
    McpElicitationResponse.Cancel -> ElicitResult(action = ElicitResult.Action.Cancel)
}

@Suppress("DEPRECATION")
private fun PrimitiveSchemaDefinition.toField(key: String, required: Boolean): McpElicitationField = when (this) {
    is StringSchema -> McpElicitationField.Text(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        default = default,
        minLength = minLength,
        maxLength = maxLength,
        format = when (format) {
            StringSchemaFormat.Email -> McpElicitationField.Text.Format.EMAIL
            StringSchemaFormat.Uri -> McpElicitationField.Text.Format.URI
            StringSchemaFormat.Date -> McpElicitationField.Text.Format.DATE
            StringSchemaFormat.DateTime -> McpElicitationField.Text.Format.DATE_TIME
            null -> null
        },
    )

    is IntegerSchema -> McpElicitationField.Number(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        integer = true,
        default = default?.toDouble(),
        minimum = minimum?.toDouble(),
        maximum = maximum?.toDouble(),
    )

    is DoubleSchema -> McpElicitationField.Number(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        integer = false,
        default = default,
        minimum = minimum,
        maximum = maximum,
    )

    is BooleanSchema -> McpElicitationField.Toggle(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        default = default,
    )

    is UntitledSingleSelectEnumSchema -> McpElicitationField.SingleSelect(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        options = enumValues.map { McpElicitationField.Option(it, it) },
        default = default,
    )

    is TitledSingleSelectEnumSchema -> McpElicitationField.SingleSelect(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        options = oneOf.map { McpElicitationField.Option(it.const, it.title) },
        default = default,
    )

    is LegacyTitledEnumSchema -> McpElicitationField.SingleSelect(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        options = enumValues.mapIndexed { index, value ->
            McpElicitationField.Option(value, enumNames?.getOrNull(index) ?: value)
        },
        default = default,
    )

    is UntitledMultiSelectEnumSchema -> McpElicitationField.MultiSelect(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        options = items.enumValues.map { McpElicitationField.Option(it, it) },
        default = default.orEmpty(),
        minItems = minItems,
        maxItems = maxItems,
    )

    is TitledMultiSelectEnumSchema -> McpElicitationField.MultiSelect(
        key = key,
        title = title.orKey(key),
        description = description,
        required = required,
        options = items.anyOf.map { McpElicitationField.Option(it.const, it.title) },
        default = default.orEmpty(),
        minItems = minItems,
        maxItems = maxItems,
    )
}

private fun String?.orKey(key: String): String = this?.takeIf { it.isNotBlank() } ?: key

/**
 * 表单里每个字段的原始输入：文本/数字为字符串，开关为 Boolean，多选为 Set。
 * 用字段默认值初始化，未填写的可选字段不会出现在提交内容里。
 */
fun McpElicitationField.initialValue(): Any? = when (this) {
    is McpElicitationField.Text -> default.orEmpty()
    is McpElicitationField.Number -> default?.let { formatNumber(it, integer) }.orEmpty()
    is McpElicitationField.Toggle -> default ?: false
    is McpElicitationField.SingleSelect -> default?.takeIf { value -> options.any { it.value == value } }
    is McpElicitationField.MultiSelect -> default.filter { value -> options.any { it.value == value } }.toSet()
}

private fun formatNumber(value: Double, integer: Boolean): String =
    if (integer || value == Math.floor(value) && value.isFinite()) value.toLong().toString() else value.toString()

private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
// RFC 3986 scheme + 其余部分，接受 mailto:、urn: 等非 HTTP 链接
private val URI_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:\\S+$")
private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
private val DATE_TIME_REGEX = Regex(
    "^\\d{4}-\\d{2}-\\d{2}[Tt ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?([Zz]|[+-]\\d{2}:\\d{2})?$",
)

/** 字段校验失败的原因，由界面转换成本地化提示。 */
sealed interface McpElicitationFieldError {
    data object Required : McpElicitationFieldError
    data class MinLength(val min: Int) : McpElicitationFieldError
    data class MaxLength(val max: Int) : McpElicitationFieldError
    data object InvalidEmail : McpElicitationFieldError
    data object InvalidUri : McpElicitationFieldError
    data object InvalidDate : McpElicitationFieldError
    data object InvalidDateTime : McpElicitationFieldError
    data object NotInteger : McpElicitationFieldError
    data object NotNumber : McpElicitationFieldError
    data class BelowMinimum(val min: String) : McpElicitationFieldError
    data class AboveMaximum(val max: String) : McpElicitationFieldError
    data class MinItems(val min: Int) : McpElicitationFieldError
    data class MaxItems(val max: Int) : McpElicitationFieldError
}

/** 校验单个字段的输入；通过时返回 null。 */
fun McpElicitationField.validate(value: Any?): McpElicitationFieldError? = when (this) {
    is McpElicitationField.Text -> validateText((value as? String).orEmpty())
    is McpElicitationField.Number -> validateNumber((value as? String).orEmpty().trim())
    is McpElicitationField.Toggle -> null
    is McpElicitationField.SingleSelect -> McpElicitationFieldError.Required.takeIf { required && value == null }
    is McpElicitationField.MultiSelect -> {
        val count = (value as? Set<*>)?.size ?: 0
        when {
            count == 0 -> McpElicitationFieldError.Required.takeIf { required }
            minItems != null && count < minItems -> McpElicitationFieldError.MinItems(minItems)
            maxItems != null && count > maxItems -> McpElicitationFieldError.MaxItems(maxItems)
            else -> null
        }
    }
}

private fun McpElicitationField.Text.validateText(text: String): McpElicitationFieldError? = when {
    text.isEmpty() -> McpElicitationFieldError.Required.takeIf { required }
    minLength != null && text.length < minLength -> McpElicitationFieldError.MinLength(minLength)
    maxLength != null && text.length > maxLength -> McpElicitationFieldError.MaxLength(maxLength)
    else -> when (format) {
        McpElicitationField.Text.Format.EMAIL ->
            McpElicitationFieldError.InvalidEmail.takeUnless { EMAIL_REGEX.matches(text) }

        McpElicitationField.Text.Format.URI ->
            McpElicitationFieldError.InvalidUri.takeUnless { URI_REGEX.matches(text) }

        McpElicitationField.Text.Format.DATE ->
            McpElicitationFieldError.InvalidDate.takeUnless { DATE_REGEX.matches(text) }

        McpElicitationField.Text.Format.DATE_TIME ->
            McpElicitationFieldError.InvalidDateTime.takeUnless { DATE_TIME_REGEX.matches(text) }

        null -> null
    }
}

private fun McpElicitationField.Number.validateNumber(text: String): McpElicitationFieldError? {
    if (text.isEmpty()) return McpElicitationFieldError.Required.takeIf { required }
    val number = (if (integer) text.toLongOrNull()?.toDouble() else text.toDoubleOrNull()?.takeIf { it.isFinite() })
        ?: return if (integer) McpElicitationFieldError.NotInteger else McpElicitationFieldError.NotNumber
    return when {
        minimum != null && number < minimum -> McpElicitationFieldError.BelowMinimum(formatNumber(minimum, integer))
        maximum != null && number > maximum -> McpElicitationFieldError.AboveMaximum(formatNumber(maximum, integer))
        else -> null
    }
}

/** 按 schema 把表单输入转换成提交内容；有字段未通过校验时返回 null。 */
fun buildElicitationContent(fields: List<McpElicitationField>, values: Map<String, Any?>): JsonObject? {
    if (fields.any { it.validate(values[it.key]) != null }) return null
    val content = LinkedHashMap<String, JsonElement>()
    for (field in fields) {
        val value = values[field.key]
        val element: JsonElement? = when (field) {
            is McpElicitationField.Text -> (value as? String)?.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
            is McpElicitationField.Number -> (value as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                if (field.integer) JsonPrimitive(text.toLong()) else JsonPrimitive(text.toDouble())
            }

            is McpElicitationField.Toggle -> JsonPrimitive(value as? Boolean ?: false)
            is McpElicitationField.SingleSelect -> (value as? String)?.let(::JsonPrimitive)
            is McpElicitationField.MultiSelect -> (value as? Set<*>)?.takeIf { it.isNotEmpty() }?.let { selected ->
                // 按选项原顺序输出，结果与点选顺序无关
                JsonArray(field.options.filter { it.value in selected }.map { JsonPrimitive(it.value) })
            }
        }
        element?.let { content[field.key] = it }
    }
    return JsonObject(content)
}
