package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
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
    cacheDir: File? = null,
) : InputMessageTransformer {
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val remoteEnvironments = RemoteEnvironmentCache(
        cacheFile = cacheDir?.resolve("workspace_remote_env.json"),
        scope = cacheScope,
    )

    /** 聊天页打开后后台预热当前工作区的连接与环境信息，使首条消息构建提示词时直接命中缓存 */
    suspend fun prewarm(workspace: WorkspaceEntity) {
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return
        if (!workspace.isSsh()) return
        remoteEnvironments.get(workspace.id, workspace.sshConfig) {
            loadRemoteEnvironment(workspace)
        }
    }

    private suspend fun loadRemoteEnvironment(workspace: WorkspaceEntity): RemoteEnvironment {
        val (shell, osRelease) = workspaceRepository.probeSshEnvironment(workspace)
        return RemoteEnvironment(shell = shell, distro = osRelease?.let(::parseOsReleaseName))
    }

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString() ?: return messages
        val workspace = workspaceRepository.getById(workspaceId) ?: return messages
        // 与 ChatToolFactory.createWorkspaceToolsIfReady 保持一致: 仅在 shell 就绪时注入
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return messages
        val layout = workspaceRepository.layoutOf(workspace) ?: return messages

        val isSsh = workspace.isSsh()
        val staticGuide = buildWorkspaceStaticGuide(isSsh = isSsh)
        val dynamicPrompt = if (isSsh) {
            val environment = remoteEnvironments.get(workspaceId, workspace.sshConfig) {
                loadRemoteEnvironment(workspace)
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
                val (shell, files) = workspaceRepository.readLocalWorkspaceFiles(
                    workspace = workspace,
                    filesWithMaxBytes = OS_RELEASE_PATHS.map { it to MAX_OS_RELEASE_BYTES },
                )
                val distro = OS_RELEASE_PATHS.firstNotNullOfOrNull { path ->
                    files[path]?.let(::parseOsReleaseName)
                }
                buildLocalWorkspaceEnvPrompt(
                    workspace = workspace,
                    shell = shell,
                    distro = distro,
                )
            }
            val agentsPrompt = ctx.promptFreezer.freeze("workspace_agents:$workspaceId:$cwdKey") {
                buildAgentsPrompt(workspace, ctx.workspaceCwd)
            }
            composeLocalWorkspaceDynamicPrompt(
                baseEnvironment = baseDynamic,
                agentsPrompt = agentsPrompt,
                cwd = ctx.workspaceCwd,
            )
        }
        return messages.withLayeredWorkspacePrompt(staticGuide = staticGuide, dynamicPrompt = dynamicPrompt)
    }

    /**
     * 把工作区静态工具规则追加到 system 消息的静态段（Part 0），
     * 把工作区环境（路径/发行版/AGENTS.md/cwd）放到动态段（Part 1），
     * 保证换工作区或切目录时静态前缀缓存仍可跨会话复用。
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
                        // 既有动态段（例如代码模式环境）放在前面，工作区段追加在后；
                        // 频繁变化的 cwd 位于末尾，不打断前面的缓存前缀。
                        add(
                            textParts[1].copy(
                                text = appendWorkspaceDynamicPrompt(textParts[1].text, dynamicPrompt)
                            )
                        )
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

    private suspend fun buildAgentsPrompt(workspace: WorkspaceEntity, cwd: String?): String {
        // ProotShellRunner 将 HOME 固定为 /root；相对 PWD 按 /workspace 解析。
        val workingDirectory = Paths.get(WorkspaceManager.ROOTFS_WORKSPACE_DIR)
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        val paths = linkedSetOf(
            "${WorkspaceManager.ROOTFS_HOME_DIR}/.agents/AGENTS.md",
            "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/AGENTS.md",
            workingDirectory.resolve("AGENTS.md").toString(),
        )
        val (_, contents) = workspaceRepository.readLocalWorkspaceFiles(
            workspace = workspace,
            filesWithMaxBytes = paths.map { it to MAX_AGENTS_BYTES },
        )
        val instructions = paths.mapNotNull { path -> contents[path]?.let { path to it } }
        return formatWorkspaceAgentsPrompt(instructions)
    }

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val MAX_OS_RELEASE_BYTES = 16L * 1024
        val OS_RELEASE_PATHS = listOf("/etc/os-release", "/usr/lib/os-release")
    }
}

/** 远程工作区提示词里描述的执行环境 */
@Serializable
internal data class RemoteEnvironment(val shell: String, val distro: String?)

@Serializable
private data class PersistedRemoteEnvironment(
    val configHash: Int,
    val environment: RemoteEnvironment,
)

/**
 * 按工作区缓存远程执行环境。
 *
 * 读一次要好几次网络往返, 而每一步请求都要构建提示词; 远程环境很少变化, 读到后就一直沿用, 直到连接配置改变。
 * 连不上的结果只保留 [failureTtlMillis]: 期间的后续步骤不必每步都等连接超时, 过期后再重新尝试。
 * 给了 [cacheFile] 时跨应用重启持久化上次成功的 shell/发行版快照（仅保存连接配置的 hash，不保存任何凭据），
 * 冷启动命中快照时 0 阻塞返回并在后台静默校验更新。
 */
internal class RemoteEnvironmentCache(
    private val failureTtlMillis: Long = DEFAULT_FAILURE_TTL_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val cacheFile: File? = null,
    private val scope: CoroutineScope? = null,
) {
    private class Entry(val config: String?, val result: Result<RemoteEnvironment>, val loadedAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val inFlight = ConcurrentHashMap<Pair<String, String?>, Deferred<Result<RemoteEnvironment>>>()
    private val diskLock = Any()

    @Volatile
    private var diskLoaded = false
    private val persisted = ConcurrentHashMap<String, PersistedRemoteEnvironment>()

    private fun ensureDiskLoaded() {
        val file = cacheFile
        if (diskLoaded || file == null) return
        synchronized(diskLock) {
            if (diskLoaded) return
            if (file.isFile) {
                runCatching {
                    val decoded = JsonInstant.decodeFromString<Map<String, PersistedRemoteEnvironment>>(
                        file.readText()
                    )
                    persisted.putAll(decoded)
                }
            }
            diskLoaded = true
        }
    }

    private fun saveDiskSnapshot() {
        val file = cacheFile ?: return
        val snapshot = HashMap(persisted)
        runCatching {
            synchronized(diskLock) {
                file.parentFile?.mkdirs()
                val encoded = JsonInstant.encodeToString(snapshot)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded)
                    tmp.delete()
                }
            }
        }
    }

    suspend fun get(
        workspaceId: String,
        config: String?,
        load: suspend () -> RemoteEnvironment,
    ): Result<RemoteEnvironment> {
        entries[workspaceId]
            ?.takeIf { it.config == config && (it.result.isSuccess || now() - it.loadedAt < failureTtlMillis) }
            ?.let { return it.result }

        ensureDiskLoaded()
        val configHash = config.orEmpty().hashCode()
        val diskHit = persisted[workspaceId]?.takeIf { it.configHash == configHash }?.environment
        if (diskHit != null) {
            val cachedResult = Result.success(diskHit)
            entries[workspaceId] = Entry(config, cachedResult, now())
            // 后台单飞刷新连接与环境，冷启动首条消息不必阻塞等待 SSH 握手
            if (scope != null) {
                startOrJoinInScope(scope, workspaceId, config, configHash, load)
            }
            return cachedResult
        }

        val bgScope = scope
        if (bgScope != null) {
            return startOrJoinInScope(bgScope, workspaceId, config, configHash, load).await()
        }
        return executeAndStore(workspaceId, config, configHash, load)
    }

    private fun startOrJoinInScope(
        bgScope: CoroutineScope,
        workspaceId: String,
        config: String?,
        configHash: Int,
        load: suspend () -> RemoteEnvironment,
    ): Deferred<Result<RemoteEnvironment>> {
        val key = workspaceId to config
        val deferred = inFlight.computeIfAbsent(key) {
            bgScope.async(start = CoroutineStart.LAZY) {
                try {
                    executeAndStore(workspaceId, config, configHash, load)
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        deferred.start()
        return deferred
    }

    private suspend fun executeAndStore(
        workspaceId: String,
        config: String?,
        configHash: Int,
        load: suspend () -> RemoteEnvironment,
    ): Result<RemoteEnvironment> {
        val result = try {
            Result.success(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        entries[workspaceId] = Entry(config, result, now())
        result.getOrNull()?.let { env ->
            ensureDiskLoaded()
            val next = PersistedRemoteEnvironment(configHash, env)
            if (persisted.put(workspaceId, next) != next) {
                saveDiskSnapshot()
            }
        }
        return result
    }

    private companion object {
        const val DEFAULT_FAILURE_TTL_MS = 15_000L
    }
}

private const val MAX_DISTRO_NAME_LENGTH = 80

internal const val MAX_WORKSPACE_AGENTS_CHARS = 24 * 1024

/**
 * 三层 AGENTS.md 共享总预算，单份过长时保留首尾并给出完整文件路径，
 * 模型需要剩余规则时再用 workspace_read_file 按需读取，避免每次请求都携带整份大文件。
 */
internal fun formatWorkspaceAgentsPrompt(
    instructions: List<Pair<String, String>>,
    maxTotalChars: Int = MAX_WORKSPACE_AGENTS_CHARS,
): String {
    if (instructions.isEmpty()) return ""
    val grouped = LinkedHashMap<String, MutableList<String>>()
    instructions.forEach { (path, content) ->
        grouped.getOrPut(content) { mutableListOf() } += path
    }
    val perFileChars = maxOf(256, maxTotalChars / grouped.size)
    return buildString {
        appendLine()
        appendLine()
        appendLine("<workspace_instructions>")
        appendLine("Follow the AGENTS.md instructions below.")
        grouped.forEach { (content, paths) ->
            appendLine()
            if (paths.size == 1) {
                appendLine("AGENTS.md source: ${paths.single()}")
            } else {
                appendLine("AGENTS.md sources: ${paths.joinToString(", ")}")
            }
            appendLine(boundWorkspaceAgentsContent(paths.first(), content, perFileChars))
        }
        append("</workspace_instructions>")
    }
}

internal fun boundWorkspaceAgentsContent(
    path: String,
    content: String,
    maxChars: Int,
): String {
    if (content.length <= maxChars) return content
    val marker = "\n\n[AGENTS.md truncated: ${content.length} chars total. " +
        "Read full file: workspace_read_file(path=\"$path\")]\n\n"
    val available = maxChars - marker.length
    if (available <= 0) return marker.take(maxChars)
    val headChars = available * 3 / 4
    val tailChars = available - headChars
    return buildString {
        append(content, 0, headChars)
        append(marker)
        if (tailChars > 0) append(content, content.length - tailChars, content.length)
    }
}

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
    appendLine(
        "- Paths aren't user-accessible: ALWAYS deliver generated/exported files via " +
            "`workspace_send_file(abs_path)`, never just a path."
    )
    if (isSsh) {
        appendLine(
            "- Long-running servers/watchers/builds: use `run_in_background` (never `&`); remote jobs survive " +
                "disconnect/app close. Completion returns exit code + tail; don't poll."
        )
    } else {
        appendLine(
            "- Long-running servers/watchers/builds: use `run_in_background` (never `&`; local `&` dies when the " +
                "call returns). Completion returns exit code + tail; don't poll."
        )
    }
    appendLine(
        "- Prefer `workspace_shell` for Unix tasks and `workspace_edit_file` for targeted edits."
    )
    if (!isSsh) {
        appendLine(
            "- Skills: read `/skills/<name>/SKILL.md` before use (frontmatter `name`/`description`; supporting files " +
                "alongside). `/builtin_skills/<name>/` is READ-ONLY (never modify/delete); `/skills` overrides " +
                "same-name built-ins."
        )
        appendLine(
            "- `/upload/<file-name>` is READ-ONLY; copy into `/workspace` before editing."
        )
    }
    append("</workspace_tools>")
}

private fun String.withCwdLine(cwd: String?): String {
    if (cwd.isNullOrBlank()) return this
    val closingTag = "</workspace>"
    val cwdLine = "- CWD: `$cwd` (default for file and shell tools)."
    return if (endsWith(closingTag)) {
        removeSuffix(closingTag) + cwdLine + "\n" + closingTag
    } else {
        "$this\n$cwdLine"
    }
}

/**
 * 本地工作区动态段按稳定性排序：冻结的 AGENTS 与工作区环境在前，随时可能切换的 cwd 在末尾。
 * 这样切换目录只失效末尾片段，仍能命中代码模式环境组成的缓存前缀。
 */
internal fun composeLocalWorkspaceDynamicPrompt(
    baseEnvironment: String,
    agentsPrompt: String,
    cwd: String?,
): String = buildString {
    val agents = agentsPrompt.trim()
    if (agents.isNotEmpty()) {
        append(agents)
        appendLine()
        appendLine()
    }
    append(baseEnvironment.withCwdLine(cwd))
}

internal fun appendWorkspaceDynamicPrompt(existingDynamic: String, workspaceDynamic: String): String =
    listOf(existingDynamic, workspaceDynamic)
        .filter { it.isNotBlank() }
        .joinToString("\n\n")

private fun buildLocalWorkspaceEnvPrompt(
    workspace: WorkspaceEntity,
    shell: String,
    distro: String?,
): String = buildString {
    appendLine("<workspace>")
    appendLine(
        "Persistent sandboxed Linux workspace \"${workspace.name}\" (proot rootfs)."
    )
    appendLine(
        "- `/workspace` is the working directory and persists across turns. Tool paths must be absolute inside " +
            "Rootfs (e.g. `/workspace/notes.md`)."
    )
    if (distro != null) {
        appendLine("- Distro: $distro. Use its native package manager for missing tools.")
    }
    appendLine(
        "- Python pkgs (isolated from system Python): in `workspace_shell`, run " +
            "`PIP_BREAK_SYSTEM_PACKAGES=1 pip install --no-cache-dir --target /workspace/.py_packages <pkg>`; " +
            "persists and is auto-added to `PYTHONPATH`/`PATH`."
    )
    appendShellLine(shell)
    val storageMounts = workspace.storageMountList()
    if (storageMounts.isNotEmpty()) {
        appendLine(
            "- Shared phone storage mounts (real user files visible to other apps; modify/delete carefully):"
        )
        storageMounts.forEach { mount ->
            appendLine("  - `${mount.path}`")
        }
        // 实测: 共享存储 (FUSE) 拒绝建软链接; PRoot 的 link2symlink 模拟硬链接时会先把原文件改名成 .l2s.*,
        // 建软链接失败后不回滚, 原文件名就消失了
        appendLine(
            "  Android shared storage supports neither symlinks nor hard links. Never run `ln` there: a failed hard " +
                "link renames the original to hidden `.l2s.*`. Run link-creating tools (git, package managers) in " +
                "`/workspace`, then copy results back."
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
        "Persistent remote workspace \"${workspace.name}\" via SSH as `$address` on a real machine."
    )
    appendLine(
        "- Root: `${layout.workspaceDir}` is the working directory and persists across turns. Tool paths must be " +
            "absolute on the remote machine (e.g. `${layout.workspaceDir}/notes.md`)."
    )
    appendLine(
        "- No sandbox: commands use the SSH user's real permissions and can affect other data/services. Avoid " +
            "destructive/system-wide changes unless the user asks."
    )
    if (distro != null) {
        appendLine("- Distro: $distro.")
    }
    appendLine(
        "- Python pkgs (isolated from system Python and `~/.local`): in `workspace_shell`, run " +
            "`PIP_BREAK_SYSTEM_PACKAGES=1 pip install --no-cache-dir --target ${layout.workspaceDir}/.py_packages <pkg>`; " +
            "persists and is auto-added to `PYTHONPATH`/`PATH`."
    )
    appendShellLine(shell)
    appendLine(
        "- Chat uploads sync to `${layout.workspaceDir}/uploads/` (paths in `<UploadFile>`/`<UploadImage>`); pass " +
            "them directly to workspace or server-side MCP tools (e.g. OCR)."
    )
    val skillsDir = sshSettings?.remoteSkillsDir?.trim()?.trimEnd('/')?.takeIf { it.startsWith("/") }
    if (skillsDir != null) {
        appendLine(
            "- Shared skills are available at `$skillsDir/<skill-name>/` (`SKILL.md`, `scripts/`, `references/`). " +
                "Treat `$skillsDir` as READ-ONLY: read/run scripts, never modify/delete."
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
            "Workspace \"${workspace.name}\"" +
                (address?.let { " on `$it`" } ?: "") +
                " (`${layout.workspaceDir}`) is unreachable: ${error.message}"
        )
        appendLine(
            "- Workspace tools will fail until reconnected; tell the user if they ask you to work in the workspace."
        )
        append("</workspace>")
    }

private fun StringBuilder.appendShellLine(shell: String) {
    if (shell.substringAfterLast('/') == "bash") {
        appendLine("- Shell: `$shell` via `workspace_shell`.")
    } else {
        appendLine(
            "- Shell: `$shell` via `workspace_shell` (POSIX; no bash-only arrays, here-strings `<<<`, or brace expansion)."
        )
    }
}


