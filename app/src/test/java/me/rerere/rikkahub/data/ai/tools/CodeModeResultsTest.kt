package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.CodeModeEmittedMediaMetadata
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.ui.components.message.tools.resolveEmittedFilePaths
import me.rerere.rikkahub.ui.components.message.tools.resolveEmittedImageCaptions
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeResultsTest {
    private fun result(
        variables: JsonObject?,
        includeVariablesInPayload: Boolean,
    ) = CodeModeExecutionResult(
        ok = true,
        language = CodeModeLanguage.PYTHON,
        stdout = "",
        stderr = "",
        result = JsonPrimitive(1),
        reusedSession = true,
        variables = variables,
        includeVariablesInPayload = includeVariablesInPayload,
    )

    @Test
    fun `session state stays in metadata when unchanged and is omitted from model text`() {
        val variables = buildJsonObject { put("rows", "list[3]") }
        val part = result(variables, includeVariablesInPayload = false).toMessageParts().single() as UIMessagePart.Text
        val payload = JsonInstant.parseToJsonElement(part.text).jsonObject

        assertFalse(payload.containsKey("language"))
        assertFalse(payload.containsKey("reusedSession"))
        assertFalse(payload.containsKey("variables"))

        val metadata = part.metadataAs<CodeModeMetadata>()!!
        assertEquals(true, metadata.reusedSession)
        assertEquals(variables, metadata.variables)
    }

    @Test
    fun `changed variables remain in model text`() {
        val variables = buildJsonObject { put("rows", "list[4]") }
        val part = result(variables, includeVariablesInPayload = true).toMessageParts().single() as UIMessagePart.Text
        val payload = JsonInstant.parseToJsonElement(part.text).jsonObject

        assertFalse(payload.containsKey("language"))
        assertEquals(variables, payload["variables"])
        assertEquals(variables, part.metadataAs<CodeModeMetadata>()!!.variables)
    }

    @Test
    fun `variable payload decision sends first snapshot then changed and removed entries only`() {
        val first = buildJsonObject {
            put("rows", "list[3]")
            put("total", "int")
        }
        val changed = buildJsonObject {
            put("rows", "list[4]")
            put("total", "int")
            put("label", "str[2]")
        }
        val empty = buildJsonObject {}

        val initial = decideVariablesPayload(previousVariables = null, variables = first, reusedSession = false)
        assertTrue(initial.includeInPayload)
        assertEquals(first, initial.payloadVariables)
        assertEquals(first, initial.snapshot)

        val initialEmpty = decideVariablesPayload(previousVariables = null, variables = empty, reusedSession = false)
        assertFalse(initialEmpty.includeInPayload)

        val unchanged = decideVariablesPayload(
            previousVariables = initial.snapshot,
            variables = first,
            reusedSession = true,
        )
        assertFalse(unchanged.includeInPayload)
        assertNull(unchanged.payloadVariables)
        assertTrue(unchanged.removedVariables.isEmpty())

        val updated = decideVariablesPayload(
            previousVariables = initial.snapshot,
            variables = changed,
            reusedSession = true,
        )
        assertTrue(updated.includeInPayload)
        assertEquals(
            buildJsonObject {
                put("rows", "list[4]")
                put("label", "str[2]")
            },
            updated.payloadVariables,
        )
        assertTrue(updated.removedVariables.isEmpty())

        val cleared = decideVariablesPayload(
            previousVariables = updated.snapshot,
            variables = empty,
            reusedSession = true,
        )
        assertTrue(cleared.includeInPayload)
        assertEquals(empty, cleared.payloadVariables)
        assertEquals(listOf("label", "rows", "total"), cleared.removedVariables)

        val stillEmpty = decideVariablesPayload(
            previousVariables = cleared.snapshot,
            variables = empty,
            reusedSession = true,
        )
        assertFalse(stillEmpty.includeInPayload)

        val missing = decideVariablesPayload(
            previousVariables = cleared.snapshot,
            variables = null,
            reusedSession = true,
        )
        assertFalse(missing.includeInPayload)
        assertEquals(cleared.snapshot, missing.snapshot)
    }

    @Test
    fun `metadata keeps full variables while model payload gets only the delta`() {
        val full = buildJsonObject {
            put("rows", "list[4]")
            put("total", "int")
            put("label", "str[2]")
        }
        val delta = buildJsonObject { put("rows", "list[4]") }
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonPrimitive(1),
            reusedSession = true,
            variables = full,
            variablesForPayload = delta,
            removedVariables = listOf("label"),
        )
        val part = result.toMessageParts().single() as UIMessagePart.Text
        val payload = JsonInstant.parseToJsonElement(part.text).jsonObject

        assertEquals(delta, payload["variables"])
        assertEquals(
            listOf("label"),
            payload["variablesRemoved"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(full, part.metadataAs<CodeModeMetadata>()!!.variables)
    }

    @Test
    fun `failed tool trace errors are compact in payload but full in metadata`() {
        val longError = "E".repeat(5_000)
        val result = CodeModeExecutionResult(
            ok = false,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            toolCalls = listOf(CodeModeToolTrace(name = "tool", durationMs = 1, ok = false, error = longError)),
        )
        val part = result.toMessageParts().single() as UIMessagePart.Text
        val payload = JsonInstant.parseToJsonElement(part.text).jsonObject
        val payloadError = payload["failedToolCalls"]!!.jsonArray
            .single().jsonObject["error"]!!.jsonPrimitive.content

        assertEquals(513, payloadError.length)
        assertTrue(payloadError.endsWith("…"))

        val metadata = part.metadataAs<CodeModeMetadata>()!!
        val metaError = metadata.toolCalls!!.single().error!!
        assertEquals(2_048 + "... [5000 chars]".length, metaError.length)
    }

    @Test
    fun `top level error suppresses duplicate failed trace error`() {
        val repeatedError = "upstream request timed out"
        val result = CodeModeExecutionResult(
            ok = false,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            error = "tool execution failed: $repeatedError",
            toolCalls = listOf(
                CodeModeToolTrace(
                    name = "mcp__fin__query",
                    durationMs = 1,
                    ok = false,
                    error = "[timeout] $repeatedError",
                ),
                CodeModeToolTrace(
                    name = "mcp__fin__write",
                    durationMs = 2,
                    ok = false,
                    error = "permission denied",
                ),
            ),
        )

        val failed = result.toPayloadJson()["failedToolCalls"]!!.jsonArray

        assertEquals(2, failed.size)
        assertFalse(failed[0].jsonObject.containsKey("error"))
        assertEquals("permission denied", failed[1].jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `code mode labels are normalized and bounded`() {
        val longLabel = "  first\n line\tsecond " + "x".repeat(500)

        val bounded = normalizeCodeModeLabel(longLabel)

        assertEquals(MAX_CODE_MODE_LABEL_CHARS, bounded.length)
        assertTrue(bounded.startsWith("first line second x"))
        assertTrue(bounded.endsWith("…"))
        assertFalse(bounded.contains('\n'))
        assertEquals("short label", normalizeCodeModeLabel(" short \n label "))
    }

    @Test
    fun `payload caps staged summaries and emitted captions`() {
        val longLabel = "  very\nlong label " + "y".repeat(5_000)
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            stagedActions = listOf(
                StagedToolAction(index = 0, name = "tool", summary = longLabel)
            ),
            emittedFiles = listOf(
                EmittedWorkspaceArtifact(
                    kind = "file",
                    path = "/workspace/report.txt",
                    fileName = "report.txt",
                    caption = longLabel,
                )
            ),
        )

        val payload = result.toPayloadJson()
        val summary = payload["stagedActions"]!!.jsonArray.single().jsonObject["summary"]!!.jsonPrimitive.content
        val caption = payload["emittedFiles"]!!.jsonArray.single().jsonObject["caption"]!!.jsonPrimitive.content

        assertEquals(MAX_CODE_MODE_LABEL_CHARS, summary.length)
        assertEquals(MAX_CODE_MODE_LABEL_CHARS, caption.length)
        assertTrue(summary.startsWith("very long label y"))
        assertTrue(caption.endsWith("…"))
    }

    @Test
    fun `stdout mirroring the final result is sent once`() {
        val duplicatedObject = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = """{"rows": 3}""" + "\n",
            stderr = "",
            result = buildJsonObject { put("rows", 3) },
        )
        val duplicatedString = duplicatedObject.copy(
            stdout = "report ready\n",
            result = JsonPrimitive("report ready"),
        )

        val objectPayload = duplicatedObject.toPayloadJson()
        assertFalse(objectPayload.containsKey("stdout"))
        assertEquals(3, objectPayload["result"]!!.jsonObject["rows"]!!.jsonPrimitive.int)

        val stringPayload = duplicatedString.toPayloadJson()
        assertFalse(stringPayload.containsKey("stdout"))
        assertEquals("report ready", stringPayload["result"]!!.jsonPrimitive.content)
    }

    @Test
    fun `stdout with additional log lines is preserved`() {
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "starting\n" + """{"rows": 3}""",
            stderr = "",
            result = buildJsonObject { put("rows", 3) },
        )

        val payload = result.toPayloadJson()

        assertEquals("starting\n{\"rows\": 3}", payload["stdout"]!!.jsonPrimitive.content)
        assertEquals(3, payload["result"]!!.jsonObject["rows"]!!.jsonPrimitive.int)
    }

    @Test
    fun `emitted file name is omitted when already present at the end of path`() {
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            emittedFiles = listOf(
                EmittedWorkspaceArtifact(
                    kind = "file",
                    path = "/workspace/report.txt",
                    fileName = "report.txt",
                ),
                EmittedWorkspaceArtifact(
                    kind = "image",
                    path = "/workspace/chart.png",
                    fileName = "季度报表.png",
                ),
            ),
        )

        val files = result.toPayloadJson()["emittedFiles"]!!.jsonArray

        assertFalse(files[0].jsonObject.containsKey("fileName"))
        assertEquals("季度报表.png", files[1].jsonObject["fileName"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unexpected exit error does not repeat captured stderr`() {
        val stderr = "Traceback:\n" + "E".repeat(10_000)

        val error = formatUnexpectedExitError(stderr, exitCode = 137)

        assertFalse(error.contains("Traceback"))
        assertTrue(error.contains("exitCode=137"))
        assertEquals(
            "Process exited unexpectedly without returning a result",
            formatUnexpectedExitError("", exitCode = null),
        )
    }

    @Test
    fun `oversized mirrored stdout is not compacted separately from result`() = runTest {
        val value = "R".repeat(40_000)
        val raw = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = value,
            stderr = "",
            result = JsonPrimitive(value),
        )
        val compactedFields = mutableListOf<String>()

        val compacted = raw.compactOversizedFields(maxEnvelopeChars = 1_024) { field, text ->
            compactedFields += field
            "[compacted:$field:${text.length}]"
        }
        val payload = compacted.toPayloadJson()

        assertEquals(listOf("result"), compactedFields)
        assertFalse(payload.containsKey("stdout"))
        assertEquals("[compacted:result:40002]", payload["result"]!!.jsonPrimitive.content)
    }

    @Test
    fun `dropping variables for the budget marks them as not delivered`() = runTest {
        val variables = buildJsonObject {
            repeat(40) { index -> put("v$index", "x".repeat(100)) }
        }
        val raw = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonPrimitive(1),
            reusedSession = true,
            variables = variables,
            includeVariablesInPayload = true,
        )

        val compacted = raw.compactOversizedFields(maxEnvelopeChars = 1_024) { field, _ -> "[$field]" }
        val payload = compacted.toPayloadJson()

        assertFalse(payload.containsKey("variables"))
        assertEquals(true, payload["variablesOmitted"]!!.jsonPrimitive.content.toBooleanStrict())
        val text = listOf(UIMessagePart.Text(payload.toString()))
        assertTrue(codeModeVariablesNotDelivered(text, text))
    }

    @Test
    fun `variables trimmed by envelope fitting count as not delivered`() {
        val variables = buildJsonObject {
            repeat(40) { index -> put("v$index", "x".repeat(100)) }
        }
        val raw = listOf(
            UIMessagePart.Text(
                result(variables, includeVariablesInPayload = true).toPayloadJson().toString()
            )
        )

        assertFalse(codeModeVariablesNotDelivered(raw, raw))
        val fitted = fitCodeModeOutputToChars(raw, maxChars = 200)
        assertTrue(codeModeVariablesNotDelivered(raw, fitted))
    }

    @Test
    fun `resolveEmittedFilePaths falls back to path basename when fileName is omitted`() {
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            emittedFiles = listOf(
                EmittedWorkspaceArtifact(
                    kind = "file",
                    path = "/workspace/reports/q4.xlsx",
                    fileName = "q4.xlsx",
                ),
                EmittedWorkspaceArtifact(
                    kind = "file",
                    path = "/workspace/raw.csv",
                    fileName = "季度明细.csv",
                ),
            ),
        )
        val emittedMeta = result.toPayloadJson()["emittedFiles"]!!.jsonArray.map { it.jsonObject }

        val paths = resolveEmittedFilePaths(emittedMeta)

        assertEquals("/workspace/reports/q4.xlsx", paths["q4.xlsx"])
        assertEquals("/workspace/raw.csv", paths["季度明细.csv"])
    }

    @Test
    fun `resolveEmittedImageCaptions keeps tool images and show_image captions aligned`() {
        val toolReturnedImage = UIMessagePart.Image(url = "file:///upload/from-mcp.png")
        val emittedImage = UIMessagePart.Image(
            url = "file:///upload/cashflow.png",
            metadata = CodeModeEmittedMediaMetadata(
                workspacePath = "/workspace/cashflow.png",
                caption = "现金流趋势",
            ).toMetadata(),
        )
        val emittedMeta = listOf(
            buildJsonObject {
                put("kind", "image")
                put("path", "/workspace/cashflow.png")
                put("caption", "现金流趋势")
            }
        )

        val captions = resolveEmittedImageCaptions(
            images = listOf(toolReturnedImage, emittedImage),
            emittedMeta = emittedMeta,
        )
        assertEquals(listOf(null, "现金流趋势"), captions)

        // 兼容无 metadata 的历史旧消息
        val legacyCaptions = resolveEmittedImageCaptions(
            images = listOf(UIMessagePart.Image(url = "file:///upload/old.png")),
            emittedMeta = emittedMeta,
        )
        assertEquals(listOf("现金流趋势"), legacyCaptions)
    }
}
