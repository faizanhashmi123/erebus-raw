/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.logging

import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureTraceFormatterTest {
    private fun baseHeader(kind: String = "video") = CaptureTraceFormatter.CaptureHeader(
        kind = kind,
        modeName = "APPLE",
        clipId = "C001",
        deviceModel = "OnePlus LE2101",
        socModel = "SM8250",
        androidApi = 34,
        appVersion = "2.2.0",
        buildType = "release",
        thermalStatusStart = 0,
        batteryPct = 80,
        charging = false,
        powerSave = false,
        freeRamMb = 3200,
        freeStorageMb = 45000,
        cameraId = "0",
        physicalId = "",
        resolution = "3840x2160",
        targetFps = 30.0,
        codecInfo = "OMX.qcom.video.encoder.hevc (video/hevc, 10-bit, 50Mbps)",
        hdrEnabled = true,
        filterOrLutId = "natural",
        storageTarget = "local",
        audioEnabled = true,
        warmupFixesEnabled = true
    )

    @Test
    fun videoVerdictReportsLowFirst2sSlowestStagesDropsAndWatchdog() {
        val marks = listOf(
            CaptureTraceFormatter.TraceMark(0.0, "rec.tap", "main"),
            CaptureTraceFormatter.TraceMark(120.0, "recorder.started", "main"),
            CaptureTraceFormatter.TraceMark(350.0, "egl.surfaceReady", "GLThread"),
            CaptureTraceFormatter.TraceMark(420.0, "encoder.firstFrameOut", "Drain"),
            CaptureTraceFormatter.TraceMark(10000.0, "stop.tap", "main"),
            CaptureTraceFormatter.TraceMark(10280.0, "ui.idle", "main")
        )
        val samples = listOf(
            CaptureTraceFormatter.SecondSample(1, 28, 28, 12, 3, 18.0, 22.0, 95.0, 5.2, 120, 1, 0),
            CaptureTraceFormatter.SecondSample(2, 30, 30, 18, 2, 14.0, 16.0, 52.0, 6.1, 122, 0, 0),
            CaptureTraceFormatter.SecondSample(3, 30, 30, 29, 0, 9.0, 11.0, 34.0, 7.0, 124, 0, 1)
        )
        val wd = listOf(
            CaptureTraceFormatter.WatchdogDelay(110.0, 145L, "recorder.configured")
        )
        val report = CaptureTraceFormatter.formatReport(baseHeader("video"), marks, samples, wd, "User stop")
        assertTrue(report.contains("warmupFixes=ON"))
        assertTrue(report.contains("first_2s_fps=15.0/30.0 (50%) [LOW]"))
        assertTrue(report.contains("first_sec_at_95pct=t=3s"))
        assertTrue(report.contains("dropped_frames=5 (t=1s:3,t=2s:2)"))
        assertTrue(report.contains("stop_total_ms=280.0"))
        assertTrue(report.contains("thermal_change=0->1 (max=1)"))
        assertTrue(report.contains("main thread blocked 145ms during recorder.configured"))
        assertTrue(report.contains("slowest_stages="))
    }

    @Test
    fun photoVerdictReportsShutterLagAndTotalTime() {
        val marks = listOf(
            CaptureTraceFormatter.TraceMark(0.0, "shutter.tap", "main"),
            CaptureTraceFormatter.TraceMark(85.0, "image.firstCallback", "Camera"),
            CaptureTraceFormatter.TraceMark(210.0, "process.done", "Worker"),
            CaptureTraceFormatter.TraceMark(420.0, "ui.idle", "main")
        )
        val verdict = CaptureTraceFormatter.buildVerdict(baseHeader("photo"), marks, emptyList(), emptyList(), "ok")
        assertTrue(verdict.any { it == "shutter_lag_ms=85.0" })
        assertTrue(verdict.any { it == "photo_total_ms=420.0" })
    }
}
