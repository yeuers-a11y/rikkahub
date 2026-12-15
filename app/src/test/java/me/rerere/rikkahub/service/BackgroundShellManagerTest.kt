package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.ssh.SshAuthException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class BackgroundShellManagerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val conversationId = Uuid.random()
    private val server = FakeServer()
    private val environment = FakeEnvironment(server)
    private val networkState = NetworkState()
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() = scopes.forEach { it.cancel() }

    /** 远程服务器：应用重启、断网都不影响上面的命令 */
    private class FakeServer {
        class Process {
            @Volatile
            var log = ""

            @Volatile
            var finished = false

            @Volatile
            var exitCode: Int? = null

            fun exit(code: Int?) {
                exitCode = code
                finished = true
            }
        }

        val processes = ConcurrentHashMap<String, Process>()

        /** 连接时抛出的异常，null 表示能连上 */
        @Volatile
        var failure: (() -> IOException)? = null
        val attempts = AtomicInteger()

        /** 工作区当前的连接配置，以及正在用哪些配置等待 */
        @Volatile
        var config = 1
        val waitingConfigs: MutableList<Int> = CopyOnWriteArrayList()

        fun connect() {
            attempts.incrementAndGet()
            failure?.let { throw it() }
        }

        fun disconnect() {
            failure = { IOException("Network is unreachable") }
        }
    }

    private class FakeCommand(private val server: FakeServer, private val id: String) : WorkspaceBackgroundCommand {
        private val config = server.config
        private val process get() = server.processes[id]
        override val logPath = "/tmp/$id.log"

        override fun waitFor(): Int? {
            server.waitingConfigs += config
            try {
                while (true) {
                    server.connect()
                    val process = process ?: return null
                    if (process.finished) return process.exitCode
                    Thread.sleep(2)
                }
            } finally {
                server.waitingConfigs -= config
            }
        }

        override fun outputSize(): Long {
            server.connect()
            return process?.log.orEmpty().length.toLong()
        }

        override fun readOutput(offset: Long, maxBytes: Int): ByteArray {
            server.connect()
            return process?.log.orEmpty().toByteArray().copyOfRange(offset.toInt(), offset.toInt() + maxBytes)
        }

        override fun kill() {
            server.connect()
            process?.takeIf { !it.finished }?.exit(143)
        }

        override fun runDurationMillis() = 42_000L
    }

    private class FakeEnvironment(private val server: FakeServer) : BackgroundShellEnvironment {
        var remote = true
        var failStart = false
        val missingConversations = mutableSetOf<Uuid>()
        val foreground: MutableSet<String> = ConcurrentHashMap.newKeySet()

        override suspend fun start(
            workspaceId: String,
            command: String,
            cwd: String,
            taskId: String,
        ): WorkspaceBackgroundCommand {
            server.connect()
            server.processes[taskId] = FakeServer.Process()
            // 命令已经跑起来了，回应却没收到
            if (failStart) throw IOException("connection lost")
            return FakeCommand(server, taskId)
        }

        override suspend fun attach(workspaceId: String, taskId: String) =
            if (remote) FakeCommand(server, taskId) else null

        override suspend fun conversationExists(conversationId: Uuid) = conversationId !in missingConversations

        override fun acquireForeground(taskId: String, conversationId: Uuid) {
            foreground += taskId
        }

        override fun releaseForeground(taskId: String) {
            foreground -= taskId
        }

        override fun noticeTitle(task: BackgroundShellTask, commandPreview: String) = commandPreview
    }

    /** 一次应用运行；[kill] 之后用同一个服务器和记录目录再开一个，就是应用重启 */
    private inner class App(minRetryDelayMillis: Long = 10) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val manager = BackgroundShellManager(
            environment = environment,
            records = JsonRecords(folder.root, BackgroundShellRecord.serializer()) { it.id },
            networkState = networkState,
            scope = scope,
            minRetryDelayMillis = minRetryDelayMillis,
        )
        val events = CopyOnWriteArrayList<BackgroundShellNoticeEvent>()
        val notices get() = events.filterIsInstance<BackgroundShellNoticeEvent.Posted>().map { it.notice }

        init {
            scope.launch { manager.noticeEvents.collect { events += it } }
        }

        suspend fun start(command: String = "make") = manager.start(conversationId, "ws", command, "")

        fun task(id: String) = manager.tasks.value[id]

        fun kill() = scope.cancel()
    }

    private fun recordIds() = folder.root.list().orEmpty().map { it.removeSuffix(".json") }.toSet()

    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(5)
    }

    private fun savedConversation(vararg parts: UIMessagePart) = Conversation(
        id = conversationId,
        assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage(role = MessageRole.USER, parts = parts.toList()).toMessageNode()),
    )

    private suspend fun expectFailure(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            return
        }
        fail("Expected IOException")
    }

    @Test
    fun `finished command is reported and its record is kept until the notice is saved`() = runBlocking {
        val app = App()
        val task = app.start("make build")
        assertEquals(setOf(task.id), recordIds())
        assertEquals(setOf(task.id), environment.foreground.toSet())

        server.processes.getValue(task.id).apply {
            log = "compiling\ndone\n"
            exit(0)
        }
        waitUntil { app.notices.size == 1 }
        val notice = app.notices.single()
        assertTrue(notice.text, "exited with code 0 after 42s" in notice.text)
        assertTrue(notice.text, "compiling\ndone" in notice.text)
        waitUntil { environment.foreground.isEmpty() }
        assertEquals(BackgroundShellStatus.EXITED, app.task(task.id)?.status)

        // 通知还在收件箱里，会话这时落库不算
        app.manager.onConversationSaved(savedConversation(UIMessagePart.Text("hi")))
        delay(50)
        assertEquals(setOf(task.id), recordIds())

        app.manager.onConversationSaved(savedConversation(notice))
        waitUntil { recordIds().isEmpty() }
    }

    @Test
    fun `command keeps running across an app restart`() = runBlocking {
        val first = App()
        val task = first.start()
        first.kill()

        val second = App()
        waitUntil { second.task(task.id)?.status == BackgroundShellStatus.RUNNING }
        assertEquals(setOf(task.id), environment.foreground.toSet())
        // 重启后模型照样能读输出
        server.processes.getValue(task.id).log = "listening on 3000\n"
        assertEquals("listening on 3000\n", second.manager.readOutput(conversationId, task.id).output)

        server.processes.getValue(task.id).exit(1)
        waitUntil { second.notices.size == 1 }
        assertTrue("exited with code 1" in second.notices.single().text)
    }

    @Test
    fun `command that finished while the app was dead is reported after restart`() = runBlocking {
        val first = App()
        val task = first.start()
        first.kill()
        server.processes.getValue(task.id).exit(0)

        val second = App()
        waitUntil { second.notices.size == 1 }
        second.kill()

        // 通知还没随会话存下来应用又被杀了，再通知一次；存下来之后就不再通知
        val third = App()
        waitUntil { third.notices.size == 1 }
        third.manager.onConversationSaved(savedConversation(third.notices.single()))
        waitUntil { recordIds().isEmpty() }
        third.kill()

        val fourth = App()
        delay(50)
        assertTrue(fourth.manager.tasks.value.isEmpty())
    }

    @Test
    fun `losing the connection does not end the task`() = runBlocking {
        // 重试间隔很长，只有网络恢复才能让它马上再试
        val app = App(minRetryDelayMillis = 60_000)
        val task = app.start()
        server.disconnect()
        waitUntil { app.task(task.id)?.unreachable == true }
        assertEquals(BackgroundShellStatus.RUNNING, app.task(task.id)?.status)

        server.failure = null
        networkState.onReconnected()
        waitUntil { app.task(task.id)?.unreachable == false }

        server.processes.getValue(task.id).exit(3)
        waitUntil { app.task(task.id)?.status == BackgroundShellStatus.EXITED }
        assertEquals(3, app.task(task.id)?.exitCode)
    }

    @Test
    fun `retries on its own when the server comes back without a network change`() = runBlocking {
        val app = App()
        val task = app.start()
        server.disconnect()
        waitUntil { app.task(task.id)?.unreachable == true }
        server.failure = null
        waitUntil { app.task(task.id)?.unreachable == false }
    }

    @Test
    fun `rejected login is not retried over and over`() = runBlocking {
        val app = App(minRetryDelayMillis = 1)
        val task = app.start()
        server.failure = { SshAuthException("Auth fail", IOException()) }
        waitUntil { app.task(task.id)?.unreachable == true }
        delay(100)
        val attempts = server.attempts.get()
        delay(200)
        assertEquals(attempts, server.attempts.get())

        // 凭据改好之后立即生效，不用等到下次重试
        server.failure = null
        app.manager.onWorkspaceChanged("ws")
        waitUntil { app.task(task.id)?.unreachable == false }
    }

    @Test
    fun `kill fails while offline and the command keeps running`() = runBlocking {
        val app = App()
        val task = app.start()
        server.disconnect()
        expectFailure { app.manager.kill(conversationId, task.id) }
        expectFailure { app.manager.stop(task.id) }
        assertEquals(BackgroundShellStatus.RUNNING, app.task(task.id)?.status)

        server.failure = null
        val killed = app.manager.kill(conversationId, task.id)
        assertEquals(BackgroundShellStatus.KILLED, killed.status)
        assertEquals(143, killed.exitCode)
        // 模型自己终止的不通知它
        assertTrue(app.notices.isEmpty())
        app.manager.onConversationSaved(savedConversation(UIMessagePart.Text("killed")))
        waitUntil { recordIds().isEmpty() }
    }

    @Test
    fun `failed kill does not make a later exit look like it was stopped`() = runBlocking {
        val app = App()
        val task = app.start()
        server.disconnect()
        expectFailure { app.manager.stop(task.id) }
        server.failure = null
        server.processes.getValue(task.id).exit(0)
        waitUntil { app.notices.size == 1 }
        assertEquals(BackgroundShellStatus.EXITED, app.task(task.id)?.status)
        assertTrue("exited with code 0" in app.notices.single().text)
    }

    @Test
    fun `command stopped by the user is reported to the model`() = runBlocking {
        val app = App()
        val task = app.start()
        app.manager.stop(task.id)
        assertEquals(BackgroundShellStatus.KILLED, app.task(task.id)?.status)
        waitUntil { app.notices.size == 1 }
        assertTrue("stopped by the user" in app.notices.single().text)
    }

    @Test
    fun `reading the whole output withdraws the notice`() = runBlocking {
        val app = App()
        val task = app.start()
        server.processes.getValue(task.id).apply {
            log = "done\n"
            exit(0)
        }
        val output = app.manager.readOutput(conversationId, task.id, waitMillis = 5_000)
        assertEquals("done\n", output.output)
        assertEquals(BackgroundShellStatus.EXITED, output.task.status)
        waitUntil { app.events.lastOrNull() is BackgroundShellNoticeEvent.Withdrawn }
        // 结果写进会话之前应用被杀的话，还要再通知一次
        assertEquals(setOf(task.id), recordIds())
        app.manager.onConversationSaved(savedConversation(UIMessagePart.Text("tool result")))
        waitUntil { recordIds().isEmpty() }
    }

    @Test
    fun `discarded notice is not posted again after restart`() = runBlocking {
        val app = App()
        val task = app.start()
        server.processes.getValue(task.id).exit(0)
        waitUntil { app.events.isNotEmpty() }
        app.manager.onNoticeDiscarded(app.events.single().key)
        waitUntil { recordIds().isEmpty() }
    }

    @Test
    fun `deleting a conversation while offline still stops its command, even after a restart`() = runBlocking {
        val first = App()
        val task = first.start()
        server.disconnect()
        first.manager.killConversation(conversationId)
        assertTrue(first.manager.tasks.value.isEmpty())
        assertTrue(environment.foreground.isEmpty())
        delay(50)
        assertFalse(server.processes.getValue(task.id).finished)
        first.kill()
        delay(50)

        server.failure = null
        val second = App()
        waitUntil { server.processes.getValue(task.id).finished }
        waitUntil { recordIds().isEmpty() }
        assertTrue(second.manager.tasks.value.isEmpty())
        assertTrue(second.events.isEmpty())
    }

    @Test
    fun `command of a conversation that no longer exists is stopped on restore`() = runBlocking {
        val first = App()
        val task = first.start()
        first.kill()
        environment.missingConversations += conversationId

        val second = App()
        waitUntil { server.processes.getValue(task.id).finished }
        waitUntil { recordIds().isEmpty() }
        assertTrue(second.events.isEmpty())
    }

    @Test
    fun `command that may have started is cleaned up when starting fails`() = runBlocking {
        val app = App()
        environment.failStart = true
        expectFailure { app.start() }
        waitUntil { server.processes.values.single().finished }
        waitUntil { recordIds().isEmpty() }
        assertTrue(app.manager.tasks.value.isEmpty())
    }

    @Test
    fun `changed workspace config takes effect immediately`() = runBlocking {
        val app = App()
        app.start()
        waitUntil { server.waitingConfigs.toSet() == setOf(1) }
        server.config = 2
        app.manager.onWorkspaceChanged("ws")
        waitUntil { server.waitingConfigs.toSet() == setOf(2) }
    }

    @Test
    fun `command without an exit code is reported as lost`() = runBlocking {
        val app = App()
        val task = app.start()
        // 服务器重启过，任务目录也没了
        server.processes.remove(task.id)
        waitUntil { app.notices.size == 1 }
        assertNull(app.task(task.id)?.exitCode)
        assertEquals(BackgroundShellStatus.EXITED, app.task(task.id)?.status)
        assertTrue("left no exit code" in app.notices.single().text)
    }

    @Test
    fun `local command leaves no record and dies with its conversation`() = runBlocking {
        environment.remote = false
        val app = App()
        val task = app.start()
        assertTrue(recordIds().isEmpty())
        app.manager.killConversation(conversationId)
        waitUntil { server.processes.getValue(task.id).finished }
        assertTrue(recordIds().isEmpty())
    }
}
