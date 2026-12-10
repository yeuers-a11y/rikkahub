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
import me.rerere.rikkahub.data.ai.mcp.McpToolAnnotations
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
            logArgumentCoercions("code_execute", tool.name, normalized.coercions)
        }
        val effectiveArgs = normalized.arguments

        val issues = validateTopLevelArguments(targetSchema, effectiveArgs)
        if (issues.isNotEmpty()) {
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
            // MCP 工具自带空闲超时（收到 progress 会续期）和总上限，这里再套 30 秒默认超时会把长任务提前掐断；
            // 脚本没指定超时时只受整段代码的截止时间约束
            val defaultTimeout = if (tool.name.startsWith("mcp__")) Long.MAX_VALUE else DEFAULT_SINGLE_CALL_TIMEOUT_MS
            val baseTimeout = (requestedTimeoutMs ?: defaultTimeout)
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
        // MCP 工具是外部服务，自动重试只信服务端显式声明的只读/幂等注解；
        // 按工具名猜出来的「只读」用来排序和提示可以，用来决定重发请求风险太大（get_and_delete、run_query 这类）
        if (tool.name.startsWith("mcp__")) {
            if (indexed?.requiresApproval == true) return false
            return isMcpToolSafeToRetry(indexed?.entry?.annotations)
        }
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
            RIKKAHUB_CODE_OUT="${'$'}_out" python3 -u -c ${pythonBootstrap.shellSingleQuote()} 0</dev/null 1>"${'$'}_out"
            """.trimIndent()
        }

        CodeModeLanguage.JAVASCRIPT -> """
            command -v node >/dev/null 2>&1 || { echo "node is not installed in this workspace" >&2; exit 127; }
            _tmp="${'$'}{TMPDIR:-/tmp}"
            _out=${'$'}(mktemp "${'$'}{_tmp%/}/rikkahub-code.XXXXXX") || exit 1
            trap 'rm -f "${'$'}_out"' EXIT
            exec 3>&1 4<&0
            RIKKAHUB_CODE_OUT="${'$'}_out" node -e ${nodeBootstrap.shellSingleQuote()} 0</dev/null 1>"${'$'}_out"
        """.trimIndent()
    }

    private fun String.shellSingleQuote(): String = "'" + replace("'", "'\\''") + "'"

    /*
     * 代码模式的 Python / Node 引导脚本放在 resources/me/rerere/rikkahub/codemode/ 下，
     * 作为独立文件便于语法检查（见 CodeModeBootstrapScriptTest）。脚本里的 {{RPC_FRAME_PREFIX}}
     * 在加载时替换成 [RPC_FRAME_PREFIX]，两端帧前缀只在 Kotlin 侧维护一份。
     */
    internal val pythonBootstrap: String by lazy { loadBootstrapScript("bootstrap.py") }

    internal val nodeBootstrap: String by lazy { loadBootstrapScript("bootstrap.js") }

    internal const val BOOTSTRAP_RESOURCE_DIR = "/me/rerere/rikkahub/codemode/"
    private const val RPC_FRAME_PREFIX_PLACEHOLDER = "{{RPC_FRAME_PREFIX}}"

    private fun loadBootstrapScript(fileName: String): String {
        val path = BOOTSTRAP_RESOURCE_DIR + fileName
        val text = CodeModeBridge::class.java.getResourceAsStream(path)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("Code mode bootstrap script not found in resources: $path")
        check(RPC_FRAME_PREFIX_PLACEHOLDER in text) { "Bootstrap script $path is missing $RPC_FRAME_PREFIX_PLACEHOLDER" }
        return text.replace(RPC_FRAME_PREFIX_PLACEHOLDER, RPC_FRAME_PREFIX)
    }
}

/** MCP 工具声明了只读或幂等、且没声明为破坏性时，代码模式里遇到超时/网络错误才允许自动重试 */
internal fun isMcpToolSafeToRetry(annotations: McpToolAnnotations?): Boolean {
    if (annotations == null || annotations.destructiveHint == true) return false
    return annotations.readOnlyHint == true || annotations.idempotentHint == true
}
