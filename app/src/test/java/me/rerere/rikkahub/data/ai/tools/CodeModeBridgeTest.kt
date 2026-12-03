package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.workspace.HostShellRunner
import me.rerere.workspace.WorkspaceShellContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class CodeModeBridgeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val runner = HostShellRunner()

    private fun startHostProcess(command: String, cwd: String) = runner.startProcess(
        WorkspaceShellContext(
            root = "test",
            command = command,
            cwd = cwd,
            filesDir = tempFolder.root,
            linuxDir = tempFolder.root,
            tempDir = tempFolder.root,
            workingDir = if (cwd.isBlank()) tempFolder.root else File(tempFolder.root, cwd),
            timeoutMillis = 30_000L,
        )
    )

    private fun hasCommand(binary: String): Boolean = runCatching {
        ProcessBuilder("/bin/sh", "-c", "command -v $binary >/dev/null 2>&1").start().waitFor() == 0
    }.getOrDefault(false)

    @Test
    fun `python code mode orchestrates mcp and builtin tools, isolates stdout, and preserves images`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val searchCalls = AtomicInteger(0)
        val allowedTools = mapOf(
            "mcp__github__get_issue" to Tool(
                name = "mcp__github__get_issue",
                description = "Fetch issue",
                execute = { args ->
                    val id = args.jsonObject["id"]?.jsonPrimitive?.int ?: 0
                    delay(15)
                    listOf(
                        UIMessagePart.Text("""{"id":$id,"title":"Issue #$id","open":${id % 2 == 1}}"""),
                    )
                },
            ),
            "get_time_info" to Tool(
                name = "get_time_info",
                description = "Get time",
                execute = {
                    searchCalls.incrementAndGet()
                    listOf(UIMessagePart.Text("2026-12-03"))
                },
            ),
            "mcp__chart__render" to Tool(
                name = "mcp__chart__render",
                description = "Render chart image",
                execute = {
                    listOf(
                        UIMessagePart.Text("""{"rendered":true}"""),
                        UIMessagePart.Image(url = "file:///tmp/chart.png"),
                    )
                },
            ),
            "mcp__github__delete_repo" to Tool(
                name = "mcp__github__delete_repo",
                description = "Dangerous action",
                needsApproval = { true },
                execute = { listOf(UIMessagePart.Text("should never run")) },
            ),
        )

        val script = """
            import subprocess
            # Print and subprocess stdout must not corrupt fd 3/4 RPC channel
            print("starting script")
            subprocess.run(["echo", "native subprocess stdout"], check=True)

            issues = call_tools_parallel([
                ("mcp__github__get_issue", {"id": 1}),
                ("mcp__github__get_issue", {"id": 2}),
                ("mcp__github__get_issue", {"id": 3}),
            ])
            open_titles = [item["title"] for item in issues if item["open"]]

            today = tools.get_time_info()
            rendered = mcp.chart.render()

            approval_blocked = False
            try:
                mcp.github.delete_repo(repo="test")
            except ToolError as e:
                approval_blocked = "approval" in str(e).lower()

            {"open": open_titles, "today": today, "rendered": rendered["rendered"], "approvalBlocked": approval_blocked}
        """.trimIndent()

        val execResult = CodeModeBridge.execute(
            code = script,
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = allowedTools,
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${execResult.error}, stderr=${execResult.stderr}", execResult.ok)
        assertTrue(execResult.stdout.contains("starting script"))
        assertTrue(execResult.stdout.contains("native subprocess stdout"))
        val obj = execResult.result.jsonObject
        assertEquals(listOf("Issue #1", "Issue #3"), obj["open"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("2026-12-03", obj["today"]!!.jsonPrimitive.content)
        assertEquals(true, obj["rendered"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, obj["approvalBlocked"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, searchCalls.get())
        assertEquals(1, execResult.extraParts.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(6, execResult.toolCalls.size)
        assertFalse(execResult.toolCalls.first { it.name == "mcp__github__delete_repo" }.ok)
    }

    @Test
    fun `python code mode enforces tool call limit and timeout`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val allowedTools = mapOf(
            "ping" to Tool(
                name = "ping",
                description = "Ping",
                execute = { listOf(UIMessagePart.Text("pong")) },
            ),
        )

        val limitResult = CodeModeBridge.execute(
            code = """
                for i in range(5):
                    call_tool("ping")
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 10_000L,
            allowedTools = allowedTools,
            maxToolCalls = 2,
            startProcess = ::startHostProcess,
        )
        assertFalse(limitResult.ok)
        assertTrue(limitResult.error.orEmpty().contains("Tool call limit exceeded"))

        val timeoutResult = CodeModeBridge.execute(
            code = """
                import time
                time.sleep(5)
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 500L,
            allowedTools = allowedTools,
            startProcess = ::startHostProcess,
        )
        assertFalse(timeoutResult.ok)
        assertTrue(timeoutResult.timedOut)
    }

    @Test
    fun `javascript code mode supports Promise_all and mcp proxy`() = runBlocking {
        assumeTrue("node not installed", hasCommand("node"))

        val allowedTools = mapOf(
            "mcp__math__double" to Tool(
                name = "mcp__math__double",
                description = "Double a number",
                execute = { args ->
                    val n = args.jsonObject["n"]?.jsonPrimitive?.int ?: 0
                    listOf(UIMessagePart.Text("""{"value":${n * 2}}"""))
                },
            ),
        )

        val script = """
            console.log("js running");
            const [a, b] = await Promise.all([
              mcp.math.double({ n: 3 }),
              callTool("mcp__math__double", { n: 7 }),
            ]);
            return { sum: a.value + b.value };
        """.trimIndent()

        val execResult = CodeModeBridge.execute(
            code = script,
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = allowedTools,
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${execResult.error}, stderr=${execResult.stderr}", execResult.ok)
        assertTrue(execResult.stdout.contains("js running"))
        assertEquals(20, execResult.result.jsonObject["sum"]!!.jsonPrimitive.int)
        assertEquals(2, execResult.toolCalls.size)
    }
}
