package com.airgesture.whiteboard.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.airgesture.whiteboard.R
import com.airgesture.whiteboard.gesture.GestureEvent
import com.airgesture.whiteboard.gesture.GestureMode
import com.airgesture.whiteboard.gesture.GestureStateMachine
import com.airgesture.whiteboard.gesture.TouchCommand
import com.airgesture.whiteboard.touch.NativeTouchInjector
import com.airgesture.whiteboard.vision.HandTracker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class FloatingGestureService : LifecycleService() {

    companion object {
        private const val TAG = "AirGesture_Service"
        private const val CHANNEL_ID = "air_gesture_overlay_channel"
        private const val NOTIF_ID = 1001

        // Targeted broadcast protocol for com.device.cp whiteboard app
        const val ACTION_GESTURE_COMMAND = "com.airgesture.whiteboard.ACTION_GESTURE_COMMAND"
        const val TARGET_WHITEBOARD_PACKAGE = "com.device.cp"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_TIMESTAMP = "timestamp"
        const val EXTRA_SOURCE = "source"

        const val CMD_PAGE_PREV = "PAGE_PREV"
        const val CMD_PAGE_NEXT = "PAGE_NEXT"
        const val CMD_ZOOM_MIN = "ZOOM_MIN"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var panelView: View
    private lateinit var hudView: CursorHudView
    private lateinit var hudParams: WindowManager.LayoutParams
    private lateinit var tvStatus: TextView
    private lateinit var tvDebug: TextView
    private lateinit var btnToggle: Button
    private lateinit var previewView: PreviewView

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val touchInjector = NativeTouchInjector()
    private val stateMachine = GestureStateMachine()
    private var handTracker: HandTracker? = null

    @Volatile
    private var injectionEnabled = true
    private var lastDispatchedPointerCount = 0
    private var hudAttached = false
    private var bannerText: String? = null
    private var bannerUntilMs: Long = 0L
    private var cachedIsWhiteboard: Boolean? = null
    private var lastFocusCheckMs: Long = 0L
    private var swipeHudSuppressUntilMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, createNotification())
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        setupHudOverlay()
        setupFloatingPanel()

        val uinputReady = touchInjector.start()
        Log.i(TAG, "[ON_CREATE] uinputReady=$uinputReady errno=${touchInjector.getLastErrno()}")
        tvStatus.text = if (uinputReady) "uinput 就绪 · 等待手势" else "uinput 失败(errno=${touchInjector.getLastErrno()})"
        tvDebug.text = if (uinputReady) "驱动: OK | tx: 0" else "驱动: 无权限(需Root/SELinux)"

        handTracker = HandTracker(
            context = this,
            onHandsDetected = { hands, ts ->
                if (!injectionEnabled) {
                    if (lastDispatchedPointerCount > 0) {
                        touchInjector.releaseAll()
                        lastDispatchedPointerCount = 0
                    }
                    setHudVisibleOnMain(false)
                    return@HandTracker
                }

                val cmd = stateMachine.process(hands, ts)

                // Handle discrete gesture broadcast events
                if (cmd.event != GestureEvent.NONE) {
                    handleGestureEvent(cmd.event)
                }

                // Detach full-screen HUD during active uinput touch injection or fling swipe
                val nowUptime = SystemClock.uptimeMillis()
                val showHud = (cmd.pointerCount == 0 && cmd.mode != GestureMode.IDLE && nowUptime >= swipeHudSuppressUntilMs)
                setHudVisibleOnMain(showHud)
                if (showHud) {
                    hudView.updateCommand(cmd)
                }

                dispatchToDriver(cmd)

                val p0 = hands.getOrNull(0)?.pinchRatio?.let { "%.2f".format(it) } ?: "-"
                val p1 = hands.getOrNull(1)?.pinchRatio?.let { "%.2f".format(it) } ?: "-"
                val drvText = if (touchInjector.isReady) "OK tx:${touchInjector.getTxFrameCount()}" else "ERR(${touchInjector.getLastErrno()})"
                val nowMs = SystemClock.uptimeMillis()

                panelView.post {
                    val activeBanner = bannerText
                    tvStatus.text = if (activeBanner != null && nowMs < bannerUntilMs) {
                        activeBanner
                    } else {
                        when (cmd.mode) {
                            GestureMode.IDLE -> "等待手势..."
                            GestureMode.HOVER -> "悬停 / 挥掌翻页就绪"
                            GestureMode.PAN_ARMING -> "单指捏合蓄力..."
                            GestureMode.PANNING -> "单指拖动中"
                            GestureMode.ZOOM_ARMING -> "双手捏合蓄力..."
                            GestureMode.ZOOMING -> "双指缩放/平移中"
                            GestureMode.FIST_ARMING -> "五指攥拳蓄力..."
                        }
                    }
                    tvDebug.text = "手:${hands.size} 捏:$p0/$p1 | $drvText"
                }
            },
            onError = { err ->
                Log.e(TAG, "[VISION_ERR] $err")
                panelView.post { tvStatus.text = err }
            }
        )

        startCamera()
    }

    private fun isWhiteboardInForeground(): Boolean? {
        val now = SystemClock.uptimeMillis()
        if (now - lastFocusCheckMs < 700L && cachedIsWhiteboard != null) return cachedIsWhiteboard
        lastFocusCheckMs = now
        val detected: Boolean? = try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp'")
            )
            val output = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code == 0 && output.isNotBlank()) output.contains(TARGET_WHITEBOARD_PACKAGE) else null
        } catch (e: Exception) {
            Log.w(TAG, "[FOCUS] dumpsys via su unavailable: ${e.message}")
            null
        }
        if (detected != cachedIsWhiteboard) {
            Log.i(TAG, "[FOCUS] foreground isWhiteboard=$detected")
        }
        cachedIsWhiteboard = detected
        return detected
    }

    private fun triggerNonWhiteboardSwipe(startX: Float, startY: Float, endX: Float, endY: Float, label: String) {
        swipeHudSuppressUntilMs = SystemClock.uptimeMillis() + 320L
        setHudVisibleOnMain(false)
        panelView.postDelayed({
            touchInjector.performSwipe(startX, startY, endX, endY, 150)
        }, 30L)
        bannerText = label
        bannerUntilMs = SystemClock.uptimeMillis() + 1200L
        Log.i(TAG, "[LAUNCHER_SWIPE] $label ($startX,$startY)->($endX,$endY)")
    }

    private fun sendWhiteboardBroadcast(commandValue: String, uiLabel: String) {
        val intent = Intent(ACTION_GESTURE_COMMAND).apply {
            setPackage(TARGET_WHITEBOARD_PACKAGE)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            putExtra(EXTRA_COMMAND, commandValue)
            putExtra(EXTRA_TIMESTAMP, System.currentTimeMillis())
            putExtra(EXTRA_SOURCE, packageName)
        }
        sendBroadcast(intent)
        bannerText = uiLabel
        bannerUntilMs = SystemClock.uptimeMillis() + 1200L
        Log.i(
            TAG,
            "[BROADCAST] action=$ACTION_GESTURE_COMMAND target=$TARGET_WHITEBOARD_PACKAGE command=$commandValue"
        )
    }

    private fun handleGestureEvent(event: GestureEvent) {
        if (event == GestureEvent.NONE) return
        val onWhiteboard = isWhiteboardInForeground()
        Log.i(TAG, "[EVENT_ROUTE] event=$event onWhiteboard=$onWhiteboard")

        // If foreground is confirmed non-whiteboard (e.g. Launcher), inject 4-way fast uinput fling swipe
        if (onWhiteboard == false) {
            when (event) {
                GestureEvent.SWIPE_LEFT_PREV_PAGE ->
                    triggerNonWhiteboardSwipe(0.78f, 0.50f, 0.22f, 0.50f, "桌面快滑: 向左翻页")
                GestureEvent.SWIPE_RIGHT_NEXT_PAGE ->
                    triggerNonWhiteboardSwipe(0.22f, 0.50f, 0.78f, 0.50f, "桌面快滑: 向右翻页")
                GestureEvent.SWIPE_UP ->
                    triggerNonWhiteboardSwipe(0.50f, 0.76f, 0.50f, 0.24f, "桌面快滑: 向上翻页")
                GestureEvent.SWIPE_DOWN ->
                    triggerNonWhiteboardSwipe(0.50f, 0.24f, 0.50f, 0.76f, "桌面快滑: 向下翻页")
                GestureEvent.FIST_ZOOM_MIN -> {}
                GestureEvent.NONE -> {}
            }
            return
        }

        // Foreground is whiteboard (true) OR unknown (null when `su` unavailable):
        // Always deliver targeted broadcast to com.device.cp for page-turn & zoom-min
        when (event) {
            GestureEvent.SWIPE_LEFT_PREV_PAGE -> sendWhiteboardBroadcast(CMD_PAGE_PREV, "广播: 上一页 (PAGE_PREV)")
            GestureEvent.SWIPE_RIGHT_NEXT_PAGE -> sendWhiteboardBroadcast(CMD_PAGE_NEXT, "广播: 下一页 (PAGE_NEXT)")
            GestureEvent.FIST_ZOOM_MIN -> sendWhiteboardBroadcast(CMD_ZOOM_MIN, "广播: 缩放到最小 (ZOOM_MIN)")
            GestureEvent.SWIPE_UP ->
                if (onWhiteboard == null) triggerNonWhiteboardSwipe(0.50f, 0.76f, 0.50f, 0.24f, "快滑: 向上")
            GestureEvent.SWIPE_DOWN ->
                if (onWhiteboard == null) triggerNonWhiteboardSwipe(0.50f, 0.24f, 0.50f, 0.76f, "快滑: 向下")
            GestureEvent.NONE -> {}
        }
    }

    private fun setHudVisibleOnMain(visible: Boolean) {
        panelView.post {
            if (visible && !hudAttached) {
                try {
                    windowManager.addView(hudView, hudParams)
                    hudAttached = true
                } catch (e: Exception) {
                    Log.w(TAG, "[HUD] addView failed: ${e.message}")
                }
            } else if (!visible && hudAttached) {
                try {
                    windowManager.removeViewImmediate(hudView)
                    hudAttached = false
                } catch (e: Exception) {
                    Log.w(TAG, "[HUD] removeView failed: ${e.message}")
                }
            }
        }
    }

    private fun dispatchToDriver(cmd: TouchCommand) {
        if (cmd.pointerCount != lastDispatchedPointerCount) {
            Log.i(
                TAG,
                "[DISPATCH] pointerCount $lastDispatchedPointerCount -> ${cmd.pointerCount} mode=${cmd.mode} uinputReady=${touchInjector.isReady}"
            )
            lastDispatchedPointerCount = cmd.pointerCount
        }
        when (cmd.pointerCount) {
            1 -> touchInjector.sendSingleTouch(true, cmd.x0, cmd.y0)
            2 -> touchInjector.sendTwoFingerTouch(true, cmd.x0, cmd.y0, cmd.x1, cmd.y1)
            else -> touchInjector.releaseAll()
        }
    }

    private fun getSafeOverlayAlpha(): Float {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val im = getSystemService(android.hardware.input.InputManager::class.java)
            (im?.maximumObscuringOpacityForTouch ?: 0.8f) - 0.05f
        } else {
            0.75f
        }.coerceIn(0.1f, 0.75f)
    }

    private fun setupHudOverlay() {
        hudView = CursorHudView(this)
        val safeAlpha = getSafeOverlayAlpha()
        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = safeAlpha
        }
        Log.i(TAG, "[HUD] Configured dynamic pass-through HUD (alpha=$safeAlpha, auto-detach on touch)")
    }

    private fun setupFloatingPanel() {
        panelView = LayoutInflater.from(this).inflate(R.layout.overlay_floating_panel, null)
        tvStatus = panelView.findViewById(R.id.tv_status)
        tvDebug = panelView.findViewById(R.id.tv_debug)
        btnToggle = panelView.findViewById(R.id.btn_toggle)
        previewView = panelView.findViewById(R.id.preview_view)
        val btnClose: Button = panelView.findViewById(R.id.btn_close)

        val safeAlpha = getSafeOverlayAlpha()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 80
            alpha = safeAlpha
        }

        var initX = 0
        var initY = 0
        var initTouchX = 0f
        var initTouchY = 0f
        panelView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    initTouchX = event.rawX
                    initTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX - (event.rawX - initTouchX).toInt()
                    params.y = initY + (event.rawY - initTouchY).toInt()
                    windowManager.updateViewLayout(panelView, params)
                    true
                }
                else -> false
            }
        }

        btnToggle.setOnClickListener {
            injectionEnabled = !injectionEnabled
            Log.i(TAG, "[UI] injectionEnabled=$injectionEnabled")
            if (!injectionEnabled) {
                stateMachine.reset()
                touchInjector.releaseAll()
                lastDispatchedPointerCount = 0
                setHudVisibleOnMain(false)
            }
            btnToggle.text = if (injectionEnabled) "暂停" else "恢复"
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        windowManager.addView(panelView, params)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val cameraProvider = future.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        handTracker?.analyzeFrame(imageProxy)
                    }
                }

            val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            cameraProvider.unbindAll()
            cameraProvider.bindToLifecycle(this, selector, preview, analysis)
            Log.i(TAG, "[CAMERA] CameraX started with 1280x720 target analysis stream")
        }, ContextCompat.getMainExecutor(this))
    }

    private fun createNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "隔空手势悬浮服务", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("隔空手势白板触控运行中")
            .setContentText("正在将远距手势实时注入虚拟触控驱动")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        handTracker?.close()
        touchInjector.stop()
        cameraExecutor.shutdown()
        if (::panelView.isInitialized) windowManager.removeView(panelView)
        if (hudAttached) {
            try {
                windowManager.removeViewImmediate(hudView)
            } catch (_: Exception) {}
            hudAttached = false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }
}
