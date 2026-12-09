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
    fun aStaleReleaseNeitherClearsNorNotifies() {
        val stale = RuneSurfaceEpoch.begin("share")
        val live = RuneSurfaceEpoch.begin("overlay")
        var released = 0
        val listener = { released += 1 }
        RuneSurfaceEpoch.addReleaseListener(listener)
        try {
            RuneSurfaceEpoch.viewReleased(stale)
            assertEquals(live, RuneSurfaceEpoch.liveHost())
            assertEquals("overlay", RuneSurfaceEpoch.liveKind())
            assertEquals(0, released)
        } finally {
            RuneSurfaceEpoch.removeReleaseListener(listener)
            RuneSurfaceEpoch.viewReleased(live)
        }
    }

    @Test
    fun aNewHostPreemptsThePreviousEpoch() {
        val previous = RuneSurfaceEpoch.begin("app")
        val seen = mutableListOf<Long>()
        val listener: (Long) -> Unit = { seen.add(it) }
        RuneSurfaceEpoch.addPreemptListener(listener)
        try {
            val next = RuneSurfaceEpoch.begin("share")
            assertEquals(listOf(previous), seen)
            assertEquals(next, RuneSurfaceEpoch.liveHost())
            assertEquals("share", RuneSurfaceEpoch.liveKind())
        } finally {
            RuneSurfaceEpoch.removePreemptListener(listener)
            RuneSurfaceEpoch.viewReleased(RuneSurfaceEpoch.liveHost())
        }
    }

    @Test
    fun aFreeSlotDoesNotPreempt() {
        val first = RuneSurfaceEpoch.begin()
        RuneSurfaceEpoch.viewReleased(first)
        var preempted = 0
        val listener: (Long) -> Unit = { preempted += 1 }
        RuneSurfaceEpoch.addPreemptListener(listener)
        try {
            RuneSurfaceEpoch.begin("share")
            assertEquals(0, preempted)
        } finally {
            RuneSurfaceEpoch.removePreemptListener(listener)
            RuneSurfaceEpoch.viewReleased(RuneSurfaceEpoch.liveHost())
        }
    }

    @Test
    fun aRemovedPreemptListenerIsNotCalled() {
        RuneSurfaceEpoch.begin()
        var preempted = 0
        val listener: (Long) -> Unit = { preempted += 1 }
        RuneSurfaceEpoch.addPreemptListener(listener)
        RuneSurfaceEpoch.removePreemptListener(listener)
        try {
            RuneSurfaceEpoch.begin("share")
            assertEquals(0, preempted)
        } finally {
            RuneSurfaceEpoch.viewReleased(RuneSurfaceEpoch.liveHost())
        }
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
