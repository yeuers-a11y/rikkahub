package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class RestoreExtractionBudgetTest {
    @Test
    fun `streamed expansion stops at the byte budget`() = runBlocking {
        val budget = RestoreExtractionBudget(maxTotalBytes = 1_024, maxEntries = 2)
        val output = ByteArrayOutputStream()
        budget.startEntry()

        assertThrows(IOException::class.java) {
            runBlocking {
                budget.copy(ByteArrayInputStream(ByteArray(4_096)), output, declaredSize = -1)
            }
        }
        assertEquals(1_024, output.size())
    }

    @Test
    fun `declared oversized entry is rejected before writing`() = runBlocking {
        val budget = RestoreExtractionBudget(maxTotalBytes = 1_024)
        val output = ByteArrayOutputStream()
        budget.startEntry()

        assertThrows(IOException::class.java) {
            runBlocking {
                budget.copy(ByteArrayInputStream(ByteArray(1)), output, declaredSize = 10_000)
            }
        }
        assertEquals(0, output.size())
    }

    @Test
    fun `entry count is bounded`() {
        val budget = RestoreExtractionBudget(maxTotalBytes = 1_024, maxEntries = 2)
        budget.startEntry()
        budget.startEntry()
        assertThrows(IOException::class.java) { budget.startEntry() }
    }

    @Test
    fun `archive ratio and free disk space both cap expansion`() = runBlocking {
        val ratioCapped = RestoreExtractionBudget.forArchive(archiveBytes = 1_024, availableBytes = Long.MAX_VALUE)
        val ratioOutput = ByteArrayOutputStream()
        ratioCapped.startEntry()
        assertThrows(IOException::class.java) {
            runBlocking {
                ratioCapped.copy(
                    ByteArrayInputStream(ByteArray(1)),
                    ratioOutput,
                    declaredSize = 257L * 1024 * 1024,
                )
            }
        }
        assertEquals(0, ratioOutput.size())

        // 压缩比 100 倍的正常备份不能被比例上限拒绝
        val compressible = RestoreExtractionBudget.forArchive(
            archiveBytes = 10L * 1024 * 1024,
            availableBytes = Long.MAX_VALUE,
        )
        compressible.startEntry()
        compressible.copy(
            ByteArrayInputStream(ByteArray(1)),
            ByteArrayOutputStream(),
            declaredSize = 1_000L * 1024 * 1024,
        )

        val diskCapped = RestoreExtractionBudget.forArchive(
            archiveBytes = 100L * 1024 * 1024,
            availableBytes = 40L * 1024 * 1024,
        )
        val diskOutput = ByteArrayOutputStream()
        diskCapped.startEntry()
        assertThrows(IOException::class.java) {
            runBlocking {
                diskCapped.copy(
                    ByteArrayInputStream(ByteArray(9 * 1024 * 1024)),
                    diskOutput,
                    declaredSize = -1,
                )
            }
        }
        assertEquals(8 * 1024 * 1024, diskOutput.size())
    }
}
