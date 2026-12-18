package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshJumpHostDraft
import me.rerere.rikkahub.data.model.SshJumpHostSettings
import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.model.normalizeStorageMountPath
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretCipher
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceProcess
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionConfig
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshJumpHostConfig
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshShell
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

class WorkspaceRepository(
    private val dao: WorkspaceDAO,
    private val manager: WorkspaceManager,
    private val rootfsInstaller: RootfsInstaller,
    private val settingsStore: SettingsStore,
    private val sshPool: SshConnectionPool,
    private val cacheDir: File? = null,
    private val onWorkspaceReset: (workspaceId: String) -> Unit = {},
) {
    private data class UploadedFileCacheKey(
        val workspaceId: String,
        val sshConfig: String,
        val localPath: String,
        val size: Long,
        val lastModified: Long,
    )

    // 同一轮多步工具调用或后续轮次重复触发输入转换时，已上传过的附件直接命中缓存，避免重复走 SFTP
    private val sshUploadCache = ConcurrentHashMap<UploadedFileCacheKey, String>()

    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val runtimeProbeCache = WorkspaceRuntimeProbeCache(
        cacheFile = cacheDir?.resolve("workspace_runtime_capabilities.json"),
        scope = probeScope,
    )

    /** 环境可能变了（例如刚装了包）：下次重新探测，探测失败时仍沿用上次的结果 */
    fun invalidateRuntimeCapabilities(workspaceId: String) {
        runtimeProbeCache.invalidate(workspaceId)
    }

    /** 工作区被重建、重装或删除：上次的结果不再可信，全部丢掉 */
    private fun forgetRuntimeCapabilities(workspaceId: String) {
        runtimeProbeCache.forget(workspaceId)
    }

    /**
     * 轻量探测并缓存工作区运行时环境（python3 / node 版本与常见数据分析包，含 `.py_packages` 隔离目录）。
     * - 冷启动优先复用磁盘快照立即返回（0 阻塞并稳定跨启动提示词前缀），同时在后台单飞静默刷新；
     * - 并发调用（如聊天页预热与用户立刻点击发送）共享同一个进行中的探测任务，避免重复拉起 PRoot / SSH。
     */
    suspend fun probeRuntimeCapabilities(
        workspaceId: String,
        forceRefresh: Boolean = false,
    ): WorkspaceRuntimeCapabilities? {
        if (!forceRefresh) {
            runtimeProbeCache.getFreshInMemory(workspaceId)?.let { return it }
            runtimeProbeCache.getRecentFailureFallback(workspaceId)?.let { return it.value }
        }
        val workspace = dao.getById(workspaceId) ?: return null
        return probeRuntimeCapabilities(workspace, forceRefresh)
    }

    internal suspend fun probeRuntimeCapabilities(
        workspace: WorkspaceEntity,
        forceRefresh: Boolean = false,
    ): WorkspaceRuntimeCapabilities? {
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return null
        val workspaceLayout = layoutOf(workspace) ?: return null
        return runtimeProbeCache.getOrProbe(
            workspaceId = workspace.id,
            fingerprint = workspace.runtimeFingerprint(),
            forceRefresh = forceRefresh,
        ) {
            val probeCmd = buildRuntimeProbeCommand(workspaceLayout.workspaceDir)
            val result = try {
                runInterruptible(Dispatchers.IO) {
                    backendOf(workspace).executeCommand(
                        command = probeCmd,
                        cwd = "",
                        timeoutMillis = RUNTIME_PROBE_TIMEOUT_MS,
                        stdin = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
            result?.takeUnless { it.timedOut }?.let { parseRuntimeCapabilitiesOutput(it.stdout) }
        }
    }

    private fun WorkspaceEntity.runtimeFingerprint(): String =
        "$type:$root:${sshConfig.orEmpty().hashCode()}"

    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val workspaces = dao.getAll()
        for (workspace in workspaces) {
            // 文件不在本机的工作区 (如远程) 没有本地目录和 Rootfs
            if (!workspace.capabilities().localFiles) continue
            val dir = manager.workspaceDir(workspace.root)
            if (!dir.exists()) {
                // 目录缺失时不删除记录(例如恢复备份后工作区文件未随数据库一起恢复),
                // 仅标记为 BROKEN 以保留记录与助手绑定, 避免误删用户工作区
                Log.w(TAG, "Workspace directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }
            val statusName = workspace.shellStatus
            if ((statusName == WorkspaceShellStatus.READY.name || statusName == WorkspaceShellStatus.INSTALLING.name) &&
                !manager.hasRootfs(workspace.root)
            ) {
                Log.w(TAG, "Rootfs missing, resetting shell status: id=${workspace.id}")
                updateShellState(workspace.id, WorkspaceShellStatus.DISABLED.name)
            }
        }
    }

    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    suspend fun create(name: String): WorkspaceEntity {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val finalName = name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = null)) {
            "Workspace name already exists: $finalName"
        }
        val workspace = WorkspaceEntity(
            id = id,
            name = finalName,
            root = id,
            createdAt = now,
            updatedAt = now,
            lastAccessAt = null,
        )
        manager.ensureWorkspace(workspace.root)
        dao.upsert(workspace)
        return workspace
    }

    /** 用一条临时连接测试 SSH 配置; [id] 不为空时, 表单里留空的凭据沿用该工作区已保存的值 */
    suspend fun probeSsh(id: String?, draft: SshWorkspaceDraft): SshProbeResult {
        val previous = id?.let { dao.getById(it)?.sshSettings() }
        return runInterruptible(Dispatchers.IO) {
            sshPool.probe(draft.toSettings(previous).toConnectionConfig())
        }
    }

    /** 新建 ([id] 为 null) 或更新 SSH 工作区 */
    suspend fun saveSsh(id: String?, draft: SshWorkspaceDraft): WorkspaceEntity {
        val existing = id?.let { dao.getById(it) ?: error("Workspace not found: $it") }
        require(existing == null || existing.isSsh()) { "Not an SSH workspace: $id" }
        val finalName = draft.name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        val settings = withContext(Dispatchers.IO) { draft.toSettings(existing?.sshSettings()) }
        val now = System.currentTimeMillis()
        val workspace = existing?.copy(
            name = finalName,
            sshConfig = JsonInstant.encodeToString(settings),
            updatedAt = now,
        ) ?: Uuid.random().toString().let { newId ->
            WorkspaceEntity(
                id = newId,
                name = finalName,
                root = newId,
                // 远程工作区不需要安装 Rootfs, 视为 shell 已就绪
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = now,
                updatedAt = now,
                type = WorkspaceType.SSH.name,
                sshConfig = JsonInstant.encodeToString(settings),
            )
        }
        dao.upsert(workspace)
        forgetRuntimeCapabilities(workspace.id)
        onWorkspaceReset(workspace.id)
        withContext(Dispatchers.IO) { sshPool.close(workspace.id) }
        return workspace
    }

    suspend fun rename(id: String, name: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        val finalName = name.trim().ifBlank { workspace.name }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        dao.upsert(
            workspace.copy(
                name = finalName,
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean) {
        dao.setShellCompatibilityMode(id, enabled, System.currentTimeMillis())
    }

    /**
     * 保存共享存储挂载列表, 路径规范化后按路径去重; 只对下次执行的命令和新开的终端生效。
     * 新加入的路径必须是可访问的目录, 已保存的路径不再校验, 这样 SD 卡拔出后仍能删除或修改其他条目。
     */
    suspend fun setStorageMounts(id: String, mounts: List<WorkspaceStorageMount>) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().rootfs) { "Storage mounts are only available for local workspaces" }
        val savedPaths = workspace.storageMountList().mapTo(HashSet()) { it.path }
        val normalized = mounts
            .map { it.copy(path = normalizeStorageMountPath(it.path)) }
            .distinctBy { it.path }
        withContext(Dispatchers.IO) {
            normalized.filterNot { it.path in savedPaths }.forEach { mount ->
                require(File(mount.path).isDirectory) {
                    "Folder does not exist, or all files access is not granted: ${mount.path}"
                }
            }
        }
        dao.upsert(
            workspace.copy(
                storageMounts = JsonInstant.encodeToString(normalized),
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean {
        val workspace = dao.getById(id) ?: return false
        val overrides = workspace.toolApprovalOverrides() + (toolName to needsApproval)
        dao.upsert(
            workspace.copy(
                toolApprovals = JsonInstant.encodeToString(overrides),
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    suspend fun installRootfs(
        id: String,
        url: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        require(workspace.capabilities().rootfs) { "Rootfs is not available for ${workspace.type} workspaces" }
        updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
        try {
            // runInterruptible 让协程取消转成线程中断, 打断 install 内阻塞的下载/解压循环
            runInterruptible(Dispatchers.IO) {
                rootfsInstaller.install(workspace.root, url, onProgress)
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            forgetRuntimeCapabilities(workspace.id)
            onWorkspaceReset(workspace.id)
            return true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw e
        } catch (e: InterruptedException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw CancellationException("Rootfs install cancelled").also { it.initCause(e) }
        } catch (e: Throwable) {
            Log.e(TAG, "installRootfs failed: workspace=${workspace.id}, root=${workspace.root}, url=$url", e)
            updateShellState(workspace, WorkspaceShellStatus.BROKEN.name)
            throw e
        }
    }

    /** 已有实体时直接计算目录约定，不重复查库、不解密凭据也不建立连接 */
    fun layoutOf(workspace: WorkspaceEntity): WorkspaceLayout? =
        if (workspace.isSsh()) {
            workspace.sshSettings()?.let { SshWorkspaceBackend.layoutOf(it.remoteDir) }
        } else {
            manager.layout(workspace.extraBindMounts())
        }

    /** 工作区在执行环境内的目录约定, 工作区不存在时返回 null */
    suspend fun layout(id: String): WorkspaceLayout? = dao.getById(id)?.let(::layoutOf)

    /** 单次 SSH 租约探测远程工作区的 shell 与 os-release 文本，不走 SFTP 也不重复查库 */
    internal suspend fun probeSshEnvironment(workspace: WorkspaceEntity): Pair<String, String?> = try {
        runInterruptible(Dispatchers.IO) {
            val backend = backendOf(workspace) as? SshWorkspaceBackend
                ?: error("Not an SSH workspace: ${workspace.id}")
            backend.probeEnvironment()
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw e
    }

    /** 直接按已加载的本地工作区实体读取 shell 与指定文件内容（超过 maxBytes 或不存在时返回 null），避免多次查库 */
    internal suspend fun readLocalWorkspaceFiles(
        workspace: WorkspaceEntity,
        filesWithMaxBytes: List<Pair<String, Long>>,
    ): Pair<String, Map<String, String>> = withContext(Dispatchers.IO) {
        val backend = backendOf(workspace)
        val shellPath = backend.shell()
        val contents = LinkedHashMap<String, String>()
        for ((path, maxBytes) in filesWithMaxBytes) {
            val text = runCatching {
                val size = backend.absoluteFileSize(path)
                if (size > maxBytes) return@runCatching null
                ByteArrayOutputStream().use { output ->
                    backend.exportAbsoluteFile(path, output)
                    output.toString(Charsets.UTF_8.name())
                }.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (text != null) contents[path] = text
        }
        shellPath to contents
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): List<WorkspaceFileEntry> {
        val workspace = dao.getById(id) ?: return emptyList()
        return runInterruptible(Dispatchers.IO) { backendOf(workspace).listFiles(area, path) }
    }

    suspend fun readText(
        id: String,
        path: String,
    ): String = readFromBackend(id) { it.readText(path) }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withBackend(id) { it.writeText(path, text, overwrite) }

    /**
     * 读取文本用于应用内预览/编辑, 支持两个存储区.
     * FILES 区走 [WorkspaceBackend.readText] (自带大小保护); LINUX 区通过 exportFile 读入内存,
     * 因此这里对 LINUX 区显式做大小限制, 避免大文件撑爆内存.
     */
    suspend fun readTextForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): String = readFromBackend(id) { backend ->
        when (area) {
            WorkspaceStorageArea.FILES -> backend.readText(path)
            WorkspaceStorageArea.LINUX -> {
                val size = backend.fileSize(area, path)
                require(size <= MAX_PREVIEW_BYTES) {
                    "文件过大, 无法预览 ($size bytes)"
                }
                ByteArrayOutputStream().use { out ->
                    backend.exportFile(area, path, out)
                    out.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = withBackend(id) { it.importFile(area, destinationPath, fileName, inputStream) }

    /**
     * 将聊天上传的文件同步到 SSH 工作区的 `uploads/` 目录，返回远程绝对路径。
     * 非 SSH 工作区或工作区未就绪时返回 null。
     */
    suspend fun syncChatUploadToSsh(workspaceId: String, localFile: File): String? {
        if (!localFile.isFile) return null
        val workspace = dao.getById(workspaceId) ?: return null
        if (!workspace.isSsh() || workspace.shellStatus != WorkspaceShellStatus.READY.name) return null
        val sshConfig = workspace.sshConfig ?: return null
        val key = UploadedFileCacheKey(
            workspaceId = workspaceId,
            sshConfig = sshConfig,
            localPath = localFile.absolutePath,
            size = localFile.length(),
            lastModified = localFile.lastModified(),
        )
        sshUploadCache[key]?.let { return it }
        val remotePath = runInterruptible(Dispatchers.IO) {
            val backend = backendOf(workspace) as? SshWorkspaceBackend ?: return@runInterruptible null
            backend.syncUploadedFile(localFile.name, localFile)
        } ?: return null
        sshUploadCache[key] = remotePath
        return remotePath
    }

    /** 宿主机上可直接访问的文件; 没有本地落点的工作区返回 null */
    suspend fun resolveFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): File? = withBackend(id) { it.localFile(area, path) }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) = readFromBackend(id) { it.exportFile(area, path, outputStream) }

    /** 按环境内绝对路径读取文件大小, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun absoluteFileSize(
        id: String,
        path: String,
    ): Long = readFromBackend(id) { it.absoluteFileSize(path) }

    /** 按环境内绝对路径解析宿主机上的文件, 不存在、不是文件或没有本地落点时返回 null */
    suspend fun resolveAbsoluteFile(
        id: String,
        path: String,
    ): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        runCatching { backendOf(workspace).localAbsoluteFile(path) }
            .getOrNull()
            ?.takeIf { it.isFile }
    }

    /** 执行命令实际使用的 shell 路径 */
    suspend fun shell(id: String): String = readFromBackend(id) { it.shell() }

    /** 按环境内绝对路径写入文本; 本地工作区在 Rootfs 内执行 shell 写入, 因此和命令一样支持取消 */
    suspend fun writeAbsoluteText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return runInterruptible(Dispatchers.IO) {
            backendOf(workspace).writeAbsoluteText(path, text, overwrite)
        }
    }

    /** 按环境内绝对路径导出文件内容, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportAbsoluteFile(
        id: String,
        path: String,
        outputStream: OutputStream,
    ) = readFromBackend(id) { it.exportAbsoluteFile(path, outputStream) }

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext false
        backendOf(workspace).deleteFile(area, path, recursive)
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
    ): WorkspaceCommandResult {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
        return runInterruptible(Dispatchers.IO) {
            backendOf(workspace).executeCommand(command, cwd, timeoutMillis, stdin)
        }
    }

    /** 启动可双向通信的流式进程（用于代码模式），调用方负责 close */
    suspend fun startProcess(
        id: String,
        command: String,
        cwd: String = "",
    ): WorkspaceProcess {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return runInterruptible(Dispatchers.IO) {
            backendOf(workspace).startProcess(command, cwd)
        }
    }

    /** 在后台启动命令并立即返回, 进程的生命周期由调用方管理 */
    suspend fun startBackgroundCommand(
        id: String,
        command: String,
        cwd: String,
        taskId: String,
    ): WorkspaceBackgroundCommand = withBackend(id) { it.startBackgroundCommand(command, cwd, taskId) }

    /**
     * 用工作区当前的连接配置接上 [taskId] 对应的后台命令, 不访问网络。
     * 工作区已经不存在, 或者后台命令随应用进程一起结束时返回 null
     */
    suspend fun attachBackgroundCommand(id: String, taskId: String): WorkspaceBackgroundCommand? {
        val workspace = dao.getById(id) ?: return null
        return withContext(Dispatchers.IO) { backendOf(workspace).attachBackgroundCommand(taskId) }
    }

    suspend fun delete(id: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        dao.deleteById(id)
        forgetRuntimeCapabilities(id)
        onWorkspaceReset(id)
        withContext(Dispatchers.IO) {
            sshPool.close(id)
            manager.deleteWorkspace(workspace.root)
        }
        cleanupAssistantReferences(id)
        return true
    }

    private suspend fun cleanupAssistantReferences(workspaceId: String) {
        settingsStore.update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.workspaceId?.toString() == workspaceId) {
                        assistant.copy(workspaceId = null)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    /** 打开 SSH 工作区的交互式 shell, 阻塞到连接和 shell 都建立好, 不能在主线程调用 */
    fun openSshShell(workspace: WorkspaceEntity, columns: Int, rows: Int): SshShell {
        val backend = backendOf(workspace) as? SshWorkspaceBackend
            ?: error("Not an SSH workspace: ${workspace.id}")
        return backend.openShell(columns, rows)
    }

    private fun backendOf(workspace: WorkspaceEntity): WorkspaceBackend =
        if (workspace.isSsh()) {
            val settings = workspace.sshSettings() ?: error("SSH workspace config is missing: ${workspace.id}")
            SshWorkspaceBackend(sshPool, workspace.id, settings.toConnectionConfig())
        } else {
            manager.backend(workspace.root, workspace.shellCompatibilityMode, workspace.extraBindMounts())
        }

    private fun SshWorkspaceSettings.toConnectionConfig() = SshConnectionConfig(
        host = host,
        port = port,
        username = username,
        authType = authType,
        password = encryptedPassword?.let(::decryptSecret),
        privateKey = encryptedPrivateKey?.let(::decryptSecret),
        passphrase = encryptedPassphrase?.let(::decryptSecret),
        remoteDir = remoteDir,
        hostKey = hostKey,
        jumpHost = jumpHost?.let { jump ->
            SshJumpHostConfig(
                host = jump.host,
                port = jump.port,
                username = jump.username,
                authType = jump.authType,
                password = jump.encryptedPassword?.let(::decryptSecret),
                privateKey = jump.encryptedPrivateKey?.let(::decryptSecret),
                passphrase = jump.encryptedPassphrase?.let(::decryptSecret),
                hostKey = jump.hostKey,
            )
        },
    )

    /** 表单转成持久化配置并加密凭据。编辑时留空的凭据沿用 [previous] 的密文, 规则见 [encryptCredentials] */
    private fun SshWorkspaceDraft.toSettings(previous: SshWorkspaceSettings?): SshWorkspaceSettings {
        val remoteDir = remoteDir.trim().trimEnd('/').ifEmpty { "/" }
        require(remoteDir.startsWith("/")) { "Remote directory must be an absolute path" }
        require(host.isNotBlank()) { "Host is required" }
        require(username.isNotBlank()) { "Username is required" }
        require(port in 1..65535) { "Invalid port: $port" }
        val credentials = encryptCredentials(
            authType = authType,
            password = password,
            privateKey = privateKey,
            passphrase = passphrase,
            previous = previous?.let {
                EncryptedCredentials(it.encryptedPassword, it.encryptedPrivateKey, it.encryptedPassphrase)
            },
        )
        return SshWorkspaceSettings(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = authType,
            remoteDir = remoteDir,
            hostKey = hostKey,
            encryptedPassword = credentials.password,
            encryptedPrivateKey = credentials.privateKey,
            encryptedPassphrase = credentials.passphrase,
            jumpHost = jumpHost?.toSettings(previous?.jumpHost),
        )
    }

    private fun SshJumpHostDraft.toSettings(previous: SshJumpHostSettings?): SshJumpHostSettings {
        require(host.isNotBlank()) { "Jump host is required" }
        require(username.isNotBlank()) { "Jump host username is required" }
        require(port in 1..65535) { "Invalid jump host port: $port" }
        val credentials = encryptCredentials(
            authType = authType,
            password = password,
            privateKey = privateKey,
            passphrase = passphrase,
            previous = previous?.let {
                EncryptedCredentials(it.encryptedPassword, it.encryptedPrivateKey, it.encryptedPassphrase)
            },
        )
        return SshJumpHostSettings(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = authType,
            hostKey = hostKey,
            encryptedPassword = credentials.password,
            encryptedPrivateKey = credentials.privateKey,
            encryptedPassphrase = credentials.passphrase,
        )
    }

    private class EncryptedCredentials(val password: String?, val privateKey: String?, val passphrase: String?)

    /**
     * 只保留当前认证方式需要的凭据并加密, 留空的沿用 [previous] 的密文;
     * 私钥口令跟随私钥: 换了新私钥就以表单为准, 沿用旧私钥时口令留空也沿用。
     */
    private fun encryptCredentials(
        authType: SshAuthType,
        password: String,
        privateKey: String,
        passphrase: String,
        previous: EncryptedCredentials?,
    ): EncryptedCredentials {
        val keepPrivateKey = privateKey.isBlank()
        return EncryptedCredentials(
            password = if (authType == SshAuthType.PASSWORD) {
                password.takeIf { it.isNotEmpty() }?.let(SecretCipher::encrypt) ?: previous?.password
            } else {
                null
            },
            privateKey = if (authType == SshAuthType.PRIVATE_KEY) {
                privateKey.takeIf { it.isNotBlank() }?.let { SecretCipher.encrypt(it.trim()) } ?: previous?.privateKey
            } else {
                null
            },
            passphrase = when {
                authType != SshAuthType.PRIVATE_KEY -> null
                passphrase.isNotEmpty() -> SecretCipher.encrypt(passphrase)
                keepPrivateKey -> previous?.passphrase
                else -> null
            },
        )
    }

    private fun decryptSecret(value: String): String = try {
        SecretCipher.decrypt(value)
    } catch (e: Exception) {
        throw IOException(
            "Saved SSH credentials cannot be decrypted (for example after restoring a backup on another device). " +
                "Re-enter them in the workspace settings.",
            e,
        )
    }

    /**
     * 读操作: 取消时中断线程, 远程读取卡在网络上时也能及时返回。
     * 中途放弃没有副作用; 写操作被打断会留下写了一半的文件, 走 [withBackend] 照常执行完。
     */
    private suspend fun <T> readFromBackend(id: String, block: (WorkspaceBackend) -> T): T {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return try {
            runInterruptible(Dispatchers.IO) { block(backendOf(workspace)) }
        } catch (e: Exception) {
            // 被中断的读取会抛出 JSch 包装过的 IO 异常, 已取消时统一按取消处理, 免得被当成连接失败
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    private suspend fun <T> withBackend(id: String, block: (WorkspaceBackend) -> T): T =
        withContext(Dispatchers.IO) {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            block(backendOf(workspace))
        }

    private suspend fun restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

    private suspend fun updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

    private suspend fun updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        dao.updateShellStatus(
            id = workspaceId,
            shellStatus = shellStatus,
            updatedAt = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val MAX_PREVIEW_BYTES = 512L * 1024
        private const val RUNTIME_PROBE_TIMEOUT_MS = 5_000L
        private const val RUNTIME_PROBE_FAILURE_TTL_MS = 30_000L
    }
}

@Serializable
data class WorkspaceRuntimeCapabilities(
    val hasPython3: Boolean,
    val pythonVersion: String? = null,
    val hasNode: Boolean,
    val nodeVersion: String? = null,
    val installedPyPackages: Set<String> = emptySet(),
)

@Serializable
internal data class PersistedRuntimeCapabilities(
    val fingerprint: String,
    val capabilities: WorkspaceRuntimeCapabilities,
)

/**
 * 工作区运行时能力缓存：
 * - 进程内命中直接返回；
 * - 进程冷启动后首次读取若命中磁盘快照，0 延迟返回上次结果并在后台单飞刷新；
 * - 同一工作区的并发探测合并为单次执行。
 */
internal class WorkspaceRuntimeProbeCache(
    private val cacheFile: File? = null,
    private val scope: CoroutineScope,
    private val failureTtlMillis: Long = 30_000L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Fallback(val value: WorkspaceRuntimeCapabilities?)

    private val freshInMemory = ConcurrentHashMap<String, WorkspaceRuntimeCapabilities>()
    private val lastKnown = ConcurrentHashMap<String, WorkspaceRuntimeCapabilities>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap<String, Deferred<WorkspaceRuntimeCapabilities?>>()
    private val diskLock = Any()

    @Volatile
    private var diskLoaded = false
    private val persisted = ConcurrentHashMap<String, PersistedRuntimeCapabilities>()

    private fun ensureDiskLoaded() {
        val file = cacheFile
        if (diskLoaded || file == null) return
        synchronized(diskLock) {
            if (diskLoaded) return
            if (file.isFile) {
                runCatching {
                    val decoded = JsonInstant.decodeFromString<Map<String, PersistedRuntimeCapabilities>>(
                        file.readText()
                    )
                    persisted.putAll(decoded)
                }
            }
            diskLoaded = true
        }
    }

    private fun writeDiskSnapshotNow() {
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

    private fun saveDiskSnapshotAsync() {
        if (cacheFile == null) return
        scope.launchSafeDiskWrite { writeDiskSnapshotNow() }
    }

    fun getFreshInMemory(workspaceId: String): WorkspaceRuntimeCapabilities? = freshInMemory[workspaceId]

    fun getRecentFailureFallback(workspaceId: String): Fallback? {
        val at = failedAt[workspaceId] ?: return null
        if (now() - at >= failureTtlMillis) return null
        return Fallback(lastKnown[workspaceId])
    }

    fun invalidate(workspaceId: String) {
        freshInMemory.remove(workspaceId)
        failedAt.remove(workspaceId)
        ensureDiskLoaded()
        if (persisted.remove(workspaceId) != null) {
            saveDiskSnapshotAsync()
        }
    }

    fun forget(workspaceId: String) {
        inFlight.remove(workspaceId)?.cancel()
        freshInMemory.remove(workspaceId)
        lastKnown.remove(workspaceId)
        failedAt.remove(workspaceId)
        ensureDiskLoaded()
        if (persisted.remove(workspaceId) != null) {
            saveDiskSnapshotAsync()
        }
    }

    suspend fun getOrProbe(
        workspaceId: String,
        fingerprint: String,
        forceRefresh: Boolean = false,
        probe: suspend () -> WorkspaceRuntimeCapabilities?,
    ): WorkspaceRuntimeCapabilities? {
        if (!forceRefresh) {
            freshInMemory[workspaceId]?.let { return it }
            getRecentFailureFallback(workspaceId)?.let { return it.value }
            ensureDiskLoaded()
            val diskHit = persisted[workspaceId]?.takeIf { it.fingerprint == fingerprint }?.capabilities
            if (diskHit != null) {
                lastKnown[workspaceId] = diskHit
                freshInMemory[workspaceId] = diskHit
                // 后台静默刷新一次，若工作区包环境在外部变过，下一轮即可用上新探测结果
                startOrJoinProbe(workspaceId, fingerprint, probe)
                return diskHit
            }
        }
        return startOrJoinProbe(workspaceId, fingerprint, probe).await()
    }

    private fun startOrJoinProbe(
        workspaceId: String,
        fingerprint: String,
        probe: suspend () -> WorkspaceRuntimeCapabilities?,
    ): Deferred<WorkspaceRuntimeCapabilities?> {
        val deferred = inFlight.computeIfAbsent(workspaceId) {
            scope.async(start = CoroutineStart.LAZY) {
                try {
                    val parsed = probe()
                    if (parsed == null) {
                        failedAt[workspaceId] = now()
                        lastKnown[workspaceId]
                    } else {
                        failedAt.remove(workspaceId)
                        freshInMemory[workspaceId] = parsed
                        lastKnown[workspaceId] = parsed
                        ensureDiskLoaded()
                        val entry = PersistedRuntimeCapabilities(fingerprint, parsed)
                        if (persisted.put(workspaceId, entry) != entry) {
                            writeDiskSnapshotNow()
                        }
                        parsed
                    }
                } finally {
                    inFlight.remove(workspaceId)
                }
            }
        }
        deferred.start()
        return deferred
    }
}

private fun CoroutineScope.launchSafeDiskWrite(block: () -> Unit) {
    async {
        runCatching { block() }
    }
}

private val PROBED_PY_PACKAGES = listOf(
    "pandas",
    "numpy",
    "openpyxl",
    "matplotlib",
    "PIL",
    "requests",
    "scipy",
    "bs4",
    "yaml",
    "docx",
    "pypdf",
    "fitz",
    "xlsxwriter",
)

internal fun buildRuntimeProbeCommand(workspaceDir: String): String {
    val quotedWs = "'" + workspaceDir.trim().trimEnd('/').replace("'", "'\\''") + "'"
    val pkgListLiteral = PROBED_PY_PACKAGES.joinToString(",") { "\"$it\"" }
    return """
        _ws=$quotedWs
        _pypkg="${'$'}_ws/.py_packages"
        if [ -d "${'$'}_pypkg" ]; then PYTHONPATH="${'$'}{PYTHONPATH:+${'$'}PYTHONPATH:}${'$'}_pypkg"; export PYTHONPATH; fi
        if command -v python3 >/dev/null 2>&1; then
            python3 -c 'import sys, importlib.util; print("PY:" + ".".join(map(str, sys.version_info[:3]))); pkgs=[$pkgListLiteral]; found=[p for p in pkgs if importlib.util.find_spec(p) is not None]; print("PKGS:" + ",".join(sorted(found)))' 2>/dev/null || echo "PY:yes"
        else
            echo "PY:no"
        fi
        if command -v node >/dev/null 2>&1; then
            echo "NODE:${'$'}(node -v 2>/dev/null || echo yes)"
        else
            echo "NODE:no"
        fi
    """.trimIndent()
}

internal fun parseRuntimeCapabilitiesOutput(stdout: String): WorkspaceRuntimeCapabilities? {
    var sawMarker = false
    var hasPython3 = false
    var pythonVersion: String? = null
    var hasNode = false
    var nodeVersion: String? = null
    val packages = LinkedHashSet<String>()

    stdout.lineSequence().forEach { rawLine ->
        val line = rawLine.trim()
        when {
            line.startsWith("PY:") -> {
                sawMarker = true
                val value = line.removePrefix("PY:").trim()
                if (value.isNotEmpty() && !value.equals("no", ignoreCase = true)) {
                    hasPython3 = true
                    if (!value.equals("yes", ignoreCase = true)) {
                        pythonVersion = value
                    }
                }
            }
            line.startsWith("PKGS:") -> {
                sawMarker = true
                line.removePrefix("PKGS:")
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { packages += it }
            }
            line.startsWith("NODE:") -> {
                sawMarker = true
                val value = line.removePrefix("NODE:").trim()
                if (value.isNotEmpty() && !value.equals("no", ignoreCase = true)) {
                    hasNode = true
                    if (!value.equals("yes", ignoreCase = true)) {
                        nodeVersion = value
                    }
                }
            }
        }
    }
    if (!sawMarker) return null
    return WorkspaceRuntimeCapabilities(
        hasPython3 = hasPython3,
        pythonVersion = pythonVersion,
        hasNode = hasNode,
        nodeVersion = nodeVersion,
        installedPyPackages = packages.toSortedSet(),
    )
}
