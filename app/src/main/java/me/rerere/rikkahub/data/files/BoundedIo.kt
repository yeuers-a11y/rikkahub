package me.rerere.rikkahub.data.files

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private const val TEMP_FILE_COPY_RESERVE_BYTES = 32L * 1024 * 1024
private const val COPY_BUFFER_BYTES = 64 * 1024

/** Read an untrusted stream without ever buffering more than [maxBytes]. */
internal fun InputStream.readBytesAtMost(maxBytes: Long, description: String): ByteArray {
    require(maxBytes in 0..Int.MAX_VALUE) { "Invalid byte limit: $maxBytes" }
    val output = ByteArrayOutputStream(minOf(maxBytes, 64L * 1024).toInt())
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        if (read > maxBytes - total) {
            throw IOException("$description exceeds the $maxBytes byte limit")
        }
        output.write(buffer, 0, read)
        total += read
    }
    return output.toByteArray()
}

/**
 * Copy streaming data to a temporary file without consuming all free space. New files are removed
 * on any failure, and cancellation is checked between chunks.
 */
internal suspend fun InputStream.copyToTempFile(
    directory: File,
    prefix: String,
    suffix: String,
    description: String,
): File = withContext(Dispatchers.IO) {
    check(directory.isDirectory || directory.mkdirs()) {
        "Cannot create temporary directory: ${directory.path}"
    }
    val target = File.createTempFile(prefix, suffix, directory)
    try {
        FileOutputStream(target).use { output ->
            copyToLimited(
                output = output,
                maxBytes = tempFileByteBudget(directory),
                description = description,
            )
        }
        target
    } catch (e: Throwable) {
        target.delete()
        throw e
    }
}

/**
 * Stream into an existing destination while keeping a reserve of free space in [directory].
 * The caller owns the destination and decides whether to delete a partial file.
 */
internal suspend fun InputStream.copyToLimited(
    output: OutputStream,
    maxBytes: Long,
    description: String,
) {
    require(maxBytes >= 0) { "Invalid byte budget: $maxBytes" }
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = read(buffer)
        if (read < 0) break
        if (read > maxBytes - total) {
            throw IOException("$description does not fit in the available disk budget")
        }
        if (read > 0) {
            output.write(buffer, 0, read)
            total += read
        }
    }
}

internal fun tempFileByteBudget(directory: File): Long {
    val available = directory.usableSpace
    if (available <= 0L) return 0L
    val reserve = minOf(TEMP_FILE_COPY_RESERVE_BYTES, available / 4)
    return available - reserve
}
