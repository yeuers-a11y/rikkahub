package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 代码模式引导脚本以独立文件存放在 resources 中，这里做加载与语法层面的守护：
 * 资源能被找到、帧前缀已替换，且 Python / Node 都能通过语法检查。
 */
class CodeModeBootstrapScriptTest {
    private fun hasCommand(binary: String): Boolean =
        ProcessBuilder("/bin/sh", "-c", "command -v $binary >/dev/null 2>&1").start().waitFor() == 0

    private fun runCheck(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("${command.first()} did not finish in time", process.waitFor(30, TimeUnit.SECONDS))
        return process.exitValue() to output
    }

    private fun writeTemp(suffix: String, content: String): File =
        File.createTempFile("codemode-bootstrap", suffix).apply {
            deleteOnExit()
            writeText(content)
        }

    @Test
    fun `bootstrap scripts load with the rpc frame prefix substituted`() {
        for (script in listOf(CodeModeBridge.pythonBootstrap, CodeModeBridge.nodeBootstrap)) {
            assertFalse(script.contains("{{RPC_FRAME_PREFIX}}"))
            assertTrue(script.contains("\"${CodeModeBridge.RPC_FRAME_PREFIX}\""))
        }
    }

    @Test
    fun `python bootstrap compiles`() {
        assumeTrue("python3 not installed", hasCommand("python3"))
        val file = writeTemp(".py", CodeModeBridge.pythonBootstrap)
        val (exit, output) = runCheck("python3", "-m", "py_compile", file.absolutePath)
        assertEquals(output, 0, exit)
    }

    @Test
    fun `node bootstrap passes syntax check`() {
        assumeTrue("node not installed", hasCommand("node"))
        val file = writeTemp(".js", CodeModeBridge.nodeBootstrap)
        val (exit, output) = runCheck("node", "--check", file.absolutePath)
        assertEquals(output, 0, exit)
    }
}
