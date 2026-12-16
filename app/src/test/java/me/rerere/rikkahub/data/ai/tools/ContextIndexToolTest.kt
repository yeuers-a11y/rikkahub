package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ContextIndexToolTest {
    private val conversationId = Uuid.random()

    private fun tool(
        store: ToolOutputStore,
        pages: Map<String, String> = emptyMap(),
        files: Map<String, String>? = null,
        approval: Boolean = false,
    ) = createContextIndexTool(
        store = store,
        conversationId = conversationId,
        fetchUrl = { url -> pages.getValue(url) },
        readWorkspaceFile = files?.let { map -> { path -> map.getValue(path) } },
        workspaceFileNeedsApproval = { approval },
        synonyms = emptyMap(),
    )

    private val longLog = (1..400).joinToString("\n") { i ->
        if (i == 321) "2026-12-10 ERROR payment gateway timeout order=$i" else "2026-12-10 INFO request ok order=$i"
    }

    @Test
    fun indexesWorkspaceFileAndReturnsMatchingChunks() = runTest {
        val store = FakeToolOutputStore()
        val output = tool(store, files = mapOf("/workspace/app.log" to longLog)).execute(
            buildJsonObject {
                put("path", "/workspace/app.log")
                put("query", "有没有报错")
            }
        ).single() as UIMessagePart.Text

        val source = store.sources(conversationId.toString()).single()
        assertEquals("file /workspace/app.log", source.label)
        assertEquals(CONTEXT_INDEX_TOOL_NAME, source.toolName)
        assertTrue(output.text, output.text.contains("payment gateway timeout"))
        assertEquals(output.text.length, source.contextChars)
    }

    @Test
    fun indexesHtmlPageAsHeadings() = runTest {
        val store = FakeToolOutputStore()
        val html = "<html><head><title>x</title><script>var a=1</script></head><body>" +
            "<h1>Guide</h1><p>Intro &amp; overview</p><h2>Install</h2><ul><li>Step one</li><li>Step two</li></ul></body></html>"
        val text = htmlToIndexableText(html)
        assertEquals("# Guide\n\nIntro & overview\n\n## Install\n\n- Step one\n- Step two", text)
        tool(store, pages = mapOf("https://example.com/guide" to text))
            .execute(buildJsonObject { put("url", "https://example.com/guide") })
        assertEquals("url https://example.com/guide", store.sources(conversationId.toString()).single().label)
    }

    @Test
    fun rejectsAmbiguousOrMissingTargets() = runTest {
        val tool = tool(FakeToolOutputStore(), files = emptyMap())
        val both = runCatching {
            tool.execute(buildJsonObject {
                put("url", "https://a")
                put("path", "/b")
            })
        }
        assertTrue(both.isFailure)
        val noWorkspace = runCatching {
            tool(FakeToolOutputStore()).execute(buildJsonObject { put("path", "/workspace/a.txt") })
        }
        assertTrue(noWorkspace.exceptionOrNull()?.message.orEmpty().contains("not ready"))
        val badScheme = runCatching { tool.execute(buildJsonObject { put("url", "file:///etc/hosts") }) }
        assertTrue(badScheme.isFailure)
    }

    @Test
    fun readingFilesFollowsWorkspaceApproval() {
        val tool = tool(FakeToolOutputStore(), files = emptyMap(), approval = true)
        assertTrue(tool.needsApproval(buildJsonObject { put("path", "/workspace/a.txt") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("url", "https://example.com") }))
    }

    @Test
    fun summaryListsSourcesAndSavingsAreCounted() {
        assertNull(formatIndexedSourcesForSummary(emptyList()))
        val sources = (0 until 22).map { i ->
            ToolOutputSource("o$i", "tool", "label $i", totalChars = 10_000, chunkCount = 4, createdAt = i.toLong(), contextChars = if (i < 2) 2_000 else 0)
        }
        val summary = formatIndexedSourcesForSummary(sources)!!
        assertTrue(summary.contains("- o0: label 0 (10000/4)"))
        assertFalse(summary.contains("- o20:"))
        assertTrue(summary.contains("2 older;"))

        val savings = contextIndexSavings(sources)
        assertEquals(2, savings.sources)
        assertEquals(16_000L, savings.savedChars)
        val listed = formatSourceList(sources)
        assertTrue(listed.contains("Saved 16000/20000 chars (2 outputs)"))
        assertTrue(listed.contains("1970-01-01:"))
        assertTrue(listed.contains("- o0: label 0 (10000/4)"))
        assertFalse(listed.contains("T00:"))
    }

    @Test
    fun `source list caps large conversations and points to narrowing filters`() {
        val sources = (0 until 80).map { i ->
            ToolOutputSource(
                id = "o$i",
                toolName = "tool",
                label = "label $i",
                totalChars = 20_000,
                chunkCount = 7,
                createdAt = i.toLong(),
            )
        }
        val listed = formatSourceList(sources)

        assertTrue(listed.contains("- o49: label 49"))
        assertFalse(listed.contains("- o50:"))
        assertTrue(listed.contains("30 older; add `queries` or `source` to narrow."))
    }

    @Test
    fun `source list groups identical dates once and keeps per-source totals`() {
        val sources = listOf(
            ToolOutputSource("o2", "tool", "latest", 12_000, 4, createdAt = 1_767_225_600_000),
            ToolOutputSource("o1", "tool", "older same day", 8_000, 2, createdAt = 1_767_225_500_000),
            ToolOutputSource("o0", "tool", "previous day", 4_000, 1, createdAt = 1_767_139_200_000),
        )

        val listed = formatSourceList(sources)

        assertEquals(1, Regex("2026-01-01:").findAll(listed).count())
        assertTrue(listed.contains("2025-12-31:"))
        assertTrue(listed.contains("- o2: latest (12000/4)"))
        assertTrue(listed.contains("- o1: older same day (8000/2)"))
        assertFalse(listed.contains("(12000/4, "))
    }

    @Test
    fun `source list budget keeps newest entries and reports omitted older sources`() {
        val sources = (0 until 12).map { i ->
            ToolOutputSource(
                id = "o$i",
                toolName = "tool",
                label = "label-" + "x".repeat(140) + "-$i",
                totalChars = 20_000,
                chunkCount = 7,
                createdAt = i.toLong(),
            )
        }
        val listed = formatSourceList(sources, maxChars = 420)

        assertTrue(listed, listed.length <= 420)
        assertTrue(listed, listed.contains("- o0:"))
        assertFalse(listed, listed.contains("- o11:"))
        assertTrue(listed, listed.contains("older; add `queries` or `source` to narrow."))
    }

    @Test
    fun `source label bounds both long tool names and arguments`() {
        val label = sourceLabel(
            toolName = "tool_" + "n".repeat(200),
            arguments = buildJsonObject { put("query", "q".repeat(500)) },
        )

        assertTrue(label.startsWith("tool_"))
        assertTrue(label.length <= 160)
    }

    @Test
    fun `context search does not repeat identical snippets across queries`() = runTest {
        val store = FakeToolOutputStore()
        val sourceId = store.index(
            conversationId = conversationId.toString(),
            toolName = "tool",
            label = "log",
            totalChars = 100,
            chunks = listOf(
                ToolOutputChunk(0, "errors", "payment gateway timeout"),
                ToolOutputChunk(1, "notes", "invoice processing"),
            ),
        )

        val output = runContextSearch(
            store = store,
            conversationId = conversationId.toString(),
            queries = listOf("payment", "gateway"),
            source = null,
            limit = 5,
        )

        assertEquals(1, Regex("\\[$sourceId#0] errors").findAll(output).count())
        assertTrue(output.contains("\"gateway\": 1 hit (already shown)"))
    }

    @Test
    fun `context search bounds long query labels without changing search terms`() = runTest {
        val store = FakeToolOutputStore()
        store.index(
            conversationId = conversationId.toString(),
            toolName = "tool",
            label = "log",
            totalChars = 100,
            chunks = listOf(ToolOutputChunk(0, "errors", "payment gateway timeout")),
        )
        val query = "payment " + "x".repeat(5_000)

        val output = runContextSearch(
            store = store,
            conversationId = conversationId.toString(),
            queries = listOf(query),
            source = null,
            limit = 5,
        )

        assertTrue(output.contains("\"payment x"))
        assertTrue(output.contains("…\": 1 hit"))
        assertFalse(output.contains("x".repeat(MAX_DISPLAYED_TOOL_QUERY_CHARS)))
    }

    @Test
    fun `context search deduplicates normalized identical queries before searching`() = runTest {
        val store = FakeToolOutputStore()
        store.index(
            conversationId = conversationId.toString(),
            toolName = "tool",
            label = "log",
            totalChars = 100,
            chunks = listOf(ToolOutputChunk(0, "errors", "payment gateway timeout")),
        )

        val output = runContextSearch(
            store = store,
            conversationId = conversationId.toString(),
            queries = listOf("payment", " Payment  "),
            source = null,
            limit = 5,
        )

        assertEquals(1, Regex("\"payment\": 1 hit").findAll(output).count())
        assertFalse(output.contains("already shown"))
    }

    @Test
    fun `context search omits the read hint when nothing matched`() = runTest {
        val store = FakeToolOutputStore()
        store.index(
            conversationId = conversationId.toString(),
            toolName = "tool",
            label = "log",
            totalChars = 100,
            chunks = listOf(ToolOutputChunk(0, "errors", "payment gateway timeout")),
        )

        val output = runContextSearch(
            store = store,
            conversationId = conversationId.toString(),
            queries = listOf("refund"),
            source = null,
            limit = 5,
        )

        assertTrue(output.contains("\"refund\": none"))
        assertFalse(output.contains(CONTEXT_READ_TOOL_NAME))
    }
}
