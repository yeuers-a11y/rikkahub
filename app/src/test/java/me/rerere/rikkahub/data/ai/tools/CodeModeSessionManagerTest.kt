package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.io.File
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
}
