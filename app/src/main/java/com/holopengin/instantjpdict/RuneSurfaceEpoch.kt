package com.holopengin.instantjpdict

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * A process-wide sequence for the one live Rune host.
 *
 * Rune's Android backend keeps a single host per process: constructing a
 * `RuneView` shuts the previous one down. A screen that already owns a view
 * therefore cannot assume its surface is still alive after another host (the
 * accessibility overlay, the share/camera view) has been created. Each host
 * records the epoch it was built in; `liveHost` names the host that currently
 * owns the process slot, and releasing a host clears it so the screen behind can
 * recreate.
 *
 * `liveHost != 0` with a value that is not the screen's own epoch means a
 * foreign host is up (the overlay is covering the app); the screen behind must
 * not recreate then, because that would tear the foreign host down. Only after
 * its release does the slot return to 0.
 */
internal object RuneSurfaceEpoch {
    private val epoch = AtomicLong(0)
    private val live = AtomicLong(0)
    private val released = CopyOnWriteArrayList<() -> Unit>()

    /** Advance and return the epoch for a `RuneView` that is about to be built. */
    fun begin(): Long {
        val value = epoch.incrementAndGet()
        live.set(value)
        return value
    }

    /** The epoch of the host that currently owns the process slot, or 0. */
    fun liveHost(): Long = live.get()

    /** A screen that is visible registers to hear when a foreign host is gone. */
    fun addReleaseListener(listener: () -> Unit) {
        released.add(listener)
    }

    fun removeReleaseListener(listener: () -> Unit) {
        released.remove(listener)
    }

    /**
     * The host built in [releasedEpoch] has been destroyed. If a newer host
     * already took the slot, that one stays live; otherwise the slot is free
     * and the screens behind may recreate.
     */
    fun viewReleased(releasedEpoch: Long) {
        if (releasedEpoch == 0L) return
        if (live.compareAndSet(releasedEpoch, 0L)) {
            released.forEach { it() }
        } else if (live.get() == 0L) {
            released.forEach { it() }
        }
    }
}
