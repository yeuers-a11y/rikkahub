package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileReadPagingTest {

    private val tenLines = (1..10).joinToString("") { "line$it\n" }

    @Test
    fun `small file without range is returned whole`() {
        val page = paginateFileText(tenLines)
        assertTrue(page.wholeFile)
        assertEquals(tenLines, page.text)
        assertNull(page.nextOffset)
    }

    @Test
    fun `offset and limit select a line range`() {
        val page = paginateFileText(tenLines, offset = 3, limit = 2)
        assertEquals("line3\nline4\n", page.text)
        assertEquals(3, page.startLine)
        assertEquals(4, page.endLine)
        assertEquals(10, page.totalLines)
        assertEquals(5, page.nextOffset)
    }

    @Test
    fun `last page has no next offset`() {
        val page = paginateFileText(tenLines, offset = 9)
        assertEquals("line9\nline10\n", page.text)
        assertEquals(10, page.endLine)
        assertNull(page.nextOffset)
    }

    @Test
    fun `large file is cut at a line boundary within the char limit`() {
        val page = paginateFileText(tenLines, maxChars = 13)
        // "line1\n" + "line2\n" = 12 chars, a third line would exceed 13
        assertEquals("line1\nline2\n", page.text)
        assertEquals(2, page.endLine)
        assertEquals(3, page.nextOffset)
    }

    @Test
    fun `single overlong line is truncated but still advances`() {
        val text = "x".repeat(100) + "\nshort\n"
        val page = paginateFileText(text, maxChars = 40)
        assertTrue(page.text.length <= 40)
        assertTrue(page.text.endsWith("[line truncated]"))
        assertEquals(1, page.endLine)
        assertEquals(2, page.nextOffset)
    }

    @Test
    fun `offset past the end returns empty page`() {
        val page = paginateFileText(tenLines, offset = 20)
        assertEquals("", page.text)
        assertEquals(10, page.totalLines)
        assertNull(page.nextOffset)
    }

    @Test
    fun `file without trailing newline keeps last line`() {
        val page = paginateFileText("a\nb", offset = 2)
        assertEquals("b", page.text)
        assertEquals(2, page.totalLines)
    }
}
