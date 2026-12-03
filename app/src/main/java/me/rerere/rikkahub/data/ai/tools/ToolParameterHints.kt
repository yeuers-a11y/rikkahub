package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val LOCAL_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

private val PARAMETER_ERROR_PATTERNS = listOf(
    "参数不合法",
    "参数错误",
    "缺少参数",
    "缺少必填",
    "invalid param",
    "invalid argument",
    "missing required",
    "validation error",
    "schema validation",
    "must be a",
    "expected type",
    "is required",
    "field required",
)

/**
 * 校验顶层必填字段；返回缺失的字段名列表。
 */
internal fun findMissingRequiredParameters(schema: InputSchema?, args: JsonObject): List<String> {
    val objSchema = schema as? InputSchema.Obj ?: return emptyList()
    val required = objSchema.required.orEmpty()
    if (required.isEmpty()) return emptyList()
    return required.filter { key ->
        val value = args[key]
        value == null || value.toString() == "null"
    }
}

/**
 * 基于工具的 JSON Schema 构造最短可用入参示例（仅包含必填字段；若无必填字段则取前 2 个字段）。
 */
internal fun buildMinimalParameterExample(schema: InputSchema?): JsonObject {
    val objSchema = schema as? InputSchema.Obj ?: return JsonObject(emptyMap())
    val properties = objSchema.properties
    val required = objSchema.required.orEmpty().filter { it.isNotBlank() }
    val keysToInclude = if (required.isNotEmpty()) {
        required
    } else {
        properties.keys.take(2)
    }
    return buildJsonObject {
        keysToInclude.forEach { key ->
            val propSchema = properties[key] as? JsonObject
            put(key, sampleValueForSchema(key, propSchema, depth = 0))
        }
    }
}

private fun sampleValueForSchema(key: String, schema: JsonObject?, depth: Int): JsonElement {
    if (schema == null) return JsonPrimitive("<$key>")

    schema["default"]?.let { defaultVal ->
        if (defaultVal.toString() != "null") return defaultVal
    }
    (schema["examples"] as? JsonArray)?.firstOrNull()?.let { ex ->
        if (ex.toString() != "null") return ex
    }
    (schema["enum"] as? JsonArray)?.firstOrNull()?.let { enumVal ->
        if (enumVal.toString() != "null") return enumVal
    }

    val rawType = when (val t = schema["type"]) {
        is JsonPrimitive -> t.contentOrNull
        is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .firstOrNull { it != "null" }
        else -> null
    }

    return when (rawType) {
        "integer" -> JsonPrimitive(1)
        "number" -> JsonPrimitive(0)
        "boolean" -> JsonPrimitive(false)
        "array" -> {
            if (depth >= 1) {
                JsonArray(emptyList())
            } else {
                val itemSchema = schema["items"] as? JsonObject
                buildJsonArray {
                    add(sampleValueForSchema("item", itemSchema, depth + 1))
                }
            }
        }
        "object" -> {
            if (depth >= 1) {
                JsonObject(emptyMap())
            } else {
                val nestedProps = schema["properties"] as? JsonObject
                val nestedRequired = (schema["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                if (nestedProps != null && nestedRequired.isNotEmpty()) {
                    buildJsonObject {
                        nestedRequired.forEach { nestedKey ->
                            put(
                                nestedKey,
                                sampleValueForSchema(nestedKey, nestedProps[nestedKey] as? JsonObject, depth + 1)
                            )
                        }
                    }
                } else {
                    JsonObject(emptyMap())
                }
            }
        }
        else -> JsonPrimitive("<$key>")
    }
}

/**
 * 构造包含最短可用示例的参数纠错提示。
 */
internal fun formatParameterExampleHint(tool: Tool, missingRequired: List<String> = emptyList()): String {
    val schema = tool.parameters()
    val example = buildMinimalParameterExample(schema)
    val required = (schema as? InputSchema.Obj)?.required.orEmpty()
    return buildString {
        if (missingRequired.isNotEmpty()) {
            append("Missing required parameter(s) for '${tool.name}': ${missingRequired.joinToString(", ")}. ")
        }
        if (required.isNotEmpty()) {
            append("Required: [${required.joinToString(", ")}]. ")
        }
        append("Minimal example arguments: $example")
    }
}

/**
 * 判断工具错误消息是否疑似参数校验失败；若是则追加最短可用示例以便模型一次纠错。
 */
internal fun appendParameterHintIfApplicable(tool: Tool, message: String): String {
    if (message.contains("Minimal example arguments:")) return message
    val lower = message.lowercase(Locale.ROOT)
    val looksLikeParamError = PARAMETER_ERROR_PATTERNS.any { it in lower }
    if (!looksLikeParamError) return message
    val schema = tool.parameters() as? InputSchema.Obj ?: return message
    if (schema.properties.isEmpty()) return message
    return "$message\n[Hint] ${formatParameterExampleHint(tool)}"
}

/**
 * 检查工具返回文本中是否包含参数错误提示，若是则无损追加最短可用示例。
 */
internal fun augmentToolOutputWithHints(
    tool: Tool,
    parts: List<UIMessagePart>,
    codeModeEnabled: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<UIMessagePart> {
    if (parts.isEmpty()) return parts
    return parts.map { part ->
        if (part !is UIMessagePart.Text) return@map part
        var text = part.text
        text = enrichArtifactTextIfPresent(text, codeModeEnabled = codeModeEnabled, zoneId = zoneId)
        text = appendParameterHintIfApplicable(tool, text)
        if (text == part.text) part else part.copy(text = text)
    }
}

/**
 * 无损增强 JSON 返回体中的 `artifact` 对象：
 * - 将 ISO-8601 `expires_at` 格式化为本地可读时间 `expires_at_readable`（如 `2026-12-03 14:20`）；
 * - 若启用了代码模式且包含 `artifact.url`，补充 `code_mode_hint` 明示可用 `load_artifact(...)` 直接拉取完整数据。
 */
internal fun enrichArtifactJson(
    element: JsonElement,
    codeModeEnabled: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
): JsonElement {
    val root = element as? JsonObject ?: return element
    val artifact = root["artifact"] as? JsonObject ?: return element
    val url = (artifact["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val expiresAt = (artifact["expires_at"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (url.isEmpty() && expiresAt.isEmpty()) return element

    val readableExpiry = if (expiresAt.isNotEmpty() && "expires_at_readable" !in artifact) {
        formatIsoTimestampReadable(expiresAt, zoneId)
    } else {
        null
    }
    val shouldAddCodeHint = codeModeEnabled && url.isNotEmpty() && "code_mode_hint" !in artifact
    if (readableExpiry == null && !shouldAddCodeHint) return element

    val enrichedArtifact = buildJsonObject {
        artifact.forEach { (k, v) -> put(k, v) }
        readableExpiry?.let { put("expires_at_readable", it) }
        if (shouldAddCodeHint) {
            put(
                "code_mode_hint",
                "In $CODE_EXECUTE_TOOL_NAME, call load_artifact(res) or load_artifact(url) to fetch and filter the full artifact without context bloat."
            )
        }
    }
    return buildJsonObject {
        root.forEach { (k, v) ->
            if (k == "artifact") put(k, enrichedArtifact) else put(k, v)
        }
    }
}

internal fun enrichArtifactTextIfPresent(
    rawText: String,
    codeModeEnabled: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val trimmed = rawText.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}") || !trimmed.contains("\"artifact\"")) {
        return rawText
    }
    val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull() ?: return rawText
    val enriched = enrichArtifactJson(parsed, codeModeEnabled = codeModeEnabled, zoneId = zoneId)
    return if (enriched === parsed) rawText else enriched.toString()
}

internal fun formatIsoTimestampReadable(iso: String, zoneId: ZoneId = ZoneId.systemDefault()): String? {
    val instant = runCatching { Instant.parse(iso) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()
        ?: return null
    return LOCAL_TIME_FORMATTER.format(instant.atZone(zoneId))
}
