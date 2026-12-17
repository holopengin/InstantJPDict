package com.holopengin.instantjpdict

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.view.animation.DecelerateInterpolator
import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.gson.Gson
import com.holopengin.instantjpdict.util.BlankGaps
import com.holopengin.instantjpdict.util.BookmarkCandidate
import com.holopengin.instantjpdict.util.CharLm
import com.holopengin.instantjpdict.util.InferLog
import com.holopengin.instantjpdict.util.Deinflector
import com.holopengin.instantjpdict.util.DeinflectionChain
import com.holopengin.instantjpdict.util.ComponentTable
import com.holopengin.instantjpdict.util.FuriganaAligner
import com.holopengin.instantjpdict.util.JapaneseUtil
import com.holopengin.instantjpdict.util.KanjiVariants
import com.holopengin.instantjpdict.util.OovCandidates
import com.holopengin.instantjpdict.util.OovSuggestions
import com.holopengin.instantjpdict.util.PitchAccent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale
import org.json.JSONObject

class OcrAccessibilityService : AccessibilityService() {

    /**
     * The window manager for the overlay's window. Non-null by construction: it
     * used to be a nullable field written as a side effect of adding the floating
     * button, the only writer, and #105 removed that writer — a null there would
     * turn `addView` into a silent no-op, so the value is derived instead of
     * stored ([by lazy] so the service context is not touched before the first
     * use, which is always after [onCreate]).
     */
    private val windowManager: WindowManager by lazy {
        getSystemService(WINDOW_SERVICE) as WindowManager
    }

    /** Set in onDestroy so a pending trigger cannot open an overlay during teardown. */
    private var isDestroyed = false
    /** experiment/rune-overlay: the Rune overlay, or null when no overlay is showing. */
    private var runeOverlay: RuneOverlayHost? = null
    /** A host constructed while the screenshot is in flight, not yet added to a window. */
    private var preparedRuneHost: RuneOverlayHost? = null
    private val overlayActive: Boolean get() = runeOverlay != null

    /** The captured page, kept only for the alternatives character preview crop. */
    private var runeImage: Bitmap? = null
    private var runePreviewJob: Job? = null
    /** Hold-to-repeat job for gamepad / hardware navigation keys. */
    private var gamepadRepeatJob: Job? = null
    private var gamepadRepeatKeyCode = 0
    private var gamepadRepeatAction: uniffi.nav_graph_core.OverlayGamepadAction? = null
    /**
     * A1/#86: the overlay pass currently inside the nets, or null when none has
     * run. Kept so [onDestroy] can defer `ocrEngine.close()` behind it — a
     * cancellation cannot interrupt a non-suspending native detect, and closing
     * under one is the crash documented in [closeEngineBehindPass].
     */
    private var ocrPass: Job? = null
    private lateinit var ocrEngine: OcrEngine
    /**
     * A8/#86: the engine is constructed on `Dispatchers.IO` (asset copies + two
     * native net loads), so this is that construction. [showScreenshotOverlay]
     * joins it before an overlay can read `ocrEngine`, and [onDestroy] waits on
     * it before closing, so a construction the teardown outran is still closed.
     */
    private var engineReady: Job? = null
    private val controller = OcrOverlayStateController()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** #105: the post-delays below need a main-thread queue of their own now that
     *  there is no trigger view to post them on. */
    private val mainHandler = Handler(Looper.getMainLooper())
    /**
     * #105: when the last activation was accepted, for the bind-storm guard in
     * [captureFromActivation]. Elapsed realtime, monotonic — see the guard.
     */
    private var lastActivationAt = 0L

    /**
     * #105: which activation that was, for the one timing line that says whether a
     * trigger felt immediate ([showScreenshotOverlayNow]).
     */
    private var lastActivationReason = ""

    /**
     * #106: the package that was in front when this capture was asked for, recorded
     * before the overlay window exists (see [capture]).
     *
     * It names which window's tree answers. Without it the read has to guess among
     * windows that are *not* the app — and on the maintainer's device it guessed the
     * status bar, whose tree answered a Chrome page with one five-character node
     * while the app's tree was never read.
     */
    private var captureForeground: String? = null

    /**
     * #105: whether the framework currently has us bound.
     *
     * `onServiceConnected` is not once per activation: the framework also
     * re-connects a service that is **already enabled** — after a `serviceInfo`
     * change, a config change, or a rebind once the process is back — and none of
     * those are the user asking for a capture. A plain toggle always unbinds first
     * ([onUnbind]), so the unbind is what tells a fresh activation from a
     * re-connect.
     *
     * Deliberately in memory: a process restart starts it `false`, so a gesture
     * after the process was killed still captures. A persisted flag would catch
     * that rebind too, but a stale `true` surviving an unbind that was never
     * delivered would suppress every later capture — the worse failure of the two.
     */
    private var serviceBound = false


    private val overlayControllerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // #105: the button's show/hide branches are gone from the filter and
            // the code; what is left is the overlay's own lifecycle. Screen off ends
            // the session; a closed system dialog only matters when it closed over
            // the overlay.
            when (intent?.action) {
                // Screen off ends the session, whatever was on it.
                Intent.ACTION_SCREEN_OFF -> closeOverlay("screen off")
                // Deprecated and noisy: a Settings toggle, an IME, the power menu can
                // all close a system dialog. It matters only when it closed over our
                // overlay; on its own it must never disable the service — this was
                // one path that flipped the switch off under the user in Settings.
                Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> if (overlayActive) {
                    closeOverlay("system dialog closed over the overlay")
                }
            }
        }
    }
    
    
    private val pressedKeys = mutableSetOf<Int>()
    private var lastGlobalTriggerTime = 0L



    override fun onCreate() {
        super.onCreate()
        // A8/#86: built off the main thread. An AccessibilityService's onCreate must
        // not spend hundreds of milliseconds copying model assets and loading nets —
        // the system is waiting on this call. The first reader is [showScreenshotOverlay],
        // which joins [engineReady] before it can touch the engine.
        engineReady = serviceScope.launch {
            withContext(Dispatchers.IO) { ocrEngine = OcrEngine(this@OcrAccessibilityService) }
        }
        OverlayEnvironment.prepare(this, controller, serviceScope)
        controller.effectHost = object : OverlayEffectHost {
            override fun clipboard(value: String, label: String) {
                copyToClipboard(value, label)
            }

            override suspend fun persistBookmark(
                candidate: uniffi.nav_graph_core.BookmarkCandidateRecord,
            ): Boolean = try {
                BookmarkStore.toggle(
                    this@OcrAccessibilityService,
                    BookmarkCandidate(
                        kanji = candidate.kanji,
                        reading = candidate.reading,
                        dictionaryName = candidate.dictionaryName,
                        definitionsText = candidate.definitionsText,
                    ),
                )
            } catch (t: Throwable) {
                Log.e(TAG, "bookmark toggle failed", t)
                false
            }

            override fun closeOverlay() {
                this@OcrAccessibilityService.closeOverlay("rune close")
            }

            override fun requestPreview(line: Int, char: Int) {
                updateRunePreview(line, char)
            }

            override fun showCopyMenu(targets: List<uniffi.nav_graph_core.CopyTargetRecord>) {
                runeOverlay?.showCopyMenu(targets) { target ->
                    controller.applyCopyTarget(target)
                }
            }
        }
        controller.onStateChanged = { pushRuneState() }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            @Suppress("DEPRECATION")
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        }
        
        ContextCompat.registerReceiver(
            this,
            overlayControllerReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // A rotation invalidates the overlay: its text boxes were placed for the
        // old orientation.
        if (overlayActive) {
            closeOverlay("rotation")
        }
    }

    /**
     * #105: THE TRIGGER. Enabling the service is the capture request, and the
     * platform's own accessibility activations are the two halves of it:
     *
     *  - [onServiceConnected] — the platform shortcut's volume-key and
     *    two-finger-swipe gestures (and the accessibility-button tap, on a system
     *    where that toggles a lone service) *toggle the service at the system
     *    level*, so the bind is the only event we get. Nothing here draws a
     *    control: this replaces the floating button that used to stand in for it.
     *  - [accessibilityButtonCallback] — the nav-bar accessibility button, and
     *    whatever the user pinned to it, does NOT toggle, so it is a genuine
     *    per-activation trigger and arrives as a callback instead. It is the other
     *    half of "the system triggers themselves".
     *
     * The floating button these replace needed none of this: it was a view of
     * ours, so a drag, a hide on screen-off and a re-attach after the system
     * dropped its window were all part of keeping it usable. A platform
     * activation has no lifecycle to maintain — there is nothing to add, hide,
     * re-attach or position — which is the whole of what #105 deletes.
     *
     * Two caveats are inherent to that choice, not bugs to fix here:
     *
     *  1. `onServiceConnected` also fires when the system re-binds a service that
     *     was enabled all along — after a process restart, a configuration change,
     *     or an app update. Every such connect captures whatever is on screen at
     *     that moment. Distinguishing a user enable from a system re-bind is not
     *     available to an AccessibilityService, so the honest reading is "the
     *     service is (re)connected, so this is a capture".
     *  2. The FIRST enable therefore captures the Settings screen the user just
     *     enabled us from, which is not Japanese text and makes for a useless
     *     first overlay. It costs one tap on the overlay's close button.
     *
     * The guards below keep that honest without a button to show: a connect while
     * an overlay is already up, while the screen is off, or on the keyguard has
     * nothing worth capturing and stays silent (logged, not toasted), and a bind
     * storm — which the re-bind caveat makes routine — cannot open two overlays.
     */
    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                // #105: what puts us in the accessibility-button chooser, so the
                // user can pin us to the nav-bar button / accessibility button
                // without Settings. Pinned through `flagRequestAccessibilityButton`
                // in the service config too, for the same reason and so a fresh
                // install is offerable before the first bind has run.
                AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON
        serviceInfo = info
        // #105: the platform's accessibility-button callback. This is the API-35
        // replacement for the old `onAccessibilityButtonClicked(int)`, which no
        // longer exists on AccessibilityService (see [accessibilityButtonCallback]).
        //
        // Unregister first: registering the same callback object twice would deliver
        // every press twice, and this method runs on every connect, not once.
        accessibilityButtonController?.let { controller ->
            try {
                controller.unregisterAccessibilityButtonCallback(accessibilityButtonCallback)
            } catch (_: Exception) {
            }
            controller.registerAccessibilityButtonCallback(accessibilityButtonCallback)
        }
        // Load the Rune cdylib while the service is connecting, not on the
        // accessibility-button press. The object initializer only dlopens the
        // library; no RuneView is created, so the process' one live view stays
        // free for the app UI.
        serviceScope.launch(Dispatchers.IO) {
            try {
                val started = SystemClock.elapsedRealtime()
                RuneOverlayBridge.prewarm()
                Log.d(TAG, "rune library ready in ${SystemClock.elapsedRealtime() - started} ms")
            } catch (t: Throwable) {
                Log.e(TAG, "rune library preload failed", t)
            }
        }
        // #105: a connect is an activation only when the user toggled us on. The
        // framework also re-connects an already-enabled service — a `serviceInfo`
        // change, a config change, a rebind — without an unbind in between, and
        // those are not asks for a capture. The one residual is a rebind after the
        // *process* was killed: the flag is in memory, so that looks like a fresh
        // enable and captures. A missed gesture would be worse than a spurious
        // capture, so the uncertainty is resolved that way on purpose.
        val reconnected = serviceBound
        serviceBound = true
        if (reconnected) {
            Log.d(TAG, "re-connected while already bound; not an activation; not capturing")
            return
        }
        // #105: the framework re-enables an accessibility service when its app is
        // updated, and that connect is not an activation — on this device it fired
        // 1.9 s after the install, with the Settings screen on display. See
        // [isFirstRunSinceUpdate].
        if (isFirstRunSinceUpdate()) {
            Log.d(TAG, "first connect since the app was updated; not an activation; not capturing")
            return
        }
        captureFromActivation("service connected", freshBind = true)
    }

    /**
     * #105: the framework released us — the user toggled the service off, which is
     * the other half of the same gesture. Clearing [serviceBound] is what makes the
     * next toggle a fresh activation again, and it is why a connect with no unbind
     * before it is never treated as one.
     */
    override fun onUnbind(intent: Intent?): Boolean {
        serviceBound = false
        return super.onUnbind(intent)
    }

    /**
     * #105: the accessibility button — the nav-bar button, or whatever the user
     * pinned to it, which is also what the button drawer and the
     * accessibility-button shortcut reach — was activated.
     *
     * Unlike the platform shortcut's gestures, this does NOT toggle the service,
     * so it is a genuine per-activation trigger: it shares the guards,
     * the delay and the retry with [onServiceConnected] through
     * [captureFromActivation] rather than duplicating them.
     *
     * This is `AccessibilityButtonCallback.onClicked` because the direct
     * `onAccessibilityButtonClicked(int displayId)` override was deprecated in
     * API 33 and is gone from the API-35 `AccessibilityService`; the controller
     * callback is what that override became, and the only supported way to be told
     * about an accessibility-button press. The controller is display-scoped (the
     * no-arg one is the default display) and this service is single-display, so
     * there is one registration.
     */
    private val accessibilityButtonCallback =
        object : AccessibilityButtonController.AccessibilityButtonCallback() {
            override fun onClicked(button: AccessibilityButtonController) {
                captureFromActivation("accessibility button")
            }

            override fun onAvailabilityChanged(
                button: AccessibilityButtonController,
                available: Boolean,
            ) {
                // Logged, not surfaced: this fires when the user pins or unpins us
                // in Settings, and "the button is ours now" needs no dialog. It is
                // here so an on-device check can read the state out of logcat.
                Log.d(TAG, "accessibility button available=$available")
            }
        }

    /**
     * #105: the active window's package, or null when the framework will not say.
     *
     * The accessibility windows API is the one place a service can ask this without
     * another permission; [AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS]
     * is what populates it. Null is the "cannot tell" answer, and every caller
     * treats it as "not Settings" so an unreadable window cannot suppress a real
     * activation.
     */
    private fun activeWindowPackage(): String? =
        try {
            windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
        } catch (_: Exception) {
            null
        }

    /**
     * #106: the windows to read for this capture, best first (see
     * [ScreenTextReader.windowsToTry] for why the order is a walk, not a choice).
     *
     * #105's guard is untouched: [activeWindowPackage] still reads the plain active
     * window, because it runs before the overlay exists and must keep saying
     * "Settings" rather than "whatever is behind Settings".
     */
    private fun screenTextRoots(): List<AccessibilityNodeInfo> {
        val list = try {
            windows
        } catch (_: Exception) {
            return emptyList()
        }
        val bounds = Rect()
        val candidates = list.map { window ->
            window.getBoundsInScreen(bounds)
            val pkg = try {
                window.root?.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            ScreenTextReader.WindowCandidate(
                isActive = window.isActive,
                packageName = pkg,
                area = bounds.width().toLong() * bounds.height().toLong(),
                // #106: our own overlay window is the one to refuse; our *activity*
                // window carries the same package and is a legitimate source when the
                // user captures our own app.
                isOwnOverlay = pkg == packageName &&
                    window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            )
        }
        return ScreenTextReader.windowsToTry(candidates, captureForeground).mapNotNull { index ->
            try {
                list[index].root
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * #105: whether this connect is the first since the app was replaced.
     *
     * The framework re-enables an accessibility service when its app is updated,
     * and that connect is not a user activation: on this device it arrived 1.9 s
     * after the install, with the Settings screen on display. `lastUpdateTime` is
     * the signal — the first connect that sees a value different from the one this
     * process last recorded is that re-enable, whatever its delay, and it is
     * skipped; every later connect (the user's gestures) matches and captures.
     *
     * Persisted, unlike [serviceBound]: the update outlives the process, so the
     * signal must too. The failure a stale value can cause is the *opposite* of
     * [serviceBound]'s — one missed activation right after an update, never a
     * permanently suppressed trigger — because the value is written on the same
     * connect that reads it.
     */
    private fun isFirstRunSinceUpdate(): Boolean {
        val updatedAt = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            return false
        }
        val prefs = getSharedPreferences(ACCESSIBILITY_PREFS, Context.MODE_PRIVATE)
        if (prefs.getLong(KEY_SEEN_UPDATE_TIME, 0L) == updatedAt) return false
        // commit(), not apply(): the stand-down that follows can take the process
        // with it, and an async write that never lands re-arms this guard on every
        // later connect — every enable would look like the post-update one.
        prefs.edit().putLong(KEY_SEEN_UPDATE_TIME, updatedAt).commit()
        return true
    }

    /**
     * #105: the one gate in front of a capture, shared by both native activations.
     *
     * Silently skips (a log line, no toast — the user did not ask for anything, so
     * an error would be noise) when there is nothing to capture: an overlay is
     * already up, the screen is off, or the keyguard is locked. The timestamp is
     * stamped BEFORE those checks, so every activation that gets past the interval
     * spends the guard window: a bind storm is exactly the case where a second
     * connect arrives while the first is still in flight, and spending the window
     * on a skipped trigger too is what stops that pair from opening two overlays.
     *
     * The Settings-screen check is *not* here: it reads the accessibility windows
     * list, which is not populated yet when this runs (see [capture]), and the
     * just-updated check is in [onServiceConnected] because it must also persist
     * the signal.
     *
     * Elapsed realtime, not wall clock: this is a monotonic interval, and a user or
     * NTP changing the time must not make the guard pass or stall.
     */
    private fun captureFromActivation(reason: String, freshBind: Boolean = false) {
        if (isDestroyed) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastActivationAt < ACTIVATION_GUARD_MS) {
            // A duplicate, not an idle service: the earlier activation is already in
            // flight (armed or capturing), and standing down here would cancel it.
            Log.d(TAG, "activation '$reason' within ${ACTIVATION_GUARD_MS}ms of the last one; ignoring")
            return
        }
        lastActivationAt = now
        lastActivationReason = reason
        if (overlayActive) {
            Log.d(TAG, "activation '$reason' with the overlay already up; ignoring")
            return
        }
        val power = getSystemService(POWER_SERVICE) as? PowerManager
        if (power != null && !power.isInteractive) {
            Log.d(TAG, "activation '$reason' with the screen off; ignoring")
            return
        }
        val keyguard = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard != null && keyguard.isKeyguardLocked) {
            Log.d(TAG, "activation '$reason' on the keyguard; ignoring")
            return
        }
        // Only a fresh bind has to wait: the window server is still tearing the old
        // service instance down and will not serve a screenshot yet, and the
        // Settings gate that runs at capture time needs the accessibility windows
        // list to be populated. A live trigger — the accessibility button —
        // arrives on a service that is already running, where waiting 300 ms was
        // the whole of the delay the app-owned button never had. So the bind waits
        // [BIND_POST_DELAY_MS] and a live trigger waits the old button's own
        // [LIVE_POST_DELAY_MS].
        val postDelay = if (freshBind) BIND_POST_DELAY_MS else LIVE_POST_DELAY_MS
        mainHandler.postDelayed({ capture(reason, isRetry = false, freshBind = freshBind) }, postDelay)
    }

    /**
     * #105: the capture itself, and the single retry.
     *
     * One retry, never a loop: a failure here is either transient (the window
     * server was not ready) or structural (the display is secure — the secure
     * camera — in which case retrying just toasts the same error twice).
     * [ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT] is the platform's own rate
     * limit (two screenshots a second), and a retry inside that window would only
     * re-enter it, so that code is not retried at all — nor is a second failure
     * after a retry. The escape hatch in both cases is another user activation.
     */
    private fun capture(reason: String, isRetry: Boolean, freshBind: Boolean = false) {
        if (isDestroyed) return
        // The gate checked this at activation time; the retry comes ~800 ms later,
        // by which point the user may have activated again (the guard window has
        // passed) and an overlay of their own is up. Nothing to capture then.
        if (overlayActive) {
            Log.d(TAG, "activation '$reason': an overlay is up by capture time; not capturing")
            return
        }
        // #105: the Settings gate belongs to the BIND activation — turning the
        // service on from Settings must not scan the screen it is being configured
        // from. The foreground is read HERE rather than at activation time because
        // when `onServiceConnected` fires the accessibility windows list is not
        // populated yet (an on-device log showed the check that used to live there
        // seeing nothing and capturing the Settings screen the user was configuring
        // us from), but the bind's post delay later it is.
        //
        // #106: and the same read now names the app whose tree #106 should read.
        // It has to happen HERE, before the overlay window goes up: once that is up
        // it can be the active window itself (it takes input focus), and then the
        // only thing left to ask is which *other* window is the app — which is how
        // the status bar's tree came to answer for a Chrome page on the maintainer's
        // device (`screen text: pkg=com.android.systemui … nodes=1`). The window-list
        // read is one call either way, so a live trigger pays nothing new for it.
        val foreground = activeWindowPackage()
        captureForeground = foreground
        if (freshBind) {
            if (foreground != null && isSettingsSurface(foreground)) {
                Log.d(TAG, "activation '$reason' from $foreground (configuration, not a capture); no capture")
                return
            }
            // The value is logged on the capturing path too: a null here (no window,
            // or no window-content capability) is indistinguishable from "not
            // Settings", and that is exactly the reading an on-device check needs.
            Log.d(TAG, "activation '$reason': foreground=${foreground ?: "unknown"}; capturing")
        } else {
            Log.d(TAG, "activation '$reason': foreground=${foreground ?: "unknown"}; capturing")
        }
        triggerCapture(
            onSuccessAction = { bitmap -> showScreenshotOverlay(bitmap) },
            onFailedAction = { errorCode ->
                if (isRetry || errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    discardPreparedRuneHost()
                    Log.d(TAG, "activation '$reason': screenshot failed ($errorCode); not retrying")
                    return@triggerCapture
                }
                Log.d(TAG, "activation '$reason': screenshot failed ($errorCode); retrying in ${CAPTURE_RETRY_DELAY_MS}ms")
                mainHandler.postDelayed({ capture(reason, isRetry = true, freshBind = freshBind) }, CAPTURE_RETRY_DELAY_MS)
            },
        )
        // The screenshot request is asynchronous. Build the Rune host now, while
        // it is in flight, so the two costs overlap instead of adding up — but
        // not when the app's own Rune screen is in front: that host would be
        // destroyed before the overlay window exists, and a failed capture
        // would leave the app blank with no focus change to trigger a rebuild.
        if (foreground != null && foreground != packageName) prepareRuneHost()
    }

    private fun triggerCapture(
        onSuccessAction: (Bitmap) -> Unit,
        onFailedAction: (errorCode: Int) -> Unit = {},
    ) {
        val captureStart = SystemClock.elapsedRealtime()
        takeScreenshot(Display.DEFAULT_DISPLAY, applicationContext.mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    Log.d(TAG, "screenshot ready in ${SystemClock.elapsedRealtime() - captureStart} ms")
                    val buffer = result.hardwareBuffer
                    val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        ?.copy(Bitmap.Config.ARGB_8888, true)
                    buffer.close()
                    if (bitmap == null) return
                    // #105: the service can be toggled off while the screenshot is in
                    // flight — that is the gesture's other half — and the callback
                    // then belongs to a window token the system has already revoked.
                    // Drop the frame rather than trying to draw on it (the overlay
                    // path would otherwise reach the framework as an uncaught
                    // BadTokenException; an on-device toggle caught exactly that).
                    if (isDestroyed) {
                        bitmap.recycle()
                        return
                    }
                    onSuccessAction(bitmap)
                }

                override fun onFailure(errorCode: Int) {
                    Log.e(TAG, "Screenshot capture failed with error code: $errorCode")
                    if (isDestroyed) return
                    Toast.makeText(this@OcrAccessibilityService, "Screenshot failed: $errorCode", Toast.LENGTH_SHORT).show()
                    onFailedAction(errorCode)
                }
            })
    }

    private fun showScreenshotOverlay(image: Bitmap) {
        if (isDestroyed || overlayActive) {
            discardPreparedRuneHost()
            image.recycle()
            return
        }
        // A8/#86 used to wait for the OCR engine here. That made the first
        // activation after enabling the service sit on a blank screen while the
        // models loaded. The overlay and its screenshot do not need the engine;
        // the OCR pass below joins the engine immediately before recognition.
        showScreenshotOverlayNow(image)
    }

    private fun showScreenshotOverlayNow(image: Bitmap) {
        if (isDestroyed || overlayActive) {
            discardPreparedRuneHost()
            image.recycle()
            return
        }
        controller.resetState()
        Log.d(TAG, "showScreenshotOverlay detThresh=${OcrEngine.getDetThresh(this)} longSide=${OcrEngine.getDetLongSide(this)}")
        if (!showRuneOverlayNow(image)) {
            Log.e(TAG, "Rune overlay could not start; no Android overlay fallback remains")
            image.recycle()
            closeOverlay("rune start failed")
        }
    }

    /**
     * experiment/rune-overlay: the Rune panel path.
     *
     * The service still captures the screen and owns OCR. This function installs
     * the recognised page into the same [controller] the Android overlay uses,
     * performs one real dictionary lookup (the first Japanese character on the
     * page), and pushes the selected surface word plus the first few entries to
     * the Rune cdylib over JNI. Rune never opens the database or the OCR engine;
     * the bridge is the boundary under test.
     *
     * Returns false only when the Rune window could not be added; there is no
     * Android overlay fallback any more.
     */
    /**
     * Build a Rune host while the screenshot is still in flight. The cdylib keeps
     * the last screenshot/state in process-wide statics, so clear them first: an
     * immediately visible overlay must not flash the previous session's frame.
     */
    private fun prepareRuneHost(): RuneOverlayHost? {
        if (isDestroyed || overlayActive) return null
        preparedRuneHost?.let { return it }
        val started = SystemClock.elapsedRealtime()
        try {
            RuneOverlayBridge.reset()
        } catch (t: Throwable) {
            Log.e(TAG, "rune overlay could not reset its globals", t)
            return null
        }
        return try {
            RuneOverlayHost(this, windowManager, ::handleRuneAction) {
                closeOverlay("rune image failed")
            }.also {
                preparedRuneHost = it
                Log.d(TAG, "rune host prepared in ${SystemClock.elapsedRealtime() - started} ms")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "rune overlay could not load; not showing an overlay", t)
            null
        }
    }

    private fun discardPreparedRuneHost() {
        preparedRuneHost?.let {
            preparedRuneHost = null
            it.close()
        }
    }

    private fun showRuneOverlayNow(image: Bitmap): Boolean {
        val host = preparedRuneHost ?: prepareRuneHost()
        preparedRuneHost = null
        if (host == null) {
            Log.e(TAG, "rune overlay could not load; not showing an overlay")
            return false
        }
        val showStart = SystemClock.elapsedRealtime()
        if (!host.show()) {
            host.close()
            return false
        }
        Log.d(TAG, "rune host shown in ${SystemClock.elapsedRealtime() - showStart} ms")
        runeOverlay = host
        runePreviewJob?.cancel()
        runePreviewJob = null
        stopGamepadRepeat()
        runeImage = image
        val density = resources.displayMetrics.density
        val settings = SettingsStore.get(this).snapshot()
        controller.resetForPage(
            imgW = image.width,
            imgH = image.height,
            windowW = image.width / density,
            windowH = image.height / density,
        )
        controller.configureFromSettings(
            settings = settings,
            density = density,
            statusBarHeight = statusBarHeightPx() / density,
            showBack = false,
        )
        controller.setStatus("Recognising…", progress = null, loading = true)
        // The window is up but still hidden until the screenshot uploads; push
        // the first label now so the reveal shows it with the image.
        pushRuneState()
        val uploadStart = SystemClock.elapsedRealtime()
        host.setImage(image)
        Log.d(
            TAG,
            "rune setImage queued in ${SystemClock.elapsedRealtime() - uploadStart} ms; " +
                "rune overlay up ${SystemClock.elapsedRealtime() - lastActivationAt} ms after " +
                "the '$lastActivationReason' activation",
        )

        ocrPass = serviceScope.launch {
            // The window and screenshot are already up; wait for the engine here
            // rather than before the host is created, so the first activation
            // after enabling the service is not a blank screen.
            val ready = engineReady
            if (ready != null && !ready.isCompleted) {
                controller.setStatus("Loading OCR…", progress = null, loading = true)
                val waitStart = SystemClock.elapsedRealtime()
                ready.join()
                Log.d(TAG, "rune overlay waited ${SystemClock.elapsedRealtime() - waitStart} ms for the OCR engine")
                if (runeOverlay !== host) return@launch
            }
            val started = SystemClock.elapsedRealtime()
            val pageLines = try {
                withContext(Dispatchers.IO) { ocrEngine.recognizePage(image) }
            } catch (t: Throwable) {
                Log.e(TAG, "rune overlay: page recognition failed", t)
                if (runeOverlay === host) {
                    controller.setStatus("OCR failed", progress = null, loading = false)
                }
                return@launch
            }
            if (runeOverlay !== host) return@launch

            val lineBoxes = pageLines.map { it.first }
            val mode = ScreenTextPrefs.mode(this@OcrAccessibilityService)
            val screenNodes = try {
                withContext(Dispatchers.IO) { readRuneScreenText(image) }
            } catch (t: Throwable) {
                Log.w(TAG, "rune overlay: screen text walk failed; using OCR only", t)
                emptyList()
            }
            val routing = if (screenNodes.isEmpty()) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    ScreenTextRoute.route(
                        boxes = lineBoxes,
                        nodes = screenNodes,
                        window = JpDictRect(0, 0, image.width, image.height),
                        recogniseBoxes = ScreenTextPrefs.recognises(mode),
                        isVertical = { OcrEngine.isVerticalBox(it) },
                        inkOk = { ScreenTextInk.isDrawn(image, it.rect) },
                        isFullWidth = { !OcrEngine.isHalfWidth(it) },
                    )
                }
            }
            val pageBoxes = routing?.boxes ?: lineBoxes
            val results = MutableList<LineResult?>(pageBoxes.size) { null }
            for ((index, entry) in pageLines.withIndex()) {
                if (index < results.size) results[index] = entry.second
            }
            routing?.nodeAt?.forEach { (pageIndex, nodeIndex) ->
                val node = screenNodes.getOrNull(nodeIndex) ?: return@forEach
                val rows = routing.rowsByNode[nodeIndex].orEmpty()
                    .mapNotNull { pageBoxes.getOrNull(it)?.rect }
                    .ifEmpty { listOf(node.rect) }
                results[pageIndex] = ScreenTextRoute.nodeLine(
                    node = node,
                    rows = rows,
                    bitmap = image,
                    typeface = OverlayFont.typeface(this@OcrAccessibilityService),
                )
            }
            controller.installPage(pageBoxes, results)
            val lineCount = results.count { it != null && it.text.isNotEmpty() }
            val status = if (lineCount == 0) {
                "No text found"
            } else {
                "$lineCount ln | ${controller.activeCharCount()} chr | " +
                    "${SystemClock.elapsedRealtime() - started}ms"
            }
            controller.setStatus(status, progress = null, loading = false)
        }
        return true
    }

    /** The #106 tree read, shared with the old path until that path is removed. */
    private fun readRuneScreenText(image: Bitmap): List<ScreenTextNode> {
        val mode = ScreenTextPrefs.mode(this)
        if (!ScreenTextPrefs.readsTree(mode)) {
            Log.d(TAG, "screen text: mode=$mode, not reading the tree")
            return emptyList()
        }
        val screen = JpDictRect(0, 0, image.width, image.height)
        for (root in screenTextRoots()) {
            val nodes = ScreenTextReader.read(root, screen)
            if (nodes.isNotEmpty()) {
                val line = "screen text: ${ScreenTextReader.lastPackage} answered with ${nodes.size} nodes" +
                    " (foreground=${captureForeground ?: "unknown"}," +
                    " ${ScreenTextReader.lastTextNodes} text nodes seen," +
                    " ${ScreenTextReader.lastJapanese} Japanese," +
                    " ${ScreenTextReader.lastDroppedLong} dropped as too long)"
                Log.d(TAG, line)
                InferLog.add(line)
                return nodes
            }
        }
        return emptyList()
    }

    /** The Rune view queued one user action; run it against the shared session. */
    private fun handleRuneAction(action: JSONObject) {
        controller.handleAction(action)
    }

    /**
     * The alternatives header shows the actual screenshot crop around the
     * character, like the old overlay's preview: the point is to see what was
     * really drawn when the recognised character is wrong. It is sent as its own
     * tiny PNG keyed by (line, char); Rune only shows it for the alternatives
     * currently open, so a late crop from an earlier tap can never overwrite the
     * current one.
     */
    private fun updateRunePreview(line: Int, char: Int) {
        val host = runeOverlay ?: return
        val image = runeImage ?: return
        val source = controller.previewLine(line) ?: return
        runePreviewJob?.cancel()
        runePreviewJob = serviceScope.launch {
            withContext(Dispatchers.IO) {
                val bytes = run {
                    val crop = CharPreviewCrop.crop(
                        image,
                        source,
                        char,
                        CharPreviewCrop.ALTERNATIVES_PAD_RATIO,
                    ) ?: return@run ByteArray(0)
                    try {
                        ByteArrayOutputStream().use { out ->
                            if (crop.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                out.toByteArray()
                            } else {
                                ByteArray(0)
                            }
                        }
                    } finally {
                        crop.recycle()
                    }
                }
                host.setPreview(line, char, bytes)
            }
        }
    }

    private fun copyToClipboard(value: String, label: String) {
        if (value.isEmpty()) return
        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText(label.ifBlank { "InstantJPDict" }, value),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "copy failed", t)
        }
    }

    private fun pushRuneState() {
        val host = runeOverlay ?: return
        host.setStateJson(controller.snapshotJson())
    }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) {
            resources.getDimensionPixelSize(id)
        } else {
            (24 * resources.displayMetrics.density).toInt()
        }
    }

    private fun androidKeyName(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> "KEYCODE_DPAD_LEFT"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "KEYCODE_DPAD_RIGHT"
        KeyEvent.KEYCODE_DPAD_UP -> "KEYCODE_DPAD_UP"
        KeyEvent.KEYCODE_DPAD_DOWN -> "KEYCODE_DPAD_DOWN"
        KeyEvent.KEYCODE_ENTER -> "KEYCODE_ENTER"
        KeyEvent.KEYCODE_DPAD_CENTER -> "KEYCODE_DPAD_CENTER"
        KeyEvent.KEYCODE_BACK -> "KEYCODE_BACK"
        KeyEvent.KEYCODE_ESCAPE -> "KEYCODE_ESCAPE"
        KeyEvent.KEYCODE_BUTTON_A -> "KEYCODE_BUTTON_A"
        KeyEvent.KEYCODE_BUTTON_B -> "KEYCODE_BUTTON_B"
        KeyEvent.KEYCODE_BUTTON_L1 -> "KEYCODE_BUTTON_L1"
        KeyEvent.KEYCODE_BUTTON_L2 -> "KEYCODE_BUTTON_L2"
        KeyEvent.KEYCODE_BUTTON_R1 -> "KEYCODE_BUTTON_R1"
        KeyEvent.KEYCODE_BUTTON_R2 -> "KEYCODE_BUTTON_R2"
        else -> null
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val keyEvent = event ?: return super.onKeyEvent(event)

        // While the Rune overlay is up its full-screen RuneView owns keys.
        // Handle the global shortcut only when no overlay is showing.
        if (!overlayActive) {
            val globalShortcutEnabled = SettingsStore.get(this).globalShortcutEnabled()

            if (!globalShortcutEnabled) {
                pressedKeys.clear()
                return super.onKeyEvent(event)
            }

            when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> {
                    pressedKeys.add(keyEvent.keyCode)
                    if (pressedKeys.contains(KeyEvent.KEYCODE_BUTTON_L1) && pressedKeys.contains(KeyEvent.KEYCODE_BUTTON_R1)) {
                        val now = System.currentTimeMillis()
                        if (now - lastGlobalTriggerTime > 1500) { // 1.5s cooldown
                            lastGlobalTriggerTime = now
                            pressedKeys.clear()
                            triggerCapture(onSuccessAction = { bitmap ->
                                showScreenshotOverlay(bitmap)
                            })
                            prepareRuneHost()
                            return true
                        }
                    }
                }
                KeyEvent.ACTION_UP -> {
                    pressedKeys.remove(keyEvent.keyCode)
                }
            }
            return super.onKeyEvent(event)
        }

        val keyName = androidKeyName(keyEvent.keyCode)
        if (keyName == null || !controller.isHandledKey(keyName)) {
            return super.onKeyEvent(keyEvent)
        }
        val settings = SettingsStore.get(this).gamepad()
        val action = controller.resolveGamepadAction(keyName, settings.layoutSwap) ?: return false
        when (keyEvent.action) {
            KeyEvent.ACTION_UP -> {
                if (keyEvent.keyCode == gamepadRepeatKeyCode) stopGamepadRepeat()
                return true
            }
            KeyEvent.ACTION_DOWN -> {
                if (keyEvent.repeatCount > 0 && keyEvent.keyCode == gamepadRepeatKeyCode) return true
                if (keyEvent.keyCode != gamepadRepeatKeyCode) {
                    startGamepadRepeat(keyEvent.keyCode, action, settings.delayMs, settings.rateHz)
                    performGamepadAction(action)
                }
                return true
            }
            else -> return true
        }
    }

    private fun startGamepadRepeat(
        keyCode: Int,
        action: uniffi.nav_graph_core.OverlayGamepadAction,
        delayMs: Int,
        rateHz: Int,
    ) {
        stopGamepadRepeat()
        gamepadRepeatKeyCode = keyCode
        gamepadRepeatAction = action
        val interval = controller.repeatIntervalMs(rateHz)
        gamepadRepeatJob = serviceScope.launch {
            kotlinx.coroutines.delay(delayMs.toLong())
            while (isActive && gamepadRepeatKeyCode == keyCode) {
                if (!overlayActive) break
                performGamepadAction(action)
                kotlinx.coroutines.delay(interval)
            }
        }
    }

    private fun stopGamepadRepeat() {
        gamepadRepeatJob?.cancel()
        gamepadRepeatJob = null
        gamepadRepeatKeyCode = 0
        gamepadRepeatAction = null
    }

    private fun performGamepadAction(action: uniffi.nav_graph_core.OverlayGamepadAction) {
        if (!overlayActive) return
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        when (action) {
            uniffi.nav_graph_core.OverlayGamepadAction.NAVIGATE_LEFT,
            uniffi.nav_graph_core.OverlayGamepadAction.NAVIGATE_RIGHT,
            uniffi.nav_graph_core.OverlayGamepadAction.NAVIGATE_UP,
            uniffi.nav_graph_core.OverlayGamepadAction.NAVIGATE_DOWN -> {
                if (controller.panelName() == "alternatives") {
                    controller.navigateAlternativesApply(action, isLandscape)
                } else if (controller.navigate(action)) {
                    val cursor = controller.currentCursor()
                    if (cursor != null) controller.tapGlyph(cursor.lineIdx, cursor.charIdx)
                }
            }
            uniffi.nav_graph_core.OverlayGamepadAction.CONFIRM -> {
                when (controller.panelName()) {
                    "alternatives" -> controller.dispatch(controller.session.closePanel())
                    "lookup" -> {
                        val cursor = controller.currentCursor()
                        if (cursor != null) controller.openAlternatives(cursor.lineIdx, cursor.charIdx)
                    }
                    else -> {
                        controller.ensureCursorPosition()
                        val cursor = controller.currentCursor()
                        if (cursor != null) controller.tapGlyph(cursor.lineIdx, cursor.charIdx)
                    }
                }
            }
            uniffi.nav_graph_core.OverlayGamepadAction.BACK -> controller.closeLayer()
            uniffi.nav_graph_core.OverlayGamepadAction.SCROLL_UP -> runeOverlay?.scroll(-1)
            uniffi.nav_graph_core.OverlayGamepadAction.SCROLL_DOWN -> runeOverlay?.scroll(1)
        }
    }


    private fun hideScreenshotOverlay() {
        stopGamepadRepeat()
        runePreviewJob?.cancel()
        runePreviewJob = null
        runeImage = null
        discardPreparedRuneHost()
        runeOverlay?.let { host ->
            runeOverlay = null
            host.close()
        }
        controller.resetState()
    }

    /**
     * #105: close the overlay. The service itself stays enabled.
     *
     * `disableSelf()` was tried here and is wrong on this platform: it disables the
     * *service*, and the system's accessibility-shortcut target binding goes with
     * it — the shortcut stops being listed and then does nothing when pressed
     * (confirmed on-device). The service is what the triggers are attached to, so it
     * is resident by design; the per-press triggers are the accessibility
     * button and the shortcut's *enable* press, which captures through
     * [onServiceConnected].
     */
    private fun closeOverlay(reason: String) {
        if (isDestroyed) return
        hideScreenshotOverlay()
        Log.d(TAG, "overlay closed ($reason); the service stays enabled for the next activation")
    }

    /** #105: a configuration screen (ours or a vendor's) — never a capture. */
    private fun isSettingsSurface(pkg: String): Boolean = pkg.contains("settings", ignoreCase = true)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (runeOverlay == null) return
        val eventPackage = event.packageName?.toString()
        if (eventPackage == null || eventPackage == packageName) return
        // The keyboard is a full-screen window of another package. It belongs to
        // the overlay's manual field, so it must not be read as the app leaving
        // the overlay behind.
        if (isInputMethodPackage(eventPackage)) return
        if (event.isFullScreen != true) return
        closeOverlay("rune overlay left behind by $eventPackage")
    }

    /** Whether [pkg] is one of the enabled IMEs (the keyboard over our field). */
    private fun isInputMethodPackage(pkg: String): Boolean {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return try {
            imm.enabledInputMethodList.any { it.packageName == pkg }
        } catch (_: Exception) {
            false
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        isDestroyed = true
        super.onDestroy()
        try { unregisterReceiver(overlayControllerReceiver) } catch (e: Exception) {}
        // #105: the button callback goes with the service. Registering again on the
        // next connect is the pattern, and the controller drops a registration on
        // service teardown anyway, so this is belt-and-braces.
        try {
            accessibilityButtonController
                ?.unregisterAccessibilityButtonCallback(accessibilityButtonCallback)
        } catch (e: Exception) {}
        hideScreenshotOverlay()
        // A1/#86: never close the nets while a pass is inside them. A service can be
        // destroyed mid-pass (toggled off, rebound, data change); `hideScreenshotOverlay`
        // cancels the overlay scope, but cancellation stops a coroutine, not the native
        // detect it is blocked in. The same guard as the share activity's onDestroy —
        // both run through [closeEngineBehindPass] so they cannot drift again.
        //
        // A8/#86: the engine is constructed off the main thread now, so the teardown
        // can outrun the build. Wait for [engineReady] first (a constructor has no
        // suspension points, so it always finishes) — otherwise an engine that appears
        // just after this method would never be closed.
        val ready = engineReady
        if (ready != null && !ready.isCompleted) {
            ready.invokeOnCompletion {
                if (::ocrEngine.isInitialized) closeEngineBehindPass(ocrPass) { ocrEngine.close() }
            }
        } else {
            closeEngineBehindPass(ocrPass) { if (::ocrEngine.isInitialized) ocrEngine.close() }
        }
    }

    private companion object {
        private const val TAG = "OcrAccessibilityService"

        /**
         * #105: how long a FRESH BIND waits before asking for the screenshot.
         *
         * A screenshot request is answered by the window server, and right after a
         * bind it is still tearing the old service instance down — which on the
         * gesture paths includes the floating button's own window, since the gesture
         * that enables the service is the one that disabled it. 300 ms is short
         * enough that the overlay still feels attached to the gesture that asked for
         * it, and long enough for the accessibility windows list to be populated for
         * the Settings gate that runs at capture time.
         */
        private const val BIND_POST_DELAY_MS = 300L

        /**
         * #105: how long a LIVE trigger waits — one that arrives on a service that
         * is already connected (the accessibility button).
         *
         * Nothing is being torn down and no window list has to be read. The old
         * app-owned floating button posted 50 ms so it could hide itself before the
         * capture; that button is gone, and the accessibility button is part of the
         * system UI the screenshot already includes. Post with no added wait and
         * let the capture start on the next loop turn.
         */
        private const val LIVE_POST_DELAY_MS = 0L

        /**
         * #105: the minimum gap between two activations.
         *
         * Every activation claims this window, whether or not it went on to
         * capture. A bind storm is the case this exists for: the system can bind
         * twice in quick succession (a re-bind over an enable, a configuration
         * change, the volume-key gesture registering before the service is
         * enabled), and without it the second bind would open a second overlay on
         * top of the first. It is also why a skipped activation costs the next
         * real one nothing: 750 ms is far below the gap between two deliberate
         * user activations, which are a gesture or a button tap.
         */
        private const val ACTIVATION_GUARD_MS = 750L

        /** #105: the pause before the one capture retry. */
        private const val CAPTURE_RETRY_DELAY_MS = 500L

        /** #105: the update signal's store (separate from the gamepad prefs). */
        private const val ACCESSIBILITY_PREFS = "accessibility_prefs"
        private const val KEY_SEEN_UPDATE_TIME = "seen_update_time"
    }

}
