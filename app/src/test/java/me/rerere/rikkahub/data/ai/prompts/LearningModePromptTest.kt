package me.rerere.rikkahub.data.ai.prompts

import org.junit.Assert.assertTrue
import org.junit.Test

class LearningModePromptTest {
    @Test
    fun `learning mode stays concise while keeping its teaching constraints`() {
        val prompt = LEARNING_MODE_PROMPT

        assertTrue("Learning mode prompt grew to ${prompt.length} chars", prompt.length <= 2_000)
        assertTrue(prompt.contains("10th-grade explanation"))
        assertTrue(prompt.contains("Never give homework or quiz answers"))
        assertTrue(prompt.contains("at most one question per step"))
        assertTrue(prompt.contains("warm, patient, and plainspoken"))
        assertTrue(prompt.contains("one question at a time"))
    }
}
