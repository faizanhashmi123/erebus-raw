/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.capability

import java.util.Locale

data class RawSizeCapability(
    val format: Int,
    val formatName: String,
    val width: Int,
    val height: Int,
    val minFrameDurationNs: Long,
    val stallDurationNs: Long,
    val maxFps: Double
)

data class HighSpeedVideoConfig(
    val width: Int,
    val height: Int,
    val fpsMin: Int,
    val fpsMax: Int
)

data class ColorMatricesReport(
    val illuminant1: Int,
    val illuminant2: Int,
    val colorTransform1: List<Float>,
    val colorTransform2: List<Float>,
    val calibrationTransform1: List<Float>,
    val calibrationTransform2: List<Float>,
    val forwardMatrix1: List<Float>,
    val forwardMatrix2: List<Float>
)

data class LensPillInfo(
    val cameraId: String,
    val label: String,
    val selectedLabel: String,
    val multiplierLabel: String = label,
    val roleName: String = "Main",
    val facing: String = "BACK",
    val zoomFactor: Float,
    val focalMm: Float,
    val equivalent35Mm: Float,
    val aperture: Float,
    val physicalWidthMm: Float = 0f,
    val physicalHeightMm: Float = 0f,
    val parentLogicalCameraId: String? = null,
    val hasRaw: Boolean,
    val detailBadge: String,
    val unavailableReason: String? = null
) {
    fun compactLabel(selected: Boolean): String = if (selected) selectedLabel else multiplierLabel

    fun sensorSizeLabel(): String = if (physicalWidthMm > 0f && physicalHeightMm > 0f) {
        String.format(Locale.US, "%.2f × %.2f mm", physicalWidthMm, physicalHeightMm)
    } else {
        "Unknown"
    }
}

data class CameraDeviceCapability(
    val cameraId: String,
    val isLogicalMultiCamera: Boolean,
    val physicalCameraIds: List<String>,
    val parentLogicalCameraId: String?,
    val lensFacing: String,
    val hardwareLevel: String,
    val capabilities: List<String>,
    val supportsRawSensor: Boolean,
    val rawFormatsAndSizes: List<RawSizeCapability>,
    val aeTargetFpsRanges: List<Pair<Int, Int>>,
    val supportedCinemaFps: List<Double>,
    val sensorTimestampSource: String,
    val isTimestampRealtime: Boolean,
    val blackLevelPattern: List<Int>,
    val whiteLevel: Int,
    val cfaPattern: String,
    val colorMatrices: ColorMatricesReport?,
    val isoMin: Int,
    val isoMax: Int,
    val exposureTimeMinNs: Long,
    val exposureTimeMaxNs: Long,
    val maxFrameDurationNs: Long,
    val minimumFocusDistanceDiopters: Float,
    val hyperfocalDistanceDiopters: Float,
    val focusDistanceCalibration: String,
    val availableApertures: List<Float>,
    val availableFocalLengths: List<Float>,
    val availableOisModes: List<Int>,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val pixelArrayWidth: Int,
    val pixelArrayHeight: Int,
    val sensorOrientationDeg: Int,
    val aeLockAvailable: Boolean,
    val awbLockAvailable: Boolean,
    val manualSensorAvailable: Boolean,
    val manualPostProcessingAvailable: Boolean,
    val gatingReasons: List<String>,
    val physicalWidthMm: Float = 0f,
    val physicalHeightMm: Float = 0f,
    val highSpeedVideoConfigs: List<HighSpeedVideoConfig> = emptyList(),
    val rawMaxFps: Double = 0.0,
    val surface1080MaxFps: Double = 0.0,
    val surface4kMaxFps: Double = 0.0,
    val isMonochrome: Boolean = false,
    val isDepthOnly: Boolean = false,
    val hiddenFromLensRow: Boolean = false,
    val aeCompMin: Int = 0,
    val aeCompMax: Int = 0,
    val aeCompStep: Float = 0f,
    val maxAeRegions: Int = 0,
    val maxAfRegions: Int = 0,
    val flashAvailable: Boolean = false,
    val supportsHlg10Profile: Boolean = false
) {
    fun supportsRawAtFps(fps: Double): Boolean = rawMaxFps <= 0.0 || rawMaxFps + 0.5 >= fps

    fun maxHighSpeedFps(): Double = highSpeedVideoConfigs.maxOfOrNull { it.fpsMax.toDouble() } ?: 0.0

    fun bestHighSpeed1080pConfig(): HighSpeedVideoConfig? {
        if (highSpeedVideoConfigs.isEmpty()) return null
        val eligible = highSpeedVideoConfigs.filter { it.fpsMax >= 50 && it.width <= 1920 && it.height <= 1080 }
        if (eligible.isEmpty()) return null
        return eligible.sortedWith(
            compareByDescending<HighSpeedVideoConfig> { it.width * it.height }
                .thenBy { if (it.fpsMin == it.fpsMax) 0 else 1 }
                .thenBy { if (it.fpsMax == 60) 0 else if (it.fpsMax == 120) 1 else 2 }
                .thenBy { it.fpsMax }
        ).firstOrNull()
    }
}

data class AudioInputCapability(
    val id: Int,
    val productName: String,
    val typeName: String,
    val sampleRates: List<Int>,
    val channelCounts: List<Int>
)

data class ImuSensorCapability(
    val typeName: String,
    val name: String,
    val vendor: String,
    val minDelayUs: Int,
    val maxDelayUs: Int,
    val resolution: Float
)

data class StorageCapability(
    val appExternalPath: String?,
    val freeBytes: Long,
    val totalBytes: Long,
    val safUri: String?,
    val safWritable: Boolean
)

data class FeatureGate(
    val rawVideoSupported: Boolean,
    val selectedCameraId: String?,
    val maxSupportedRawSize: String?,
    val allowedCinemaFps: List<Double>,
    val manualControlsSupported: Boolean,
    val manualFocusSupported: Boolean,
    val aeLockSupported: Boolean,
    val awbLockSupported: Boolean,
    val oisSupported: Boolean,
    val timestampRealtimeOk: Boolean,
    val imuAvailable: Boolean,
    val audioInputAvailable: Boolean,
    val glesMajorVersion: Int,
    val warnings: List<String>,
    val disabledReasons: Map<String, String>,
    val logVideoEncoder: LogEncoderCapability? = null
)

data class DeviceCapabilityReport(
    val generatedIsoUtc: String,
    val deviceManufacturer: String,
    val deviceModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val abis: List<String>,
    val totalRamBytes: Long,
    val glesVersion: String,
    val cameras: List<CameraDeviceCapability>,
    val audioInputs: List<AudioInputCapability>,
    val imuSensors: List<ImuSensorCapability>,
    val storage: StorageCapability,
    val featureGate: FeatureGate
) {
    fun toJsonString(): String = JsonBuilder().apply {
        obj {
            field("generatedIsoUtc", generatedIsoUtc)
            field("deviceManufacturer", deviceManufacturer)
            field("deviceModel", deviceModel)
            field("androidRelease", androidRelease)
            field("sdkInt", sdkInt)
            field("abis", abis)
            field("totalRamBytes", totalRamBytes)
            field("glesVersion", glesVersion)
            fieldArray("cameras", cameras) { cam ->
                obj {
                    field("cameraId", cam.cameraId)
                    field("isLogicalMultiCamera", cam.isLogicalMultiCamera)
                    field("physicalCameraIds", cam.physicalCameraIds)
                    fieldNullable("parentLogicalCameraId", cam.parentLogicalCameraId)
                    field("lensFacing", cam.lensFacing)
                    field("hardwareLevel", cam.hardwareLevel)
                    field("capabilities", cam.capabilities)
                    field("supportsRawSensor", cam.supportsRawSensor)
                    fieldArray("rawFormatsAndSizes", cam.rawFormatsAndSizes) { sz ->
                        obj {
                            field("format", sz.format)
                            field("formatName", sz.formatName)
                            field("width", sz.width)
                            field("height", sz.height)
                            field("minFrameDurationNs", sz.minFrameDurationNs)
                            field("stallDurationNs", sz.stallDurationNs)
                            field("maxFps", sz.maxFps)
                        }
                    }
                    field("supportedCinemaFps", cam.supportedCinemaFps)
                    field("sensorTimestampSource", cam.sensorTimestampSource)
                    field("isTimestampRealtime", cam.isTimestampRealtime)
                    field("blackLevelPattern", cam.blackLevelPattern)
                    field("whiteLevel", cam.whiteLevel)
                    field("cfaPattern", cam.cfaPattern)
                    field("isoMin", cam.isoMin)
                    field("isoMax", cam.isoMax)
                    field("exposureTimeMinNs", cam.exposureTimeMinNs)
                    field("exposureTimeMaxNs", cam.exposureTimeMaxNs)
                    field("maxFrameDurationNs", cam.maxFrameDurationNs)
                    field("minimumFocusDistanceDiopters", cam.minimumFocusDistanceDiopters.toDouble())
                    field("hyperfocalDistanceDiopters", cam.hyperfocalDistanceDiopters.toDouble())
                    field("focusDistanceCalibration", cam.focusDistanceCalibration)
                    field("aeLockAvailable", cam.aeLockAvailable)
                    field("awbLockAvailable", cam.awbLockAvailable)
                    field("manualSensorAvailable", cam.manualSensorAvailable)
                    field("gatingReasons", cam.gatingReasons)
                }
            }
            fieldArray("audioInputs", audioInputs) { a ->
                obj {
                    field("id", a.id)
                    field("productName", a.productName)
                    field("typeName", a.typeName)
                    field("sampleRates", a.sampleRates)
                    field("channelCounts", a.channelCounts)
                }
            }
            fieldArray("imuSensors", imuSensors) { s ->
                obj {
                    field("typeName", s.typeName)
                    field("name", s.name)
                    field("vendor", s.vendor)
                    field("minDelayUs", s.minDelayUs)
                    field("maxDelayUs", s.maxDelayUs)
                }
            }
            key("storage")
            obj {
                fieldNullable("appExternalPath", storage.appExternalPath)
                field("freeBytes", storage.freeBytes)
                field("totalBytes", storage.totalBytes)
                fieldNullable("safUri", storage.safUri)
                field("safWritable", storage.safWritable)
            }
            key("featureGate")
            obj {
                field("rawVideoSupported", featureGate.rawVideoSupported)
                fieldNullable("selectedCameraId", featureGate.selectedCameraId)
                fieldNullable("maxSupportedRawSize", featureGate.maxSupportedRawSize)
                field("allowedCinemaFps", featureGate.allowedCinemaFps)
                field("manualControlsSupported", featureGate.manualControlsSupported)
                field("manualFocusSupported", featureGate.manualFocusSupported)
                field("aeLockSupported", featureGate.aeLockSupported)
                field("awbLockSupported", featureGate.awbLockSupported)
                field("oisSupported", featureGate.oisSupported)
                field("timestampRealtimeOk", featureGate.timestampRealtimeOk)
                field("imuAvailable", featureGate.imuAvailable)
                field("audioInputAvailable", featureGate.audioInputAvailable)
                field("glesMajorVersion", featureGate.glesMajorVersion)
                field("logVideoSupported", featureGate.logVideoEncoder?.logVideoSupported ?: false)
                field("hevc10BitSupported", featureGate.logVideoEncoder?.hevc10BitSupported ?: false)
                field("warnings", featureGate.warnings)
                fieldMap("disabledReasons", featureGate.disabledReasons)
            }
        }
    }.toString()

    fun formatTextReport(): String = buildString {
        appendLine("Erebus RAW — Device Capability Report")
        appendLine("Generated UTC : $generatedIsoUtc")
        appendLine("Device        : $deviceManufacturer $deviceModel (Android $androidRelease, API $sdkInt)")
        appendLine("ABIs          : ${abis.joinToString(", ")}")
        appendLine("Total RAM     : ${String.format(Locale.US, "%.2f", totalRamBytes / (1024.0 * 1024.0 * 1024.0))} GiB")
        appendLine("OpenGL ES     : $glesVersion")
        appendLine()
        appendLine("--- Feature Gating Summary ---")
        appendLine("RAW Video     : ${if (featureGate.rawVideoSupported) "ENABLED" else "DISABLED"} (camera=${featureGate.selectedCameraId ?: "none"}, maxRaw=${featureGate.maxSupportedRawSize ?: "none"})")
        featureGate.logVideoEncoder?.let { enc ->
            appendLine("Log Video     : ${enc.summaryLabel}")
        }
        appendLine("Allowed FPS   : ${featureGate.allowedCinemaFps.joinToString(", ")}")
        appendLine("Manual Sensor : ${featureGate.manualControlsSupported} | Manual Focus: ${featureGate.manualFocusSupported} | AE Lock: ${featureGate.aeLockSupported} | AWB Lock: ${featureGate.awbLockSupported} | OIS: ${featureGate.oisSupported}")
        appendLine("Clock REALTIME: ${featureGate.timestampRealtimeOk} | IMU: ${featureGate.imuAvailable} | Audio: ${featureGate.audioInputAvailable}")
        featureGate.warnings.forEach { appendLine("WARNING       : $it") }
        featureGate.disabledReasons.forEach { (k, v) -> appendLine("DISABLED [$k]: $v") }
        appendLine()

        for (cam in cameras) {
            val role = if (cam.parentLogicalCameraId != null) {
                "Physical (parent=${cam.parentLogicalCameraId})"
            } else if (cam.isLogicalMultiCamera) {
                "Logical MultiCam (physical=${cam.physicalCameraIds.joinToString(",")})"
            } else {
                "Single Sensor"
            }
            appendLine("=== Camera ID ${cam.cameraId} [$role] ===")
            appendLine("Facing / HW   : ${cam.lensFacing} / ${cam.hardwareLevel}")
            appendLine("Capabilities  : ${cam.capabilities.joinToString(", ")}")
            appendLine("RAW Available : ${cam.supportsRawSensor}")
            appendLine("Timestamp Src : ${cam.sensorTimestampSource} (realtime=${cam.isTimestampRealtime})")
            appendLine("Active/Pixel  : ${cam.activeArrayWidth}x${cam.activeArrayHeight} / ${cam.pixelArrayWidth}x${cam.pixelArrayHeight} (orient=${cam.sensorOrientationDeg} deg)")
            appendLine("CFA Pattern   : ${cam.cfaPattern} | Black: ${cam.blackLevelPattern} | White: ${cam.whiteLevel}")
            appendLine("ISO Range     : ${cam.isoMin}..${cam.isoMax} | Exp ns: ${cam.exposureTimeMinNs}..${cam.exposureTimeMaxNs} | MaxFrameDur ns: ${cam.maxFrameDurationNs}")
            appendLine("Focus Range   : minDist=${cam.minimumFocusDistanceDiopters}D, hyperfocal=${cam.hyperfocalDistanceDiopters}D, cal=${cam.focusDistanceCalibration}")
            appendLine("Optics        : apertures=${cam.availableApertures}, focals=${cam.availableFocalLengths}, oisModes=${cam.availableOisModes}")
            appendLine("AE FPS Ranges : ${cam.aeTargetFpsRanges.joinToString { "[${it.first},${it.second}]" }}")
            if (cam.highSpeedVideoConfigs.isNotEmpty()) {
                appendLine("HighSpeed Cfg : ${cam.highSpeedVideoConfigs.joinToString { "${it.width}x${it.height}@[${it.fpsMin},${it.fpsMax}]" }}")
            }
            appendLine("Cinema FPS    : ${cam.supportedCinemaFps.joinToString(", ")}")
            if (cam.rawFormatsAndSizes.isEmpty()) {
                appendLine("RAW Sizes     : none")
            } else {
                for (sz in cam.rawFormatsAndSizes) {
                    appendLine(
                        String.format(
                            Locale.US,
                            "RAW Stream    : %-10s %4dx%-4d minFrameDur=%8dns maxFps=%.2f stall=%dns",
                            sz.formatName,
                            sz.width,
                            sz.height,
                            sz.minFrameDurationNs,
                            sz.maxFps,
                            sz.stallDurationNs
                        )
                    )
                }
            }
            cam.colorMatrices?.let { m ->
                appendLine("Illuminants   : ref1=${m.illuminant1}, ref2=${m.illuminant2}")
                appendLine("ColorMatrix1  : ${m.colorTransform1.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
                appendLine("ColorMatrix2  : ${m.colorTransform2.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
                appendLine("CalMatrix1    : ${m.calibrationTransform1.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
                appendLine("CalMatrix2    : ${m.calibrationTransform2.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
                appendLine("ForwardMat1   : ${m.forwardMatrix1.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
                appendLine("ForwardMat2   : ${m.forwardMatrix2.joinToString(", ") { String.format(Locale.US, "%.4f", it) }}")
            }
            cam.gatingReasons.forEach { appendLine("Gate Note     : $it") }
            appendLine()
        }

        appendLine("=== Audio Inputs (${audioInputs.size}) ===")
        audioInputs.forEach { a ->
            appendLine("Audio #${a.id} (${a.typeName}): ${a.productName}, rates=${a.sampleRates}, ch=${a.channelCounts}")
        }
        appendLine()
        appendLine("=== IMU Sensors (${imuSensors.size}) ===")
        imuSensors.forEach { s ->
            appendLine("${s.typeName}: ${s.name} (${s.vendor}) minDelay=${s.minDelayUs}us res=${s.resolution}")
        }
        appendLine()
        appendLine("=== Storage ===")
        appendLine(
            String.format(
                Locale.US,
                "App Ext Dir   : %s (free=%.2f GiB / total=%.2f GiB)",
                storage.appExternalPath ?: "unavailable",
                storage.freeBytes / (1024.0 * 1024.0 * 1024.0),
                storage.totalBytes / (1024.0 * 1024.0 * 1024.0)
            )
        )
        appendLine("SAF Folder    : ${storage.safUri ?: "not selected"} (writable=${storage.safWritable})")
    }
}

internal class JsonBuilder {
    private val sb = StringBuilder(2048)
    private val needsComma = ArrayDeque<Boolean>()

    fun obj(block: JsonBuilder.() -> Unit) {
        maybeComma()
        sb.append("{\n")
        needsComma.addLast(false)
        block()
        needsComma.removeLast()
        sb.append('\n').append("  ".repeat(needsComma.size)).append('}')
        if (needsComma.isNotEmpty()) needsComma[needsComma.lastIndex] = true
    }

    fun key(name: String) {
        maybeComma()
        indent()
        sb.append('"').append(escape(name)).append("\": ")
        if (needsComma.isNotEmpty()) needsComma[needsComma.lastIndex] = false
    }

    fun field(name: String, value: String) {
        key(name)
        sb.append('"').append(escape(value)).append('"')
        markComma()
    }

    fun fieldNullable(name: String, value: String?) {
        key(name)
        if (value == null) sb.append("null") else sb.append('"').append(escape(value)).append('"')
        markComma()
    }

    fun field(name: String, value: Int) {
        key(name)
        sb.append(value)
        markComma()
    }

    fun field(name: String, value: Long) {
        key(name)
        sb.append(value)
        markComma()
    }

    fun field(name: String, value: Double) {
        key(name)
        sb.append(if (value.isFinite()) String.format(Locale.US, "%.4f", value) else "0.0")
        markComma()
    }

    fun field(name: String, value: Boolean) {
        key(name)
        sb.append(value)
        markComma()
    }

    @JvmName("fieldStringList")
    fun field(name: String, values: List<String>) {
        key(name)
        sb.append('[')
        values.forEachIndexed { idx, s ->
            if (idx > 0) sb.append(", ")
            sb.append('"').append(escape(s)).append('"')
        }
        sb.append(']')
        markComma()
    }

    @JvmName("fieldNumberList")
    fun field(name: String, values: List<Number>) {
        key(name)
        sb.append('[')
        values.forEachIndexed { idx, n ->
            if (idx > 0) sb.append(", ")
            sb.append(n)
        }
        sb.append(']')
        markComma()
    }

    fun fieldMap(name: String, map: Map<String, String>) {
        key(name)
        obj {
            for ((k, v) in map) {
                field(k, v)
            }
        }
    }

    fun <T> fieldArray(name: String, items: List<T>, render: JsonBuilder.(T) -> Unit) {
        key(name)
        sb.append('[')
        if (items.isNotEmpty()) {
            sb.append('\n')
            needsComma.addLast(false)
            for (item in items) {
                render(item)
            }
            needsComma.removeLast()
            sb.append('\n').append("  ".repeat(needsComma.size))
        }
        sb.append(']')
        markComma()
    }

    private fun maybeComma() {
        if (needsComma.isNotEmpty() && needsComma.last()) {
            sb.append(",\n")
        }
    }

    private fun markComma() {
        if (needsComma.isNotEmpty()) {
            needsComma[needsComma.lastIndex] = true
        }
    }

    private fun indent() {
        repeat(needsComma.size) { sb.append("  ") }
    }

    private fun escape(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    override fun toString(): String = sb.toString()
}
