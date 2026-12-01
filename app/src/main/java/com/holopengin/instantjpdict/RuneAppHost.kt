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
    private val onAction: (JSONObject) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private var closed = false

    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            while (true) {
                val action = RuneAppBridge.takeAction() ?: break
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

    /** Attach the poll and reveal the surface after the first frame is due. */
    fun start() {
        view.visibility = View.INVISIBLE
        view.alpha = 0f
        handler.postDelayed(poll, POLL_MS)
        view.postOnAnimation {
            view.postOnAnimation {
                if (!closed) {
                    view.alpha = 1f
                    view.visibility = View.VISIBLE
                }
            }
        }
    }

    fun onResume() {
        if (!closed) view.onResume()
    }

    fun onPause() {
        if (!closed) view.onPause()
    }

    fun setState(state: RuneAppUiState) {
        if (closed) return
        try {
            RuneAppBridge.setState(gson.toJson(state))
        } catch (t: Throwable) {
            Log.e(TAG, "Rune app state upload failed", t)
        }
    }

    /** True if Rune consumed Back; false lets the Activity handle it. */
    fun handleBack(): Boolean = !closed && view.handleBack()

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(poll)
        view.onPause()
        view.onDestroy()
    }

    private companion object {
        const val TAG = "RuneApp"
        const val POLL_MS = 40L
    }
}
