package me.rerere.rikkahub.data.skills

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillZipArchiveTest {
    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun read(
        bytes: ByteArray,
        maxFiles: Int = 10,
        maxTotalBytes: Long = 1_024,
    ): Map<String, ByteArray> = SkillZipArchive.read(
        bytes = bytes,
        maxFiles = maxFiles,
        maxTotalBytes = maxTotalBytes,
        normalizePath = { it.replace('\\', '/').trimStart('/').takeUnless { path -> ".." in path.split('/') } },
    )

    @Test
    fun `cumulative unpacked size is bounded`() {
        val bytes = zip(listOf("a" to ByteArray(8), "b" to ByteArray(8)))
        assertThrows(IOException::class.java) { read(bytes, maxTotalBytes = 10) }
    }

    @Test
    fun `excessive file counts are rejected`() {
        val tooMany = zip(listOf("a" to ByteArray(1), "b" to ByteArray(1)))
        assertThrows(IOException::class.java) { read(tooMany, maxFiles = 1) }
    }

    @Test
    fun `directory entries do not count toward the file limit`() {
        val bytes = zip(
            listOf(
                "skill/" to ByteArray(0),
                "skill/scripts/" to ByteArray(0),
                "skill/SKILL.md" to byteArrayOf(1),
                "skill/scripts/run.sh" to byteArrayOf(2),
            )
        )
        val files = read(bytes, maxFiles = 2)
        assertEquals(setOf("skill/SKILL.md", "skill/scripts/run.sh"), files.keys)
    }

    @Test
    fun `parent directory paths are rejected`() {
        val bytes = zip(listOf("../evil" to byteArrayOf(1)))
        assertThrows(IOException::class.java) { read(bytes) }
    }

    @Test
    fun `safe entries are unpacked`() {
        val bytes = zip(listOf("dir/a" to byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2, 3), read(bytes)["dir/a"])
    }
}
