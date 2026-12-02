package me.rerere.rikkahub.ui.pages.remoteconfig

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteConfigOnboardingTest {
    @Test
    fun `does not show while settings are still loading on cold start`() {
        assertFalse(
            shouldShowRemoteConfigOnboarding(
                loaded = false,
                enabled = true,
                userCode = "",
                skipped = false,
            )
        )
    }

    @Test
    fun `shows on first launch after settings finish loading without user code`() {
        assertTrue(
            shouldShowRemoteConfigOnboarding(
                loaded = true,
                enabled = true,
                userCode = "",
                skipped = false,
            )
        )
    }

    @Test
    fun `does not show once user code is configured`() {
        assertFalse(
            shouldShowRemoteConfigOnboarding(
                loaded = true,
                enabled = true,
                userCode = "123456",
                skipped = false,
            )
        )
    }

    @Test
    fun `does not show when skipped or disabled`() {
        assertFalse(
            shouldShowRemoteConfigOnboarding(
                loaded = true,
                enabled = true,
                userCode = "",
                skipped = true,
            )
        )
        assertFalse(
            shouldShowRemoteConfigOnboarding(
                loaded = true,
                enabled = false,
                userCode = "",
                skipped = false,
            )
        )
    }
}
