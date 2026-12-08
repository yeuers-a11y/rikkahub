package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class PromptSnapshotsTest {
    private var now = 0L
    private val snapshots = ConversationPromptSnapshots(nowMillis = { now })
    private val conversation = Uuid.random()

    private fun freeze(epoch: String = "root", value: () -> String): String = runBlocking {
        snapshots.freezer(conversation, epoch, ttlMillis = 1_000).freeze("k") { value() }
    }

    @Test
    fun `keeps value while used within ttl`() {
        assertEquals("a", freeze { "a" })
        now += 900
        assertEquals("a", freeze { "b" })
        // 每次使用都会续期
        now += 900
        assertEquals("a", freeze { "c" })
    }

    @Test
    fun `recomputes once idle longer than ttl`() {
        assertEquals("a", freeze { "a" })
        now += 1_000
        assertEquals("b", freeze { "b" })
    }

    @Test
    fun `recomputes when epoch changes`() {
        assertEquals("a", freeze("root") { "a" })
        assertEquals("b", freeze("checkpoint-1") { "b" })
    }

    @Test
    fun `release drops frozen values`() {
        assertEquals("a", freeze { "a" })
        snapshots.release(conversation)
        assertEquals("b", freeze { "b" })
    }

    @Test
    fun `none freezer always recomputes`() = runBlocking {
        var calls = 0
        repeat(3) { PromptFreezer.None.freeze("k") { calls++ } }
        assertEquals(3, calls)
    }
}
