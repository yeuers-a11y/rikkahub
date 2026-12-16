package me.rerere.workspace

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.TreeSet
import kotlin.io.path.name

class WorkspaceFileSystem(
    private val config: WorkspaceConfig = WorkspaceConfig(),
) {
    fun list(root: File, path: String = ""): List<WorkspaceFileEntry> {
        val dir = resolvePath(root, path)
        require(dir.exists()) { "Path does not exist: $path" }
        require(dir.isDirectory) { "Path is not a directory: $path" }
        val limit = config.maxListEntries
        if (limit <= 0) return emptyList()

        // 大目录不能先完整排序再截断；只保留排在前面的有限条目，枚举期间的内存随上限而不是目录大小增长。
        val entries = TreeSet(
            compareBy<File> { !it.isDirectory }
                .thenBy { it.name.lowercase() }
                .thenBy { it.name },
        )
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                val file = path.toFile()
                if (!file.name.startsWith(ATOMIC_STAGING_PREFIX)) {
                    entries += file
                    if (entries.size > limit) entries.pollLast()
                }
            }
        }
        return entries.map { it.toEntry(root) }
    }

    fun readText(root: File, path: String, charset: Charset = StandardCharsets.UTF_8): String {
        val file = resolvePath(root, path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        require(file.length() <= config.maxReadBytes) {
            "File is too large to read: ${file.length()} bytes"
        }
        return file.readText(charset)
    }

    fun writeText(
        root: File,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry {
        val bytes = text.toByteArray(charset)
        require(bytes.size <= config.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes"
        }
        val file = resolvePath(root, path)
        require(!file.exists() || overwrite) { "File already exists: $path" }
        require(!file.exists() || file.isFile) { "Path is not a file: $path" }
        val staging = createStagingFile(file)
        try {
            FileOutputStream(staging).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            commitStaging(staging, file, overwrite)
        } finally {
            staging.delete()
        }
        return file.toEntry(root)
    }

    fun importBytes(root: File, path: String, inputStream: InputStream): WorkspaceFileEntry {
        val file = resolvePath(root, path)
        val staging = createStagingFile(file)
        try {
            inputStream.use { input ->
                FileOutputStream(staging).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            var target = if (file.exists()) resolveConflict(file) else file
            while (true) {
                try {
                    commitStaging(staging, target, overwrite = false)
                    return target.toEntry(root)
                } catch (_: FileAlreadyExistsException) {
                    target = resolveConflict(file)
                }
            }
        } finally {
            staging.delete()
        }
    }

    private fun resolveConflict(file: File): File {
        val stem = file.nameWithoutExtension
        val ext = file.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        var n = 1
        var candidate: File
        do {
            candidate = File(file.parentFile, "$stem ($n)$ext")
            n++
        } while (candidate.exists())
        return candidate
    }

    fun delete(root: File, path: String, recursive: Boolean = false): Boolean {
        require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
        val file = resolvePath(root, path)
        if (!file.exists()) return false
        return if (file.isDirectory) {
            require(recursive) { "Directory delete requires recursive = true" }
            file.deleteRecursively()
        } else {
            file.delete()
        }
    }

    fun move(root: File, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry {
        require(source.isNotBlank() && source != ".") { "Refusing to move workspace root" }
        val sourceFile = resolvePath(root, source)
        val targetFile = resolvePath(root, target)
        require(sourceFile.exists()) { "Source does not exist: $source" }
        require(targetFile != root.canonicalFile) { "Refusing to replace workspace root" }
        val sourcePath = sourceFile.toPath()
        val targetPath = targetFile.toPath()
        require(targetPath == sourcePath || !targetPath.startsWith(sourcePath)) {
            "Cannot move $source into itself"
        }
        if (targetFile.exists()) {
            require(overwrite) { "Target already exists: $target" }
            if (targetFile == sourceFile) return sourceFile.toEntry(root)
        }
        targetFile.parentFile?.mkdirs()

        // 覆盖目录不能先递归删除：搬运失败时用户会同时失去原文件和目标文件。
        // 先把目标原子挪到同目录下的隐藏备份，成功后再删备份，失败则把备份挪回去。
        val backup = if (targetFile.exists()) {
            createBackupFile(targetFile).also {
                atomicMove(targetFile, it)
            }
        } else {
            null
        }
        try {
            atomicMove(sourceFile, targetFile)
        } catch (e: Exception) {
            if (backup != null) {
                try {
                    atomicMove(backup, targetFile)
                } catch (restoreError: Exception) {
                    e.addSuppressed(restoreError)
                }
            }
            throw e
        }
        // 移动已经成功，删不掉旧目标的备份不能再报失败（调用方会以为没移动而重试）；
        // 备份是隐藏的 .l2s. 文件，列表里看不到，启动时的 sweepStaleStagingFiles 会清掉
        backup?.deleteRecursively()
        return targetFile.toEntry(root)
    }

    fun glob(root: File, pattern: String, path: String = ""): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        val rootPath = root.canonicalFile.toPath()
        return walk(start) { paths ->
            paths
                .filter { !Files.isSymbolicLink(it) }
                .filter { Files.isRegularFile(it) || Files.isDirectory(it) }
                .filter { !it.toFile().name.startsWith(ATOMIC_STAGING_PREFIX) }
                .filter { matcher.matches(rootPath.relativize(it).normalizeForMatch()) }
                .take(config.maxListEntries)
                .map { it.toFile().toEntry(root) }
                .toList()
        }
    }

    fun grep(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> {
        require(query.isNotBlank()) { "Search query is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob
            ?.takeIf { it.isNotBlank() }
            ?.let { FileSystems.getDefault().getPathMatcher("glob:$it") }
        val rootPath = root.canonicalFile.toPath()

        val results = mutableListOf<WorkspaceSearchMatch>()
        if (config.maxSearchResults <= 0) return results
        Files.walk(start.toPath()).use { stream ->
            val iterator = stream.iterator()
            while (results.size < config.maxSearchResults && iterator.hasNext()) {
                val path = iterator.next()
                if (Files.isSymbolicLink(path) ||
                    !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                ) {
                    continue
                }
                val file = path.toFile()
                if (file.name.startsWith(ATOMIC_STAGING_PREFIX)) continue
                if (includeMatcher != null &&
                    !includeMatcher.matches(rootPath.relativize(path).normalizeForMatch())
                ) {
                    continue
                }
                if (file.length() > config.maxReadBytes) continue
                file.useLines(StandardCharsets.UTF_8) { lines ->
                    lines.forEachIndexed { index, line ->
                        if (results.size >= config.maxSearchResults) return@useLines
                        if (matcher.containsMatchIn(line)) {
                            results += WorkspaceSearchMatch(
                                path = file.relativePath(root),
                                line = index + 1,
                                text = line,
                            )
                        }
                    }
                }
            }
        }
        return results
    }

    private fun <T> walk(start: File, block: (Sequence<Path>) -> T): T =
        Files.walk(start.toPath()).use { stream ->
            block(stream.iterator().asSequence())
        }

    private fun createStagingFile(target: File): File {
        val parent = target.parentFile ?: throw IllegalArgumentException("Path has no parent: $target")
        check(parent.isDirectory || parent.mkdirs()) {
            "Cannot create parent directory: ${parent.path}"
        }
        return Files.createTempFile(parent.toPath(), ATOMIC_STAGING_PREFIX, ".part").toFile()
    }

    private fun createBackupFile(target: File): File {
        val parent = target.parentFile ?: throw IllegalArgumentException("Path has no parent: $target")
        val backup = Files.createTempFile(parent.toPath(), "${ATOMIC_STAGING_PREFIX}old.", ".part").toFile()
        check(backup.delete()) { "Cannot reserve backup path for: ${target.path}" }
        return backup
    }

    private fun commitStaging(staging: File, target: File, overwrite: Boolean) {
        if (overwrite) {
            try {
                Files.move(
                    staging.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                // 宁可不写，也不能退回到直接截断目标文件；失败时原文件和完整暂存文件都还在。
                throw IOException("Atomic file replacement is not supported: ${target.path}")
            }
        } else {
            Files.move(staging.toPath(), target.toPath())
        }
    }

    private fun atomicMove(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            throw IOException("Atomic move is not supported between ${source.path} and ${target.path}")
        }
    }

    private fun resolvePath(root: File, path: String): File {
        root.mkdirs()
        val normalized = path
            .replace('\\', '/')
            .trim()
            .trimStart('/')
            .ifBlank { "." }
        require(!normalized.contains('\u0000')) { "Path contains invalid character" }

        val rootFile = root.canonicalFile
        val target = if (normalized == ".") rootFile else File(rootFile, normalized).canonicalFile
        val rootPath = rootFile.path
        val targetPath = target.path
        require(targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            "Path escapes workspace root: $path"
        }
        return target
    }

    fun resolve(root: File, path: String): File = resolvePath(root, path)

    private fun File.toEntry(root: File): WorkspaceFileEntry = WorkspaceFileEntry(
        path = relativePath(root),
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isFile) length() else 0L,
        updatedAt = lastModified(),
    )

    private fun File.relativePath(root: File): String {
        val rootCanonical = root.canonicalFile
        val parentCanonical = (parentFile ?: rootCanonical).canonicalFile
        return File(parentCanonical, name).relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
    }

    private fun Path.normalizeForMatch(): Path =
        FileSystems.getDefault().getPath(relativeToString())

    private fun Path.relativeToString(): String =
        joinToString("/") { it.name }
}
