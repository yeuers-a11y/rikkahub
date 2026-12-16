package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread

class BoundedLogPumpTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun capsLogAndKeepsDrainingAfterLimit() {
        val input = PipedInputStream(1024)
        val output = PipedOutputStream(input)
        val writer = thread {
            output.use { stream ->
                repeat(1024) { stream.write(ByteArray(1024) { 'x'.code.toByte() }) }
            }
        }
        val log = File(tempFolder.root, "bounded.log")

        val pump = BoundedLogPump(input, log, maxBytes = 256)
        pump.await(3_000)
        writer.join(3_000)

        assertFalse("writer must not stay blocked after the log cap is reached", writer.isAlive)
        assertTrue(log.length() <= 256)
        assertTrue(log.readText().startsWith("x"))
        assertTrue(log.readText().contains("[output truncated at 256 bytes]"))
    }

    @Test
    fun shortOutputIsStoredVerbatim() {
        val log = File(tempFolder.root, "short.log")

        val pump = BoundedLogPump("short output".byteInputStream(), log, maxBytes = 256)
        pump.await(3_000)

        assertEquals("short output", log.readText())
    }
}
