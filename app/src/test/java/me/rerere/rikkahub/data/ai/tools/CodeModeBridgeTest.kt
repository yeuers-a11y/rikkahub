package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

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
    fun `python code mode enforces tool call limit, hard timeout, and cancels in-flight tools`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val slowToolCancelled = AtomicBoolean(false)
        val allowedTools = mapOf(
            "ping" to Tool(
                name = "ping",
                description = "Ping",
                execute = { listOf(UIMessagePart.Text("pong")) },
            ),
            "slow_tool" to Tool(
                name = "slow_tool",
                description = "Hangs for 10s",
                execute = {
                    try {
                        delay(10_000L)
                        listOf(UIMessagePart.Text("too late"))
                    } catch (e: CancellationException) {
                        slowToolCancelled.set(true)
                        throw e
                    }
                },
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

        // 验证脚本 sleep 超时确实被强杀，而不是等 5s 自然结束
        val sleepMark = TimeSource.Monotonic.markNow()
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
        val sleepElapsedMs = sleepMark.elapsedNow().inWholeMilliseconds
        assertFalse(timeoutResult.ok)
        assertTrue(timeoutResult.timedOut)
        assertTrue("Expected fast timeout termination, took ${sleepElapsedMs}ms", sleepElapsedMs < 2_500L)

        // 验证在途工具调用也会被硬超时立即取消，不会等 10s
        val toolMark = TimeSource.Monotonic.markNow()
        val hungToolResult = CodeModeBridge.execute(
            code = """call_tool("slow_tool")""",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 500L,
            allowedTools = allowedTools,
            startProcess = ::startHostProcess,
        )
        val toolElapsedMs = toolMark.elapsedNow().inWholeMilliseconds
        assertFalse(hungToolResult.ok)
        assertTrue(hungToolResult.timedOut)
        assertTrue("Expected hard timeout on hung tool, took ${toolElapsedMs}ms", toolElapsedMs < 2_500L)
        assertTrue("Expected in-flight tool coroutine to be cancelled", slowToolCancelled.get())
    }

    @Test
    fun `cancelling coroutine interrupts running code_execute immediately`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val mark = TimeSource.Monotonic.markNow()
        val job = launch(Dispatchers.Default) {
            CodeModeBridge.execute(
                code = """
                    import time
                    time.sleep(10)
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = "",
                timeoutMillis = 30_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
        }
        delay(300L)
        job.cancelAndJoin()
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
        assertTrue("Expected prompt cancellation, took ${elapsedMs}ms", elapsedMs < 2_500L)
    }

    @Test
    fun `python code mode does not hang when child process inherits stderr and handles NaN`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val mark = TimeSource.Monotonic.markNow()
        val execResult = CodeModeBridge.execute(
            code = """
                import subprocess
                p = subprocess.Popen(["sleep", "30"])
                {"nan": float("nan"), "inf": float("inf"), "ninf": float("-inf"), "pid": p.pid}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 10_000L,
            allowedTools = emptyMap(),
            startProcess = ::startHostProcess,
        )
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
        // 清理测试派生的 sleep 进程，避免单测残留后台进程
        val childPid = runCatching { execResult.result.jsonObject["pid"]?.jsonPrimitive?.int }.getOrNull()
        if (childPid != null) {
            runCatching { ProcessBuilder("kill", "-9", childPid.toString()).start().waitFor() }
        }

        assertTrue("Expected ok=true, error=${execResult.error}", execResult.ok)
        assertTrue("Expected fast completion despite open stderr, took ${elapsedMs}ms", elapsedMs < 3_000L)
        val obj = execResult.result.jsonObject
        assertEquals("NaN", obj["nan"]?.jsonPrimitive?.content)
        assertEquals("Infinity", obj["inf"]?.jsonPrimitive?.content)
        assertEquals("-Infinity", obj["ninf"]?.jsonPrimitive?.content)
    }

    @Test
    fun `javascript code mode supports Promise_all, mcp proxy, and bounded stdout reading`() = runBlocking {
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
            console.log("x".repeat(200000));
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
        assertTrue(execResult.stdout.endsWith("[stdout truncated]"))
        assertTrue(execResult.stdout.length <= 66_000)
        assertEquals(20, execResult.result.jsonObject["sum"]!!.jsonPrimitive.int)
        assertEquals(2, execResult.toolCalls.size)
    }
}
