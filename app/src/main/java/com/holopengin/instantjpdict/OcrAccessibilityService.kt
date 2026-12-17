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

    // experiment/rune-overlay: the model Kotlin pushes into Rune.
    private var runeLines: List<Pair<Int, LineResult>> = emptyList()
    private var runeLookup: OcrOverlayStateController.Result? = null
    private var runeLookupLine = -1
    private var runeLookupChar = -1
    private var runeLookupJob: Job? = null
    private var runeLoading = false
    private var runeAltLine = -1
    private var runeAltChar = -1
    private var runePanel: String? = null
    private var runeStatus = ""
    private var runeToast: String? = null
    private var runeGeneration = 0L
    private var runeImageWidth = 0
    private var runeImageHeight = 0
    /** The captured page, kept only for the alternatives character preview crop. */
    private var runeImage: Bitmap? = null
    private var runePreviewJob: Job? = null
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
        runeGeneration++
        runeLines = emptyList()
        runeLookup = null
        runeLookupLine = -1
        runeLookupChar = -1
        runeLookupJob?.cancel()
        runeLookupJob = null
        runePreviewJob?.cancel()
        runePreviewJob = null
        runeLoading = false
        runeAltLine = -1
        runeAltChar = -1
        runePanel = null
        runeStatus = "Recognising…"
        runeToast = null
        runeImageWidth = image.width
        runeImageHeight = image.height
        runeImage = image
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
                runeStatus = "Loading OCR…"
                pushRuneState()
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
                runeStatus = "OCR failed"
                pushRuneState()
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
            controller.activeLineBoxes = pageBoxes
            val results = MutableList<LineResult?>(pageBoxes.size) { null }
            for ((index, entry) in pageLines.withIndex()) {
                if (index < results.size) results[index] = entry.second
            }
            routing?.nodeAt?.forEach { (pageIndex, nodeIndex) ->
                val node = screenNodes.getOrNull(nodeIndex) ?: return@forEach
                val rows = routing.rowsByNode[nodeIndex].orEmpty().mapNotNull { pageBoxes.getOrNull(it)?.rect }
                results[pageIndex] = runeNodeLine(node, rows)
            }
            controller.activeLineResults = results
            controller.updateGlobalData()
            runeLines = controller.activeLineResults.mapIndexedNotNull { index, line ->
                line?.let { index to it }
            }
            runeStatus = "${runeLines.size} ln | ${controller.activeAllChars.size} chr | " +
                "${SystemClock.elapsedRealtime() - started}ms"
            pushRuneState()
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

    /** One tree node as a Rune glyph line: its text, its rect and per-character boxes. */
    private fun runeNodeLine(node: ScreenTextNode, rows: List<JpDictRect>): LineResult {
        val rect = if (rows.isEmpty()) {
            node.rect
        } else {
            JpDictRect(
                rows.minOf { it.left },
                rows.minOf { it.top },
                rows.maxOf { it.right },
                rows.maxOf { it.bottom },
            )
        }
        val text = node.text
        val count = text.length.coerceAtLeast(1)
        val vertical = rect.height() > rect.width() * 1.4
        val boxes = text.mapIndexed { index, _ ->
            if (vertical) {
                val step = rect.height().toFloat() / count
                val top = rect.top + (step * index).toInt()
                JpDictRect(rect.left, top, rect.right, rect.top + (step * (index + 1)).toInt())
            } else {
                val step = rect.width().toFloat() / count
                val left = rect.left + (step * index).toInt()
                JpDictRect(left, rect.top, rect.left + (step * (index + 1)).toInt(), rect.bottom)
            }
        }
        return LineResult(
            text = text,
            charBoxes = boxes,
            alternatives = text.map { mutableListOf(it to 1f) },
            isVertical = vertical,
            fromScreenText = true,
        )
    }

    /** The Rune view queued one user action; run it against the service-owned model. */
    private fun handleRuneAction(action: JSONObject) {
        Log.d(TAG, "rune action: $action")
        when (action.optString("action")) {
            "lookup" -> lookupRune(action.optInt("line"), action.optInt("char"))
            "close" -> closeOverlay("rune close")
            "tapAway" -> tapAwayRune()
            "closePanel" -> {
                runeLookupJob?.cancel()
                runeLoading = false
                runePanel = if (runePanel == "alternatives") "lookup" else null
                runeAltLine = -1
                runeAltChar = -1
                pushRuneState()
            }
            "alternatives" -> openRuneAlternatives(action.optInt("line"), action.optInt("char"))
            "candidate" -> replaceRuneCharacter(
                action.optInt("line"),
                action.optInt("char"),
                action.optString("candidate"),
            )
            "manual" -> replaceRuneCharacter(
                action.optInt("line"),
                action.optInt("char"),
                action.optString("text"),
            )
            "bookmark" -> toggleRuneBookmark(action.optString("term"))
            "copy" -> copyRuneText(action.optString("text"))
            "debug" -> Log.e(TAG, "rune debug: ${action.optString("error")}")
            else -> Log.d(TAG, "rune action ignored: ${action.optString("action")}")
        }
    }

    private fun tapAwayRune() {
        when (runePanel) {
            "alternatives" -> runePanel = "lookup"
            "lookup" -> {
                runePanel = null
                runeLookup = null
                runeLookupJob?.cancel()
                runeLoading = false
            }
            else -> {
                closeOverlay("tap away")
                return
            }
        }
        runeAltLine = -1
        runeAltChar = -1
        pushRuneState()
    }

    private fun lookupRune(line: Int, char: Int) {
        if (runeLines.none { it.first == line } || char < 0) return
        val active = controller.activeLineResults
        Log.d(
            TAG,
            "rune lookup line=$line char=$char active=${active.size} nonNull=${active.count { it != null }} " +
                "text=${active.getOrNull(line)?.text} allChars=${controller.activeAllChars.size}",
        )
        if (controller.isBlankAt(line, char)) {
            openRuneAlternatives(line, char)
            return
        }
        runeLookupLine = line
        runeLookupChar = char
        runeLoading = true
        if (runePanel == null) runePanel = "lookup"
        runeStatus = ""
        pushRuneState()

        runeLookupJob?.cancel()
        // A cache hit is the whole point of caching: publish it without the
        // settle delay and without going near the database.
        val cached = controller.cachedLookup(line, char)
        if (cached != null) {
            Log.d(TAG, "rune lookup cache hit line=$line char=$char matches=${cached.matches.size}")
            applyRuneLookup(line, char, cached)
            return
        }
        runeLookupJob = serviceScope.launch {
            // The old overlay waited for the finger to settle before touching the
            // database; this is also what stops a tap on every character in a fast
            // sweep from replacing the panel over and over.
            kotlinx.coroutines.delay(200)
            val result = controller.lookup(line, char)
            Log.d(TAG, "rune lookup result matches=${result?.matches?.size} maxLen=${result?.maxLen}")
            if (runeOverlay == null) return@launch
            applyRuneLookup(line, char, result)
        }
    }

    private fun applyRuneLookup(line: Int, char: Int, result: OcrOverlayStateController.Result?) {
        runeLoading = false
        if (result == null || result.matches.isEmpty()) {
            runeLookup = null
            runePanel = "lookup"
            runeStatus = ""
            pushRuneState()
            return
        }
        runeLookup = result
        runeLookupLine = line
        runeLookupChar = char
        runePanel = "lookup"
        runeStatus = ""
        pushRuneState()
    }

    private fun openRuneAlternatives(line: Int, char: Int) {
        if (runeLines.none { it.first == line } || char < 0) return
        runeLookupJob?.cancel()
        runeLoading = false
        if (controller.isBlankAt(line, char)) {
            controller.selectBlankPosition(line, char)
        }
        runeLookupLine = line
        runeLookupChar = char
        runeAltLine = line
        runeAltChar = char
        runePanel = "alternatives"
        runeStatus = ""
        pushRuneState()
        updateRunePreview(line, char)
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
        val source = controller.activeLineResults.getOrNull(line) ?: return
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
                // Decode/upload off the main thread: the alternatives frame must
                // not wait behind a preview upload, and the host schedules its own
                // redraw once the pixels are in.
                host.setPreview(line, char, bytes)
            }
        }
    }

    private fun replaceRuneCharacter(line: Int, char: Int, replacement: String) {
        val newChar = replacement.firstOrNull() ?: return
        controller.updateCharacter(line, char, newChar)
        runeLines = controller.activeLineResults.mapIndexedNotNull { index, item ->
            item?.let { index to it }
        }
        runeAltLine = -1
        runeAltChar = -1
        lookupRune(line, char)
    }

    private fun toggleRuneBookmark(term: String) {
        val candidate = runeLookup?.matches?.firstOrNull { it.term == term }?.bookmark
        if (candidate == null) {
            showRuneToast("Cannot bookmark $term")
            return
        }
        serviceScope.launch {
            val saved = try {
                BookmarkStore.toggle(this@OcrAccessibilityService, candidate)
            } catch (t: Throwable) {
                Log.e(TAG, "bookmark toggle failed", t)
                false
            }
            // The cached formatting carries the bookmark candidate, so the next
            // lookup must rebuild rather than show the old bookmark state.
            controller.clearLookupCache()
            showRuneToast(if (saved) "Bookmarked ${candidate.kanji}" else "Removed ${candidate.kanji}")
        }
    }

    private fun copyRuneText(text: String) {
        if (text.isEmpty()) return
        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText("InstantJPDict", text),
            )
            showRuneToast("$text copied")
        } catch (t: Throwable) {
            Log.e(TAG, "copy failed", t)
        }
    }

    private fun showRuneToast(text: String) {
        runeToast = text
        pushRuneState()
        serviceScope.launch {
            kotlinx.coroutines.delay(2100)
            if (runeToast == text) {
                runeToast = null
                pushRuneState()
            }
        }
    }

    private fun pushRuneState() {
        val host = runeOverlay ?: return
        host.setState(buildRuneState())
    }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) {
            resources.getDimensionPixelSize(id)
        } else {
            (24 * resources.displayMetrics.density).toInt()
        }
    }

    private fun buildRuneState(): RuneUiState {
        val line = runeLookupLine.takeIf { it >= 0 && runeLines.any { item -> item.first == it } }
        val selection = if (line != null) {
            RuneSelection(
                line = line,
                char = runeLookupChar.coerceAtLeast(0),
                length = (runeLookup?.maxLen ?: 1).coerceAtLeast(1),
            )
        } else {
            null
        }
        val lookup = runeLookup?.let { result ->
            RuneLookup(
                line = runeLookupLine,
                char = runeLookupChar,
                word = result.cacheKey.take(result.maxLen).ifEmpty {
                    result.matches.firstOrNull()?.term.orEmpty()
                },
                entries = result.matches.map(::runeEntry),
            )
        }
        val alternatives = if (runePanel == "alternatives" && runeAltLine >= 0) {
            controller.getAlternativesUiState(runeAltLine, runeAltChar)?.let { ui ->
                RuneAlternatives(
                    line = runeAltLine,
                    char = runeAltChar,
                    manual = ui.showManualInput,
                    candidates = ui.candidates.map { candidate ->
                        RuneCandidate(
                            char = candidate.char.toString(),
                            selected = candidate.isSelected,
                            source = candidate.source.name.lowercase(),
                        )
                    },
                )
            }
        } else {
            null
        }
        val neighborLine = runeLookupLine.takeIf { it >= 0 }
            ?: runeAltLine.takeIf { it >= 0 }
        val neighborLines = controller.getNeighborUiState().mapNotNull { state ->
            if (state.chars.isEmpty()) {
                null
            } else {
                RuneNeighborLine(state.lineIdx, state.chars.map { it.text })
            }
        }
        val selectedChar = if (runePanel == "alternatives") runeAltChar else runeLookupChar
        val orderedNeighbors = neighborLine?.let { line ->
            val start = neighborLines.indexOfFirst { it.line == line }
            if (start > 0) neighborLines.drop(start) + neighborLines.take(start) else neighborLines
        } ?: neighborLines
        val neighbors = neighborLine
            ?.takeIf { line -> neighborLines.any { it.line == line } }
            ?.let { line ->
                RuneNeighbors(
                    lines = orderedNeighbors,
                    selectedLine = line,
                    selectedChar = selectedChar.coerceAtLeast(0),
                )
            }
        return RuneUiState(
            generation = runeGeneration,
            status = runeStatus,
            progress = -1f,
            loading = runeLoading,
            density = resources.displayMetrics.density,
            statusBarHeight = statusBarHeightPx() / resources.displayMetrics.density,
            imageWidth = runeImageWidth,
            imageHeight = runeImageHeight,
            lines = runeLines.map { (index, item) -> runeLine(index, item) },
            selection = selection,
            lookup = lookup,
            alternatives = alternatives,
            neighbors = neighbors,
            toast = runeToast,
            panel = runePanel,
            showBack = false,
            showDiff = OverlayDiff.showButton(this),
        )
    }

    private fun runeLine(index: Int, line: LineResult): RuneLine {
        val chars = line.text.map { it.toString() }
        return RuneLine(
            index = index,
            text = line.text,
            chars = chars,
            boxes = line.charBoxes.map {
                floatArrayOf(
                    it.left.toFloat(),
                    it.top.toFloat(),
                    it.right.toFloat(),
                    it.bottom.toFloat(),
                )
            },
            tilt = line.tiltDeg,
            vertical = line.isVertical,
            screenText = line.fromScreenText,
            glyphScale = line.glyphScale,
            charScales = line.charScales ?: FloatArray(0),
            halfWidth = BooleanArray(line.text.length) { OcrEngine.isHalfWidth(line.text[it]) },
        )
    }

    private fun runeEntry(entry: FormattedEntry): RuneEntry {
        val groups = entry.readingGroups.map { group ->
            val senses = if (group.renderSenses) {
                group.senseGroups
                    .flatMap { it.senses }
                    .mapNotNull { sense -> runeNodes(sense.nodes) }
                    .filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            val examples = group.senseGroups
                .flatMap { it.senses }
                .flatMap { it.nodes }
                .flatMap(::runeExamples)
                .distinct()
            RuneReadingGroup(
                reading = group.reading,
                tags = group.senseGroups.flatMap { it.tags }.distinct().take(8),
                senses = senses,
                examples = examples,
            )
        }
        return RuneEntry(
            term = entry.term,
            dictionary = entry.dictionaryName,
            deinflection = entry.deinflection?.label(entry.term),
            bookmarkKey = entry.bookmark?.let { "${it.kanji}｜${it.reading}｜${it.dictionaryName}" },
            groups = groups,
        )
    }

    private fun runeNodes(nodes: List<DefinitionNode>): String =
        nodes.joinToString("") { node ->
            when (node) {
                is DefinitionNode.Text -> node.text
                is DefinitionNode.Ruby -> "${node.term}（${node.reading}）"
                is DefinitionNode.Tag -> "［${node.text}］"
                is DefinitionNode.Example -> listOfNotNull(node.japanese, node.english).joinToString(" / ")
                is DefinitionNode.ListBlock -> node.items.joinToString(" / ") { runeNodes(it) }
                is DefinitionNode.Table -> node.rows.joinToString(" / ") { row ->
                    row.joinToString(" | ") { cell -> runeNodes(cell) }
                }
                is DefinitionNode.Group -> runeNodes(node.nodes)
                is DefinitionNode.Citation -> node.text
            }
        }.replace(Regex("\\s+"), " ").trim()

    private fun runeExamples(node: DefinitionNode): List<String> = when (node) {
        is DefinitionNode.Example -> listOfNotNull(
            node.japanese?.takeIf { it.isNotBlank() },
            node.english?.takeIf { it.isNotBlank() },
        ).joinToString(" / ").takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
        is DefinitionNode.ListBlock -> node.items.flatten().flatMap(::runeExamples)
        is DefinitionNode.Table -> node.rows.flatten().flatten().flatMap(::runeExamples)
        is DefinitionNode.Group -> node.nodes.flatMap(::runeExamples)
        else -> emptyList()
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val keyEvent = event ?: return super.onKeyEvent(event)

        // While the Rune overlay is up its full-screen RuneView owns keys.
        // Handle the global shortcut only when no overlay is showing.
        if (!overlayActive) {
            val prefs = getSharedPreferences("gamepad_prefs", Context.MODE_PRIVATE)
            val globalShortcutEnabled = prefs.getBoolean("global_shortcut_enabled", false)
            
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
                            // Clear keys to prevent immediate repeat and consume the event
                            pressedKeys.clear()
                            
                            // Trigger OCR. #105: the old code hid the floating
                            // button and posted 50 ms off it before capturing, both
                            // so the button would not be in the screenshot. There is
                            // no trigger to keep out of frame, so this is a direct
                            // capture — the same one the service activations make.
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

        return super.onKeyEvent(keyEvent)
    }


    private fun hideScreenshotOverlay() {
        runeLookupJob?.cancel()
        runeLookupJob = null
        runePreviewJob?.cancel()
        runePreviewJob = null
        runeImage = null
        runeLoading = false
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
