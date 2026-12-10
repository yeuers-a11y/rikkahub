package me.rerere.rikkahub.data.ai.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

/** 真实的 SQLite + simple 分词器：验证建表、FTS5 检索、子串兜底、按会话隔离与清理 */
@RunWith(AndroidJUnit4::class)
class ToolOutputIndexStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "tool-output-index-test-" + Uuid.random().toHexString()
    private var now = 1_700_000_000_000L
    private lateinit var store: ToolOutputIndexStore

    @Before
    fun setUp() {
        store = open()
    }

    @After
    fun tearDown() {
        store.close()
        context.deleteDatabase(dbName)
    }

    private fun open() = ToolOutputIndexStore(context, databaseName = dbName, clockMillis = { now })

    private suspend fun index(conversation: String, vararg texts: String, label: String = "output"): String {
        now += 1_000
        return store.index(
            conversationId = conversation,
            toolName = "tool",
            label = label,
            totalChars = texts.sumOf { it.length },
            chunks = texts.mapIndexed { i, text -> ToolOutputChunk(i, "chunk $i", text) },
        )
    }

    private suspend fun search(conversation: String, vararg terms: String, matchAll: Boolean = false, source: String? = null) =
        store.search(conversation, ToolOutputQuery(terms.toList(), matchAll), source, limit = 10)

    @Test
    fun readsChunksInOrderAndStopsAtTheEnd() = runBlocking {
        val id = index("c1", "alpha", "beta", "gamma")
        assertEquals(listOf("beta", "gamma"), store.read("c1", id, fromChunk = 1, count = 5).map { it.text })
        assertEquals(emptyList<ToolOutputChunk>(), store.read("c1", id, fromChunk = 3, count = 1))
        val source = store.sources("c1").single()
        assertEquals(id, source.id)
        assertEquals(3, source.chunkCount)
    }

    @Test
    fun ftsMatchesEnglishPrefixesAndChinesePhrases() = runBlocking {
        val id = index("c1", "database configuration loaded", "构建失败：缺少依赖", "nothing here")
        assertEquals(listOf(0), search("c1", "config").map { it.chunkIndex })
        assertEquals(listOf(1), search("c1", "构建", "失败", matchAll = true).map { it.chunkIndex })
        assertEquals(id, search("c1", "依赖").single().sourceId)
        assertEquals(emptyList<ToolOutputHit>(), search("c1", "database", "依赖", matchAll = true))
    }

    @Test
    fun substringFallbackFindsWhatTheTokenizerMisses() = runBlocking {
        index("c1", "the reconfiguration step", "other text")
        // "nfig" 在词中间，FTS5 前缀查询查不到，退回 LIKE 子串查找
        assertEquals(listOf(0), search("c1", "nfig").map { it.chunkIndex })
    }

    @Test
    fun searchIsScopedToConversationAndSource() = runBlocking {
        val first = index("c1", "shared keyword one")
        val second = index("c1", "shared keyword two")
        index("c2", "shared keyword elsewhere")
        assertEquals(setOf(first, second), search("c1", "keyword").map { it.sourceId }.toSet())
        assertEquals(listOf(second), search("c1", "keyword", source = second).map { it.sourceId })
        assertEquals(listOf(second, first), store.sources("c1").map { it.id })
    }

    @Test
    fun deletingConversationRemovesItsRowsOnly() = runBlocking {
        val kept = index("c2", "keep me")
        index("c1", "drop me")
        store.deleteConversation("c1")
        assertEquals(emptyList<ToolOutputSource>(), store.sources("c1"))
        assertEquals(emptyList<ToolOutputHit>(), search("c1", "drop"))
        assertEquals(listOf(kept), search("c2", "keep").map { it.sourceId })
    }

    @Test
    fun keepsOnlyTheNewestSourcesPerConversation() = runBlocking {
        val ids = (0 until 65).map { index("c1", "entry $it", label = "#$it") }
        val sources = store.sources("c1")
        assertEquals(64, sources.size)
        assertTrue(ids.first() !in sources.map { it.id })
        assertEquals(emptyList<ToolOutputChunk>(), store.read("c1", ids.first(), 0, 1))
    }

    @Test
    fun expiredSourcesArePrunedWhenTheDatabaseOpens() = runBlocking {
        val old = index("c1", "old output")
        now += 31L * 24 * 60 * 60 * 1000
        val fresh = index("c1", "fresh output")
        store.close()
        store = open()
        assertEquals(listOf(fresh), store.sources("c1").map { it.id })
        assertEquals(emptyList<ToolOutputHit>(), search("c1", "old"))
        assertTrue(old != fresh)
    }
}
