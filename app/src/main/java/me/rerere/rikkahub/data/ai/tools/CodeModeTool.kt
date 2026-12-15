package me.rerere.rikkahub.data.ai.tools

import androidx.core.net.toUri
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.WorkspaceRuntimeCapabilities
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceStorageArea
import kotlin.uuid.Uuid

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
    conversationId: Uuid,
    layout: WorkspaceLayout,
    defaultCwd: String?,
    needsShellApproval: () -> Boolean,
    workspaceRepository: WorkspaceRepository,
    callableTools: Map<String, Tool>,
    catalogState: SharedToolCatalogState? = null,
    runtimeCapabilities: WorkspaceRuntimeCapabilities? = null,
    sessionManager: CodeModeSessionManager? = null,
    filesManager: FilesManager? = null,
    approvalCoordinator: CodeModeApprovalCoordinator? = CodeModeApprovalCoordinator.global,
    writeLargePayload: (suspend (rawText: String) -> String?)? = null,
    compactOutputField: (suspend (fieldName: String, rawText: String) -> String)? = null,
): Tool {
    val builtinCallableNames = callableTools.keys
        .filterNot { it.startsWith("mcp__") }
        .sorted()
    val hasMcpTools = callableTools.keys.any { it.startsWith("mcp__") }
    val defaultLanguage = if (runtimeCapabilities?.hasPython3 == false && runtimeCapabilities.hasNode) {
        CodeModeLanguage.JAVASCRIPT
    } else {
        CodeModeLanguage.PYTHON
    }

    val staticPrompt = buildCodeModeStaticSystemPrompt(
        builtinCallableNames = builtinCallableNames,
        hasMcpTools = hasMcpTools,
        statefulEnabled = sessionManager != null,
        liveApprovalEnabled = approvalCoordinator != null,
        emitEnabled = filesManager != null,
    )
    val environmentPrompt = buildCodeModeEnvironmentPrompt(
        workspaceDir = layout.workspaceDir,
        runtimeCapabilities = runtimeCapabilities,
    )

    return Tool(
        name = CODE_EXECUTE_TOOL_NAME,
        // 工具定义不嵌入 workspaceDir / defaultLanguage / defaultCwd，保证跨工作区和切换目录时顶层 tools 缓存不失效
        description = """
            Execute Python 3 or Node.js code in the workspace (persistent stateful REPL by default) with programmatic access to enabled MCP and built-in tools, in-code tool introspection, live progress, native image/file delivery, and staged batch approvals.
            Ideal for multi-step tool orchestration, loops, batch/parallel calls, exploratory data analysis, filtering/aggregating large responses without polluting chat context, and combining tool outputs with workspace files.
        """.trimIndent().replace("\n", " "),
        systemPrompt = { _, _ -> staticPrompt },
        dynamicSystemPrompt = { _, _ -> environmentPrompt },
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
                            add(JsonPrimitive("python"))
                            add(JsonPrimitive("javascript"))
                        })
                        put(
                            "description",
                            "Script runtime language: 'python' (uses python3) or 'javascript' (uses node). Omit to use the workspace default runtime."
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
                            "Working directory relative to the workspace files root. Defaults to the conversation's current working directory."
                        )
                    })
                    put("timeout", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Execution timeout in seconds (paused automatically while waiting for user approval). Defaults to $CODE_MODE_DEFAULT_TIMEOUT_SECONDS, max $CODE_MODE_MAX_TIMEOUT_SECONDS."
                        )
                    })
                    put("stateful", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Reuse a persistent REPL worker for this conversation so variables and imports stay in memory across calls. Defaults to true."
                        )
                    })
                    put("reset", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Set true to terminate and restart the persistent REPL worker with a clean memory state."
                        )
                    })
                },
                required = listOf("code"),
            )
        },
        needsApproval = { needsShellApproval() },
        execute = { input ->
            val params = coerceArgumentsObject(input)
            val code = (params["code"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: error("code is required")
            val rawLang = (params["language"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val language = if (rawLang != null) CodeModeLanguage.parse(rawLang) else defaultLanguage
            val cwd = layout.relativeToWorkspace(
                (params["cwd"] as? JsonPrimitive)?.contentOrNull ?: defaultCwd.orEmpty()
            )
            val timeoutSeconds = (params["timeout"] as? JsonPrimitive)?.let { p ->
                p.intOrNull?.toLong() ?: p.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
            }?.coerceIn(1L, CODE_MODE_MAX_TIMEOUT_SECONDS)
                ?: CODE_MODE_DEFAULT_TIMEOUT_SECONDS
            val stateful = (params["stateful"] as? JsonPrimitive)?.booleanOrNull ?: true
            val reset = (params["reset"] as? JsonPrimitive)?.booleanOrNull ?: false

            val emitHandler: (suspend (String, String, String?) -> CodeModeEmitOutcome)? = filesManager?.let { fm ->
                { kind, resolvedPath, _ ->
                    // 本地工作区额外校验规范路径，拦截指向工作区外的符号链接逃逸
                    val hostRoot = workspaceRepository.resolveFile(workspaceId, WorkspaceStorageArea.FILES, "")
                    val hostFile = workspaceRepository.resolveAbsoluteFile(workspaceId, resolvedPath)
                    if (hostRoot != null && hostFile != null) {
                        val rootCanonical = hostRoot.canonicalFile.path.trimEnd('/')
                        val fileCanonical = hostFile.canonicalFile.path
                        if (fileCanonical != rootCanonical && !fileCanonical.startsWith("$rootCanonical/")) {
                            throw SecurityException("Symlink target escapes workspace directory and is blocked.")
                        }
                    }

                    val size = workspaceRepository.absoluteFileSize(workspaceId, resolvedPath)
                    val maxBytes = if (kind == "image") MAX_EMIT_IMAGE_BYTES else MAX_EMIT_FILE_BYTES
                    require(size > 0L) { "File '$resolvedPath' is empty." }
                    require(size <= maxBytes) {
                        "File '$resolvedPath' (${size / 1024 / 1024}MB) exceeds max ${kind} emit limit (${maxBytes / 1024 / 1024}MB)."
                    }

                    val fileName = sanitizeDeliveredFileName(null, resolvedPath)
                    val entity = fm.saveManagedByWriter(
                        folder = FileFolders.UPLOAD,
                        displayName = fileName,
                    ) { output ->
                        workspaceRepository.exportAbsoluteFile(workspaceId, resolvedPath, output)
                    }
                    val savedUri = fm.getFile(entity).toUri().toString()
                    val part = if (kind == "image") {
                        UIMessagePart.Image(url = savedUri)
                    } else {
                        UIMessagePart.Document(
                            url = savedUri,
                            fileName = entity.displayName,
                            mime = entity.mimeType,
                        )
                    }
                    CodeModeEmitOutcome(
                        part = part,
                        fileName = entity.displayName,
                        mimeType = entity.mimeType,
                        sizeBytes = entity.sizeBytes,
                    )
                }
            }

            val approvalHandler: (suspend (String, kotlinx.serialization.json.JsonObject) -> CodeModeApprovalDecision)? =
                approvalCoordinator?.let { coordinator ->
                    { targetTool, targetArgs ->
                        coordinator.requestApproval(
                            conversationId = conversationId,
                            toolName = targetTool,
                            arguments = targetArgs,
                        )
                    }
                }

            try {
                val result = if (sessionManager != null) {
                    sessionManager.execute(
                        key = CodeModeSessionKey(
                            conversationId = conversationId,
                            workspaceId = workspaceId,
                            language = language,
                            cwd = cwd,
                        ),
                        code = code,
                        timeoutMillis = timeoutSeconds * 1_000L,
                        allowedTools = callableTools,
                        stateful = stateful,
                        reset = reset,
                        workspaceDir = layout.workspaceDir,
                        catalogState = catalogState,
                        onLiveState = { live -> CodeModeLiveStateRegistry.update(live) },
                        onEmit = emitHandler,
                        requestApproval = approvalHandler,
                        writeLargePayload = writeLargePayload,
                        startProcess = { command, processCwd ->
                            workspaceRepository.startProcess(workspaceId, command, processCwd)
                        },
                    )
                } else {
                    CodeModeBridge.execute(
                        code = code,
                        language = language,
                        cwd = cwd,
                        timeoutMillis = timeoutSeconds * 1_000L,
                        allowedTools = callableTools,
                        workspaceDir = layout.workspaceDir,
                        catalogState = catalogState,
                        conversationId = conversationId,
                        onLiveState = { live -> CodeModeLiveStateRegistry.update(live) },
                        onEmit = emitHandler,
                        requestApproval = approvalHandler,
                        writeLargePayload = writeLargePayload,
                        startProcess = { command, processCwd ->
                            workspaceRepository.startProcess(workspaceId, command, processCwd)
                        },
                    )
                }
                if (result.ok && "pip_install" in code) {
                    workspaceRepository.invalidateRuntimeCapabilities(workspaceId)
                }
                val finalResult = if (compactOutputField != null) {
                    result.compactOversizedFields(compactTextField = compactOutputField)
                } else {
                    result
                }
                finalResult.toMessageParts()
            } finally {
                CodeModeLiveStateRegistry.clear(conversationId)
            }
        },
    )
}

/**
 * 代码模式的跨会话静态提示词（不含 workspaceDir、运行时版本或已装包），放在系统提示词静态区。
 */
internal fun buildCodeModeStaticSystemPrompt(
    builtinCallableNames: List<String>,
    hasMcpTools: Boolean,
    statefulEnabled: Boolean = true,
    liveApprovalEnabled: Boolean = true,
    emitEnabled: Boolean = true,
): String = buildString {
    appendLine("**Code Mode (`$CODE_EXECUTE_TOOL_NAME`)**")
    appendLine(
        "You can run Python 3 or Node.js scripts inside the workspace to orchestrate tools in code instead of making many sequential tool calls."
    )
    appendLine(
        "Use `$CODE_EXECUTE_TOOL_NAME` when a task needs loops, branching, batch/parallel calls, filtering large outputs, data analysis/charting, or reading/writing workspace files alongside tool calls."
    )
    appendLine("Pre-injected SDK & call semantics:")
    appendLine(
        "- Python (ALL calls are **synchronous** — do NOT use `await`; top-level `await` is not supported):"
    )
    appendLine(
        "  - `call_tool(name, args_dict=None, _timeout=None, _retries=0, **kwargs)` -> sync, returns parsed `dict`/`list` (JSON) or `str` (`_retries` 0..2 applies exponential backoff ONLY to strictly read-only tools)."
    )
    appendLine(
        "  - `call_tools_parallel(calls, max_workers=8, return_errors=False)` -> sync bounded thread pool (max 16), returns `list` in input order; each item is `(name, args_dict)` or `{\"name\": ..., \"args\": ...}`."
    )
    appendLine(
        "  - `mcp.<server>.<tool>(...)` / `tools.<name>(...)` -> sync; also supports `.schema()` for instant in-code schema lookup."
    )
    appendLine(
        "  - In-code read-only introspection (0 tool-call quota): `search_tools(query=..., names=..., servers=..., read_only=False, detail=\"compact\")`, `describe_tool(name, include_dependencies=True)`, `list_tools(server=None, read_only=False)`."
    )
    appendLine(
        "  - Live UX & delivery: `progress(message, current=None, total=None)` streams status to the user" +
            if (emitEnabled) {
                "; `show_image(path, caption=None)` and `emit_file(path, caption=None)` deliver workspace charts/files directly in chat in one step."
            } else {
                "."
            }
    )
    appendLine(
        "  - `load_artifact(url_or_response, headers=None, timeout=30, as_text=False)` -> sync HTTP fetch + auto JSON parse."
    )
    appendLine(
        "  - `pip_install(*packages, upgrade=False)` -> sync atomic install into workspace-isolated `.py_packages`."
    )
    appendLine("  - Print concise output or end with a final expression.")
    appendLine(
        "- JavaScript / Node.js (ALL calls are **async** — top-level `await` IS supported): `await callTool(name, argsObj, { timeoutMs, retries })`, `await callToolsParallel(calls, { concurrency: 8, returnErrors: false })`, `await mcp.<server>.<tool>(argsObj)` (with `.schema()`), `await tools.<name>(argsObj)`, `await searchTools(...)`, `await describeTool(...)`, `progress(msg, cur, tot)`" +
            (if (emitEnabled) ", `await showImage(path, caption)`, `await emitFile(path, caption)`" else "") +
            ", `await stageAction(name, args, summary)`, `await loadArtifact(...)`. Use `return` for the final value."
    )
    appendLine(
        "- Errors & return shapes: JSON tool responses are parsed into native dicts/lists (Python) or objects/arrays (JS). ALL tool failures raise `ToolError` with `.code`, `.message`, `.hint`, `.data`, `.tool`."
    )
    if (statefulEnabled) {
        appendLine(
            "- Persistent REPL state: by default (`stateful=true`), Python variables/imports/DataFrames (and JS `state.<key>` / `globalThis`) persist across calls in the same conversation & cwd, and each result includes a `variables` summary. Pass `reset=true` to start clean; if a previous run timed out or was cancelled, the worker restarts cleanly and sets `sessionReset=true`."
        )
    }
    if (liveApprovalEnabled) {
        appendLine(
            "- Approval-gated write tools: calling a `needsApproval` tool inside code mode pauses execution (without consuming timeout budget) and prompts the user in real time (allow once / allow for script / deny). For batch write proposals (e.g. creating multiple vouchers/records after analysis), prefer `stage_action(name, args, summary)` / `await stageAction(...)` — it validates arguments immediately without blocking and presents a 1-click batch confirmation card to the user."
        )
    } else {
        appendLine(
            "- Tools requiring user approval cannot run unattended inside `$CODE_EXECUTE_TOOL_NAME`; use `stage_action(name, args, summary)` to propose batch confirmations or invoke them via `$CALL_TOOL_NAME`."
        )
    }
    if (hasMcpTools) {
        appendLine(
            "- All enabled MCP tools are callable via `mcp.<server>.<tool>(...)` or `call_tool(\"mcp__<server>__<tool>\", ...)`."
        )
    }
    if (builtinCallableNames.isNotEmpty()) {
        appendLine(
            "- Non-interactive built-in tools pre-bound directly as top-level functions: ${builtinCallableNames.joinToString(", ")}."
        )
    }
}.trimEnd()

/**
 * 代码模式的工作区环境片段（工作区目录、默认运行时和探测到的 Python/Node 版本与已装包），
 * 放在系统提示词动态区，环境变化或换工作区时不影响静态前缀缓存。
 */
internal fun buildCodeModeEnvironmentPrompt(
    workspaceDir: String,
    runtimeCapabilities: WorkspaceRuntimeCapabilities? = null,
): String = buildString {
    val defaultLangText = if (runtimeCapabilities?.hasPython3 == false && runtimeCapabilities.hasNode) {
        "Node.js"
    } else {
        "Python 3"
    }
    appendLine("**Code Mode Environment**")
    appendLine("Workspace directory: `$workspaceDir`; default runtime when `language` is omitted: $defaultLangText.")
    if (runtimeCapabilities != null) {
        val runtimeLine = buildList {
            if (runtimeCapabilities.hasPython3) {
                val pyLabel = runtimeCapabilities.pythonVersion?.let { "Python $it" } ?: "Python 3"
                val pkgs = runtimeCapabilities.installedPyPackages.sorted()
                if (pkgs.isNotEmpty()) {
                    add("$pyLabel (pre-installed: ${pkgs.joinToString(", ")})")
                } else {
                    add(pyLabel)
                }
            } else {
                add("Python 3: unavailable")
            }
            if (runtimeCapabilities.hasNode) {
                add(runtimeCapabilities.nodeVersion?.let { "Node $it" } ?: "Node.js")
            } else {
                add("Node.js: unavailable")
            }
        }.joinToString("; ")
        append("Detected workspace runtimes: $runtimeLine.")
    }
}.trimEnd()

internal fun buildCodeModeSystemPrompt(
    workspaceDir: String,
    builtinCallableNames: List<String>,
    hasMcpTools: Boolean,
    runtimeCapabilities: WorkspaceRuntimeCapabilities? = null,
    statefulEnabled: Boolean = true,
    liveApprovalEnabled: Boolean = true,
    emitEnabled: Boolean = true,
): String = buildString {
    appendLine(
        buildCodeModeStaticSystemPrompt(
            builtinCallableNames = builtinCallableNames,
            hasMcpTools = hasMcpTools,
            statefulEnabled = statefulEnabled,
            liveApprovalEnabled = liveApprovalEnabled,
            emitEnabled = emitEnabled,
        )
    )
    appendLine()
    appendLine(buildCodeModeEnvironmentPrompt(workspaceDir = workspaceDir, runtimeCapabilities = runtimeCapabilities))
}
