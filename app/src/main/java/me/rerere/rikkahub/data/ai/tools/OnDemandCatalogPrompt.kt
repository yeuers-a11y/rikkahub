package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.InputSchema
import kotlin.math.ceil

private const val COMPACT_CATALOG_MAX_TOOLS = 100

private const val COMPACT_CATALOG_MAX_CHARS = 4000

private const val COMPACT_PARAM_NOTE_MAX_CHARS = 120

private const val COMPACT_SIGNATURE_MAX_PARAMS = 12

private const val MAX_SERVER_INSTRUCTIONS_CHARS = 1_500

private const val MIN_BOILERPLATE_CHARS = 40

private const val MIN_BOILERPLATE_GROUP_SIZE = 2

private const val BOILERPLATE_MIN_RATIO = 0.6

/**
 * 构建确定性的 L0 工具目录提示词（按 server 名与工具短名升序排列，保证 Prompt Cache 字节级稳定）。
 *
 * 在 `deferredEntries.size <= 100` 且渲染字符数 <= 4000 时优先输出带参数与权限/依赖的极简签名：
 * `shortName(req1*, opt1?) [R <- dep]`；超预算时自动逐档回退至仅必填签名或纯短名格式。
 */
internal fun buildDeferredCatalogPrompt(
    deferredEntries: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
): String = buildDeferredCatalogPrompt(
    deferredIndexed = IndexedCatalog(deferredEntries),
    codeModeEnabled = codeModeEnabled,
)

internal fun buildDeferredCatalogPrompt(
    deferredIndexed: IndexedCatalog,
    codeModeEnabled: Boolean,
): String {
    val entries = deferredIndexed.indexedEntries
    if (entries.isEmpty()) return ""

    val grouped = entries
        .groupBy { it.entry.server ?: "other" }
        .toSortedMap()
    val uniqueGrouped = grouped.mapValues { (_, serverEntries) ->
        serverEntries.sortedBy { it.entry.shortName }.distinctBy { it.entry.shortName }
    }
    val totalUnique = uniqueGrouped.values.sumOf { it.size }
    val uniqueEntries = uniqueGrouped.values.flatten()

    fun renderXml(
        selected: List<IndexedCatalog.IndexedEntry>,
        omittedCount: Int = 0,
        labelSelector: (IndexedCatalog.IndexedEntry) -> String,
    ): String = buildString {
        appendLine("<available_mcp_tools>")
        selected
            .groupBy { it.entry.server ?: "other" }
            .toSortedMap()
            .forEach { (server, serverEntries) ->
                val renderedItems = serverEntries.map(labelSelector)
                appendLine(
                    "  <server name=\"${server.escapeXmlAttr()}\">${renderedItems.joinToString(
                        ", "
                    ) { it.escapeXmlText() }}</server>"
                )
            }
        if (omittedCount > 0) {
            appendLine(
                "  <omitted count=\"$omittedCount\">Use `$SEARCH_TOOLS_NAME(query=...)` " +
                    "or exact names to inspect.</omitted>"
            )
        }
        appendLine("</available_mcp_tools>")
    }

    fun selectNamesRoundRobin(limit: Int): List<IndexedCatalog.IndexedEntry> {
        if (limit <= 0) return emptyList()
        val result = ArrayList<IndexedCatalog.IndexedEntry>(minOf(limit, totalUnique))
        val lists = uniqueGrouped.values
        var index = 0
        while (result.size < limit) {
            var added = false
            for (list in lists) {
                if (index < list.size && result.size < limit) {
                    result += list[index]
                    added = true
                }
            }
            if (!added) break
            index++
        }
        return result
    }

    fun renderNamesFittingBudget(): String {
        val allNamesXml = renderXml(uniqueEntries) { it.entry.shortName }
        if (allNamesXml.length <= COMPACT_CATALOG_MAX_CHARS) return allNamesXml

        var low = 0
        var high = totalUnique
        var best = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = renderXml(
                selected = selectNamesRoundRobin(mid),
                labelSelector = { it.entry.shortName },
                omittedCount = totalUnique - mid,
            )
            if (candidate.length <= COMPACT_CATALOG_MAX_CHARS) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return renderXml(
            selected = selectNamesRoundRobin(best),
            labelSelector = { it.entry.shortName },
            omittedCount = totalUnique - best,
        )
    }

    val xmlBlock = if (totalUnique <= COMPACT_CATALOG_MAX_TOOLS) {
        val fullSigXml = renderXml(uniqueEntries) { it.compactSignature }
        if (fullSigXml.length <= COMPACT_CATALOG_MAX_CHARS) {
            fullSigXml
        } else {
            val reqOnlyXml = renderXml(uniqueEntries) { it.compactSignatureRequiredOnly }
            if (reqOnlyXml.length <= COMPACT_CATALOG_MAX_CHARS) {
                reqOnlyXml
            } else {
                renderNamesFittingBudget()
            }
        }
    } else {
        renderNamesFittingBudget()
    }

    return buildString {
        appendLine(
            "**On-Demand MCP** (`mcp__<server>__<tool>`; `*` required, `?` optional; default read-only unless " +
                "`[W]` write, `[W!]` destructive/approval, `[?]` unknown; `<- dep` prerequisite). " +
                "Meta: `$SEARCH_TOOLS_NAME` (schemas/resources/skills), `$CALL_TOOL_NAME` (<=$MAX_BATCH_CALLS via `calls`), " +
                "`$ANNOTATE_TOOL_NAME` (aliases/notes/deps)."
        )
        if (codeModeEnabled) {
            appendLine(
                "- Prefer `$CODE_EXECUTE_TOOL_NAME` for multi-step/loops/batches/large-output filtering."
            )
        }
        append(xmlBlock)
    }
}

internal fun buildCatalogCompactSignature(
    entry: CatalogToolEntry,
    schema: InputSchema?,
    accessKind: ToolAccessKind,
    requiresApproval: Boolean,
    includeOptional: Boolean,
): String {
    val objSchema = schema as? InputSchema.Obj
    val properties = objSchema?.properties ?: JsonObject(emptyMap())
    val requiredSet = objSchema?.required.orEmpty().filterTo(LinkedHashSet()) { it in properties }
    val requiredSorted = requiredSet.sorted()
    val optionalSorted = properties.keys.filter { it !in requiredSet }.sorted()

    val paramTokens = if (!includeOptional) {
        buildList {
            requiredSorted.forEach { add("$it*") }
            if (optionalSorted.isNotEmpty()) add("+${optionalSorted.size}")
        }
    } else {
        val total = requiredSorted.size + optionalSorted.size
        if (total <= 5) {
            requiredSorted.map { "$it*" } + optionalSorted.map { "$it?" }
        } else {
            val shown = mutableListOf<String>()
            requiredSorted.forEach { shown += "$it*" }
            val extraSlots = (4 - shown.size).coerceAtLeast(0)
            optionalSorted.take(extraSlots).forEach { shown += "$it?" }
            val remaining = total - shown.size
            if (remaining > 0) shown += "+$remaining"
            shown
        }
    }

    val accessTag = when {
        accessKind == ToolAccessKind.DESTRUCTIVE || requiresApproval -> "W!"
        accessKind == ToolAccessKind.MUTATING -> "W"
        accessKind == ToolAccessKind.UNKNOWN -> "?"
        else -> ""
    }
    // 只用会话内冻结的依赖（或构建目录时的静态元数据），不读 liveMetadata，保证 L0 在一轮内字节级不变
    val staticDeps = (entry.promptDependencies ?: buildMergedDependencies(entry, entry.initialMetadata)).take(2)
    val metaTag = buildString {
        if (accessTag.isNotEmpty()) append(accessTag)
        if (staticDeps.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append("<- ")
            append(staticDeps.joinToString(", "))
        }
    }

    return buildString {
        append(entry.shortName)
        append('(')
        append(paramTokens.joinToString(", "))
        append(')')
        if (metaTag.isNotEmpty()) {
            append(" [")
            append(metaTag)
            append(']')
        }
    }
}

/**
 * 将 JSON Schema 渲染为面向 Python / JS 调用的高信息密度紧凑视图，比原始 JSON Schema 省 60%~75% token。
 */
internal fun formatCompactSchema(schema: InputSchema?): CompactSchemaView {
    val objSchema = schema as? InputSchema.Obj ?: return CompactSchemaView(signature = "()", paramNotes = emptyMap())
    val properties = objSchema.properties
    if (properties.isEmpty()) return CompactSchemaView(signature = "()", paramNotes = emptyMap())

    val requiredSet = objSchema.required.orEmpty().filterTo(LinkedHashSet()) { it in properties }
    val orderedKeys = requiredSet.sorted() + properties.keys.filter { it !in requiredSet }.sorted()

    val sigParts = mutableListOf<String>()
    val notes = LinkedHashMap<String, String>()

    val signatureKeys = orderedKeys.take(COMPACT_SIGNATURE_MAX_PARAMS)
    for (key in orderedKeys) {
        val prop = properties[key] as? JsonObject
        val isReq = key in requiredSet
        val typeStr = formatCompactType(prop, depth = 0)
        val defaultPart = prop?.get("default")
            ?.takeIf { it.toString() != "null" }
            ?.toString()
            ?.takeIf { it.length <= 24 }
            ?.let { " = $it" }
            .orEmpty()
        if (key in signatureKeys) {
            sigParts += "$key${if (isReq) "" else "?"}: $typeStr$defaultPart"
        }

        val note = buildCompactParamNote(prop)
        if (!note.isNullOrBlank()) {
            notes[key] = note
        }
    }
    val omittedSignatureParams = orderedKeys.size - signatureKeys.size
    if (omittedSignatureParams > 0) {
        sigParts += "+$omittedSignatureParams"
    }

    return CompactSchemaView(
        signature = "(${sigParts.joinToString(", ")})",
        paramNotes = notes,
    )
}

private fun formatCompactType(prop: JsonObject?, depth: Int): String {
    if (prop == null) return "any"
    val enumValues = prop["enum"] as? JsonArray
    if (enumValues != null && enumValues.isNotEmpty() && enumValues.size <= 4) {
        val inlineEnum = enumValues.joinToString("|") { it.toString() }
        if (inlineEnum.length <= 48) return inlineEnum
    }

    val rawType = when (val t = prop["type"]) {
        is JsonPrimitive -> t.contentOrNull
        is JsonArray -> {
            val names = t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (names.size > 1) return names.joinToString("|") { shortenTypeName(it) }
            names.firstOrNull()
        }
        else -> null
    }

    if (rawType == null) {
        if ("const" in prop) {
            val constVal = prop["const"]!!
            val literal = constVal.toString()
            if (literal.length <= 48) return literal
        }
        val union = (prop["anyOf"] as? JsonArray) ?: (prop["oneOf"] as? JsonArray)
        if (union != null && union.isNotEmpty()) {
            return union.mapNotNull { branch ->
                (branch as? JsonObject)?.let { formatCompactType(it, depth + 1) }
            }.distinct().joinToString("|").ifEmpty { "any" }
        }
        val allOf = prop["allOf"] as? JsonArray
        if (allOf != null && allOf.isNotEmpty()) {
            return allOf.mapNotNull { branch ->
                (branch as? JsonObject)?.let { formatCompactType(it, depth + 1) }?.takeUnless { it == "any" }
            }.distinct().firstOrNull() ?: "any"
        }
        return "any"
    }

    return when (rawType) {
        "integer" -> "int"
        "boolean" -> "bool"
        "array" -> {
            val itemObj = prop["items"] as? JsonObject
            if (itemObj != null && depth < 2) {
                "array<${formatCompactType(itemObj, depth + 1)}>"
            } else {
                "array"
            }
        }
        "object" -> {
            val nestedProps = prop["properties"] as? JsonObject
            if (nestedProps != null && nestedProps.isNotEmpty() && depth < 1) {
                val nestedReq = (prop["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.toSet()
                    .orEmpty()
                val keys = nestedReq.filter { it in nestedProps }.sorted() +
                    nestedProps.keys.filter { it !in nestedReq }.sorted()
                val shown = keys.take(4).map { k ->
                    "$k${if (k in nestedReq) "" else "?"}: ${formatCompactType(
                        nestedProps[k] as? JsonObject,
                        depth + 1
                    )}"
                }
                val suffix = if (keys.size > 4) ", +${keys.size - 4}" else ""
                "{${shown.joinToString(", ")}$suffix}"
            } else {
                "object"
            }
        }
        else -> shortenTypeName(rawType)
    }
}

private fun shortenTypeName(name: String): String = when (name) {
    "integer" -> "int"
    "boolean" -> "bool"
    else -> name
}

private fun buildCompactParamNote(prop: JsonObject?): String? {
    if (prop == null) return null
    val pieces = mutableListOf<String>()
    val desc = (prop["description"] as? JsonPrimitive)?.contentOrNull?.trim()?.replace(Regex("\\s+"), " ")
    if (!desc.isNullOrBlank()) {
        pieces += desc
    }
    val enumValues = prop["enum"] as? JsonArray
    if (enumValues != null && enumValues.size > 4) {
        pieces += "enum: [${enumValues.take(8).joinToString(", ")}${if (enumValues.size > 8) ", ..." else ""}]"
    }
    if (pieces.isEmpty()) return null
    val combined = pieces.joinToString("; ")
    return if (combined.length > COMPACT_PARAM_NOTE_MAX_CHARS) {
        combined.take(COMPACT_PARAM_NOTE_MAX_CHARS - 1).trimEnd() + "…"
    } else {
        combined
    }
}

/**
 * 自动检测并剥离同一 server 下多个工具共享的重复提示尾段/头段（如每条工具末尾重复出现的「回答要求：…」）。
 * 剥离后的公共指令按 server 去重保存在 [CleanedCatalogDescription.serverInstructions] 中，
 * 不参与检索打分，并在检索返回体顶层按 server 附带一次，既防语义稀释又避免上下文膨胀。
 */
internal fun extractServerSharedBoilerplate(catalog: List<CatalogToolEntry>): CleanedCatalogDescription {
    val cleaned = HashMap<String, String>(catalog.size)
    val serverInstructions = LinkedHashMap<String, String>()

    catalog.forEach { entry ->
        cleaned[entry.tool.name] = entry.tool.description
    }

    val byServer = catalog
        .filter { !it.server.isNullOrBlank() }
        .groupBy { it.server!! }

    for ((server, entries) in byServer) {
        val nonBlank = entries.filter { it.tool.description.isNotBlank() }
        if (nonBlank.size < MIN_BOILERPLATE_GROUP_SIZE) continue

        val minCount = maxOf(
            MIN_BOILERPLATE_GROUP_SIZE,
            ceil(nonBlank.size * BOILERPLATE_MIN_RATIO).toInt(),
        )

        val sharedBlocks = mutableListOf<String>()

        val suffix = findSharedEdgeSegment(
            descriptions = nonBlank.map { it.tool.description },
            minCount = minCount,
            fromEnd = true,
        )
        if (suffix != null) {
            sharedBlocks += suffix
            nonBlank.forEach { entry ->
                val cur = cleaned.getValue(entry.tool.name)
                cleaned[entry.tool.name] = stripEdgeSegment(cur, suffix, fromEnd = true)
            }
        }

        val prefix = findSharedEdgeSegment(
            descriptions = nonBlank.map { cleaned.getValue(it.tool.name) },
            minCount = minCount,
            fromEnd = false,
        )
        if (prefix != null) {
            sharedBlocks += prefix
            nonBlank.forEach { entry ->
                val cur = cleaned.getValue(entry.tool.name)
                cleaned[entry.tool.name] = stripEdgeSegment(cur, prefix, fromEnd = false)
            }
        }

        if (sharedBlocks.isNotEmpty()) {
            val merged = sharedBlocks.joinToString("\n\n")
            serverInstructions[server] = if (merged.length > MAX_SERVER_INSTRUCTIONS_CHARS) {
                merged.take(MAX_SERVER_INSTRUCTIONS_CHARS - 1).trimEnd() + "…"
            } else {
                merged
            }
        }
    }

    return CleanedCatalogDescription(
        cleanedDescriptions = cleaned,
        serverInstructions = serverInstructions,
    )
}

private fun findSharedEdgeSegment(
    descriptions: List<String>,
    minCount: Int,
    fromEnd: Boolean,
): String? {
    val lineLists = descriptions.map { text ->
        text.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    findLongestSharedUnitSequence(lineLists, minCount, fromEnd, separator = "\n")
        ?.takeIf { it.length >= MIN_BOILERPLATE_CHARS }
        ?.let { return it }

    val segmentLists = descriptions.map { splitIntoSentenceSegments(it) }
    return findLongestSharedUnitSequence(segmentLists, minCount, fromEnd, separator = "")
        ?.takeIf { it.length >= MIN_BOILERPLATE_CHARS }
}

private fun findLongestSharedUnitSequence(
    unitLists: List<List<String>>,
    minCount: Int,
    fromEnd: Boolean,
    separator: String,
): String? {
    val maxDepth = unitLists.maxOfOrNull { it.size }?.coerceAtMost(8) ?: return null
    var best: String? = null
    for (k in 1..maxDepth) {
        val counts = HashMap<String, Int>()
        for (units in unitLists) {
            if (units.size < k) continue
            val slice = if (fromEnd) {
                units.subList(units.size - k, units.size)
            } else {
                units.subList(0, k)
            }
            val joined = slice.joinToString(separator).trim()
            if (joined.isEmpty()) continue
            counts[joined] = (counts[joined] ?: 0) + 1
        }
        val winner = counts.entries
            .filter { it.value >= minCount }
            .maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.key.length }.thenBy { it.value })
            ?.key
            ?: break
        val remainingNonEmpty = unitLists.count { units ->
            units.size > k && units.joinToString(separator).trim().length >= winner.length + 4
        }
        if (remainingNonEmpty >= minCount) {
            best = winner
        } else {
            break
        }
    }
    return best
}

private fun splitIntoSentenceSegments(text: String): List<String> {
    val normalized = text.trim()
    if (normalized.isEmpty()) return emptyList()
    val result = mutableListOf<String>()
    val buf = StringBuilder()
    var i = 0
    while (i < normalized.length) {
        val c = normalized[i]
        buf.append(c)
        val isBoundary = c == '\n' || c == '。' || c == '！' || c == '？' ||
            (c == '.' && (i + 1 == normalized.length || normalized[i + 1].isWhitespace()))
        if (isBoundary) {
            val seg = buf.toString()
            if (seg.isNotBlank()) result += seg
            buf.clear()
        }
        i++
    }
    if (buf.isNotBlank()) result += buf.toString()
    return result
}

private fun stripEdgeSegment(description: String, segment: String, fromEnd: Boolean): String {
    val trimmed = description.trim()
    if (fromEnd) {
        val idx = trimmed.lastIndexOf(segment)
        if (idx >= 0 && trimmed.substring(idx + segment.length).isBlank()) {
            return trimmed.substring(0, idx).trimEnd()
        }
        val lines = trimmed.lines().toMutableList()
        val segLines = segment.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (segLines.isNotEmpty()) {
            val nonBlankIndices = lines.indices.filter { lines[it].isNotBlank() }
            if (nonBlankIndices.size >= segLines.size) {
                val tailIndices = nonBlankIndices.takeLast(segLines.size)
                val matches = tailIndices.zip(segLines).all { (lineIdx, segLine) ->
                    lines[lineIdx].trim() == segLine
                }
                if (matches) {
                    return lines.subList(0, tailIndices.first()).joinToString("\n").trimEnd()
                }
            }
        }
        return description
    } else {
        val idx = trimmed.indexOf(segment)
        if (idx == 0) {
            return trimmed.substring(segment.length).trimStart()
        }
        val lines = trimmed.lines()
        val segLines = segment.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (segLines.isNotEmpty()) {
            val nonBlankIndices = lines.indices.filter { lines[it].isNotBlank() }
            if (nonBlankIndices.size >= segLines.size) {
                val headIndices = nonBlankIndices.take(segLines.size)
                val matches = headIndices.zip(segLines).all { (lineIdx, segLine) ->
                    lines[lineIdx].trim() == segLine
                }
                if (matches) {
                    return lines.subList(headIndices.last() + 1, lines.size).joinToString("\n").trimStart()
                }
            }
        }
        return description
    }
}

private fun String.escapeXmlText(): String = buildString(length) {
    for (c in this@escapeXmlText) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}

private fun String.escapeXmlAttr(): String = buildString(length) {
    for (c in this@escapeXmlAttr) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(c)
        }
    }
}
