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
private val INDEXED_OUTPUT_FALLBACK_OUTLINE_LINES = listOf(6, 3, 1, 0)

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
    /** 首次返回时实际放进上下文的字符数（大纲加相关块），用来统计省下了多少；旧数据为 0 */
    val contextChars: Int = 0,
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

    /** 记下这份输出首次返回时放进上下文的字符数 */
    suspend fun recordContextChars(sourceId: String, contextChars: Int) {}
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
    if (maxLines <= 0) return emptyList()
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
    if (maxLines == 1) return listOf(lines.first())
    if (maxLines == 2) return listOf(lines.first(), lines.last())
    if (maxLines == 3) {
        return listOf(lines.first(), "… (${lines.size - 2} more sections)", lines.last())
    }
    val head = maxLines - 4
    return lines.take(head) + "… (${lines.size - head - 3} more sections)" + lines.takeLast(3)
}

/**
 * 不依赖 FTS5 的 BM25 打分：按小写子串数出现次数，英文词同样能前缀命中（"config" 命中 configuration）。
 * 每块都出现的词（如日志里每行都有的"订单"）区分不了块，默认忽略（[ignoreUbiquitous]）；
 * 返回得分大于 0 的下标，分高的在前。
 *
 * 首次返回相关块时用它：块都在内存里，不受分词器和 SQL 的影响；context_search 在 FTS5 没结果时也退回到它。
 */
internal fun rankTexts(
    texts: List<String>,
    terms: List<String>,
    limit: Int = Int.MAX_VALUE,
    ignoreUbiquitous: Boolean = true,
): List<Int> {
    if (texts.isEmpty() || terms.isEmpty()) return emptyList()
    val lowered = texts.map { it.lowercase() }
    val avgLen = lowered.sumOf { it.length }.toDouble() / lowered.size
    val k1 = 1.2
    val b = 0.75
    val scores = DoubleArray(lowered.size)
    for (term in terms.map { it.lowercase() }.distinct()) {
        val tf = IntArray(lowered.size) { countOccurrences(lowered[it], term) }
        val df = tf.count { it > 0 }
        if (df == 0 || (ignoreUbiquitous && df == lowered.size && lowered.size > 1)) continue
        val idf = kotlin.math.ln(1.0 + (lowered.size - df + 0.5) / (df + 0.5))
        for (i in lowered.indices) {
            if (tf[i] == 0) continue
            val norm = tf[i] * (k1 + 1) / (tf[i] + k1 * (1 - b + b * lowered[i].length / avgLen))
            scores[i] += idf * norm
        }
    }
    return scores.indices
        .filter { scores[it] > 0.0 }
        .sortedByDescending { scores[it] }
        .take(limit)
}

/**
 * 数 [term] 在 [text] 里出现几次。英文、数字词要求从词首开始（和 FTS5 的前缀匹配一致）：
 * "log" 能命中 login，不会命中 catalog；"ok" 不会命中 token。中文等其他文字按子串数。
 */
private fun countOccurrences(text: String, term: String): Int {
    if (term.isEmpty()) return 0
    val wordStart = term.first().isAsciiLetterOrDigit()
    var count = 0
    var from = text.indexOf(term)
    while (from >= 0) {
        if (!wordStart || from == 0 || !text[from - 1].isAsciiLetterOrDigit()) count++
        from = text.indexOf(term, from + term.length)
    }
    return count
}

private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/**
 * 首次挑选时找不到和提问对得上的块，就找"内容最特别"的块：
 * 用到了别的块几乎都没有的词（日志里唯一的报错行、文档里专门讲某件事的一节）。
 * 纯数字不算（日志每行的序号、时间戳都不同），像十六进制 id 片段的短英文串也不算。
 */
internal fun rankSalientTexts(texts: List<String>, limit: Int = Int.MAX_VALUE): List<Int> {
    if (texts.size < 3) return emptyList()
    val termSets = texts.map { text ->
        extractQueryTerms(text.lowercase(), keepSingleCjk = false, maxTerms = Int.MAX_VALUE)
            .filterTo(HashSet()) { term ->
                !term.all { it in '0'..'9' } && !(term.length <= 8 && term.all { it in 'a'..'f' })
            }
    }
    val df = HashMap<String, Int>()
    termSets.forEach { set -> set.forEach { df.merge(it, 1, Int::plus) } }
    val rareLimit = maxOf(1, texts.size / 10)
    val scores = termSets.map { set ->
        set.sumOf { term ->
            val n = df.getValue(term)
            if (n <= rareLimit) kotlin.math.ln(texts.size.toDouble() / n) else 0.0
        }
    }
    return scores.indices
        .filter { scores[it] > 0.0 }
        .sortedByDescending { scores[it] }
        .take(limit)
}

/** 首次返回的块是怎么挑出来的 */
enum class RelevantMode {
    /** 用提问（含同义词扩展）或调用参数里的词命中 */
    MATCHED,

    /** 没有命中，取开头加内容最特别的块 */
    SALIENT,

    /** 没有命中，也没有特别的块，只取开头 */
    HEAD,
}

/**
 * 挑出放进上下文的块：先用用户提问里的词（含同义词扩展）打分，一块都没命中再用调用参数里的词；
 * 都没命中时取开头那块，再补上内容最特别的块。按 [budgetChars] 预算取，最后按块号排好。
 */
internal fun selectRelevantChunks(
    chunks: List<ToolOutputChunk>,
    hint: HintTerms,
    budgetChars: Int = CONTEXT_RELEVANT_BUDGET_CHARS,
): Pair<List<ToolOutputChunk>, RelevantMode> {
    val texts = chunks.map { it.title + "\n" + it.text }
    val matched = rankTexts(texts, hint.fromUser, limit = 8)
        .ifEmpty { rankTexts(texts, hint.fromArguments, limit = 8) }
    val (order, mode) = when {
        matched.isNotEmpty() -> matched to RelevantMode.MATCHED
        else -> {
            val salient = rankSalientTexts(texts, limit = 8).filter { it != 0 }
            if (salient.isNotEmpty()) (listOf(0) + salient) to RelevantMode.SALIENT else chunks.indices.toList() to RelevantMode.HEAD
        }
    }
    val picked = mutableListOf<ToolOutputChunk>()
    var used = 0
    for (index in order) {
        val chunk = chunks[index]
        if (picked.isNotEmpty() && used + chunk.text.length > budgetChars) {
            if (mode == RelevantMode.HEAD) break else continue
        }
        picked += chunk
        used += chunk.text.length
    }
    return picked.sortedBy { it.index } to mode
}

internal fun formatIndexedOutput(
    sourceId: String,
    totalChars: Int,
    indexedChars: Int,
    chunks: List<ToolOutputChunk>,
    relevant: List<ToolOutputChunk>,
    mode: RelevantMode,
    jsonShape: String?,
    workspaceHint: List<String>,
    focusTerms: List<String> = emptyList(),
    maxChars: Int = MAX_TOOL_OUTPUT_CHARS,
): String {
    if (maxChars <= 0) return ""

    val header = buildString {
        appendLine(
            "[Indexed $totalChars chars -> \"$sourceId\" (${chunks.size} chunks)]"
        )
        if (indexedChars < totalChars) {
            appendLine("Indexed $indexedChars/$totalChars chars.")
        }
    }
    val modeLabel = when (mode) {
        RelevantMode.MATCHED -> "Matched:"
        RelevantMode.SALIENT -> "No match; head + unusual:"
        RelevantMode.HEAD -> "No match; head:"
    }
    val searchHint =
        "$CONTEXT_SEARCH_TOOL_NAME(queries=[\"...\"], source=\"$sourceId\"); " +
            "$CONTEXT_READ_TOOL_NAME(source=\"$sourceId\", chunk=N)."
    val outlineAll = buildOutline(chunks)
    val fullRelevant = relevant.map { it to it.text }

    fun render(
        outline: List<String>,
        relevantBodies: List<Pair<ToolOutputChunk, String>>,
        shape: String?,
    ): String = buildString {
        append(header)
        if (shape != null) {
            appendLine()
            appendLine("JSON shape:")
            appendLine(shape)
        }
        appendLine()
        appendLine("Outline:")
        outline.forEach { appendLine(it) }
        if (outline.isEmpty()) appendLine("… ${chunks.size} chunks")
        if (relevantBodies.isNotEmpty()) {
            appendLine()
            appendLine(modeLabel)
            relevantBodies.forEach { (chunk, body) ->
                appendLine("[${chunk.index}] ${chunk.title}")
                appendLine(body)
            }
        }
        appendLine()
        appendLine("More:")
        // 会话都绑定了工作区：完整副本在工作区里，要整体处理（过滤、统计、比对）时用脚本读它最省上下文
        workspaceHint.forEach { appendLine(it) }
        appendLine(searchHint)
    }.trimEnd()

    val full = render(outlineAll, fullRelevant, jsonShape)
    if (full.length <= maxChars) return full

    val withoutShape = render(outlineAll, fullRelevant, null)
    if (withoutShape.length <= maxChars) return withoutShape

    // 保留完整相关块，优先缩短大纲；仍放不下时再压缩相关块，保证相关正文比导航信息优先。
    for (maxLines in INDEXED_OUTPUT_FALLBACK_OUTLINE_LINES.dropLast(1)) {
        val outline = buildOutline(chunks, maxLines = maxLines)
        val candidate = render(outline, fullRelevant, null)
        if (candidate.length <= maxChars) return candidate
    }

    for (maxLines in INDEXED_OUTPUT_FALLBACK_OUTLINE_LINES) {
        val outline = if (maxLines == 0) emptyList() else buildOutline(chunks, maxLines = maxLines)
        val skeleton = render(outline, emptyList(), null)
        val relevantBudget = maxChars - skeleton.length - (modeLabel.length + 1) - 1
        if (relevantBudget <= 0) continue
        val fitted = fitIndexedChunks(relevant, relevantBudget, focusTerms)
        if (fitted.isEmpty()) continue
        val candidate = render(outline, fitted, null)
        if (candidate.length <= maxChars) return candidate
    }

    // 极端预算下仍保留来源 id 与按需检索入口；工作区副本路径能放则放。
    val minimalHeader = "[Indexed $totalChars chars -> \"$sourceId\" (${chunks.size} chunks)]"
    val withWorkspaceHint = buildString {
        appendLine(minimalHeader)
        appendLine("More:")
        workspaceHint.forEach { appendLine(it) }
        append(searchHint)
    }.trimEnd()
    if (withWorkspaceHint.length <= maxChars) return withWorkspaceHint

    return "$minimalHeader\n$searchHint".take(maxChars)
}

/**
 * 索引返回体永远不应比原文更长：同时不超过外层输出硬上限与触发索引时的阈值。
 */
internal fun indexedOutputBudget(
    originalChars: Int,
    triggerChars: Int = MAX_TOOL_OUTPUT_CHARS,
): Int = minOf(
    MAX_TOOL_OUTPUT_CHARS,
    triggerChars.coerceAtLeast(1),
    (originalChars - 1).coerceAtLeast(1),
)

private fun fitIndexedChunks(
    chunks: List<ToolOutputChunk>,
    budgetChars: Int,
    focusTerms: List<String>,
): List<Pair<ToolOutputChunk, String>> {
    if (chunks.isEmpty() || budgetChars <= 0) return emptyList()
    val overhead = chunks.sumOf { "[${it.index}] ${it.title}\n".length + 1 }
    val bodyBudget = budgetChars - overhead
    if (bodyBudget <= 0) return emptyList()

    val totalBodyChars = chunks.sumOf { it.text.length }
    if (totalBodyChars <= bodyBudget) return chunks.map { it to it.text }

    val remainder = bodyBudget % chunks.size
    val perChunk = bodyBudget / chunks.size
    return chunks.mapIndexed { index, chunk ->
        val extra = if (index < remainder) 1 else 0
        chunk to boundIndexedChunkBody(chunk.text, perChunk + extra, focusTerms)
    }
}

private fun boundIndexedChunkBody(
    text: String,
    maxChars: Int,
    focusTerms: List<String>,
): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    if (maxChars <= 4) return text.take(maxChars)
    val terms = focusTerms.filter { it.isNotBlank() }
    return snippetFor(text, terms, maxChars = maxChars - 2).take(maxChars)
}

/** JSON 输出的结构摘要，复用无工作区截断里的结构化采样 */
internal fun jsonShapeOf(text: String): String? =
    parseJsonContainer(text)?.let { truncateStructuredJson(it, maxChars = JSON_SHAPE_MAX_CHARS) }

/** 挑选相关块用的检索词：[fromUser] 来自用户最新的消息（含同义词扩展），[fromArguments] 来自本次调用参数里的字符串值 */
data class HintTerms(
    val fromUser: List<String>,
    val fromArguments: List<String>,
)

/**
 * 提问和工具输出常常不用同一套词：问"有没有报错"，日志里写的是 ERROR、超时；问"慢不慢"，输出里是 latency。
 * 每组是一类意思的中英说法，提问里出现组内任何一个，就把整组都加进检索词。
 * 只收常见、歧义小的说法；业务专有词由下发配置的 synonymMap 补充。
 */
private val CONTENT_SYNONYM_GROUPS: List<List<String>> = listOf(
    listOf("报错", "错误", "异常", "出错", "故障", "失败", "error", "errors", "exception", "fail", "failed", "failure", "fatal", "panic", "traceback"),
    listOf("超时", "timeout", "timed out"),
    listOf("警告", "告警", "warn", "warning"),
    listOf("崩溃", "闪退", "crash", "crashed", "panic", "fatal"),
    listOf("成功", "success", "succeeded", "passed"),
    listOf("支付", "付款", "payment", "pay", "paid"),
    listOf("退款", "refund"),
    listOf("订单", "order", "orders"),
    listOf("用户", "账号", "账户", "user", "account"),
    listOf("价格", "金额", "费用", "price", "amount", "cost", "fee", "total"),
    listOf("延迟", "耗时", "性能", "latency", "duration", "elapsed", "slow"),
    listOf("配置", "设置", "config", "configuration", "setting", "settings"),
    listOf("权限", "permission", "denied", "forbidden", "unauthorized"),
    listOf("不存在", "找不到", "未找到", "not found", "missing"),
    listOf("内存", "memory", "oom"),
    listOf("网络", "连接", "network", "connection", "refused"),
    listOf("版本", "version"),
    listOf("删除", "delete", "deleted", "remove", "removed"),
    listOf("登录", "login", "signin", "auth"),
    listOf("依赖", "dependency", "dependencies"),
    listOf("重试", "retry", "retries"),
)

private const val MAX_SYNONYM_TERMS = 24

/**
 * 用户的提问最能说明要找什么，优先用它，并按 [CONTENT_SYNONYM_GROUPS] 和 [extraSynonyms] 扩展同义词。
 * 调用参数只在提问一个词都没命中时兜底：参数里常有文件路径、仓库名这类词，输出开头往往原样回显，
 * 按它们挑选会把回显的那一小块排到最前面。
 */
internal fun buildHintTerms(
    userText: String,
    arguments: JsonElement?,
    extraSynonyms: Map<String, List<String>> = emptyMap(),
): HintTerms {
    val argText = buildString {
        fun walk(element: JsonElement?) {
            when (element) {
                is JsonObject -> element.values.forEach(::walk)
                is JsonArray -> element.forEach(::walk)
                is JsonPrimitive -> if (element.isString && !looksLikePathOrUrl(element.content)) appendLine(element.content)
                else -> Unit
            }
        }
        walk(arguments)
    }
    val userTerms = extractQueryTerms(userText, keepSingleCjk = false)
    return HintTerms(
        fromUser = (userTerms + expandSynonyms(userText, extraSynonyms)).distinct(),
        fromArguments = extractQueryTerms(argText, keepSingleCjk = false),
    )
}

private val FILE_NAME = Regex("^[\\w.-]+\\.[A-Za-z0-9]{1,6}$")

/** 文件路径、URL、文件名：输出开头常原样回显，拿来挑块只会挑中回显那一小块 */
private fun looksLikePathOrUrl(value: String): Boolean {
    val v = value.trim()
    if (v.isEmpty() || v.any { it.isWhitespace() }) return false
    return "://" in v || '/' in v || '\\' in v || FILE_NAME.matches(v)
}

/** 提问里出现了哪组的说法，就返回整组（小写）；英文按词首匹配，避免 "pay" 命中 display */
internal fun expandSynonyms(text: String, extraSynonyms: Map<String, List<String>> = emptyMap()): List<String> {
    val lower = text.lowercase()
    val groups = CONTENT_SYNONYM_GROUPS + extraSynonyms.map { (key, values) -> listOf(key) + values }
    val out = LinkedHashSet<String>()
    for (group in groups) {
        val normalized = group.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (normalized.any { countOccurrences(lower, it) > 0 }) out += normalized
        if (out.size >= MAX_SYNONYM_TERMS) break
    }
    return out.take(MAX_SYNONYM_TERMS)
}

/** 来源标签：工具名加参数摘要，列出来源时给模型认 */
internal fun sourceLabel(toolName: String, arguments: JsonElement?): String {
    val name = toolName.take(SOURCE_LABEL_TOOL_NAME_CHARS)
    val args = arguments?.toString().orEmpty().takeIf { it != "{}" && it != "null" }
    return if (args == null) name else "$name ${args.take(SOURCE_LABEL_ARGS_CHARS)}".take(SOURCE_LABEL_MAX_CHARS)
}

private const val SOURCE_LABEL_MAX_CHARS = 160
private const val SOURCE_LABEL_TOOL_NAME_CHARS = 64
private const val SOURCE_LABEL_ARGS_CHARS = 120

/** 压缩摘要里最多列出多少份已索引的来源 */
private const val SUMMARY_MAX_SOURCES = 20

/**
 * 附在压缩摘要后面的已索引来源清单：压缩后原来的工具结果不在上下文里了，
 * 模型靠这份清单知道还有哪些大输出可以用 context_search / context_read 取回。没有来源时返回 null。
 */
internal fun formatIndexedSourcesForSummary(sources: List<ToolOutputSource>): String? {
    if (sources.isEmpty()) return null
    return buildString {
        appendLine(
            "[Indexed outputs (newest first; chars/chunks); $CONTEXT_SEARCH_TOOL_NAME / $CONTEXT_READ_TOOL_NAME:]"
        )
        sources.take(SUMMARY_MAX_SOURCES).forEach { source ->
            appendLine("- ${source.id}: ${source.label} (${source.totalChars}/${source.chunkCount})")
        }
        if (sources.size > SUMMARY_MAX_SOURCES) {
            appendLine("- … ${sources.size - SUMMARY_MAX_SOURCES} older; $CONTEXT_SEARCH_TOOL_NAME() lists all")
        }
    }.trimEnd()
}

/** 索引省下的上下文：原始输出总字符数减去实际放进上下文的字符数 */
internal data class ContextIndexSavings(val sources: Int, val indexedChars: Long, val contextChars: Long) {
    val savedChars: Long get() = (indexedChars - contextChars).coerceAtLeast(0)
}

/** 只统计记录了上下文字符数的来源，旧数据不计入 */
internal fun contextIndexSavings(sources: List<ToolOutputSource>): ContextIndexSavings {
    val counted = sources.filter { it.contextChars > 0 }
    return ContextIndexSavings(
        sources = counted.size,
        indexedChars = counted.sumOf { it.totalChars.toLong() },
        contextChars = counted.sumOf { it.contextChars.toLong() },
    )
}
