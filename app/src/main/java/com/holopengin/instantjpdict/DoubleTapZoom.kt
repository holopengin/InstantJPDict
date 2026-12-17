package com.holopengin.instantjpdict

import android.content.Context
import uniffi.nav_graph_core.doubleTapZoomConfig
import uniffi.nav_graph_core.doubleTapZoomToggle
import uniffi.nav_graph_core.doubleTapZoomToggleTo

/**
 * Double-tap zoom toggle config/math facade over the shared
 * `jpdict_core::overlay::double_tap` helpers. The preference lives in the
 * shared [SettingsStore] (`double_tap_zoom`).
 */
object DoubleTapZoom {
    private val config = doubleTapZoomConfig()
    val ZOOMED_SCALE: Float get() = config.zoomedScale
    val MIN_SCALE: Float get() = config.minScale
    val REST_SCALE: Float get() = config.restScale
    val MAX_SCALE: Float get() = config.maxScale
    val ANIM_DURATION_MS: Long get() = config.animDurationMs
    val REST_THRESHOLD: Float get() = config.restThreshold
    const val DEF_ENABLED = false

    data class ZoomState(val scale: Float, val transX: Float, val transY: Float)

    fun isEnabled(ctx: Context): Boolean = SettingsStore.get(ctx).doubleTapZoom()

    fun setEnabled(ctx: Context, enabled: Boolean) =
        SettingsStore.get(ctx).setDoubleTapZoom(enabled)

    fun toggle(
        currentScale: Float,
        currentTransX: Float,
        currentTransY: Float,
        focusX: Float,
        focusY: Float,
    ): ZoomState = doubleTapZoomToggle(
        currentScale,
        currentTransX,
        currentTransY,
        focusX,
        focusY,
    ).let { ZoomState(it.scale, it.transX, it.transY) }

    fun toggle(
        currentScale: Float,
        currentTransX: Float,
        currentTransY: Float,
        focusX: Float,
        focusY: Float,
        zoomedScale: Float,
    ): ZoomState = doubleTapZoomToggleTo(
        currentScale,
        currentTransX,
        currentTransY,
        focusX,
        focusY,
        zoomedScale,
    ).let { ZoomState(it.scale, it.transX, it.transY) }
}
