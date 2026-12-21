/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.capability

import android.content.Context
import android.net.Uri
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.logging.StartupTrace
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

object CapabilityCache {
    @Volatile
    var report: DeviceCapabilityReport? = null

    @Volatile
    private var lastProbeElapsedMs: Long = 0L

    private val prewarmStarted = AtomicBoolean(false)
    @Volatile
    private var inFlightLatch: CountDownLatch? = null

    fun prewarm(app: Context) {
        if (!prewarmStarted.compareAndSet(false, true)) return
        val appCtx = app.applicationContext
        val latch = CountDownLatch(1)
        inFlightLatch = latch
        Thread({
            try {
                // Load native library on probe thread before Activity class init blocks main thread.
                runCatching { System.loadLibrary("native-camera-host") }
                    .onFailure { ErebusLogger.w("CapabilityCache", "Preload native-camera-host failed: ${it.message}") }
                StartupTrace.mark("probe.prewarm.start")
                val r = CameraCapabilityProbe.probe(appCtx, null)
                report = r
                lastProbeElapsedMs = android.os.SystemClock.elapsedRealtime()
                StartupTrace.mark("probe.prewarm.end")
            } catch (t: Throwable) {
                ErebusLogger.w("CapabilityCache", "Prewarm probe failed: ${t.message}")
            } finally {
                latch.countDown()
                inFlightLatch = null
            }
        }, "ErebusProbe").apply {
            isDaemon = true
        }.start()
    }

    /**
     * Returns cached report immediately if available, or waits for an in-flight prewarm,
     * otherwise runs a fresh probe on the caller's thread.
     */
    fun getOrProbe(context: Context, safUri: Uri? = null): DeviceCapabilityReport {
        report?.let { return it }
        inFlightLatch?.let { latch ->
            runCatching { latch.await() }
            report?.let { return it }
        }
        StartupTrace.mark("probe.start")
        val fresh = CameraCapabilityProbe.probe(context.applicationContext, safUri)
        report = fresh
        StartupTrace.mark("probe.end")
        return fresh
    }

    fun refreshAsync(context: Context, safUri: Uri? = null, onUpdated: (DeviceCapabilityReport) -> Unit) {
        if (report != null && (android.os.SystemClock.elapsedRealtime() - lastProbeElapsedMs) < 15_000L) {
            return
        }
        val appCtx = context.applicationContext
        Thread({
            runCatching {
                val fresh = CameraCapabilityProbe.probe(appCtx, safUri)
                report = fresh
                lastProbeElapsedMs = android.os.SystemClock.elapsedRealtime()
                onUpdated(fresh)
            }.onFailure {
                ErebusLogger.w("CapabilityCache", "Background probe refresh failed: ${it.message}")
            }
        }, "ErebusProbeRefresh").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }.start()
    }
}
