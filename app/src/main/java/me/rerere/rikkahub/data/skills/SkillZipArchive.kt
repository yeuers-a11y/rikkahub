package me.rerere.rikkahub.data.skills

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

internal object SkillZipArchive {
    private const val MIN_ENTRY_LIMIT = 1_024

    fun read(
        bytes: ByteArray,
        maxFiles: Int,
        maxTotalBytes: Long,
        normalizePath: (String) -> String?,
    ): LinkedHashMap<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        var fileCount = 0
        var entryCount = 0
        // 目录条目不算文件数，否则层级深的正常技能包会被误判超限；总条目数另设宽松上限，挡住塞满空目录的包
        val maxEntries = maxOf(maxFiles * 4, MIN_ENTRY_LIMIT)
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                try {
                    entryCount++
                    if (entryCount > maxEntries) {
                        throw IOException("Skill zip exceeds the $maxEntries entry limit")
                    }
                    if (entry.isDirectory) continue
                    fileCount++
                    if (fileCount > maxFiles) {
                        throw IOException("Skill zip exceeds the $maxFiles file limit")
                    }
                    val path = normalizePath(entry.name)
                        ?: throw IOException("Unsafe zip entry path: ${entry.name}")
                    if (path in files) {
                        throw IOException("Duplicate zip entry: $path")
                    }
                    if (entry.size > maxTotalBytes - totalBytes) {
                        throw IOException("Skill zip exceeds the $maxTotalBytes byte unpacked limit")
                    }
                    val output = ByteArrayOutputStream()
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        if (read > maxTotalBytes - totalBytes) {
                            throw IOException("Skill zip exceeds the $maxTotalBytes byte unpacked limit")
                        }
                        output.write(buffer, 0, read)
                        totalBytes += read
                    }
                    files[path] = output.toByteArray()
                } finally {
                    zip.closeEntry()
                }
            }
        }
        return files
    }
}
