package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalToolOptionTest {
    @Test
    fun `removed local tools in stored assistants are skipped`() {
        val json = """
            {"localTools":[
                {"type":"javascript_engine"},
                {"type":"clipboard"},
                {"type":"phone_use"},
                {"type":"ask_user"}
            ]}
        """.trimIndent()
        val assistant = JsonInstant.decodeFromString<Assistant>(json)
        assertEquals(listOf(LocalToolOption.JavascriptEngine, LocalToolOption.AskUser), assistant.localTools)
    }

    @Test
    fun `local tools round trip`() {
        val assistant = Assistant()
        val decoded = JsonInstant.decodeFromString<Assistant>(JsonInstant.encodeToString(assistant))
        assertEquals(assistant.localTools, decoded.localTools)
    }
}
