package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateTransformerTest {
    @Test
    fun `identifies default identity message templates without initializing pebble`() {
        assertTrue(isIdentityMessageTemplate("{{ message }}"))
        assertTrue(isIdentityMessageTemplate("{{message}}"))
        assertTrue(isIdentityMessageTemplate("  {{   message   }}  "))

        assertFalse(isIdentityMessageTemplate("{{ date }} {{ message }}"))
        assertFalse(isIdentityMessageTemplate("{{ message | upper }}"))
        assertFalse(isIdentityMessageTemplate("Prefix: {{ message }}"))
        assertFalse(isIdentityMessageTemplate(""))
    }
}
