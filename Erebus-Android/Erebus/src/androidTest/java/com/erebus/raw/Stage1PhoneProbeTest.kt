/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw

import android.app.ActivityManager
import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.erebus.raw.camera.CameraControlParams
import com.erebus.raw.camera.HardwareRawCameraController
import com.erebus.raw.camera.NativeCameraBuffer
import com.erebus.raw.capability.CameraCapabilityProbe
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * STAGE 1 DEVICE PROBE — runs ONLY on real hardware via connectedDebugAndroidTest:
 * 1. Measures actual 12 MP RAW_SENSOR burst FPS in bright light (1/200s) & dim light (1/15s).
 * 2. Captures 16 handheld 12 MP RAW frames with simultaneous SensorManager gyro logging
 *    and runs SuperResEngine::analyzeBurst to confirm natural hand tremor & sub-pixel shift variance.
 * 3. Measures 2x (48 MP, 3-ch 16-bit lossless Linear DNG) merge + DNG write latency & VmHWM RSS,
 *    verifies Android ExifInterface / BitmapFactory decode, and probes whether 3x (108 MP) fits safely.
 */
@RunWith(AndroidJUnit4::class)
class Stage1PhoneProbeTest {

    @Test
    fun runStage1ProbesOnConnectedDevice() {
        System.loadLibrary("native-camera-host")
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        assumeTrue(
            "CAMERA permission required on device",
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        )
        val outDir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        outDir.mkdirs()

        val report = StringBuilder()
        fun logLine(s: String) {
            report.append(s).append('\n')
            android.util.Log.i("ErebusStage1Probe", s)
        }

        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMbBefore = memInfo.availMem / (1024.0 * 1024.0)
        val totalMb = memInfo.totalMem / (1024.0 * 1024.0)

        val capReport = CameraCapabilityProbe.probe(ctx)
        val lenses = CameraCapabilityProbe.discoverSelectableLensPills(capReport.cameras)
        val mainPillId = lenses.firstOrNull { it.hasRaw && it.roleName == "Main" }?.cameraId
        val mainCap = capReport.cameras.firstOrNull { it.cameraId == mainPillId }
            ?: capReport.cameras.firstOrNull { it.supportsRawSensor && it.lensFacing == "BACK" && !it.hiddenFromLensRow }
            ?: capReport.cameras.first { it.supportsRawSensor }

        logLine("Device Model=${android.os.Build.MODEL} SDK=${android.os.Build.VERSION.SDK_INT} MemTotal=${String.format(Locale.US, "%.1f", totalMb)}MB MemAvail=${String.format(Locale.US, "%.1f", availMbBefore)}MB LargeHeap=${am?.largeMemoryClass ?: -1}MB")
        logLine("Selected Main Camera id=${mainCap.cameraId} active=${mainCap.activeArrayWidth}x${mainCap.activeArrayHeight} rawMaxFps=${mainCap.rawMaxFps} rawSizes=${mainCap.rawFormatsAndSizes.joinToString { "${it.formatName}:${it.width}x${it.height}@${it.maxFps}" }}")
        logLine("AE FPS ranges=${mainCap.aeTargetFpsRanges.joinToString { "[${it.first},${it.second}]" }}")

        var readyLatch = CountDownLatch(1)
        var ctrlErr: String? = null
        val ctrl = HardwareRawCameraController(
            context = ctx,
            onPipelinePrepared = { _, _ -> },
            onFirstFrameReady = { _, _ -> readyLatch.countDown() },
            onSwitchStarted = {},
            onFatalCameraError = { err ->
                ctrlErr = err
                readyLatch.countDown()
            },
            onExposureUpdate = { _, _, _ -> },
            onNativeFrameAvailable = {}
        )

        val dng48File = File(outDir, "stage1_probe_48mp_linear.dng")
        val dng108File = File(outDir, "stage1_probe_108mp_3x.dng")

        try {
            // 512 MB native ring buffer so 24 x 15 MB RAW10 buffers fit with zero pressure
            ctrl.updateCachedCapabilities(capReport.cameras, 512L * 1024L * 1024L)

            val brightControls = CameraControlParams(
                autoExposure = false,
                iso = 100.coerceIn(mainCap.isoMin, mainCap.isoMax),
                exposureNs = 5_000_000L.coerceIn(mainCap.exposureTimeMinNs, mainCap.exposureTimeMaxNs), // 1/200s
                fps = 30.0,
                autoWb = true,
                autoFocus = false,
                focusDiopters = 0f
            )
            ctrl.requestLens(mainCap, "Main", 10, 0, 0, brightControls, forceReopen = false)
            assertTrue("Timed out waiting for Main camera stream: $ctrlErr", readyLatch.await(6000L, TimeUnit.MILLISECONDS))
            assertTrue("Camera error: $ctrlErr", ctrlErr == null)
            Thread.sleep(500L)

            val nativeCam = ctrl.getActiveNativeCamera()
            requireNotNull(nativeCam) { "NativeCamera is null after first frame" }

            // 1A. Bright 1/200s 24-frame burst
            val brightStats = DoubleArray(10)
            val brightOk = nativeCam.probeBurstStatsAndShifts(24, 5000, brightStats)
            logLine(
                "Probe1A_Bright_1_200s ok=$brightOk n=${brightStats[0].toInt()} refIdx=${brightStats[1].toInt()} " +
                    "spanMs=${String.format(Locale.US, "%.1f", brightStats[2])} measuredFps=${String.format(Locale.US, "%.2f", brightStats[3])} " +
                    "wallMs=${String.format(Locale.US, "%.1f", brightStats[4])}"
            )
            assertTrue("Bright 1/200s 24-frame burst probe failed", brightOk && brightStats[0] >= 12.0)

            // 1B. Dim 1/15s 16-frame burst
            val dimControls = brightControls.copy(
                exposureNs = 66_666_667L.coerceIn(mainCap.exposureTimeMinNs, mainCap.exposureTimeMaxNs), // 1/15s
                fps = 15.0
            )
            ctrl.updateControls(dimControls)
            Thread.sleep(700L)
            val dimStats = DoubleArray(10)
            val dimOk = nativeCam.probeBurstStatsAndShifts(16, 6000, dimStats)
            logLine(
                "Probe1B_Dim_1_15s ok=$dimOk n=${dimStats[0].toInt()} refIdx=${dimStats[1].toInt()} " +
                    "spanMs=${String.format(Locale.US, "%.1f", dimStats[2])} measuredFps=${String.format(Locale.US, "%.2f", dimStats[3])} " +
                    "wallMs=${String.format(Locale.US, "%.1f", dimStats[4])}"
            )
            assertTrue("Dim 1/15s 16-frame burst probe failed", dimOk && dimStats[0] >= 8.0)

            // 2. 16-frame handheld burst with simultaneous gyro + tile alignment shift stats
            val handControls = brightControls.copy(exposureNs = 10_000_000L, fps = 30.0)
            ctrl.updateControls(handControls)
            Thread.sleep(450L)

            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val gyroMags = ArrayList<Double>(256)
            var lastGyroTs = 0L
            var integratedAngleRad = 0.0
            val gyroListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val x = event.values[0].toDouble()
                    val y = event.values[1].toDouble()
                    val z = event.values[2].toDouble()
                    val mag = sqrt(x * x + y * y + z * z)
                    synchronized(gyroMags) {
                        gyroMags.add(mag)
                        if (lastGyroTs != 0L && event.timestamp > lastGyroTs) {
                            val dt = (event.timestamp - lastGyroTs) * 1e-9
                            integratedAngleRad += mag * dt
                        }
                        lastGyroTs = event.timestamp
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            if (gyro != null) {
                sm.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_FASTEST)
            }
            val handStats = DoubleArray(10)
            val handOk = nativeCam.probeBurstStatsAndShifts(16, 5000, handStats)
            if (gyro != null) {
                sm.unregisterListener(gyroListener)
            }
            val (gyroCount, gyroRmsDegS, intAngleDeg) = synchronized(gyroMags) {
                val c = gyroMags.size
                val rmsRad = if (c > 0) sqrt(gyroMags.sumOf { it * it } / c) else 0.0
                Triple(c, Math.toDegrees(rmsRad), Math.toDegrees(integratedAngleRad))
            }
            logLine(
                "Probe2_Shifts_16frames ok=$handOk n=${handStats[0].toInt()} measuredFps=${String.format(Locale.US, "%.2f", handStats[3])} " +
                    "meanAbsDx=${String.format(Locale.US, "%.3f", handStats[5])}px meanAbsDy=${String.format(Locale.US, "%.3f", handStats[6])}px " +
                    "maxShift=${String.format(Locale.US, "%.3f", handStats[7])}px subpixelRms=${String.format(Locale.US, "%.3f", handStats[8])}px " +
                    "hasSubpixel=${handStats[9] > 0.5} | gyroSamples=$gyroCount gyroRms=${String.format(Locale.US, "%.2f", gyroRmsDegS)}deg/s integ=${String.format(Locale.US, "%.2f", intAngleDeg)}deg"
            )
            assertTrue("16-frame shift probe failed", handOk)

            // 3A. End-to-end 16-frame -> 2x (48 MP) lossless-compressed Linear DNG
            val mergeStats = DoubleArray(12)
            val mergeOk = ParcelFileDescriptor.open(
                dng48File,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            ).let { pfd ->
                nativeCam.captureBurstSuperResToFd(
                    16,
                    6000,
                    2,
                    pfd.detachFd(),
                    NativeCameraBuffer.ScreenOrientation.PORTRAIT,
                    true,
                    mergeStats
                )
            }
            val size48Mb = if (dng48File.exists()) dng48File.length() / (1024.0 * 1024.0) else 0.0
            val exif48 = runCatching { ExifInterface(dng48File.absolutePath) }.getOrNull()
            val exifW = exif48?.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0) ?: 0
            val exifH = exif48?.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0) ?: 0
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(dng48File.absolutePath, boundsOpts)
            val thumbOpts = BitmapFactory.Options().apply { inSampleSize = 8 }
            val bmp = runCatching { BitmapFactory.decodeFile(dng48File.absolutePath, thumbOpts) }.getOrNull()
            val writeMbps48 = if (mergeStats[6] > 0.0) size48Mb / (mergeStats[6] / 1000.0) else 0.0
            logLine(
                "Probe3A_2x_48MP_LinearDNG ok=$mergeOk frames=${mergeStats[0].toInt()} burstFps=${String.format(Locale.US, "%.2f", mergeStats[1])} " +
                    "burstMs=${String.format(Locale.US, "%.0f", mergeStats[2])} alignMs=${String.format(Locale.US, "%.0f", mergeStats[4])} " +
                    "mergeMs=${String.format(Locale.US, "%.0f", mergeStats[5])} writeMs=${String.format(Locale.US, "%.0f", mergeStats[6])} " +
                    "writeSpeed=${String.format(Locale.US, "%.1f", writeMbps48)}MB/s fileSize=${String.format(Locale.US, "%.1f", size48Mb)}MB " +
                    "vmHwm=${String.format(Locale.US, "%.0f", mergeStats[7])}MB out=${mergeStats[10].toInt()}x${mergeStats[11].toInt()} " +
                    "ghostFrac=${String.format(Locale.US, "%.3f", mergeStats[9])} exif=${exifW}x${exifH} bitmapBounds=${boundsOpts.outWidth}x${boundsOpts.outHeight} " +
                    "decodedSample=${bmp?.width ?: -1}x${bmp?.height ?: -1}"
            )
            bmp?.recycle()
            assertTrue("2x 48 MP Linear DNG write failed", mergeOk && dng48File.exists() && dng48File.length() > 5_000_000L)

            // 3B. Probe 3x (108 MP = 12000x9000) memory + write safety on this device
            am?.getMemoryInfo(memInfo)
            val availMbPre3x = memInfo.availMem / (1024.0 * 1024.0)
            val stats3x = DoubleArray(4)
            val ok3x = ParcelFileDescriptor.open(
                dng108File,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            ).let { pfd ->
                nativeCam.probeLinearDngAllocAndWrite(12000, 9000, pfd.detachFd(), true, stats3x)
            }
            val size3xMb = if (dng108File.exists()) dng108File.length() / (1024.0 * 1024.0) else 0.0
            dng108File.delete()
            val safe3x = ok3x && availMbPre3x > 1600.0 && stats3x[2] < 2400.0
            logLine(
                "Probe3B_3x_108MP_AllocWrite ok=$ok3x safe3x=$safe3x memAvailPre=${String.format(Locale.US, "%.0f", availMbPre3x)}MB " +
                    "synthMs=${String.format(Locale.US, "%.0f", stats3x[0])} writeMs=${String.format(Locale.US, "%.0f", stats3x[1])} " +
                    "vmHwm=${String.format(Locale.US, "%.0f", stats3x[2])}MB fileSize=${String.format(Locale.US, "%.1f", size3xMb)}MB"
            )
        } finally {
            runCatching { ctrl.shutdown() }
            File(outDir, "stage1_probe_report.txt").writeText(report.toString())
        }
    }
}
