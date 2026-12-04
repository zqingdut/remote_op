package com.airgesture.whiteboard.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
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
import kotlin.math.hypot

class HandTracker(
    context: Context,
    private val onHandsDetected: (List<HandObservation>, Long) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "AirGesture_Vision"
        private const val MODEL_ASSET = "hand_landmarker.task"
        private const val LOWERED_HAND_Y_CUTOFF = 0.86f
        private const val DUPLICATE_HAND_MIN_DIST = 0.10f
    }

    @Volatile
    var mirrorHorizontal: Boolean = true

    private var handLandmarker: HandLandmarker? = null
    private var lastLogMs: Long = 0L
    private var frameCounter: Int = 0

    init {
        setupLandmarker(context)
    }

    private fun setupLandmarker(context: Context) {
        try {
            val baseOptions = BaseOptions.builder()
                .setDelegate(Delegate.GPU)
                .setModelAssetPath(MODEL_ASSET)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.60f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { e ->
                    Log.e(TAG, "MediaPipe runtime error: ${e.message}", e)
                    onError(e.message ?: "MediaPipe error")
                }
                .build()

            handLandmarker = HandLandmarker.createFromOptions(context, options)
            Log.i(TAG, "[INIT] HandLandmarker initialized with GPU delegate")
        } catch (e: Exception) {
            Log.w(TAG, "[INIT] GPU delegate failed, falling back to CPU: ${e.message}")
            try {
                val cpuOptions = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder()
                            .setDelegate(Delegate.CPU)
                            .setModelAssetPath(MODEL_ASSET)
                            .build()
                    )
                    .setRunningMode(RunningMode.LIVE_STREAM)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.55f)
                    .setMinHandPresenceConfidence(0.60f)
                    .setMinTrackingConfidence(0.55f)
                    .setResultListener { result, _ -> handleResult(result) }
                    .setErrorListener { err ->
                        Log.e(TAG, "MediaPipe CPU error: ${err.message}", err)
                        onError(err.message ?: "MediaPipe error")
                    }
                    .build()
                handLandmarker = HandLandmarker.createFromOptions(context, cpuOptions)
                Log.i(TAG, "[INIT] HandLandmarker initialized with CPU delegate")
            } catch (ex: Exception) {
                Log.e(TAG, "[INIT] HandLandmarker failed: ${ex.message}", ex)
                onError("Missing assets/$MODEL_ASSET: ${ex.message}")
            }
        }
    }

    fun analyzeFrame(imageProxy: ImageProxy) {
        val landmarker = handLandmarker ?: run {
            imageProxy.close()
            return
        }
        try {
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
            val mpImage = BitmapImageBuilder(oriented).build()
            landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
        } catch (e: Exception) {
            Log.e(TAG, "Frame analysis error", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val now = SystemClock.uptimeMillis()
        frameCounter++
        val handednessList = result.handednesses()

        val rawObs = result.landmarks().mapIndexedNotNull { idx, lm ->
            if (lm.size < 21) return@mapIndexedNotNull null
            val wrist = lm[0]
            val thumbTip = lm[4]
            val indexMcp = lm[5]
            val indexTip = lm[8]
            val middleMcp = lm[9]
            val middleTip = lm[12]
            val ringTip = lm[16]
            val pinkyMcp = lm[17]
            val pinkyTip = lm[20]

            val palmX = (wrist.x() + indexMcp.x() + pinkyMcp.x()) / 3.0f
            val palmY = (wrist.y() + indexMcp.y() + pinkyMcp.y()) / 3.0f

            // Ignore hands lowered near the bottom edge of the camera frame
            if (palmY > LOWERED_HAND_Y_CUTOFF) return@mapIndexedNotNull null

            val palmSize = hypot(middleMcp.x() - wrist.x(), middleMcp.y() - wrist.y())
                .coerceAtLeast(1e-3f)
            val pinchDist = hypot(thumbTip.x() - indexTip.x(), thumbTip.y() - indexTip.y())

            // Distance-invariant finger extension ratios (tip-to-wrist / palmSize)
            val indexExt = hypot(indexTip.x() - wrist.x(), indexTip.y() - wrist.y()) / palmSize
            val middleExt = hypot(middleTip.x() - wrist.x(), middleTip.y() - wrist.y()) / palmSize
            val ringExt = hypot(ringTip.x() - wrist.x(), ringTip.y() - wrist.y()) / palmSize
            val pinkyExt = hypot(pinkyTip.x() - wrist.x(), pinkyTip.y() - wrist.y()) / palmSize
            val thumbToMid = hypot(thumbTip.x() - middleMcp.x(), thumbTip.y() - middleMcp.y()) / palmSize

            val extendedCount = listOf(indexExt, middleExt, ringExt, pinkyExt).count { it >= 1.45f }
            val curledCount = listOf(indexExt, middleExt, ringExt, pinkyExt).count { it <= 1.18f }

            val isOpenPalm = extendedCount >= 3
            val isFist = (curledCount == 4 && thumbToMid <= 0.95f)

            val label = handednessList.getOrNull(idx)?.firstOrNull()?.categoryName() ?: "Unknown"

            HandObservation(
                cursorX = palmX,
                cursorY = palmY,
                pinchRatio = pinchDist / palmSize,
                isOpenPalm = isOpenPalm,
                isFist = isFist,
                handedness = label
            )
        }

        // Deduplicate phantom overlapping hands detected on the same physical hand
        val observations = mutableListOf<HandObservation>()
        for (cand in rawObs) {
            val isDuplicate = observations.any { existing ->
                hypot(cand.cursorX - existing.cursorX, cand.cursorY - existing.cursorY) < DUPLICATE_HAND_MIN_DIST
            }
            if (!isDuplicate) {
                observations.add(cand)
            }
        }

        if (now - lastLogMs >= 500L) {
            val summary = observations.mapIndexed { idx, h ->
                val tag = when {
                    h.isFist -> "FIST"
                    h.isOpenPalm -> "PALM"
                    else -> "OTHER"
                }
                "H$idx[${h.handedness}/$tag](palm=${"%.2f".format(h.cursorX)},${"%.2f".format(h.cursorY)},pinch=${"%.2f".format(h.pinchRatio)})"
            }.joinToString(" ")
            Log.d(TAG, "[HANDS] count=${observations.size} frames=$frameCounter $summary")
            lastLogMs = now
        }

        onHandsDetected(observations, now)
    }

    fun close() {
        handLandmarker?.close()
        handLandmarker = null
    }
}
