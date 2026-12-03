package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.utils.JsonInstant

const val SEARCH_TOOLS_NAME = "search_tools"
const val CALL_TOOL_NAME = "call_tool"

private const val DEFAULT_SEARCH_LIMIT = 10
private const val MAX_SEARCH_LIMIT = 25

/**
 * 供按需加载（[SEARCH_TOOLS_NAME] / [CALL_TOOL_NAME]）与代码模式共用的工具目录条目。
 *
 * @property server MCP 工具对应的服务名；内置/本地工具为 null
 * @property shortName MCP 工具的原始短名（如 `list_issues`）；内置工具与 [Tool.name] 相同
 * @property deferred 是否从请求的顶层 `tools` 列表中延迟隐藏（需经 `call_tool` 或 `code_execute` 调用）
 */
internal data class CatalogToolEntry(
    val tool: Tool,
    val server: String?,
    val shortName: String,
    val deferred: Boolean,
)

/**
 * 构建「按需加载工具」固定元工具组（`search_tools` + `call_tool`）。
 *
 * 特点：
 * - 不在对话中途动态改动请求的 `tools` 数组与系统提示词前缀，100% 保持各模型提供商的 Prompt Cache。
 * - `call_tool` 的 `needsApproval` 动态委托给目标工具，无缝复用现有工具审批 UI。
 */
internal fun createOnDemandTools(
    catalog: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
): List<Tool> {
    val deferredEntries = catalog.filter { it.deferred }
    if (deferredEntries.isEmpty()) return emptyList()

    val byName = catalog.associateBy { it.tool.name }
    val deferredByName = deferredEntries.associateBy { it.tool.name }

    return listOf(
        buildSearchToolsTool(
            catalog = catalog,
            deferredEntries = deferredEntries,
            codeModeEnabled = codeModeEnabled,
        ),
        buildCallToolTool(
            byName = byName,
            deferredByName = deferredByName,
            catalog = catalog,
        ),
    )
}

private fun buildSearchToolsTool(
    catalog: List<CatalogToolEntry>,
    deferredEntries: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
): Tool {
    val catalogPrompt = buildDeferredCatalogPrompt(deferredEntries, codeModeEnabled)
    return Tool(
        name = SEARCH_TOOLS_NAME,
        description = """
            Search available deferred tools and inspect their full parameter schemas before calling them.
            Provide `names` for exact schema lookup (preferred when you already see the tool names in the catalog)
            or `query` for keyword search across tool names, server names, and descriptions.
        """.trimIndent().replace("\n", " "),
        systemPrompt = { _, _ -> catalogPrompt },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional space-separated keywords to search tools by name, server, or description"
                        )
                    })
                    put("names", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put(
                            "description",
                            "Optional list of exact tool names to fetch full schemas for (e.g. [\"mcp__github__list_issues\"])"
                        )
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of tools to return. Defaults to $DEFAULT_SEARCH_LIMIT, max $MAX_SEARCH_LIMIT."
                        )
                    })
                },
                required = emptyList(),
            )
        },
        execute = { input ->
            val obj = input.jsonObject
            val query = obj["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val names = parseStringList(obj["names"])
            val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_SEARCH_LIMIT)
                .coerceIn(1, MAX_SEARCH_LIMIT)

            val matched = searchCatalog(catalog, query, names, limit)
            val payload = buildJsonObject {
                put("totalDeferred", deferredEntries.size)
                put("matchedCount", matched.size)
                put("tools", buildJsonArray {
                    matched.forEach { entry ->
                        add(entry.toSchemaJson())
                    }
                })
            }
            listOf(me.rerere.ai.ui.UIMessagePart.Text(payload.toString()))
        },
    )
}

private fun buildCallToolTool(
    byName: Map<String, CatalogToolEntry>,
    deferredByName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
): Tool = Tool(
    name = CALL_TOOL_NAME,
    description = """
        Invoke a deferred tool by its exact full name (e.g. `mcp__<server>__<tool>`).
        Always inspect the tool's parameter schema with `search_tools` first if you are unsure of its arguments.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact full name of the tool to invoke (e.g. mcp__github__list_issues)")
                })
                put("arguments", buildJsonObject {
                    put("type", "object")
                    put("description", "JSON object of arguments matching the target tool's parameter schema")
                })
            },
            required = listOf("name"),
        )
    },
    needsApproval = { input ->
        val obj = runCatching { input.jsonObject }.getOrNull()
        val rawName = runCatching { obj?.get("name")?.jsonPrimitive?.contentOrNull?.trim() }.getOrNull()
        val entry = rawName?.let { resolveEntry(it, byName, catalog) }
        val args = runCatching { obj?.get("arguments")?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap()) }
            .getOrNull()
        if (entry == null || args == null) {
            // 畸形入参交给 execute 阶段向模型返回可读错误，不在这里抛异常打断整轮生成
            false
        } else {
            // 目标工具自身审批判断异常时 fail-closed，避免静默绕过审批
            runCatching { entry.tool.needsApproval(args) }.getOrDefault(true)
        }
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error("name is required")
        val entry = resolveEntry(rawName, byName, catalog)
            ?: error(buildUnknownToolError(rawName, deferredByName.values.toList()))
        val args = obj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())
        entry.tool.execute(args)
    },
)

/**
 * 构建确定性的轻量工具目录提示词（按 server 名与工具短名升序排列，保证 Prompt Cache 前缀稳定）。
 */
internal fun buildDeferredCatalogPrompt(
    deferredEntries: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
): String {
    if (deferredEntries.isEmpty()) return ""
    val grouped = deferredEntries
        .groupBy { it.server ?: "other" }
        .toSortedMap()

    return buildString {
        appendLine("**On-Demand MCP Tools**")
        appendLine(
            "The following MCP tools are loaded on demand to save context. Their full name format is `mcp__<server>__<tool>`."
        )
        appendLine(
            "- Use `$SEARCH_TOOLS_NAME` (with `names` or `query`) to retrieve full parameter schemas before invoking unfamiliar tools."
        )
        appendLine("- Use `$CALL_TOOL_NAME` to execute a single tool or any tool that requires user approval.")
        if (codeModeEnabled) {
            appendLine(
                "- For multi-step workflows, loops, batch calls, or filtering large tool outputs, prefer `$CODE_EXECUTE_TOOL_NAME` to orchestrate tools in Python or JavaScript."
            )
        }
        appendLine("<available_mcp_tools>")
        grouped.forEach { (server, entries) ->
            val sortedNames = entries.map { it.shortName }.distinct().sorted()
            appendLine(
                "  <server name=\"${server.escapeXmlAttr()}\">${sortedNames.joinToString(
                    ", "
                ) { it.escapeXmlText() }}</server>"
            )
        }
        appendLine("</available_mcp_tools>")
    }
}

internal fun searchCatalog(
    catalog: List<CatalogToolEntry>,
    query: String,
    names: List<String>,
    limit: Int,
): List<CatalogToolEntry> {
    val result = LinkedHashMap<String, CatalogToolEntry>()

    // 1. 精确名称查询优先
    if (names.isNotEmpty()) {
        val byName = catalog.associateBy { it.tool.name }
        for (raw in names) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val resolved = resolveEntry(trimmed, byName, catalog)
            if (resolved != null) {
                result[resolved.tool.name] = resolved
            } else {
                // 大小写不敏感匹配
                catalog.firstOrNull {
                    it.tool.name.equals(trimmed, ignoreCase = true) ||
                        it.shortName.equals(trimmed, ignoreCase = true)
                }?.let { result[it.tool.name] = it }
            }
            if (result.size >= limit) return result.values.toList()
        }
    }

    // 2. 关键词检索
    if (query.isNotBlank()) {
        val tokens = tokenize(query)
        val scored = catalog
            .asSequence()
            .filter { it.tool.name !in result }
            .mapNotNull { entry ->
                val score = scoreEntry(entry, query.lowercase(), tokens)
                if (score > 0) entry to score else null
            }
            .sortedWith(compareByDescending<Pair<CatalogToolEntry, Int>> { it.second }.thenBy { it.first.tool.name })
            .take(limit - result.size)

        scored.forEach { (entry, _) -> result[entry.tool.name] = entry }
        return result.values.toList()
    }

    // 3. 若未给 query 也未给 names，按序返回延迟加载的工具列表
    if (names.isEmpty()) {
        catalog
            .asSequence()
            .filter { it.deferred }
            .sortedBy { it.tool.name }
            .take(limit)
            .forEach { result[it.tool.name] = it }
    }
    return result.values.toList()
}

private fun scoreEntry(entry: CatalogToolEntry, rawQuery: String, tokens: List<String>): Int {
    val fullName = entry.tool.name.lowercase()
    val shortName = entry.shortName.lowercase()
    val server = entry.server?.lowercase().orEmpty()
    val description = entry.tool.description.lowercase()

    var score = 0
    if (fullName == rawQuery || shortName == rawQuery) score += 100
    if (fullName.contains(rawQuery)) score += 40
    if (server.isNotEmpty() && server == rawQuery) score += 35

    var matchedTokens = 0
    for (token in tokens) {
        var tokenHit = false
        if (shortName.contains(token)) {
            score += 20
            tokenHit = true
        }
        if (server.isNotEmpty() && server.contains(token)) {
            score += 15
            tokenHit = true
        }
        if (fullName.contains(token)) {
            score += 10
            tokenHit = true
        }
        if (description.contains(token)) {
            score += 5
            tokenHit = true
        }
        if (tokenHit) matchedTokens++
    }

    if (tokens.isNotEmpty() && matchedTokens == tokens.size) {
        score += 30
    }
    // 略微偏向延迟加载的 MCP 工具，避免内置工具挤占结果
    if (score > 0 && entry.deferred) {
        score += 2
    }
    return score
}

private fun resolveEntry(
    rawName: String,
    byName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
): CatalogToolEntry? {
    byName[rawName]?.let { return it }

    // 兼容模型把 `mcp__server__tool` 简写成 `server/tool` 或 `server.tool`
    val sep = when {
        '/' in rawName -> '/'
        '.' in rawName -> '.'
        else -> null
    }
    if (sep != null) {
        val server = rawName.substringBefore(sep)
        val short = rawName.substringAfter(sep)
        byName["mcp__${server}__$short"]?.let { return it }
    }

    // 仅当短名全局唯一时允许用短名兜底
    val byShort = catalog.filter { it.shortName == rawName }
    if (byShort.size == 1) return byShort.single()

    return null
}

private fun coerceArgumentsObject(element: JsonElement): JsonObject = when (element) {
    is JsonObject -> element
    is JsonPrimitive -> {
        // 部分模型会把 arguments 编码成 JSON 字符串，这里做一次容错解析
        val content = element.contentOrNull?.trim().orEmpty()
        if (content.isEmpty()) {
            JsonObject(emptyMap())
        } else {
            runCatching { JsonInstant.parseToJsonElement(content) as? JsonObject }.getOrNull()
                ?: error("arguments must be a JSON object")
        }
    }
    else -> error("arguments must be a JSON object")
}

private fun parseStringList(element: JsonElement?): List<String> = when (element) {
    is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.let(::listOf).orEmpty()
    else -> emptyList()
}

private fun CatalogToolEntry.toSchemaJson(): JsonObject = buildJsonObject {
    put("name", tool.name)
    server?.let { put("server", it) }
    put("shortName", shortName)
    put("deferred", deferred)
    val requiresApproval = runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    if (requiresApproval) put("requiresApproval", true)
    if (tool.description.isNotBlank()) put("description", tool.description)
    when (val schema = tool.parameters()) {
        is InputSchema.Obj -> put(
            "parameters",
            buildJsonObject {
                put("type", "object")
                put("properties", schema.properties)
                if (!schema.required.isNullOrEmpty()) {
                    put("required", buildJsonArray { schema.required!!.forEach { add(JsonPrimitive(it)) } })
                }
            }
        )
        null -> put(
            "parameters",
            buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(emptyMap()))
            }
        )
    }
}

private fun buildUnknownToolError(name: String, candidates: List<CatalogToolEntry>): String {
    val suggestions = searchCatalog(candidates, query = name, names = emptyList(), limit = 5)
        .map { it.tool.name }
    return if (suggestions.isNotEmpty()) {
        "Tool '$name' not found. Did you mean: ${suggestions.joinToString(
            ", "
        )}? Use $SEARCH_TOOLS_NAME to inspect available tools."
    } else {
        "Tool '$name' not found. Use $SEARCH_TOOLS_NAME to inspect available tools."
    }
}

private fun tokenize(text: String): List<String> =
    text.lowercase()
        .split(Regex("[\\s,./:;_\\-]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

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
