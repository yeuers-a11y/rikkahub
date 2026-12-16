package me.rerere.rikkahub.data.files

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class BoundedIoTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `stream within limit is returned intact`() {
        val bytes = ByteArray(4_096) { it.toByte() }
        assertArrayEquals(bytes, ByteArrayInputStream(bytes).readBytesAtMost(4_096, "test"))
    }

    @Test
    fun `stream beyond limit is rejected while reading`() {
        assertThrows(IOException::class.java) {
            ByteArrayInputStream(ByteArray(4_097)).readBytesAtMost(4_096, "test")
        }
    }

    @Test
    fun `limited copy rejects oversized input without reporting it as complete`() = runBlocking {
        val output = ByteArrayOutputStream()

        assertThrows(IOException::class.java) {
            runBlocking {
                ByteArrayInputStream(ByteArray(2_048)).copyToLimited(output, 1_024, "test")
            }
        }
        assertEquals(0, output.size())
    }

    @Test
    fun `temporary copy keeps data and removes failed files`() = runBlocking {
        val copied = ByteArrayInputStream("ok".toByteArray()).copyToTempFile(
            directory = tempFolder.root,
            prefix = "copy-",
            suffix = ".bin",
            description = "test",
        )
        assertArrayEquals("ok".toByteArray(), copied.readBytes())

        val failureDir = tempFolder.newFolder("failure")
        assertThrows(IOException::class.java) {
            runBlocking {
                object : InputStream() {
                    private var delivered = false

                    override fun read(): Int = throw IOException("connection lost")

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!delivered) {
                            delivered = true
                            b[off] = 1
                            return 1
                        }
                        throw IOException("connection lost")
                    }
                }.copyToTempFile(
                    directory = failureDir,
                    prefix = "failed-",
                    suffix = ".bin",
                    description = "test",
                )
            }
        }
        assertFalse(failureDir.listFiles().orEmpty().any { it.name.startsWith("failed-") })
        assertTrue(copied.exists())
    }
}
