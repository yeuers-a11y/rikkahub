package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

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
) {
    fun toMessageParts(): List<UIMessagePart> {
        val payload = buildJsonObject {
            put("ok", ok)
            put("language", language.id)
            if (timedOut) put("timedOut", true)
            if (stdout.isNotEmpty()) put("stdout", stdout)
            if (stderr.isNotEmpty()) put("stderr", stderr)
            if (result !is JsonNull) put("result", result)
            error?.takeIf { it.isNotBlank() }?.let { put("error", it) }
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
        }
        return listOf(UIMessagePart.Text(payload.toString())) + extraParts
    }
}

/**
 * 工作区代码模式桥接器：
 *
 * 在工作区（本地 PRoot 或远程 SSH）中通过独立文件描述符 fd 3/4 启动 Python 3 / Node.js 引导脚本，
 * 以单行 JSON-RPC 帧双向桥接脚本与 App 端工具（MCP + 非交互内置工具）。
 *
 * - fd 1 重定向到临时文件并在引导脚本打开后立即 unlink，既隔离用户/子进程标准输出，又在 SIGKILL 时无残留；
 * - fd 0 重定向到 `/dev/null`，防止用户代码误读 RPC 响应；
 * - 每帧带有唯一魔数前缀，彻底免疫远程 SSH 登录 shell（`.bashrc`/MOTD）的杂音输出；
 * - 取消或超时会立即通过守护协程终止进程、关闭流并取消所有在途工具调用协程，保证 `timeout` 为硬上界。
 */
internal object CodeModeBridge {
    private const val RPC_FRAME_PREFIX = "__RIKKAHUB_RPC__:"
    private const val MAX_TOOL_CALLS_PER_RUN = 50
    private const val MAX_SINGLE_TOOL_TEXT_CHARS = 512 * 1024
    private const val MAX_RPC_ERROR_MESSAGE_CHARS = 16 * 1024
    private const val MAX_RPC_ERROR_DATA_CHARS = 64 * 1024
    private const val MAX_STDERR_CHARS = 16 * 1024
    private const val MAX_STDOUT_CHARS = 64 * 1024
    private const val POST_DONE_EXIT_GRACE_MS = 500L
    private const val STDERR_DRAIN_GRACE_MS = 300L

    suspend fun execute(
        code: String,
        language: CodeModeLanguage,
        cwd: String,
        timeoutMillis: Long,
        allowedTools: Map<String, Tool>,
        maxToolCalls: Int = MAX_TOOL_CALLS_PER_RUN,
        workspaceDir: String? = null,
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
        val toolCallCount = AtomicInteger(0)
        val traces = Collections.synchronizedList(mutableListOf<CodeModeToolTrace>())
        val extraParts = Collections.synchronizedList(mutableListOf<UIMessagePart>())
        val stderrBuffer = StringBuilder()
        val stderrLock = Any()
        val rawStdoutFallback = StringBuilder()

        fun snapshotStderr(): String = synchronized(stderrLock) { stderrBuffer.toString().trim() }

        // 独立守护线程采集 stderr，进程关闭后自然退出；收到 done 后若后台子进程仍占着 stderr 也不阻塞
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
            var doneFrame: JsonObject? = null
            var exitCode: Int? = null

            val completedWithinTimeout = withTimeoutOrNull(timeoutMillis) {
                coroutineScope {
                    // 取消或超时瞬间 awaitCancellation 立即抛出，finally 内立刻强杀进程并关闭管道，
                    // 打断阻塞在 Dispatchers.IO 的 readLine()；同时 coroutineScope 立即取消所有在途 handleToolCall。
                    val cancelKiller = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            forceClose()
                        }
                    }

                    val writer = BufferedWriter(OutputStreamWriter(process.stdin, Charsets.UTF_8))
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
                            put("code", code)
                            put("maxStdoutChars", MAX_STDOUT_CHARS)
                            if (builtinToolNames.isNotEmpty()) {
                                put("builtinTools", buildJsonArray {
                                    builtinToolNames.forEach { add(JsonPrimitive(it)) }
                                })
                            }
                        })
                    }

                    // 子作用域派发并发工具调用：父协程取消/超时或收到 done 帧时立即取消所有在途调用，不遗留孤儿协程
                    val rpcDispatchScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
                    try {
                        withContext(Dispatchers.IO) {
                            val reader = BufferedReader(InputStreamReader(process.stdout, Charsets.UTF_8))
                            try {
                                while (isActive) {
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
                                            doneFrame = frame
                                            break
                                        }
                                        "call" -> {
                                            val reqId = frame["id"]?.jsonPrimitive?.intOrNull ?: continue
                                            val toolName = frame["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                                            val rawArgs = frame["args"] as? JsonObject ?: JsonObject(emptyMap())
                                            rpcDispatchScope.launch {
                                                val response = handleToolCall(
                                                    reqId = reqId,
                                                    toolName = toolName,
                                                    args = rawArgs,
                                                    allowedTools = allowedTools,
                                                    toolCallCount = toolCallCount,
                                                    maxToolCalls = maxToolCalls,
                                                    traces = traces,
                                                    extraParts = extraParts,
                                                )
                                                withContext(Dispatchers.IO) {
                                                    sendLine(response)
                                                }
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
                    }

                    // 主脚本已结束，给进程极短宽限期自然退出，随后释放进程（包括可能持有 stderr 的后台子进程）
                    exitCode = withContext(Dispatchers.IO) {
                        runCatching { process.waitFor(POST_DONE_EXIT_GRACE_MS) }.getOrNull()
                    }
                    forceClose()
                    cancelKiller.cancel()
                }
                true
            } != null

            // 等待 stderr 采集线程短暂收敛；不无限等待，防止孤儿进程占管道导致挂起
            withContext(Dispatchers.IO) {
                runCatching { stderrThread.join(STDERR_DRAIN_GRACE_MS) }
            }
            val stderrText = snapshotStderr()

            if (!completedWithinTimeout) {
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
                )
            }

            val done = doneFrame
            if (done != null) {
                val ok = done["ok"]?.jsonPrimitive?.booleanOrNull ?: false
                val stdoutText = done["stdout"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val resultElem = done["result"] ?: JsonNull
                val errorMsg = done["error"]?.jsonPrimitive?.contentOrNull
                return CodeModeExecutionResult(
                    ok = ok,
                    language = language,
                    stdout = stdoutText,
                    stderr = stderrText,
                    result = resultElem,
                    error = errorMsg,
                    toolCalls = traces.toList(),
                    extraParts = extraParts.toList(),
                )
            }

            // 进程未发回 done 帧就退出（如 python3/node 未安装、语法初始化崩溃等）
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
            )
        } finally {
            withContext(NonCancellable) {
                forceClose()
            }
        }
    }

    private suspend fun handleToolCall(
        reqId: Int,
        toolName: String,
        args: JsonObject,
        allowedTools: Map<String, Tool>,
        toolCallCount: AtomicInteger,
        maxToolCalls: Int,
        traces: MutableList<CodeModeToolTrace>,
        extraParts: MutableList<UIMessagePart>,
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

        // 审批红线：任何需要用户确认的工具都不能在脚本内静默绕过
        val needsApproval = runCatching { tool.needsApproval(args) }.getOrDefault(true)
        if (needsApproval) {
            val msg =
                "Tool '${tool.name}' requires user approval and cannot be called inside $CODE_EXECUTE_TOOL_NAME. " +
                    "Invoke it directly (or via $CALL_TOOL_NAME) so the user can approve it."
            traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = msg)
            return rpcError(reqId, code = "approval_required", message = msg, tool = tool.name)
        }

        val missingRequired = findMissingRequiredParameters(tool.parameters(), args)
        if (missingRequired.isNotEmpty()) {
            val hint = formatParameterExampleHint(tool, missingRequired)
            val msg = "Missing required parameter(s) for '${tool.name}': ${missingRequired.joinToString(", ")}."
            traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = hint)
            return rpcError(
                reqId = reqId,
                code = "invalid_arguments",
                message = msg,
                hint = hint,
                tool = tool.name,
            )
        }

        val mark = TimeSource.Monotonic.markNow()
        return try {
            val parts = tool.execute(args)
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val textParts = parts.filterIsInstance<UIMessagePart.Text>()
            val nonTextParts = parts.filter { it !is UIMessagePart.Text }
            if (nonTextParts.isNotEmpty()) {
                extraParts.addAll(nonTextParts)
            }
            val rawText = textParts.joinToString("\n") { it.text }
            // 若工具返回的是合法的 JSON 对象/数组，直接以结构化 JSON 传给脚本便于过滤与遍历
            val rawParsedJson = if (rawText.length <= MAX_SINGLE_TOOL_TEXT_CHARS) {
                tryParseStructuredJson(rawText)
            } else {
                null
            }
            // 仅对 MCP 工具和记忆写工具做 JSON 业务错误启发式识别；
            // workspace_read_file / use_skill 等原始内容读取工具返回任意文件内容，绝不把文件里的 JSON 误判为工具报错
            val shouldInspectStructuredError = tool.name.startsWith("mcp__") || tool.name in MemoryToolNames.WRITES
            val structuredErr = if (shouldInspectStructuredError) {
                rawParsedJson?.let(::detectStructuredToolError)
            } else {
                null
            }
            if (structuredErr != null) {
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

            val parsedJson = rawParsedJson?.let { enrichArtifactJson(it, codeModeEnabled = true) }
            val truncatedText = if (rawText.length > MAX_SINGLE_TOOL_TEXT_CHARS) {
                rawText.take(MAX_SINGLE_TOOL_TEXT_CHARS) + "\n[Truncated at $MAX_SINGLE_TOOL_TEXT_CHARS chars]"
            } else {
                rawText
            }
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = true)
            buildJsonObject {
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
        } catch (e: ToolExecutionException) {
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution failed"
            val payloadHint = e.payload?.let(::detectStructuredToolError)?.hint
            val hint = payloadHint ?: extractParameterHintIfApplicable(tool, rawMsg)
            val resolvedCode = if (e.code == "tool_error" && isParameterValidationError(rawMsg)) {
                "invalid_arguments"
            } else {
                e.code
            }
            val traceMsg = formatTraceError(resolvedCode, rawMsg, hint)
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
            rpcError(
                reqId = reqId,
                code = resolvedCode,
                message = rawMsg,
                hint = hint,
                data = e.payload,
                tool = tool.name,
            )
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: "Tool execution cancelled or timed out"
            val hint = extractParameterHintIfApplicable(tool, rawMsg)
            val traceMsg = formatTraceError("timeout", rawMsg, hint)
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
            rpcError(reqId = reqId, code = "timeout", message = rawMsg, hint = hint, tool = tool.name)
        } catch (e: Throwable) {
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val hint = extractParameterHintIfApplicable(tool, rawMsg)
            val code = if (isParameterValidationError(rawMsg)) "invalid_arguments" else "tool_error"
            val traceMsg = formatTraceError(code, rawMsg, hint)
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = traceMsg)
            rpcError(reqId = reqId, code = code, message = rawMsg, hint = hint, tool = tool.name)
        }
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

        // 精确全名大小写容错（如 mcp.finance.get_book -> mcp__finance__get_book 匹配 mcp__Finance__get_book）
        val byFullNameIgnoreCase = allowedTools.entries.filter { (key, _) ->
            key.equals(trimmed, ignoreCase = true)
        }
        if (byFullNameIgnoreCase.size == 1) return byFullNameIgnoreCase.single().value

        // 唯一短名回退（先精确、后大小写不敏感）；多台 server 同名冲突时返回 null 不盲猜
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
import ast, builtins, concurrent.futures, datetime, gzip, importlib, importlib.util, json, keyword, math, os, shutil, subprocess, sys, threading, traceback, urllib.error, urllib.parse, urllib.request, uuid, zlib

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
_closed = False
_finished = False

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
            if msg.get("type") == "response":
                req_id = msg.get("id")
                with _state_lock:
                    slot = _pending.pop(req_id, None)
                if slot is not None:
                    slot[1] = msg
                    slot[0].set()
    finally:
        with _state_lock:
            _closed = True
            done_already = _finished
            leftover = list(_pending.values())
            _pending.clear()
        for slot in leftover:
            slot[1] = {"ok": False, "error": "Host RPC channel closed", "errorCode": "rpc_closed"}
            slot[0].set()
        # 宿主断开管道（取消/超时/SSH 断线）时立即退出，避免远端残留孤儿脚本
        if not done_already:
            os._exit(137)

def call_tool(name, args=None, /, **kwargs):
    global _next_id
    if args is None:
        payload = {}
    elif isinstance(args, dict):
        payload = dict(args)
    else:
        raise TypeError("call_tool args must be a dict")
    if kwargs:
        payload.update(kwargs)
    ev = threading.Event()
    slot = [ev, None]
    with _state_lock:
        if _closed:
            raise ToolError("Host RPC channel closed", code="rpc_closed", tool=str(name))
        req_id = _next_id
        _next_id += 1
        _pending[req_id] = slot
    _send({"type": "call", "id": req_id, "name": str(name), "args": payload})
    ev.wait()
    resp = slot[1] or {"ok": False, "error": "No response from host", "errorCode": "rpc_closed"}
    if not resp.get("ok"):
        raise ToolError(
            message=resp.get("errorMessage") or resp.get("error") or "Tool call failed",
            code=resp.get("errorCode") or "tool_error",
            hint=resp.get("hint"),
            data=resp.get("data"),
            tool=resp.get("tool") or str(name),
        )
    if "json" in resp:
        return resp["json"]
    return resp.get("text", "")

def call_tools_parallel(calls, max_workers=8, return_errors=False):
    items = list(calls)
    if not items:
        return []
    def _run(item):
        try:
            if isinstance(item, dict):
                val = call_tool(item["name"], item.get("args") or item.get("arguments") or {})
            elif isinstance(item, (list, tuple)):
                if len(item) == 1:
                    val = call_tool(item[0], {})
                else:
                    name, args = item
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

def _make_tool_fn(tool_name):
    def _invoke(_args=None, /, **kwargs):
        if _args is not None and not isinstance(_args, dict):
            raise TypeError(f"{tool_name} positional args must be a dict")
        payload = dict(_args) if isinstance(_args, dict) else {}
        payload.update(kwargs)
        return call_tool(tool_name, payload)
    _invoke.__name__ = str(tool_name)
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
    # 清理前次被超时 SIGKILL 中断遗留的暂存目录，保证工作区包目录可自愈
    for entry in os.listdir(pkg_dir):
        if entry.startswith(".staging-"):
            shutil.rmtree(os.path.join(pkg_dir, entry), ignore_errors=True)

    staging = os.path.join(pkg_dir, f".staging-{os.getpid()}-{uuid.uuid4().hex[:8]}")
    backup_dir = os.path.join(staging, ".old")
    os.makedirs(backup_dir, exist_ok=True)

    proc_env = dict(os.environ)
    # 仅在显式 --target 指向工作区隔离目录的子进程中启用，避免污染系统 Python 与用户 ~/.local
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

def _serialize_result(value):
    if value is None:
        return None
    try:
        sanitized = _sanitize_json(value)
        encoded = json.dumps(sanitized, ensure_ascii=False, allow_nan=False)
        if len(encoded) > 65536:
            return encoded[:65536] + "... [result truncated]"
        return json.loads(encoded)
    except Exception:
        s = repr(value)
        return s[:65536] + ("... [result truncated]" if len(s) > 65536 else "")

def _read_stdout(limit):
    sys.stdout.flush()
    if _out_reader is None:
        return ""
    _out_reader.seek(0)
    data = _out_reader.read(limit + 1)
    if len(data) > limit:
        return data[:limit] + "\n[stdout truncated]"
    return data

init_line = _rpc_in.readline()
if not init_line:
    sys.exit(1)
init_msg = json.loads(init_line)
code = init_msg.get("code", "")
max_stdout = int(init_msg.get("maxStdoutChars", 65536))

threading.Thread(target=_reader_loop, daemon=True).start()

env = {
    "__name__": "__main__",
    "call_tool": call_tool,
    "callTool": call_tool,
    "call_tools_parallel": call_tools_parallel,
    "load_artifact": load_artifact,
    "loadArtifact": load_artifact,
    "pip_install": pip_install,
    "mcp": _McpRootProxy(),
    "tools": _ToolsProxy(),
    "ToolError": ToolError,
}

# 将非交互内置工具直接注入脚本顶层命名空间（与 tools.<name> / call_tool("<name>", ...) 等价）
for _tname in (init_msg.get("builtinTools") or []):
    if (
        isinstance(_tname, str)
        and _tname.isidentifier()
        and not keyword.iskeyword(_tname)
        and _tname not in env
        and not hasattr(builtins, _tname)
    ):
        env[_tname] = _make_tool_fn(_tname)

try:
    tree = ast.parse(code, "<code_mode>", "exec")
    last_expr = None
    if tree.body and isinstance(tree.body[-1], ast.Expr):
        last_expr = ast.Expression(tree.body.pop().value)
    exec(compile(tree, "<code_mode>", "exec"), env)
    ret = eval(compile(last_expr, "<code_mode>", "eval"), env) if last_expr is not None else env.get("result", None)
    with _state_lock:
        _finished = True
    _send({
        "type": "done",
        "ok": True,
        "stdout": _read_stdout(max_stdout),
        "result": _serialize_result(ret),
    })
except BaseException:
    with _state_lock:
        _finished = True
    _send({
        "type": "done",
        "ok": False,
        "stdout": _read_stdout(max_stdout),
        "error": traceback.format_exc(),
    })
"""

    private const val NODE_BOOTSTRAP = """
const fs = require("fs");
const http = require("http");
const https = require("https");
const readline = require("readline");
const zlib = require("zlib");

const PREFIX = "$RPC_FRAME_PREFIX";
const outPath = process.env.RIKKAHUB_CODE_OUT || "";
let outFd = null;
if (outPath && fs.existsSync(outPath)) {
  // 打开只读 fd 后立即 unlink，SIGKILL 时不留临时文件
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

function readStdout(limit) {
  if (outFd === null) return "";
  // 按有界缓冲区读取，防止脚本打印超大输出时全量读入导致 OOM
  const maxBytes = Math.min(limit * 4 + 16, 1024 * 1024);
  const buf = Buffer.allocUnsafe(maxBytes);
  let total = 0;
  let truncatedByBytes = false;
  while (total < maxBytes) {
    const n = fs.readSync(outFd, buf, total, maxBytes - total, total);
    if (n <= 0) break;
    total += n;
  }
  if (total === maxBytes) {
    const probe = Buffer.allocUnsafe(1);
    if (fs.readSync(outFd, probe, 0, 1, total) > 0) truncatedByBytes = true;
  }
  const text = buf.toString("utf8", 0, total);
  if (text.length > limit || truncatedByBytes) {
    return text.slice(0, limit) + "\n[stdout truncated]";
  }
  return text;
}

function serializeResult(value) {
  if (value === undefined || value === null) return null;
  try {
    const text = JSON.stringify(value);
    if (text === undefined) return String(value);
    if (text.length > 65536) return text.slice(0, 65536) + "... [result truncated]";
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
let finished = false;

function callTool(name, args = {}) {
  return new Promise((resolve, reject) => {
    const id = nextId++;
    pending.set(id, { resolve, reject });
    try {
      sendFrame({ type: "call", id, name: String(name), args: args && typeof args === "object" ? args : {} });
    } catch (e) {
      pending.delete(id);
      reject(e);
    }
  });
}

const mcp = new Proxy({}, {
  get(_, server) {
    return new Proxy({}, {
      get(__, tool) {
        return (args = {}) => callTool("mcp__" + String(server) + "__" + String(tool), args);
      },
    });
  },
});

const tools = new Proxy({}, {
  get(_, tool) {
    return (args = {}) => callTool(String(tool), args);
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

const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const JS_RESERVED = new Set([
  "await", "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete",
  "do", "else", "enum", "export", "extends", "false", "finally", "for", "function", "if", "import",
  "in", "instanceof", "let", "new", "null", "return", "static", "super", "switch", "this", "throw",
  "true", "try", "typeof", "var", "void", "while", "with", "yield", "arguments", "eval",
]);

rl.on("line", async (line) => {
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
    const maxStdout = Number(msg.maxStdoutChars || 65536);
    try {
      const argNames = ["callTool", "call_tool", "loadArtifact", "load_artifact", "mcp", "tools", "ToolError"];
      const argValues = [callTool, callTool, loadArtifact, loadArtifact, mcp, tools, ToolError];
      const usedNames = new Set(argNames);
      if (Array.isArray(msg.builtinTools)) {
        for (const name of msg.builtinTools) {
          if (
            typeof name === "string" &&
            /^[A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*${'$'}/.test(name) &&
            !JS_RESERVED.has(name) &&
            !usedNames.has(name)
          ) {
            usedNames.add(name);
            argNames.push(name);
            argValues.push((args = {}) => callTool(name, args));
          }
        }
      }
      const fn = new AsyncFunction(...argNames, msg.code || "");
      const ret = await fn(...argValues);
      await new Promise((r) => process.stdout.write("", r));
      finished = true;
      sendFrame({
        type: "done",
        ok: true,
        stdout: readStdout(maxStdout),
        result: serializeResult(ret),
      });
    } catch (err) {
      await new Promise((r) => process.stdout.write("", r));
      finished = true;
      sendFrame({
        type: "done",
        ok: false,
        stdout: readStdout(maxStdout),
        error: err && err.stack ? String(err.stack) : String(err),
      });
    } finally {
      rl.close();
      process.exit(0);
    }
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
