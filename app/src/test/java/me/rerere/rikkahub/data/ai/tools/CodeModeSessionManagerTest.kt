package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.workspace.HostShellRunner
import me.rerere.workspace.WorkspaceProcess
import me.rerere.workspace.WorkspaceShellContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

class CodeModeSessionManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val runner = HostShellRunner()

    private fun startHostProcess(command: String, cwd: String) = runner.startProcess(
        WorkspaceShellContext(
            root = "test-repl",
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
    fun `workers beyond the per-workspace cap evict the least recently used idle one`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val clock = AtomicLong(1_000L)
        val manager = CodeModeSessionManager(
            idleTimeoutMs = 5 * 60 * 1000L,
            clockMs = { clock.get() },
            maxWorkersPerWorkspace = 2,
        )
        fun keyOf(workspaceId: String = "ws-cap") = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = workspaceId,
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        suspend fun run(key: CodeModeSessionKey) = manager.execute(
            key = key,
            code = "1",
            timeoutMillis = 10_000L,
            allowedTools = emptyMap(),
            startProcess = ::startHostProcess,
        ).also { clock.addAndGet(1_000L) }

        val oldest = keyOf()
        val second = keyOf()
        val otherWorkspace = keyOf("ws-other")
        try {
            assertTrue(run(oldest).ok)
            assertTrue(run(second).ok)
            assertTrue(run(otherWorkspace).ok)
            assertEquals(3, manager.activeWorkerCount())

            // 第三个会话落在同一工作区：回收最久没用的 oldest，另一个工作区不受影响
            assertTrue(run(keyOf()).ok)
            assertEquals(3, manager.activeWorkerCount())

            val again = run(oldest)
            assertTrue(again.ok)
            assertFalse(again.reusedSession)
            assertEquals("worker_evicted", again.resetReason)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `resetIdleWorkers only resets workers on the given workspaces and reports the reason`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val manager = CodeModeSessionManager(idleTimeoutMs = 5 * 60 * 1000L)
        fun keyOf(workspaceId: String) = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = workspaceId,
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        suspend fun run(key: CodeModeSessionKey, code: String) = manager.execute(
            key = key,
            code = code,
            timeoutMillis = 10_000L,
            allowedTools = emptyMap(),
            startProcess = ::startHostProcess,
        )

        val remote = keyOf("ws-ssh")
        val local = keyOf("ws-local")
        try {
            assertTrue(run(remote, "x = 1").ok)
            assertTrue(run(local, "y = 2").ok)

            assertEquals(1, manager.resetIdleWorkers(setOf("ws-ssh"), "network_changed"))
            assertEquals(0, manager.resetIdleWorkers(emptySet(), "network_changed"))

            val remoteAgain = run(remote, "1")
            assertTrue(remoteAgain.ok)
            assertFalse(remoteAgain.reusedSession)
            assertEquals("network_changed", remoteAgain.resetReason)

            // 不在名单里的工作区保留变量
            val localAgain = run(local, "y")
            assertTrue(localAgain.ok)
            assertTrue(localAgain.reusedSession)
            assertNull(localAgain.resetReason)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `python persistent worker reuses variables across turns, isolates stdout, handles reset and timeout recovery`() =
        runBlocking {
            assumeTrue("python3 not installed", hasCommand("python3"))
            val clock = AtomicLong(1_000L)
            val manager = CodeModeSessionManager(
                idleTimeoutMs = 5 * 60 * 1000L,
                clockMs = { clock.get() },
            )
            val key = CodeModeSessionKey(
                conversationId = Uuid.random(),
                workspaceId = "ws-1",
                language = CodeModeLanguage.PYTHON,
                cwd = "",
            )

            try {
                // Turn 1: define variables and print stdout
                val t1 = manager.execute(
                    key = key,
                    code = """
                        print("turn1 stdout")
                        data = [10, 20, 30]
                        multiplier = 2
                        sum(data)
                    """.trimIndent(),
                    timeoutMillis = 10_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("t1 error: ${t1.error}", t1.ok)
                assertFalse(t1.reusedSession)
                assertFalse(t1.sessionReset)
                assertEquals(60, t1.result.jsonPrimitive.int)
                assertEquals("turn1 stdout", t1.stdout.trim())
                assertEquals("list[3]", t1.variables?.get("data")?.jsonPrimitive?.content)

                // Turn 2: reuse data & multiplier, verify turn1 stdout is NOT duplicated
                val t2 = manager.execute(
                    key = key,
                    code = """
                        print("turn2 stdout")
                        sum(x * multiplier for x in data)
                    """.trimIndent(),
                    timeoutMillis = 10_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("t2 error: ${t2.error}", t2.ok)
                assertTrue(t2.reusedSession)
                assertFalse(t2.sessionReset)
                assertEquals(120, t2.result.jsonPrimitive.int)
                assertEquals("turn2 stdout", t2.stdout.trim())
                assertFalse(t2.includeVariablesInPayload)
                assertEquals("list[3]", t2.variables?.get("data")?.jsonPrimitive?.content)

                // Turn 2b: only the changed summary is sent, while metadata keeps the full snapshot
                val t2b = manager.execute(
                    key = key,
                    code = """
                        multiplier = [3]
                        label = "ready"
                        None
                    """.trimIndent(),
                    timeoutMillis = 10_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("t2b error: ${t2b.error}", t2b.ok)
                assertTrue(t2b.reusedSession)
                assertTrue(t2b.includeVariablesInPayload)
                assertEquals(
                    setOf("multiplier", "label"),
                    t2b.variablesForPayload?.keys,
                )
                assertTrue(t2b.removedVariables.isEmpty())
                assertEquals(
                    setOf("data", "multiplier", "label"),
                    t2b.variables?.keys,
                )

                // Turn 3: reset=true clears variables cleanly
                val t3 = manager.execute(
                    key = key,
                    code = """"data" in globals()""",
                    timeoutMillis = 10_000L,
                    allowedTools = emptyMap(),
                    reset = true,
                    startProcess = ::startHostProcess,
                )
                assertTrue("t3 error: ${t3.error}", t3.ok)
                assertFalse(t3.reusedSession)
                assertTrue(t3.sessionReset)
                assertEquals("explicit_reset", t3.resetReason)
                assertEquals(false, t3.result.jsonPrimitive.content.toBoolean())

                // Turn 4: trigger timeout -> worker killed & removed
                val t4 = manager.execute(
                    key = key,
                    code = "import time; time.sleep(5)",
                    timeoutMillis = 500L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertFalse(t4.ok)
                assertTrue(t4.timedOut)
                assertEquals(0, manager.activeWorkerCount())

                // Turn 5: next run transparently restarts worker and reports sessionReset=true
                val t5 = manager.execute(
                    key = key,
                    code = "42",
                    timeoutMillis = 10_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("t5 error: ${t5.error}", t5.ok)
                assertTrue(t5.sessionReset)
                assertEquals("previous_timeout_or_cancel", t5.resetReason)
                assertEquals(42, t5.result.jsonPrimitive.int)
                assertEquals(1, manager.activeWorkerCount())

                // Idle eviction after 5 minutes
                clock.addAndGet(5 * 60 * 1000L + 1L)
                val evicted = manager.evictIdleWorkers()
                assertEquals(1, evicted)
                assertEquals(0, manager.activeWorkerCount())
            } finally {
                manager.closeAll()
            }
        }

    @Test
    fun `python variable summary is bounded and survives hostile descriptors`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val manager = CodeModeSessionManager()
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-vars",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        try {
            val result = manager.execute(
                key = key,
                code = """
                    class BadLength(list):
                        def __len__(self):
                            raise RuntimeError("len boom")
                    class BadShape:
                        @property
                        def shape(self):
                            raise RuntimeError("shape boom")
                    bad_list = BadLength()
                    bad_shape = BadShape()
                    globals()["v" * 300] = 1
                    42
                """.trimIndent(),
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )

            assertTrue("summary failure leaked into execution: ${result.error}", result.ok)
            val variables = result.variables!!
            assertEquals("BadLength", variables["bad_list"]?.jsonPrimitive?.content)
            assertEquals("BadShape", variables["bad_shape"]?.jsonPrimitive?.content)
            assertTrue(variables.keys.all { it.length <= 120 })
            assertTrue(variables.values.all { it.jsonPrimitive.content.length <= 120 })
            assertTrue(variables.keys.any { it.endsWith("...") })
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `node variable summary is bounded and survives hostile proxy`() = runBlocking {
        assumeTrue("node not installed", hasCommand("node"))
        val manager = CodeModeSessionManager()
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-node-vars",
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
        )
        try {
            val result = manager.execute(
                key = key,
                code = """
                    hostile = new Proxy({}, { ownKeys() { throw new Error("keys boom"); } });
                    state = new Proxy({}, { ownKeys() { throw new Error("state boom"); } });
                    globalThis["v".repeat(300)] = 1;
                    42
                """.trimIndent(),
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )

            assertTrue("summary failure leaked into execution: ${result.error}", result.ok)
            val variables = result.variables!!
            assertEquals("Object", variables["hostile"]?.jsonPrimitive?.content)
            assertTrue(variables.keys.all { it.length <= 120 })
            assertTrue(variables.values.all { it.jsonPrimitive.content.length <= 120 })
            assertTrue(variables.keys.any { it.endsWith("...") })
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `node persistent worker preserves state across turns and isolates incremental stdout`() = runBlocking {
        assumeTrue("node not installed", hasCommand("node"))
        val manager = CodeModeSessionManager()
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-node",
            language = CodeModeLanguage.JAVASCRIPT,
            cwd = "",
        )
        try {
            val t1 = manager.execute(
                key = key,
                code = """
                    console.log("first js log");
                    state.items = [1, 2, 3, 4];
                    sharedFactor = 10;
                    return state.items.length;
                """.trimIndent(),
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("node t1 error: ${t1.error}", t1.ok)
            assertFalse(t1.reusedSession)
            assertEquals(4, t1.result.jsonPrimitive.int)
            assertEquals("first js log", t1.stdout.trim())

            val t2 = manager.execute(
                key = key,
                code = """
                    console.log("second js log");
                    return state.items.reduce((a, b) => a + b, 0) * sharedFactor;
                """.trimIndent(),
                timeoutMillis = 10_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("node t2 error: ${t2.error}", t2.ok)
            assertTrue(t2.reusedSession)
            assertEquals(100, t2.result.jsonPrimitive.int)
            assertEquals("second js log", t2.stdout.trim())
            assertNull(t2.resetReason)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `idle worker whose connection broke is replaced before any code is sent to it`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val clock = AtomicLong(1_000L)
        val manager = CodeModeSessionManager(clockMs = { clock.get() }, probeTimeoutMs = 1_000L)
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-ssh",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        val log = File(tempFolder.root, "runs.txt")
        val processes = mutableListOf<BreakableProcess>()
        suspend fun run() = manager.execute(
            key = key,
            code = """open("${log.path}", "a").write("x")""",
            timeoutMillis = 10_000L,
            allowedTools = emptyMap(),
            startProcess = { command, cwd -> BreakableProcess(startHostProcess(command, cwd)).also { processes += it } },
        )

        try {
            assertTrue(run().ok)
            // 闲置之后还有回应，照常复用
            clock.addAndGet(60_000L)
            assertTrue(run().reusedSession)
            assertEquals(1, processes.size)

            for (state in listOf(BreakableProcess.State.DISCONNECTED, BreakableProcess.State.UNREACHABLE)) {
                processes.last().state = state
                clock.addAndGet(60_000L)
                val result = run()
                assertTrue("$state: ${result.error}", result.ok)
                assertFalse(result.reusedSession)
                assertEquals("worker_exited", result.resetReason)
            }
            assertEquals(3, processes.size)
            assertEquals("xxxx", log.readText())
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `PausableDeadline freezes budget while paused and expires accurately after resume`() = runBlocking {
        val deadline = PausableDeadline(budgetMillis = 250L)
        val expired = AtomicBoolean(false)
        val watcher = launch {
            deadline.awaitExpiration()
            expired.set(true)
        }

        delay(80L)
        deadline.pause()
        // Sleep longer than the total budget while paused — must NOT expire!
        delay(350L)
        assertFalse("Deadline must stay frozen while paused", expired.get())
        assertTrue("Remaining budget should still be positive", deadline.remainingMillis() > 50L)

        deadline.resume()
        delay(300L)
        assertTrue("Deadline should expire after resuming and exhausting remaining budget", expired.get())
        watcher.cancel()
    }

    @Test
    fun `node persistent repl truncates stdout buffer between runs without leaking prior output or null bytes`() =
        runBlocking {
            assumeTrue("node not installed", hasCommand("node"))
            val manager = CodeModeSessionManager(idleTimeoutMs = 5 * 60 * 1000L)
            val key = CodeModeSessionKey(
                conversationId = Uuid.random(),
                workspaceId = "ws-node-stdout",
                language = CodeModeLanguage.JAVASCRIPT,
                cwd = "",
            )
            try {
                val first = manager.execute(
                    key = key,
                    code = """
                        state.counter = 1;
                        console.log("A".repeat(4000));
                        return state.counter;
                    """.trimIndent(),
                    timeoutMillis = 15_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("First node run failed: ${first.error}", first.ok)
                assertEquals("A".repeat(4000), first.stdout.trim())
                assertEquals(1, first.result.jsonPrimitive.int)

                val second = manager.execute(
                    key = key,
                    code = """
                        state.counter += 1;
                        console.log("short-second");
                        return state.counter;
                    """.trimIndent(),
                    timeoutMillis = 15_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("Second node run failed: ${second.error}", second.ok)
                assertTrue("Should reuse persistent Node REPL", second.reusedSession)
                assertEquals(2, second.result.jsonPrimitive.int)
                assertEquals("short-second", second.stdout.trim())
                assertFalse("Stdout must not contain NUL bytes", second.stdout.contains('\u0000'))

                val third = manager.execute(
                    key = key,
                    code = """
                        console.log("third-run");
                        return "ok";
                    """.trimIndent(),
                    timeoutMillis = 15_000L,
                    allowedTools = emptyMap(),
                    startProcess = ::startHostProcess,
                )
                assertTrue("Third node run failed: ${third.error}", third.ok)
                assertTrue(third.reusedSession)
                assertEquals("third-run", third.stdout.trim())
                assertFalse(third.stdout.contains('\u0000'))
            } finally {
                manager.closeAll()
            }
        }

    @Test
    fun `python worker crashing with non-empty stderr is evicted and replaced cleanly`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val manager = CodeModeSessionManager(idleTimeoutMs = 5 * 60 * 1000L)
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-crash-stderr",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        try {
            val setup = manager.execute(
                key = key,
                code = "marker = 7\nmarker",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("Setup failed: ${setup.error}", setup.ok)
            assertEquals(1, manager.activeWorkerCount())

            // 模拟进程在打印 stderr 后直接异常退出：formatUnexpectedExitError 不含 "exited unexpectedly"，
            // 必须依靠结构化标记 workerExitedUnexpectedly 及时清理死进程
            val crashed = manager.execute(
                key = key,
                code = """
                    import os, sys
                    sys.stderr.write("fatal native crash\n")
                    sys.stderr.flush()
                    os._exit(2)
                """.trimIndent(),
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertFalse(crashed.ok)
            assertTrue("Expected workerExitedUnexpectedly=true", crashed.workerExitedUnexpectedly)
            assertTrue("Expected stderr captured, got: ${crashed.stderr}", crashed.stderr.contains("fatal native crash"))
            assertEquals("Dead worker must be removed immediately", 0, manager.activeWorkerCount())

            val recovered = manager.execute(
                key = key,
                code = "'marker' in globals()",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("Recovery failed: ${recovered.error}", recovered.ok)
            assertFalse(recovered.reusedSession)
            assertTrue(recovered.sessionReset)
            assertEquals("worker_exited", recovered.resetReason)
            assertFalse(recovered.result.jsonPrimitive.boolean)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `normal exception containing exited unexpectedly does not kill healthy persistent worker`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val manager = CodeModeSessionManager(idleTimeoutMs = 5 * 60 * 1000L)
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-false-positive",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        try {
            val first = manager.execute(
                key = key,
                code = "kept = 123\nkept",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue(first.ok)

            val raised = manager.execute(
                key = key,
                code = """raise RuntimeError("subprocess exited unexpectedly")""",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertFalse(raised.ok)
            assertFalse(raised.workerExitedUnexpectedly)
            assertEquals("Healthy worker must stay alive", 1, manager.activeWorkerCount())

            val next = manager.execute(
                key = key,
                code = "kept",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue("Follow-up failed: ${next.error}", next.ok)
            assertTrue("Healthy worker should be reused", next.reusedSession)
            assertFalse(next.sessionReset)
            assertEquals(123, next.result.jsonPrimitive.int)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `python persistent repl returns reassigned interned result value across turns`() = runBlocking {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val manager = CodeModeSessionManager(idleTimeoutMs = 5 * 60 * 1000L)
        val key = CodeModeSessionKey(
            conversationId = Uuid.random(),
            workspaceId = "ws-interned-result",
            language = CodeModeLanguage.PYTHON,
            cwd = "",
        )
        try {
            val first = manager.execute(
                key = key,
                code = "result = True",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue(first.ok)
            assertEquals(true, first.result.jsonPrimitive.boolean)

            val readOnlyTurn = manager.execute(
                key = key,
                code = "observed = result",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue(readOnlyTurn.ok)
            assertEquals(JsonNull, readOnlyTurn.result)

            val reassignedSame = manager.execute(
                key = key,
                code = "result = True",
                timeoutMillis = 15_000L,
                allowedTools = emptyMap(),
                startProcess = ::startHostProcess,
            )
            assertTrue(reassignedSame.ok)
            assertEquals(true, reassignedSame.result.jsonPrimitive.boolean)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `PausableDeadline withChildTimeout freezes child budget while paused`() = runBlocking {
        val deadline = PausableDeadline(budgetMillis = 2_000L)
        val pauser = launch {
            delay(40L)
            deadline.pause()
            delay(250L)
            deadline.resume()
        }
        val value = deadline.withChildTimeout(childBudgetMillis = 120L) {
            delay(180L)
            "completed-after-pause"
        }
        pauser.join()
        assertEquals("completed-after-pause", value)

        val strictDeadline = PausableDeadline(budgetMillis = 2_000L)
        var timedOut = false
        try {
            strictDeadline.withChildTimeout(childBudgetMillis = 80L) {
                delay(400L)
            }
        } catch (_: PausableTimeoutException) {
            timedOut = true
        }
        assertTrue("Expected child timeout when not paused", timedOut)
    }

    /** 挂在远程连接上的进程。连接断了之后写入不报错，代码不会执行；读到的是结尾，或者一直等不到数据 */
    private class BreakableProcess(private val process: WorkspaceProcess) : WorkspaceProcess by process {
        enum class State { CONNECTED, DISCONNECTED, UNREACHABLE }

        @Volatile
        var state = State.CONNECTED

        @Volatile
        private var terminated = false

        override val stdin = object : FilterOutputStream(process.stdin) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (state == State.CONNECTED) out.write(b, off, len)
            }
        }

        override val stdout = object : FilterInputStream(process.stdout) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (state == State.UNREACHABLE && !terminated) Thread.sleep(10)
                return if (state == State.CONNECTED) super.read(b, off, len) else -1
            }
        }

        override fun terminate() {
            terminated = true
            process.terminate()
        }
    }
}
