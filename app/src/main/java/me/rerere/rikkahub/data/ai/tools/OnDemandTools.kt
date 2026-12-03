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
)

private val READ_ONLY_PREFIXES = setOf(
    "get", "list", "search", "find", "query", "read", "fetch", "describe", "inspect",
    "count", "check", "preview", "export", "calc", "calculate", "analyze", "analyse",
    "summarize", "summarise", "ledger", "trial", "balance", "view", "show", "lookup",
    "resolve", "stat", "stats", "status", "health", "ping", "verify", "validate",
    "ocr", "extract", "parse", "scrape", "crawl", "recall", "browse", "diff",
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
        fun parse(
            raw: String?,
            hasExplicitNames: Boolean
        ): SearchDetailMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "full", "schema", "detailed" -> FULL
            "summary", "brief", "compact" -> SUMMARY
            else -> if (hasExplicitNames) FULL else SUMMARY
        }
    }
}

/**
 * 供按需加载（[SEARCH_TOOLS_NAME] / [CALL_TOOL_NAME] / [ANNOTATE_TOOL_NAME]）与代码模式共用的工具目录条目。
 *
 * @property server MCP 工具对应的服务名；内置/本地工具为 null
 * @property serverId MCP 工具所属服务器 ID（用于全局持久化工具元数据）；内置工具为 null
 * @property shortName MCP 工具的原始短名（如 `list_issues`）；内置工具与 [Tool.name] 相同
 * @property deferred 是否从请求的顶层 `tools` 列表中延迟隐藏（需经 `call_tool` 或 `code_execute` 调用）
 * @property annotations MCP 服务端同步下来的注解及扩展元信息
 * @property initialMetadata 持久化存储中的助手本地检索元数据快照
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

internal data class SearchCatalogResult(
    val entries: List<CatalogToolEntry>,
    val totalMatched: Int,
    val serverInstructions: Map<String, String>,
)

/**
 * 构建「按需加载工具」固定元工具组（`search_tools` + `call_tool` + `annotate_tool`）。
 *
 * 特点：
 * - 不在对话中途动态改动请求的 `tools` 数组与系统提示词前缀，100% 保持各模型提供商的 Prompt Cache。
 * - `search_tools` 默认在关键词检索时走轻量摘要模式并放宽 limit，点名 `names` 时返回完整 schema；
 *   自动剥离同 server 重复样板尾段并在顶层去重返回，支持 `servers` / `read_only` 过滤与中文无空格匹配。
 * - `annotate_tool` 完全免审批，允许助手在探索后为工具沉淀别名标签、短摘要、依赖链与注意笔记，
 *   当轮立即生效并全局持久化。
 * - `call_tool` 的 `needsApproval` 动态委托给目标工具，并在参数错误时附带最短可用示例、对 `artifact` 补充可读有效期。
 */
internal fun createOnDemandTools(
    catalog: List<CatalogToolEntry>,
    codeModeEnabled: Boolean,
    onUpdateToolMetadata: (suspend (serverId: Uuid, toolName: String, metadata: McpToolLocalMetadata?) -> Unit)? = null,
): List<Tool> {
    val deferredEntries = catalog.filter { it.deferred }
    if (deferredEntries.isEmpty()) return emptyList()

    val byName = catalog.associateBy { it.tool.name }
    val deferredByName = deferredEntries.associateBy { it.tool.name }
    val cleanedCatalog = extractServerSharedBoilerplate(catalog)
    val liveMetadata = ConcurrentHashMap<String, McpToolLocalMetadata>().apply {
        catalog.forEach { entry ->
            entry.initialMetadata?.takeUnless { it.isEmpty() }?.let { put(entry.tool.name, it) }
        }
    }

    return listOf(
        buildSearchToolsTool(
            catalog = catalog,
            deferredEntries = deferredEntries,
            cleanedCatalog = cleanedCatalog,
            liveMetadata = liveMetadata,
            codeModeEnabled = codeModeEnabled,
        ),
        buildCallToolTool(
            byName = byName,
            deferredByName = deferredByName,
            catalog = catalog,
            codeModeEnabled = codeModeEnabled,
        ),
        buildAnnotateTool(
            byName = byName,
            catalog = catalog,
            liveMetadata = liveMetadata,
            onUpdateToolMetadata = onUpdateToolMetadata,
        ),
    )
}

private fun buildSearchToolsTool(
    catalog: List<CatalogToolEntry>,
    deferredEntries: List<CatalogToolEntry>,
    cleanedCatalog: CleanedCatalogDescription,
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
            Supports `servers` filtering, `read_only` filtering, and `detail` ("summary" or "full").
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
                            "When true, exclude mutating/destructive tools and tools requiring approval"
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
                catalog = catalog,
                query = query,
                names = names,
                limit = limit,
                servers = servers,
                readOnly = readOnly,
                cleanedCatalog = cleanedCatalog,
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
                if (detail == SearchDetailMode.FULL && searchResult.serverInstructions.isNotEmpty()) {
                    put("serverInstructions", buildJsonObject {
                        searchResult.serverInstructions.forEach { (server, text) ->
                            put(server, text)
                        }
                    })
                }
                put("tools", buildJsonArray {
                    matched.forEach { entry ->
                        add(
                            entry.toResultJson(
                                detail = detail,
                                cleanedDescription = cleanedCatalog.cleanedDescriptions[entry.tool.name]
                                    ?: entry.tool.description,
                                localMetadata = liveMetadata[entry.tool.name],
                            )
                        )
                    }
                })
                if (matched.isEmpty() && query.isNotBlank()) {
                    put(
                        "hint",
                        "No tools matched '$query'. Try English/broader keywords, check <available_mcp_tools> and fetch with `names`, then save aliases via `$ANNOTATE_TOOL_NAME` for future queries."
                    )
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
}

private fun buildCallToolTool(
    byName: Map<String, CatalogToolEntry>,
    deferredByName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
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

        val missingRequired = findMissingRequiredParameters(entry.tool.parameters(), args)
        if (missingRequired.isNotEmpty()) {
            error(formatParameterExampleHint(entry.tool, missingRequired))
        }

        val rawOutput = try {
            entry.tool.execute(args)
        } catch (e: ToolExecutionException) {
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
            val hintedMsg = appendParameterHintIfApplicable(entry.tool, rawMsg)
            throw ToolExecutionException(
                message = hintedMsg,
                code = e.code,
                payload = if (hintedMsg == rawMsg) e.payload else null,
                cause = e,
            )
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            val msg = e.message ?: "Tool execution cancelled or timed out"
            error(appendParameterHintIfApplicable(entry.tool, msg))
        } catch (e: Throwable) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            error(appendParameterHintIfApplicable(entry.tool, msg))
        }

        augmentToolOutputWithHints(
            tool = entry.tool,
            parts = rawOutput,
            codeModeEnabled = codeModeEnabled,
        )
    },
)

private fun buildAnnotateTool(
    byName: Map<String, CatalogToolEntry>,
    catalog: List<CatalogToolEntry>,
    liveMetadata: ConcurrentHashMap<String, McpToolLocalMetadata>,
    onUpdateToolMetadata: (suspend (serverId: Uuid, toolName: String, metadata: McpToolLocalMetadata?) -> Unit)?,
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
        val entry = resolveEntry(rawName, byName, catalog)
            ?: error(buildUnknownToolError(rawName, catalog.filter { it.deferred }))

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

        val persisted = if (entry.serverId != null && onUpdateToolMetadata != null) {
            onUpdateToolMetadata(entry.serverId, entry.shortName, next.takeUnless { it.isEmpty() })
            true
        } else {
            false
        }

        val response = buildJsonObject {
            put("ok", true)
            put("tool", entry.tool.name)
            entry.server?.let { put("server", it) }
            put("persisted", persisted)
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
 * 不参与检索打分，只在完整模式返回时按 server 附带一次，既防语义稀释又避免上下文膨胀。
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

        // 1. 检测公共尾部段落（先按换行分块，若未命中则按句末标点分块）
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

        // 2. 检测公共头部段落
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
    // 策略 1：按行边界逐层向上/向下累加，找满足频次阈值的最长公共行块
    val lineLists = descriptions.map { text ->
        text.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    findLongestSharedUnitSequence(lineLists, minCount, fromEnd, separator = "\n")
        ?.takeIf { it.length >= MIN_BOILERPLATE_CHARS }
        ?.let { return it }

    // 策略 2：按段落/句子边界切分（覆盖单行拼接的重复尾段，如 "xxx。回答要求：……"）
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
        // 防止把几乎完全相同的整个短描述全部剥空：至少保证有工具在剥离后仍有实质内容
        val remainingNonEmpty = unitLists.count { units ->
            units.size > k && units.joinToString(separator).trim().length > winner.length + 10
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
        // 兼容行级标准化差异（如多空行）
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

internal fun classifyToolAccess(entry: CatalogToolEntry): ToolAccessKind {
    val requiresApproval = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    val ann = entry.annotations
    if (ann?.destructiveHint == true) return ToolAccessKind.DESTRUCTIVE
    if (ann?.readOnlyHint == true && !requiresApproval) return ToolAccessKind.READ_ONLY
    if (ann?.readOnlyHint == false) return ToolAccessKind.MUTATING
    if (requiresApproval) return ToolAccessKind.MUTATING

    val firstWord = extractFirstWord(entry.shortName)
    if (firstWord in MUTATING_PREFIXES) return ToolAccessKind.MUTATING
    if (firstWord in READ_ONLY_PREFIXES) return ToolAccessKind.READ_ONLY
    return ToolAccessKind.UNKNOWN
}

private fun extractFirstWord(shortName: String): String {
    val trimmed = shortName.trim()
    if (trimmed.isEmpty()) return ""
    val byDelim = trimmed.split(Regex("[_\\-./\\s]+")).firstOrNull().orEmpty()
    // 拆分 camelCase 首词，例如 createIssue -> create
    val sb = StringBuilder()
    for (i in byDelim.indices) {
        val c = byDelim[i]
        if (i > 0 && c.isUpperCase() && byDelim[i - 1].isLowerCase()) break
        sb.append(c.lowercaseChar())
    }
    return sb.toString()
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
): SearchCatalogResult {
    val serverFilter = servers.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    val filteredCatalog = catalog.filter { entry ->
        if (serverFilter.isNotEmpty()) {
            val srv = entry.server?.lowercase(Locale.ROOT)
            if (srv == null || srv !in serverFilter) return@filter false
        }
        if (readOnly) {
            val access = classifyToolAccess(entry)
            if (access == ToolAccessKind.MUTATING || access == ToolAccessKind.DESTRUCTIVE) {
                return@filter false
            }
            val requiresApproval = runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
            if (requiresApproval) return@filter false
        }
        true
    }

    val allMatched = LinkedHashMap<String, CatalogToolEntry>()

    // 1. 精确名称查询优先
    if (names.isNotEmpty()) {
        val byName = filteredCatalog.associateBy { it.tool.name }
        for (raw in names) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val resolved = resolveEntry(trimmed, byName, filteredCatalog)
            if (resolved != null) {
                allMatched[resolved.tool.name] = resolved
            } else {
                filteredCatalog.firstOrNull {
                    it.tool.name.equals(trimmed, ignoreCase = true) ||
                        it.shortName.equals(trimmed, ignoreCase = true)
                }?.let { allMatched[it.tool.name] = it }
            }
        }
    }

    // 2. 关键词检索（先完整打分统计 totalMatched，再按 limit 截断）
    if (query.isNotBlank()) {
        val rawLower = query.lowercase(Locale.ROOT)
        val tokens = tokenize(query)
        val expandedTokens = expandCrossLingualTokens(rawLower, tokens)
        val cjkBigrams = extractCjkBigrams(rawLower)

        val scored = filteredCatalog
            .asSequence()
            .filter { it.tool.name !in allMatched }
            .mapNotNull { entry ->
                val score = scoreEntry(
                    entry = entry,
                    rawQuery = rawLower,
                    tokens = tokens,
                    expandedTokens = expandedTokens,
                    cjkBigrams = cjkBigrams,
                    cleanedDescription = cleanedCatalog.cleanedDescriptions[entry.tool.name] ?: entry.tool.description,
                    localMetadata = liveMetadata[entry.tool.name] ?: entry.initialMetadata,
                )
                if (score > 0) entry to score else null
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
        val instruction = cleanedCatalog.serverInstructions[server] ?: return@forEach
        relevantInstructions.putIfAbsent(server, instruction)
    }

    return SearchCatalogResult(
        entries = limitedEntries,
        totalMatched = totalMatched,
        serverInstructions = relevantInstructions,
    )
}

private fun scoreEntry(
    entry: CatalogToolEntry,
    rawQuery: String,
    tokens: List<String>,
    expandedTokens: List<String>,
    cjkBigrams: List<String>,
    cleanedDescription: String,
    localMetadata: McpToolLocalMetadata?,
): Int {
    val fullName = entry.tool.name.lowercase(Locale.ROOT)
    val shortName = entry.shortName.lowercase(Locale.ROOT)
    val server = entry.server?.lowercase(Locale.ROOT).orEmpty()
    val description = cleanedDescription.lowercase(Locale.ROOT)
    val mergedTags = buildMergedTags(entry, localMetadata).map { it.lowercase(Locale.ROOT) }
    val summary = resolveToolSummary(entry, cleanedDescription, localMetadata).lowercase(Locale.ROOT)
    val note = localMetadata?.note?.lowercase(Locale.ROOT).orEmpty()
    val depsText = buildMergedDependencies(entry, localMetadata).joinToString(" ").lowercase(Locale.ROOT)
    val paramText = extractParameterSearchText(entry.tool.parameters()).lowercase(Locale.ROOT)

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
        // 标签别名高权重 + 双向匹配（覆盖无空格中文查询如 "识别发票" 命中标签 ["识别", "发票"]）
        val tagHitCount = mergedTags.count { tag ->
            tag == token || tag.contains(token) || (tag.length >= 2 && token.contains(tag))
        }
        if (tagHitCount > 0) {
            score += if (mergedTags.any { it == token }) 35 else minOf(tagHitCount * 18, 36)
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
    // 略微偏向延迟加载的 MCP 工具，避免内置工具挤占结果
    if (score > 0 && entry.deferred) {
        score += 2
    }
    return score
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

private fun resolveToolSummary(
    entry: CatalogToolEntry,
    cleanedDescription: String,
    localMetadata: McpToolLocalMetadata?,
): String {
    localMetadata?.summary?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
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
        // 大小写不敏感匹配 server/tool
        catalog.firstOrNull {
            it.server != null &&
                it.server.equals(server, ignoreCase = true) &&
                it.shortName.equals(short, ignoreCase = true)
        }?.let { return it }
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

private fun CatalogToolEntry.toResultJson(
    detail: SearchDetailMode,
    cleanedDescription: String,
    localMetadata: McpToolLocalMetadata?,
): JsonObject = buildJsonObject {
    put("name", tool.name)
    server?.let { put("server", it) }
    put("shortName", shortName)
    put("deferred", deferred)

    val requiresApproval = runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    if (requiresApproval) put("requiresApproval", true)

    when (classifyToolAccess(this@toResultJson)) {
        ToolAccessKind.READ_ONLY -> put("readOnly", true)
        ToolAccessKind.MUTATING -> put("mutating", true)
        ToolAccessKind.DESTRUCTIVE -> {
            put("mutating", true)
            put("destructive", true)
        }
        ToolAccessKind.UNKNOWN -> Unit
    }

    val summary = resolveToolSummary(this@toResultJson, cleanedDescription, localMetadata)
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

private fun buildUnknownToolError(name: String, candidates: List<CatalogToolEntry>): String {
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
        // 拆分 camelCase 子词，例如 listBooks -> list, books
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
