package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpToolAnnotations
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.time.TimeSource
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

private const val MAX_BATCH_CALLS = 10
private const val MAX_DEPENDENCY_BFS_DEPTH = 2
private const val COMPACT_CATALOG_MAX_TOOLS = 100
private const val COMPACT_CATALOG_MAX_CHARS = 4000
private const val COMPACT_PARAM_NOTE_MAX_CHARS = 120

private const val RECENT_MISS_RING_SIZE = 3
private const val RECENT_MISS_TTL_MS = 3 * 60 * 1000L

private const val MIN_BOILERPLATE_CHARS = 40
private const val MIN_BOILERPLATE_GROUP_SIZE = 3
private const val BOILERPLATE_MIN_RATIO = 0.6

private const val MAX_LOCAL_TAGS = 15
private const val MAX_TAG_LENGTH = 24
private const val MAX_SUMMARY_LENGTH = 60
private const val MAX_NOTE_LENGTH = 200
private const val MAX_DEPENDENCIES = 10
private const val AUTO_SUMMARY_MAX_CHARS = 80

private val GENERIC_TAG_STOPWORDS = setOf(
    "工具", "数据", "查询", "获取", "操作", "接口", "功能", "处理", "管理",
    "tool", "tools", "data", "query", "get", "api", "action", "function",
)

private val MUTATING_PREFIXES = setOf(
    "create", "update", "delete", "remove", "drop", "write", "set", "put", "post", "patch",
    "link", "unlink", "import", "lock", "unlock", "close", "reopen", "approve", "reject",
    "void", "cancel", "submit", "publish", "unpublish", "send", "modify", "edit", "insert",
    "upsert", "add", "clear", "reset", "merge", "sync", "book", "record", "reverse",
    "unpost", "carry", "transfer", "assign", "unassign", "archive", "restore", "rename",
    "move", "copy", "save", "store", "remember", "forget", "bind", "unbind", "mark",
    "toggle", "enable", "disable", "start", "stop", "kill", "restart", "execute", "run",
    "purge", "prune", "truncate", "wipe", "flush", "revoke", "ban", "unban", "grant",
    "migrate", "rollback", "commit", "deploy", "install", "uninstall", "apply", "trigger",
    "dispatch", "schedule", "retry", "reconcile", "allocate", "settle", "pay", "refund",
    "charge", "sign", "seal", "upload", "append", "prepend", "replace", "overwrite",
    "mkdir", "rmdir", "chmod", "chown", "propose",
)

private val READ_ONLY_PREFIXES = setOf(
    "get", "list", "search", "find", "query", "read", "fetch", "describe", "inspect",
    "count", "check", "preview", "export", "calc", "calculate", "analyze", "analyse",
    "summarize", "summarise", "ledger", "trial", "balance", "view", "show", "lookup",
    "resolve", "stat", "stats", "status", "health", "ping", "verify", "validate",
    "ocr", "paddleocr", "extract", "parse", "scrape", "crawl", "recall", "browse",
    "diff", "audit", "render", "income", "global",
)

/**
 * 既可作名词又可作写动词的首词集合；若其工具名以明确只读后缀结尾（如 `record_list`、`book_summary`），
 * 视为只读查询而非写操作。
 */
private val AMBIGUOUS_NOUN_VERB_PREFIXES = setOf(
    "record", "post", "book", "set", "mark", "sync", "link", "lock", "close",
    "run", "store", "copy", "move", "save", "archive", "schedule", "transfer",
    "charge", "pay", "refund", "sign", "seal", "upload",
)

private val READ_ONLY_SUFFIXES = setOf(
    "list", "get", "search", "find", "query", "read", "fetch", "detail", "details",
    "info", "status", "count", "summary", "history", "log", "logs", "report",
    "preview", "check", "view", "lookup", "stat", "stats", "schema", "export",
    "trend", "overview", "design", "links", "notes", "artifact",
)

/**
 * 高置信度中文业务/技术词 -> 英文检索扩展词典，用于在助手尚未手动贴标签前兜底跨语言召回。
 */
private val CJK_CROSS_LINGUAL_SYNONYMS: List<Pair<String, List<String>>> = listOf(
    "扫描件" to listOf("ocr", "paddleocr", "image", "scan", "document"),
    "扫描" to listOf("ocr", "paddleocr", "scan", "image"),
    "识别" to listOf("ocr", "paddleocr", "recognize", "extract", "parse"),
    "图片" to listOf("image", "ocr", "paddleocr", "vision", "photo"),
    "文字" to listOf("ocr", "text", "extract"),
    "表格" to listOf("table", "ocr", "sheet", "excel", "csv", "spreadsheet"),
    "发票" to listOf("invoice", "ocr", "receipt", "bill", "tax"),
    "凭证" to listOf("voucher", "journal", "entry", "accounting"),
    "记账" to listOf("voucher", "post", "book", "journal", "accounting"),
    "分录" to listOf("entry", "entries", "voucher", "journal"),
    "账套" to listOf("book", "books", "ledger"),
    "账簿" to listOf("ledger", "book"),
    "科目" to listOf("account", "subject", "ledger", "balance"),
    "余额" to listOf("balance", "ledger", "trial"),
    "试算" to listOf("trial", "balance", "ledger"),
    "报表" to listOf("report", "render", "statement", "trend", "summary"),
    "损益" to listOf("income", "expense", "profit", "loss", "report"),
    "收支" to listOf("income", "expense", "trend", "cashflow"),
    "银行" to listOf("bank", "fund", "cash", "statement"),
    "流水" to listOf("fund", "line", "statement", "transaction", "flow", "bank"),
    "资金" to listOf("fund", "cash", "bank", "line"),
    "期间" to listOf("period", "periods", "fiscal"),
    "结账" to listOf("close", "period", "closing", "settle"),
    "锁定" to listOf("lock", "period", "freeze"),
    "对账" to listOf("reconcile", "match", "link", "statement", "bank", "shared"),
    "提案" to listOf("proposal", "propose", "change", "draft"),
    "审批" to listOf("approve", "approval", "proposal", "review"),
    "网页" to listOf("web", "scrape", "crawl", "url", "page", "firecrawl"),
    "抓取" to listOf("scrape", "crawl", "fetch", "firecrawl"),
    "爬虫" to listOf("crawl", "scrape", "firecrawl"),
    "搜索" to listOf("search", "find", "query"),
    "查找" to listOf("search", "find", "query", "list"),
    "记忆" to listOf("memory", "remember", "recall"),
    "文档" to listOf("doc", "docs", "document", "file", "pdf"),
    "知识库" to listOf("knowledge", "wiki", "docs", "doc"),
    "日历" to listOf("calendar", "event", "schedule", "meeting"),
    "日程" to listOf("calendar", "schedule", "event"),
    "邮件" to listOf("email", "mail", "gmail", "inbox", "message"),
    "图表" to listOf("chart", "graph", "plot", "visual"),
    "代码" to listOf("code", "repo", "git", "github", "issue", "pr"),
    "数据库" to listOf("sql", "database", "db", "table", "query"),
)

internal enum class ToolAccessKind {
    READ_ONLY,
    MUTATING,
    DESTRUCTIVE,
    UNKNOWN,
}

internal enum class SearchDetailMode(val wireName: String) {
    SUMMARY("summary"),
    COMPACT("compact"),
    FULL("full"),
    ;

    companion object {
        fun parse(raw: String?, hasExplicitNames: Boolean): SearchDetailMode =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "full", "schema", "detailed" -> FULL
                "compact", "signature" -> COMPACT
                "summary", "brief" -> SUMMARY
                else -> if (hasExplicitNames) COMPACT else SUMMARY
            }
    }
}

internal data class CompactSchemaView(
    val signature: String,
    val paramNotes: Map<String, String>,
)

/**
 * 供按需加载（[SEARCH_TOOLS_NAME] / [CALL_TOOL_NAME] / [ANNOTATE_TOOL_NAME]）与代码模式共用的工具目录条目。
 */
internal data class CatalogToolEntry(
    val tool: Tool,
    val server: String?,
    val shortName: String,
    val deferred: Boolean,
    val serverId: Uuid? = null,
    val annotations: McpToolAnnotations? = null,
    val initialMetadata: McpToolLocalMetadata? = null,
    /**
     * L0 目录签名里展示的依赖。为 null 时按 [initialMetadata] 与 [annotations] 现算；
     * 聊天时传入按会话冻结的值，annotate_tool 写入新依赖不会在缓存还热时改写系统提示词。
     */
    val promptDependencies: List<String>? = null,
)

internal data class CleanedCatalogDescription(
    val cleanedDescriptions: Map<String, String>,
    val serverInstructions: Map<String, String>,
)

internal data class UnmatchedToolName(
    val name: String,
    val reason: String,
)

internal data class SearchCatalogResult(
    val entries: List<CatalogToolEntry>,
    val totalMatched: Int,
    val serverInstructions: Map<String, String>,
    val unmatchedNames: List<UnmatchedToolName> = emptyList(),
    val dependencyOf: Map<String, List<String>> = emptyMap(),
)

/**
 * 共享给按需加载元工具与代码模式内部只读自省的统一目录状态。
 *
 * 同一轮会话中仅构建一次 [IndexedCatalog] 与 [liveMetadata]，保证 `annotate_tool` 或零命中自动沉淀
 * 写入的新标签立刻在 `search_tools` 与 `code_execute` 内部自省中同步生效。
 */
internal class SharedToolCatalogState(
    val indexedCatalog: IndexedCatalog,
    val deferredIndexed: IndexedCatalog,
    val liveMetadata: ConcurrentHashMap<String, McpToolLocalMetadata>,
    val synonymMap: Map<String, List<String>> = emptyMap(),
)

internal fun createSharedToolCatalogState(
    catalog: List<CatalogToolEntry>,
    synonymMap: Map<String, List<String>> = emptyMap(),
): SharedToolCatalogState {
    val indexedCatalog = IndexedCatalog(catalog)
    val deferredEntries = catalog.filter { it.deferred }
    val deferredIndexed = IndexedCatalog(
        catalog = deferredEntries,
        cleanedCatalog = indexedCatalog.cleanedCatalog,
    )
    val liveMetadata = ConcurrentHashMap<String, McpToolLocalMetadata>().apply {
        catalog.forEach { entry ->
            entry.initialMetadata?.takeUnless { it.isEmpty() }?.let { put(entry.tool.name, it) }
        }
    }
    return SharedToolCatalogState(
        indexedCatalog = indexedCatalog,
        deferredIndexed = deferredIndexed,
        liveMetadata = liveMetadata,
        synonymMap = synonymMap,
    )
}

/**
 * 预计算并缓存静态检索字段与 L0 紧凑签名，避免每次 `search_tools` 或报错建议时重复计算。
 */
internal class IndexedCatalog(
    val catalog: List<CatalogToolEntry>,
    val cleanedCatalog: CleanedCatalogDescription = extractServerSharedBoilerplate(catalog),
) {
    internal data class IndexedEntry(
        val entry: CatalogToolEntry,
        val fullNameLower: String,
        val shortNameLower: String,
        val shortNameNormalized: String,
        val shortNameWords: List<String>,
        val serverLower: String,
        val cleanedDescription: String,
        val cleanedDescriptionLower: String,
        val paramSearchTextLower: String,
        val accessKind: ToolAccessKind,
        val requiresApproval: Boolean,
        val defaultSummary: String,
        val compactSignature: String,
        val compactSignatureRequiredOnly: String,
        val compactSchema: CompactSchemaView,
    )

    val byName: Map<String, CatalogToolEntry> = catalog.associateBy { it.tool.name }
    val indexedEntries: List<IndexedEntry> = catalog.map { entry ->
        val cleaned = cleanedCatalog.cleanedDescriptions[entry.tool.name] ?: entry.tool.description
        val requiresApproval = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
        val accessKind = classifyToolAccess(entry, requiresApproval)
        val schema = entry.tool.parameters()
        IndexedEntry(
            entry = entry,
            fullNameLower = entry.tool.name.lowercase(Locale.ROOT),
            shortNameLower = entry.shortName.lowercase(Locale.ROOT),
            shortNameNormalized = normalizeIdentifier(entry.shortName),
            shortNameWords = extractNameWords(entry.shortName),
            serverLower = entry.server?.lowercase(Locale.ROOT).orEmpty(),
            cleanedDescription = cleaned,
            cleanedDescriptionLower = cleaned.lowercase(Locale.ROOT),
            paramSearchTextLower = extractParameterSearchText(schema).lowercase(Locale.ROOT),
            accessKind = accessKind,
            requiresApproval = requiresApproval,
            defaultSummary = resolveStaticSummary(entry, cleaned),
            compactSignature = buildCatalogCompactSignature(
                entry = entry,
                schema = schema,
                accessKind = accessKind,
                requiresApproval = requiresApproval,
                includeOptional = true,
            ),
            compactSignatureRequiredOnly = buildCatalogCompactSignature(
                entry = entry,
                schema = schema,
                accessKind = accessKind,
                requiresApproval = requiresApproval,
                includeOptional = false,
            ),
            compactSchema = formatCompactSchema(schema),
        )
    }
    val indexedByName: Map<String, IndexedEntry> = indexedEntries.associateBy { it.entry.tool.name }
}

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
    metrics: ToolHarnessMetrics = ToolHarnessMetrics.global,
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
            metrics = metrics,
            onQueryExecuted = ::recordRecentQuery,
            onExactNamesResolved = ::autoPersistAliasesForResolvedTools,
        ),
        buildCallToolTool(
            state = state,
            codeModeEnabled = codeModeEnabled,
            metrics = metrics,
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
    metrics: ToolHarnessMetrics,
    onQueryExecuted: (query: String, matched: List<CatalogToolEntry>, totalMatched: Int) -> Unit,
    onExactNamesResolved: suspend (List<CatalogToolEntry>) -> Unit,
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
        """.trimIndent().replace("\n", " "),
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
                metrics.recordSearch(query, searchResult.totalMatched)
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
            listOf(UIMessagePart.Text(payload.toString()))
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

private fun buildCallToolTool(
    state: SharedToolCatalogState,
    codeModeEnabled: Boolean,
    metrics: ToolHarnessMetrics,
    onToolCalledSuccessfully: suspend (CatalogToolEntry) -> Unit,
): Tool = Tool(
    name = CALL_TOOL_NAME,
    description = """
        Invoke a deferred tool by its exact full name (e.g. `mcp__<server>__<tool>`), or invoke up to $MAX_BATCH_CALLS independent tools concurrently in a single turn using `calls`.
        Inspect parameter signatures with `search_tools` (using `names`) first if you are unsure of the arguments.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact full name of a single tool to invoke (mutually exclusive with `calls`)")
                })
                put("arguments", buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "JSON object of arguments for single-tool invocation (keep string quotes around numeric-looking codes/IDs such as \"00123\")"
                    )
                })
                put("calls", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("name", buildJsonObject {
                                put("type", "string")
                                put("description", "Exact full name of the tool")
                            })
                            put("arguments", buildJsonObject {
                                put("type", "object")
                                put(
                                    "description",
                                    "JSON object of arguments (keep string quotes around numeric-looking codes/IDs)"
                                )
                            })
                        })
                        put("required", buildJsonArray { add(JsonPrimitive("name")) })
                    })
                    put(
                        "description",
                        "Optional batch of up to $MAX_BATCH_CALLS tool calls to execute concurrently (mutually exclusive with `name`)."
                    )
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = { input ->
        val obj = runCatching { coerceArgumentsObject(input) }.getOrNull()
        val callsArray = obj?.get("calls")?.let { runCatching { coerceCallsArray(it) }.getOrNull() }
        if (callsArray != null && callsArray.isNotEmpty()) {
            // 批量模式审批门控：任一可解析条目需要审批或判定抛异常，整体 fail-closed 返回 true
            callsArray.any { item ->
                val itemObj = item as? JsonObject ?: return@any false
                val itemName = (itemObj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
                val entry = itemName?.let {
                    resolveEntry(it, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                } ?: return@any false
                val rawItemArgs = runCatching {
                    itemObj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())
                }.getOrNull() ?: return@any false
                val itemArgs = normalizeArgumentsForSchema(entry.tool.parameters(), rawItemArgs).arguments
                runCatching { entry.tool.needsApproval(itemArgs) }.getOrDefault(true)
            }
        } else {
            val rawName = (obj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()
            val entry = rawName?.let { resolveEntry(it, state.indexedCatalog.byName, state.indexedCatalog.catalog) }
            val rawArgs = runCatching { obj?.get("arguments")?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap()) }
                .getOrNull()
            if (entry == null || rawArgs == null) {
                // 畸形入参交给 execute 阶段向模型返回可读错误，不在这里抛异常打断整轮生成
                false
            } else {
                val args = normalizeArgumentsForSchema(entry.tool.parameters(), rawArgs).arguments
                // 目标工具自身审批判断异常时 fail-closed，避免静默绕过审批
                runCatching { entry.tool.needsApproval(args) }.getOrDefault(true)
            }
        }
    },
    execute = { input ->
        val obj = coerceArgumentsObject(input)
        val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val callsElem = obj["calls"]?.takeUnless { it is JsonNull }

        if (rawName != null && callsElem != null) {
            throw ToolExecutionException(
                message = "Provide either 'name' (single call) or 'calls' (batch calls), not both.",
                code = "invalid_arguments",
            )
        }

        if (callsElem != null) {
            val callsArray = coerceCallsArray(callsElem)
                ?: throw ToolExecutionException(
                    message = "'calls' must be a JSON array of {name, arguments?} objects.",
                    code = "invalid_arguments",
                )
            if (callsArray.isEmpty()) {
                throw ToolExecutionException(
                    message = "'calls' must contain at least 1 tool call.",
                    code = "invalid_arguments",
                )
            }
            if (callsArray.size > MAX_BATCH_CALLS) {
                throw ToolExecutionException(
                    message = "Batch call limit exceeded: got ${callsArray.size}, max is $MAX_BATCH_CALLS. Use $CODE_EXECUTE_TOOL_NAME for larger loops.",
                    code = "limit_exceeded",
                )
            }

            data class BatchItemOutcome(
                val json: JsonObject,
                val extraParts: List<UIMessagePart>,
                val succeededEntry: CatalogToolEntry?,
            )

            val outcomes = coroutineScope {
                callsArray.map { rawItem ->
                    async {
                        val itemObj = rawItem as? JsonObject
                        val itemName = (itemObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (itemObj == null || itemName.isEmpty()) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", itemName)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put("error", "Each batch call item must be an object with a non-empty 'name'.")
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val entry = resolveEntry(itemName, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                        if (entry == null) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", itemName)
                                    put("ok", false)
                                    put("errorCode", "tool_not_found")
                                    put("error", buildUnknownToolError(itemName, state.deferredIndexed))
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val rawArgs = try {
                            itemObj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())
                        } catch (e: Exception) {
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put("error", e.message ?: "arguments must be a JSON object")
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val targetSchema = entry.tool.parameters()
                        val normalized = normalizeArgumentsForSchema(targetSchema, rawArgs)
                        if (normalized.coercions.isNotEmpty()) {
                            metrics.recordArgumentCoercions(entry.tool.name, normalized.coercions)
                            logArgumentCoercions("call_tool_batch", entry.tool.name, normalized.coercions)
                        }
                        val args = normalized.arguments

                        val issues = validateTopLevelArguments(targetSchema, args)
                        if (issues.isNotEmpty()) {
                            metrics.recordPreValidationRejection(entry.tool.name)
                            val errMsg = formatArgumentValidationError(entry.tool, issues)
                            return@async BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "invalid_arguments")
                                    put("error", errMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }

                        val mark = TimeSource.Monotonic.markNow()
                        try {
                            val rawOutput = entry.tool.execute(args)
                            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                            metrics.recordToolCall(entry.tool.name, elapsedMs, ok = true)
                            val augmented = augmentToolOutputWithHints(
                                tool = entry.tool,
                                parts = rawOutput,
                                codeModeEnabled = codeModeEnabled,
                            )
                            val textParts = augmented.filterIsInstance<UIMessagePart.Text>()
                            val nonTextParts = augmented.filter { it !is UIMessagePart.Text }
                            val rawText = textParts.joinToString("\n") { it.text }
                            val parsedResult = tryParseJsonObjectOrArray(rawText)
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", true)
                                    if (parsedResult != null) {
                                        put("result", parsedResult)
                                    } else {
                                        put("result", rawText)
                                    }
                                },
                                extraParts = nonTextParts,
                                succeededEntry = entry,
                            )
                        } catch (e: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw e
                            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                            metrics.recordToolCall(entry.tool.name, elapsedMs, ok = false)
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", "timeout")
                                    put("error", e.message ?: "Tool execution cancelled or timed out")
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        } catch (e: ToolExecutionException) {
                            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                            metrics.recordToolCall(entry.tool.name, elapsedMs, ok = false)
                            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
                            val hintedMsg = appendParameterHintIfApplicable(entry.tool, rawMsg)
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", if (e.code == "tool_error" && hintedMsg != rawMsg) "invalid_arguments" else e.code)
                                    put("error", hintedMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        } catch (e: Exception) {
                            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                            metrics.recordToolCall(entry.tool.name, elapsedMs, ok = false)
                            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                            val hintedMsg = appendParameterHintIfApplicable(entry.tool, rawMsg)
                            BatchItemOutcome(
                                json = buildJsonObject {
                                    put("name", entry.tool.name)
                                    put("ok", false)
                                    put("errorCode", if (hintedMsg != rawMsg) "invalid_arguments" else "tool_error")
                                    put("error", hintedMsg)
                                },
                                extraParts = emptyList(),
                                succeededEntry = null,
                            )
                        }
                    }
                }.awaitAll()
            }

            outcomes.mapNotNull { it.succeededEntry }.forEach { onToolCalledSuccessfully(it) }

            val batchPayload = buildJsonObject {
                put("batch", true)
                put("total", outcomes.size)
                put("succeeded", outcomes.count { it.succeededEntry != null })
                put("results", buildJsonArray {
                    outcomes.forEach { add(it.json) }
                })
            }
            val extraParts = outcomes.flatMap { it.extraParts }
            listOf(UIMessagePart.Text(batchPayload.toString())) + extraParts
        } else {
            val resolvedName = rawName ?: error("name is required")
            val entry = resolveEntry(resolvedName, state.indexedCatalog.byName, state.indexedCatalog.catalog)
                ?: error(buildUnknownToolError(resolvedName, state.deferredIndexed))
            val rawArgs = obj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())

            val targetSchema = entry.tool.parameters()
            val normalized = normalizeArgumentsForSchema(targetSchema, rawArgs)
            if (normalized.coercions.isNotEmpty()) {
                metrics.recordArgumentCoercions(entry.tool.name, normalized.coercions)
                logArgumentCoercions("call_tool", entry.tool.name, normalized.coercions)
            }
            val args = normalized.arguments

            val issues = validateTopLevelArguments(targetSchema, args)
            if (issues.isNotEmpty()) {
                metrics.recordPreValidationRejection(entry.tool.name)
                throw ToolExecutionException(
                    message = formatArgumentValidationError(entry.tool, issues),
                    code = "invalid_arguments",
                )
            }

            val mark = TimeSource.Monotonic.markNow()
            val rawOutput = try {
                val out = entry.tool.execute(args)
                metrics.recordToolCall(entry.tool.name, mark.elapsedNow().inWholeMilliseconds, ok = true)
                out
            } catch (e: ToolExecutionException) {
                metrics.recordToolCall(entry.tool.name, mark.elapsedNow().inWholeMilliseconds, ok = false)
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
                val hintedMsg = appendParameterHintIfApplicable(entry.tool, rawMsg)
                if (hintedMsg == rawMsg) {
                    throw e
                }
                throw ToolExecutionException(
                    message = hintedMsg,
                    code = if (e.code == "tool_error") "invalid_arguments" else e.code,
                    payload = null,
                    cause = e,
                )
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                metrics.recordToolCall(entry.tool.name, mark.elapsedNow().inWholeMilliseconds, ok = false)
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution cancelled or timed out"
                throw ToolExecutionException(
                    message = appendParameterHintIfApplicable(entry.tool, msg),
                    code = "timeout",
                    cause = e,
                )
            } catch (e: Exception) {
                metrics.recordToolCall(entry.tool.name, mark.elapsedNow().inWholeMilliseconds, ok = false)
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: ""
                val hint = if (rawMsg.isNotEmpty()) extractParameterHintIfApplicable(entry.tool, rawMsg) else null
                if (hint != null) {
                    throw ToolExecutionException(
                        message = "$rawMsg\n[Hint] $hint",
                        code = "invalid_arguments",
                        cause = e,
                    )
                }
                // 非参数类异常原样抛出，保留原始异常类型与堆栈，不强行包装为 IllegalStateException
                throw e
            }

            onToolCalledSuccessfully(entry)

            augmentToolOutputWithHints(
                tool = entry.tool,
                parts = rawOutput,
                codeModeEnabled = codeModeEnabled,
            )
        }
    },
)

private fun buildAnnotateTool(
    indexedCatalog: IndexedCatalog,
    deferredIndexed: IndexedCatalog,
    liveMetadata: ConcurrentHashMap<String, McpToolLocalMetadata>,
    onUpdateToolMetadata: (suspend (serverId: Uuid, toolName: String, metadata: McpToolLocalMetadata?) -> Boolean)?,
): Tool = Tool(
    name = ANNOTATE_TOOL_NAME,
    description = """
        Save reusable local search metadata (alias tags, short summary, usage note, or prerequisite tool dependencies) for a deferred tool so future `search_tools` queries find and use it accurately.
        Only add distinctive domain keywords/synonyms (e.g. ["扫描件", "发票", "图片转文字"]) — avoid generic words like "查询"/"数据"/"tool".
        Best used when a Chinese/domain search missed a tool you later found, or after discovering a tool's prerequisite call chain.
    """.trimIndent().replace("\n", " "),
    needsApproval = { false },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Tool name to annotate (e.g. `mcp__OCR__paddleocr_vl` or `OCR/paddleocr_vl`)")
                })
                put("add_tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Distinctive search alias keywords to append (max $MAX_LOCAL_TAGS tags per tool, <= $MAX_TAG_LENGTH chars each)"
                    )
                })
                put("remove_tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Existing tags to remove")
                })
                put("tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Replace the entire local tag list for this tool")
                })
                put("summary", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Concise 15-40 char summary of what this tool does (max $MAX_SUMMARY_LENGTH chars; pass empty string to clear)"
                    )
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Short usage tip or caveat (max $MAX_NOTE_LENGTH chars; pass empty string to clear)"
                    )
                })
                put("dependencies", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Ordered prerequisite tool names needed before calling this tool (e.g. [\"list_books\", \"list_fund_sources\"])"
                    )
                })
            },
            required = listOf("name"),
        )
    },
    execute = { input ->
        val obj = coerceArgumentsObject(input)
        val rawName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error("name is required")
        val entry = resolveEntry(rawName, indexedCatalog.byName, indexedCatalog.catalog)
            ?: error(buildUnknownToolError(rawName, deferredIndexed))

        val current = liveMetadata[entry.tool.name] ?: McpToolLocalMetadata()

        val baseTags = if ("tags" in obj) {
            parseStringList(obj["tags"])
        } else {
            current.tags
        }
        val toAdd = parseStringList(obj["add_tags"])
        val toRemoveLower = parseStringList(obj["remove_tags"]).mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val mergedTags = sanitizeTags(
            (baseTags + toAdd).filterNot { it.lowercase(Locale.ROOT) in toRemoveLower }
        )

        val updatedSummary = if ("summary" in obj) {
            (obj["summary"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_SUMMARY_LENGTH)
        } else {
            current.summary
        }

        val updatedNote = if ("note" in obj) {
            (obj["note"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_NOTE_LENGTH)
        } else {
            current.note
        }

        val updatedDependencies = if ("dependencies" in obj) {
            sanitizeDependencies(parseStringList(obj["dependencies"]))
        } else {
            current.dependencies
        }

        val next = McpToolLocalMetadata(
            tags = mergedTags,
            summary = updatedSummary,
            note = updatedNote,
            dependencies = updatedDependencies,
        )

        if (next.isEmpty()) {
            liveMetadata.remove(entry.tool.name)
        } else {
            liveMetadata[entry.tool.name] = next
        }

        var persistError: String? = null
        val persisted = if (entry.serverId != null && onUpdateToolMetadata != null) {
            try {
                onUpdateToolMetadata(entry.serverId, entry.shortName, next.takeUnless { it.isEmpty() })
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                persistError = e.message ?: "Persistence cancelled"
                false
            } catch (e: Exception) {
                persistError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                false
            }
        } else {
            false
        }

        val response = buildJsonObject {
            put("ok", true)
            put("tool", entry.tool.name)
            entry.server?.let { put("server", it) }
            put("persisted", persisted)
            persistError?.let { put("persistError", it) }
            put("metadata", buildJsonObject {
                put("tags", buildJsonArray { next.tags.forEach { add(JsonPrimitive(it)) } })
                next.summary?.let { put("summary", it) }
                next.note?.let { put("note", it) }
                if (next.dependencies.isNotEmpty()) {
                    put("dependencies", buildJsonArray { next.dependencies.forEach { add(JsonPrimitive(it)) } })
                }
            })
        }
        listOf(UIMessagePart.Text(response.toString()))
    },
)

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

    fun renderXml(labelSelector: (IndexedCatalog.IndexedEntry) -> String): String = buildString {
        appendLine("<available_mcp_tools>")
        grouped.forEach { (server, serverEntries) ->
            val renderedItems = serverEntries
                .sortedBy { it.entry.shortName }
                .distinctBy { it.entry.shortName }
                .map(labelSelector)
            appendLine(
                "  <server name=\"${server.escapeXmlAttr()}\">${renderedItems.joinToString(", ") { it.escapeXmlText() }}</server>"
            )
        }
        appendLine("</available_mcp_tools>")
    }

    val xmlBlock = if (entries.size <= COMPACT_CATALOG_MAX_TOOLS) {
        val fullSigXml = renderXml { it.compactSignature }
        if (fullSigXml.length <= COMPACT_CATALOG_MAX_CHARS) {
            fullSigXml
        } else {
            val reqOnlyXml = renderXml { it.compactSignatureRequiredOnly }
            if (reqOnlyXml.length <= COMPACT_CATALOG_MAX_CHARS) {
                reqOnlyXml
            } else {
                renderXml { it.entry.shortName }
            }
        }
    } else {
        renderXml { it.entry.shortName }
    }

    return buildString {
        appendLine("**On-Demand MCP Tools**")
        appendLine(
            "The following MCP tools are loaded on demand to save context. Their full name format is `mcp__<server>__<tool>` (legend: `param*` required, `param?` optional, `[R]` read-only, `[W]` mutating, `[W!]` destructive/approval, `<- dep` prerequisite)."
        )
        appendLine(
            "- Prefer `$SEARCH_TOOLS_NAME` with `names` when you already see the target tool names below (returns compact typed signatures + auto-expanded prerequisite dependencies; pass `detail=\"full\"` for raw JSON Schema)."
        )
        appendLine(
            "- Use `$SEARCH_TOOLS_NAME` with `query` (plus optional `servers` / `read_only`) to browse summaries with signatures."
        )
        appendLine(
            "- Use `$CALL_TOOL_NAME` to execute a single tool or up to $MAX_BATCH_CALLS independent tools concurrently via `calls`."
        )
        appendLine(
            "- If a domain/Chinese query missed a tool you later locate, or you learn a tool's concise summary / prerequisite dependencies, call `$ANNOTATE_TOOL_NAME` (no approval needed) to save distinctive alias tags/notes for future searches."
        )
        if (codeModeEnabled) {
            appendLine(
                "- For multi-step workflows, loops, batch calls, or filtering large outputs (including fetching truncated `artifact.url` data via `load_artifact(...)`), prefer `$CODE_EXECUTE_TOOL_NAME`."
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
        accessKind == ToolAccessKind.READ_ONLY -> "R"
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
        sigParts += "$key${if (isReq) "" else "?"}: $typeStr$defaultPart"

        val note = buildCompactParamNote(prop)
        if (!note.isNullOrBlank()) {
            notes[key] = note
        }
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
                    "$k${if (k in nestedReq) "" else "?"}: ${formatCompactType(nestedProps[k] as? JsonObject, depth + 1)}"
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
            serverInstructions[server] = sharedBlocks.joinToString("\n\n")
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

internal fun classifyToolAccess(
    entry: CatalogToolEntry,
    requiresApproval: Boolean = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false),
): ToolAccessKind {
    val ann = entry.annotations
    if (ann?.destructiveHint == true) return ToolAccessKind.DESTRUCTIVE
    if (ann?.readOnlyHint == true && !requiresApproval) return ToolAccessKind.READ_ONLY
    if (ann?.readOnlyHint == false) return ToolAccessKind.MUTATING
    if (requiresApproval) return ToolAccessKind.MUTATING

    val words = extractNameWords(entry.shortName)
    if (words.isEmpty()) return ToolAccessKind.UNKNOWN
    val firstWord = words.first()
    val lastWord = words.last()

    // 防止名词+只读动词（如 record_list、book_summary）被误判为写操作
    if (words.size >= 2 && firstWord in AMBIGUOUS_NOUN_VERB_PREFIXES && lastWord in READ_ONLY_SUFFIXES) {
        return ToolAccessKind.READ_ONLY
    }
    if (firstWord in MUTATING_PREFIXES) return ToolAccessKind.MUTATING
    if (firstWord in READ_ONLY_PREFIXES) return ToolAccessKind.READ_ONLY
    return ToolAccessKind.UNKNOWN
}

private fun extractNameWords(shortName: String): List<String> {
    val trimmed = shortName.trim()
    if (trimmed.isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    for (segment in trimmed.split(Regex("[_\\-./\\s]+"))) {
        if (segment.isEmpty()) continue
        val buf = StringBuilder()
        for (i in segment.indices) {
            val c = segment[i]
            if (i > 0 && c.isUpperCase() && segment[i - 1].isLowerCase()) {
                if (buf.isNotEmpty()) {
                    out += buf.toString()
                    buf.clear()
                }
            }
            buf.append(c.lowercaseChar())
        }
        if (buf.isNotEmpty()) out += buf.toString()
    }
    return out
}

internal fun searchCatalog(
    catalog: List<CatalogToolEntry>,
    query: String,
    names: List<String>,
    limit: Int,
    servers: List<String> = emptyList(),
    readOnly: Boolean = false,
    cleanedCatalog: CleanedCatalogDescription = extractServerSharedBoilerplate(catalog),
    liveMetadata: Map<String, McpToolLocalMetadata> = emptyMap(),
    includeDependencies: Boolean = false,
    extraSynonyms: Map<String, List<String>> = emptyMap(),
): SearchCatalogResult = searchCatalog(
    indexedCatalog = IndexedCatalog(catalog, cleanedCatalog),
    query = query,
    names = names,
    limit = limit,
    servers = servers,
    readOnly = readOnly,
    liveMetadata = liveMetadata,
    includeDependencies = includeDependencies,
    extraSynonyms = extraSynonyms,
)

internal fun searchCatalog(
    indexedCatalog: IndexedCatalog,
    query: String,
    names: List<String>,
    limit: Int,
    servers: List<String> = emptyList(),
    readOnly: Boolean = false,
    liveMetadata: Map<String, McpToolLocalMetadata> = emptyMap(),
    includeDependencies: Boolean = false,
    extraSynonyms: Map<String, List<String>> = emptyMap(),
): SearchCatalogResult {
    val serverFilter = servers.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    val filteredIndexed = indexedCatalog.indexedEntries.filter { indexed ->
        if (serverFilter.isNotEmpty()) {
            if (indexed.serverLower.isEmpty() || indexed.serverLower !in serverFilter) return@filter false
        }
        if (readOnly) {
            // fail-closed：read_only=true 仅放行明确判定为 READ_ONLY 且无需审批的工具
            if (indexed.accessKind != ToolAccessKind.READ_ONLY || indexed.requiresApproval) {
                return@filter false
            }
        }
        true
    }
    val filteredCatalog = filteredIndexed.map { it.entry }

    val allMatched = LinkedHashMap<String, CatalogToolEntry>()
    val unmatchedNames = mutableListOf<UnmatchedToolName>()

    // 1. 精确名称查询优先；若被过滤条件排除或不存在，显式记录原因避免静默丢失
    if (names.isNotEmpty()) {
        val filteredByName = filteredCatalog.associateBy { it.tool.name }
        for (raw in names) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val resolved = resolveEntryWithCaseInsensitive(trimmed, filteredByName, filteredCatalog)
            if (resolved != null) {
                allMatched[resolved.tool.name] = resolved
            } else {
                val unfiltered = resolveEntryWithCaseInsensitive(
                    trimmed,
                    indexedCatalog.byName,
                    indexedCatalog.catalog,
                )
                val ambiguous = if (unfiltered == null) {
                    ambiguousToolCandidates(trimmed, indexedCatalog.catalog)
                } else {
                    emptyList()
                }
                val reason = if (ambiguous.isNotEmpty()) {
                    "ambiguous: matches ${ambiguous.joinToString(", ")}; use the full tool name"
                } else if (unfiltered == null) {
                    "not_found"
                } else {
                    val idx = indexedCatalog.indexedByName.getValue(unfiltered.tool.name)
                    when {
                        serverFilter.isNotEmpty() &&
                            (idx.serverLower.isEmpty() || idx.serverLower !in serverFilter) -> "filtered_by_servers"
                        readOnly && (idx.accessKind != ToolAccessKind.READ_ONLY || idx.requiresApproval) ->
                            "filtered_by_read_only"
                        else -> "filtered_out"
                    }
                }
                unmatchedNames += UnmatchedToolName(name = trimmed, reason = reason)
            }
        }
    }

    // 2. 关键词检索（使用预计算索引先完整打分统计 totalMatched，再按 limit 截断）
    if (query.isNotBlank()) {
        val rawLower = query.lowercase(Locale.ROOT)
        val rawNormalized = normalizeIdentifier(query)
        val tokens = tokenize(query)
        val expandedTokens = expandCrossLingualTokens(rawLower, tokens, extraSynonyms)
        val cjkBigrams = extractCjkBigrams(rawLower)

        val scored = filteredIndexed
            .asSequence()
            .filter { it.entry.tool.name !in allMatched }
            .mapNotNull { indexed ->
                val score = scoreEntry(
                    indexed = indexed,
                    rawQuery = rawLower,
                    rawNormalized = rawNormalized,
                    tokens = tokens,
                    expandedTokens = expandedTokens,
                    cjkBigrams = cjkBigrams,
                    localMetadata = liveMetadata[indexed.entry.tool.name] ?: indexed.entry.initialMetadata,
                )
                if (score > 0) indexed.entry to score else null
            }
            .sortedWith(compareByDescending<Pair<CatalogToolEntry, Int>> { it.second }.thenBy { it.first.tool.name })
            .toList()

        scored.forEach { (entry, _) -> allMatched[entry.tool.name] = entry }
    } else if (names.isEmpty()) {
        // 3. 若未给 query 也未给 names，按序返回延迟加载的工具列表
        filteredCatalog
            .asSequence()
            .filter { it.deferred }
            .sortedBy { it.tool.name }
            .forEach { allMatched[it.tool.name] = it }
    }

    val totalMatched = allMatched.size
    val primaryLimited = allMatched.values.take(limit)

    // 4. 依赖链 BFS 展开（最大深度 2，防环路；依赖工具不受 read_only=true 静默丢弃，保留真实权限标记）
    val dependencyOf = LinkedHashMap<String, MutableList<String>>()
    val expandedEntries = mutableListOf<CatalogToolEntry>()
    if (includeDependencies && primaryLimited.isNotEmpty()) {
        val primaryNames = primaryLimited.mapTo(HashSet()) { it.tool.name }
        val visited = HashSet<String>(primaryNames)
        val queue = ArrayDeque<Pair<CatalogToolEntry, Int>>()
        primaryLimited.forEach { queue.addLast(it to 0) }

        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (depth >= MAX_DEPENDENCY_BFS_DEPTH) continue
            val localMeta = liveMetadata[current.tool.name] ?: current.initialMetadata
            val deps = buildMergedDependencies(current, localMeta)
            for (depRef in deps) {
                val resolvedDep = resolveDependencyEntry(depRef, current.server, indexedCatalog) ?: continue
                if (resolvedDep.tool.name in primaryNames) continue
                dependencyOf.getOrPut(resolvedDep.tool.name) { mutableListOf() }.let { parents ->
                    if (current.tool.name !in parents) parents += current.tool.name
                }
                if (visited.add(resolvedDep.tool.name)) {
                    expandedEntries += resolvedDep
                    queue.addLast(resolvedDep to depth + 1)
                }
            }
        }
    }

    val finalEntries = primaryLimited + expandedEntries
    val relevantInstructions = LinkedHashMap<String, String>()
    finalEntries.forEach { entry ->
        val server = entry.server ?: return@forEach
        val instruction = indexedCatalog.cleanedCatalog.serverInstructions[server] ?: return@forEach
        relevantInstructions.putIfAbsent(server, instruction)
    }

    return SearchCatalogResult(
        entries = finalEntries,
        totalMatched = totalMatched,
        serverInstructions = relevantInstructions,
        unmatchedNames = unmatchedNames,
        dependencyOf = dependencyOf.mapValues { it.value.toList() },
    )
}

private fun resolveDependencyEntry(
    depRef: String,
    preferredServer: String?,
    indexedCatalog: IndexedCatalog,
): CatalogToolEntry? {
    val trimmed = depRef.trim()
    if (trimmed.isEmpty()) return null
    if (!preferredServer.isNullOrBlank()) {
        indexedCatalog.byName["mcp__${preferredServer}__$trimmed"]?.let { return it }
        indexedCatalog.catalog.firstOrNull {
            it.server.equals(preferredServer, ignoreCase = true) &&
                it.shortName.equals(trimmed, ignoreCase = true)
        }?.let { return it }
    }
    return resolveEntryWithCaseInsensitive(trimmed, indexedCatalog.byName, indexedCatalog.catalog)
}

private fun scoreEntry(
    indexed: IndexedCatalog.IndexedEntry,
    rawQuery: String,
    rawNormalized: String,
    tokens: List<String>,
    expandedTokens: List<String>,
    cjkBigrams: List<String>,
    localMetadata: McpToolLocalMetadata?,
): Int {
    val entry = indexed.entry
    val fullName = indexed.fullNameLower
    val shortName = indexed.shortNameLower
    val server = indexed.serverLower
    val description = indexed.cleanedDescriptionLower
    val paramText = indexed.paramSearchTextLower

    val mergedTags = buildMergedTags(entry, localMetadata).map { it.lowercase(Locale.ROOT) }
    val summary = (localMetadata?.summary?.trim()?.takeIf { it.isNotEmpty() } ?: indexed.defaultSummary)
        .lowercase(Locale.ROOT)
    val note = localMetadata?.note?.lowercase(Locale.ROOT).orEmpty()
    val depsText = buildMergedDependencies(entry, localMetadata).joinToString(" ").lowercase(Locale.ROOT)

    var score = 0
    if (fullName == rawQuery || shortName == rawQuery) score += 100
    if (rawNormalized.length >= 3 && indexed.shortNameNormalized == rawNormalized) score += 80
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
        // 标签别名高权重匹配：对短 ASCII token 做最小长度/词边界保护，避免单字母误命中大量无关标签
        val exactTagHit = mergedTags.any { it == token }
        val partialTagHits = if (exactTagHit) {
            0
        } else {
            mergedTags.count { tag -> matchesTagPartial(tag, token) }
        }
        if (exactTagHit) {
            score += 35
            tokenHit = true
        } else if (partialTagHits > 0) {
            score += minOf(partialTagHits * 18, 36)
            tokenHit = true
        }
        if (summary.isNotEmpty() && summary.contains(token)) {
            score += 12
            tokenHit = true
        }
        if (note.isNotEmpty() && note.contains(token)) {
            score += 10
            tokenHit = true
        }
        if (depsText.isNotEmpty() && depsText.contains(token)) {
            score += 6
            tokenHit = true
        }
        if (description.contains(token)) {
            score += 6
            tokenHit = true
        }
        if (paramText.isNotEmpty() && paramText.contains(token)) {
            score += 5
            tokenHit = true
        }
        // 受控拼写容错（仅对 >= 4 字符的拉丁词元做短名/标签编辑距离匹配）
        if (!tokenHit && token.length >= 4 && token.none(::isCjkChar)) {
            val maxDist = if (token.length >= 7) 2 else 1
            val fuzzyShortHit = indexed.shortNameWords.any { word ->
                word.length >= 4 && kotlin.math.abs(word.length - token.length) <= maxDist &&
                    levenshteinDistance(token, word) <= maxDist
            }
            val fuzzyTagHit = !fuzzyShortHit && mergedTags.any { tag ->
                tag.length >= 4 && tag.none(::isCjkChar) &&
                    kotlin.math.abs(tag.length - token.length) <= maxDist &&
                    levenshteinDistance(token, tag) <= maxDist
            }
            if (fuzzyShortHit) {
                score += 10
                tokenHit = true
            } else if (fuzzyTagHit) {
                score += 8
                tokenHit = true
            }
        }
        if (tokenHit) matchedTokens++
    }

    // 中文无空格短语的 2-gram 兜底匹配（仅对含连续 CJK 的查询生效）
    if (cjkBigrams.isNotEmpty()) {
        val cjkHaystack = buildString {
            append(summary)
            append('\n')
            append(note)
            append('\n')
            append(description)
            append('\n')
            append(paramText)
            append('\n')
            mergedTags.forEach {
                append(it)
                append(' ')
            }
        }
        val bigramHits = cjkBigrams.count { it in cjkHaystack }
        val minRequiredBigrams = if (cjkBigrams.size >= 3) 2 else 1
        if (bigramHits >= minRequiredBigrams) {
            score += minOf(bigramHits * 5, 25)
        }
    }

    // 跨语言同义词扩展词元（低一档权重，消除中文业务词搜索英文描述工具的冷启动盲区）
    if (expandedTokens.isNotEmpty()) {
        var synonymHits = 0
        for (syn in expandedTokens) {
            var hit = false
            if (shortName.contains(syn) || server.contains(syn)) {
                score += 12
                hit = true
            } else if (fullName.contains(syn)) {
                score += 8
                hit = true
            }
            if (description.contains(syn) || paramText.contains(syn) || mergedTags.any { it.contains(syn) }) {
                score += 4
                hit = true
            }
            if (hit) synonymHits++
        }
        if (synonymHits >= 2) {
            score += 8
        }
    }

    if (tokens.isNotEmpty() && matchedTokens == tokens.size) {
        score += 30
    }
    if (score > 0 && entry.deferred) {
        score += 2
    }
    return score
}

private fun matchesTagPartial(tag: String, token: String): Boolean {
    if (tag.isEmpty() || token.isEmpty()) return false
    val tokenHasCjk = token.any(::isCjkChar)
    val tagHasCjk = tag.any(::isCjkChar)

    if (tokenHasCjk) {
        if (token.length >= 2 && tag.contains(token)) return true
    } else if (token.length >= 3 && tag.contains(token)) {
        return true
    } else if (token.length >= 2 && token in extractNameWords(tag)) {
        return true
    }

    if (tagHasCjk) {
        if (tag.length >= 2 && token.contains(tag)) return true
    } else if (tag.length >= 3 && token.contains(tag)) {
        return true
    }
    return false
}

private fun expandCrossLingualTokens(
    rawQueryLower: String,
    baseTokens: List<String>,
    extraSynonyms: Map<String, List<String>>,
): List<String> {
    val existing = baseTokens.toHashSet()
    val expanded = LinkedHashSet<String>()
    fun applyMapping(term: String, synonyms: List<String>) {
        val termLower = term.lowercase(Locale.ROOT)
        if (termLower.isNotEmpty() && termLower in rawQueryLower) {
            synonyms.forEach { rawSyn ->
                val syn = rawSyn.trim().lowercase(Locale.ROOT)
                if (syn.isNotEmpty() && syn !in existing) expanded += syn
            }
        }
    }
    for ((cjkTerm, englishSynonyms) in CJK_CROSS_LINGUAL_SYNONYMS) {
        applyMapping(cjkTerm, englishSynonyms)
    }
    extraSynonyms.forEach { (term, syns) ->
        applyMapping(term, syns)
    }
    return expanded.toList()
}

private fun extractAutoAliasTags(query: String): List<String> {
    val parts = query.split(Regex("[\\s,./:;_\\-，。、；：！？()（）\\[\\]【】]+"))
        .map { it.trim() }
        .filter { it.length >= 2 && !it.all(Char::isDigit) }
    return sanitizeTags(parts).take(4)
}

private fun extractCjkBigrams(text: String): List<String> {
    val result = LinkedHashSet<String>()
    val run = StringBuilder()
    fun flush() {
        if (run.length >= 2) {
            for (i in 0 until run.length - 1) {
                result += run.substring(i, i + 2)
            }
        }
        run.clear()
    }
    for (c in text) {
        if (isCjkChar(c)) {
            run.append(c)
        } else {
            flush()
        }
    }
    flush()
    return result.toList()
}

private fun isCjkChar(c: Char): Boolean {
    val code = c.code
    return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
}

private fun extractParameterSearchText(schema: InputSchema?): String {
    val obj = schema as? InputSchema.Obj ?: return ""
    if (obj.properties.isEmpty()) return ""
    return buildString {
        obj.properties.forEach { (key, value) ->
            append(key)
            append(' ')
            val desc = ((value as? JsonObject)?.get("description") as? JsonPrimitive)?.contentOrNull
            if (!desc.isNullOrBlank()) {
                append(desc.take(120))
                append(' ')
            }
        }
    }
}

private fun buildMergedTags(
    entry: CatalogToolEntry,
    localMetadata: McpToolLocalMetadata?,
): List<String> {
    val seen = HashSet<String>()
    val result = mutableListOf<String>()
    fun addAll(items: List<String>) {
        for (item in items) {
            val clean = item.trim()
            if (clean.isEmpty()) continue
            if (seen.add(clean.lowercase(Locale.ROOT))) {
                result += clean
            }
        }
    }
    addAll(localMetadata?.tags.orEmpty())
    addAll(entry.annotations?.tags.orEmpty())
    return result
}

private fun buildMergedDependencies(
    entry: CatalogToolEntry,
    localMetadata: McpToolLocalMetadata?,
): List<String> = mergeDependencyLists(
    localMetadata?.dependencies.orEmpty(),
    entry.annotations?.dependencies.orEmpty(),
)

/** 合并本地标注与服务端声明的依赖：本地在前，忽略大小写去重 */
internal fun mergeDependencyLists(local: List<String>, declared: List<String>): List<String> {
    val seen = HashSet<String>()
    val result = mutableListOf<String>()
    for (dep in local + declared) {
        val clean = dep.trim()
        if (clean.isNotEmpty() && seen.add(clean.lowercase(Locale.ROOT))) {
            result += clean
        }
    }
    return result
}

private fun resolveStaticSummary(
    entry: CatalogToolEntry,
    cleanedDescription: String,
): String {
    entry.annotations?.retrievalSummary?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    entry.annotations?.title?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    return extractFirstSentenceSummary(cleanedDescription)
}

internal fun extractFirstSentenceSummary(description: String): String {
    val firstLine = description.trim()
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        .orEmpty()
    if (firstLine.isEmpty()) return ""

    val sentenceEnd = firstLine.indexOfFirst { it == '。' || it == '！' || it == '？' }.let { cjkEnd ->
        val engEnd = firstLine.indexOf(". ")
        when {
            cjkEnd >= 0 && engEnd >= 0 -> minOf(cjkEnd + 1, engEnd + 1)
            cjkEnd >= 0 -> cjkEnd + 1
            engEnd >= 0 -> engEnd + 1
            else -> -1
        }
    }
    val candidate = if (sentenceEnd in 8..AUTO_SUMMARY_MAX_CHARS) {
        firstLine.substring(0, sentenceEnd).trim()
    } else {
        firstLine
    }
    return if (candidate.length > AUTO_SUMMARY_MAX_CHARS) {
        candidate.take(AUTO_SUMMARY_MAX_CHARS - 1).trimEnd() + "…"
    } else {
        candidate
    }
}

private fun sanitizeTags(rawTags: List<String>): List<String> {
    val seen = HashSet<String>()
    val out = mutableListOf<String>()
    for (raw in rawTags) {
        val clean = raw.trim().take(MAX_TAG_LENGTH)
        if (clean.length < 2) continue
        val lower = clean.lowercase(Locale.ROOT)
        if (lower in GENERIC_TAG_STOPWORDS) continue
        if (seen.add(lower)) {
            out += clean
            if (out.size >= MAX_LOCAL_TAGS) break
        }
    }
    return out
}

private fun sanitizeDependencies(rawDeps: List<String>): List<String> {
    val seen = HashSet<String>()
    val out = mutableListOf<String>()
    for (raw in rawDeps) {
        val clean = raw.trim()
        if (clean.isEmpty()) continue
        if (seen.add(clean.lowercase(Locale.ROOT))) {
            out += clean
            if (out.size >= MAX_DEPENDENCIES) break
        }
    }
    return out
}

internal fun resolveEntry(
    rawName: String,
    byName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
): CatalogToolEntry? {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return null
    byName[trimmed]?.let { return it }

    val sep = when {
        '/' in trimmed -> '/'
        '.' in trimmed -> '.'
        else -> null
    }
    if (sep != null) {
        val server = trimmed.substringBefore(sep)
        val short = trimmed.substringAfter(sep)
        byName["mcp__${server}__$short"]?.let { return it }
        val byServerShortIgnoreCase = catalog.filter {
            it.server != null &&
                it.server.equals(server, ignoreCase = true) &&
                it.shortName.equals(short, ignoreCase = true)
        }
        if (byServerShortIgnoreCase.size == 1) return byServerShortIgnoreCase.single()
    }

    val byFullNameIgnoreCase = catalog.filter { it.tool.name.equals(trimmed, ignoreCase = true) }
    if (byFullNameIgnoreCase.size == 1) return byFullNameIgnoreCase.single()

    val byShort = catalog.filter { it.shortName == trimmed }
    if (byShort.size == 1) return byShort.single()
    if (byShort.size > 1) return null

    val byShortIgnoreCase = catalog.filter { it.shortName.equals(trimmed, ignoreCase = true) }
    if (byShortIgnoreCase.size == 1) return byShortIgnoreCase.single()

    return null
}

internal fun resolveEntryWithCaseInsensitive(
    rawName: String,
    byName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
): CatalogToolEntry? {
    resolveEntry(rawName, byName, catalog)?.let { return it }
    // 多个服务器有同名工具时不猜，交给调用方报 ambiguous，让模型用完整名称
    val trimmed = rawName.trim()
    return catalog.filter {
        it.tool.name.equals(trimmed, ignoreCase = true) ||
            it.shortName.equals(trimmed, ignoreCase = true)
    }.singleOrNull()
}

/** 短名在多个服务器上重名时的全部候选完整名称；不重名时为空 */
internal fun ambiguousToolCandidates(rawName: String, catalog: List<CatalogToolEntry>): List<String> {
    val trimmed = rawName.trim()
    val matches = catalog.filter { it.shortName.equals(trimmed, ignoreCase = true) }
    return if (matches.size > 1) matches.map { it.tool.name }.sorted() else emptyList()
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

private fun coerceCallsArray(element: JsonElement): JsonArray? = when (element) {
    is JsonArray -> element
    is JsonPrimitive -> {
        val content = element.contentOrNull?.trim().orEmpty()
        if (content.startsWith("[") && content.endsWith("]")) {
            runCatching { JsonInstant.parseToJsonElement(content) as? JsonArray }.getOrNull()
        } else {
            null
        }
    }
    else -> null
}

private fun tryParseJsonObjectOrArray(raw: String): JsonElement? {
    val trimmed = raw.trim()
    if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) &&
        !(trimmed.startsWith("[") && trimmed.endsWith("]"))
    ) {
        return null
    }
    val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
    return if (parsed is JsonObject || parsed is JsonArray) parsed else null
}

private fun parseStringList(element: JsonElement?): List<String> = when (element) {
    is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
    is JsonPrimitive -> {
        val trimmed = element.contentOrNull?.trim().orEmpty()
        when {
            trimmed.isEmpty() -> emptyList()
            trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) as? JsonArray }.getOrNull()
                parsed?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                    ?: listOf(trimmed)
            }
            else -> listOf(trimmed)
        }
    }
    else -> emptyList()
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

private fun buildUnknownToolError(name: String, candidates: IndexedCatalog): String {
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

private fun tokenize(text: String): List<String> {
    val rawParts = text.split(Regex("[\\s,./:;_\\-，。、；：！？()（）\\[\\]【】]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val tokens = LinkedHashSet<String>()
    for (part in rawParts) {
        val lower = part.lowercase(Locale.ROOT)
        tokens += lower
        val camelParts = part.split(Regex("(?<=[a-z])(?=[A-Z])"))
            .map { it.lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }
        if (camelParts.size > 1) {
            tokens.addAll(camelParts)
        }
    }
    return tokens.toList()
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
