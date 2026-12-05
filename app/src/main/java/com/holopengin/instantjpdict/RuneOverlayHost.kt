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

    /**
     * Drop the previous session's screenshot/state before a new overlay is created.
     * The cdylib keeps them in process-wide statics, so without this an immediately
     * visible overlay would flash the last screenshot it drew.
     */
    fun reset() = nativeReset()

    /** The crop of the character under correction, for the alternatives header. */
    fun setPreview(line: Int, char: Int, png: ByteArray) = nativeSetPreview(line, char, png)

    private external fun nativeSetImage(png: ByteArray)
    private external fun nativeSetState(json: String)
    private external fun nativeTakeAction(): String?
    private external fun nativeReset()
    private external fun nativeSetPreview(line: Int, char: Int, png: ByteArray)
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

    private val imageTimeout = Runnable {
        if (!closed) {
            Log.e(TAG, "Rune overlay never received the screenshot; closing")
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
            // Keep the surface out of the compositor until the screenshot is
            // uploaded: Rune clears its surface before the first scene and that
            // one black frame is visible as a flash. The state ("Recognising…")
            // is already pushed, so the reveal shows image + label together.
            view.visibility = View.INVISIBLE
            view.alpha = 0f
            windowManager.addView(view, params)
            shown = true
            view.onResume()
            handler.postDelayed(actionPoll, ACTION_POLL_MS)
            handler.postDelayed(imageTimeout, IMAGE_TIMEOUT_MS)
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
            // Rune draws the image at the screen's own resolution: its image atlas
            // stores a slot at the source size (pages grow past 1024 for large
            // images, up to 8192), and zooming in shows that detail. Do not
            // downscale the overlay copy; the OCR pass already ran on the original.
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
                        handler.removeCallbacks(imageTimeout)
                        view.scheduleFrame()
                        // Reveal only after the frame that draws the screenshot:
                        // two animation callbacks keep the first visible frame from
                        // being the surface's empty (black) one.
                        view.postOnAnimation {
                            view.postOnAnimation {
                                if (!closed) {
                                    view.alpha = 1f
                                    view.visibility = View.VISIBLE
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "screenshot upload failed", t)
                        fail()
                    }
                }
            }
        }
    }

    fun setPreview(line: Int, char: Int, png: ByteArray) {
        if (closed) return
        try {
            RuneOverlayBridge.setPreview(line, char, png)
            // The preview arrives from an IO coroutine; schedule the frame on the
            // view's thread. Choreographer is thread-local, so this cannot be done
            // directly from IO.
            view.post {
                if (!closed) view.scheduleFrame()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "preview upload failed", t)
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
            // Rune commits the update on its own thread; asking for a vsync here
            // as well keeps a state change from sitting behind a lost frame.
            view.scheduleFrame()
        } catch (t: Throwable) {
            Log.e(TAG, "state upload failed", t)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(actionPoll)
        handler.removeCallbacks(imageTimeout)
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
        const val IMAGE_TIMEOUT_MS = 6_000L
    }
}
