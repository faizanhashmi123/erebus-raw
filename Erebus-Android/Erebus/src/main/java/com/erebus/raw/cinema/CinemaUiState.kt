/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.capability.DeviceCapabilityReport
import com.erebus.raw.capability.LensPillInfo
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class ParameterTile {
    FPS,
    SHUTTER,
    EI,
    WB,
    TINT,
    FOCUS,
    LUT,
    MONITOR
}

enum class FormatChipKind {
    RESOLUTION,
    FPS,
    ASPECT
}

enum class HomeSheetKind {
    NONE,
    DIAL,
    MONITOR,
    LOOK_STRIP,
    MENU
}

enum class MenuTab(val title: String) {
    CAMERA("CAMERA"),
    RECORDING("RECORDING"),
    MONITORING("MONITORING"),
    AUDIO("AUDIO"),
    SYSTEM("SYSTEM")
}

enum class PreviewCurve(
    val id: Int,
    val label: String,
    val compatLabel: String
) {
    REC709(0, "Rec.709", "Rec.709 (Reference)"),
    LINEAR(1, "Linear", "Linear"),
    BMD_FILM_GEN5(2, "Film Gen5", "Blackmagic Film Gen 5-compatible"),
    ARRI_LOGC3(3, "LogC3", "ARRI LogC3 (EI 800)-compatible"),
    SONY_SLOG3(4, "S-Log3", "Sony S-Log3-compatible"),
    PANASONIC_VLOG(5, "V-Log", "Panasonic V-Log-compatible"),
    CANON_CLOG3(6, "C-Log3", "Canon C-Log3-compatible"),
    FUJI_FLOG2(7, "F-Log2", "Fujifilm F-Log2-compatible"),
    DAVINCI_INTERMEDIATE(8, "DWG Int", "DaVinci Intermediate-compatible"),
    APPLE_LOG(9, "Apple Log", "Apple Log-compatible"),
    ACESCCT(10, "ACEScct", "ACEScct-compatible"),
    HLG(11, "HLG", "HLG (BT.2100)-compatible");

    companion object {
        val DEFAULT_LOG: PreviewCurve = ARRI_LOGC3

        fun fromStorageName(name: String?): PreviewCurve {
            if (name.isNullOrBlank()) return DEFAULT_LOG
            if (name == "LOG") return DEFAULT_LOG
            return entries.firstOrNull { it.name == name } ?: DEFAULT_LOG
        }
    }
}

enum class FrameGuide(val label: String, val ratio: Float) {
    OFF("OFF", 0f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_239_1("2.39:1", 2.39f),
    RATIO_185_1("1.85:1", 1.85f),
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_2_1("2:1", 2.0f)
}

enum class TimecodeMode(val label: String) {
    TIME_OF_DAY("TOD"),
    REC_RUN("00:00")
}

enum class CaptureMode(val label: String) {
    RAW_PHOTO("RAW PHOTO"),
    RAW_VIDEO("RAW VIDEO"),
    LOG_VIDEO("LOG VIDEO"),
    NORMAL("STANDARD"),
    APPLE("QUICK SHARE")
}

enum class PhotoResolutionMode(val label: String, val badgeSuffix: String) {
    SINGLE_12MP("12 MP", ""),
    MERGE_12MP_PLUS("12 MP+", "+"),
    SUPER_RES_48MP_PLUS("48 MP+", "+")
}

enum class PhotoOutputFormat(val id: String, val label: String) {
    RAW("raw", "RAW"),
    RAW_AND_JPEG("raw_jpeg", "RAW+JPEG"),
    JPEG("jpeg", "JPEG");

    val savesDng: Boolean get() = this == RAW || this == RAW_AND_JPEG
    val savesJpeg: Boolean get() = this == RAW_AND_JPEG || this == JPEG

    companion object {
        fun fromId(id: String?): PhotoOutputFormat =
            entries.firstOrNull { it.id == id } ?: RAW
    }
}

enum class PhotoMergeFrames(val label: String, val fixedCount: Int) {
    SMALL("Small", 8),
    MEDIUM("Medium", 16),
    HIGH("High", 24),
    AUTO("Auto", 0)
}

/**
 * Pure deterministic planning & timing maths for RAW PHOTO multi-frame burst capture and
 * Handheld Super-Resolution, verified by unit tests against measured hardware capabilities.
 */
object PhotoSuperResMath {
    const val BASE_BRIGHT_BURST_FPS: Double = 27.5
    const val TRIPOD_GYRO_RMS_THRESH_DEG_S: Float = 0.25f
    const val TRIPOD_HOLD_THRESHOLD_SEC: Double = 1.5
    const val MIN_3X_MEM_TOTAL_MB: Double = 10_000.0
    const val MIN_3X_MEM_AVAIL_MB: Double = 4_096.0

    fun estimateBurstFps(exposureNs: Long): Double {
        val effFrameNs = maxOf(36_363_636L, exposureNs) // capped around ~27.5 fps readout on 12 MP RAW
        return minOf(BASE_BRIGHT_BURST_FPS, 1_000_000_000.0 / effFrameNs.toDouble()).coerceAtLeast(1.0)
    }

    fun effectiveFrameCount(mode: PhotoMergeFrames, exposureNs: Long, gyroRmsDegS: Float): Int {
        if (mode.fixedCount > 0) return mode.fixedCount
        val fps = estimateBurstFps(exposureNs)
        if (gyroRmsDegS < TRIPOD_GYRO_RMS_THRESH_DEG_S) return 24
        val candidates = intArrayOf(24, 16, 8)
        for (n in candidates) {
            if (n.toDouble() / fps <= 1.25) return n
        }
        return 8
    }

    fun holdTimeSeconds(frameCount: Int, burstFps: Double): Double =
        frameCount.toDouble() / burstFps.coerceAtLeast(1.0)

    fun requiresTripod(holdSec: Double): Boolean = holdSec > TRIPOD_HOLD_THRESHOLD_SEC

    fun holdReadoutLine(
        resMode: PhotoResolutionMode,
        framesMode: PhotoMergeFrames,
        exposureNs: Long,
        gyroRmsDegS: Float
    ): String {
        val count = effectiveFrameCount(framesMode, exposureNs, gyroRmsDegS)
        val fps = estimateBurstFps(exposureNs)
        val holdSec = holdTimeSeconds(count, fps)
        val onTripod = gyroRmsDegS < TRIPOD_GYRO_RMS_THRESH_DEG_S
        val advice = when {
            holdSec > TRIPOD_HOLD_THRESHOLD_SEC && !onTripod -> "Use tripod"
            resMode == PhotoResolutionMode.SUPER_RES_48MP_PLUS && onTripod -> "Tripod steady (noise merge)"
            onTripod -> "Tripod OK"
            else -> "Handheld OK"
        }
        val autoTag = if (framesMode == PhotoMergeFrames.AUTO) "Auto · " else ""
        return String.format(Locale.US, "%s%d frames · ~%.1fs · %s", autoTag, count, holdSec, advice)
    }

    fun snapExposureFor50HzFlicker(
        exposureNs: Long,
        iso: Int,
        minExpNs: Long,
        maxExpNs: Long,
        minIso: Int,
        maxIso: Int
    ): Pair<Long, Int> {
        val clampedIn = exposureNs.coerceIn(minExpNs, maxExpNs)
        val safeIso = iso.coerceIn(minIso, maxIso)
        // Below 7.5 ms (<1/133s), 1/100s quantization adds >33% error; snap exposures >= 7.5 ms to 10 ms (1/100s) steps.
        if (clampedIn < 7_500_000L) return clampedIn to safeIso
        val unitNs = 10_000_000L
        val mult = ((clampedIn + unitNs / 2L) / unitNs).coerceAtLeast(1L)
        val snappedExp = (mult * unitNs).coerceIn(minExpNs, maxExpNs)
        val scale = clampedIn.toDouble() / snappedExp.toDouble()
        val compensatedIso = (safeIso.toDouble() * scale).roundToInt().coerceIn(minIso, maxIso)
        return snappedExp to compensatedIso
    }

    fun computeSafeMaxSuperResScale(memTotalMb: Double, memAvailMb: Double): Int =
        if (memTotalMb >= MIN_3X_MEM_TOTAL_MB && memAvailMb >= MIN_3X_MEM_AVAIL_MB) 3 else 2
}

enum class ControlStateKind(val word: String) {
    AUTO("Auto"),
    DEFAULT("Default"),
    MANUAL("Manual")
}

enum class LogVideoCodec(
    val id: String,
    val label: String,
    val mime: String,
    val bitDepth: Int
) {
    PRORES_422("prores422", "ProRes 422", "video/prores", 10),
    PRORES_422_HQ("prores422hq", "ProRes 422 HQ", "video/prores", 10),
    DNXHR_HQX("dnxhr_hqx", "DNxHR HQX", "video/dnxhd", 10),
    HEVC_MAIN10("hevc10", "HEVC Main10", "video/hevc", 10),
    HEVC_8("hevc8", "HEVC 8-bit", "video/hevc", 8),
    H264_8("h264", "H.264 8-bit", "video/avc", 8)
}

enum class LogVideoContainer(val label: String, val extension: String) {
    MP4("MP4", "mp4"),
    MOV("MOV", "mov")
}

enum class LogVideoResolution(val label: String, val targetLongEdge: Int, val preserveSensorAspect: Boolean) {
    FULL_SENSOR("Full Sensor", 4096, true),
    UHD_4K("4K", 3840, false),
    FHD_1080("1080p", 1920, false)
}

enum class NormalVideoResolution(val label: String, val targetLongEdge: Int) {
    FHD_1080("1080p", 1920),
    UHD_4K("4K", 3840)
}

enum class AppleLookPreset(
    val id: String,
    val label: String,
    val lutAsset: String?,
    val isStripPreset: Boolean = true
) {
    NATURAL("natural", "Standard", null, isStripPreset = true),
    VIVID("vivid", "Vivid", "luts/apple/vivid.lut", isStripPreset = true),
    VIVID_WARM("vivid_warm", "Vivid Warm", "luts/apple/vivid_warm.lut", isStripPreset = true),
    VIVID_COOL("vivid_cool", "Vivid Cool", "luts/apple/vivid_cool.lut", isStripPreset = false),
    DRAMATIC("dramatic", "Dramatic", "luts/apple/dramatic.lut", isStripPreset = true),
    DRAMATIC_WARM("dramatic_warm", "Dramatic Warm", "luts/apple/dramatic_warm.lut", isStripPreset = false),
    DRAMATIC_COOL("dramatic_cool", "Dramatic Cool", "luts/apple/dramatic_cool.lut", isStripPreset = false),
    MONO("mono", "Mono", "luts/apple/mono.lut", isStripPreset = true),
    SILVERTONE("silvertone", "Silvertone", "luts/apple/silvertone.lut", isStripPreset = false),
    NOIR("noir", "Noir", "luts/apple/noir.lut", isStripPreset = true);

    companion object {
        fun fromId(id: String?): AppleLookPreset =
            entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

enum class LogBitratePreset(val label: String, val mbps: Int) {
    AUTO("Auto", 0),
    MBPS_25("25 Mbps", 25),
    MBPS_50("50 Mbps", 50),
    MBPS_80("80 Mbps", 80),
    MBPS_120("120 Mbps", 120)
}

enum class RawQualityTier(val label: String, val detail: String, val losslessCompressed: Boolean, val binned: Boolean) {
    HIGH("High", "Full RAW Uncompressed", false, false),
    MEDIUM("Medium", "Full RAW Lossless", true, false),
    LOW("Low", "2x2 Binned Lossless", true, true)
}

enum class FlashMode(val id: String, val label: String) {
    OFF("OFF", "Off"),
    ON("ON", "Flash"),
    TORCH("TORCH", "Torch")
}

/**
 * Pure camera-aware rotation helper aligning Camera2 sensor orientation and display rotation
 * across both Rear (sensor - display) and Front (sensor + display) lenses.
 */
object CameraOrientationMath {
    fun computeClockwiseOutputDegrees(
        sensorOrientationDeg: Int,
        displayRotationDeg: Int,
        isFrontCamera: Boolean,
        isFakeCamera: Boolean
    ): Int {
        val normDisp = ((displayRotationDeg % 360) + 360) % 360
        if (isFakeCamera) {
            return when (normDisp) {
                90 -> 0
                180 -> 270
                270 -> 180
                else -> 90
            }
        }
        return if (isFrontCamera) {
            ((sensorOrientationDeg + normDisp) % 360 + 360) % 360
        } else {
            ((sensorOrientationDeg - normDisp) % 360 + 360) % 360
        }
    }

    fun toScreenOrientation(cwOutputDegrees: Int): com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation =
        when (((cwOutputDegrees % 360) + 360) % 360) {
            0 -> com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.LANDSCAPE
            180 -> com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.REVERSE_LANDSCAPE
            270 -> com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.REVERSE_PORTRAIT
            else -> com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.PORTRAIT
        }

    /**
     * Inverse of GL shader rotateScreenUv: converts normalized viewfinder tap coordinates
     * ([nx], [ny] in [0..1] top-left screen space) into normalized Camera2 sensor active-array
     * coordinates for [cwOutputDegrees].
     */
    fun viewfinderTapToSensorUv(nx: Float, ny: Float, cwOutputDegrees: Int): Pair<Float, Float> {
        val deg = ((cwOutputDegrees % 360) + 360) % 360
        val x = nx.coerceIn(0f, 1f)
        val y = ny.coerceIn(0f, 1f)
        return when (deg) {
            90 -> y to (1f - x)
            180 -> (1f - x) to (1f - y)
            270 -> (1f - y) to x
            else -> x to y
        }
    }
}

/**
 * Dynamically resolves valid frame rates, codecs, and RAW quality tiers from the active
 * (camera, capture mode, resolution, bit depth, codec) capability matrix at runtime.
 */
object DynamicCapabilityResolver {

    fun availableFpsFor(state: CinemaUiState, capability: DeviceCapabilityReport?): List<Double> {
        if (state.captureMode == CaptureMode.APPLE) {
            return listOf(24.0, 30.0)
        }
        val activeCam = capability?.cameras?.firstOrNull { it.cameraId == state.cameraId }
        val baseList = ExposureMath.STANDARD_CINEMA_FPS
        if (state.useFakeCamera || activeCam == null) {
            return baseList
        }

        if (state.captureMode == CaptureMode.NORMAL) {
            val enc = capability.featureGate.logVideoEncoder
            val (tgtW, tgtH) = when (state.normalVideoResolution) {
                NormalVideoResolution.UHD_4K -> 3840 to 2160
                NormalVideoResolution.FHD_1080 -> 1920 to 1080
            }
            val encMaxFps = if (enc != null && enc.h264Supported) enc.maxFpsFor("h264", tgtW, tgtH) else 60.0
            val hs1080 = activeCam.bestHighSpeed1080pConfig()?.fpsMax?.toDouble() ?: 0.0
            val aeMax = activeCam.aeTargetFpsRanges.maxOfOrNull { it.second.toDouble() } ?: 30.0
            val camSurfMax = when (state.normalVideoResolution) {
                NormalVideoResolution.UHD_4K -> minOf(aeMax, if (activeCam.surface4kMaxFps > 0.0) activeCam.surface4kMaxFps else aeMax)
                NormalVideoResolution.FHD_1080 -> maxOf(activeCam.rawMaxFps, hs1080, minOf(aeMax, if (activeCam.surface1080MaxFps > 0.0) activeCam.surface1080MaxFps else aeMax))
            }
            val camMax = maxOf(activeCam.rawMaxFps, camSurfMax).let { if (it <= 0.0) 60.0 else it }
            val effectiveMax = if (encMaxFps > 0.0) minOf(camMax, encMaxFps) else camMax
            val valid = baseList.filter { it <= effectiveMax + 0.5 }
            return if (valid.isNotEmpty()) valid else listOf(23.976, 24.0, 25.0, 30.0)
        }

        if (state.captureMode != CaptureMode.LOG_VIDEO) {
            val filtered = baseList.filter { activeCam.supportsRawAtFps(it) }
            return if (filtered.isNotEmpty()) filtered else listOf(23.976, 24.0, 25.0, 30.0)
        }

        // LOG VIDEO: check BOTH camera readout capability AND selected (codec, bitDepth, resolution) encoder fps bounds
        val enc = capability.featureGate.logVideoEncoder
        val (tgtW, tgtH) = when (state.logVideoResolution) {
            LogVideoResolution.FULL_SENSOR -> activeCam.activeArrayWidth.coerceAtLeast(1920) to activeCam.activeArrayHeight.coerceAtLeast(1080)
            LogVideoResolution.UHD_4K -> 3840 to 2160
            LogVideoResolution.FHD_1080 -> 1920 to 1080
        }
        val encMaxFps = if (enc != null && enc.isCodecSupported(state.logVideoCodec.id, state.logVideoBitDepth)) {
            enc.maxFpsFor(state.logVideoCodec.id, tgtW, tgtH)
        } else {
            0.0
        }

        val hs1080 = activeCam.bestHighSpeed1080pConfig()
        val camMaxFps = when {
            state.logVideoResolution == LogVideoResolution.FHD_1080 && hs1080 != null ->
                maxOf(activeCam.rawMaxFps, hs1080.fpsMax.toDouble())
            else -> activeCam.rawMaxFps
        }.let { if (it <= 0.0) 30.0 else it }

        val effectiveMax = if (encMaxFps > 0.0) minOf(camMaxFps, encMaxFps) else camMaxFps
        val valid = baseList.filter { it <= effectiveMax + 0.5 }
        return if (valid.isNotEmpty()) valid else listOf(23.976, 24.0, 25.0, 30.0)
    }

    fun availableCurvesFor(mode: CaptureMode): List<PreviewCurve> = when (mode) {
        CaptureMode.RAW_PHOTO -> emptyList()
        CaptureMode.NORMAL -> listOf(PreviewCurve.REC709)
        CaptureMode.APPLE -> emptyList()
        CaptureMode.RAW_VIDEO, CaptureMode.LOG_VIDEO -> PreviewCurve.entries
    }

    fun availableRawQualityTiers(state: CinemaUiState): List<RawQualityTier> {
        return if (state.captureMode == CaptureMode.RAW_VIDEO) {
            listOf(RawQualityTier.HIGH, RawQualityTier.MEDIUM, RawQualityTier.LOW)
        } else {
            // RAW PHOTO has no 2x2 binning path -> only show High (Uncompressed) & Medium (Lossless)
            listOf(RawQualityTier.HIGH, RawQualityTier.MEDIUM)
        }
    }
}

data class MenuRowItem(
    val id: String,
    val label: String,
    val value: String,
    val enabled: Boolean = true,
    val disabledReason: String? = null,
    val shortValue: String? = null
)

/**
 * Pure immutable UI & capture configuration state for Erebus Cinema UI,
 * enabling deterministic unit testing across all tiles, format badges, and menus.
 */
data class CinemaUiState(
    val cameraId: String = "0",
    val captureMode: CaptureMode = CaptureMode.RAW_VIDEO,
    val useFakeCamera: Boolean = false,
    val rawFormatName: String = "RAW 10-bit",
    val width: Int = 1280,
    val height: Int = 720,
    val bitsPerPixel: Int = 10,
    val fps: Double = 24.0,
    val shutterAngleDeg: Double = 180.0,
    val exposureNs: Long = 20_833_333L,
    val autoExposure: Boolean = true,
    val manualEiActive: Boolean? = null,
    val manualShutterPhotoActive: Boolean = false,
    val eiIso: Int = 400,
    val autoWb: Boolean = true,
    val wbKelvinManual: Boolean = false,
    val wbKelvin: Int = 5600,
    val tint: Float = 0.0f,
    val autoFocus: Boolean = true,
    val focusDistanceDiopters: Float = 0.0f,
    val focusMagnifyEnabled: Boolean = false,
    val aeLocked: Boolean = false,
    val afLocked: Boolean = false,
    val oisEnabled: Boolean = true,
    val orientationLocked: Boolean = false,
    val orientationLabel: String = "AUTO",
    val photoBurstCount: Int = 1,
    val photoTimerSec: Int = 0,
    val photoCapturing: Boolean = false,
    val photoResolutionMode: PhotoResolutionMode = PhotoResolutionMode.SINGLE_12MP,
    val photoMergeFrames: PhotoMergeFrames = PhotoMergeFrames.MEDIUM,
    val photoMergeScale: Int = 2,
    val maxPhotoSuperResScale: Int = 2,
    val photoHdrBracketEnabled: Boolean = false,
    val antiFlicker50HzEnabled: Boolean = false,
    val keepBurstFramesEnabled: Boolean = false,
    val photoBurstCaptureIndex: Int = 0,
    val photoBurstCaptureTotal: Int = 0,
    val backgroundMergeCount: Int = 0,
    val backgroundMergePercent: Int = 0,
    val liveGyroRmsDegPerSec: Float = 0.6f,
    val photoFilterEnabled: Boolean = false,
    val selectedPhotoFilterId: String = PhotoFilterCatalog.DEFAULT_FILTER_ID,
    val activeRecordingMode: CaptureMode? = null,
    val logFallbackWarning: String? = null,
    val manualTrayOpen: Boolean = false,
    val monitorBarOpen: Boolean = false,
    val previewCurve: PreviewCurve = PreviewCurve.DEFAULT_LOG,
    val monitorAsRec709: Boolean = false,
    val lutName: String = "OFF",
    val lutEnabled: Boolean = false,
    val histogramEnabled: Boolean = false,
    val waveformEnabled: Boolean = false,
    val falseColourEnabled: Boolean = false,
    val zebraThresholdPct: Int = 0, // 0=OFF, or 70/80/90/95/100
    val focusPeakingLevel: Int = 0, // 0=OFF, 1=LOW, 2=HIGH
    val frameGuide: FrameGuide = FrameGuide.OFF,
    val safeAreaEnabled: Boolean = false,
    val cleanFeedEnabled: Boolean = false,
    val losslessCompression: Boolean = true,
    val rawQualityTier: RawQualityTier = RawQualityTier.MEDIUM,
    val logVideoCodec: LogVideoCodec = LogVideoCodec.HEVC_MAIN10,
    val logVideoBitDepth: Int = 10,
    val logVideoContainer: LogVideoContainer = LogVideoContainer.MP4,
    val logVideoResolution: LogVideoResolution = LogVideoResolution.FULL_SENSOR,
    val logVideoBitrate: LogBitratePreset = LogBitratePreset.MBPS_50,
    val colorChroma: Float = 1.0f,
    val colorShadow: Float = 0.0f,
    val colorMagenta: Float = 0.0f,
    val cropWidthPct: Int = 0,
    val cropHeightPct: Int = 0,
    val cropPreset: CropPreset = CropPreset.FULL,
    val cropPanXNorm: Float = 0f,
    val cropPanYNorm: Float = 0f,
    val burnCropIntoExport: Boolean = true,
    val selectedSensorCropId: String = "1x",
    val sensorCropFactor: Float = 1.0f,
    val sensorCropOptions: List<SensorCropOption> = emptyList(),
    val binEnabled: Boolean = false,
    val recordAudio: Boolean = true,
    val selectedAudioDeviceId: Int = -1,
    val selectedAudioDeviceName: String = "System Default",
    val recordGyroGcsv: Boolean = true,
    val timecodeMode: TimecodeMode = TimecodeMode.TIME_OF_DAY,
    val recStartTimecodeFrames: Long = 0L,
    val safTreeLabel: String = "App External",
    val isRecording: Boolean = false,
    val recordedFrames: Long = 0L,
    val writtenFps: Float = 0.0f,
    val droppedFrames: Int = 0,
    val bufferFillRatio: Float = 0.0f,
    val remainingSeconds: Long = 0L,
    val estimatedGbPerMin: Double = 0.0,
    val batteryPercent: Int = 100,
    val batteryTempC: Float = 25.0f,
    val thermalStatusLabel: String = "OK",
    val activeTile: ParameterTile? = null,
    val activeFormatChip: FormatChipKind? = null,
    val homeSheetKind: HomeSheetKind = HomeSheetKind.NONE,
    val levelEnabled: Boolean = false,
    val levelRollDeg: Float = 0f,
    val levelFlat: Boolean = false,
    val cameraStarting: Boolean = true,
    val cameraFailedMessage: String? = null,
    val lensPills: List<LensPillInfo> = emptyList(),
    val uiSoundsEnabled: Boolean = true,
    val menuOpen: Boolean = false,
    val activeMenuTab: MenuTab = MenuTab.CAMERA,
    val selectedMenuRowId: String? = null,
    val photoOutputFormat: PhotoOutputFormat = PhotoOutputFormat.RAW,
    val recordingBytesWritten: Long = 0L,
    val normalVideoResolution: NormalVideoResolution = NormalVideoResolution.UHD_4K,
    val normalFilterEnabled: Boolean = false,
    val selectedNormalFilterId: String = "standard",
    val appleVideoResolution: NormalVideoResolution = NormalVideoResolution.UHD_4K,
    val appleHdrEnabled: Boolean = true,
    val appleLookPreset: AppleLookPreset = AppleLookPreset.NATURAL,
    val zoomRatio: Float = 1.0f,
    val exposureCompSteps: Int = 0,
    val audioLevelNorm: Float = 0f,
    val flashMode: FlashMode = FlashMode.OFF,
    val captureReportEnabled: Boolean = true,
    val warmupFixesEnabled: Boolean = true,
    val photoJpegLookId: String = "natural"
) {
    fun effectiveBurstOutputFormat(hdrBracket: Boolean): PhotoOutputFormat =
        if (hdrBracket && photoOutputFormat == PhotoOutputFormat.RAW) {
            PhotoOutputFormat.RAW_AND_JPEG
        } else {
            photoOutputFormat
        }

    fun formatBadgeText(): String {
        val fpsLabel = if (abs(fps - 23.976) < 0.01) {
            "23.98p"
        } else if (abs(fps - fps.roundToInt()) < 0.05) {
            "${fps.roundToInt()}p"
        } else {
            String.format(Locale.US, "%.2fp", fps)
        }
        val bitLabel = "${
            when (captureMode) {
                CaptureMode.NORMAL -> 8
                CaptureMode.APPLE -> if (appleHdrEnabled) 10 else 8
                else -> bitsPerPixel
            }
        }-bit"
        val modePrefix = when {
            useFakeCamera && isRecording -> "SIM · REC"
            useFakeCamera -> "NO RAW · SIM"
            isRecording -> "REC"
            captureMode == CaptureMode.RAW_PHOTO -> "PHOTO"
            captureMode == CaptureMode.LOG_VIDEO -> "LOG"
            captureMode == CaptureMode.NORMAL -> "STD"
            captureMode == CaptureMode.APPLE -> if (appleHdrEnabled) "HLG" else "SDR"
            else -> "RAW"
        }
        return if (captureMode == CaptureMode.RAW_PHOTO && !isRecording) {
            "$modePrefix · $bitLabel"
        } else {
            "$modePrefix · $fpsLabel · $bitLabel"
        }
    }

    fun simulatedWarningText(isDebugBuild: Boolean): String? {
        if (!useFakeCamera) return null
        return if (isDebugBuild) {
            "NO RAW CAMERA – SIMULATED"
        } else {
            "NO RAW CAMERA – SIMULATED (REC DISABLED)"
        }
    }

    fun formatSensorResolutionText(): String {
        val factorStr = if (sensorCropFactor > 1.05f) String.format(Locale.US, " · %.2fx", sensorCropFactor) else ""
        val cropStr = if (cropPreset != CropPreset.FULL) " · ${cropPreset.label}" else ""
        return "$rawFormatName ${width}x$height$factorStr$cropStr"
    }

    fun formatRemainingTimeText(): String {
        if (remainingSeconds <= 0L) return "--:--"
        val hrs = remainingSeconds / 3600
        val mins = (remainingSeconds % 3600) / 60
        val secs = remainingSeconds % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun formatResolutionChipLabel(): String {
        if (captureMode == CaptureMode.RAW_PHOTO) {
            val baseMp = ((width.toLong() * height.toLong()) / 1_000_000.0).roundToInt().coerceAtLeast(1)
            return when (photoResolutionMode) {
                PhotoResolutionMode.SINGLE_12MP -> "$baseMp MP"
                PhotoResolutionMode.MERGE_12MP_PLUS -> "$baseMp MP+"
                PhotoResolutionMode.SUPER_RES_48MP_PLUS -> {
                    val effScale = photoMergeScale.coerceIn(2, maxPhotoSuperResScale.coerceAtLeast(2))
                    "${baseMp * effScale * effScale} MP+"
                }
            }
        }
        if (captureMode == CaptureMode.LOG_VIDEO) {
            return when (logVideoResolution) {
                LogVideoResolution.FULL_SENSOR -> "Full"
                LogVideoResolution.UHD_4K -> "4K"
                LogVideoResolution.FHD_1080 -> "1080p"
            }
        }
        if (captureMode == CaptureMode.NORMAL) {
            return normalVideoResolution.label
        }
        if (captureMode == CaptureMode.APPLE) {
            return appleVideoResolution.label
        }
        return when {
            width >= 3800 -> "4K"
            width >= 2500 -> "2.8K"
            width >= 1900 -> "FHD"
            width >= 1200 -> "HD"
            else -> "${width}p"
        }
    }

    fun formatRecordingBytesLabel(): String {
        val b = recordingBytesWritten.coerceAtLeast(0L)
        return when {
            b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
            b >= 1_048_576L -> String.format(Locale.US, "%.0f MB", b / 1_048_576.0)
            b >= 1024L -> String.format(Locale.US, "%d KB", b / 1024L)
            else -> "$b B"
        }
    }

    fun formatFpsChipLabel(): String = if (abs(fps - 23.976) < 0.01) {
        "23.98"
    } else if (abs(fps - fps.roundToInt()) < 0.05) {
        "${fps.roundToInt()}"
    } else {
        String.format(Locale.US, "%.1f", fps)
    }

    fun formatAspectChipLabel(): String {
        if (cropPreset == CropPreset.FULL) {
            return if (captureMode == CaptureMode.RAW_PHOTO) "4:3" else "Full"
        }
        return cropPreset.label.removeSuffix(":1")
    }

    fun formatStorageRemainingLabel(): String {
        if (captureMode == CaptureMode.RAW_PHOTO) {
            if (remainingSeconds <= 0L) return "--"
            val approxDngSec = (estimatedGbPerMin * 1024.0 / 60.0).coerceAtLeast(1.0)
            val approxFreeMb = remainingSeconds * approxDngSec
            val approxShots = (approxFreeMb / 18.0).toLong().coerceAtLeast(0L)
            return String.format(Locale.US, "%,d", approxShots)
        }
        if (remainingSeconds <= 0L) return "-- min"
        val mins = (remainingSeconds / 60L).coerceAtLeast(1L)
        return if (mins >= 60L) {
            "${mins / 60L}h ${mins % 60L}m"
        } else {
            "$mins min"
        }
    }

    fun tileDisplayValue(tile: ParameterTile): String = when (tile) {
        ParameterTile.FPS -> if (abs(fps - 23.976) < 0.01) "23.976" else String.format(Locale.US, "%.0f", fps)
        ParameterTile.SHUTTER -> if (captureMode == CaptureMode.RAW_PHOTO) {
            ExposureMath.formatShutterSpeed(exposureNs)
        } else {
            ExposureMath.formatShutterAngle(shutterAngleDeg)
        }
        ParameterTile.EI -> if (autoExposure) "A $eiIso" else "$eiIso"
        ParameterTile.WB -> if (autoWb) "AWB" else "${wbKelvin}K"
        ParameterTile.TINT -> if (abs(tint) < 0.5f) "0" else String.format(Locale.US, "%+d", tint.roundToInt())
        ParameterTile.FOCUS -> if (autoFocus) "AF" else if (focusDistanceDiopters <= 0.01f) "∞" else String.format(Locale.US, "%.2fm", 1.0f / focusDistanceDiopters)
        ParameterTile.LUT -> when {
            captureMode == CaptureMode.RAW_PHOTO ->
                if (photoFilterEnabled) PhotoFilterCatalog.findById(selectedPhotoFilterId).shortName else "OFF"
            captureMode == CaptureMode.NORMAL -> when {
                normalFilterEnabled -> PhotoFilterCatalog.findById(selectedNormalFilterId).shortName
                lutEnabled && lutName != "OFF" -> lutName
                else -> "Standard"
            }
            captureMode == CaptureMode.APPLE -> appleLookPreset.label
            lutEnabled && lutName != "OFF" -> lutName
            else -> previewCurve.label.uppercase(Locale.US)
        }
        ParameterTile.MONITOR -> if (hasAnyMonitorToolActive()) "On" else "Off"
    }

    fun homeTileDisplayValue(tile: ParameterTile): String = when (tile) {
        ParameterTile.EI -> "$eiIso"
        ParameterTile.WB -> "${wbKelvin}K"
        ParameterTile.FOCUS -> if (autoFocus) "AF" else if (focusDistanceDiopters <= 0.01f) "∞" else String.format(Locale.US, "%.1fm", 1.0f / focusDistanceDiopters)
        ParameterTile.LUT -> when {
            captureMode == CaptureMode.RAW_PHOTO ->
                if (photoFilterEnabled) PhotoFilterCatalog.findById(selectedPhotoFilterId).shortName else "Filter"
            captureMode == CaptureMode.NORMAL -> when {
                normalFilterEnabled -> PhotoFilterCatalog.findById(selectedNormalFilterId).shortName
                lutEnabled && lutName != "OFF" -> lutName
                else -> "Standard"
            }
            captureMode == CaptureMode.APPLE -> appleLookPreset.label
            lutEnabled && lutName != "OFF" -> lutName
            else -> previewCurve.label
        }
        ParameterTile.MONITOR -> if (hasAnyMonitorToolActive()) "On" else "Off"
        else -> tileDisplayValue(tile)
    }

    fun hasAnyMonitorToolActive(): Boolean =
        histogramEnabled || waveformEnabled || falseColourEnabled ||
            zebraThresholdPct > 0 || focusPeakingLevel > 0 ||
            frameGuide != FrameGuide.OFF || safeAreaEnabled || levelEnabled ||
            focusMagnifyEnabled || lutEnabled

    /**
     * Strict value-derived state (Auto, Default, Manual) per Item 4.
     * Amber exists only when [ControlStateKind.MANUAL].
     */
    fun controlState(tile: ParameterTile, wbTintMode: Boolean = false): ControlStateKind = when (tile) {
        ParameterTile.EI -> when {
            autoExposure -> ControlStateKind.AUTO
            manualEiActive != null -> if (manualEiActive) ControlStateKind.MANUAL else ControlStateKind.AUTO
            else -> ControlStateKind.MANUAL
        }
        ParameterTile.SHUTTER -> if (captureMode == CaptureMode.RAW_PHOTO) {
            if (autoExposure || !manualShutterPhotoActive) ControlStateKind.AUTO else ControlStateKind.MANUAL
        } else {
            if (abs(shutterAngleDeg - 180.0) < 0.05) ControlStateKind.DEFAULT else ControlStateKind.MANUAL
        }
        ParameterTile.WB -> if (wbTintMode) {
            if (abs(tint) < 0.5f) ControlStateKind.DEFAULT else ControlStateKind.MANUAL
        } else {
            if (autoWb && abs(tint) < 0.5f) ControlStateKind.AUTO else ControlStateKind.MANUAL
        }
        ParameterTile.TINT -> if (abs(tint) < 0.5f) ControlStateKind.DEFAULT else ControlStateKind.MANUAL
        ParameterTile.FOCUS -> if (autoFocus) ControlStateKind.AUTO else ControlStateKind.MANUAL
        ParameterTile.LUT -> when {
            captureMode == CaptureMode.RAW_PHOTO ->
                if (photoFilterEnabled) ControlStateKind.MANUAL else ControlStateKind.DEFAULT
            captureMode == CaptureMode.NORMAL ->
                if (normalFilterEnabled || lutEnabled) ControlStateKind.MANUAL else ControlStateKind.DEFAULT
            captureMode == CaptureMode.APPLE ->
                if (appleLookPreset != AppleLookPreset.NATURAL) ControlStateKind.MANUAL else ControlStateKind.DEFAULT
            else ->
                if (lutEnabled || previewCurve != PreviewCurve.DEFAULT_LOG) ControlStateKind.MANUAL else ControlStateKind.DEFAULT
        }
        ParameterTile.MONITOR -> if (hasAnyMonitorToolActive()) ControlStateKind.MANUAL else ControlStateKind.DEFAULT
        ParameterTile.FPS -> ControlStateKind.DEFAULT
    }

    fun tileStateLabel(tile: ParameterTile, wbTintMode: Boolean = false): String {
        if (tile == ParameterTile.WB && !wbTintMode && controlState(ParameterTile.WB) == ControlStateKind.AUTO && isRecording) {
            return "Auto, locked"
        }
        return controlState(tile, wbTintMode).word
    }

    fun isTileManual(tile: ParameterTile): Boolean = controlState(tile) == ControlStateKind.MANUAL

    fun withManualEi(iso: Int): CinemaUiState = copy(
        manualEiActive = true,
        autoExposure = false,
        eiIso = iso
    )

    fun withShutterAngle(angleDeg: Double, exposureNs: Long): CinemaUiState {
        val isDefaultAngle = abs(angleDeg - 180.0) < 0.05
        val eiIsManual = manualEiActive ?: !autoExposure
        val nextAutoExp = isDefaultAngle && !eiIsManual
        return copy(
            shutterAngleDeg = if (isDefaultAngle) 180.0 else angleDeg,
            exposureNs = exposureNs,
            manualEiActive = eiIsManual,
            autoExposure = nextAutoExp,
            aeLocked = false
        )
    }

    fun withPhotoShutterSpeed(exposureNs: Long): CinemaUiState = copy(
        manualShutterPhotoActive = true,
        manualEiActive = manualEiActive ?: !autoExposure,
        autoExposure = false,
        exposureNs = exposureNs,
        aeLocked = false
    )

    fun withWbAndTint(auto: Boolean, kelvin: Int, tintVal: Float, kelvinEdited: Boolean): CinemaUiState {
        if (auto) {
            return copy(autoWb = true, wbKelvinManual = false, wbKelvin = kelvin, tint = 0f)
        }
        val cleanTint = if (abs(tintVal) < 0.5f) 0f else tintVal
        val effManual = kelvinEdited || abs(cleanTint) >= 0.5f
        return copy(
            autoWb = !effManual,
            wbKelvinManual = kelvinEdited,
            wbKelvin = kelvin,
            tint = cleanTint
        )
    }

    fun withFocus(auto: Boolean, diopters: Float): CinemaUiState = copy(
        autoFocus = auto,
        focusDistanceDiopters = diopters,
        afLocked = false
    )

    fun withControlReset(tile: ParameterTile, wbTintMode: Boolean = false, defaultExpNs: Long = exposureNs): CinemaUiState =
        when (tile) {
            ParameterTile.EI -> {
                val shutterIsManual = if (captureMode == CaptureMode.RAW_PHOTO) {
                    manualShutterPhotoActive
                } else {
                    abs(shutterAngleDeg - 180.0) >= 0.05
                }
                copy(
                    manualEiActive = false,
                    autoExposure = !shutterIsManual,
                    aeLocked = false,
                    exposureCompSteps = 0
                )
            }
            ParameterTile.SHUTTER -> if (captureMode == CaptureMode.RAW_PHOTO) {
                val eiIsManual = manualEiActive == true
                copy(
                    manualShutterPhotoActive = false,
                    autoExposure = !eiIsManual,
                    aeLocked = false
                )
            } else {
                val eiIsManual = manualEiActive == true
                copy(
                    shutterAngleDeg = 180.0,
                    exposureNs = defaultExpNs,
                    autoExposure = !eiIsManual,
                    aeLocked = false
                )
            }
            ParameterTile.TINT -> {
                val effManual = wbKelvinManual
                copy(
                    tint = 0f,
                    autoWb = !effManual
                )
            }
            ParameterTile.WB -> if (wbTintMode) {
                val effManual = wbKelvinManual
                copy(tint = 0f, autoWb = !effManual)
            } else {
                copy(autoWb = true, wbKelvinManual = false, wbKelvin = 5600, tint = 0f)
            }
            ParameterTile.FOCUS -> copy(autoFocus = true, focusDistanceDiopters = 0f, afLocked = false)
            ParameterTile.LUT -> when (captureMode) {
                CaptureMode.RAW_PHOTO -> copy(photoFilterEnabled = false)
                CaptureMode.NORMAL -> copy(normalFilterEnabled = false, selectedNormalFilterId = "standard", lutEnabled = false)
                CaptureMode.APPLE -> copy(appleLookPreset = AppleLookPreset.NATURAL, lutEnabled = false)
                else -> copy(lutEnabled = false, monitorAsRec709 = false, previewCurve = PreviewCurve.DEFAULT_LOG)
            }
            ParameterTile.MONITOR -> copy(
                histogramEnabled = false,
                waveformEnabled = false,
                zebraThresholdPct = 0,
                focusPeakingLevel = 0,
                falseColourEnabled = false,
                frameGuide = FrameGuide.OFF,
                safeAreaEnabled = false,
                levelEnabled = false,
                focusMagnifyEnabled = false
            )
            ParameterTile.FPS -> copy(fps = 24.0)
        }

    fun buildMenuRows(tab: MenuTab, capability: DeviceCapabilityReport?): List<MenuRowItem> {
        val gate = capability?.featureGate
        val activeCam = capability?.cameras?.firstOrNull { it.cameraId == cameraId }
        return when (tab) {
            MenuTab.CAMERA -> listOf(
                MenuRowItem(
                    id = "cam_source",
                    label = "Input Source",
                    value = if (useFakeCamera) "Simulated Chart" else "Phone Sensor"
                ),
                MenuRowItem(
                    id = "cam_id",
                    label = "Sensor / Lens",
                    value = if (useFakeCamera) {
                        "Test Chart"
                    } else {
                        val matchPill = lensPills.firstOrNull { it.cameraId == cameraId }
                        matchPill?.selectedLabel ?: if (activeCam?.lensFacing == "FRONT") "Front 1x" else "Main 1x"
                    },
                    enabled = !useFakeCamera && (capability?.cameras?.any { it.supportsRawSensor } == true),
                    disabledReason = if (useFakeCamera) "Controlled by simulated chart" else gate?.disabledReasons?.get("raw_recording")
                ),
                MenuRowItem(
                    id = "cam_raw_mode",
                    label = "RAW Format",
                    value = if (sensorCropFactor > 1.05f) {
                        String.format(Locale.US, "%s (%dx%d · %.2fx)", rawFormatName, width, height, sensorCropFactor)
                    } else {
                        "$rawFormatName (${width}x$height)"
                    }
                ),
            ) + (if (sensorCropOptions.size > 1 && !useFakeCamera) {
                val activeCrop = sensorCropOptions.firstOrNull { it.id == selectedSensorCropId } ?: sensorCropOptions.first()
                listOf(
                    MenuRowItem(
                        id = "cam_sensor_crop",
                        label = "Sensor Crop Mode",
                        value = activeCrop.label
                    )
                )
            } else {
                emptyList()
            }) + listOf(
                MenuRowItem(
                    id = "cam_ae_lock",
                    label = "AE Lock",
                    value = if (aeLocked) "LOCKED" else "OFF",
                    enabled = useFakeCamera || (gate?.aeLockSupported != false),
                    disabledReason = gate?.disabledReasons?.get("ae_lock")
                ),
                MenuRowItem(
                    id = "cam_af_lock",
                    label = "AF Lock",
                    value = if (afLocked) "LOCKED" else "OFF"
                ),
                MenuRowItem(
                    id = "cam_ois",
                    label = "Optical Stabilization (OIS)",
                    value = if (oisEnabled) "ON" else "OFF",
                    enabled = useFakeCamera || (gate?.oisSupported == true),
                    disabledReason = gate?.disabledReasons?.get("ois") ?: "OIS not supported on selected sensor"
                ),
                MenuRowItem(
                    id = "cam_lock_orientation",
                    label = "Lock orientation",
                    value = if (orientationLocked) "LOCKED ($orientationLabel)" else "OFF ($orientationLabel)"
                ),
                MenuRowItem(
                    id = "cam_photo_format",
                    label = "Photo File Format",
                    value = photoOutputFormat.label
                ),
                MenuRowItem(
                    id = "cam_photo_burst",
                    label = "RAW Photo Burst",
                    value = if (photoBurstCount <= 1) "SINGLE (1)" else "BURST x$photoBurstCount"
                ),
                MenuRowItem(
                    id = "cam_photo_timer",
                    label = "RAW Photo 2s Timer",
                    value = if (photoTimerSec > 0) "2s TIMER" else "OFF"
                ),
                MenuRowItem(
                    id = "cam_log_encoder",
                    label = "LOG Video Encoder",
                    value = gate?.logVideoEncoder?.pillLabel ?: "PROBING...",
                    enabled = gate?.logVideoEncoder?.logVideoSupported ?: true,
                    disabledReason = gate?.disabledReasons?.get("log_video"),
                    shortValue = if (gate?.logVideoEncoder?.h264Supported == true && gate.logVideoEncoder.hevc10BitSupported == false) "H.264 8-bit" else null
                ),
                MenuRowItem(
                    id = "cam_log_bitdepth",
                    label = "Log Bit Depth",
                    value = "${logVideoBitDepth}-bit",
                    enabled = logVideoBitDepth == 8 || (gate?.logVideoEncoder?.hevc10BitSupported == true || gate?.logVideoEncoder?.proresSupported == true || gate?.logVideoEncoder?.dnxhrSupported == true),
                    disabledReason = "10-bit Log encoder unavailable on device"
                ),
                MenuRowItem(
                    id = "cam_color_chroma",
                    label = "Color Chroma",
                    value = String.format(Locale.US, "%.2fx", colorChroma)
                ),
                MenuRowItem(
                    id = "cam_color_shadow",
                    label = "Color Shadow Lift",
                    value = String.format(Locale.US, "%+.2f", colorShadow)
                ),
                MenuRowItem(
                    id = "cam_color_magenta",
                    label = "Color Magenta Shift",
                    value = String.format(Locale.US, "%+.0f", colorMagenta)
                )
            )
            MenuTab.RECORDING -> listOf(
                MenuRowItem(
                    id = "rec_raw_quality",
                    label = "RAW Quality",
                    value = "${rawQualityTier.label} (${rawQualityTier.detail})",
                    shortValue = rawQualityTier.label
                ),
                MenuRowItem(
                    id = "rec_log_codec",
                    label = "Log Video Codec",
                    value = if (gate?.logVideoEncoder?.isCodecSupported(logVideoCodec.id, logVideoBitDepth) != false) {
                        logVideoCodec.label
                    } else {
                        "${logVideoCodec.label} (Unsupported)"
                    }
                ),
                MenuRowItem(
                    id = "rec_log_container",
                    label = "Log Container",
                    value = logVideoContainer.label
                ),
                MenuRowItem(
                    id = "rec_log_res",
                    label = "Log Resolution",
                    value = logVideoResolution.label
                ),
                MenuRowItem(
                    id = "rec_log_bitrate",
                    label = "Log Bitrate",
                    value = logVideoBitrate.label,
                    enabled = logVideoCodec == LogVideoCodec.HEVC_MAIN10 || logVideoCodec == LogVideoCodec.HEVC_8 || logVideoCodec == LogVideoCodec.H264_8,
                    disabledReason = "Fixed bitrate for intra-frame codec"
                ),
                MenuRowItem(
                    id = "rec_compression",
                    label = "Lossless RAW Compression",
                    value = if (losslessCompression) "ON (ZSTD Lossless)" else "OFF (Uncompressed)"
                ),
                MenuRowItem(
                    id = "rec_crop",
                    label = "Crop Preset (Non-destructive)",
                    value = cropPreset.label
                ),
                MenuRowItem(
                    id = "rec_burn_crop",
                    label = "Crop Framing",
                    value = if (burnCropIntoExport) "Crop Recorded File" else "Guides Only (Full Sensor)",
                    enabled = cropPreset != CropPreset.FULL,
                    disabledReason = "Select a non-full crop preset first"
                ),
                MenuRowItem(
                    id = "rec_bin",
                    label = "2x2 Pixel Binning",
                    value = if (binEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "rec_50hz_flicker",
                    label = "Indoor Light Anti-Flicker (50 Hz)",
                    value = if (antiFlicker50HzEnabled) "ON (1/100s)" else "OFF"
                ),
                MenuRowItem(
                    id = "rec_keep_burst",
                    label = "Keep Burst Frames",
                    value = if (keepBurstFramesEnabled) "ON (RAW DNGs)" else "OFF"
                ),
                MenuRowItem(
                    id = "rec_timecode",
                    label = "Timecode Mode",
                    value = if (timecodeMode == TimecodeMode.TIME_OF_DAY) "TOD (Time of Day)" else "REC RUN (00:00)"
                ),
                MenuRowItem(
                    id = "rec_storage",
                    label = "Destination Folder",
                    value = if (safTreeLabel.startsWith("App")) "App Folder (deleted on uninstall)" else safTreeLabel
                ),
                MenuRowItem(
                    id = "rec_benchmark",
                    label = "Run Storage Speed Test",
                    value = "BENCHMARK"
                ),
                MenuRowItem(
                    id = "rec_preset_save",
                    label = "Save Look / Camera Preset",
                    value = "SAVE"
                ),
                MenuRowItem(
                    id = "rec_preset_load",
                    label = "Load / Delete Saved Preset",
                    value = "RECALL"
                )
            )
            MenuTab.MONITORING -> listOf(
                MenuRowItem(
                    id = "mon_curve",
                    label = "Log / Color Profile",
                    value = previewCurve.compatLabel,
                    shortValue = previewCurve.label
                ),
                MenuRowItem(
                    id = "mon_rec709",
                    label = "Normal Contrast Preview (Rec.709)",
                    value = if (monitorAsRec709) "ON" else "OFF",
                    enabled = previewCurve != PreviewCurve.REC709,
                    disabledReason = "Already monitoring in Rec.709"
                ),
                MenuRowItem(
                    id = "mon_lut",
                    label = "3D .cube LUT",
                    value = if (lutEnabled) lutName else "OFF ($lutName)"
                ),
                MenuRowItem(
                    id = "mon_lut_load",
                    label = "Import Custom .cube LUT",
                    value = "IMPORT"
                ),
                MenuRowItem(
                    id = "mon_histogram",
                    label = "RGB Histogram (GPU)",
                    value = if (histogramEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "mon_waveform",
                    label = "Luma Waveform (GPU)",
                    value = if (waveformEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "mon_false_colour",
                    label = "False Colour",
                    value = if (falseColourEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "mon_zebras",
                    label = "Zebras Threshold",
                    value = if (zebraThresholdPct <= 0) "OFF" else "${zebraThresholdPct}%"
                ),
                MenuRowItem(
                    id = "mon_peaking",
                    label = "Focus Peaking",
                    value = when (focusPeakingLevel) {
                        1 -> "LOW"
                        2 -> "HIGH"
                        else -> "OFF"
                    }
                ),
                MenuRowItem(
                    id = "mon_guides",
                    label = "Frame Guides",
                    value = frameGuide.label
                ),
                MenuRowItem(
                    id = "mon_safe",
                    label = "90% Action Safe Area",
                    value = if (safeAreaEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "mon_clean",
                    label = "Hide HUD Overlays (Clean Feed)",
                    value = if (cleanFeedEnabled) "ON" else "OFF"
                )
            )
            MenuTab.AUDIO -> listOf(
                MenuRowItem(
                    id = "aud_enable",
                    label = "Record Synced Audio (Oboe 48kHz)",
                    value = if (recordAudio) "ON" else "OFF",
                    enabled = gate?.audioInputAvailable != false,
                    disabledReason = gate?.disabledReasons?.get("audio_recording")
                ),
                MenuRowItem(
                    id = "aud_input",
                    label = "Audio Input Device",
                    value = selectedAudioDeviceName,
                    enabled = gate?.audioInputAvailable != false,
                    disabledReason = gate?.disabledReasons?.get("audio_recording")
                ),
                MenuRowItem(
                    id = "aud_ui_sounds",
                    label = "Shutter & Dial Click Sound",
                    value = if (uiSoundsEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "aud_rate",
                    label = "Audio Format",
                    value = "48 kHz / 16-bit PCM WAV"
                )
            )
            MenuTab.SYSTEM -> listOf(
                MenuRowItem(
                    id = "sys_gyro",
                    label = "Gyroflow .gcsv Recording",
                    value = if (recordGyroGcsv) {
                        if (gate?.timestampRealtimeOk == false && !useFakeCamera) "ON (NON-REALTIME WARN)" else "ON"
                    } else "OFF",
                    enabled = useFakeCamera || (gate?.imuAvailable != false),
                    disabledReason = gate?.disabledReasons?.get("gyro_gcsv")
                ),
                MenuRowItem(
                    id = "sys_diagnostics",
                    label = "Diagnostics & Run Self-Test",
                    value = "OPEN"
                ),
                MenuRowItem(
                    id = "sys_clips",
                    label = "Clip Browser & CinemaDNG Export",
                    value = "OPEN"
                ),
                MenuRowItem(
                    id = "sys_capture_report",
                    label = "Capture report",
                    value = if (captureReportEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "sys_warmup_fixes",
                    label = "Warm-up fixes",
                    value = if (warmupFixesEnabled) "ON" else "OFF"
                ),
                MenuRowItem(
                    id = "sys_export_logs",
                    label = "Export Rotating Logs",
                    value = "EXPORT"
                ),
                MenuRowItem(
                    id = "sys_export_capture_report",
                    label = "Export capture report",
                    value = "EXPORT"
                ),
                MenuRowItem(
                    id = "sys_about",
                    label = "About Erebus RAW & Feature Guide",
                    value = "v1.0.0 · OPEN"
                )
            )
        }
    }
}
