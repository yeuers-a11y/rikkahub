package me.rerere.workspace.ssh

import me.rerere.workspace.WorkspaceBackgroundCommand
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SshBackgroundCommandTest {
    @get:Rule
    val server = SshTestServer()

    private val pool = SshConnectionPool()
    private val backend get() = SshWorkspaceBackend(pool, "test", server.config())
    private val taskIds = mutableListOf<String>()

    @After
    fun tearDown() {
        runCatching { taskIds.forEach { backend.attachBackgroundCommand(it).kill() } }
        pool.close()
        taskIds.forEach { taskDir(it).deleteRecursively() }
    }

    private fun newId() = "test-${UUID.randomUUID()}".also { taskIds += it }

    private fun taskDir(id: String) = File("/tmp/rikkahub-bg-$id")

    private fun start(command: String, cwd: String = "", id: String = newId()) =
        backend.startBackgroundCommand(command, cwd, id)

    private fun WorkspaceBackgroundCommand.output() = readOutput(0, 64 * 1024).decodeToString()

    private fun isAlive(pid: String) = ProcessBuilder("kill", "-0", pid).start().waitFor() == 0

    private fun waitUntil(timeoutMillis: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test
    fun reportsOutputAndExitCode() {
        File(remoteDir(), "sub").mkdirs()
        val command = start("pwd; echo \"\$CI\"; echo \"it's err\" >&2; exit 3", cwd = "sub")

        assertEquals(3, command.waitFor())
        assertEquals(listOf("${remoteDir().path}/sub", "true", "it's err"), command.output().trim().lines())
        assertEquals(command.output().length.toLong(), command.outputSize())
        // 日志路径是模型在 shell 里能直接读的路径
        assertEquals(command.output(), backend.executeCommand("cat ${command.logPath}", "", 10_000, null).stdout)
    }

    private fun remoteDir() = server.remoteDir

    @Test
    fun keepsRunningAfterDisconnectAndCanBeReattached() {
        val id = newId()
        SshConnectionPool().use { oldPool ->
            SshWorkspaceBackend(oldPool, "test", server.config())
                .startBackgroundCommand("echo started; sleep 2; echo finished; exit 7", "", id)
        }
        server.stop()
        server.restart()

        val command = backend.attachBackgroundCommand(id)
        assertTrue(waitUntil { command.output().trim() == "started" })
        assertEquals(7, command.waitFor())
        assertEquals(listOf("started", "finished"), command.output().trim().lines())

        // 结束之后再接上, 仍然能拿到结果; 时长是命令自己用的时间, 不是等到现在的时间
        Thread.sleep(1_500)
        val later = backend.attachBackgroundCommand(id)
        assertEquals(7, later.waitFor())
        assertTrue("${later.runDurationMillis()}", later.runDurationMillis() in 1_000L..3_000L)
    }

    @Test
    fun startReturnsWithoutWaitingForTheCommand() {
        val startedAt = System.currentTimeMillis()
        val command = start("sleep 30")
        assertTrue(System.currentTimeMillis() - startedAt < 10_000)
        assertEquals(0L, command.outputSize())
        assertEquals(0, command.readOutput(0, 1024).size)
    }

    @Test
    fun mainCommandExitDoesNotWaitForBackgroundChildHoldingOutput() {
        val childPid = AtomicReference<String>()
        val startedAt = System.currentTimeMillis()
        val command = start("sleep 10 & child=\$!; echo \$child; exit 4")
        try {
            assertEquals(4, command.waitFor())
            assertTrue(System.currentTimeMillis() - startedAt < 5_000)
            assertTrue(waitUntil { command.output().trim().isNotEmpty() })
            childPid.set(command.output().trim())
            val pid = childPid.get()
            assertTrue("Child $pid should still exist", isAlive(pid))
        } finally {
            childPid.get()?.let { pid ->
                runCatching { ProcessBuilder("kill", "-TERM", pid).start().waitFor() }
            }
        }
    }

    @Test
    fun killStopsEveryProcessAndWakesWaiter() {
        val command = start("sleep 60 & echo \$!; (sleep 61 & echo \$!; wait) & wait")
        assertTrue(waitUntil { command.output().trim().lines().size == 2 })
        val children = command.output().trim().lines()
        children.forEach { assertTrue(isAlive(it)) }

        val exitCode = AtomicReference<Int?>()
        val waiter = thread { exitCode.set(command.waitFor()) }
        Thread.sleep(500)
        command.kill()

        // 被终止的命令也有退出码, 等待方不用等到下次查询
        waiter.join(3_000)
        assertFalse(waiter.isAlive)
        assertEquals(128 + 15, exitCode.get())
        assertTrue(waitUntil { children.none(::isAlive) })
        // 重复终止不报错
        command.kill()
    }

    @Test
    fun killForcesCommandThatIgnoresTerm() {
        val command = start("trap '' TERM; echo \$\$; while :; do sleep 1; done")
        assertTrue(waitUntil { command.output().isNotBlank() })
        val pid = command.output().trim()

        command.kill()

        assertEquals(128 + 9, command.waitFor())
        assertTrue(waitUntil { !isAlive(pid) })
    }

    @Test
    fun lostCommandHasNoExitCodeAndUnrelatedProcessIsNotKilled() {
        // 服务器重启后, 记录的进程号被别的进程用掉
        val id = newId()
        val unrelated = ProcessBuilder("sleep", "60").start()
        try {
            val pid = ProcessHandle.allProcesses().filter {
                it.parent().orElse(null)?.pid() ==
                    ProcessHandle.current().pid()
            }
                .filter { it.info().commandLine().orElse("").contains("sleep") }.findFirst().get().pid()
            taskDir(id).mkdirs()
            File(taskDir(id), "pid").writeText("$pid\n")

            assertNull(backend.attachBackgroundCommand(id).waitFor())
            backend.attachBackgroundCommand(id).kill()
            assertTrue(unrelated.isAlive)
        } finally {
            unrelated.destroyForcibly()
        }

        // 整个任务目录都没了
        assertNull(backend.attachBackgroundCommand("test-missing").waitFor())
        assertNull(backend.attachBackgroundCommand("test-missing").runDurationMillis())
        backend.attachBackgroundCommand("test-missing").kill()
    }

    @Test
    fun readsRequestedRangeOfGrowingLog() {
        val command = start(
            "i=0; while :; do echo \"line \$i aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"; i=\$((i + 1)); done"
        )
        assertTrue(waitUntil(10_000) { command.outputSize() > 512 * 1024 })

        val head = command.readOutput(0, 100)
        assertEquals(100, head.size)
        assertTrue(head.decodeToString().startsWith("line 0 "))
        val middle = command.readOutput(40, 100_000)
        assertEquals(100_000, middle.size)
        assertEquals(head.decodeToString().substring(40), middle.decodeToString().take(60))
        command.kill()
        assertEquals(0, command.readOutput(command.outputSize() + 10, 100).size)
    }

    @Test
    fun hugeOutputIsCappedAndStillDrained() {
        val command = start("yes 0123456789abcdef")
        try {
            assertTrue(waitUntil(10_000) {
                command.outputSize() in 8_000_000L..(8 * 1024 * 1024L)
            })
            val size = command.outputSize()
            assertTrue(size <= 8 * 1024 * 1024L)
            val tail = command.readOutput(size - 128, 128).decodeToString()
            assertTrue(tail, tail.contains("[output truncated at 8 MiB]"))

            command.kill()
            assertEquals(128 + 15, command.waitFor())
        } finally {
            runCatching { command.kill() }
        }
    }

    @Test
    fun waitForFailsWhileServerIsUnreachableAndWorksAgainLater() {
        val command = start("sleep 3; exit 4")
        server.stop()
        assertThrows(IOException::class.java) { command.waitFor() }
        assertThrows(IOException::class.java) { command.kill() }

        server.restart()
        assertEquals(4, command.waitFor())
    }

    @Test
    fun waitForCanBeInterrupted() {
        val command = start("sleep 30")
        val error = AtomicReference<Throwable>()
        val waiter = thread { error.set(runCatching { command.waitFor() }.exceptionOrNull()) }
        Thread.sleep(1_500)
        waiter.interrupt()
        waiter.join(TimeUnit.SECONDS.toMillis(3))
        assertFalse(waiter.isAlive)
        assertTrue(error.get() is InterruptedException)
    }

    @Test
    fun startingWithSameIdTwiceFails() {
        val id = newId()
        start("sleep 30", id = id)
        assertThrows(IOException::class.java) { start("sleep 30", id = id) }
    }
}
