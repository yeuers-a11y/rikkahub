package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCompletionsPromptCacheTest {
    private fun messages(raw: String): JsonArray = Json.parseToJsonElement(raw).jsonArray

    private fun JsonArray.hasBreakpoint(index: Int): Boolean {
        val content = this[index].jsonObject["content"]
        return content is JsonArray && (content.last() as JsonObject).containsKey("cache_control")
    }

    @Test
    fun `marks system, second to last user and last message`() {
        val result = messages(
            """
            [
              {"role":"system","content":"sys"},
              {"role":"user","content":"q1"},
              {"role":"assistant","content":"a1"},
              {"role":"user","content":[{"type":"text","text":"q2"},{"type":"text","text":"more"}]},
              {"role":"assistant","content":null,"tool_calls":[]},
              {"role":"tool","tool_call_id":"t","content":"result"}
            ]
            """
        ).withAnthropicCacheBreakpoints()

        assertTrue(result.hasBreakpoint(0))
        assertTrue(result.hasBreakpoint(1))
        assertFalse(result.hasBreakpoint(3))
        assertTrue(result.hasBreakpoint(5))
        // 字符串内容改成单个 text 块，原文不变
        assertEquals("sys", result[0].jsonObject["content"]!!.jsonArray[0].jsonObject["text"].toString().trim('"'))
        // 数组内容只在最后一块加断点
        val userBlocks = result[3].jsonObject["content"]!!.jsonArray
        assertFalse(userBlocks[0].jsonObject.containsKey("cache_control"))
    }

    @Test
    fun `skips empty content`() {
        val result = messages("""[{"role":"assistant","content":null}]""").withAnthropicCacheBreakpoints()
        assertEquals(messages("""[{"role":"assistant","content":null}]"""), result)
    }

    @Test
    fun `detects claude model ids`() {
        assertTrue(isClaudeModelId("anthropic/claude-sonnet-4.5"))
        assertFalse(isClaudeModelId("openai/gpt-5"))
    }

    @Test
    fun `layered system blocks mark both static prefix and dynamic tail within 4 breakpoints`() {
        val result = messages(
            """
            [
              {"role":"system","content":[{"type":"text","text":"static"},{"type":"text","text":"dynamic"}]},
              {"role":"user","content":"q1"},
              {"role":"assistant","content":"a1"},
              {"role":"user","content":"q2"}
            ]
            """
        ).withAnthropicCacheBreakpoints()

        val sysBlocks = result[0].jsonObject["content"]!!.jsonArray
        assertEquals(2, sysBlocks.size)
        assertTrue(sysBlocks[0].jsonObject.containsKey("cache_control"))
        assertTrue(sysBlocks[1].jsonObject.containsKey("cache_control"))
        assertTrue(result.hasBreakpoint(1))
        assertTrue(result.hasBreakpoint(3))

        val totalBreakpoints = result.sumOf { msg ->
            val content = msg.jsonObject["content"] as? JsonArray ?: return@sumOf 0
            content.count { it.jsonObject.containsKey("cache_control") }
        }
        assertEquals(4, totalBreakpoints)
    }
}
