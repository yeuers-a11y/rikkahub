package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModePromptTest {
    @Test
    fun `static prompt keeps SDK semantics without repeating tool description`() {
        val prompt = buildCodeModeStaticSystemPrompt(
            builtinCallableNames = listOf("read_file"),
            hasMcpTools = true,
        )

        assertTrue(prompt.contains("Pre-injected SDK & call semantics:"))
        assertFalse(prompt.contains("You can run Python 3 or Node.js scripts"))
        assertFalse(prompt.contains("when a task needs loops, branching"))
        assertTrue(prompt.contains("read_file"))
        assertTrue(prompt.contains("full on first run, then changed/removed entries only"))
        assertFalse(prompt.contains("each result includes a `variables` summary"))
        assertFalse(prompt.contains("ask live (once/script/deny)"))
        assertTrue(prompt.contains("without approval popups"))
        assertTrue("static prompt too large: ${prompt.length}", prompt.length <= 1_900)
    }
}
