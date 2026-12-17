package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCompletionsStreamImageTest {
    @Test
    fun `each streamed image becomes its own part`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"images":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,BBBB"}}]},"finish_reason":null}]}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"images":[{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}],"annotations":[{"type":"file_citation"}]},"finish_reason":null}]}""",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        assertEquals(listOf("image/png", "image/jpeg"), starts.map { it.mimeType })
        val deltas = chunks.filterIsInstance<StreamChunk.ImageDelta>()
        assertEquals(listOf("AAAA", "BBBB"), deltas.map { it.data })
        assertEquals(starts.map { it.id }, deltas.map { it.id })
    }
}
