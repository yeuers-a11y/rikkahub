package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.utils.JsonInstant

/*
 * 大工具输出的索引与检索（思路来自 context-mode：完整输出进本地 FTS5 索引，只把相关部分放进上下文）。
 *
 * 本文件只放纯函数：切块、提取检索词、拼 FTS5 查询、截取片段、拼返回给模型的文本，方便 JVM 单测；
 * 存储在 ToolOutputIndexStore，工具定义在 ContextTools。
 */

/** 超过这个字符数的工具输出才进索引；可由下发配置 toolHarness.contextIndexThreshold 覆盖 */
internal const val DEFAULT_CONTEXT_INDEX_THRESHOLD = 16 * 1024
internal const val MIN_CONTEXT_INDEX_THRESHOLD = 2 * 1024
internal const val MAX_CONTEXT_INDEX_THRESHOLD = 256 * 1024

/** 单块上限：两块相关内容加大纲仍远小于默认阈值 */
internal const val CONTEXT_CHUNK_MAX_CHARS = 3_000

/** 一次最多索引这么多字符，防止异常巨大的输出写爆数据库 */
internal const val CONTEXT_INDEX_MAX_CHARS = 4_000_000

/** 替换文本里"最相关部分"的总预算 */
internal const val CONTEXT_RELEVANT_BUDGET_CHARS = 6_000

/** 大纲最多列多少行 */
private const val OUTLINE_MAX_LINES = 24
private const val CHUNK_TITLE_MAX_CHARS = 80
private const val JSON_SHAPE_MAX_CHARS = 1_500
private const val SNIPPET_MAX_CHARS = 800
private const val SNIPPET_LEAD_CHARS = 200
private const val MAX_QUERY_TERMS = 32

data class ToolOutputChunk(
    val index: Int,
    val title: String,
    val text: String,
)

/** 一份已索引的工具输出 */
data class ToolOutputSource(
    val id: String,
    val toolName: String,
    val label: String,
    val totalChars: Int,
    val chunkCount: Int,
    val createdAt: Long,
)

/** 检索命中的块，[text] 是整块原文 */
data class ToolOutputHit(
    val sourceId: String,
    val chunkIndex: Int,
    val title: String,
    val text: String,
)

/**
 * 检索条件：[terms] 是 [extractQueryTerms] 得到的检索词；
 * [matchAll] 为 true 时要求全部命中，否则任一命中即可，按 BM25 排序。
 */
data class ToolOutputQuery(
    val terms: List<String>,
    val matchAll: Boolean,
)

/** 已索引工具输出的存取接口；单测用内存实现替换 */
interface ToolOutputStore {
    /** 保存一份输出的全部块，返回来源 id */
    suspend fun index(
        conversationId: String,
        toolName: String,
        label: String,
        totalChars: Int,
        chunks: List<ToolOutputChunk>,
    ): String

    /** 按 BM25 排序检索，[sourceId] 为 null 时检索整个会话 */
    suspend fun search(
        conversationId: String,
        query: ToolOutputQuery,
        sourceId: String?,
        limit: Int,
    ): List<ToolOutputHit>

    /** 按块号读原文，块号越界时返回空 */
    suspend fun read(conversationId: String, sourceId: String, fromChunk: Int, count: Int): List<ToolOutputChunk>

    /** 会话里已索引的来源，新的在前 */
    suspend fun sources(conversationId: String): List<ToolOutputSource>

    suspend fun deleteConversation(conversationId: String)
}

// ---------------------------------------------------------------------------------------------
// 切块
// ---------------------------------------------------------------------------------------------

/**
 * 把工具输出切成不超过 [maxChars] 的块：
 * - 合法 JSON 按结构切，数组按连续元素分组、对象按连续键分组，标题是 JSONPath 风格的路径；
 * - 其他文本按 Markdown 标题分节，节内按行累积，单行超长时硬切。
 */
internal fun chunkToolOutput(text: String, maxChars: Int = CONTEXT_CHUNK_MAX_CHARS): List<ToolOutputChunk> {
    val json = parseJsonContainer(text)
    val raw = if (json != null) {
        buildList { chunkJson(json, "$", maxChars, this) }
    } else {
        chunkPlainText(text, maxChars)
    }
    return raw
        .filter { it.second.isNotBlank() }
        .mapIndexed { index, (title, body) -> ToolOutputChunk(index, title.take(CHUNK_TITLE_MAX_CHARS), body) }
}

internal fun parseJsonContainer(text: String): JsonElement? {
    val trimmed = text.trim()
    val looksLikeJson = (trimmed.startsWith("{") && trimmed.endsWith("}")) ||
        (trimmed.startsWith("[") && trimmed.endsWith("]"))
    if (!looksLikeJson) return null
    return runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        ?.takeIf { it is JsonObject || it is JsonArray }
}

private fun chunkJson(
    element: JsonElement,
    path: String,
    maxChars: Int,
    out: MutableList<Pair<String, String>>,
) {
    val encoded = element.toString()
    if (encoded.length <= maxChars) {
        out += path to encoded
        return
    }
    when (element) {
        is JsonArray -> {
            val group = mutableListOf<String>()
            var groupStart = 0
            var groupChars = 2
            fun flush(endExclusive: Int) {
                if (group.isEmpty()) return
                val title = if (endExclusive - groupStart == 1) "$path[$groupStart]" else "$path[$groupStart..${endExclusive - 1}]"
                out += title to group.joinToString(",", prefix = "[", postfix = "]")
                group.clear()
                groupChars = 2
            }
            element.forEachIndexed { i, item ->
                val itemText = item.toString()
                if (itemText.length + 2 > maxChars) {
                    flush(i)
                    chunkJson(item, "$path[$i]", maxChars, out)
                    groupStart = i + 1
                } else {
                    if (groupChars + itemText.length + 1 > maxChars) {
                        flush(i)
                        groupStart = i
                    }
                    group += itemText
                    groupChars += itemText.length + 1
                }
            }
            flush(element.size)
        }

        is JsonObject -> {
            val group = mutableListOf<Pair<String, String>>()
            var groupChars = 2
            fun flush() {
                if (group.isEmpty()) return
                val keys = group.map { it.first }
                val title = if (keys.size == 1) "$path.${keys.single()}" else "$path.{${keys.first()}..${keys.last()}}"
                out += title to group.joinToString(",", prefix = "{", postfix = "}") { (k, v) -> "${JsonPrimitive(k)}:$v" }
                group.clear()
                groupChars = 2
            }
            element.forEach { (key, value) ->
                val entryText = value.toString()
                val entryChars = key.length + entryText.length + 4
                if (entryChars + 2 > maxChars) {
                    flush()
                    chunkJson(value, "$path.$key", maxChars, out)
                } else {
                    if (groupChars + entryChars > maxChars) flush()
                    group += key to entryText
                    groupChars += entryChars
                }
            }
            flush()
        }

        is JsonPrimitive -> {
            val content = element.contentOrNull ?: encoded
            chunkPlainText(content, maxChars).forEach { (_, body) -> out += path to body }
        }
    }
}

private val MARKDOWN_HEADING = Regex("^#{1,6}\\s+(.+?)\\s*#*\\s*$")

private fun chunkPlainText(text: String, maxChars: Int): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    var heading: String? = null
    val buffer = StringBuilder()
    fun flush() {
        if (buffer.isBlank()) {
            buffer.setLength(0)
            return
        }
        val body = buffer.toString().trimEnd()
        val title = heading ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        out += title to body
        buffer.setLength(0)
    }
    text.lineSequence().forEach { line ->
        val match = MARKDOWN_HEADING.matchEntire(line)
        if (match != null) {
            flush()
            heading = match.groupValues[1]
        }
        if (line.length > maxChars) {
            flush()
            line.chunked(maxChars).forEach { piece ->
                buffer.append(piece)
                flush()
            }
            return@forEach
        }
        if (buffer.isNotEmpty() && buffer.length + line.length + 1 > maxChars) flush()
        if (buffer.isNotEmpty()) buffer.append('\n')
        buffer.append(line)
    }
    flush()
    return out
}

// ---------------------------------------------------------------------------------------------
// 检索词与 FTS5 查询
// ---------------------------------------------------------------------------------------------

private val QUERY_RUNS = Regex("[A-Za-z]+|[0-9]+|[\\p{L}\\p{N}&&[^A-Za-z0-9]]+")

private val CJK_SCRIPTS = setOf(
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL,
)

private val ENGLISH_STOPWORDS = setOf(
    "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "does", "for", "from", "how", "i", "if", "in",
    "is", "it", "me", "my", "no", "not", "of", "on", "or", "please", "the", "this", "that", "to", "was", "what",
    "when", "where", "which", "who", "why", "with", "you", "your", "true", "false", "null",
)

/**
 * 从任意文本里提取检索词，和 `simple` 分词器的切法对齐：
 * 英文字母串、数字串各自成词（英文转小写并去掉常见停用词）；中日韩文字逐字成词，
 * 所以连续的中文切成相邻两字的短语（"构建失败" → 构建、建失、失败），作为短语查询时要求两字相邻；
 * 其他非 ASCII 文字（如西里尔字母）整段作为一个短语。
 *
 * [keepSingleCjk] 为 false 时丢掉孤立的单个汉字，从用户消息里自动取词时用来减少噪音。
 */
internal fun extractQueryTerms(
    text: String,
    keepSingleCjk: Boolean = true,
    maxTerms: Int = MAX_QUERY_TERMS,
): List<String> {
    val terms = LinkedHashSet<String>()
    for (match in QUERY_RUNS.findAll(text)) {
        if (terms.size >= maxTerms) break
        val run = match.value
        val first = run.first()
        when {
            first in 'A'..'Z' || first in 'a'..'z' -> {
                val word = run.lowercase()
                if (word.length >= 2 && word !in ENGLISH_STOPWORDS) terms += word
            }

            first in '0'..'9' -> if (run.length >= 2) terms += run

            run.codePoints().anyMatch { Character.UnicodeScript.of(it) in CJK_SCRIPTS } -> {
                val chars = run.codePoints().toArray().map { String(Character.toChars(it)) }
                if (chars.size == 1) {
                    if (keepSingleCjk) terms += chars.single()
                } else {
                    for (i in 0 until chars.size - 1) {
                        if (terms.size >= maxTerms) break
                        terms += chars[i] + chars[i + 1]
                    }
                }
            }

            else -> terms += run.lowercase()
        }
    }
    return terms.take(maxTerms)
}

/**
 * 拼成 FTS5 MATCH 表达式。每个词都写成带引号的短语，交给 `simple` 分词器在查询时同样切分：
 * 英文词另外加前缀匹配（"config" 能命中 configuration）。
 */
internal fun ToolOutputQuery.toFtsMatch(): String? {
    if (terms.isEmpty()) return null
    val parts = terms.map { term ->
        val quoted = "\"" + term.replace("\"", "\"\"") + "\""
        if (term.length >= 3 && term.all { it in 'a'..'z' }) "$quoted*" else quoted
    }
    return parts.joinToString(if (matchAll) " AND " else " OR ")
}

/** 不依赖 FTS5 的近似匹配：内存实现与片段定位用，英文不区分大小写 */
internal fun chunkMatchesTerm(text: String, term: String): Boolean = text.contains(term, ignoreCase = true)

/** 从整块里截一段包含检索词的片段，没有命中就取开头 */
internal fun snippetFor(text: String, terms: List<String>, maxChars: Int = SNIPPET_MAX_CHARS): String {
    if (text.length <= maxChars) return text
    val firstHit = terms.mapNotNull { term -> text.indexOf(term, ignoreCase = true).takeIf { it >= 0 } }.minOrNull()
    val start = ((firstHit ?: 0) - SNIPPET_LEAD_CHARS).coerceIn(0, text.length - maxChars)
    val end = start + maxChars
    return buildString {
        if (start > 0) append("…")
        append(text, start, end)
        if (end < text.length) append("…")
    }
}

// ---------------------------------------------------------------------------------------------
// 返回给模型的文本
// ---------------------------------------------------------------------------------------------

/** 大纲：连续同名的块合并成一行，太长时保留头尾 */
internal fun buildOutline(chunks: List<ToolOutputChunk>, maxLines: Int = OUTLINE_MAX_LINES): List<String> {
    val lines = mutableListOf<String>()
    var i = 0
    while (i < chunks.size) {
        var j = i
        while (j + 1 < chunks.size && chunks[j + 1].title == chunks[i].title) j++
        val range = if (i == j) "[$i]" else "[$i-$j]"
        lines += "$range ${chunks[i].title}".trimEnd()
        i = j + 1
    }
    if (lines.size <= maxLines) return lines
    val head = maxLines - 4
    return lines.take(head) + "… (${lines.size - head - 3} more sections)" + lines.takeLast(3)
}

/** 从命中里按预算挑块，按块号排好；没有命中时从开头取 */
internal fun selectRelevantChunks(
    hits: List<ToolOutputHit>,
    chunks: List<ToolOutputChunk>,
    budgetChars: Int = CONTEXT_RELEVANT_BUDGET_CHARS,
): Pair<List<ToolOutputChunk>, Boolean> {
    val byIndex = chunks.associateBy { it.index }
    val matched = hits.mapNotNull { byIndex[it.chunkIndex] }.distinctBy { it.index }
    val candidates = matched.ifEmpty { chunks }
    val picked = mutableListOf<ToolOutputChunk>()
    var used = 0
    for (chunk in candidates) {
        if (picked.isNotEmpty() && used + chunk.text.length > budgetChars) {
            if (matched.isEmpty()) break else continue
        }
        picked += chunk
        used += chunk.text.length
    }
    return picked.sortedBy { it.index } to matched.isNotEmpty()
}

internal fun formatIndexedOutput(
    sourceId: String,
    totalChars: Int,
    indexedChars: Int,
    chunks: List<ToolOutputChunk>,
    relevant: List<ToolOutputChunk>,
    matched: Boolean,
    jsonShape: String?,
    workspaceHint: List<String>,
): String = buildString {
    appendLine(
        "[Large tool output indexed: $totalChars chars in ${chunks.size} chunks, source \"$sourceId\". " +
            "Only the parts below are in context; the rest stays searchable for this conversation.]"
    )
    if (indexedChars < totalChars) {
        appendLine("Only the first $indexedChars chars were indexed.")
    }
    if (jsonShape != null) {
        appendLine()
        appendLine("JSON shape:")
        appendLine(jsonShape)
    }
    appendLine()
    appendLine("Outline (chunk numbers):")
    buildOutline(chunks).forEach { appendLine(it) }
    appendLine()
    appendLine(
        if (matched) {
            "Chunks matching the user's request and the call arguments:"
        } else {
            "Nothing matched the request, so here is the beginning:"
        }
    )
    relevant.forEach { chunk ->
        appendLine("--- chunk ${chunk.index}: ${chunk.title} ---")
        appendLine(chunk.text)
    }
    appendLine()
    appendLine("To get more:")
    // 会话都绑定了工作区：完整副本在工作区里，要整体处理（过滤、统计、比对）时用脚本读它最省上下文
    workspaceHint.forEach { appendLine(it) }
    appendLine(
        "To look up specific parts: $CONTEXT_SEARCH_TOOL_NAME(queries=[\"...\"], source=\"$sourceId\"); " +
            "$CONTEXT_READ_TOOL_NAME(source=\"$sourceId\", chunk=N) returns a chunk in full."
    )
}.trimEnd()

/** JSON 输出的结构摘要，复用无工作区截断里的结构化采样 */
internal fun jsonShapeOf(text: String): String? =
    parseJsonContainer(text)?.let { truncateStructuredJson(it, maxChars = JSON_SHAPE_MAX_CHARS) }

/** 检索提示词：用户最新的消息加上本次调用参数里的字符串值 */
internal fun buildHintQuery(userText: String, arguments: JsonElement?): ToolOutputQuery {
    val argText = buildString {
        fun walk(element: JsonElement?) {
            when (element) {
                is JsonObject -> element.values.forEach(::walk)
                is JsonArray -> element.forEach(::walk)
                is JsonPrimitive -> if (element.isString) appendLine(element.content)
                else -> Unit
            }
        }
        walk(arguments)
    }
    // 调用参数更贴近这次要找的东西，排在前面，先占检索词名额
    val terms = extractQueryTerms("$argText\n$userText", keepSingleCjk = false)
    return ToolOutputQuery(terms = terms, matchAll = false)
}

/** 来源标签：工具名加参数摘要，列出来源时给模型认 */
internal fun sourceLabel(toolName: String, arguments: JsonElement?): String {
    val args = arguments?.toString().orEmpty().takeIf { it != "{}" && it != "null" }
    return if (args == null) toolName else "$toolName ${args.take(120)}"
}
