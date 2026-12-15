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
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.erebus.raw.camera.CameraControlParams
import com.erebus.raw.camera.CameraStartupSettings
import com.erebus.raw.camera.CameraSwitchState
import com.erebus.raw.camera.HardwareRawCameraController
import com.erebus.raw.camera.LensSwitchStateMachine
import com.erebus.raw.camera.LensSwitchTarget
import com.erebus.raw.camera.LensSwitchTelemetry
import com.erebus.raw.camera.LensSwitchTimingSample
import com.erebus.raw.camera.NativeCamera
import com.erebus.raw.camera.NativeCameraManager
import com.erebus.raw.camera.SwitchAction
import com.erebus.raw.capability.CameraCapabilityProbe
import com.erebus.raw.capability.DeviceCapabilityReport
import com.erebus.raw.cinema.CaptureMode
import com.erebus.raw.cinema.CinemaUiState
import com.erebus.raw.cinema.ControlStateKind
import com.erebus.raw.cinema.LogProfileMath
import com.erebus.raw.cinema.LookCardBitmapPair
import com.erebus.raw.cinema.LookThumbnailGenerator
import com.erebus.raw.cinema.ParameterTile
import com.erebus.raw.cinema.PhotoFilterCatalog
import com.erebus.raw.cinema.PreviewCurve
import com.erebus.raw.cinema.ReferencePhotoId
import com.erebus.raw.diagnostics.DngTagInspector
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.processor.NativeDngConverterListener
import com.erebus.raw.processor.NativeProcessor
import com.erebus.raw.recording.GyroRecorder
import com.erebus.raw.recording.PreRecordChecker
import com.erebus.raw.ui.TextFitHelper
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class DiagStatus {
    PENDING,
    RUNNING,
    PASS,
    WARN,
    FAIL
}

data class DiagCheckRow(
    val id: String,
    val title: String,
    var status: DiagStatus = DiagStatus.PENDING,
    var detail: String = "Waiting"
)

/**
 * First-run hardware & pipeline verification console with a single "RUN SELF-TEST" action.
 */
class DiagnosticsActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DiagnosticsActivity"
        private const val SELF_TEST_DURATION_MS = 5000L
        private const val RING_BUFFER_BYTES = 128L * 1024L * 1024L

        init {
            System.loadLibrary("native-camera-host")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor()

    private fun isActivityStoppedOrDead(): Boolean = isDestroyed || isFinishing

    private fun runInBackground(task: () -> Unit) {
        if (isActivityStoppedOrDead() || workerExecutor.isShutdown) return
        runCatching {
            workerExecutor.execute {
                if (!isActivityStoppedOrDead()) {
                    task()
                }
            }
        }
    }

    private fun postToMainIfAlive(task: () -> Unit) {
        if (isActivityStoppedOrDead()) return
        mainHandler.post {
            if (!isActivityStoppedOrDead()) {
                task()
            }
        }
    }
    private val running = AtomicBoolean(false)

    private lateinit var overallBadge: TextView
    private lateinit var runSelfTestBtn: TextView
    private lateinit var exportReportBtn: TextView
    private lateinit var exportDiagLogsBtn: TextView
    private lateinit var diagCloseBtn: TextView
    private lateinit var diagBodyContainer: LinearLayout
    private lateinit var diagChecksScroll: View
    private lateinit var diagBodyDivider: View
    private lateinit var checksContainer: LinearLayout
    private lateinit var reportOutputText: TextView
    private lateinit var logScroll: ScrollView

    private var latestReportText: String = ""
    private var latestCapabilityReport: DeviceCapabilityReport? = null
    private var exportedReportFile: File? = null

    private val rows = listOf(
        DiagCheckRow("cap", "1. Camera2 / Physical Sensor & LOG Encoder Probe"),
        DiagCheckRow("disk", "2. Storage Write Speed Benchmark"),
        DiagCheckRow("rec", "3. 5s RAW Video + Audio + Gyro Recording"),
        DiagCheckRow("fps", "4. Dropped Frames & Real Written FPS"),
        DiagCheckRow("dng", "5. Single Frame DNG & Crop Tag Verification"),
        DiagCheckRow("mlv", "6. MLV v2.0 Export & Block Header Verification"),
        DiagCheckRow("log", "7. 12 Log Curves / Gamut & Orientation Check"),
        DiagCheckRow("sync", "8. Audio vs Video Sync & .gcsv Validation"),
        DiagCheckRow("wb", "9. White Balance Neutral & Kelvin Round-Trip"),
        DiagCheckRow("lens", "10. Lens Switch Timing & State Machine"),
        DiagCheckRow("textfit", "11. Text Layout Fit & Word-Break Self-Check"),
        DiagCheckRow("controls", "12. Auto / Default / Manual State Machine Check"),
        DiagCheckRow("look", "13. Look Card Reference Photos & Disk Cache")
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        launchSelfTestWorker()
    }

    private val exportReportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runInBackground {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(latestReportText.toByteArray(Charsets.UTF_8))
                    }
                    true
                }.getOrDefault(false)
                postToMainIfAlive {
                    appendLog(if (ok) "Exported self-test report to SAF URI" else "Failed exporting report")
                }
            }
        }
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runInBackground {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        ErebusLogger.exportLogs(out, latestCapabilityReport?.formatTextReport())
                    }
                    true
                }.getOrDefault(false)
                postToMainIfAlive {
                    appendLog(if (ok) "Exported rotating logs to SAF URI" else "Failed exporting logs")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        applyImmersiveSystemBars()

        val logsDir = getExternalFilesDir("logs") ?: File(filesDir, "logs")
        ErebusLogger.init(logsDir)

        overallBadge = findViewById(R.id.diagOverallBadge)
        runSelfTestBtn = findViewById(R.id.runSelfTestBtn)
        exportReportBtn = findViewById(R.id.exportReportBtn)
        exportDiagLogsBtn = findViewById(R.id.exportDiagLogsBtn)
        diagCloseBtn = findViewById(R.id.diagCloseBtn)
        diagBodyContainer = findViewById(R.id.diagBodyContainer)
        diagChecksScroll = findViewById(R.id.diagChecksScroll)
        diagBodyDivider = findViewById(R.id.diagBodyDivider)
        checksContainer = findViewById(R.id.diagChecksContainer)
        reportOutputText = findViewById(R.id.diagReportOutputText)
        logScroll = findViewById(R.id.diagLogScroll)

        TextFitHelper.enforceNoMidWordCut(reportOutputText)
        TextFitHelper.fitWhenLaidOut(runSelfTestBtn, "RUN SELF-TEST", 11f, 11f, maxLines = 2, shortLabel = "SELF-TEST")
        TextFitHelper.fitWhenLaidOut(exportReportBtn, "EXPORT REPORT", 11f, 11f, maxLines = 2, shortLabel = "REPORT")
        TextFitHelper.fitWhenLaidOut(exportDiagLogsBtn, "EXPORT LOGS", 11f, 11f, maxLines = 2, shortLabel = "LOGS")
        TextFitHelper.fitWhenLaidOut(diagCloseBtn, "BACK", 11f, 11f, maxLines = 1)
        applyDiagnosticsOrientationLayout(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)

        renderChecklist()

        runSelfTestBtn.setOnClickListener { onRunSelfTestClicked() }
        exportReportBtn.setOnClickListener {
            runCatching { exportReportLauncher.launch("erebus_selftest_report.txt") }
                .onFailure { appendLog("System file picker unavailable (export report)") }
        }
        exportDiagLogsBtn.setOnClickListener {
            runCatching { exportLogsLauncher.launch("erebus_logs.txt") }
                .onFailure { appendLog("System file picker unavailable (export logs)") }
        }
        diagCloseBtn.setOnClickListener { finish() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveSystemBars()
        applyDiagnosticsOrientationLayout(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun applyDiagnosticsOrientationLayout(isLandscape: Boolean) {
        val density = resources.displayMetrics.density
        diagBodyContainer.orientation = if (isLandscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val divLp = diagBodyDivider.layoutParams as LinearLayout.LayoutParams
        val checksLp = diagChecksScroll.layoutParams as LinearLayout.LayoutParams
        val logLp = logScroll.layoutParams as LinearLayout.LayoutParams
        if (isLandscape) {
            checksLp.width = 0
            checksLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            checksLp.weight = 0.46f
            divLp.width = (1f * density).toInt().coerceAtLeast(1)
            divLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            logLp.width = 0
            logLp.height = LinearLayout.LayoutParams.MATCH_PARENT
            logLp.weight = 0.54f
        } else {
            checksLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            checksLp.height = 0
            checksLp.weight = 0.52f
            divLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            divLp.height = (1f * density).toInt().coerceAtLeast(1)
            logLp.width = LinearLayout.LayoutParams.MATCH_PARENT
            logLp.height = 0
            logLp.weight = 0.48f
        }
        diagChecksScroll.layoutParams = checksLp
        diagBodyDivider.layoutParams = divLp
        logScroll.layoutParams = logLp
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        workerExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun onRunSelfTestClicked() {
        if (running.get()) return
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            launchSelfTestWorker()
        }
    }

    private fun launchSelfTestWorker() {
        if (!running.compareAndSet(false, true)) return
        rows.forEach {
            it.status = DiagStatus.PENDING
            it.detail = "Queued"
        }
        latestReportText = ""
        postToMainIfAlive {
            reportOutputText.text = ""
            runSelfTestBtn.isEnabled = false
            overallBadge.text = "RUNNING"
            overallBadge.setBackgroundColor(ContextCompat.getColor(this, R.color.erebus_amber))
            overallBadge.setTextColor(Color.BLACK)
            renderChecklist()
        }

        runInBackground {
            try {
                executeSelfTestSuite()
            } catch (t: Throwable) {
                ErebusLogger.e(TAG, "Self-test crashed: ${t.message}", t)
                appendLog("FATAL ERROR: ${t.message}")
            } finally {
                running.set(false)
                postToMainIfAlive {
                    runSelfTestBtn.isEnabled = true
                    val hasFail = rows.any { it.status == DiagStatus.FAIL }
                    overallBadge.text = if (hasFail) "FAIL" else "PASS"
                    overallBadge.setBackgroundColor(
                        ContextCompat.getColor(this, if (hasFail) R.color.erebus_red else R.color.erebus_green)
                    )
                    overallBadge.setTextColor(Color.WHITE)
                    renderChecklist()
                }
            }
        }
    }

    private fun executeSelfTestSuite() {
        val diagDir = getExternalFilesDir("diagnostics") ?: File(filesDir, "diagnostics")
        if (!diagDir.exists()) diagDir.mkdirs()

        // 1. Full Capability Probe
        updateRow("cap", DiagStatus.RUNNING, "Scanning Camera2 devices, audio, IMU, GLES...")
        val cap = CameraCapabilityProbe.probe(this, null)
        latestCapabilityReport = cap
        val capText = cap.formatTextReport()
        appendLog(capText)

        val rawSupported = cap.featureGate.rawVideoSupported
        val enc = cap.featureGate.logVideoEncoder
        val encNote = when {
            enc == null -> "logEncoder=NONE"
            enc.hevc10BitSupported -> "log=HEVC-10 (${enc.hevcCodecName ?: "HW"})"
            enc.h264Supported -> "log=AVC-8 fallback (${enc.h264CodecName ?: "SW/HW"})"
            else -> "log=NONE"
        }
        updateRow(
            "cap",
            if (rawSupported) DiagStatus.PASS else DiagStatus.WARN,
            if (rawSupported) {
                "Selected cam=${cap.featureGate.selectedCameraId} size=${cap.featureGate.maxSupportedRawSize} realtime=${cap.featureGate.timestampRealtimeOk} | $encNote"
            } else {
                "No RAW_SENSOR camera; FakeCameraSource exercised | $encNote"
            }
        )

        // 2. Storage Write Speed Benchmark
        updateRow("disk", DiagStatus.RUNNING, "Writing 8MB unbuffered fsync test file...")
        val speedMbSec = PreRecordChecker.benchmarkWriteSpeedMbPerSec(diagDir, 8L * 1024L * 1024L)
        appendLog(String.format(Locale.US, "\nStorage write benchmark: %.2f MB/s in %s", speedMbSec, diagDir.absolutePath))
        updateRow(
            "disk",
            if (speedMbSec >= 10.0) DiagStatus.PASS else DiagStatus.WARN,
            String.format(Locale.US, "%.1f MB/s unbuffered fsync", speedMbSec)
        )

        // 3. Record 5s RAW + Audio + Gyro
        updateRow("rec", DiagStatus.RUNNING, "Capturing 5.0s RAW + WAV + .gcsv test clip...")
        val containerFile = File(diagDir, "self_test_clip.container").apply { delete() }
        val wavFile = File(diagDir, "self_test_clip.wav").apply { delete() }
        val gcsvFile = File(diagDir, "self_test_clip.gcsv").apply { delete() }
        val dngOutFile = File(diagDir, "self_test_frame0.dng").apply { delete() }

        val hasAudioPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var capturedWithHardware = false
        var mgr: NativeCameraManager? = null
        var cam: NativeCamera? = null
        var dummySt: SurfaceTexture? = null
        var dummySurf: Surface? = null
        var gyro: GyroRecorder? = null
        var droppedFrames = 0
        var writtenFrames = 0
        var writtenFps = 0f

        try {
            val sessionListener = object : NativeCamera.CameraSessionListener {
                override fun onCameraStarted() {}
                override fun onCameraDisconnected() { appendLog("WARN: Camera disconnected during self-test") }
                override fun onCameraError(error: Int) { appendLog("ERROR: Camera2 error=$error during self-test") }
                override fun onCameraSessionStateChanged(state: NativeCamera.CameraState?) {}
                override fun onCameraExposureStatus(iso: Int, exposureTime: Long) {}
                override fun onCameraAutoFocusStateChanged(state: NativeCamera.CameraFocusState?, focusDistance: Float) {}
                override fun onCameraAutoExposureStateChanged(state: NativeCamera.CameraExposureState?) {}
                override fun onCameraHdrImageCaptureProgress(progress: Int) {}
                override fun onCameraHdrImageCaptureFailed() {}
                override fun onCameraHdrImageCaptureCompleted() {}
                override fun onMemoryAdjusting() {}
                override fun onMemoryStable() {}
            }
            val nativeCam = NativeCamera(sessionListener)
            cam = nativeCam

            if (rawSupported && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                mgr = NativeCameraManager()
                val infos = mgr.supportedCameras?.toList() ?: emptyList()
                val chosen = infos.firstOrNull { it.cameraId == cap.featureGate.selectedCameraId } ?: infos.firstOrNull()
                if (chosen != null) {
                    dummySt = SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
                    dummySurf = Surface(dummySt)
                    nativeCam.startCapture(
                        chosen,
                        dummySurf,
                        true,
                        false,
                        false,
                        CameraStartupSettings(false, 400, 20_833_333L, 24, false, true),
                        RING_BUFFER_BYTES
                    )
                    capturedWithHardware = true
                }
            }

            if (!capturedWithHardware) {
                nativeCam.startFakeCapture(640, 360, 24.0, 0, RING_BUFFER_BYTES)
            }

            // Warmup sensor stream briefly so buffers populate
            Thread.sleep(600L)

            val vPfd = ParcelFileDescriptor.open(
                containerFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            )
            val aPfd = if (hasAudioPerm) {
                ParcelFileDescriptor.open(
                    wavFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            } else null

            gyro = GyroRecorder(this).also { g ->
                g.start(FileOutputStream(gcsvFile), cap.featureGate.timestampRealtimeOk || !capturedWithHardware, !capturedWithHardware)
            }

            nativeCam.streamToFileWithMetadata(
                intArrayOf(vPfd.detachFd()),
                aPfd?.detachFd() ?: -1,
                -1,
                2,
                "{\"selfTest\":true}"
            )

            Thread.sleep(SELF_TEST_DURATION_MS)

            val stats = nativeCam.videoRecordingStats
            if (stats != null) {
                droppedFrames = stats.droppedFrames
                writtenFrames = stats.writtenFrames
                writtenFps = stats.fps
            }
            nativeCam.endStream()
            gyro.stop()
            gyro = null

            updateRow(
                "rec",
                DiagStatus.PASS,
                "${if (capturedWithHardware) "Camera2" else "FakeCamera"} 5s recorded (${containerFile.length() / 1024} KB)"
            )
        } catch (t: Throwable) {
            appendLog("FAIL recording test: ${t.message}")
            updateRow("rec", DiagStatus.FAIL, "Capture failed: ${t.message}")
        } finally {
            runCatching { gyro?.stop() }
            runCatching { cam?.stopCapture(); cam?.close() }
            runCatching { mgr?.close() }
            runCatching { dummySurf?.release() }
            runCatching { dummySt?.release() }
        }

        // 4. Dropped frames & real fps verification via ContainerMetadata
        updateRow("fps", DiagStatus.RUNNING, "Inspecting recorded container index & timestamps...")
        var containerFps = 0f
        var containerFrames = 0
        var containerDurationMs = 0f
        if (containerFile.isFile && containerFile.length() > 0L) {
            runCatching {
                val pfd = ParcelFileDescriptor.open(containerFile, ParcelFileDescriptor.MODE_READ_ONLY)
                pfd.use {
                    val meta = NativeProcessor().getRawVideoMetadata(intArrayOf(it.detachFd()))
                    if (meta != null) {
                        containerFps = meta.frameRate
                        containerFrames = meta.numFrames
                        containerDurationMs = meta.durationMs
                    }
                }
            }
        }
        val effectiveFrames = if (containerFrames > 0) containerFrames else writtenFrames
        val effectiveFps = if (containerFps > 0f) containerFps else writtenFps
        appendLog(
            String.format(
                Locale.US,
                "Capture stats: frames=%d durationMs=%.1f realFps=%.2f dropped=%d",
                effectiveFrames,
                containerDurationMs,
                effectiveFps,
                droppedFrames
            )
        )
        val fpsStatus = when {
            effectiveFrames <= 0 -> DiagStatus.FAIL
            droppedFrames > 0 -> DiagStatus.WARN
            else -> DiagStatus.PASS
        }
        updateRow(
            "fps",
            fpsStatus,
            String.format(Locale.US, "frames=%d realFps=%.2f dropped=%d", effectiveFrames, effectiveFps, droppedFrames)
        )

        // 5. Export 1 DNG with non-destructive crop & inspect metadata tags
        updateRow("dng", DiagStatus.RUNNING, "Exporting frame 0 DNG & verifying CinemaDNG + crop tags...")
        val mlvOutFile = File(diagDir, "self_test_clip.MLV").apply { delete() }
        if (containerFile.isFile && effectiveFrames > 0) {
            runCatching {
                val readPfd = ParcelFileDescriptor.open(containerFile, ParcelFileDescriptor.MODE_READ_ONLY)
                val listener = object : NativeDngConverterListener {
                    override fun onNeedFd(frameNumber: Int): Int {
                        val outPfd = ParcelFileDescriptor.open(
                            dngOutFile,
                            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                        )
                        return outPfd.detachFd()
                    }
                    override fun onProgressUpdate(progress: Int): Boolean = true
                    override fun onCompleted() {}
                    override fun onAttemptingRecovery() {}
                    override fun onError(error: String?) { appendLog("DNG export error: $error") }
                }
                NativeProcessor().processRawVideoWithCrop(
                    intArrayOf(readPfd.detachFd()),
                    0,
                    false,
                    false,
                    0,
                    0,
                    16,
                    16,
                    256,
                    144,
                    false,
                    listener
                )
            }.onFailure {
                appendLog("DNG export exception: ${it.message}")
            }
        }

        val dngReport = if (dngOutFile.isFile && dngOutFile.length() > 128L) {
            DngTagInspector.inspectDng(dngOutFile)
        } else null
        appendLog("Exported DNG check: ${dngReport?.summary() ?: "NOT GENERATED"}")
        updateRow(
            "dng",
            when {
                dngReport == null -> DiagStatus.FAIL
                dngReport.allRequiredTagsPresent() -> DiagStatus.PASS
                else -> DiagStatus.WARN
            },
            dngReport?.summary() ?: "DNG file missing"
        )

        // 6. Export MLV v2.0 & validate blocks (MLVI, RAWI, IDNT, RTCI, EXPO, WBAL, VIDF, WAVI/AUDF, XREF)
        updateRow("mlv", DiagStatus.RUNNING, "Exporting MLV v2.0 clip & verifying headers...")
        var mlvOk = false
        val foundTags = linkedSetOf<String>()
        if (containerFile.isFile && effectiveFrames > 0) {
            runCatching {
                ParcelFileDescriptor.open(containerFile, ParcelFileDescriptor.MODE_READ_ONLY).use { vidPfd ->
                    val audPfd = if (wavFile.isFile && wavFile.length() > 44L) {
                        ParcelFileDescriptor.open(wavFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    } else null
                    try {
                        val mlvListener = object : NativeDngConverterListener {
                            override fun onNeedFd(chunkIndex: Int): Int {
                                val target = if (chunkIndex <= 0) mlvOutFile
                                else File(diagDir, String.format(Locale.US, "self_test_clip.M%02d", chunkIndex - 1))
                                val outPfd = ParcelFileDescriptor.open(
                                    target,
                                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                                )
                                return outPfd.detachFd()
                            }
                            override fun onProgressUpdate(progress: Int): Boolean = true
                            override fun onCompleted() {}
                            override fun onAttemptingRecovery() {}
                            override fun onError(error: String?) { appendLog("MLV export error: $error") }
                        }
                        val exported = NativeProcessor().processRawVideoToMlv(
                            intArrayOf(vidPfd.detachFd()),
                            audPfd?.fd ?: -1,
                            0,
                            minOf(effectiveFrames - 1, 11),
                            16,
                            16,
                            256,
                            144,
                            false,
                            mlvListener
                        )
                        if (exported && mlvOutFile.isFile && mlvOutFile.length() >= 52L) {
                            RandomAccessFile(mlvOutFile, "r").use { raf ->
                                val len = raf.length()
                                var pos = 0L
                                val hdr = ByteArray(8)
                                while (pos + 16L <= len && foundTags.size < 32) {
                                    raf.seek(pos)
                                    raf.readFully(hdr)
                                    val tag = String(hdr, 0, 4, Charsets.US_ASCII)
                                    val bSize = ((hdr[4].toInt() and 0xFF)) or
                                        ((hdr[5].toInt() and 0xFF) shl 8) or
                                        ((hdr[6].toInt() and 0xFF) shl 16) or
                                        ((hdr[7].toInt() and 0xFF) shl 24)
                                    foundTags.add(tag)
                                    if (bSize < 16) break
                                    pos += bSize.toLong()
                                }
                            }
                            val req = listOf("MLVI", "RTCI", "IDNT", "RAWI", "EXPO", "WBAL", "VIDF", "XREF")
                            mlvOk = req.all { foundTags.contains(it) }
                        }
                    } finally {
                        audPfd?.close()
                    }
                }
            }.onFailure {
                appendLog("MLV export exception: ${it.message}")
            }
        }
        val mlvSummary = "bytes=${mlvOutFile.length()} tags=${foundTags.joinToString(", ")}"
        appendLog("Exported MLV check: $mlvSummary")
        updateRow(
            "mlv",
            if (mlvOk) DiagStatus.PASS else DiagStatus.FAIL,
            mlvSummary
        )

        // 7. 12 Log curves whitepaper check + MediaCodec Log Video capability
        updateRow("log", DiagStatus.RUNNING, "Verifying 12 Log curves & MediaCodec Log Video readiness...")
        val curvesOk = PreviewCurve.entries.size == 12 && PreviewCurve.entries.all { curve ->
            val linMid = 0.18f
            val encoded = LogProfileMath.encodeScalar(curve, linMid)
            val roundTrip = LogProfileMath.decodeScalar(curve, encoded)
            encoded.isFinite() && roundTrip.isFinite() && kotlin.math.abs(roundTrip - linMid) < 1e-3f
        }
        val activeEncName = when {
            enc == null -> "unavailable"
            enc.hevc10BitSupported -> enc.hevcCodecName ?: "hevc10"
            enc.h264Supported -> enc.h264CodecName ?: "avc8"
            else -> "unavailable"
        }
        val logSummary = "curves=${PreviewCurve.entries.size} roundTrip=$curvesOk encoder=$activeEncName"
        appendLog("Log profiles check: $logSummary")
        updateRow(
            "log",
            when {
                !curvesOk -> DiagStatus.FAIL
                enc == null || (!enc.hevc10BitSupported && !enc.h264Supported) -> DiagStatus.WARN
                else -> DiagStatus.PASS
            },
            logSummary
        )

        // 8. Audio vs video sync & .gcsv verification
        updateRow("sync", DiagStatus.RUNNING, "Checking WAV timestamps vs video duration & .gcsv...")
        val wavReport = if (wavFile.isFile) DngTagInspector.inspectWav(wavFile) else null
        val gcsvReport = if (gcsvFile.isFile) DngTagInspector.inspectGcsv(gcsvFile) else null
        val videoSec = if (containerDurationMs > 0f) containerDurationMs / 1000.0 else (SELF_TEST_DURATION_MS / 1000.0)
        val audioOk = wavReport != null && wavReport.valid && DngTagInspector.audioSyncOk(wavReport.durationSec, videoSec, toleranceSec = 0.5)
        val gcsvOk = gcsvReport != null && gcsvReport.validHeader && gcsvReport.sampleCount > 0 && gcsvReport.strictlyMonotonicTimestamps
        val syncSummary = String.format(
            Locale.US,
            "wav=%s (%.2fs vs vid %.2fs) | gcsv=%s (%d samples monotonic=%s)",
            if (!hasAudioPerm) "NO_PERM" else if (audioOk) "OK" else "DRIFT/FAIL",
            wavReport?.durationSec ?: 0.0,
            videoSec,
            if (gcsvOk) "OK" else "FAIL",
            gcsvReport?.sampleCount ?: 0,
            gcsvReport?.strictlyMonotonicTimestamps ?: false
        )
        appendLog("Sync & IMU check: $syncSummary")
        updateRow(
            "sync",
            when {
                !gcsvOk -> DiagStatus.FAIL
                hasAudioPerm && !audioOk -> DiagStatus.WARN
                else -> DiagStatus.PASS
            },
            syncSummary
        )

        // 9. White balance neutral & Kelvin round-trip test using probed sensor matrices
        updateRow("wb", DiagStatus.RUNNING, "Verifying Kelvin -> Neutral -> Kelvin (2500K..10000K) & tint...")
        val wbCam = cap.cameras.firstOrNull { it.cameraId == cap.featureGate.selectedCameraId }
            ?: cap.cameras.firstOrNull { it.supportsRawSensor }
        val wbMatrices = wbCam?.colorMatrices ?: com.erebus.raw.cinema.ExposureMath.FAKE_CAMERA_COLOR_MATRICES
        var maxErrPct = 0.0
        var monotonicOk = true
        var prevGainR = -1f
        var prevGainB = Float.MAX_VALUE
        for (k in 2500..10000 step 250) {
            val neutral = com.erebus.raw.cinema.ExposureMath.kelvinAndTintToCameraAsShotNeutral(k, 0f, wbMatrices)
            val gains = com.erebus.raw.cinema.ExposureMath.asShotNeutralToRgbGains(neutral)
            val (backK, _) = com.erebus.raw.cinema.ExposureMath.cameraNeutralToKelvinAndTint(neutral, wbMatrices)
            val errPct = kotlin.math.abs(backK - k).toDouble() / k.toDouble() * 100.0
            if (errPct > maxErrPct) maxErrPct = errPct
            if (gains[0] <= prevGainR || gains[2] >= prevGainB) {
                monotonicOk = false
            }
            prevGainR = gains[0]
            prevGainB = gains[2]
        }
        val n3200 = com.erebus.raw.cinema.ExposureMath.kelvinAndTintToCameraAsShotNeutral(3200, 0f, wbMatrices)
        val g3200 = com.erebus.raw.cinema.ExposureMath.asShotNeutralToRgbGains(n3200)
        val n5600 = com.erebus.raw.cinema.ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, 0f, wbMatrices)
        val g5600 = com.erebus.raw.cinema.ExposureMath.asShotNeutralToRgbGains(n5600)
        val coolDirOk = (g3200[2] / g3200[0]) > (g5600[2] / g5600[0])
        val wbOk = maxErrPct < 1.0 && monotonicOk && coolDirOk
        val wbSummary = String.format(
            Locale.US,
            "cam=%s maxErr=%.3f%% monotonic=%s 3200K_bluer=%s n5600=[%.3f,1,%.3f] n3200=[%.3f,1,%.3f]",
            wbCam?.cameraId ?: "fake",
            maxErrPct,
            monotonicOk,
            coolDirOk,
            n5600[0], n5600[2],
            n3200[0], n3200[2]
        )
        appendLog("White balance check: $wbSummary")
        updateRow(
            "wb",
            if (wbOk) DiagStatus.PASS else DiagStatus.FAIL,
            wbSummary
        )

        // 10. Lens switch state machine & real sensor timing check
        updateRow("lens", DiagStatus.RUNNING, "Verifying lens state machine & measuring switch phases...")
        val sm = LensSwitchStateMachine()
        val fakeA = LensSwitchTarget("0", roleLabel = "Main")
        val fakeB = LensSwitchTarget("1", roleLabel = "Front")
        val fakeC = LensSwitchTarget("2", parentLogicalCameraId = "5", roleLabel = "Ultra wide")
        val fakeD = LensSwitchTarget("0", parentLogicalCameraId = "5", roleLabel = "Main")
        val smOk = (sm.requestSwitch(fakeA) is SwitchAction.OpenDevice) &&
            (sm.requestSwitch(fakeB) is SwitchAction.Coalesced) &&
            (sm.requestSwitch(fakeC) is SwitchAction.Coalesced) &&
            (sm.onDeviceOpened() is SwitchAction.ConfigureSession) &&
            ((sm.onFirstFrameRendered() as? SwitchAction.CloseDeviceFirst)?.nextTarget == fakeC) &&
            (sm.onDeviceClosed() is SwitchAction.OpenDevice) &&
            (sm.onDeviceOpened() is SwitchAction.ConfigureSession) &&
            (sm.onFirstFrameRendered() is SwitchAction.Noop) &&
            (sm.requestSwitch(fakeD) is SwitchAction.ReconfigurePhysical) &&
            (sm.onFirstFrameRendered() is SwitchAction.Noop) &&
            (sm.state == CameraSwitchState.STREAMING)

        val hasCamPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val rawLenses = cap.cameras.filter { it.supportsRawSensor && !it.hiddenFromLensRow }
        val liveSummaryPrior = LensSwitchTelemetry.summary()
        val benchmarkSamples = mutableListOf<LensSwitchTimingSample>()
        var switchErr: String? = null
        if (hasCamPerm && rawLenses.isNotEmpty()) {
            val sequence = if (rawLenses.size >= 2) {
                listOf(rawLenses[0], rawLenses[1], rawLenses[0], rawLenses[1], rawLenses[0])
            } else {
                listOf(rawLenses[0], rawLenses[0])
            }
            var stepLatch: CountDownLatch? = null
            var stepErr: String? = null
            var diagCtrl: HardwareRawCameraController? = null
            try {
                diagCtrl = HardwareRawCameraController(
                    context = this,
                    onPipelinePrepared = { _, _ -> },
                    onFirstFrameReady = { _, sample ->
                        benchmarkSamples.add(sample)
                        stepLatch?.countDown()
                    },
                    onSwitchStarted = {},
                    onFatalCameraError = { err ->
                        stepErr = err
                        stepLatch?.countDown()
                    },
                    onExposureUpdate = { _, _, _ -> },
                    onNativeFrameAvailable = {}
                )
                diagCtrl.updateCachedCapabilities(cap.cameras, 256L * 1024L * 1024L)
                for (i in sequence.indices) {
                    val camItem = sequence[i]
                    val forceReopen = (i > 0 && camItem.cameraId == sequence[i - 1].cameraId)
                    val latch = CountDownLatch(1)
                    stepLatch = latch
                    diagCtrl.requestLens(
                        camCap = camItem,
                        roleLabel = if (camItem.lensFacing == "FRONT") "Front" else "Main",
                        bitsPerPixel = 10,
                        requestedWidth = 0,
                        requestedHeight = 0,
                        controls = CameraControlParams(),
                        forceReopen = forceReopen
                    )
                    if (!latch.await(6000L, TimeUnit.MILLISECONDS)) {
                        switchErr = "Switch step $i timed out (>6s)"
                        break
                    }
                    if (stepErr != null) {
                        switchErr = stepErr
                        break
                    }
                }
            } finally {
                runCatching { diagCtrl?.shutdown() }
            }
        }
        val warmTotals = benchmarkSamples.drop(1).filter { it.success }.map { it.totalMs }.sorted()
        val medMs = if (warmTotals.isNotEmpty()) warmTotals[warmTotals.size / 2] else (benchmarkSamples.firstOrNull()?.totalMs ?: 0L)
        val worstMs = warmTotals.maxOrNull() ?: (benchmarkSamples.maxOfOrNull { it.totalMs } ?: 0L)
        val lensSummary = buildString {
            append("sm=$smOk")
            if (benchmarkSamples.isNotEmpty()) {
                append(" | liveRuns=${benchmarkSamples.size} med=${medMs}ms worst=${worstMs}ms")
                benchmarkSamples.drop(1).lastOrNull()?.let { s ->
                    append(" last=(c=${s.closeMs} o=${s.openMs} cfg=${s.configureMs} ff=${s.firstFrameMs}ms reuse=${s.reusedImageReader})")
                }
            }
            if (liveSummaryPrior.count > 0) {
                append(" | session(n=${liveSummaryPrior.count} med=${liveSummaryPrior.medianMs}ms p95=${liveSummaryPrior.p95Ms}ms worst=${liveSummaryPrior.worstMs}ms fail=${liveSummaryPrior.failures})")
            }
            if (switchErr != null) {
                append(" | err=$switchErr")
            }
        }
        appendLog("Lens switch check: $lensSummary")
        updateRow(
            "lens",
            when {
                !smOk || switchErr != null -> DiagStatus.FAIL
                hasCamPerm && rawLenses.isNotEmpty() && worstMs > 1500L -> DiagStatus.WARN
                else -> DiagStatus.PASS
            },
            lensSummary
        )

        // 11. Text Layout Fit & Word-Break Self-Check
        updateRow("textfit", DiagStatus.RUNNING, "Auditing active screen views and progressive short-label fit...")
        val fitLatch = CountDownLatch(1)
        var hierarchyViolations: List<TextFitHelper.TextFitViolation> = emptyList()
        postToMainIfAlive {
            val root = window.decorView.findViewById<View>(android.R.id.content) ?: window.decorView
            val vto = root.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (root.viewTreeObserver.isAlive) {
                            root.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        hierarchyViolations = TextFitHelper.auditViewHierarchy("Diagnostics", root)
                        fitLatch.countDown()
                        return true
                    }
                })
                root.requestLayout()
                root.invalidate()
            } else {
                hierarchyViolations = TextFitHelper.auditViewHierarchy("Diagnostics", root)
                fitLatch.countDown()
            }
        }
        fitLatch.await(3000L, TimeUnit.MILLISECONDS)
        val policyOk = TextFitHelper.shortLabelFor("Shutter angle") == "Shutter" &&
            TextFitHelper.shortLabelFor("White balance") == "WB" &&
            TextFitHelper.shortLabelFor("Frame rate") == "FPS"
        val textFitOk = policyOk && hierarchyViolations.isEmpty()
        val textFitDetail = if (textFitOk) {
            "0 ellipsis / 0 mid-word breaks / all views in bounds; short-label policy verified"
        } else {
            "policy=$policyOk violations=${hierarchyViolations.size}: ${hierarchyViolations.firstOrNull()}"
        }
        appendLog("Text fit check: $textFitDetail")
        updateRow("textfit", if (textFitOk) DiagStatus.PASS else DiagStatus.FAIL, textFitDetail)

        // 12. Auto / Default / Manual state machine check
        updateRow("controls", DiagStatus.RUNNING, "Verifying value-derived Auto / Default / Manual states and resets...")
        val s0 = CinemaUiState(captureMode = CaptureMode.RAW_VIDEO)
        val videoDefaultOk = s0.controlState(ParameterTile.EI) == ControlStateKind.AUTO &&
            s0.controlState(ParameterTile.SHUTTER) == ControlStateKind.DEFAULT &&
            s0.controlState(ParameterTile.WB) == ControlStateKind.AUTO &&
            s0.controlState(ParameterTile.FOCUS) == ControlStateKind.AUTO &&
            s0.controlState(ParameterTile.TINT) == ControlStateKind.DEFAULT
        val s1 = s0.withShutterAngle(90.0, 10_416_667L)
        val shutterChangedManual = s1.controlState(ParameterTile.SHUTTER) == ControlStateKind.MANUAL &&
            s1.controlState(ParameterTile.EI) == ControlStateKind.AUTO
        val s2 = s1.withShutterAngle(180.0, 20_833_333L)
        val shutterReturnedDefault = s2.controlState(ParameterTile.SHUTTER) == ControlStateKind.DEFAULT &&
            s2.autoExposure
        val s3 = s0.withWbAndTint(auto = false, kelvin = 5600, tintVal = 12f, kelvinEdited = false)
            .withWbAndTint(auto = false, kelvin = 5600, tintVal = 0f, kelvinEdited = false)
        val tintReturnedDefault = s3.controlState(ParameterTile.TINT) == ControlStateKind.DEFAULT &&
            s3.controlState(ParameterTile.WB) == ControlStateKind.AUTO
        val ctrlOk = videoDefaultOk && shutterChangedManual && shutterReturnedDefault && tintReturnedDefault
        val ctrlDetail = "default=$videoDefaultOk shutterRoundTrip=${shutterChangedManual && shutterReturnedDefault} tintRoundTrip=$tintReturnedDefault"
        appendLog("Controls state check: $ctrlDetail")
        updateRow("controls", if (ctrlOk) DiagStatus.PASS else DiagStatus.FAIL, ctrlDetail)

        // 13. Look Card Reference Photos, GPU/LUT Disk Cache & Rec.709 vs Flat check
        updateRow("look", DiagStatus.RUNNING, "Verifying CC0 reference photos, off-thread render, and Rec.709/flat cache...")
        var assetsDecodedCount = 0
        for (refPhoto in ReferencePhotoId.entries) {
            val bmp = runCatching { assets.open(refPhoto.assetPath).use { BitmapFactory.decodeStream(it) } }.getOrNull()
            if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                assetsDecodedCount++
                bmp.recycle()
            }
        }
        val licensesOk = runCatching {
            assets.open("ref_photos/ASSETS_LICENSES.txt").bufferedReader().use { it.readText() }.contains("CC0")
        }.getOrDefault(false)
        val luts = LookThumbnailGenerator.listPersistedAndBundledLuts(this)
        val lookLatch = CountDownLatch(1)
        var renderedMap: Map<String, LookCardBitmapPair> = emptyMap()
        LookThumbnailGenerator.preRenderAllForPhotoAsync(
            context = this,
            photoId = ReferencePhotoId.FRUIT,
            activeLogCurve = PreviewCurve.ARRI_LOGC3,
            importedLuts = luts,
            filterSubset = PhotoFilterCatalog.FILTERS.take(1)
        ) { result ->
            renderedMap = result
            lookLatch.countDown()
        }
        val completed = lookLatch.await(25_000L, TimeUnit.MILLISECONDS)
        val logC3Key = LookThumbnailGenerator.curveLookId(PreviewCurve.ARRI_LOGC3)
        val sLog3Key = LookThumbnailGenerator.curveLookId(PreviewCurve.SONY_SLOG3)
        val logC3Pair = renderedMap[logC3Key]
        val sLog3Pair = renderedMap[sLog3Key]
        val cDir = LookThumbnailGenerator.cacheDir(this)
        val recFileExists = File(
            cDir,
            LookThumbnailGenerator.cacheFileName(logC3Key, LookThumbnailGenerator.LOOK_VERSION.toString(), ReferencePhotoId.FRUIT.id, isFlat = false)
        ).isFile
        val flatFileExists = File(
            cDir,
            LookThumbnailGenerator.cacheFileName(logC3Key, LookThumbnailGenerator.LOOK_VERSION.toString(), ReferencePhotoId.FRUIT.id, isFlat = true)
        ).isFile
        val firstLutPair = luts.firstOrNull()?.let { renderedMap[it.id] }
        val samplePts = listOf(40 to 40, 78 to 70, 110 to 90, 25 to 110)
        val distinctRecVsFlat = logC3Pair != null &&
            logC3Pair.rec709.width == LookThumbnailGenerator.THUMB_WIDTH &&
            logC3Pair.rec709.height == LookThumbnailGenerator.THUMB_HEIGHT &&
            samplePts.any { (x, y) -> logC3Pair.rec709.getPixel(x, y) != logC3Pair.flat.getPixel(x, y) }
        val distinctCurves = logC3Pair != null && sLog3Pair != null &&
            samplePts.any { (x, y) -> logC3Pair.rec709.getPixel(x, y) != sLog3Pair.rec709.getPixel(x, y) }
        val lookOk = completed &&
            assetsDecodedCount == ReferencePhotoId.entries.size &&
            licensesOk &&
            recFileExists && flatFileExists &&
            distinctRecVsFlat && distinctCurves &&
            (luts.isEmpty() || firstLutPair != null)
        val lookDetail = "assets=$assetsDecodedCount/${ReferencePhotoId.entries.size} lic=$licensesOk " +
            "cacheRec=$recFileExists cacheFlat=$flatFileExists rec!=flat=$distinctRecVsFlat " +
            "curvesDiff=$distinctCurves luts=${luts.size} (lutThumb=${firstLutPair != null}) " +
            "cards=${renderedMap.size}"
        appendLog("Look card check: $lookDetail")
        updateRow(
            "look",
            if (lookOk) DiagStatus.PASS else DiagStatus.FAIL,
            "completed=$completed $lookDetail"
        )

        // Auto-save report file
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(diagDir, "erebus_selftest_$ts.txt")
        val fullSummary = buildString {
            appendLine("=== EREBUS RAW SELF-TEST SUMMARY ===")
            for (r in rows) {
                appendLine("[${r.status.name}] ${r.title}: ${r.detail}")
            }
            appendLine()
            appendLine(latestReportText)
        }
        latestReportText = fullSummary
        runCatching {
            outFile.writeText(fullSummary, Charsets.UTF_8)
            exportedReportFile = outFile
            appendLog("\nSaved report: ${outFile.absolutePath}")
        }
    }

    private fun updateRow(id: String, status: DiagStatus, detail: String) {
        if (status == DiagStatus.FAIL || status == DiagStatus.WARN) {
            android.util.Log.i("ErebusDiag", "[${status.name}] $id: $detail")
        }
        rows.firstOrNull { it.id == id }?.let {
            it.status = status
            it.detail = detail
        }
        postToMainIfAlive { renderChecklist() }
    }

    private fun appendLog(line: String) {
        latestReportText += line + "\n"
        postToMainIfAlive {
            reportOutputText.text = latestReportText
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun renderChecklist() {
        checksContainer.removeAllViews()
        for (row in rows) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(12, 10, 12, 10)
                setBackgroundColor(ContextCompat.getColor(context, R.color.erebus_panel_elevated))
            }
            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                text = row.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ContextCompat.getColor(context, R.color.erebus_text_primary))
                TextFitHelper.enforceNoMidWordCut(this)
            }
            val statusTv = TextView(this).apply {
                text = row.status.name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(10, 2, 10, 2)
                TextFitHelper.enforceNoMidWordCut(this)
                setBackgroundColor(
                    ContextCompat.getColor(
                        context,
                        when (row.status) {
                            DiagStatus.PASS -> R.color.erebus_green
                            DiagStatus.WARN, DiagStatus.RUNNING -> R.color.erebus_amber
                            DiagStatus.FAIL -> R.color.erebus_red
                            DiagStatus.PENDING -> R.color.erebus_border
                        }
                    )
                )
                setTextColor(
                    if (row.status == DiagStatus.PASS || row.status == DiagStatus.FAIL) Color.WHITE else Color.BLACK
                )
            }
            topLine.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            topLine.addView(statusTv)

            val detailTv = TextView(this).apply {
                text = row.detail
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setPadding(0, 4, 0, 0)
                setTextColor(ContextCompat.getColor(context, R.color.erebus_text_secondary))
                TextFitHelper.enforceNoMidWordCut(this)
            }

            container.addView(topLine)
            container.addView(detailTv)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 }
            checksContainer.addView(container, lp)
        }
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
