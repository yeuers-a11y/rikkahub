package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import kotlin.uuid.Uuid

const val SEARCH_TOOLS_NAME = "search_tools"
const val CALL_TOOL_NAME = "call_tool"
const val ANNOTATE_TOOL_NAME = "annotate_tool"

private const val DEFAULT_SUMMARY_LIMIT = 20
private const val MAX_SUMMARY_LIMIT = 50
private const val DEFAULT_FULL_LIMIT = 10
private const val MAX_FULL_LIMIT = 25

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
    "mkdir", "rmdir", "chmod", "chown",
)

private val READ_ONLY_PREFIXES = setOf(
    "get", "list", "search", "find", "query", "read", "fetch", "describe", "inspect",
    "count", "check", "preview", "export", "calc", "calculate", "analyze", "analyse",
    "summarize", "summarise", "ledger", "trial", "balance", "view", "show", "lookup",
    "resolve", "stat", "stats", "status", "health", "ping", "verify", "validate",
    "ocr", "paddleocr", "extract", "parse", "scrape", "crawl", "recall", "browse",
    "diff", "audit",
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
)

/**
 * 极精简的高置信度中文业务/技术词 -> 英文检索扩展词典，用于在助手尚未手动贴标签前兜底跨语言召回。
 */
private val CJK_CROSS_LINGUAL_SYNONYMS: List<Pair<String, List<String>>> = listOf(
    "扫描件" to listOf("ocr", "paddleocr", "image", "scan", "document"),
    "扫描" to listOf("ocr", "paddleocr", "scan", "image"),
    "识别" to listOf("ocr", "paddleocr", "recognize", "extract", "parse"),
    "图片" to listOf("image", "ocr", "paddleocr", "vision", "photo"),
    "文字" to listOf("ocr", "text", "extract"),
    "表格" to listOf("table", "ocr", "sheet", "excel", "csv"),
    "发票" to listOf("invoice", "ocr", "receipt", "bill", "tax"),
    "凭证" to listOf("voucher", "journal", "entry", "accounting"),
    "记账" to listOf("voucher", "post", "book", "journal", "accounting"),
    "分录" to listOf("entry", "entries", "voucher", "journal"),
    "账套" to listOf("book", "books", "ledger"),
    "账簿" to listOf("ledger", "book"),
    "科目" to listOf("account", "subject", "ledger", "balance"),
    "余额" to listOf("balance", "ledger", "trial"),
    "试算" to listOf("trial", "balance", "ledger"),
    "银行" to listOf("bank", "fund", "cash", "statement"),
    "流水" to listOf("fund", "line", "statement", "transaction", "flow", "bank"),
    "资金" to listOf("fund", "cash", "bank", "line"),
    "期间" to listOf("period", "periods", "fiscal"),
    "结账" to listOf("close", "period", "closing", "settle"),
    "锁定" to listOf("lock", "period", "freeze"),
    "对账" to listOf("reconcile", "match", "link", "statement", "bank"),
    "网页" to listOf("web", "scrape", "crawl", "url", "page", "firecrawl"),
    "抓取" to listOf("scrape", "crawl", "fetch", "firecrawl"),
    "爬虫" to listOf("crawl", "scrape", "firecrawl"),
    "搜索" to listOf("search", "find", "query"),
    "查找" to listOf("search", "find", "query", "list"),
    "记忆" to listOf("memory", "remember", "recall"),
    "文档" to listOf("doc", "docs", "document", "file", "pdf"),
    "知识库" to listOf("knowledge", "wiki", "docs", "doc"),
)

internal enum class ToolAccessKind {
    READ_ONLY,
    MUTATING,
    DESTRUCTIVE,
    UNKNOWN,
}

internal enum class SearchDetailMode(val wireName: String) {
    SUMMARY("summary"),
    FULL("full"),
    ;

    companion object {
        fun parse(raw: String?, hasExplicitNames: Boolean): SearchDetailMode =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "full", "schema", "detailed" -> FULL
                "summary", "brief", "compact" -> SUMMARY
                else -> if (hasExplicitNames) FULL else SUMMARY
            }
    }
}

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
)

/**
 * 预计算并缓存静态检索字段，避免每次 `search_tools` 或报错建议时重复执行样板剥离、大小写归一化与参数文本提取。
 */
internal class IndexedCatalog(
    val catalog: List<CatalogToolEntry>,
    val cleanedCatalog: CleanedCatalogDescription = extractServerSharedBoilerplate(catalog),
) {
    internal data class IndexedEntry(
        val entry: CatalogToolEntry,
        val fullNameLower: String,
        val shortNameLower: String,
        val serverLower: String,
        val cleanedDescription: String,
        val cleanedDescriptionLower: String,
        val paramSearchTextLower: String,
        val accessKind: ToolAccessKind,
        val requiresApproval: Boolean,
        val defaultSummary: String,
    )

    val byName: Map<String, CatalogToolEntry> = catalog.associateBy { it.tool.name }
    val indexedEntries: List<IndexedEntry> = catalog.map { entry ->
        val cleaned = cleanedCatalog.cleanedDescriptions[entry.tool.name] ?: entry.tool.description
        val requiresApproval = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
        IndexedEntry(
            entry = entry,
            fullNameLower = entry.tool.name.lowercase(Locale.ROOT),
            shortNameLower = entry.shortName.lowercase(Locale.ROOT),
            serverLower = entry.server?.lowercase(Locale.ROOT).orEmpty(),
            cleanedDescription = cleaned,
            cleanedDescriptionLower = cleaned.lowercase(Locale.ROOT),
            paramSearchTextLower = extractParameterSearchText(entry.tool.parameters()).lowercase(Locale.ROOT),
            accessKind = classifyToolAccess(entry, requiresApproval),
            requiresApproval = requiresApproval,
            defaultSummary = resolveStaticSummary(entry, cleaned),
        )
    }
    val indexedByName: Map<String, IndexedEntry> = indexedEntries.associateBy { it.entry.tool.name }
}

/**
 * 构建「按需加载工具」固定元工具组（`search_tools` + `call_tool` + `annotate_tool`）。
 *
 * 特点：
 * - 不在对话中途动态改动请求的 `tools` 数组与系统提示词前缀，100% 保持各模型提供商的 Prompt Cache。
 * - `search_tools` 默认在关键词检索时走轻量摘要模式并放宽 limit，点名 `names` 时返回完整 schema；
 *   自动剥离同 server 重复样板尾段并在 `summary`/`full` 两种模式下均于顶层去重返回 `serverInstructions`。
 * - `read_only=true` 采用 fail-closed 过滤，仅保留明确判定为只读且无需审批的工具。
 * - `annotate_tool` 免审批，允许助手在探索后为工具沉淀别名标签、短摘要、依赖链与注意笔记，
 *   当轮立即生效并全局持久化，`persisted` 严格反映实际落盘结果。
 * - `call_tool` 的 `needsApproval` 动态委托给目标工具，保留非参数异常原始类型与堆栈，仅在参数错误时附带最短示例。
 */
internal fun createOnDemandTools(
    catalog: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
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

    val indexedCatalog = IndexedCatalog(catalog)
    val deferredIndexed = IndexedCatalog(
        catalog = deferredEntries,
        cleanedCatalog = indexedCatalog.cleanedCatalog,
    )
    val liveMetadata = ConcurrentHashMap<String, McpToolLocalMetadata>().apply {
        catalog.forEach { entry ->
            entry.initialMetadata?.takeUnless { it.isEmpty() }?.let { put(entry.tool.name, it) }
        }
    }

    return listOf(
        buildSearchToolsTool(
            indexedCatalog = indexedCatalog,
            deferredEntries = deferredEntries,
            liveMetadata = liveMetadata,
            codeModeEnabled = codeModeEnabled,
        ),
        buildCallToolTool(
            indexedCatalog = indexedCatalog,
            deferredIndexed = deferredIndexed,
            codeModeEnabled = codeModeEnabled,
        ),
        buildAnnotateTool(
            indexedCatalog = indexedCatalog,
            deferredIndexed = deferredIndexed,
            liveMetadata = liveMetadata,
            onUpdateToolMetadata = onUpdateToolMetadata,
        ),
    )
}

private fun buildSearchToolsTool(
    indexedCatalog: IndexedCatalog,
    deferredEntries: List<CatalogToolEntry>,
    liveMetadata: Map<String, McpToolLocalMetadata>,
    codeModeEnabled: Boolean,
): Tool {
    val catalogPrompt = buildDeferredCatalogPrompt(deferredEntries, codeModeEnabled)
    return Tool(
        name = SEARCH_TOOLS_NAME,
        description = """
            Search available deferred tools or fetch their full parameter schemas before calling them.
            Prefer `names` for exact schema lookup (returns full schemas by default) when you already know tool names from the catalog.
            Use `query` for keyword search across names, servers, aliases/tags, descriptions, and parameter names (returns lightweight summaries by default so you can inspect more matches cheaply).
            Supports `servers` filtering, strict `read_only` filtering (fail-closed: excludes mutating, destructive, approval-required, and unclassified tools), and `detail` ("summary" or "full").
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
                            "Optional list of exact tool names to fetch full schemas for (e.g. [\"mcp__github__list_issues\"])"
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
                            add(JsonPrimitive("full"))
                        })
                        put(
                            "description",
                            "Response detail level: 'summary' (default for query/browse, compact summaries) or 'full' (default for names, includes full descriptions & parameter schemas)"
                        )
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of tools to return. Summary mode defaults to $DEFAULT_SUMMARY_LIMIT (max $MAX_SUMMARY_LIMIT); full mode defaults to $DEFAULT_FULL_LIMIT (max $MAX_FULL_LIMIT)."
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
            val servers = parseStringList(obj["servers"])
            val readOnly = obj["read_only"]?.jsonPrimitive?.booleanOrNull
                ?: obj["readOnly"]?.jsonPrimitive?.booleanOrNull
                ?: false
            val detail = SearchDetailMode.parse(
                raw = obj["detail"]?.jsonPrimitive?.contentOrNull,
                hasExplicitNames = names.isNotEmpty(),
            )
            val defaultLimit = if (detail == SearchDetailMode.SUMMARY) DEFAULT_SUMMARY_LIMIT else DEFAULT_FULL_LIMIT
            val maxLimit = if (detail == SearchDetailMode.SUMMARY) MAX_SUMMARY_LIMIT else MAX_FULL_LIMIT
            val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: defaultLimit).coerceIn(1, maxLimit)

            val searchResult = searchCatalog(
                indexedCatalog = indexedCatalog,
                query = query,
                names = names,
                limit = limit,
                servers = servers,
                readOnly = readOnly,
                liveMetadata = liveMetadata,
            )
            val matched = searchResult.entries
            val moreAvailable = searchResult.totalMatched > matched.size

            val payload = buildJsonObject {
                put("totalDeferred", deferredEntries.size)
                put("matchedTotal", searchResult.totalMatched)
                put("returned", matched.size)
                put("matchedCount", matched.size)
                put("moreAvailable", moreAvailable)
                put("detail", detail.wireName)
                // 无论是 summary 还是 full 模式，均按 server 去重保留被剥离的公共指令，避免丢失回答规范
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
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
}

private fun buildCallToolTool(
    indexedCatalog: IndexedCatalog,
    deferredIndexed: IndexedCatalog,
    codeModeEnabled: Boolean,
): Tool = Tool(
    name = CALL_TOOL_NAME,
    description = """
        Invoke a deferred tool by its exact full name (e.g. `mcp__<server>__<tool>`).
        Always inspect the tool's full parameter schema with `search_tools` (using `names`) first if you are unsure of its arguments.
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
        val entry = rawName?.let { resolveEntry(it, indexedCatalog.byName, indexedCatalog.catalog) }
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
        val entry = resolveEntry(rawName, indexedCatalog.byName, indexedCatalog.catalog)
            ?: error(buildUnknownToolError(rawName, deferredIndexed))
        val args = obj["arguments"]?.let(::coerceArgumentsObject) ?: JsonObject(emptyMap())

        val missingRequired = findMissingRequiredParameters(entry.tool.parameters(), args)
        if (missingRequired.isNotEmpty()) {
            throw ToolExecutionException(
                message = formatParameterExampleHint(entry.tool, missingRequired),
                code = "invalid_arguments",
            )
        }

        val rawOutput = try {
            entry.tool.execute(args)
        } catch (e: ToolExecutionException) {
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
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution cancelled or timed out"
            throw ToolExecutionException(
                message = appendParameterHintIfApplicable(entry.tool, msg),
                code = "timeout",
                cause = e,
            )
        } catch (e: Exception) {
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

        augmentToolOutputWithHints(
            tool = entry.tool,
            parts = rawOutput,
            codeModeEnabled = codeModeEnabled,
        )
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
        val obj = input.jsonObject
        val rawName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()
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
            obj["summary"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_SUMMARY_LENGTH)
        } else {
            current.summary
        }

        val updatedNote = if ("note" in obj) {
            obj["note"]?.jsonPrimitive?.contentOrNull?.trim()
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
            "- Prefer `$SEARCH_TOOLS_NAME` with `names` when you already see the target tool names below (fetches full schemas in one call, including prerequisite chains)."
        )
        appendLine(
            "- Use `$SEARCH_TOOLS_NAME` with `query` (plus optional `servers` / `read_only`) to browse lightweight summaries first, then fetch full schemas via `names` before calling."
        )
        appendLine("- Use `$CALL_TOOL_NAME` to execute a single tool or any tool that requires user approval.")
        appendLine(
            "- If a domain/Chinese query missed a tool you later locate, or you learn a tool's concise summary / prerequisite dependencies, call `$ANNOTATE_TOOL_NAME` (no approval needed) to save distinctive alias tags/notes for future searches."
        )
        if (codeModeEnabled) {
            appendLine(
                "- For multi-step workflows, loops, batch calls, or filtering large outputs (including fetching truncated `artifact.url` data via `load_artifact(...)`), prefer `$CODE_EXECUTE_TOOL_NAME`."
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
): SearchCatalogResult = searchCatalog(
    indexedCatalog = IndexedCatalog(catalog, cleanedCatalog),
    query = query,
    names = names,
    limit = limit,
    servers = servers,
    readOnly = readOnly,
    liveMetadata = liveMetadata,
)

internal fun searchCatalog(
    indexedCatalog: IndexedCatalog,
    query: String,
    names: List<String>,
    limit: Int,
    servers: List<String> = emptyList(),
    readOnly: Boolean = false,
    liveMetadata: Map<String, McpToolLocalMetadata> = emptyMap(),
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
                val reason = if (unfiltered == null) {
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
        val tokens = tokenize(query)
        val expandedTokens = expandCrossLingualTokens(rawLower, tokens)
        val cjkBigrams = extractCjkBigrams(rawLower)

        val scored = filteredIndexed
            .asSequence()
            .filter { it.entry.tool.name !in allMatched }
            .mapNotNull { indexed ->
                val score = scoreEntry(
                    indexed = indexed,
                    rawQuery = rawLower,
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
    val limitedEntries = allMatched.values.take(limit)
    val relevantInstructions = LinkedHashMap<String, String>()
    limitedEntries.forEach { entry ->
        val server = entry.server ?: return@forEach
        val instruction = indexedCatalog.cleanedCatalog.serverInstructions[server] ?: return@forEach
        relevantInstructions.putIfAbsent(server, instruction)
    }

    return SearchCatalogResult(
        entries = limitedEntries,
        totalMatched = totalMatched,
        serverInstructions = relevantInstructions,
        unmatchedNames = unmatchedNames,
    )
}

private fun scoreEntry(
    indexed: IndexedCatalog.IndexedEntry,
    rawQuery: String,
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
            if (description.contains(syn) || paramText.contains(syn)) {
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

    // 正向包含：tag 包含 token
    if (tokenHasCjk) {
        if (token.length >= 2 && tag.contains(token)) return true
    } else if (token.length >= 3 && tag.contains(token)) {
        return true
    } else if (token.length >= 2 && token in extractNameWords(tag)) {
        return true
    }

    // 反向包含：无空格查询包含短标签（如 "提取报销单内容" 包含标签 "报销单"）
    if (tagHasCjk) {
        if (tag.length >= 2 && token.contains(tag)) return true
    } else if (tag.length >= 3 && token.contains(tag)) {
        return true
    }
    return false
}

private fun expandCrossLingualTokens(rawQueryLower: String, baseTokens: List<String>): List<String> {
    val existing = baseTokens.toHashSet()
    val expanded = LinkedHashSet<String>()
    for ((cjkTerm, englishSynonyms) in CJK_CROSS_LINGUAL_SYNONYMS) {
        if (cjkTerm in rawQueryLower) {
            englishSynonyms.forEach { syn ->
                if (syn !in existing) expanded += syn
            }
        }
    }
    return expanded.toList()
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
            val desc = (value as? JsonObject)?.get("description")?.jsonPrimitive?.contentOrNull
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
): List<String> {
    val seen = HashSet<String>()
    val result = mutableListOf<String>()
    for (dep in localMetadata?.dependencies.orEmpty() + entry.annotations?.dependencies.orEmpty()) {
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

private fun resolveEntry(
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

private fun resolveEntryWithCaseInsensitive(
    rawName: String,
    byName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
): CatalogToolEntry? {
    resolveEntry(rawName, byName, catalog)?.let { return it }
    return catalog.firstOrNull {
        it.tool.name.equals(rawName, ignoreCase = true) ||
            it.shortName.equals(rawName, ignoreCase = true)
    }
}

private fun coerceArgumentsObject(element: JsonElement): JsonObject = when (element) {
    is JsonObject -> element
    is JsonPrimitive -> {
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

private fun CatalogToolEntry.toResultJson(
    detail: SearchDetailMode,
    indexed: IndexedCatalog.IndexedEntry?,
    localMetadata: McpToolLocalMetadata?,
): JsonObject = buildJsonObject {
    val cleanedDescription = indexed?.cleanedDescription ?: tool.description
    val requiresApproval = indexed?.requiresApproval
        ?: runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    val accessKind = indexed?.accessKind ?: classifyToolAccess(this@toResultJson, requiresApproval)

    put("name", tool.name)
    server?.let { put("server", it) }
    put("shortName", shortName)
    put("deferred", deferred)

    if (requiresApproval) put("requiresApproval", true)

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

    val schema = tool.parameters()
    if (detail == SearchDetailMode.SUMMARY) {
        val required = (schema as? InputSchema.Obj)?.required.orEmpty()
        if (required.isNotEmpty()) {
            put("requiredParams", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        }
    } else {
        if (cleanedDescription.isNotBlank()) put("description", cleanedDescription)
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

private fun buildUnknownToolError(name: String, candidates: IndexedCatalog): String {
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
