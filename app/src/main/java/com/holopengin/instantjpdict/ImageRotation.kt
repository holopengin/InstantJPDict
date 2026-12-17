package com.holopengin.instantjpdict

import uniffi.nav_graph_core.imageRotationDegrees
import uniffi.nav_graph_core.imageRotationRotatedSize
import uniffi.nav_graph_core.imageRotationTurn

/**
 * #57 rotation geometry facade over the shared
 * `jpdict_core::overlay::image_refit::ImageRotation` helpers.
 */
object ImageRotation {
    fun turn(currentTurns: Int, clockwise: Boolean): Int =
        imageRotationTurn(currentTurns, clockwise)

    fun degrees(turns: Int): Float = imageRotationDegrees(turns)

    fun rotatedSize(width: Int, height: Int, turns: Int): Pair<Int, Int> {
        val size = imageRotationRotatedSize(width, height, turns)
        return size.width to size.height
    }

    fun fitRotated(
        srcW: Int,
        srcH: Int,
        targetW: Int,
        targetH: Int,
        turns: Int,
    ): ImageShareFit.Placement = imageFitRotated(srcW, srcH, targetW, targetH, turns)
}
