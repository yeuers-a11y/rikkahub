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
        assertTrue(summary.contains("- o0: label 0 (10000 chars, 4 chunks)"))
        assertFalse(summary.contains("- o20:"))
        assertTrue(summary.contains("2 older sources"))

        val savings = contextIndexSavings(sources)
        assertEquals(2, savings.sources)
        assertEquals(16_000L, savings.savedChars)
        assertTrue(formatSourceList(sources).contains("kept 16000 of 20000 chars out of context across 2 outputs"))
    }
}
