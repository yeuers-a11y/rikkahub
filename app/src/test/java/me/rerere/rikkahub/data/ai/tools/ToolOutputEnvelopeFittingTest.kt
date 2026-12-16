package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputEnvelopeFittingTest {

    private fun codeModePayload(): JsonObject = buildJsonObject {
        put("ok", true)
        put("stdout", "stdout line\n".repeat(1_500))
        put("stderr", "stderr line\n".repeat(500))
        put("result", "result payload ".repeat(800))
        put("variables", buildJsonObject {
            repeat(20) { index ->
                put("var_$index", "list[${index + 1}] " + "x".repeat(200))
            }
        })
        put("toolCallCount", 3)
        put("failedToolCalls", buildJsonArray {
            add(buildJsonObject {
                put("name", "workspace_read")
                put("error", "not found")
            })
        })
        put("stagedActions", buildJsonArray {
            repeat(3) { index ->
                add(buildJsonObject {
                    put("index", index)
                    put("name", "workspace_write")
                    put("arguments", buildJsonObject {
                        put("path", "notes/result_$index.txt")
                        put("content", "draft $index")
                    })
                    put("summary", "write result $index")
                    put("requiresApproval", true)
                })
            }
        })
        put("emittedFiles", buildJsonArray {
            add(buildJsonObject {
                put("kind", "document")
                put("path", "/workspace/notes/report.csv")
                put("fileName", "report.csv")
            })
        })
    }

    private fun searchToolsPayload(
        toolCount: Int = 6,
        withParameters: Boolean = true,
        instructionChars: Int = 2_400,
        withExtras: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("totalDeferred", 40)
        put("matchedTotal", toolCount)
        put("detail", "full")
        put("serverInstructions", buildJsonObject {
            put("Finance", "server rule ".repeat(instructionChars / 12))
        })
        put("unmatchedNames", buildJsonArray {
            add(buildJsonObject {
                put("name", "mcp__Finance__missing_tool")
                put("reason", "not found")
            })
        })
        put("tools", buildJsonArray {
            repeat(toolCount) { index ->
                add(buildJsonObject {
                    put("name", "mcp__Finance__tool_$index")
                    put("server", "Finance")
                    put("shortName", "tool_$index")
                    put("readOnly", true)
                    put("summary", "Summary for tool $index")
                    put("signature", "tool_$index(q: str, limit?: int) -> list")
                    put("description", "Detailed description for tool $index. ".repeat(18))
                    if (withParameters) {
                        put("parameters", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("q", buildJsonObject {
                                    put("type", "string")
                                    put("description", "query parameter ".repeat(8))
                                })
                                put("limit", buildJsonObject { put("type", "integer") })
                            })
                        })
                    }
                })
            }
        })
        if (withExtras) {
            put("resources", buildJsonArray {
                add(buildJsonObject {
                    put("server", "Finance")
                    put("uri", "finance://reports/2025")
                    put("name", "Annual report")
                    put("description", "Resource description ".repeat(12))
                })
            })
            put("resourcesHint", "Read resource.")
        }
    }

    private fun callToolBatchPayload(
        itemCount: Int = 4,
    ): JsonObject = buildJsonObject {
        put("batch", true)
        put("total", itemCount)
        put("succeeded", itemCount)
        put("results", buildJsonArray {
            repeat(itemCount) { index ->
                add(buildJsonObject {
                    put("name", "mcp__Finance__tool_$index")
                    put("ok", true)
                    put("result", buildJsonObject {
                        put("repo", "repo-$index")
                        put("items", buildJsonArray {
                            repeat(60) { item ->
                                add(buildJsonObject {
                                    put("id", item)
                                    put("text", "payload-$index-$item ".repeat(8))
                                })
                            }
                        })
                    })
                })
            }
        })
    }

    @Test
    fun `code mode keeps ok and control arrays under a tight step budget`() {
        val metadata = buildJsonObject {
            put("codeMode", buildJsonObject { put("reusedSession", true) })
        }
        val payload = codeModePayload()
        val output = listOf(UIMessagePart.Text(payload.toString(), metadata = metadata))

        val bounded = fitCodeModeOutputToChars(output, maxChars = 2_048)

        val textPart = bounded.single() as UIMessagePart.Text
        assertTrue(textPart.text.length <= 2_048)
        assertEquals(metadata, textPart.metadata)
        val json = JsonInstant.parseToJsonElement(textPart.text).jsonObject
        assertEquals(true, json["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, json["outputTruncated"]!!.jsonPrimitive.boolean)
        assertEquals(3, json["stagedActions"]!!.jsonArray.size)
        assertEquals(1, json["emittedFiles"]!!.jsonArray.size)
        assertEquals(
            "workspace_write",
            json["stagedActions"]!!.jsonArray.first().jsonObject["name"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "report.csv",
            json["emittedFiles"]!!.jsonArray.first().jsonObject["fileName"]!!.jsonPrimitive.content,
        )
        assertEquals(true, json["variablesOmitted"]!!.jsonPrimitive.boolean)
        assertTrue(json["stdout"]!!.jsonPrimitive.content.length < 1_000)
    }

    @Test
    fun `code mode drops part of oversized staged actions only as a last resort`() {
        val payload = buildJsonObject {
            put("ok", true)
            put("stdout", "x".repeat(2_000))
            put("stagedActions", buildJsonArray {
                repeat(12) { index ->
                    add(buildJsonObject {
                        put("index", index)
                        put("name", "workspace_write")
                        put("arguments", buildJsonObject {
                            put("path", "notes/file_$index.txt")
                            put("content", "payload ".repeat(20))
                        })
                    })
                }
            })
        }

        val bounded = fitCodeModeOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 900)
        val text = (bounded.single() as UIMessagePart.Text).text
        assertTrue(text.length <= 900)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertEquals(true, json["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, json["outputTruncated"]!!.jsonPrimitive.boolean)
        val kept = json["stagedActions"]?.jsonArray?.size ?: 0
        val omitted = json["stagedActionsOmitted"]?.jsonPrimitive?.int ?: 0
        assertTrue(kept in 1..11)
        assertEquals(12, kept + omitted)
    }

    @Test
    fun `code mode stays valid JSON across small budgets`() {
        val payload = codeModePayload().toString()
        for (budget in listOf(2, 8, 16, 64, 256, 1_024, 4_096, 16_384)) {
            val bounded = fitCodeModeOutputToChars(listOf(UIMessagePart.Text(payload)), maxChars = budget)
            val text = (bounded.single() as UIMessagePart.Text).text
            assertTrue("budget=$budget length=${text.length}", text.length <= budget)
            assertTrue("budget=$budget", JsonInstant.parseToJsonElement(text) is JsonObject)
        }
    }

    @Test
    fun `search tools keeps valid JSON and explicit omission markers under budget`() {
        val payload = searchToolsPayload()
        val originalTools = payload["tools"]!!.jsonArray.size
        val bounded = fitSearchToolsOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 3_000)

        val text = (bounded.single() as UIMessagePart.Text).text
        assertTrue(text.length <= 3_000)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertEquals(true, json["detailTrimmed"]!!.jsonPrimitive.boolean)
        assertEquals(40, json["totalDeferred"]!!.jsonPrimitive.int)

        val kept = json["tools"]!!.jsonArray
        val omitted = json["toolsOmitted"]?.jsonPrimitive?.int ?: 0
        assertTrue(kept.size >= 1)
        assertEquals(originalTools, kept.size + omitted)
        kept.forEach { entry ->
            assertTrue(entry.jsonObject["name"]!!.jsonPrimitive.content.startsWith("mcp__Finance__"))
        }
        assertTrue(
            json["extrasOmitted"]?.jsonPrimitive?.boolean == true ||
                json.containsKey("resources"),
        )
    }

    @Test
    fun `search tools compacts full entries by dropping parameters before losing all tools`() {
        val payload = searchToolsPayload(
            toolCount = 1,
            withParameters = true,
            instructionChars = 0,
            withExtras = false,
        )
        val bounded = fitSearchToolsOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 900)

        val text = (bounded.single() as UIMessagePart.Text).text
        assertTrue(text.length <= 900)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertEquals("compact", json["detail"]!!.jsonPrimitive.content)
        assertEquals("full", json["requestedDetail"]!!.jsonPrimitive.content)
        assertEquals(true, json["detailTrimmed"]!!.jsonPrimitive.boolean)
        assertEquals(1, json["tools"]!!.jsonArray.size)
        val tool = json["tools"]!!.jsonArray.single().jsonObject
        assertEquals("mcp__Finance__tool_0", tool["name"]!!.jsonPrimitive.content)
        assertFalse(tool.containsKey("parameters"))
        assertEquals(true, tool["parametersOmitted"]!!.jsonPrimitive.boolean)
        assertTrue(tool.containsKey("signature"))
    }

    @Test
    fun `search tools omits server instructions with marker when budget is exhausted`() {
        val payload = searchToolsPayload(
            toolCount = 1,
            withParameters = false,
            instructionChars = 4_000,
            withExtras = false,
        )
        val bounded = fitSearchToolsOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 600)

        val text = (bounded.single() as UIMessagePart.Text).text
        assertTrue(text.length <= 600)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertFalse(json.containsKey("serverInstructions"))
        assertEquals(true, json["serverInstructionsOmitted"]!!.jsonPrimitive.boolean)
        val kept = json["tools"]!!.jsonArray.size
        val omitted = json["toolsOmitted"]?.jsonPrimitive?.int ?: 0
        assertEquals(1, kept + omitted)
        assertEquals(1, kept)
    }

    @Test
    fun `search tools stays valid JSON across small budgets`() {
        val payload = searchToolsPayload().toString()
        for (budget in listOf(2, 8, 16, 64, 256, 1_024, 4_096, 16_384)) {
            val bounded = fitSearchToolsOutputToChars(listOf(UIMessagePart.Text(payload)), maxChars = budget)
            val text = (bounded.single() as UIMessagePart.Text).text
            assertTrue("budget=$budget length=${text.length}", text.length <= budget)
            assertTrue("budget=$budget", JsonInstant.parseToJsonElement(text) is JsonObject)
        }
    }

    @Test
    fun `call tool batch compacts oversized results while keeping every item outcome`() {
        val payload = callToolBatchPayload()
        val fitted = fitCallToolBatchOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 4_000)
        val text = (fitted!!.single() as UIMessagePart.Text).text

        assertTrue(text.length <= 4_000)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertEquals(true, json["batch"]!!.jsonPrimitive.boolean)
        assertEquals(4, json["total"]!!.jsonPrimitive.int)
        assertEquals(4, json["succeeded"]!!.jsonPrimitive.int)
        val results = json["results"]!!.jsonArray
        assertEquals(4, results.size)
        results.forEachIndexed { index, element ->
            val item = element.jsonObject
            assertEquals("mcp__Finance__tool_$index", item["name"]!!.jsonPrimitive.content)
            assertEquals(true, item["ok"]!!.jsonPrimitive.boolean)
        }
        assertTrue(results.any { it.jsonObject["resultTruncated"]?.jsonPrimitive?.boolean == true })
        assertFalse(json.containsKey("resultsOmitted"))
    }

    @Test
    fun `call tool batch omits entries with explicit marker only when budget is exhausted`() {
        val payload = callToolBatchPayload(itemCount = 6)
        val fitted = fitCallToolBatchOutputToChars(listOf(UIMessagePart.Text(payload.toString())), maxChars = 320)
        val text = (fitted!!.single() as UIMessagePart.Text).text

        assertTrue(text.length <= 320)
        val json = JsonInstant.parseToJsonElement(text).jsonObject
        assertEquals(true, json["batch"]!!.jsonPrimitive.boolean)
        val kept = json["results"]!!.jsonArray.size
        val omitted = json["resultsOmitted"]?.jsonPrimitive?.int ?: 0
        assertEquals(6, kept + omitted)
        assertTrue(kept in 0..5)
        assertTrue(json.containsKey("hint"))
    }

    @Test
    fun `call tool batch fitter ignores single call output and stays valid across budgets`() {
        val single = listOf(UIMessagePart.Text("""{"lines":[1,2,3],"repo":"alpha"}"""))
        assertEquals(null, fitCallToolBatchOutputToChars(single, maxChars = 10))

        val payload = callToolBatchPayload().toString()
        for (budget in listOf(2, 8, 16, 64, 256, 1_024, 4_096, 16_384)) {
            val fitted = fitCallToolBatchOutputToChars(listOf(UIMessagePart.Text(payload)), maxChars = budget)
            val text = (fitted!!.single() as UIMessagePart.Text).text
            assertTrue("budget=$budget length=${text.length}", text.length <= budget)
            assertTrue("budget=$budget", JsonInstant.parseToJsonElement(text) is JsonObject)
        }
    }

    @Test
    fun `step budget applies protected fitters and caps total output`() = runTest {
        val budget = StepToolOutputBudget(maxChars = 4_000)
        budget.beginStep(toolCallCount = 2)

        val codeOutput = listOf(UIMessagePart.Text(codeModePayload().toString()))
        val searchOutput = listOf(UIMessagePart.Text(searchToolsPayload().toString()))

        val boundedCode = applyStepToolOutputBudget(budget, codeOutput) { allowed ->
            fitCodeModeOutputToChars(codeOutput, allowed)
        }
        val boundedSearch = applyStepToolOutputBudget(budget, searchOutput) { allowed ->
            fitSearchToolsOutputToChars(searchOutput, allowed)
        }

        val total = toolOutputTextChars(boundedCode) + toolOutputTextChars(boundedSearch)
        assertTrue("total=$total", total <= 4_000)
        val codeJson = JsonInstant.parseToJsonElement((boundedCode.single() as UIMessagePart.Text).text).jsonObject
        val searchJson = JsonInstant.parseToJsonElement((boundedSearch.single() as UIMessagePart.Text).text).jsonObject
        assertEquals(true, codeJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, codeJson["outputTruncated"]!!.jsonPrimitive.boolean)
        assertTrue(searchJson["tools"] is JsonArray)
        assertEquals(true, searchJson["detailTrimmed"]!!.jsonPrimitive.boolean)
    }
}
