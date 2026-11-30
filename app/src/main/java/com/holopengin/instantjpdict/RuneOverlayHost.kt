package com.holopengin.instantjpdict

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import com.google.gson.Gson
import dev.rune.RuneView
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * experiment/rune-overlay: the accessibility overlay is Rune.
 *
 * The old `OcrOverlayView` / `LineOverlayView` no longer host the accessibility overlay. This
 * host owns the full-screen accessibility-overlay window, loads `dev.rune.RuneView`, pushes the
 * captured screenshot and a JSON UI state, and polls the Rune action queue. Kotlin remains the
 * owner of OCR, the dictionary and the controller; Rune owns every visible pixel and gesture.
 */
object RuneOverlayBridge {
    init {
        System.loadLibrary("rune_overlay")
    }

    fun setImage(png: ByteArray) {
        nativeSetImage(png)
    }

    fun setState(json: String) {
        nativeSetState(json)
    }

    fun takeAction(): String? = nativeTakeAction()

    private external fun nativeSetImage(png: ByteArray)
    private external fun nativeSetState(json: String)
    private external fun nativeTakeAction(): String?
}

class RuneOverlayHost(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onAction: (JSONObject) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val view = RuneView(context, LIBRARY)
    private var shown = false
    private var closed = false

    private val actionPoll = object : Runnable {
        override fun run() {
            if (closed) return
            while (true) {
                val action = RuneOverlayBridge.takeAction() ?: break
                try {
                    onAction(JSONObject(action))
                } catch (t: Throwable) {
                    Log.e(TAG, "Rune action failed: $action", t)
                }
                if (closed) return
            }
            handler.postDelayed(this, ACTION_POLL_MS)
        }
    }

    /** Adds the full-screen window; false lets the service stop cleanly. */
    fun show(): Boolean {
        val params = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.FILL
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return try {
            windowManager.addView(view, params)
            shown = true
            view.onResume()
            handler.postDelayed(actionPoll, ACTION_POLL_MS)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Rune overlay window refused", t)
            try {
                view.onDestroy()
            } catch (ignored: Throwable) {
                Log.e(TAG, "Rune overlay teardown after a refused window failed", ignored)
            }
            false
        }
    }

    fun setImage(bitmap: Bitmap) {
        if (closed) return
        ioScope.launch {
            val bytes = try {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenshot PNG encode failed", t)
                return@launch
            }
            withContext(Dispatchers.Main) {
                if (!closed) {
                    try {
                        RuneOverlayBridge.setImage(bytes)
                    } catch (t: Throwable) {
                        Log.e(TAG, "screenshot upload failed", t)
                    }
                }
            }
        }
    }

    internal fun setState(state: RuneUiState) {
        if (closed) return
        try {
            RuneOverlayBridge.setState(gson.toJson(state))
        } catch (t: Throwable) {
            Log.e(TAG, "state upload failed", t)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(actionPoll)
        ioScope.cancel()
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
        const val ACTION_POLL_MS = 40L
    }
}
