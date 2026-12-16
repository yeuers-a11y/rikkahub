package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** 原子写入用的同目录暂存/备份文件名前缀（`.l2s.*.part`、`.l2s.old.*.part`） */
const val ATOMIC_STAGING_PREFIX = ".l2s."
private const val ATOMIC_STAGING_SUFFIX = ".part"

/** 默认只清理一天前留下的暂存文件，不会碰到本进程正在写的 */
const val DEFAULT_STAGING_MAX_AGE_MS = 24L * 60 * 60 * 1000

/**
 * 清掉进程崩溃或被杀时原子写入没来得及删的暂存文件。
 * 只删名字符合 `.l2s.*.part` 且修改时间早于 [maxAgeMs] 的条目（备份可能是整个目录），不跟随符号链接。
 * [skipDirNames] 里的一级子目录整个跳过（比如体积很大的 rootfs）。返回删掉的条目数。
 */
fun sweepStaleStagingFiles(
    root: File,
    maxAgeMs: Long = DEFAULT_STAGING_MAX_AGE_MS,
    nowMs: Long = System.currentTimeMillis(),
    skipDirNames: Set<String> = emptySet(),
    maxDepth: Int = 16,
): Int {
    if (!root.isDirectory) return 0
    val rootPath = root.toPath()
    val cutoff = nowMs - maxAgeMs
    val stale = mutableListOf<Path>()

    fun isStale(path: Path, attrs: BasicFileAttributes): Boolean {
        val name = path.fileName?.toString() ?: return false
        return name.startsWith(ATOMIC_STAGING_PREFIX) &&
            name.endsWith(ATOMIC_STAGING_SUFFIX) &&
            attrs.lastModifiedTime().toMillis() < cutoff
    }

    Files.walkFileTree(
        rootPath,
        emptySet(),
        maxDepth,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == rootPath) return FileVisitResult.CONTINUE
                if (dir.parent == rootPath && dir.fileName.toString() in skipDirNames) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (isStale(dir, attrs)) {
                    stale.add(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isSymbolicLink && isStale(file, attrs)) stale.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        },
    )

    var deleted = 0
    for (path in stale) {
        val file = path.toFile()
        val isDirectory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        if (if (isDirectory) file.deleteRecursively() else file.delete()) deleted++
    }
    return deleted
}
