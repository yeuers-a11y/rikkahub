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
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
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

private const val COMPACT_DESCRIPTION_MAX_CHARS = 800

private const val COMPACT_MAX_PARAM_NOTES = 12

private const val RECENT_MISS_RING_SIZE = 3

private const val RECENT_MISS_TTL_MS = 3 * 60 * 1000L

private const val SEARCH_COMPACT_PAYLOAD_BUDGET_CHARS = 16 * 1024

private const val SEARCH_NON_COMPACT_PAYLOAD_BUDGET_CHARS = 24 * 1024

private const val SEARCH_SERVER_INSTRUCTIONS_BUDGET_CHARS = 4 * 1024

private const val MAX_UNMATCHED_NAMES_IN_PAYLOAD = 20

private data class CompactResultBudget(
    val descriptionChars: Int,
    val paramNoteCount: Int,
)

private val COMPACT_RESULT_BUDGETS = listOf(
    CompactResultBudget(COMPACT_DESCRIPTION_MAX_CHARS, COMPACT_MAX_PARAM_NOTES),
    CompactResultBudget(400, 8),
    CompactResultBudget(200, 5),
    CompactResultBudget(80, 3),
    CompactResultBudget(0, 0),
)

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
    deliveredServerInstructions: MutableSet<String> = mutableSetOf(),
    indexBatchItemOutput: BatchItemOutputIndexer? = null,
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
            deliveredServerInstructions = deliveredServerInstructions,
        ),
        buildCallToolTool(
            state = state,
            codeModeEnabled = codeModeEnabled,
            onToolCalledSuccessfully = { entry -> autoPersistAliasesForResolvedTools(listOf(entry)) },
            indexBatchItemOutput = indexBatchItemOutput,
        ),
        buildAnnotateTool(
            indexedCatalog = state.indexedCatalog,
            deferredIndexed = state.deferredIndexed,
            liveMetadata = state.liveMetadata,
            onUpdateToolMetadata = onUpdateToolMetadata,
        ),
    )
}

internal fun matchesPinnedToolPattern(entry: CatalogToolEntry, patterns: List<String>): Boolean =
    matchesPinnedToolPattern(
        fullToolName = entry.tool.name,
        shortName = entry.shortName,
        server = entry.server,
        patterns = patterns,
    )

internal fun matchesPinnedToolPattern(
    fullToolName: String,
    shortName: String,
    server: String?,
    patterns: List<String>,
): Boolean {
    if (patterns.isEmpty()) return false
    val fullLower = fullToolName.lowercase(Locale.ROOT)
    val shortLower = shortName.lowercase(Locale.ROOT)
    val serverLower = server?.lowercase(Locale.ROOT).orEmpty()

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
    deliveredServerInstructions: MutableSet<String> = mutableSetOf(),
): Tool {
    val catalogPrompt = buildDeferredCatalogPrompt(
        deferredIndexed = state.deferredIndexed,
        codeModeEnabled = codeModeEnabled,
    )
    return Tool(
        name = SEARCH_TOOLS_NAME,
        description = """
            Search deferred tools or fetch schemas. Prefer exact `names` for known tools and `query` for discovery; parameters define defaults, filters, and detail.
        """.trimIndent().replace("\n", " ") + if (catalogExtras != null) {
            " `query` also matches MCP resources/skills under `resources`/`skills`."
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
                            "ZH/EN keywords for names, servers, tags, descriptions, parameters"
                        )
                    })
                    put("names", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put(
                            "description",
                            "Exact names, e.g. [\"mcp__github__list_issues\"]"
                        )
                    })
                    put("servers", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put(
                            "description",
                            "Server filter, e.g. [\"Finance\", \"OCR\"]"
                        )
                    })
                    put("read_only", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Read-only, no approval"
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
                            "summary (query default) | compact (names default) | full (+ JSON Schema)"
                        )
                    })
                    put("include_dependencies", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Prerequisites (depth <=2); default true for `names`, false for `query`."
                        )
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Max primary tools; defaults/max: summary $DEFAULT_SUMMARY_LIMIT/$MAX_SUMMARY_LIMIT, " +
                                "compact $DEFAULT_COMPACT_LIMIT/$MAX_COMPACT_LIMIT, full $DEFAULT_FULL_LIMIT/$MAX_FULL_LIMIT."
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
                queryOnlyDeferred = true,
            )
            val matched = searchResult.entries
            if (query.isNotBlank()) {
                onQueryExecuted(query, matched, searchResult.totalMatched)
            } else if (names.isNotEmpty()) {
                val primaryResolved = matched.filterNot { it.tool.name in searchResult.dependencyOf }
                onExactNamesResolved(primaryResolved)
            }

            val unseenInstructions = LinkedHashMap<String, String>()
            val reusedInstructions = mutableListOf<String>()
            searchResult.serverInstructions.forEach { (server, instruction) ->
                if (serverInstructionDeliveryKey(server, instruction) in deliveredServerInstructions) {
                    reusedInstructions += server
                } else {
                    unseenInstructions[server] = instruction
                }
            }
            val payloadSearchResult = if (reusedInstructions.isEmpty()) {
                searchResult
            } else {
                searchResult.copy(
                    serverInstructions = unseenInstructions,
                    reusedServerInstructions = reusedInstructions.sorted(),
                )
            }
            val payload = formatSearchCatalogPayload(
                searchResult = payloadSearchResult,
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
            val merged = if (extra != null) {
                val combined = JsonObject(payload + extra)
                if (combined.toString().length <= MAX_TOOL_OUTPUT_CHARS) {
                    combined
                } else {
                    JsonObject(payload + ("extrasOmitted" to JsonPrimitive(true)))
                }
            } else {
                payload
            }
            val emittedInstructions = merged["serverInstructions"] as? JsonObject
            if (emittedInstructions != null) {
                emittedInstructions.forEach { (server, value) ->
                    val emitted = (value as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    if (unseenInstructions[server] == emitted) {
                        deliveredServerInstructions += serverInstructionDeliveryKey(server, emitted)
                    }
                }
            }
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
    if (detail != SearchDetailMode.COMPACT) {
        return formatBoundedSearchCatalogPayload(
            searchResult = searchResult,
            totalDeferred = totalDeferred,
            detail = detail,
            indexedCatalog = indexedCatalog,
            liveMetadata = liveMetadata,
            query = query,
        )
    }

    val matched = searchResult.entries
    var payload: JsonObject? = null
    var detailTrimmed = false
    var omittedTools = 0

    fun render(budget: CompactResultBudget, entries: List<CatalogToolEntry>): JsonObject =
        buildSearchCatalogPayload(
            searchResult = searchResult,
            totalDeferred = totalDeferred,
            detail = detail,
            indexedCatalog = indexedCatalog,
            liveMetadata = liveMetadata,
            query = query,
            compactBudget = budget,
            entries = entries,
        )

    for ((index, budget) in COMPACT_RESULT_BUDGETS.withIndex()) {
        val candidate = render(budget, matched)
        payload = candidate
        if (index > 0) detailTrimmed = true
        if (candidate.toString().length <= SEARCH_COMPACT_PAYLOAD_BUDGET_CHARS) break
    }

    if (payload!!.toString().length > SEARCH_COMPACT_PAYLOAD_BUDGET_CHARS) {
        val minimal = COMPACT_RESULT_BUDGETS.last()
        for (count in matched.size - 1 downTo 0) {
            val candidate = render(minimal, matched.take(count))
            if (candidate.toString().length <= SEARCH_COMPACT_PAYLOAD_BUDGET_CHARS) {
                payload = candidate
                detailTrimmed = true
                omittedTools = matched.size - count
                break
            }
        }
    }

    var result = payload!!
    if (result.toString().length > SEARCH_COMPACT_PAYLOAD_BUDGET_CHARS) {
        result = buildSearchCatalogPayload(
            searchResult = searchResult,
            totalDeferred = totalDeferred,
            detail = detail,
            indexedCatalog = indexedCatalog,
            liveMetadata = liveMetadata,
            query = query,
            compactBudget = COMPACT_RESULT_BUDGETS.last(),
            entries = emptyList(),
            includeServerInstructions = false,
        )
        detailTrimmed = true
        omittedTools = matched.size
    }

    if (!detailTrimmed && omittedTools == 0) return result
    return JsonObject(
        result + buildMap {
            if (detailTrimmed) put("detailTrimmed", JsonPrimitive(true))
            if (omittedTools > 0) {
                put("toolsOmitted", JsonPrimitive(omittedTools))
                put("hint", JsonPrimitive("Payload capped; narrow query or lower limit."))
            }
        }
    )
}

private fun formatBoundedSearchCatalogPayload(
    searchResult: SearchCatalogResult,
    totalDeferred: Int,
    detail: SearchDetailMode,
    indexedCatalog: IndexedCatalog,
    liveMetadata: Map<String, McpToolLocalMetadata>,
    query: String,
): JsonObject {
    fun render(entries: List<CatalogToolEntry>, includeServerInstructions: Boolean = true): JsonObject =
        buildSearchCatalogPayload(
            searchResult = searchResult,
            totalDeferred = totalDeferred,
            detail = detail,
            indexedCatalog = indexedCatalog,
            liveMetadata = liveMetadata,
            query = query,
            compactBudget = null,
            entries = entries,
            includeServerInstructions = includeServerInstructions,
        )

    var payload = render(searchResult.entries)
    if (payload.toString().length <= SEARCH_NON_COMPACT_PAYLOAD_BUDGET_CHARS) return payload

    var returned = 0
    var requestedDetail: String? = null
    var fitted: JsonObject? = null
    for (count in searchResult.entries.size downTo 1) {
        val candidate = render(searchResult.entries.take(count))
        if (candidate.toString().length <= SEARCH_NON_COMPACT_PAYLOAD_BUDGET_CHARS) {
            fitted = candidate
            returned = count
            break
        }
    }

    if (fitted == null && searchResult.entries.isNotEmpty()) {
        val compactFallback = buildSearchCatalogPayload(
            searchResult = searchResult,
            totalDeferred = totalDeferred,
            detail = SearchDetailMode.COMPACT,
            indexedCatalog = indexedCatalog,
            liveMetadata = liveMetadata,
            query = query,
            compactBudget = COMPACT_RESULT_BUDGETS.last(),
            entries = searchResult.entries.take(1),
        )
        if (compactFallback.toString().length <= SEARCH_NON_COMPACT_PAYLOAD_BUDGET_CHARS) {
            fitted = compactFallback
            returned = 1
            requestedDetail = detail.wireName
        }
    }

    if (fitted == null) {
        payload = render(emptyList(), includeServerInstructions = false)
        returned = 0
    } else {
        payload = fitted
    }

    val omittedTools = searchResult.entries.size - returned
    return JsonObject(
        payload + buildMap {
            put("detailTrimmed", JsonPrimitive(true))
            requestedDetail?.let { put("requestedDetail", JsonPrimitive(it)) }
            if (omittedTools > 0) {
                put("toolsOmitted", JsonPrimitive(omittedTools))
                put("hint", JsonPrimitive("Payload capped; narrow query or lower limit."))
            }
        }
    )
}

private fun buildSearchCatalogPayload(
    searchResult: SearchCatalogResult,
    totalDeferred: Int,
    detail: SearchDetailMode,
    indexedCatalog: IndexedCatalog,
    liveMetadata: Map<String, McpToolLocalMetadata>,
    query: String,
    compactBudget: CompactResultBudget?,
    entries: List<CatalogToolEntry>,
    includeServerInstructions: Boolean = true,
): JsonObject {
    return buildJsonObject {
        put("totalDeferred", totalDeferred)
        put("matchedTotal", searchResult.totalMatched)
        put("detail", detail.wireName)
        if (includeServerInstructions) {
            val (instructions, truncated) = fitServerInstructions(searchResult.serverInstructions)
            if (instructions.isNotEmpty()) {
                put("serverInstructions", buildJsonObject {
                    instructions.forEach { (server, text) ->
                        put(server, text)
                    }
                })
            }
            if (truncated) {
                put("serverInstructionsTruncated", true)
            }
        } else {
            put("serverInstructionsOmitted", true)
        }
        if (searchResult.reusedServerInstructions.isNotEmpty()) {
            put("serverInstructionsReused", buildJsonArray {
                searchResult.reusedServerInstructions.forEach { add(JsonPrimitive(it)) }
            })
        }
        if (searchResult.unmatchedNames.isNotEmpty()) {
            val displayed = searchResult.unmatchedNames.take(MAX_UNMATCHED_NAMES_IN_PAYLOAD)
            put("unmatchedNames", buildJsonArray {
                displayed.forEach { item ->
                    add(buildJsonObject {
                        put("name", item.name)
                        put("reason", item.reason)
                    })
                }
            })
            if (searchResult.unmatchedNames.size > displayed.size) {
                put("unmatchedNamesOmitted", searchResult.unmatchedNames.size - displayed.size)
            }
        }
        put("tools", buildJsonArray {
            entries.forEach { entry ->
                val indexed = indexedCatalog.indexedByName[entry.tool.name]
                add(
                    entry.toResultJson(
                        detail = detail,
                        indexed = indexed,
                        localMetadata = liveMetadata[entry.tool.name],
                        includedAsDependencyOf = searchResult.dependencyOf[entry.tool.name].orEmpty(),
                        compactBudget = compactBudget,
                    )
                )
            }
        })
        if (entries.isEmpty() && query.isNotBlank()) {
            put(
                "hint",
                "No match for '${normalizeDisplayedToolQuery(query)}'. Try broader/English terms or relax filters; " +
                    "see <available_mcp_tools>, then save aliases via `$ANNOTATE_TOOL_NAME`."
            )
        }
    }
}

private fun fitServerInstructions(
    instructions: Map<String, String>,
): Pair<Map<String, String>, Boolean> {
    if (instructions.isEmpty()) return emptyMap<String, String>() to false
    val sorted = instructions.toSortedMap()
    val perServerLimit = SEARCH_SERVER_INSTRUCTIONS_BUDGET_CHARS / sorted.size
    if (perServerLimit <= 0) return emptyMap<String, String>() to true

    var truncated = false
    val fitted = sorted.mapValues { (_, text) ->
        if (text.length <= perServerLimit) {
            text
        } else {
            truncated = true
            text.take(perServerLimit - 1).trimEnd() + "…"
        }
    }
    return fitted to truncated
}

internal fun serverInstructionDeliveryKey(server: String, instruction: String): String =
    "$server\u0000$instruction"

/**
 * 从活跃对话历史里找出已经完整返回给模型的 server instructions。
 * 分支切换、重新生成或压缩后旧工具结果不在上下文里，这里不会误判为已送达；
 * 曾经被截断的指令也不会被标记，确保模型能重新拿到完整内容。
 */
internal fun collectDeliveredServerInstructions(
    messages: List<UIMessage>,
    contextMessageLimit: Int = 0,
): MutableSet<String> {
    val delivered = HashSet<String>()
    for (message in messages.limitContext(contextMessageLimit)) {
        for (tool in message.getTools()) {
            if (tool.toolName != SEARCH_TOOLS_NAME || !tool.isExecuted) continue
            val text = tool.output
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .trim()
            if (text.isEmpty()) continue
            val payload = runCatching {
                JsonInstant.parseToJsonElement(text) as? JsonObject
            }.getOrNull() ?: continue
            if ((payload["serverInstructionsTruncated"] as? JsonPrimitive)?.booleanOrNull == true) {
                continue
            }
            val instructions = payload["serverInstructions"] as? JsonObject ?: continue
            for ((server, value) in instructions) {
                val instruction = (value as? JsonPrimitive)?.contentOrNull ?: continue
                if (instruction.isNotEmpty()) {
                    delivered += serverInstructionDeliveryKey(server, instruction)
                }
            }
        }
    }
    return delivered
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
    compactBudget: CompactResultBudget? = null,
): JsonObject = buildJsonObject {
    val cleanedDescription = indexed?.cleanedDescription ?: tool.description
    val requiresApproval = indexed?.requiresApproval
        ?: runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    val accessKind = indexed?.accessKind ?: classifyToolAccess(this@toResultJson, requiresApproval)
    val schema = tool.parameters()
    val compactSchema = indexed?.compactSchema ?: formatCompactSchema(schema)
    val implicitlyNamespaced = server?.let { tool.name.startsWith("mcp__${it}__") } == true

    put("name", tool.name)
    if (!implicitlyNamespaced) server?.let { put("server", it) }
    if (!implicitlyNamespaced && shortName != tool.name) put("shortName", shortName)
    if (!deferred) put("deferred", false)

    if (requiresApproval) put("requiresApproval", true)
    if (includedAsDependencyOf.isNotEmpty()) {
        put("includedAsDependencyOf", buildJsonArray {
            includedAsDependencyOf.forEach { add(JsonPrimitive(it)) }
        })
    }

    when (accessKind) {
        ToolAccessKind.READ_ONLY -> Unit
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
            if (summary.isNotBlank()) put("summary", summary)
            put("signature", compactSchema.signature)
        }
        SearchDetailMode.COMPACT -> {
            val descriptionLimit = compactBudget?.descriptionChars ?: COMPACT_DESCRIPTION_MAX_CHARS
            val description = if (cleanedDescription.isNotBlank() && descriptionLimit > 0) {
                cleanedDescription.limitPromptText(descriptionLimit)
            } else {
                ""
            }
            if (description.isNotEmpty()) {
                put("description", description)
                if (description.length < cleanedDescription.length) put("descriptionTruncated", true)
            }
            if (summary.isNotBlank() && summary !in description) put("summary", summary)
            put("signature", compactSchema.signature)
            val maxParamNotes = compactBudget?.paramNoteCount ?: COMPACT_MAX_PARAM_NOTES
            val retainedNotes = compactSchema.paramNotes.entries.take(maxParamNotes)
            if (retainedNotes.isNotEmpty()) {
                put("paramNotes", buildJsonObject {
                    retainedNotes.forEach { (k, v) -> put(k, v) }
                })
            }
            val omittedNotes = compactSchema.paramNotes.size - retainedNotes.size
            if (omittedNotes > 0) put("omittedParamNotes", omittedNotes)
        }
        SearchDetailMode.FULL -> {
            if (cleanedDescription.isNotBlank()) put("description", cleanedDescription)
            if (summary.isNotBlank() && summary !in cleanedDescription) put("summary", summary)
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

private fun String.limitPromptText(maxChars: Int): String {
    if (length <= maxChars) return this
    return take(maxChars - 1).trimEnd() + "…"
}

internal fun buildUnknownToolError(name: String, candidates: IndexedCatalog): String {
    val ambiguous = ambiguousToolCandidates(name, candidates.catalog)
    val displayedName = normalizeDisplayedToolQuery(name)
    if (ambiguous.isNotEmpty()) {
        return "Ambiguous tool '$displayedName': matches ${ambiguous.joinToString(", ")}; use full name."
    }
    val suggestions = searchCatalog(candidates, query = name, names = emptyList(), limit = 5)
        .entries
        .map { it.tool.name }
    return if (suggestions.isNotEmpty()) {
        "Tool '$displayedName' not found. Did you mean: ${suggestions.joinToString(
            ", "
        )}? Use $SEARCH_TOOLS_NAME."
    } else {
        "Tool '$displayedName' not found. Use $SEARCH_TOOLS_NAME."
    }
}
