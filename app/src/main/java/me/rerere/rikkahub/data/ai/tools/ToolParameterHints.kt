package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
    "入参校验",
    "参数校验",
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
 * 工具返回体中解析出的统一结构化错误信息（供 MCP 客户端与代码模式共用）。
 */
internal data class StructuredToolError(
    val code: String,
    val message: String,
    val hint: String? = null,
    val data: JsonElement? = null,
)

/**
 * 判断错误消息是否疑似参数校验失败。
 */
internal fun isParameterValidationError(message: String): Boolean {
    val lower = message.lowercase(Locale.ROOT)
    return PARAMETER_ERROR_PATTERNS.any { it in lower }
}

private val PURE_ERROR_ENVELOPE_KEYS = setOf(
    "error",
    "code",
    "error_code",
    "errorCode",
    "message",
    "detail",
    "details",
    "hint",
    "ok",
    "status",
    "caliber",
    "notes",
    "artifact",
    "current_version",
    "current_content",
)

/**
 * 识别工具 JSON 返回体中的业务错误形态（即使 MCP `isError` 未置位）：
 * - `{"error": {"code": "forbidden", "message": "...", "hint"?: "..."}}`（对象含 code/message/detail）
 * - `{"caliber": "error", "error": ..., "notes": [...]}`
 * - `{"ok": false, "error": "..."}` / `{"ok": false, "message": "..."}`
 * - 仅含错误相关键的极简错误信封 `{"error": "..."}`（当 `ok` 不为 `true`）
 *
 * 保守判定，避免把正常业务 JSON（如包含非错误语义字段的数据对象）误判为失败。
 */
internal fun detectStructuredToolError(element: JsonElement): StructuredToolError? {
    val root = element as? JsonObject ?: return null
    val okFlag = (root["ok"] as? JsonPrimitive)?.booleanOrNull
    if (okFlag == true) return null

    val isCaliberError = (root["caliber"] as? JsonPrimitive)?.contentOrNull
        ?.trim()
        ?.equals("error", ignoreCase = true) == true

    val rawError = root["error"]
    if (rawError is JsonObject && rawError.isNotEmpty()) {
        val code = (rawError["code"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (root["code"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val message = (rawError["message"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (rawError["detail"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (code != null || message != null || okFlag == false || isCaliberError) {
            val resolvedMsg = message ?: rawError.toString()
            val resolvedCode = code
                ?: if (isParameterValidationError(resolvedMsg)) "invalid_arguments" else "tool_error"
            val hint = (rawError["hint"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
            return StructuredToolError(
                code = if (resolvedCode == "tool_error" && isParameterValidationError(resolvedMsg)) {
                    "invalid_arguments"
                } else {
                    resolvedCode
                },
                message = resolvedMsg,
                hint = hint,
                data = root,
            )
        }
    }

    if (rawError is JsonPrimitive && rawError.isString) {
        val message = rawError.content.trim()
        val isErrorEnvelope = okFlag == false || isCaliberError || root.keys.all { it in PURE_ERROR_ENVELOPE_KEYS }
        if (message.isNotEmpty() && isErrorEnvelope) {
            val explicitCode = (root["code"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: (root["error_code"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val code = explicitCode ?: if (isParameterValidationError(message)) "invalid_arguments" else "tool_error"
            val hint = (root["hint"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            return StructuredToolError(
                code = code,
                message = message,
                hint = hint,
                data = root,
            )
        }
    }

    if (okFlag == false || isCaliberError) {
        val message = (root["message"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: (root["detail"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: (root["notes"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("; ")
            ?: root.toString()
        val explicitCode = (root["code"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val code = explicitCode ?: if (isParameterValidationError(message)) "invalid_arguments" else "tool_error"
        val hint = (root["hint"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return StructuredToolError(
            code = code,
            message = message,
            hint = hint,
            data = root,
        )
    }

    return null
}

/**
 * 从原始错误文本解析结构化错误（当文本是 JSON 对象时提取 `code`/`message`/`hint`/`data`，否则返回规范化文本错误）。
 */
internal fun parseToolErrorFromText(rawText: String, defaultCode: String = "tool_error"): StructuredToolError {
    val trimmed = rawText.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed != null) {
            detectStructuredToolError(parsed)?.let { return it }
            if (parsed is JsonObject) {
                val msg = (parsed["message"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: (parsed["detail"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: trimmed
                val code = (parsed["code"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: if (isParameterValidationError(msg)) "invalid_arguments" else defaultCode
                val hint = (parsed["hint"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                return StructuredToolError(code = code, message = msg, hint = hint, data = parsed)
            }
        }
    }
    val msg = trimmed.ifEmpty { "Tool execution failed" }
    val code = if (defaultCode == "tool_error" && isParameterValidationError(msg)) "invalid_arguments" else defaultCode
    return StructuredToolError(code = code, message = msg)
}

/**
 * 校验顶层明确可验证的必填字段；返回缺失的字段名列表。
 *
 * 仅对同时满足「在 `properties` 中有声明」且「未在属性 schema 中声明非 null `default`」的必填字段做客户端前置拦截，
 * 避免因服务端 schema 不规范（如 `required` 含未声明字段或依赖服务端默认值）导致合法调用被误杀。
 */
internal fun findMissingRequiredParameters(schema: InputSchema?, args: JsonObject): List<String> {
    val objSchema = schema as? InputSchema.Obj ?: return emptyList()
    val required = objSchema.required.orEmpty()
    if (required.isEmpty()) return emptyList()
    val properties = objSchema.properties
    return required.filter { key ->
        val propSchema = properties[key] as? JsonObject ?: return@filter false
        val defaultVal = propSchema["default"]
        if (defaultVal != null && defaultVal.toString() != "null") return@filter false
        val value = args[key]
        value == null || value.toString() == "null"
    }
}

/**
 * 基于工具的 JSON Schema 构造最短可用入参示例（优先包含 `properties` 中已声明的必填字段；若无则取前 2 个字段）。
 */
internal fun buildMinimalParameterExample(schema: InputSchema?): JsonObject {
    val objSchema = schema as? InputSchema.Obj ?: return JsonObject(emptyMap())
    val properties = objSchema.properties
    val declaredRequired = objSchema.required.orEmpty()
        .filter { it.isNotBlank() && it in properties }
    val keysToInclude = if (declaredRequired.isNotEmpty()) {
        declaredRequired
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
 * 若工具错误消息疑似参数校验失败，返回最短可用入参提示；否则返回 null。
 */
internal fun extractParameterHintIfApplicable(tool: Tool, message: String): String? {
    if (message.contains("Minimal example arguments:")) return null
    if (!isParameterValidationError(message)) return null
    val schema = tool.parameters() as? InputSchema.Obj ?: return null
    if (schema.properties.isEmpty()) return null
    return formatParameterExampleHint(tool)
}

/**
 * 判断工具错误消息是否疑似参数校验失败；若是则追加最短可用示例以便模型一次纠错。
 */
internal fun appendParameterHintIfApplicable(tool: Tool, message: String): String {
    val hint = extractParameterHintIfApplicable(tool, message) ?: return message
    return "$message\n[Hint] $hint"
}

/**
 * 对工具正常返回文本做无损增强：
 * - 若包含 `artifact` 对象，补充可读过期时间与代码模式拉取提示；
 * - 仅当返回文本本身可被识别为结构化错误 JSON（例如 `{"error": ...}` / `{"ok": false}`）且命中参数校验错误时才附带最短示例，
 *   绝不修改普通成功业务文本，避免误判正文中的 "is required" / "must be a" 等自然语言。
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
        val trimmed = part.text.trim()
        val parsed = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        } else {
            null
        }
        val structuredErr = parsed?.let(::detectStructuredToolError)
        if (structuredErr != null) {
            val hint = structuredErr.hint ?: extractParameterHintIfApplicable(tool, structuredErr.message)
            return@map if (hint != null && !part.text.contains("Minimal example arguments:")) {
                part.copy(text = "${part.text}\n[Hint] $hint")
            } else {
                part
            }
        }
        val enriched = if (parsed != null && trimmed.contains("\"artifact\"")) {
            val updated = enrichArtifactJson(parsed, codeModeEnabled = codeModeEnabled, zoneId = zoneId)
            if (updated === parsed) part.text else updated.toString()
        } else {
            part.text
        }
        if (enriched == part.text) part else part.copy(text = enriched)
    }
}

/**
 * 无损增强 JSON 返回体中的 `artifact` 对象：
 * - 将 `expires_at` / `expiresAt`（支持 ISO-8601 字符串与 Unix 秒/毫秒时间戳）格式化为本地可读时间 `expires_at_readable`；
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
    val rawExpiry = artifact["expires_at"] ?: artifact["expiresAt"]
    if (url.isEmpty() && rawExpiry == null) return element

    val readableExpiry = if (rawExpiry != null && "expires_at_readable" !in artifact) {
        formatArtifactExpiryReadable(rawExpiry, zoneId)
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

internal fun formatArtifactExpiryReadable(raw: JsonElement, zoneId: ZoneId = ZoneId.systemDefault()): String? {
    val primitive = raw as? JsonPrimitive ?: return null
    if (primitive.isString) {
        val text = primitive.content.trim()
        if (text.isEmpty()) return null
        return formatIsoTimestampReadable(text, zoneId)
            ?: text.toDoubleOrNull()?.let { formatEpochTimestampReadable(it, zoneId) }
    }
    // 排除布尔值，仅处理 Unix 秒/毫秒数字时间戳
    if (primitive.booleanOrNull != null) return null
    return primitive.content.toDoubleOrNull()?.let { formatEpochTimestampReadable(it, zoneId) }
}

private fun formatEpochTimestampReadable(epochValue: Double, zoneId: ZoneId): String? {
    if (!epochValue.isFinite() || epochValue <= 0.0) return null
    val millis = if (epochValue >= 1e11) epochValue.toLong() else (epochValue * 1000.0).toLong()
    val instant = runCatching { Instant.ofEpochMilli(millis) }.getOrNull() ?: return null
    return LOCAL_TIME_FORMATTER.format(instant.atZone(zoneId))
}

internal fun formatIsoTimestampReadable(iso: String, zoneId: ZoneId = ZoneId.systemDefault()): String? {
    val instant = runCatching { Instant.parse(iso) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()
        ?: return null
    return LOCAL_TIME_FORMATTER.format(instant.atZone(zoneId))
}
