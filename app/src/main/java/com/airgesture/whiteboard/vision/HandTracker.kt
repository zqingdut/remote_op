package com.airgesture.whiteboard.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.airgesture.whiteboard.gesture.HandObservation
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class HandTracker(
    context: Context,
    private val onHandsDetected: (List<HandObservation>, Long, Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "AirGesture_Vision"
        private const val HAND_MODEL_ASSET = "hand_landmarker.task"
        private const val POSE_MODEL_ASSET = "pose_landmarker_lite.task"
        private const val LOWERED_HAND_Y_CUTOFF = 0.86f
        private const val DUPLICATE_HAND_MIN_DIST = 0.10f
        private const val SPEAKER_LOCK_TIMEOUT_MS = 1600L
    }

    @Volatile
    var mirrorHorizontal: Boolean = true

    private var handLandmarker: HandLandmarker? = null
    private var poseLandmarker: PoseLandmarker? = null
    private var lastLogMs: Long = 0L
    private var frameCounter: Int = 0

    // Active speaker ROI lock state (normalized 0..1 in full frame)
    private var lockedShoulderX: Float = 0.5f
    private var lockedShoulderY: Float = 0.5f
    private var lockedRoi: RectF? = null
    private var lastSpeakerSeenMs: Long = 0L

    // Snapshot of the ROI used for the in-flight async hand frame
    @Volatile
    private var pendingRoi: RectF = RectF(0f, 0f, 1f, 1f)

    @Volatile
    private var speakerLockedFlag: Boolean = false

    init {
        setupHandLandmarker(context)
        setupPoseLandmarker(context)
    }

    private fun setupHandLandmarker(context: Context) {
        try {
            val baseOptions = BaseOptions.builder()
                .setDelegate(Delegate.GPU)
                .setModelAssetPath(HAND_MODEL_ASSET)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.60f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener { result, _ -> handleHandResult(result) }
                .setErrorListener { e ->
                    Log.e(TAG, "MediaPipe Hand error: ${e.message}", e)
                    onError(e.message ?: "MediaPipe Hand error")
                }
                .build()

            handLandmarker = HandLandmarker.createFromOptions(context, options)
            Log.i(TAG, "[INIT] HandLandmarker initialized (GPU)")
        } catch (e: Exception) {
            Log.w(TAG, "[INIT] Hand GPU failed, fallback CPU: ${e.message}")
            try {
                val cpuOptions = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder()
                            .setDelegate(Delegate.CPU)
                            .setModelAssetPath(HAND_MODEL_ASSET)
                            .build()
                    )
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.55f)
                    .setMinHandPresenceConfidence(0.60f)
                    .setMinTrackingConfidence(0.55f)
                    .setResultListener { result, _ -> handleHandResult(result) }
                    .setErrorListener { err ->
                        Log.e(TAG, "MediaPipe Hand CPU error: ${err.message}", err)
                        onError(err.message ?: "MediaPipe Hand error")
                    }
                    .build()
                handLandmarker = HandLandmarker.createFromOptions(context, cpuOptions)
                Log.i(TAG, "[INIT] HandLandmarker initialized (CPU)")
            } catch (ex: Exception) {
                Log.e(TAG, "[INIT] HandLandmarker failed: ${ex.message}", ex)
                onError("Missing assets/$HAND_MODEL_ASSET: ${ex.message}")
            }
        }
    }

    private fun setupPoseLandmarker(context: Context) {
        try {
            val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setDelegate(Delegate.CPU)
                        .setModelAssetPath(POSE_MODEL_ASSET)
                        .build()
                )
                .setRunningMode(RunningMode.IMAGE)
                .setNumPoses(5)
                .setMinPoseDetectionConfidence(0.50f)
                .setMinPosePresenceConfidence(0.50f)
                .build()
            poseLandmarker = PoseLandmarker.createFromOptions(context, options)
            Log.i(TAG, "[INIT] PoseLandmarker initialized for multi-person speaker ROI locking")
        } catch (e: Exception) {
            Log.w(TAG, "[INIT] PoseLandmarker unavailable, using full-frame fallback: ${e.message}")
            poseLandmarker = null
        }
    }

    private fun updateSpeakerRoi(oriented: Bitmap, nowMs: Long) {
        val pose = poseLandmarker ?: return
        try {
            val mpImage = BitmapImageBuilder(oriented).build()
            val result = pose.detect(mpImage)
            val poses = result.landmarks()
            if (poses.isEmpty()) {
                if (nowMs - lastSpeakerSeenMs > SPEAKER_LOCK_TIMEOUT_MS) {
                    if (lockedRoi != null) Log.i(TAG, "[SPEAKER] Lock released (no person in frame)")
                    lockedRoi = null
                    speakerLockedFlag = false
                }
                return
            }

            data class PersonCand(
                val cx: Float,
                val cy: Float,
                val shoulderW: Float,
                val hasRaisedHand: Boolean,
                val roi: RectF
            )

            val cands = poses.mapNotNull { lm ->
                if (lm.size < 25) return@mapNotNull null
                val lSh = lm[11]; val rSh = lm[12]
                val lWr = lm[15]; val rWr = lm[16]
                val lHip = lm[23]; val rHip = lm[24]

                val cx = (lSh.x() + rSh.x()) * 0.5f
                val cy = (lSh.y() + rSh.y()) * 0.5f
                val hipY = (lHip.y() + rHip.y()) * 0.5f
                val sw = hypot(lSh.x() - rSh.x(), lSh.y() - rSh.y()).coerceAtLeast(0.08f)

                val raised = (lWr.y() < hipY - 0.03f) || (rWr.y() < hipY - 0.03f)

                // Build generous upper-body + arm-reach ROI around the speaker
                val halfW = (sw * 1.95f).coerceIn(0.22f, 0.50f)
                val topY = min(cy - sw * 1.1f, min(lWr.y(), rWr.y()) - 0.12f)
                val botY = max(hipY + sw * 0.35f, max(lWr.y(), rWr.y()) + 0.10f)
                val left = (cx - halfW).coerceIn(0f, 0.75f)
                val right = (cx + halfW).coerceIn(left + 0.25f, 1f)
                val top = topY.coerceIn(0f, 0.65f)
                val bottom = botY.coerceIn(top + 0.30f, 1f)

                PersonCand(cx, cy, sw, raised, RectF(left, top, right, bottom))
            }

            if (cands.isEmpty()) return

            val chosen = if (lockedRoi != null && nowMs - lastSpeakerSeenMs <= SPEAKER_LOCK_TIMEOUT_MS) {
                // Keep tracking the currently locked speaker by nearest shoulder center
                val nearest = cands.minByOrNull { hypot(it.cx - lockedShoulderX, it.cy - lockedShoulderY) }
                if (nearest != null && hypot(nearest.cx - lockedShoulderX, nearest.cy - lockedShoulderY) < 0.25f) {
                    nearest
                } else {
                    // Speaker walked away -> prefer someone raising a hand, else largest/most central
                    cands.filter { it.hasRaisedHand }.maxByOrNull { it.shoulderW }
                        ?: cands.maxByOrNull { it.shoulderW * (1.2f - abs(it.cx - 0.5f)) }
                }
            } else {
                // Initial lock: prefer active speaker with a raised hand, else largest/most central
                cands.filter { it.hasRaisedHand }.maxByOrNull { it.shoulderW }
                    ?: cands.maxByOrNull { it.shoulderW * (1.2f - abs(it.cx - 0.5f)) }
            } ?: return

            lockedShoulderX = chosen.cx
            lockedShoulderY = chosen.cy
            // Smooth ROI box to avoid jittering crop edges
            val prev = lockedRoi
            lockedRoi = if (prev == null) {
                Log.i(TAG, "[SPEAKER] Locked speaker (total=${cands.size}, raised=${chosen.hasRaisedHand}, roi=${chosen.roi})")
                chosen.roi
            } else {
                val a = 0.25f
                RectF(
                    prev.left + (chosen.roi.left - prev.left) * a,
                    prev.top + (chosen.roi.top - prev.top) * a,
                    prev.right + (chosen.roi.right - prev.right) * a,
                    prev.bottom + (chosen.roi.bottom - prev.bottom) * a
                )
            }
            lastSpeakerSeenMs = nowMs
            speakerLockedFlag = true
        } catch (e: Exception) {
            Log.w(TAG, "[SPEAKER] Pose detect error: ${e.message}")
        }
    }

    fun analyzeFrame(imageProxy: ImageProxy) {
        val landmarker = handLandmarker ?: run {
            imageProxy.close()
            return
        }
        try {
            val now = SystemClock.uptimeMillis()
            val bitmap = imageProxy.toBitmap()
            val matrix = Matrix().apply {
                postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
                if (mirrorHorizontal) {
                    postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
                }
            }
            val oriented = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false
            )

            // Update speaker lock every 3rd frame (~10Hz) to keep latency ultra-low
            if (frameCounter % 3 == 0) {
                updateSpeakerRoi(oriented, now)
            }

            val roi = lockedRoi
            val handInputBitmap: Bitmap
            if (roi != null) {
                val x = (roi.left * oriented.width).toInt().coerceIn(0, oriented.width - 2)
                val y = (roi.top * oriented.height).toInt().coerceIn(0, oriented.height - 2)
                val w = ((roi.right - roi.left) * oriented.width).toInt().coerceIn(2, oriented.width - x)
                val h = ((roi.bottom - roi.top) * oriented.height).toInt().coerceIn(2, oriented.height - y)
                pendingRoi = RectF(
                    x.toFloat() / oriented.width,
                    y.toFloat() / oriented.height,
                    (x + w).toFloat() / oriented.width,
                    (y + h).toFloat() / oriented.height
                )
                handInputBitmap = Bitmap.createBitmap(oriented, x, y, w, h)
            } else {
                pendingRoi = RectF(0f, 0f, 1f, 1f)
                handInputBitmap = oriented
            }

            val mpImage = BitmapImageBuilder(handInputBitmap).build()
            landmarker.detectAsync(mpImage, now)
        } catch (e: Exception) {
            Log.e(TAG, "Frame analysis error", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun handleHandResult(result: HandLandmarkerResult) {
        val now = SystemClock.uptimeMillis()
        frameCounter++
        val handednessList = result.handednesses()
        val roi = pendingRoi
        val roiW = (roi.right - roi.left).coerceAtLeast(0.01f)
        val roiH = (roi.bottom - roi.top).coerceAtLeast(0.01f)

        val rawObs = result.landmarks().mapIndexedNotNull { idx, lm ->
            if (lm.size < 21) return@mapIndexedNotNull null

            // Remap ROI normalized coordinates back to full-frame [0..1]
            fun gx(i: Int) = roi.left + lm[i].x() * roiW
            fun gy(i: Int) = roi.top + lm[i].y() * roiH

            val wx = gx(0); val wy = gy(0)
            val palmX = (wx + gx(5) + gx(17)) / 3.0f
            val palmY = (wy + gy(5) + gy(17)) / 3.0f

            if (palmY > LOWERED_HAND_Y_CUTOFF) return@mapIndexedNotNull null

            val palmSize = hypot(gx(9) - wx, gy(9) - wy).coerceAtLeast(1e-3f)
            val pinchDist = hypot(gx(4) - gx(8), gy(4) - gy(8))

            val indexExt = hypot(gx(8) - wx, gy(8) - wy) / palmSize
            val middleExt = hypot(gx(12) - wx, gy(12) - wy) / palmSize
            val ringExt = hypot(gx(16) - wx, gy(16) - wy) / palmSize
            val pinkyExt = hypot(gx(20) - wx, gy(20) - wy) / palmSize
            val thumbToMid = hypot(gx(4) - gx(9), gy(4) - gy(9)) / palmSize

            val extendedCount = listOf(indexExt, middleExt, ringExt, pinkyExt).count { it >= 1.45f }
            val curledCount = listOf(indexExt, middleExt, ringExt, pinkyExt).count { it <= 1.18f }

            val isOpenPalm = extendedCount >= 3
            val isFist = (curledCount == 4 && thumbToMid <= 0.95f)
            val label = handednessList.getOrNull(idx)?.firstOrNull()?.categoryName() ?: "Unknown"

            HandObservation(
                cursorX = palmX,
                cursorY = palmY,
                palmSize = palmSize,
                pinchRatio = pinchDist / palmSize,
                isOpenPalm = isOpenPalm,
                isFist = isFist,
                handedness = label
            )
        }

        val observations = mutableListOf<HandObservation>()
        for (cand in rawObs) {
            val isDuplicate = observations.any { existing ->
                hypot(cand.cursorX - existing.cursorX, cand.cursorY - existing.cursorY) < DUPLICATE_HAND_MIN_DIST
            }
            if (!isDuplicate) observations.add(cand)
        }

        if (now - lastLogMs >= 500L) {
            val summary = observations.mapIndexed { idx, h ->
                val tag = when {
                    h.isFist -> "FIST"
                    h.isOpenPalm -> "PALM"
                    else -> "OTHER"
                }
                "H$idx[${h.handedness}/$tag](palm=${"%.2f".format(h.cursorX)},${"%.2f".format(h.cursorY)},sz=${"%.3f".format(h.palmSize)},p=${"%.2f".format(h.pinchRatio)})"
            }.joinToString(" ")
            Log.d(TAG, "[HANDS] speakerLock=$speakerLockedFlag count=${observations.size} $summary")
            lastLogMs = now
        }

        onHandsDetected(observations, now, speakerLockedFlag)
    }

    fun close() {
        handLandmarker?.close()
        handLandmarker = null
        poseLandmarker?.close()
        poseLandmarker = null
    }
}
