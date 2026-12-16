package me.rerere.workspace.ssh

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SshFileWriterTest {
    @get:Rule
    val server = SshTestServer()

    private val pool = SshConnectionPool()
    private val remoteDir get() = server.remoteDir

    @After
    fun tearDown() = pool.close()

    private fun backend(port: Int = server.port) = SshWorkspaceBackend(pool, "test", server.config(port))

    private fun permissions(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))

    private fun setPermissions(file: File, permissions: String) {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permissions))
    }

    /** 目标目录和服务器的临时目录里都没有留下写文件用的临时文件 */
    private fun assertNoTempFiles() {
        val deadline = System.currentTimeMillis() + 5_000
        fun leftovers() = server.tempDir.list().orEmpty().toList() +
            remoteDir.walk().filter { it.name.startsWith(".rikkahub-") }.map { it.path }
        while (leftovers().isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun uploadCutOffMidwayKeepsOriginal() {
        val file = File(remoteDir, "config.json").apply { writeText("original") }
        FlakyProxy(server.port).use { proxy ->
            val backend = backend(proxy.port)
            backend.shell()
            proxy.cutAfter(256 * 1024L)

            assertThrows(IOException::class.java) {
                backend.writeAbsoluteText(file.path, "x".repeat(LARGE), overwrite = true)
            }
            assertEquals("original", file.readText())
            assertNoTempFiles()

            // 网络恢复后照常写入
            proxy.reset()
            backend.writeAbsoluteText(file.path, "updated", overwrite = true)
            assertEquals("updated", file.readText())
        }
    }

    @Test
    fun interruptedUploadReturnsPromptlyAndKeepsOriginal() {
        val file = File(remoteDir, "config.json").apply { writeText("original") }
        FlakyProxy(server.port).use { proxy ->
            val backend = backend(proxy.port)
            backend.shell()
            proxy.stallAfter(256 * 1024L)

            val error = AtomicReference<Throwable>()
            val writer = thread {
                error.set(
                    runCatching { backend.writeAbsoluteText(file.path, "x".repeat(LARGE), overwrite = true) }
                        .exceptionOrNull()
                )
            }
            assertTrue(proxy.limitReached.await(10, TimeUnit.SECONDS))
            writer.interrupt()
            writer.join(5_000)

            assertFalse(writer.isAlive)
            assertTrue(error.get() is InterruptedException)
            assertEquals("original", file.readText())
        }
        assertNoTempFiles()
        assertEquals("original", file.readText())
    }

    @Test
    fun interruptedUploadSyncKeepsExistingTargetAndRecovers() {
        val target = File(remoteDir, "uploads/data.bin").apply {
            parentFile.mkdirs()
            writeText("original")
        }
        val local = File.createTempFile("rikkahub-upload-", ".bin")
        try {
            val content = ByteArray(LARGE) { (it % 251).toByte() }
            local.writeBytes(content)
            FlakyProxy(server.port).use { proxy ->
                val backend = backend(proxy.port)
                backend.shell()
                proxy.cutAfter(256 * 1024L)

                assertThrows(Exception::class.java) {
                    backend.syncUploadedFile("data.bin", local)
                }
                assertEquals("original", target.readText())

                proxy.reset()
                backend.syncUploadedFile("data.bin", local)
                assertTrue(content.contentEquals(target.readBytes()))
            }
        } finally {
            local.delete()
        }
    }

    @Test
    fun connectionStuckOnDeadNetworkIsReplaced() {
        val file = File(remoteDir, "config.json").apply { writeText("original") }
        FlakyProxy(server.port).use { proxy ->
            SshConnectionPool(channelTimeoutMillis = 1_000).use { pool ->
                val backend = SshWorkspaceBackend(pool, "test", server.config(proxy.port))
                backend.shell()
                proxy.stallAfter(256 * 1024L)
                val writer = thread {
                    runCatching { backend.writeAbsoluteText(file.path, "x".repeat(LARGE), overwrite = true) }
                }
                assertTrue(proxy.limitReached.await(10, TimeUnit.SECONDS))
                writer.interrupt()
                writer.join(5_000)

                // 卡住的连接关掉之后, 后面的操作换一条新连接, 不会跟着一直卡住
                proxy.reset()
                val result = AtomicReference<String>()
                val next = thread {
                    result.set(backend.executeCommand("echo ok", "", 10_000, null).stdout.trim())
                }
                next.join(10_000)
                assertEquals("ok", result.get())
            }
        }
        assertEquals("original", file.readText())
    }

    @Test
    fun largeContentIsWrittenCompletely() {
        val text = buildString { while (length < LARGE) appendLine("第 $length 行: 内容 🐢") }
        val entry = backend().writeAbsoluteText("${remoteDir.path}/deep/dir/large.txt", text, overwrite = false)

        assertEquals(text, File(remoteDir, "deep/dir/large.txt").readText())
        assertEquals(text.toByteArray().size.toLong(), entry.sizeBytes)
        assertTrue(Math.abs(System.currentTimeMillis() - entry.updatedAt) < 60_000)
        assertNoTempFiles()
    }

    @Test
    fun overwriteKeepsPermissions() {
        val script = File(remoteDir, "run.sh").apply { writeText("echo old") }
        setPermissions(script, "rwxr-x--x")

        backend().writeAbsoluteText(script.path, "echo new", overwrite = true)

        assertEquals("echo new", script.readText())
        assertEquals("rwxr-x--x", permissions(script))
        assertNoTempFiles()
    }

    @Test
    fun writingThroughSymlinkUpdatesItsTarget() {
        File(remoteDir, "real").mkdirs()
        val target = File(remoteDir, "real/settings.yml").apply { writeText("a: 1") }
        val link = File(remoteDir, "settings.yml").toPath()
        Files.createSymbolicLink(link, File("real/settings.yml").toPath())

        backend().writeAbsoluteText(link.toString(), "a: 2", overwrite = true)

        assertTrue(Files.isSymbolicLink(link))
        assertEquals("a: 2", target.readText())
        assertNoTempFiles()
    }

    @Test
    fun existingFileInReadOnlyDirectoryIsWrittenInPlace() {
        val dir = File(remoteDir, "locked").apply { mkdirs() }
        val file = File(dir, "a.txt").apply { writeText("old") }
        setPermissions(dir, "r-xr-xr-x")
        try {
            backend().writeAbsoluteText(file.path, "new", overwrite = true)
            assertEquals("new", file.readText())

            // 新文件建不出来, 报错里带上服务器给出的原因
            val error = assertThrows(IOException::class.java) {
                backend().writeAbsoluteText(File(dir, "b.txt").path, "new", overwrite = true)
            }
            assertTrue(error.message, error.message.orEmpty().contains("Permission denied"))
        } finally {
            setPermissions(dir, "rwxr-xr-x")
        }
        assertNoTempFiles()
    }

    @Test
    fun refusesExistingFileWithoutOverwriteAndDirectories() {
        val file = File(remoteDir, "a.txt").apply { writeText("old") }

        assertThrows(IllegalArgumentException::class.java) {
            backend().writeAbsoluteText(file.path, "new", overwrite = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            backend().writeAbsoluteText(remoteDir.path, "new", overwrite = true)
        }
        assertEquals("old", file.readText())
        assertNoTempFiles()
    }

    @Test
    fun unusualNamesAndEmptyContent() {
        listOf("it's a \"file\" \$HOME.txt", "-rf", "星号*和?.md").forEach { name ->
            backend().writeText(name, "内容", overwrite = false)
            assertEquals("内容", File(remoteDir, name).readText())
            backend().writeText(name, "", overwrite = true)
            assertEquals("", File(remoteDir, name).readText())
        }
        assertNoTempFiles()
    }

    private companion object {
        const val LARGE = 4 * 1024 * 1024
    }
}
