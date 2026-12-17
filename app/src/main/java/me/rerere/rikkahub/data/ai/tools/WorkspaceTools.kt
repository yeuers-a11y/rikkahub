package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import androidx.core.net.toUri
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid

private const val TAG = "WorkspaceTools"
private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val MAX_SEND_FILE_BYTES = 100L * 1024 * 1024

const val WORKSPACE_SEND_FILE_TOOL_NAME = "workspace_send_file"

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to false,
    WORKSPACE_SEND_FILE_TOOL_NAME to false,
)

/** 直接写文件的工具, 只在支持 [WorkspaceCapabilities.fileWriteTools] 的工作区提供 */
val WorkspaceFileWriteToolNames: Set<String> = setOf("workspace_write_file", "workspace_edit_file")

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val layout = workspaceRepository.layout(workspaceId) ?: return emptyList()
    val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)

    val shellCwd = cwd?.let(layout::relativeToWorkspace)
    // 后台命令按会话归属, 没有会话时不提供
    val background = backgroundShellManager
        ?.takeIf { workspace.capabilities().backgroundShell }
        ?.let { manager ->
            conversationId?.let { BackgroundShell(manager, it, remote = !workspace.capabilities().localFiles) }
        }

    return buildList {
        add(createReadFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        if (workspace.capabilities().fileWriteTools) {
            add(createWriteFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
            add(createEditFileTool(workspaceId, layout, ::needsApproval, workspaceRepository))
        }
        add(createShellTool(workspaceId, layout, ::needsApproval, workspaceRepository, shellCwd, background))
        add(createSendFileTool(workspaceId, layout, ::needsApproval, workspaceRepository, shellCwd))
        if (background != null) {
            add(createShellOutputTool(background))
            add(createShellKillTool(background))
        }
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_file",
    // 只读，同一批里可以和其他只读调用并发执行
    concurrencySafe = { true },
    description = """
        Read a UTF-8 text or image file by absolute Rootfs path.
        Images: png/jpg/jpeg/gif/webp/bmp/svg/heic/heif/avif/ico.
        Large text files return one page with line numbers and `nextOffset`; read more with `offset`/`limit`.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("description", "1-based start line")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max lines to read")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval("workspace_read_file") },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        // 不在这里再套重试：SSH 工作区的连接池断线会重连重试，建连本身也有退避重试，
        // 外面再叠一层最坏要建十几次连接；本地工作区读文件失败重试也没有意义
        if (path.isImagePath()) {
            workspaceRepository.readImageInRootfs(workspaceId, path)
        } else {
            val params = it.jsonObject
            val page = paginateFileText(
                text = workspaceRepository.readTextInRootfs(workspaceId, path),
                offset = params.int("offset"),
                limit = params.int("limit"),
            )
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("path", path)
                        put("text", page.text)
                        if (!page.wholeFile) {
                            put("startLine", page.startLine)
                            put("endLine", page.endLine)
                            put("totalLines", page.totalLines)
                            page.nextOffset?.let { next -> put("nextOffset", next) }
                        }
                    }.toString()
                )
            )
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write a UTF-8 text file at an absolute Rootfs path.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 content")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { needsApproval("workspace_write_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("text is required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = workspaceRepository.writeAbsoluteText(workspaceId, path, text, overwrite)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Edit a UTF-8 file at an absolute Rootfs path via `old_text`/`new_text`.
        `old_text` must match once unless `replace_all=true`; falls back to whitespace-tolerant line matching.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Text to replace")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    needsApproval = { needsApproval("workspace_edit_file") || it.pathOutsideWritableRoots(layout, "path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val oldText = params.string("old_text") ?: error("old_text is required")
        val newText = params.string("new_text") ?: error("new_text is required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "old_text must not be empty" }

        val original = workspaceRepository.readTextInRootfs(workspaceId, path)
        // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
        val result = try {
            replaceText(original, oldText, newText, replaceAll)
        } catch (e: IllegalArgumentException) {
            error("${e.message} (path: $path)")
        }
        val entry = workspaceRepository.writeAbsoluteText(workspaceId, path, result.updated, overwrite = true)
        val diff = generateUnifiedDiff(original, result.updated, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private class BackgroundShell(val manager: BackgroundShellManager, val conversationId: Uuid, val remote: Boolean)

private fun createShellTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    background: BackgroundShell? = null,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append(
            "Run a shell command in Rootfs; "
        )
        append("`cwd` is relative to the workspace files root and defaults to conversation cwd. ")
        if (background != null) {
            append(
                "Prefer `run_in_background` (not `&`) for long-running servers/watchers/builds. "
            )
        }
        append("Requires Rootfs.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Short UI description (5-10 words, user's language)."
                    )
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Relative to workspace files root; defaults to conversation cwd."
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        buildString {
                            append("Timeout seconds; default 30, max $SHELL_TIMEOUT_MAX_SECONDS.")
                            if (background != null) append(" Ignored when run in background.")
                        }
                    )
                })
                if (background != null) {
                    put("run_in_background", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Run in background; returns task id and notifies exit code + tail output. " +
                                "Check/stop with workspace_shell_output/kill. Default false."
                        )
                    })
                }
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval("workspace_shell") },
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val cwd = layout.relativeToWorkspace(params.string("cwd") ?: defaultCwd.orEmpty())
        val runInBackground = params.string("run_in_background")?.toBooleanStrictOrNull() ?: false
        val output = if (runInBackground && background != null) {
            background.manager.start(background.conversationId, workspaceId, command, cwd).toJson()
        } else {
            val timeoutMillis = params.int("timeout")?.toLong()
                ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
                ?.times(1_000L)
                ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
            formatShellCommandResult(workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis))
        }
        listOf(UIMessagePart.Text(output.toString()))
    },
)

internal fun formatShellCommandResult(result: WorkspaceCommandResult) = buildJsonObject {
    put("exitCode", result.exitCode)
    if (result.stdout.isNotEmpty()) put("stdout", result.stdout)
    if (result.stderr.isNotEmpty()) put("stderr", result.stderr)
    if (result.timedOut) put("timedOut", true)
    if (result.truncated) put("truncated", true)
}

private fun createShellOutputTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_output",
    description = """
        Read new output since last read plus status/exit code of a background workspace_shell task
        (e.g. to confirm a server started).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
                put("wait", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Seconds to wait; default 0, max $SHELL_TIMEOUT_MAX_SECONDS."
                    )
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val params = it.jsonObject
        val taskId = params.string("task_id") ?: error("task_id is required")
        val waitMillis = (params.int("wait")?.toLong() ?: 0L)
            .coerceIn(0L, SHELL_TIMEOUT_MAX_SECONDS) * 1_000L
        val result = background.manager.readOutput(background.conversationId, taskId, waitMillis)
        listOf(
            UIMessagePart.Text(
                result.task.toJson {
                    put("output", result.output)
                    if (result.skippedBytes > 0) {
                        put("skippedBytes", result.skippedBytes)
                        put("note", "Earlier output omitted; read the full log at ${result.task.logPath}.")
                    }
                }.toString()
            )
        )
    },
)

private fun createShellKillTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_kill",
    description = "Stop a background workspace_shell task and its children.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val taskId = it.jsonObject.string("task_id") ?: error("task_id is required")
        val task = background.manager.kill(background.conversationId, taskId)
        listOf(UIMessagePart.Text(task.toJson().toString()))
    },
)

private fun BackgroundShellTask.toJson(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("taskId", id)
    put("status", status.name.lowercase())
    exitCode?.let { put("exitCode", it) }
    put("logPath", logPath)
    extra()
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

// 模型有时把数字写成字符串或小数，都按整数理解
private fun kotlinx.serialization.json.JsonObject.int(name: String): Int? =
    string(name)?.trim()?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }

internal suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String = readRootfsBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

/**
 * 按环境内绝对路径读入内存。路径映射交给工作区后端, 本地工作区由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
): ByteArrayOutputStream {
    val size = absoluteFileSize(workspaceId, path)
    require(size <= MAX_READ_FILE_BYTES) {
        "File too large: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use head/tail/grep."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportAbsoluteFile(workspaceId, path, it) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path).toByteArray()

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image read")
            }.toString()
        ),
    )
}

private fun createSendFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
) = Tool(
    name = WORKSPACE_SEND_FILE_TOOL_NAME,
    description = """
        Deliver a workspace file to the user in chat (open/preview/save/share).
        Always use for user-facing files; users cannot access workspace paths directly.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("filename", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional display name (e.g. 'report.xlsx'); defaults to basename."
                    )
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval(WORKSPACE_SEND_FILE_TOOL_NAME) },
    execute = {
        val params = it.jsonObject
        val rawPath = params.string("path") ?: error("path is required")
        val path = resolveWorkspaceFilePath(rawPath, layout, defaultCwd)
        val fileName = sanitizeDeliveredFileName(params.string("filename"), path)
        val filesManager = getKoin().get<FilesManager>()
        val entity = withRetry(
            policy = RetryPolicy.TOOL,
            onRetry = { attempt ->
                Log.w(
                    TAG,
                    "workspace_send_file($path) failed, retrying (${attempt.retry}/${attempt.maxRetries})",
                    attempt.cause
                )
            },
        ) {
            val size = workspaceRepository.absoluteFileSize(workspaceId, path)
            require(size <= MAX_SEND_FILE_BYTES) {
                "File too large: $path (${size / 1024 / 1024}MB, max ${MAX_SEND_FILE_BYTES / 1024 / 1024}MB)."
            }
            filesManager.saveManagedByWriter(
                folder = FileFolders.UPLOAD,
                displayName = fileName,
            ) { output ->
                workspaceRepository.exportAbsoluteFile(workspaceId, path, output)
            }
        }
        val savedUri = filesManager.getFile(entity).toUri().toString()
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("path", path)
                    val baseName = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
                    if (entity.displayName != baseName) put("fileName", entity.displayName)
                    put("mimeType", entity.mimeType)
                    put("sizeBytes", entity.sizeBytes)
                    put("message", "Delivered in chat; user can open/save/share.")
                }.toString()
            ),
            UIMessagePart.Document(
                url = savedUri,
                fileName = entity.displayName,
                mime = entity.mimeType,
            ),
        )
    },
)

internal fun resolveWorkspaceFilePath(
    rawPath: String,
    layout: WorkspaceLayout,
    defaultCwd: String? = null,
): String {
    val trimmed = rawPath.replace('\\', '/').trim()
    require(trimmed.isNotBlank()) { "path is required" }
    require(!trimmed.contains('\u0000')) { "path contains invalid character" }
    if (trimmed.startsWith("/")) return trimmed
    val cleanedRelative = trimmed.removePrefix("./").trimStart('/')
    val base = defaultCwd?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
    val combined = if (base != null) "$base/$cleanedRelative" else cleanedRelative
    return layout.absolutePath(WorkspaceStorageArea.FILES, combined)
}

internal fun sanitizeDeliveredFileName(rawFilename: String?, resolvedPath: String): String {
    val candidate = rawFilename?.trim()?.takeIf { it.isNotEmpty() }
        ?: resolvedPath.substringAfterLast('/')
    val cleaned = candidate
        .replace('\\', '/')
        .substringAfterLast('/')
        .filterNot { it.isISOControl() }
        .trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned
}

internal fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
    require(path.isNotBlank()) { "$name is required" }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    return path
}

// 免强制审批的可写安全区由工作区后端给出, 本地为工作区文件目录、临时目录和技能目录
internal fun kotlinx.serialization.json.JsonElement.pathOutsideWritableRoots(
    layout: WorkspaceLayout,
    name: String,
): Boolean =
    runCatching {
        !layout.isWritable(jsonObject.absolutePath(name))
    }.getOrDefault(true)

private fun JsonObjectBuilder.putPathProperty(required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute Rootfs path."
            } else {
                "Optional absolute Rootfs path."
            }
        )
    })
}

internal fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    val baseName = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
    if (name != baseName) put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
