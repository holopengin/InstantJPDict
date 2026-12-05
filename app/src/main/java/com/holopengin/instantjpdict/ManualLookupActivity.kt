package com.holopengin.instantjpdict

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.holopengin.instantjpdict.data.GlossIndexer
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

    /** Exposed for [ManualLookupProcessTextTest]; the Rune tree has no result view. */
    internal val resultCount: Int
        get() = if (::model.isInitialized) model.resultCount else 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        OverlayEnvironment.prepare(this, controller, lookupScope)
        GlossIndexer.requestIndex(this)

        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            Log.d(TAG, "process-text lookup, readOnly=${isProcessTextReadOnly()}")
        }

        // The shared cdylib selects its AppSpec in nativeInit, which RuneView
        // calls in its constructor. Set the mode BEFORE creating the view.
        RuneAppBridge.setAppMode()
        runeView = RuneView(this, RuneAppBridge.LIBRARY)
        host = RuneAppHost(runeView) { action -> model.handle(action) }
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
        applyIncomingText()
    }

    override fun onResume() {
        super.onResume()
        if (::host.isInitialized) {
            host.onResume()
            if (::model.isInitialized) model.start()
        }
    }

    override fun onPause() {
        if (::host.isInitialized) host.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::host.isInitialized) host.close()
        lookupScope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!::host.isInitialized || !host.handleBack()) super.onBackPressed()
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
    }
}
