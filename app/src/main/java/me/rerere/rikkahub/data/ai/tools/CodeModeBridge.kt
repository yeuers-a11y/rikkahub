package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * - fd 1 重定向到临时文件以捕获用户 `print()` / `console.log()` 与子进程输出，永不污染 RPC 通道；
 * - fd 0 重定向到 `/dev/null`，防止用户代码误读 RPC 响应；
 * - 每帧带有唯一魔数前缀，彻底免疫远程 SSH 登录 shell（`.bashrc`/MOTD）的杂音输出；
 * - 无需打开任何 TCP 端口，不依赖 SSH `AllowTcpForwarding`。
 */
internal object CodeModeBridge {
    private const val RPC_FRAME_PREFIX = "__RIKKAHUB_RPC__:"
    private const val MAX_TOOL_CALLS_PER_RUN = 50
    private const val MAX_SINGLE_TOOL_TEXT_CHARS = 512 * 1024
    private const val MAX_STDERR_CHARS = 16 * 1024
    private const val MAX_STDOUT_CHARS = 64 * 1024

    suspend fun execute(
        code: String,
        language: CodeModeLanguage,
        cwd: String,
        timeoutMillis: Long,
        allowedTools: Map<String, Tool>,
        maxToolCalls: Int = MAX_TOOL_CALLS_PER_RUN,
        startProcess: suspend (command: String, cwd: String) -> WorkspaceProcess,
    ): CodeModeExecutionResult {
        val launchCommand = buildLaunchCommand(language)
        val process = startProcess(launchCommand, cwd)

        val closed = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        fun forceClose() {
            if (closed.compareAndSet(false, true)) {
                runCatching { process.terminate() }
                runCatching { process.close() }
            }
        }

        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { forceClose() }
        val writeLock = Any()
        val toolCallCount = AtomicInteger(0)
        val traces = Collections.synchronizedList(mutableListOf<CodeModeToolTrace>())
        val extraParts = Collections.synchronizedList(mutableListOf<UIMessagePart>())

        try {
            return coroutineScope {
                val timeoutJob = launch {
                    delay(timeoutMillis)
                    timedOut.set(true)
                    forceClose()
                }

                val stderrDeferred = async(Dispatchers.IO) {
                    readBoundedStderr(process)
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
                    })
                }

                var doneFrame: JsonObject? = null
                val rawStdoutFallback = StringBuilder()

                withContext(Dispatchers.IO) {
                    val reader = BufferedReader(InputStreamReader(process.stdout, Charsets.UTF_8))
                    try {
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (!line.startsWith(RPC_FRAME_PREFIX)) {
                                if (rawStdoutFallback.length < MAX_STDOUT_CHARS) {
                                    if (rawStdoutFallback.isNotEmpty()) rawStdoutFallback.append('\n')
                                    rawStdoutFallback.append(line.take(MAX_STDOUT_CHARS - rawStdoutFallback.length))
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
                                    launch {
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

                timeoutJob.cancel()
                val exitCode = withContext(Dispatchers.IO) {
                    runCatching { process.waitFor(2_000L) }.getOrNull()
                }
                if (exitCode == null) {
                    forceClose()
                }
                val stderrText = stderrDeferred.await().trim()

                if (timedOut.get()) {
                    return@coroutineScope CodeModeExecutionResult(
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
                    return@coroutineScope CodeModeExecutionResult(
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
                CodeModeExecutionResult(
                    ok = false,
                    language = language,
                    stdout = rawStdoutFallback.toString().trim(),
                    stderr = stderrText,
                    result = JsonNull,
                    error = fallbackError,
                    toolCalls = traces.toList(),
                    extraParts = extraParts.toList(),
                )
            }
        } finally {
            cancelHandle.dispose()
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
            return rpcError(reqId, msg)
        }

        val tool = resolveAllowedTool(toolName, allowedTools)
        if (tool == null) {
            val msg = "Tool '$toolName' is not available inside $CODE_EXECUTE_TOOL_NAME."
            traces += CodeModeToolTrace(name = toolName, durationMs = 0L, ok = false, error = msg)
            return rpcError(reqId, msg)
        }

        // 审批红线：任何需要用户确认的工具都不能在脚本内静默绕过
        val needsApproval = runCatching { tool.needsApproval(args) }.getOrDefault(true)
        if (needsApproval) {
            val msg =
                "Tool '${tool.name}' requires user approval and cannot be called inside $CODE_EXECUTE_TOOL_NAME. " +
                    "Invoke it directly (or via $CALL_TOOL_NAME) so the user can approve it."
            traces += CodeModeToolTrace(name = tool.name, durationMs = 0L, ok = false, error = msg)
            return rpcError(reqId, msg)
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
            val truncatedText = if (rawText.length > MAX_SINGLE_TOOL_TEXT_CHARS) {
                rawText.take(MAX_SINGLE_TOOL_TEXT_CHARS) + "\n[Truncated at $MAX_SINGLE_TOOL_TEXT_CHARS chars]"
            } else {
                rawText
            }
            // 若工具返回的是合法的 JSON 对象/数组，直接以结构化 JSON 传给脚本便于过滤与遍历
            val parsedJson = if (rawText.length <= MAX_SINGLE_TOOL_TEXT_CHARS) {
                tryParseStructuredJson(rawText)
            } else {
                null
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
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val msg = e.message ?: "Tool execution cancelled or timed out"
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = msg)
            rpcError(reqId, msg)
        } catch (e: Throwable) {
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            traces += CodeModeToolTrace(name = tool.name, durationMs = elapsedMs, ok = false, error = msg)
            rpcError(reqId, msg)
        }
    }

    private fun resolveAllowedTool(rawName: String, allowedTools: Map<String, Tool>): Tool? {
        allowedTools[rawName]?.let { return it }
        val sep = when {
            '/' in rawName -> '/'
            '.' in rawName -> '.'
            else -> null
        }
        if (sep != null) {
            val server = rawName.substringBefore(sep)
            val short = rawName.substringAfter(sep)
            allowedTools["mcp__${server}__$short"]?.let { return it }
        }
        return null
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

    private fun rpcError(reqId: Int, message: String): JsonObject = buildJsonObject {
        put("type", "response")
        put("id", reqId)
        put("ok", false)
        put("error", message)
    }

    private fun readBoundedStderr(process: WorkspaceProcess): String {
        val sb = StringBuilder()
        try {
            BufferedReader(InputStreamReader(process.stderr, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val read = reader.read(buf)
                    if (read < 0) break
                    val remaining = MAX_STDERR_CHARS - sb.length
                    if (remaining > 0) {
                        sb.append(buf, 0, minOf(read, remaining))
                    }
                }
            }
        } catch (_: IOException) {
            // 进程被终止时流会关闭
        }
        return sb.toString()
    }

    internal fun buildLaunchCommand(language: CodeModeLanguage): String = when (language) {
        CodeModeLanguage.PYTHON -> """
            command -v python3 >/dev/null 2>&1 || { echo "python3 is not installed in this workspace" >&2; exit 127; }
            _tmp="${'$'}{TMPDIR:-/tmp}"
            _out=${'$'}(mktemp "${'$'}{_tmp%/}/rikkahub-code.XXXXXX") || exit 1
            trap 'rm -f "${'$'}_out"' EXIT
            exec 3>&1 4<&0
            RIKKAHUB_CODE_OUT="${'$'}_out" python3 -u -c ${PYTHON_BOOTSTRAP.shellSingleQuote()} 0</dev/null 1>"${'$'}_out"
        """.trimIndent()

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
import ast, concurrent.futures, json, os, sys, threading, traceback

PREFIX = "$RPC_FRAME_PREFIX"
_rpc_out = os.fdopen(3, "w", encoding="utf-8", buffering=1)
_rpc_in = os.fdopen(4, "r", encoding="utf-8", buffering=1)
_out_file = os.environ.get("RIKKAHUB_CODE_OUT", "")

class ToolError(RuntimeError):
    pass

_write_lock = threading.Lock()
_state_lock = threading.Lock()
_next_id = 1
_pending = {}
_closed = False

def _send(obj):
    line = PREFIX + json.dumps(obj, ensure_ascii=False) + "\n"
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
            leftover = list(_pending.values())
            _pending.clear()
        for slot in leftover:
            slot[1] = {"ok": False, "error": "Host RPC channel closed"}
            slot[0].set()

def call_tool(name, args=None):
    global _next_id
    if args is None:
        args = {}
    if not isinstance(args, dict):
        raise TypeError("call_tool args must be a dict")
    ev = threading.Event()
    slot = [ev, None]
    with _state_lock:
        if _closed:
            raise ToolError("Host RPC channel closed")
        req_id = _next_id
        _next_id += 1
        _pending[req_id] = slot
    _send({"type": "call", "id": req_id, "name": str(name), "args": args})
    ev.wait()
    resp = slot[1] or {"ok": False, "error": "No response from host"}
    if not resp.get("ok"):
        raise ToolError(resp.get("error") or "Tool call failed")
    if "json" in resp:
        return resp["json"]
    return resp.get("text", "")

def call_tools_parallel(calls, max_workers=8):
    items = list(calls)
    if not items:
        return []
    def _run(item):
        if isinstance(item, dict):
            return call_tool(item["name"], item.get("args") or item.get("arguments") or {})
        name, args = item
        return call_tool(name, args)
    workers = max(1, min(int(max_workers), len(items), 16))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        return list(ex.map(_run, items))

class _McpServerProxy:
    def __init__(self, server):
        self._server = server
    def __getattr__(self, tool_name):
        def _invoke(_args=None, **kwargs):
            payload = dict(_args) if isinstance(_args, dict) else {}
            payload.update(kwargs)
            return call_tool(f"mcp__{self._server}__{tool_name}", payload)
        return _invoke

class _McpRootProxy:
    def __getattr__(self, server):
        return _McpServerProxy(server)

class _ToolsProxy:
    def __getattr__(self, tool_name):
        def _invoke(_args=None, **kwargs):
            payload = dict(_args) if isinstance(_args, dict) else {}
            payload.update(kwargs)
            return call_tool(tool_name, payload)
        return _invoke

def _serialize_result(value):
    if value is None:
        return None
    try:
        encoded = json.dumps(value, ensure_ascii=False)
        if len(encoded) > 65536:
            return encoded[:65536] + "... [result truncated]"
        return json.loads(encoded)
    except Exception:
        s = repr(value)
        return s[:65536] + ("... [result truncated]" if len(s) > 65536 else "")

def _read_stdout(limit):
    sys.stdout.flush()
    if not _out_file or not os.path.exists(_out_file):
        return ""
    with open(_out_file, "r", encoding="utf-8", errors="replace") as f:
        data = f.read(limit + 1)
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
    "mcp": _McpRootProxy(),
    "tools": _ToolsProxy(),
    "ToolError": ToolError,
}

try:
    tree = ast.parse(code, "<code_mode>", "exec")
    last_expr = None
    if tree.body and isinstance(tree.body[-1], ast.Expr):
        last_expr = ast.Expression(tree.body.pop().value)
    exec(compile(tree, "<code_mode>", "exec"), env)
    ret = eval(compile(last_expr, "<code_mode>", "eval"), env) if last_expr is not None else env.get("result", None)
    _send({
        "type": "done",
        "ok": True,
        "stdout": _read_stdout(max_stdout),
        "result": _serialize_result(ret),
    })
except BaseException:
    _send({
        "type": "done",
        "ok": False,
        "stdout": _read_stdout(max_stdout),
        "error": traceback.format_exc(),
    })
"""

    private const val NODE_BOOTSTRAP = """
const fs = require("fs");
const readline = require("readline");

const PREFIX = "$RPC_FRAME_PREFIX";
const outFile = process.env.RIKKAHUB_CODE_OUT || "";

class ToolError extends Error {
  constructor(message) {
    super(message);
    this.name = "ToolError";
  }
}

function sendFrame(obj) {
  fs.writeSync(3, PREFIX + JSON.stringify(obj) + "\n", "utf8");
}

function readStdout(limit) {
  if (!outFile || !fs.existsSync(outFile)) return "";
  const buf = fs.readFileSync(outFile, "utf8");
  return buf.length > limit ? buf.slice(0, limit) + "\n[stdout truncated]" : buf;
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

rl.on("close", () => {
  for (const [, p] of pending) {
    p.reject(new ToolError("Host RPC channel closed"));
  }
  pending.clear();
});

const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;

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
      const fn = new AsyncFunction("callTool", "call_tool", "mcp", "tools", "ToolError", msg.code || "");
      const ret = await fn(callTool, callTool, mcp, tools, ToolError);
      await new Promise((r) => process.stdout.write("", r));
      sendFrame({
        type: "done",
        ok: true,
        stdout: readStdout(maxStdout),
        result: serializeResult(ret),
      });
    } catch (err) {
      await new Promise((r) => process.stdout.write("", r));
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
      p.reject(new ToolError(msg.error || "Tool call failed"));
    } else if (Object.prototype.hasOwnProperty.call(msg, "json")) {
      p.resolve(msg.json);
    } else {
      p.resolve(msg.text || "");
    }
  }
});
"""
}
