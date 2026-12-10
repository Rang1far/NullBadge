package org.nullbadge.app.ui.screens

import kotlin.math.max

data class NormPoint(val x: Float, val y: Float)

object QrTrackerMath {

    /**
     * Given ZXing's 3 finder pattern centers [bottomLeft, topLeft, topRight] in cropped image pixels,
     * reconstructs the 4th corner (bottomRight), expands slightly past finder centers to the outer QR border,
     * and maps into portrait/screen pixel coordinates matching TextureView center-crop transform.
     *
     * Output corner order: [topLeft, topRight, bottomRight, bottomLeft] in screen pixel space.
     */
    fun mapFinderPointsToScreenQuad(
        bottomLeft: Pair<Float, Float>,
        topLeft: Pair<Float, Float>,
        topRight: Pair<Float, Float>,
        cropOffsetX: Int,
        cropOffsetY: Int,
        imgWidth: Int,
        imgHeight: Int,
        sensorRotationDeg: Int,
        viewWidth: Float,
        viewHeight: Float,
        expansionFactor: Float = 1.24f
    ): List<NormPoint> {
        val blX = bottomLeft.first + cropOffsetX
        val blY = bottomLeft.second + cropOffsetY
        val tlX = topLeft.first + cropOffsetX
        val tlY = topLeft.second + cropOffsetY
        val trX = topRight.first + cropOffsetX
        val trY = topRight.second + cropOffsetY
        val brX = trX - tlX + blX
        val brY = trY - tlY + blY

        val corners = listOf(
            tlX to tlY,
            trX to trY,
            brX to brY,
            blX to blY
        )

        val cx = corners.sumOf { it.first.toDouble() }.toFloat() / 4f
        val cy = corners.sumOf { it.second.toDouble() }.toFloat() / 4f

        val expanded = corners.map { (x, y) ->
            (cx + (x - cx) * expansionFactor) to (cy + (y - cy) * expansionFactor)
        }

        val rotW = if (sensorRotationDeg == 90 || sensorRotationDeg == 270) imgHeight.toFloat() else imgWidth.toFloat()
        val rotH = if (sensorRotationDeg == 90 || sensorRotationDeg == 270) imgWidth.toFloat() else imgHeight.toFloat()
        val scale = max(viewWidth / rotW, viewHeight / rotH)
        val dispW = rotW * scale
        val dispH = rotH * scale
        val offX = (viewWidth - dispW) / 2f
        val offY = (viewHeight - dispH) / 2f

        return expanded.map { (sx, sy) ->
            val u = (sx / imgWidth.toFloat()).coerceIn(-0.1f, 1.1f)
            val v = (sy / imgHeight.toFloat()).coerceIn(-0.1f, 1.1f)
            val (px, py) = when ((sensorRotationDeg % 360 + 360) % 360) {
                90 -> (1f - v) to u
                180 -> (1f - u) to (1f - v)
                270 -> v to (1f - u)
                else -> u to v
            }
            NormPoint(offX + px * dispW, offY + py * dispH)
        }
    }
}
