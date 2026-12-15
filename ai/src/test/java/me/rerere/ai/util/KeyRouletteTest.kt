package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRouletteTest {

    @Test
    fun `stickyKey binds the same session to the same key across repeated calls`() {
        val roulette = KeyRoulette.default()
        val keys = "sk-key-1, sk-key-2, sk-key-3"

        val first = roulette.next(keys, providerId = "p1", stickyKey = "conv-alpha")
        repeat(20) {
            assertEquals(first, roulette.next(keys, providerId = "p1", stickyKey = "conv-alpha"))
        }

        // Different sessions distribute across keys rather than all collapsing onto one key
        val chosenAcrossSessions = (1..30)
            .map { roulette.next(keys, providerId = "p1", stickyKey = "conv-$it") }
            .toSet()
        assertTrue(
            "Expected distribution across multiple keys, got $chosenAcrossSessions",
            chosenAcrossSessions.size > 1
        )
    }

    @Test
    fun `markFailed fails over sticky session to next healthy key`() {
        val roulette = KeyRoulette.default()
        val keys = "sk-key-1, sk-key-2, sk-key-3"

        val primary = roulette.next(keys, providerId = "p1", stickyKey = "conv-failover")
        val p2Primary = roulette.next(keys, providerId = "p2", stickyKey = "conv-failover")
        roulette.markFailed(providerId = "p1", key = primary)
        roulette.markFailed(providerId = "p1", key = p2Primary)

        val secondary = roulette.next(keys, providerId = "p1", stickyKey = "conv-failover")
        assertNotEquals(primary, secondary)
        // Stays sticky on the secondary key while primary is cooling down
        repeat(10) {
            assertEquals(secondary, roulette.next(keys, providerId = "p1", stickyKey = "conv-failover"))
        }

        // Failure on p1 does not affect another provider instance p2
        val otherProvider = roulette.next(keys, providerId = "p2", stickyKey = "conv-failover")
        assertEquals(p2Primary, otherProvider)
    }

    @Test
    fun `selectStickyKey falls back to primary when all keys are cooling down`() {
        val keyList = listOf("k1", "k2", "k3")
        val primary = selectStickyKey(keyList, "p1", "session-a") { false }
        val fallback = selectStickyKey(keyList, "p1", "session-a") { true }
        assertEquals(primary, fallback)

        // When primary recovers after cooldown, selection returns to primary
        val failed = mutableSetOf(primary)
        val failover = selectStickyKey(keyList, "p1", "session-a") { it in failed }
        assertNotEquals(primary, failover)
        failed.clear()
        val recovered = selectStickyKey(keyList, "p1", "session-a") { it in failed }
        assertEquals(primary, recovered)
    }

    @Test
    fun `shouldMarkKeyFailed flags auth, rate-limit, and 5xx statuses only`() {
        assertTrue(shouldMarkKeyFailed(401))
        assertTrue(shouldMarkKeyFailed(403))
        assertTrue(shouldMarkKeyFailed(429))
        assertTrue(shouldMarkKeyFailed(500))
        assertTrue(shouldMarkKeyFailed(503))

        assertFalse(shouldMarkKeyFailed(200))
        assertFalse(shouldMarkKeyFailed(400))
        assertFalse(shouldMarkKeyFailed(404))
        assertFalse(shouldMarkKeyFailed(422))
    }

    @Test
    fun `shouldMarkKeyFailed flags exhausted and invalid keys but not ordinary bad requests`() {
        assertTrue(shouldMarkKeyFailed(402))
        assertTrue(
            shouldMarkKeyFailed(
                400,
                """{"error":{"code":400,"message":"API key not valid.","details":[{"reason":"API_KEY_INVALID"}]}}""",
            )
        )
        assertTrue(
            shouldMarkKeyFailed(
                400,
                """{"error":{"message":"Your credit balance is too low to access the Anthropic API."}}""",
            )
        )
        assertFalse(shouldMarkKeyFailed(400, """{"error":{"message":"max_tokens is too large"}}"""))
    }
}
