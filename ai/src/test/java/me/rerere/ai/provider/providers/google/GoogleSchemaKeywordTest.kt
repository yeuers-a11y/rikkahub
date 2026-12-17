package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleSchemaKeywordTest {
    @Test
    fun `parameter names that look like keywords are kept`() {
        val schema = Json.parseToJsonElement(
            """
            {"type":"object","additionalProperties":false,
             "properties":{
               "format":{"type":"string","enum":["json","csv"]},
               "date":{"type":"string","format":"date"}
             },
             "required":["format"]}
            """.trimIndent()
        )
        val cleaned = schema.removeSchemaKeywords(listOf("format", "enum", "additionalProperties")).jsonObject
        val properties = cleaned["properties"]!!.jsonObject

        assertFalse(cleaned.containsKey("additionalProperties"))
        assertTrue(properties.containsKey("format"))
        assertFalse(properties["format"]!!.jsonObject.containsKey("enum"))
        assertFalse(properties["date"]!!.jsonObject.containsKey("format"))
        assertEquals(setOf("format", "date"), properties.keys)
    }
}
