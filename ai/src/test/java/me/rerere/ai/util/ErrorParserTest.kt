package me.rerere.ai.util

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.internal.http.RealResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ErrorParserTest {
    @Test
    fun `buildHttpFailureException extracts json error with status code and retry after`() {
        val response = responseOf(code = 429, retryAfter = "3")
        val body = """{"error":{"message":"Rate limit exceeded"}}"""

        val error = buildHttpFailureException(response, body) as HttpException

        assertEquals("Rate limit exceeded", error.message)
        assertEquals(429, error.statusCode)
        assertEquals(3000L, error.retryAfterMs)
    }

    @Test
    fun `buildHttpFailureException turns non-json gateway html into HttpException with status code`() {
        val response = responseOf(code = 502)
        val body = "<html><body><h1>502 Bad Gateway</h1></body></html>"

        val error = buildHttpFailureException(response, body) as HttpException

        assertEquals(502, error.statusCode)
        assertTrue(error.message!!.contains("HTTP 502"))
        assertTrue(error.message!!.contains("502 Bad Gateway"))
    }

    @Test
    fun `buildHttpFailureException preserves IOException cause when body is blank`() {
        val cause = IOException("Connection reset")

        val error = buildHttpFailureException(response = null, bodyRaw = null, cause = cause)

        assertSame(cause, error)
    }

    @Test
    fun `buildHttpFailureException produces HttpException when response has empty body and no cause`() {
        val response = responseOf(code = 503, message = "Service Unavailable")

        val error = buildHttpFailureException(response = response, bodyRaw = "", cause = null) as HttpException

        assertEquals(503, error.statusCode)
        assertEquals("HTTP 503: Service Unavailable", error.message)
    }

    @Test
    fun `stringSafe returns null instead of throwing when reading error body fails`() {
        val failingSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                throw IOException("Connection reset while reading error body")
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        val body = RealResponseBody("application/json", -1L, failingSource.buffer())

        assertNull(body.stringSafe())
    }

    private fun responseOf(
        code: Int,
        message: String = "Error",
        retryAfter: String? = null,
    ): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/v1/chat/completions").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(message)
        .apply {
            if (retryAfter != null) header("Retry-After", retryAfter)
        }
        .body("".toResponseBody("text/plain".toMediaType()))
        .build()
}
