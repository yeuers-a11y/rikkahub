package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceProcess
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

internal enum class CodeModeLanguage(val id: String) {
    PYTHON("python"),
    JAVASCRIPT("javascript"),
    ;

    companion object {
        fun parse(raw: String?): CodeModeLanguage = when (raw?.trim()?.lowercase()) {
            null, "", "python", "py", "python3" -> PYTHON
            "javascript", "js", "node", "nodejs" -> JAVASCRIPT
            else -> error("Unsupported language '$raw'. Supported languages: python, javascript.")
        }
    }
}

internal data class CodeModeToolTrace(
    val name: String,
    val durationMs: Long,
    val ok: Boolean,
    val error: String? = null,
)

internal data class EmittedWorkspaceArtifact(
    val kind: String,
    val path: String,
    val fileName: String,
    val caption: String? = null,
)

internal data class CodeModeEmitOutcome(
    val part: UIMessagePart,
    val fileName: String,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
)

internal data class CodeModeExecutionResult(
    val ok: Boolean,
    val language: CodeModeLanguage,
    val stdout: String,
    val stderr: String,
    val result: JsonElement,
    val error: String? = null,
    val timedOut: Boolean = false,
    val toolCalls: List<CodeModeToolTrace> = emptyList(),
    val extraParts: List<UIMessagePart> = emptyList(),
    val stagedActions: List<StagedToolAction> = emptyList(),
    val emittedFiles: List<EmittedWorkspaceArtifact> = emptyList(),
    val sessionReset: Boolean = false,
    val resetReason: String? = null,
    val reusedSession: Boolean = false,
    val variables: JsonObject? = null,
) {
    fun toMessageParts(): List<UIMessagePart> {
        val payload = buildJsonObject {
            put("ok", ok)
            put("language", language.id)
            if (timedOut) put("timedOut", true)
            if (reusedSession) put("reusedSession", true)
            if (sessionReset) {
                put("sessionReset", true)
                resetReason?.let { put("resetReason", it) }
            }
            if (stdout.isNotEmpty()) put("stdout", stdout)
            if (stderr.isNotEmpty()) put("stderr", stderr)
            if (result !is JsonNull) put("result", result)
            error?.takeIf { it.isNotBlank() }?.let { put("error", it) }
            if (variables != null && variables.isNotEmpty()) {
                put("variables", variables)
            }
            if (toolCalls.isNotEmpty()) {
                put("toolCalls", buildJsonArray {
                    toolCalls.forEach { trace ->
                        add(buildJsonObject {
                            put("name", trace.name)
                            put("durationMs", trace.durationMs)
                            put("ok", trace.ok)
                            trace.error?.let { put("error", it) }
                        })
                    }
                })
            }
            if (emittedFiles.isNotEmpty()) {
                put("emittedFiles", buildJsonArray {
                    emittedFiles.forEach { item ->
                        add(buildJsonObject {
                            put("kind", item.kind)
                            put("path", item.path)
                            put("fileName", item.fileName)
                            item.caption?.takeIf { it.isNotBlank() }?.let { put("caption", it) }
                        })
                    }
                })
            }
            if (stagedActions.isNotEmpty()) {
                put("stagedActions", buildJsonArray {
                    stagedActions.forEach { action ->
                        add(buildJsonObject {
                            put("index", action.index)
                            put("name", action.name)
                            put("arguments", action.arguments)
                            if (action.summary.isNotBlank()) put("summary", action.summary)
                            if (action.requiresApproval) put("requiresApproval", true)
                        })
                    }
                })
            }
        }
        return listOf(UIMessagePart.Text(payload.toString())) + extraParts
    }
}

/**
 * 可暂停执行预算计时器：等待用户审批时调用 [pause] 冻结剩余时间，审批完成后 [resume] 继续计时，
 * 避免用户阅读审批卡片期间误触发脚本超时。支持并发重入（引用计数）。
 */
internal class PausableDeadline(
    private val budgetMillis: Long,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private var activeElapsedMs: Long = 0L
    private var activeSinceMs: Long? = nowMs()
    private var pauseDepth: Int = 0
    private var resumeSignal = CompletableDeferred<Unit>()

    fun pause() {
        synchronized(lock) {
            if (pauseDepth == 0) {
                activeSinceMs?.let { started ->
                    activeElapsedMs += (nowMs() - started).coerceAtLeast(0L)
                }
                activeSinceMs = null
                if (resumeSignal.isCompleted) {
                    resumeSignal = CompletableDeferred()
                }
            }
            pauseDepth++
        }
    }

    fun resume() {
        val toComplete = synchronized(lock) {
            if (pauseDepth <= 0) return
            pauseDepth--
            if (pauseDepth == 0) {
                activeSinceMs = nowMs()
                resumeSignal
            } else {
                null
            }
        }
        toComplete?.complete(Unit)
    }

    fun remainingMillis(): Long = synchronized(lock) {
        val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
        (budgetMillis - (activeElapsedMs + running)).coerceAtLeast(0L)
    }

    fun isPaused(): Boolean = synchronized(lock) { pauseDepth > 0 }

    suspend fun awaitExpiration() {
        while (true) {
            val (paused, signal, remaining) = synchronized(lock) {
                val running = activeSinceMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
                val rem = (budgetMillis - (activeElapsedMs + running)).coerceAtLeast(0L)
                Triple(pauseDepth > 0, resumeSignal, rem)
            }
            if (paused) {
                signal.await()
            } else {
                if (remaining <= 0L) return
                delay(remaining)
            }
        }
    }
}

/**
 * 校验并规范化代码模式 `show_image` / `emit_file` 请求的路径，拦截 `..` 路径穿越逃出 `workspaceDir`。
 */
internal fun resolveAndValidateWorkspaceEmitPath(
    rawPath: String,
    workspaceDir: String,
    cwd: String,
): Result<String> {
    val trimmed = rawPath.replace('\\', '/').trim()
    if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("path is required"))
    if ('\u0000' in trimmed) return Result.failure(IllegalArgumentException("path contains invalid NUL character"))

    val normalizedRoot = normalizePosixPath(workspaceDir.replace('\\', '/').trim())
    if (normalizedRoot.isEmpty() || !normalizedRoot.startsWith("/")) {
        return Result.failure(IllegalArgumentException("workspace directory is unavailable"))
    }

    val combined = if (trimmed.startsWith("/")) {
        trimmed
    } else {
        val cleanCwd = cwd.replace('\\', '/').trim().trim('/')
        val base = if (cleanCwd.isEmpty()) normalizedRoot else "$normalizedRoot/$cleanCwd"
        "$base/$trimmed"
    }
    val resolved = normalizePosixPath(combined)

    val withinWorkspace = if (normalizedRoot == "/") {
        resolved.startsWith("/") && resolved != "/"
    } else {
        resolved.startsWith("$normalizedRoot/")
    }
    if (!withinWorkspace) {
        return Result.failure(
            SecurityException("Path '$rawPath' escapes workspace directory '$normalizedRoot' and is blocked.")
        )
    }
    return Result.success(resolved)
}

private fun normalizePosixPath(path: String): String {
    val segments = ArrayDeque<String>()
    for (part in path.split('/')) {
        when {
            part.isEmpty() || part == "." -> Unit
            part == ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(part)
        }
    }
    return "/" + segments.joinToString("/")
}

internal val ALLOWED_EMIT_IMAGE_EXTENSIONS: Set<String> = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
internal const val MAX_EMIT_IMAGE_BYTES: Long = 10L * 1024 * 1024
internal const val MAX_EMIT_FILE_BYTES: Long = 50L * 1024 * 1024

/**
 * 工作区代码模式桥接器（RPC v2）：
 *
 * 在工作区（本地 PRoot 或远程 SSH）中通过独立文件描述符 fd 3/4 启动 Python 3 / Node.js 引导脚本，
 * 以单行 JSON-RPC 帧双向桥接脚本与 App 端工具（MCP + 非交互内置工具）。
 *
 * RPC v2 新增能力：
 * - `inspect`：代码内只读自省（`search_tools` / `describe_tool` / `.schema()`），不计入 `maxToolCalls` 配额；
 * - `progress`：脚本实时进度推送，150ms 节流驱动聊天卡片与加载指示器；
 * - `emit`：`show_image` / `emit_file` 原生富媒体与文件直出，严格限制在 `workspaceDir` 内；
 * - `stage`：`stage_action` 批量写操作提案，立即校验参数、零阻塞；
 * - `PausableDeadline` + 挂起式实时审批：脚本内遇到 `needsApproval` 工具时冻结超时并等待用户决定；
 * - 单次调用超时与只读重试：仅对明确 `READ_ONLY` 且免审批的工具在超时/网络错误时退避重试；
 * - 常驻 REPL Worker 协议（`persistent=true` + `exec` 帧）：由 [CodeModeSessionManager] 复用进程。
 */
internal object CodeModeBridge {
    internal const val RPC_FRAME_PREFIX = "__RIKKAHUB_RPC__:"
    internal const val MAX_TOOL_CALLS_PER_RUN = 50
    internal const val MAX_STDOUT_CHARS = 64 * 1024
    internal const val MAX_STDERR_CHARS = 16 * 1024
    private const val MAX_SINGLE_TOOL_TEXT_CHARS = 512 * 1024
    private const val MAX_RPC_ERROR_MESSAGE_CHARS = 16 * 1024
    private const val MAX_RPC_ERROR_DATA_CHARS = 64 * 1024
    private const val DEFAULT_SINGLE_CALL_TIMEOUT_MS = 30_000L
    private const val MIN_SINGLE_CALL_TIMEOUT_MS = 1_000L
    private const val MAX_READ_ONLY_RETRIES = 2
    private val RETRY_BACKOFF_MS = longArrayOf(300L, 900L)
    private const val LIVE_STATE_THROTTLE_MS = 150L
    private const val POST_DONE_EXIT_GRACE_MS = 500L
    private const val STDERR_DRAIN_GRACE_MS = 300L

    private val RETRYABLE_ERROR_CODES = setOf("timeout", "network_error", "transport_error")

    suspend fun execute(
        code: String,
        language: CodeModeLanguage,
        cwd: String,
        timeoutMillis: Long,
        allowedTools: Map<String, Tool>,
        maxToolCalls: Int = MAX_TOOL_CALLS_PER_RUN,
        workspaceDir: String? = null,
        catalogState: SharedToolCatalogState? = null,
        conversationId: Uuid? = null,
        onLiveState: ((CodeModeLiveState) -> Unit)? = null,
        onEmit: (suspend (kind: String, resolvedPath: String, caption: String?) -> CodeModeEmitOutcome)? = null,
        requestApproval: (suspend (toolName: String, args: JsonObject) -> CodeModeApprovalDecision)? = null,
        metrics: ToolHarnessMetrics = ToolHarnessMetrics.global,
        startProcess: suspend (command: String, cwd: String) -> WorkspaceProcess,
    ): CodeModeExecutionResult {
        val launchCommand = buildLaunchCommand(language, workspaceDir = workspaceDir)
        val process = startProcess(launchCommand, cwd)
        val builtinToolNames = allowedTools.keys
            .filterNot { it.startsWith("mcp__") }
            .sorted()

        val closed = AtomicBoolean(false)
        fun forceClose() {
            if (closed.compareAndSet(false, true)) {
                runCatching { process.terminate() }
                runCatching { process.close() }
            }
        }

        val writeLock = Any()
        val stderrBuffer = StringBuilder()
        val stderrLock = Any()

        fun snapshotStderr(): String = synchronized(stderrLock) { stderrBuffer.toString().trim() }

        val stderrThread = Thread({
            try {
                BufferedReader(InputStreamReader(process.stderr, Charsets.UTF_8)).use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val read = reader.read(buf)
                        if (read < 0) break
                        synchronized(stderrLock) {
                            val remaining = MAX_STDERR_CHARS - stderrBuffer.length
                            if (remaining > 0) {
                                stderrBuffer.append(buf, 0, minOf(read, remaining))
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // 进程被终止时流关闭
            }
        }, "codemode-stderr").apply {
            isDaemon = true
            start()
        }

        try {
            val writer = BufferedWriter(OutputStreamWriter(process.stdin, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.stdout, Charsets.UTF_8))
            fun sendLine(payload: JsonObject) {
                synchronized(writeLock) {
                    if (closed.get()) return
                    try {
                        writer.write(payload.toString())
                        writer.newLine()
                        writer.flush()
                    } catch (_: IOException) {
                        // 子进程已退出或管道关闭
                    }
                }
            }

            // 通过首帧发送脚本正文，避免命令行长度限制与 shell 转义问题
            withContext(Dispatchers.IO) {
                sendLine(buildJsonObject {
                    put("type", "init")
                    put("persistent", false)
                    put("code", code)
                    put("maxStdoutChars", MAX_STDOUT_CHARS)
                    if (builtinToolNames.isNotEmpty()) {
                        put("builtinTools", buildJsonArray {
                            builtinToolNames.forEach { add(JsonPrimitive(it)) }
                        })
                    }
                })
            }

            val turnResult = runRpcLoop(
                expectedExecId = null,
                language = language,
                cwd = cwd,
                workspaceDir = workspaceDir,
                timeoutMillis = timeoutMillis,
                allowedTools = allowedTools,
                maxToolCalls = maxToolCalls,
                catalogState = catalogState,
                conversationId = conversationId,
                onLiveState = onLiveState,
                onEmit = onEmit,
                requestApproval = requestApproval,
                metrics = metrics,
                reader = reader,
                sendLine = ::sendLine,
                onAbort = ::forceClose,
                snapshotStderr = {
                    runCatching { stderrThread.join(STDERR_DRAIN_GRACE_MS) }
                    snapshotStderr()
                },
                awaitExitCode = {
                    val exit = withContext(Dispatchers.IO) {
                        runCatching { process.waitFor(POST_DONE_EXIT_GRACE_MS) }.getOrNull()
                    }
                    forceClose()
                    exit
                },
            )

            metrics.recordCodeExecution(
                ok = turnResult.ok,
                timedOut = turnResult.timedOut,
                reusedPersistentWorker = false,
                internalToolCallCount = turnResult.toolCalls.size,
            )
            return turnResult
        } finally {
            withContext(NonCancellable) {
                forceClose()
            }
        }
    }

    /**
     * 在已建立的持久化 Worker 流上执行单轮 `exec`（由 [CodeModeSessionManager] 调用）。
     */
    internal suspend fun runRpcLoop(
        expectedExecId: String?,
        language: CodeModeLanguage,
        cwd: String,
        workspaceDir: String?,
        timeoutMillis: Long,
        allowedTools: Map<String, Tool>,
        maxToolCalls: Int,
        catalogState: SharedToolCatalogState?,
        conversationId: Uuid?,
        onLiveState: ((CodeModeLiveState) -> Unit)?,
        onEmit: (suspend (kind: String, resolvedPath: String, caption: String?) -> CodeModeEmitOutcome)?,
        requestApproval: (suspend (toolName: String, args: JsonObject) -> CodeModeApprovalDecision)?,
        metrics: ToolHarnessMetrics,
        reader: BufferedReader,
        sendLine: (JsonObject) -> Unit,
        onAbort: () -> Unit,
        snapshotStderr: suspend () -> String,
        awaitExitCode: (suspend () -> Int?)? = null,
    ): CodeModeExecutionResult {
        val deadline = PausableDeadline(timeoutMillis)
        val timedOutFlag = AtomicBoolean(false)
        val toolCallCount = AtomicInteger(0)
        val traces = Collections.synchronizedList(mutableListOf<CodeModeToolTrace>())
        val extraParts = Collections.synchronizedList(mutableListOf<UIMessagePart>())
        val stagedActions = Collections.synchronizedList(mutableListOf<StagedToolAction>())
        val emittedFiles = Collections.synchronizedList(mutableListOf<EmittedWorkspaceArtifact>())
        val scriptApprovedTools = ConcurrentHashMap.newKeySet<String>()
        val rawStdoutFallback = StringBuilder()

        // 实时状态推送（150ms 节流合并，重要事件立即推送）
        val liveLock = Any()
        var currentTool: String? = null
        var currentToolStartedAtMs: Long? = null
        var progressMessage: String? = null
        var progressCurrent: Int? = null
        var progressTotal: Int? = null
        var awaitingApprovalTool: String? = null
        val lastLiveEmitMs = AtomicLong(0L)
        val liveConvId = conversationId ?: Uuid.NIL

        fun emitLiveState(force: Boolean = false) {
            if (onLiveState == null) return
            val now = System.currentTimeMillis()
            if (!force && now - lastLiveEmitMs.get() < LIVE_STATE_THROTTLE_MS) return
            lastLiveEmitMs.set(now)
            val snapshot = synchronized(liveLock) {
                CodeModeLiveState(
                    conversationId = liveConvId,
                    currentTool = currentTool,
                    currentToolStartedAtMs = currentToolStartedAtMs,
                    progressMessage = progressMessage,
                    progressCurrent = progressCurrent,
                    progressTotal = progressTotal,
                    completedCalls = traces.toList(),
                    stagedCount = stagedActions.size,
                    awaitingApprovalTool = awaitingApprovalTool,
                )
            }
            onLiveState(snapshot)
        }

        val effectiveCatalog by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            catalogState ?: createSharedToolCatalogState(
                catalog = allowedTools.values.map { tool ->
                    val (server, shortName) = parseMcpToolParts(tool.name)
                    CatalogToolEntry(
                        tool = tool,
                        server = server,
                        shortName = shortName,
                        deferred = false,
                    )
                }
            )
        }

        var doneFrame: JsonObject? = null
        var exitCode: Int? = null

        coroutineScope {
            // 取消瞬间立刻中止进程打断阻塞 readLine
            val cancelKiller = launch {
                try {
                    awaitCancellation()
                } finally {
                    if (currentCoroutineContext().job.isCancelled && doneFrame == null) {
                        onAbort()
                    }
                }
            }

            // 可暂停超时守护协程：等待用户审批时冻结预算，耗尽后强杀进程
            val timeoutWatcher = launch {
                deadline.awaitExpiration()
                timedOutFlag.set(true)
                onAbort()
            }

            val rpcDispatchScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                withContext(Dispatchers.IO) {
                    try {
                        while (isActive && !timedOutFlag.get()) {
                            val line = reader.readLine() ?: break
                            if (!line.startsWith(RPC_FRAME_PREFIX)) {
                                if (rawStdoutFallback.length < MAX_STDOUT_CHARS) {
                                    if (rawStdoutFallback.isNotEmpty()) rawStdoutFallback.append('\n')
                                    rawStdoutFallback.append(
                                        line.take(MAX_STDOUT_CHARS - rawStdoutFallback.length)
                                    )
                                }
                                continue
                            }
                            val frame = runCatching {
                                JsonInstant.parseToJsonElement(line.removePrefix(RPC_FRAME_PREFIX)).jsonObject
                            }.getOrNull() ?: continue

                            when (frame["type"]?.jsonPrimitive?.contentOrNull) {
                                "done" -> {
                                    val frameExecId = frame["execId"]?.jsonPrimitive?.contentOrNull
                                    if (expectedExecId == null || frameExecId == null || frameExecId == expectedExecId) {
                                        doneFrame = frame
                                        break
                                    }
                                }

                                "progress" -> {
                                    val msg = frame["message"]?.jsonPrimitive?.contentOrNull?.trim()
                                    val cur = frame["current"]?.jsonPrimitive?.intOrNull
                                    val tot = frame["total"]?.jsonPrimitive?.intOrNull
                                    synchronized(liveLock) {
                                        progressMessage = msg?.takeIf { it.isNotEmpty() }
                                        progressCurrent = cur
                                        progressTotal = tot
                                    }
                                    emitLiveState(force = true)
                                }

                                "inspect" -> {
                                    val reqId = frame["id"]?.jsonPrimitive?.intOrNull ?: continue
                                    rpcDispatchScope.launch {
                                        val response = handleInspect(
                                            reqId = reqId,
                                            frame = frame,
                                            catalogState = effectiveCatalog,
                                        )
                                        withContext(Dispatchers.IO) { sendLine(response) }
                                    }
                                }

                                "emit" -> {
                                    val reqId = frame["id"]?.jsonPrimitive?.intOrNull ?: continue
                                    rpcDispatchScope.launch {
                                        val response = handleEmit(
                                            reqId = reqId,
                                            frame = frame,
                                            workspaceDir = workspaceDir,
                                            cwd = cwd,
                                            onEmit = onEmit,
                                            extraParts = extraParts,
                                            emittedFiles = emittedFiles,
                                        )
                                        withContext(Dispatchers.IO) { sendLine(response) }
                                    }
                                }

                                "stage" -> {
                                    val reqId = frame["id"]?.jsonPrimitive?.intOrNull ?: continue
                                    rpcDispatchScope.launch {
                                        val response = handleStage(
                                            reqId = reqId,
                                            frame = frame,
                                            allowedTools = allowedTools,
                                            stagedActions = stagedActions,
                                        )
                                        emitLiveState(force = false)
                                        withContext(Dispatchers.IO) { sendLine(response) }
                                    }
                                }

                                "call" -> {
                                    val reqId = frame["id"]?.jsonPrimitive?.intOrNull ?: continue
                                    val toolName = frame["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                    val rawArgs = frame["args"] as? JsonObject ?: JsonObject(emptyMap())
                                    val reqTimeoutMs = frame["timeoutMs"]?.jsonPrimitive?.longOrNull
                                    val reqRetries = (frame["retries"]?.jsonPrimitive?.intOrNull ?: 0)
                                        .coerceIn(0, MAX_READ_ONLY_RETRIES)

                                    rpcDispatchScope.launch {
                                        synchronized(liveLock) {
                                            currentTool = toolName
                                            currentToolStartedAtMs = System.currentTimeMillis()
                                        }
                                        emitLiveState(force = false)

                                        val response = handleToolCall(
                                            reqId = reqId,
                                            toolName = toolName,
                                            args = rawArgs,
                                            requestedTimeoutMs = reqTimeoutMs,
                                            requestedRetries = reqRetries,
                                            deadline = deadline,
                                            allowedTools = allowedTools,
                                            catalogState = catalogState,
                                            toolCallCount = toolCallCount,
                                            maxToolCalls = maxToolCalls,
                                            traces = traces,
                                            extraParts = extraParts,
                                            scriptApprovedTools = scriptApprovedTools,
                                            requestApproval = if (requestApproval != null) {
                                                { targetName, targetArgs ->
                                                    synchronized(liveLock) { awaitingApprovalTool = targetName }
                                                    emitLiveState(force = true)
                                                    try {
                                                        requestApproval(targetName, targetArgs)
                                                    } finally {
                                                        synchronized(liveLock) { awaitingApprovalTool = null }
                                                        emitLiveState(force = true)
                                                    }
                                                }
                                            } else {
                                                null
                                            },
                                            metrics = metrics,
                                        )

                                        synchronized(liveLock) {
                                            if (currentTool == toolName) {
                                                currentTool = null
                                                currentToolStartedAtMs = null
                                            }
                                        }
                                        emitLiveState(force = false)

                                        withContext(Dispatchers.IO) { sendLine(response) }
                                    }
                                }
                            }
                        }
                    } catch (_: IOException) {
                        // 超时或取消强杀进程后会打断 readLine
                    }
                }
            } finally {
                rpcDispatchScope.cancel()
                timeoutWatcher.cancel()
                cancelKiller.cancel()
            }

            if (awaitExitCode != null) {
                exitCode = awaitExitCode()
            }
        }

        val stderrText = withContext(Dispatchers.IO) { snapshotStderr() }

        if (timedOutFlag.get()) {
            return CodeModeExecutionResult(
                ok = false,
                language = language,
                stdout = rawStdoutFallback.toString().trim(),
                stderr = stderrText,
                result = JsonNull,
                error = "Code execution timed out after ${timeoutMillis / 1000}s",
                timedOut = true,
                toolCalls = traces.toList(),
                extraParts = extraParts.toList(),
                stagedActions = stagedActions.toList(),
                emittedFiles = emittedFiles.toList(),
            )
        }

        val done = doneFrame
        if (done != null) {
            val ok = done["ok"]?.jsonPrimitive?.booleanOrNull ?: false
            val stdoutText = done["stdout"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val resultElem = done["result"] ?: JsonNull
            val errorMsg = done["error"]?.jsonPrimitive?.contentOrNull
            val varsObj = done["variables"] as? JsonObject
            return CodeModeExecutionResult(
                ok = ok,
                language = language,
                stdout = stdoutText,
                stderr = stderrText,
                result = resultElem,
                error = errorMsg,
                toolCalls = traces.toList(),
                extraParts = extraParts.toList(),
                stagedActions = stagedActions.toList(),
                emittedFiles = emittedFiles.toList(),
                variables = varsObj,
            )
        }

        val fallbackError = buildString {
            if (stderrText.isNotBlank()) {
                append(stderrText)
            } else {
                append("Process exited unexpectedly without returning a result")
            }
            if (exitCode != null && exitCode != 0) {
                append(" (exitCode=$exitCode)")
            }
        }
        return CodeModeExecutionResult(
            ok = false,
            language = language,
            stdout = rawStdoutFallback.toString().trim(),
            stderr = stderrText,
            result = JsonNull,
            error = fallbackError,
            toolCalls = traces.toList(),
            extraParts = extraParts.toList(),
            stagedActions = stagedActions.toList(),
            emittedFiles = emittedFiles.toList(),
        )
    }

    private fun handleInspect(
        reqId: Int,
        frame: JsonObject,
        catalogState: SharedToolCatalogState,
    ): JsonObject {
        val op = frame["op"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT) ?: "search"
        val query = frame["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val names = parseStringArray(frame["names"])
        val servers = parseStringArray(frame["servers"])
        val readOnly = frame["readOnly"]?.jsonPrimitive?.booleanOrNull
            ?: frame["read_only"]?.jsonPrimitive?.booleanOrNull
            ?: false
        val includeDependencies = frame["includeDependencies"]?.jsonPrimitive?.booleanOrNull
            ?: frame["include_dependencies"]?.jsonPrimitive?.booleanOrNull
            ?: (op == "describe" || names.isNotEmpty())
        val defaultDetail = if (op == "describe" || names.isNotEmpty()) SearchDetailMode.COMPACT else SearchDetailMode.COMPACT
        val detail = frame["detail"]?.jsonPrimitive?.contentOrNull?.let {
            SearchDetailMode.parse(it, hasExplicitNames = op == "describe" || names.isNotEmpty())
        } ?: defaultDetail
        val limit = (frame["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 50)

        val result = searchCatalog(
            indexedCatalog = catalogState.indexedCatalog,
            query = if (op == "describe") "" else query,
            names = names,
            limit = limit,
            servers = servers,
            readOnly = readOnly,
            liveMetadata = catalogState.liveMetadata,
            includeDependencies = includeDependencies,
            extraSynonyms = catalogState.synonymMap,
        )
        val payload = formatSearchCatalogPayload(
            searchResult = result,
            totalDeferred = catalogState.deferredIndexed.catalog.size,
            detail = detail,
            indexedCatalog = catalogState.indexedCatalog,
            liveMetadata = catalogState.liveMetadata,
            query = query,
        )
        return buildJsonObject {
            put("type", "response")
            put("id", reqId)
            put("ok", true)
            put("json", payload)
        }
    }

    private suspend fun handleEmit(
        reqId: Int,
        frame: JsonObject,
        workspaceDir: String?,
        cwd: String,
        onEmit: (suspend (kind: String, resolvedPath: String, caption: String?) -> CodeModeEmitOutcome)?,
        extraParts: MutableList<UIMessagePart>,
        emittedFiles: MutableList<EmittedWorkspaceArtifact>,
    ): JsonObject {
        val kind = frame["kind"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase(Locale.ROOT) ?: "file"
        if (kind != "image" && kind != "file") {
            return rpcError(reqId, code = "invalid_arguments", message = "emit kind must be 'image' or 'file'")
        }
        val rawPath = frame["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val caption = frame["caption"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        val effectiveWsDir = workspaceDir?.takeIf { it.isNotBlank() }
            ?: return rpcError(reqId, code = "emit_unavailable", message = "Workspace directory is not configured for emit.")

        val resolvedPath = resolveAndValidateWorkspaceEmitPath(rawPath, effectiveWsDir, cwd)
            .getOrElse { err ->
                return rpcError(reqId, code = "security_error", message = err.message ?: "Invalid emit path")
            }

        if (kind == "image") {
            val ext = resolvedPath.substringAfterLast('/', resolvedPath)
                .substringAfterLast('.', "")
                .lowercase(Locale.ROOT)
            if (ext !in ALLOWED_EMIT_IMAGE_EXTENSIONS) {
                return rpcError(
                    reqId,
                    code = "invalid_arguments",
                    message = "Unsupported image extension '.$ext'. Supported: ${ALLOWED_EMIT_IMAGE_EXTENSIONS.sorted().joinToString(", ")}.",
                )
            }
        }

        if (onEmit == null) {
            return rpcError(reqId, code = "emit_unavailable", message = "File/image emission is not available in this runtime.")
        }

        return try {
            val outcome = onEmit(kind, resolvedPath, caption)
            extraParts.add(outcome.part)
            emittedFiles.add(
                EmittedWorkspaceArtifact(
                    kind = kind,
                    path = resolvedPath,
                    fileName = outcome.fileName,
                    caption = caption,
                )
            )
            buildJsonObject {
                put("type", "response")
                put("id", reqId)
                put("ok", true)
                put("json", buildJsonObject {
                    put("ok", true)
                    put("emitted", true)
                    put("kind", kind)
                    put("path", resolvedPath)
                    put("fileName", outcome.fileName)
                    outcome.mimeType?.let { put("mimeType", it) }
                    outcome.sizeBytes?.let { put("sizeBytes", it) }
                    caption?.let { put("caption", it) }
                })
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            rpcError(reqId, code = "timeout", message = e.message ?: "Emit cancelled")
        } catch (e: SecurityException) {
            rpcError(reqId, code = "security_error", message = e.message ?: "Path blocked by security policy")
        } catch (e: IllegalArgumentException) {
            rpcError(reqId, code = "invalid_arguments", message = e.message ?: "Invalid emit file")
        } catch (e: Throwable) {
            rpcError(reqId, code = "emit_failed", message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
        }
    }

    private fun handleStage(
        reqId: Int,
        frame: JsonObject,
        allowedTools: Map<String, Tool>,
        stagedActions: MutableList<StagedToolAction>,
    ): JsonObject {
        val toolName = frame["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawArgs = frame["args"] as? JsonObject ?: JsonObject(emptyMap())
        val summary = frame["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        val tool = resolveAllowedTool(toolName, allowedTools)
            ?: return rpcError(
                reqId,
                code = "tool_not_found",
                message = "Tool '$toolName' is not available to stage inside $CODE_EXECUTE_TOOL_NAME.",
                tool = toolName,
            )

        val targetSchema = tool.parameters()
        val normalized = normalizeArgumentsForSchema(targetSchema, rawArgs)
        if (normalized.coercions.isNotEmpty()) {
            logArgumentCoercions("code_execute_stage", tool.name, normalized.coercions)
        }
        val args = normalized.arguments

        val issues = validateTopLevelArguments(targetSchema, args)
        if (issues.isNotEmpty()) {
            val hint = formatArgumentValidationError(tool, issues)
            return rpcError(
                reqId = reqId,
                code = "invalid_arguments",
                message = issues.joinToString(" ") { it.message },
                hint = hint,
                tool = tool.name,
            )
        }

        val requiresApproval = runCatching { tool.needsApproval(args) }.getOrDefault(true)
        val idx = synchronized(stagedActions) {
            val nextIdx = stagedActions.size
            stagedActions.add(
                StagedToolAction(
                    index = nextIdx,
                    name = tool.name,
                    arguments = args,
                    summary = summary.ifBlank { formatStageDefaultSummary(tool.name) },
                    requiresApproval = requiresApproval,
                )
            )
            nextIdx
        }

        return buildJsonObject {
            put("type", "response")
            put("id", reqId)
            put("ok", true)
            put("json", buildJsonObject {
                put("staged", true)
                put("index", idx)
                put("tool", tool.name)
                put("requiresApproval", requiresApproval)
            })
        }
    }

    private fun formatStageDefaultSummary(toolName: String): String {
        val (server, short) = parseMcpToolParts(toolName)
        return if (server != null) "$server / $short" else short
    }

    private suspend fun handleToolCall(
        reqId: Int,
        toolName: String,
        args: JsonObject,
        requestedTimeoutMs: Long?,
        requestedRetries: Int,
        deadline: PausableDeadline,
        allowedTools: Map<String, Tool>,
        catalogState: SharedToolCatalogState?,
        toolCallCount: AtomicInteger,
        maxToolCalls: Int,
        traces: MutableList<CodeModeToolTrace>,
        extraParts: MutableList<UIMessagePart>,
        scriptApprovedTools: MutableSet<String>,
        requestApproval: (suspend (toolName: String, args: JsonObject) -> CodeModeApprovalDecision)?,
        metrics: ToolHarnessMetrics,
    ): JsonObject {
        val count = toolCallCount.incrementAndGet()
        if (count > maxToolCalls) {
            val msg = "Tool call limit exceeded (max $maxToolCalls tool calls per code_execute run)."
            traces += CodeModeToolTrace(name = toolName, durationMs = 0L, ok = false, error = msg)
            return rpcError(reqId, code = "limit_exceeded", message = msg, tool = toolName)
        }

        val tool = resolveAllowedTool(toolName, allowedTools)
        if (tool == null) {
            val msg = "Tool '$toolName' is not available inside $CODE_EXECUTE_TOOL_NAME."
            traces += CodeModeToolTrace(name = toolName, durationMs = 0L, ok = false, error = msg)
            return rpcError(reqId, code = "tool_not_found", message = msg, tool = toolName)
        }

        // 先按目标 schema 做无损归一化，再做参数前置校验，参数错误时无需打扰用户审批
        val targetSchema = tool.parameters()
        val normalized = normalizeArgumentsForSchema(targetSchema, args)
        if (normalized.coercions.isNotEmpty()) {
            metrics.recordArgumentCoercions(tool.name, normalized.coercions)
            logArgumentCoercions("code_execute", tool.name, normalized.coercions)
        }
        val effectiveArgs = normalized.arguments

        val issues = validateTopLevelArguments(targetSchema, effectiveArgs)
        if (issues.isNotEmpty()) {
            metrics.recordPreValidationRejection(tool.name)
            val hint = formatArgumentValidationError(tool, issues)
            val msg = issues.joinToString(" ") { it.message }
            traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = hint)
            return rpcError(
                reqId = reqId,
                code = "invalid_arguments",
                message = msg,
                hint = hint,
                tool = tool.name,
            )
        }

        // 审批红线：任何需要用户确认的工具绝不可静默绕过
        val needsApproval = runCatching { tool.needsApproval(effectiveArgs) }.getOrDefault(true)
        if (needsApproval && tool.name !in scriptApprovedTools) {
            if (requestApproval == null) {
                val msg =
                    "Tool '${tool.name}' requires user approval and cannot be called inside $CODE_EXECUTE_TOOL_NAME. " +
                        "Invoke it directly (or via $CALL_TOOL_NAME / stage_action) so the user can approve it."
                traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = msg)
                return rpcError(reqId, code = "approval_required", message = msg, tool = tool.name)
            }
            deadline.pause()
            val decision = try {
                requestApproval(tool.name, effectiveArgs)
            } finally {
                deadline.resume()
            }
            when (decision) {
                CodeModeApprovalDecision.ALLOW_ONCE -> Unit
                CodeModeApprovalDecision.ALLOW_FOR_SCRIPT -> scriptApprovedTools.add(tool.name)
                CodeModeApprovalDecision.DENY -> {
                    val msg = "User denied execution of '${tool.name}'."
                    traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = msg)
                    return rpcError(reqId, code = "user_rejected", message = msg, tool = tool.name)
                }
            }
        }

        // 仅严格只读且免审批的工具允许重试，写操作与未知工具绝不自动重试
        val maxRetries = if (requestedRetries > 0 && isStrictlyReadOnlyTool(tool, needsApproval, catalogState)) {
            requestedRetries.coerceAtMost(MAX_READ_ONLY_RETRIES)
        } else {
            0
        }

        val mark = TimeSource.Monotonic.markNow()
        var attempt = 0
        while (true) {
            val remaining = deadline.remainingMillis()
            val baseTimeout = (requestedTimeoutMs ?: DEFAULT_SINGLE_CALL_TIMEOUT_MS)
                .coerceAtLeast(MIN_SINGLE_CALL_TIMEOUT_MS)
            val effectiveTimeout = if (remaining > 0L) {
                minOf(baseTimeout, remaining).coerceAtLeast(1L)
            } else {
                1L
            }

            try {
                val parts = withTimeout(effectiveTimeout) {
                    tool.execute(effectiveArgs)
                }
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                val textParts = parts.filterIsInstance<UIMessagePart.Text>()
                val nonTextParts = parts.filter { it !is UIMessagePart.Text }
                val rawText = textParts.joinToString("\n") { it.text }
                val rawParsedJson = if (rawText.length <= MAX_SINGLE_TOOL_TEXT_CHARS) {
                    tryParseStructuredJson(rawText)
                } else {
                    null
                }
                val shouldInspectStructuredError = tool.name.startsWith("mcp__") || tool.name in MemoryToolNames.WRITES
                val structuredErr = if (shouldInspectStructuredError) {
                    rawParsedJson?.let(::detectStructuredToolError)
                } else {
                    null
                }
                if (structuredErr != null) {
                    if (attempt < maxRetries && structuredErr.code in RETRYABLE_ERROR_CODES) {
                        val backoff = RETRY_BACKOFF_MS.getOrElse(attempt) { 900L }
                        if (deadline.remainingMillis() > backoff + 200L) {
                            attempt++
                            delay(backoff)
                            continue
                        }
                    }
                    metrics.recordToolCall(tool.name, elapsedMs, ok = false)
                    val hint = structuredErr.hint ?: extractParameterHintIfApplicable(tool, structuredErr.message)
                    val traceMsg = formatTraceError(structuredErr.code, structuredErr.message, hint)
                    traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
                    return rpcError(
                        reqId = reqId,
                        code = structuredErr.code,
                        message = structuredErr.message,
                        hint = hint,
                        data = structuredErr.data,
                        tool = tool.name,
                    )
                }

                if (nonTextParts.isNotEmpty()) {
                    extraParts.addAll(nonTextParts)
                }
                val parsedJson = rawParsedJson?.let { enrichArtifactJson(it, codeModeEnabled = true) }
                val truncatedText = if (rawText.length > MAX_SINGLE_TOOL_TEXT_CHARS) {
                    rawText.take(MAX_SINGLE_TOOL_TEXT_CHARS) + "\n[Truncated at $MAX_SINGLE_TOOL_TEXT_CHARS chars]"
                } else {
                    rawText
                }
                metrics.recordToolCall(tool.name, elapsedMs, ok = true)
                traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = true)
                return buildJsonObject {
                    put("type", "response")
                    put("id", reqId)
                    put("ok", true)
                    if (parsedJson != null) {
                        put("json", parsedJson)
                    } else {
                        put("text", truncatedText)
                    }
                    if (nonTextParts.isNotEmpty()) {
                        put("attachedParts", nonTextParts.size)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (attempt < maxRetries) {
                    val backoff = RETRY_BACKOFF_MS.getOrElse(attempt) { 900L }
                    if (deadline.remainingMillis() > backoff + 200L) {
                        attempt++
                        delay(backoff)
                        continue
                    }
                }
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                metrics.recordToolCall(tool.name, elapsedMs, ok = false)
                val rawMsg = "Tool '${tool.name}' timed out after ${effectiveTimeout}ms"
                val traceMsg = formatTraceError("timeout", rawMsg, null)
                traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
                return rpcError(reqId = reqId, code = "timeout", message = rawMsg, tool = tool.name)
            } catch (e: ToolExecutionException) {
                val resolvedCode = if (e.code == "tool_error" && isParameterValidationError(e.message.orEmpty())) {
                    "invalid_arguments"
                } else {
                    e.code
                }
                if (attempt < maxRetries && resolvedCode in RETRYABLE_ERROR_CODES) {
                    val backoff = RETRY_BACKOFF_MS.getOrElse(attempt) { 900L }
                    if (deadline.remainingMillis() > backoff + 200L) {
                        attempt++
                        delay(backoff)
                        continue
                    }
                }
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                metrics.recordToolCall(tool.name, elapsedMs, ok = false)
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
                val payloadHint = e.payload?.let(::detectStructuredToolError)?.hint
                val hint = payloadHint ?: extractParameterHintIfApplicable(tool, rawMsg)
                val traceMsg = formatTraceError(resolvedCode, rawMsg, hint)
                traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
                return rpcError(
                    reqId = reqId,
                    code = resolvedCode,
                    message = rawMsg,
                    hint = hint,
                    data = e.payload,
                    tool = tool.name,
                )
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (attempt < maxRetries) {
                    val backoff = RETRY_BACKOFF_MS.getOrElse(attempt) { 900L }
                    if (deadline.remainingMillis() > backoff + 200L) {
                        attempt++
                        delay(backoff)
                        continue
                    }
                }
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                metrics.recordToolCall(tool.name, elapsedMs, ok = false)
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution cancelled or timed out"
                val hint = extractParameterHintIfApplicable(tool, rawMsg)
                val traceMsg = formatTraceError("timeout", rawMsg, hint)
                traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
                return rpcError(reqId = reqId, code = "timeout", message = rawMsg, hint = hint, tool = tool.name)
            } catch (e: Throwable) {
                val isNetwork = e is IOException
                val code = when {
                    isNetwork -> "network_error"
                    isParameterValidationError(e.message.orEmpty()) -> "invalid_arguments"
                    else -> "tool_error"
                }
                if (attempt < maxRetries && code in RETRYABLE_ERROR_CODES) {
                    val backoff = RETRY_BACKOFF_MS.getOrElse(attempt) { 900L }
                    if (deadline.remainingMillis() > backoff + 200L) {
                        attempt++
                        delay(backoff)
                        continue
                    }
                }
                val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                metrics.recordToolCall(tool.name, elapsedMs, ok = false)
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                val hint = extractParameterHintIfApplicable(tool, rawMsg)
                val traceMsg = formatTraceError(code, rawMsg, hint)
                traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
                return rpcError(reqId = reqId, code = code, message = rawMsg, hint = hint, tool = tool.name)
            }
        }
    }

    private fun isStrictlyReadOnlyTool(
        tool: Tool,
        requiresApproval: Boolean,
        catalogState: SharedToolCatalogState?,
    ): Boolean {
        if (requiresApproval) return false
        val indexed = catalogState?.indexedCatalog?.indexedByName?.get(tool.name)
        if (indexed != null) {
            return indexed.accessKind == ToolAccessKind.READ_ONLY && !indexed.requiresApproval
        }
        val (server, shortName) = parseMcpToolParts(tool.name)
        val kind = classifyToolAccess(
            entry = CatalogToolEntry(tool = tool, server = server, shortName = shortName, deferred = false),
            requiresApproval = false,
        )
        return kind == ToolAccessKind.READ_ONLY
    }

    private fun parseMcpToolParts(toolName: String): Pair<String?, String> {
        if (!toolName.startsWith("mcp__")) return null to toolName
        val rest = toolName.removePrefix("mcp__")
        val sep = rest.indexOf("__")
        return if (sep > 0) {
            rest.substring(0, sep) to rest.substring(sep + 2)
        } else {
            null to toolName
        }
    }

    private fun parseStringArray(elem: JsonElement?): List<String> = when (elem) {
        is JsonArray -> elem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        is JsonPrimitive -> elem.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.let(::listOf).orEmpty()
        else -> emptyList()
    }

    private fun formatTraceError(code: String, message: String, hint: String?): String = buildString {
        if (code.isNotBlank() && code != "tool_error") {
            append('[').append(code).append("] ")
        }
        append(message)
        if (!hint.isNullOrBlank() && hint !in message) {
            append("\n[Hint] ").append(hint)
        }
    }

    internal fun resolveAllowedTool(rawName: String, allowedTools: Map<String, Tool>): Tool? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        allowedTools[trimmed]?.let { return it }

        val sep = when {
            '/' in trimmed -> '/'
            '.' in trimmed -> '.'
            else -> null
        }
        if (sep != null) {
            val server = trimmed.substringBefore(sep)
            val short = trimmed.substringAfter(sep)
            val candidate = "mcp__${server}__$short"
            allowedTools[candidate]?.let { return it }
            val byServerShortIgnoreCase = allowedTools.entries.filter { (key, _) ->
                key.equals(candidate, ignoreCase = true)
            }
            if (byServerShortIgnoreCase.size == 1) return byServerShortIgnoreCase.single().value
        }

        val byFullNameIgnoreCase = allowedTools.entries.filter { (key, _) ->
            key.equals(trimmed, ignoreCase = true)
        }
        if (byFullNameIgnoreCase.size == 1) return byFullNameIgnoreCase.single().value

        val exactShortMatches = allowedTools.entries.filter { (key, _) ->
            shortNameOf(key) == trimmed
        }
        if (exactShortMatches.size == 1) return exactShortMatches.single().value
        if (exactShortMatches.size > 1) return null

        val ignoreCaseShortMatches = allowedTools.entries.filter { (key, _) ->
            shortNameOf(key).equals(trimmed, ignoreCase = true)
        }
        if (ignoreCaseShortMatches.size == 1) return ignoreCaseShortMatches.single().value

        return null
    }

    private fun shortNameOf(toolName: String): String {
        if (!toolName.startsWith("mcp__")) return toolName
        val rest = toolName.removePrefix("mcp__")
        val sep = rest.indexOf("__")
        return if (sep > 0) rest.substring(sep + 2) else toolName
    }

    private fun tryParseStructuredJson(raw: String): JsonElement? {
        val trimmed = raw.trim()
        if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) &&
            !(trimmed.startsWith("[") && trimmed.endsWith("]"))
        ) {
            return null
        }
        val parsed = runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        return if (parsed is JsonObject || parsed is JsonArray) parsed else null
    }

    private fun rpcError(
        reqId: Int,
        code: String,
        message: String,
        hint: String? = null,
        data: JsonElement? = null,
        tool: String? = null,
    ): JsonObject = buildJsonObject {
        put("type", "response")
        put("id", reqId)
        put("ok", false)
        val boundedMsg = if (message.length > MAX_RPC_ERROR_MESSAGE_CHARS) {
            message.take(MAX_RPC_ERROR_MESSAGE_CHARS) + "... [error truncated]"
        } else {
            message
        }
        val display = if (!hint.isNullOrBlank() && hint !in boundedMsg) {
            "$boundedMsg\n[Hint] $hint"
        } else {
            boundedMsg
        }
        put("error", display)
        put("errorCode", code)
        put("errorMessage", boundedMsg)
        if (!hint.isNullOrBlank()) put("hint", hint)
        if (data != null && data.toString().length <= MAX_RPC_ERROR_DATA_CHARS) {
            put("data", data)
        }
        if (!tool.isNullOrBlank()) put("tool", tool)
    }

    internal fun buildLaunchCommand(
        language: CodeModeLanguage,
        workspaceDir: String? = null,
    ): String = when (language) {
        CodeModeLanguage.PYTHON -> {
            val wsExpr = workspaceDir?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.shellSingleQuote()
                ?: "\"${'$'}PWD\""
            """
            command -v python3 >/dev/null 2>&1 || { echo "python3 is not installed in this workspace" >&2; exit 127; }
            _ws=$wsExpr
            _pypkg="${'$'}_ws/.py_packages"
            export RIKKAHUB_PY_PACKAGES="${'$'}_pypkg"
            if [ -d "${'$'}_pypkg" ]; then
                case ":${'$'}{PYTHONPATH:-}:" in
                    *":${'$'}_pypkg:"*) ;;
                    *) PYTHONPATH="${'$'}{PYTHONPATH:+${'$'}PYTHONPATH:}${'$'}_pypkg"; export PYTHONPATH ;;
                esac
            fi
            if [ -d "${'$'}_pypkg/bin" ]; then
                case ":${'$'}{PATH:-}:" in
                    *":${'$'}_pypkg/bin:"*) ;;
                    *) PATH="${'$'}PATH:${'$'}_pypkg/bin"; export PATH ;;
                esac
            fi
            _tmp="${'$'}{TMPDIR:-/tmp}"
            _out=${'$'}(mktemp "${'$'}{_tmp%/}/rikkahub-code.XXXXXX") || exit 1
            trap 'rm -f "${'$'}_out"' EXIT
            exec 3>&1 4<&0
            RIKKAHUB_CODE_OUT="${'$'}_out" python3 -u -c ${PYTHON_BOOTSTRAP.shellSingleQuote()} 0</dev/null 1>"${'$'}_out"
            """.trimIndent()
        }

        CodeModeLanguage.JAVASCRIPT -> """
            command -v node >/dev/null 2>&1 || { echo "node is not installed in this workspace" >&2; exit 127; }
            _tmp="${'$'}{TMPDIR:-/tmp}"
            _out=${'$'}(mktemp "${'$'}{_tmp%/}/rikkahub-code.XXXXXX") || exit 1
            trap 'rm -f "${'$'}_out"' EXIT
            exec 3>&1 4<&0
            RIKKAHUB_CODE_OUT="${'$'}_out" node -e ${NODE_BOOTSTRAP.shellSingleQuote()} 0</dev/null 1>"${'$'}_out"
        """.trimIndent()
    }

    private fun String.shellSingleQuote(): String = "'" + replace("'", "'\\''") + "'"

    private const val PYTHON_BOOTSTRAP = """
import ast, builtins, concurrent.futures, datetime, gzip, importlib, importlib.util, json, keyword, math, os, queue, shutil, subprocess, sys, threading, traceback, urllib.error, urllib.parse, urllib.request, uuid, zlib

PREFIX = "$RPC_FRAME_PREFIX"
_rpc_out = os.fdopen(3, "w", encoding="utf-8", buffering=1)
_rpc_in = os.fdopen(4, "r", encoding="utf-8", buffering=1)
_out_path = os.environ.get("RIKKAHUB_CODE_OUT", "")
_out_reader = None
if _out_path and os.path.exists(_out_path):
    # 打开读句柄后立即 unlink，即使进程被 SIGKILL 强杀也不在 /tmp 遗留临时文件
    _out_reader = open(_out_path, "r", encoding="utf-8", errors="replace")
    try:
        os.unlink(_out_path)
    except OSError:
        pass

class ToolError(RuntimeError):
    def __init__(self, message, code="tool_error", hint=None, data=None, tool=None):
        self.code = str(code or "tool_error")
        self.message = str(message or "Tool call failed")
        self.hint = str(hint) if hint else None
        self.data = data
        self.tool = str(tool) if tool else None
        display = self.message
        if self.hint and self.hint not in display:
            display = f"{display}\n[Hint] {self.hint}"
        super().__init__(display)

    def to_dict(self):
        err = {"code": self.code, "message": self.message}
        if self.hint:
            err["hint"] = self.hint
        if self.tool:
            err["tool"] = self.tool
        if self.data is not None:
            err["data"] = self.data
        return {"error": err}

_write_lock = threading.Lock()
_state_lock = threading.Lock()
_next_id = 1
_pending = {}
_exec_queue = queue.Queue()
_closed = False
_finished = False
_UNSET = object()

def _sanitize_json(value):
    if isinstance(value, float):
        if math.isnan(value):
            return "NaN"
        if math.isinf(value):
            return "Infinity" if value > 0 else "-Infinity"
        return value
    if isinstance(value, dict):
        return {str(k): _sanitize_json(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_sanitize_json(v) for v in value]
    return value

def _send(obj):
    line = PREFIX + json.dumps(_sanitize_json(obj), ensure_ascii=False, allow_nan=False) + "\n"
    with _write_lock:
        _rpc_out.write(line)
        _rpc_out.flush()

def _rpc_request(frame, tool_label=None):
    global _next_id
    ev = threading.Event()
    slot = [ev, None]
    with _state_lock:
        if _closed:
            raise ToolError("Host RPC channel closed", code="rpc_closed", tool=tool_label)
        req_id = _next_id
        _next_id += 1
        _pending[req_id] = slot
    frame["id"] = req_id
    _send(frame)
    ev.wait()
    resp = slot[1] or {"ok": False, "error": "No response from host", "errorCode": "rpc_closed"}
    if not resp.get("ok"):
        raise ToolError(
            message=resp.get("errorMessage") or resp.get("error") or "RPC request failed",
            code=resp.get("errorCode") or "tool_error",
            hint=resp.get("hint"),
            data=resp.get("data"),
            tool=resp.get("tool") or tool_label,
        )
    if "json" in resp:
        return resp["json"]
    return resp.get("text", "")

def _reader_loop():
    global _closed
    try:
        for line in _rpc_in:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            mtype = msg.get("type")
            if mtype == "response":
                req_id = msg.get("id")
                with _state_lock:
                    slot = _pending.pop(req_id, None)
                if slot is not None:
                    slot[1] = msg
                    slot[0].set()
            elif mtype == "exec":
                _exec_queue.put(msg)
            elif mtype == "shutdown":
                _exec_queue.put(None)
                break
    finally:
        with _state_lock:
            _closed = True
            done_already = _finished
            leftover = list(_pending.values())
            _pending.clear()
        for slot in leftover:
            slot[1] = {"ok": False, "error": "Host RPC channel closed", "errorCode": "rpc_closed"}
            slot[0].set()
        _exec_queue.put(None)
        if not done_already:
            os._exit(137)

def call_tool(name, args=None, /, _timeout=None, _retries=0, **kwargs):
    if args is None:
        payload = {}
    elif isinstance(args, dict):
        payload = dict(args)
    else:
        raise TypeError("call_tool args must be a dict")
    if kwargs:
        payload.update(kwargs)
    frame = {"type": "call", "name": str(name), "args": payload}
    if _timeout is not None:
        t = float(_timeout)
        frame["timeoutMs"] = int(t * 1000) if t <= 300 else int(t)
    if _retries:
        frame["retries"] = int(_retries)
    return _rpc_request(frame, tool_label=str(name))

def call_tools_parallel(calls, max_workers=8, return_errors=False):
    items = list(calls)
    if not items:
        return []
    def _run(item):
        try:
            if isinstance(item, dict):
                val = call_tool(
                    item["name"],
                    item.get("args") or item.get("arguments") or {},
                    _timeout=item.get("timeoutMs") or item.get("timeout"),
                    _retries=item.get("retries", 0),
                )
            elif isinstance(item, (list, tuple)):
                if len(item) == 1:
                    val = call_tool(item[0], {})
                else:
                    name, args = item[0], item[1]
                    val = call_tool(name, args)
            else:
                raise TypeError("Each call item must be (name, args_dict) or {'name': ..., 'args': ...}")
            return {"ok": True, "result": val} if return_errors else val
        except ToolError as e:
            if return_errors:
                return {"ok": False, "error": e.to_dict()["error"]}
            raise
    workers = max(1, min(int(max_workers), len(items), 16))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        return list(ex.map(_run, items))

def search_tools(query="", names=None, servers=None, read_only=False, detail="compact", limit=15, include_dependencies=None):
    frame = {
        "type": "inspect",
        "op": "search",
        "query": str(query or ""),
        "readOnly": bool(read_only),
        "detail": str(detail or "compact"),
        "limit": int(limit),
    }
    if names is not None:
        frame["names"] = [names] if isinstance(names, str) else list(names)
    if servers is not None:
        frame["servers"] = [servers] if isinstance(servers, str) else list(servers)
    if include_dependencies is not None:
        frame["includeDependencies"] = bool(include_dependencies)
    return _rpc_request(frame, tool_label="search_tools")

def describe_tool(name, include_dependencies=True, detail="compact"):
    names = [name] if isinstance(name, str) else list(name)
    frame = {
        "type": "inspect",
        "op": "describe",
        "names": names,
        "includeDependencies": bool(include_dependencies),
        "detail": str(detail or "compact"),
    }
    return _rpc_request(frame, tool_label="describe_tool")

def list_tools(server=None, read_only=False, limit=50):
    servers = [server] if isinstance(server, str) and server else (list(server) if server else None)
    return search_tools(query="", servers=servers, read_only=read_only, detail="summary", limit=limit)

def progress(message, current=None, total=None):
    frame = {"type": "progress", "message": str(message or "")}
    if current is not None:
        frame["current"] = int(current)
    if total is not None:
        frame["total"] = int(total)
    _send(frame)

def show_image(path, caption=None):
    frame = {"type": "emit", "kind": "image", "path": str(path)}
    if caption is not None:
        frame["caption"] = str(caption)
    return _rpc_request(frame, tool_label="show_image")

def emit_file(path, caption=None):
    frame = {"type": "emit", "kind": "file", "path": str(path)}
    if caption is not None:
        frame["caption"] = str(caption)
    return _rpc_request(frame, tool_label="emit_file")

def stage_action(name, args=None, summary=""):
    if args is None:
        payload = {}
    elif isinstance(args, dict):
        payload = dict(args)
    else:
        raise TypeError("stage_action args must be a dict")
    return _rpc_request(
        {"type": "stage", "name": str(name), "args": payload, "summary": str(summary or "")},
        tool_label=str(name),
    )

def _make_tool_fn(tool_name):
    def _invoke(_args=None, /, _timeout=None, _retries=0, **kwargs):
        if _args is not None and not isinstance(_args, dict):
            raise TypeError(f"{tool_name} positional args must be a dict")
        payload = dict(_args) if isinstance(_args, dict) else {}
        payload.update(kwargs)
        return call_tool(tool_name, payload, _timeout=_timeout, _retries=_retries)
    def _schema(include_dependencies=True, detail="compact"):
        return describe_tool(tool_name, include_dependencies=include_dependencies, detail=detail)
    _invoke.__name__ = str(tool_name)
    _invoke.schema = _schema
    return _invoke

class _McpServerProxy:
    def __init__(self, server):
        self._server = server
    def __getattr__(self, tool_name):
        return _make_tool_fn(f"mcp__{self._server}__{tool_name}")

class _McpRootProxy:
    def __getattr__(self, server):
        return _McpServerProxy(server)

class _ToolsProxy:
    def __getattr__(self, tool_name):
        return _make_tool_fn(tool_name)

def _merge_staged_entry(src, dst, backup_dir):
    if (
        os.path.basename(src) == "bin"
        and os.path.isdir(src)
        and not os.path.islink(src)
        and os.path.isdir(dst)
        and not os.path.islink(dst)
    ):
        for child in os.listdir(src):
            c_src = os.path.join(src, child)
            c_dst = os.path.join(dst, child)
            if os.path.lexists(c_dst):
                if os.path.isdir(c_dst) and not os.path.islink(c_dst):
                    shutil.rmtree(c_dst)
                else:
                    os.unlink(c_dst)
            os.replace(c_src, c_dst)
        return
    if os.path.lexists(dst):
        os.replace(dst, os.path.join(backup_dir, os.path.basename(dst)))
    os.replace(src, dst)

def pip_install(*packages, upgrade=False, extra_args=None):
    pkgs = []
    for p in packages:
        if isinstance(p, (list, tuple)):
            pkgs.extend(str(x).strip() for x in p if str(x).strip())
        elif p is not None and str(p).strip():
            pkgs.append(str(p).strip())
    if not pkgs:
        raise ValueError("pip_install requires at least one package name")

    if importlib.util.find_spec("pip") is None:
        raise ToolError(
            "pip module is not available for the current python3 interpreter",
            code="pip_unavailable",
        )

    pkg_dir = os.environ.get("RIKKAHUB_PY_PACKAGES") or os.path.abspath(".py_packages")
    os.makedirs(pkg_dir, exist_ok=True)
    for entry in os.listdir(pkg_dir):
        if entry.startswith(".staging-"):
            shutil.rmtree(os.path.join(pkg_dir, entry), ignore_errors=True)

    staging = os.path.join(pkg_dir, f".staging-{os.getpid()}-{uuid.uuid4().hex[:8]}")
    backup_dir = os.path.join(staging, ".old")
    os.makedirs(backup_dir, exist_ok=True)

    proc_env = dict(os.environ)
    proc_env["PIP_BREAK_SYSTEM_PACKAGES"] = "1"
    proc_env["PIP_DISABLE_PIP_VERSION_CHECK"] = "1"
    proc_env["PIP_NO_CACHE_DIR"] = "1"

    cmd = [sys.executable, "-m", "pip", "install", "--no-cache-dir", "--target", staging]
    if upgrade:
        cmd.append("--upgrade")
    if extra_args:
        cmd.extend(str(a) for a in extra_args)
    cmd.extend(pkgs)

    try:
        proc = subprocess.run(cmd, env=proc_env, capture_output=True, text=True)
        if proc.returncode != 0:
            err_text = (proc.stderr or proc.stdout or f"pip exited with code {proc.returncode}").strip()
            if len(err_text) > 4000:
                err_text = err_text[-4000:]
            raise ToolError(
                f"pip_install({', '.join(pkgs)}) failed (exit {proc.returncode}): {err_text}",
                code="pip_install_failed",
            )
        for entry in os.listdir(staging):
            if entry == ".old":
                continue
            _merge_staged_entry(os.path.join(staging, entry), os.path.join(pkg_dir, entry), backup_dir)
    finally:
        shutil.rmtree(staging, ignore_errors=True)

    if pkg_dir not in sys.path:
        sys.path.append(pkg_dir)
    pkg_bin = os.path.join(pkg_dir, "bin")
    if os.path.isdir(pkg_bin):
        cur_path = os.environ.get("PATH", "")
        if pkg_bin not in cur_path.split(os.pathsep):
            os.environ["PATH"] = cur_path + os.pathsep + pkg_bin if cur_path else pkg_bin
    importlib.invalidate_caches()
    return {"ok": True, "packages": pkgs, "target": pkg_dir}

_DEFAULT_ARTIFACT_MAX_BYTES = 20 * 1024 * 1024

def _parse_expiry(raw):
    if raw is None or raw == "":
        return None
    if isinstance(raw, bool):
        raise ValueError("load_artifact: invalid expires_at value (boolean)")
    if isinstance(raw, (int, float)):
        val = float(raw)
        if not math.isfinite(val) or val <= 0:
            raise ValueError(f"load_artifact: invalid numeric expires_at '{raw}'")
        secs = val / 1000.0 if val >= 1e11 else val
        return datetime.datetime.fromtimestamp(secs, tz=datetime.timezone.utc)
    if not isinstance(raw, str):
        raise ValueError(f"load_artifact: unsupported expires_at type '{type(raw).__name__}'")
    text = raw.strip()
    if not text:
        return None
    if text.endswith("Z") or text.endswith("z"):
        text = text[:-1] + "+00:00"
    try:
        dt = datetime.datetime.fromisoformat(text)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt
    except Exception:
        try:
            val = float(text)
            if math.isfinite(val) and val > 0:
                secs = val / 1000.0 if val >= 1e11 else val
                return datetime.datetime.fromtimestamp(secs, tz=datetime.timezone.utc)
        except Exception:
            pass
        return None

def _decompress_bounded(raw_bytes, wbits, max_bytes):
    decompressor = zlib.decompressobj(wbits)
    out = decompressor.decompress(raw_bytes, max_bytes + 1)
    if len(out) > max_bytes or decompressor.unconsumed_tail:
        raise ToolError(
            f"load_artifact: decompressed payload exceeds limit ({max_bytes} bytes)",
            code="artifact_too_large",
        )
    tail = decompressor.flush()
    if len(out) + len(tail) > max_bytes:
        raise ToolError(
            f"load_artifact: decompressed payload exceeds limit ({max_bytes} bytes)",
            code="artifact_too_large",
        )
    return out + tail

def load_artifact(source, headers=None, timeout=30, as_text=False, max_bytes=_DEFAULT_ARTIFACT_MAX_BYTES):
    artifact = None
    url = None
    fmt = None
    expires_at = None
    if isinstance(source, str):
        url = source.strip()
    elif isinstance(source, dict):
        if isinstance(source.get("artifact"), dict):
            artifact = source["artifact"]
        else:
            artifact = source
        url = str(artifact.get("url") or "").strip()
        fmt = artifact.get("format")
        if "expires_at" in artifact and artifact["expires_at"] is not None:
            expires_at = artifact["expires_at"]
        elif "expiresAt" in artifact and artifact["expiresAt"] is not None:
            expires_at = artifact["expiresAt"]
    else:
        raise TypeError("load_artifact expects a URL string, an artifact dict, or a tool response dict containing 'artifact'")

    if not url:
        raise ValueError("load_artifact: artifact url is missing")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme not in ("http", "https"):
        raise ValueError(f"load_artifact: unsupported URL scheme '{parsed.scheme}'")

    limit_bytes = int(max_bytes)
    if limit_bytes <= 0:
        raise ValueError("load_artifact: max_bytes must be positive")

    expiry_dt = _parse_expiry(expires_at)
    if expiry_dt is not None:
        now = datetime.datetime.now(datetime.timezone.utc)
        if now >= expiry_dt.astimezone(datetime.timezone.utc):
            local_str = expiry_dt.astimezone().strftime("%Y-%m-%d %H:%M")
            raise ToolError(
                f"Artifact expired at {local_str} ({expires_at}); re-run the source tool to obtain a fresh link.",
                code="artifact_expired",
            )

    req_headers = {"Accept-Encoding": "gzip, deflate", "User-Agent": "RikkaHub-CodeMode/1.0"}
    if isinstance(headers, dict):
        for k, v in headers.items():
            req_headers[str(k)] = str(v)

    req = urllib.request.Request(url, headers=req_headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=float(timeout)) as resp:
            content_len = resp.headers.get("Content-Length")
            if content_len:
                try:
                    if int(content_len) > limit_bytes:
                        raise ToolError(
                            f"load_artifact: response size {content_len} bytes exceeds limit ({limit_bytes} bytes)",
                            code="artifact_too_large",
                        )
                except ValueError:
                    pass
            chunks = []
            total_read = 0
            while True:
                chunk = resp.read(65536)
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > limit_bytes:
                    raise ToolError(
                        f"load_artifact: response exceeds limit ({limit_bytes} bytes)",
                        code="artifact_too_large",
                    )
                chunks.append(chunk)
            raw_bytes = b"".join(chunks)
            encoding = (resp.headers.get("Content-Encoding") or "").lower()
            content_type = (resp.headers.get("Content-Type") or "").lower()
    except ToolError:
        raise
    except urllib.error.HTTPError as e:
        body = ""
        try:
            body = e.read(500).decode("utf-8", errors="replace")
        except Exception:
            pass
        raise ToolError(f"load_artifact HTTP {e.code}: {body or e.reason}", code="http_error")
    except urllib.error.URLError as e:
        raise ToolError(f"load_artifact network error: {e.reason}", code="network_error")

    if "gzip" in encoding:
        try:
            raw_bytes = _decompress_bounded(raw_bytes, 16 + zlib.MAX_WBITS, limit_bytes)
        except ToolError:
            raise
        except Exception as e:
            raise ToolError(f"load_artifact failed to decompress gzip payload: {e}", code="decompress_error")
    elif "deflate" in encoding:
        try:
            raw_bytes = _decompress_bounded(raw_bytes, zlib.MAX_WBITS, limit_bytes)
        except ToolError:
            raise
        except zlib.error:
            try:
                raw_bytes = _decompress_bounded(raw_bytes, -zlib.MAX_WBITS, limit_bytes)
            except ToolError:
                raise
            except Exception as e:
                raise ToolError(f"load_artifact failed to decompress deflate payload: {e}", code="decompress_error")

    text = raw_bytes.decode("utf-8", errors="replace")
    if as_text:
        return text
    fmt_lower = str(fmt or "").lower()
    looks_json = fmt_lower == "json" or "json" in content_type or (text.lstrip().startswith(("{", "[")))
    if looks_json:
        try:
            return json.loads(text)
        except Exception:
            if fmt_lower == "json":
                raise
    return text

def _sample_large_value(value, depth=0):
    if depth >= 4:
        return repr(value)[:120]
    if isinstance(value, str) and len(value) > 1000:
        return value[:1000] + f"... [truncated {len(value) - 1000} chars]"
    if isinstance(value, list) and len(value) > 8:
        return {
            "_truncatedList": True,
            "totalCount": len(value),
            "sample": [_sample_large_value(x, depth + 1) for x in (value[:5] + value[-1:])],
        }
    if isinstance(value, dict):
        items = list(value.items())
        out = {str(k): _sample_large_value(v, depth + 1) for k, v in items[:40]}
        if len(items) > 40:
            out["_omittedKeys"] = len(items) - 40
        return out
    return value

def _serialize_result(value):
    if value is None:
        return None
    try:
        sanitized = _sanitize_json(value)
        encoded = json.dumps(sanitized, ensure_ascii=False, allow_nan=False)
        if len(encoded) > 65536:
            sampled = _sample_large_value(sanitized)
            sampled_encoded = json.dumps(sampled, ensure_ascii=False, allow_nan=False)
            if len(sampled_encoded) <= 65536:
                return json.loads(sampled_encoded)
            return encoded[:65536] + "... [result truncated]"
        return json.loads(encoded)
    except Exception:
        s = repr(value)
        return s[:65536] + ("... [result truncated]" if len(s) > 65536 else "")

def _reset_stdout():
    sys.stdout.flush()
    try:
        os.ftruncate(1, 0)
        os.lseek(1, 0, os.SEEK_SET)
    except OSError:
        pass
    if _out_reader is not None:
        try:
            _out_reader.seek(0)
        except OSError:
            pass

def _read_stdout(limit):
    sys.stdout.flush()
    if _out_reader is None:
        return ""
    _out_reader.seek(0)
    data = _out_reader.read(limit + 1)
    if len(data) > limit:
        return data[:limit] + "\n[stdout truncated]"
    return data

def _summarize_env_vars(env_dict, base_keys):
    summary = {}
    for k, v in env_dict.items():
        if k.startswith("_") or k in base_keys:
            continue
        tname = type(v).__name__
        if tname == "module":
            continue
        if hasattr(v, "shape") and isinstance(getattr(v, "shape", None), tuple):
            summary[k] = f"{tname}{getattr(v, 'shape')}"
        elif isinstance(v, (list, tuple, set, dict)):
            summary[k] = f"{tname}[{len(v)}]"
        elif isinstance(v, str):
            summary[k] = f"str[{len(v)}]"
        else:
            summary[k] = tname
        if len(summary) >= 20:
            break
    return summary

init_line = _rpc_in.readline()
if not init_line:
    sys.exit(1)
init_msg = json.loads(init_line)
persistent = bool(init_msg.get("persistent", False))

threading.Thread(target=_reader_loop, daemon=True).start()

env = {
    "__name__": "__main__",
    "call_tool": call_tool,
    "callTool": call_tool,
    "call_tools_parallel": call_tools_parallel,
    "callToolsParallel": call_tools_parallel,
    "search_tools": search_tools,
    "searchTools": search_tools,
    "describe_tool": describe_tool,
    "describeTool": describe_tool,
    "list_tools": list_tools,
    "listTools": list_tools,
    "progress": progress,
    "show_image": show_image,
    "showImage": show_image,
    "emit_file": emit_file,
    "emitFile": emit_file,
    "stage_action": stage_action,
    "stageAction": stage_action,
    "load_artifact": load_artifact,
    "loadArtifact": load_artifact,
    "pip_install": pip_install,
    "mcp": _McpRootProxy(),
    "tools": _ToolsProxy(),
    "ToolError": ToolError,
}

for _tname in (init_msg.get("builtinTools") or []):
    if (
        isinstance(_tname, str)
        and _tname.isidentifier()
        and not keyword.iskeyword(_tname)
        and _tname not in env
        and not hasattr(builtins, _tname)
    ):
        env[_tname] = _make_tool_fn(_tname)

_base_env_keys = set(env.keys())

def _run_code_once(code_str, max_stdout, exec_id=None, include_vars=False):
    _reset_stdout()
    prev_result = env.get("result", _UNSET)
    try:
        tree = ast.parse(code_str, "<code_mode>", "exec")
        last_expr = None
        if tree.body and isinstance(tree.body[-1], ast.Expr):
            last_expr = ast.Expression(tree.body.pop().value)
        exec(compile(tree, "<code_mode>", "exec"), env)
        if last_expr is not None:
            ret = eval(compile(last_expr, "<code_mode>", "eval"), env)
        else:
            cur_result = env.get("result", _UNSET)
            ret = cur_result if (cur_result is not _UNSET and cur_result is not prev_result) else None
        payload = {
            "type": "done",
            "ok": True,
            "stdout": _read_stdout(max_stdout),
            "result": _serialize_result(ret),
        }
        if exec_id is not None:
            payload["execId"] = exec_id
        if include_vars:
            payload["variables"] = _summarize_env_vars(env, _base_env_keys)
        _send(payload)
    except BaseException:
        payload = {
            "type": "done",
            "ok": False,
            "stdout": _read_stdout(max_stdout),
            "error": traceback.format_exc(),
        }
        if exec_id is not None:
            payload["execId"] = exec_id
        if include_vars:
            payload["variables"] = _summarize_env_vars(env, _base_env_keys)
        _send(payload)

if not persistent:
    code = init_msg.get("code", "")
    max_stdout = int(init_msg.get("maxStdoutChars", 65536))
    _run_code_once(code, max_stdout, exec_id=init_msg.get("execId"), include_vars=False)
    with _state_lock:
        _finished = True
else:
    if init_msg.get("code"):
        _run_code_once(
            init_msg.get("code", ""),
            int(init_msg.get("maxStdoutChars", 65536)),
            exec_id=init_msg.get("execId"),
            include_vars=True,
        )
    while True:
        exec_msg = _exec_queue.get()
        if exec_msg is None:
            break
        _run_code_once(
            exec_msg.get("code", ""),
            int(exec_msg.get("maxStdoutChars", 65536)),
            exec_id=exec_msg.get("execId"),
            include_vars=True,
        )
    with _state_lock:
        _finished = True
"""

    private const val NODE_BOOTSTRAP = """
const fs = require("fs");
const http = require("http");
const https = require("https");
const readline = require("readline");
const vm = require("vm");
const zlib = require("zlib");

const PREFIX = "$RPC_FRAME_PREFIX";
const outPath = process.env.RIKKAHUB_CODE_OUT || "";
let outFd = null;
let stdoutReadPos = 0;
if (outPath && fs.existsSync(outPath)) {
  outFd = fs.openSync(outPath, "r");
  try { fs.unlinkSync(outPath); } catch (_) {}
}

class ToolError extends Error {
  constructor(message, options = {}) {
    const baseMsg = String(message || "Tool call failed");
    const hint = options && options.hint ? String(options.hint) : null;
    const display = hint && !baseMsg.includes(hint) ? baseMsg + "\n[Hint] " + hint : baseMsg;
    super(display);
    this.name = "ToolError";
    this.code = String((options && options.code) || "tool_error");
    this.rawMessage = baseMsg;
    this.hint = hint;
    this.data = options && Object.prototype.hasOwnProperty.call(options, "data") ? options.data : null;
    this.tool = options && options.tool ? String(options.tool) : null;
  }
  toJSON() {
    const err = { code: this.code, message: this.rawMessage };
    if (this.hint) err.hint = this.hint;
    if (this.tool) err.tool = this.tool;
    if (this.data !== null) err.data = this.data;
    return { error: err };
  }
}

function sendFrame(obj) {
  fs.writeSync(3, PREFIX + JSON.stringify(obj) + "\n", "utf8");
}

function readNewStdout(limit) {
  if (outFd === null) return "";
  const stat = fs.fstatSync(outFd);
  const available = Math.max(0, stat.size - stdoutReadPos);
  if (available === 0) return "";
  const maxBytes = Math.min(limit * 4 + 16, 1024 * 1024);
  const toRead = Math.min(available, maxBytes);
  const buf = Buffer.allocUnsafe(toRead);
  let total = 0;
  while (total < toRead) {
    const n = fs.readSync(outFd, buf, total, toRead - total, stdoutReadPos + total);
    if (n <= 0) break;
    total += n;
  }
  const truncatedByBytes = available > maxBytes;
  stdoutReadPos = stat.size;
  const text = buf.toString("utf8", 0, total);
  if (text.length > limit || truncatedByBytes) {
    return text.slice(0, limit) + "\n[stdout truncated]";
  }
  return text;
}

function sampleLargeValue(value, depth = 0) {
  if (depth >= 4) return String(value).slice(0, 120);
  if (typeof value === "string" && value.length > 1000) {
    return value.slice(0, 1000) + "... [truncated " + (value.length - 1000) + " chars]";
  }
  if (Array.isArray(value) && value.length > 8) {
    return {
      _truncatedArray: true,
      totalCount: value.length,
      sample: value.slice(0, 5).concat(value.slice(-1)).map((x) => sampleLargeValue(x, depth + 1)),
    };
  }
  if (value && typeof value === "object") {
    const keys = Object.keys(value);
    const out = {};
    for (let i = 0; i < Math.min(keys.length, 40); i++) {
      out[keys[i]] = sampleLargeValue(value[keys[i]], depth + 1);
    }
    if (keys.length > 40) out._omittedKeys = keys.length - 40;
    return out;
  }
  return value;
}

function serializeResult(value) {
  if (value === undefined || value === null) return null;
  try {
    const text = JSON.stringify(value);
    if (text === undefined) return String(value);
    if (text.length > 65536) {
      const sampled = sampleLargeValue(value);
      const sampledText = JSON.stringify(sampled);
      if (sampledText && sampledText.length <= 65536) return JSON.parse(sampledText);
      return text.slice(0, 65536) + "... [result truncated]";
    }
    return JSON.parse(text);
  } catch (_) {
    const s = String(value);
    return s.length > 65536 ? s.slice(0, 65536) + "... [result truncated]" : s;
  }
}

const rpcIn = fs.createReadStream(null, { fd: 4, encoding: "utf8", autoClose: false });
const rl = readline.createInterface({ input: rpcIn, crlfDelay: Infinity });

let nextId = 1;
const pending = new Map();
let initialized = false;
let persistent = false;
let finished = false;
let baseGlobalKeys = new Set();
let execQueue = Promise.resolve();

function rpcRequest(frame) {
  return new Promise((resolve, reject) => {
    const id = nextId++;
    pending.set(id, { resolve, reject });
    try {
      sendFrame(Object.assign({}, frame, { id }));
    } catch (e) {
      pending.delete(id);
      reject(e);
    }
  });
}

function callTool(name, args = {}, options = {}) {
  const frame = {
    type: "call",
    name: String(name),
    args: args && typeof args === "object" ? args : {},
  };
  if (options && typeof options === "object") {
    if (options.timeoutMs !== undefined && options.timeoutMs !== null) {
      frame.timeoutMs = Number(options.timeoutMs);
    } else if (options.timeout !== undefined && options.timeout !== null) {
      const t = Number(options.timeout);
      frame.timeoutMs = t <= 300 ? Math.round(t * 1000) : Math.round(t);
    }
    if (options.retries !== undefined && options.retries !== null) {
      frame.retries = Number(options.retries);
    }
  }
  return rpcRequest(frame);
}

async function callToolsParallel(calls, options = {}) {
  const items = Array.from(calls || []);
  if (items.length === 0) return [];
  const rawConc = Number((options && (options.concurrency || options.maxWorkers || options.max_workers)) || 8);
  const concurrency = Math.max(1, Math.min(Number.isFinite(rawConc) ? Math.floor(rawConc) : 8, 16, items.length));
  const returnErrors = Boolean(options && (options.returnErrors || options.return_errors));
  const results = new Array(items.length);
  let nextIdx = 0;

  async function worker() {
    while (true) {
      const idx = nextIdx++;
      if (idx >= items.length) return;
      const item = items[idx];
      try {
        let val;
        if (Array.isArray(item)) {
          val = await callTool(item[0], item[1] || {});
        } else if (item && typeof item === "object") {
          val = await callTool(item.name, item.args || item.arguments || {}, {
            timeoutMs: item.timeoutMs,
            timeout: item.timeout,
            retries: item.retries,
          });
        } else {
          throw new TypeError("Each call item must be [name, args] or { name, args }");
        }
        results[idx] = returnErrors ? { ok: true, result: val } : val;
      } catch (err) {
        if (returnErrors && err instanceof ToolError) {
          results[idx] = { ok: false, error: err.toJSON().error };
        } else if (returnErrors) {
          results[idx] = { ok: false, error: { code: "tool_error", message: err && err.message ? err.message : String(err) } };
        } else {
          throw err;
        }
      }
    }
  }

  const workers = [];
  for (let i = 0; i < concurrency; i++) workers.push(worker());
  await Promise.all(workers);
  return results;
}

function searchTools(opts = {}) {
  const o = typeof opts === "string" ? { query: opts } : (opts || {});
  const frame = {
    type: "inspect",
    op: "search",
    query: String(o.query || ""),
    readOnly: Boolean(o.readOnly || o.read_only || false),
    detail: String(o.detail || "compact"),
    limit: Number(o.limit || 15),
  };
  if (o.names !== undefined && o.names !== null) {
    frame.names = Array.isArray(o.names) ? o.names : [String(o.names)];
  }
  if (o.servers !== undefined && o.servers !== null) {
    frame.servers = Array.isArray(o.servers) ? o.servers : [String(o.servers)];
  }
  if (o.includeDependencies !== undefined || o.include_dependencies !== undefined) {
    frame.includeDependencies = Boolean(o.includeDependencies !== undefined ? o.includeDependencies : o.include_dependencies);
  }
  return rpcRequest(frame);
}

function describeTool(name, opts = {}) {
  const names = Array.isArray(name) ? name : [String(name)];
  const o = opts || {};
  return rpcRequest({
    type: "inspect",
    op: "describe",
    names,
    includeDependencies: o.includeDependencies !== undefined ? Boolean(o.includeDependencies) : (o.include_dependencies !== undefined ? Boolean(o.include_dependencies) : true),
    detail: String(o.detail || "compact"),
  });
}

function listTools(opts = {}) {
  const o = opts || {};
  return searchTools({
    query: "",
    servers: o.server ? (Array.isArray(o.server) ? o.server : [o.server]) : o.servers,
    readOnly: Boolean(o.readOnly || o.read_only || false),
    detail: "summary",
    limit: Number(o.limit || 50),
  });
}

function progress(message, current = null, total = null) {
  const frame = { type: "progress", message: String(message || "") };
  if (current !== null && current !== undefined) frame.current = Number(current);
  if (total !== null && total !== undefined) frame.total = Number(total);
  sendFrame(frame);
}

function showImage(filePath, caption = null) {
  const frame = { type: "emit", kind: "image", path: String(filePath) };
  if (caption !== null && caption !== undefined) frame.caption = String(caption);
  return rpcRequest(frame);
}

function emitFile(filePath, caption = null) {
  const frame = { type: "emit", kind: "file", path: String(filePath) };
  if (caption !== null && caption !== undefined) frame.caption = String(caption);
  return rpcRequest(frame);
}

function stageAction(name, args = {}, summary = "") {
  return rpcRequest({
    type: "stage",
    name: String(name),
    args: args && typeof args === "object" ? args : {},
    summary: String(summary || ""),
  });
}

function makeToolFn(fullName) {
  const fn = (args = {}, options = {}) => callTool(fullName, args, options);
  fn.schema = (opts = {}) => describeTool(fullName, opts);
  return fn;
}

const mcp = new Proxy({}, {
  get(_, server) {
    return new Proxy({}, {
      get(__, tool) {
        return makeToolFn("mcp__" + String(server) + "__" + String(tool));
      },
    });
  },
});

const tools = new Proxy({}, {
  get(_, tool) {
    return makeToolFn(String(tool));
  },
});

function formatLocalExpiry(date) {
  const pad = (n) => String(n).padStart(2, "0");
  return (
    date.getFullYear() + "-" + pad(date.getMonth() + 1) + "-" + pad(date.getDate()) +
    " " + pad(date.getHours()) + ":" + pad(date.getMinutes())
  );
}

const DEFAULT_ARTIFACT_MAX_BYTES = 20 * 1024 * 1024;

function parseArtifactExpiry(raw) {
  if (raw === null || raw === undefined || raw === "") return null;
  if (typeof raw === "boolean") {
    throw new TypeError("loadArtifact: invalid expires_at value (boolean)");
  }
  if (typeof raw === "number") {
    if (!Number.isFinite(raw) || raw <= 0) {
      throw new RangeError("loadArtifact: invalid numeric expires_at '" + raw + "'");
    }
    const ms = raw >= 1e11 ? raw : raw * 1000;
    return new Date(ms);
  }
  if (typeof raw !== "string") {
    throw new TypeError("loadArtifact: unsupported expires_at type '" + typeof raw + "'");
  }
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const parsed = new Date(trimmed);
  if (!Number.isNaN(parsed.getTime())) return parsed;
  const asNum = Number(trimmed);
  if (Number.isFinite(asNum) && asNum > 0) {
    return new Date(asNum >= 1e11 ? asNum : asNum * 1000);
  }
  return null;
}

function fetchHttpBuffer(rawUrl, headers, timeoutMs, maxBytes, redirectsLeft) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const doneResolve = (v) => { if (!settled) { settled = true; resolve(v); } };
    const doneReject = (e) => { if (!settled) { settled = true; reject(e); } };

    let parsed;
    try {
      parsed = new URL(rawUrl);
    } catch (_) {
      doneReject(new Error("loadArtifact: invalid URL '" + rawUrl + "'"));
      return;
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      doneReject(new Error("loadArtifact: unsupported URL scheme '" + parsed.protocol + "'"));
      return;
    }
    const transport = parsed.protocol === "https:" ? https : http;
    const req = transport.request(
      parsed,
      {
        method: "GET",
        headers: Object.assign(
          { "Accept-Encoding": "gzip, deflate", "User-Agent": "RikkaHub-CodeMode/1.0" },
          headers || {}
        ),
        timeout: timeoutMs,
      },
      (res) => {
        const status = res.statusCode || 0;
        if (status >= 300 && status < 400 && res.headers.location && redirectsLeft > 0) {
          res.resume();
          const nextUrl = new URL(res.headers.location, parsed).toString();
          fetchHttpBuffer(nextUrl, headers, timeoutMs, maxBytes, redirectsLeft - 1).then(doneResolve, doneReject);
          return;
        }
        const contentLen = Number(res.headers["content-length"]);
        if (Number.isFinite(contentLen) && contentLen > maxBytes) {
          res.resume();
          req.destroy();
          doneReject(
            new ToolError(
              "loadArtifact: response size " + contentLen + " bytes exceeds limit (" + maxBytes + " bytes)",
              { code: "artifact_too_large" }
            )
          );
          return;
        }
        const chunks = [];
        let totalBytes = 0;
        res.on("data", (c) => {
          totalBytes += c.length;
          if (totalBytes > maxBytes) {
            req.destroy();
            doneReject(
              new ToolError(
                "loadArtifact: response exceeds limit (" + maxBytes + " bytes)",
                { code: "artifact_too_large" }
              )
            );
            return;
          }
          chunks.push(c);
        });
        res.on("end", () => {
          if (settled) return;
          const buf = Buffer.concat(chunks);
          if (status < 200 || status >= 300) {
            doneReject(new ToolError("loadArtifact HTTP " + status + ": " + buf.toString("utf8", 0, 500), { code: "http_error" }));
            return;
          }
          doneResolve({
            buffer: buf,
            contentType: String(res.headers["content-type"] || "").toLowerCase(),
            contentEncoding: String(res.headers["content-encoding"] || "").toLowerCase(),
          });
        });
        res.on("error", doneReject);
      }
    );
    req.on("timeout", () => req.destroy(new ToolError("loadArtifact timed out after " + timeoutMs + "ms", { code: "timeout" })));
    req.on("error", (err) => {
      if (err instanceof ToolError) {
        doneReject(err);
      } else {
        doneReject(new ToolError("loadArtifact network error: " + (err && err.message ? err.message : String(err)), { code: "network_error" }));
      }
    });
    req.end();
  });
}

function decompressBufferBounded(buf, encoding, maxBytes) {
  const isSizeErr = (e) =>
    e && (e.code === "ERR_BUFFER_OUT_OF_BOUNDS" || String(e.message || "").includes("maxOutputLength"));
  if (encoding.includes("gzip")) {
    try {
      return zlib.gunzipSync(buf, { maxOutputLength: maxBytes });
    } catch (e) {
      if (isSizeErr(e)) {
        throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
      }
      throw new ToolError("loadArtifact failed to decompress gzip payload: " + (e && e.message ? e.message : String(e)), { code: "decompress_error" });
    }
  }
  if (encoding.includes("deflate")) {
    try {
      return zlib.inflateSync(buf, { maxOutputLength: maxBytes });
    } catch (e1) {
      if (isSizeErr(e1)) {
        throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
      }
      try {
        return zlib.inflateRawSync(buf, { maxOutputLength: maxBytes });
      } catch (e2) {
        if (isSizeErr(e2)) {
          throw new ToolError("loadArtifact: decompressed payload exceeds limit (" + maxBytes + " bytes)", { code: "artifact_too_large" });
        }
        throw new ToolError("loadArtifact failed to decompress deflate payload: " + (e2 && e2.message ? e2.message : String(e2)), { code: "decompress_error" });
      }
    }
  }
  return buf;
}

async function loadArtifact(source, options = {}) {
  let url = "";
  let fmt = "";
  let expiresAt = null;
  if (typeof source === "string") {
    url = source.trim();
  } else if (source && typeof source === "object") {
    const artifact = source.artifact && typeof source.artifact === "object" ? source.artifact : source;
    url = String(artifact.url || "").trim();
    fmt = String(artifact.format || "").toLowerCase();
    if (artifact.expires_at !== undefined && artifact.expires_at !== null) {
      expiresAt = artifact.expires_at;
    } else if (artifact.expiresAt !== undefined && artifact.expiresAt !== null) {
      expiresAt = artifact.expiresAt;
    }
  } else {
    throw new TypeError("loadArtifact expects a URL string, an artifact object, or a tool response containing 'artifact'");
  }
  if (!url) throw new Error("loadArtifact: artifact url is missing");
  const exp = parseArtifactExpiry(expiresAt);
  if (exp !== null && Date.now() >= exp.getTime()) {
    throw new ToolError(
      "Artifact expired at " + formatLocalExpiry(exp) + " (" + expiresAt + "); re-run the source tool to obtain a fresh link.",
      { code: "artifact_expired" }
    );
  }
  const maxBytes = Number((options && (options.maxBytes || options.max_bytes)) || DEFAULT_ARTIFACT_MAX_BYTES);
  if (!Number.isFinite(maxBytes) || maxBytes <= 0) {
    throw new RangeError("loadArtifact: maxBytes must be positive");
  }
  const timeoutMs = Number((options && (options.timeoutMs || options.timeout * 1000)) || 30000);
  const res = await fetchHttpBuffer(url, options && options.headers, timeoutMs, maxBytes, 5);
  const buf = decompressBufferBounded(res.buffer, res.contentEncoding, maxBytes);
  const text = buf.toString("utf8");
  if (options && (options.asText || options.as_text)) return text;
  const trimmed = text.trimStart();
  const looksJson = fmt === "json" || res.contentType.includes("json") || trimmed.startsWith("{") || trimmed.startsWith("[");
  if (looksJson) {
    try {
      return JSON.parse(text);
    } catch (e) {
      if (fmt === "json") throw e;
    }
  }
  return text;
}

rl.on("close", () => {
  for (const [, p] of pending) {
    p.reject(new ToolError("Host RPC channel closed", { code: "rpc_closed" }));
  }
  pending.clear();
  if (!finished) {
    process.exit(137);
  }
});

const JS_RESERVED = new Set([
  "await", "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete",
  "do", "else", "enum", "export", "extends", "false", "finally", "for", "function", "if", "import",
  "in", "instanceof", "let", "new", "null", "return", "static", "super", "switch", "this", "throw",
  "true", "try", "typeof", "var", "void", "while", "with", "yield", "arguments", "eval",
]);

function initGlobalContext(builtinTools) {
  const sdk = {
    require,
    callTool,
    call_tool: callTool,
    callToolsParallel,
    call_tools_parallel: callToolsParallel,
    searchTools,
    search_tools: searchTools,
    describeTool,
    describe_tool: describeTool,
    listTools,
    list_tools: listTools,
    progress,
    showImage,
    show_image: showImage,
    emitFile,
    emit_file: emitFile,
    stageAction,
    stage_action: stageAction,
    loadArtifact,
    load_artifact: loadArtifact,
    mcp,
    tools,
    ToolError,
    state: {},
  };
  Object.assign(globalThis, sdk);
  if (Array.isArray(builtinTools)) {
    for (const name of builtinTools) {
      if (
        typeof name === "string" &&
        /^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*${'$'}/.test(name) &&
        !JS_RESERVED.has(name) &&
        !Object.prototype.hasOwnProperty.call(globalThis, name)
      ) {
        globalThis[name] = makeToolFn(name);
      }
    }
  }
  baseGlobalKeys = new Set(Object.keys(globalThis));
}

function summarizeGlobalVars() {
  const out = {};
  let count = 0;
  for (const k of Object.keys(globalThis)) {
    if (baseGlobalKeys.has(k) || k.startsWith("_")) continue;
    const v = globalThis[k];
    if (Array.isArray(v)) out[k] = "Array[" + v.length + "]";
    else if (v === null) out[k] = "null";
    else if (typeof v === "object") out[k] = "Object[" + Object.keys(v).length + "]";
    else out[k] = typeof v;
    if (++count >= 20) break;
  }
  if (globalThis.state && typeof globalThis.state === "object") {
    for (const k of Object.keys(globalThis.state)) {
      if (count >= 20) break;
      const v = globalThis.state[k];
      const key = "state." + k;
      if (Array.isArray(v)) out[key] = "Array[" + v.length + "]";
      else if (v === null) out[key] = "null";
      else if (typeof v === "object") out[key] = "Object[" + Object.keys(v).length + "]";
      else out[key] = typeof v;
      count++;
    }
  }
  return out;
}

async function runExec(codeStr, maxStdout, execId, includeVars) {
  try {
    const wrapped = "(async () => {\n" + (codeStr || "") + "\n})()";
    const ret = await vm.runInThisContext(wrapped, { filename: "<code_mode>" });
    await new Promise((r) => process.stdout.write("", r));
    const frame = {
      type: "done",
      ok: true,
      stdout: readNewStdout(maxStdout),
      result: serializeResult(ret),
    };
    if (execId !== undefined && execId !== null) frame.execId = execId;
    if (includeVars) frame.variables = summarizeGlobalVars();
    sendFrame(frame);
  } catch (err) {
    await new Promise((r) => process.stdout.write("", r));
    const frame = {
      type: "done",
      ok: false,
      stdout: readNewStdout(maxStdout),
      error: err && err.stack ? String(err.stack) : String(err),
    };
    if (execId !== undefined && execId !== null) frame.execId = execId;
    if (includeVars) frame.variables = summarizeGlobalVars();
    sendFrame(frame);
  }
}

rl.on("line", (line) => {
  const trimmed = line.trim();
  if (!trimmed) return;
  let msg;
  try {
    msg = JSON.parse(trimmed);
  } catch (_) {
    return;
  }
  if (!initialized && msg.type === "init") {
    initialized = true;
    persistent = Boolean(msg.persistent);
    initGlobalContext(msg.builtinTools);
    if (!persistent) {
      execQueue = execQueue.then(async () => {
        await runExec(msg.code || "", Number(msg.maxStdoutChars || 65536), msg.execId, false);
        finished = true;
        rl.close();
        process.exit(0);
      });
    } else if (msg.code) {
      execQueue = execQueue.then(() => runExec(msg.code, Number(msg.maxStdoutChars || 65536), msg.execId, true));
    }
    return;
  }
  if (msg.type === "exec" && persistent) {
    execQueue = execQueue.then(() => runExec(msg.code || "", Number(msg.maxStdoutChars || 65536), msg.execId, true));
    return;
  }
  if (msg.type === "shutdown") {
    finished = true;
    rl.close();
    process.exit(0);
    return;
  }
  if (msg.type === "response") {
    const p = pending.get(msg.id);
    if (!p) return;
    pending.delete(msg.id);
    if (!msg.ok) {
      p.reject(
        new ToolError(msg.errorMessage || msg.error || "Tool call failed", {
          code: msg.errorCode || "tool_error",
          hint: msg.hint || null,
          data: Object.prototype.hasOwnProperty.call(msg, "data") ? msg.data : null,
          tool: msg.tool || null,
        })
      );
    } else if (Object.prototype.hasOwnProperty.call(msg, "json")) {
      p.resolve(msg.json);
    } else {
      p.resolve(msg.text || "");
    }
  }
});
"""
}
