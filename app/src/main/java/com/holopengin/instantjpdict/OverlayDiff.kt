package com.holopengin.instantjpdict

import android.content.Context

/**
 * Whether the OCR overlay shows its `Diff` button (the blue-scan / red-OCR
 * error-spotting view). Off by default: the dimmed-screenshot overlay is the
 * everyday view and the diff view is a diagnostic. Stored in the shared
 * [SettingsStore] (`show_overlay_diff_button`) and read at the point of use.
 */
object OverlayDiff {
    const val DEFAULT_SHOW_BUTTON = false

    fun showButton(ctx: Context): Boolean =
        SettingsStore.get(ctx).showOverlayDiffButton()

    fun setShowButton(ctx: Context, show: Boolean) =
        SettingsStore.get(ctx).setShowOverlayDiffButton(show)
}
