package com.holopengin.instantjpdict

import uniffi.nav_graph_core.appSettingsDefault

/**
 * G1/#86: the debug screen's tuning surface as data.
 *
 * Both the rows and the reset iterate [rows]/[features], and every key names a
 * field of the shared `AppSettings` JSON schema ([SettingsStore]); the
 * defaults come from the shared core. Deliberately not here: the overlay face
 * switch, the pitch-accent switch (home screen), and the debug-log toggle.
 */

/** One SeekBar/EditText tunable row: label, settings key, default, range, step. */
internal data class TuningRow(
    val label: String,
    val key: String,
    val default: Float,
    val min: Float,
    val max: Float,
    val step: Float,
    /** Stored as an Int preference (and parsed as one) rather than a Float. */
    val isInt: Boolean = false,
)

/** One feature checkbox: settings key and default. */
internal data class FeatureRow(val key: String, val default: Boolean)

internal object DebugTuning {

    private val sharedDefaults = appSettingsDefault()

    /** The tunables, in the order the debug screen shows them. */
    val rows: List<TuningRow> = listOf(
        TuningRow(
            "PPOCR_DET_THRESH", SettingsStore.KEY_DET_THRESH,
            sharedDefaults.ocrTuning.detThresh, 0.05f, 0.95f, 0.01f,
        ),
        TuningRow(
            "PPOCR_DET_UNCLIP_RATIO", SettingsStore.KEY_DET_UNCLIP,
            sharedDefaults.ocrTuning.detUnclip, 0.5f, 3.0f, 0.01f,
        ),
        TuningRow(
            "X_OVERLAP_THRESHOLD", SettingsStore.KEY_X_OVERLAP,
            sharedDefaults.ocrTuning.xOverlap, 0.0f, 1.0f, 0.01f,
        ),
        TuningRow(
            "REC_SQUISH_FACTOR", SettingsStore.KEY_REC_SQUISH,
            sharedDefaults.ocrTuning.recSquish, 0.2f, 1.0f, 0.1f,
        ),
        TuningRow(
            "OVERLAY_SCREENSHOT_ALPHA",
            SettingsStore.KEY_OVERLAY_SCREENSHOT_ALPHA,
            sharedDefaults.overlayScreenshotAlpha, 0.3f, 1.0f, 0.05f,
        ),
        TuningRow(
            "CROSSHAIR_GAP", SettingsStore.KEY_CROSSHAIR_GAP,
            sharedDefaults.ocrTuning.crosshairGap, 0.005f, 0.10f, 0.005f,
        ),
    )

    /** The feature switches the debug screen owns, which the reset also owns. */
    val features: List<FeatureRow> = listOf(
        FeatureRow(SettingsStore.KEY_DOUBLE_TAP_ZOOM, sharedDefaults.doubleTapZoom),
        FeatureRow(SettingsStore.KEY_BLANK_GAPS, sharedDefaults.blankGaps),
        FeatureRow(SettingsStore.KEY_DET_ROTATED, sharedDefaults.ocrTuning.detRotated),
        FeatureRow(SettingsStore.KEY_FURIGANA_FILTER, sharedDefaults.furiganaFilter),
        FeatureRow(SettingsStore.KEY_FURIGANA_FILTER_CAMERA, sharedDefaults.furiganaFilterCamera),
        FeatureRow(SettingsStore.KEY_BOX_PLACEMENT_CAP, sharedDefaults.ocrTuning.boxPlacementCap),
    )
}
