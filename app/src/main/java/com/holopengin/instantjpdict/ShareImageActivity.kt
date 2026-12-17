package com.holopengin.instantjpdict

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.Lifecycle
import dev.rune.RuneView
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * #57: receive a shared image and read it through the same Rune surface as the
 * accessibility overlay.
 *
 * The activity owns the image, the engine and the rotate/back chrome. All overlay
 * rendering, glyph hit-testing, lookup cards and alternatives live in Rune via
 * [RuneShareModel]; no `OcrOverlayView` is created here.
 */
class ShareImageActivity : AppCompatActivity() {
    private val overlayScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var engine: OcrEngine
    private var engineConstruction: Job? = null
    private val controller = OcrOverlayStateController()

    private var baseImage: Bitmap? = null
    private var image: Bitmap? = null
    private var turns = 0
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var container: FrameLayout? = null
    private var runeView: RuneView? = null
    private var runeEpoch = 0L
    private var model: RuneShareModel? = null
    private var currentPass: Job? = null
    private var imageUpload: Job? = null
    private var imagePass: Job? = null
    private var loadJob: Job? = null
    private var composeJob: Job? = null
    private var alternativesPreviewJob: Job? = null
    private val engineMutex = Mutex()
    private val passJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())
    @Volatile private var closingEngine = false
    private val engineClosed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val recycleRetry = java.util.concurrent.atomic.AtomicBoolean(false)
    private var rebuilding = false
    private var rebuildPending = false
    /** Bumped whenever the pending waiter is retired; a stale waiter must not
     * clear a newer one's [rebuildPending]. */
    private var rebuildGeneration = 0
    private val rebuildHandler = Handler(Looper.getMainLooper())
    private val runeSurfaceListener: () -> Unit = {
        rebuildHandler.post { maybeRebuildRune() }
    }
    private var rotateJob: Job? = null
    private var rotateBar: View? = null
    private var backButton: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OverlayEnvironment.prepare(this, controller, overlayScope)
        logCameraHold(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (model?.closeLayer() == true) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )

        val root = FrameLayout(this)
        container = root
        setContentView(root)

        rotateBar = buildRotateBar()
        root.addView(
            rotateBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                leftMargin = dp(ROTATE_BAR_MARGIN_DP)
                bottomMargin = dp(ROTATE_BAR_MARGIN_DP)
            },
        )
        backButton = chromeButton(BACK_BUTTON_TAG, BACK_GLYPH, "Back", dp(BACK_BUTTON_DP)) {
            onBackPressedDispatcher.onBackPressed()
        }
        root.addView(
            backButton,
            FrameLayout.LayoutParams(dp(BACK_BUTTON_DP), dp(BACK_BUTTON_DP)).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = dp(BACK_BUTTON_MARGIN_DP)
                topMargin = dp(BACK_BUTTON_MARGIN_DP)
            },
        )
        rotateBar?.let { applyInsets(it, bottom = true) }
        backButton?.let { applyInsets(it, bottom = false) }

        val uri = sharedImageUri(intent)
        if (uri == null) {
            Toast.makeText(this, "No image to read", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        root.post {
            surfaceWidth = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            surfaceHeight = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            loadImage(uri)
        }
    }

    private fun loadImage(uri: Uri) {
        loadJob = overlayScope.launch {
            engineConstruction = launch(Dispatchers.IO) {
                val fromCamera = intent?.getIntExtra(
                    InheritedOrientation.EXTRA_CAMERA_HOLD,
                    InheritedOrientation.NO_HOLD,
                ) != InheritedOrientation.NO_HOLD
                engine = OcrEngine(
                    this@ShareImageActivity,
                    furiganaCamera = fromCamera,
                )
            }
            engineConstruction?.join()
            // A provider can revoke the read grant or fail to open; that must
            // not take the process down with it.
            val base = try {
                withContext(Dispatchers.IO) {
                    decodeOriented(uri, surfaceWidth, surfaceHeight)
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "image decode failed", t)
                null
            }
            if (isFinishing || isDestroyed) {
                base?.recycle()
                return@launch
            }
            if (base == null) {
                Toast.makeText(this@ShareImageActivity, "Could not read image", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            baseImage = base
            val composed = try {
                withContext(Dispatchers.IO) {
                    composeForScreen(base, surfaceWidth, surfaceHeight, turns)
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.e(TAG, "image compose failed", t)
                null
            }
            if (isFinishing || isDestroyed) {
                composed?.recycle()
                return@launch
            }
            if (composed == null) {
                Toast.makeText(this@ShareImageActivity, "Could not read image", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            image = composed
            installRune(composed)
        }
    }

    private fun installRune(bitmap: Bitmap) {
        val root = container ?: return
        // Do not steal the slot from the accessibility overlay: a slow image
        // decode can finish while it is up. The release listener installs this
        // surface once the overlay host is gone.
        if (RuneSurfaceEpoch.liveHost() != 0L && RuneSurfaceEpoch.liveKind() == "overlay") {
            Log.d(TAG, "overlay is live; deferring the share Rune surface")
            return
        }
        // Same cdylib as the app-UI mode; select the overlay AppSpec before
        // RuneView's constructor calls nativeInit. The overlay-mode statics are
        // shared with the accessibility host: clear a previous share's
        // image/state/actions before this one starts.
        RuneOverlayBridge.reset()
        runeEpoch = RuneSurfaceEpoch.begin("share")
        RuneAppBridge.setHost(runeEpoch, RuneAppBridge.MODE_OVERLAY)
        val view = try {
            RuneView(this, "rune_overlay")
        } catch (t: Throwable) {
            // The slot was claimed but no host exists after a constructor
            // failure; release it or every app screen refuses to rebuild.
            RuneSurfaceEpoch.viewReleased(runeEpoch)
            runeEpoch = 0L
            Log.e(TAG, "share RuneView construction failed", t)
            return
        }
        runeView = view
        root.addView(
            view,
            0,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        val session = RuneShareModel(
            context = this,
            controller = controller,
            scope = overlayScope,
            view = view,
            passMutex = engineMutex,
            epoch = runeEpoch,
            onClose = { finish() },
            onAlternativesOpened = { line, char -> sendAlternativesPreview(line, char) },
        )
        model = session
        session.start()
        imageUpload = session.setImage(bitmap)
        imagePass = session.runOcr(bitmap, engine)
        currentPass = imagePass
        trackPass(imagePass)
    }

    /**
     * Crop the character the alternatives panel just opened for, from the
     * current composed image, and hand the PNG to the model. The crop and the
     * encode run off the main thread; the bitmap is captured here, on the
     * thread that owns it, and re-checked before it is read — a rotate swaps
     * [image] and retires the old one once readers finish (see [replaceImage],
     * which also waits on this job). The model drops a crop that arrives for
     * a character the panel has since left.
     */
    private fun sendAlternativesPreview(line: Int, char: Int) {
        val bmp = image ?: return
        if (bmp.isRecycled) return
        val source = controller.previewLine(line) ?: return
        alternativesPreviewJob?.cancel()
        alternativesPreviewJob = overlayScope.launch {
            val png = withContext(Dispatchers.IO) {
                if (bmp.isRecycled || image !== bmp) {
                    ByteArray(0)
                } else {
                    val crop = CharPreviewCrop.crop(
                        bmp,
                        source,
                        char,
                        CharPreviewCrop.ALTERNATIVES_PAD_RATIO,
                    )
                    try {
                        if (crop == null) {
                            ByteArray(0)
                        } else {
                            ByteArrayOutputStream().use { out ->
                                if (crop.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                    out.toByteArray()
                                } else {
                                    ByteArray(0)
                                }
                            }
                        }
                    } finally {
                        crop?.recycle()
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            model?.setPreview(line, char, png)
        }
    }

    private fun rotate(clockwise: Boolean) {
        val base = baseImage ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        if (rotateJob?.isActive == true) return
        turns = (turns + if (clockwise) 3 else 1) % 4
        Log.d(TAG, "rotate cw=$clockwise turns=$turns surface=${surfaceWidth}x$surfaceHeight")
        rotateJob = overlayScope.launch {
            val composed = withContext(Dispatchers.IO) {
                composeForScreen(base, surfaceWidth, surfaceHeight, turns)
            } ?: return@launch
            Log.d(TAG, "rotated ${composed.width}x${composed.height} turns=$turns")
            if (isFinishing || isDestroyed) {
                composed.recycle()
                return@launch
            }
            replaceImage(composed)
        }
    }

    /**
     * Swap the displayed composite and start its OCR pass. The previous bitmap
     * is recycled once the new pass finishes: the pass mutex keeps the old OCR
     * pass from still reading it then.
     */
    private fun replaceImage(composed: Bitmap) {
        invalidateRebuildWaiter()
        val previous = image
        val previousUpload = imageUpload
        val previousPass = imagePass
        image = composed
        imageUpload = model?.setImage(composed)
        val pass = model?.runOcr(composed, engine)
        imagePass = pass
        currentPass = pass
        trackPass(pass)
        maybeRebuildRune()
        retireImage(previous, composed, listOfNotNull(previousUpload, previousPass, alternativesPreviewJob))
    }

    private fun refitImage(
        composed: Bitmap,
        before: ImageShareFit.Placement,
        after: ImageShareFit.Placement,
    ) {
        invalidateRebuildWaiter()
        val previous = image
        val previousUpload = imageUpload
        val previousPass = imagePass
        image = composed
        imageUpload = model?.refitImage(composed, before, after)
        maybeRebuildRune()
        retireImage(previous, composed, listOfNotNull(previousUpload, previousPass, imageUpload, alternativesPreviewJob))
    }

    private fun retireImage(previous: Bitmap?, composed: Bitmap, candidates: List<Job>) {
        if (previous == null || previous === composed || previous === baseImage) return
        val jobs = candidates.filter { !it.isCompleted }
        if (jobs.isEmpty()) {
            previous.recycle()
            return
        }
        val remaining = java.util.concurrent.atomic.AtomicInteger(jobs.size)
        jobs.forEach { job ->
            job.invokeOnCompletion {
                if (remaining.decrementAndGet() == 0 &&
                    previous !== image && previous !== baseImage
                ) {
                    previous.recycle()
                }
            }
        }
    }

    private fun invalidateRebuildWaiter() {
        if (rebuildPending) {
            rebuildPending = false
            rebuildGeneration++
        }
    }

    private fun trackPass(job: Job?) {
        if (job == null) return
        passJobs.add(job)
        job.invokeOnCompletion {
            passJobs.remove(job)
            if (closingEngine) maybeCloseEngine()
        }
    }

    private fun maybeCloseEngine() {
        if (!closingEngine || engineClosed.get()) return
        // Completion handlers can run on the construction/pass dispatcher; the
        // engine and the bitmaps are main-thread owned.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            rebuildHandler.post { maybeCloseEngine() }
            return
        }
        val construction = engineConstruction
        if (construction != null && !construction.isCompleted) return
        if (passJobs.isNotEmpty()) return
        if (!engineClosed.compareAndSet(false, true)) return
        if (::engine.isInitialized) engine.close()
        recycleBitmapsIfIdle()
    }

    private fun recycleBitmapsIfIdle() {
        val pending = listOfNotNull(
            imageUpload, imagePass, loadJob, composeJob, rotateJob, alternativesPreviewJob,
        ).filter { !it.isCompleted }
        if (pending.isNotEmpty()) {
            // A copy/compose already running cannot be cancelled; retry when
            // the last reader finishes instead of leaving the bitmap to the GC.
            if (recycleRetry.compareAndSet(false, true)) {
                pending.forEach { job ->
                    job.invokeOnCompletion {
                        recycleRetry.set(false)
                        recycleBitmapsIfIdle()
                    }
                }
            }
            return
        }
        baseImage?.recycle()
        image?.recycle()
        baseImage = null
        image = null
    }

    override fun onResume() {
        super.onResume()
        rebuilding = false
        RuneSurfaceEpoch.removeReleaseListener(runeSurfaceListener)
        RuneSurfaceEpoch.addReleaseListener(runeSurfaceListener)
        maybeRebuildRune()
        model?.resume()
    }

    override fun onPause() {
        RuneSurfaceEpoch.removeReleaseListener(runeSurfaceListener)
        invalidateRebuildWaiter()
        model?.pause()
        super.onPause()
    }

    override fun onStop() {
        val view = runeView
        if (view != null && runeEpoch != 0L && RuneSurfaceEpoch.liveHost() != runeEpoch) {
            view.cancelFrame()
            view.holder.removeCallback(view)
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) maybeRebuildRune()
    }

    /** Rebuild this share surface after another RuneView took the live slot. */
    private fun maybeRebuildRune() {
        if (isFinishing || isDestroyed || rebuilding || rebuildPending) return
        val bitmap = image ?: return
        val live = RuneSurfaceEpoch.liveHost()
        if (runeView != null && live == runeEpoch) return
        if (live != 0L) return
        if (!hasWindowFocus()) return
        val pass = currentPass
        if (pass != null && !pass.isCompleted) {
            // The old pass may still be inside the shared engine; wait for it
            // rather than starting a second one on the same nets. One waiter
            // only: onResume, focus and the release listener all call here.
            rebuildPending = true
            val generation = ++rebuildGeneration
            pass.invokeOnCompletion {
                rebuildHandler.post {
                    if (rebuildGeneration == generation) rebuildPending = false
                    // The image may have been replaced (rotate/reconfigure)
                    // while this waiter was pending; its pass and bitmap must
                    // still be the current ones, and no install may run in the
                    // background.
                    if (!isFinishing && !isDestroyed &&
                        RuneSurfaceEpoch.liveHost() == 0L &&
                        currentPass === pass &&
                        image === bitmap &&
                        hasWindowFocus() &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    ) {
                        installRebuiltRune(bitmap)
                    }
                }
            }
            return
        }
        installRebuiltRune(bitmap)
    }

    private fun installRebuiltRune(bitmap: Bitmap) {
        if (isFinishing || isDestroyed || rebuilding || RuneSurfaceEpoch.liveHost() != 0L) return
        if (!hasWindowFocus() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        rebuilding = true
        model?.abandon()
        model = null
        runeView?.let { view ->
            runeView = null
            try {
                // The host is already gone; cancel the Java frame callback and
                // pause the dead view so no stale frame is dispatched later.
                view.cancelFrame()
                view.onPause()
                view.holder.removeCallback(view)
                container?.removeView(view)
            } catch (t: Throwable) {
                Log.w(TAG, "removing the dead Rune view failed", t)
            }
        }
        installRune(bitmap)
        rebuilding = false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val root = container ?: return
        root.post {
            val oldW = surfaceWidth
            val oldH = surfaceHeight
            surfaceWidth = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            surfaceHeight = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val base = baseImage ?: return@post
            val before = if (oldW > 0 && oldH > 0) {
                ImageRotation.fitRotated(base.width, base.height, oldW, oldH, turns)
            } else {
                ImageShareFit.fitCenter(base.width, base.height, surfaceWidth, surfaceHeight)
            }
            val after = ImageRotation.fitRotated(
                base.width,
                base.height,
                surfaceWidth,
                surfaceHeight,
                turns,
            )
            composeJob = overlayScope.launch {
                val composed = withContext(Dispatchers.IO) {
                    composeForScreen(base, surfaceWidth, surfaceHeight, turns)
                } ?: return@launch
                if (isFinishing || isDestroyed) {
                    composed.recycle()
                    return@launch
                }
                if (model != null) {
                    refitImage(composed, before, after)
                } else {
                    replaceImage(composed)
                }
            }
        }
    }

    override fun onDestroy() {
        val wasLive = runeEpoch != 0L && RuneSurfaceEpoch.liveHost() == runeEpoch
        if (wasLive) model?.close() else model?.abandon()
        model = null
        runeView?.let { view ->
            try {
                if (wasLive) {
                    view.onPause()
                    container?.removeView(view)
                    view.onDestroy()
                    view.holder.removeCallback(view)
                    RuneOverlayBridge.reset()
                } else {
                    // Another RuneView already replaced this host; a native
                    // pause/destroy here would act on the new one (B3).
                    view.cancelFrame()
                    view.holder.removeCallback(view)
                    container?.removeView(view)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Rune teardown failed", t)
            }
        }
        runeView = null
        if (wasLive) RuneSurfaceEpoch.viewReleased(runeEpoch)
        runeEpoch = 0L
        overlayScope.cancel()
        closingEngine = true
        val construction = engineConstruction
        if (construction != null && !construction.isCompleted) {
            construction.invokeOnCompletion { maybeCloseEngine() }
        } else {
            maybeCloseEngine()
        }
        super.onDestroy()
    }

    private fun sharedImageUri(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_SEND) return null
        @Suppress("DEPRECATION")
        return intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }

    private fun composeForScreen(base: Bitmap, targetW: Int, targetH: Int, turns: Int): Bitmap? {
        if (targetW <= 0 || targetH <= 0) return null
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val fit = ImageRotation.fitRotated(base.width, base.height, targetW, targetH, turns)
        val dst = RectF(
            fit.left.toFloat(),
            fit.top.toFloat(),
            (fit.left + fit.width).toFloat(),
            (fit.top + fit.height).toFloat(),
        )
        val matrix = Matrix().apply {
            postRotate(ImageRotation.degrees(turns))
            val rotatedBounds = RectF(0f, 0f, base.width.toFloat(), base.height.toFloat())
            mapRect(rotatedBounds)
            postTranslate(-rotatedBounds.left, -rotatedBounds.top)
            postScale(dst.width() / rotatedBounds.width(), dst.height() / rotatedBounds.height())
            postTranslate(dst.left, dst.top)
        }
        canvas.drawBitmap(base, matrix, paint)
        return out
    }

    private fun decodeOriented(uri: Uri, targetW: Int, targetH: Int): Bitmap? {
        val orientation = readExifOrientation(uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = ImageShareFit.sampleSize(bounds.outWidth, bounds.outHeight, max(targetW, targetH))
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        val correction = ExifOrientation.correction(orientation)
        if (correction.isIdentity) return decoded
        val matrix = Matrix()
        matrix.setRotate(correction.rotationDegrees.toFloat())
        if (correction.flipHorizontal) matrix.postScale(-1f, 1f)
        if (correction.flipVertical) matrix.postScale(1f, -1f)
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }

    private fun readExifOrientation(uri: Uri): Int = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            ExifInterface(pfd.fileDescriptor).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifOrientation.NORMAL,
            )
        } ?: ExifOrientation.NORMAL
    } catch (t: Exception) {
        Log.w(TAG, "EXIF orientation unreadable", t)
        ExifOrientation.NORMAL
    }

    private fun buildRotateBar(): View {
        val size = dp(ROTATE_BUTTON_DP)
        val gap = dp(ROTATE_BUTTON_GAP_DP)
        val bar = LinearLayout(this).apply {
            tag = "rotate_controls"
            orientation = LinearLayout.HORIZONTAL
            val pad = dp(ROTATE_BAR_TOUCH_PAD_DP)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { }
        }
        val counter = chromeButton(
            "rotate_button_$ROTATE_CCW_GLYPH",
            ROTATE_CCW_GLYPH,
            "Rotate counterclockwise",
            size,
        ) { rotate(clockwise = false) }
        val clockwise = chromeButton(
            "rotate_button_$ROTATE_CW_GLYPH",
            ROTATE_CW_GLYPH,
            "Rotate clockwise",
            size,
        ) { rotate(clockwise = true) }
        bar.addView(counter, LinearLayout.LayoutParams(size, size).apply { rightMargin = gap })
        bar.addView(clockwise, LinearLayout.LayoutParams(size, size))
        return bar
    }

    private fun chromeButton(
        tag: String,
        label: String,
        description: String,
        sizePx: Int,
        onClick: () -> Unit,
    ): CenteredButton = CenteredButton(this).apply {
        this.tag = tag
        text = label
        contentDescription = description
        setTextColor(ROTATE_GLYPH_COLOR)
        textSize = ROTATE_GLYPH_TEXT_SIZE_SP
        includeFontPadding = false
        isAllCaps = false
        minWidth = 0
        minHeight = 0
        setPadding(0, 0, 0, 0)
        gravity = Gravity.CENTER
        background = chromeButtonBackground()
        setOnClickListener { onClick() }
    }

    private fun chromeButtonBackground(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ROTATE_BUTTON_RADIUS_DP * resources.displayMetrics.density
        setColor(ROTATE_BUTTON_FILL)
        setStroke((1.5f * resources.displayMetrics.density).roundToInt(), ROTATE_BUTTON_STROKE)
    }

    private fun applyInsets(view: View, bottom: Boolean) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val left = maxOf(bars.left, cutout.left) + dp(BACK_BUTTON_MARGIN_DP)
            val top = maxOf(bars.top, cutout.top) + dp(BACK_BUTTON_MARGIN_DP)
            val bottomInset = maxOf(bars.bottom, cutout.bottom) + dp(ROTATE_BAR_MARGIN_DP)
            (v.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (bottom) {
                    lp.leftMargin = left
                    lp.bottomMargin = bottomInset
                } else {
                    lp.leftMargin = left
                    lp.topMargin = top
                }
                v.layoutParams = lp
            }
            insets
        }
        view.requestApplyInsets()
    }

    private fun logCameraHold(intent: Intent?) {
        val hold = intent?.getIntExtra(
            InheritedOrientation.EXTRA_CAMERA_HOLD,
            InheritedOrientation.NO_HOLD,
        ) ?: InheritedOrientation.NO_HOLD
        Log.d(TAG, "camera hold=$hold")
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TAG = "ShareImageActivity"
        const val ROTATE_CW_GLYPH = "⟳"
        const val ROTATE_CCW_GLYPH = "⟲"
        const val BACK_BUTTON_TAG = "back_button"
        const val BACK_GLYPH = "\u2190"
        const val BACK_BUTTON_DP = 52
        const val BACK_BUTTON_MARGIN_DP = 12
        const val ROTATE_BUTTON_DP = 52
        const val ROTATE_BUTTON_GAP_DP = 8
        const val ROTATE_BAR_MARGIN_DP = 12
        const val ROTATE_BUTTON_RADIUS_DP = 10f
        const val ROTATE_GLYPH_TEXT_SIZE_SP = 24f
        const val ROTATE_BAR_TOUCH_PAD_DP = 20
        val ROTATE_BUTTON_FILL = Color.argb(130, 25, 25, 25)
        val ROTATE_BUTTON_STROKE = Color.argb(150, 0, 255, 255)
        val ROTATE_GLYPH_COLOR = Color.parseColor("#00FFFF")
    }
}
