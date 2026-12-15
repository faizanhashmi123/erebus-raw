/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.diagnostics

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs

data class DngTagReport(
    val validTiffHeader: Boolean,
    val uniqueCameraModel: String?,
    val width: Int,
    val height: Int,
    val blackLevelCount: Int,
    val hasWhiteLevel: Boolean,
    val cfaPatternBytes: List<Int>,
    val hasColorMatrix1: Boolean,
    val hasColorMatrix2: Boolean,
    val hasAsShotNeutral: Boolean,
    val exposureTimeSec: Double?,
    val isoSpeed: Int?,
    val frameRate: Double?,
    val timeCodeText: String?
) {
    fun allRequiredTagsPresent(): Boolean =
        validTiffHeader &&
            width > 0 &&
            height > 0 &&
            blackLevelCount == 4 &&
            hasWhiteLevel &&
            cfaPatternBytes.size == 4 &&
            hasColorMatrix1 &&
            hasAsShotNeutral &&
            exposureTimeSec != null &&
            isoSpeed != null &&
            frameRate != null &&
            timeCodeText != null

    fun summary(): String = String.format(
        Locale.US,
        "model=%s size=%dx%d bl=%d wl=%s cfa=%s cm1=%s wb=%s exp=%s iso=%s fps=%s tc=%s",
        uniqueCameraModel ?: "?",
        width,
        height,
        blackLevelCount,
        hasWhiteLevel,
        cfaPatternBytes.joinToString(""),
        hasColorMatrix1,
        hasAsShotNeutral,
        exposureTimeSec?.let { String.format(Locale.US, "%.5fs", it) } ?: "missing",
        isoSpeed?.toString() ?: "missing",
        frameRate?.let { String.format(Locale.US, "%.3f", it) } ?: "missing",
        timeCodeText ?: "missing"
    )
}

data class WavInspectReport(
    val valid: Boolean,
    val channels: Int,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val numFrames: Long,
    val durationSec: Double
)

data class GcsvInspectReport(
    val validHeader: Boolean,
    val sampleCount: Int,
    val strictlyMonotonicTimestamps: Boolean,
    val firstTimestampNs: Long,
    val lastTimestampNs: Long,
    val realtimeWarningPresent: Boolean
)

/**
 * Pure Kotlin binary DNG/TIFF IFD, RIFF WAV, and Gyroflow .gcsv validator.
 * Used both on-device inside DiagnosticsActivity self-test and in JVM unit tests.
 */
object DngTagInspector {
    private const val TAG_IMAGE_WIDTH = 0x0100
    private const val TAG_IMAGE_LENGTH = 0x0101
    private const val TAG_SUB_IFDS = 0x014A
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_CFA_PATTERN_2 = 0x828E
    private const val TAG_EXPOSURE_TIME = 0x829A
    private const val TAG_ISO_SPEED = 0x8827
    private const val TAG_UNIQUE_CAMERA_MODEL = 0xC614
    private const val TAG_BLACK_LEVEL = 0xC61A
    private const val TAG_WHITE_LEVEL = 0xC61D
    private const val TAG_COLOR_MATRIX_1 = 0xC621
    private const val TAG_COLOR_MATRIX_2 = 0xC622
    private const val TAG_AS_SHOT_NEUTRAL = 0xC628
    private const val TAG_TIME_CODES = 0xC763
    private const val TAG_FRAME_RATE = 0xC764

    fun inspectDng(file: File): DngTagReport {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length().toInt().coerceAtMost(8 * 1024 * 1024)
            // Header + IFDs sit at start of DNG; read head safely (max 1 MiB for IFDs)
            val bytes = ByteArray(len.coerceAtMost(1024 * 1024))
            raf.readFully(bytes)
            return inspectDngBytes(bytes, raf)
        }
    }

    fun inspectDngBytes(headBytes: ByteArray, raf: RandomAccessFile? = null): DngTagReport {
        if (headBytes.size < 8) {
            return invalidReport()
        }
        val order = when {
            headBytes[0] == 'I'.code.toByte() && headBytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            headBytes[0] == 'M'.code.toByte() && headBytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return invalidReport()
        }
        val bb = ByteBuffer.wrap(headBytes).order(order)
        if (bb.getShort(2).toInt() != 42) return invalidReport()
        val ifd0Offset = bb.getInt(4).toLong() and 0xFFFFFFFFL

        var model: String? = null
        var width = 0
        var height = 0
        var blackCount = 0
        var hasWhite = false
        var cfaList = emptyList<Int>()
        var hasCm1 = false
        var hasCm2 = false
        var hasAsShot = false
        var expSec: Double? = null
        var iso: Int? = null
        var fps: Double? = null
        var timeCode: String? = null

        val visited = HashSet<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(ifd0Offset)

        while (queue.isNotEmpty()) {
            val ifdOff = queue.removeFirst()
            if (!visited.add(ifdOff) || ifdOff < 8L) continue
            val count = readU16At(headBytes, raf, order, ifdOff) ?: continue
            if (count <= 0 || count > 500) continue

            for (i in 0 until count) {
                val entryOff = ifdOff + 2L + i * 12L
                val entry = readBytesAt(headBytes, raf, entryOff, 12) ?: continue
                val eb = ByteBuffer.wrap(entry).order(order)
                val tag = eb.getShort(0).toInt() and 0xFFFF
                val type = eb.getShort(2).toInt() and 0xFFFF
                val valCount = eb.getInt(4)
                val valOrOff = eb.getInt(8).toLong() and 0xFFFFFFFFL

                when (tag) {
                    TAG_SUB_IFDS, TAG_EXIF_IFD -> {
                        if (valCount == 1) {
                            queue.add(valOrOff)
                        } else if (valCount in 2..16 && type == 4) {
                            val raw = readBytesAt(headBytes, raf, valOrOff, valCount * 4)
                            if (raw != null) {
                                val sb = ByteBuffer.wrap(raw).order(order)
                                for (k in 0 until valCount) queue.add(sb.getInt(k * 4).toLong() and 0xFFFFFFFFL)
                            }
                        }
                    }
                    TAG_UNIQUE_CAMERA_MODEL -> {
                        if (valCount in 1..128) {
                            val sBytes = if (valCount <= 4) {
                                entry.copyOfRange(8, 8 + valCount)
                            } else {
                                readBytesAt(headBytes, raf, valOrOff, valCount)
                            }
                            if (sBytes != null) {
                                model = String(sBytes, Charsets.US_ASCII).trimEnd('\u0000')
                            }
                        }
                    }
                    TAG_IMAGE_WIDTH -> if (width == 0) width = readIntScalar(type, valCount, valOrOff, entry, order)
                    TAG_IMAGE_LENGTH -> if (height == 0) height = readIntScalar(type, valCount, valOrOff, entry, order)
                    TAG_BLACK_LEVEL -> blackCount = maxOf(blackCount, valCount)
                    TAG_WHITE_LEVEL -> hasWhite = valCount >= 1
                    TAG_CFA_PATTERN_2 -> {
                        if (valCount == 4) {
                            val b0 = if (type == 1) entry.copyOfRange(8, 12) else readBytesAt(headBytes, raf, valOrOff, 4)
                            if (b0 != null) {
                                cfaList = b0.map { it.toInt() and 0xFF }
                            }
                        }
                    }
                    TAG_COLOR_MATRIX_1 -> if (valCount == 9) hasCm1 = true
                    TAG_COLOR_MATRIX_2 -> if (valCount == 9) hasCm2 = true
                    TAG_AS_SHOT_NEUTRAL -> if (valCount == 3) hasAsShot = true
                    TAG_EXPOSURE_TIME -> {
                        if (valCount == 1) {
                            val rb = readBytesAt(headBytes, raf, valOrOff, 8)
                            if (rb != null) {
                                val rbb = ByteBuffer.wrap(rb).order(order)
                                val num = rbb.getInt(0).toLong() and 0xFFFFFFFFL
                                val den = rbb.getInt(4).toLong() and 0xFFFFFFFFL
                                if (den > 0L) expSec = num.toDouble() / den.toDouble()
                            }
                        }
                    }
                    TAG_ISO_SPEED -> {
                        val v = readIntScalar(type, 1, valOrOff, entry, order)
                        if (v > 0) iso = v
                    }
                    TAG_FRAME_RATE -> {
                        if (valCount == 1) {
                            val rb = readBytesAt(headBytes, raf, valOrOff, 8)
                            if (rb != null) {
                                val rbb = ByteBuffer.wrap(rb).order(order)
                                val num = rbb.getInt(0)
                                val den = rbb.getInt(4)
                                if (den != 0) fps = num.toDouble() / den.toDouble()
                            }
                        }
                    }
                    TAG_TIME_CODES -> {
                        if (valCount == 8) {
                            val tcBytes = readBytesAt(headBytes, raf, valOrOff, 8)
                            if (tcBytes != null) {
                                val ff = fromBcd(tcBytes[0].toInt() and 0x3F)
                                val ss = fromBcd(tcBytes[1].toInt() and 0x7F)
                                val mm = fromBcd(tcBytes[2].toInt() and 0x7F)
                                val hh = fromBcd(tcBytes[3].toInt() and 0x3F)
                                timeCode = String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
                            }
                        }
                    }
                }
            }
        }

        return DngTagReport(
            validTiffHeader = true,
            uniqueCameraModel = model,
            width = width,
            height = height,
            blackLevelCount = blackCount,
            hasWhiteLevel = hasWhite,
            cfaPatternBytes = cfaList,
            hasColorMatrix1 = hasCm1,
            hasColorMatrix2 = hasCm2,
            hasAsShotNeutral = hasAsShot,
            exposureTimeSec = expSec,
            isoSpeed = iso,
            frameRate = fps,
            timeCodeText = timeCode
        )
    }

    fun inspectWav(wavFile: File): WavInspectReport {
        if (!wavFile.isFile || wavFile.length() < 44L) {
            return WavInspectReport(false, 0, 0, 0, 0L, 0.0)
        }
        val hdr = ByteArray(64)
        RandomAccessFile(wavFile, "r").use { it.readFully(hdr, 0, minOf(64, wavFile.length().toInt())) }
        if (String(hdr, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(hdr, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return WavInspectReport(false, 0, 0, 0, 0L, 0.0)
        }
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val channels = bb.getShort(22).toInt() and 0xFFFF
        val sampleRate = bb.getInt(24)
        val bits = bb.getShort(34).toInt() and 0xFFFF
        val bytesPerFrame = (channels * bits) / 8
        val dataBytes = (wavFile.length() - 44L).coerceAtLeast(0L)
        val frames = if (bytesPerFrame > 0) dataBytes / bytesPerFrame else 0L
        val dur = if (sampleRate > 0) frames.toDouble() / sampleRate.toDouble() else 0.0
        return WavInspectReport(
            valid = channels > 0 && sampleRate > 0 && bits > 0,
            channels = channels,
            sampleRate = sampleRate,
            bitsPerSample = bits,
            numFrames = frames,
            durationSec = dur
        )
    }

    fun inspectGcsv(gcsvFile: File): GcsvInspectReport {
        if (!gcsvFile.isFile) return GcsvInspectReport(false, 0, false, 0L, 0L, false)
        val lines = gcsvFile.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines[0] != "GYROFLOW IMU LOG") {
            return GcsvInspectReport(false, 0, false, 0L, 0L, false)
        }
        var hasColumns = false
        var warnNonRealtime = false
        var dataStart = lines.size
        for (i in 1 until lines.size) {
            val ln = lines[i]
            if (ln.contains("NOT_REALTIME")) warnNonRealtime = true
            if (ln == "t,gx,gy,gz,ax,ay,az") {
                hasColumns = true
                dataStart = i + 1
                break
            }
        }
        if (!hasColumns) return GcsvInspectReport(false, 0, false, 0L, 0L, warnNonRealtime)

        var count = 0
        var monotonic = true
        var firstNs = -1L
        var lastNs = -1L
        for (i in dataStart until lines.size) {
            val parts = lines[i].split(',')
            if (parts.size != 7) continue
            val ts = parts[0].toLongOrNull() ?: continue
            if (firstNs < 0L) firstNs = ts
            if (lastNs >= 0L && ts <= lastNs) monotonic = false
            lastNs = ts
            count++
        }
        return GcsvInspectReport(
            validHeader = true,
            sampleCount = count,
            strictlyMonotonicTimestamps = monotonic && count > 0,
            firstTimestampNs = firstNs,
            lastTimestampNs = lastNs,
            realtimeWarningPresent = warnNonRealtime
        )
    }

    fun audioSyncOk(audioDurationSec: Double, videoDurationSec: Double, toleranceSec: Double = 0.25): Boolean {
        if (videoDurationSec <= 0.0 || audioDurationSec <= 0.0) return false
        return abs(audioDurationSec - videoDurationSec) <= toleranceSec
    }

    private fun fromBcd(v: Int): Int = ((v ushr 4) * 10) + (v and 0x0F)

    private fun readIntScalar(type: Int, count: Int, valOrOff: Long, entry: ByteArray, order: ByteOrder): Int {
        if (count <= 0) return 0
        return when (type) {
            3 -> ByteBuffer.wrap(entry).order(order).getShort(8).toInt() and 0xFFFF
            4 -> valOrOff.toInt()
            else -> 0
        }
    }

    private fun readU16At(head: ByteArray, raf: RandomAccessFile?, order: ByteOrder, off: Long): Int? {
        val b = readBytesAt(head, raf, off, 2) ?: return null
        return ByteBuffer.wrap(b).order(order).getShort(0).toInt() and 0xFFFF
    }

    private fun readBytesAt(head: ByteArray, raf: RandomAccessFile?, off: Long, len: Int): ByteArray? {
        if (off < 0L || len <= 0) return null
        if (off + len <= head.size.toLong()) {
            return head.copyOfRange(off.toInt(), (off + len).toInt())
        }
        if (raf != null && off + len <= raf.length()) {
            val buf = ByteArray(len)
            raf.seek(off)
            raf.readFully(buf)
            return buf
        }
        return null
    }

    private fun invalidReport() = DngTagReport(
        validTiffHeader = false,
        uniqueCameraModel = null,
        width = 0,
        height = 0,
        blackLevelCount = 0,
        hasWhiteLevel = false,
        cfaPatternBytes = emptyList(),
        hasColorMatrix1 = false,
        hasColorMatrix2 = false,
        hasAsShotNeutral = false,
        exposureTimeSec = null,
        isoSpeed = null,
        frameRate = null,
        timeCodeText = null
    )
}
