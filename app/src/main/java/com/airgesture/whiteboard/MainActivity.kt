package com.airgesture.whiteboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.airgesture.whiteboard.overlay.FloatingGestureService

class MainActivity : AppCompatActivity() {

    private lateinit var tvHint: TextView

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) checkAndLaunchOverlay()
        else tvHint.text = "需要摄像头权限才能识别远距离手势"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvHint = findViewById(R.id.tv_hint)
        findViewById<Button>(R.id.btn_start).setOnClickListener {
            checkAndLaunchOverlay()
        }
        checkAndLaunchOverlay()
    }

    override fun onResume() {
        super.onResume()
        if (Settings.canDrawOverlays(this) && hasCameraPermission()) {
            launchFloatingServiceAndExit()
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndLaunchOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            tvHint.text = "请先授予「显示在其他应用上层（悬浮窗）」权限"
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        if (!hasCameraPermission()) {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        launchFloatingServiceAndExit()
    }

    private fun launchFloatingServiceAndExit() {
        val intent = Intent(this, FloatingGestureService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        finish()
    }
}
