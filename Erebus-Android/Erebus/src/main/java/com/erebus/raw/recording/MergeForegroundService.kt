/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.erebus.raw.R
import com.erebus.raw.logging.ErebusLogger

/**
 * Lightweight dataSync foreground service that keeps the process alive while
 * 12 MP+ / 48 MP+ RAW photo merges run after the user leaves the camera activity.
 */
class MergeForegroundService : Service() {

    companion object {
        private const val TAG = "MergeForegroundService"
        private const val CHANNEL_ID = "erebus_merge_progress"
        private const val NOTIF_ID = 4401

        const val ACTION_UPDATE = "com.erebus.raw.action.MERGE_UPDATE"
        const val ACTION_STOP = "com.erebus.raw.action.MERGE_STOP"
        const val EXTRA_LABEL = "label"
        const val EXTRA_PCT = "pct"

        fun startOrUpdate(context: Context, label: String, pct: Int) {
            val intent = Intent(context, MergeForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_LABEL, label)
                putExtra(EXTRA_PCT, pct)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { err ->
                ErebusLogger.w(TAG, "Unable to start merge foreground service: ${err.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MergeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }.onFailure {
                // Service may already be stopped; ignore.
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val label = intent?.getStringExtra(EXTRA_LABEL) ?: "RAW Photo"
        val pct = (intent?.getIntExtra(EXTRA_PCT, 0) ?: 0).coerceIn(0, 100)
        val notif = buildNotification(label, pct)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.onFailure { err ->
            ErebusLogger.w(TAG, "startForeground failed: ${err.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun buildNotification(label: String, pct: Int): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "RAW Photo Merge", NotificationManager.IMPORTANCE_LOW)
            nm?.createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_erebus_clips)
            .setContentTitle("Merging $label")
            .setContentText("Aligning & writing Linear DNG ($pct%)")
            .setProgress(100, pct, pct == 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }
}
