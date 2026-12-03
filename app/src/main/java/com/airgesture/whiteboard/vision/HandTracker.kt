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
        private const val TAG = "HandTracker"
        private const val MODEL_ASSET = "hand_landmarker.task"
    }

    @Volatile
    var mirrorHorizontal: Boolean = true

    private var handLandmarker: HandLandmarker? = null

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
                .setMinHandDetectionConfidence(0.45f)
                .setMinHandPresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { e -> onError(e.message ?: "MediaPipe error") }
                .build()

            handLandmarker = HandLandmarker.createFromOptions(context, options)
        } catch (e: Exception) {
            Log.w(TAG, "GPU delegate failed, falling back to CPU: ${e.message}")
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
                    .setResultListener { result, _ -> handleResult(result) }
                    .setErrorListener { err -> onError(err.message ?: "MediaPipe error") }
                    .build()
                handLandmarker = HandLandmarker.createFromOptions(context, cpuOptions)
            } catch (ex: Exception) {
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
        val observations = result.landmarks().mapNotNull { lm ->
            if (lm.size < 10) return@mapNotNull null
            val wrist = lm[0]
            val thumbTip = lm[4]
            val indexTip = lm[8]
            val middleMcp = lm[9]

            val palmSize = hypot(middleMcp.x() - wrist.x(), middleMcp.y() - wrist.y())
                .coerceAtLeast(1e-3f)
            val pinchDist = hypot(thumbTip.x() - indexTip.x(), thumbTip.y() - indexTip.y())

            HandObservation(
                cursorX = (thumbTip.x() + indexTip.x()) * 0.5f,
                cursorY = (thumbTip.y() + indexTip.y()) * 0.5f,
                pinchRatio = pinchDist / palmSize
            )
        }
        onHandsDetected(observations, SystemClock.uptimeMillis())
    }

    fun close() {
        handLandmarker?.close()
        handLandmarker = null
    }
}
