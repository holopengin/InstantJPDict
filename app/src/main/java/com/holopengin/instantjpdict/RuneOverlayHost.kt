package com.holopengin.instantjpdict

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import dev.rune.RuneView
import kotlin.math.min

/**
 * Spike switch for the Rune-rendered overlay.
 *
 * `true` sends the accessibility overlay's results panel through Rune.
 * `false` restores the pre-spike `OcrOverlayView` path untouched. This is a
 * source constant, not a setting: the branch is a device experiment, and the
 * fallback is here so a broken Rune build never leaves the service windowless.
 */
const val RUNE_OVERLAY_ENABLED = true

/** JNI surface of `rune_overlay`; every call happens on the UI thread. */
object RuneOverlayBridge {
    init {
        System.loadLibrary("rune_overlay")
    }

    fun setPanel(word: String, entries: List<String>) {
        nativeSetPanel(word, entries.toTypedArray())
    }

    fun takeCloseRequest(): Boolean = nativeTakeCloseRequest()

    private external fun nativeSetPanel(word: String, entries: Array<String>)
    private external fun nativeTakeCloseRequest(): Boolean
}

/**
 * Hosts one `dev.rune.RuneView` in an accessibility-overlay window.
 *
 * The window is deliberately only as tall as the panel and
 * `FLAG_NOT_FOCUSABLE`: touches above it reach the app underneath, and showing
 * the panel cannot take input focus (or the IME) from that app. The service
 * still owns the window: it creates this host, pushes lookup data in, and
 * removes the view when the host reports the Rune close target.
 */
class RuneOverlayHost(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onDismissRequested: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val view = RuneView(context, LIBRARY)
    private var shown = false
    private var closed = false

    private val closePoll = object : Runnable {
        override fun run() {
            if (closed) return
            if (RuneOverlayBridge.takeCloseRequest()) {
                onDismissRequested()
                return
            }
            handler.postDelayed(this, CLOSE_POLL_MS)
        }
    }

    /** Adds the window; false means the service should keep using the Android overlay. */
    fun show(): Boolean {
        val metrics = context.resources.displayMetrics
        val height = min((PANEL_HEIGHT_DP * metrics.density).toInt(), (metrics.heightPixels * 0.62f).toInt())
        val params = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.MATCH_PARENT
            this.height = height
            gravity = Gravity.BOTTOM
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return try {
            windowManager.addView(view, params)
            shown = true
            view.onResume()
            handler.postDelayed(closePoll, CLOSE_POLL_MS)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Rune overlay window refused; falling back to the Android overlay", t)
            try {
                view.onDestroy()
            } catch (ignored: Throwable) {
                Log.e(TAG, "Rune overlay teardown after a refused window failed", ignored)
            }
            false
        }
    }

    fun setPanel(word: String, entries: List<String>) {
        if (closed) return
        RuneOverlayBridge.setPanel(word, entries)
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(closePoll)
        if (shown) {
            shown = false
            try {
                view.onPause()
                windowManager.removeViewImmediate(view)
                view.onDestroy()
            } catch (t: Throwable) {
                Log.e(TAG, "Rune overlay removal failed", t)
            }
        }
    }

    private companion object {
        const val TAG = "RuneOverlay"
        const val LIBRARY = "rune_overlay"
        const val PANEL_HEIGHT_DP = 420f
        const val CLOSE_POLL_MS = 100L
    }
}
