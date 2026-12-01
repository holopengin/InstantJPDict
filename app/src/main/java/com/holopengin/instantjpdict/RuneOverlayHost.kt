package com.holopengin.instantjpdict

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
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
    private val onImageFailed: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val gson = Gson()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // The shared cdylib picks its AppSpec in nativeInit, which RuneView
        // calls in its constructor. Restore overlay mode before creating it.
        RuneAppBridge.setOverlayMode()
    }

    private val view = RuneView(context, LIBRARY)
    private var shown = false
    private var closed = false
    private var revealed = false

    private val revealTimeout = Runnable {
        if (!closed && !revealed) {
            Log.e(TAG, "Rune overlay image did not arrive; closing instead of showing black")
            fail()
        }
    }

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
            // Stay invisible until the screenshot pixels are on their way. A
            // SurfaceView starts as an opaque black layer, and showing that layer
            // before the image is ready is the black flash this host must not cause.
            view.visibility = View.INVISIBLE
            view.alpha = 0f
            windowManager.addView(view, params)
            shown = true
            view.onResume()
            handler.postDelayed(actionPoll, ACTION_POLL_MS)
            handler.postDelayed(revealTimeout, IMAGE_TIMEOUT_MS)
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
            // takeScreenshot returns a HARDWARE bitmap on recent Android; PNG
            // compression silently refuses those. Copy to ARGB_8888 first, or the
            // overlay stays on its black placeholder with no image at all.
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            } ?: run {
                Log.e(TAG, "screenshot hardware bitmap copy failed")
                withContext(Dispatchers.Main) { fail() }
                return@launch
            }
            val bytes = try {
                ByteArrayOutputStream().use { out ->
                    if (!source.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        Log.e(TAG, "screenshot PNG compression returned false")
                        withContext(Dispatchers.Main) { fail() }
                        return@launch
                    }
                    out.toByteArray()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenshot PNG encode failed", t)
                withContext(Dispatchers.Main) { fail() }
                return@launch
            } finally {
                if (source !== bitmap) source.recycle()
            }
            withContext(Dispatchers.Main) {
                if (!closed) {
                    try {
                        RuneOverlayBridge.setImage(bytes)
                        reveal()
                    } catch (t: Throwable) {
                        Log.e(TAG, "screenshot upload failed", t)
                        fail()
                    }
                }
            }
        }
    }

    private fun reveal() {
        if (closed || revealed) return
        revealed = true
        handler.removeCallbacks(revealTimeout)
        view.postOnAnimation {
            view.postOnAnimation {
                if (!closed) {
                    view.alpha = 1f
                    view.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun fail() {
        if (closed) return
        close()
        onImageFailed()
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
        handler.removeCallbacks(revealTimeout)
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
        const val IMAGE_TIMEOUT_MS = 2_500L
    }
}
