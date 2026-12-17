package com.holopengin.instantjpdict

import uniffi.nav_graph_core.screenTextInkConstants
import uniffi.nav_graph_core.screenTextInkLargerRuns
import uniffi.nav_graph_core.screenTextInkScales

/**
 * Thin facade over the shared `jpdict_core::screen_text::ScreenTextInkProfile`
 * pure measurement (exposed through the UniFFI `screen_text_ink_*` helpers).
 * The host samples the screenshot's ink profile; all run/scale rules live in
 * the shared core.
 */
object ScreenTextInkProfile {
    private val constants = screenTextInkConstants()
    val BASELINE_MODE_BUCKET: Float get() = constants.baselineModeBucket
    val GROW_RATIO: Float get() = constants.growRatio
    val RUN_MIN_CHARS: Int get() = constants.runMinChars
    val SPAN_TRIM: Float get() = constants.spanTrim
    val MAX_SCALE: Float get() = constants.maxScale

    data class LargerRun(val start: Int, val endExclusive: Int, val scale: Float)

    /**
     * Vertical ink extent of every column of a row (host bitmap sampling). The
     * run/size policy below is shared; the shared crate's Rust implementation
     * uses the same column-extent definition. No UniFFI export covers this tiny
     * sampling loop, so it stays here next to the Android sampler.
     */
    fun inkProfile(height: Int, width: Int, isInk: (x: Int, y: Int) -> Boolean): IntArray {
        val out = IntArray(width)
        for (x in 0 until width) {
            var top = -1
            var bottom = -1
            for (y in 0 until height) {
                if (isInk(x, y)) {
                    if (top < 0) top = y
                    bottom = y
                }
            }
            out[x] = if (top < 0) 0 else bottom - top + 1
        }
        return out
    }

    fun largerRuns(
        profile: IntArray,
        text: String,
        advanceOf: (Char) -> Float,
        rowHeight: Int,
    ): List<LargerRun> = screenTextInkLargerRuns(
        profile.toList(),
        text,
        ClosureScreenTextMeasurer(advanceOf),
        rowHeight,
    ).map { LargerRun(it.start.toInt(), it.endExclusive.toInt(), it.scale) }

    fun scales(
        profile: IntArray,
        text: String,
        advanceOf: (Char) -> Float,
        rowHeight: Int,
    ): FloatArray = screenTextInkScales(
        profile.toList(),
        text,
        ClosureScreenTextMeasurer(advanceOf),
        rowHeight,
    ).toFloatArray()
}
