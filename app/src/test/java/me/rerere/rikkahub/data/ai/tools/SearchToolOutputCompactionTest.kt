package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolOutputCompactionTest {
    @Test
    fun `compact trigger honors context index threshold within safe bounds`() {
        assertEquals(MAX_TOOL_OUTPUT_CHARS, searchWebCompactTriggerChars(null))
        assertEquals(8 * 1024, searchWebCompactTriggerChars(2 * 1024))
        assertEquals(16 * 1024, searchWebCompactTriggerChars(16 * 1024))
        assertEquals(MAX_TOOL_OUTPUT_CHARS, searchWebCompactTriggerChars(MAX_TOOL_OUTPUT_CHARS * 4))
    }

    @Test
    fun `large search payload keeps citation anchors and indexes full output`() {
        val longText = "unique evidence ".repeat(700) + "TAIL_MARKER"
        val payload = buildJsonObject {
            put("answer", "answer ".repeat(600))
            put("retrievedAt", "2026-12-16T00:00:00Z")
            put(
                "items",
                buildJsonArray {
                    repeat(12) { index ->
                        add(
                            buildJsonObject {
                                put("id", "abc$index")
                                put("index", index + 1)
                                put("title", "Result $index")
                                put("url", "https://example.com/$index")
                                put("publishedDate", "2026-12-15")
                                put("text", longText)
                                put(
                                    "highlights",
                                    buildJsonArray {
                                        add(JsonPrimitive("highlight ".repeat(300)))
                                    }
                                )
                            }
                        )
                    }
                }
            )
            put(
                "images",
                buildJsonArray {
                    repeat(30) { add(JsonPrimitive("https://example.com/$it.png")) }
                }
            )
        }
        val originalJson = payload.toString()

        val compacted = compactSearchWebPayload(
            payload = payload,
            originalChars = originalJson.length,
            maxChars = SEARCH_WEB_COMPACT_TARGET_CHARS,
            sourceId = "o123",
        )

        assertTrue(compacted.length <= SEARCH_WEB_COMPACT_TARGET_CHARS)
        assertTrue(compacted.length < originalJson.length)
        assertFalse(compacted.contains("TAIL_MARKER"))
        val parsed = JsonInstant.parseToJsonElement(compacted).jsonObject
        val items = parsed["items"]!!.jsonArray
        assertEquals(12, items.size)
        items.forEachIndexed { index, element ->
            val item = element.jsonObject
            assertEquals("abc$index", item["id"]!!.jsonPrimitive.content)
            assertEquals((index + 1).toString(), item["index"]!!.jsonPrimitive.content)
            assertEquals("Result $index", item["title"]!!.jsonPrimitive.content)
            assertEquals("https://example.com/$index", item["url"]!!.jsonPrimitive.content)
            assertTrue(item["text"]!!.jsonPrimitive.content.endsWith("…"))
        }
        val indexed = parsed["_indexed"]!!.jsonObject
        assertEquals("o123", indexed["source"]!!.jsonPrimitive.content)
        assertEquals(originalJson.length.toString(), indexed["chars"]!!.jsonPrimitive.content)
        assertTrue(indexed["hint"]!!.jsonPrimitive.content.contains("context_search"))
        assertFalse(parsed.containsKey("_truncated"))
    }

    @Test
    fun `compact payload remains valid json and marks unindexed truncation`() {
        val payload = buildJsonObject {
            put("retrievedAt", "2026-12-16T00:00:00Z")
            put(
                "items",
                buildJsonArray {
                    repeat(3) { index ->
                        add(
                            buildJsonObject {
                                put("id", "id$index")
                                put("index", index + 1)
                                put("title", "Title $index")
                                put("url", "https://example.com/$index")
                                put("text", "x".repeat(20_000))
                            }
                        )
                    }
                }
            )
        }
        val compacted = compactSearchWebPayload(
            payload = payload,
            originalChars = payload.toString().length,
            maxChars = SEARCH_WEB_COMPACT_TARGET_CHARS,
            sourceId = null,
        )
        val parsed = JsonInstant.parseToJsonElement(compacted).jsonObject
        assertEquals(3, parsed["items"]!!.jsonArray.size)
        assertEquals(true, parsed["_truncated"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(parsed.containsKey("_indexed"))
    }

    @Test
    fun `zero text budget omits text placeholders and empty optional arrays`() {
        val payload = buildJsonObject {
            put("answer", "a".repeat(500))
            put(
                "items",
                buildJsonArray {
                    repeat(5) { index ->
                        add(
                            buildJsonObject {
                                put("id", "id$index")
                                put("index", index + 1)
                                put("title", "Title $index")
                                put("url", "https://example.com/$index")
                                put("text", "x".repeat(400))
                                put("highlights", buildJsonArray { add(JsonPrimitive("h".repeat(300))) })
                            }
                        )
                    }
                }
            )
            put(
                "images",
                buildJsonArray {
                    repeat(10) { add(JsonPrimitive("https://example.com/$it.png")) }
                }
            )
        }

        val compacted = compactSearchWebPayload(
            payload = payload,
            originalChars = payload.toString().length,
            maxChars = 720,
            sourceId = null,
        )

        assertTrue(compacted.length <= 720)
        val parsed = JsonInstant.parseToJsonElement(compacted).jsonObject
        assertFalse(parsed.containsKey("answer"))
        assertFalse(parsed.containsKey("images"))
        parsed["items"]!!.jsonArray.forEach { item ->
            assertFalse(item.jsonObject.containsKey("text"))
            assertFalse(item.jsonObject.containsKey("highlights"))
        }
    }

    @Test
    fun `compaction removes highlights already present in retained text and duplicate highlights`() {
        val payload = buildJsonObject {
            put(
                "items",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", "id0")
                            put("index", 1)
                            put("title", "Duplicate highlights")
                            put("url", "https://example.com/0")
                            put("text", "alpha beta ".repeat(150))
                            put(
                                "highlights",
                                buildJsonArray {
                                    add(JsonPrimitive("alpha beta alpha beta"))
                                    add(JsonPrimitive("UNIQUE highlight"))
                                    add(JsonPrimitive("UNIQUE   highlight"))
                                }
                            )
                        }
                    )
                }
            )
        }

        val compacted = compactSearchWebPayload(
            payload = payload,
            originalChars = payload.toString().length,
            maxChars = 4_096,
            sourceId = null,
        )

        val highlights = JsonInstant.parseToJsonElement(compacted)
            .jsonObject["items"]!!.jsonArray.single().jsonObject["highlights"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("UNIQUE highlight"), highlights)
    }

    @Test
    fun `search results drop redundant highlights before context compaction`() {
        val payload = buildJsonObject {
            put(
                "items",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("text", "alpha beta gamma")
                            put(
                                "highlights",
                                buildJsonArray {
                                    add(JsonPrimitive("alpha beta"))
                                    add(JsonPrimitive("alpha   beta"))
                                    add(JsonPrimitive("  "))
                                }
                            )
                        }
                    )
                    add(
                        buildJsonObject {
                            put("text", "alphabet soup")
                            put("highlights", buildJsonArray { add(JsonPrimitive("alpha")) })
                        }
                    )
                    add(
                        buildJsonObject {
                            put("text", "different body")
                            put(
                                "highlights",
                                buildJsonArray {
                                    add(JsonPrimitive("unique snippet"))
                                    add(JsonPrimitive("unique   snippet"))
                                }
                            )
                        }
                    )
                }
            )
        }

        val deduped = dedupeSearchHighlights(payload)
        val items = deduped["items"]!!.jsonArray.map { it.jsonObject }

        assertFalse(items[0].containsKey("highlights"))
        assertEquals(listOf("alpha"), items[1]["highlights"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("unique snippet"), items[2]["highlights"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
}
