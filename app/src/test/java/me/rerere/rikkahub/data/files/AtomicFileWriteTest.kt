package me.rerere.rikkahub.data.files

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AtomicFileWriteTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun failedWriteLeavesExistingFileAndNoStagingFile() {
        val target = File(tempFolder.root, "existing.txt").apply { writeText("original") }

        assertThrows(IOException::class.java) {
            writeFileAtomically(target) { output ->
                output.write("partial".toByteArray())
                throw IOException("disk full")
            }
        }

        assertEquals("original", target.readText())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }

    @Test
    fun failedWriteDoesNotCreateNewTarget() {
        val target = File(tempFolder.root, "nested/new.txt")

        assertThrows(IOException::class.java) {
            writeFileAtomically(target) { output ->
                output.write(1)
                throw IOException("source disconnected")
            }
        }

        assertFalse(target.exists())
        assertTrue(target.parentFile.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }

    @Test
    fun successfulWriteReplacesWholeFile() {
        val target = File(tempFolder.root, "data.bin").apply { writeText("old content") }

        writeFileAtomically(target) { it.write("new".toByteArray()) }

        assertEquals("new", target.readText())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }

    @Test
    fun writerThatClosesStreamStillPublishes() {
        val target = File(tempFolder.root, "closed.txt")

        writeFileAtomically(target) { output ->
            output.use { it.write("summary".toByteArray()) }
        }

        assertEquals("summary", target.readText())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }

    @Test
    fun suspendingWriterThatClosesStreamStillPublishes() = runBlocking {
        val target = File(tempFolder.root, "export.bin")

        writeFileAtomicallySuspending(target) { output ->
            output.use { it.write(byteArrayOf(1, 2, 3)) }
        }

        assertEquals(listOf<Byte>(1, 2, 3), target.readBytes().toList())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }
}
