package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.ssh.SshAuthException
import me.rerere.workspace.ssh.SshHostKeyChangedException
import me.rerere.workspace.ssh.SshUnknownHostKeyException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

private const val TAG = "BackgroundShellManager"

/** 每个会话同时运行的后台命令上限 */
private const val MAX_RUNNING_PER_CONVERSATION = 5

/** 一次读取返回的输出上限; 新输出更多时只返回末尾, 其余留在日志文件里 */
private const val MAX_OUTPUT_BYTES = 16 * 1024

/** 删除工作区前最多等这么久, 让其中的命令终止 */
private const val KILL_WORKSPACE_WAIT_MS = 30_000L

/** 结束通知附带的输出末尾: 最多这么多行, 且只从最后这么多字节里取 */
private const val NOTICE_TAIL_LINES = 20
private const val NOTICE_TAIL_BYTES = 2 * 1024L

/** 任务面板显示的日志末尾 */
private const val LOG_TAIL_BYTES = 32 * 1024L

private const val COMMAND_PREVIEW_CHARS = 80

/** 连不上服务器时的重试间隔: 从最短的开始, 每次翻倍 */
private const val MIN_RETRY_DELAY_MS = 5_000L
private const val MAX_RETRY_DELAY_MS = 5 * 60_000L

/**
 * 连着两次被拒绝登录后的重试间隔: 配置改掉之前多半好不了, 频繁的失败登录还可能让服务器封掉这台设备的 IP。
 * 只有一次时不算数, 登录途中断线报的也是认证失败
 */
private const val REJECTED_RETRY_DELAY_MS = 30 * 60_000L

/** 连着超过这么久才断开的, 重试间隔重新从最短的开始 */
private const val STABLE_CONNECTION_MS = 60_000L

enum class BackgroundShellStatus {
    RUNNING,

    /** 自行结束; 没有退出码表示它已经不在运行, 但不知道是怎么结束的 */
    EXITED,
    KILLED,
}

data class BackgroundShellTask(
    val id: String,
    val conversationId: Uuid,
    val workspaceId: String,
    val command: String,
    /** 日志在执行环境内的路径 */
    val logPath: String,
    val startedAt: Long,
    val status: BackgroundShellStatus = BackgroundShellStatus.RUNNING,
    val exitCode: Int? = null,
    val endedAt: Long? = null,
    /** 暂时连不上命令所在的服务器; 命令本身不受影响 */
    val unreachable: Boolean = false,
)

/** 一条不随应用结束的后台命令, 应用重启后靠它重新接上 */
@Serializable
internal data class BackgroundShellRecord(
    val id: String,
    val conversationId: Uuid,
    val workspaceId: String,
    val command: String,
    val logPath: String,
    val startedAt: Long,
    /** 已经没有人关心结果, 只差把命令终止掉: 会话被删除, 或者启动时报了错、不确定有没有跑起来 */
    val abandoned: Boolean = false,
)

/** 发给会话收件箱的通知变化, 由 ChatService 转给对应会话; [key] 对应 [QueuedNotice.key] */
sealed interface BackgroundShellNoticeEvent {
    val conversationId: Uuid
    val key: String

    /** 命令自行结束, 或被用户终止 */
    data class Posted(
        override val conversationId: Uuid,
        override val key: String,
        val notice: UIMessagePart.Notice,
    ) : BackgroundShellNoticeEvent

    /** 模型已经读到了全部输出或终止了命令, 还没发出的通知不用再发 */
    data class Withdrawn(
        override val conversationId: Uuid,
        override val key: String,
    ) : BackgroundShellNoticeEvent
}

/** 一次读取的结果, [output] 为上次读取之后的新输出, 超出上限时跳过了中间的 [skippedBytes] 字节 */
class BackgroundShellOutput(
    val task: BackgroundShellTask,
    val output: String,
    val skippedBytes: Long,
)

/** 给用户看的日志末尾, [truncated] 表示前面还有更早的内容 */
data class BackgroundShellLogTail(
    val text: String,
    val truncated: Boolean,
)

/**
 * AI 在工作区里启动的后台命令, 按会话归属: 模型只能读取和终止自己会话启动的命令。
 *
 * 命令自行结束时把结束通知发到会话收件箱 (见 [ConversationInbox]), 模型不需要轮询;
 * 模型在通知送达前已经读过结果或终止了命令时撤回。
 *
 * 本地命令随应用进程一起结束。远程命令留在服务器上运行, 断线和应用退出都不影响它:
 * 启动前先写一条记录 (见 [BackgroundShellRecord]), 应用重启后重新接上, 直到模型知道了结果才删掉记录。
 *
 * 有命令在运行时由 [BackgroundShellForegroundService] 让进程留在前台。
 */
class BackgroundShellManager internal constructor(
    private val environment: BackgroundShellEnvironment,
    private val records: JsonRecords<BackgroundShellRecord>,
    private val networkState: NetworkState,
    private val scope: CoroutineScope,
    private val minRetryDelayMillis: Long = MIN_RETRY_DELAY_MS,
) {
    private class Handle(
        val id: String,
        val conversationId: Uuid,
        val workspaceId: String,
        /** 命令不随应用结束, 有落盘的记录 */
        val detached: Boolean,
        /** 工作区的连接配置变了会换成新的 */
        @Volatile var command: WorkspaceBackgroundCommand,
    ) {
        val exited = CompletableDeferred<Unit>()
        val finishing = AtomicBoolean(false)
        val hasRecord = AtomicBoolean(detached)
        val inForeground = AtomicBoolean(true)
        val killMutex = Mutex()
        val readMutex = Mutex()

        // 等待命令结束的协程
        var watcher: Job? = null

        @Volatile
        var killing = false

        // 要在 killing 之前写: finish 看到 killing 时, 也就能看到是用户终止的
        @Volatile
        var stoppedByUser = false

        // 命令结束后发给模型的通知
        @Volatile
        var notice: UIMessagePart.Notice? = null

        // 不用再通知模型: 它读完了全部输出, 或者就是它终止的
        @Volatile
        var settled = false

        // 只在 readMutex 内读写
        var readOffset = 0L
    }

    private val handles = ConcurrentHashMap<String, Handle>()

    private val _tasks = MutableStateFlow<Map<String, BackgroundShellTask>>(emptyMap())
    val tasks: StateFlow<Map<String, BackgroundShellTask>> = _tasks.asStateFlow()

    // 应用刚启动、ChatService 还没开始收的时候, 重新接上的命令可能就已经结束了, 所以不能用会丢事件的 SharedFlow
    private val _noticeEvents = Channel<BackgroundShellNoticeEvent>(Channel.UNLIMITED)

    /** 只有一个接收方: ChatService */
    val noticeEvents: Flow<BackgroundShellNoticeEvent> = _noticeEvents.receiveAsFlow()

    // 每个命令占一个线程等待退出, 不占用协程的 IO 线程池
    private val waiters = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "background-shell").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    // 上次运行留下的命令都登记好之后完成; 在这之前不能判断某个命令存不存在
    private val restored: Job = scope.launch(Dispatchers.IO) { restore() }

    fun tasksOf(conversationId: Uuid): List<BackgroundShellTask> =
        _tasks.value.values.filter { it.conversationId == conversationId }.sortedBy { it.startedAt }

    suspend fun start(
        conversationId: Uuid,
        workspaceId: String,
        command: String,
        cwd: String,
    ): BackgroundShellTask {
        restored.join()
        val running = tasksOf(conversationId).count { it.status == BackgroundShellStatus.RUNNING }
        require(running < MAX_RUNNING_PER_CONVERSATION) {
            "$running background commands are already running. Wait for one to finish or stop one with workspace_shell_kill."
        }
        val id = newId()
        val detached = environment.attach(workspaceId, id)
        val task = BackgroundShellTask(
            id = id,
            conversationId = conversationId,
            workspaceId = workspaceId,
            command = command,
            logPath = detached?.logPath.orEmpty(),
            startedAt = System.currentTimeMillis(),
        )
        val backgroundCommand = try {
            // 先写记录再启动: 启动途中应用被杀, 重启后也能接上
            if (detached != null) withContext(Dispatchers.IO) { records.save(task.toRecord()) }
            environment.start(workspaceId, command, cwd, id)
        } catch (e: Throwable) {
            // 命令可能已经跑起来了, 比如请求发出之后才断线或取消, 而模型拿不到任务 id, 没法再管它
            if (detached != null) abandon(task.toRecord(), detached)
            throw e
        }
        Log.i(TAG, "start: $id, conversation=$conversationId, workspace=$workspaceId")
        return task.copy(logPath = backgroundCommand.logPath).also {
            track(it, backgroundCommand, detached = detached != null)
        }
    }

    /** 读取上次之后的新输出; [waitMillis] 大于 0 时先等待命令结束, 超时后照常返回 */
    suspend fun readOutput(conversationId: Uuid, id: String, waitMillis: Long = 0): BackgroundShellOutput {
        restored.join()
        val handle = requireHandle(conversationId, id)
        if (waitMillis > 0) {
            withTimeoutOrNull(waitMillis) { handle.exited.await() }
        }
        return handle.readMutex.withLock {
            // 先取状态再读日志: 状态已是结束时, 读到的就是全部输出
            val finished = handle.exited.isCompleted
            val (output, skipped) = runInterruptible(Dispatchers.IO) { readNewOutput(handle, finished) }
            // 模型已经读到了全部输出, 结束通知就不用再发了
            if (finished) settle(handle)
            BackgroundShellOutput(requireTask(conversationId, id), output, skipped)
        }
    }

    /** 终止命令; 连不上服务器时抛异常, 命令仍在运行 */
    suspend fun kill(conversationId: Uuid, id: String): BackgroundShellTask {
        restored.join()
        val handle = requireHandle(conversationId, id)
        terminate(handle, byUser = false)
        // 模型自己终止的命令不发结束通知
        settle(handle)
        return requireTask(conversationId, id)
    }

    /**
     * 用户在任务面板里读取日志末尾; 不动模型的读取位置, 也不撤回结束通知。
     * 任务已经不存在时返回 null。
     */
    suspend fun readLogTail(id: String): BackgroundShellLogTail? {
        val handle = handles[id] ?: return null
        return runInterruptible(Dispatchers.IO) {
            BackgroundShellLogTail(
                text = readTailLines(handle.command, LOG_TAIL_BYTES).joinToString("\n"),
                truncated = handle.command.outputSize() > LOG_TAIL_BYTES,
            )
        }
    }

    /**
     * 用户在任务面板里终止命令; 模型在等结束通知, 所以 [finish] 会和命令自行结束时一样通知它。
     * 连不上服务器时抛异常, 命令仍在运行
     */
    suspend fun stop(id: String) {
        val handle = handles[id] ?: return
        terminate(handle, byUser = true)
    }

    /** 删除会话时终止它的所有后台命令; 连不上服务器的留在后台继续重试, 不等结果 */
    suspend fun killConversation(conversationId: Uuid) {
        discard { it.conversationId == conversationId }
    }

    /** 删除工作区前终止在其中运行的后台命令, 避免进程继续写入将被删除的目录 */
    suspend fun killWorkspace(workspaceId: String) {
        val terminations = discard { it.workspaceId == workspaceId }
        withTimeoutOrNull(KILL_WORKSPACE_WAIT_MS) { terminations.joinAll() }
    }

    /**
     * 工作区的连接配置变了: 正在等待的命令立即换成新配置,
     * 否则它们会一直用旧配置重连, 在连接池里把新配置的连接踢掉。
     */
    fun onWorkspaceChanged(workspaceId: String) {
        handles.values.filter { it.detached && it.workspaceId == workspaceId }.forEach { handle ->
            if (handle.exited.isCompleted) {
                // 已经结束的还会读它的日志
                scope.launch(Dispatchers.IO) { reattach(handle) }
            } else {
                watch(handle)
            }
        }
    }

    /**
     * 会话落库后调用。结束通知已经存进会话, 或者模型已经知道结果的, 记录就可以删了;
     * 在这之前应用被杀的话, 重启后会重新接上, 再通知一次。
     */
    fun onConversationSaved(conversation: Conversation) {
        handles.values
            .filter { it.hasRecord.get() && it.conversationId == conversation.id && it.exited.isCompleted }
            .filter { handle -> handle.settled || handle.notice?.let { conversation.contains(it) } == true }
            .forEach(::deleteRecord)
    }

    /** 用户从队列里删掉了还没发出的结束通知, 应用重启后也不用再发 */
    fun onNoticeDiscarded(key: String) {
        handles.values.find { noticeKey(it.id) == key }?.let(::deleteRecord)
    }

    /** 接上上次运行时留下的命令; 它们可能还在运行, 也可能早就结束了 */
    private suspend fun restore() {
        records.load().sortedBy { it.startedAt }.forEach { record ->
            try {
                val command = environment.attach(record.workspaceId, record.id)
                when {
                    // 工作区已经不在了, 没法再连上去
                    command == null -> records.delete(record.id)
                    record.abandoned || !environment.conversationExists(record.conversationId) -> abandon(record, command)
                    else -> {
                        Log.i(TAG, "restore: ${record.id}, conversation=${record.conversationId}")
                        track(record.toTask(), command, detached = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 记录留着, 下次启动再试; 不影响其他的
                Log.e(TAG, "restore failed: ${record.id}", e)
            }
        }
    }

    private fun track(task: BackgroundShellTask, command: WorkspaceBackgroundCommand, detached: Boolean) {
        val handle = Handle(task.id, task.conversationId, task.workspaceId, detached, command)
        handles[task.id] = handle
        _tasks.update { it + (task.id to task) }
        environment.acquireForeground(task.id, task.conversationId)
        watch(handle)
    }

    /** 等待命令结束; 已经在等的换成新的, 连接配置变了之后靠这个立即生效 */
    private fun watch(handle: Handle) = synchronized(handle) {
        handle.watcher?.cancel()
        handle.watcher = scope.launch(waiters) {
            val exitCode = untilReachable(handle.id, onFailure = { setUnreachable(handle.id, true) }) {
                if (handle.detached) reattach(handle)
                if (_tasks.value[handle.id]?.unreachable == true) {
                    // 等待期间不会有任何消息, 先确认已经能连上
                    runInterruptible { handle.command.outputSize() }
                    setUnreachable(handle.id, false)
                }
                runInterruptible { handle.command.waitFor() }
            }
            finish(handle, exitCode)
        }
    }

    private suspend fun reattach(handle: Handle) {
        environment.attach(handle.workspaceId, handle.id)?.let { handle.command = it }
    }

    private fun setUnreachable(id: String, unreachable: Boolean) = _tasks.update { tasks ->
        val task = tasks[id]?.takeIf { it.unreachable != unreachable } ?: return@update tasks
        tasks + (id to task.copy(unreachable = unreachable))
    }

    /**
     * 执行 [block] 直到成功。连不上服务器不影响命令本身, 所以一直重试, 网络恢复后立即再试。
     */
    private suspend fun <T> untilReachable(id: String, onFailure: () -> Unit = {}, block: suspend () -> T): T {
        var failures = 0
        var rejections = 0
        while (true) {
            val networkGeneration = networkState.generation.value
            val startedAt = System.nanoTime()
            val error = try {
                return block()
            } catch (e: Exception) {
                // 阻塞调用自己被打断时也会变成 CancellationException, 协程没有被取消就按连接失败处理
                currentCoroutineContext().ensureActive()
                e
            }
            val stable = System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(STABLE_CONNECTION_MS)
            failures = if (stable) 1 else failures + 1
            rejections = if (error.isRejectedByServer()) rejections + 1 else 0
            val delayMillis = if (rejections >= 2) {
                REJECTED_RETRY_DELAY_MS
            } else {
                (minRetryDelayMillis shl (failures - 1).coerceAtMost(10)).coerceAtMost(MAX_RETRY_DELAY_MS)
            }
            Log.w(TAG, "$id: ${error.message}, retrying in ${delayMillis}ms")
            onFailure()
            withTimeoutOrNull(delayMillis) { networkState.generation.first { it != networkGeneration } }
        }
    }

    /** 终止命令并等它结束。在自己的作用域里做: 调用方取消时也要做完, 否则进程可能只收到 SIGTERM 而留在后台 */
    private suspend fun terminate(handle: Handle, byUser: Boolean) = scope.async(Dispatchers.IO) {
        handle.killMutex.withLock {
            if (handle.exited.isCompleted) return@withLock
            handle.stoppedByUser = byUser
            handle.killing = true
            try {
                handle.command.kill()
            } catch (e: Exception) {
                // 其实已经终止了, 只是没收到回应
                if (handle.finishing.get()) return@withLock handle.exited.await()
                handle.killing = false
                Log.w(TAG, "kill failed: ${handle.id}", e)
                throw e
            }
            finish(handle, runCatching { handle.command.waitFor() }.getOrNull())
        }
    }.await()

    /** 不再管符合条件的任务, 还在运行的放到后台去终止, 返回这些终止过程 */
    private suspend fun discard(predicate: (BackgroundShellTask) -> Boolean): List<Job> {
        restored.join()
        val discarded = _tasks.value.values.filter(predicate)
        if (discarded.isEmpty()) return emptyList()
        _tasks.update { it - discarded.map { task -> task.id }.toSet() }
        return discarded.mapNotNull { task ->
            val handle = handles.remove(task.id) ?: return@mapNotNull null
            synchronized(handle) { handle.watcher?.cancel() }
            releaseForeground(handle)
            when {
                handle.exited.isCompleted -> null.also { deleteRecord(handle) }
                handle.detached -> abandon(task.toRecord(), handle.command)
                else -> scope.launch(Dispatchers.IO) {
                    runCatching { handle.command.kill() }.onFailure { Log.e(TAG, "kill failed: ${handle.id}", it) }
                }
            }
        }
    }

    /** 已经没有人关心的远程命令, 一直重试到终止成功; 在那之前应用退出的话, 下次启动接着来 */
    private fun abandon(record: BackgroundShellRecord, command: WorkspaceBackgroundCommand): Job =
        scope.launch(Dispatchers.IO) {
            runCatching { if (!record.abandoned) records.save(record.copy(abandoned = true)) }
                .onFailure { Log.w(TAG, "Failed to mark ${record.id} as abandoned", it) }
            untilReachable(record.id) {
                val current = environment.attach(record.workspaceId, record.id) ?: command
                runInterruptible { current.kill() }
            }
            records.delete(record.id)
        }

    /** 命令结束后更新状态并发出通知。等到退出和终止命令两边都会来调用, 只有先到的算数 */
    private suspend fun finish(handle: Handle, exitCode: Int?) = withContext(NonCancellable + Dispatchers.IO) {
        if (!handle.finishing.compareAndSet(false, true)) return@withContext handle.exited.await()
        val id = handle.id
        // 只读一次: 状态和通知要对同一个结论, 退出时才收到的终止请求算作自行结束
        val killed = handle.killing
        val stoppedByUser = killed && handle.stoppedByUser
        Log.i(TAG, "exit: $id, code=$exitCode, killed=$killed, stoppedByUser=$stoppedByUser")
        try {
            val now = System.currentTimeMillis()
            val duration = runCatching { handle.command.runDurationMillis() }.getOrNull()
            // 读不到时是 null, 和没有输出区分开
            val tail = if (killed) {
                null
            } else {
                runCatching { readTail(handle.command) }
                    .onFailure { Log.w(TAG, "read tail failed: $id", it) }
                    .getOrNull()
            }
            _tasks.update { tasks ->
                val task = tasks[id] ?: return@update tasks
                tasks + (id to task.copy(
                    status = if (killed) BackgroundShellStatus.KILLED else BackgroundShellStatus.EXITED,
                    exitCode = exitCode,
                    endedAt = duration?.let { task.startedAt + it } ?: now,
                    unreachable = false,
                ))
            }
            // 结束通知只在这里发出, 内容也在这里定下来, 之后每次请求都原样发送。
            // 要在标记结束之前发出: 读取输出看到结束后会撤回通知, 撤回必须排在发出之后
            _tasks.value[id]?.takeIf { !killed || stoppedByUser }?.let { task ->
                val notice = UIMessagePart.Notice(
                    title = environment.noticeTitle(task, task.commandPreview()),
                    // 发给模型的内容保持英文
                    text = if (killed) buildStoppedNotice(task) else buildNotice(task, tail),
                )
                handle.notice = notice
                _noticeEvents.trySend(BackgroundShellNoticeEvent.Posted(task.conversationId, noticeKey(id), notice))
            }
        } finally {
            handle.exited.complete(Unit)
            releaseForeground(handle)
        }
    }

    private fun releaseForeground(handle: Handle) {
        if (handle.inForeground.compareAndSet(true, false)) environment.releaseForeground(handle.id)
    }

    private fun readNewOutput(handle: Handle, finished: Boolean): Pair<String, Long> {
        val size = handle.command.outputSize()
        // 日志被删掉或截断时从头读
        val offset = handle.readOffset.takeIf { it <= size } ?: 0L
        val skipped = (size - offset - MAX_OUTPUT_BYTES).coerceAtLeast(0)
        val bytes = handle.command.readOutput(offset + skipped, (size - offset - skipped).toInt())
        // 运行中的命令可能刚写了半个字符, 留到下次读取; 已结束的不会再有后续字节
        val length = if (finished) bytes.size else bytes.completeUtf8Length()
        handle.readOffset = offset + skipped + length
        return bytes.decodeToString(0, length) to skipped
    }

    /** 模型已经知道结果了, 撤回还没发出的结束通知; 记录等结果随会话落库之后再删 */
    private fun settle(handle: Handle) {
        handle.settled = true
        _noticeEvents.trySend(BackgroundShellNoticeEvent.Withdrawn(handle.conversationId, noticeKey(handle.id)))
    }

    private fun deleteRecord(handle: Handle) {
        if (handle.hasRecord.compareAndSet(true, false)) scope.launch(Dispatchers.IO) { records.delete(handle.id) }
    }

    private fun requireTask(conversationId: Uuid, id: String): BackgroundShellTask =
        _tasks.value[id]?.takeIf { it.conversationId == conversationId }
            ?: throw IllegalArgumentException(
                "Unknown background command: $id. Commands that had already finished are forgotten when the app restarts; " +
                    "if you still need the output, try reading the log file it reported."
            )

    private fun requireHandle(conversationId: Uuid, id: String): Handle {
        requireTask(conversationId, id)
        return handles[id] ?: error("Unknown background command: $id")
    }

    private fun newId(): String {
        while (true) {
            val id = Uuid.random().toHexString().take(8)
            if (!handles.containsKey(id)) return id
        }
    }
}

private fun Throwable.isRejectedByServer(): Boolean =
    this is SshAuthException || this is SshHostKeyChangedException || this is SshUnknownHostKeyException

private fun BackgroundShellTask.toRecord() = BackgroundShellRecord(
    id = id,
    conversationId = conversationId,
    workspaceId = workspaceId,
    command = command,
    logPath = logPath,
    startedAt = startedAt,
)

private fun BackgroundShellRecord.toTask() = BackgroundShellTask(
    id = id,
    conversationId = conversationId,
    workspaceId = workspaceId,
    command = command,
    logPath = logPath,
    startedAt = startedAt,
)

private fun Conversation.contains(notice: UIMessagePart.Notice): Boolean = messageNodes.asReversed().any { node ->
    node.messages.any { message -> message.parts.any { it is UIMessagePart.Notice && it.text == notice.text } }
}

private fun noticeKey(taskId: String) = "background_shell:$taskId"

/** 日志最后 [maxBytes] 字节里的行; 从中间开始读时第一行可能不完整, 丢掉 */
internal fun readTailLines(command: WorkspaceBackgroundCommand, maxBytes: Long): List<String> {
    val size = command.outputSize()
    val start = (size - maxBytes).coerceAtLeast(0)
    val bytes = command.readOutput(start, (size - start).toInt())
    val lines = bytes.decodeToString(0, bytes.completeUtf8Length()).lines()
    return (if (start > 0 && lines.size > 1) lines.drop(1) else lines).dropLastWhile { it.isBlank() }
}

private fun readTail(command: WorkspaceBackgroundCommand): String =
    readTailLines(command, NOTICE_TAIL_BYTES).takeLast(NOTICE_TAIL_LINES).joinToString("\n")

private fun BackgroundShellTask.commandPreview(): String = command.replace("\n", " ").trim().let {
    if (it.length > COMMAND_PREVIEW_CHARS) it.take(COMMAND_PREVIEW_CHARS) + "…" else it
}

private fun BackgroundShellTask.durationSeconds(): Long = ((endedAt ?: startedAt) - startedAt) / 1000

private fun buildStoppedNotice(task: BackgroundShellTask): String = buildString {
    appendLine("<background_shell_notice>")
    appendLine(
        "Background command `${task.id}` was stopped by the user after ${task.durationSeconds()}s: " +
            "`${task.commandPreview()}`"
    )
    appendLine("Full log: ${task.logPath}")
    append("</background_shell_notice>")
}

/** [tail] 是输出的末尾, 没读到时为 null */
private fun buildNotice(task: BackgroundShellTask, tail: String?): String = buildString {
    val command = task.commandPreview()
    appendLine("<background_shell_notice>")
    if (task.exitCode != null) {
        appendLine(
            "Background command `${task.id}` exited with code ${task.exitCode} after ${task.durationSeconds()}s: `$command`"
        )
    } else {
        // 不知道是什么时候结束的, 不写时长
        appendLine(
            "Background command `${task.id}` is no longer running and left no exit code " +
                "(it may have been killed, or the machine was restarted): `$command`"
        )
    }
    when {
        tail == null -> appendLine("Its output could not be read.")
        tail.isNotBlank() -> {
            appendLine("Last lines of its output:")
            appendLine(tail)
        }

        task.exitCode == null -> appendLine("Its log is empty or no longer exists.")
        else -> appendLine("It produced no output.")
    }
    appendLine("Full log: ${task.logPath}")
    append("</background_shell_notice>")
}

/** 末尾不完整的 UTF-8 字符之前的长度 */
private fun ByteArray.completeUtf8Length(): Int {
    var index = size - 1
    var continuation = 0
    while (index >= 0 && continuation < 3 && (this[index].toInt() and 0xC0) == 0x80) {
        index--
        continuation++
    }
    if (index < 0) return size
    val lead = this[index].toInt() and 0xFF
    val expected = when {
        lead shr 5 == 0x6 -> 2
        lead shr 4 == 0xE -> 3
        lead shr 3 == 0x1E -> 4
        else -> 1
    }
    return if (continuation + 1 < expected) index else size
}
