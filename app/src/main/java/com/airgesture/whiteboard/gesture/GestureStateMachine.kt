package com.airgesture.whiteboard.gesture

import android.util.Log
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.hypot

data class HandObservation(
    val cursorX: Float,       // Palm centroid X (0..1)
    val cursorY: Float,       // Palm centroid Y (0..1)
    val pinchRatio: Float,    // Distance-invariant thumb-index ratio
    val isOpenPalm: Boolean = false,
    val isFist: Boolean = false,
    val handedness: String = "Unknown"
)

enum class GestureMode {
    IDLE, HOVER, PAN_ARMING, PANNING, ZOOM_ARMING, ZOOMING, FIST_ARMING
}

enum class GestureEvent {
    NONE,
    SWIPE_LEFT_PREV_PAGE,
    SWIPE_RIGHT_NEXT_PAGE,
    SWIPE_UP,
    SWIPE_DOWN,
    FIST_ZOOM_MIN
}

data class TouchCommand(
    val mode: GestureMode,
    val pointerCount: Int,
    val x0: Float = 0.5f,
    val y0: Float = 0.5f,
    val x1: Float = 0.5f,
    val y1: Float = 0.5f,
    val event: GestureEvent = GestureEvent.NONE
)

private data class PalmSample(val x: Float, val y: Float, val tsMs: Long)

class GestureStateMachine(
    private val pinchEngageThreshold: Float = 0.40f,
    private val pinchReleaseThreshold: Float = 0.54f,
    private val clutchHoldMs: Long = 160L,
    private val zoomHoldMs: Long = 140L,
    private val fistHoldMs: Long = 280L,
    private val fistCooldownMs: Long = 1500L,
    private val swipeWindowMs: Long = 450L,
    private val swipeMinDx: Float = 0.15f,
    private val swipeCooldownMs: Long = 850L,
    private val minTwoHandSpan: Float = 0.12f,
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
    private val filterZoomCx = OneEuroFilter(minCutoff = 0.45f, beta = 0.025f)
    private val filterZoomCy = OneEuroFilter(minCutoff = 0.45f, beta = 0.025f)

    private var mode: GestureMode = GestureMode.IDLE
    private var armStartMs: Long = 0L
    private var zoomArmStartMs: Long = 0L
    private var fistArmStartMs: Long = 0L
    private var lastFistTriggerMs: Long = 0L
    private var lastSwipeTriggerMs: Long = 0L

    private val swipeHistory = ArrayDeque<PalmSample>()

    private var hasPrimaryLock = false
    private var lockedRawX = 0.5f
    private var lockedRawY = 0.5f
    private var consecutiveJumpCount = 0
    private var smoothPinch0: Float? = null

    private var panHandStartX = 0.5f
    private var panHandStartY = 0.5f
    private var panScreenStartX = 0.5f
    private var panScreenStartY = 0.5f
    private var lastPanOutX = 0.5f
    private var lastPanOutY = 0.5f

    // Two-hand zoom + parallel pan state
    private var zoomStartSpan = 0.25f
    private var zoomStartCx = 0.5f
    private var zoomStartCy = 0.5f
    private var lastZoomHalfDist = 0.16f
    private var lastZoomCx = 0.5f
    private var lastZoomCy = 0.5f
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
        return hands.minByOrNull { hypot(it.cursorX - lockedRawX, it.cursorY - lockedRawY) } ?: hands[0]
    }

    private fun detectPalmSwipe(x: Float, y: Float, tsMs: Long): GestureEvent {
        if (tsMs - lastSwipeTriggerMs < swipeCooldownMs) {
            swipeHistory.clear()
            return GestureEvent.NONE
        }
        swipeHistory.addLast(PalmSample(x, y, tsMs))
        while (swipeHistory.isNotEmpty() && tsMs - swipeHistory.first.tsMs > swipeWindowMs) {
            swipeHistory.removeFirst()
        }
        if (swipeHistory.size < 3) return GestureEvent.NONE

        val oldest = swipeHistory.first
        val dx = x - oldest.x
        val dy = y - oldest.y
        val ev = when {
            abs(dx) >= swipeMinDx && abs(dx) > abs(dy) * 1.4f -> {
                if (dx < 0f) GestureEvent.SWIPE_LEFT_PREV_PAGE else GestureEvent.SWIPE_RIGHT_NEXT_PAGE
            }
            abs(dy) >= swipeMinDx && abs(dy) > abs(dx) * 1.4f -> {
                if (dy < 0f) GestureEvent.SWIPE_UP else GestureEvent.SWIPE_DOWN
            }
            else -> GestureEvent.NONE
        }
        if (ev != GestureEvent.NONE) {
            swipeHistory.clear()
            lastSwipeTriggerMs = tsMs
            Log.i(TAG, "[EVENT] $ev (dx=${"%.3f".format(dx)}, dy=${"%.3f".format(dy)}, dt=${tsMs - oldest.tsMs}ms)")
        }
        return ev
    }

    fun process(hands: List<HandObservation>, timestampMs: Long): TouchCommand {
        if (hands.isEmpty()) {
            if (mode != GestureMode.IDLE) {
                Log.i(TAG, "[STATE] $mode -> IDLE (no hands detected)")
            }
            reset()
            return TouchCommand(GestureMode.IDLE, 0)
        }

        // 1. Two-hand pinch-to-zoom + parallel two-finger pan
        if (hands.size >= 2) {
            val h0 = hands[0]
            val h1 = hands[1]
            val rawSpan = hypot(h0.cursorX - h1.cursorX, h0.cursorY - h1.cursorY)
            val threshold = if (mode == GestureMode.ZOOMING) pinchReleaseThreshold else pinchEngageThreshold

            if (rawSpan >= minTwoHandSpan && h0.pinchRatio < threshold && h1.pinchRatio < threshold) {
                swipeHistory.clear()
                val prevSpan = lastRawSpan
                if (prevSpan != null && abs(rawSpan - prevSpan) > maxJumpPerFrame) {
                    Log.w(TAG, "[OUTLIER] Ignored zoom span jump: ${"%.3f".format(prevSpan)} -> ${"%.3f".format(rawSpan)}")
                    return if (mode == GestureMode.ZOOMING) {
                        buildTwoFingerCommand(lastZoomCx, lastZoomCy, lastZoomHalfDist)
                    } else {
                        TouchCommand(GestureMode.ZOOM_ARMING, 0)
                    }
                }
                lastRawSpan = rawSpan

                val rawCx = (h0.cursorX + h1.cursorX) * 0.5f
                val rawCy = (h0.cursorY + h1.cursorY) * 0.5f
                val smoothSpan = filterSpan.filter(rawSpan, timestampMs)
                val smoothCx = filterZoomCx.filter(rawCx, timestampMs)
                val smoothCy = filterZoomCy.filter(rawCy, timestampMs)

                if (mode != GestureMode.ZOOMING) {
                    if (mode != GestureMode.ZOOM_ARMING) {
                        zoomArmStartMs = timestampMs
                        setMode(GestureMode.ZOOM_ARMING, "span=${"%.3f".format(rawSpan)} p0=${"%.2f".format(h0.pinchRatio)} p1=${"%.2f".format(h1.pinchRatio)}")
                        return TouchCommand(GestureMode.ZOOM_ARMING, 0)
                    }
                    if (timestampMs - zoomArmStartMs < zoomHoldMs) {
                        return TouchCommand(GestureMode.ZOOM_ARMING, 0)
                    }
                    zoomStartSpan = smoothSpan
                    zoomStartCx = smoothCx
                    zoomStartCy = smoothCy
                    lastZoomHalfDist = 0.16f
                    lastZoomCx = 0.5f
                    lastZoomCy = 0.5f
                    setMode(GestureMode.ZOOMING, "confirmed ${timestampMs - zoomArmStartMs}ms startSpan=${"%.3f".format(zoomStartSpan)}")
                }

                // Update both scale (span) AND parallel translation (midpoint delta)
                val scale = (smoothSpan / zoomStartSpan).coerceIn(0.30f, 3.0f)
                val targetHalfDist = (0.16f * scale * zoomGain).coerceIn(0.05f, 0.42f)
                if (abs(targetHalfDist - lastZoomHalfDist) >= zoomDeadzone) {
                    lastZoomHalfDist = targetHalfDist
                }

                val candCx = (0.5f + (smoothCx - zoomStartCx) * panGain).coerceIn(0.08f, 0.92f)
                val candCy = (0.5f + (smoothCy - zoomStartCy) * panGain).coerceIn(0.08f, 0.92f)
                if (hypot(candCx - lastZoomCx, candCy - lastZoomCy) >= panDeadzone) {
                    lastZoomCx = candCx
                    lastZoomCy = candCy
                }

                return buildTwoFingerCommand(lastZoomCx, lastZoomCy, lastZoomHalfDist)
            }
        }
        lastRawSpan = null

        // 2. Single-hand tracking with primary hand lock & mode-aware outlier rejection
        val primary = selectPrimaryHand(hands)
        val jumpLimit = if (mode == GestureMode.PANNING) maxJumpPerFrame else 0.38f
        if (hasPrimaryLock) {
            val jump = hypot(primary.cursorX - lockedRawX, primary.cursorY - lockedRawY)
            if (jump > jumpLimit) {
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

        // 3. Five-finger closed fist -> broadcast ZOOM_MIN (takes priority over single-hand pinch pan)
        if (primary.isFist) {
            swipeHistory.clear()
            if (mode != GestureMode.FIST_ARMING) {
                fistArmStartMs = timestampMs
                setMode(GestureMode.FIST_ARMING, "5-finger fist detected")
                return TouchCommand(GestureMode.FIST_ARMING, 0, x0 = sx, y0 = sy)
            }
            if (timestampMs - fistArmStartMs >= fistHoldMs && timestampMs - lastFistTriggerMs >= fistCooldownMs) {
                lastFistTriggerMs = timestampMs
                Log.i(TAG, "[EVENT] FIST_ZOOM_MIN confirmed after ${timestampMs - fistArmStartMs}ms")
                return TouchCommand(
                    mode = GestureMode.FIST_ARMING,
                    pointerCount = 0,
                    x0 = sx,
                    y0 = sy,
                    event = GestureEvent.FIST_ZOOM_MIN
                )
            }
            return TouchCommand(GestureMode.FIST_ARMING, 0, x0 = sx, y0 = sy)
        }

        // 4. Open/unpinched palm 4-way fast swipe (uses raw palm coords so 1-euro lag never dampens fast swipes)
        val unpinched = primary.isOpenPalm || primary.pinchRatio >= pinchReleaseThreshold
        if (unpinched && mode != GestureMode.PANNING && mode != GestureMode.PAN_ARMING) {
            setMode(GestureMode.HOVER, "open/unpinched palm")
            lastPanOutX = sx
            lastPanOutY = sy
            val swipeEvent = detectPalmSwipe(primary.cursorX, primary.cursorY, timestampMs)
            return TouchCommand(GestureMode.HOVER, 0, x0 = sx, y0 = sy, event = swipeEvent)
        }
        if (mode == GestureMode.PANNING || mode == GestureMode.PAN_ARMING) {
            swipeHistory.clear()
        }

        // 5. Single-hand thumb+index pinch pan (only when NOT a 5-finger fist)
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

    private fun buildTwoFingerCommand(cx: Float, cy: Float, halfDist: Float): TouchCommand {
        val x0 = (cx - halfDist).coerceIn(0.03f, 0.94f)
        val x1 = (cx + halfDist).coerceIn(0.06f, 0.97f)
        val y = cy.coerceIn(0.03f, 0.97f)
        return TouchCommand(
            mode = GestureMode.ZOOMING,
            pointerCount = 2,
            x0 = x0,
            y0 = y,
            x1 = x1,
            y1 = y
        )
    }

    fun reset() {
        mode = GestureMode.IDLE
        hasPrimaryLock = false
        consecutiveJumpCount = 0
        smoothPinch0 = null
        lastRawSpan = null
        swipeHistory.clear()
        filterX0.reset()
        filterY0.reset()
        filterSpan.reset()
        filterZoomCx.reset()
        filterZoomCy.reset()
    }
}
