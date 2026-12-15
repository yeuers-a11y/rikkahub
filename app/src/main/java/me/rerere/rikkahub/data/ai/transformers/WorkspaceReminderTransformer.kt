package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import java.io.ByteArrayOutputStream
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * Workspace 系统提示注入转换器
 *
 * 当助手绑定了一个 shell 已就绪的 workspace 时, 在系统提示词中追加一段引导,
 * 让模型了解 workspace 环境与 workspace_* 工具的使用方式。
 * 提示中包含实际使用的 shell 与发行版, 避免模型默认按 bash / apt 来写命令。
 * 本地工作区同时读取 ~/.agents、/workspace 和会话当前目录中的 AGENTS.md 作为工作区指令。
 * 远程工作区不读取 AGENTS.md, shell 与发行版读到一次后缓存 (见 [RemoteEnvironmentCache]),
 * 连不上时只注入一段说明, 不阻塞对话。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
) : InputMessageTransformer {
    private val remoteEnvironments = RemoteEnvironmentCache()

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString() ?: return messages
        val workspace = workspaceRepository.getById(workspaceId) ?: return messages
        // 与 ChatToolFactory.createWorkspaceToolsIfReady 保持一致: 仅在 shell 就绪时注入
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return messages
        val layout = workspaceRepository.layout(workspaceId) ?: return messages

        val isSsh = workspace.isSsh()
        val staticGuide = buildWorkspaceStaticGuide(isSsh = isSsh)
        val dynamicPrompt = if (isSsh) {
            val environment = remoteEnvironments.get(workspaceId, workspace.sshConfig) {
                // shell 探测需要连接, 失败时不再读发行版, 以免再等一次超时
                RemoteEnvironment(shell = workspaceRepository.shell(workspaceId), distro = readDistroName(workspaceId))
            }
            val env = environment.getOrNull()
            if (env == null) {
                val err = environment.exceptionOrNull() ?: IllegalStateException("SSH workspace unreachable")
                Log.w("WorkspaceReminder", "Workspace unreachable: $workspaceId", err)
                return messages.withLayeredWorkspacePrompt(
                    staticGuide = staticGuide,
                    dynamicPrompt = buildUnreachablePrompt(workspace, layout, err),
                )
            }
            // 成功探测到的远程环境在缓存还热时冻结；名称和连接配置是用户主动改的，放进键里；cwd 留在冻结外，切换立刻生效
            val envKey = "workspace_ssh_env:$workspaceId:${workspace.name}:${workspace.sshConfig.hashCode()}"
            val baseDynamic = ctx.promptFreezer.freeze(envKey) {
                buildSshWorkspaceEnvPrompt(workspace, layout, env.shell, env.distro)
            }
            baseDynamic.withCwdLine(ctx.workspaceCwd)
        } else {
            // 每一步请求都会走到这里；环境元数据、AGENTS.md 和发行版在缓存还热时沿用上次读到的内容，
            // 模型在这一轮里改了 AGENTS.md 也不会让系统提示词中途变化；cwd 留在冻结外，切换立刻生效
            val cwdKey = ctx.workspaceCwd.orEmpty()
            // 名称和共享存储挂载是用户主动改的，放进键里，改了立刻告诉模型
            val envKey = "workspace_local_env:$workspaceId:${workspace.name}:${workspace.storageMounts}"
            val baseDynamic = ctx.promptFreezer.freeze(envKey) {
                buildLocalWorkspaceEnvPrompt(
                    workspace = workspace,
                    shell = workspaceRepository.shell(workspaceId),
                    distro = readDistroName(workspaceId),
                )
            }
            val agentsPrompt = ctx.promptFreezer.freeze("workspace_agents:$workspaceId:$cwdKey") {
                buildAgentsPrompt(workspaceId, ctx.workspaceCwd)
            }
            baseDynamic.withCwdLine(ctx.workspaceCwd) + agentsPrompt
        }
        return messages.withLayeredWorkspacePrompt(staticGuide = staticGuide, dynamicPrompt = dynamicPrompt)
    }

    /**
     * 把工作区静态工具规则追加到 system 消息的静态段（Part 0），
     * 把工作区环境（路径/发行版/AGENTS.md/cwd）放到动态段（Part 1，位于动态记忆之前），
     * 保证换工作区、切目录或更新记忆时静态前缀缓存仍可跨会话复用。
     */
    private fun List<UIMessage>.withLayeredWorkspacePrompt(
        staticGuide: String,
        dynamicPrompt: String,
    ): List<UIMessage> {
        val systemIndex = indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            toMutableList().apply {
                val system = this[systemIndex]
                val textParts = system.parts.filterIsInstance<UIMessagePart.Text>()
                val otherParts = system.parts.filter { it !is UIMessagePart.Text }
                val updatedParts = when {
                    textParts.isEmpty() -> listOf(UIMessagePart.Text(staticGuide), UIMessagePart.Text(dynamicPrompt))
                    textParts.size == 1 -> listOf(
                        textParts[0].copy(text = "${textParts[0].text}\n\n$staticGuide"),
                        UIMessagePart.Text(dynamicPrompt),
                    )
                    else -> buildList {
                        add(textParts[0].copy(text = "${textParts[0].text}\n\n$staticGuide"))
                        // 动态工作区环境放在第二段开头（位于记忆状态之前）
                        add(textParts[1].copy(text = "$dynamicPrompt\n\n${textParts[1].text}"))
                        addAll(textParts.drop(2))
                    }
                } + otherParts
                this[systemIndex] = system.copy(parts = updatedParts, isSynthetic = true)
            }
        } else {
            listOf(
                UIMessage(
                    id = kotlin.uuid.Uuid.NIL,
                    role = MessageRole.SYSTEM,
                    parts = listOf(UIMessagePart.Text(staticGuide), UIMessagePart.Text(dynamicPrompt)),
                    createdAt = SYNTHETIC_CREATED_AT,
                    isSynthetic = true,
                )
            ) + this
        }
    }

    private suspend fun buildAgentsPrompt(workspaceId: String, cwd: String?): String {
        // ProotShellRunner 将 HOME 固定为 /root；相对 PWD 按 /workspace 解析。
        val workingDirectory = Paths.get(WorkspaceManager.ROOTFS_WORKSPACE_DIR)
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        val paths = linkedSetOf(
            "${WorkspaceManager.ROOTFS_HOME_DIR}/.agents/AGENTS.md",
            "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/AGENTS.md",
            workingDirectory.resolve("AGENTS.md").toString(),
        )
        val instructions = paths.mapNotNull { path ->
            readRootfsText(workspaceId, path, MAX_AGENTS_BYTES)?.let { path to it }
        }
        if (instructions.isEmpty()) return ""
        return buildString {
            appendLine()
            appendLine()
            appendLine("<workspace_instructions>")
            appendLine("Follow the AGENTS.md instructions below.")
            instructions.forEach { (path, content) ->
                appendLine()
                appendLine("AGENTS.md source: $path")
                appendLine(content)
            }
            append("</workspace_instructions>")
        }
    }

    private suspend fun readDistroName(workspaceId: String): String? =
        OS_RELEASE_PATHS.firstNotNullOfOrNull { path ->
            readRootfsText(workspaceId, path, MAX_OS_RELEASE_BYTES)?.let(::parseOsReleaseName)
        }

    // 文件不存在、过大或不可读时返回 null, 不影响提示词的其余部分
    private suspend fun readRootfsText(workspaceId: String, path: String, maxBytes: Long): String? =
        try {
            val size = workspaceRepository.absoluteFileSize(workspaceId, path)
            require(size <= maxBytes) { "$path exceeds $maxBytes bytes" }
            val content = ByteArrayOutputStream().use { output ->
                workspaceRepository.exportAbsoluteFile(workspaceId, path, output)
                output.toString(Charsets.UTF_8.name())
            }
            content.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("WorkspaceReminder", "Skipping workspace file: $path", e)
            null
        }

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val MAX_OS_RELEASE_BYTES = 16L * 1024
        val OS_RELEASE_PATHS = listOf("/etc/os-release", "/usr/lib/os-release")
    }
}

/** 远程工作区提示词里描述的执行环境 */
internal data class RemoteEnvironment(val shell: String, val distro: String?)

/**
 * 按工作区缓存远程执行环境。
 *
 * 读一次要好几次网络往返, 而每一步请求都要构建提示词; 远程环境很少变化, 读到后就一直沿用, 直到连接配置改变。
 * 连不上的结果只保留 [failureTtlMillis]: 期间的后续步骤不必每步都等连接超时, 过期后再重新尝试。
 */
internal class RemoteEnvironmentCache(
    private val failureTtlMillis: Long = DEFAULT_FAILURE_TTL_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry(val config: String?, val result: Result<RemoteEnvironment>, val loadedAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    suspend fun get(
        workspaceId: String,
        config: String?,
        load: suspend () -> RemoteEnvironment,
    ): Result<RemoteEnvironment> {
        entries[workspaceId]
            ?.takeIf { it.config == config && (it.result.isSuccess || now() - it.loadedAt < failureTtlMillis) }
            ?.let { return it.result }
        val result = try {
            Result.success(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        entries[workspaceId] = Entry(config, result, now())
        return result
    }

    private companion object {
        const val DEFAULT_FAILURE_TTL_MS = 15_000L
    }
}

private const val MAX_DISTRO_NAME_LENGTH = 80

/** 从 os-release 内容中取发行版名称, 优先 PRETTY_NAME, 其次 NAME + VERSION_ID */
internal fun parseOsReleaseName(content: String): String? {
    val values = content.lineSequence()
        .map { it.trim() }
        .filter { !it.startsWith("#") && it.indexOf('=') > 0 }
        .associate { line ->
            line.substringBefore('=') to line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
        }
    val name = values["PRETTY_NAME"]?.takeIf { it.isNotBlank() }
        ?: listOfNotNull(values["NAME"], values["VERSION_ID"]).joinToString(" ")
    // 内容来自 Rootfs 内的文件, 拼进系统提示前去掉控制字符并限制长度
    return name.filterNot { it.isISOControl() }.trim().take(MAX_DISTRO_NAME_LENGTH).ifBlank { null }
}

private val SYNTHETIC_CREATED_AT = kotlinx.datetime.LocalDateTime(2000, 1, 1, 0, 0)

/** 跨工作区完全不变的工具使用规范，归入系统提示词静态段 */
internal fun buildWorkspaceStaticGuide(isSsh: Boolean): String = buildString {
    appendLine("<workspace_tools>")
    appendLine("- Available workspace tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine(
        "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files."
    )
    appendLine("  - `workspace_shell`: run shell commands (defaults to the workspace directory).")
    appendLine(
        "  - `workspace_shell_output` / `workspace_shell_kill`: read the output of, or stop, a command started with `run_in_background`."
    )
    appendLine(
        "  - `workspace_send_file`: deliver a file from the workspace directly to the user in chat so they can open, preview, save, or share it."
    )
    appendLine(
        "- The user cannot access workspace file paths directly. Whenever you create, generate, or export a file for the user (such as a document, spreadsheet, PDF, image, archive, or script), ALWAYS call `workspace_send_file` with its absolute path instead of only replying with the path."
    )
    if (isSsh) {
        appendLine(
            "- Start long-running commands such as dev servers, watchers or long builds with `run_in_background` instead of appending `&`. They keep running on the remote machine even if the connection drops or the app is closed. When a background command finishes you are notified with its exit code and the last lines of its output, so do not poll it; keep working on anything that does not depend on it, or end your reply if there is nothing else to do."
        )
    } else {
        appendLine(
            "- Start long-running commands such as dev servers, watchers or long builds with `run_in_background` instead of appending `&`: processes left running with `&` are killed when the shell call returns. When a background command finishes you are notified with its exit code and the last lines of its output, so do not poll it; keep working on anything that does not depend on it, or end your reply if there is nothing else to do."
        )
    }
    appendLine(
        "- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files."
    )
    if (!isSsh) {
        appendLine(
            "- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions."
        )
        appendLine(
            "- Built-in skills shipped with the app are mounted at `/builtin_skills/<skill-name>/` with the same layout. Treat `/builtin_skills` as READ-ONLY: you may read files and run scripts there, but never modify, overwrite, or delete anything. A skill in `/skills` with the same name overrides the built-in one."
        )
        appendLine(
            "- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy."
        )
    }
    append("</workspace_tools>")
}

private fun String.withCwdLine(cwd: String?): String {
    if (cwd.isNullOrBlank()) return this
    val closingTag = "</workspace>"
    val cwdLine = "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
    return if (endsWith(closingTag)) {
        removeSuffix(closingTag) + cwdLine + "\n" + closingTag
    } else {
        "$this\n$cwdLine"
    }
}

private fun buildLocalWorkspaceEnvPrompt(
    workspace: WorkspaceEntity,
    shell: String,
    distro: String?,
): String = buildString {
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent Linux workspace named \"${workspace.name}\", running in a sandboxed proot rootfs environment."
    )
    appendLine(
        "- The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`)."
    )
    if (distro != null) {
        appendLine(
            "- The Rootfs distribution is $distro. Use its native package manager when you need to install missing tools."
        )
    }
    appendLine(
        "- To install missing Python packages isolated to this workspace without touching system Python, run `PIP_BREAK_SYSTEM_PACKAGES=1 pip install --no-cache-dir --target /workspace/.py_packages <pkg>` in `workspace_shell`; `/workspace/.py_packages` is persisted and automatically appended to `PYTHONPATH` and `PATH`."
    )
    appendShellLine(shell)
    val storageMounts = workspace.storageMountList()
    if (storageMounts.isNotEmpty()) {
        appendLine(
            "- The user mounted these directories from the phone's shared storage at the same paths, so files there are the user's real files (also visible to other apps). Be careful when modifying or deleting anything there:"
        )
        storageMounts.forEach { mount ->
            appendLine("  - `${mount.path}`")
        }
        // 实测: 共享存储 (FUSE) 拒绝建软链接; PRoot 的 link2symlink 模拟硬链接时会先把原文件改名成 .l2s.*,
        // 建软链接失败后不回滚, 原文件名就消失了
        appendLine(
            "  These directories are on Android shared storage, which supports neither symbolic nor hard links. Never run `ln` there: a failed hard link renames the original file to a hidden `.l2s.*` file. Tools that create links (such as git, which hard-links object files, or package managers) can break there, so run them in `/workspace` and copy the results back."
        )
    }
    append("</workspace>")
}

private fun buildSshWorkspaceEnvPrompt(
    workspace: WorkspaceEntity,
    layout: WorkspaceLayout,
    shell: String,
    distro: String?,
): String = buildString {
    val sshSettings = workspace.sshSettings()
    val address = sshSettings?.let { "${it.username}@${it.host}" } ?: "the remote host"
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent remote workspace named \"${workspace.name}\" on a real machine, reached over SSH as `$address`."
    )
    appendLine(
        "- The workspace directory is `${layout.workspaceDir}`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute paths on the remote machine (for example `${layout.workspaceDir}/notes.md`)."
    )
    appendLine(
        "- This is not a sandbox: commands run with the SSH user's real permissions and can affect other data and services on the machine. Avoid destructive or system-wide changes unless the user asks for them."
    )
    if (distro != null) {
        appendLine("- The remote operating system is $distro.")
    }
    appendLine(
        "- To install missing Python packages isolated to this workspace without touching system Python or `~/.local`, run `PIP_BREAK_SYSTEM_PACKAGES=1 pip install --no-cache-dir --target ${layout.workspaceDir}/.py_packages <pkg>` in `workspace_shell`; `${layout.workspaceDir}/.py_packages` is persisted and automatically appended to `PYTHONPATH` and `PATH`."
    )
    appendShellLine(shell)
    appendLine(
        "- Files and images uploaded by the user in chat are automatically synced to `${layout.workspaceDir}/uploads/` (their exact absolute paths appear in `<UploadFile path=\"...\">` or `<UploadImage path=\"...\" />`). You can pass these absolute paths directly to workspace tools or server-side MCP tools (such as OCR)."
    )
    val skillsDir = sshSettings?.remoteSkillsDir?.trim()?.trimEnd('/')?.takeIf { it.startsWith("/") }
    if (skillsDir != null) {
        appendLine(
            "- Shared skills are available at `$skillsDir/<skill-name>/` with their `SKILL.md` and supporting files (such as `scripts/` and `references/`). Treat `$skillsDir` as READ-ONLY: you may read files and run scripts there when following a skill's instructions, but never modify, overwrite, or delete anything there."
        )
    }
    append("</workspace>")
}

internal fun buildSshWorkspacePrompt(
    workspace: WorkspaceEntity,
    layout: WorkspaceLayout,
    shell: String,
    distro: String?,
    cwd: String? = null,
): String = buildString {
    appendLine(buildWorkspaceStaticGuide(isSsh = true))
    appendLine()
    append(buildSshWorkspaceEnvPrompt(workspace, layout, shell, distro).withCwdLine(cwd))
}

private fun buildUnreachablePrompt(workspace: WorkspaceEntity, layout: WorkspaceLayout, error: Throwable): String =
    buildString {
        val address = workspace.sshSettings()?.let { "${it.username}@${it.host}" }
        appendLine("<workspace>")
        appendLine(
            "You are bound to a workspace named \"${workspace.name}\"" +
                (address?.let { " on `$it`" } ?: "") +
                " with directory `${layout.workspaceDir}`, but it is currently unreachable: ${error.message}"
        )
        appendLine(
            "- Workspace tools will fail until the connection is restored. If the user asks you to work in the workspace, tell them it is unreachable."
        )
        append("</workspace>")
    }

private fun StringBuilder.appendShellLine(shell: String) {
    if (shell.substringAfterLast('/') == "bash") {
        appendLine("- `workspace_shell` runs commands with `$shell`.")
    } else {
        appendLine(
            "- `workspace_shell` runs commands with `$shell`, a POSIX shell. Bash is not installed, so avoid bash-only syntax such as arrays, here-strings (`<<<`) and brace expansion."
        )
    }
}


