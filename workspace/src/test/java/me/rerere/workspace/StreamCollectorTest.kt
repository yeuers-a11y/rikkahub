package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class StreamCollectorTest {

    private fun collect(text: String, maxChars: Int): StreamCollector =
        StreamCollector(ByteArrayInputStream(text.toByteArray()), maxChars).also { it.join(5_000) }

    @Test
    fun `short output is kept whole`() {
        val collector = collect("hello\nworld\n", maxChars = 100)
        assertEquals("hello\nworld\n", collector.text())
        assertFalse(collector.truncated)
    }

    @Test
    fun `output exactly at the limit is not truncated`() {
        val text = "a".repeat(5) + "b".repeat(5)
        val collector = collect(text, maxChars = 10)
        assertEquals(text, collector.text())
        assertFalse(collector.truncated)
    }

    @Test
    fun `long output keeps head and tail`() {
        val text = "HEAD" + "x".repeat(10_000) + "ERROR: build failed"
        val collector = collect(text, maxChars = 100)
        val result = collector.text()
        assertTrue(collector.truncated)
        assertTrue(result.length <= 100)
        assertTrue(result.startsWith("HEAD"))
        assertTrue(result.endsWith("ERROR: build failed"))
        assertTrue(result.contains("chars omitted"))
    }
}
