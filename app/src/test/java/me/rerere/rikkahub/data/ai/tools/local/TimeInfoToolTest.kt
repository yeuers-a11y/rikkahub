package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeInfoToolTest {

    @Test
    fun `time info returns compact date and time fields without duplicated calendar copies`() = runBlocking {
        val output = buildTimeInfoTool().execute(buildJsonObject {}).single() as UIMessagePart.Text
        val json = JsonInstant.parseToJsonElement(output.text).jsonObject

        val date = json["date"]!!.jsonPrimitive.content
        val time = json["time"]!!.jsonPrimitive.content
        val datetime = json["datetime"]!!.jsonPrimitive.content
        assertTrue(date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        assertTrue(time.matches(Regex("\\d{2}:\\d{2}:\\d{2}")))
        assertEquals(date, datetime.take(10))
        assertEquals(8, json.size)
        assertFalse(json.containsKey("year"))
        assertFalse(json.containsKey("month"))
        assertFalse(json.containsKey("day"))
        assertFalse(json.containsKey("weekday_en"))
        assertTrue(json["weekday"]!!.jsonPrimitive.content.isNotBlank())
        assertTrue(json["weekday_index"]!!.jsonPrimitive.int in 1..7)
        assertTrue(json["timestamp_ms"]!!.jsonPrimitive.content.toLong() > 0)
    }
}
