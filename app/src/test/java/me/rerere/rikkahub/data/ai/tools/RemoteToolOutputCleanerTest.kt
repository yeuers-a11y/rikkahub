package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteToolOutputCleanerTest {
    @Test
    fun pruneCommandQuotesPathAndOnlyTouchesOldTextFiles() {
        assertEquals(
            "[ -d '/home/a b/it'\\''s/.code_mode_cache/tool_outputs' ] && " +
                "find '/home/a b/it'\\''s/.code_mode_cache/tool_outputs' -maxdepth 1 -type f -name '*.txt' -mtime +7 -delete; true",
            buildToolOutputPruneCommand("/home/a b/it's/.code_mode_cache/tool_outputs/", 7),
        )
    }

    @Test
    fun runsAtMostOncePerIntervalForEachWorkspace() = runTest {
        var now = 0L
        val commands = mutableListOf<String>()
        val cleaner = RemoteToolOutputCleaner(
            scope = this,
            runCommand = { workspaceId, _ -> commands += workspaceId },
            clockMillis = { now },
        )
        cleaner.onSaved("ws1", "/w/tool_outputs")
        cleaner.onSaved("ws1", "/w/tool_outputs")
        cleaner.onSaved("ws2", "/w2/tool_outputs")
        runCurrent()
        assertEquals(listOf("ws1", "ws2"), commands)

        now += 5L * 60 * 60 * 1000
        cleaner.onSaved("ws1", "/w/tool_outputs")
        runCurrent()
        assertEquals(2, commands.size)

        now += 1L * 60 * 60 * 1000
        cleaner.onSaved("ws1", "/w/tool_outputs")
        runCurrent()
        assertEquals(listOf("ws1", "ws2", "ws1"), commands)
    }
}
