/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.erebus.raw.cinema.ExposureMath
import com.erebus.raw.logging.ErebusLogger
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

enum class CheckStatus {
    OK,
    WARNING,
    BLOCKED
}

data class PreRecordReport(
    val status: CheckStatus,
    val warnings: List<String>,
    val blockers: List<String>,
    val estimatedMbPerSec: Double,
    val estimatedGbPerMin: Double,
    val freeBytes: Long,
    val totalBytes: Long,
    val remainingSeconds: Long,
    val measuredWriteMbPerSec: Double,
    val batteryPercent: Int,
    val batteryTempC: Float,
    val isCharging: Boolean,
    val thermalStatusLabel: String
) {
    fun formatSummaryLine(): String {
        val remainMin = remainingSeconds / 60
        val remainSec = remainingSeconds % 60
        return String.format(
            Locale.US,
            "%.1f MB/s (%.2f GB/min) | Free %02d:%02d | Write %.1f MB/s | Bat %d%% %.1fC (%s)",
            estimatedMbPerSec,
            estimatedGbPerMin,
            remainMin,
            remainSec,
            measuredWriteMbPerSec,
            batteryPercent,
            batteryTempC,
            thermalStatusLabel
        )
    }
}

/**
 * Evaluates free storage, sequential write throughput, battery charge, temperature,
 * thermal throttling, and estimated RAW bitrates before rolling.
 */
object PreRecordChecker {
    private const val TAG = "PreRecordChecker"

    fun evaluate(
        freeBytes: Long,
        totalBytes: Long,
        measuredWriteMbPerSec: Double,
        estimatedMbPerSec: Double,
        batteryPercent: Int,
        batteryTempC: Float,
        isCharging: Boolean,
        thermalStatusCode: Int
    ): PreRecordReport {
        val warnings = mutableListOf<String>()
        val blockers = mutableListOf<String>()

        val safeRate = estimatedMbPerSec.coerceAtLeast(0.1)
        val estimatedGbPerMin = (safeRate * 60.0) / 1024.0
        val bytesPerSec = safeRate * 1024.0 * 1024.0
        val remainingSeconds = if (freeBytes > 0L) (freeBytes.toDouble() / bytesPerSec).toLong() else 0L

        if (freeBytes < 512L * 1024L * 1024L) {
            blockers.add("Insufficient storage (< 512 MiB free)")
        } else if (remainingSeconds < 60L) {
            warnings.add("Low storage: less than 1 minute remaining at current bitrate")
        }

        if (measuredWriteMbPerSec > 0.0 && measuredWriteMbPerSec < safeRate * 1.05) {
            warnings.add(
                String.format(
                    Locale.US,
                    "Storage write speed (%.1f MB/s) may bottleneck stream (%.1f MB/s); frames could drop or enable compression",
                    measuredWriteMbPerSec,
                    safeRate
                )
            )
        }

        if (!isCharging && batteryPercent in 1..5) {
            blockers.add("Battery critical (${batteryPercent}%); connect power or charge before recording")
        } else if (!isCharging && batteryPercent in 6..15) {
            warnings.add("Low battery (${batteryPercent}%); emergency auto-stop armed below 5%")
        }

        if (batteryTempC >= 50.0f) {
            blockers.add(String.format(Locale.US, "Battery temperature critical (%.1f°C >= 50°C)", batteryTempC))
        } else if (batteryTempC >= 44.0f) {
            warnings.add(String.format(Locale.US, "High battery temperature (%.1f°C)", batteryTempC))
        }

        val thermalLabel = thermalStatusName(thermalStatusCode)
        if (thermalStatusCode >= PowerManager.THERMAL_STATUS_CRITICAL) {
            blockers.add("Device thermal status $thermalLabel; recording blocked to avoid thermal shutdown")
        } else if (thermalStatusCode >= PowerManager.THERMAL_STATUS_SEVERE) {
            warnings.add("Thermal throttling active ($thermalLabel); lower resolution or fps recommended")
        }

        val status = when {
            blockers.isNotEmpty() -> CheckStatus.BLOCKED
            warnings.isNotEmpty() -> CheckStatus.WARNING
            else -> CheckStatus.OK
        }

        return PreRecordReport(
            status = status,
            warnings = warnings,
            blockers = blockers,
            estimatedMbPerSec = estimatedMbPerSec,
            estimatedGbPerMin = estimatedGbPerMin,
            freeBytes = freeBytes,
            totalBytes = totalBytes,
            remainingSeconds = remainingSeconds,
            measuredWriteMbPerSec = measuredWriteMbPerSec,
            batteryPercent = batteryPercent,
            batteryTempC = batteryTempC,
            isCharging = isCharging,
            thermalStatusLabel = thermalLabel
        )
    }

    /**
     * Benchmarks sequential write throughput with fsync into the target directory.
     */
    fun benchmarkWriteSpeedMbPerSec(directory: File, totalBytes: Long = 8L * 1024L * 1024L): Double {
        if (!directory.exists() && !directory.mkdirs()) {
            return 0.0
        }
        val probeFile = File(directory, ".erebus_speed_probe.tmp")
        val chunkSize = 512 * 1024
        val buf = ByteArray(chunkSize) { (it and 0xFF).toByte() }

        return try {
            val startNs = System.nanoTime()
            FileOutputStream(probeFile).use { fos ->
                var written = 0L
                while (written < totalBytes) {
                    val toWrite = minOf(chunkSize.toLong(), totalBytes - written).toInt()
                    fos.write(buf, 0, toWrite)
                    written += toWrite
                }
                fos.flush()
                fos.fd.sync()
            }
            val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(1_000_000L)
            val mib = totalBytes.toDouble() / (1024.0 * 1024.0)
            mib / (elapsedNs.toDouble() / 1_000_000_000.0)
        } catch (t: Throwable) {
            ErebusLogger.w(TAG, "Write speed benchmark failed: ${t.message}")
            0.0
        } finally {
            runCatching { if (probeFile.exists()) probeFile.delete() }
        }
    }

    fun runLiveCheck(
        context: Context,
        storageDir: File?,
        width: Int,
        height: Int,
        bitsPerPixel: Int,
        fps: Double,
        compressionFactor: Double = 0.65,
        measuredWriteOverrideMbPerSec: Double? = null,
        runWriteBenchmark: Boolean = false,
        safTreeUri: Uri? = null,
        bytesPerSecondOverride: Double? = null
    ): PreRecordReport {
        val targetDir = storageDir ?: context.getExternalFilesDir(null) ?: context.filesDir
        var freeBytes = 0L
        var totalBytes = 0L
        if (safTreeUri != null) {
            val safFree = ExportEstimator.queryUriFreeBytes(context, safTreeUri)
            if (safFree >= 0L) {
                freeBytes = safFree
                totalBytes = safFree
            }
        }
        if (freeBytes <= 0L) {
            runCatching {
                val stat = StatFs(targetDir.absolutePath)
                freeBytes = stat.availableBytes
                totalBytes = stat.totalBytes
            }
        }

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val batteryPct = if (level >= 0) (level * 100) / scale else 100
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) ?: 250
        val batteryTempC = tempTenths / 10.0f
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val thermalCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        } else {
            0
        }

        val writeSpeed = measuredWriteOverrideMbPerSec ?: if (runWriteBenchmark) {
            benchmarkWriteSpeedMbPerSec(targetDir)
        } else 0.0

        val bps = bytesPerSecondOverride
            ?: ExposureMath.estimateBytesPerSecond(width, height, bitsPerPixel, fps, compressionFactor)
        val estMbPerSec = bps / (1024.0 * 1024.0)

        return evaluate(
            freeBytes = freeBytes,
            totalBytes = totalBytes,
            measuredWriteMbPerSec = writeSpeed,
            estimatedMbPerSec = estMbPerSec,
            batteryPercent = batteryPct,
            batteryTempC = batteryTempC,
            isCharging = isCharging,
            thermalStatusCode = thermalCode
        )
    }

    private fun thermalStatusName(code: Int): String = when (code) {
        PowerManager.THERMAL_STATUS_NONE -> "OK"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
    }
}
