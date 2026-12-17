package com.holopengin.instantjpdict

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.core.graphics.get
import uniffi.nav_graph_core.screenTextInkConstants
import uniffi.nav_graph_core.screenTextInkHasInk

/**
 * Android bitmap sampling for #106's ink decisions. The policy itself
 * (`hasInk`) and the run/size rules live in the shared core; this file only
 * samples the screenshot at the shared grid/thresholds.
 */
object ScreenTextInk {
    private const val TAG = "ScreenTextInk"
    private val constants = screenTextInkConstants()

    val COLUMNS: Int get() = constants.columns
    val ROWS: Int get() = constants.rows
    val SPREAD_MIN: Int get() = constants.spreadMin
    val DARK_FLOOR: Int get() = constants.darkFloor

    /** How far a pixel's luminance must differ from the row background to count as ink. */
    private const val INK_THRESHOLD = 40

    fun isDrawn(bitmap: Bitmap, rect: JpDictRect): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return true
        if (bitmap.isRecycled) return true
        val samples = sample(bitmap, rect) ?: return true
        return hasInk(samples)
    }

    fun hasInk(luminances: IntArray): Boolean =
        screenTextInkHasInk(luminances.toList())

    fun sample(bitmap: Bitmap, rect: JpDictRect): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val left = rect.left.coerceIn(0, w - 1)
        val top = rect.top.coerceIn(0, h - 1)
        val right = rect.right.coerceIn(left + 1, w)
        val bottom = rect.bottom.coerceIn(top + 1, h)
        val cols = minOf(COLUMNS, right - left)
        val rows = minOf(ROWS, bottom - top)
        val out = IntArray(cols * rows)
        var at = 0
        try {
            for (r in 0 until rows) {
                val y = top + (bottom - top) * (2 * r + 1) / (2 * rows)
                for (c in 0 until cols) {
                    val x = left + (right - left) * (2 * c + 1) / (2 * cols)
                    out[at++] = luminance(bitmap[x, y])
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ink sample unreadable; treating the node as drawn", t)
            return null
        }
        return out
    }

    /**
     * The vertical ink profile of [row] in [bitmap]: one column per pixel of
     * the row's width, its value the vertical extent of ink in that column.
     * Pixels differing from the row's median luminance by at least
     * [INK_THRESHOLD] count as ink.
     */
    fun sampleInkProfile(bitmap: Bitmap, row: JpDictRect): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val left = row.left.coerceIn(0, w - 1)
        val top = row.top.coerceIn(0, h - 1)
        val right = row.right.coerceIn(left + 1, w)
        val bottom = row.bottom.coerceIn(top + 1, h)
        return try {
            val luma = IntArray((right - left) * (bottom - top))
            var at = 0
            for (y in top until bottom) {
                for (x in left until right) {
                    luma[at++] = luminance(bitmap[x, y])
                }
            }
            val sorted = luma.clone()
            sorted.sort()
            val background = sorted[sorted.size / 2]
            val isInk = { x: Int, y: Int ->
                val value = luma[(y - top) * (right - left) + (x - left)]
                kotlin.math.abs(value - background) >= INK_THRESHOLD
            }
            ScreenTextInkProfile.inkProfile(bottom - top, right - left, isInk)
        } catch (t: Throwable) {
            Log.w(TAG, "ink profile unreadable; drawing the line at one size", t)
            null
        }
    }

    private fun luminance(argb: Int): Int =
        (Color.red(argb) * 299 + Color.green(argb) * 587 + Color.blue(argb) * 114) / 1000
}
