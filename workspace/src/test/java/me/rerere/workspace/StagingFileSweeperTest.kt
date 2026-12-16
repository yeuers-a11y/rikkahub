package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StagingFileSweeperTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val now = 10L * 24 * 60 * 60 * 1000

    private fun File.aged(ageMs: Long): File = apply { setLastModified(now - ageMs) }

    @Test
    fun `old staging files and backup directories are removed`() {
        val root = tempFolder.newFolder("files")
        val nested = File(root, "upload/a").apply { mkdirs() }
        val oldPart = File(nested, ".l2s.123.part").apply { writeText("x") }.aged(DEFAULT_STAGING_MAX_AGE_MS + 1_000)
        val freshPart = File(nested, ".l2s.456.part").apply { writeText("x") }.aged(1_000)
        val oldBackup = File(root, ".l2s.old.789.part").apply { mkdirs() }
        File(oldBackup, "inner.txt").writeText("x")
        oldBackup.aged(DEFAULT_STAGING_MAX_AGE_MS + 1_000)
        val userFile = File(nested, "note.txt").apply { writeText("keep") }.aged(DEFAULT_STAGING_MAX_AGE_MS + 1_000)
        val notPart = File(nested, ".l2s.notes").apply { writeText("keep") }.aged(DEFAULT_STAGING_MAX_AGE_MS + 1_000)

        val deleted = sweepStaleStagingFiles(root, nowMs = now)

        assertEquals(2, deleted)
        assertFalse(oldPart.exists())
        assertFalse(oldBackup.exists())
        assertTrue(freshPart.exists())
        assertTrue(userFile.exists())
        assertTrue(notPart.exists())
    }

    @Test
    fun `skipped top level directories are left alone`() {
        val root = tempFolder.newFolder("files")
        val skipped = File(root, "workspaces").apply { mkdirs() }
        val inside = File(skipped, ".l2s.1.part").apply { writeText("x") }.aged(DEFAULT_STAGING_MAX_AGE_MS + 1_000)

        val deleted = sweepStaleStagingFiles(root, nowMs = now, skipDirNames = setOf("workspaces"))

        assertEquals(0, deleted)
        assertTrue(inside.exists())
    }
}
