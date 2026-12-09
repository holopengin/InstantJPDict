package com.holopengin.instantjpdict

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    private val kind = AtomicReference("")
    private val released = CopyOnWriteArrayList<() -> Unit>()
    private val preempted = CopyOnWriteArrayList<(Long) -> Unit>()

    /** Advance and return the epoch for a `RuneView` that is about to be built. */
    fun begin(owner: String = "app"): Long {
        val value = epoch.incrementAndGet()
        val previous = live.getAndSet(value)
        kind.set(owner)
        if (previous != 0L && previous != value) {
            // Rune dispatches surface events to whatever host is current, not
            // to the view that owns the Surface. A screen that just lost the
            // slot must detach its SurfaceHolder callback now, before its
            // window's surface is destroyed under the new host.
            preempted.forEach { listener ->
                try {
                    listener(previous)
                } catch (t: Throwable) {
                    android.util.Log.w("RuneSurfaceEpoch", "preempt listener failed", t)
                }
            }
        }
        return value
    }

    /** The epoch of the host that currently owns the process slot, or 0. */
    fun liveHost(): Long = live.get()

    /** Who owns the slot: "overlay", "share", "app", or "". */
    fun liveKind(): String = kind.get()

    /** An app screen may take the slot from another app/share, not from the overlay. */
    fun canCreateAppSurface(): Boolean {
        val live = live.get()
        return live == 0L || kind.get() != "overlay"
    }

    /** A screen that is visible registers to hear when a foreign host is gone. */
    fun addReleaseListener(listener: () -> Unit) {
        released.add(listener)
    }

    fun removeReleaseListener(listener: () -> Unit) {
        released.remove(listener)
    }

    /**
     * A screen registers to hear, once, that another host took the slot from
     * [epoch]. Its view is already dead; it must stop its surface callbacks so
     * the framework's later `surfaceDestroyed` cannot reach the new host.
     */
    fun addPreemptListener(listener: (Long) -> Unit) {
        preempted.addIfAbsent(listener)
    }

    fun removePreemptListener(listener: (Long) -> Unit) {
        preempted.remove(listener)
    }

    /**
     * The host built in [releasedEpoch] has been destroyed. If a newer host
     * already took the slot, that one stays live; otherwise the slot is free
     * and the screens behind may recreate.
     */
    fun viewReleased(releasedEpoch: Long) {
        if (releasedEpoch == 0L) return
        if (live.compareAndSet(releasedEpoch, 0L)) {
            kind.set("")
            released.forEach { it() }
        }
        // A stale release (a newer host already took the slot, or the slot is
        // already free) must not wake screens again.
    }
}
