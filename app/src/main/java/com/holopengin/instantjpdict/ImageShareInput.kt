package com.holopengin.instantjpdict

import kotlin.math.roundToInt
import uniffi.nav_graph_core.ExifCorrectionRecord
import uniffi.nav_graph_core.PlacementRecord
import uniffi.nav_graph_core.RefitRecord
import uniffi.nav_graph_core.exifOrientationCorrection
import uniffi.nav_graph_core.imageRotationFitRotated
import uniffi.nav_graph_core.imageRotationTurn
import uniffi.nav_graph_core.imageShareFitFitCenter
import uniffi.nav_graph_core.imageShareFitRefit
import uniffi.nav_graph_core.imageShareFitSampleSize

internal fun ImageShareFit.Placement.toRecord(): PlacementRecord =
    PlacementRecord(left, top, width, height)

internal fun PlacementRecord.toPlacement(): ImageShareFit.Placement =
    ImageShareFit.Placement(left, top, width, height)

internal fun ImageShareFit.Refit.toRecord(): RefitRecord =
    RefitRecord(scaleX, scaleY, offsetX, offsetY)

/**
 * #57/#78 image-share ingestion math facade. The pure placement/refit/sample
 * algorithms live in the shared `jpdict_core::overlay::image_refit` module.
 */
object ImageShareFit {
    data class Placement(val left: Int, val top: Int, val width: Int, val height: Int)

    fun sampleSize(width: Int, height: Int, maxSide: Int): Int =
        imageShareFitSampleSize(width, height, maxSide)

    fun fitCenter(srcW: Int, srcH: Int, targetW: Int, targetH: Int): Placement =
        imageShareFitFitCenter(srcW, srcH, targetW, targetH).toPlacement()

    fun refit(before: Placement, after: Placement): Refit {
        val record = imageShareFitRefit(before.toRecord(), after.toRecord())
        return Refit(
            scaleX = record.scaleX,
            scaleY = record.scaleY,
            offsetX = record.offsetX,
            offsetY = record.offsetY,
        )
    }

    data class Refit(
        val scaleX: Float,
        val scaleY: Float,
        val offsetX: Float,
        val offsetY: Float,
    ) {
        fun x(value: Int): Int = (offsetX + value * scaleX).roundToInt()
        fun y(value: Int): Int = (offsetY + value * scaleY).roundToInt()

        val isIdentity: Boolean
            get() = scaleX == 1f && scaleY == 1f && offsetX == 0f && offsetY == 0f
    }
}

object ExifOrientation {
    const val NORMAL = 1
    const val FLIP_HORIZONTAL = 2
    const val ROTATE_180 = 3
    const val FLIP_VERTICAL = 4
    const val TRANSPOSE = 5
    const val ROTATE_90 = 6
    const val TRANSVERSE = 7
    const val ROTATE_270 = 8

    data class Correction(
        val rotationDegrees: Int,
        val flipHorizontal: Boolean,
        val flipVertical: Boolean,
    ) {
        val isIdentity: Boolean
            get() = rotationDegrees == 0 && !flipHorizontal && !flipVertical
    }

    fun correction(orientation: Int): Correction {
        val record: ExifCorrectionRecord = exifOrientationCorrection(orientation)
        return Correction(
            record.rotationDegrees,
            record.flipHorizontal,
            record.flipVertical,
        )
    }
}

internal fun imageTurn(currentTurns: Int, clockwise: Boolean): Int =
    imageRotationTurn(currentTurns, clockwise)

internal fun imageFitRotated(
    srcW: Int,
    srcH: Int,
    targetW: Int,
    targetH: Int,
    turns: Int,
): ImageShareFit.Placement = imageRotationFitRotated(srcW, srcH, targetW, targetH, turns).toPlacement()
