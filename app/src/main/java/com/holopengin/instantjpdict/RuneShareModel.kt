package com.holopengin.instantjpdict

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.PopupMenu
import com.holopengin.instantjpdict.util.BookmarkCandidate
import dev.rune.RuneView
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.nav_graph_core.BookmarkCandidateRecord
import uniffi.nav_graph_core.CopyTargetRecord

/**
 * The Rune model for [ShareImageActivity], the same shared-session contract the
 * accessibility service uses. The activity owns the image/OCR lifecycle; this
 * class pushes the shared `OverlaySessionHandle` snapshot JSON, handles the
 * effect seam and the action queue.
 */
internal class RuneShareModel(
    private val context: Context,
    private val controller: OcrOverlayStateController,
    private val scope: CoroutineScope,
    private val view: RuneView,
    private val passMutex: Mutex,
    val epoch: Long,
    private val onClose: () -> Unit,
    private val onAlternativesOpened: (line: Int, char: Int) -> Unit,
) : OverlayEffectHost {
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var polling = false
    private var generation = 0L

    private val poll = object : Runnable {
        override fun run() {
            if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
            while (true) {
                val action = RuneOverlayBridge.takeAction(epoch) ?: break
                try {
                    controller.handleAction(JSONObject(action))
                } catch (t: Throwable) {
                    Log.e(TAG, "Rune action failed: $action", t)
                }
                if (closed) return
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    init {
        controller.effectHost = this
        controller.onStateChanged = { push() }
        controller.bindScope(scope)
    }

    fun start() {
        view.visibility = View.INVISIBLE
        view.alpha = 0f
        resume()
    }

    fun pause() {
        if (closed) return
        polling = false
        handler.removeCallbacks(poll)
        if (RuneSurfaceEpoch.liveHost() == epoch) view.onPause()
    }

    fun resume() {
        if (closed) return
        val live = RuneSurfaceEpoch.liveHost() == epoch
        if (live) view.onResume()
        if (live && !polling) {
            polling = true
            handler.postDelayed(poll, POLL_MS)
        }
    }

    fun setImage(bitmap: Bitmap): Job {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return Job().apply { complete() }
        return scope.launch {
            val source = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } ?: run {
                Log.e(TAG, "ARGB_8888 copy failed")
                return@launch
            }
            val width = source.width
            val height = source.height
            val rgba = try {
                withContext(Dispatchers.IO) {
                    ByteBuffer.allocateDirect(source.byteCount).also {
                        source.copyPixelsToBuffer(it)
                        it.rewind()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "pixel copy failed", t)
                null
            } finally {
                if (source !== bitmap) source.recycle()
            }
            val buffer = rgba ?: return@launch
            withContext(Dispatchers.Main) {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                    try {
                        RuneOverlayBridge.setImageRgba(epoch, width, height, buffer)
                        view.postOnAnimation {
                            view.postOnAnimation {
                                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) {
                                    view.alpha = 1f
                                    view.visibility = View.VISIBLE
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "screenshot upload failed", t)
                    }
                }
            }
        }
    }

    private fun configureForImage(image: Bitmap) {
        val density = context.resources.displayMetrics.density
        val settings = SettingsStore.get(context).snapshot()
        controller.resetForPage(
            imgW = image.width,
            imgH = image.height,
            windowW = image.width / density,
            windowH = image.height / density,
        )
        val statusBarPx = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }
            ?.let { context.resources.getDimensionPixelSize(it) }
            ?: (24 * density).toInt()
        controller.configureFromSettings(
            settings = settings,
            density = density,
            statusBarHeight = statusBarPx / density,
            showBack = true,
        )
    }

    fun runOcr(image: Bitmap, engine: OcrEngine): Job = scope.launch {
        generation++
        val pass = generation
        configureForImage(image)
        controller.setStatus("Recognising…", progress = null, loading = true)
        val started = android.os.SystemClock.elapsedRealtime()
        val pageLines = try {
            withContext(Dispatchers.IO) {
                passMutex.withLock { engine.recognizePage(image) }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.e(TAG, "share OCR failed", t)
            if (closed || pass != generation) return@launch
            controller.setStatus("OCR failed", progress = null, loading = false)
            return@launch
        }
        if (closed || pass != generation) return@launch
        controller.installPage(
            pageLines.map { it.first },
            pageLines.map { it.second },
        )
        val lineCount = pageLines.size
        val status = if (lineCount == 0) {
            "No text found"
        } else {
            "$lineCount ln | ${controller.activeCharCount()} chr | " +
                "${android.os.SystemClock.elapsedRealtime() - started}ms"
        }
        controller.setStatus(status, progress = null, loading = false)
    }

    /**
     * A device turn / container resize kept the OCR run: recompose the image at
     * the new container size and refit the shared session's boxes with the
     * shared `ImageShareFit::refit` transform instead of re-OCRing.
     */
    fun refitImage(composed: Bitmap, before: ImageShareFit.Placement, after: ImageShareFit.Placement): Job {
        val refit = ImageShareFit.refit(before, after)
        val density = context.resources.displayMetrics.density
        controller.refitBoxes(
            refit = refit,
            imageWidth = composed.width,
            imageHeight = composed.height,
            windowWidth = composed.width / density,
            windowHeight = composed.height / density,
        )
        return setImage(composed)
    }

    fun closeLayer(): Boolean {
        if (controller.panelName() == null) return false
        controller.dispatch(controller.session.closePanel())
        return true
    }

    fun abandon() {
        if (closed) return
        closed = true
        polling = false
        handler.removeCallbacks(poll)
    }

    fun close() {
        if (closed) return
        closed = true
        polling = false
        handler.removeCallbacks(poll)
    }

    /**
     * Upload the alternatives preview crop for ([line], [char]) — an encoded
     * PNG, or empty to clear. A crop that lands after the panel has moved on to
     * another character (or closed) is dropped here.
     */
    fun setPreview(line: Int, char: Int, png: ByteArray) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        if (controller.panelName() != "alternatives") return
        val anchor = controller.alternativesAnchor()
        if (anchor != null && anchor != (line to char)) return
        try {
            RuneOverlayBridge.setPreview(epoch, line, char, png)
            view.post {
                if (!closed && RuneSurfaceEpoch.liveHost() == epoch) view.scheduleFrame()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "preview upload failed", t)
        }
    }

    private fun push() {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            RuneOverlayBridge.setState(epoch, controller.snapshotJson())
            view.scheduleFrame()
        } catch (t: Throwable) {
            Log.e(TAG, "state upload failed", t)
        }
    }

    // ── OverlayEffectHost ──────────────────────────────────────────────────

    override fun clipboard(value: String, label: String) {
        if (value.isEmpty()) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label.ifBlank { "InstantJPDict" }, value))
        } catch (t: Throwable) {
            Log.e(TAG, "copy failed", t)
        }
    }

    override suspend fun persistBookmark(candidate: BookmarkCandidateRecord): Boolean =
        BookmarkStore.toggle(
            context,
            BookmarkCandidate(
                kanji = candidate.kanji,
                reading = candidate.reading,
                dictionaryName = candidate.dictionaryName,
                definitionsText = candidate.definitionsText,
            ),
        )

    override fun closeOverlay() = onClose()

    override fun requestPreview(line: Int, char: Int) = onAlternativesOpened(line, char)

    override fun showCopyMenu(targets: List<CopyTargetRecord>) {
        if (closed || RuneSurfaceEpoch.liveHost() != epoch) return
        try {
            val menu = PopupMenu(context, view)
            targets.forEachIndexed { index, target ->
                menu.menu.add(0, index, index, target.label)
            }
            menu.setOnMenuItemClickListener { item ->
                targets.getOrNull(item.itemId)?.let { controller.applyCopyTarget(it) }
                true
            }
            menu.show()
        } catch (t: Throwable) {
            Log.e(TAG, "copy menu failed", t)
        }
    }

    private companion object {
        const val TAG = "RuneShare"
        const val POLL_MS = 40L
    }
}
