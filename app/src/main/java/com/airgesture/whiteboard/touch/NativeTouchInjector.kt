package com.airgesture.whiteboard.touch

import android.util.Log
import java.io.File

class NativeTouchInjector {

    companion object {
        private const val TAG = "NativeTouchInjector"

        init {
            System.loadLibrary("uinput_touch")
        }

        fun ensureUinputPermission(): Boolean {
            val uinput = File("/dev/uinput")
            if (uinput.canWrite()) return true
            return try {
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "chmod 666 /dev/uinput"))
                proc.waitFor() == 0 && uinput.canWrite()
            } catch (e: Exception) {
                Log.w(TAG, "Root permission grant failed: ${e.message}")
                false
            }
        }
    }

    private var initialized = false

    fun start(): Boolean {
        if (initialized) return true
        ensureUinputPermission()
        initialized = nativeInit()
        return initialized
    }

    fun sendSingleTouch(down: Boolean, normX: Float, normY: Float) {
        if (initialized) nativeUpdateSingleTouch(down, normX, normY)
    }

    fun sendTwoFingerTouch(down: Boolean, x0: Float, y0: Float, x1: Float, y1: Float) {
        if (initialized) nativeUpdateTwoFingerTouch(down, x0, y0, x1, y1)
    }

    fun releaseAll() {
        if (initialized) nativeReleaseAll()
    }

    fun stop() {
        if (initialized) {
            nativeDestroy()
            initialized = false
        }
    }

    private external fun nativeInit(): Boolean
    private external fun nativeUpdateSingleTouch(down: Boolean, normX: Float, normY: Float)
    private external fun nativeUpdateTwoFingerTouch(
        down: Boolean, x0: Float, y0: Float, x1: Float, y1: Float
    )
    private external fun nativeReleaseAll()
    private external fun nativeDestroy()
}
