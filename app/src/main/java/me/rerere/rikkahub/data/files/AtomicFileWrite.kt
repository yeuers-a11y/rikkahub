package me.rerere.rikkahub.data.files

import me.rerere.workspace.ATOMIC_STAGING_PREFIX
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption


/** 把完整内容写到同目录暂存文件，落盘后用一次原子替换发布；失败时原文件不受影响。 */
internal fun writeFileAtomically(
    target: File,
    write: (FileOutputStream) -> Unit,
) {
    val staging = createStagingFile(target)
    try {
        FileOutputStream(staging).use { output ->
            write(output)
            output.fd.sync()
        }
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
        FileOutputStream(staging).use { output ->
            write(output)
            output.fd.sync()
        }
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
