package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkTrackerTest {
    @Test
    fun `initial callback is not a change, switching networks is`() {
        val tracker = DefaultNetworkTracker<String>()
        assertFalse(tracker.onDefaultNetworkAvailable("wifi"))
        // 同一网络重复回调不算变化
        assertFalse(tracker.onDefaultNetworkAvailable("wifi"))
        assertTrue(tracker.onDefaultNetworkAvailable("cellular"))
        assertTrue(tracker.onDefaultNetworkAvailable("wifi"))
    }
}
