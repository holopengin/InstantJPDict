package com.holopengin.instantjpdict

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.FrameLayout
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import com.holopengin.instantjpdict.data.CoreDatabase
import dev.rune.RuneView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * #89: the manual lookup screen — a search box and the same dictionary cards the
 * OCR overlay's popup shows, now rendered by Rune.
 *
 * The screen exists because OCR is the app's only door otherwise: if the
 * recogniser misreads, or the text is in another app or the clipboard, there is
 * no way to look it up. [RuneManualModel] keeps the shared lookup chain and the
 * result rendering; this Activity owns the Rune surface and the intents.
 *
 * Three ways in beyond the launcher (the home-screen button and the static
 * shortcut both land here through [MainActivity]):
 *  - `ACTION_SEND` + `text/plain` — a shared selection prefills the box and is
 *    looked up on create;
 *  - `ACTION_PROCESS_TEXT` (`text/plain`) — the selection toolbar's entry. The
 *    text is read from `EXTRA_PROCESS_TEXT` and the screen stays up with the
 *    results, exactly like a share. We never set a replacement result, because
 *    this is a lookup, not a text transformer — Back returns to the sender;
 *  - an ordinary explicit launch from the home screen, with an empty box.
 */
class ManualLookupActivity : AppCompatActivity() {

    /** The wiring host's scope, mirroring [ShareImageActivity.overlayScope]: the
     *  optional #44 table loads and the bookmark writes run here, cancelled with
     *  the activity. */
    private val lookupScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val controller = OcrOverlayStateController()

    private lateinit var runeView: RuneView
    private lateinit var host: RuneAppHost
    private lateinit var model: RuneManualModel
    private var viewEpoch = 0L
    private var rebuilding = false
    private var deferred = false
    private var pendingRestoredQuery: String? = null
    private val rebuildHandler = Handler(Looper.getMainLooper())
    /**
     * Another Rune host took the process slot: this view's native host is gone,
     * so detach its SurfaceHolder callback before the window destroys the
     * surface. Rune dispatches `surfaceDestroyed` to the current host, which
     * would otherwise detach the new host's surface (B3).
     */
    private val runePreemptListener: (Long) -> Unit = { preemptedEpoch ->
        if (preemptedEpoch == viewEpoch && ::runeView.isInitialized) {
            runeView.cancelFrame()
            runeView.holder.removeCallback(runeView)
        }
    }

    private val runeSurfaceListener: () -> Unit = {
        rebuildHandler.post {
            if (::host.isInitialized) maybeRebuildRune() else maybeInstallDeferredRune()
        }
    }

    /** Exposed for [ManualLookupProcessTextTest]; the Rune tree has no result view. */
    internal val resultCount: Int
        get() = if (::model.isInitialized) model.resultCount else 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        OverlayEnvironment.prepare(this, controller, lookupScope)
        CoreDatabase.get(this).requestGlossIndex()

        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            Log.d(TAG, "process-text lookup, readOnly=${isProcessTextReadOnly()}")
        }

        pendingRestoredQuery = savedInstanceState?.getString(STATE_QUERY)
        if (RuneSurfaceEpoch.canCreateAppSurface()) {
            installRuneSurface()
        } else {
            deferred = true
            showPlaceholder()
        }
    }

    private fun installRuneSurface() {
        // The shared cdylib selects its AppSpec in nativeInit, which RuneView
        // calls in its constructor. Set the mode BEFORE creating the view.
        viewEpoch = RuneSurfaceEpoch.begin()
        RuneAppBridge.setHost(viewEpoch, RuneAppBridge.MODE_APP)
        RuneSurfaceEpoch.addPreemptListener(runePreemptListener)
        runeView = RuneView(this, RuneAppBridge.LIBRARY)
        host = RuneAppHost(runeView, viewEpoch) { action -> model.handle(action) }
        model = RuneManualModel(
            activity = this,
            host = host,
            controller = controller,
            scope = lookupScope,
            onFinish = { finish() },
            onHideIme = {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(runeView.windowToken, 0)
            },
        )
        setContentView(runeView)
        host.start()
        model.start()
        // The SurfaceView can be created after Rune's first frame; re-send the
        // state once the surface is attached so a launch never stays black.
        runeView.postOnAnimation {
            runeView.postOnAnimation {
                if (!isFinishing && !isDestroyed) model.start()
            }
        }
        val restored = pendingRestoredQuery
        if (!restored.isNullOrBlank()) {
            model.prefill(restored)
        } else {
            applyIncomingText()
        }
        deferred = false
    }

    private fun showPlaceholder() {
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(getColor(android.R.color.background_light))
            }
        )
    }

    private fun maybeInstallDeferredRune() {
        if (!deferred || ::host.isInitialized || isFinishing || isDestroyed) return
        if (RuneSurfaceEpoch.liveHost() != 0L) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!hasWindowFocus()) return
        Log.d(TAG, "Rune slot free; installing the deferred manual surface")
        installRuneSurface()
    }

    override fun onResume() {
        super.onResume()
        rebuilding = false
        RuneSurfaceEpoch.removeReleaseListener(runeSurfaceListener)
        RuneSurfaceEpoch.addReleaseListener(runeSurfaceListener)
        if (!::host.isInitialized) {
            maybeInstallDeferredRune()
            return
        }
        val live = RuneSurfaceEpoch.liveHost()
        if (live != viewEpoch) {
            // 0: the foreign host is gone, recreate; anything else: it is still
            // up over us, so this dead view must wait.
            if (live == 0L) maybeRebuildRune()
            return
        }
        host.onResume()
        if (::model.isInitialized) model.start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (::host.isInitialized) maybeRebuildRune() else maybeInstallDeferredRune()
        }
    }

    override fun onStart() {
        super.onStart()
        if (::host.isInitialized) host.onStart()
    }

    override fun onStop() {
        if (::host.isInitialized && RuneSurfaceEpoch.liveHost() != viewEpoch &&
            ::runeView.isInitialized
        ) {
            // A foreign host already replaced this view; cancel the pending
            // frame and stop its surface callbacks before the window goes.
            runeView.cancelFrame()
            runeView.holder.removeCallback(runeView)
        } else if (::host.isInitialized && RuneSurfaceEpoch.liveHost() == viewEpoch) {
            host.onStop()
        }
        super.onStop()
    }

    override fun onPause() {
        RuneSurfaceEpoch.removeReleaseListener(runeSurfaceListener)
        if (::host.isInitialized) host.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        RuneSurfaceEpoch.removeReleaseListener(runeSurfaceListener)
        RuneSurfaceEpoch.removePreemptListener(runePreemptListener)
        val wasLive = ::host.isInitialized && RuneSurfaceEpoch.liveHost() == viewEpoch
        if (::host.isInitialized) {
            if (wasLive) {
                host.close()
                if (::runeView.isInitialized) runeView.holder.removeCallback(runeView)
            } else {
                // The framework may destroy this dead SurfaceView later; stop
                // its surface callbacks from reaching the live host.
                if (::runeView.isInitialized) runeView.holder.removeCallback(runeView)
                host.abandon()
            }
        }
        if (wasLive) RuneSurfaceEpoch.viewReleased(viewEpoch)
        lookupScope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val alive = ::host.isInitialized && RuneSurfaceEpoch.liveHost() == viewEpoch
        if (!alive || !host.handleBack()) super.onBackPressed()
    }

    /** Rebuild after another `RuneView` replaced the process' one live host. */
    private fun maybeRebuildRune() {
        if (isFinishing || isDestroyed) return
        if (!::runeView.isInitialized || !::host.isInitialized || !::model.isInitialized) return
        val live = RuneSurfaceEpoch.liveHost()
        if (live == viewEpoch) return
        // A foreign host still owns the process slot: the overlay is covering
        // us. Recreating now would tear that host down.
        if (live != 0L) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!hasWindowFocus()) return
        if (rebuilding) return
        Log.d(TAG, "Rune host was replaced; recreating the manual screen")
        rebuilding = true
        // A fresh Activity is the one path proven to bring a Rune surface up;
        // swapping the SurfaceView in place leaves the window black. The query
        // is carried through onSaveInstanceState so typing survives.
        recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::model.isInitialized) {
            outState.putString(STATE_QUERY, model.currentQuery)
        } else {
            pendingRestoredQuery?.let { outState.putString(STATE_QUERY, it) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIncomingText()
    }

    // ---- incoming text ----

    /**
     * The text this launch carries, or null for an ordinary launch.
     *
     * `ACTION_PROCESS_TEXT` is the selection toolbar's shape and carries
     * `EXTRA_PROCESS_TEXT`; `ACTION_SEND` is a share and carries `EXTRA_TEXT`.
     * Both are `text/plain` (the manifest filters say so), so either is a plain
     * string to look up.
     */
    private fun readIncomingText(): String? {
        return when (intent?.action) {
            Intent.ACTION_PROCESS_TEXT -> {
                @Suppress("DEPRECATION")
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getStringExtra(Intent.EXTRA_TEXT)
            }
            else -> null
        }
    }

    /** True when the selection toolbar marked this lookup read-only. */
    private fun isProcessTextReadOnly(): Boolean =
        intent?.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false) == true

    private fun applyIncomingText() {
        val text = readIncomingText()?.trim().orEmpty()
        if (text.isEmpty() || !::model.isInitialized) return
        model.prefill(text)
    }

    private companion object {
        const val TAG = "ManualLookupActivity"
        const val STATE_QUERY = "manual_query"
    }
}
