package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceBackgroundCommand
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceConfig
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceProcess
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.shellQuote
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 远程 SSH 主机上的工作区: 文件走 SFTP, 命令走 exec channel。
 *
 * 存储区映射: [WorkspaceStorageArea.FILES] 为远程工作目录, [WorkspaceStorageArea.LINUX] 为远程根目录。
 */
class SshWorkspaceBackend(
    private val pool: SshConnectionPool,
    private val id: String,
    private val config: SshConnectionConfig,
    private val workspaceConfig: WorkspaceConfig = WorkspaceConfig(),
) : WorkspaceBackend {
    override val layout = layoutOf(config.remoteDir)

    private val workspaceDir = layout.workspaceDir

    override fun shell(): String = pool.use(id, config, retry = true) { it.shell }

    /**
     * 一次连接租约内同时取回远程 shell 与 os-release 原文，不打开 SFTP 子系统、也不启动登录 shell，
     * 避免冷启动首轮构建工作区提示词时串行多次往返。
     */
    fun probeEnvironment(): Pair<String, String?> = pool.use(id, config, retry = true) { connection ->
        val detectedShell = connection.shell
        val osRelease = runCatching {
            connection.exec(
                command = "cat /etc/os-release /usr/lib/os-release 2>/dev/null || true",
                timeoutMillis = ENV_PROBE_TIMEOUT_MS,
            ).takeUnless { it.timedOut }?.stdout?.takeIf { it.isNotBlank() }
        }.getOrNull()
        detectedShell to osRelease
    }

    override fun listFiles(area: WorkspaceStorageArea, path: String): List<WorkspaceFileEntry> {
        val dir = resolve(area, path)
        return withSftp(area, retry = true) { sftp ->
            val attrs = sftp.requireStat(dir, path)
            require(attrs.isDir) { "Path is not a directory: $path" }
            sftp.ls(dir.sftpQuote())
                .filter { it.filename != "." && it.filename != ".." }
                .map { entry ->
                    val child = dir.child(entry.filename)
                    // 指向目录的软链按目录展示, 和本地文件浏览器的行为一致
                    val isDirectory = entry.attrs.isDir ||
                        entry.attrs.isLink && sftp.statOrNull(child)?.isDir == true
                    entry.attrs.toEntry(relativePath(area, child), entry.filename, isDirectory)
                }
                .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .take(workspaceConfig.maxListEntries)
        }
    }

    override fun readText(path: String): String {
        val file = resolve(WorkspaceStorageArea.FILES, path)
        return withSftp(WorkspaceStorageArea.FILES, retry = true) { sftp ->
            val size = sftp.requireFile(file, path).size
            require(size <= workspaceConfig.maxReadBytes) { "File is too large to read: $size bytes" }
            // 不用 get 返回的流: 它关闭时要读完未到的回应, 读取被打断后会再次卡住
            ByteArrayOutputStream().also { sftp.get(file.sftpQuote(), it) }.toString(Charsets.UTF_8.name())
        }
    }

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= workspaceConfig.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes"
        }
        val file = resolve(WorkspaceStorageArea.FILES, path)
        return writeFile(file, bytes, overwrite, path).copy(path = relativePath(WorkspaceStorageArea.FILES, file))
    }

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        val file = resolve(area, targetPath)
        val staging = file.parentPath().child(".rikkahub-import-${UUID.randomUUID()}.tmp")
        return inputStream.use { input ->
            pool.use(id, config, retry = false) { connection ->
                var published = false
                try {
                    if (area == WorkspaceStorageArea.FILES) connection.ensureDir(workspaceDir)
                    val stagedAttrs = connection.sftp { sftp ->
                        sftp.mkdirs(file.parentPath())
                        sftp.put(input, staging.sftpQuote(), ChannelSftp.OVERWRITE)
                        sftp.requireStat(staging, targetPath)
                    }
                    var target = connection.sftp { sftp ->
                        if (sftp.statOrNull(file) == null) file else sftp.resolveConflict(file)
                    }
                    while (true) {
                        try {
                            connection.publishStagedFile(
                                source = staging,
                                target = target,
                                overwrite = false,
                                displayPath = targetPath,
                            )
                            published = true
                            break
                        } catch (_: RemoteTargetExistsException) {
                            target = connection.sftp { sftp -> sftp.resolveConflict(file) }
                        }
                    }
                    stagedAttrs.toEntry(relativePath(area, target), target.fileName())
                } finally {
                    if (!published) {
                        runCatching { connection.sftp { it.rm(staging.sftpQuote()) } }
                    }
                }
            }
        }
    }

    /**
     * 将聊天上传的本地文件幂等同步到远程工作区的 `uploads/` 子目录，并返回远程绝对路径。
     * 若远程已存在同名且字节数一致的文件则跳过传输；写入后尽量放开只读权限（0755/0644），
     * 便于同机部署的 MCP 服务（如 PaddleOCR）按绝对路径直接读取。
     */
    fun syncUploadedFile(fileName: String, localFile: File): String {
        val safeName = fileName.replace('\\', '/').substringAfterLast('/').trim()
        require(safeName.isNotEmpty() && safeName != "." && safeName != "..") {
            "Invalid upload file name: $fileName"
        }
        val uploadsDir = resolve(WorkspaceStorageArea.FILES, "uploads")
        val target = resolve(WorkspaceStorageArea.FILES, "uploads/$safeName")
        val expectedSize = localFile.length()
        val existingSize = withSftp(WorkspaceStorageArea.FILES, retry = true) { sftp ->
            sftp.mkdirs(uploadsDir)
            runCatching { sftp.chmod(0x1ED, uploadsDir.sftpQuote()) } // 0755
            val existing = sftp.statOrNull(target)
            existing?.takeIf { it.isReg }?.size
        }
        if (existingSize != expectedSize) {
            val staging = target.parentPath().child(".rikkahub-upload-${UUID.randomUUID()}.tmp")
            pool.use(id, config, retry = true) { connection ->
                connection.ensureDir(workspaceDir)
                var published = false
                try {
                    val stagedAttrs = connection.sftp { sftp ->
                        localFile.inputStream().use { input ->
                            sftp.put(input, staging.sftpQuote(), ChannelSftp.OVERWRITE)
                        }
                        sftp.requireStat(staging, target)
                    }
                    check(stagedAttrs.size == expectedSize) {
                        "Upload file changed while being sent: ${localFile.path}"
                    }
                    connection.publishStagedFile(
                        source = staging,
                        target = target,
                        overwrite = true,
                        displayPath = target,
                    )
                    published = true
                } finally {
                    if (!published) {
                        runCatching { connection.sftp { it.rm(staging.sftpQuote()) } }
                    }
                }
            }
        }
        withSftp(WorkspaceStorageArea.FILES, retry = true) { sftp ->
            runCatching { sftp.chmod(0x1A4, target.sftpQuote()) } // 0644
        }
        return target
    }

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long {
        val file = resolve(area, path)
        return withSftp(area, retry = true) { it.requireFile(file, path).size }
    }

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) {
        val file = resolve(area, path)
        withSftp(area, retry = false) { sftp -> sftp.export(file, path, outputStream) }
    }

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean {
        require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
        val target = resolve(area, path)
        require(target != areaRoot(area)) { "Refusing to delete workspace root" }
        return withSftp(area, retry = false) { sftp ->
            // 用 lstat: 删除指向目录的软链时只删链接本身
            val attrs = try {
                sftp.lstat(target.sftpQuote())
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return@withSftp false
                throw e.wrap(path)
            }
            if (attrs.isDir && !attrs.isLink) {
                require(recursive) { "Directory delete requires recursive = true" }
                sftp.deleteRecursively(target)
            } else {
                sftp.rm(target.sftpQuote())
            }
            true
        }
    }

    override fun absoluteFileSize(path: String): Long {
        val file = normalizeAbsolute(path)
        return pool.use(id, config, retry = true) { connection ->
            connection.sftp { it.requireFile(file, path).size }
        }
    }

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        val file = normalizeAbsolute(path)
        pool.use(id, config, retry = false) { connection ->
            connection.sftp { it.export(file, path, outputStream) }
        }
    }

    override fun writeAbsoluteText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        writeFile(normalizeAbsolute(path), text.toByteArray(Charsets.UTF_8), overwrite, path)

    private fun writeFile(
        file: String,
        bytes: ByteArray,
        overwrite: Boolean,
        displayPath: String,
    ): WorkspaceFileEntry {
        val updatedAt = pool.use(id, config, retry = false) { it.writeFile(file, bytes, overwrite, displayPath) }
        return WorkspaceFileEntry(
            path = file,
            name = file.fileName(),
            isDirectory = false,
            sizeBytes = bytes.size.toLong(),
            updatedAt = updatedAt,
        )
    }

    override fun localFile(area: WorkspaceStorageArea, path: String): File? = null

    override fun localAbsoluteFile(path: String): File? = null

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
    ): WorkspaceCommandResult {
        val workingDir = resolve(WorkspaceStorageArea.FILES, cwd)
        return pool.use(id, config, retry = false) { connection ->
            connection.ensureDir(workspaceDir)
            connection.exec(buildRemoteExecCommand(connection.shell, workingDir, command), timeoutMillis, stdin)
        }
    }

    override fun startProcess(command: String, cwd: String): WorkspaceProcess {
        val workingDir = resolve(WorkspaceStorageArea.FILES, cwd)
        val pidFile = "/tmp/.rikkahub-ssh-proc-${UUID.randomUUID()}.pid"
        return pool.openManaged(id, config) { connection, onClose ->
            connection.ensureDir(workspaceDir)
            val remoteCommand = buildTrackedRemoteExecCommand(connection.shell, workingDir, command, pidFile)
            val killCommand = buildRemoteTreeKillCommand(pidFile)
            connection.startProcess(
                command = remoteCommand,
                onClose = onClose,
                onTerminate = {
                    connection.exec(killCommand, REMOTE_KILL_TIMEOUT_MS, bypassSlotLimit = true)
                },
            )
        }
    }

    override fun startBackgroundCommand(command: String, cwd: String, id: String): WorkspaceBackgroundCommand {
        val workingDir = resolve(WorkspaceStorageArea.FILES, cwd)
        return backgroundCommand(id).also { background ->
            background.start { connection ->
                connection.ensureDir(workspaceDir)
                buildRemoteExecCommand(connection.shell, workingDir, command)
            }
        }
    }

    override fun attachBackgroundCommand(id: String): WorkspaceBackgroundCommand = backgroundCommand(id)

    private fun backgroundCommand(taskId: String) = SshBackgroundCommand(pool, id, config, taskId)

    /** 在同一目录把完整暂存文件发布为最终文件；覆盖时由 mv 原子替换，不覆盖时优先用硬链接原子占位。 */
    private fun SshConnection.publishStagedFile(
        source: String,
        target: String,
        overwrite: Boolean,
        displayPath: String,
    ) {
        val command = listOf(
            shell,
            "-c",
            PUBLISH_SCRIPT,
            "rikkahub",
            source,
            target,
            if (overwrite) "1" else "0",
        ).joinToString(" ") { it.shellQuote() }
        val result = exec(command, PUBLISH_TIMEOUT_MS)
        if (result.timedOut) throw IOException("Timed out publishing $displayPath")
        when (result.exitCode) {
            0 -> Unit
            EXIT_TARGET_EXISTS -> throw RemoteTargetExistsException()
            -1 -> throw IOException("SSH connection was lost while publishing $displayPath")
            else -> throw IOException(
                "Failed to publish $displayPath: " +
                    result.stderr.trim().ifEmpty { "exit code ${result.exitCode}" }
            )
        }
    }

    // 远程登录 shell 不一定是 POSIX shell, 统一交给探测到的 shell 执行;
    // 命令通过位置参数传入, eval "$2" 对命令文本只求值一次;
    // 若工作区存在 .py_packages，将其尾部追加到 PYTHONPATH / PATH（不覆盖用户 ~/.local，也不全局开启 PIP_BREAK_SYSTEM_PACKAGES）
    private fun buildRemoteExecCommand(shell: String, workingDir: String, command: String): String =
        listOf(
            "env",
            "CI=true",
            "NO_COLOR=1",
            "PAGER=cat",
            shell,
            "-l",
            "-c",
            "if [ -d \"\$3/.py_packages\" ]; then PYTHONPATH=\"\${PYTHONPATH:+\$PYTHONPATH:}\$3/.py_packages\"; export PYTHONPATH; fi; " +
                "if [ -d \"\$3/.py_packages/bin\" ]; then PATH=\"\$PATH:\$3/.py_packages/bin\"; export PATH; fi; " +
                "cd -- \"\$1\" && eval \"\$2\"",
            "rikkahub",
            workingDir,
            command,
            workspaceDir,
        ).joinToString(" ") { it.shellQuote() }

    private fun buildTrackedRemoteExecCommand(
        shell: String,
        workingDir: String,
        command: String,
        pidFile: String,
    ): String = listOf(
        "env",
        "CI=true",
        "NO_COLOR=1",
        "PAGER=cat",
        shell,
        "-l",
        "-c",
        "echo \"\$\$\" > \"\$3\"; trap 'rm -f \"\$3\"' EXIT; " +
            "if [ -d \"\$4/.py_packages\" ]; then PYTHONPATH=\"\${PYTHONPATH:+\$PYTHONPATH:}\$4/.py_packages\"; export PYTHONPATH; fi; " +
            "if [ -d \"\$4/.py_packages/bin\" ]; then PATH=\"\$PATH:\$4/.py_packages/bin\"; export PATH; fi; " +
            "cd -- \"\$1\" && eval \"\$2\"",
        "rikkahub",
        workingDir,
        command,
        pidFile,
        workspaceDir,
    ).joinToString(" ") { it.shellQuote() }

    // 递归终止记录的 shell PID 及其所有远端子进程（兼容 Linux / macOS / BusyBox）
    private fun buildRemoteTreeKillCommand(pidFile: String): String {
        val quoted = pidFile.shellQuote()
        return """
            if [ -f $quoted ]; then
              p=${'$'}(cat $quoted 2>/dev/null)
              rm -f $quoted
              if [ -n "${'$'}p" ]; then
                kill_tree() {
                  for c in ${'$'}(ps -eo pid=,ppid= 2>/dev/null | awk -v pp="${'$'}1" '${'$'}2 == pp { print ${'$'}1 }'); do
                    kill_tree "${'$'}c"
                  done
                  kill -KILL "${'$'}1" 2>/dev/null || true
                }
                kill_tree "${'$'}p"
              fi
            fi
        """.trimIndent()
    }

    /** 打开交互式终端: 在工作目录下启动用户的登录 shell */
    fun openShell(columns: Int, rows: Int): SshShell =
        pool.openShell(id, config) { connection, onClose ->
            connection.ensureDir(workspaceDir)
            // 外层交给探测到的 POSIX shell 解析, 再 exec 用户自己的登录 shell ($SHELL 缺失时退回探测结果)
            val remoteCommand = listOf(
                connection.shell,
                "-c",
                "cd -- \"\$1\"; exec \"\${SHELL:-\$0}\" -l",
                connection.shell,
                workspaceDir,
            ).joinToString(" ") { it.shellQuote() }
            connection.openShell(remoteCommand, columns, rows, onClose)
        }

    /** 文件区操作前确保远程工作目录存在, 和本地工作区自动创建目录的行为一致 */
    private fun <T> withSftp(area: WorkspaceStorageArea, retry: Boolean, block: (ChannelSftp) -> T): T =
        pool.use(id, config, retry) { connection ->
            if (area == WorkspaceStorageArea.FILES) connection.ensureDir(workspaceDir)
            connection.sftp(block)
        }

    private fun areaRoot(area: WorkspaceStorageArea): String = when (area) {
        WorkspaceStorageArea.FILES -> workspaceDir
        WorkspaceStorageArea.LINUX -> "/"
    }

    private fun resolve(area: WorkspaceStorageArea, path: String): String {
        val root = areaRoot(area)
        val relative = path.replace('\\', '/').trim().trimStart('/')
        val resolved = normalizeAbsolute(if (relative.isEmpty()) root else "$root/$relative")
        require(root == "/" || resolved == root || resolved.startsWith("$root/")) {
            "Path escapes workspace root: $path"
        }
        return resolved
    }

    private fun relativePath(area: WorkspaceStorageArea, path: String): String =
        path.removePrefix(areaRoot(area)).trimStart('/')

    companion object {
        private const val REMOTE_KILL_TIMEOUT_MS = 2_000L
        private const val PUBLISH_TIMEOUT_MS = 30_000L
        private const val ENV_PROBE_TIMEOUT_MS = 5_000L
        private const val EXIT_TARGET_EXISTS = 17

        private val PUBLISH_SCRIPT = $$"""
            if [ "$3" = 1 ]; then
              mv -f "$1" "$2"
              exit $?
            fi
            if ln "$1" "$2" 2>/dev/null; then
              rm -f "$1"
              exit $?
            fi
            if [ -e "$2" ] || [ -L "$2" ]; then exit 17; fi
            mv "$1" "$2"
        """.trimIndent()

        /** 不需要连接即可得到的目录约定, 供界面展示路径使用 */
        fun layoutOf(remoteDir: String): WorkspaceLayout {
            val workspaceDir = normalizeAbsolute(remoteDir)
            return WorkspaceLayout(
                workspaceDir = workspaceDir,
                writableRoots = listOf(workspaceDir, "/tmp"),
            )
        }
    }

    private fun ChannelSftp.requireStat(path: String, displayPath: String): SftpATTRS =
        try {
            statOrNull(path)
        } catch (e: SftpException) {
            throw e.wrap(displayPath)
        } ?: throw IllegalArgumentException("Path does not exist: $displayPath")

    private fun ChannelSftp.requireFile(path: String, displayPath: String): SftpATTRS {
        val attrs = try {
            statOrNull(path)
        } catch (e: SftpException) {
            throw e.wrap(displayPath)
        } ?: throw IllegalArgumentException("File does not exist: $displayPath")
        require(attrs.isReg) { "Path is not a file: $displayPath" }
        return attrs
    }

    private fun ChannelSftp.export(path: String, displayPath: String, outputStream: OutputStream) {
        requireFile(path, displayPath)
        outputStream.use { get(path.sftpQuote(), it) }
    }

    private fun ChannelSftp.resolveConflict(path: String): String {
        val parent = path.parentPath()
        val name = path.fileName()
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isNotEmpty() && stem != name) ".$it" else "" }
        var n = 1
        var candidate: String
        do {
            candidate = parent.child("$stem ($n)$ext")
            n++
        } while (statOrNull(candidate) != null)
        return candidate
    }

    private fun ChannelSftp.deleteRecursively(dir: String) {
        ls(dir.sftpQuote())
            .filter { it.filename != "." && it.filename != ".." }
            .forEach { entry ->
                val child = dir.child(entry.filename)
                if (entry.attrs.isDir && !entry.attrs.isLink) {
                    deleteRecursively(child)
                } else {
                    rm(child.sftpQuote())
                }
            }
        rmdir(dir.sftpQuote())
    }

    private fun SftpATTRS.toEntry(path: String, name: String, isDirectory: Boolean = isDir) = WorkspaceFileEntry(
        path = path,
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isReg) size else 0L,
        // SFTP v3 的 mtime 是无符号 32 位秒数
        updatedAt = (mTime.toLong() and 0xFFFFFFFFL) * 1_000L,
    )

    private fun SftpException.wrap(displayPath: String): IOException = when (id) {
        ChannelSftp.SSH_FX_PERMISSION_DENIED -> IOException("Permission denied: $displayPath", this)
        else -> IOException("SFTP error on $displayPath: $message", this)
    }
}

private class RemoteTargetExistsException : IOException()

/** 按字面规范化绝对路径: 去掉 . 和多余的 /, 解析 .., 不跟随软链 */
internal fun normalizeAbsolute(path: String): String {
    val normalized = path.replace('\\', '/').trim()
    require(normalized.startsWith("/")) { "Path must be absolute: $path" }
    require(!normalized.contains('\u0000')) { "Path contains invalid character" }
    val segments = ArrayDeque<String>()
    normalized.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}

private fun String.child(name: String): String = if (this == "/") "/$name" else "$this/$name"

private fun String.parentPath(): String = substringBeforeLast('/').ifEmpty { "/" }

private fun String.fileName(): String = substringAfterLast('/').ifEmpty { "/" }
