package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class WorkspaceFileSystemTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fs = WorkspaceFileSystem()
    private lateinit var root: File
    private lateinit var outside: File

    @Before
    fun setUp() {
        root = tempFolder.newFolder("root")
        outside = tempFolder.newFolder("outside")
        File(outside, "secret.txt").writeText("secret")
    }

    // ---- 路径沙箱 ----

    @Test
    fun parentTraversalIsRejected() {
        listOf("..", "../outside/secret.txt", "a/../../outside", "a\\..\\..\\outside").forEach { path ->
            val error = assertThrows(IllegalArgumentException::class.java) { fs.resolve(root, path) }
            assertTrue(path, error.message!!.contains("escapes workspace root"))
        }
    }

    @Test
    fun traversalThatStaysInsideRootIsAllowed() {
        assertEquals(File(root, "b").canonicalFile, fs.resolve(root, "a/../b"))
    }

    @Test
    fun absolutePathIsResolvedInsideRoot() {
        assertEquals(File(root, "etc/passwd").canonicalFile, fs.resolve(root, "/etc/passwd"))
    }

    @Test
    fun blankPathResolvesToRoot() {
        assertEquals(root.canonicalFile, fs.resolve(root, ""))
        assertEquals(root.canonicalFile, fs.resolve(root, "  "))
        assertEquals(root.canonicalFile, fs.resolve(root, "/"))
    }

    @Test
    fun symlinkPointingOutsideRootIsRejected() {
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { fs.readText(root, "link/secret.txt") }
        assertThrows(IllegalArgumentException::class.java) { fs.writeText(root, "link/new.txt", "x") }
        assertFalse(File(outside, "new.txt").exists())
    }

    @Test
    fun nulCharacterIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { fs.resolve(root, "a\u0000b") }
    }

    // ---- 读写 ----

    @Test
    fun writeThenReadRoundTrips() {
        val entry = fs.writeText(root, "dir/hello.txt", "你好")
        assertEquals("dir/hello.txt", entry.path)
        assertEquals("hello.txt", entry.name)
        assertEquals("你好".toByteArray().size.toLong(), entry.sizeBytes)
        assertEquals("你好", fs.readText(root, "dir/hello.txt"))
    }

    @Test
    fun writeWithoutOverwriteRefusesExistingFile() {
        fs.writeText(root, "a.txt", "1")
        assertThrows(IllegalArgumentException::class.java) { fs.writeText(root, "a.txt", "2", overwrite = false) }
        assertEquals("1", fs.readText(root, "a.txt"))
    }

    @Test
    fun readAndWriteRespectSizeLimits() {
        val small = WorkspaceFileSystem(WorkspaceConfig(maxReadBytes = 4, maxWriteBytes = 4))
        assertThrows(IllegalArgumentException::class.java) { small.writeText(root, "big.txt", "12345") }
        File(root, "big.txt").writeText("12345")
        assertThrows(IllegalArgumentException::class.java) { small.readText(root, "big.txt") }
    }

    @Test
    fun importBytesRenamesOnConflict() {
        fs.writeText(root, "photo.png", "old")
        val first = fs.importBytes(root, "photo.png", "new".byteInputStream())
        val second = fs.importBytes(root, "photo.png", "newer".byteInputStream())
        assertEquals("photo (1).png", first.path)
        assertEquals("photo (2).png", second.path)
        assertEquals("old", fs.readText(root, "photo.png"))
    }

    @Test
    fun failedImportDoesNotLeaveAPartialFileBehind() {
        val broken = object : InputStream() {
            private var sentPrefix = false

            override fun read(): Int {
                if (!sentPrefix) {
                    sentPrefix = true
                    return 'x'.code
                }
                throw IOException("connection lost")
            }
        }

        assertThrows(IOException::class.java) { fs.importBytes(root, "partial.txt", broken) }
        assertFalse(File(root, "partial.txt").exists())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".l2s.") })
    }

    // ---- 删除和移动 ----

    @Test
    fun deletingRootIsRefused() {
        listOf("", ".").forEach { path ->
            assertThrows(IllegalArgumentException::class.java) { fs.delete(root, path, recursive = true) }
        }
        assertTrue(root.exists())
    }

    @Test
    fun deletingDirectoryRequiresRecursive() {
        fs.writeText(root, "dir/a.txt", "a")
        assertThrows(IllegalArgumentException::class.java) { fs.delete(root, "dir") }
        assertTrue(fs.delete(root, "dir", recursive = true))
        assertFalse(File(root, "dir").exists())
        assertFalse(fs.delete(root, "dir", recursive = true))
    }

    @Test
    fun moveRespectsOverwriteFlag() {
        fs.writeText(root, "a.txt", "a")
        fs.writeText(root, "b.txt", "b")
        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "a.txt", "b.txt") }
        val moved = fs.move(root, "a.txt", "sub/b.txt")
        assertEquals("sub/b.txt", moved.path)
        assertFalse(File(root, "a.txt").exists())
        fs.move(root, "sub/b.txt", "b.txt", overwrite = true)
        assertEquals("a", fs.readText(root, "b.txt"))
    }

    @Test
    fun moveOutsideRootIsRejected() {
        fs.writeText(root, "a.txt", "a")
        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "a.txt", "../outside/a.txt") }
        assertTrue(File(root, "a.txt").exists())
    }

    @Test
    fun moveCannotReplaceWorkspaceRoot() {
        fs.writeText(root, "a.txt", "a")
        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "a.txt", ".", overwrite = true) }
        assertTrue(root.isDirectory)
        assertEquals("a", fs.readText(root, "a.txt"))
    }

    @Test
    fun rejectedMoveIntoSelfDoesNotDeleteExistingTarget() {
        fs.writeText(root, "dir/source.txt", "source")
        fs.writeText(root, "dir/sub/dir/target.txt", "target")

        assertThrows(IllegalArgumentException::class.java) {
            fs.move(root, "dir", "dir/sub/dir", overwrite = true)
        }

        assertEquals("source", fs.readText(root, "dir/source.txt"))
        assertEquals("target", fs.readText(root, "dir/sub/dir/target.txt"))
    }

    // ---- 列表和搜索 ----

    @Test
    fun listPutsDirectoriesFirstAndHidesInternalFiles() {
        fs.writeText(root, "b.txt", "")
        fs.writeText(root, "A.txt", "")
        fs.writeText(root, "zdir/x.txt", "")
        fs.writeText(root, ".l2s.hidden", "")
        assertEquals(listOf("zdir", "A.txt", "b.txt"), fs.list(root).map { it.name })
    }

    @Test
    fun listIsCappedByConfig() {
        repeat(5) { fs.writeText(root, "f$it.txt", "") }
        val capped = WorkspaceFileSystem(WorkspaceConfig(maxListEntries = 3))
        assertEquals(3, capped.list(root).size)
    }

    @Test
    fun globMatchesRelativePaths() {
        fs.writeText(root, "a.txt", "")
        fs.writeText(root, "sub/b.txt", "")
        fs.writeText(root, "sub/c.md", "")
        assertEquals(listOf("a.txt", "sub/b.txt"), fs.glob(root, "**.txt").map { it.path }.sorted())
        assertEquals(listOf("sub/c.md"), fs.glob(root, "sub/*.md").map { it.path })
    }

    @Test
    fun grepFindsLiteralAndRegexMatches() {
        fs.writeText(root, "a.kt", "val x = 1\nfun main() {}\nVAL y = 2")
        fs.writeText(root, "b.md", "val in markdown")

        val literal = fs.grep(root, "val", includeGlob = "*.kt")
        assertEquals(listOf(1, 3), literal.map { it.line })
        assertTrue(literal.all { it.path == "a.kt" })

        val caseSensitive = fs.grep(root, "val", ignoreCase = false, includeGlob = "*.kt")
        assertEquals(listOf(1), caseSensitive.map { it.line })

        val regex = fs.grep(root, "fun \\w+\\(", regex = true)
        assertEquals(listOf("fun main() {}"), regex.map { it.text })

        // 不开 regex 时特殊字符按字面匹配
        assertTrue(fs.grep(root, "main()").isNotEmpty())
        assertTrue(fs.grep(root, "m.in").isEmpty())
    }

    @Test
    fun grepIsCappedByConfig() {
        fs.writeText(root, "a.txt", (1..10).joinToString("\n") { "hit $it" })
        val capped = WorkspaceFileSystem(WorkspaceConfig(maxSearchResults = 4))
        assertEquals(4, capped.grep(root, "hit").size)
    }

    @Test
    fun traversalDoesNotReadFileSymlinksOutsideRoot() {
        Files.createSymbolicLink(
            File(root, "escape.txt").toPath(),
            File(outside, "secret.txt").toPath(),
        )

        assertTrue(fs.grep(root, "secret").isEmpty())
        assertFalse(fs.glob(root, "*.txt").any { it.name == "escape.txt" })
    }
}
