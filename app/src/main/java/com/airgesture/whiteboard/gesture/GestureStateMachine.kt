package com.airgesture.whiteboard.gesture

import kotlin.math.hypot

data class HandObservation(
    val cursorX: Float,
    val cursorY: Float,
    val pinchRatio: Float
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

class GestureStateMachine(
    private val pinchEngageThreshold: Float = 0.36f,
    private val pinchReleaseThreshold: Float = 0.50f,
    private val clutchHoldMs: Long = 200L,
    private val panGain: Float = 1.35f,
    private val zoomGain: Float = 1.20f
) {
    private val filterX0 = OneEuroFilter(minCutoff = 1.1f, beta = 0.08f)
    private val filterY0 = OneEuroFilter(minCutoff = 1.1f, beta = 0.08f)
    private val filterSpan = OneEuroFilter(minCutoff = 0.9f, beta = 0.06f)

    private var mode: GestureMode = GestureMode.IDLE
    private var armStartMs: Long = 0L

    private var panHandStartX = 0.5f
    private var panHandStartY = 0.5f
    private var panScreenStartX = 0.5f
    private var panScreenStartY = 0.5f

    private var zoomStartSpan = 0.25f

    fun process(hands: List<HandObservation>, timestampMs: Long): TouchCommand {
        if (hands.isEmpty()) {
            reset()
            return TouchCommand(GestureMode.IDLE, 0)
        }

        if (hands.size >= 2) {
            val h0 = hands[0]
            val h1 = hands[1]
            val threshold = if (mode == GestureMode.ZOOMING) pinchReleaseThreshold else pinchEngageThreshold
            if (h0.pinchRatio < threshold && h1.pinchRatio < threshold) {
                val rawSpan = hypot(h0.cursorX - h1.cursorX, h0.cursorY - h1.cursorY)
                    .coerceAtLeast(0.05f)
                val smoothSpan = filterSpan.filter(rawSpan, timestampMs)

                if (mode != GestureMode.ZOOMING) {
                    mode = GestureMode.ZOOMING
                    zoomStartSpan = smoothSpan
                }

                val scale = (smoothSpan / zoomStartSpan).coerceIn(0.35f, 2.8f)
                val halfDist = (0.16f * scale * zoomGain).coerceIn(0.06f, 0.42f)
                return TouchCommand(
                    mode = GestureMode.ZOOMING,
                    pointerCount = 2,
                    x0 = 0.5f - halfDist,
                    y0 = 0.5f,
                    x1 = 0.5f + halfDist,
                    y1 = 0.5f
                )
            }
        }

        val primary = hands[0]
        val sx = filterX0.filter(primary.cursorX, timestampMs).coerceIn(0.02f, 0.98f)
        val sy = filterY0.filter(primary.cursorY, timestampMs).coerceIn(0.02f, 0.98f)

        val isPinched = if (mode == GestureMode.PANNING) {
            primary.pinchRatio < pinchReleaseThreshold
        } else {
            primary.pinchRatio < pinchEngageThreshold
        }

        return when {
            !isPinched -> {
                mode = GestureMode.HOVER
                TouchCommand(GestureMode.HOVER, 0, x0 = sx, y0 = sy)
            }
            mode == GestureMode.PANNING -> {
                val tx = (panScreenStartX + (sx - panHandStartX) * panGain).coerceIn(0.02f, 0.98f)
                val ty = (panScreenStartY + (sy - panHandStartY) * panGain).coerceIn(0.02f, 0.98f)
                TouchCommand(GestureMode.PANNING, 1, x0 = tx, y0 = ty)
            }
            mode == GestureMode.PAN_ARMING -> {
                if (timestampMs - armStartMs >= clutchHoldMs) {
                    mode = GestureMode.PANNING
                    panHandStartX = sx
                    panHandStartY = sy
                    panScreenStartX = sx
                    panScreenStartY = sy
                    TouchCommand(GestureMode.PANNING, 1, x0 = sx, y0 = sy)
                } else {
                    TouchCommand(GestureMode.PAN_ARMING, 0, x0 = sx, y0 = sy)
                }
            }
            else -> {
                mode = GestureMode.PAN_ARMING
                armStartMs = timestampMs
                TouchCommand(GestureMode.PAN_ARMING, 0, x0 = sx, y0 = sy)
            }
        }
    }

    fun reset() {
        mode = GestureMode.IDLE
        filterX0.reset()
        filterY0.reset()
        filterSpan.reset()
    }
}
