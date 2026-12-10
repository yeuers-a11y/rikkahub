package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

class McpReconnectDelayTest {
    @Test
    fun `delay doubles from one second and caps at thirty seconds`() {
        assertEquals(1_000L, mcpReconnectDelayMs(attempt = 1, random = 0.0))
        assertEquals(2_000L, mcpReconnectDelayMs(attempt = 2, random = 0.0))
        assertEquals(16_000L, mcpReconnectDelayMs(attempt = 5, random = 0.0))
        assertEquals(30_000L, mcpReconnectDelayMs(attempt = 9, random = 0.0))
    }

    @Test
    fun `jitter shortens the delay by at most a quarter`() {
        assertEquals(750L, mcpReconnectDelayMs(attempt = 1, random = 1.0))
        assertEquals(3_500L, mcpReconnectDelayMs(attempt = 3, random = 0.5))
    }
}
