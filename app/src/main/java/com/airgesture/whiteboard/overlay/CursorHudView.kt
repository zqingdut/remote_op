package com.airgesture.whiteboard.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.airgesture.whiteboard.gesture.GestureMode
import com.airgesture.whiteboard.gesture.TouchCommand

class CursorHudView(context: Context) : View(context) {

    private var command: TouchCommand = TouchCommand(GestureMode.IDLE, 0)

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 33, 150, 243)
        strokeWidth = 5f
    }

    fun updateCommand(cmd: TouchCommand) {
        command = cmd
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        when (command.mode) {
            GestureMode.IDLE -> return
            GestureMode.HOVER -> {
                ringPaint.color = Color.argb(200, 255, 255, 255)
                fillPaint.color = Color.argb(90, 33, 150, 243)
                val cx = command.x0 * width
                val cy = command.y0 * height
                canvas.drawCircle(cx, cy, 22f, fillPaint)
                canvas.drawCircle(cx, cy, 22f, ringPaint)
            }
            GestureMode.PAN_ARMING, GestureMode.ZOOM_ARMING -> {
                ringPaint.color = Color.argb(230, 255, 193, 7)
                val cx = command.x0 * width
                val cy = command.y0 * height
                canvas.drawCircle(cx, cy, 28f, ringPaint)
            }
            GestureMode.FIST_ARMING -> {
                ringPaint.color = Color.argb(240, 244, 67, 54)
                fillPaint.color = Color.argb(110, 244, 67, 54)
                val cx = command.x0 * width
                val cy = command.y0 * height
                canvas.drawCircle(cx, cy, 26f, fillPaint)
                canvas.drawCircle(cx, cy, 34f, ringPaint)
            }
            GestureMode.PANNING -> {
                ringPaint.color = Color.argb(240, 76, 175, 80)
                fillPaint.color = Color.argb(140, 76, 175, 80)
                val cx = command.x0 * width
                val cy = command.y0 * height
                canvas.drawCircle(cx, cy, 18f, fillPaint)
                canvas.drawCircle(cx, cy, 28f, ringPaint)
            }
            GestureMode.ZOOMING -> {
                val x0 = command.x0 * width
                val y0 = command.y0 * height
                val x1 = command.x1 * width
                val y1 = command.y1 * height
                canvas.drawLine(x0, y0, x1, y1, linePaint)
                ringPaint.color = Color.argb(240, 33, 150, 243)
                fillPaint.color = Color.argb(150, 33, 150, 243)
                canvas.drawCircle(x0, y0, 20f, fillPaint)
                canvas.drawCircle(x0, y0, 28f, ringPaint)
                canvas.drawCircle(x1, y1, 20f, fillPaint)
                canvas.drawCircle(x1, y1, 28f, ringPaint)
            }
        }
    }
}
