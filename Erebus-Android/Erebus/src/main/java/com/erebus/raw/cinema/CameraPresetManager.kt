/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.capability.JsonBuilder
import com.squareup.moshi.Moshi
import java.io.File

data class CameraPreset(
    val name: String,
    val fps: Double = 24.0,
    val shutterAngleDeg: Double = 180.0,
    val autoExposure: Boolean = true,
    val eiIso: Int = 400,
    val autoWb: Boolean = true,
    val wbKelvin: Int = 5600,
    val tint: Float = 0f,
    val previewCurve: PreviewCurve = PreviewCurve.DEFAULT_LOG,
    val monitorAsRec709: Boolean = false,
    val lutEnabled: Boolean = false,
    val lutName: String = "OFF",
    val losslessCompression: Boolean = true,
    val binEnabled: Boolean = false,
    val oisEnabled: Boolean = true,
    val frameGuide: FrameGuide = FrameGuide.OFF,
    val safeAreaEnabled: Boolean = false,
    val zebraThresholdPct: Int = 0,
    val focusPeakingLevel: Int = 0,
    val falseColourEnabled: Boolean = false,
    val histogramEnabled: Boolean = false,
    val waveformEnabled: Boolean = false,
    val recordAudio: Boolean = true,
    val recordGyroGcsv: Boolean = true,
    val timecodeMode: TimecodeMode = TimecodeMode.TIME_OF_DAY
) {
    fun applyToState(state: CinemaUiState): CinemaUiState {
        val exp = ExposureMath.shutterAngleToExposureNs(shutterAngleDeg, fps)
        return state.copy(
            fps = fps,
            shutterAngleDeg = shutterAngleDeg,
            exposureNs = exp,
            autoExposure = autoExposure,
            eiIso = eiIso,
            autoWb = autoWb,
            wbKelvin = wbKelvin,
            tint = tint,
            previewCurve = previewCurve,
            monitorAsRec709 = monitorAsRec709,
            lutEnabled = lutEnabled,
            lutName = lutName,
            losslessCompression = losslessCompression,
            binEnabled = binEnabled,
            oisEnabled = oisEnabled,
            frameGuide = frameGuide,
            safeAreaEnabled = safeAreaEnabled,
            zebraThresholdPct = zebraThresholdPct,
            focusPeakingLevel = focusPeakingLevel,
            falseColourEnabled = falseColourEnabled,
            histogramEnabled = histogramEnabled,
            waveformEnabled = waveformEnabled,
            recordAudio = recordAudio,
            recordGyroGcsv = recordGyroGcsv,
            timecodeMode = timecodeMode
        )
    }

    companion object {
        fun fromState(name: String, s: CinemaUiState): CameraPreset = CameraPreset(
            name = name.trim(),
            fps = s.fps,
            shutterAngleDeg = s.shutterAngleDeg,
            autoExposure = s.autoExposure,
            eiIso = s.eiIso,
            autoWb = s.autoWb,
            wbKelvin = s.wbKelvin,
            tint = s.tint,
            previewCurve = s.previewCurve,
            monitorAsRec709 = s.monitorAsRec709,
            lutEnabled = s.lutEnabled,
            lutName = s.lutName,
            losslessCompression = s.losslessCompression,
            binEnabled = s.binEnabled,
            oisEnabled = s.oisEnabled,
            frameGuide = s.frameGuide,
            safeAreaEnabled = s.safeAreaEnabled,
            zebraThresholdPct = s.zebraThresholdPct,
            focusPeakingLevel = s.focusPeakingLevel,
            falseColourEnabled = s.falseColourEnabled,
            histogramEnabled = s.histogramEnabled,
            waveformEnabled = s.waveformEnabled,
            recordAudio = s.recordAudio,
            recordGyroGcsv = s.recordGyroGcsv,
            timecodeMode = s.timecodeMode
        )
    }
}

/**
 * Pure JSON file-backed manager for user cinema camera presets (no UI-thread blocking required).
 */
class CameraPresetManager(private val storeFile: File) {
    private val moshi = Moshi.Builder().build()

    fun listPresets(): List<CameraPreset> {
        if (!storeFile.isFile) return emptyList()
        val text = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        if (text.isBlank()) return emptyList()
        val adapter = moshi.adapter(Map::class.java)
        val root = runCatching { adapter.fromJson(text) }.getOrNull() ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val items = root["presets"] as? List<Map<String, Any?>> ?: return emptyList()
        return items.mapNotNull { parsePreset(it) }
    }

    fun savePreset(preset: CameraPreset) {
        val current = listPresets().filterNot { it.name.equals(preset.name, ignoreCase = true) }.toMutableList()
        current.add(preset)
        writeAll(current)
    }

    fun deletePreset(name: String) {
        val remaining = listPresets().filterNot { it.name.equals(name, ignoreCase = true) }
        writeAll(remaining)
    }

    private fun writeAll(presets: List<CameraPreset>) {
        storeFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val json = JsonBuilder().apply {
            obj {
                fieldArray("presets", presets) { p ->
                    obj {
                        field("name", p.name)
                        field("fps", p.fps)
                        field("shutterAngleDeg", p.shutterAngleDeg)
                        field("autoExposure", p.autoExposure)
                        field("eiIso", p.eiIso)
                        field("autoWb", p.autoWb)
                        field("wbKelvin", p.wbKelvin)
                        field("tint", p.tint.toDouble())
                        field("previewCurve", p.previewCurve.name)
                        field("monitorAsRec709", p.monitorAsRec709)
                        field("lutEnabled", p.lutEnabled)
                        field("lutName", p.lutName)
                        field("losslessCompression", p.losslessCompression)
                        field("binEnabled", p.binEnabled)
                        field("oisEnabled", p.oisEnabled)
                        field("frameGuide", p.frameGuide.name)
                        field("safeAreaEnabled", p.safeAreaEnabled)
                        field("zebraThresholdPct", p.zebraThresholdPct)
                        field("focusPeakingLevel", p.focusPeakingLevel)
                        field("falseColourEnabled", p.falseColourEnabled)
                        field("histogramEnabled", p.histogramEnabled)
                        field("waveformEnabled", p.waveformEnabled)
                        field("recordAudio", p.recordAudio)
                        field("recordGyroGcsv", p.recordGyroGcsv)
                        field("timecodeMode", p.timecodeMode.name)
                    }
                }
            }
        }.toString()
        storeFile.writeText(json, Charsets.UTF_8)
    }

    private fun parsePreset(m: Map<String, Any?>): CameraPreset? {
        val name = m["name"] as? String ?: return null
        fun dbl(k: String, d: Double) = (m[k] as? Number)?.toDouble() ?: d
        fun int(k: String, d: Int) = (m[k] as? Number)?.toInt() ?: d
        fun bool(k: String, d: Boolean) = (m[k] as? Boolean) ?: d
        fun str(k: String, d: String) = (m[k] as? String) ?: d
        return CameraPreset(
            name = name,
            fps = dbl("fps", 24.0),
            shutterAngleDeg = dbl("shutterAngleDeg", 180.0),
            autoExposure = bool("autoExposure", true),
            eiIso = int("eiIso", 400),
            autoWb = bool("autoWb", true),
            wbKelvin = int("wbKelvin", 5600),
            tint = dbl("tint", 0.0).toFloat(),
            previewCurve = PreviewCurve.fromStorageName(str("previewCurve", PreviewCurve.DEFAULT_LOG.name)),
            monitorAsRec709 = bool("monitorAsRec709", false),
            lutEnabled = bool("lutEnabled", false),
            lutName = str("lutName", "OFF"),
            losslessCompression = bool("losslessCompression", true),
            binEnabled = bool("binEnabled", false),
            oisEnabled = bool("oisEnabled", true),
            frameGuide = FrameGuide.entries.firstOrNull { it.name == str("frameGuide", "OFF") } ?: FrameGuide.OFF,
            safeAreaEnabled = bool("safeAreaEnabled", false),
            zebraThresholdPct = int("zebraThresholdPct", 0),
            focusPeakingLevel = int("focusPeakingLevel", 0),
            falseColourEnabled = bool("falseColourEnabled", false),
            histogramEnabled = bool("histogramEnabled", false),
            waveformEnabled = bool("waveformEnabled", false),
            recordAudio = bool("recordAudio", true),
            recordGyroGcsv = bool("recordGyroGcsv", true),
            timecodeMode = TimecodeMode.entries.firstOrNull { it.name == str("timecodeMode", TimecodeMode.TIME_OF_DAY.name) } ?: TimecodeMode.TIME_OF_DAY
        )
    }
}
