package com.holopengin.instantjpdict

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.google.gson.Gson
import dev.rune.RuneView
import org.json.JSONObject

/**
 * The Android host for the Rune app surface. Owns the [RuneView] lifecycle and
 * the action poll; all decisions stay in [RuneAppModel] / the Activity.
 */
internal class RuneAppHost(
    private val view: RuneView,
    val epoch: Long,
    private val onAction: (JSONObject) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private var closed = false
    private var polling = false
    private var stateSeq = 0
    private var modalShown = false

    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            if (RuneSurfaceEpoch.liveHost() != epoch) {
                polling = false
                return
            }
            while (true) {
                val action = RuneAppBridge.takeAction(epoch) ?: break
                try {
                    onAction(JSONObject(action))
                } catch (t: Throwable) {
                    Log.e(TAG, "Rune app action failed: $action", t)
                }
                if (closed) return
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    /**
     * Attach the poll. The app surface has no screenshot to wait for (unlike
     * the overlay), so it is visible from the first frame: hiding it behind
     * `alpha = 0` until `postOnAnimation` ran left a black window whenever the
     * callback fired before the SurfaceView was attached.
     */
    fun start() {
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onStart()
        view.alpha = 1f
        view.visibility = View.VISIBLE
        startPolling()
    }

    fun onStart() {
        if (closed) return
        // The Android lifecycle reaches Rune as Start -> Resume -> Pause ->
        // Stop; Resumed implies Started, but a stopped host must also go
        // invisible.
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onStart()
    }

    fun onResume() {
        if (closed) return
        view.onResume()
        startPolling()
    }

    fun onPause() {
        if (closed) return
        // Stop the poll even when another host already took the slot; the view
        // pause itself is only safe while this host is live.
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onPause()
        stopPolling()
    }

    fun onStop() {
        if (closed) return
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onStop()
    }

    private fun startPolling() {
        if (closed || polling) return
        // A stale host must not drain the queue; the Rust side also rejects the
        // epoch, but do not even ask when another host owns the slot.
        if (RuneSurfaceEpoch.liveHost() != epoch) return
        polling = true
        handler.postDelayed(poll, POLL_MS)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(poll)
    }

    fun setState(state: RuneAppUiState) {
        if (closed) return
        // A background screen must not overwrite the foreground screen's UI.
        if (RuneSurfaceEpoch.liveHost() != epoch) return
        val json = try {
            gson.toJson(state)
        } catch (t: Throwable) {
            Log.e(TAG, "Rune app state encoding failed", t)
            return
        }
        try {
            RuneAppBridge.setState(epoch, json)
            // The app mode has no timers of its own; ask the host for a frame so
            // a modal state cannot sit behind an unscheduled frame.
            view.scheduleFrame()
        } catch (t: Throwable) {
            Log.e(TAG, "Rune app state upload failed", t)
            return
        }
        Log.d(TAG, "state ${state.screen} modal=${state.modal?.title ?: "-"}")
        val seq = ++stateSeq
        // Rune can present the first frame of an overlay subtree as a blank
        // surface and wait for the next update: opening the catalog as the
        // first action after launch then left a black window until Back.
        // Upload the same state once more on the next frame; a newer state
        // cancels it, so a burst of progress updates still ends with one
        // repeat.
        if (state.modal != null && !modalShown) {
            view.postOnAnimation {
                if (!closed && stateSeq == seq && RuneSurfaceEpoch.liveHost() == epoch) {
                    try {
                        RuneAppBridge.setState(epoch, json)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Rune app state re-upload failed", t)
                    }
                }
            }
        }
        modalShown = state.modal != null
    }

    /** True if Rune consumed Back; false lets the Activity handle it. */
    fun handleBack(): Boolean =
        !closed && RuneSurfaceEpoch.liveHost() == epoch && view.handleBack()

    fun close() {
        if (closed) return
        closed = true
        stopPolling()
        view.onPause()
        view.onDestroy()
    }

    /**
     * Stop polling without touching the view. The one live Rune host was
     * already torn down by another `RuneView`; calling into this view's
     * `onDestroy` again would be a second native teardown.
     */
    fun abandon() {
        if (closed) return
        closed = true
        stopPolling()
    }

    private companion object {
        const val TAG = "RuneApp"
        const val POLL_MS = 40L
    }
}
