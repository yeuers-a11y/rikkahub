package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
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
import kotlin.math.floor

private const val MAX_NORMALIZATION_DEPTH = 16
private const val MAX_VALUE_PREVIEW_CHARS = 40
private const val MAX_VALID_PARAMETERS_IN_ERROR = 24
private const val MAX_ENUM_VALUES_IN_ERROR = 12
private const val MAX_ERROR_ITEM_PREVIEW_CHARS = 80
private const val MAX_VALIDATION_ISSUES_IN_ERROR = 8
private const val MAX_SAFE_IEEE754_INT = 9_007_199_254_740_991.0
private val STRICT_INTEGER_REGEX = Regex("^[+-]?\\d+$")
private val STRICT_NUMBER_REGEX = Regex("^[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?$")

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
        value == null || value is JsonNull || value.toString() == "null"
    }
}

internal enum class ArgumentIssueKind {
    MISSING_REQUIRED,
    UNKNOWN_PARAMETER,
    INVALID_ENUM,
    TYPE_MISMATCH,
}

internal data class ArgumentIssue(
    val kind: ArgumentIssueKind,
    val parameter: String,
    val message: String,
    val suggestion: String? = null,
)

internal data class ArgumentCoercion(
    val path: String,
    val fromType: String,
    val toType: String,
    val originalPreview: String,
    val normalizedPreview: String,
)

internal data class ArgumentNormalizationResult(
    val arguments: JsonObject,
    val coercions: List<ArgumentCoercion>,
)

/**
 * 基于目标工具的 JSON Schema 对入参执行无损、确定性的类型归一化，并在 [ArgumentNormalizationResult.coercions]
 * 中记录每一处「原始类型 -> 目标类型」转换供日志与指标追踪。
 *
 * 解决代理工具（如 `call_tool` 的无类型 `arguments: object`）或上游网关/XML 解析器/模型造成的类型漂移：
 * - 编码型数字样字符串被误转为整数/浮点/布尔（如 `subject_code=122114` -> `"122114"`）；
 * - 数值/布尔字段被序列化为字符串（如 `book="30"` -> `30`、`include_zero="true"` -> `true`）；
 * - Protobuf Struct / JS Number 将整数表示成 `.0` 浮点（如 `book=30.0` -> `30`）；
 * - 可空非字符串字段收到字面 `"null"` -> `JsonNull`；
 * - 嵌套对象/数组字段被整体序列化为 JSON 字符串（如 `entries="[...]"` -> `[...]`），并递归归一化其子元素与子属性。
 *
 * 严格保守边界：
 * - 若入参已符合 schema 允许类型（含联合类型如 `string|integer`），绝不改写其标量类型；
 * - 仅当非 null 允许类型唯一且转换无损时执行（拒绝 `"yes"`->bool、`"3.5"`->int、`null`->`"null"`、`{}`->string 等）；
 * - 若属性声明了 `enum`/`const`，仅在归一化后的候选值命中该集合时生效，避免掩盖真实入参错误。
 */
internal fun normalizeArgumentsForSchema(
    schema: InputSchema?,
    args: JsonObject,
): ArgumentNormalizationResult {
    val objSchema = schema as? InputSchema.Obj ?: return ArgumentNormalizationResult(args, emptyList())
    if (args.isEmpty() || objSchema.properties.isEmpty()) {
        return ArgumentNormalizationResult(args, emptyList())
    }
    val coercions = mutableListOf<ArgumentCoercion>()
    var changed = false
    val normalizedMap = LinkedHashMap<String, JsonElement>(args.size)
    for ((key, value) in args) {
        val propSchema = objSchema.properties[key] as? JsonObject
        val normalized = if (propSchema != null) {
            normalizeValueForSchema(
                propSchema = propSchema,
                value = value,
                path = key,
                depth = 0,
                coercions = coercions,
            )
        } else {
            value
        }
        if (normalized !== value) changed = true
        normalizedMap[key] = normalized
    }
    return if (changed) {
        ArgumentNormalizationResult(JsonObject(normalizedMap), coercions)
    } else {
        ArgumentNormalizationResult(args, coercions)
    }
}

internal fun logArgumentCoercions(
    channel: String,
    toolName: String,
    coercions: List<ArgumentCoercion>,
) {
    if (coercions.isEmpty()) return
    val summary = coercions.joinToString(", ") { c ->
        "${c.path}: ${c.fromType}(${c.originalPreview}) -> ${c.toType}(${c.normalizedPreview})"
    }
    runCatching {
        android.util.Log.i("ToolArgs", "[$channel] Normalized args for $toolName: $summary")
    }
}

private fun normalizeValueForSchema(
    propSchema: JsonObject,
    value: JsonElement,
    path: String,
    depth: Int,
    coercions: MutableList<ArgumentCoercion>,
): JsonElement {
    if (depth >= MAX_NORMALIZATION_DEPTH) return value
    if (value is JsonNull) return value

    val allowedTypes = extractAllowedSchemaTypes(propSchema)
    val nonNullAllowed = allowedTypes - "null"
    val enumValues = propSchema["enum"] as? JsonArray
    val hasConst = "const" in propSchema
    val constValue = propSchema["const"]

    fun passesEnumAndConst(candidate: JsonElement): Boolean {
        if (hasConst && constValue != null && !jsonValuesEqual(candidate, constValue)) return false
        if (enumValues != null && enumValues.isNotEmpty() && !matchesAnyEnumValue(candidate, enumValues)) return false
        return true
    }

    fun recordAndReturn(fromType: String, toType: String, candidate: JsonElement): JsonElement {
        coercions += ArgumentCoercion(
            path = path,
            fromType = fromType,
            toType = toType,
            originalPreview = previewJsonValue(value),
            normalizedPreview = previewJsonValue(candidate),
        )
        return candidate
    }

    when (value) {
        is JsonPrimitive -> {
            // 1. 仅期望 integer（不允许 number）时，把来自 Protobuf Struct / JS Number 的精确整数浮点（如 30.0）规范化为整数 30
            if ("integer" in allowedTypes && "number" !in allowedTypes &&
                !value.isString && value.booleanOrNull == null && value.longOrNull == null &&
                isSafeIntegralDouble(value)
            ) {
                val candidate = JsonPrimitive(value.doubleOrNull!!.toLong())
                if (passesEnumAndConst(candidate)) {
                    return recordAndReturn("number", "integer", candidate)
                }
            }

            // 2. 已满足 schema 允许的标量类型（例如联合类型 string|integer）时原样透传
            if (allowedTypes.isNotEmpty() && matchesAnyAllowedType(value, allowedTypes)) {
                return value
            }

            // 3. 可空且不允许 string 的字段收到字面 "null" 时转为 JsonNull
            if (value.isString && "null" in allowedTypes && "string" !in allowedTypes &&
                value.content.trim().equals("null", ignoreCase = true)
            ) {
                if (passesEnumAndConst(JsonNull)) {
                    return recordAndReturn("string", "null", JsonNull)
                }
            }

            // 4. 仅当非 null 目标类型明确唯一时执行无损归一化
            val expectsNumber = nonNullAllowed == setOf("number") ||
                nonNullAllowed == setOf("integer", "number")
            when {
                nonNullAllowed == setOf("string") && !value.isString -> {
                    val candidate = JsonPrimitive(value.content)
                    if (passesEnumAndConst(candidate)) {
                        return recordAndReturn(describeJsonValueType(value), "string", candidate)
                    }
                }

                nonNullAllowed == setOf("integer") && value.isString -> {
                    val trimmed = value.content.trim()
                    if (STRICT_INTEGER_REGEX.matches(trimmed)) {
                        val longVal = trimmed.toLongOrNull()
                        if (longVal != null) {
                            val candidate = JsonPrimitive(longVal)
                            if (passesEnumAndConst(candidate)) {
                                return recordAndReturn("string", "integer", candidate)
                            }
                        }
                    }
                }

                expectsNumber && value.isString -> {
                    val trimmed = value.content.trim()
                    if (STRICT_NUMBER_REGEX.matches(trimmed)) {
                        val candidate = trimmed.toLongOrNull()?.let(::JsonPrimitive)
                            ?: trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let(::JsonPrimitive)
                        if (candidate != null && passesEnumAndConst(candidate)) {
                            return recordAndReturn("string", "number", candidate)
                        }
                    }
                }

                nonNullAllowed == setOf("boolean") && value.isString -> {
                    val boolVal = when (value.content.trim().lowercase(Locale.ROOT)) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    }
                    if (boolVal != null) {
                        val candidate = JsonPrimitive(boolVal)
                        if (passesEnumAndConst(candidate)) {
                            return recordAndReturn("string", "boolean", candidate)
                        }
                    }
                }

                nonNullAllowed == setOf("array") && value.isString -> {
                    val trimmed = value.content.trim()
                    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                        val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                        if (parsed != null) {
                            coercions += ArgumentCoercion(
                                path = path,
                                fromType = "string",
                                toType = "array",
                                originalPreview = previewJsonValue(value),
                                normalizedPreview = previewJsonValue(parsed),
                            )
                            return normalizeArrayForSchema(propSchema, parsed, path, depth + 1, coercions)
                        }
                    }
                }

                nonNullAllowed == setOf("object") && value.isString -> {
                    val trimmed = value.content.trim()
                    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                        val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                        if (parsed != null) {
                            coercions += ArgumentCoercion(
                                path = path,
                                fromType = "string",
                                toType = "object",
                                originalPreview = previewJsonValue(value),
                                normalizedPreview = previewJsonValue(parsed),
                            )
                            return normalizeObjectForSchema(propSchema, parsed, path, depth + 1, coercions)
                        }
                    }
                }
            }
            return value
        }

        is JsonObject -> return normalizeObjectForSchema(propSchema, value, path, depth + 1, coercions)
        is JsonArray -> return normalizeArrayForSchema(propSchema, value, path, depth + 1, coercions)
    }
}

private data class ResolvedObjectSchema(
    val properties: Map<String, JsonObject>,
    val additionalProperties: JsonObject?,
)

private data class ResolvedArraySchema(
    val items: JsonObject?,
    val prefixItems: List<JsonObject>?,
)

private fun normalizeObjectForSchema(
    schema: JsonObject,
    obj: JsonObject,
    path: String,
    depth: Int,
    coercions: MutableList<ArgumentCoercion>,
): JsonObject {
    if (obj.isEmpty() || depth >= MAX_NORMALIZATION_DEPTH) return obj
    val resolved = resolveNestedObjectSchema(schema, depth = 0) ?: return obj
    var changed = false
    val updated = LinkedHashMap<String, JsonElement>(obj.size)
    for ((key, childValue) in obj) {
        val childSchema = resolved.properties[key] ?: resolved.additionalProperties
        val normalizedChild = if (childSchema != null) {
            normalizeValueForSchema(
                propSchema = childSchema,
                value = childValue,
                path = "$path.$key",
                depth = depth,
                coercions = coercions,
            )
        } else {
            childValue
        }
        if (normalizedChild !== childValue) changed = true
        updated[key] = normalizedChild
    }
    return if (changed) JsonObject(updated) else obj
}

private fun normalizeArrayForSchema(
    schema: JsonObject,
    array: JsonArray,
    path: String,
    depth: Int,
    coercions: MutableList<ArgumentCoercion>,
): JsonArray {
    if (array.isEmpty() || depth >= MAX_NORMALIZATION_DEPTH) return array
    val resolved = resolveNestedArraySchema(schema, depth = 0) ?: return array
    var changed = false
    val updated = ArrayList<JsonElement>(array.size)
    array.forEachIndexed { index, elem ->
        val itemSchema = resolved.prefixItems?.getOrNull(index) ?: resolved.items
        val normalizedElem = if (itemSchema != null) {
            normalizeValueForSchema(
                propSchema = itemSchema,
                value = elem,
                path = "$path[$index]",
                depth = depth,
                coercions = coercions,
            )
        } else {
            elem
        }
        if (normalizedElem !== elem) changed = true
        updated += normalizedElem
    }
    return if (changed) JsonArray(updated) else array
}

private fun resolveNestedObjectSchema(schema: JsonObject, depth: Int): ResolvedObjectSchema? {
    if (depth >= 4) return null
    val props = LinkedHashMap<String, JsonObject>()
    (schema["properties"] as? JsonObject)?.forEach { (k, v) ->
        if (v is JsonObject) props[k] = v
    }
    var additionalProps = schema["additionalProperties"] as? JsonObject

    (schema["allOf"] as? JsonArray)?.forEach { branch ->
        val branchObj = branch as? JsonObject ?: return@forEach
        val nested = resolveNestedObjectSchema(branchObj, depth + 1) ?: return@forEach
        props.putAll(nested.properties)
        if (additionalProps == null) additionalProps = nested.additionalProperties
    }

    if (props.isNotEmpty() || additionalProps != null) {
        return ResolvedObjectSchema(props, additionalProps)
    }

    // 兼容 Optional[Model] 等联合结构：仅当存在唯一 object 分支时安全解包
    val unionBranches = (schema["anyOf"] as? JsonArray) ?: (schema["oneOf"] as? JsonArray)
    if (unionBranches != null) {
        val objectBranches = unionBranches.mapNotNull { branch ->
            val branchObj = branch as? JsonObject ?: return@mapNotNull null
            resolveNestedObjectSchema(branchObj, depth + 1)
        }
        if (objectBranches.size == 1) return objectBranches.single()
    }
    return null
}

private fun resolveNestedArraySchema(schema: JsonObject, depth: Int): ResolvedArraySchema? {
    if (depth >= 4) return null
    var items = schema["items"] as? JsonObject
    var prefixItems = (schema["prefixItems"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.takeIf { it.isNotEmpty() }

    (schema["allOf"] as? JsonArray)?.forEach { branch ->
        val branchObj = branch as? JsonObject ?: return@forEach
        val nested = resolveNestedArraySchema(branchObj, depth + 1) ?: return@forEach
        if (items == null) items = nested.items
        if (prefixItems == null) prefixItems = nested.prefixItems
    }

    if (items != null || prefixItems != null) {
        return ResolvedArraySchema(items, prefixItems)
    }

    val unionBranches = (schema["anyOf"] as? JsonArray) ?: (schema["oneOf"] as? JsonArray)
    if (unionBranches != null) {
        val arrayBranches = unionBranches.mapNotNull { branch ->
            val branchObj = branch as? JsonObject ?: return@mapNotNull null
            resolveNestedArraySchema(branchObj, depth + 1)
        }
        if (arrayBranches.size == 1) return arrayBranches.single()
    }
    return null
}

/**
 * 顶层参数前置校验，覆盖四类高频错误：
 * 1. 缺失必填字段（在 `properties` 中声明且无非 null `default`）；
 * 2. 未知字段名及拼写/命名风格纠错建议（Levenshtein <= 2 或忽略大小写与 `_`/`-` 匹配）；
 * 3. 枚举值非法（不在 `enum` 集合中）；
 * 4. 明显的基础类型冲突（integer / number / boolean / string / array / object）。
 */
internal fun validateTopLevelArguments(schema: InputSchema?, args: JsonObject): List<ArgumentIssue> {
    val objSchema = schema as? InputSchema.Obj ?: return emptyList()
    val properties = objSchema.properties
    val issues = mutableListOf<ArgumentIssue>()

    // 1. 缺失必填参数
    val missingRequired = findMissingRequiredParameters(objSchema, args)
    for (key in missingRequired) {
        issues += ArgumentIssue(
            kind = ArgumentIssueKind.MISSING_REQUIRED,
            parameter = key,
            message = "Missing required '${key.previewErrorField()}'.",
        )
    }

    if (properties.isEmpty()) return issues

    val declaredKeys = properties.keys
    val sortedDeclared = declaredKeys.sorted()

    // 2. 未知字段检测 + 拼写纠错建议
    for (key in args.keys) {
        if (key in properties) continue
        val suggestion = findClosestParameterName(key, declaredKeys)
        val displayKey = key.previewErrorField()
        val msg = if (suggestion != null) {
            "Unknown '$displayKey'. Did you mean '${suggestion.previewErrorField()}'?"
        } else {
            "Unknown '$displayKey'. Valid: ${formatBoundedErrorList(sortedDeclared, MAX_VALID_PARAMETERS_IN_ERROR)}."
        }
        issues += ArgumentIssue(
            kind = ArgumentIssueKind.UNKNOWN_PARAMETER,
            parameter = key,
            message = msg,
            suggestion = suggestion,
        )
    }

    // 3. 枚举与基础类型校验
    val requiredSet = objSchema.required.orEmpty().toSet()
    for ((key, value) in args) {
        val propSchema = properties[key] as? JsonObject ?: continue
        val allowedTypes = extractAllowedSchemaTypes(propSchema)

        if (value is JsonNull) {
            // 可选字段传 null 或 schema 显式允许 null 时放行；必填字段为 null 已由步骤 1 拦截
            if (key !in requiredSet || "null" in allowedTypes) continue
        }

        val enumValues = propSchema["enum"] as? JsonArray
        if (enumValues != null && enumValues.isNotEmpty() && !matchesAnyEnumValue(value, enumValues)) {
            val allowedDisplay = formatBoundedErrorList(
                enumValues.map { it.toString() },
                MAX_ENUM_VALUES_IN_ERROR,
            )
            issues += ArgumentIssue(
                kind = ArgumentIssueKind.INVALID_ENUM,
                parameter = key,
                message = "Invalid '${key.previewErrorField()}': ${previewJsonValue(value)}; " +
                    "expected one of [$allowedDisplay].",
            )
            continue
        }

        if (allowedTypes.isNotEmpty() && !matchesAnyAllowedType(value, allowedTypes)) {
            issues += ArgumentIssue(
                kind = ArgumentIssueKind.TYPE_MISMATCH,
                parameter = key,
                message = "Invalid '${key.previewErrorField()}': expected ${allowedTypes.joinToString(
                    "|"
                )}, got ${describeJsonValueType(value)} (${previewJsonValue(value)}).",
            )
        }
    }

    return issues
}

internal fun formatArgumentValidationError(tool: Tool, issues: List<ArgumentIssue>): String {
    val schema = tool.parameters()
    val example = buildMinimalParameterExample(schema)
    val shown = issues.take(MAX_VALIDATION_ISSUES_IN_ERROR)
    return buildString {
        append("Invalid arguments for '${tool.name}': ")
        append(shown.joinToString(" ") { it.message })
        if (issues.size > shown.size) {
            append(" (+${issues.size - shown.size} more)")
        }
        append(" Minimal example arguments: $example")
    }
}

private fun formatBoundedErrorList(items: List<String>, maxItems: Int): String {
    val previewed = items.take(maxItems).map { it.previewErrorField() }
    if (items.size <= maxItems) return previewed.joinToString(", ")
    val omitted = items.size - maxItems
    return previewed.joinToString(", ") + ", … (+$omitted more)"
}

private fun String.previewErrorField(): String =
    if (length <= MAX_ERROR_ITEM_PREVIEW_CHARS) {
        this
    } else {
        take(MAX_ERROR_ITEM_PREVIEW_CHARS - 1) + "…"
    }

internal fun findClosestParameterName(unknown: String, candidates: Set<String>): String? {
    if (unknown.isBlank() || candidates.isEmpty()) return null
    val normUnknown = normalizeIdentifier(unknown)
    if (normUnknown.isNotEmpty()) {
        val exactNorm = candidates.filter { normalizeIdentifier(it) == normUnknown }
        if (exactNorm.size == 1) return exactNorm.single()
    }
    val lowerUnknown = unknown.lowercase(Locale.ROOT)
    val maxDist = if (lowerUnknown.length <= 2) 1 else 2
    var best: String? = null
    var bestDist = Int.MAX_VALUE
    for (candidate in candidates.sorted()) {
        val dist = levenshteinDistance(lowerUnknown, candidate.lowercase(Locale.ROOT))
        if (dist <= maxDist && dist < bestDist) {
            bestDist = dist
            best = candidate
        }
    }
    return best
}

internal fun normalizeIdentifier(raw: String): String = buildString(raw.length) {
    for (c in raw) {
        if (c.isLetterOrDigit()) append(c.lowercaseChar())
    }
}

internal fun levenshteinDistance(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    val prev = IntArray(b.length + 1) { it }
    val curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        val ca = a[i - 1]
        for (j in 1..b.length) {
            val cost = if (ca == b[j - 1]) 0 else 1
            curr[j] = minOf(
                curr[j - 1] + 1,
                prev[j] + 1,
                prev[j - 1] + cost,
            )
        }
        System.arraycopy(curr, 0, prev, 0, prev.size)
    }
    return prev[b.length]
}

private fun extractAllowedSchemaTypes(propSchema: JsonObject): Set<String> {
    val result = LinkedHashSet<String>()
    when (val rawType = propSchema["type"]) {
        is JsonPrimitive -> rawType.contentOrNull?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?.let { result += it }
        is JsonArray -> rawType.forEach { elem ->
            (elem as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
                ?.let { result += it }
        }
        else -> Unit
    }
    if (result.isNotEmpty()) return result

    // 兼容 anyOf / oneOf（如 Pydantic Optional[str] 生成的 anyOf: [{type: "string"}, {type: "null"}]）
    val unionBranches = (propSchema["anyOf"] as? JsonArray) ?: (propSchema["oneOf"] as? JsonArray)
    if (unionBranches != null && unionBranches.isNotEmpty()) {
        val unionTypes = LinkedHashSet<String>()
        for (branch in unionBranches) {
            val branchObj = branch as? JsonObject ?: return emptySet()
            val branchTypes = extractAllowedSchemaTypes(branchObj)
            if (branchTypes.isEmpty()) {
                // 存在无类型约束的分支时放弃严格类型拦截，避免误杀
                return emptySet()
            }
            unionTypes += branchTypes
        }
        return unionTypes
    }

    // 兼容 allOf（如 Pydantic/OpenAPI 包装 $ref 与 description 产生的 allOf: [{type: "string"}]）
    val allOfBranches = propSchema["allOf"] as? JsonArray
    if (allOfBranches != null && allOfBranches.isNotEmpty()) {
        val typedBranches = allOfBranches.mapNotNull { branch ->
            (branch as? JsonObject)?.let(::extractAllowedSchemaTypes)?.takeIf { it.isNotEmpty() }
        }
        if (typedBranches.isNotEmpty()) {
            val intersection = LinkedHashSet(typedBranches.first())
            for (i in 1 until typedBranches.size) {
                intersection.retainAll(typedBranches[i])
            }
            if (intersection.isNotEmpty()) return intersection
        }
    }

    // 兼容未显式声明 type 但声明了 const 或同构 enum 的 schema
    if ("const" in propSchema) {
        val constType = describeJsonValueType(propSchema["const"]!!)
        if (constType != "unknown") return setOf(constType)
    }
    val enumValues = propSchema["enum"] as? JsonArray
    if (enumValues != null && enumValues.isNotEmpty()) {
        val inferred = LinkedHashSet<String>()
        for (item in enumValues) {
            val t = describeJsonValueType(item)
            if (t == "unknown") return emptySet()
            inferred += t
        }
        if (inferred.isNotEmpty()) return inferred
    }

    return emptySet()
}

private fun matchesAnyAllowedType(value: JsonElement, allowedTypes: Set<String>): Boolean =
    allowedTypes.any { expected ->
        when (expected) {
            "string" -> value is JsonPrimitive && value.isString
            "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
            "integer" -> value is JsonPrimitive && !value.isString && value.booleanOrNull == null &&
                isIntegralPrimitive(value)
            "number" -> value is JsonPrimitive && !value.isString && value.booleanOrNull == null &&
                value.doubleOrNull != null
            "array" -> value is JsonArray
            "object" -> value is JsonObject
            "null" -> value is JsonNull
            else -> true
        }
    }

private fun isIntegralPrimitive(value: JsonPrimitive): Boolean {
    if (value.longOrNull != null) return true
    val d = value.doubleOrNull ?: return false
    return d.isFinite() && d == floor(d) && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()
}

private fun isSafeIntegralDouble(value: JsonPrimitive): Boolean {
    val d = value.doubleOrNull ?: return false
    return d.isFinite() && d == floor(d) && d >= -MAX_SAFE_IEEE754_INT && d <= MAX_SAFE_IEEE754_INT
}

private fun jsonValuesEqual(a: JsonElement, b: JsonElement): Boolean =
    if (a == b) {
        true
    } else if (a is JsonPrimitive && b is JsonPrimitive &&
        !a.isString && !b.isString &&
        a.booleanOrNull == null && b.booleanOrNull == null
    ) {
        val ad = a.doubleOrNull
        val bd = b.doubleOrNull
        ad != null && bd != null && ad == bd
    } else {
        false
    }

private fun matchesAnyEnumValue(value: JsonElement, enumValues: JsonArray): Boolean =
    enumValues.any { candidate -> jsonValuesEqual(candidate, value) }

private fun previewJsonValue(value: JsonElement): String {
    val raw = value.toString()
    return if (raw.length <= MAX_VALUE_PREVIEW_CHARS) {
        raw
    } else {
        raw.take(MAX_VALUE_PREVIEW_CHARS - 1) + "…"
    }
}

private fun describeJsonValueType(value: JsonElement): String = when (value) {
    is JsonNull -> "null"
    is JsonArray -> "array"
    is JsonObject -> "object"
    is JsonPrimitive -> when {
        value.isString -> "string"
        value.booleanOrNull != null -> "boolean"
        isIntegralPrimitive(value) -> "integer"
        value.doubleOrNull != null -> "number"
        else -> "unknown"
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
        else -> {
            // 兼容 anyOf / oneOf / allOf（如 Pydantic Optional[int]）
            val branches = (schema["anyOf"] as? JsonArray)
                ?: (schema["oneOf"] as? JsonArray)
                ?: (schema["allOf"] as? JsonArray)
            branches?.mapNotNull { it as? JsonObject }
                ?.firstNotNullOfOrNull { branch ->
                    val branchTypes = extractAllowedSchemaTypes(branch) - "null"
                    branchTypes.firstOrNull()
                }
        }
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
    return buildString {
        if (missingRequired.isNotEmpty()) {
            append(
                "Missing required for '${tool.name}': " +
                    "${formatBoundedErrorList(missingRequired, MAX_VALID_PARAMETERS_IN_ERROR)}. "
            )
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
                "Use load_artifact(res|url) in $CODE_EXECUTE_TOOL_NAME to fetch/filter full data without context bloat."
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
