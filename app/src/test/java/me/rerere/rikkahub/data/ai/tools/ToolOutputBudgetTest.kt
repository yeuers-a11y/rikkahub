package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputBudgetTest {

    @Test
    fun `step budget caps the sum and reuses allowance left by smaller outputs`() = runTest {
        val budget = StepToolOutputBudget(maxChars = 3_000)
        budget.beginStep(toolCallCount = 3)

        suspend fun consume(rawChars: Int): Int {
            val output = listOf(UIMessagePart.Text("x".repeat(rawChars)))
            val bounded = applyStepToolOutputBudget(budget, output) { output }
            return toolOutputTextChars(bounded)
        }

        assertEquals(100, consume(100))
        assertEquals(1_900, consume(5_000))
        assertEquals(1_000, consume(5_000))

        budget.beginStep(toolCallCount = 2)
        assertEquals(1_500, consume(5_000))
        assertEquals(1_500, consume(5_000))
    }

    @Test
    fun `step budget still caps outputs when no call count was planned`() = runTest {
        val budget = StepToolOutputBudget(maxChars = 1_000)
        budget.beginStep(toolCallCount = 0)

        suspend fun consume(rawChars: Int): List<UIMessagePart> {
            val output = listOf(UIMessagePart.Text("x".repeat(rawChars)))
            return applyStepToolOutputBudget(budget, output) { output }
        }

        assertEquals(400, toolOutputTextChars(consume(400)))
        assertEquals(600, toolOutputTextChars(consume(4_000)))
        val exhausted = consume(500)
        val marker = exhausted.filterIsInstance<UIMessagePart.Text>().single().text
        assertEquals(stepBudgetExhaustedMarker(500), marker)
        // 标记不占预算，下一步重新开始时额度完整
        budget.beginStep(toolCallCount = 1)
        assertEquals(800, toolOutputTextChars(consume(800)))
    }

    @Test
    fun `zero text budget preserves non text parts`() = runTest {
        val budget = StepToolOutputBudget(maxChars = 0)
        budget.beginStep(toolCallCount = 1)
        val image = UIMessagePart.Image("file:///tmp/chart.png")
        val output = listOf(UIMessagePart.Text("a".repeat(500)), image)

        val bounded = applyStepToolOutputBudget(
            budget,
            output,
        ) { output }

        assertTrue(bounded.filterIsInstance<UIMessagePart.Image>().single() === image)
        assertEquals(
            stepBudgetExhaustedMarker(500),
            bounded.filterIsInstance<UIMessagePart.Text>().single().text,
        )
    }

    @Test
    fun `small budget keeps JSON valid and bounds plain text`() {
        val payload = buildJsonObject {
            put("summary", "x".repeat(2_000))
            put(
                "items",
                buildJsonArray {
                    repeat(50) { index ->
                        add(
                            buildJsonObject {
                                put("id", index)
                                put("body", "y".repeat(120))
                            }
                        )
                    }
                }
            )
        }.toString()

        val jsonBounded = boundToolOutputToChars(listOf(UIMessagePart.Text(payload)), maxChars = 512)
        val jsonText = (jsonBounded.single() as UIMessagePart.Text).text
        assertTrue(jsonText.length <= 512)
        assertTrue(JsonInstant.parseToJsonElement(jsonText) is JsonObject)

        val tinyJson = boundToolOutputToChars(listOf(UIMessagePart.Text(payload)), maxChars = 8)
        assertEquals("{}", (tinyJson.single() as UIMessagePart.Text).text)

        val plain = "h".repeat(3_000) + "TAIL_MARKER"
        val plainBounded = boundToolOutputToChars(listOf(UIMessagePart.Text(plain)), maxChars = 512)
        val plainText = (plainBounded.single() as UIMessagePart.Text).text
        assertTrue(plainText.length <= 512)
        assertTrue(plainText.contains("[truncated"))
        assertTrue(plainText.endsWith("TAIL_MARKER"))
    }

    @Test
    fun `text character count includes separators between text parts`() {
        assertEquals(
            7,
            toolOutputTextChars(
                listOf(
                    UIMessagePart.Text("abc"),
                    UIMessagePart.Image("file:///tmp/a.png"),
                    UIMessagePart.Text("def"),
                )
            ),
        )
    }
}
