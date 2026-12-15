package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkStateTest {
    private val state = NetworkState()

    @Test
    fun `coming back online counts as a new network, repeated callbacks do not`() {
        assertTrue(state.online.value)
        state.setOnline(true)
        assertEquals(0, state.generation.value)

        state.setOnline(false)
        assertFalse(state.online.value)
        assertEquals(0, state.generation.value)

        state.setOnline(true)
        state.setOnline(true)
        assertEquals(1, state.generation.value)
    }
}
