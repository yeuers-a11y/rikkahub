package me.rerere.rikkahub.data.sync

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException

private const val ERROR_BODY_BYTES = 16 * 1024
internal const val MAX_SYNC_XML_BYTES = 16 * 1024 * 1024

internal suspend fun HttpResponse.bodyTextAtMost(
    maxBytes: Int,
    description: String,
): String = bodyAsChannel().readBytesAtMost(maxBytes, description).toString(Charsets.UTF_8)

internal suspend fun HttpResponse.errorBodyText(): String {
    return try {
        bodyAsChannel().readPrefix(ERROR_BODY_BYTES).toString(Charsets.UTF_8)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ""
    }
}

private suspend fun ByteReadChannel.readBytesAtMost(maxBytes: Int, description: String): ByteArray {
    val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = readAvailable(buffer)
        if (read < 0) break
        if (read > maxBytes - total) {
            throw IOException("$description exceeds the $maxBytes byte limit")
        }
        if (read > 0) {
            output.write(buffer, 0, read)
            total += read
        }
    }
    return output.toByteArray()
}

private suspend fun ByteReadChannel.readPrefix(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
    val buffer = ByteArray(8 * 1024)
    var remaining = maxBytes
    while (remaining > 0) {
        currentCoroutineContext().ensureActive()
        val read = readAvailable(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        if (read > 0) {
            output.write(buffer, 0, read)
            remaining -= read
        }
    }
    return output.toByteArray()
}
