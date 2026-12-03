package com.cloudrdp.input

import kotlin.math.hypot

/**
 * Velocity-based non-linear trackpad pointer accelerator with sub-pixel float remainder accumulators.
 *
 * - Slow movement (`<= lowVelocityThresholdPxPerMs`): exact `1.0x` 1:1 sub-pixel precision.
 * - Fast flicks: quadratic ramp up to [MAX_ACCELERATION_GAIN] (`3.5x`) so one swipe crosses the desktop.
 * - Remainder accumulators preserve fractional pixel deltas across samples so micro-movements are never lost.
 */
class MouseAccelerator(
    private val lowVelocityThresholdPxPerMs: Float = 0.25f,
    private val highVelocityCeilingPxPerMs: Float = 2.40f,
    private val densityScale: Float = 1.0f,
) {
    private var remainderX: Float = 0f
    private var remainderY: Float = 0f

    data class IntDelta(
        val dx: Int,
        val dy: Int,
        val appliedGain: Float,
    )

    fun computeGain(velocityPxPerMs: Float): Float {
        val normalizedVel = velocityPxPerMs / densityScale.coerceAtLeast(0.5f)
        if (normalizedVel <= lowVelocityThresholdPxPerMs) {
            return MIN_ACCELERATION_GAIN
        }
        if (normalizedVel >= highVelocityCeilingPxPerMs) {
            return MAX_ACCELERATION_GAIN
        }
        val t = (normalizedVel - lowVelocityThresholdPxPerMs) /
            (highVelocityCeilingPxPerMs - lowVelocityThresholdPxPerMs)
        return MIN_ACCELERATION_GAIN + (MAX_ACCELERATION_GAIN - MIN_ACCELERATION_GAIN) * (t * t)
    }

    fun step(dxPx: Float, dyPx: Float, dtMs: Long, viewportZoom: Float = 1.0f): IntDelta {
        val safeDt = dtMs.coerceIn(1L, 100L).toFloat()
        val distance = hypot(dxPx, dyPx)
        val velocity = distance / safeDt
        val gain = computeGain(velocity)
        val zoomAdjustedGain = gain / viewportZoom.coerceAtLeast(1.0f)

        val exactX = dxPx * zoomAdjustedGain + remainderX
        val exactY = dyPx * zoomAdjustedGain + remainderY

        val outDx = exactX.toInt()
        val outDy = exactY.toInt()

        remainderX = exactX - outDx
        remainderY = exactY - outDy

        return IntDelta(outDx, outDy, gain)
    }

    fun resetRemainders() {
        remainderX = 0f
        remainderY = 0f
    }

    companion object {
        const val MIN_ACCELERATION_GAIN: Float = 1.0f
        const val MAX_ACCELERATION_GAIN: Float = 3.5f
    }
}
