package me.rerere.rikkahub.data.ai.tools

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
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
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpClientUnavailableException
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
}
