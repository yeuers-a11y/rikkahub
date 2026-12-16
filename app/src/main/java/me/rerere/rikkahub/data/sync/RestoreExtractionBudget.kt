package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

// 数据库和 JSON 在备份里压缩比可以远超 32 倍（大量重复文本、空页），比例太紧会把正常的大备份当成炸弹拒绝。
// 真正兜底的是可用磁盘空间上限，这里只挡住明显异常的膨胀（deflate 的理论上限约 1000 倍）
private const val EXPANSION_RATIO = 256L
private const val MIN_EXPANDED_BYTES = 256L * 1024 * 1024
private const val DISK_RESERVE_BYTES = 32L * 1024 * 1024
private const val MAX_ARCHIVE_ENTRIES = 100_000
private const val COPY_BUFFER_BYTES = 64 * 1024
internal const val MAX_BACKUP_SETTINGS_BYTES = 16L * 1024 * 1024

/**
 * Bounds how much a restore archive may expand before it can exhaust storage or CPU.
 * Compressed media has a ratio near one while databases and JSON may compress much better,
 * so the archive-relative allowance has a floor and is also capped by currently free space.
 */
internal class RestoreExtractionBudget(
    private val maxTotalBytes: Long,
    private val maxEntries: Int = MAX_ARCHIVE_ENTRIES,
) {
    private var entryCount = 0
    private var extractedBytes = 0L

    fun startEntry() {
        entryCount++
        if (entryCount > maxEntries) {
            throw IOException("Backup contains more than $maxEntries entries")
        }
    }

    suspend fun copy(
        input: InputStream,
        output: OutputStream,
        declaredSize: Long,
    ) {
        if (declaredSize >= 0 && declaredSize > maxTotalBytes - extractedBytes) {
            throw IOException("Backup expands beyond the safe size limit")
        }
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            val remaining = maxTotalBytes - extractedBytes
            val toWrite = minOf(read.toLong(), remaining).toInt()
            output.write(buffer, 0, toWrite)
            extractedBytes += toWrite
            if (toWrite < read) {
                throw IOException("Backup expands beyond the safe size limit")
            }
        }
    }

    companion object {
        fun forArchive(archiveBytes: Long, availableBytes: Long): RestoreExtractionBudget {
            val proportional = if (archiveBytes > Long.MAX_VALUE / EXPANSION_RATIO) {
                Long.MAX_VALUE
            } else {
                archiveBytes * EXPANSION_RATIO
            }
            val expansionLimit = maxOf(MIN_EXPANDED_BYTES, proportional)
            val diskLimit = if (availableBytes > 0) {
                (availableBytes - DISK_RESERVE_BYTES).coerceAtLeast(0)
            } else {
                Long.MAX_VALUE
            }
            return RestoreExtractionBudget(minOf(expansionLimit, diskLimit))
        }
    }
}
