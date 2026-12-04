package com.airgesture.whiteboard.touch

import android.util.Log
import java.io.File

class NativeTouchInjector {

    companion object {
        private const val TAG = "AirGesture_Touch"

        init {
            System.loadLibrary("uinput_touch")
        }

        fun ensureUinputPermission(): Boolean {
            val uinput = File("/dev/uinput")
            Log.i(TAG, "[PERM] /dev/uinput exists=${uinput.exists()} canWrite=${uinput.canWrite()}")
            if (uinput.canWrite()) return true
            return try {
                val proc = Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "chmod 666 /dev/uinput && setenforce 0")
                )
                val code = proc.waitFor()
                val ok = uinput.canWrite()
                Log.i(TAG, "[PERM] su grant exitCode=$code canWriteAfter=$ok")
                ok
            } catch (e: Exception) {
                Log.w(TAG, "[PERM] Root permission grant failed: ${e.message}")
                false
            }
        }
    }

    var isReady: Boolean = false
        private set

    fun start(): Boolean {
        if (isReady) return true
        val permOk = ensureUinputPermission()
        isReady = nativeInit()
        Log.i(TAG, "[START] permOk=$permOk nativeInit=$isReady lastErrno=${getLastErrno()}")
        return isReady
    }

    fun sendSingleTouch(down: Boolean, normX: Float, normY: Float) {
        if (!isReady) return
        nativeUpdateSingleTouch(down, normX, normY)
    }

    fun sendTwoFingerTouch(down: Boolean, x0: Float, y0: Float, x1: Float, y1: Float) {
        if (!isReady) return
        nativeUpdateTwoFingerTouch(down, x0, y0, x1, y1)
    }

    fun performSwipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Int = 150) {
        if (!isReady) return
        nativeTriggerSwipe(startX, startY, endX, endY, durationMs)
    }

    fun releaseAll() {
        if (isReady) nativeReleaseAll()
    }

    fun getTxFrameCount(): Long = if (isReady) nativeGetTxFrameCount() else 0L

    fun getLastErrno(): Int = nativeGetLastErrno()

    fun stop() {
        if (isReady) {
            nativeDestroy()
            isReady = false
        }
    }

    private external fun nativeInit(): Boolean
    private external fun nativeUpdateSingleTouch(down: Boolean, normX: Float, normY: Float)
    private external fun nativeUpdateTwoFingerTouch(
        down: Boolean, x0: Float, y0: Float, x1: Float, y1: Float
    )
    private external fun nativeTriggerSwipe(
        startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Int
    )
    private external fun nativeReleaseAll()
    private external fun nativeGetTxFrameCount(): Long
    private external fun nativeGetLastErrno(): Int
    private external fun nativeDestroy()
}
