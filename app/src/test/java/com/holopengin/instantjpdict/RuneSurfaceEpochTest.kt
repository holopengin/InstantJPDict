package com.holopengin.instantjpdict

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The live-slot arithmetic behind rebuilding an app screen after the overlay or
 * the share host replaced the process' one Rune view. Pure state, so it runs on
 * the JVM with no Android.
 */
class RuneSurfaceEpochTest {

    @Test
    fun releasingTheLiveHostFreesTheSlot() {
        val epoch = RuneSurfaceEpoch.begin()
        assertEquals(epoch, RuneSurfaceEpoch.liveHost())
        RuneSurfaceEpoch.viewReleased(epoch)
        assertEquals(0L, RuneSurfaceEpoch.liveHost())
    }

    @Test
    fun releasingAnOlderHostLeavesTheNewerOneLive() {
        val older = RuneSurfaceEpoch.begin()
        val newer = RuneSurfaceEpoch.begin()
        RuneSurfaceEpoch.viewReleased(older)
        assertEquals(newer, RuneSurfaceEpoch.liveHost())
        RuneSurfaceEpoch.viewReleased(newer)
        assertEquals(0L, RuneSurfaceEpoch.liveHost())
    }

    @Test
    fun aReleaseNotifiesWhenTheSlotBecomesFree() {
        var released = 0
        val listener = { released += 1 }
        RuneSurfaceEpoch.addReleaseListener(listener)
        try {
            val epoch = RuneSurfaceEpoch.begin()
            RuneSurfaceEpoch.viewReleased(epoch)
            assertEquals(1, released)
        } finally {
            RuneSurfaceEpoch.removeReleaseListener(listener)
        }
    }
}
