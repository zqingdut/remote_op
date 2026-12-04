package com.airgesture.whiteboard.gesture

import android.util.Log
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.hypot

data class HandObservation(
    val cursorX: Float,       // Full-frame palm centroid X (0..1)
    val cursorY: Float,       // Full-frame palm centroid Y (0..1)
    val palmSize: Float = 0.08f, // Normalized palm length (#0 -> #9) for distance-invariant swipe
    val pinchRatio: Float,    // Distance-invariant thumb-index ratio
    val isOpenPalm: Boolean = false,
    val isFist: Boolean = false,
    val handedness: String = "Unknown"
)

enum class GestureMode {
    IDLE, HOVER, ZOOM_ARMING, ZOOMING, FIST_ARMING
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

private data class PalmSample(val x: Float, val y: Float, val palmSize: Float, val tsMs: Long)

/**
 * Orthogonal Far-Field Gesture State Machine:
 * - Single hand: ONLY Open-Palm 4-Way Swipe (distance-invariant, palm-scale normalized)
 *                and 5-Finger Closed Fist (ZOOM_MIN). Single-hand pinch-pan is removed to
 *                eliminate fist/pinch cross-talk.
 * - Two hands:   Strict Left+Right pairing for simultaneous 2-finger Zoom + Parallel Pan.
 * - Global 650ms refractory cooldown after any discrete event or zoom exit to stop event cross-talk.
 */
class GestureStateMachine(
    private val pinchEngageThreshold: Float = 0.42f,
    private val pinchReleaseThreshold: Float = 0.56f,
    private val zoomHoldMs: Long = 140L,
    private val fistHoldMs: Long = 280L,
    private val globalCooldownMs: Long = 650L,
    private val swipeWindowMs: Long = 550L,
    private val swipeMinPalmMultiples: Float = 1.75f, // ~18cm physical swipe regardless of 1m-4m distance!
    private val minTwoHandSpan: Float = 0.12f,
    private val panGain: Float = 1.15f,
    private val zoomGain: Float = 1.20f,
    private val panDeadzone: Float = 0.005f,
    private val zoomDeadzone: Float = 0.005f,
    private val maxJumpPerFrame: Float = 0.18f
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
    private var zoomArmStartMs: Long = 0L
    private var fistArmStartMs: Long = 0L
    private var globalCooldownUntilMs: Long = 0L

    private val swipeHistory = ArrayDeque<PalmSample>()

    private var hasPrimaryLock = false
    private var lockedRawX = 0.5f
    private var lockedRawY = 0.5f

    // Two-hand zoom + parallel pan state
    private var zoomStartSpan = 0.25f
    private var zoomStartCx = 0.5f
    private var zoomStartCy = 0.5f
    private var lastZoomHalfDist = 0.16f
    private var lastZoomCx = 0.5f
    private var lastZoomCy = 0.5f
    private var lastRawSpan: Float? = null

    private fun setMode(newMode: GestureMode, detail: String, nowMs: Long) {
        if (mode != newMode) {
            if (mode == GestureMode.ZOOMING && newMode != GestureMode.ZOOMING) {
                globalCooldownUntilMs = nowMs + globalCooldownMs
                Log.i(TAG, "[COOLDOWN] Zoom exited -> ${globalCooldownMs}ms global refractory lock")
            }
            Log.i(TAG, "[STATE] $mode -> $newMode ($detail)")
            mode = newMode
        }
    }

    private fun selectPrimaryHand(hands: List<HandObservation>): HandObservation {
        if (!hasPrimaryLock || hands.size == 1) return hands[0]
        return hands.minByOrNull { hypot(it.cursorX - lockedRawX, it.cursorY - lockedRawY) } ?: hands[0]
    }

    /**
     * Distance-invariant sub-window peak swipe detector:
     * Scans recent 100..550ms sub-intervals so pre-swipe hand lift and post-swipe deceleration
     * never spoil the swipe, and normalizes required displacement by palmSize (~1.75x palm length).
     */
    private fun detectPalmSwipe(x: Float, y: Float, palmSize: Float, tsMs: Long): GestureEvent {
        if (tsMs < globalCooldownUntilMs) {
            swipeHistory.clear()
            return GestureEvent.NONE
        }
        swipeHistory.addLast(PalmSample(x, y, palmSize, tsMs))
        while (swipeHistory.isNotEmpty() && tsMs - swipeHistory.first.tsMs > swipeWindowMs) {
            swipeHistory.removeFirst()
        }
        if (swipeHistory.size < 3) return GestureEvent.NONE

        // Evaluate every valid sub-window ending at the current frame (100ms .. 550ms)
        for (start in swipeHistory) {
            val dt = tsMs - start.tsMs
            if (dt < 90L) continue
            val avgPalm = ((start.palmSize + palmSize) * 0.5f).coerceIn(0.035f, 0.22f)
            val dynamicMinDist = (avgPalm * swipeMinPalmMultiples).coerceIn(0.08f, 0.26f)

            val dx = x - start.x
            val dy = y - start.y
            val ev = when {
                abs(dx) >= dynamicMinDist && abs(dx) > abs(dy) * 1.35f -> {
                    if (dx < 0f) GestureEvent.SWIPE_LEFT_PREV_PAGE else GestureEvent.SWIPE_RIGHT_NEXT_PAGE
                }
                abs(dy) >= dynamicMinDist && abs(dy) > abs(dx) * 1.35f -> {
                    if (dy < 0f) GestureEvent.SWIPE_UP else GestureEvent.SWIPE_DOWN
                }
                else -> GestureEvent.NONE
            }
            if (ev != GestureEvent.NONE) {
                swipeHistory.clear()
                globalCooldownUntilMs = tsMs + globalCooldownMs
                Log.i(
                    TAG,
                    "[EVENT] $ev (dx=${"%.3f".format(dx)}, dy=${"%.3f".format(dy)}, minDist=${"%.3f".format(dynamicMinDist)}, palm=${"%.3f".format(avgPalm)}, dt=${dt}ms)"
                )
                return ev
            }
        }
        return GestureEvent.NONE
    }

    private fun isValidLeftRightPair(h0: HandObservation, h1: HandObservation): Boolean {
        if (h0.handedness != "Unknown" && h1.handedness != "Unknown") {
            return h0.handedness != h1.handedness
        }
        return true
    }

    fun process(hands: List<HandObservation>, timestampMs: Long): TouchCommand {
        if (hands.isEmpty()) {
            if (mode != GestureMode.IDLE) {
                setMode(GestureMode.IDLE, "no hands detected", timestampMs)
            }
            reset()
            return TouchCommand(GestureMode.IDLE, 0)
        }

        // 1. Two-hand Zoom + Parallel Pan (requires distinct Left + Right pair & both pinched)
        if (hands.size >= 2 && timestampMs >= globalCooldownUntilMs) {
            val h0 = hands[0]
            val h1 = hands[1]
            val rawSpan = hypot(h0.cursorX - h1.cursorX, h0.cursorY - h1.cursorY)
            val threshold = if (mode == GestureMode.ZOOMING) pinchReleaseThreshold else pinchEngageThreshold

            if (isValidLeftRightPair(h0, h1) && rawSpan >= minTwoHandSpan &&
                h0.pinchRatio < threshold && h1.pinchRatio < threshold
            ) {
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
                        setMode(GestureMode.ZOOM_ARMING, "L+R span=${"%.3f".format(rawSpan)}", timestampMs)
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
                    setMode(GestureMode.ZOOMING, "confirmed L+R startSpan=${"%.3f".format(zoomStartSpan)}", timestampMs)
                }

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

        // 2. Single-hand orthogonal gestures: ONLY 5-finger Fist (ZOOM_MIN) OR Open-Palm 4-Way Swipe
        val primary = selectPrimaryHand(hands)
        hasPrimaryLock = true
        lockedRawX = primary.cursorX
        lockedRawY = primary.cursorY

        val sx = filterX0.filter(primary.cursorX, timestampMs).coerceIn(0.02f, 0.98f)
        val sy = filterY0.filter(primary.cursorY, timestampMs).coerceIn(0.02f, 0.98f)

        // 2A. 5-finger closed fist -> ZOOM_MIN broadcast
        if (primary.isFist) {
            swipeHistory.clear()
            if (timestampMs < globalCooldownUntilMs) {
                return TouchCommand(GestureMode.HOVER, 0, x0 = sx, y0 = sy)
            }
            if (mode != GestureMode.FIST_ARMING) {
                fistArmStartMs = timestampMs
                setMode(GestureMode.FIST_ARMING, "5-finger fist detected", timestampMs)
                return TouchCommand(GestureMode.FIST_ARMING, 0, x0 = sx, y0 = sy)
            }
            if (timestampMs - fistArmStartMs >= fistHoldMs) {
                globalCooldownUntilMs = timestampMs + 1400L
                Log.i(TAG, "[EVENT] FIST_ZOOM_MIN confirmed after ${timestampMs - fistArmStartMs}ms")
                setMode(GestureMode.HOVER, "fist fired -> cooldown", timestampMs)
                return TouchCommand(
                    mode = GestureMode.HOVER,
                    pointerCount = 0,
                    x0 = sx,
                    y0 = sy,
                    event = GestureEvent.FIST_ZOOM_MIN
                )
            }
            return TouchCommand(GestureMode.FIST_ARMING, 0, x0 = sx, y0 = sy)
        }

        // 2B. Open/unpinched palm -> HOVER + distance-invariant 4-way swipe
        setMode(GestureMode.HOVER, "single-hand hover/swipe ready", timestampMs)
        val swipeEvent = if (primary.isOpenPalm || primary.pinchRatio >= 0.45f) {
            detectPalmSwipe(primary.cursorX, primary.cursorY, primary.palmSize, timestampMs)
        } else {
            GestureEvent.NONE
        }
        return TouchCommand(GestureMode.HOVER, 0, x0 = sx, y0 = sy, event = swipeEvent)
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
        lastRawSpan = null
        swipeHistory.clear()
        filterX0.reset()
        filterY0.reset()
        filterSpan.reset()
        filterZoomCx.reset()
        filterZoomCy.reset()
    }
}
