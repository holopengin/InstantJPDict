package com.holopengin.instantjpdict

import android.content.Context

/**
 * Whether the OCR overlay shows its `Diff` button (the blue-scan / red-OCR
 * error-spotting view). Off by default: the dimmed-screenshot overlay is the
 * everyday view and the diff view is a diagnostic. Stored in
 * [OcrEngine.PREFS_NAME] like every other overlay setting and read at the
 * point of use (state push), so an overlay opened after the switch is flipped
 * sees the new value.
 */
object OverlayDiff {
    const val PREF_SHOW_BUTTON = "overlay_diff_button"
    const val DEFAULT_SHOW_BUTTON = false

    fun showButton(ctx: Context): Boolean =
        ctx.getSharedPreferences(OcrEngine.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_SHOW_BUTTON, DEFAULT_SHOW_BUTTON)

    fun setShowButton(ctx: Context, show: Boolean) {
        ctx.getSharedPreferences(OcrEngine.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_SHOW_BUTTON, show).apply()
    }
}
