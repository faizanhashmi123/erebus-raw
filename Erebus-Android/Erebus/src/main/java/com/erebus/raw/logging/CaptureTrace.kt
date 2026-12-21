/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.logging

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Low-overhead Capture Flight Recorder.
 * Hot-path calls (mark / counter / recordDraw / recordEncSwap) only touch preallocated primitive arrays
 * and atomics — zero string formatting, zero allocation, zero file I/O on render/camera/encoder threads.
 */
object CaptureTrace {
    private const val MAX_MARKS = 256
    private const val MAX_SAMPLES = 600
    private const val MAX_WATCHDOG = 128
    private const val MAX_SAVED_FILES = 20
    private const val WATCHDOG_INTERVAL_MS = 50L
    private const val WATCHDOG_THRESHOLD_MS = 80L

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var warmupFixesEnabled: Boolean = true

    @Volatile
    private var tracesDir: File? = null

    @Volatile
    private var appContext: Context? = null

    private val active = AtomicBoolean(false)
    private var startNano = 0L
    @Volatile
    private var currentHeader: CaptureTraceFormatter.CaptureHeader? = null
    @Volatile
    private var currentKind: String = "video"
    @Volatile
    private var currentMode: String = "UNKNOWN"
    @Volatile
    private var currentLastStage: String = "init"

    // Preallocated mark ring buffer
    private val markIndex = AtomicInteger(0)
    private val markNs = LongArray(MAX_MARKS)
    private val markStage = arrayOfNulls<String>(MAX_MARKS)
    private val markThread = arrayOfNulls<String>(MAX_MARKS)

    // Preallocated per-second sample ring buffer
    private val sampleCount = AtomicInteger(0)
    private val sSec = IntArray(MAX_SAMPLES)
    private val sSensor = IntArray(MAX_SAMPLES)
    private val sDraws = IntArray(MAX_SAMPLES)
    private val sEnc = IntArray(MAX_SAMPLES)
    private val sDrop = IntArray(MAX_SAMPLES)
    private val sDrawCpuMs = DoubleArray(MAX_SAMPLES)
    private val sEncSwapMs = DoubleArray(MAX_SAMPLES)
    private val sMaxGapMs = DoubleArray(MAX_SAMPLES)
    private val sMbPerSec = DoubleArray(MAX_SAMPLES)
    private val sHeapMb = IntArray(MAX_SAMPLES)
    private val sGcCount = IntArray(MAX_SAMPLES)
    private val sThermal = IntArray(MAX_SAMPLES)

    // Preallocated watchdog ring buffer
    private val watchdogCount = AtomicInteger(0)
    private val wdNs = LongArray(MAX_WATCHDOG)
    private val wdDelayMs = LongArray(MAX_WATCHDOG)
    private val wdStage = arrayOfNulls<String>(MAX_WATCHDOG)

    // Lock-free hot-path counters
    private val cSensorFrames = AtomicLong(0L)
    private val cDraws = AtomicLong(0L)
    private val cEncoded = AtomicLong(0L)
    private val cDropped = AtomicLong(0L)
    private val cDrawCpuNs = AtomicLong(0L)
    private val cDrawCpuCount = AtomicLong(0L)
    private val cEncSwapNs = AtomicLong(0L)
    private val cEncSwapCount = AtomicLong(0L)
    private val cMaxFrameGapNs = AtomicLong(0L)
    private val cBytesWritten = AtomicLong(0L)
    private val lastEncFrameNs = AtomicLong(0L)

    private val writerExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ErebusTraceWrite").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    private var samplerThread: Thread? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var watchdogLastPostNs = 0L
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!active.get()) return
            val nowNs = System.nanoTime()
            val expectedNs = watchdogLastPostNs + WATCHDOG_INTERVAL_MS * 1_000_000L
            val delayMs = (nowNs - expectedNs) / 1_000_000L
            if (watchdogLastPostNs > 0L && delayMs > WATCHDOG_THRESHOLD_MS) {
                val idx = watchdogCount.getAndIncrement()
                if (idx < MAX_WATCHDOG) {
                    wdNs[idx] = nowNs
                    wdDelayMs[idx] = delayMs
                    wdStage[idx] = currentLastStage
                }
            }
            watchdogLastPostNs = nowNs
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        val dir = context.getExternalFilesDir("traces") ?: File(context.filesDir, "traces")
        if (!dir.exists()) dir.mkdirs()
        tracesDir = dir
    }

    fun isActive(): Boolean = enabled && active.get()

    fun begin(
        kind: String,
        modeName: String,
        clipId: String,
        appVersion: String,
        buildType: String,
        cameraId: String,
        physicalId: String,
        resolution: String,
        targetFps: Double,
        codecInfo: String,
        hdrEnabled: Boolean,
        filterOrLutId: String,
        storageTarget: String,
        audioEnabled: Boolean,
        extra: String = ""
    ) {
        if (!enabled) return
        val ctx = appContext
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { pm?.currentThermalStatus ?: 0 }.getOrDefault(0)
        } else 0
        val powerSave = runCatching { pm?.isPowerSaveMode ?: false }.getOrDefault(false)
        val battIntent = runCatching {
            ctx?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val battPct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val am = ctx?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(memInfo) }
        val freeRamMb = memInfo.availMem / (1024L * 1024L)
        val freeStorageMb = runCatching {
            val dir = ctx?.getExternalFilesDir(null) ?: ctx?.filesDir
            if (dir != null) {
                val stat = StatFs(dir.absolutePath)
                (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
            } else 0L
        }.getOrDefault(0L)

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE

        currentHeader = CaptureTraceFormatter.CaptureHeader(
            kind = kind,
            modeName = modeName,
            clipId = clipId,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            socModel = soc ?: "unknown",
            androidApi = Build.VERSION.SDK_INT,
            appVersion = appVersion,
            buildType = buildType,
            thermalStatusStart = thermal,
            batteryPct = battPct,
            charging = charging,
            powerSave = powerSave,
            freeRamMb = freeRamMb,
            freeStorageMb = freeStorageMb,
            cameraId = cameraId,
            physicalId = physicalId,
            resolution = resolution,
            targetFps = targetFps,
            codecInfo = codecInfo,
            hdrEnabled = hdrEnabled,
            filterOrLutId = filterOrLutId,
            storageTarget = storageTarget,
            audioEnabled = audioEnabled,
            warmupFixesEnabled = warmupFixesEnabled,
            extra = extra
        )

        currentKind = kind
        currentMode = modeName
        startNano = System.nanoTime()
        currentLastStage = if (kind == "photo") "shutter.tap" else "rec.tap"

        markIndex.set(0)
        sampleCount.set(0)
        watchdogCount.set(0)
        resetCounters()

        active.set(true)
        mark(if (kind == "photo") "shutter.tap" else "rec.tap")

        watchdogLastPostNs = System.nanoTime()
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)

        if (kind == "video") {
            startSamplerThread(pm)
        }
    }

    fun resetCounters() {
        cSensorFrames.set(0L)
        cDraws.set(0L)
        cEncoded.set(0L)
        cDropped.set(0L)
        cDrawCpuNs.set(0L)
        cDrawCpuCount.set(0L)
        cEncSwapNs.set(0L)
        cEncSwapCount.set(0L)
        cMaxFrameGapNs.set(0L)
        cBytesWritten.set(0L)
        lastEncFrameNs.set(0L)
    }

    fun mark(stage: String) {
        if (!enabled || !active.get()) return
        val idx = markIndex.getAndIncrement()
        if (idx >= MAX_MARKS) return
        markNs[idx] = System.nanoTime()
        markStage[idx] = stage
        markThread[idx] = Thread.currentThread().name
        currentLastStage = stage
    }

    inline fun <T> span(name: String, block: () -> T): T {
        mark("$name.start")
        try {
            return block()
        } finally {
            mark("$name.done")
        }
    }

    fun countSensorFrame(delta: Long = 1L) {
        if (!enabled || !active.get()) return
        cSensorFrames.addAndGet(delta)
    }

    fun countDraw(cpuNs: Long) {
        if (!enabled || !active.get()) return
        cDraws.incrementAndGet()
        cDrawCpuNs.addAndGet(cpuNs)
        cDrawCpuCount.incrementAndGet()
    }

    fun countEncodedFrame(swapNs: Long, bytesDelta: Long = 0L) {
        if (!enabled || !active.get()) return
        val nowNs = System.nanoTime()
        val prev = lastEncFrameNs.getAndSet(nowNs)
        if (prev > 0L) {
            val gap = nowNs - prev
            var curMax = cMaxFrameGapNs.get()
            while (gap > curMax && !cMaxFrameGapNs.compareAndSet(curMax, gap)) {
                curMax = cMaxFrameGapNs.get()
            }
        }
        cEncoded.incrementAndGet()
        if (swapNs > 0L) {
            cEncSwapNs.addAndGet(swapNs)
            cEncSwapCount.incrementAndGet()
        }
        if (bytesDelta > 0L) cBytesWritten.addAndGet(bytesDelta)
    }

    fun countDropped(delta: Long = 1L) {
        if (!enabled || !active.get()) return
        cDropped.addAndGet(delta)
    }

    fun addBytesWritten(bytes: Long) {
        if (!enabled || !active.get() || bytes <= 0L) return
        cBytesWritten.addAndGet(bytes)
    }

    fun end(reason: String = "ok") {
        if (!active.getAndSet(false)) return
        mainHandler.removeCallbacks(watchdogRunnable)
        val st = samplerThread
        samplerThread = null
        st?.interrupt()

        val header = currentHeader ?: return
        val t0 = startNano
        val nMarks = markIndex.get().coerceIn(0, MAX_MARKS)
        val marks = ArrayList<CaptureTraceFormatter.TraceMark>(nMarks)
        for (i in 0 until nMarks) {
            marks.add(
                CaptureTraceFormatter.TraceMark(
                    msSinceTap = (markNs[i] - t0) / 1_000_000.0,
                    stage = markStage[i] ?: "?",
                    thread = markThread[i] ?: "?"
                )
            )
        }
        val nSamples = sampleCount.get().coerceIn(0, MAX_SAMPLES)
        val samples = ArrayList<CaptureTraceFormatter.SecondSample>(nSamples)
        for (i in 0 until nSamples) {
            samples.add(
                CaptureTraceFormatter.SecondSample(
                    sec = sSec[i],
                    sensorFps = sSensor[i],
                    drawsFps = sDraws[i],
                    encodedFps = sEnc[i],
                    dropped = sDrop[i],
                    avgDrawCpuMs = sDrawCpuMs[i],
                    avgEncSwapMs = sEncSwapMs[i],
                    maxFrameGapMs = sMaxGapMs[i],
                    mbPerSec = sMbPerSec[i],
                    heapMb = sHeapMb[i],
                    gcCount = sGcCount[i],
                    thermal = sThermal[i]
                )
            )
        }
        val nWd = watchdogCount.get().coerceIn(0, MAX_WATCHDOG)
        val wds = ArrayList<CaptureTraceFormatter.WatchdogDelay>(nWd)
        for (i in 0 until nWd) {
            wds.add(
                CaptureTraceFormatter.WatchdogDelay(
                    msSinceTap = (wdNs[i] - t0) / 1_000_000.0,
                    delayMs = wdDelayMs[i],
                    stage = wdStage[i] ?: "?"
                )
            )
        }

        val dir = tracesDir
        writerExec.execute {
            runCatching {
                val report = CaptureTraceFormatter.formatReport(header, marks, samples, wds, reason)
                val verdict = CaptureTraceFormatter.buildVerdict(header, marks, samples, wds, reason)
                ErebusLogger.i("CaptureTrace", "VERDICT [${header.modeName}/${header.kind}] " + verdict.joinToString(" | "))
                if (dir != null) {
                    if (!dir.exists()) dir.mkdirs()
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val f = File(dir, "capture_${ts}_${header.modeName}_${header.kind}.txt")
                    f.writeText(report, StandardCharsets.UTF_8)
                    pruneOldFiles(dir)
                    ErebusLogger.i("CaptureTrace", "Saved capture report ${f.name} (${report.length} B)")
                }
            }.onFailure { err ->
                ErebusLogger.w("CaptureTrace", "Failed writing capture report: ${err.message}")
            }
        }
    }

    private fun startSamplerThread(pm: PowerManager?) {
        val prev = samplerThread
        prev?.interrupt()
        val t = Thread({
            var sec = 1
            var prevGc = readGcCount()
            try {
                while (active.get() && !Thread.currentThread().isInterrupted) {
                    Thread.sleep(1000L)
                    if (!active.get()) break
                    val idx = sampleCount.getAndIncrement()
                    if (idx >= MAX_SAMPLES) break
                    val sensor = cSensorFrames.getAndSet(0L).toInt()
                    val draws = cDraws.getAndSet(0L).toInt()
                    val enc = cEncoded.getAndSet(0L).toInt()
                    val drop = cDropped.getAndSet(0L).toInt()
                    val drawCpuNs = cDrawCpuNs.getAndSet(0L)
                    val drawCnt = cDrawCpuCount.getAndSet(0L)
                    val encSwapNs = cEncSwapNs.getAndSet(0L)
                    val encCnt = cEncSwapCount.getAndSet(0L)
                    val maxGapNs = cMaxFrameGapNs.getAndSet(0L)
                    val bytes = cBytesWritten.getAndSet(0L)
                    val rt = Runtime.getRuntime()
                    val heapMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()
                    val curGc = readGcCount()
                    val gcDelta = (curGc - prevGc).coerceAtLeast(0)
                    prevGc = curGc
                    val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { pm?.currentThermalStatus ?: 0 }.getOrDefault(0)
                    } else 0

                    sSec[idx] = sec++
                    sSensor[idx] = sensor
                    sDraws[idx] = draws
                    sEnc[idx] = enc
                    sDrop[idx] = drop
                    sDrawCpuMs[idx] = if (drawCnt > 0L) (drawCpuNs / drawCnt.toDouble()) / 1_000_000.0 else 0.0
                    sEncSwapMs[idx] = if (encCnt > 0L) (encSwapNs / encCnt.toDouble()) / 1_000_000.0 else 0.0
                    sMaxGapMs[idx] = maxGapNs / 1_000_000.0
                    sMbPerSec[idx] = bytes / (1024.0 * 1024.0)
                    sHeapMb[idx] = heapMb
                    sGcCount[idx] = gcDelta
                    sThermal[idx] = thermal
                }
            } catch (_: InterruptedException) {
            }
        }, "ErebusTraceSampler").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
        samplerThread = t
    }

    private fun readGcCount(): Int = runCatching {
        Debug.getRuntimeStat("art.gc.gc-count")?.toIntOrNull() ?: 0
    }.getOrDefault(0)

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("capture_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size > MAX_SAVED_FILES) {
            for (i in MAX_SAVED_FILES until files.size) {
                runCatching { files[i].delete() }
            }
        }
    }

    /**
     * Exports the last [maxFiles] capture reports as a ZIP stream. Returns the number of files included.
     */
    fun exportRecentZip(out: OutputStream, maxFiles: Int = 5): Int {
        val dir = tracesDir ?: return 0
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("capture_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(maxFiles)
            ?: emptyList()
        if (files.isEmpty()) return 0
        ZipOutputStream(out).use { zos ->
            val buf = ByteArray(8192)
            for (f in files) {
                zos.putNextEntry(ZipEntry(f.name))
                BufferedInputStream(FileInputStream(f)).use { bis ->
                    var n = bis.read(buf)
                    while (n > 0) {
                        zos.write(buf, 0, n)
                        n = bis.read(buf)
                    }
                }
                zos.closeEntry()
            }
        }
        return files.size
    }
}
