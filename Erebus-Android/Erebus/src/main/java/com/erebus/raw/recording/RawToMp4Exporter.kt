/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.processor.NativeBitmapListener
import com.erebus.raw.processor.NativeProcessor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Transcodes a recorded RAW .container clip (+ optional 48 kHz WAV audio) into a
 * universally playable H.264/AAC MP4 file on-device via MediaCodec Surface input.
 */
object RawToMp4Exporter {
    private const val TAG = "RawToMp4Exporter"

    interface Listener {
        fun onProgress(percent: Int)
        fun isCancelled(): Boolean
    }

    fun exportToMp4(
        processor: NativeProcessor,
        containerFds: IntArray,
        audioPfd: ParcelFileDescriptor?,
        outMp4Pfd: ParcelFileDescriptor,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        burnCrop: Boolean,
        listener: Listener
    ): Boolean {
        val meta = runCatching { processor.getRawVideoMetadata(containerFds) }.getOrNull()
        val fps = (meta?.frameRate ?: 24f).toDouble().coerceIn(12.0, 120.0)
        val screenOrient = meta?.screenOrientation ?: 2 // LANDSCAPE default
        val srcSensorW = (meta?.width ?: 0).coerceAtLeast(1)
        val srcSensorH = (meta?.height ?: 0).coerceAtLeast(1)

        val sessionHandle = processor.openRawVideoSession(containerFds)
        if (sessionHandle == 0L) {
            ErebusLogger.e(TAG, "Failed opening RAW playback session for MP4 export")
            return false
        }

        var reusableBmp: Bitmap? = null
        val bitmapHolder = NativeBitmapListener { w, h, _ ->
            val cur = reusableBmp
            if (cur != null && !cur.isRecycled && cur.width == w && cur.height == h) {
                cur
            } else {
                cur?.recycle()
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { reusableBmp = it }
            }
        }

        var videoCodec: MediaCodec? = null
        var audioCodec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: android.view.Surface? = null

        try {
            val frameCount = processor.getRawVideoSessionFrameCount(sessionHandle)
            if (frameCount <= 0) return false

            val downscale = if (srcSensorW > 2200 || srcSensorH > 2200) 2 else 1
            if (!processor.renderRawVideoSessionFrame(sessionHandle, 0, downscale, bitmapHolder)) {
                return false
            }
            val firstBmp = reusableBmp ?: return false

            val hasCrop = burnCrop && cropWidth > 16 && cropHeight > 16 && srcSensorW > 16 && srcSensorH > 16
            val srcRect = if (hasCrop) {
                val sx = firstBmp.width.toFloat() / srcSensorW.toFloat()
                val sy = firstBmp.height.toFloat() / srcSensorH.toFloat()
                val l = (cropLeft * sx).roundToInt().coerceIn(0, firstBmp.width - 2)
                val t = (cropTop * sy).roundToInt().coerceIn(0, firstBmp.height - 2)
                val r = ((cropLeft + cropWidth) * sx).roundToInt().coerceIn(l + 2, firstBmp.width)
                val b = ((cropTop + cropHeight) * sy).roundToInt().coerceIn(t + 2, firstBmp.height)
                Rect(l, t, r, b)
            } else {
                Rect(0, 0, firstBmp.width, firstBmp.height)
            }

            // Determine upright display rotation: 0=LANDSCAPE, 1=PORTRAIT, 2=REV_LAND, 3=REV_PORT
            val rotDeg = when (screenOrient) {
                1 -> 90
                3 -> 270
                2 -> 180
                else -> 0
            }
            val unrotW = srcRect.width()
            val unrotH = srcRect.height()
            val rotW = if (rotDeg == 90 || rotDeg == 270) unrotH else unrotW
            val rotH = if (rotDeg == 90 || rotDeg == 270) unrotW else unrotH

            // Clamp long edge to 1920 for reliable hardware H.264 compatibility across Android devices
            val longEdge = maxOf(rotW, rotH).coerceAtLeast(16)
            val scale = if (longEdge > 1920) 1920.0 / longEdge.toDouble() else 1.0
            val encW = (((rotW * scale).roundToInt() / 16) * 16).coerceAtLeast(16)
            val encH = (((rotH * scale).roundToInt() / 16) * 16).coerceAtLeast(16)

            val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 32_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceIn(12, 120))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            inputSurface = videoCodec.createInputSurface()
            videoCodec.start()

            // Parse WAV header if provided
            var wavSampleRate = 48_000
            var wavChannels = 2
            var wavDataOffset = 44L
            var wavDataBytes = 0L
            var hasValidAudio = false
            if (audioPfd != null) {
                runCatching {
                    Os.lseek(audioPfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
                    FileInputStream(audioPfd.fileDescriptor).use { fis ->
                        val hdr = ByteArray(44)
                        if (fis.read(hdr) == 44 && hdr[0].toInt().toChar() == 'R' && hdr[8].toInt().toChar() == 'W') {
                            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                            wavChannels = bb.getShort(22).toInt().coerceIn(1, 2)
                            wavSampleRate = bb.getInt(24).coerceIn(8000, 96000)
                            wavDataBytes = (bb.getInt(40).toLong() and 0xFFFFFFFFL)
                            hasValidAudio = wavDataBytes > 0L
                        }
                    }
                }
            }

            if (hasValidAudio) {
                val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, wavSampleRate, wavChannels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                ErebusLogger.e(TAG, "RawToMp4Exporter requires Android 8.0+ (API 26) for FD MediaMuxer")
                return false
            }
            muxer = MediaMuxer(outMp4Pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var videoTrack = -1
            var audioTrack = -1
            var muxerStarted = false

            val preMux = ArrayList<Triple<Boolean, ByteArray, MediaCodec.BufferInfo>>()
            fun writeOrQueue(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
                val track = if (isVideo) videoTrack else audioTrack
                if (muxerStarted && track >= 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer?.writeSampleData(track, buf, info)
                } else {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(bytes)
                    val copy = MediaCodec.BufferInfo().apply { set(0, bytes.size, info.presentationTimeUs, info.flags) }
                    preMux.add(Triple(isVideo, bytes, copy))
                }
            }

            val vInfo = MediaCodec.BufferInfo()
            val aInfo = MediaCodec.BufferInfo()
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val frameUs = (1_000_000.0 / fps).toLong().coerceAtLeast(8333L)
            val matrix = Matrix()
            var encodedVideoIdx = 0L

            var hasAudioStream = hasValidAudio
            var audioFis: FileInputStream? = null
            var totalAudioSamples = 0L
            var sentAudioEos = !hasAudioStream
            var sawAudioEos = !hasAudioStream
            val audioBufBytes = ByteArray(4096)
            val bytesPerSampleFrame = (wavChannels * 2).coerceAtLeast(2)

            if (hasAudioStream && audioPfd != null && audioCodec != null) {
                Os.lseek(audioPfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
                val fis = FileInputStream(audioPfd.fileDescriptor)
                var skipped = 0L
                while (skipped < wavDataOffset) {
                    val s = fis.skip(wavDataOffset - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                audioFis = fis
            } else {
                hasAudioStream = false
                sentAudioEos = true
                sawAudioEos = true
            }

            fun maybeStartMuxerSafe() {
                if (muxerStarted) return
                val ready = videoTrack >= 0 && (!hasAudioStream || audioTrack >= 0)
                if (ready) {
                    muxer?.start()
                    muxerStarted = true
                    for ((isVid, data, info) in preMux) {
                        val t = if (isVid) videoTrack else audioTrack
                        if (t >= 0) muxer?.writeSampleData(t, ByteBuffer.wrap(data), info)
                    }
                    preMux.clear()
                }
            }

            fun pumpAudioUpTo(maxPtsUs: Long, eos: Boolean) {
                val ac = audioCodec ?: return
                val fis = audioFis ?: return
                var iterations = 0
                while (!sawAudioEos && iterations < 256) {
                    iterations++
                    var didWork = false
                    val currentPtsUs = (totalAudioSamples * 1_000_000L) / wavSampleRate.coerceAtLeast(1)
                    if (!sentAudioEos && (eos || audioTrack < 0 || currentPtsUs <= maxPtsUs)) {
                        val inIdx = ac.dequeueInputBuffer(if (eos) 5_000L else 0L)
                        if (inIdx >= 0) {
                            didWork = true
                            val ib = ac.getInputBuffer(inIdx)
                            val n = if (eos && maxPtsUs <= currentPtsUs && currentPtsUs > 0L) -1 else fis.read(audioBufBytes)
                            if (ib == null || n <= 0) {
                                ac.queueInputBuffer(inIdx, 0, 0, currentPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sentAudioEos = true
                            } else {
                                ib.clear()
                                val take = n.coerceAtMost(ib.capacity())
                                ib.put(audioBufBytes, 0, take)
                                totalAudioSamples += take / bytesPerSampleFrame
                                ac.queueInputBuffer(inIdx, 0, take, currentPtsUs, 0)
                            }
                        }
                    }
                    val outIdx = ac.dequeueOutputBuffer(aInfo, if (eos || audioTrack < 0) 5_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            didWork = true
                            if (audioTrack < 0) {
                                audioTrack = muxer?.addTrack(ac.outputFormat) ?: -1
                                maybeStartMuxerSafe()
                            }
                        }
                        outIdx >= 0 -> {
                            didWork = true
                            val ob = ac.getOutputBuffer(outIdx)
                            if (ob != null && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && aInfo.size > 0) {
                                writeOrQueue(false, ob, aInfo)
                            }
                            ac.releaseOutputBuffer(outIdx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawAudioEos = true
                                if (audioTrack < 0) {
                                    hasAudioStream = false
                                    maybeStartMuxerSafe()
                                }
                                break
                            }
                        }
                    }
                    if (!didWork && !eos && audioTrack >= 0) break
                    if (sentAudioEos && outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && !eos && audioTrack >= 0) break
                }
            }

            fun fixedFpsVideoPts(rawInfo: MediaCodec.BufferInfo): MediaCodec.BufferInfo {
                // Canvas lock/unlock stamps wall-clock time (~4fps decode speed), whereas the container
                // clip & AAC audio track run at exact nominal FPS: stamp deterministic frame-rate PTS.
                val pts = encodedVideoIdx * frameUs
                encodedVideoIdx++
                return MediaCodec.BufferInfo().apply { set(rawInfo.offset, rawInfo.size, pts, rawInfo.flags) }
            }

            fun drainVideoNormalized(eos: Boolean) {
                val vc = videoCodec ?: return
                if (eos) runCatching { vc.signalEndOfInputStream() }
                while (true) {
                    val idx = vc.dequeueOutputBuffer(vInfo, if (eos) 10_000L else 0L)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (videoTrack < 0) {
                                videoTrack = muxer?.addTrack(vc.outputFormat) ?: -1
                                maybeStartMuxerSafe()
                            }
                        }
                        idx >= 0 -> {
                            val ob = vc.getOutputBuffer(idx)
                            if (ob != null && (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0) {
                                writeOrQueue(true, ob, fixedFpsVideoPts(vInfo))
                            }
                            vc.releaseOutputBuffer(idx, false)
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                        else -> if (!eos) break else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            val retry = vc.dequeueOutputBuffer(vInfo, 25_000L)
                            if (retry < 0) break
                            val ob = vc.getOutputBuffer(retry)
                            if (ob != null && (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && vInfo.size > 0) {
                                writeOrQueue(true, ob, fixedFpsVideoPts(vInfo))
                            }
                            vc.releaseOutputBuffer(retry, false)
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        } else break
                    }
                }
            }

            try {
                // Prime AAC encoder before the video loop so audioTrack is registered immediately and
                // MediaMuxer writes video samples directly to disk instead of buffering entire clips in preMux.
                if (hasAudioStream) {
                    pumpAudioUpTo(frameUs * 4L, eos = false)
                }

                for (i in 0 until frameCount) {
                    if (listener.isCancelled()) return false
                    if (i > 0 && !processor.renderRawVideoSessionFrame(sessionHandle, i, downscale, bitmapHolder)) {
                        continue
                    }
                    val bmp = reusableBmp ?: continue
                    val canvas: Canvas = inputSurface.lockCanvas(null)
                    try {
                        canvas.drawColor(Color.BLACK)
                        matrix.reset()
                        matrix.postTranslate(-srcRect.exactCenterX(), -srcRect.exactCenterY())
                        if (rotDeg != 0) {
                            matrix.postRotate(rotDeg.toFloat())
                        }
                        val fitScale = minOf(encW.toFloat() / rotW.toFloat(), encH.toFloat() / rotH.toFloat())
                        matrix.postScale(fitScale, fitScale)
                        matrix.postTranslate(encW * 0.5f, encH * 0.5f)
                        if (hasCrop) {
                            canvas.save()
                            val dst = Rect(0, 0, encW, encH)
                            canvas.clipRect(dst)
                            canvas.drawBitmap(bmp, matrix, paint)
                            canvas.restore()
                        } else {
                            canvas.drawBitmap(bmp, matrix, paint)
                        }
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas)
                    }
                    drainVideoNormalized(eos = false)
                    if (hasAudioStream && !sawAudioEos) {
                        pumpAudioUpTo((i + 1L) * frameUs, eos = false)
                    }

                    val pct = ((i + 1) * 97) / frameCount
                    listener.onProgress(pct.coerceIn(0, 98))
                }
                drainVideoNormalized(eos = true)

                if (hasAudioStream && !sawAudioEos) {
                    while (!sawAudioEos && !listener.isCancelled()) {
                        pumpAudioUpTo(Long.MAX_VALUE, eos = true)
                    }
                }
            } finally {
                runCatching { audioFis?.close() }
            }

            if (muxerStarted) {
                muxer?.stop()
            }
            listener.onProgress(100)
            return true
        } catch (t: Throwable) {
            ErebusLogger.e(TAG, "RawToMp4Exporter failed: ${t.message}", t)
            return false
        } finally {
            runCatching { videoCodec?.stop() }
            runCatching { videoCodec?.release() }
            runCatching { audioCodec?.stop() }
            runCatching { audioCodec?.release() }
            runCatching { inputSurface?.release() }
            runCatching { muxer?.release() }
            runCatching { reusableBmp?.recycle() }
            processor.closeRawVideoSession(sessionHandle)
        }
    }
}
