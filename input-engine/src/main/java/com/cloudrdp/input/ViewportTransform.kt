package com.cloudrdp.input

import kotlin.math.roundToInt

/**
 * Local GPU 2D viewport transformation (`scale` in `[1.0x .. 4.0x]`, clamped NDC translation `txNdc, tyNdc`).
 *
 * Matches the OpenGL ES vertex shader equation:
 *   `gl_Position.xy = scale * quadNdc.xy + vec2(txNdc, tyNdc)`
 * where `quadNdc` spans `[-1, +1] x [-1, +1]`.
 */
data class ViewportTransform(
    val scale: Float = MIN_SCALE,
    val txNdc: Float = 0f,
    val tyNdc: Float = 0f,
) {
    init {
        require(!scale.isNaN() && !txNdc.isNaN() && !tyNdc.isNaN()) {
            "ViewportTransform components must not be NaN."
        }
    }

    val isZoomed: Boolean
        get() = scale > 1.001f

    /**
     * Applies a pinch scale factor around `(focusScreenX, focusScreenY)` plus screen-space pan delta,
     * clamping `scale` to `[1.0f, 4.0f]` and clamping `(txNdc, tyNdc)` so the desktop never uncovers void borders.
     */
    fun pinchAndPan(
        scaleFactor: Float,
        focusScreenX: Float,
        focusScreenY: Float,
        panDxPx: Float,
        panDyPx: Float,
        fitted: ViewportCoordinateMapper.FittedViewport,
    ): ViewportTransform {
        val newScale = (scale * scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
        if (newScale <= MIN_SCALE + 1e-4f) {
            return IDENTITY
        }

        val w = fitted.drawnWidth.coerceAtLeast(1f)
        val h = fitted.drawnHeight.coerceAtLeast(1f)

        val focusNdcX = ((focusScreenX - fitted.offsetX) / w) * 2f - 1f
        val focusNdcY = 1f - ((focusScreenY - fitted.offsetY) / h) * 2f

        val panNdcX = (panDxPx / w) * 2f
        val panNdcY = -(panDyPx / h) * 2f

        val ratio = newScale / scale
        val rawTx = focusNdcX + panNdcX - ratio * (focusNdcX - txNdc)
        val rawTy = focusNdcY + panNdcY - ratio * (focusNdcY - tyNdc)

        val maxBound = newScale - 1f
        return ViewportTransform(
            scale = newScale,
            txNdc = rawTx.coerceIn(-maxBound, maxBound),
            tyNdc = rawTy.coerceIn(-maxBound, maxBound),
        )
    }

    fun panByScreenDelta(
        panDxPx: Float,
        panDyPx: Float,
        fitted: ViewportCoordinateMapper.FittedViewport,
    ): ViewportTransform {
        if (scale <= MIN_SCALE + 1e-4f) return IDENTITY
        val w = fitted.drawnWidth.coerceAtLeast(1f)
        val h = fitted.drawnHeight.coerceAtLeast(1f)
        val maxBound = scale - 1f
        return copy(
            txNdc = (txNdc + (panDxPx / w) * 2f).coerceIn(-maxBound, maxBound),
            tyNdc = (tyNdc - (panDyPx / h) * 2f).coerceIn(-maxBound, maxBound),
        )
    }

    /**
     * Maps screen touch coordinates `(screenX, screenY)` through the **inverse** GPU zoom/pan matrix
     * into remote desktop pixel coordinates `[0 .. desktopWidth - 1, 0 .. desktopHeight - 1]`.
     */
    fun mapScreenToRdp(
        screenX: Float,
        screenY: Float,
        viewWidth: Int,
        viewHeight: Int,
        desktopWidth: Int,
        desktopHeight: Int,
    ): RdpPoint {
        if (desktopWidth <= 0 || desktopHeight <= 0) return RdpPoint(0, 0)
        val fitted = ViewportCoordinateMapper.computeFittedViewport(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        val w = fitted.drawnWidth.coerceAtLeast(1f)
        val h = fitted.drawnHeight.coerceAtLeast(1f)

        val screenNdcX = ((screenX - fitted.offsetX) / w) * 2f - 1f
        val screenNdcY = 1f - ((screenY - fitted.offsetY) / h) * 2f

        // Inverse of `screenNdc = scale * quadNdc + tNdc`
        val quadNdcX = (screenNdcX - txNdc) / scale
        val quadNdcY = (screenNdcY - tyNdc) / scale

        val u = ((quadNdcX + 1f) * 0.5f).coerceIn(0f, 1f)
        val v = ((1f - quadNdcY) * 0.5f).coerceIn(0f, 1f)

        val rdpX = (u * (desktopWidth - 1)).roundToInt().coerceIn(0, desktopWidth - 1)
        val rdpY = (v * (desktopHeight - 1)).roundToInt().coerceIn(0, desktopHeight - 1)
        return RdpPoint(rdpX, rdpY)
    }

    /**
     * Maps a remote desktop coordinate `(rdpX, rdpY)` forward through the GPU zoom/pan matrix
     * into screen coordinates `(screenX, screenY)` for rendering the local trackpad pointer & loupe.
     */
    fun mapRdpToScreen(
        rdpX: Int,
        rdpY: Int,
        viewWidth: Int,
        viewHeight: Int,
        desktopWidth: Int,
        desktopHeight: Int,
    ): Pair<Float, Float> {
        val fitted = ViewportCoordinateMapper.computeFittedViewport(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        val maxDeskX = (desktopWidth - 1).coerceAtLeast(1).toFloat()
        val maxDeskY = (desktopHeight - 1).coerceAtLeast(1).toFloat()

        val u = (rdpX.toFloat() / maxDeskX).coerceIn(0f, 1f)
        val v = (rdpY.toFloat() / maxDeskY).coerceIn(0f, 1f)

        val quadNdcX = u * 2f - 1f
        val quadNdcY = 1f - v * 2f

        val screenNdcX = scale * quadNdcX + txNdc
        val screenNdcY = scale * quadNdcY + tyNdc

        val screenX = fitted.offsetX + ((screenNdcX + 1f) * 0.5f) * fitted.drawnWidth
        val screenY = fitted.offsetY + ((1f - screenNdcY) * 0.5f) * fitted.drawnHeight
        return screenX to screenY
    }

    companion object {
        const val MIN_SCALE: Float = 1.0f
        const val MAX_SCALE: Float = 4.0f
        val IDENTITY = ViewportTransform()
    }
}
