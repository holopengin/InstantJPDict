package com.holopengin.instantjpdict

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.PopupMenu
import dev.rune.RuneView
import uniffi.nav_graph_core.CopyTargetRecord
import java.nio.ByteBuffer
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

    fun setImageRgba(epoch: Long, width: Int, height: Int, rgba: ByteBuffer) =
        nativeSetImageRgba(epoch, width, height, rgba)

    fun setState(epoch: Long, json: String) {
        nativeSetState(epoch, json)
    }

    fun takeAction(epoch: Long): String? = nativeTakeAction(epoch)

    /**
     * Drop the previous session's screenshot/state before a new overlay is created.
     * The cdylib keeps them in process-wide statics, so without this an immediately
     * visible overlay would flash the last screenshot it drew.
     */
    fun reset() = nativeReset()

    /** The crop of the character under correction, for the alternatives header. */
    fun setPreview(epoch: Long, line: Int, char: Int, png: ByteArray) =
        nativeSetPreview(epoch, line, char, png)

    /** Gamepad dictionary scroll: +1 down, -1 up. */
    fun scroll(epoch: Long, direction: Int) = nativeScroll(epoch, direction)

    /**
     * Load the cdylib before the first activation. The object's initializer is
     * only `System.loadLibrary`; touching it from the service connect keeps that
     * dlopen off the press path without constructing a RuneView (which would
     * claim the process' one live view).
     */
    fun prewarm() = Unit

    private external fun nativeSetImageRgba(epoch: Long, width: Int, height: Int, rgba: ByteBuffer)
    private external fun nativeSetState(epoch: Long, json: String)
    private external fun nativeTakeAction(epoch: Long): String?
    private external fun nativeReset()
    private external fun nativeSetPreview(epoch: Long, line: Int, char: Int, png: ByteArray)
    private external fun nativeScroll(epoch: Long, direction: Int)
}

class RuneOverlayHost(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onAction: (JSONObject) -> Unit,
    private val onImageFailed: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The host slot this view took; released with [RuneSurfaceEpoch.viewReleased]. */
    val epoch: Long
    private val view: RuneView

    init {
        // This host replaces the process' one live Rune view; the app screens
        // compare this epoch when the overlay is gone.
        val e = RuneSurfaceEpoch.begin("overlay")
        // The shared cdylib picks its AppSpec in nativeInit, which RuneView
        // calls in its constructor. Select the host epoch/mode before it.
        RuneAppBridge.setHost(e, RuneAppBridge.MODE_OVERLAY)
        epoch = e
        view = try {
            RuneView(context, LIBRARY)
        } catch (t: Throwable) {
            // The slot was claimed but no host exists; release it or every app
            // screen refuses to rebuild forever (H6).
            RuneSurfaceEpoch.viewReleased(e)
            throw t
        }
    }
    private var shown = false
    private var closed = false
    private var destroyed = false

    private val imageTimeout = Runnable {
        if (!closed) {
            Log.e(TAG, "Rune overlay never received the screenshot; closing")
            fail()
        }
    }

    private val actionPoll = object : Runnable {
        override fun run() {
            if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
            while (true) {
                val action = RuneOverlayBridge.takeAction(epoch) ?: break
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
            destroyView()
            false
        }
    }

    fun setImage(bitmap: Bitmap) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        val queuedAt = SystemClock.elapsedRealtime()
        ioScope.launch {
            val encodeStart = SystemClock.elapsedRealtime()
            // takeScreenshot returns a HARDWARE bitmap on recent Android, which
            // cannot be read back pixel by pixel. Copy to ARGB_8888 first, then to
            // a direct buffer: Rune takes tightly packed RGBA, and a direct buffer
            // keeps the 10 MB upload to one copy instead of Java→JNI→Rust.
            val source = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } ?: run {
                Log.e(TAG, "screenshot ARGB_8888 copy failed")
                withContext(Dispatchers.Main) { fail() }
                return@launch
            }
            val width = source.width
            val height = source.height
            val rgba = try {
                ByteBuffer.allocateDirect(source.byteCount).also {
                    source.copyPixelsToBuffer(it)
                    it.rewind()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenshot pixel copy failed", t)
                withContext(Dispatchers.Main) { fail() }
                return@launch
            } finally {
                if (source !== bitmap) source.recycle()
            }
            Log.d(TAG, "screenshot copied in ${SystemClock.elapsedRealtime() - encodeStart} ms")
            withContext(Dispatchers.Main) {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                    try {
                        val uploadStart = SystemClock.elapsedRealtime()
                        RuneOverlayBridge.setImageRgba(epoch, width, height, rgba)
                        handler.removeCallbacks(imageTimeout)
                        view.scheduleFrame()
                        Log.d(TAG, "screenshot uploaded in ${SystemClock.elapsedRealtime() - uploadStart} ms")
                        // Reveal only after the frame that draws the screenshot:
                        // two animation callbacks keep the first visible frame from
                        // being the surface's empty (black) one.
                        view.postOnAnimation {
                            view.postOnAnimation {
                                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                                    view.alpha = 1f
                                    view.visibility = View.VISIBLE
                                    Log.d(TAG, "screenshot revealed ${SystemClock.elapsedRealtime() - queuedAt} ms after setImage")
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
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            RuneOverlayBridge.setPreview(epoch, line, char, png)
            // The preview arrives from an IO coroutine; schedule the frame on the
            // view's thread. Choreographer is thread-local, so this cannot be done
            // directly from IO.
            view.post {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) view.scheduleFrame()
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

    /** Push the shared `OverlaySession::view_snapshot_json()` frame directly. */
    internal fun setStateJson(json: String) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            RuneOverlayBridge.setState(epoch, json)
            // Rune commits the update on its own thread; asking for a vsync here
            // as well keeps a state change from sitting behind a lost frame.
            view.scheduleFrame()
        } catch (t: Throwable) {
            Log.e(TAG, "state upload failed", t)
        }
    }

    /** Scroll the lookup sheet (gamepad L1/R1). */
    fun scroll(direction: Int) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            RuneOverlayBridge.scroll(epoch, direction)
        } catch (t: Throwable) {
            Log.e(TAG, "scroll request failed", t)
        }
    }

    /** Long-press copy menu anchored to the overlay surface. */
    fun showCopyMenu(targets: List<CopyTargetRecord>, onPick: (CopyTargetRecord) -> Unit) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            val menu = PopupMenu(context, view)
            targets.forEachIndexed { index, target ->
                menu.menu.add(0, index, index, target.label)
            }
            menu.setOnMenuItemClickListener { item ->
                targets.getOrNull(item.itemId)?.let(onPick)
                true
            }
            menu.show()
        } catch (t: Throwable) {
            Log.e(TAG, "copy menu failed", t)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(actionPoll)
        handler.removeCallbacks(imageTimeout)
        ioScope.cancel()
        val wasLive = RuneSurfaceEpoch.liveHost() == epoch
        if (shown) {
            shown = false
            try {
                if (wasLive) {
                    view.onPause()
                } else {
                    // The view's host is gone; detaching it must not call
                    // nativeSurfaceDestroyed on the live replacement host.
                    view.holder.removeCallback(view)
                }
                windowManager.removeViewImmediate(view)
            } catch (t: Throwable) {
                Log.e(TAG, "Rune overlay removal failed", t)
            }
        }
        if (wasLive) {
            destroyView()
            try {
                view.holder.removeCallback(view)
            } catch (t: Throwable) {
                Log.w(TAG, "Surface callback removal failed", t)
            }
            // Drop the full screenshot and parsed state with the host (H7).
            RuneOverlayBridge.reset()
            // Wake the app screen behind: the slot is free now.
            RuneSurfaceEpoch.viewReleased(epoch)
        } else {
            // Another host already shut this view down. Calling onDestroy (or
            // reset) here would act on that new host (B3).
            destroyed = true
        }
    }

    /** Tear down a host that was prepared but never shown (or already closed). */
    private fun destroyView() {
        if (destroyed) return
        destroyed = true
        try {
            view.onDestroy()
        } catch (t: Throwable) {
            Log.e(TAG, "Rune view teardown failed", t)
        }
    }

    private companion object {
        const val TAG = "RuneOverlay"
        const val LIBRARY = "rune_overlay"
        const val ACTION_POLL_MS = 40L
        const val IMAGE_TIMEOUT_MS = 6_000L
    }
}
