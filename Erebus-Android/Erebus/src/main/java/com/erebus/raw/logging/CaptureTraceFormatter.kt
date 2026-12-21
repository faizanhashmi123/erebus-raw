/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.logging

import java.util.Locale

object CaptureTraceFormatter {

    data class TraceMark(
        val msSinceTap: Double,
        val stage: String,
        val thread: String
    )

    data class SecondSample(
        val sec: Int,
        val sensorFps: Int,
        val drawsFps: Int,
        val encodedFps: Int,
        val dropped: Int,
        val avgDrawCpuMs: Double,
        val avgEncSwapMs: Double,
        val maxFrameGapMs: Double,
        val mbPerSec: Double,
        val heapMb: Int,
        val gcCount: Int,
        val thermal: Int
    )

    data class WatchdogDelay(
        val msSinceTap: Double,
        val delayMs: Long,
        val stage: String
    )

    data class CaptureHeader(
        val kind: String,
        val modeName: String,
        val clipId: String,
        val deviceModel: String,
        val socModel: String,
        val androidApi: Int,
        val appVersion: String,
        val buildType: String,
        val thermalStatusStart: Int,
        val batteryPct: Int,
        val charging: Boolean,
        val powerSave: Boolean,
        val freeRamMb: Long,
        val freeStorageMb: Long,
        val cameraId: String,
        val physicalId: String,
        val resolution: String,
        val targetFps: Double,
        val codecInfo: String,
        val hdrEnabled: Boolean,
        val filterOrLutId: String,
        val storageTarget: String,
        val audioEnabled: Boolean,
        val warmupFixesEnabled: Boolean,
        val extra: String = ""
    )

    fun formatReport(
        header: CaptureHeader,
        marks: List<TraceMark>,
        samples: List<SecondSample>,
        watchdogDelays: List<WatchdogDelay>,
        endReason: String
    ): String {
        val sb = StringBuilder(4096)
        sb.appendLine("=== EREBUS CAPTURE FLIGHT REPORT ===")
        sb.appendLine("kind=${header.kind} mode=${header.modeName} clipId=${header.clipId} reason=$endReason")
        sb.appendLine("device=${header.deviceModel} soc=${header.socModel} api=${header.androidApi}")
        sb.appendLine("app=${header.appVersion} buildType=${header.buildType} warmupFixes=${if (header.warmupFixesEnabled) "ON" else "OFF"}")
        sb.appendLine("thermalStart=${header.thermalStatusStart} battery=${header.batteryPct}% charging=${header.charging} powerSave=${header.powerSave}")
        sb.appendLine("freeRamMb=${header.freeRamMb} freeStorageMb=${header.freeStorageMb} storageTarget=${header.storageTarget}")
        sb.appendLine("cameraId=${header.cameraId} physicalId=${header.physicalId} resolution=${header.resolution} targetFps=${fmt1(header.targetFps)}")
        sb.appendLine("codec=${header.codecInfo} hdr=${header.hdrEnabled} filter=${header.filterOrLutId} audio=${header.audioEnabled}")
        if (header.extra.isNotBlank()) {
            sb.appendLine("extra=${header.extra}")
        }
        sb.appendLine()

        sb.appendLine("--- TIMELINE (+ms since tap) ---")
        for (m in marks) {
            sb.appendLine(String.format(Locale.US, "+%8.1f ms  %-32s [%s]", m.msSinceTap, m.stage, m.thread))
        }
        sb.appendLine()

        if (samples.isNotEmpty()) {
            sb.appendLine("--- PER-SECOND METRICS ---")
            sb.appendLine("t(s) | sensor | draws | enc | drop | drawCpuMs | encSwapMs | maxGapMs | MB/s  | heapMB | gc | therm")
            for (s in samples) {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%4d | %6d | %5d | %3d | %4d | %9.2f | %9.2f | %8.1f | %5.1f | %6d | %2d | %5d",
                        s.sec,
                        s.sensorFps,
                        s.drawsFps,
                        s.encodedFps,
                        s.dropped,
                        s.avgDrawCpuMs,
                        s.avgEncSwapMs,
                        s.maxFrameGapMs,
                        s.mbPerSec,
                        s.heapMb,
                        s.gcCount,
                        s.thermal
                    )
                )
            }
            sb.appendLine()
        }

        if (watchdogDelays.isNotEmpty()) {
            sb.appendLine("--- MAIN-THREAD WATCHDOG (>80ms) ---")
            for (w in watchdogDelays) {
                sb.appendLine(
                    String.format(Locale.US, "+%8.1f ms  main thread blocked %dms during %s", w.msSinceTap, w.delayMs, w.stage)
                )
            }
            sb.appendLine()
        }

        sb.appendLine("--- VERDICT ---")
        val verdict = buildVerdict(header, marks, samples, watchdogDelays, endReason)
        for (line in verdict) {
            sb.appendLine(line)
        }
        return sb.toString()
    }

    fun buildVerdict(
        header: CaptureHeader,
        marks: List<TraceMark>,
        samples: List<SecondSample>,
        watchdogDelays: List<WatchdogDelay>,
        endReason: String
    ): List<String> {
        val out = mutableListOf<String>()
        val isVideo = header.kind.equals("video", ignoreCase = true)

        if (isVideo) {
            val target = header.targetFps.coerceAtLeast(1.0)
            val threshold = target * 0.95
            val first2 = samples.take(2)
            if (first2.isNotEmpty()) {
                val avgFirst2 = first2.map { it.encodedFps.toDouble() }.average()
                val pct = (avgFirst2 / target) * 100.0
                val status = if (avgFirst2 < threshold) "LOW" else "OK"
                out.add(String.format(Locale.US, "first_2s_fps=%.1f/%.1f (%.0f%%) [%s]", avgFirst2, target, pct, status))
            } else {
                out.add("first_2s_fps=N/A (no per-second samples)")
            }

            val firstGood = samples.firstOrNull { it.encodedFps.toDouble() >= threshold }
            if (firstGood != null) {
                out.add("first_sec_at_95pct=t=${firstGood.sec}s (enc=${firstGood.encodedFps}/${fmt1(target)})")
            } else if (samples.isNotEmpty()) {
                out.add("first_sec_at_95pct=never (threshold=${fmt1(threshold)})")
            }

            val totalDropped = samples.sumOf { it.dropped }
            if (totalDropped > 0) {
                val where = samples.filter { it.dropped > 0 }.joinToString(",") { "t=${it.sec}s:${it.dropped}" }
                out.add("dropped_frames=$totalDropped ($where)")
            } else {
                out.add("dropped_frames=0")
            }

            val stopTap = marks.firstOrNull { it.stage == "stop.tap" }?.msSinceTap
            val uiIdle = marks.lastOrNull { it.stage == "ui.idle" }?.msSinceTap
            if (stopTap != null && uiIdle != null && uiIdle >= stopTap) {
                out.add(String.format(Locale.US, "stop_total_ms=%.1f", uiIdle - stopTap))
            }

            val thermalValues = samples.map { it.thermal }
            val tStart = header.thermalStatusStart
            val tEnd = thermalValues.lastOrNull() ?: tStart
            val tMax = thermalValues.maxOrNull() ?: tStart
            if (tEnd != tStart || tMax != tStart) {
                out.add("thermal_change=$tStart->$tEnd (max=$tMax)")
            } else {
                out.add("thermal_change=none ($tStart)")
            }
        } else {
            val tap = marks.firstOrNull { it.stage == "shutter.tap" }?.msSinceTap ?: marks.firstOrNull()?.msSinceTap
            val firstCb = marks.firstOrNull { it.stage == "image.firstCallback" || it.stage == "raw.received" }?.msSinceTap
            val uiIdle = marks.lastOrNull { it.stage == "ui.idle" }?.msSinceTap
            if (tap != null && firstCb != null) {
                out.add(String.format(Locale.US, "shutter_lag_ms=%.1f", firstCb - tap))
            }
            if (tap != null && uiIdle != null) {
                out.add(String.format(Locale.US, "photo_total_ms=%.1f", uiIdle - tap))
            }
        }

        // Slowest 3 stage intervals
        val intervals = mutableListOf<Pair<Double, String>>()
        for (i in 1 until marks.size) {
            val prev = marks[i - 1]
            val cur = marks[i]
            val dt = cur.msSinceTap - prev.msSinceTap
            if (dt > 0.0) {
                intervals.add(dt to "${prev.stage}->${cur.stage}")
            }
        }
        val top3 = intervals.sortedByDescending { it.first }.take(3)
        if (top3.isNotEmpty()) {
            val formatted = top3.joinToString("; ") { String.format(Locale.US, "%s=%.1fms", it.second, it.first) }
            out.add("slowest_stages=$formatted")
        }

        val worstBlock = watchdogDelays.maxByOrNull { it.delayMs }
        if (worstBlock != null) {
            out.add("longest_main_block=main thread blocked ${worstBlock.delayMs}ms during ${worstBlock.stage}")
        } else {
            out.add("longest_main_block=none (>80ms)")
        }
        out.add("end_reason=$endReason")
        return out
    }

    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
}
