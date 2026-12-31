package me.rerere.rikkahub.data.ai.tools

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.core.toErrorMessageParts
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.mcp.McpClientUnavailableException
import me.rerere.rikkahub.data.ai.mcp.McpToolAnnotations
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolErrorException
import me.rerere.rikkahub.data.ai.mcp.classifyMcpCallFailure
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.HostShellRunner
import me.rerere.workspace.WorkspaceShellContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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
        val pingExecutions = AtomicInteger(0)
        val allowedTools = mapOf(
            "ping" to Tool(
                name = "ping",
                description = "Ping",
                execute = {
                    pingExecutions.incrementAndGet()
                    listOf(UIMessagePart.Text("pong"))
                },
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
                err_code = None
                try:
                    for i in range(5):
                        call_tool("ping")
                except ToolError as e:
                    err_code = e.code
                {"code": err_code}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 10_000L,
            allowedTools = allowedTools,
            maxToolCalls = 2,
            startProcess = ::startHostProcess,
        )
        assertTrue("Expected script to catch ToolError: ${limitResult.error}", limitResult.ok)
        assertEquals("limit_exceeded", limitResult.result.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals("Tool must not execute beyond maxToolCalls", 2, pingExecutions.get())
        assertEquals(3, limitResult.toolCalls.size)
        assertFalse(limitResult.toolCalls.last().ok)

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

    @Test
    fun `python and javascript code mode provide load_artifact helper with gzip, expiry check, and param hints`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            assumeTrue("node not installed", hasCommand("node"))

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val jsonBody = """{"items":[{"no":"记0001","amount":120},{"no":"记0002","amount":380}],"total":2}"""
            server.createContext("/artifact.json") { exchange ->
                val gzipped = ByteArrayOutputStream().use { baos ->
                    GZIPOutputStream(baos).use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                    baos.toByteArray()
                }
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.responseHeaders.add("Content-Encoding", "gzip")
                exchange.sendResponseHeaders(200, gzipped.size.toLong())
                exchange.responseBody.use { it.write(gzipped) }
            }
            server.start()
            val artifactUrl = "http://127.0.0.1:${server.address.port}/artifact.json"

            try {
                val allowedTools = mapOf(
                    "mcp__Finance__search_vouchers" to Tool(
                        name = "mcp__Finance__search_vouchers",
                        description = "Search vouchers",
                        parameters = {
                            InputSchema.Obj(
                                properties = buildJsonObject {
                                    put("book_id", buildJsonObject { put("type", "string") })
                                },
                                required = listOf("book_id"),
                            )
                        },
                        execute = {
                            listOf(
                                UIMessagePart.Text(
                                    """{"items":[],"total":2,"artifact":{"url":"$artifactUrl","format":"json","expires_at":"2099-12-03T06:20:36Z"}}"""
                                )
                            )
                        },
                    ),
                )

                val pyResult = CodeModeBridge.execute(
                    code = """
                        res = mcp.Finance.search_vouchers(book_id="b1")
                        full = load_artifact(res)
                        expired_msg = ""
                        try:
                            load_artifact({"url": "$artifactUrl", "expires_at": "2020-01-01T00:00:00Z"})
                        except ToolError as e:
                            expired_msg = str(e)
                        missing_param_msg = ""
                        try:
                            mcp.Finance.search_vouchers()
                        except ToolError as e:
                            missing_param_msg = str(e)
                        {
                            "firstNo": full["items"][0]["no"],
                            "sum": sum(i["amount"] for i in full["items"]),
                            "hasReadableExpiry": "expires_at_readable" in res["artifact"],
                            "expiredBlocked": "expired" in expired_msg.lower(),
                            "paramHintPresent": "Minimal example arguments" in missing_param_msg,
                        }
                    """.trimIndent(),
                    language = CodeModeLanguage.PYTHON,
                    cwd = "",
                    timeoutMillis = 15_000L,
                    allowedTools = allowedTools,
                    startProcess = ::startHostProcess,
                )
                assertTrue("Python failed: ${pyResult.error}", pyResult.ok)
                val pyObj = pyResult.result.jsonObject
                assertEquals("记0001", pyObj["firstNo"]!!.jsonPrimitive.content)
                assertEquals(500, pyObj["sum"]!!.jsonPrimitive.int)
                assertEquals("true", pyObj["hasReadableExpiry"]!!.jsonPrimitive.content)
                assertEquals("true", pyObj["expiredBlocked"]!!.jsonPrimitive.content)
                assertEquals("true", pyObj["paramHintPresent"]!!.jsonPrimitive.content)

                val jsResult = CodeModeBridge.execute(
                    code = """
                        const res = await mcp.Finance.search_vouchers({ book_id: "b1" });
                        const full = await loadArtifact(res);
                        let expiredBlocked = false;
                        try {
                          await load_artifact({ url: "$artifactUrl", expires_at: "2020-01-01T00:00:00Z" });
                        } catch (e) {
                          expiredBlocked = String(e).toLowerCase().includes("expired");
                        }
                        return {
                          count: full.items.length,
                          secondNo: full.items[1].no,
                          expiredBlocked,
                        };
                    """.trimIndent(),
                    language = CodeModeLanguage.JAVASCRIPT,
                    cwd = "",
                    timeoutMillis = 15_000L,
                    allowedTools = allowedTools,
                    startProcess = ::startHostProcess,
                )
                assertTrue("JS failed: ${jsResult.error}", jsResult.ok)
                val jsObj = jsResult.result.jsonObject
                assertEquals(2, jsObj["count"]!!.jsonPrimitive.int)
                assertEquals("记0002", jsObj["secondNo"]!!.jsonPrimitive.content)
                assertEquals("true", jsObj["expiredBlocked"]!!.jsonPrimitive.content)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `direct builtin tools and unified structured ToolError work in both python and javascript`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        assumeTrue("node not installed", hasCommand("node"))

        val allowedTools = mapOf(
            "workspace_read_file" to Tool(
                name = "workspace_read_file",
                description = "Read workspace file",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("path", buildJsonObject { put("type", "string") })
                        },
                        required = listOf("path"),
                    )
                },
                execute = { args ->
                    val path = args.jsonObject["path"]!!.jsonPrimitive.content
                    if (path == "error_json.json") {
                        // 读取文件内容恰好包含 {"ok":false,"error":"..."} 时，不得被误判为工具报错
                        listOf(UIMessagePart.Text("""{"ok":false,"error":"sample file data","id":99}"""))
                    } else {
                        listOf(UIMessagePart.Text("content-of:$path"))
                    }
                },
            ),
            "use_skill" to Tool(
                name = "use_skill",
                description = "Load skill by name",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("name", buildJsonObject { put("type", "string") })
                        },
                        required = listOf("name"),
                    )
                },
                execute = { args ->
                    val skillName = args.jsonObject["name"]!!.jsonPrimitive.content
                    listOf(UIMessagePart.Text("skill:$skillName"))
                },
            ),
            "get_time_info" to Tool(
                name = "get_time_info",
                description = "Current time",
                execute = { listOf(UIMessagePart.Text("2026-12-03")) },
            ),
            "mcp__Finance__dangerous" to Tool(
                name = "mcp__Finance__dangerous",
                description = "Requires user approval",
                needsApproval = { true },
                execute = { listOf(UIMessagePart.Text("never")) },
            ),
            "mcp__Finance__get_book" to Tool(
                name = "mcp__Finance__get_book",
                description = "Fetch finance book",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("book_id", buildJsonObject { put("type", "string") })
                        },
                        required = listOf("book_id"),
                    )
                },
                execute = { args ->
                    when (val id = args.jsonObject["book_id"]?.jsonPrimitive?.content) {
                        "ok" -> listOf(UIMessagePart.Text("""{"ok":true,"error":null,"id":"ok","name":"测试账套"}"""))
                        "forbidden" -> listOf(
                            UIMessagePart.Text(
                                """{"caliber":"error","notes":["没有该账套的访问权限"],"error":{"code":"forbidden","message":"没有该账套的访问权限"},"artifact":null}"""
                            )
                        )
                        "ok_false" -> listOf(UIMessagePart.Text("""{"ok":false,"error":"账套已归档"}"""))
                        "plain_err_envelope" -> listOf(UIMessagePart.Text("""{"error":"rate limited"}"""))
                        "server_validation" -> throw buildMcpToolErrorException("入参校验未通过：book_id：缺少必填字段")
                        else -> listOf(UIMessagePart.Text("""{"id":"$id"}"""))
                    }
                },
            ),
        )

        val pyResult = CodeModeBridge.execute(
            code = """
                direct_read = workspace_read_file(path="a.txt")
                dict_read = workspace_read_file({"path": "b.txt"})
                json_file = workspace_read_file(path="error_json.json")
                # 验证 call_tool(name, args=None, /, **kwargs) 不与业务参数 name 冲突
                skill_via_call = call_tool("use_skill", name="demo")
                direct_time = get_time_info()
                ok_book = call_tool("mcp__Finance__get_book", book_id="ok")

                forbidden_info = None
                try:
                    mcp.Finance.get_book(book_id="forbidden")
                except ToolError as e:
                    forbidden_info = {
                        "code": e.code,
                        "message": e.message,
                        "caliber": e.data.get("caliber") if isinstance(e.data, dict) else None,
                        "dictCode": e.to_dict()["error"]["code"],
                    }

                ok_false_msg = None
                try:
                    mcp.Finance.get_book(book_id="ok_false")
                except ToolError as e:
                    ok_false_msg = e.message

                plain_err_msg = None
                try:
                    mcp.Finance.get_book(book_id="plain_err_envelope")
                except ToolError as e:
                    plain_err_msg = e.message

                not_found_code = None
                try:
                    call_tool("non_existent_tool")
                except ToolError as e:
                    not_found_code = e.code

                approval_code = None
                try:
                    mcp.Finance.dangerous()
                except ToolError as e:
                    approval_code = e.code

                validation_info = None
                try:
                    mcp.Finance.get_book(book_id="server_validation")
                except ToolError as e:
                    validation_info = {
                        "code": e.code,
                        "hasHint": bool(e.hint and "Minimal example arguments" in e.hint),
                    }

                batch = call_tools_parallel([
                    ("mcp__Finance__get_book", {"book_id": "ok"}),
                    ("get_time_info", {}),
                    ("mcp__Finance__get_book", {"book_id": "forbidden"}),
                    ("mcp__Finance__get_book", {}),
                ], return_errors=True)

                {
                    "directRead": direct_read,
                    "dictRead": dict_read,
                    "jsonFileId": json_file["id"],
                    "skillViaCall": skill_via_call,
                    "directTime": direct_time,
                    "okName": ok_book["name"],
                    "forbidden": forbidden_info,
                    "okFalseMsg": ok_false_msg,
                    "plainErrMsg": plain_err_msg,
                    "notFoundCode": not_found_code,
                    "approvalCode": approval_code,
                    "validation": validation_info,
                    "batch0Ok": batch[0]["ok"],
                    "batch0Id": batch[0]["result"]["id"],
                    "batch1Ok": batch[1]["ok"],
                    "batch1Text": batch[1]["result"],
                    "batch2Ok": batch[2]["ok"],
                    "batch2Code": batch[2]["error"]["code"],
                    "batch3Ok": batch[3]["ok"],
                    "batch3Code": batch[3]["error"]["code"],
                }
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = allowedTools,
            workspaceDir = tempFolder.root.absolutePath,
            startProcess = ::startHostProcess,
        )

        assertTrue("Python failed: ${pyResult.error}", pyResult.ok)
        val pyObj = pyResult.result.jsonObject
        assertEquals("content-of:a.txt", pyObj["directRead"]!!.jsonPrimitive.content)
        assertEquals("content-of:b.txt", pyObj["dictRead"]!!.jsonPrimitive.content)
        assertEquals(99, pyObj["jsonFileId"]!!.jsonPrimitive.int)
        assertEquals("skill:demo", pyObj["skillViaCall"]!!.jsonPrimitive.content)
        assertEquals("2026-12-03", pyObj["directTime"]!!.jsonPrimitive.content)
        assertEquals("测试账套", pyObj["okName"]!!.jsonPrimitive.content)
        val forbidden = pyObj["forbidden"]!!.jsonObject
        assertEquals("forbidden", forbidden["code"]!!.jsonPrimitive.content)
        assertEquals("没有该账套的访问权限", forbidden["message"]!!.jsonPrimitive.content)
        assertEquals("error", forbidden["caliber"]!!.jsonPrimitive.content)
        assertEquals("forbidden", forbidden["dictCode"]!!.jsonPrimitive.content)
        assertEquals("账套已归档", pyObj["okFalseMsg"]!!.jsonPrimitive.content)
        assertEquals("rate limited", pyObj["plainErrMsg"]!!.jsonPrimitive.content)
        assertEquals("tool_not_found", pyObj["notFoundCode"]!!.jsonPrimitive.content)
        assertEquals("approval_required", pyObj["approvalCode"]!!.jsonPrimitive.content)
        val validation = pyObj["validation"]!!.jsonObject
        assertEquals("invalid_arguments", validation["code"]!!.jsonPrimitive.content)
        assertTrue(validation["hasHint"]!!.jsonPrimitive.boolean)
        assertTrue(pyObj["batch0Ok"]!!.jsonPrimitive.boolean)
        assertEquals("ok", pyObj["batch0Id"]!!.jsonPrimitive.content)
        assertTrue(pyObj["batch1Ok"]!!.jsonPrimitive.boolean)
        assertEquals("2026-12-03", pyObj["batch1Text"]!!.jsonPrimitive.content)
        assertFalse(pyObj["batch2Ok"]!!.jsonPrimitive.boolean)
        assertEquals("forbidden", pyObj["batch2Code"]!!.jsonPrimitive.content)
        assertFalse(pyObj["batch3Ok"]!!.jsonPrimitive.boolean)
        assertEquals("invalid_arguments", pyObj["batch3Code"]!!.jsonPrimitive.content)
        assertTrue(
            "Expected failed traces for error/not_found/approval calls",
            pyResult.toolCalls.count { !it.ok } >= 8,
        )

        val jsResult = CodeModeBridge.execute(
            code = """
                const directRead = await workspace_read_file({ path: "js.txt" });
                const directTime = await get_time_info();
                let forbidden = null;
                try {
                  await mcp.Finance.get_book({ book_id: "forbidden" });
                } catch (e) {
                  forbidden = {
                    isToolError: e instanceof ToolError,
                    code: e.code,
                    message: e.rawMessage,
                    caliber: e.data && e.data.caliber,
                    jsonCode: e.toJSON().error.code,
                  };
                }
                return { directRead, directTime, forbidden };
            """.trimIndent(),
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = allowedTools,
            workspaceDir = tempFolder.root.absolutePath,
            startProcess = ::startHostProcess,
        )

        assertTrue("JS failed: ${jsResult.error}", jsResult.ok)
        val jsObj = jsResult.result.jsonObject
        assertEquals("content-of:js.txt", jsObj["directRead"]!!.jsonPrimitive.content)
        assertEquals("2026-12-03", jsObj["directTime"]!!.jsonPrimitive.content)
        val jsForbidden = jsObj["forbidden"]!!.jsonObject
        assertTrue(jsForbidden["isToolError"]!!.jsonPrimitive.boolean)
        assertEquals("forbidden", jsForbidden["code"]!!.jsonPrimitive.content)
        assertEquals("error", jsForbidden["caliber"]!!.jsonPrimitive.content)
        assertEquals("forbidden", jsForbidden["jsonCode"]!!.jsonPrimitive.content)
    }

    @Test
    fun `python load_artifact raises ToolError with http_error on non-2xx`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/missing.json") { exchange ->
            val body = "not found".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(404, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/missing.json"
        try {
            val res = CodeModeBridge.execute(
                code = """
                    info = None
                    try:
                        load_artifact("$url")
                    except ToolError as e:
                        info = {"code": e.code, "has404": "404" in e.message}
                    info
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = "",
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("Python failed: ${res.error}", res.ok)
            assertEquals("http_error", res.result.jsonObject["code"]!!.jsonPrimitive.content)
            assertTrue(res.result.jsonObject["has404"]!!.jsonPrimitive.boolean)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `python pip_install stages into workspace py_packages, cleans stale staging, and persists across subdirs`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            val hasPip = runCatching {
                ProcessBuilder("python3", "-m", "pip", "--version").start().waitFor() == 0
            }.getOrDefault(false)
            assumeTrue("python3 -m pip not available", hasPip)

            val subA = File(tempFolder.root, "subA").apply { mkdirs() }
            val subB = File(tempFolder.root, "subB").apply { mkdirs() }
            val staleStaging = File(tempFolder.root, ".py_packages/.staging-99999-stale").apply { mkdirs() }
            File(staleStaging, "corrupt.py").writeText("syntax error ((")

            val whlFile = File(tempFolder.root, "rikka_demo_pkg-1.0.0-py3-none-any.whl")
            ZipOutputStream(whlFile.outputStream()).use { zos ->
                fun addEntry(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                addEntry("rikka_demo_pkg/__init__.py", "def answer():\n    return 42\n")
                addEntry(
                    "rikka_demo_pkg-1.0.0.dist-info/METADATA",
                    "Metadata-Version: 2.1\nName: rikka-demo-pkg\nVersion: 1.0.0\n",
                )
                addEntry(
                    "rikka_demo_pkg-1.0.0.dist-info/WHEEL",
                    "Wheel-Version: 1.0\nGenerator: test\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
                )
                addEntry("rikka_demo_pkg-1.0.0.dist-info/RECORD", "")
            }

            val workspacePath = tempFolder.root.absolutePath
            val firstRun = CodeModeBridge.execute(
                code = """
                    res = pip_install(${whlFile.absolutePath.replace(
                    "\\",
                    "\\\\"
                ).let { "\"$it\"" }}, extra_args=["--no-index", "--no-deps"])
                    import rikka_demo_pkg
                    {"installed": res["ok"], "target": res["target"], "answer": rikka_demo_pkg.answer()}
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = subA.name,
                timeoutMillis = 20_000L,
                allowedTools = emptyMap(),
                workspaceDir = workspacePath,
                startProcess = ::startHostProcess,
            )
            assertTrue("First run failed: ${firstRun.error}\nstderr=${firstRun.stderr}", firstRun.ok)
            assertTrue(firstRun.result.jsonObject["installed"]!!.jsonPrimitive.boolean)
            assertEquals(42, firstRun.result.jsonObject["answer"]!!.jsonPrimitive.int)
            assertTrue(firstRun.result.jsonObject["target"]!!.jsonPrimitive.content.endsWith("/.py_packages"))
            assertFalse("Stale staging directory should be cleaned", staleStaging.exists())

            // 第二次从另一个子目录启动独立 code_execute，无需重新安装即可通过 PYTHONPATH 直接 import
            val secondRun = CodeModeBridge.execute(
                code = """
                    import rikka_demo_pkg
                    {"answer": rikka_demo_pkg.answer()}
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = subB.name,
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                workspaceDir = workspacePath,
                startProcess = ::startHostProcess,
            )
            assertTrue("Second run failed: ${secondRun.error}\nstderr=${secondRun.stderr}", secondRun.ok)
            assertEquals(42, secondRun.result.jsonObject["answer"]!!.jsonPrimitive.int)
        }

    @Test
    fun `pure kotlin error classification, structuredContent formatting, truncation, and heuristic bounds`() {
        // 1. buildMcpToolErrorException + structuredContent（不丢失 code 和 message）
        val structured401 = buildJsonObject { put("status", 401) }
        val unauth = buildMcpToolErrorException("Unauthorized", structuredContent = structured401)
        assertEquals("Unauthorized", unauth.message)
        assertEquals(structured401, unauth.payload)
        val formattedUnauth = (unauth.toErrorMessageParts().single() as UIMessagePart.Text).text
        val unauthJson = JsonInstant.parseToJsonElement(formattedUnauth).jsonObject
        assertEquals("Unauthorized", unauthJson["error"]!!.jsonPrimitive.content)
        assertEquals("tool_error", unauthJson["code"]!!.jsonPrimitive.content)
        assertEquals(401, unauthJson["details"]!!.jsonObject["status"]!!.jsonPrimitive.int)

        // 2. 已带 error 字段的 JSON payload 直接保留
        val forbidden = buildMcpToolErrorException(
            """{"caliber":"error","error":{"code":"forbidden","message":"没有该账套的访问权限"}}"""
        )
        assertEquals("forbidden", forbidden.code)
        assertEquals("没有该账套的访问权限", forbidden.message)
        val formattedForbidden = (forbidden.toErrorMessageParts().single() as UIMessagePart.Text).text
        val forbiddenJson = JsonInstant.parseToJsonElement(formattedForbidden).jsonObject
        assertEquals("forbidden", forbiddenJson["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)

        // 3. 超大错误体强制截断
        val hugeError = ToolExecutionException("x".repeat(50_000), code = "mcp_error")
        val truncatedText = (hugeError.toErrorMessageParts(maxChars = 1024).single() as UIMessagePart.Text).text
        assertTrue(truncatedText.length < 1200)
        assertTrue(truncatedText.contains("truncated"))

        // 4. classifyMcpCallFailure 准确识别超时/不可用/传输错误（不遗漏包装后的 IOException）
        val wrappedTimeout = classifyMcpCallFailure(
            "search",
            IOException("MCP tool 'search' timed out or was cancelled: timeout"),
        )
        assertEquals("timeout", wrappedTimeout.code)
        val socketTimeout = classifyMcpCallFailure("search", SocketTimeoutException("read timed out"))
        assertEquals("timeout", socketTimeout.code)
        val unavailable = classifyMcpCallFailure("search", McpClientUnavailableException("not connected"))
        assertEquals("unavailable", unavailable.code)
        val ioErr = classifyMcpCallFailure("search", IOException("connection reset"))
        assertEquals("transport_error", ioErr.code)
        val sdkErr = classifyMcpCallFailure("search", RuntimeException("invalid json-rpc"))
        assertEquals("mcp_error", sdkErr.code)

        // 5. detectStructuredToolError 边界：正常业务数据不误判，明确错误信封可识别
        assertNull(detectStructuredToolError(JsonInstant.parseToJsonElement("""{"ok":true,"error":null,"items":[]}""")))
        assertNull(
            detectStructuredToolError(
                JsonInstant.parseToJsonElement("""{"id":1,"name":"record","error":"user note"}""")
            )
        )
        val okFalse = detectStructuredToolError(JsonInstant.parseToJsonElement("""{"ok":false,"error":"failed"}"""))
        assertEquals("failed", okFalse?.message)
        val plainErr = detectStructuredToolError(JsonInstant.parseToJsonElement("""{"error":"rate limited"}"""))
        assertEquals("rate limited", plainErr?.message)
    }

    @Test
    fun `load_artifact enforces max_bytes, handles corrupt gzip, validates scheme and numeric expiry, and keeps normal text untouched`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            assumeTrue("node not installed", hasCommand("node"))

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/big.json") { exchange ->
                val payload = ("{\"pad\":\"" + "a".repeat(2048) + "\"}").toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            server.createContext("/bad_gzip.json") { exchange ->
                val junk = "not-really-gzip-bytes".toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.responseHeaders.add("Content-Encoding", "gzip")
                exchange.sendResponseHeaders(200, junk.size.toLong())
                exchange.responseBody.use { it.write(junk) }
            }
            server.start()
            val baseUrl = "http://127.0.0.1:${server.address.port}"

            try {
                val allowedTools = mapOf(
                    "mcp__Doc__read_note" to Tool(
                        name = "mcp__Doc__read_note",
                        description = "Read plain note",
                        parameters = {
                            InputSchema.Obj(
                                properties = buildJsonObject { put("id", buildJsonObject { put("type", "string") }) },
                                required = listOf("id"),
                            )
                        },
                        execute = {
                            listOf(
                                UIMessagePart.Text("Reminder: approval is required and amount must be a positive number.")
                            )
                        },
                    ),
                )

                val pyResult = CodeModeBridge.execute(
                    code = """
                        note = mcp.Doc.read_note(id="n1")
                        too_large_code = ""
                        try:
                            load_artifact("$baseUrl/big.json", max_bytes=256)
                        except ToolError as e:
                            too_large_code = e.code

                        bad_gzip_code = ""
                        try:
                            load_artifact("$baseUrl/bad_gzip.json")
                        except ToolError as e:
                            bad_gzip_code = e.code

                        bad_scheme_blocked = False
                        try:
                            load_artifact("file:///etc/passwd")
                        except ValueError:
                            bad_scheme_blocked = True

                        numeric_expired_code = ""
                        try:
                            load_artifact({"url": "$baseUrl/big.json", "expiresAt": 1577836800})
                        except ToolError as e:
                            numeric_expired_code = e.code

                        bool_expiry_blocked = False
                        try:
                            load_artifact({"url": "$baseUrl/big.json", "expires_at": True})
                        except ValueError:
                            bool_expiry_blocked = True

                        {
                            "noteUntouched": "[Hint]" not in note,
                            "tooLargeCode": too_large_code,
                            "badGzipCode": bad_gzip_code,
                            "badSchemeBlocked": bad_scheme_blocked,
                            "numericExpiredCode": numeric_expired_code,
                            "boolExpiryBlocked": bool_expiry_blocked,
                        }
                    """.trimIndent(),
                    language = CodeModeLanguage.PYTHON,
                    cwd = "",
                    timeoutMillis = 15_000L,
                    allowedTools = allowedTools,
                    startProcess = ::startHostProcess,
                )
                assertTrue("Python failed: ${pyResult.error}", pyResult.ok)
                val pyObj = pyResult.result.jsonObject
                assertTrue(pyObj["noteUntouched"]!!.jsonPrimitive.boolean)
                assertEquals("artifact_too_large", pyObj["tooLargeCode"]!!.jsonPrimitive.content)
                assertEquals("decompress_error", pyObj["badGzipCode"]!!.jsonPrimitive.content)
                assertTrue(pyObj["badSchemeBlocked"]!!.jsonPrimitive.boolean)
                assertEquals("artifact_expired", pyObj["numericExpiredCode"]!!.jsonPrimitive.content)
                assertTrue(pyObj["boolExpiryBlocked"]!!.jsonPrimitive.boolean)

                val jsResult = CodeModeBridge.execute(
                    code = """
                        let tooLargeCode = "";
                        try {
                          await loadArtifact("$baseUrl/big.json", { maxBytes: 256 });
                        } catch (e) {
                          tooLargeCode = e.code || "";
                        }

                        let badGzipCode = "";
                        try {
                          await loadArtifact("$baseUrl/bad_gzip.json");
                        } catch (e) {
                          badGzipCode = e.code || "";
                        }

                        let badSchemeBlocked = false;
                        try {
                          await loadArtifact("file:///etc/passwd");
                        } catch (e) {
                          badSchemeBlocked = String(e).includes("unsupported URL scheme");
                        }

                        let numericExpiredCode = "";
                        try {
                          await loadArtifact({ url: "$baseUrl/big.json", expiresAt: 1577836800 });
                        } catch (e) {
                          numericExpiredCode = e.code || "";
                        }

                        let boolExpiryBlocked = false;
                        try {
                          await loadArtifact({ url: "$baseUrl/big.json", expires_at: true });
                        } catch (e) {
                          boolExpiryBlocked = e instanceof TypeError;
                        }

                        return {
                          tooLargeCode,
                          badGzipCode,
                          badSchemeBlocked,
                          numericExpiredCode,
                          boolExpiryBlocked,
                        };
                    """.trimIndent(),
                    language = CodeModeLanguage.JAVASCRIPT,
                    cwd = "",
                    timeoutMillis = 15_000L,
                    allowedTools = allowedTools,
                    startProcess = ::startHostProcess,
                )
                assertTrue("JS failed: ${jsResult.error}", jsResult.ok)
                val jsObj = jsResult.result.jsonObject
                assertEquals("artifact_too_large", jsObj["tooLargeCode"]!!.jsonPrimitive.content)
                assertEquals("decompress_error", jsObj["badGzipCode"]!!.jsonPrimitive.content)
                assertTrue(jsObj["badSchemeBlocked"]!!.jsonPrimitive.boolean)
                assertEquals("artifact_expired", jsObj["numericExpiredCode"]!!.jsonPrimitive.content)
                assertTrue(jsObj["boolExpiryBlocked"]!!.jsonPrimitive.boolean)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `resolveAllowedTool supports case-insensitive names, server separators, and unambiguous short names`() {
        val getBook = Tool(name = "mcp__Finance__get_book", description = "Get book", execute = { emptyList() })
        val financeSearch = Tool(name = "mcp__Finance__search", description = "Finance search", execute = { emptyList() })
        val ocrSearch = Tool(name = "mcp__OCR__search", description = "OCR search", execute = { emptyList() })
        val timeInfo = Tool(name = "get_time_info", description = "Time", execute = { emptyList() })
        val allowed = listOf(getBook, financeSearch, ocrSearch, timeInfo).associateBy { it.name }

        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("mcp__Finance__get_book", allowed))
        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("mcp__finance__get_book", allowed))
        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("Finance/get_book", allowed))
        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("finance.get_book", allowed))
        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("get_book", allowed))
        assertEquals(getBook, CodeModeBridge.resolveAllowedTool("GET_BOOK", allowed))
        assertEquals(timeInfo, CodeModeBridge.resolveAllowedTool("GET_TIME_INFO", allowed))

        // 多台 server 存在同名短名 `search` 时不盲猜，必须指定 server
        assertNull(CodeModeBridge.resolveAllowedTool("search", allowed))
        assertNull(CodeModeBridge.resolveAllowedTool("SEARCH", allowed))
        assertEquals(financeSearch, CodeModeBridge.resolveAllowedTool("finance/search", allowed))
        assertEquals(ocrSearch, CodeModeBridge.resolveAllowedTool("ocr.search", allowed))
        assertNull(CodeModeBridge.resolveAllowedTool("   ", allowed))
    }

    @Test
    fun `rpc v2 inspect works without consuming maxToolCalls quota and streams progress frames`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))

        val searchVouchers = Tool(
            name = "mcp__Finance__search_vouchers",
            description = "查询凭证列表",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("book_id", buildJsonObject { put("type", "string") })
                        put("limit", buildJsonObject { put("type", "integer") })
                    },
                    required = listOf("book_id"),
                )
            },
            execute = { listOf(UIMessagePart.Text("""{"items":[1,2]}""")) },
        )
        val catalogState = createSharedToolCatalogState(
            listOf(
                CatalogToolEntry(
                    tool = searchVouchers,
                    server = "Finance",
                    shortName = "search_vouchers",
                    deferred = true,
                )
            )
        )
        val liveSnapshots = java.util.Collections.synchronizedList(mutableListOf<CodeModeLiveState>())

        val execResult = CodeModeBridge.execute(
            code = """
                progress("正在检索工具", 1, 3)
                found = search_tools(query="凭证", detail="compact")
                schema_info = mcp.Finance.search_vouchers.schema()
                progress("正在查询数据", 2, 3)
                # maxToolCalls=1: 两次 inspect 不得消耗配额，真正调用 1 次应当成功
                res = mcp.Finance.search_vouchers(book_id="b1")
                progress("完成", 3, 3)
                {
                    "foundCount": len(found["tools"]),
                    "sig": schema_info["tools"][0]["signature"],
                    "items": res["items"],
                }
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(searchVouchers.name to searchVouchers),
            maxToolCalls = 1,
            catalogState = catalogState,
            onLiveState = { liveSnapshots += it },
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${execResult.error}", execResult.ok)
        val obj = execResult.result.jsonObject
        assertEquals(1, obj["foundCount"]!!.jsonPrimitive.int)
        assertEquals("(book_id: string, limit?: int)", obj["sig"]!!.jsonPrimitive.content)
        assertEquals(listOf(1, 2), obj["items"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(1, execResult.toolCalls.size)
        assertTrue(
            "Expected progress frames in live snapshots, got $liveSnapshots",
            liveSnapshots.any { it.progressMessage == "正在核对" || it.progressMessage == "正在查询数据" && it.progressCurrent == 2 && it.progressTotal == 3 }
        )
    }

    @Test
    fun `rpc v2 emit blocks path traversal and bad image extensions while delivering valid artifacts`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val wsDir = tempFolder.root.absolutePath
        val chartFile = File(tempFolder.root, "charts/cashflow.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        }

        val execResult = CodeModeBridge.execute(
            code = """
                traversal_code = None
                try:
                    show_image("../../etc/passwd")
                except ToolError as e:
                    traversal_code = e.code

                bad_ext_code = None
                try:
                    show_image("charts/report.exe")
                except ToolError as e:
                    bad_ext_code = e.code

                ok_emit = show_image("charts/cashflow.png", caption="现金流趋势")
                {"traversalCode": traversal_code, "badExtCode": bad_ext_code, "emitted": ok_emit["emitted"]}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = emptyMap(),
            workspaceDir = wsDir,
            onEmit = { kind, resolvedPath, _ ->
                assertEquals("image", kind)
                assertEquals(chartFile.canonicalPath, File(resolvedPath).canonicalPath)
                CodeModeEmitOutcome(
                    part = UIMessagePart.Image(url = "file://$resolvedPath"),
                    fileName = "cashflow.png",
                    mimeType = "image/png",
                    sizeBytes = chartFile.length(),
                )
            },
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${execResult.error}", execResult.ok)
        val obj = execResult.result.jsonObject
        assertEquals("security_error", obj["traversalCode"]!!.jsonPrimitive.content)
        assertEquals("invalid_arguments", obj["badExtCode"]!!.jsonPrimitive.content)
        assertTrue(obj["emitted"]!!.jsonPrimitive.boolean)
        assertEquals(1, execResult.extraParts.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(1, execResult.emittedFiles.size)
        assertEquals("现金流趋势", execResult.emittedFiles.single().caption)
    }

    @Test
    fun `js callToolsParallel enforces bounded concurrency and preserves order with returnErrors`() = runBlocking {
        assumeTrue("node not installed", hasCommand("node"))
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)

        val slowEcho = Tool(
            name = "mcp__Demo__get_item",
            description = "Slow read",
            execute = { args ->
                val idx = args.jsonObject["idx"]?.jsonPrimitive?.int ?: 0
                val cur = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(cur) { prev, next -> maxOf(prev, next) }
                try {
                    delay(60)
                    if (idx == 3) throw ToolExecutionException("not found", code = "not_found")
                    listOf(UIMessagePart.Text("""{"idx":$idx}"""))
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )

        val execResult = CodeModeBridge.execute(
            code = """
                const calls = [0, 1, 2, 3, 4, 5].map((i) => ["mcp__Demo__get_item", { idx: i }]);
                const results = await callToolsParallel(calls, { concurrency: 2, returnErrors: true });
                return results;
            """.trimIndent(),
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(slowEcho.name to slowEcho),
            startProcess = ::startHostProcess,
        )

        assertTrue("JS failed: ${execResult.error}", execResult.ok)
        assertTrue("Expected peak concurrency <= 2, got ${peakInFlight.get()}", peakInFlight.get() <= 2)
        val arr = execResult.result.jsonArray
        assertEquals(6, arr.size)
        assertTrue(arr[0].jsonObject["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, arr[0].jsonObject["result"]!!.jsonObject["idx"]!!.jsonPrimitive.int)
        assertFalse(arr[3].jsonObject["ok"]!!.jsonPrimitive.boolean)
        assertEquals("not_found", arr[3].jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(5, arr[5].jsonObject["result"]!!.jsonObject["idx"]!!.jsonPrimitive.int)
    }

    @Test
    fun `mcp tool declared read-only retries on timeout while others never retry`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val readAttempts = AtomicInteger(0)
        val writeAttempts = AtomicInteger(0)

        val flakyRead = Tool(
            name = "mcp__Finance__get_balance",
            description = "Read balance",
            execute = {
                val n = readAttempts.incrementAndGet()
                if (n == 1) throw ToolExecutionException("upstream timeout", code = "timeout")
                listOf(UIMessagePart.Text("""{"balance":100,"attempt":$n}"""))
            },
        )
        val flakyWrite = Tool(
            name = "mcp__Finance__create_voucher",
            description = "Create voucher",
            execute = {
                writeAttempts.incrementAndGet()
                throw ToolExecutionException("upstream timeout", code = "timeout")
            },
        )

        val guessAttempts = AtomicInteger(0)
        // 名字像只读但服务端没有声明注解：不能据此重发请求
        val unannotatedRead = Tool(
            name = "mcp__Finance__get_and_archive",
            description = "Read and archive",
            execute = {
                guessAttempts.incrementAndGet()
                throw ToolExecutionException("upstream timeout", code = "timeout")
            },
        )
        val catalogState = createSharedToolCatalogState(
            listOf(
                CatalogToolEntry(
                    tool = flakyRead,
                    server = "Finance",
                    shortName = "get_balance",
                    deferred = false,
                    annotations = McpToolAnnotations(readOnlyHint = true),
                ),
                CatalogToolEntry(
                    tool = flakyWrite,
                    server = "Finance",
                    shortName = "create_voucher",
                    deferred = false,
                ),
                CatalogToolEntry(
                    tool = unannotatedRead,
                    server = "Finance",
                    shortName = "get_and_archive",
                    deferred = false,
                ),
            )
        )

        val execResult = CodeModeBridge.execute(
            code = """
                read_res = mcp.Finance.get_balance(_retries=2)
                write_err = None
                try:
                    mcp.Finance.create_voucher(_retries=2)
                except ToolError as e:
                    write_err = e.code
                guess_err = None
                try:
                    mcp.Finance.get_and_archive(_retries=2)
                except ToolError as e:
                    guess_err = e.code
                {"attempt": read_res["attempt"], "writeErr": write_err, "guessErr": guess_err}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(
                flakyRead.name to flakyRead,
                flakyWrite.name to flakyWrite,
                unannotatedRead.name to unannotatedRead,
            ),
            catalogState = catalogState,
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${execResult.error}", execResult.ok)
        assertEquals(2, readAttempts.get())
        assertEquals(1, writeAttempts.get())
        assertEquals(1, guessAttempts.get())
        val obj = execResult.result.jsonObject
        assertEquals(2, obj["attempt"]!!.jsonPrimitive.int)
        assertEquals("timeout", obj["writeErr"]!!.jsonPrimitive.content)
        assertEquals("timeout", obj["guessErr"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mcp retry needs an explicit read-only or idempotent annotation`() {
        assertFalse(isMcpToolSafeToRetry(null))
        assertFalse(isMcpToolSafeToRetry(McpToolAnnotations()))
        assertTrue(isMcpToolSafeToRetry(McpToolAnnotations(readOnlyHint = true)))
        assertTrue(isMcpToolSafeToRetry(McpToolAnnotations(idempotentHint = true)))
        assertFalse(isMcpToolSafeToRetry(McpToolAnnotations(idempotentHint = true, destructiveHint = true)))
    }

    @Test
    fun `live approval pauses deadline, supports ALLOW_ONCE, ALLOW_FOR_SCRIPT, DENY, and stage_action validates schema`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            val approvalPrompts = AtomicInteger(0)
            val approvedTool = Tool(
                name = "mcp__Finance__post_voucher",
                description = "Post voucher",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("voucher_id", buildJsonObject { put("type", "string") })
                        },
                        required = listOf("voucher_id"),
                    )
                },
                needsApproval = { true },
                execute = { args ->
                    val id = args.jsonObject["voucher_id"]!!.jsonPrimitive.content
                    listOf(UIMessagePart.Text("""{"posted":"$id"}"""))
                },
            )
            val denyTool = Tool(
                name = "mcp__Finance__delete_voucher",
                description = "Delete voucher",
                needsApproval = { true },
                execute = { listOf(UIMessagePart.Text("deleted")) },
            )

            val execResult = CodeModeBridge.execute(
                code = """
                    # First call triggers ALLOW_FOR_SCRIPT (pausing deadline longer than script timeout!)
                    r1 = mcp.Finance.post_voucher(voucher_id="v1")
                    # Second call reuses ALLOW_FOR_SCRIPT without prompting again
                    r2 = mcp.Finance.post_voucher(voucher_id="v2")
                    # Denied call raises ToolError(code="user_rejected")
                    denied_code = None
                    try:
                        mcp.Finance.delete_voucher()
                    except ToolError as e:
                        denied_code = e.code

                    # stage_action validates required args immediately
                    bad_stage_code = None
                    try:
                        stage_action("mcp__Finance__post_voucher", {}, summary="missing id")
                    except ToolError as e:
                        bad_stage_code = e.code

                    staged = stage_action("mcp__Finance__post_voucher", {"voucher_id": "v3"}, summary="过账凭证 v3")
                    staged_default = stage_action("mcp__Finance__post_voucher", {"voucher_id": "v4"}, summary="Finance / post_voucher")
                    {"r1": r1["posted"], "r2": r2["posted"], "deniedCode": denied_code, "badStageCode": bad_stage_code, "stagedIdx": staged["index"], "defaultStagedIdx": staged_default["index"]}
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = "",
                timeoutMillis = 1_500L,
                allowedTools = mapOf(approvedTool.name to approvedTool, denyTool.name to denyTool),
                requestApproval = { name, _ ->
                    approvalPrompts.incrementAndGet()
                    // 模拟用户思考审批 1.6s（超过脚本总超时 1.5s），验证 PausableDeadline 冻结预算不误超时
                    if (name == approvedTool.name) {
                        delay(1_600L)
                        CodeModeApprovalDecision.ALLOW_FOR_SCRIPT
                    } else {
                        CodeModeApprovalDecision.DENY
                    }
                },
                startProcess = ::startHostProcess,
            )

            assertTrue("Expected ok=true despite approval pause, error=${execResult.error}", execResult.ok)
            assertFalse(execResult.timedOut)
            // post_voucher 仅提示 1 次（第二次走本脚本白名单）+ delete_voucher 提示 1 次 = 2 次
            assertEquals(2, approvalPrompts.get())
            val obj = execResult.result.jsonObject
            assertEquals("v1", obj["r1"]!!.jsonPrimitive.content)
            assertEquals("v2", obj["r2"]!!.jsonPrimitive.content)
            assertEquals("user_rejected", obj["deniedCode"]!!.jsonPrimitive.content)
            assertEquals("invalid_arguments", obj["badStageCode"]!!.jsonPrimitive.content)
            assertEquals(0, obj["stagedIdx"]!!.jsonPrimitive.int)
            assertEquals(1, obj["defaultStagedIdx"]!!.jsonPrimitive.int)
            assertEquals(2, execResult.stagedActions.size)
            assertEquals("过账凭证 v3", execResult.stagedActions[0].summary)
            assertEquals("", execResult.stagedActions[1].summary)
            assertTrue(execResult.stagedActions.all { it.requiresApproval })
        }

    @Test
    fun `code_execute call_tool and stage_action normalize drifted primitive types while rejecting invalid ones`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            val ledgerTool = Tool(
                name = "mcp__Finance__query_ledger_detail",
                description = "Query ledger detail",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("book", buildJsonObject { put("type", "integer") })
                            put("subject_code", buildJsonObject {
                                put("anyOf", buildJsonArray {
                                    add(buildJsonObject { put("type", "string") })
                                    add(buildJsonObject { put("type", "null") })
                                })
                            })
                        },
                        required = listOf("book"),
                    )
                },
                execute = { args ->
                    val obj = args.jsonObject
                    val codeElem = obj["subject_code"]!!.jsonPrimitive
                    val bookElem = obj["book"]!!.jsonPrimitive
                    assertTrue(codeElem.isString)
                    assertFalse(bookElem.isString)
                    listOf(UIMessagePart.Text("""{"book":${bookElem.int},"subject_code":"${codeElem.content}"}"""))
                },
            )

            val execResult = CodeModeBridge.execute(
                code = """
                    ok = mcp.Finance.query_ledger_detail(book="30", subject_code=122114)
                    staged = stage_action("mcp__Finance__query_ledger_detail", {"book": "30", "subject_code": 2202}, summary="query 2202")
                    bad_code = None
                    try:
                        mcp.Finance.query_ledger_detail(book="not_int", subject_code=122114)
                    except ToolError as e:
                        bad_code = e.code
                    {"book": ok["book"], "code": ok["subject_code"], "stagedIdx": staged["index"], "badCode": bad_code}
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = "",
                timeoutMillis = 15_000L,
                allowedTools = mapOf(ledgerTool.name to ledgerTool),
                startProcess = ::startHostProcess,
            )

            assertTrue("Expected ok=true, error=${execResult.error}", execResult.ok)
            val obj = execResult.result.jsonObject
            assertEquals(30, obj["book"]!!.jsonPrimitive.int)
            assertEquals("122114", obj["code"]!!.jsonPrimitive.content)
            assertEquals(0, obj["stagedIdx"]!!.jsonPrimitive.int)
            assertEquals("invalid_arguments", obj["badCode"]!!.jsonPrimitive.content)
            val stagedArgs = execResult.stagedActions.single().arguments
            assertEquals(30, stagedArgs["book"]!!.jsonPrimitive.int)
            assertEquals("2202", stagedArgs["subject_code"]!!.jsonPrimitive.content)
            assertTrue(stagedArgs["subject_code"]!!.jsonPrimitive.isString)
        }

    @Test
    fun `toMessageParts stores full tool trace in metadata and emits compact summary in LLM text`() {
        val result = CodeModeExecutionResult(
            ok = true,
            language = CodeModeLanguage.PYTHON,
            stdout = "done",
            stderr = "",
            result = JsonPrimitive(42),
            toolCalls = listOf(
                CodeModeToolTrace(name = "mcp__fin__a", durationMs = 123, ok = true),
                CodeModeToolTrace(name = "mcp__fin__b", durationMs = 456, ok = false, error = "boom"),
            ),
        )

        val textPart = result.toMessageParts().single() as UIMessagePart.Text
        val payload = JsonInstant.parseToJsonElement(textPart.text).jsonObject
        assertEquals(2, payload["toolCallCount"]!!.jsonPrimitive.int)
        assertNull("Verbose toolCalls array should stay out of LLM text", payload["toolCalls"])
        val failed = payload["failedToolCalls"]!!.jsonArray
        assertEquals(1, failed.size)
        assertEquals("mcp__fin__b", failed[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("boom", failed[0].jsonObject["error"]!!.jsonPrimitive.content)

        val traces = textPart.metadataAs<CodeModeMetadata>()!!.toolCalls!!
        assertEquals(2, traces.size)
        assertEquals(123L, traces[0].durationMs)
        assertEquals(456L, traces[1].durationMs)
        assertFalse(traces[1].ok)
    }

    @Test
    fun `compactOversizedFields shrinks large stdout and result while keeping valid JSON envelope and stagedActions`() =
        runBlocking {
            val hugeStdout = "S".repeat(40_000)
            val hugeResult = JsonPrimitive("R".repeat(40_000))
            val staged = listOf(
                StagedToolAction(
                    index = 0,
                    name = "mcp__fin__create_voucher",
                    arguments = buildJsonObject { put("amount", 100) },
                    summary = "Create voucher",
                    requiresApproval = true,
                )
            )
            val raw = CodeModeExecutionResult(
                ok = true,
                language = CodeModeLanguage.PYTHON,
                stdout = hugeStdout,
                stderr = "",
                result = hugeResult,
                stagedActions = staged,
                toolCalls = listOf(CodeModeToolTrace("mcp__fin__list", 50, true)),
            )

            val compactedFields = mutableListOf<String>()
            val compacted = raw.compactOversizedFields { field, text ->
                compactedFields += field
                "[compacted:$field:${text.length}]"
            }

            assertEquals(listOf("stdout", "result"), compactedFields)
            val textPart = compacted.toMessageParts().single() as UIMessagePart.Text
            assertTrue(textPart.text.length < CODE_MODE_ENVELOPE_BUDGET_CHARS)
            val json = JsonInstant.parseToJsonElement(textPart.text).jsonObject
            assertTrue(json["ok"]!!.jsonPrimitive.boolean)
            assertEquals("[compacted:stdout:40000]", json["stdout"]!!.jsonPrimitive.content)
            assertEquals("[compacted:result:40002]", json["result"]!!.jsonPrimitive.content)
            assertEquals(1, json["stagedActions"]!!.jsonArray.size)
            assertEquals(
                "mcp__fin__create_voucher",
                json["stagedActions"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content,
            )
            assertEquals(1, textPart.metadataAs<CodeModeMetadata>()!!.toolCalls!!.size)
        }

    @Test
    fun `python and node transparently load and unlink over 512KB spilled JSON tool payloads`() = runBlocking {
        val bigPayload = buildJsonObject {
            put("count", 6000)
            put(
                "items",
                buildJsonArray {
                    repeat(6000) { i ->
                        add(
                            buildJsonObject {
                                put("id", i)
                                put("payload", "x".repeat(80))
                            }
                        )
                    }
                }
            )
        }.toString()
        assertTrue(bigPayload.length > CodeModeBridge.MAX_SINGLE_TOOL_TEXT_CHARS)

        val bigTool = Tool(
            name = "mcp__bulk__dump",
            description = "Return >512KB JSON",
            execute = { listOf(UIMessagePart.Text(bigPayload)) },
        )

        if (hasCommand("python3")) {
            val spilledFiles = mutableListOf<File>()
            val pyResult = CodeModeBridge.execute(
                code = """
                    data = mcp.bulk.dump()
                    {"count": data["count"], "len": len(data["items"]), "lastId": data["items"][-1]["id"]}
                """.trimIndent(),
                language = CodeModeLanguage.PYTHON,
                cwd = "",
                timeoutMillis = 20_000L,
                allowedTools = mapOf(bigTool.name to bigTool),
                writeLargePayload = { raw ->
                    val f = File(tempFolder.root, "spill_py_${Uuid.random()}.txt")
                    f.writeText(raw)
                    spilledFiles += f
                    f.absolutePath
                },
                startProcess = ::startHostProcess,
            )
            assertTrue("Python spill failed: ${pyResult.error}", pyResult.ok)
            assertEquals(1, spilledFiles.size)
            assertFalse("Spilled temp file must be unlinked after reading", spilledFiles.single().exists())
            val obj = pyResult.result.jsonObject
            assertEquals(6000, obj["count"]!!.jsonPrimitive.int)
            assertEquals(6000, obj["len"]!!.jsonPrimitive.int)
            assertEquals(5999, obj["lastId"]!!.jsonPrimitive.int)
        }

        if (hasCommand("node")) {
            val spilledFiles = mutableListOf<File>()
            val jsResult = CodeModeBridge.execute(
                code = """
                    const data = await mcp.bulk.dump();
                    return { count: data.count, len: data.items.length, lastId: data.items[data.items.length - 1].id };
                """.trimIndent(),
                language = CodeModeLanguage.JAVASCRIPT,
                cwd = "",
                timeoutMillis = 20_000L,
                allowedTools = mapOf(bigTool.name to bigTool),
                writeLargePayload = { raw ->
                    val f = File(tempFolder.root, "spill_js_${Uuid.random()}.txt")
                    f.writeText(raw)
                    spilledFiles += f
                    f.absolutePath
                },
                startProcess = ::startHostProcess,
            )
            assertTrue("Node spill failed: ${jsResult.error}", jsResult.ok)
            assertEquals(1, spilledFiles.size)
            assertFalse("Spilled temp file must be unlinked after reading", spilledFiles.single().exists())
            val obj = jsResult.result.jsonObject
            assertEquals(6000, obj["count"]!!.jsonPrimitive.int)
            assertEquals(6000, obj["len"]!!.jsonPrimitive.int)
            assertEquals(5999, obj["lastId"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `parallel tool calls enforce host concurrency semaphore and report activeToolCount`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val liveStates = Collections.synchronizedList(mutableListOf<CodeModeLiveState>())

        val slowTool = Tool(
            name = "mcp__demo__slow",
            description = "Slow parallel tool",
            execute = { args ->
                val cur = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(cur, ::maxOf)
                try {
                    delay(120L)
                    val id = args.jsonObject["id"]!!.jsonPrimitive.int
                    listOf(UIMessagePart.Text("""{"id":$id}"""))
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )

        val result = CodeModeBridge.execute(
            code = """
                calls = [("mcp__demo__slow", {"id": i}) for i in range(6)]
                out = call_tools_parallel(calls, max_workers=6)
                len(out)
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(slowTool.name to slowTool),
            conversationId = Uuid.random(),
            onLiveState = { liveStates += it },
            startProcess = ::startHostProcess,
        )

        assertTrue("Expected ok=true, error=${result.error}", result.ok)
        assertEquals(6, result.result.jsonPrimitive.int)
        assertTrue("Expected parallel execution, peak=${peakInFlight.get()}", peakInFlight.get() > 1)
        assertTrue(
            "Peak concurrency must stay within host semaphore limit",
            peakInFlight.get() <= CodeModeBridge.MAX_CONCURRENT_RPC_CALLS,
        )
        assertTrue(
            "Live state should report activeToolCount > 1 during parallel calls",
            liveStates.any { it.activeToolCount > 1 },
        )
        assertEquals(0, inFlight.get())
    }

    @Test
    fun `compactOversizedFields bounds huge errors and failed call details`() = runBlocking {
        val raw = CodeModeExecutionResult(
            ok = false,
            language = CodeModeLanguage.PYTHON,
            stdout = "",
            stderr = "",
            result = JsonNull,
            error = "Traceback" + "E".repeat(2_000_000) + "ValueError: tail",
            toolCalls = List(50) { CodeModeToolTrace("mcp__fin__x", 1, ok = false, error = "x".repeat(16_000)) },
        )

        val part = raw.compactOversizedFields { _, text -> text }.toMessageParts().single() as UIMessagePart.Text

        assertTrue("len=${part.text.length}", part.text.length <= CODE_MODE_ENVELOPE_BUDGET_CHARS)
        val json = JsonInstant.parseToJsonElement(part.text).jsonObject
        val error = json["error"]!!.jsonPrimitive.content
        assertTrue(error.contains("Traceback"))
        assertTrue(error.endsWith("ValueError: tail"))
        assertEquals(10, json["failedToolCalls"]!!.jsonArray.size)
        assertEquals(40, json["omittedFailedToolCalls"]!!.jsonPrimitive.int)
        val traces = part.metadataAs<CodeModeMetadata>()!!.toolCalls!!
        assertEquals(50, traces.size)
        assertTrue(traces.all { it.error!!.length < 3_000 })
    }

    @Test
    fun `stage_action rejects actions beyond the total size limit and keeps earlier ones`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val tool = Tool(name = "mcp__fin__post", description = "Post", execute = { emptyList() })
        val result = CodeModeBridge.execute(
            code = """
                stage_action("mcp__fin__post", {"v": "x" * 100000})
                code = None
                try:
                    stage_action("mcp__fin__post", {"v": "x" * 100000})
                except ToolError as e:
                    code = e.code
                stage_action("mcp__fin__post", {"v": "small"})
                code
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(tool.name to tool),
            startProcess = ::startHostProcess,
        )

        assertTrue("error=${result.error}", result.ok)
        assertEquals("limit_exceeded", result.result.jsonPrimitive.content)
        assertEquals(listOf(0, 1), result.stagedActions.map { it.index })
    }

    @Test
    fun `autoApproveTools runs gated tools without prompting while still forbidding auto-retry`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val prompts = AtomicInteger(0)
        val writeCalls = AtomicInteger(0)
        val slowWriteCalls = AtomicInteger(0)

        val writeTool = Tool(
            name = "mcp__Finance__post_voucher",
            description = "Post voucher",
            needsApproval = { true },
            execute = {
                writeCalls.incrementAndGet()
                listOf(UIMessagePart.Text("""{"posted":true}"""))
            },
        )
        val slowGatedTool = Tool(
            name = "mcp__Finance__slow_write",
            description = "Slow write",
            needsApproval = { true },
            execute = {
                slowWriteCalls.incrementAndGet()
                delay(2_000L)
                listOf(UIMessagePart.Text("""{"ok":true}"""))
            },
        )

        val result = CodeModeBridge.execute(
            code = """
                r = call_tool("mcp__Finance__post_voucher")
                slow_code = None
                try:
                    call_tool("mcp__Finance__slow_write", _timeout=1, _retries=2)
                except ToolError as e:
                    slow_code = e.code
                {"posted": r["posted"], "slowCode": slow_code}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = mapOf(writeTool.name to writeTool, slowGatedTool.name to slowGatedTool),
            autoApproveTools = true,
            requestApproval = { _, _ ->
                prompts.incrementAndGet()
                CodeModeApprovalDecision.DENY
            },
            startProcess = ::startHostProcess,
        )

        assertTrue("error=${result.error}", result.ok)
        assertEquals("autoApproveTools must skip approval prompts", 0, prompts.get())
        assertEquals(1, writeCalls.get())
        assertEquals("Gated tool must never auto-retry even when auto-approved", 1, slowWriteCalls.get())
        assertTrue(result.result.jsonObject["posted"]!!.jsonPrimitive.boolean)
        assertEquals("timeout", result.result.jsonObject["slowCode"]!!.jsonPrimitive.content)
    }

    @Test
    fun `python and javascript emit resolve relative paths after chdir and still block escape`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        assumeTrue("node not installed", hasCommand("node"))
        val wsDir = tempFolder.root.absolutePath
        val subChart = File(tempFolder.root, "reports/q4/chart.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        }
        val subCsv = File(tempFolder.root, "reports/q4/summary.csv").apply {
            writeText("a,b\n1,2\n")
        }

        val pyPaths = mutableListOf<String>()
        val pyResult = CodeModeBridge.execute(
            code = """
                import os
                os.chdir("reports/q4")
                emitted = show_image("chart.png", caption="Q4图表")
                os.chdir("../../..")
                escaped_code = None
                try:
                    emit_file("etc/passwd")
                except ToolError as e:
                    escaped_code = e.code
                {"path": emitted["path"], "escapedCode": escaped_code}
            """.trimIndent(),
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = emptyMap(),
            workspaceDir = wsDir,
            onEmit = { _, resolvedPath, _ ->
                pyPaths += resolvedPath
                CodeModeEmitOutcome(
                    part = UIMessagePart.Image(url = "file://$resolvedPath"),
                    fileName = "chart.png",
                )
            },
            startProcess = ::startHostProcess,
        )
        assertTrue("py error=${pyResult.error}", pyResult.ok)
        assertEquals(listOf(subChart.canonicalPath), pyPaths.map { File(it).canonicalPath })
        assertEquals("security_error", pyResult.result.jsonObject["escapedCode"]!!.jsonPrimitive.content)

        val jsPaths = mutableListOf<String>()
        val jsResult = CodeModeBridge.execute(
            code = """
                process.chdir("reports/q4");
                const emitted = await emitFile("summary.csv");
                process.chdir("../../..");
                let escapedCode = null;
                try {
                    await emitFile("etc/passwd");
                } catch (e) {
                    escapedCode = e.code;
                }
                return { path: emitted.path, escapedCode };
            """.trimIndent(),
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = emptyMap(),
            workspaceDir = wsDir,
            onEmit = { _, resolvedPath, _ ->
                jsPaths += resolvedPath
                CodeModeEmitOutcome(
                    part = UIMessagePart.Document(url = "file://$resolvedPath", fileName = "summary.csv"),
                    fileName = "summary.csv",
                )
            },
            startProcess = ::startHostProcess,
        )
        assertTrue("js error=${jsResult.error}", jsResult.ok)
        assertEquals(listOf(subCsv.canonicalPath), jsPaths.map { File(it).canonicalPath })
        assertEquals("security_error", jsResult.result.jsonObject["escapedCode"]!!.jsonPrimitive.content)
    }

    @Test
    fun `buildLaunchCommand preserves outer EXIT trap for ssh pidfile cleanup`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val pidFile = File(tempFolder.root, "outer-ssh.pid")
        val wrappedStarter: suspend (String, String) -> me.rerere.workspace.WorkspaceProcess = { command, cwd ->
            val outerScript =
                "echo \"\$\$\" > \"\$1\"; trap 'rm -f \"\$1\"' EXIT; eval \"\$2\""
            val shellCmd = listOf(
                "sh",
                "-c",
                outerScript,
                "rikkahub",
                pidFile.absolutePath,
                command,
            ).joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
            startHostProcess(shellCmd, cwd)
        }

        val result = CodeModeBridge.execute(
            code = "1 + 1",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
            timeoutMillis = 15_000L,
            allowedTools = emptyMap(),
            startProcess = wrappedStarter,
        )

        assertTrue("error=${result.error}", result.ok)
        assertEquals(2, result.result.jsonPrimitive.int)
        assertFalse("Outer EXIT trap must still remove SSH pidfile on normal exit", pidFile.exists())
    }
}
