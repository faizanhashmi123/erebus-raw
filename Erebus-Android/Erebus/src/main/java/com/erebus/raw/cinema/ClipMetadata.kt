/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.capability.ColorMatricesReport
import com.erebus.raw.capability.JsonBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Structured clip-level cinema camera metadata stored inside the container extraData JSON
 * and written alongside each recording as `<clipName>.json`.
 */
data class ClipMetadata(
    val clipName: String,
    val cameraId: String,
    val rawFormatName: String,
    val width: Int,
    val height: Int,
    val bitsPerPixel: Int,
    val nominalFps: Double,
    val exactFps: Double,
    val shutterAngleDeg: Double,
    val exposureTimeNs: Long,
    val shutterSpeedText: String,
    val autoExposure: Boolean,
    val eiIso: Int,
    val aeLocked: Boolean,
    val eiState: String = if (autoExposure) ControlStateKind.AUTO.word else ControlStateKind.MANUAL.word,
    val shutterState: String = ControlStateKind.DEFAULT.word,
    val autoWb: Boolean,
    val wbKelvin: Int,
    val wbTint: Float,
    val wbState: String = if (autoWb) ControlStateKind.AUTO.word else ControlStateKind.MANUAL.word,
    val tintState: String = if (kotlin.math.abs(wbTint) < 0.5f) ControlStateKind.DEFAULT.word else ControlStateKind.MANUAL.word,
    val asShotNeutral: List<Double>,
    val rggbGains: List<Double>,
    val autoFocus: Boolean,
    val focusDistanceDiopters: Float,
    val afLocked: Boolean,
    val focusState: String = if (autoFocus) ControlStateKind.AUTO.word else ControlStateKind.MANUAL.word,
    val losslessCompression: Boolean,
    val binned: Boolean,
    val oisEnabled: Boolean,
    val recordAudio: Boolean,
    val audioDeviceName: String,
    val gyroGcsvEnabled: Boolean,
    val previewCurve: String,
    val lutName: String?,
    val timecodeMode: String,
    val startTimecode: String,
    val startTimecodeFrames: Long,
    val recordedAtUtcIso: String,
    val screenOrientation: String = "LANDSCAPE",
    val captureMode: String = CaptureMode.RAW_VIDEO.name,
    val cropPreset: String = CropPreset.FULL.label,
    val cropOriginX: Int = 0,
    val cropOriginY: Int = 0,
    val cropWidth: Int = width,
    val cropHeight: Int = height,
    val burnCropIntoExport: Boolean = false,
    val sensorCropFactor: Double = 1.0
) {
    fun toSidecarJson(): String = JsonBuilder().apply {
        obj {
            writeCinemaFields(this)
        }
    }.toString()

    fun toExtraDataJson(): String = JsonBuilder().apply {
        obj {
            key("cinemaMetadata")
            obj {
                writeCinemaFields(this)
            }
        }
    }.toString()

    private fun writeCinemaFields(b: JsonBuilder) = with(b) {
        field("clipName", clipName)
        field("cameraId", cameraId)
        field("rawFormat", rawFormatName)
        field("width", width)
        field("height", height)
        field("bitsPerPixel", bitsPerPixel)
        field("nominalFps", nominalFps)
        field("exactFps", exactFps)
        field("shutterAngleDeg", shutterAngleDeg)
        field("exposureTimeNs", exposureTimeNs)
        field("shutterSpeedText", shutterSpeedText)
        field("autoExposure", autoExposure)
        field("eiState", eiState)
        field("eiIso", eiIso)
        field("shutterState", shutterState)
        field("aeLocked", aeLocked)
        field("autoWb", autoWb)
        field("wbState", wbState)
        field("wbKelvin", wbKelvin)
        field("tintState", tintState)
        field("wbTint", wbTint.toDouble())
        field("asShotNeutral", asShotNeutral)
        field("rggbGains", rggbGains)
        field("autoFocus", autoFocus)
        field("focusState", focusState)
        field("focusDistanceDiopters", focusDistanceDiopters.toDouble())
        field("afLocked", afLocked)
        field("losslessCompression", losslessCompression)
        field("binned", binned)
        field("oisEnabled", oisEnabled)
        field("recordAudio", recordAudio)
        field("audioDeviceName", audioDeviceName)
        field("gyroGcsvEnabled", gyroGcsvEnabled)
        field("previewCurve", previewCurve)
        fieldNullable("lutName", lutName)
        field("timecodeMode", timecodeMode)
        field("startTimecode", startTimecode)
        field("startTimecodeFrames", startTimecodeFrames)
        field("recordedAtUtcIso", recordedAtUtcIso)
        field("screenOrientation", screenOrientation)
        field("captureMode", captureMode)
        field("cropPreset", cropPreset)
        field("cropOriginX", cropOriginX)
        field("cropOriginY", cropOriginY)
        field("cropWidth", cropWidth)
        field("cropHeight", cropHeight)
        field("burnCropIntoExport", burnCropIntoExport)
        field("sensorCropFactor", sensorCropFactor)
    }

    companion object {
        fun fromUiState(
            clipName: String,
            state: CinemaUiState,
            recordedAtMs: Long = System.currentTimeMillis(),
            colorMatrices: ColorMatricesReport? = null,
            startTimecodeFramesOverride: Long? = null,
            screenOrientationName: String = "LANDSCAPE",
            effectiveRotationDeg: Int = 0,
            resolvedAsShotOverride: FloatArray? = null
        ): ClipMetadata {
            val cropRect = CropGeometry.computeSensorCropRect(
                sensorWidth = state.width,
                sensorHeight = state.height,
                preset = state.cropPreset,
                effectiveRotationDeg = effectiveRotationDeg,
                panXNorm = state.cropPanXNorm,
                panYNorm = state.cropPanYNorm
            )
            val effectiveMatrices = colorMatrices ?: if (state.useFakeCamera) ExposureMath.FAKE_CAMERA_COLOR_MATRICES else null
            val validOverride = resolvedAsShotOverride?.takeIf {
                it.size >= 3 && it[0] > 0.05f && it[1] > 0.05f && it[2] > 0.05f
            }
            val asShot = if (state.autoWb && validOverride != null) {
                val g = validOverride[1].coerceAtLeast(1e-4f)
                floatArrayOf(validOverride[0] / g, 1.0f, validOverride[2] / g)
            } else {
                ExposureMath.kelvinAndTintToCameraAsShotNeutral(state.wbKelvin, state.tint, effectiveMatrices)
            }
            val (clipKelvin, clipTint) = if (state.autoWb && validOverride != null) {
                ExposureMath.cameraNeutralToKelvinAndTint(asShot, effectiveMatrices)
            } else {
                state.wbKelvin to state.tint
            }
            val gains = ExposureMath.asShotNeutralToRgbGains(asShot)
            val exact = ExposureMath.exactFpsValue(state.fps)
            val expNs = if (state.exposureNs > 0L) {
                state.exposureNs
            } else {
                ExposureMath.shutterAngleToExposureNs(state.shutterAngleDeg, state.fps)
            }
            val startTcFrames = startTimecodeFramesOverride ?: when (state.timecodeMode) {
                TimecodeMode.TIME_OF_DAY -> ExposureMath.timeOfDayStartFrames(recordedAtMs, state.fps)
                TimecodeMode.REC_RUN -> 0L
            }
            val startTc = ExposureMath.formatTimecode(0L, state.fps, startTcFrames)
            val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return ClipMetadata(
                clipName = clipName,
                cameraId = state.cameraId,
                rawFormatName = state.rawFormatName,
                width = state.width,
                height = state.height,
                bitsPerPixel = state.bitsPerPixel,
                nominalFps = state.fps,
                exactFps = exact,
                shutterAngleDeg = state.shutterAngleDeg,
                exposureTimeNs = expNs,
                shutterSpeedText = ExposureMath.formatShutterSpeed(expNs),
                autoExposure = state.controlState(ParameterTile.EI) == ControlStateKind.AUTO,
                eiIso = state.eiIso,
                aeLocked = state.aeLocked,
                eiState = state.controlState(ParameterTile.EI).word,
                shutterState = state.controlState(ParameterTile.SHUTTER).word,
                autoWb = state.autoWb,
                wbKelvin = clipKelvin,
                wbTint = clipTint,
                wbState = state.controlState(ParameterTile.WB).word,
                tintState = state.controlState(ParameterTile.TINT).word,
                asShotNeutral = asShot.map { it.toDouble() },
                rggbGains = listOf(gains[0].toDouble(), gains[1].toDouble(), gains[1].toDouble(), gains[2].toDouble()),
                autoFocus = state.autoFocus,
                focusDistanceDiopters = state.focusDistanceDiopters,
                afLocked = state.afLocked,
                focusState = state.controlState(ParameterTile.FOCUS).word,
                losslessCompression = state.losslessCompression,
                binned = state.binEnabled,
                oisEnabled = state.oisEnabled,
                recordAudio = state.recordAudio,
                audioDeviceName = state.selectedAudioDeviceName,
                gyroGcsvEnabled = state.recordGyroGcsv,
                previewCurve = state.previewCurve.name,
                lutName = if (state.lutEnabled) state.lutName else null,
                timecodeMode = if (state.timecodeMode == TimecodeMode.TIME_OF_DAY) "TOD" else "REC_RUN",
                startTimecode = startTc,
                startTimecodeFrames = startTcFrames,
                recordedAtUtcIso = isoFormat.format(Date(recordedAtMs)),
                screenOrientation = screenOrientationName,
                captureMode = state.captureMode.name,
                cropPreset = state.cropPreset.label,
                cropOriginX = cropRect.left,
                cropOriginY = cropRect.top,
                cropWidth = cropRect.width,
                cropHeight = cropRect.height,
                burnCropIntoExport = state.burnCropIntoExport,
                sensorCropFactor = state.sensorCropFactor.toDouble()
            )
        }
    }
}
