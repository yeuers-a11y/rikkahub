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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart

private val CODE_MODE_CONTENT_KEYS = setOf("stdout", "stderr", "result", "error", "resetReason")
private val CODE_MODE_VARIABLE_KEYS = setOf("variables", "variablesRemoved")

private const val SEARCH_TOOLS_CAP_HINT = "Payload capped; narrow query or lower limit."
private const val SEARCH_TOOL_COMPACT_TEXT_CHARS = 400
private const val SEARCH_TOOL_MINIMAL_SIGNATURE_CHARS = 240
private const val SEARCH_TOOL_MINIMAL_TEXT_CHARS = 120
private const val CALL_TOOL_BATCH_HINT = "Batch results truncated; call fewer tools or use code_execute."
private const val CALL_TOOL_BATCH_ERROR_CHARS = 2 * 1024

private val SEARCH_TOOLS_EXTRA_KEYS = setOf("resources", "skills", "resourcesHint", "skillsHint")
private val CALL_TOOL_BATCH_REBUILT_KEYS = setOf(
    "batch",
    "total",
    "succeeded",
    "results",
    "resultsOmitted",
    "hint",
)
private val SEARCH_TOOLS_REBUILT_KEYS = setOf(
    "detail",
    "tools",
    "toolsOmitted",
    "detailTrimmed",
    "requestedDetail",
    "hint",
    "serverInstructions",
    "serverInstructionsTruncated",
    "serverInstructionsOmitted",
    "unmatchedNames",
    "unmatchedNamesOmitted",
    "resources",
    "skills",
    "resourcesHint",
    "skillsHint",
    "extrasOmitted",
)

private enum class SearchToolEntryFit {
    FULL,
    COMPACT,
    MINIMAL,
}

/**
 * `code_execute` 的输出是供 UI 解析并执行暂存操作的结构化信封，不能走通用 JSON 采样截断。
 * 预算不足时优先压缩 `stdout`/`stderr`/`result`/`error`，再省略变量摘要，最后才削减 `emittedFiles`/`stagedActions`，
 * 并始终保留 `ok` 与明确的截断标记。
 */
internal fun fitCodeModeOutputToChars(
    output: List<UIMessagePart>,
    maxChars: Int,
): List<UIMessagePart> {
    if (maxChars <= 0) return stripTextForZeroBudget(output)
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    val nonTextParts = output.filter { it !is UIMessagePart.Text }
    val fullText = if (textParts.size == 1) textParts.single().text else textParts.joinToString("\n") { it.text }
    if (fullText.length <= maxChars) return output

    val root = parseJsonContainer(fullText) as? JsonObject
        ?: return boundToolOutputToChars(output, maxChars)
    val fitted = compactCodeModeEnvelope(root, fullText.length, maxChars)
    val metadata = textParts.firstNotNullOfOrNull { it.metadata }
    return listOf(UIMessagePart.Text(text = fitted, metadata = metadata)) + nonTextParts
}

/**
 * 判断 `code_execute` 本轮结果里的变量摘要有没有真正交到模型手上：工具内部已经省掉（`variablesOmitted`），
 * 或原始信封带变量而收尾后的信封里没有了，都算没送达。
 */
internal fun codeModeVariablesNotDelivered(
    raw: List<UIMessagePart>,
    fitted: List<UIMessagePart>,
): Boolean {
    val rawRoot = parseJsonContainer(raw.joinedText()) as? JsonObject ?: return false
    if (rawRoot["variablesOmitted"].isTrue()) return true
    if (CODE_MODE_VARIABLE_KEYS.none { it in rawRoot }) return false
    if (fitted === raw) return false
    val fittedRoot = parseJsonContainer(fitted.joinedText()) as? JsonObject ?: return true
    return CODE_MODE_VARIABLE_KEYS.none { it in fittedRoot } || fittedRoot["variablesOmitted"].isTrue()
}

private fun List<UIMessagePart>.joinedText(): String {
    val texts = filterIsInstance<UIMessagePart.Text>()
    return if (texts.size == 1) texts.single().text else texts.joinToString("\n") { it.text }
}

private fun JsonElement?.isTrue(): Boolean = (this as? JsonPrimitive)?.booleanOrNull == true

private fun compactCodeModeEnvelope(
    root: JsonObject,
    originalChars: Int,
    maxChars: Int,
): String {
    val originalEncoded = root.toString()
    if (originalEncoded.length <= maxChars) return originalEncoded

    val maxContentLength = CODE_MODE_CONTENT_KEYS.maxOfOrNull { key -> codeModeContentLength(root[key]) } ?: 0
    val maxEmitted = (root["emittedFiles"] as? JsonArray)?.size ?: 0
    val maxStaged = (root["stagedActions"] as? JsonArray)?.size ?: 0
    val maxFailed = (root["failedToolCalls"] as? JsonArray)?.size ?: 0

    fun candidate(
        contentLimit: Int,
        includeVariables: Boolean = true,
        emittedLimit: Int = maxEmitted,
        stagedLimit: Int = maxStaged,
        failedLimit: Int = maxFailed,
    ): String = buildCodeModeCandidate(
        root = root,
        originalChars = originalChars,
        contentLimit = contentLimit,
        includeVariables = includeVariables,
        emittedLimit = emittedLimit,
        stagedLimit = stagedLimit,
        failedLimit = failedLimit,
    ).toString()

    largestFittingString(maxChars, maxContentLength) { limit ->
        candidate(contentLimit = limit, includeVariables = true)
    }?.let { return it }
    largestFittingString(maxChars, maxContentLength) { limit ->
        candidate(contentLimit = limit, includeVariables = false)
    }?.let { return it }
    largestFittingString(maxChars, maxEmitted) { limit ->
        candidate(contentLimit = 0, includeVariables = false, emittedLimit = limit)
    }?.let { return it }
    largestFittingString(maxChars, maxFailed) { limit ->
        candidate(contentLimit = 0, includeVariables = false, emittedLimit = 0, failedLimit = limit)
    }?.let { return it }
    largestFittingString(maxChars, maxStaged) { limit ->
        candidate(contentLimit = 0, includeVariables = false, emittedLimit = 0, failedLimit = 0, stagedLimit = limit)
    }?.let { return it }

    val minimal = buildJsonObject {
        root["ok"]?.let { put("ok", it) }
        put("outputTruncated", true)
        put("originalChars", originalChars)
    }.toString()
    if (minimal.length <= maxChars) return minimal
    val okOnly = buildJsonObject {
        root["ok"]?.let { put("ok", it) }
    }.toString()
    if (okOnly.length <= maxChars) return okOnly
    return if (maxChars >= 2) "{}" else ""
}

private fun buildCodeModeCandidate(
    root: JsonObject,
    originalChars: Int,
    contentLimit: Int,
    includeVariables: Boolean,
    emittedLimit: Int,
    stagedLimit: Int,
    failedLimit: Int,
): JsonObject = buildJsonObject {
    val originalFailedOmitted = root["omittedFailedToolCalls"].intValue()
    val failedArraySize = (root["failedToolCalls"] as? JsonArray)?.size ?: 0
    val failedDropped = (failedArraySize - failedLimit.coerceIn(0, failedArraySize)).coerceAtLeast(0)
    val resultTruncated = root["result"]?.let { it !is JsonNull && codeModeContentLength(it) > contentLimit } == true

    for ((key, value) in root) {
        when (key) {
            in CODE_MODE_CONTENT_KEYS -> put(key, fitCodeModeContentValue(value, contentLimit))
            in CODE_MODE_VARIABLE_KEYS -> if (includeVariables) put(key, value)
            "emittedFiles" -> {
                val array = value as? JsonArray
                if (array != null) {
                    val kept = array.take(emittedLimit.coerceIn(0, array.size))
                    put("emittedFiles", JsonArray(kept))
                    val omitted = array.size - kept.size
                    if (omitted > 0) put("emittedFilesOmitted", omitted)
                } else {
                    put(key, value)
                }
            }
            "stagedActions" -> {
                val array = value as? JsonArray
                if (array != null) {
                    val kept = array.take(stagedLimit.coerceIn(0, array.size))
                    put("stagedActions", JsonArray(kept))
                    val omitted = array.size - kept.size
                    if (omitted > 0) put("stagedActionsOmitted", omitted)
                } else {
                    put(key, value)
                }
            }
            "failedToolCalls" -> {
                val array = value as? JsonArray
                if (array != null) {
                    val kept = array.take(failedLimit.coerceIn(0, array.size))
                    put("failedToolCalls", JsonArray(kept))
                    val totalOmitted = originalFailedOmitted + failedDropped
                    if (totalOmitted > 0) put("omittedFailedToolCalls", totalOmitted)
                } else {
                    put(key, value)
                }
            }
            "omittedFailedToolCalls" -> Unit
            else -> put(key, value)
        }
    }
    if (resultTruncated) put("resultTruncated", true)
    if (!includeVariables && CODE_MODE_VARIABLE_KEYS.any { key -> key in root }) {
        put("variablesOmitted", true)
    }
    put("outputTruncated", true)
    put("originalChars", originalChars)
}

private fun codeModeContentLength(value: JsonElement?): Int = when (value) {
    null, JsonNull -> 0
    is JsonPrimitive -> if (value.isString) value.contentOrNull?.length ?: 0 else value.toString().length
    else -> value.toString().length
}

private fun fitCodeModeContentValue(
    value: JsonElement,
    limit: Int,
): JsonElement {
    if (value is JsonNull) return value
    val encoded = if (value is JsonPrimitive && value.isString) value.content else value.toString()
    if (encoded.length <= limit) return value
    if (limit <= 0) return JsonPrimitive("[omitted ${encoded.length} chars]")
    return JsonPrimitive(truncateJsonText(encoded, limit))
}

/**
 * `search_tools` 的返回是模型选择与调用延迟工具的目录，预算不足时按语义逐级缩减：
 * 优先保留工具条目（先完整、再摘要化最末字段、最后最小签名），再依次舍弃 extras、拦截说明与未命中列表。
 */
internal fun fitSearchToolsOutputToChars(
    output: List<UIMessagePart>,
    maxChars: Int,
): List<UIMessagePart> {
    if (maxChars <= 0) return stripTextForZeroBudget(output)
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    val nonTextParts = output.filter { it !is UIMessagePart.Text }
    val fullText = if (textParts.size == 1) textParts.single().text else textParts.joinToString("\n") { it.text }
    if (fullText.length <= maxChars) return output

    val root = parseJsonContainer(fullText) as? JsonObject
        ?: return boundToolOutputToChars(output, maxChars)
    val fitted = compactSearchCatalogEnvelope(root, maxChars)
    val metadata = textParts.firstNotNullOfOrNull { it.metadata }
    return listOf(UIMessagePart.Text(text = fitted, metadata = metadata)) + nonTextParts
}

/**
 * 批量 `call_tool` 的返回体是包含多个工具结果的结构化信封；预算不足时保留 `batch`/`total`/`succeeded`
 * 与逐项 `name`/`ok`/`errorCode`，按公平预览长度压缩 `result`/`error`，极端情况下才省略条目并标记 `resultsOmitted`。
 * 非批量 JSON（如单次 `call_tool` 透传的内层输出）返回 null，交给通用索引/截断路径。
 */
internal fun fitCallToolBatchOutputToChars(
    output: List<UIMessagePart>,
    maxChars: Int,
): List<UIMessagePart>? {
    if (maxChars <= 0) return null
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    if (textParts.isEmpty()) return null
    val fullText = if (textParts.size == 1) textParts.single().text else textParts.joinToString("\n") { it.text }
    val root = parseJsonContainer(fullText) as? JsonObject ?: return null
    if ((root["batch"] as? JsonPrimitive)?.booleanOrNull != true) return null
    val results = root["results"] as? JsonArray ?: return null
    if (fullText.length <= maxChars) return output

    val fitted = compactCallToolBatchEnvelope(root, results, maxChars)
    val metadata = textParts.firstNotNullOfOrNull { it.metadata }
    val nonTextParts = output.filter { it !is UIMessagePart.Text }
    return listOf(UIMessagePart.Text(text = fitted, metadata = metadata)) + nonTextParts
}

internal fun isCallToolBatchOutput(output: List<UIMessagePart>): Boolean {
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    if (textParts.isEmpty()) return false
    val root = parseJsonContainer(textParts.joinedText()) as? JsonObject ?: return false
    return (root["batch"] as? JsonPrimitive)?.booleanOrNull == true && root["results"] is JsonArray
}

/**
 * 给批量 call_tool 信封加上会话索引来源，收尾裁剪时这两个顶层字段会原样保留，
 * 模型看到被裁短的条目时可以按来源读回完整内容。不是批量信封时返回 null。
 */
internal fun withCallToolBatchSource(
    output: List<UIMessagePart>,
    sourceId: String,
): List<UIMessagePart>? {
    val textParts = output.filterIsInstance<UIMessagePart.Text>()
    if (textParts.isEmpty()) return null
    val root = parseJsonContainer(textParts.joinedText()) as? JsonObject ?: return null
    if ((root["batch"] as? JsonPrimitive)?.booleanOrNull != true) return null
    val tagged = buildJsonObject {
        root.forEach { (key, value) -> put(key, value) }
        put("source", sourceId)
        put(
            "more",
            "$CONTEXT_SEARCH_TOOL_NAME(queries=[\"...\"], source=\"$sourceId\") or " +
                "$CONTEXT_READ_TOOL_NAME(source=\"$sourceId\", chunk=N)",
        )
    }
    val metadata = textParts.firstNotNullOfOrNull { it.metadata }
    return listOf(UIMessagePart.Text(text = tagged.toString(), metadata = metadata)) +
        output.filter { it !is UIMessagePart.Text }
}

private fun compactCallToolBatchEnvelope(
    root: JsonObject,
    results: JsonArray,
    maxChars: Int,
): String {
    val total = (root["total"] as? JsonPrimitive)?.intOrNull ?: results.size
    val succeeded = root["succeeded"] ?: JsonPrimitive(0)
    val existingHint = root["hint"]?.takeIf { it !is JsonNull }
    val extraTopLevel = root.filterKeys { it !in CALL_TOOL_BATCH_REBUILT_KEYS }
    val maxResultLength = results.maxOfOrNull(::callToolResultLength) ?: 0

    fun build(
        resultsValue: JsonArray,
        omitted: Int,
        hint: String? = null,
    ): String = buildJsonObject {
        put("batch", true)
        put("total", total)
        put("succeeded", succeeded)
        put("results", resultsValue)
        if (omitted > 0) put("resultsOmitted", omitted)
        extraTopLevel.forEach { (key, value) -> put(key, value) }
        existingHint?.let { put("hint", it) }
        if (hint != null && existingHint == null) put("hint", hint)
    }.toString()

    fun fitItem(element: JsonElement, resultLimit: Int, errorLimit: Int): JsonObject {
        val obj = element as? JsonObject ?: return buildJsonObject {
            val (fitted, truncated) = fitBatchField(element, resultLimit)
            put("result", fitted)
            if (truncated) put("resultTruncated", true)
        }
        return buildJsonObject {
            obj.forEach { (key, value) ->
                when (key) {
                    "result" -> {
                        val (fitted, truncated) = fitBatchField(value, resultLimit)
                        put(key, fitted)
                        if (truncated) put("resultTruncated", true)
                    }
                    "error" -> {
                        val (fitted, truncated) = fitBatchField(value, errorLimit)
                        put(key, fitted)
                        if (truncated) put("errorTruncated", true)
                    }
                    else -> put(key, value)
                }
            }
        }
    }

    largestFittingString(maxChars, maxResultLength) { limit ->
        build(
            JsonArray(results.map { fitItem(it, resultLimit = limit, errorLimit = CALL_TOOL_BATCH_ERROR_CHARS) }),
            omitted = 0,
        )
    }?.let { return it }

    largestFittingString(maxChars, CALL_TOOL_BATCH_ERROR_CHARS) { limit ->
        build(
            JsonArray(results.map { fitItem(it, resultLimit = 0, errorLimit = limit) }),
            omitted = 0,
        )
    }?.let { return it }

    val minimalItems = results.map { fitItem(it, resultLimit = 0, errorLimit = 0) }
    var low = 0
    var high = results.size
    var best: String? = null
    while (low <= high) {
        val mid = (low + high) ushr 1
        val candidate = build(
            JsonArray(minimalItems.take(mid)),
            omitted = results.size - mid,
            hint = CALL_TOOL_BATCH_HINT,
        )
        if (candidate.length <= maxChars) {
            best = candidate
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    if (best != null) return best

    val compact = buildJsonObject {
        put("batch", true)
        put("total", total)
        put("results", buildJsonArray {})
        put("resultsOmitted", results.size)
        put("hint", CALL_TOOL_BATCH_HINT)
    }.toString()
    if (compact.length <= maxChars) return compact
    val tiny = buildJsonObject {
        put("batch", true)
        put("total", total)
        put("resultsOmitted", results.size)
    }.toString()
    if (tiny.length <= maxChars) return tiny
    return if (maxChars >= 2) "{}" else ""
}

private fun callToolResultLength(element: JsonElement): Int {
    val obj = element as? JsonObject ?: return element.toString().length
    val result = obj["result"] ?: return 0
    return if (result is JsonPrimitive && result.isString) result.content.length else result.toString().length
}

private fun fitBatchField(value: JsonElement, limit: Int): Pair<JsonElement, Boolean> {
    if (value is JsonNull) return value to false
    val text = if (value is JsonPrimitive && value.isString) value.content else value.toString()
    if (text.length <= limit) return value to false
    if (limit <= 0) return JsonPrimitive("[omitted ${text.length} chars]") to true
    return JsonPrimitive(truncateJsonText(text, limit)) to true
}

private fun compactSearchCatalogEnvelope(
    root: JsonObject,
    maxChars: Int,
): String {
    val originalEncoded = root.toString()
    if (originalEncoded.length <= maxChars) return originalEncoded

    val toolsArray = root["tools"] as? JsonArray ?: JsonArray(emptyList())
    val instructions = (root["serverInstructions"] as? JsonObject)?.takeIf { it.isNotEmpty() }
    val unmatched = (root["unmatchedNames"] as? JsonArray)?.takeIf { it.isNotEmpty() }
    val extras = root.filterKeys { it in SEARCH_TOOLS_EXTRA_KEYS }
    val base = root.filterKeys { it !in SEARCH_TOOLS_REBUILT_KEYS }

    val existingToolsOmitted = root["toolsOmitted"].intValue()
    val existingDetailTrimmed = root["detailTrimmed"].booleanValue()
    val existingHint = root["hint"]?.takeIf { it !is JsonNull }
    val requestedDetail = root["requestedDetail"] ?: root["detail"]
    val existingUnmatchedOmitted = root["unmatchedNamesOmitted"].intValue()
    val existingInstructionsTruncated = root["serverInstructionsTruncated"].booleanValue()
    val existingInstructionsOmitted = root["serverInstructionsOmitted"].booleanValue()
    val existingExtrasOmitted = root["extrasOmitted"].booleanValue()
    val hasInstructions = instructions != null
    val hasExtras = extras.isNotEmpty()

    data class SearchEnv(
        val instructions: JsonObject?,
        val instructionsTruncated: Boolean,
        val instructionsOmitted: Boolean,
        val includeExtras: Boolean,
        val unmatched: JsonArray?,
    )

    fun build(
        tools: JsonArray,
        omitDelta: Int,
        env: SearchEnv,
        entryDetailTrimmed: Boolean,
    ): String {
        val toolsOmitted = existingToolsOmitted + omitDelta
        val cappedByTools = toolsOmitted > 0
        val detailTrimmed = existingDetailTrimmed || cappedByTools || entryDetailTrimmed
        val effectiveHint = when {
            existingHint != null -> existingHint
            cappedByTools -> JsonPrimitive(SEARCH_TOOLS_CAP_HINT)
            else -> null
        }
        val unmatchedOmitted = existingUnmatchedOmitted +
            if (env.unmatched == null) (unmatched?.size ?: 0) else 0
        val originalDetail = root["detail"]?.let { (it as? JsonPrimitive)?.contentOrNull }
        val detailValue = if (entryDetailTrimmed) "compact" else originalDetail

        return buildJsonObject {
            base.forEach { (key, value) -> put(key, value) }
            detailValue?.let { put("detail", it) }
            if (detailTrimmed) {
                put("detailTrimmed", true)
                if (detailValue != originalDetail || root.containsKey("requestedDetail")) {
                    requestedDetail?.let { put("requestedDetail", it) }
                }
            }
            if (toolsOmitted > 0) put("toolsOmitted", toolsOmitted)
            effectiveHint?.let { put("hint", it) }
            val instructionValue = env.instructions
            if (instructionValue != null && instructionValue.isNotEmpty()) {
                put("serverInstructions", instructionValue)
                if (env.instructionsTruncated) put("serverInstructionsTruncated", true)
            } else if (hasInstructions || env.instructionsOmitted) {
                put("serverInstructionsOmitted", true)
            }
            put("tools", tools)
            env.unmatched?.takeIf { it.isNotEmpty() }?.let { put("unmatchedNames", it) }
            if (unmatchedOmitted > 0) put("unmatchedNamesOmitted", unmatchedOmitted)
            if (env.includeExtras && hasExtras) {
                extras.forEach { (key, value) -> put(key, value) }
                if (existingExtrasOmitted) put("extrasOmitted", true)
            } else if (hasExtras || existingExtrasOmitted) {
                put("extrasOmitted", true)
            }
        }.toString()
    }

    fun tryFitTools(
        entries: List<JsonElement>,
        env: SearchEnv,
        entryDetailTrimmed: Boolean,
    ): Pair<Int, String>? {
        val zero = build(JsonArray(emptyList()), entries.size, env, entryDetailTrimmed)
        if (zero.length > maxChars) return null
        var low = 1
        var high = entries.size
        var bestCount = 0
        var best: String? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = build(JsonArray(entries.take(mid)), entries.size - mid, env, entryDetailTrimmed)
            if (candidate.length <= maxChars) {
                bestCount = mid
                best = candidate
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best?.let { bestCount to it }
    }

    fun bestAcross(
        entries: List<JsonElement>,
        envs: List<SearchEnv>,
        entryDetailTrimmed: Boolean,
    ): String? {
        var bestCount = 0
        var bestCandidate: String? = null
        for (env in envs) {
            val (count, candidate) = tryFitTools(entries, env, entryDetailTrimmed) ?: continue
            if (count > bestCount) {
                bestCount = count
                bestCandidate = candidate
            }
        }
        return bestCandidate
    }

    val instructionBudget = (maxChars / 3).coerceAtLeast(0)
    val truncatedInstructions = if (hasInstructions && instructionBudget >= 64) {
        shrinkServerInstructions(instructions!!, instructionBudget)
    } else {
        null
    }

    val envsWithFullInstructions = listOf(
        SearchEnv(
            instructions = instructions,
            instructionsTruncated = existingInstructionsTruncated,
            instructionsOmitted = existingInstructionsOmitted,
            includeExtras = true,
            unmatched = unmatched,
        ),
        SearchEnv(
            instructions = instructions,
            instructionsTruncated = existingInstructionsTruncated,
            instructionsOmitted = existingInstructionsOmitted,
            includeExtras = false,
            unmatched = unmatched,
        ),
    )
    val envWithTruncatedInstructions = SearchEnv(
        instructions = truncatedInstructions,
        instructionsTruncated = truncatedInstructions != null,
        instructionsOmitted = hasInstructions && truncatedInstructions == null,
        includeExtras = false,
        unmatched = unmatched,
    )
    val envsWithoutInstructions = listOf(
        SearchEnv(
            instructions = null,
            instructionsTruncated = false,
            instructionsOmitted = hasInstructions,
            includeExtras = false,
            unmatched = unmatched,
        ),
        SearchEnv(
            instructions = null,
            instructionsTruncated = false,
            instructionsOmitted = hasInstructions,
            includeExtras = false,
            unmatched = null,
        ),
    )

    if (toolsArray.isEmpty()) {
        val zeroEnvs = envsWithFullInstructions +
            listOfNotNull(if (truncatedInstructions != null) envWithTruncatedInstructions else null) +
            envsWithoutInstructions
        zeroEnvs.forEach { env ->
            val candidate = build(JsonArray(emptyList()), 0, env, entryDetailTrimmed = false)
            if (candidate.length <= maxChars) return candidate
        }
        return minimalSearchCatalogEnvelope(root, existingToolsOmitted, maxChars)
    }

    for (mode in SearchToolEntryFit.entries) {
        val entries = when (mode) {
            SearchToolEntryFit.FULL -> toolsArray.toList()
            SearchToolEntryFit.COMPACT, SearchToolEntryFit.MINIMAL -> toolsArray.map { fitSearchToolEntry(it, mode) }
        }
        val entryDetailTrimmed = mode != SearchToolEntryFit.FULL
        bestAcross(entries, envsWithFullInstructions, entryDetailTrimmed)?.let { return it }
        if (truncatedInstructions != null) {
            tryFitTools(entries, envWithTruncatedInstructions, entryDetailTrimmed)?.second?.let { return it }
        }
        bestAcross(entries, envsWithoutInstructions, entryDetailTrimmed)?.let { return it }
    }

    val zeroEnvs = envsWithFullInstructions +
        listOfNotNull(if (truncatedInstructions != null) envWithTruncatedInstructions else null) +
        envsWithoutInstructions
    zeroEnvs.forEach { env ->
        val candidate = build(JsonArray(emptyList()), toolsArray.size, env, entryDetailTrimmed = false)
        if (candidate.length <= maxChars) return candidate
    }
    return minimalSearchCatalogEnvelope(root, existingToolsOmitted + toolsArray.size, maxChars)
}

private fun fitSearchToolEntry(
    element: JsonElement,
    mode: SearchToolEntryFit,
): JsonElement {
    if (mode == SearchToolEntryFit.FULL) return element
    val obj = element as? JsonObject ?: return element
    return when (mode) {
        SearchToolEntryFit.FULL -> obj
        SearchToolEntryFit.COMPACT -> buildJsonObject {
            obj.forEach { (key, value) ->
                when (key) {
                    "parameters" -> put("parametersOmitted", true)
                    "description", "summary", "note" -> {
                        val limited = limitSearchEntryText(value, SEARCH_TOOL_COMPACT_TEXT_CHARS)
                        put(key, limited)
                        if (key == "description" && limited != value) put("descriptionTruncated", true)
                    }
                    else -> put(key, value)
                }
            }
        }
        SearchToolEntryFit.MINIMAL -> buildJsonObject {
            val keepKeys = setOf(
                "name",
                "shortName",
                "server",
                "readOnly",
                "mutating",
                "destructive",
                "access",
                "requiresApproval",
            )
            obj.forEach { (key, value) ->
                when {
                    key in keepKeys -> put(key, value)
                    key == "signature" -> put(key, limitSearchEntryText(value, SEARCH_TOOL_MINIMAL_SIGNATURE_CHARS))
                    key == "description" || key == "summary" ->
                        put(key, limitSearchEntryText(value, SEARCH_TOOL_MINIMAL_TEXT_CHARS))
                }
            }
        }
    }
}

private fun limitSearchEntryText(
    value: JsonElement,
    limit: Int,
): JsonElement {
    if (value !is JsonPrimitive || !value.isString) return value
    if (value.content.length <= limit) return value
    return JsonPrimitive(truncateJsonText(value.content, limit))
}

private fun shrinkServerInstructions(
    instructions: JsonObject,
    maxChars: Int,
): JsonObject? {
    if (instructions.toString().length <= maxChars) return instructions
    if (maxChars <= 2) return null
    val maxValueLength = instructions.values.maxOfOrNull { value ->
        (value as? JsonPrimitive)?.contentOrNull?.length ?: value.toString().length
    } ?: 0

    fun render(limit: Int): JsonObject = JsonObject(
        instructions.mapValues { (_, value) ->
            val text = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
            if (text.length <= limit) value else JsonPrimitive(truncateJsonText(text, limit))
        }
    )

    var low = 1
    var high = maxValueLength
    var best: JsonObject? = null
    while (low <= high) {
        val mid = (low + high) ushr 1
        val candidate = render(mid)
        if (candidate.toString().length <= maxChars) {
            best = candidate
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    val shrunk = best ?: return null
    val hasVisibleText = shrunk.values.any { value ->
        (value as? JsonPrimitive)?.contentOrNull?.isNotEmpty() == true
    }
    return shrunk.takeIf { hasVisibleText }
}

private fun minimalSearchCatalogEnvelope(
    root: JsonObject,
    toolsOmitted: Int,
    maxChars: Int,
): String {
    val attempts = buildList {
        add(
            buildJsonObject {
                root["totalDeferred"]?.let { put("totalDeferred", it) }
                root["matchedTotal"]?.let { put("matchedTotal", it) }
                root["detail"]?.let { put("detail", it) }
                put("detailTrimmed", true)
                if (toolsOmitted > 0) put("toolsOmitted", toolsOmitted)
                put("tools", buildJsonArray {})
                put("serverInstructionsOmitted", true)
                put("hint", SEARCH_TOOLS_CAP_HINT)
            }.toString()
        )
        add(
            buildJsonObject {
                put("detailTrimmed", true)
                if (toolsOmitted > 0) put("toolsOmitted", toolsOmitted)
                put("tools", buildJsonArray {})
            }.toString()
        )
        add(buildJsonObject { put("tools", buildJsonArray {}) }.toString())
        add("{}")
    }
    return attempts.firstOrNull { it.length <= maxChars } ?: ""
}

private inline fun largestFittingString(
    maxChars: Int,
    upperBound: Int,
    build: (Int) -> String,
): String? {
    val zero = build(0)
    var best: String? = zero.takeIf { it.length <= maxChars }
    if (upperBound < 1) return best
    val one = build(1)
    if (one.length > maxChars) return best
    best = one
    var low = 2
    var high = upperBound.coerceAtLeast(0)
    while (low <= high) {
        val mid = (low + high) ushr 1
        val candidate = build(mid)
        if (candidate.length <= maxChars) {
            best = candidate
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return best
}

internal fun truncateJsonText(text: String, limit: Int): String {
    if (text.length <= limit) return text
    if (limit <= 0) return ""
    if (limit < 8) return text.take(limit)
    val marker = "…[${text.length} chars]"
    if (marker.length >= limit) return text.take(limit - 1) + "…"
    return text.take(limit - marker.length) + marker
}

private fun JsonElement?.intValue(): Int = (this as? JsonPrimitive)?.intOrNull ?: 0

private fun JsonElement?.booleanValue(): Boolean = (this as? JsonPrimitive)?.booleanOrNull ?: false
