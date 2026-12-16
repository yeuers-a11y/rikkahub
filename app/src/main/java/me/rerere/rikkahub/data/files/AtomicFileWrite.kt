package me.rerere.rikkahub.data.files

import me.rerere.workspace.ATOMIC_STAGING_PREFIX
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption


/** 把完整内容写到同目录暂存文件，落盘后用一次原子替换发布；失败时原文件不受影响。 */
internal fun writeFileAtomically(
    target: File,
    write: (FileOutputStream) -> Unit,
) {
    val staging = createStagingFile(target)
    try {
        FileOutputStream(staging).use { output -> write(output) }
        syncStaging(staging)
        publishStaging(staging, target)
    } finally {
        staging.delete()
    }
}

internal suspend fun writeFileAtomicallySuspending(
    target: File,
    write: suspend (FileOutputStream) -> Unit,
) {
    val staging = createStagingFile(target)
    try {
        FileOutputStream(staging).use { output -> write(output) }
        syncStaging(staging)
        publishStaging(staging, target)
    } finally {
        staging.delete()
    }
}

private fun createStagingFile(target: File): File {
    val parent = target.parentFile ?: throw IOException("File has no parent: ${target.path}")
    if (!parent.isDirectory && !parent.mkdirs()) {
        throw IOException("Cannot create parent directory: ${parent.path}")
    }
    return Files.createTempFile(parent.toPath(), ATOMIC_STAGING_PREFIX, ".part").toFile()
}

/**
 * 写入回调可能自己关闭输出流（如工作区 exportAbsoluteFile 用 use 包住拷贝），
 * 关闭后再调 fd.sync() 会抛 SyncFailedException("sync failed")。
 * 因此写完后另开一个句柄落盘：fsync 作用于文件本身，与用哪个描述符无关。
 */
private fun syncStaging(staging: File) {
    FileChannel.open(staging.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
}

private fun publishStaging(staging: File, target: File) {
    try {
        Files.move(
            staging.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        throw IOException("Atomic file replacement is not supported: ${target.path}")
    }
}
