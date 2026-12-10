package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

class DefaultNetworkTrackerTest {
    @Test
    fun `initial callback is not a change, switching networks is`() {
        val tracker = DefaultNetworkTracker<String>()
        assertEquals(NetworkEvent.UNCHANGED, tracker.onDefaultNetworkAvailable("wifi"))
        // 同一网络重复回调不算变化
        assertEquals(NetworkEvent.UNCHANGED, tracker.onDefaultNetworkAvailable("wifi"))
        assertEquals(NetworkEvent.CHANGED, tracker.onDefaultNetworkAvailable("cellular"))
        assertEquals(NetworkEvent.CHANGED, tracker.onDefaultNetworkAvailable("wifi"))
    }

    @Test
    fun `reconnecting after loss is a restore, a new network after loss is a change`() {
        val tracker = DefaultNetworkTracker<String>()
        tracker.onDefaultNetworkAvailable("wifi")
        tracker.onDefaultNetworkLost()
        assertEquals(NetworkEvent.RESTORED, tracker.onDefaultNetworkAvailable("wifi"))
        tracker.onDefaultNetworkLost()
        assertEquals(NetworkEvent.CHANGED, tracker.onDefaultNetworkAvailable("cellular"))
    }

    @Test
    fun `first network after an offline start is a restore`() {
        val tracker = DefaultNetworkTracker<String>()
        tracker.onDefaultNetworkLost()
        assertEquals(NetworkEvent.RESTORED, tracker.onDefaultNetworkAvailable("wifi"))
        assertEquals(NetworkEvent.UNCHANGED, tracker.onDefaultNetworkAvailable("wifi"))
    }
}
