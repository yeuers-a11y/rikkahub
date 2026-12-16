package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCommandResultTest {
    @Test
    fun `shell output omits empty streams and false flags`() {
        val ok = formatShellCommandResult(WorkspaceCommandResult(exitCode = 0, stdout = "", stderr = ""))

        assertEquals(setOf("exitCode"), ok.keys)
        assertEquals(0, ok["exitCode"]!!.jsonPrimitive.content.toInt())

        val failed = formatShellCommandResult(
            WorkspaceCommandResult(
                exitCode = 2,
                stdout = "out",
                stderr = "err",
                timedOut = true,
                truncated = true,
            )
        )
        assertEquals(2, failed["exitCode"]!!.jsonPrimitive.content.toInt())
        assertEquals("out", failed["stdout"]!!.jsonPrimitive.content)
        assertEquals("err", failed["stderr"]!!.jsonPrimitive.content)
        assertTrue(failed["timedOut"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(failed["truncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `workspace file result omits basename equal to path tail`() {
        val entry = WorkspaceFileEntry(
            path = "/workspace/output/report.md",
            name = "report.md",
            isDirectory = false,
            sizeBytes = 42,
            updatedAt = 123,
        )

        val json = entry.toJson()
        assertEquals("/workspace/output/report.md", json["path"]!!.jsonPrimitive.content)
        assertFalse(json.containsKey("name"))
        assertEquals(42, json["sizeBytes"]!!.jsonPrimitive.content.toLong())
    }
}
