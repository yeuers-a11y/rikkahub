package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.McpToolLocalMetadata
import java.util.Locale

private const val MAX_DEPENDENCY_BFS_DEPTH = 2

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

internal fun extractNameWords(shortName: String): List<String> {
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
    queryOnlyDeferred: Boolean = false,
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
    queryOnlyDeferred = queryOnlyDeferred,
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
    queryOnlyDeferred: Boolean = false,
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
    val queryCandidates = if (queryOnlyDeferred) {
        filteredIndexed.filter { it.entry.deferred }
    } else {
        filteredIndexed
    }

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
                    "ambiguous: ${ambiguous.joinToString(", ")}; use full name"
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
                unmatchedNames += UnmatchedToolName(name = normalizeDisplayedToolQuery(trimmed), reason = reason)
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

        val scored = queryCandidates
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
        queryCandidates
            .asSequence()
            .map { it.entry }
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

internal fun extractAutoAliasTags(query: String): List<String> {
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

internal fun extractParameterSearchText(schema: InputSchema?): String {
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

internal fun buildMergedTags(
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

internal fun buildMergedDependencies(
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

internal fun resolveStaticSummary(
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

internal fun sanitizeTags(rawTags: List<String>): List<String> {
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

internal fun sanitizeDependencies(rawDeps: List<String>): List<String> {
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
