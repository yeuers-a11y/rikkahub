package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class McpPaginationTest {
    @Test
    fun followsCursorsUntilTheLastPage() = runTest {
        val pages = mapOf(null to (listOf(1, 2) to "a"), "a" to (listOf(3) to "b"), "b" to (listOf(4) to null))
        val requested = mutableListOf<String?>()
        val items = collectAllPages { cursor ->
            requested += cursor
            pages.getValue(cursor)
        }
        assertEquals(listOf(1, 2, 3, 4), items)
        assertEquals(listOf(null, "a", "b"), requested)
    }

    @Test
    fun stopsOnRepeatedOrEmptyCursor() = runTest {
        var calls = 0
        val looping = collectAllPages { _ ->
            calls++
            listOf(calls) to "same"
        }
        assertEquals(listOf(1, 2), looping)

        val empty = collectAllPages { _ -> listOf("x") to "" }
        assertEquals(listOf("x"), empty)
    }

    @Test
    fun stopsAtPageLimit() = runTest {
        var page = 0
        val items = collectAllPages(maxPages = 3) { _ ->
            page++
            listOf(page) to "cursor$page"
        }
        assertEquals(listOf(1, 2, 3), items)
    }
}
