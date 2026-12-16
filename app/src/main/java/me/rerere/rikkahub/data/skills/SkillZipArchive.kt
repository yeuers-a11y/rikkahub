package me.rerere.rikkahub.data.skills

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

internal object SkillZipArchive {
    fun read(
        bytes: ByteArray,
        maxFiles: Int,
        maxTotalBytes: Long,
        normalizePath: (String) -> String?,
    ): LinkedHashMap<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                try {
                    entryCount++
                    if (entryCount > maxFiles) {
                        throw IOException("Skill zip exceeds the $maxFiles file limit")
                    }
                    if (entry.isDirectory) continue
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
