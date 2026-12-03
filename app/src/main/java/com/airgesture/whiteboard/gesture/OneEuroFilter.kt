package com.airgesture.whiteboard.gesture

import kotlin.math.PI
import kotlin.math.abs

class OneEuroFilter(
    private val minCutoff: Float = 1.2f,
    private val beta: Float = 0.08f,
    private val dCutoff: Float = 1.0f
) {
    private var lastTimeSec: Double? = null
    private var xPrev: Float = 0f
    private var dxPrev: Float = 0f

    fun reset() {
        lastTimeSec = null
    }

    fun filter(value: Float, timestampMs: Long): Float {
        val nowSec = timestampMs / 1000.0
        val prevTime = lastTimeSec
        if (prevTime == null) {
            lastTimeSec = nowSec
            xPrev = value
            dxPrev = 0f
            return value
        }

        val dt = (nowSec - prevTime).toFloat().coerceAtLeast(1e-4f)
        lastTimeSec = nowSec

        val aD = smoothingFactor(dt, dCutoff)
        val dx = (value - xPrev) / dt
        val dxHat = exponentialSmoothing(aD, dx, dxPrev)

        val cutoff = minCutoff + beta * abs(dxHat)
        val a = smoothingFactor(dt, cutoff)
        val xHat = exponentialSmoothing(a, value, xPrev)

        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }

    private fun smoothingFactor(dt: Float, cutoff: Float): Float {
        val r = (2.0 * PI * cutoff * dt).toFloat()
        return r / (r + 1.0f)
    }

    private fun exponentialSmoothing(alpha: Float, x: Float, xPrev: Float): Float {
        return alpha * x + (1.0f - alpha) * xPrev
    }
}
