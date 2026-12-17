package com.holopengin.instantjpdict

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.widget.FrameLayout
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.holopengin.instantjpdict.data.CoreDatabase
import com.holopengin.instantjpdict.util.ImportProgress
import dev.rune.RuneView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The app's front door, now rendered by Rune.
 *
 * The Activity shell is deliberately still Android: windowing and insets, the
 * SAF document picker, runtime intents (accessibility settings, feedback email,
 * manual lookup, the camera) and the two short-lived database maintenance jobs
 * are all framework work. Every pixel of the home screen itself — the setup
 * card, the top-level buttons and the settings card — comes from the Rune app
 * mode, driven by [RuneAppModel] through [RuneAppHost].
 *
 * The behaviour is the Harbour flow unchanged: the shared settings surface, the
 * same dialog/launch entry points, the same one-shot shortcut routing and the
 * same status banner. Only the surface changed.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var runeView: RuneView
    private lateinit var host: RuneAppHost
    private lateinit var model: RuneAppModel

    /** The Rune host this activity's view was built in; see [RuneSurfaceEpoch]. */
    private var viewEpoch = 0L
    private var rebuilding = false
    private var deferred = false
    private var pendingStatus: String? = null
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

    internal val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { importDictionary(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge, as before: Rune spends the insets itself through
        // RuneView's WindowInsets listener, so the decor must not consume them.
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // The accessibility overlay is topmost. Creating a RuneView behind it
        // would tear its host down under the still-attached window, so a launch
        // or share intent that lands while it is up waits for its release.
        if (RuneSurfaceEpoch.canCreateAppSurface()) {
            installRuneSurface()
        } else {
            deferred = true
            showPlaceholder()
        }
        ensureBundledPitchDictionary()

        // Static shortcuts: cold launches arrive here with the shortcut action.
        // The screen just built is a routing artefact, so remove it; warm
        // re-entry keeps this activity as the screen the user came from.
        if (openCameraFrom(intent) || openLookupFrom(intent)) finish()
    }

    private fun installRuneSurface() {
        // The shared cdylib selects its AppSpec in nativeInit, which RuneView
        // calls in its constructor. Set the mode BEFORE creating the view.
        viewEpoch = RuneSurfaceEpoch.begin()
        RuneAppBridge.setHost(viewEpoch, RuneAppBridge.MODE_APP)
        RuneSurfaceEpoch.addPreemptListener(runePreemptListener)
        runeView = RuneView(this, RuneAppBridge.LIBRARY)
        host = RuneAppHost(runeView, viewEpoch) { action -> model.handle(action) }
        model = RuneAppModel(this, host)
        setContentView(runeView)
        host.start()
        model.start()
        pendingStatus?.let { status ->
            pendingStatus = null
            model.setStatus(status)
        }
        // The SurfaceView can be created after Rune's first frame; re-send the
        // state once the surface is attached so a launch never stays black.
        runeView.postOnAnimation {
            runeView.postOnAnimation {
                if (!isFinishing && !isDestroyed) model.refresh()
            }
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
        Log.d("MainActivity", "Rune slot free; installing the deferred app surface")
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
        // A foreign Rune host (the overlay, the share view) may have shut this
        // one down while the activity was paused or behind it. Rebuild first;
        // calling onResume into the dead view would be a native use-after-free.
        val live = RuneSurfaceEpoch.liveHost()
        if (live != viewEpoch) {
            // 0: the foreign host is gone, recreate; anything else: it is still
            // up over us, so this dead view must wait.
            if (live == 0L) maybeRebuildRune()
            return
        }
        host.onResume()
        // Returning from the camera/share host (or any pause) hands the
        // surface back; refresh so the screen is not left on its last frame.
        if (::model.isInitialized) model.refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The accessibility overlay is a window, not an activity: closing it
        // does not call onResume, only returns focus.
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
        // A normally finishing screen frees the slot for the screen behind it;
        // a screen destroyed by a recreate/foreign host must not.
        if (wasLive) RuneSurfaceEpoch.viewReleased(viewEpoch)
        super.onDestroy()
    }

    /**
     * Rebuild this screen's Rune surface after another `RuneView` replaced the
     * process' one live host. Only call when nothing is covering this window.
     */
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
        Log.d("MainActivity", "Rune host was replaced; recreating the app screen")
        rebuilding = true
        // Swapping the SurfaceView in place leaves the window black; a fresh
        // Activity is the known-good surface path. The catalog/manager modal is
        // transient and returns to the home screen.
        recreate()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val alive = ::host.isInitialized && RuneSurfaceEpoch.liveHost() == viewEpoch
        if (!alive || !host.handleBack()) super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // No finish(): this instance is already the top of the task and is the
        // previous screen Back should return to.
        openCameraFrom(intent) || openLookupFrom(intent)
    }

    /** #82: shortcut → viewfinder, one-shot action clearing on the real intent. */
    private fun openCameraFrom(intent: Intent): Boolean {
        if (!CameraShortcut.opensCamera(intent.action)) return false
        intent.action = null
        Log.d("MainActivity", "camera shortcut: opening the viewfinder")
        openCamera()
        return true
    }

    /** #89: shortcut → manual lookup, same one-shot routing. */
    private fun openLookupFrom(intent: Intent): Boolean {
        if (!ManualLookupShortcut.opensLookup(intent.action)) return false
        intent.action = null
        Log.d("MainActivity", "lookup shortcut: opening the manual lookup screen")
        openManualLookup()
        return true
    }

    internal fun openManualLookup() {
        startActivity(
            Intent(this, ManualLookupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    internal fun openCamera() {
        startActivity(
            Intent(this, ProtoCameraActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    /** The feedback path: the user's own mail app, pre-filled with build info. */
    internal fun sendFeedback() {
        val body = buildString {
            appendLine("(Describe your feedback or the problem here)")
            appendLine()
            appendLine("—")
            appendLine(Feedback.appVersion(this@MainActivity))
            appendLine(Feedback.deviceInfo())
        }
        try {
            startActivity(Feedback.emailIntent(this, "InstantJPDict feedback", body))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No email app found", Toast.LENGTH_LONG).show()
        }
    }

    /** #43: first-launch install of the bundled dictionaries vendored in the APK. */
    private fun ensureBundledPitchDictionary() {
        lifecycleScope.launch {
            val settings = SettingsStore.get(applicationContext)
            val firstRun = !settings.firstRunComplete()
            val result = CoreDatabase.get(applicationContext)
                .ensureBundledDictionaries(applicationContext)
            result.fold(
                onSuccess = { count ->
                    settings.setFirstRunComplete(true)
                    if (firstRun) {
                        applyStatus(if (count > 0) "Bundled dictionary ready" else "")
                    }
                },
                onFailure = { e ->
                    Log.e("MainActivity", "bundled dictionary install failed", e)
                    if (firstRun) {
                        applyStatus("Bundled dictionary install failed: ${e.message}")
                    }
                },
            )
        }
    }

    private fun applyStatus(text: String) {
        if (::model.isInitialized) {
            model.setStatus(text)
        } else {
            pendingStatus = text
        }
    }

    /** The SAF import result: the picker stays Android, the status lives in Rune. */
    private fun importDictionary(uri: Uri) {
        val name = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst()) cursor.getString(nameIndex) else "Imported Dictionary"
        } ?: "Imported Dictionary"

        model.setStatus(ImportProgress.importing(0, null, name, indeterminate = true))
        lifecycleScope.launch {
            try {
                val result = CoreDatabase.get(applicationContext).importZip(applicationContext, uri) { progress ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        model.setStatus(
                            ImportProgress.importing(progress, null, name, indeterminate = true)
                        )
                    }
                }
                model.setStatus(result.fold(
                    onSuccess = { count -> ImportProgress.done(count, name, builtIn = false) },
                    onFailure = { e -> ImportProgress.failure(e.message) }
                ))
            } catch (e: Exception) {
                model.setStatus(ImportProgress.failure(e.message))
            }
        }
    }
}
