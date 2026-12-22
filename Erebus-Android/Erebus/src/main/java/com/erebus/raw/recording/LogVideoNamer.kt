/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import com.erebus.raw.capability.JsonBuilder
import com.erebus.raw.cinema.CinemaUiState
import com.erebus.raw.cinema.ExposureMath
import com.erebus.raw.cinema.LogProfileMath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.min

data class LogVideoSidecarMetadata(
    val clipName: String,
    val videoFilename: String,
    val logCurveId: String,
    val logCurveLabel: String,
    val gamutName: String,
    val codecMime: String,
    val codecName: String?,
    val bitDepth: Int,
    val fallbackUsed: Boolean,
    val fallbackReason: String?,
    val claimedColorStandard: String,
    val claimedColorTransfer: String,
    val width: Int,
    val height: Int,
    val cropPreset: String,
    val cropOriginX: Int,
    val cropOriginY: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    val burnCropIntoExport: Boolean,
    val nominalFps: Double,
    val screenOrientation: String,
    val wbKelvin: Int,
    val wbTint: Float,
    val eiIso: Int,
    val shutterAngleDeg: Double,
    val exposureTimeNs: Long,
    val recordAudio: Boolean,
    val recordedAtUtcIso: String
) {
    fun toJsonString(): String = JsonBuilder().apply {
        obj {
            field("mode", "LOG_VIDEO")
            field("clipName", clipName)
            field("videoFilename", videoFilename)
            field("logCurveId", logCurveId)
            field("logCurveLabel", logCurveLabel)
            field("gamutName", gamutName)
            field("codecMime", codecMime)
            fieldNullable("codecName", codecName)
            field("bitDepth", bitDepth)
            field("fallbackUsed", fallbackUsed)
            fieldNullable("fallbackReason", fallbackReason)
            field("claimedColorStandard", claimedColorStandard)
            field("claimedColorTransfer", claimedColorTransfer)
            field("width", width)
            field("height", height)
            field("cropPreset", cropPreset)
            field("cropOriginX", cropOriginX)
            field("cropOriginY", cropOriginY)
            field("cropWidth", cropWidth)
            field("cropHeight", cropHeight)
            field("burnCropIntoExport", burnCropIntoExport)
            field("nominalFps", nominalFps)
            field("screenOrientation", screenOrientation)
            field("wbKelvin", wbKelvin)
            field("wbTint", wbTint.toDouble())
            field("eiIso", eiIso)
            field("shutterAngleDeg", shutterAngleDeg)
            field("exposureTimeNs", exposureTimeNs)
            field("recordAudio", recordAudio)
            field("recordedAtUtcIso", recordedAtUtcIso)
        }
    }.toString()
}

object LogVideoNamer {

    fun sanitizeCurveToken(curveLabel: String): String {
        val cleaned = curveLabel.uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]+"), "_")
            .trim('_')
        return cleaned.ifEmpty { "LOG" }
    }

    fun buildNormalFilenames(clipPrefix: String): Triple<String, String, String> {
        val fullStem = "${clipPrefix}_NORMAL_H264"
        return Triple(fullStem, "$fullStem.mp4", "$fullStem.json")
    }

    /**
     * Use [hdrHlg] = true ONLY when the camera stream is genuinely HLG10 (API 33+
     * DynamicRangeProfiles.HLG10 + non-legacy Codec2 HEVC Main10 encoder).
     */
    fun buildAppleFilenames(clipPrefix: String, hdrHlg: Boolean): Triple<String, String, String> {
        val fullStem = if (hdrHlg) "${clipPrefix}_APPLE_HLG10" else "${clipPrefix}_APPLE_SDR"
        return Triple(fullStem, "$fullStem.mp4", "$fullStem.json")
    }

    fun buildBaseAndFilenames(
        clipPrefix: String,
        curveToken: String,
        bitDepth: Int,
        codecMime: String
    ): Triple<String, String, String> {
        val safeCurve = sanitizeCurveToken(curveToken)
        val codecTag = when {
            codecMime.contains("hevc", ignoreCase = true) && bitDepth >= 10 -> "HEVC10"
            codecMime.contains("hevc", ignoreCase = true) -> "HEVC8"
            else -> "H264"
        }
        val fullStem = "${clipPrefix}_${safeCurve}_${codecTag}"
        return Triple(fullStem, "$fullStem.mp4", "$fullStem.json")
    }

    fun chooseEncodeDimensions(
        sensorWidth: Int,
        sensorHeight: Int,
        effectiveRotationDeg: Int,
        encoderMaxWidth: Int,
        encoderMaxHeight: Int,
        targetLongEdge: Int = 3840
    ): Pair<Int, Int> {
        val rotated = (effectiveRotationDeg == 90 || effectiveRotationDeg == 270)
        val rawW = if (rotated) sensorHeight else sensorWidth
        val rawH = if (rotated) sensorWidth else sensorHeight
        val safeW = rawW.coerceAtLeast(16)
        val safeH = rawH.coerceAtLeast(16)
        val maxEncW = if (encoderMaxWidth > 0) encoderMaxWidth else 3840
        val maxEncH = if (encoderMaxHeight > 0) encoderMaxHeight else 2160
        // Respect both encoder orientation bounds and requested target long edge without forcing portrait into landscape 2160 height
        val longTarget = targetLongEdge.coerceAtLeast(16)
        val boundW = min(maxEncW, if (safeW >= safeH) longTarget else ((longTarget * safeW.toDouble()) / safeH.toDouble()).toInt().coerceAtLeast(16))
        val boundH = min(maxEncH, if (safeH >= safeW) longTarget else ((longTarget * safeH.toDouble()) / safeW.toDouble()).toInt().coerceAtLeast(16))

        val scaleW = boundW.toDouble() / safeW.toDouble()
        val scaleH = boundH.toDouble() / safeH.toDouble()
        val scale = min(1.0, min(scaleW, scaleH))

        // Preserve exact standard 1080p/4K heights (1080 is mandatory on all Android AVC/HEVC encoders);
        // keep 16-pixel alignment for arbitrary custom crop dimensions.
        val alignDim: (Double) -> Int = { v ->
            val rounded8 = kotlin.math.round(v / 8.0).toInt() * 8
            if (rounded8 == 1080 || rounded8 == 2160 || rounded8 == 1920 || rounded8 == 3840) {
                rounded8.coerceAtLeast(16)
            } else {
                val r = kotlin.math.floor(v / 16.0).toInt() * 16
                r.coerceAtLeast(16)
            }
        }
        val outW = alignDim(safeW * scale).coerceAtMost(maxEncW)
        val outH = alignDim(safeH * scale).coerceAtMost(maxEncH)
        return outW to outH
    }

    fun buildSidecar(
        clipStem: String,
        videoFilename: String,
        state: CinemaUiState,
        codecMime: String,
        codecName: String?,
        bitDepth: Int,
        fallbackUsed: Boolean,
        fallbackReason: String?,
        claimedColorStandard: String,
        claimedColorTransfer: String,
        width: Int,
        height: Int,
        cropRect: com.erebus.raw.cinema.CropRectPx,
        screenOrientation: String,
        recordedAtMs: Long = System.currentTimeMillis()
    ): LogVideoSidecarMetadata {
        val isoFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return LogVideoSidecarMetadata(
            clipName = clipStem,
            videoFilename = videoFilename,
            logCurveId = state.previewCurve.name,
            logCurveLabel = state.previewCurve.compatLabel,
            gamutName = LogProfileMath.gamutName(state.previewCurve),
            codecMime = codecMime,
            codecName = codecName,
            bitDepth = bitDepth,
            fallbackUsed = fallbackUsed,
            fallbackReason = fallbackReason,
            claimedColorStandard = claimedColorStandard,
            claimedColorTransfer = claimedColorTransfer,
            width = width,
            height = height,
            cropPreset = state.cropPreset.label,
            cropOriginX = cropRect.left,
            cropOriginY = cropRect.top,
            cropWidth = cropRect.width,
            cropHeight = cropRect.height,
            burnCropIntoExport = state.burnCropIntoExport,
            nominalFps = ExposureMath.exactFpsValue(state.fps),
            screenOrientation = screenOrientation,
            wbKelvin = state.wbKelvin,
            wbTint = state.tint,
            eiIso = state.eiIso,
            shutterAngleDeg = state.shutterAngleDeg,
            exposureTimeNs = state.exposureNs,
            recordAudio = state.recordAudio,
            recordedAtUtcIso = isoFormatter.format(Date(recordedAtMs))
        )
    }
}
