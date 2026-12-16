package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ToolOutputIndexingTest {

    private fun bigJsonArray(count: Int) = buildJsonArray {
        repeat(count) { i ->
            add(
                buildJsonObject {
                    put("id", i)
                    put("title", "Issue number $i about ${if (i == 137) "gradle cache corruption" else "routine work"}")
                    put("body", "x".repeat(200))
                }
            )
        }
    }

    @Test
    fun `JSON arrays are chunked into groups of whole items under the size limit`() {
        val text = bigJsonArray(300).toString()
        val chunks = chunkToolOutput(text)

        assertTrue(chunks.size > 1)
        chunks.forEachIndexed { i, chunk ->
            assertEquals(i, chunk.index)
            assertTrue(chunk.text.length <= CONTEXT_CHUNK_MAX_CHARS)
            // 每块本身是合法 JSON 数组
            assertTrue(JsonInstant.parseToJsonElement(chunk.text) is JsonArray)
            assertTrue(chunk.title.startsWith("$["))
        }
        // 所有元素都在且只出现一次
        val total = chunks.sumOf { (JsonInstant.parseToJsonElement(it.text) as JsonArray).size }
        assertEquals(300, total)
    }

    @Test
    fun `JSON objects split by key and recurse into large values`() {
        val json = buildJsonObject {
            put("total", 300)
            put("items", bigJsonArray(300))
            put("next", "cursor-abc")
        }
        val chunks = chunkToolOutput(json.toString())

        assertTrue(chunks.any { it.title.startsWith("$.items[") })
        assertTrue(chunks.any { it.text.contains("\"total\":300") })
        assertTrue(chunks.any { it.text.contains("cursor-abc") })
        chunks.forEach { assertTrue(it.text.length <= CONTEXT_CHUNK_MAX_CHARS) }
    }

    @Test
    fun `Markdown is chunked by heading and long lines are hard split`() {
        val text = buildString {
            appendLine("# Intro")
            repeat(50) { appendLine("intro line $it") }
            appendLine("## Install")
            repeat(400) { appendLine("install step $it with some padding text") }
            appendLine("## Minified")
            appendLine("y".repeat(CONTEXT_CHUNK_MAX_CHARS * 2 + 10))
        }
        val chunks = chunkToolOutput(text)

        assertEquals("Intro", chunks.first().title)
        assertTrue(chunks.count { it.title == "Install" } > 1)
        assertTrue(chunks.any { it.title == "Minified" })
        chunks.forEach { assertTrue(it.text.length <= CONTEXT_CHUNK_MAX_CHARS) }
        // 内容不丢
        assertEquals(400, chunks.filter { it.title == "Install" }.sumOf { c -> c.text.lines().count { it.startsWith("install step") } })
    }

    @Test
    fun `query terms follow the simple tokenizer split`() {
        val terms = extractQueryTerms("Why does the Gradle build fail? 构建失败 v2 issue#137 Ошибка")

        assertTrue("gradle" in terms)
        assertTrue("build" in terms)
        assertTrue("fail" in terms)
        assertTrue("137" in terms)
        assertTrue("构建" in terms)
        assertTrue("建失" in terms)
        assertTrue("失败" in terms)
        assertTrue("ошибка" in terms)
        // 停用词、单字母、单个数字不要
        assertFalse("the" in terms)
        assertFalse("why" in terms)
        assertFalse("v" in terms)
        assertFalse("2" in terms)
    }

    @Test
    fun `single CJK characters are dropped only when asked`() {
        assertEquals(listOf("库"), extractQueryTerms("库"))
        assertTrue(extractQueryTerms("库", keepSingleCjk = false).isEmpty())
    }

    @Test
    fun `FTS match expression quotes every term and adds prefix for english words`() {
        val any = ToolOutputQuery(listOf("config", "构建", "137", "a\"b"), matchAll = false).toFtsMatch()
        assertEquals("\"config\"* OR \"构建\" OR \"137\" OR \"a\"\"b\"", any)

        val all = ToolOutputQuery(listOf("gradle", "id"), matchAll = true).toFtsMatch()
        assertEquals("\"gradle\"* AND \"id\"", all)

        assertEquals(null, ToolOutputQuery(emptyList(), matchAll = true).toFtsMatch())
    }

    @Test
    fun `snippet centres on the first hit`() {
        val text = "a".repeat(5_000) + "NEEDLE" + "b".repeat(5_000)
        val snippet = snippetFor(text, listOf("needle"))

        assertTrue(snippet.contains("NEEDLE"))
        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
        assertTrue(snippet.length <= 802)
        assertEquals("short", snippetFor("short", listOf("x")))
    }

    @Test
    fun `outline merges continuation chunks and keeps head and tail`() {
        val chunks = listOf(
            ToolOutputChunk(0, "Intro", "a"),
            ToolOutputChunk(1, "Install", "b"),
            ToolOutputChunk(2, "Install", "c"),
            ToolOutputChunk(3, "Usage", "d"),
        )
        assertEquals(listOf("[0] Intro", "[1-2] Install", "[3] Usage"), buildOutline(chunks))

        val many = (0 until 100).map { ToolOutputChunk(it, "s$it", "x") }
        val outline = buildOutline(many, maxLines = 10)
        assertEquals(10, outline.size)
        assertEquals("[0] s0", outline.first())
        assertEquals("[99] s99", outline.last())
    }

    @Test
    fun `relevant chunks prefer user terms within budget and fall back to the beginning`() {
        val chunks = (0 until 10).map { i ->
            val extra = when (i) {
                2 -> " 缓存失效"
                7 -> " 缓存命中 缓存"
                9 -> " 缓存"
                else -> ""
            }
            ToolOutputChunk(i, "c$i", "x".repeat(2_500) + extra)
        }

        val (picked, mode) = selectRelevantChunks(chunks, HintTerms(listOf("缓存"), emptyList()), budgetChars = 6_000)
        assertEquals(RelevantMode.MATCHED, mode)
        assertEquals(2, picked.size)
        assertTrue(picked.any { it.index == 7 })

        val plain = (0 until 10).map { ToolOutputChunk(it, "c", "same words here ".repeat(150)) }
        val (head, headMode) = selectRelevantChunks(plain, HintTerms(listOf("nothing"), listOf("nada")), budgetChars = 6_000)
        assertEquals(RelevantMode.HEAD, headMode)
        assertEquals(listOf(0, 1), head.map { it.index })
    }

    @Test
    fun `arguments are only a fallback when the user's words match nothing`() {
        val chunks = listOf(
            ToolOutputChunk(0, "$.path", "{\"path\":\"/workspace/test_log.txt\"}"),
            ToolOutputChunk(1, "$.text", "订单同步正常 order=1\n".repeat(100)),
            ToolOutputChunk(2, "$.text", "订单同步正常 order=2\n支付回调超时 order=8848"),
        )
        val (picked, mode) = selectRelevantChunks(chunks, HintTerms(listOf("支付", "订单"), listOf("workspace", "test", "log")))
        assertEquals(RelevantMode.MATCHED, mode)
        // 回显路径的那块不会因为参数里的路径排到前面，含"支付"的块一定在
        assertTrue(picked.any { it.index == 2 })
        assertFalse(picked.any { it.index == 0 })

        val (byArgs, byArgsMode) = selectRelevantChunks(chunks, HintTerms(listOf("退款"), listOf("workspace", "test", "log")))
        assertEquals(RelevantMode.MATCHED, byArgsMode)
        assertEquals(0, byArgs.first().index)
    }

    @Test
    fun `rankTexts ignores terms present everywhere unless asked not to`() {
        val texts = listOf("订单 支付", "订单", "订单")
        assertEquals(listOf(0), rankTexts(texts, listOf("订单", "支付")))
        assertTrue(rankTexts(texts, listOf("订单")).isEmpty())
        assertEquals(3, rankTexts(texts, listOf("订单"), ignoreUbiquitous = false).size)
        // 英文前缀命中、不区分大小写
        assertEquals(listOf(1), rankTexts(listOf("nothing", "Configuration error"), listOf("config")))
    }

    private fun paymentLogOutput(): String {
        val log = buildString {
            for (i in 1..3000) {
                append("[$i] INFO 订单同步正常 order=$i shop=north latency=12ms\n")
                if (i == 1777) append("[1777] ERROR 支付回调超时 order=8848 gateway=alipay retry=3\n")
            }
        }
        return buildJsonObject {
            put("path", "/workspace/test_log.txt")
            put("text", log)
        }.toString()
    }

    private val readArgs = buildJsonObject { put("path", "/workspace/test_log.txt") }

    @Test
    fun `questions worded differently from the log still find the error line through synonyms`() {
        val chunks = chunkToolOutput(paymentLogOutput())
        for (question in listOf("日志里有没有异常？", "帮我看看有没有出错的地方", "有请求超时吗", "any errors in this file?")) {
            val (picked, mode) = selectRelevantChunks(chunks, buildHintTerms(question, readArgs))
            assertEquals(question, RelevantMode.MATCHED, mode)
            assertTrue(question, picked.any { "支付回调超时" in it.text })
        }
    }

    @Test
    fun `an unrelated question falls back to the beginning plus the most unusual chunk`() {
        val chunks = chunkToolOutput(paymentLogOutput())
        val (picked, mode) = selectRelevantChunks(chunks, buildHintTerms("这个文件主要讲了什么？", readArgs))

        assertEquals(RelevantMode.SALIENT, mode)
        assertEquals(0, picked.first().index)
        assertTrue(picked.any { "支付回调超时" in it.text })
    }

    @Test
    fun `english terms match at word starts only`() {
        assertEquals(listOf(1), rankTexts(listOf("catalog display token", "login pay ok"), listOf("log", "pay", "ok")))
        assertTrue(expandSynonyms("please display the token").isEmpty())
        assertTrue("payment" in expandSynonyms("付款失败了"))
        assertTrue("error" in expandSynonyms("付款失败了"))
        assertEquals(listOf("发票", "invoice"), expandSynonyms("发票在哪", mapOf("发票" to listOf("Invoice"))))
    }

    @Test
    fun `the payment-timeout log line is picked for a Chinese question`() {
        // 复现装机实验：workspace_read_file 返回 {"path","text"}，3000 行日志中间夹一行支付报错
        val log = buildString {
            for (i in 1..3000) {
                append("[$i] INFO 订单同步正常 order=$i shop=north latency=12ms\n")
                if (i == 1777) append("[1777] ERROR 支付回调超时 order=8848 gateway=alipay retry=3\n")
            }
        }
        val output = buildJsonObject {
            put("path", "/workspace/test_log.txt")
            put("text", log)
        }.toString()
        val args = buildJsonObject { put("path", "/workspace/test_log.txt") }
        val chunks = chunkToolOutput(output)
        val hint = buildHintTerms(
            "用 workspace_read_file 读取 test_log.txt 全文（不要用 grep），然后告诉我里面有没有支付相关的报错，是哪个订单。",
            args,
        )

        val (picked, mode) = selectRelevantChunks(chunks, hint)

        assertEquals(RelevantMode.MATCHED, mode)
        assertTrue(picked.any { "支付回调超时" in it.text })
        val text = formatIndexedOutput("o1", output.length, output.length, chunks, picked, mode, jsonShapeOf(output), emptyList())
        assertTrue(text.contains("ERROR 支付回调超时 order=8848"))
    }

    @Test
    fun `hint terms keep user words and argument words apart`() {
        val args = buildJsonObject {
            put("repo", "vitejs/vite")
            put("state", "open")
            put("limit", 40)
        }
        val hint = buildHintTerms("帮我看看哪些 issue 和缓存有关", args)

        // 路径、URL、仓库名这类带 "/" 的值不当检索词，输出里常原样回显
        assertEquals(listOf("open"), hint.fromArguments)
        assertTrue(buildHintTerms("", buildJsonObject { put("url", "https://example.com/a"); put("file", "notes.md") }).fromArguments.isEmpty())
        assertTrue("缓存" in hint.fromUser)
        assertTrue("issue" in hint.fromUser)
        assertFalse("vite" in hint.fromUser)
    }

    @Test
    fun `formatted output names the source and how to get the rest`() {
        val chunks = chunkToolOutput(bigJsonArray(300).toString())
        val text = formatIndexedOutput(
            sourceId = "oabc12345",
            totalChars = 80_000,
            indexedChars = 80_000,
            chunks = chunks,
            relevant = chunks.take(1),
            mode = RelevantMode.MATCHED,
            jsonShape = jsonShapeOf(bigJsonArray(300).toString()),
            workspaceHint = listOf("Full output saved to: /tool_outputs/x.txt"),
        )

        assertTrue(text.contains("\"oabc12345\""))
        assertTrue(text.contains("JSON shape:"))
        assertTrue(text.contains("Outline:"))
        assertTrue(text.contains("[0]"))
        assertTrue(text.contains("$CONTEXT_SEARCH_TOOL_NAME(queries="))
        assertTrue(text.contains("$CONTEXT_READ_TOOL_NAME(source=\"oabc12345\""))
        // 工作区副本排在检索工具前面
        assertTrue(text.indexOf("/tool_outputs/x.txt") in 0 until text.indexOf("$CONTEXT_SEARCH_TOOL_NAME(queries="))
        assertTrue(text.length < DEFAULT_CONTEXT_INDEX_THRESHOLD)
    }

    @Test
    fun `indexed output never exceeds its budget and keeps the matching text`() {
        val body = "prefix ".repeat(300) + "payment gateway timeout order=8848 " + "suffix ".repeat(300)
        val chunk = ToolOutputChunk(index = 0, title = "$.text", text = body)
        val text = formatIndexedOutput(
            sourceId = "obudget01",
            totalChars = body.length + 100,
            indexedChars = body.length + 100,
            chunks = listOf(chunk),
            relevant = listOf(chunk),
            mode = RelevantMode.MATCHED,
            jsonShape = "{\"items\":[0,1,2]}",
            workspaceHint = listOf("Saved: /tool_outputs/budget.txt"),
            focusTerms = listOf("timeout"),
            maxChars = 1_600,
        )

        assertTrue(text, text.length <= 1_600)
        assertTrue(text, text.contains("payment gateway timeout"))
        assertTrue(text, text.contains("obudget01"))
        assertTrue(text, text.contains("$CONTEXT_SEARCH_TOOL_NAME(queries="))
        assertFalse(text, text.contains("JSON shape:"))
    }

    @Test
    fun `indexed output budget prefers smaller formatted output over the original`() {
        val body = "x".repeat(6_000) + "NEEDLE" + "y".repeat(6_000)
        val chunk = ToolOutputChunk(index = 0, title = "$.text", text = body)
        val text = formatIndexedOutput(
            sourceId = "osmall001",
            totalChars = body.length,
            indexedChars = body.length,
            chunks = listOf(chunk),
            relevant = listOf(chunk),
            mode = RelevantMode.MATCHED,
            jsonShape = jsonShapeOf("{\"text\":\"$body\"}"),
            workspaceHint = emptyList(),
            focusTerms = listOf("needle"),
            maxChars = indexedOutputBudget(originalChars = body.length, triggerChars = 2_048),
        )

        assertTrue(text, text.length <= 2_048)
        assertTrue(text, text.length < body.length)
        assertTrue(text, text.contains("NEEDLE"))
        assertTrue(text, text.contains("$CONTEXT_READ_TOOL_NAME(source=\"osmall001\""))
    }

    @Test
    fun `indexed output budget clamps to the outer limit and stays below the source length`() {
        assertEquals(2_048, indexedOutputBudget(originalChars = 10_000, triggerChars = 2_048))
        assertEquals(MAX_TOOL_OUTPUT_CHARS, indexedOutputBudget(originalChars = 100_000, triggerChars = 256 * 1024))
        assertEquals(4_999, indexedOutputBudget(originalChars = 5_000, triggerChars = 10_000))
    }

    @Test
    fun `read result keeps whole chunks and exact next cursor under budget`() {
        val info = ToolOutputSource(
            id = "osrc",
            toolName = "tool",
            label = "big output",
            totalChars = 12_000,
            chunkCount = 4,
            createdAt = 0L,
        )
        val chunks = (0 until 4).map { index ->
            ToolOutputChunk(index = index, title = "chunk $index", text = "x".repeat(3_000))
        }

        val tight = formatReadResult(info, chunks, from = 0, maxChars = 7_000)
        assertTrue(tight, tight.length <= 7_000)
        assertTrue(tight, tight.contains("[1] chunk 1"))
        assertFalse(tight, tight.contains("[2] chunk 2"))
        assertTrue(tight, tight.contains("Next: 2."))

        val defaultBudget = formatReadResult(info, chunks, from = 0)
        assertTrue(defaultBudget, defaultBudget.length <= 12_000)
        assertTrue(defaultBudget, defaultBudget.contains("[2] chunk 2"))
        assertFalse(defaultBudget, defaultBudget.contains("[3] chunk 3"))
        assertTrue(defaultBudget, defaultBudget.contains("Next: 3."))
    }

    @Test
    fun `context_search lists sources, searches and falls back to any-term matches`() = runTest {
        val store = FakeToolOutputStore()
        val conversationId = Uuid.random()
        val tools = createContextTools(store, conversationId).associateBy { it.name }
        val search = tools.getValue(CONTEXT_SEARCH_TOOL_NAME)
        val read = tools.getValue(CONTEXT_READ_TOOL_NAME)

        val empty = (search.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        assertTrue(empty.contains("No indexed tool output"))

        val chunks = chunkToolOutput(bigJsonArray(300).toString())
        val sourceId = store.index(conversationId.toString(), "mcp__github__list_issues", "list", 80_000, chunks)

        val listed = (search.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        assertTrue(listed.contains(sourceId))

        val found = (
            search.execute(
                buildJsonObject {
                    put("queries", buildJsonArray { add("gradle cache") })
                }
            ).single() as UIMessagePart.Text
            ).text
        assertTrue(found.contains("1 hit") || found.contains("hit"))
        assertTrue(found.contains("gradle cache corruption"))

        // "gradle nothing" 不能全部命中，退回任一命中
        val loose = (
            search.execute(
                buildJsonObject {
                    put("queries", buildJsonArray { add("gradle nothingmatches") })
                    put("source", sourceId)
                }
            ).single() as UIMessagePart.Text
            ).text
        assertTrue(loose.contains("gradle cache corruption"))

        val chunkText = (
            read.execute(
                buildJsonObject {
                    put("source", sourceId)
                    put("chunk", 1)
                    put("count", 2)
                }
            ).single() as UIMessagePart.Text
            ).text
        assertTrue(chunkText.contains("[1]"))
        assertTrue(chunkText.contains("[2]"))
        assertTrue(chunkText.contains("Next: 3."))

        val outOfRange = (
            read.execute(buildJsonObject { put("source", sourceId); put("chunk", 999) })
                .single() as UIMessagePart.Text
            ).text
        assertTrue(outOfRange.contains("chunk 999 missing"))

        // 其他会话看不到这份来源
        val otherTools = createContextTools(store, Uuid.random()).associateBy { it.name }
        val otherList = (otherTools.getValue(CONTEXT_SEARCH_TOOL_NAME).execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        assertTrue(otherList.contains("No indexed tool output"))
        val error = runCatching {
            otherTools.getValue(CONTEXT_READ_TOOL_NAME).execute(buildJsonObject { put("source", JsonPrimitive(sourceId)) })
        }.exceptionOrNull()
        assertNotNull(error)
    }
}

/** 内存版索引：按子串匹配代替 FTS5，足够验证工具层的流程 */
internal class FakeToolOutputStore : ToolOutputStore {
    private data class Entry(val conversationId: String, val source: ToolOutputSource, val chunks: List<ToolOutputChunk>)

    private val entries = mutableListOf<Entry>()
    private var seq = 0L

    override suspend fun index(
        conversationId: String,
        toolName: String,
        label: String,
        totalChars: Int,
        chunks: List<ToolOutputChunk>,
    ): String {
        val id = "o${entries.size}"
        entries += Entry(conversationId, ToolOutputSource(id, toolName, label, totalChars, chunks.size, seq++), chunks)
        return id
    }

    override suspend fun search(
        conversationId: String,
        query: ToolOutputQuery,
        sourceId: String?,
        limit: Int,
    ): List<ToolOutputHit> {
        if (query.terms.isEmpty()) return emptyList()
        return entries
            .filter { it.conversationId == conversationId && (sourceId == null || it.source.id == sourceId) }
            .flatMap { entry ->
                entry.chunks.mapNotNull { chunk ->
                    val haystack = chunk.title + "\n" + chunk.text
                    val score = query.terms.count { chunkMatchesTerm(haystack, it) }
                    val ok = if (query.matchAll) score == query.terms.size else score > 0
                    if (ok) score to ToolOutputHit(entry.source.id, chunk.index, chunk.title, chunk.text) else null
                }
            }
            .sortedByDescending { it.first }
            .take(limit)
            .map { it.second }
    }

    override suspend fun read(conversationId: String, sourceId: String, fromChunk: Int, count: Int): List<ToolOutputChunk> =
        entries.firstOrNull { it.conversationId == conversationId && it.source.id == sourceId }
            ?.chunks
            ?.filter { it.index >= fromChunk && it.index < fromChunk + count }
            .orEmpty()

    override suspend fun sources(conversationId: String): List<ToolOutputSource> =
        entries.filter { it.conversationId == conversationId }.map { it.source }.sortedByDescending { it.createdAt }

    override suspend fun deleteConversation(conversationId: String) {
        entries.removeAll { it.conversationId == conversationId }
    }

    override suspend fun recordContextChars(sourceId: String, contextChars: Int) {
        val index = entries.indexOfFirst { it.source.id == sourceId }
        if (index >= 0) {
            val entry = entries[index]
            entries[index] = entry.copy(source = entry.source.copy(contextChars = contextChars))
        }
    }
}
