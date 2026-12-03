package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceLayout

const val CODE_EXECUTE_TOOL_NAME = "code_execute"

private const val CODE_MODE_DEFAULT_TIMEOUT_SECONDS = 60L
private const val CODE_MODE_MAX_TIMEOUT_SECONDS = 300L

/**
 * 强交互 UI 工具、递归 shell 工具与元工具本身不暴露给代码模式内部调用。
 * 其余 MCP 工具与非交互内置工具均可在脚本内编排（运行时仍受 `needsApproval` 审批红线约束）。
 */
internal val CODE_MODE_EXCLUDED_TOOLS: Set<String> = setOf(
    ASK_USER_TOOL_NAME,
    "chart_display",
    PHONE_USE_TOOL_NAME,
    "text_to_speech",
    "eval_javascript",
    "workspace_shell",
    "workspace_shell_output",
    "workspace_shell_kill",
    WORKSPACE_SEND_FILE_TOOL_NAME,
    SEARCH_TOOLS_NAME,
    CALL_TOOL_NAME,
    ANNOTATE_TOOL_NAME,
    CODE_EXECUTE_TOOL_NAME,
)

internal fun isCallableInCodeMode(tool: Tool): Boolean = tool.name !in CODE_MODE_EXCLUDED_TOOLS

internal fun createCodeModeTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    defaultCwd: String?,
    needsShellApproval: () -> Boolean,
    workspaceRepository: WorkspaceRepository,
    callableTools: Map<String, Tool>,
): Tool {
    val builtinCallableNames = callableTools.keys
        .filterNot { it.startsWith("mcp__") }
        .sorted()
    val hasMcpTools = callableTools.keys.any { it.startsWith("mcp__") }

    val prompt = buildCodeModeSystemPrompt(
        workspaceDir = layout.workspaceDir,
        builtinCallableNames = builtinCallableNames,
        hasMcpTools = hasMcpTools,
    )

    return Tool(
        name = CODE_EXECUTE_TOOL_NAME,
        description = """
            Execute Python 3 (default) or Node.js code in the workspace with programmatic access to enabled MCP and built-in tools.
            Ideal for multi-step tool orchestration, loops, parallel batch calls, filtering/aggregating large tool responses without polluting chat context,
            and combining tool outputs with workspace files (${layout.workspaceDir}).
        """.trimIndent().replace("\n", " "),
        systemPrompt = { _, _ -> prompt },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("code", buildJsonObject {
                        put("type", "string")
                        put("description", "Python 3 or JavaScript (Node.js) code to execute")
                    })
                    put("language", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive("python"))
                            add(kotlinx.serialization.json.JsonPrimitive("javascript"))
                        })
                        put(
                            "description",
                            "Script runtime language: 'python' (default, uses python3) or 'javascript' (uses node)"
                        )
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Clear, concise description of what this script does (5-10 words, in the user's language) shown in UI"
                        )
                    })
                    put("cwd", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            if (!defaultCwd.isNullOrBlank()) {
                                "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                            } else {
                                "Working directory relative to the workspace files root. Defaults to root."
                            }
                        )
                    })
                    put("timeout", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Execution timeout in seconds. Defaults to $CODE_MODE_DEFAULT_TIMEOUT_SECONDS, max $CODE_MODE_MAX_TIMEOUT_SECONDS."
                        )
                    })
                },
                required = listOf("code"),
            )
        },
        needsApproval = { needsShellApproval() },
        execute = { input ->
            val params = input.jsonObject
            val code = params["code"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: error("code is required")
            val language = CodeModeLanguage.parse(params["language"]?.jsonPrimitive?.contentOrNull)
            val cwd = layout.relativeToWorkspace(
                params["cwd"]?.jsonPrimitive?.contentOrNull ?: defaultCwd.orEmpty()
            )
            val timeoutSeconds = params["timeout"]?.jsonPrimitive?.intOrNull?.toLong()
                ?.coerceIn(1L, CODE_MODE_MAX_TIMEOUT_SECONDS)
                ?: CODE_MODE_DEFAULT_TIMEOUT_SECONDS

            val result = CodeModeBridge.execute(
                code = code,
                language = language,
                cwd = cwd,
                timeoutMillis = timeoutSeconds * 1_000L,
                allowedTools = callableTools,
                workspaceDir = layout.workspaceDir,
                startProcess = { command, processCwd ->
                    workspaceRepository.startProcess(workspaceId, command, processCwd)
                },
            )
            result.toMessageParts()
        },
    )
}

private fun buildCodeModeSystemPrompt(
    workspaceDir: String,
    builtinCallableNames: List<String>,
    hasMcpTools: Boolean,
): String = buildString {
    appendLine("**Code Mode (`$CODE_EXECUTE_TOOL_NAME`)**")
    appendLine(
        "You can run Python 3 (default) or Node.js scripts inside the workspace (`$workspaceDir`) to orchestrate tools in code instead of making many sequential tool calls."
    )
    appendLine(
        "Use `$CODE_EXECUTE_TOOL_NAME` when a task needs loops, branching, batch/parallel calls, filtering large outputs, or reading/writing workspace files alongside tool calls."
    )
    appendLine("Pre-injected SDK & call semantics:")
    appendLine(
        "- Python (ALL calls are **synchronous** — do NOT use `await`; top-level `await` is not supported):"
    )
    appendLine(
        "  - `call_tool(name, args_dict=None, **kwargs)` -> sync, returns parsed `dict`/`list` (JSON) or `str`."
    )
    appendLine(
        "  - `call_tools_parallel(calls, max_workers=8, return_errors=False)` -> sync (runs concurrently in threads), returns `list` in input order; each item is `(name, args_dict)` or `{\"name\": ..., \"args\": ...}`. When `return_errors=True`, every item is wrapped uniformly as `{\"ok\": True, \"result\": ...}` or `{\"ok\": False, \"error\": {\"code\", \"message\", ...}}`."
    )
    appendLine(
        "  - `mcp.<server>.<tool>(args_dict=None, **kwargs)` and `tools.<tool_name>(args_dict=None, **kwargs)` -> sync, accept dict or kwargs."
    )
    appendLine(
        "  - `load_artifact(url_or_response, headers=None, timeout=30, as_text=False)` -> sync; pass a truncated tool response (or `artifact` / `artifact.url`) to validate expiry, HTTP GET the full payload, and auto-parse JSON."
    )
    appendLine(
        "  - `pip_install(*packages, upgrade=False, extra_args=None)` -> sync; atomically installs missing Python packages into the workspace-isolated `.py_packages` directory (without cache or touching system Python / `~/.local`) and makes them immediately importable in the same and future runs (use a larger `timeout` such as 120–180s for heavy packages like `pandas`/`matplotlib`)."
    )
    appendLine("  - Print concise output or end with a final expression.")
    appendLine(
        "- JavaScript / Node.js (ALL calls are **async** — top-level `await` IS supported): `await callTool(name, argsObj)` (alias `call_tool`), `await Promise.all([...])`, `await mcp.<server>.<tool>(argsObj)`, `await tools.<toolName>(argsObj)`, `await loadArtifact(urlOrResponse, { headers, timeoutMs, asText })` (alias `load_artifact`). Use `return` for the final value."
    )
    appendLine(
        "- Errors & return shapes: JSON tool responses are parsed into native dicts/lists (Python) or objects/arrays (JS). ALL tool failures — including MCP `isError=true`, structured JSON error payloads (e.g. `{\"error\": {...}}`, `{\"caliber\": \"error\", ...}`), missing/invalid parameters, approval blocks, and transport errors — raise `ToolError` with `.code`, `.message`, `.hint`, `.data`, `.tool`, and `.to_dict()` (Python) / `.toJSON()` (JS)."
    )
    appendLine(
        "- Stateless execution & workspace access: each `$CODE_EXECUTE_TOOL_NAME` call runs in a fresh process (variables and imports are NOT preserved across calls), while the workspace filesystem (`$workspaceDir`) IS persistent and shared with `workspace_shell`. Combine multi-step pipelines in one script when possible, or persist intermediate data to `.code_mode_cache/` (e.g. JSON). Scripts have direct access to workspace files (`open`/`pathlib`/`fs`) and shell commands (`subprocess`/`child_process`); `workspace_shell` is intentionally not exposed as a tool inside code mode."
    )
    appendLine(
        "- Tools requiring user approval cannot be called inside `$CODE_EXECUTE_TOOL_NAME`; call them directly instead."
    )
    if (hasMcpTools) {
        appendLine(
            "- All enabled MCP tools (without approval requirements) are callable via `mcp.<server>.<tool>(...)` or `call_tool(\"mcp__<server>__<tool>\", ...)`."
        )
    }
    if (builtinCallableNames.isNotEmpty()) {
        appendLine(
            "- Non-interactive built-in tools pre-bound directly as top-level functions (also callable via `tools.<name>(...)` or `call_tool(\"<name>\", ...)`): ${builtinCallableNames.joinToString(", ")}."
        )
    }
}
