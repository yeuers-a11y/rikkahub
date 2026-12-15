package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoredJsonTest {
    // 落单的 \uD83D 后面跟着引号、反斜杠时，SQLite 存成的字符
    private val swallowedQuote = "🐢"
    private val swallowedBackslash = "👜"

    @Test
    fun `intact json is decoded without repairing`() {
        val decoded = decodeStoredJson<List<String>>("""["a 🐢 b","c 👜 d"]""")!!
        assertEquals(listOf("a 🐢 b", "c 👜 d"), decoded.value)
        assertNull(decoded.repaired)
    }

    @Test
    fun `swallowed quote is restored`() {
        val decoded = decodeStoredJson<List<String>>("""["cut $swallowedQuote,"next"]""")!!
        assertEquals(listOf("cut \uFFFD", "next"), decoded.value)
        assertEquals("[\"cut \uFFFD\",\"next\"]", decoded.repaired)
    }

    @Test
    fun `normal emoji on the same code points survive the repair`() {
        val decoded = decodeStoredJson<List<String>>("""["慢慢来 🐢","包 👜 end","cut $swallowedQuote]""")!!
        assertEquals(listOf("慢慢来 🐢", "包 👜 end", "cut \uFFFD"), decoded.value)
    }

    @Test
    fun `several broken places are restored together`() {
        val decoded = decodeStoredJson<List<String>>("""["a $swallowedQuote,"b $swallowedBackslash"c","d"]""")!!
        assertEquals(listOf("a \uFFFD", "b \uFFFD\"c", "d"), decoded.value)
    }

    @Test
    fun `unrepairable json returns null`() {
        assertNull(decodeStoredJson<List<String>>("not json"))
        assertNull(decodeStoredJson<List<String>>("""["a"""))
    }
}
