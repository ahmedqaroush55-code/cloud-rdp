package com.cloudrdp.input

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Clamped integer remote desktop coordinate `(x, y)`.
 */
data class RdpPoint(
    val x: Int,
    val y: Int,
)

/**
 * Aspect-ratio-preserving (`fit-center`) viewport mapper converting screen touch coordinates
 * into remote desktop coordinates `[0 .. desktopWidth - 1, 0 .. desktopHeight - 1]`.
 */
object ViewportCoordinateMapper {

    data class FittedViewport(
        val offsetX: Float,
        val offsetY: Float,
        val drawnWidth: Float,
        val drawnHeight: Float,
    )

    fun computeFittedViewport(
        viewWidth: Int,
        viewHeight: Int,
        desktopWidth: Int,
        desktopHeight: Int,
    ): FittedViewport {
        if (viewWidth <= 0 || viewHeight <= 0 || desktopWidth <= 0 || desktopHeight <= 0) {
            return FittedViewport(0f, 0f, 1f, 1f)
        }
        val scale = min(
            viewWidth.toFloat() / desktopWidth.toFloat(),
            viewHeight.toFloat() / desktopHeight.toFloat(),
        )
        val drawnW = desktopWidth * scale
        val drawnH = desktopHeight * scale
        val offX = (viewWidth - drawnW) * 0.5f
        val offY = (viewHeight - drawnH) * 0.5f
        return FittedViewport(offX, offY, drawnW, drawnH)
    }

    fun mapTouchToDesktop(
        touchX: Float,
        touchY: Float,
        viewWidth: Int,
        viewHeight: Int,
        desktopWidth: Int,
        desktopHeight: Int,
    ): RdpPoint {
        if (desktopWidth <= 0 || desktopHeight <= 0) {
            return RdpPoint(0, 0)
        }
        val vp = computeFittedViewport(viewWidth, viewHeight, desktopWidth, desktopHeight)
        val normalizedX = ((touchX - vp.offsetX) / vp.drawnWidth).coerceIn(0f, 1f)
        val normalizedY = ((touchY - vp.offsetY) / vp.drawnHeight).coerceIn(0f, 1f)

        val rdpX = (normalizedX * (desktopWidth - 1)).roundToInt().coerceIn(0, desktopWidth - 1)
        val rdpY = (normalizedY * (desktopHeight - 1)).roundToInt().coerceIn(0, desktopHeight - 1)
        return RdpPoint(rdpX, rdpY)
    }

    /**
     * Aligns a viewport dimension to an even integer within FreeRDP desktop bounds `[minVal, maxVal]`.
     */
    fun alignEvenDesktopSize(size: Int, minVal: Int = 320, maxVal: Int = 4096): Int {
        val clamped = size.coerceIn(minVal, maxVal)
        return clamped and 1.inv()
    }
}
