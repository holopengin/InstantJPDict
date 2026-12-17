package com.holopengin.instantjpdict

import android.content.Context
import android.util.Log
import uniffi.nav_graph_core.AppSettingsRecord
import uniffi.nav_graph_core.GamepadSettingsRecord
import uniffi.nav_graph_core.OcrTuningRecord
import uniffi.nav_graph_core.appSettingsDefault
import uniffi.nav_graph_core.appSettingsLoad
import uniffi.nav_graph_core.appSettingsSave
import uniffi.nav_graph_core.overlayFontFaceNormalize

/**
 * The single Kotlin settings facade over `jpdict_core::app_settings`.
 *
 * All settings live in one shared `settings.json` file (`filesDir/settings.json`
 * on Android) written and parsed by the Rust core. The file is loaded once into
 * memory; writes go through the core's atomic save so the desktop and mobile
 * clients share one schema and one set of defaults. No scattered
 * `SharedPreferences` keys remain for these settings.
 */
class SettingsStore(val dataDir: String) {
    private val lock = Any()
    private var cached: AppSettingsRecord? = null

    private fun clone(settings: AppSettingsRecord): AppSettingsRecord = AppSettingsRecord(
        overlayFont = settings.overlayFont,
        furiganaFilter = settings.furiganaFilter,
        furiganaFilterCamera = settings.furiganaFilterCamera,
        pitchAccent = settings.pitchAccent,
        firstRunComplete = settings.firstRunComplete,
        showOverlayDiffButton = settings.showOverlayDiffButton,
        doubleTapZoom = settings.doubleTapZoom,
        blankGaps = settings.blankGaps,
        overlayScreenshotAlpha = settings.overlayScreenshotAlpha,
        screenTextMode = settings.screenTextMode,
        manualLookupMode = settings.manualLookupMode,
        ocrTuning = with(settings.ocrTuning) {
            OcrTuningRecord(
                detThresh = detThresh,
                detUnclip = detUnclip,
                xOverlap = xOverlap,
                recSquish = recSquish,
                detRotated = detRotated,
                boxPlacementCap = boxPlacementCap,
                detLongSide = detLongSide,
                crosshairGap = crosshairGap,
            )
        },
        gamepad = with(settings.gamepad) {
            GamepadSettingsRecord(
                layoutSwap = layoutSwap,
                globalShortcutEnabled = globalShortcutEnabled,
                delayMs = delayMs,
                rateHz = rateHz,
            )
        },
    )

    private fun loadLocked(): AppSettingsRecord {
        cached?.let { return it }
        val loaded = appSettingsLoad(dataDir)
        cached = loaded
        return loaded
    }

    /** Read-only snapshot (a copy; mutating it does not change the store). */
    fun snapshot(): AppSettingsRecord = synchronized(lock) { clone(loadLocked()) }

    private fun update(transform: (AppSettingsRecord) -> Unit) {
        synchronized(lock) {
            val next = clone(loadLocked())
            transform(next)
            try {
                appSettingsSave(dataDir, next)
            } catch (t: Throwable) {
                Log.e(TAG, "settings save failed: ${t.message}", t)
            }
            cached = next
        }
    }

    // ── General overlay/app switches ─────────────────────────────────────────

    fun overlayFont(): String = synchronized(lock) { loadLocked().overlayFont }

    fun setOverlayFont(face: String) = update { it.overlayFont = overlayFontFaceNormalize(face) }

    fun furiganaFilter(): Boolean = synchronized(lock) { loadLocked().furiganaFilter }

    fun setFuriganaFilter(enabled: Boolean) = update { it.furiganaFilter = enabled }

    fun furiganaFilterCamera(): Boolean = synchronized(lock) { loadLocked().furiganaFilterCamera }

    fun setFuriganaFilterCamera(enabled: Boolean) =
        update { it.furiganaFilterCamera = enabled }

    fun pitchAccent(): Boolean = synchronized(lock) { loadLocked().pitchAccent }

    fun setPitchAccent(enabled: Boolean) = update { it.pitchAccent = enabled }

    fun firstRunComplete(): Boolean = synchronized(lock) { loadLocked().firstRunComplete }

    fun setFirstRunComplete(complete: Boolean) = update { it.firstRunComplete = complete }

    fun showOverlayDiffButton(): Boolean = synchronized(lock) { loadLocked().showOverlayDiffButton }

    fun setShowOverlayDiffButton(show: Boolean) =
        update { it.showOverlayDiffButton = show }

    fun doubleTapZoom(): Boolean = synchronized(lock) { loadLocked().doubleTapZoom }

    fun setDoubleTapZoom(enabled: Boolean) = update { it.doubleTapZoom = enabled }

    fun blankGaps(): Boolean = synchronized(lock) { loadLocked().blankGaps }

    fun setBlankGaps(enabled: Boolean) = update { it.blankGaps = enabled }

    fun overlayScreenshotAlpha(): Float =
        synchronized(lock) { loadLocked().overlayScreenshotAlpha }

    fun setOverlayScreenshotAlpha(alpha: Float) =
        update { it.overlayScreenshotAlpha = alpha.coerceIn(0f, 1f) }

    fun screenTextMode(): String = synchronized(lock) { loadLocked().screenTextMode }

    fun setScreenTextMode(mode: String) = update {
        it.screenTextMode = if (mode in SCREEN_TEXT_MODES) mode else "ocr"
    }

    fun manualLookupMode(): String = synchronized(lock) { loadLocked().manualLookupMode }

    fun setManualLookupMode(mode: String) = update {
        it.manualLookupMode = if (mode == "en_to_jp") "en_to_jp" else "jp_to_en"
    }

    // ── OCR tuning ───────────────────────────────────────────────────────────

    fun ocrTuning(): OcrTuningRecord = synchronized(lock) { clone(loadLocked()).ocrTuning }

    fun setOcrTuning(tuning: OcrTuningRecord) = update { it.ocrTuning = cloneTuning(tuning) }

    fun detThresh(): Float = synchronized(lock) { loadLocked().ocrTuning.detThresh }
    fun setDetThresh(value: Float) = update { it.ocrTuning.detThresh = value }

    fun detUnclip(): Float = synchronized(lock) { loadLocked().ocrTuning.detUnclip }
    fun setDetUnclip(value: Float) = update { it.ocrTuning.detUnclip = value }

    fun xOverlap(): Float = synchronized(lock) { loadLocked().ocrTuning.xOverlap }
    fun setXOverlap(value: Float) = update { it.ocrTuning.xOverlap = value }

    fun recSquish(): Float = synchronized(lock) { loadLocked().ocrTuning.recSquish }
    fun setRecSquish(value: Float) = update { it.ocrTuning.recSquish = value }

    fun detRotated(): Boolean = synchronized(lock) { loadLocked().ocrTuning.detRotated }
    fun setDetRotated(enabled: Boolean) = update { it.ocrTuning.detRotated = enabled }

    fun boxPlacementCap(): Boolean = synchronized(lock) { loadLocked().ocrTuning.boxPlacementCap }
    fun setBoxPlacementCap(enabled: Boolean) = update { it.ocrTuning.boxPlacementCap = enabled }

    fun detLongSide(): Int = synchronized(lock) { loadLocked().ocrTuning.detLongSide }
    fun setDetLongSide(value: Int) = update { it.ocrTuning.detLongSide = value.coerceAtLeast(1) }

    fun crosshairGap(): Float = synchronized(lock) { loadLocked().ocrTuning.crosshairGap }
    fun setCrosshairGap(value: Float) = update { it.ocrTuning.crosshairGap = value }

    // ── Gamepad ──────────────────────────────────────────────────────────────

    fun gamepad(): GamepadSettingsRecord = synchronized(lock) { clone(loadLocked()).gamepad }

    fun setGamepad(settings: GamepadSettingsRecord) = update {
        it.gamepad = GamepadSettingsRecord(
            layoutSwap = settings.layoutSwap,
            globalShortcutEnabled = settings.globalShortcutEnabled,
            delayMs = settings.delayMs.coerceIn(100, 1000),
            rateHz = settings.rateHz.coerceIn(1, 60),
        )
    }

    fun layoutSwap(): Boolean = synchronized(lock) { loadLocked().gamepad.layoutSwap }
    fun setLayoutSwap(swap: Boolean) = update { it.gamepad.layoutSwap = swap }

    fun globalShortcutEnabled(): Boolean =
        synchronized(lock) { loadLocked().gamepad.globalShortcutEnabled }

    fun setGlobalShortcutEnabled(enabled: Boolean) =
        update { it.gamepad.globalShortcutEnabled = enabled }

    fun repeatDelayMs(): Int = synchronized(lock) { loadLocked().gamepad.delayMs }
    fun setRepeatDelayMs(ms: Int) = update { it.gamepad.delayMs = ms.coerceIn(100, 1000) }

    fun repeatRateHz(): Int = synchronized(lock) { loadLocked().gamepad.rateHz }
    fun setRepeatRateHz(hz: Int) = update { it.gamepad.rateHz = hz.coerceIn(1, 60) }

    fun repeatIntervalMs(): Long = gamepadRepeatInterval(gamepad())

    // ── Debug screen keyed helpers (schema field names) ───────────────────────

    fun tuningValue(key: String): Float = when (key) {
        KEY_DET_THRESH -> detThresh()
        KEY_DET_UNCLIP -> detUnclip()
        KEY_X_OVERLAP -> xOverlap()
        KEY_REC_SQUISH -> recSquish()
        KEY_OVERLAY_SCREENSHOT_ALPHA -> overlayScreenshotAlpha()
        KEY_CROSSHAIR_GAP -> crosshairGap()
        else -> error("unknown tuning key: $key")
    }

    fun setTuningValue(key: String, value: Float) {
        when (key) {
            KEY_DET_THRESH -> setDetThresh(value)
            KEY_DET_UNCLIP -> setDetUnclip(value)
            KEY_X_OVERLAP -> setXOverlap(value)
            KEY_REC_SQUISH -> setRecSquish(value)
            KEY_OVERLAY_SCREENSHOT_ALPHA -> setOverlayScreenshotAlpha(value)
            KEY_CROSSHAIR_GAP -> setCrosshairGap(value)
            else -> error("unknown tuning key: $key")
        }
    }

    fun featureValue(key: String): Boolean = when (key) {
        KEY_DOUBLE_TAP_ZOOM -> doubleTapZoom()
        KEY_BLANK_GAPS -> blankGaps()
        KEY_DET_ROTATED -> detRotated()
        KEY_FURIGANA_FILTER -> furiganaFilter()
        KEY_FURIGANA_FILTER_CAMERA -> furiganaFilterCamera()
        KEY_BOX_PLACEMENT_CAP -> boxPlacementCap()
        else -> error("unknown feature key: $key")
    }

    fun setFeatureValue(key: String, enabled: Boolean) {
        when (key) {
            KEY_DOUBLE_TAP_ZOOM -> setDoubleTapZoom(enabled)
            KEY_BLANK_GAPS -> setBlankGaps(enabled)
            KEY_DET_ROTATED -> setDetRotated(enabled)
            KEY_FURIGANA_FILTER -> setFuriganaFilter(enabled)
            KEY_FURIGANA_FILTER_CAMERA -> setFuriganaFilterCamera(enabled)
            KEY_BOX_PLACEMENT_CAP -> setBoxPlacementCap(enabled)
            else -> error("unknown feature key: $key")
        }
    }

    /** Reset the debug screen's tunables and feature switches to shared defaults. */
    fun resetDebugTuning() {
        val defaults = appSettingsDefault()
        update { s ->
            s.ocrTuning = cloneTuning(defaults.ocrTuning)
            s.overlayScreenshotAlpha = defaults.overlayScreenshotAlpha
            s.doubleTapZoom = defaults.doubleTapZoom
            s.blankGaps = defaults.blankGaps
            s.furiganaFilter = defaults.furiganaFilter
            s.furiganaFilterCamera = defaults.furiganaFilterCamera
        }
    }

    private fun cloneTuning(tuning: OcrTuningRecord): OcrTuningRecord =
        OcrTuningRecord(
            detThresh = tuning.detThresh,
            detUnclip = tuning.detUnclip,
            xOverlap = tuning.xOverlap,
            recSquish = tuning.recSquish,
            detRotated = tuning.detRotated,
            boxPlacementCap = tuning.boxPlacementCap,
            detLongSide = tuning.detLongSide,
            crosshairGap = tuning.crosshairGap,
        )

    companion object {
        private const val TAG = "SettingsStore"

        // Shared AppSettings JSON field names also used as debug-screen keys.
        const val KEY_DET_THRESH = "det_thresh"
        const val KEY_DET_UNCLIP = "det_unclip"
        const val KEY_X_OVERLAP = "x_overlap"
        const val KEY_REC_SQUISH = "rec_squish"
        const val KEY_OVERLAY_SCREENSHOT_ALPHA = "overlay_screenshot_alpha"
        const val KEY_CROSSHAIR_GAP = "crosshair_gap"

        const val KEY_DOUBLE_TAP_ZOOM = "double_tap_zoom"
        const val KEY_BLANK_GAPS = "blank_gaps"
        const val KEY_DET_ROTATED = "det_rotated"
        const val KEY_FURIGANA_FILTER = "furigana_filter"
        const val KEY_FURIGANA_FILTER_CAMERA = "furigana_filter_camera"
        const val KEY_BOX_PLACEMENT_CAP = "box_placement_cap"

        val SCREEN_TEXT_MODES: List<String> = listOf("ocr", "auto", "nodes")

        @Volatile
        private var shared: SettingsStore? = null

        fun get(context: Context): SettingsStore {
            shared?.let { return it }
            synchronized(this) {
                shared?.let { return it }
                return SettingsStore(context.applicationContext.filesDir.absolutePath)
                    .also { shared = it }
            }
        }

        fun gamepadRepeatInterval(settings: GamepadSettingsRecord): Long {
            val rate = settings.rateHz.coerceIn(1, 60).toLong()
            return (1000L / rate).coerceAtLeast(16L)
        }
    }
}
