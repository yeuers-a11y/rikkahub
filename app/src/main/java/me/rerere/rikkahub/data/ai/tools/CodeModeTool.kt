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
import me.rerere.ai.ui.CodeModeEmittedMediaMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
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
    approvalCoordinator: CodeModeApprovalCoordinator? = null,
    autoApproveTools: Boolean = true,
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
        liveApprovalEnabled = !autoApproveTools && approvalCoordinator != null,
        autoApproveTools = autoApproveTools,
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
            Run Python 3/Node.js in workspace (stateful REPL by default) to orchestrate tools,
            process/filter data, and deliver files; supports introspection, progress, and deliverables.
        """.trimIndent().replace("\n", " "),
        systemPrompt = { _, _ -> staticPrompt },
        dynamicSystemPrompt = { _, _ -> environmentPrompt },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("code", buildJsonObject {
                        put("type", "string")
                        put("description", "Code to execute")
                    })
                    put("language", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(JsonPrimitive("python"))
                            add(JsonPrimitive("javascript"))
                        })
                        put(
                            "description",
                            "python|javascript; default workspace runtime."
                        )
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "UI label (5-10 words, user's language)."
                        )
                    })
                    put("cwd", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Relative to workspace root; default conversation cwd."
                        )
                    })
                    put("timeout", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Seconds; default $CODE_MODE_DEFAULT_TIMEOUT_SECONDS, max $CODE_MODE_MAX_TIMEOUT_SECONDS (pauses for approval)."
                        )
                    })
                    put("stateful", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Persistent REPL; keeps vars/imports. Default true."
                        )
                    })
                    put("reset", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Clear persistent REPL state."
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
                { kind, resolvedPath, caption ->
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
                    val emittedMetadata = CodeModeEmittedMediaMetadata(
                        workspacePath = resolvedPath,
                        caption = caption,
                    ).toMetadata()
                    val part = if (kind == "image") {
                        UIMessagePart.Image(
                            url = savedUri,
                            metadata = emittedMetadata,
                        )
                    } else {
                        UIMessagePart.Document(
                            url = savedUri,
                            fileName = entity.displayName,
                            mime = entity.mimeType,
                            metadata = emittedMetadata,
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
                if (autoApproveTools) {
                    null
                } else {
                    approvalCoordinator?.let { coordinator ->
                        { targetTool, targetArgs ->
                            coordinator.requestApproval(
                                conversationId = conversationId,
                                toolName = targetTool,
                                arguments = targetArgs,
                            )
                        }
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
                        autoApproveTools = autoApproveTools,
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
                        autoApproveTools = autoApproveTools,
                        writeLargePayload = writeLargePayload,
                        startProcess = { command, processCwd ->
                            workspaceRepository.startProcess(workspaceId, command, processCwd)
                        },
                    )
                }
                // pip_install 可能已把包安装进 .py_packages，即便后续代码报错也需失效探测缓存
                if (language == CodeModeLanguage.PYTHON && "pip_install" in code) {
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
    liveApprovalEnabled: Boolean = false,
    autoApproveTools: Boolean = true,
    emitEnabled: Boolean = true,
): String = buildString {
    appendLine("**Code Mode (`$CODE_EXECUTE_TOOL_NAME`)**")
    appendLine("Pre-injected SDK & call semantics:")
    appendLine(
        "- Python (sync; no top-level `await`): `call_tool(name, args=None, _timeout=None, _retries=0, **kw)` " +
            "(0-2 read-only retries, backoff); " +
            "`call_tools_parallel(calls, max_workers=8, return_errors=False)` (<=16, ordered; tuple or `{name,args}`); " +
            "`mcp.<server>.<tool>()`/`tools.<name>()`/`.schema()`; " +
            "`search_tools`/`describe_tool(name, include_dependencies=True)`/`list_tools` (0 quota), " +
            "`progress(msg, current=None, total=None)`" +
            (if (emitEnabled) ", `show_image(path, caption=None)`, `emit_file(path, caption=None)`" else "") +
            ", `load_artifact(url_or_response, headers=None, timeout=30, as_text=False)`, " +
            "`pip_install(*pkgs, upgrade=False)`. Print concise output or end with an expression."
    )
    appendLine(
        "- JavaScript (async; top-level `await`): `callTool(name, args, {timeoutMs, retries})`; " +
            "`callToolsParallel(calls, {concurrency: 8, returnErrors: false})`; " +
            "`mcp.<server>.<tool>(args)`/`tools.<name>(args)`/`.schema()`; `searchTools`, `describeTool`, " +
            "`progress(msg, cur, tot)`" +
            (if (emitEnabled) ", `showImage(path, caption)`, `emitFile(path, caption)`" else "") +
            ", `stageAction(name, args, summary)`, `loadArtifact`; `return` final value."
    )
    appendLine(
        "- Tool JSON maps to native objects; failures raise `ToolError` (`.code/.message/.hint/.data/.tool`)."
    )
    if (statefulEnabled) {
        appendLine(
            "- REPL (`stateful=true`): vars/imports/DataFrames (JS `state.<key>`/`globalThis`) persist per conversation+cwd; " +
                "variable summaries: full on first run, then changed/removed entries only. " +
                "`reset=true` clears; timeout/cancel restarts (`sessionReset=true`)."
        )
    }
    when {
        autoApproveTools -> appendLine(
            "- Tools run directly without approval popups; use `stage_action(name, args, summary)` / " +
                "`await stageAction(...)` only when you want the user to review and batch-confirm writes."
        )
        liveApprovalEnabled -> appendLine(
            "- Gated writes pause timeout and ask live (once/script/deny). Batch writes: use " +
                "`stage_action(name, args, summary)` / `await stageAction(...)` (validated, one confirm)."
        )
        else -> appendLine(
            "- Gated tools cannot run unattended in `$CODE_EXECUTE_TOOL_NAME`; use `stage_action(...)` or `$CALL_TOOL_NAME`."
        )
    }
    if (hasMcpTools) {
        appendLine(
            "- MCP names: `mcp.<server>.<tool>` or `mcp__<server>__<tool>` via `call_tool`/`callTool`."
        )
    }
    if (builtinCallableNames.isNotEmpty()) {
        appendLine(
            "- Pre-bound built-in tools: ${builtinCallableNames.joinToString(", ")}."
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
    appendLine("Workspace: `$workspaceDir`; default language: $defaultLangText.")
    if (runtimeCapabilities != null) {
        val runtimeLine = buildList {
            if (runtimeCapabilities.hasPython3) {
                val pyLabel = runtimeCapabilities.pythonVersion?.let { "Python $it" } ?: "Python 3"
                val pkgs = runtimeCapabilities.installedPyPackages.sorted()
                if (pkgs.isNotEmpty()) {
                    add("$pyLabel (pkgs: ${pkgs.joinToString(", ")})")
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
        append("Runtimes: $runtimeLine.")
    }
}.trimEnd()

internal fun buildCodeModeSystemPrompt(
    workspaceDir: String,
    builtinCallableNames: List<String>,
    hasMcpTools: Boolean,
    runtimeCapabilities: WorkspaceRuntimeCapabilities? = null,
    statefulEnabled: Boolean = true,
    liveApprovalEnabled: Boolean = false,
    autoApproveTools: Boolean = true,
    emitEnabled: Boolean = true,
): String = buildString {
    appendLine(
        buildCodeModeStaticSystemPrompt(
            builtinCallableNames = builtinCallableNames,
            hasMcpTools = hasMcpTools,
            statefulEnabled = statefulEnabled,
            liveApprovalEnabled = liveApprovalEnabled,
            autoApproveTools = autoApproveTools,
            emitEnabled = emitEnabled,
        )
    )
    appendLine()
    appendLine(buildCodeModeEnvironmentPrompt(workspaceDir = workspaceDir, runtimeCapabilities = runtimeCapabilities))
}
