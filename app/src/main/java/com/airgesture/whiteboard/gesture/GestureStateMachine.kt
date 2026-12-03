package com.airgesture.whiteboard.gesture

import android.util.Log
import kotlin.math.abs
import kotlin.math.hypot

data class HandObservation(
    val cursorX: Float,       // Palm centroid X (0..1)
    val cursorY: Float,       // Palm centroid Y (0..1)
    val pinchRatio: Float,    // Distance-invariant thumb-index ratio
    val handedness: String = "Unknown"
)

enum class GestureMode {
    IDLE, HOVER, PAN_ARMING, PANNING, ZOOMING
}

data class TouchCommand(
    val mode: GestureMode,
    val pointerCount: Int,
    val x0: Float = 0.5f,
    val y0: Float = 0.5f,
    val x1: Float = 0.5f,
    val y1: Float = 0.5f
)

/**
 * Far-field anti-drift gesture state machine:
 * 1. Palm-centroid coordinates + nearest-neighbor primary hand locking
 * 2. Outlier jump rejection (discards single-frame MediaPipe glitches > 15% width)
 * 3. Far-field tuned 1€ Filter (minCutoff=0.45, beta=0.025) + pinch EMA smoothing
 * 4. Spatial hysteresis deadzone to eliminate stationary hover/pan/zoom drift
 */
class GestureStateMachine(
    private val pinchEngageThreshold: Float = 0.42f,
    private val pinchReleaseThreshold: Float = 0.56f,
    private val clutchHoldMs: Long = 160L,
    private val panGain: Float = 1.12f,
    private val zoomGain: Float = 1.20f,
    private val panDeadzone: Float = 0.006f,
    private val zoomDeadzone: Float = 0.005f,
    private val maxJumpPerFrame: Float = 0.15f,
    private val pinchEmaAlpha: Float = 0.35f
) {
    companion object {
        private const val TAG = "AirGesture_FSM"
    }

    private val filterX0 = OneEuroFilter(minCutoff = 0.45f, beta = 0.025f)
    private val filterY0 = OneEuroFilter(minCutoff = 0.45f, beta = 0.025f)
    private val filterSpan = OneEuroFilter(minCutoff = 0.40f, beta = 0.020f)

    private var mode: GestureMode = GestureMode.IDLE
    private var armStartMs: Long = 0L

    // Primary hand lock & outlier rejection state
    private var hasPrimaryLock = false
    private var lockedRawX = 0.5f
    private var lockedRawY = 0.5f
    private var consecutiveJumpCount = 0
    private var smoothPinch0: Float? = null

    // Panning anchors & deadzone output lock
    private var panHandStartX = 0.5f
    private var panHandStartY = 0.5f
    private var panScreenStartX = 0.5f
    private var panScreenStartY = 0.5f
    private var lastPanOutX = 0.5f
    private var lastPanOutY = 0.5f

    // Zooming anchors & deadzone output lock
    private var zoomStartSpan = 0.25f
    private var lastZoomHalfDist = 0.16f
    private var lastRawSpan: Float? = null

    private fun setMode(newMode: GestureMode, detail: String) {
        if (mode != newMode) {
            Log.i(TAG, "[STATE] $mode -> $newMode ($detail)")
            mode = newMode
        }
    }

    private fun selectPrimaryHand(hands: List<HandObservation>): HandObservation {
        if (!hasPrimaryLock || hands.size == 1) {
            return hands[0]
        }
        // Nearest-neighbor lock prevents hands[0]/hands[1] index swap jumps
        return hands.minByOrNull { hypot(it.cursorX - lockedRawX, it.cursorY - lockedRawY) } ?: hands[0]
    }

    fun process(hands: List<HandObservation>, timestampMs: Long): TouchCommand {
        if (hands.isEmpty()) {
            if (mode != GestureMode.IDLE) {
                Log.i(TAG, "[STATE] $mode -> IDLE (no hands detected)")
            }
            reset()
            return TouchCommand(GestureMode.IDLE, 0)
        }

        // 1. Two-hand pinch-to-zoom check
        if (hands.size >= 2) {
            val h0 = hands[0]
            val h1 = hands[1]
            val threshold = if (mode == GestureMode.ZOOMING) pinchReleaseThreshold else pinchEngageThreshold
            if (h0.pinchRatio < threshold && h1.pinchRatio < threshold) {
                val rawSpan = hypot(h0.cursorX - h1.cursorX, h0.cursorY - h1.cursorY)
                    .coerceAtLeast(0.05f)

                // Reject single-frame span glitch
                val prevSpan = lastRawSpan
                if (prevSpan != null && abs(rawSpan - prevSpan) > maxJumpPerFrame) {
                    Log.w(TAG, "[OUTLIER] Ignored zoom span jump: ${"%.3f".format(prevSpan)} -> ${"%.3f".format(rawSpan)}")
                    return TouchCommand(
                        mode = GestureMode.ZOOMING,
                        pointerCount = 2,
                        x0 = 0.5f - lastZoomHalfDist,
                        y0 = 0.5f,
                        x1 = 0.5f + lastZoomHalfDist,
                        y1 = 0.5f
                    )
                }
                lastRawSpan = rawSpan

                val smoothSpan = filterSpan.filter(rawSpan, timestampMs)
                if (mode != GestureMode.ZOOMING) {
                    zoomStartSpan = smoothSpan
                    lastZoomHalfDist = 0.16f
                    setMode(
                        GestureMode.ZOOMING,
                        "startSpan=${"%.3f".format(zoomStartSpan)} p0=${"%.2f".format(h0.pinchRatio)} p1=${"%.2f".format(h1.pinchRatio)}"
                    )
                }

                val scale = (smoothSpan / zoomStartSpan).coerceIn(0.30f, 3.0f)
                val targetHalfDist = (0.16f * scale * zoomGain).coerceIn(0.05f, 0.44f)
                if (abs(targetHalfDist - lastZoomHalfDist) >= zoomDeadzone) {
                    lastZoomHalfDist = targetHalfDist
                }

                return TouchCommand(
                    mode = GestureMode.ZOOMING,
                    pointerCount = 2,
                    x0 = 0.5f - lastZoomHalfDist,
                    y0 = 0.5f,
                    x1 = 0.5f + lastZoomHalfDist,
                    y1 = 0.5f
                )
            }
        }
        lastRawSpan = null

        // 2. Single-hand tracking with primary hand lock & outlier jump rejection
        val primary = selectPrimaryHand(hands)
        if (hasPrimaryLock) {
            val jump = hypot(primary.cursorX - lockedRawX, primary.cursorY - lockedRawY)
            if (jump > maxJumpPerFrame) {
                consecutiveJumpCount++
                if (consecutiveJumpCount < 2) {
                    Log.w(TAG, "[OUTLIER] Rejected 1-frame jump=${"%.3f".format(jump)} at mode=$mode")
                    return if (mode == GestureMode.PANNING) {
                        TouchCommand(GestureMode.PANNING, 1, x0 = lastPanOutX, y0 = lastPanOutY)
                    } else {
                        TouchCommand(mode, 0, x0 = lastPanOutX, y0 = lastPanOutY)
                    }
                }
            }
        }
        consecutiveJumpCount = 0
        hasPrimaryLock = true
        lockedRawX = primary.cursorX
        lockedRawY = primary.cursorY

        val sx = filterX0.filter(primary.cursorX, timestampMs).coerceIn(0.02f, 0.98f)
        val sy = filterY0.filter(primary.cursorY, timestampMs).coerceIn(0.02f, 0.98f)

        val prevPinch = smoothPinch0
        val emaPinch = if (prevPinch == null) primary.pinchRatio
        else pinchEmaAlpha * primary.pinchRatio + (1.0f - pinchEmaAlpha) * prevPinch
        smoothPinch0 = emaPinch

        val isPinched = if (mode == GestureMode.PANNING) {
            emaPinch < pinchReleaseThreshold
        } else {
            emaPinch < pinchEngageThreshold
        }

        return when {
            !isPinched -> {
                setMode(GestureMode.HOVER, "emaPinch=${"%.2f".format(emaPinch)} >= th")
                lastPanOutX = sx
                lastPanOutY = sy
                TouchCommand(GestureMode.HOVER, 0, x0 = sx, y0 = sy)
            }
            mode == GestureMode.PANNING -> {
                val candX = (panScreenStartX + (sx - panHandStartX) * panGain).coerceIn(0.02f, 0.98f)
                val candY = (panScreenStartY + (sy - panHandStartY) * panGain).coerceIn(0.02f, 0.98f)
                if (hypot(candX - lastPanOutX, candY - lastPanOutY) >= panDeadzone) {
                    lastPanOutX = candX
                    lastPanOutY = candY
                }
                TouchCommand(GestureMode.PANNING, 1, x0 = lastPanOutX, y0 = lastPanOutY)
            }
            mode == GestureMode.PAN_ARMING -> {
                if (timestampMs - armStartMs >= clutchHoldMs) {
                    panHandStartX = sx
                    panHandStartY = sy
                    panScreenStartX = sx
                    panScreenStartY = sy
                    lastPanOutX = sx
                    lastPanOutY = sy
                    setMode(
                        GestureMode.PANNING,
                        "clutched ${timestampMs - armStartMs}ms at (${"%.2f".format(sx)},${"%.2f".format(sy)})"
                    )
                    TouchCommand(GestureMode.PANNING, 1, x0 = lastPanOutX, y0 = lastPanOutY)
                } else {
                    TouchCommand(GestureMode.PAN_ARMING, 0, x0 = sx, y0 = sy)
                }
            }
            else -> {
                armStartMs = timestampMs
                setMode(GestureMode.PAN_ARMING, "emaPinch=${"%.2f".format(emaPinch)}")
                TouchCommand(GestureMode.PAN_ARMING, 0, x0 = sx, y0 = sy)
            }
        }
    }

    fun reset() {
        mode = GestureMode.IDLE
        hasPrimaryLock = false
        consecutiveJumpCount = 0
        smoothPinch0 = null
        lastRawSpan = null
        filterX0.reset()
        filterY0.reset()
        filterSpan.reset()
    }
}
