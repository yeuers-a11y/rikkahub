package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.workspace.WorkspaceProcess
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

internal data class CodeModeSessionKey(
    val conversationId: Uuid,
    val workspaceId: String,
    val language: CodeModeLanguage,
    val cwd: String,
)

/**
 * 会话级常驻 REPL Worker 管理器：
 *
 * - 按 `(conversationId, workspaceId, language, cwd)` 复用常驻 Python 3 / Node.js 进程，跨轮保留变量、import 与内存数据；
 * - 每个会话键持有专属 [Mutex]，保证同一 Worker 上的 `exec` 严格串行，防止管道串帧；
 * - 超时、取消或进程异常退出时自动强杀并清理坏进程，下一次调用透明重建并在返回体标注 `sessionReset=true`；
 * - 闲置超过 [PROBE_IDLE_MS] 的 Worker 复用前先确认它还有回应，连接已经断了的同样透明重建；
 * - 后台定时回收超过 [idleTimeoutMs]（默认 5 分钟）未活动的 Worker，对话/工作区销毁时立即释放。
 */
class CodeModeSessionManager(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val reaperIntervalMs: Long = DEFAULT_REAPER_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxWorkersPerWorkspace: Int = DEFAULT_MAX_WORKERS_PER_WORKSPACE,
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
) {
    private val workers = ConcurrentHashMap<CodeModeSessionKey, ManagedWorker>()
    private val keyLocks = ConcurrentHashMap<CodeModeSessionKey, Mutex>()
    private val pendingResetReasons = ConcurrentHashMap<CodeModeSessionKey, String>()
    private val execCounter = AtomicLong(0L)

    @Volatile
    private var reaperJob: Job? = null

    private inner class ManagedWorker(
        val key: CodeModeSessionKey,
        val process: WorkspaceProcess,
        val writer: BufferedWriter,
        val reader: BufferedReader,
        val builtinToolNames: List<String>,
        @Volatile var lastUsedAtMs: Long,
    ) {
        @Volatile
        var lastVariables: JsonObject? = null

        val writeLock = Any()
        val closed = AtomicBoolean(false)
        private val stderrLock = Any()
        private val stderrBuffer = StringBuilder()

        val stderrThread: Thread = Thread({
            try {
                BufferedReader(InputStreamReader(process.stderr, Charsets.UTF_8)).use { errReader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val read = errReader.read(buf)
                        if (read < 0) break
                        synchronized(stderrLock) {
                            val remaining = CodeModeBridge.MAX_STDERR_CHARS - stderrBuffer.length
                            if (remaining > 0) {
                                stderrBuffer.append(buf, 0, minOf(read, remaining))
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // 进程退出或被强杀
            }
        }, "codemode-repl-stderr").apply {
            isDaemon = true
            start()
        }

        val isAlive: Boolean
            get() = !closed.get()

        fun sendLine(payload: JsonObject): Boolean {
            synchronized(writeLock) {
                if (closed.get()) return false
                return try {
                    writer.write(payload.toString())
                    writer.newLine()
                    writer.flush()
                    true
                } catch (_: IOException) {
                    false
                }
            }
        }

        fun drainStderr(): String = synchronized(stderrLock) {
            val text = stderrBuffer.toString().trim()
            stderrBuffer.setLength(0)
            text
        }

        fun forceClose() {
            if (closed.compareAndSet(false, true)) {
                runCatching { process.terminate() }
                runCatching { process.close() }
            }
        }
    }

    fun startReaper(scope: CoroutineScope) {
        if (reaperJob?.isActive == true) return
        reaperJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(reaperIntervalMs)
                evictIdleWorkers()
            }
        }
    }

    internal fun evictIdleWorkers(nowMs: Long = clockMs()): Int {
        var evicted = 0
        for ((key, worker) in workers.entries.toList()) {
            if (nowMs - worker.lastUsedAtMs < idleTimeoutMs) continue
            // 先拿到这个会话键的锁再关：只看 isLocked 再关，中间对方可能刚开始执行，会把正在跑的 Worker 关掉
            val closed = withKeyLockIfIdle(key) {
                // 拿锁期间可能刚被用过或已被替换，重新确认
                if (nowMs - worker.lastUsedAtMs >= idleTimeoutMs && workers.remove(key, worker)) {
                    worker.forceClose()
                    true
                } else {
                    false
                }
            }
            if (closed == true) evicted++
        }
        return evicted
    }

    /** 这个会话键没有执行在进行时，持锁运行 [block]；正在执行时返回 null */
    private inline fun <T> withKeyLockIfIdle(key: CodeModeSessionKey, block: () -> T): T? {
        val mutex = keyLocks.computeIfAbsent(key) { Mutex() }
        if (!mutex.tryLock()) return null
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    internal fun activeWorkerCount(): Int = workers.size

    /**
     * 本轮返回给模型的结果里变量摘要被预算裁掉了（模型没看到），清空该会话各 Worker 记住的已发送快照，
     * 让下一轮按首轮处理、重发完整变量，避免增量 diff 以为模型已经知道这些变量。
     */
    internal fun forgetDeliveredVariables(conversationId: Uuid) {
        for ((key, worker) in workers.entries) {
            if (key.conversationId == conversationId) worker.lastVariables = null
        }
    }

    /**
     * 拉起新 Worker 前，同一工作区的常驻 Worker 已到 [maxWorkersPerWorkspace] 个时，
     * 按最近使用时间回收空闲的旧 Worker（正在执行的跳过）。
     *
     * 每个 Worker 都占着一条常驻 channel：多开几个会话就会把 SSH 连接的通道占满，
     * 之后终端打不开、新的 Worker 也拉不起来，只能干等 [idleTimeoutMs] 到期回收。
     * 被回收的会话下次执行会透明重建，并在结果里标注 `worker_evicted`。
     */
    internal fun makeRoomForWorker(key: CodeModeSessionKey): Int {
        val sameWorkspace = workers.entries
            .filter { (other, _) -> other.workspaceId == key.workspaceId && other != key }
            .sortedBy { (_, worker) -> worker.lastUsedAtMs }
        var excess = sameWorkspace.size + 1 - maxWorkersPerWorkspace
        var evicted = 0
        for ((otherKey, worker) in sameWorkspace) {
            if (excess <= 0) break
            val closed = withKeyLockIfIdle(otherKey) {
                if (workers.remove(otherKey, worker)) {
                    worker.forceClose()
                    pendingResetReasons[otherKey] = "worker_evicted"
                    true
                } else {
                    false
                }
            }
            if (closed == true) {
                excess--
                evicted++
            }
        }
        return evicted
    }

    fun releaseConversation(conversationId: Uuid) {
        for ((key, worker) in workers.entries.toList()) {
            if (key.conversationId == conversationId) {
                if (workers.remove(key, worker)) {
                    worker.forceClose()
                }
                pendingResetReasons.remove(key)
            }
        }
        // 会话已删除，不会再有执行排队等这些锁，可以一起清掉
        keyLocks.keys.removeIf { it.conversationId == conversationId }
        pendingResetReasons.keys.removeIf { it.conversationId == conversationId }
        CodeModeApprovalCoordinator.global.cancelConversation(conversationId)
        CodeModeLiveStateRegistry.clear(conversationId)
        CodeModeStagedActionExecutor.releaseConversation(conversationId)
    }

    /**
     * 回收这些工作区上空闲的常驻 Worker（正在执行的跳过），用于网络切换后：
     * Worker 的 channel 挂在旧网络的 SSH 连接上，旧网络不通时下一次 `exec` 会一直卡到超时。
     * 被回收的会话下次执行透明重建，并在结果里标注 [reason]。
     */
    fun resetIdleWorkers(workspaceIds: Set<String>, reason: String): Int {
        if (workspaceIds.isEmpty()) return 0
        var reset = 0
        for ((key, worker) in workers.entries.toList()) {
            if (key.workspaceId !in workspaceIds) continue
            val closed = withKeyLockIfIdle(key) {
                if (workers.remove(key, worker)) {
                    worker.forceClose()
                    pendingResetReasons[key] = reason
                    true
                } else {
                    false
                }
            }
            if (closed == true) reset++
        }
        return reset
    }

    fun releaseWorkspace(workspaceId: String) {
        for ((key, worker) in workers.entries.toList()) {
            if (key.workspaceId == workspaceId) {
                if (workers.remove(key, worker)) {
                    worker.forceClose()
                }
                pendingResetReasons.remove(key)
            }
        }
        keyLocks.keys.removeIf { it.workspaceId == workspaceId }
    }

    fun closeAll() {
        reaperJob?.cancel()
        reaperJob = null
        for ((key, worker) in workers.entries.toList()) {
            if (workers.remove(key, worker)) {
                worker.forceClose()
            }
        }
        pendingResetReasons.clear()
        keyLocks.clear()
    }

    internal suspend fun execute(
        key: CodeModeSessionKey,
        code: String,
        timeoutMillis: Long,
        allowedTools: Map<String, Tool>,
        stateful: Boolean = true,
        reset: Boolean = false,
        maxToolCalls: Int = CodeModeBridge.MAX_TOOL_CALLS_PER_RUN,
        workspaceDir: String? = null,
        catalogState: SharedToolCatalogState? = null,
        onLiveState: ((CodeModeLiveState) -> Unit)? = null,
        onEmit: (suspend (kind: String, resolvedPath: String, caption: String?) -> CodeModeEmitOutcome)? = null,
        requestApproval: (suspend (toolName: String, args: JsonObject) -> CodeModeApprovalDecision)? = null,
        autoApproveTools: Boolean = false,
        writeLargePayload: (suspend (rawText: String) -> String?)? = null,
        startProcess: suspend (command: String, cwd: String) -> WorkspaceProcess,
    ): CodeModeExecutionResult {
        if (!stateful) {
            return CodeModeBridge.execute(
                code = code,
                language = key.language,
                cwd = key.cwd,
                timeoutMillis = timeoutMillis,
                allowedTools = allowedTools,
                maxToolCalls = maxToolCalls,
                workspaceDir = workspaceDir,
                catalogState = catalogState,
                conversationId = key.conversationId,
                onLiveState = onLiveState,
                onEmit = onEmit,
                requestApproval = requestApproval,
                autoApproveTools = autoApproveTools,
                writeLargePayload = writeLargePayload,
                startProcess = startProcess,
            )
        }

        val mutex = keyLocks.computeIfAbsent(key) { Mutex() }
        return mutex.withLock {
            if (reset) {
                workers.remove(key)?.forceClose()
                pendingResetReasons.remove(key)
            }

            val builtinToolNames = allowedTools.keys
                .filterNot { it.startsWith("mcp__") }
                .sorted()

            var worker = workers[key]
            var reused = false
            var resetReason = pendingResetReasons.remove(key)

            // 若已有 Worker 不可用或内置工具集合变更，先清理再拉起新进程
            if (worker != null && (!worker.isAlive || worker.builtinToolNames != builtinToolNames)) {
                workers.remove(key, worker)
                worker.forceClose()
                worker = null
                if (resetReason == null) resetReason = "worker_restarted"
            }

            // 应用在后台被冻结时系统会断开它的连接，远程的 Worker 随之退出，而恢复后的第一次写入往往不报错。
            // 代码发出去再发现断了就说不清执行过没有，所以先确认它还有回应
            if (worker != null && clockMs() - worker.lastUsedAtMs >= PROBE_IDLE_MS && !isResponsive(worker)) {
                workers.remove(key, worker)
                worker.forceClose()
                worker = null
                if (resetReason == null) resetReason = "worker_exited"
            }

            // 从拉起进程到进入下面的 RPC 循环之间被取消（用户停止、超时）：进程可能已经拉起、代码可能已经发出，
            // 不关掉它会一直占着槽位，或者在后台继续跑已经取消的代码
            val execId = "e${execCounter.incrementAndGet()}"
            try {
                if (worker == null) {
                    makeRoomForWorker(key)
                    worker = spawnWorker(
                        key = key,
                        workspaceDir = workspaceDir,
                        builtinToolNames = builtinToolNames,
                        startProcess = startProcess,
                    )
                    workers[key] = worker
                } else {
                    reused = true
                }

                val sent = withContext(Dispatchers.IO) {
                    worker.sendLine(buildJsonObject {
                        put("type", "exec")
                        put("execId", execId)
                        put("code", code)
                        put("maxStdoutChars", CodeModeBridge.MAX_STDOUT_CHARS)
                    })
                }

                // 复用进程若刚好在空闲期间断管，自动透明重建一次
                if (!sent && reused) {
                    workers.remove(key, worker)
                    worker.forceClose()
                    resetReason = "worker_exited"
                    reused = false
                    makeRoomForWorker(key)
                    worker = spawnWorker(
                        key = key,
                        workspaceDir = workspaceDir,
                        builtinToolNames = builtinToolNames,
                        startProcess = startProcess,
                    )
                    workers[key] = worker
                    withContext(Dispatchers.IO) {
                        worker.sendLine(buildJsonObject {
                            put("type", "exec")
                            put("execId", execId)
                            put("code", code)
                            put("maxStdoutChars", CodeModeBridge.MAX_STDOUT_CHARS)
                        })
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    worker?.let {
                        it.forceClose()
                        workers.remove(key, it)
                    }
                    pendingResetReasons[key] = "previous_timeout_or_cancel"
                }
                throw e
            }

            val activeWorker = checkNotNull(worker)
            var cancelled = false
            val rawResult = try {
                CodeModeBridge.runRpcLoop(
                    expectedExecId = execId,
                    language = key.language,
                    cwd = key.cwd,
                    workspaceDir = workspaceDir,
                    timeoutMillis = timeoutMillis,
                    allowedTools = allowedTools,
                    maxToolCalls = maxToolCalls,
                    catalogState = catalogState,
                    conversationId = key.conversationId,
                    onLiveState = onLiveState,
                    onEmit = onEmit,
                    requestApproval = requestApproval,
                    autoApproveTools = autoApproveTools,
                    writeLargePayload = writeLargePayload,
                    reader = activeWorker.reader,
                    sendLine = { activeWorker.sendLine(it) },
                    onAbort = { activeWorker.forceClose() },
                    snapshotStderr = {
                        if (activeWorker.closed.get()) {
                            runCatching { activeWorker.stderrThread.join(300L) }
                        }
                        activeWorker.drainStderr()
                    },
                )
            } catch (e: CancellationException) {
                cancelled = true
                withContext(NonCancellable) {
                    activeWorker.forceClose()
                    workers.remove(key, activeWorker)
                    pendingResetReasons[key] = "previous_timeout_or_cancel"
                }
                throw e
            }

            // 仅依据结构化退出信号与超时/关闭状态判断 Worker 损坏，不再靠错误文案子串匹配，
            // 避免 stderr 非空崩溃时漏回收，或用户代码抛出含相似字样异常时误杀健康 REPL
            val workerBroken = rawResult.timedOut ||
                activeWorker.closed.get() ||
                rawResult.workerExitedUnexpectedly
            val variablesDecision = decideVariablesPayload(
                previousVariables = activeWorker.lastVariables,
                variables = rawResult.variables,
                reusedSession = reused,
            )
            activeWorker.lastVariables = variablesDecision.snapshot

            if (workerBroken) {
                activeWorker.forceClose()
                workers.remove(key, activeWorker)
                pendingResetReasons[key] = if (rawResult.timedOut || cancelled) {
                    "previous_timeout_or_cancel"
                } else {
                    "worker_exited"
                }
            } else {
                activeWorker.lastUsedAtMs = clockMs()
            }

            val finalResult = rawResult.copy(
                sessionReset = reset || resetReason != null,
                resetReason = when {
                    reset -> "explicit_reset"
                    resetReason != null -> resetReason
                    else -> null
                },
                reusedSession = reused,
                includeVariablesInPayload = variablesDecision.includeInPayload,
                variablesForPayload = variablesDecision.payloadVariables,
                removedVariables = variablesDecision.removedVariables,
            )
            finalResult
        }
    }

    /** 让空闲的 [worker] 执行一段空代码。连接断了时读到结尾，网络不通时等到超时，超时会关掉它 */
    private suspend fun isResponsive(worker: ManagedWorker): Boolean {
        val execId = "p${execCounter.incrementAndGet()}"
        val sent = withContext(Dispatchers.IO) {
            worker.sendLine(buildJsonObject {
                put("type", "exec")
                put("execId", execId)
                put("code", "")
            })
        }
        return sent && CodeModeBridge.runRpcLoop(
            expectedExecId = execId,
            language = worker.key.language,
            cwd = worker.key.cwd,
            workspaceDir = null,
            timeoutMillis = probeTimeoutMs,
            allowedTools = emptyMap(),
            maxToolCalls = 0,
            catalogState = null,
            conversationId = null,
            onLiveState = null,
            onEmit = null,
            requestApproval = null,
            reader = worker.reader,
            sendLine = { worker.sendLine(it) },
            onAbort = { worker.forceClose() },
            snapshotStderr = { "" },
        ).ok
    }

    private suspend fun spawnWorker(
        key: CodeModeSessionKey,
        workspaceDir: String?,
        builtinToolNames: List<String>,
        startProcess: suspend (command: String, cwd: String) -> WorkspaceProcess,
    ): ManagedWorker {
        val launchCommand = CodeModeBridge.buildLaunchCommand(key.language, workspaceDir = workspaceDir)
        val process = startProcess(launchCommand, key.cwd)
        val writer = BufferedWriter(OutputStreamWriter(process.stdin, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(process.stdout, Charsets.UTF_8))
        val worker = ManagedWorker(
            key = key,
            process = process,
            writer = writer,
            reader = reader,
            builtinToolNames = builtinToolNames,
            lastUsedAtMs = clockMs(),
        )
        try {
            withContext(Dispatchers.IO) {
                worker.sendLine(buildJsonObject {
                    put("type", "init")
                    put("persistent", true)
                    put("maxStdoutChars", CodeModeBridge.MAX_STDOUT_CHARS)
                    if (builtinToolNames.isNotEmpty()) {
                        put("builtinTools", buildJsonArray {
                            builtinToolNames.forEach { add(JsonPrimitive(it)) }
                        })
                    }
                })
            }
        } catch (e: Throwable) {
            // 还没交给调用方登记，这里不关就没人能关了
            worker.forceClose()
            throw e
        }
        return worker
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        const val DEFAULT_REAPER_INTERVAL_MS = 60 * 1000L
        const val DEFAULT_PROBE_TIMEOUT_MS = 5_000L

        // 应用退到后台十秒左右就可能被冻结；连着执行时不用多一次往返
        private const val PROBE_IDLE_MS = 10_000L

        /** 单个工作区同时保留的常驻 Worker 上限，需小于 SSH 连接的常驻 channel 限额，给终端留出余量 */
        const val DEFAULT_MAX_WORKERS_PER_WORKSPACE = 4
    }
}

internal data class VariablesPayloadDecision(
    val includeInPayload: Boolean,
    val payloadVariables: JsonObject? = null,
    val removedVariables: List<String> = emptyList(),
    val snapshot: JsonObject? = null,
)

internal fun decideVariablesPayload(
    previousVariables: JsonObject?,
    variables: JsonObject?,
    reusedSession: Boolean,
): VariablesPayloadDecision {
    if (variables == null) {
        return VariablesPayloadDecision(
            includeInPayload = false,
            snapshot = previousVariables,
        )
    }
    if (!reusedSession || previousVariables == null) {
        return VariablesPayloadDecision(
            includeInPayload = variables.isNotEmpty(),
            payloadVariables = variables,
            snapshot = variables,
        )
    }

    val changed = buildJsonObject {
        variables.forEach { (name, value) ->
            if (previousVariables[name] != value) put(name, value)
        }
    }
    val removed = previousVariables.keys
        .filterNot { it in variables }
        .sorted()
    val include = changed.isNotEmpty() || removed.isNotEmpty()
    return VariablesPayloadDecision(
        includeInPayload = include,
        payloadVariables = changed.takeIf { include },
        removedVariables = removed,
        snapshot = variables,
    )
}
