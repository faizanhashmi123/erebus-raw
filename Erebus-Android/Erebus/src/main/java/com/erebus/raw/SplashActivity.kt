/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.logging.StartupTrace
import java.io.File

/**
 * Static matte launch screen showing only the EREBUS wordmark in white small-caps
 * on pure #000000 background with zero animation.
 */
class SplashActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var launchedNext = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        applyImmersiveSystemBars()

        val logsDir = getExternalFilesDir("logs") ?: File(filesDir, "logs")
        ErebusLogger.init(logsDir)
        StartupTrace.mark("splash.onCreate")
        ErebusLogger.i("SplashActivity", "Cold launch Erebus RAW v${BuildConfig.VERSION_NAME}")

        // Launch camera immediately once permission is already granted so UI shell appears <300ms
        val hasCamera = ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!intent.getBooleanExtra("stay_for_test", false)) {
            if (hasCamera) {
                routeNext()
            } else {
                handler.postDelayed({ routeNext() }, 120L)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun routeNext() {
        if (launchedNext || isFinishing) return
        launchedNext = true

        val hasCamera = ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        val nextIntent = if (hasCamera) {
            Intent(this, CinemaCameraActivity::class.java)
        } else {
            Intent(this, FirstTimeActivity::class.java)
        }
        startActivity(nextIntent)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        finish()
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
