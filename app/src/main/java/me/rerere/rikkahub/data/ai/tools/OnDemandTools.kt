package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Locale
import kotlin.uuid.Uuid

const val SEARCH_TOOLS_NAME = "search_tools"

const val CALL_TOOL_NAME = "call_tool"

const val ANNOTATE_TOOL_NAME = "annotate_tool"

private const val DEFAULT_SUMMARY_LIMIT = 20

private const val MAX_SUMMARY_LIMIT = 50

private const val DEFAULT_COMPACT_LIMIT = 15

private const val MAX_COMPACT_LIMIT = 30

private const val DEFAULT_FULL_LIMIT = 10

private const val MAX_FULL_LIMIT = 25

private const val RECENT_MISS_RING_SIZE = 3

private const val RECENT_MISS_TTL_MS = 3 * 60 * 1000L

private data class MissedQuery(
    val query: String,
    val candidateTags: List<String>,
    val top3MatchedNames: Set<String>,
    val timestampMs: Long,
)

/**
 * 构建「按需加载工具」固定元工具组（`search_tools` + `call_tool` + `annotate_tool`）。
 *
 * 特点：
 * - 不在对话中途动态改动请求的 `tools` 数组与系统提示词前缀，100% 保持各模型提供商的 Prompt Cache。
 * - L0 `<available_mcp_tools>` 在预算内直接提供确定性极简签名 `shortName(req*, opt?) [R <- dep]`，大幅降低盲搜轮次。
 * - `search_tools` 支持 `summary` / `compact`（默认用于 `names`，省 60%~75% token） / `full`，并支持 `include_dependencies` BFS 自动展开。
 * - `call_tool` 支持单次与最多 10 条批量并发调用，审批判断严格 fail-closed，前置校验覆盖缺参/拼写纠错/枚举/类型。
 * - 零命中或低排名检索后紧接着使用目标工具时自动沉淀有效别名，省去额外 `annotate_tool` 轮次。
 */
internal fun createOnDemandTools(
    catalog: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
    synonymMap: Map<String, List<String>> = emptyMap(),
    sharedState: SharedToolCatalogState? = null,
    catalogExtras: McpCatalogExtras? = null,
    clockMs: () -> Long = { System.currentTimeMillis() },
    onUpdateToolMetadata: (
        suspend (
            serverId: Uuid,
            toolName: String,
            metadata: McpToolLocalMetadata?
        ) -> Boolean
    )? = null,
): List<Tool> {
    val deferredEntries = catalog.filter { it.deferred }
    if (deferredEntries.isEmpty()) return emptyList()

    val state = sharedState ?: createSharedToolCatalogState(catalog, synonymMap)
    val recentMisses = ArrayDeque<MissedQuery>(RECENT_MISS_RING_SIZE + 1)
    val missLock = Any()

    fun recordRecentQuery(query: String, matched: List<CatalogToolEntry>, totalMatched: Int) {
        if (query.isBlank()) return
        val tags = extractAutoAliasTags(query)
        if (tags.isEmpty()) return
        val top3 = if (totalMatched == 0) emptySet() else matched.take(3).mapTo(HashSet()) { it.tool.name }
        val entry = MissedQuery(
            query = query,
            candidateTags = tags,
            top3MatchedNames = top3,
            timestampMs = clockMs(),
        )
        synchronized(missLock) {
            if (recentMisses.size >= RECENT_MISS_RING_SIZE) {
                recentMisses.removeFirst()
            }
            recentMisses.addLast(entry)
        }
    }

    suspend fun autoPersistAliasesForResolvedTools(resolved: List<CatalogToolEntry>) {
        if (resolved.isEmpty()) return
        val now = clockMs()
        val matchingMisses = synchronized(missLock) {
            while (recentMisses.isNotEmpty() && now - recentMisses.first().timestampMs > RECENT_MISS_TTL_MS) {
                recentMisses.removeFirst()
            }
            if (recentMisses.isEmpty()) return@synchronized emptyList()
            val hits = mutableListOf<Pair<CatalogToolEntry, MissedQuery>>()
            val consumed = HashSet<MissedQuery>()
            for (toolEntry in resolved) {
                // 只对最近零命中或未排进前 3 名的查询触发自动沉淀
                val miss = recentMisses.lastOrNull { m ->
                    m !in consumed && toolEntry.tool.name !in m.top3MatchedNames
                }
                if (miss != null) {
                    hits += toolEntry to miss
                    consumed += miss
                }
            }
            if (consumed.isNotEmpty()) {
                recentMisses.removeAll(consumed)
            }
            hits
        }
        if (matchingMisses.isEmpty()) return

        for ((entry, miss) in matchingMisses) {
            val current = state.liveMetadata[entry.tool.name] ?: McpToolLocalMetadata()
            val existingLower = (current.tags + entry.annotations?.tags.orEmpty())
                .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
            val nameHaystack = "${entry.tool.name} ${entry.shortName} ${entry.server.orEmpty()}".lowercase(Locale.ROOT)
            val novelTags = miss.candidateTags.filter { tag ->
                val lower = tag.lowercase(Locale.ROOT)
                lower !in existingLower && lower !in nameHaystack
            }
            if (novelTags.isEmpty()) continue
            val mergedTags = sanitizeTags(current.tags + novelTags)
            if (mergedTags == current.tags) continue
            val next = current.copy(tags = mergedTags)
            state.liveMetadata[entry.tool.name] = next
            if (entry.serverId != null && onUpdateToolMetadata != null) {
                runCatching {
                    onUpdateToolMetadata(entry.serverId, entry.shortName, next.takeUnless { it.isEmpty() })
                }.onFailure { err ->
                    if (err is CancellationException && !currentCoroutineContext().isActive) throw err
                }
            }
        }
    }

    return listOf(
        buildSearchToolsTool(
            state = state,
            deferredEntries = deferredEntries,
            codeModeEnabled = codeModeEnabled,
            onQueryExecuted = ::recordRecentQuery,
            onExactNamesResolved = ::autoPersistAliasesForResolvedTools,
            catalogExtras = catalogExtras?.takeUnless { it.isEmpty },
        ),
        buildCallToolTool(
            state = state,
            codeModeEnabled = codeModeEnabled,
            onToolCalledSuccessfully = { entry -> autoPersistAliasesForResolvedTools(listOf(entry)) },
        ),
        buildAnnotateTool(
            indexedCatalog = state.indexedCatalog,
            deferredIndexed = state.deferredIndexed,
            liveMetadata = state.liveMetadata,
            onUpdateToolMetadata = onUpdateToolMetadata,
        ),
    )
}

internal fun matchesPinnedToolPattern(entry: CatalogToolEntry, patterns: List<String>): Boolean {
    if (patterns.isEmpty()) return false
    val fullLower = entry.tool.name.lowercase(Locale.ROOT)
    val shortLower = entry.shortName.lowercase(Locale.ROOT)
    val serverLower = entry.server?.lowercase(Locale.ROOT).orEmpty()

    for (raw in patterns) {
        val pattern = raw.trim().lowercase(Locale.ROOT)
        if (pattern.isEmpty()) continue
        if (pattern == "*") return true
        if (pattern == fullLower) return true
        if (pattern.startsWith("mcp__") && pattern.endsWith("__*")) {
            val targetServer = pattern.removePrefix("mcp__").removeSuffix("__*")
            if (serverLower.isNotEmpty() && serverLower == targetServer) return true
        }
        val sep = when {
            '/' in pattern -> '/'
            '.' in pattern -> '.'
            else -> null
        }
        if (sep != null) {
            val targetServer = pattern.substringBefore(sep)
            val targetShort = pattern.substringAfter(sep)
            if (serverLower.isNotEmpty() && serverLower == targetServer) {
                if (targetShort == "*" || targetShort == shortLower) return true
            }
        }
    }
    return false
}

private fun buildSearchToolsTool(
    state: SharedToolCatalogState,
    deferredEntries: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
    onQueryExecuted: (query: String, matched: List<CatalogToolEntry>, totalMatched: Int) -> Unit,
    onExactNamesResolved: suspend (List<CatalogToolEntry>) -> Unit,
    catalogExtras: McpCatalogExtras? = null,
): Tool {
    val catalogPrompt = buildDeferredCatalogPrompt(
        deferredIndexed = state.deferredIndexed,
        codeModeEnabled = codeModeEnabled,
    )
    return Tool(
        name = SEARCH_TOOLS_NAME,
        description = """
            Search available deferred tools or fetch their parameter schemas before calling them.
            Prefer `names` for exact lookup (defaults to `compact` typed signatures + auto-expanding prerequisite dependencies, saving ~70% tokens; pass `detail="full"` for raw JSON Schema).
            Use `query` for keyword search across names, servers, aliases/tags, descriptions, and parameters (defaults to `summary` with concise signatures).
            Supports `servers` filtering, strict `read_only` filtering (fail-closed), `include_dependencies`, and `detail` ("summary" | "compact" | "full").
        """.trimIndent().replace("\n", " ") + if (catalogExtras != null) {
            " A `query` also matches MCP resources and MCP skills, returned under `resources` / `skills`."
        } else {
            ""
        },
        systemPrompt = { _, _ -> catalogPrompt },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional keywords (Chinese or English) to search tools by name, server, tags, description, or parameters"
                        )
                    })
                    put("names", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put(
                            "description",
                            "Optional list of exact tool names to fetch signatures/schemas for (e.g. [\"mcp__github__list_issues\"])"
                        )
                    })
                    put("servers", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put(
                            "description",
                            "Optional list of server names to restrict search scope (e.g. [\"Finance\", \"OCR\"])"
                        )
                    })
                    put("read_only", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "When true, strictly keep only tools identified as read-only without approval requirements (excludes mutating, destructive, and unknown-access tools)"
                        )
                    })
                    put("detail", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(JsonPrimitive("summary"))
                            add(JsonPrimitive("compact"))
                            add(JsonPrimitive("full"))
                        })
                        put(
                            "description",
                            "Response detail level: 'summary' (default for query/browse), 'compact' (default for names, typed signature + concise param notes), or 'full' (complete raw JSON Schema)"
                        )
                    })
                    put("include_dependencies", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Whether to automatically expand prerequisite dependency tools (depth <= 2). Defaults to true when `names` is provided, false for `query`."
                        )
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of primary tools to return. Summary defaults to $DEFAULT_SUMMARY_LIMIT (max $MAX_SUMMARY_LIMIT); compact defaults to $DEFAULT_COMPACT_LIMIT (max $MAX_COMPACT_LIMIT); full defaults to $DEFAULT_FULL_LIMIT (max $MAX_FULL_LIMIT)."
                        )
                    })
                },
                required = emptyList(),
            )
        },
        execute = { input ->
            val obj = coerceArgumentsObject(input)
            val query = (obj["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val names = parseStringList(obj["names"])
            val servers = parseStringList(obj["servers"])
            val readOnly = (obj["read_only"] as? JsonPrimitive)?.booleanOrNull
                ?: (obj["readOnly"] as? JsonPrimitive)?.booleanOrNull
                ?: false
            val includeDependencies = (obj["include_dependencies"] as? JsonPrimitive)?.booleanOrNull
                ?: (obj["includeDependencies"] as? JsonPrimitive)?.booleanOrNull
                ?: names.isNotEmpty()
            val detail = SearchDetailMode.parse(
                raw = (obj["detail"] as? JsonPrimitive)?.contentOrNull,
                hasExplicitNames = names.isNotEmpty(),
            )
            val defaultLimit = when (detail) {
                SearchDetailMode.SUMMARY -> DEFAULT_SUMMARY_LIMIT
                SearchDetailMode.COMPACT -> DEFAULT_COMPACT_LIMIT
                SearchDetailMode.FULL -> DEFAULT_FULL_LIMIT
            }
            val maxLimit = when (detail) {
                SearchDetailMode.SUMMARY -> MAX_SUMMARY_LIMIT
                SearchDetailMode.COMPACT -> MAX_COMPACT_LIMIT
                SearchDetailMode.FULL -> MAX_FULL_LIMIT
            }
            val rawLimit = (obj["limit"] as? JsonPrimitive)?.let { p ->
                p.intOrNull ?: p.doubleOrNull?.takeIf { it.isFinite() }?.toInt()
            }
            val limit = (rawLimit ?: defaultLimit).coerceIn(1, maxLimit)

            val searchResult = searchCatalog(
                indexedCatalog = state.indexedCatalog,
                query = query,
                names = names,
                limit = limit,
                servers = servers,
                readOnly = readOnly,
                liveMetadata = state.liveMetadata,
                includeDependencies = includeDependencies,
                extraSynonyms = state.synonymMap,
            )
            val matched = searchResult.entries
            if (query.isNotBlank()) {
                onQueryExecuted(query, matched, searchResult.totalMatched)
            } else if (names.isNotEmpty()) {
                val primaryResolved = matched.filterNot { it.tool.name in searchResult.dependencyOf }
                onExactNamesResolved(primaryResolved)
            }

            val payload = formatSearchCatalogPayload(
                searchResult = searchResult,
                totalDeferred = deferredEntries.size,
                detail = detail,
                indexedCatalog = state.indexedCatalog,
                liveMetadata = state.liveMetadata,
                query = query,
            )
            // 统一搜索：同时找资源和技能，附在工具结果后面
            val extra = if (catalogExtras != null && query.isNotBlank()) {
                searchMcpCatalogExtras(catalogExtras, query, servers)
            } else {
                null
            }
            val merged = if (extra != null) JsonObject(payload + extra) else payload
            listOf(UIMessagePart.Text(merged.toString()))
        },
    )
}

internal fun formatSearchCatalogPayload(
    searchResult: SearchCatalogResult,
    totalDeferred: Int,
    detail: SearchDetailMode,
    indexedCatalog: IndexedCatalog,
    liveMetadata: Map<String, McpToolLocalMetadata>,
    query: String = "",
): JsonObject {
    val matched = searchResult.entries
    val primaryReturned = matched.count { it.tool.name !in searchResult.dependencyOf }
    val moreAvailable = searchResult.totalMatched > primaryReturned

    return buildJsonObject {
        put("totalDeferred", totalDeferred)
        put("matchedTotal", searchResult.totalMatched)
        put("returned", matched.size)
        put("matchedCount", matched.size)
        put("moreAvailable", moreAvailable)
        put("detail", detail.wireName)
        if (searchResult.serverInstructions.isNotEmpty()) {
            put("serverInstructions", buildJsonObject {
                searchResult.serverInstructions.forEach { (server, text) ->
                    put(server, text)
                }
            })
        }
        if (searchResult.unmatchedNames.isNotEmpty()) {
            put("unmatchedNames", buildJsonArray {
                searchResult.unmatchedNames.forEach { item ->
                    add(buildJsonObject {
                        put("name", item.name)
                        put("reason", item.reason)
                    })
                }
            })
        }
        put("tools", buildJsonArray {
            matched.forEach { entry ->
                val indexed = indexedCatalog.indexedByName[entry.tool.name]
                add(
                    entry.toResultJson(
                        detail = detail,
                        indexed = indexed,
                        localMetadata = liveMetadata[entry.tool.name],
                        includedAsDependencyOf = searchResult.dependencyOf[entry.tool.name].orEmpty(),
                    )
                )
            }
        })
        if (matched.isEmpty() && query.isNotBlank()) {
            put(
                "hint",
                "No tools matched '$query'. Try English/broader keywords, relax `servers`/`read_only` filters, check <available_mcp_tools> and fetch with `names`, then save aliases via `$ANNOTATE_TOOL_NAME` for future queries."
            )
        }
    }
}

internal fun coerceArgumentsObject(element: JsonElement): JsonObject = when (element) {
    is JsonObject -> element
    is JsonNull -> JsonObject(emptyMap())
    is JsonPrimitive -> {
        val content = element.contentOrNull?.trim().orEmpty()
        if (content.isEmpty() || content.equals("null", ignoreCase = true)) {
            JsonObject(emptyMap())
        } else {
            runCatching { JsonInstant.parseToJsonElement(content) as? JsonObject }.getOrNull()
                ?: error("arguments must be a JSON object")
        }
    }
    else -> error("arguments must be a JSON object")
}

private fun CatalogToolEntry.toResultJson(
    detail: SearchDetailMode,
    indexed: IndexedCatalog.IndexedEntry?,
    localMetadata: McpToolLocalMetadata?,
    includedAsDependencyOf: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    val cleanedDescription = indexed?.cleanedDescription ?: tool.description
    val requiresApproval = indexed?.requiresApproval
        ?: runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    val accessKind = indexed?.accessKind ?: classifyToolAccess(this@toResultJson, requiresApproval)
    val schema = tool.parameters()
    val compactSchema = indexed?.compactSchema ?: formatCompactSchema(schema)

    put("name", tool.name)
    server?.let { put("server", it) }
    put("shortName", shortName)
    put("deferred", deferred)

    if (requiresApproval) put("requiresApproval", true)
    if (includedAsDependencyOf.isNotEmpty()) {
        put("includedAsDependencyOf", buildJsonArray {
            includedAsDependencyOf.forEach { add(JsonPrimitive(it)) }
        })
    }

    when (accessKind) {
        ToolAccessKind.READ_ONLY -> put("readOnly", true)
        ToolAccessKind.MUTATING -> put("mutating", true)
        ToolAccessKind.DESTRUCTIVE -> {
            put("mutating", true)
            put("destructive", true)
        }
        ToolAccessKind.UNKNOWN -> put("access", "unknown")
    }

    val summary = localMetadata?.summary?.trim()?.takeIf { it.isNotEmpty() }
        ?: indexed?.defaultSummary
        ?: resolveStaticSummary(this@toResultJson, cleanedDescription)
    if (summary.isNotBlank()) put("summary", summary)

    val mergedTags = buildMergedTags(this@toResultJson, localMetadata)
    if (mergedTags.isNotEmpty()) {
        put("tags", buildJsonArray { mergedTags.forEach { add(JsonPrimitive(it)) } })
    }

    val mergedDeps = buildMergedDependencies(this@toResultJson, localMetadata)
    if (mergedDeps.isNotEmpty()) {
        put("dependencies", buildJsonArray { mergedDeps.forEach { add(JsonPrimitive(it)) } })
    }

    localMetadata?.note?.takeIf { it.isNotBlank() }?.let { put("note", it) }

    when (detail) {
        SearchDetailMode.SUMMARY -> {
            put("signature", compactSchema.signature)
            val required = (schema as? InputSchema.Obj)?.required.orEmpty()
            if (required.isNotEmpty()) {
                put("requiredParams", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        }
        SearchDetailMode.COMPACT -> {
            if (cleanedDescription.isNotBlank()) put("description", cleanedDescription)
            put("signature", compactSchema.signature)
            if (compactSchema.paramNotes.isNotEmpty()) {
                put("paramNotes", buildJsonObject {
                    compactSchema.paramNotes.forEach { (k, v) -> put(k, v) }
                })
            }
        }
        SearchDetailMode.FULL -> {
            if (cleanedDescription.isNotBlank()) put("description", cleanedDescription)
            put("signature", compactSchema.signature)
            when (schema) {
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
    }
}

internal fun buildUnknownToolError(name: String, candidates: IndexedCatalog): String {
    val ambiguous = ambiguousToolCandidates(name, candidates.catalog)
    if (ambiguous.isNotEmpty()) {
        return "Tool name '$name' is ambiguous: it matches ${ambiguous.joinToString(", ")}. Call it by its full name."
    }
    val suggestions = searchCatalog(candidates, query = name, names = emptyList(), limit = 5)
        .entries
        .map { it.tool.name }
    return if (suggestions.isNotEmpty()) {
        "Tool '$name' not found. Did you mean: ${suggestions.joinToString(
            ", "
        )}? Use $SEARCH_TOOLS_NAME to inspect available tools."
    } else {
        "Tool '$name' not found. Use $SEARCH_TOOLS_NAME to inspect available tools."
    }
}
