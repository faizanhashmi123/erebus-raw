/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Surface
import com.erebus.raw.capability.LogEncoderCapability
import com.erebus.raw.cinema.PreviewCurve
import com.erebus.raw.logging.ErebusLogger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Hardware-gated MediaCodec + MediaMuxer recorder for LOG VIDEO mode.
 * Encodes GPU-graded RAW output from a shared EGL Surface into HEVC 10-bit when supported,
 * falling back to H.264 8-bit with an explicit warning if 10-bit HEVC is unavailable or rejected.
 */
class LogVideoRecorder {

    companion object {
        private const val TAG = "LogVideoRecorder"
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHANNEL_COUNT = 2
        private const val AUDIO_BITRATE = 192_000

        fun computeTargetBitrate(w: Int, h: Int, fps: Double): Int {
            val pixelsPerSec = w.toDouble() * h.toDouble() * fps.coerceIn(24.0, 120.0)
            // High-grade ~0.35 bits per pixel compressed log target, clamped cleanly between 15 and 100 Mbps
            return (pixelsPerSec * 0.35).toInt().coerceIn(15_000_000, 100_000_000)
        }

        fun estimateEncodedBytesPerSecond(
            w: Int,
            h: Int,
            fps: Double,
            requestedBitrateMbps: Int,
            includeAudio: Boolean
        ): Double {
            val videoBps = if (requestedBitrateMbps > 0) {
                requestedBitrateMbps.toDouble() * 1_000_000.0
            } else {
                computeTargetBitrate(w, h, fps).toDouble()
            }
            val audioBps = if (includeAudio) AUDIO_BITRATE.toDouble() else 0.0
            return (videoBps + audioBps) / 8.0
        }
    }

    data class StartResult(
        val inputSurface: Surface,
        val codecMime: String,
        val codecName: String?,
        val bitDepth: Int,
        val fallbackUsed: Boolean,
        val fallbackReason: String?,
        val claimedColorStandard: String,
        val claimedColorTransfer: String,
        val startMonoNs: Long,
        val audioActive: Boolean = false
    )

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var legacyTempFile: File? = null

    private var inputSurface: Surface? = null
    private var videoDrainThread: Thread? = null
    private var audioCaptureThread: Thread? = null
    private var audioDrainThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val muxerLock = Object()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var expectAudioTrack = false
    private var muxerStarted = false
    private var firstPresentationUs = -1L
    private val encodedFrames = AtomicLong(0L)
    private val submittedFrames = AtomicLong(0L)
    private val droppedFramesCount = AtomicLong(0L)
    private val writeError = AtomicBoolean(false)
    @Volatile
    private var peakAudioLevelNorm: Float = 0f
    @Volatile
    private var lastSubmittedWallNs = 0L
    @Volatile
    private var targetFpsForDrops = 24.0
    @Volatile
    private var configuredColorStandard = -1
    @Volatile
    private var configuredColorTransfer = -1
    @Volatile
    private var configuredColorRange = -1
    private data class QueuedSample(val isVideo: Boolean, val data: ByteArray, val info: MediaCodec.BufferInfo)
    private val preMuxQueue = ArrayList<QueuedSample>(64)

    private fun applyRealtimeEncoderHints(fmt: MediaFormat, fpsInt: Int) {
        runCatching { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0) }
            .onFailure { ErebusLogger.w(TAG, "KEY_PRIORITY unsupported: ${it.message}") }
        runCatching { fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fpsInt) }
            .onFailure { ErebusLogger.w(TAG, "KEY_OPERATING_RATE unsupported: ${it.message}") }
        runCatching {
            fmt.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }.onFailure { ErebusLogger.w(TAG, "KEY_BITRATE_MODE unsupported: ${it.message}") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { fmt.setInteger(MediaFormat.KEY_LATENCY, 1) }
                .onFailure { ErebusLogger.w(TAG, "KEY_LATENCY unsupported: ${it.message}") }
        }
    }

    private fun configureEncoderWithOptionalHints(
        codec: MediaCodec,
        baseFmt: MediaFormat,
        fpsInt: Int
    ) {
        val withHints = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaFormat(baseFmt)
        } else {
            baseFmt
        }
        applyRealtimeEncoderHints(withHints, fpsInt)
        try {
            codec.configure(withHints, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (err: Throwable) {
            if (withHints !== baseFmt) {
                ErebusLogger.w(TAG, "Encoder rejected realtime hints (${err.message}); resetting and retrying base format")
                runCatching { codec.reset() }
                codec.configure(baseFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } else {
                throw err
            }
        }
    }

    fun start(
        context: Context,
        pfd: ParcelFileDescriptor,
        capability: LogEncoderCapability,
        width: Int,
        height: Int,
        fps: Double,
        curve: PreviewCurve,
        recordAudio: Boolean,
        audioDeviceId: Int,
        codecId: String = "hevc10",
        requestedBitDepth: Int = 10,
        requestedBitrateMbps: Int = 0,
        allowFallback: Boolean = false
    ): StartResult {
        stop()
        outputPfd = pfd
        submittedFrames.set(0L)
        droppedFramesCount.set(0L)
        writeError.set(false)
        lastSubmittedWallNs = 0L
        configuredColorStandard = -1
        configuredColorTransfer = -1
        configuredColorRange = -1
        targetFpsForDrops = fps.coerceAtLeast(1.0)

        // 16-pixel alignment required by Qualcomm HEVC Main10 hardware encoder
        val safeW = ((width / 16) * 16).coerceAtLeast(16)
        val safeH = ((height / 16) * 16).coerceAtLeast(16)
        val fpsInt = fps.roundToInt().coerceIn(24, 240)
        val bitrate = if (requestedBitrateMbps > 0) {
            (requestedBitrateMbps.toLong() * 1_000_000L).coerceIn(5_000_000L, 200_000_000L).toInt()
        } else {
            computeTargetBitrate(safeW, safeH, fps)
        }

        var chosenMime = MediaFormat.MIMETYPE_VIDEO_HEVC
        var chosenName = capability.hevcCodecName
        var bitDepth = requestedBitDepth
        var fallbackUsed = false
        var fallbackReason: String? = null

        var codec: MediaCodec? = null
        var surface: Surface? = null

        val wantHevc10 = (codecId == "hevc10" || requestedBitDepth >= 10)
        val wantHevc8 = (codecId == "hevc8")
        val wantH264 = (codecId == "h264")

        if (wantHevc10) {
            if (!capability.hevc10BitSupported) {
                if (!allowFallback) {
                    runCatching { pfd.close() }
                    outputPfd = null
                    throw IllegalStateException("10-bit HEVC Main10 encoder is not supported on this device")
                }
                fallbackUsed = true
                fallbackReason = "HEVC 10-bit Surface encoder unsupported on device; using H.264 8-bit"
            } else {
                runCatching {
                    val hevcLevel = if (fpsInt >= 50 || (safeW.toLong() * safeH.toLong()) > 3840L * 2160L) {
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
                    } else {
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                    }
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, safeW, safeH).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        setInteger(MediaFormat.KEY_LEVEL, hevcLevel)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fpsInt)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        configuredColorRange = MediaFormat.COLOR_RANGE_LIMITED
                        if (curve == PreviewCurve.REC709) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                            configuredColorStandard = MediaFormat.COLOR_STANDARD_BT709
                            configuredColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                        } else if (curve == PreviewCurve.HLG) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                            configuredColorStandard = MediaFormat.COLOR_STANDARD_BT2020
                            configuredColorTransfer = MediaFormat.COLOR_TRANSFER_HLG
                        }
                    }
                    val c = if (!chosenName.isNullOrBlank()) {
                        MediaCodec.createByCodecName(chosenName)
                    } else {
                        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    }
                    configureEncoderWithOptionalHints(c, fmt, fpsInt)
                    com.erebus.raw.logging.CaptureTrace.mark("recorder.configured")
                    val s = c.createInputSurface()
                    c.start()
                    com.erebus.raw.logging.CaptureTrace.mark("recorder.started")
                    codec = c
                    surface = s
                    bitDepth = 10
                    chosenMime = MediaFormat.MIMETYPE_VIDEO_HEVC
                }.onFailure { err ->
                    runCatching { codec?.release() }
                    codec = null
                    surface = null
                    if (!allowFallback) {
                        runCatching { pfd.close() }
                        outputPfd = null
                        throw IllegalStateException("10-bit HEVC Main10 configure failed (${safeW}x${safeH}@${fpsInt}): ${err.message ?: err.javaClass.simpleName}", err)
                    }
                    fallbackUsed = true
                    fallbackReason = "HEVC 10-bit surface setup failed (${err.message}); using H.264 8-bit"
                    ErebusLogger.w(TAG, fallbackReason!!)
                }
            }
        } else if (wantHevc8 && (capability.hevc8BitSupported || capability.hevc10BitSupported)) {
            runCatching {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, safeW, safeH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fpsInt)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                val c = if (!chosenName.isNullOrBlank()) {
                    MediaCodec.createByCodecName(chosenName)
                } else {
                    MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                }
                configureEncoderWithOptionalHints(c, fmt, fpsInt)
                com.erebus.raw.logging.CaptureTrace.mark("recorder.configured")
                val s = c.createInputSurface()
                c.start()
                com.erebus.raw.logging.CaptureTrace.mark("recorder.started")
                codec = c
                surface = s
                bitDepth = 8
                chosenMime = MediaFormat.MIMETYPE_VIDEO_HEVC
            }.onFailure { err ->
                runCatching { codec?.release() }
                codec = null
                surface = null
                if (!allowFallback) {
                    runCatching { pfd.close() }
                    outputPfd = null
                    throw IllegalStateException("HEVC 8-bit configure failed: ${err.message ?: err.javaClass.simpleName}", err)
                }
            }
        }

        if (codec == null) {
            if (!wantH264 && !allowFallback) {
                runCatching { pfd.close() }
                outputPfd = null
                throw IllegalStateException(fallbackReason ?: "Requested codec $codecId (${requestedBitDepth}-bit) is unavailable")
            }
            if (!capability.h264Supported) {
                runCatching { pfd.close() }
                outputPfd = null
                throw IllegalStateException(fallbackReason ?: "No Surface video encoder available")
            }
            chosenMime = MediaFormat.MIMETYPE_VIDEO_AVC
            chosenName = capability.h264CodecName
            bitDepth = 8
            val avcFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, if (requestedBitrateMbps > 0) bitrate else (bitrate * 0.85).toInt())
                setInteger(MediaFormat.KEY_FRAME_RATE, fpsInt)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                configuredColorRange = MediaFormat.COLOR_RANGE_LIMITED
                if (curve == PreviewCurve.REC709) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    configuredColorStandard = MediaFormat.COLOR_STANDARD_BT709
                    configuredColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                }
            }
            val c = if (!chosenName.isNullOrBlank()) {
                MediaCodec.createByCodecName(chosenName)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            configureEncoderWithOptionalHints(c, avcFormat, fpsInt)
            com.erebus.raw.logging.CaptureTrace.mark("recorder.configured")
            val s = c.createInputSurface()
            c.start()
            com.erebus.raw.logging.CaptureTrace.mark("recorder.started")
            codec = c
            surface = s
        }

        val m = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            legacyTempFile = null
            MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val tmp = File.createTempFile("erebus_log_", ".mp4", context.cacheDir)
            legacyTempFile = tmp
            MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        videoCodec = codec
        inputSurface = surface
        muxer = m
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        firstPresentationUs = -1L
        encodedFrames.set(0L)

        synchronized(muxerLock) {
            preMuxQueue.clear()
        }
        expectAudioTrack = if (recordAudio) setupAudioPipeline(context, audioDeviceId) else false
        running.set(true)

        val startMonoNs = System.nanoTime()
        videoDrainThread = Thread({ drainVideoLoop() }, "ErebusLogVideoDrain").apply { start() }
        if (expectAudioTrack) {
            audioCaptureThread = Thread({ feedAudioLoop(startMonoNs) }, "ErebusLogAudioIn").apply { start() }
            audioDrainThread = Thread({ drainAudioLoop() }, "ErebusLogAudioDrain").apply { start() }
        }

        val (claimedStd, claimedXfer) = when {
            curve == PreviewCurve.REC709 -> "BT709" to "SDR_BT709"
            curve == PreviewCurve.HLG && chosenMime == MediaFormat.MIMETYPE_VIDEO_HEVC && bitDepth >= 10 ->
                "BT2020" to "HLG_BT2100"
            else -> "UNSPECIFIED" to "UNSPECIFIED (${curve.compatLabel} via sidecar)"
        }

        val isLegacyOmx10Bit = chosenName?.startsWith("OMX.", ignoreCase = true) == true && bitDepth >= 10
        if (isLegacyOmx10Bit && fallbackReason == null) {
            fallbackReason = "Legacy OMX encoder ($chosenName) uses 8-bit RGBA_8888 input surface; output container tagged BT.2020 HLG"
            ErebusLogger.w(TAG, fallbackReason!!)
        }

        ErebusLogger.i(
            TAG,
            "LOG VIDEO started ${safeW}x$safeH @ ${fpsInt}fps codec=$chosenMime (${bitDepth}-bit, omx8bitInput=$isLegacyOmx10Bit, fallback=$fallbackUsed, audio=$expectAudioTrack)"
        )

        return StartResult(
            inputSurface = surface!!,
            codecMime = chosenMime,
            codecName = chosenName,
            bitDepth = bitDepth,
            fallbackUsed = fallbackUsed,
            fallbackReason = fallbackReason,
            claimedColorStandard = claimedStd,
            claimedColorTransfer = claimedXfer,
            startMonoNs = startMonoNs,
            audioActive = expectAudioTrack
        )
    }

    fun encodedFrameCount(): Long = encodedFrames.get()

    fun stop(quickPauseStop: Boolean = false) {
        val wasRunning = running.getAndSet(false)
        // Stop AudioRecord first so blocking read() returns immediately and EOS is queued.
        runCatching { audioRecord?.stop() }
        if (wasRunning) {
            runCatching { videoCodec?.signalEndOfInputStream() }
        }
        synchronized(muxerLock) {
            muxerLock.notifyAll()
        }
        val audioInJoinMs = if (quickPauseStop) 700L else 1500L
        val videoJoinMs = if (quickPauseStop) 1200L else 3000L
        val audioOutJoinMs = if (quickPauseStop) 800L else 2000L
        runCatching { audioCaptureThread?.join(audioInJoinMs) }
        runCatching { videoDrainThread?.join(videoJoinMs) }
        runCatching { audioDrainThread?.join(audioOutJoinMs) }
        if (wasRunning) {
            com.erebus.raw.logging.CaptureTrace.mark("encoder.drained")
        }
        audioCaptureThread = null
        videoDrainThread = null
        audioDrainThread = null

        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        synchronized(muxerLock) {
            if (!muxerStarted && videoTrackIndex >= 0) {
                expectAudioTrack = false
                maybeStartMuxerLocked()
            }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
                if (wasRunning) {
                    com.erebus.raw.logging.CaptureTrace.mark("muxer.stopped")
                }
            }
            preMuxQueue.clear()
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching {
            val tmp = legacyTempFile
            val pfd = outputPfd
            if (tmp != null && tmp.exists() && pfd != null) {
                FileInputStream(tmp).use { input ->
                    FileOutputStream(pfd.fileDescriptor).use { out ->
                        input.copyTo(out)
                        out.flush()
                    }
                }
            }
        }
        runCatching { legacyTempFile?.delete() }
        legacyTempFile = null
        runCatching { outputPfd?.close() }
        outputPfd = null
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline(context: Context, audioDeviceId: Int): Boolean {
        return runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return false
            }
            if (audioDeviceId > 0) {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val dev = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    ?.firstOrNull { it.id == audioDeviceId }
                if (dev != null) rec.preferredDevice = dev
            }

            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            rec.startRecording()

            audioRecord = rec
            audioCodec = aCodec
            true
        }.getOrElse {
            ErebusLogger.w(TAG, "LOG VIDEO AAC audio init failed: ${it.message}")
            runCatching { audioRecord?.release() }
            runCatching { audioCodec?.release() }
            audioRecord = null
            audioCodec = null
            false
        }
    }

    private fun feedAudioLoop(startMonoNs: Long) {
        val rec = audioRecord ?: return
        val codec = audioCodec ?: return
        val readBuf = ByteArray(4096)
        var samplesWritten = 0L
        try {
            while (running.get()) {
                val readBytes = rec.read(readBuf, 0, readBuf.size)
                if (readBytes <= 0) continue
                var maxAbs = 0
                var bi = 0
                while (bi + 1 < readBytes) {
                    val sample = ((readBuf[bi + 1].toInt() shl 8) or (readBuf[bi].toInt() and 0xFF)).toShort().toInt()
                    val mag = if (sample < 0) -sample else sample
                    if (mag > maxAbs) maxAbs = mag
                    bi += 2
                }
                val inst = kotlin.math.sqrt((maxAbs / 32768f).coerceIn(0f, 1f))
                peakAudioLevelNorm = maxOf(inst, peakAudioLevelNorm * 0.72f)
                val inIdx = codec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx) ?: continue
                    buf.clear()
                    val copyLen = readBytes.coerceAtMost(buf.capacity())
                    buf.put(readBuf, 0, copyLen)
                    val ptsUs = (startMonoNs / 1000L) + (samplesWritten * 1_000_000L) / AUDIO_SAMPLE_RATE
                    samplesWritten += copyLen / (2 * AUDIO_CHANNEL_COUNT)
                    codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                }
            }
            val eosIdx = runCatching { codec.dequeueInputBuffer(50_000L) }.getOrDefault(-1)
            if (eosIdx >= 0) {
                val ptsUs = (startMonoNs / 1000L) + (samplesWritten * 1_000_000L) / AUDIO_SAMPLE_RATE
                runCatching {
                    codec.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
            }
        } catch (ignored: IllegalStateException) {
            // Codec stopped during teardown
        } catch (t: Throwable) {
            ErebusLogger.w(TAG, "LOG VIDEO audio feed exited: ${t.message}")
        }
    }

    fun currentAudioLevel(): Float = if (running.get() && expectAudioTrack) peakAudioLevelNorm else 0f

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var sawEos = false
        var retriesAfterStop = 0
        try {
            while (!sawEos) {
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        retriesAfterStop = 0
                        synchronized(muxerLock) {
                            if (videoTrackIndex < 0) {
                                val outFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    MediaFormat(codec.outputFormat)
                                } else {
                                    codec.outputFormat
                                }
                                if (configuredColorStandard >= 0) outFmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, configuredColorStandard)
                                if (configuredColorTransfer >= 0) outFmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, configuredColorTransfer)
                                if (configuredColorRange >= 0) outFmt.setInteger(MediaFormat.KEY_COLOR_RANGE, configuredColorRange)
                                videoTrackIndex = muxer?.addTrack(outFmt) ?: -1
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIdx >= 0 -> {
                        retriesAfterStop = 0
                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                            writeSampleWhenReady(videoTrackIndex, buf, info)
                            val nEnc = encodedFrames.incrementAndGet()
                            if (nEnc == 1L) {
                                com.erebus.raw.logging.CaptureTrace.mark("encoder.firstFrameOut")
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawEos = true
                        }
                    }
                    !running.get() -> {
                        retriesAfterStop++
                        if (retriesAfterStop > 40) {
                            sawEos = true
                        }
                    }
                }
            }
        } catch (ignored: IllegalStateException) {
            // Codec stopped/released cleanly
        } catch (t: Throwable) {
            ErebusLogger.w(TAG, "LOG VIDEO video drain exited: ${t.message}")
        }
    }

    private fun drainAudioLoop() {
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        var sawEos = false
        var retriesAfterStop = 0
        try {
            while (!sawEos) {
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        retriesAfterStop = 0
                        synchronized(muxerLock) {
                            if (audioTrackIndex < 0) {
                                audioTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIdx >= 0 -> {
                        retriesAfterStop = 0
                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                            writeSampleWhenReady(audioTrackIndex, buf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawEos = true
                        }
                    }
                    !running.get() -> {
                        retriesAfterStop++
                        if (retriesAfterStop > 40) {
                            sawEos = true
                        }
                    }
                }
            }
        } catch (ignored: IllegalStateException) {
            // Codec stopped/released cleanly
        } catch (t: Throwable) {
            ErebusLogger.w(TAG, "LOG VIDEO audio drain exited: ${t.message}")
        }
    }

    private fun maybeStartMuxerLocked() {
        val ready = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
        if (ready && !muxerStarted) {
            muxer?.start()
            muxerStarted = true
            com.erebus.raw.logging.CaptureTrace.mark("muxer.started")
            flushPreMuxQueueLocked()
            muxerLock.notifyAll()
        }
    }

    private fun flushPreMuxQueueLocked() {
        if (preMuxQueue.isEmpty()) return
        for (q in preMuxQueue) {
            val idx = if (q.isVideo) videoTrackIndex else audioTrackIndex
            if (idx < 0) continue
            writeSampleDirectLocked(idx, ByteBuffer.wrap(q.data), q.info)
        }
        preMuxQueue.clear()
    }

    private fun writeSampleDirectLocked(trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (firstPresentationUs < 0L) {
            firstPresentationUs = info.presentationTimeUs
        }
        val relInfo = MediaCodec.BufferInfo().apply {
            set(
                info.offset,
                info.size,
                (info.presentationTimeUs - firstPresentationUs).coerceAtLeast(0L),
                info.flags
            )
        }
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        runCatching {
            muxer?.writeSampleData(trackIndex, buffer, relInfo)
            com.erebus.raw.logging.CaptureTrace.addBytesWritten(info.size.toLong())
        }.onFailure { err ->
            ErebusLogger.e(TAG, "LOG VIDEO muxer write failed: ${err.message}", err)
            writeError.set(true)
            running.set(false)
        }
    }

    fun noteFrameSubmitted() {
        val nowNs = System.nanoTime()
        submittedFrames.incrementAndGet()
        val prevNs = lastSubmittedWallNs
        lastSubmittedWallNs = nowNs
        if (prevNs > 0L) {
            val framePeriodNs = (1_000_000_000.0 / targetFpsForDrops.coerceIn(1.0, 240.0)).toLong()
            val dtNs = nowNs - prevNs
            if (dtNs > (framePeriodNs * 1.75).toLong()) {
                val missed = ((dtNs / framePeriodNs) - 1L).coerceAtLeast(1L)
                droppedFramesCount.addAndGet(missed)
            }
        }
    }

    fun droppedFrameCount(): Int = droppedFramesCount.get().toInt().coerceAtLeast(0)

    fun hasWriteError(): Boolean = writeError.get()

    private fun writeSampleWhenReady(trackIndex: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (trackIndex < 0) return
        synchronized(muxerLock) {
            if (!muxerStarted) {
                // Buffer early keyframes / samples cleanly so IDR frame 0 is NEVER dropped while waiting for AAC format
                if (preMuxQueue.size < 180) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(bytes)
                    val copyInfo = MediaCodec.BufferInfo().apply {
                        set(0, bytes.size, info.presentationTimeUs, info.flags)
                    }
                    preMuxQueue.add(QueuedSample(trackIndex == videoTrackIndex, bytes, copyInfo))
                }
                return
            }
            writeSampleDirectLocked(trackIndex, buffer, info)
        }
    }
}
