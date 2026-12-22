/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.capability

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.documentfile.provider.DocumentFile
import com.erebus.raw.logging.ErebusLogger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Queries Camera2, Audio, IMU, Graphics, and Storage capabilities defensively at runtime
 * and derives explicit feature gates so unsupported hardware features are disabled rather
 * than causing crashes or invalid settings.
 */
object CameraCapabilityProbe {
    private const val TAG = "CapabilityProbe"

    val BASE_CINEMA_FPS: List<Double> = listOf(23.976, 24.0, 25.0, 30.0, 50.0, 60.0)
    val HIGH_CINEMA_FPS: List<Double> = listOf(90.0, 120.0, 240.0)

    data class RawCameraSnapshot(
        val cameraId: String,
        val isLogicalMultiCamera: Boolean,
        val physicalCameraIds: List<String>,
        val parentLogicalCameraId: String?,
        val lensFacing: String,
        val hardwareLevel: String,
        val capabilities: List<String>,
        val hasRawCapability: Boolean,
        val rawFormatsAndSizes: List<RawSizeCapability>,
        val aeTargetFpsRanges: List<Pair<Int, Int>>,
        val sensorTimestampSourceCode: Int?,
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
        val physicalWidthMm: Float = 0f,
        val physicalHeightMm: Float = 0f,
        val highSpeedVideoConfigs: List<HighSpeedVideoConfig> = emptyList(),
        val surface1080MaxFps: Double = 0.0,
        val surface4kMaxFps: Double = 0.0,
        val aeCompMin: Int = 0,
        val aeCompMax: Int = 0,
        val aeCompStep: Float = 0f,
        val maxAeRegions: Int = 0,
        val maxAfRegions: Int = 0,
        val flashAvailable: Boolean = false,
        val supportsHlg10Profile: Boolean = false
    )

    fun evaluateCameraSnapshot(snapshot: RawCameraSnapshot): CameraDeviceCapability {
        val gatingReasons = mutableListOf<String>()

        if (!snapshot.hasRawCapability) {
            gatingReasons.add("REQUEST_AVAILABLE_CAPABILITIES_RAW not advertised")
        }
        if (snapshot.rawFormatsAndSizes.isEmpty()) {
            gatingReasons.add("No RAW_SENSOR / RAW10 / RAW12 output sizes reported")
        }

        val timestampSourceStr = when (snapshot.sensorTimestampSourceCode) {
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
            else -> "UNSPECIFIED"
        }
        val isTimestampRealtime =
            snapshot.sensorTimestampSourceCode == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        if (!isTimestampRealtime) {
            gatingReasons.add(
                "SENSOR_INFO_TIMESTAMP_SOURCE is $timestampSourceStr (not REALTIME); gyro sync clock may drift"
            )
        }

        val maxObservedRawFps = snapshot.rawFormatsAndSizes.maxOfOrNull { it.maxFps } ?: 0.0
        val maxAeFps = snapshot.aeTargetFpsRanges.maxOfOrNull { it.second.toDouble() } ?: 0.0
        val effectiveRawMaxFps = when {
            maxObservedRawFps > 0.0 && maxAeFps > 0.0 -> minOf(maxObservedRawFps, maxAeFps)
            maxObservedRawFps > 0.0 -> maxObservedRawFps
            else -> maxAeFps
        }
        val maxHsFps = snapshot.highSpeedVideoConfigs.maxOfOrNull { it.fpsMax.toDouble() } ?: 0.0
        val effectiveBaseCinemaMaxFps = maxOf(effectiveRawMaxFps, minOf(60.0, maxHsFps))

        val supportedCinemaFps = mutableListOf<Double>()
        for (fps in BASE_CINEMA_FPS) {
            if (effectiveBaseCinemaMaxFps == 0.0 || effectiveBaseCinemaMaxFps + 0.5 >= fps) {
                supportedCinemaFps.add(fps)
            }
        }
        for (fps in HIGH_CINEMA_FPS) {
            if (effectiveRawMaxFps + 0.5 >= fps) {
                supportedCinemaFps.add(fps)
            }
        }
        if (supportedCinemaFps.isEmpty() && effectiveBaseCinemaMaxFps > 0.0) {
            supportedCinemaFps.add(24.0)
        }

        if (!snapshot.manualSensorAvailable) {
            gatingReasons.add("MANUAL_SENSOR capability missing; ISO/shutter control restricted")
        }
        if (snapshot.minimumFocusDistanceDiopters <= 0f) {
            gatingReasons.add("Fixed-focus lens (minimumFocusDistance == 0); manual focus disabled")
        }

        val supportsRawSensor = snapshot.hasRawCapability && snapshot.rawFormatsAndSizes.isNotEmpty()
        val diagMm = hypot(snapshot.physicalWidthMm.toDouble(), snapshot.physicalHeightMm.toDouble()).toFloat()
        val pixelCount = snapshot.pixelArrayWidth.toLong() * snapshot.pixelArrayHeight.toLong()
        val isMonochrome = snapshot.capabilities.contains("MONOCHROME") || snapshot.cfaPattern == "MONO"
        val isDepthOnly = snapshot.capabilities.contains("DEPTH_OUTPUT") &&
            !supportsRawSensor &&
            (!snapshot.capabilities.contains("BACKWARD_COMPATIBLE") || snapshot.pixelArrayWidth in 1..640)
        val isTinyNonRaw = !supportsRawSensor && (
            (diagMm > 0f && diagMm < 3.0f && snapshot.minimumFocusDistanceDiopters < 10.0f) ||
                (pixelCount in 1L..1_500_000L && snapshot.minimumFocusDistanceDiopters < 10.0f) ||
                !snapshot.capabilities.contains("BACKWARD_COMPATIBLE")
            )
        val hiddenFromLensRow = isMonochrome || isDepthOnly || isTinyNonRaw

        return CameraDeviceCapability(
            cameraId = snapshot.cameraId,
            isLogicalMultiCamera = snapshot.isLogicalMultiCamera,
            physicalCameraIds = snapshot.physicalCameraIds,
            parentLogicalCameraId = snapshot.parentLogicalCameraId,
            lensFacing = snapshot.lensFacing,
            hardwareLevel = snapshot.hardwareLevel,
            capabilities = snapshot.capabilities,
            supportsRawSensor = supportsRawSensor,
            rawFormatsAndSizes = snapshot.rawFormatsAndSizes,
            aeTargetFpsRanges = snapshot.aeTargetFpsRanges,
            supportedCinemaFps = supportedCinemaFps,
            sensorTimestampSource = timestampSourceStr,
            isTimestampRealtime = isTimestampRealtime,
            blackLevelPattern = snapshot.blackLevelPattern,
            whiteLevel = snapshot.whiteLevel,
            cfaPattern = snapshot.cfaPattern,
            colorMatrices = snapshot.colorMatrices,
            isoMin = snapshot.isoMin,
            isoMax = snapshot.isoMax,
            exposureTimeMinNs = snapshot.exposureTimeMinNs,
            exposureTimeMaxNs = snapshot.exposureTimeMaxNs,
            maxFrameDurationNs = snapshot.maxFrameDurationNs,
            minimumFocusDistanceDiopters = snapshot.minimumFocusDistanceDiopters,
            hyperfocalDistanceDiopters = snapshot.hyperfocalDistanceDiopters,
            focusDistanceCalibration = snapshot.focusDistanceCalibration,
            availableApertures = snapshot.availableApertures,
            availableFocalLengths = snapshot.availableFocalLengths,
            availableOisModes = snapshot.availableOisModes,
            activeArrayWidth = snapshot.activeArrayWidth,
            activeArrayHeight = snapshot.activeArrayHeight,
            pixelArrayWidth = snapshot.pixelArrayWidth,
            pixelArrayHeight = snapshot.pixelArrayHeight,
            sensorOrientationDeg = snapshot.sensorOrientationDeg,
            aeLockAvailable = snapshot.aeLockAvailable,
            awbLockAvailable = snapshot.awbLockAvailable,
            manualSensorAvailable = snapshot.manualSensorAvailable,
            manualPostProcessingAvailable = snapshot.manualPostProcessingAvailable,
            gatingReasons = gatingReasons,
            physicalWidthMm = snapshot.physicalWidthMm,
            physicalHeightMm = snapshot.physicalHeightMm,
            highSpeedVideoConfigs = snapshot.highSpeedVideoConfigs,
            rawMaxFps = effectiveRawMaxFps,
            surface1080MaxFps = snapshot.surface1080MaxFps,
            surface4kMaxFps = snapshot.surface4kMaxFps,
            isMonochrome = isMonochrome,
            isDepthOnly = isDepthOnly,
            hiddenFromLensRow = hiddenFromLensRow,
            aeCompMin = snapshot.aeCompMin,
            aeCompMax = snapshot.aeCompMax,
            aeCompStep = snapshot.aeCompStep,
            maxAeRegions = snapshot.maxAeRegions,
            maxAfRegions = snapshot.maxAfRegions,
            flashAvailable = snapshot.flashAvailable,
            supportsHlg10Profile = snapshot.supportsHlg10Profile
        )
    }

    /**
     * Builds the dynamic lens pill list (`Ultra wide`, `Main`, `Telephoto`, `Macro`, `Front`)
     * from cached probe capabilities, hiding monochrome/depth/tiny non-RAW auxiliary sensors
     * while preserving genuine non-RAW imaging lenses as dashed pills with an explanation.
     */
    fun discoverSelectableLensPills(
        cameras: List<CameraDeviceCapability>,
        preferredMainId: String? = null,
        includeFront: Boolean = true
    ): List<LensPillInfo> {
        val visible = cameras.filter { !it.hiddenFromLensRow && (includeFront || it.lensFacing == "BACK") }
        val rear = visible.filter { it.lensFacing == "BACK" }
        val front = visible.filter { it.lensFacing == "FRONT" }

        val physicalChildren = rear.filter { it.parentLogicalCameraId != null }
        val standalone = rear.filter { it.parentLogicalCameraId == null && !it.isLogicalMultiCamera }
        val logical = rear.filter { it.parentLogicalCameraId == null && it.isLogicalMultiCamera }

        val candidates = linkedMapOf<String, CameraDeviceCapability>()
        for (c in standalone) {
            candidates[c.cameraId] = c
        }
        for (p in physicalChildren) {
            candidates[p.cameraId] = p
        }
        for (l in logical) {
            val hasProbedChildren = l.physicalCameraIds.any { pid -> candidates.containsKey(pid) }
            if (!hasProbedChildren || l.cameraId == preferredMainId) {
                candidates.putIfAbsent(l.cameraId, l)
            }
        }
        if (candidates.isEmpty()) {
            rear.forEach { candidates[it.cameraId] = it }
        }

        fun sensorDiagMm(cam: CameraDeviceCapability): Float =
            hypot(cam.physicalWidthMm.toDouble(), cam.physicalHeightMm.toDouble()).toFloat()

        // Compute 35 mm equivalent focal length = focalLength * 43.27 / sensorDiagonal
        fun equivalent35Mm(cam: CameraDeviceCapability): Float {
            val focal = cam.availableFocalLengths.firstOrNull()?.takeIf { it > 0f } ?: return 0f
            val diag = sensorDiagMm(cam)
            return if (diag > 0.5f) focal * 43.27f / diag else focal * 5.2f
        }

        // Dedupe exact duplicate focal+RAW entries when a logical camera mirrors its primary child
        val dedupedRear = mutableListOf<CameraDeviceCapability>()
        for (cam in candidates.values) {
            val eq = equivalent35Mm(cam)
            val dupIdx = dedupedRear.indexOfFirst { existing ->
                val eqExisting = equivalent35Mm(existing)
                eq > 0f && abs(eq - eqExisting) < 1.2f &&
                    existing.supportsRawSensor == cam.supportsRawSensor &&
                    ((existing.minimumFocusDistanceDiopters >= 10f && sensorDiagMm(existing) < 5.2f) ==
                        (cam.minimumFocusDistanceDiopters >= 10f && sensorDiagMm(cam) < 5.2f))
            }
            if (dupIdx < 0) {
                dedupedRear.add(cam)
            } else {
                val existing = dedupedRear[dupIdx]
                // Never overwrite the active/preferred logical main wrapper with a hidden physical child:
                // otherwise Main isn't highlighted on launch and tapping it tries to open a non-openable child ID.
                if (existing.cameraId == preferredMainId) {
                    // Keep preferredMainId intact.
                } else if (cam.cameraId == preferredMainId) {
                    dedupedRear[dupIdx] = cam
                } else if (cam.parentLogicalCameraId != null && existing.parentLogicalCameraId == null) {
                    dedupedRear[dupIdx] = cam
                }
            }
        }

        val mainCam = dedupedRear.firstOrNull { it.cameraId == preferredMainId && it.supportsRawSensor }
            ?: dedupedRear.filter { it.supportsRawSensor && !(it.minimumFocusDistanceDiopters >= 10f && sensorDiagMm(it) < 5.2f) }
                .minByOrNull { abs(equivalent35Mm(it) - 24f) }
            ?: dedupedRear.filter { it.supportsRawSensor }.minByOrNull { abs(equivalent35Mm(it) - 24f) }
            ?: dedupedRear.firstOrNull()

        val mainEq = mainCam?.let { equivalent35Mm(it) }?.takeIf { it > 0f } ?: 24f

        fun toPill(cam: CameraDeviceCapability): LensPillInfo {
            val rawFocal = cam.availableFocalLengths.firstOrNull() ?: 0f
            val eq = equivalent35Mm(cam).takeIf { it > 0f } ?: mainEq
            val diag = sensorDiagMm(cam)
            val isFront = cam.lensFacing == "FRONT"
            val isMacro = !isFront &&
                cam.cameraId != mainCam?.cameraId &&
                cam.minimumFocusDistanceDiopters >= 10.0f &&
                (diag <= 0f || diag < 5.2f)
            val ratio = (eq / mainEq).coerceIn(0.3f, 20f)
            val zoom = if (isFront) 1.0f else ratio
            val roundedTenth = (zoom * 10f).roundToInt() / 10f
            val zoomBase = when {
                isFront -> "1"
                abs(zoom - 1.0f) < 0.14f -> "1"
                abs(roundedTenth - roundedTenth.roundToInt()) < 0.05f -> "${roundedTenth.roundToInt()}"
                else -> String.format(Locale.US, "%.1f", roundedTenth)
            }
            val multiplierLabel = if (isMacro && abs(zoom - 1f) < 0.15f) "Macro" else "${zoomBase}x"
            val roleWord = when {
                isFront -> "Front"
                isMacro -> "Macro"
                zoom < 0.75f -> "Ultra wide"
                zoom > 1.5f -> "Telephoto"
                else -> "Main"
            }
            val selectedLabel = if (isMacro && multiplierLabel == "Macro") "Macro 1x" else "$roleWord $multiplierLabel"
            val aperture = cam.availableApertures.firstOrNull() ?: 0f
            val eqInt = eq.roundToInt().coerceAtLeast(1)
            val detail = buildString {
                append(roleWord)
                append(" · ").append(eqInt).append(" mm")
                if (aperture > 0f) {
                    append(" · f/").append(String.format(Locale.US, "%.1f", aperture))
                }
            }
            val reason = if (!cam.supportsRawSensor) {
                "$roleWord ($multiplierLabel) has no RAW stream on this phone. Use Main 1x and crop."
            } else null

            return LensPillInfo(
                cameraId = cam.cameraId,
                label = roleWord,
                selectedLabel = selectedLabel,
                multiplierLabel = multiplierLabel,
                roleName = roleWord,
                facing = cam.lensFacing,
                zoomFactor = zoom,
                focalMm = rawFocal,
                equivalent35Mm = eq,
                aperture = aperture,
                physicalWidthMm = cam.physicalWidthMm,
                physicalHeightMm = cam.physicalHeightMm,
                parentLogicalCameraId = cam.parentLogicalCameraId,
                hasRaw = cam.supportsRawSensor,
                detailBadge = detail,
                unavailableReason = reason
            )
        }

        val rearPills = dedupedRear.map { toPill(it) }
            .sortedWith(compareBy<LensPillInfo>({ if (it.roleName == "Macro") 1 else 0 }, { it.zoomFactor }))
        val frontPills = if (includeFront) {
            front.sortedByDescending { if (it.supportsRawSensor) 1 else 0 }
                .take(1)
                .map { toPill(it) }
        } else {
            emptyList()
        }
        return rearPills + frontPills
    }

    fun discoverRearLensPills(
        cameras: List<CameraDeviceCapability>,
        preferredMainId: String? = null
    ): List<LensPillInfo> = discoverSelectableLensPills(cameras, preferredMainId, includeFront = false)

    fun computeFeatureGate(
        cameras: List<CameraDeviceCapability>,
        audioInputs: List<AudioInputCapability>,
        imuSensors: List<ImuSensorCapability>,
        storage: StorageCapability,
        glesMajorVersion: Int,
        logVideoEncoder: LogEncoderCapability? = null
    ): FeatureGate {
        val rawCameras = cameras.filter { it.supportsRawSensor }
        val primary = rawCameras.firstOrNull { it.lensFacing == "BACK" && it.parentLogicalCameraId == null }
            ?: rawCameras.firstOrNull { it.lensFacing == "BACK" }
            ?: rawCameras.firstOrNull()

        val warnings = mutableListOf<String>()
        val disabledReasons = mutableMapOf<String, String>()

        if (primary == null) {
            disabledReasons["raw_recording"] = "No camera sensor on this phone advertises RAW_SENSOR output."
        }
        if (primary != null && !primary.isTimestampRealtime) {
            warnings.add(
                "Camera ${primary.cameraId} timestamp source is ${primary.sensorTimestampSource} (not REALTIME); Gyroflow IMU offset calibration may be needed."
            )
        }
        if (glesMajorVersion < 3) {
            disabledReasons["gpu_monitoring"] = "OpenGL ES 3.0+ is required for GPU RAW preview & scopes (found ES $glesMajorVersion)."
        }
        if (audioInputs.isEmpty()) {
            disabledReasons["audio_recording"] = "No audio input devices available on this device."
        }
        val hasGyro = imuSensors.any { it.typeName.contains("GYROSCOPE") }
        val hasAccel = imuSensors.any { it.typeName.contains("ACCELEROMETER") }
        if (!hasGyro || !hasAccel) {
            disabledReasons["gyro_gcsv"] = "Hardware gyroscope and/or accelerometer missing; .gcsv logging disabled."
        }
        if (storage.appExternalPath == null && !storage.safWritable) {
            disabledReasons["storage_write"] = "Neither app external storage nor writable SAF folder is available."
        }
        if (primary != null && !primary.manualSensorAvailable) {
            disabledReasons["manual_exposure"] = "Camera ${primary.cameraId} does not support MANUAL_SENSOR."
        }
        if (primary != null && primary.minimumFocusDistanceDiopters <= 0f) {
            disabledReasons["manual_focus"] = "Camera ${primary.cameraId} is fixed-focus."
        }
        if (primary != null && !primary.aeLockAvailable) {
            disabledReasons["ae_lock"] = "Camera ${primary.cameraId} does not support AE lock."
        }
        if (primary != null && !primary.awbLockAvailable) {
            disabledReasons["awb_lock"] = "Camera ${primary.cameraId} does not support AWB lock."
        }
        val oisSupported = primary?.availableOisModes?.any { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON } == true
        if (primary != null && !oisSupported) {
            disabledReasons["ois"] = "Camera ${primary.cameraId} does not support optical image stabilization."
        }
        if (logVideoEncoder != null) {
            if (!logVideoEncoder.logVideoSupported) {
                disabledReasons["log_video"] = "No HEVC or H.264 Surface encoder advertised on this device."
            } else if (logVideoEncoder.requiresFallbackH264) {
                warnings.add("HEVC 10-bit encoder unavailable; LOG VIDEO falls back to H.264 8-bit (${logVideoEncoder.h264CodecName ?: "AVC"}).")
            }
        }

        val bestRaw = primary?.rawFormatsAndSizes
            ?.maxWithOrNull(compareBy<RawSizeCapability> { it.width.toLong() * it.height.toLong() }.thenBy { it.maxFps })

        return FeatureGate(
            rawVideoSupported = primary != null && glesMajorVersion >= 3,
            selectedCameraId = primary?.cameraId,
            maxSupportedRawSize = bestRaw?.let { "${it.formatName} ${it.width}x${it.height}" },
            allowedCinemaFps = primary?.supportedCinemaFps ?: BASE_CINEMA_FPS.take(4),
            manualControlsSupported = primary?.manualSensorAvailable == true,
            manualFocusSupported = (primary?.minimumFocusDistanceDiopters ?: 0f) > 0f,
            aeLockSupported = primary?.aeLockAvailable == true,
            awbLockSupported = primary?.awbLockAvailable == true,
            oisSupported = oisSupported,
            timestampRealtimeOk = primary?.isTimestampRealtime == true,
            imuAvailable = hasGyro && hasAccel,
            audioInputAvailable = audioInputs.isNotEmpty(),
            glesMajorVersion = glesMajorVersion,
            warnings = warnings,
            disabledReasons = disabledReasons,
            logVideoEncoder = logVideoEncoder
        )
    }

    fun probe(context: Context, safUri: Uri? = null): DeviceCapabilityReport {
        val cameras = mutableListOf<CameraDeviceCapability>()
        val cameraManager = runCatching { context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager }.getOrNull()
        val seenIds = linkedSetOf<String>()

        // Run MediaCodec/encoder probe in parallel with camera characteristics queries.
        val parallelEncoder = java.util.concurrent.atomic.AtomicReference<LogEncoderCapability?>(null)
        val encoderThread = Thread({
            parallelEncoder.set(LogVideoEncoderProbe.probe())
            com.erebus.raw.logging.StartupTrace.mark("probe.encoderLoop.done")
        }, "ErebusEncoderProbe").apply {
            isDaemon = true
            start()
        }

        if (cameraManager != null) {
            val logicalIds = runCatching { cameraManager.cameraIdList.toList() }.getOrElse { emptyList() }
            for (camId in logicalIds) {
                if (!seenIds.add(camId)) continue
                try {
                    val chars = cameraManager.getCameraCharacteristics(camId)
                    val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        runCatching { chars.physicalCameraIds.toList() }.getOrElse { emptyList() }
                    } else {
                        emptyList()
                    }
                    cameras.add(evaluateCameraSnapshot(readCharacteristicsSnapshot(camId, chars, null, physicalIds)))

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        for (physId in physicalIds) {
                            if (!seenIds.add(physId)) continue
                            runCatching {
                                val pChars = cameraManager.getCameraCharacteristics(physId)
                                cameras.add(
                                    evaluateCameraSnapshot(readCharacteristicsSnapshot(physId, pChars, camId, emptyList()))
                                )
                            }.onFailure { err ->
                                ErebusLogger.w(TAG, "Failed probing physical camera $physId (parent=$camId): ${err.message}")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    ErebusLogger.w(TAG, "Failed probing camera $camId: ${t.message}")
                }
            }
        }
        com.erebus.raw.logging.StartupTrace.mark("probe.cameraLoop.done")

        val audioInputs = probeAudioInputs(context)
        val imuSensors = probeImuSensors(context)
        val storage = probeStorage(context, safUri)
        val glesInfo = probeGlesVersion(context)
        val totalRam = probeTotalRamBytes(context)
        runCatching { encoderThread.join() }
        val logEncoder = parallelEncoder.get() ?: LogVideoEncoderProbe.probe()

        val isoFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val gate = computeFeatureGate(cameras, audioInputs, imuSensors, storage, glesInfo.first, logEncoder)

        val report = DeviceCapabilityReport(
            generatedIsoUtc = isoFormatter.format(Date()),
            deviceManufacturer = Build.MANUFACTURER ?: "unknown",
            deviceModel = Build.MODEL ?: "unknown",
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            totalRamBytes = totalRam,
            glesVersion = glesInfo.second,
            cameras = cameras,
            audioInputs = audioInputs,
            imuSensors = imuSensors,
            storage = storage,
            featureGate = gate
        )
        ErebusLogger.i(TAG, "Probed ${cameras.size} cameras; rawSupported=${gate.rawVideoSupported}, selected=${gate.selectedCameraId}")
        return report
    }

    private fun readCharacteristicsSnapshot(
        camId: String,
        chars: CameraCharacteristics,
        parentLogicalId: String?,
        physicalIds: List<String>
    ): RawCameraSnapshot {
        val capsArr = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val capNames = capsArr.map { capabilityName(it) }
        val isLogical = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
        val hasRawCap = capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        val rawSizes = mutableListOf<RawSizeCapability>()
        val highSpeedConfigs = mutableListOf<HighSpeedVideoConfig>()
        var surface1080Max = 0.0
        var surface4kMax = 0.0
        val configMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (configMap != null) {
            val texSizes = runCatching { configMap.getOutputSizes(android.graphics.SurfaceTexture::class.java) }.getOrNull() ?: emptyArray()
            for (sz in texSizes) {
                val minDur = runCatching { configMap.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, sz) }.getOrDefault(0L)
                val maxFps = if (minDur > 0L) 1_000_000_000.0 / minDur.toDouble() else 0.0
                if (sz.width >= 3800 && sz.height >= 2100) {
                    surface4kMax = maxOf(surface4kMax, maxFps)
                } else if (sz.width >= 1900 && sz.height >= 1080) {
                    surface1080Max = maxOf(surface1080Max, maxFps)
                }
            }
            val rawFormats = listOf(
                ImageFormat.RAW_SENSOR to "RAW_SENSOR",
                ImageFormat.RAW10 to "RAW10",
                ImageFormat.RAW12 to "RAW12"
            )
            for ((fmt, fmtName) in rawFormats) {
                val sizes = runCatching { configMap.getOutputSizes(fmt) }.getOrNull() ?: continue
                for (sz in sizes) {
                    val minDur = runCatching { configMap.getOutputMinFrameDuration(fmt, sz) }.getOrDefault(0L)
                    val stallDur = runCatching { configMap.getOutputStallDuration(fmt, sz) }.getOrDefault(0L)
                    val maxFps = if (minDur > 0L) 1_000_000_000.0 / minDur.toDouble() else 0.0
                    rawSizes.add(
                        RawSizeCapability(
                            format = fmt,
                            formatName = fmtName,
                            width = sz.width,
                            height = sz.height,
                            minFrameDurationNs = minDur,
                            stallDurationNs = stallDur,
                            maxFps = maxFps
                        )
                    )
                }
            }
            val hsSizes = runCatching { configMap.highSpeedVideoSizes }.getOrNull() ?: emptyArray()
            for (sz in hsSizes) {
                val hsRanges = runCatching { configMap.getHighSpeedVideoFpsRangesFor(sz) }.getOrNull() ?: continue
                for (r in hsRanges) {
                    highSpeedConfigs.add(
                        HighSpeedVideoConfig(
                            width = sz.width,
                            height = sz.height,
                            fpsMin = r.lower,
                            fpsMax = r.upper
                        )
                    )
                }
            }
        }

        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            ?: emptyList()

        val blackPatternObj = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackList = if (blackPatternObj != null) {
            val arr = IntArray(4)
            blackPatternObj.copyTo(arr, 0)
            arr.toList()
        } else {
            emptyList()
        }

        val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0
        val cfaCode = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val cfaStr = when (cfaCode) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                cfaCode == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO
            ) "MONO" else "UNKNOWN"
        }

        val ct1 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        val ct2 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
        val cal1 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
        val cal2 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))
        val fm1 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
        val fm2 = transformToFloats(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        val illum1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt() ?: 0
        val illum2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0
        val colorMatrices = if (ct1.isNotEmpty() || ct2.isNotEmpty()) {
            ColorMatricesReport(illum1, illum2, ct1, ct2, cal1, cal2, fm1, fm2)
        } else null

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pixelSize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focusCal = when (chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) {
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
            CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
            else -> "UNCALIBRATED"
        }

        val facingStr = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val hwLevelStr = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeCompStepRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val aeCompStepFloat = aeCompStepRational?.toFloat() ?: 0f
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false

        return RawCameraSnapshot(
            cameraId = camId,
            isLogicalMultiCamera = isLogical,
            physicalCameraIds = physicalIds,
            parentLogicalCameraId = parentLogicalId,
            lensFacing = facingStr,
            hardwareLevel = hwLevelStr,
            capabilities = capNames,
            hasRawCapability = hasRawCap,
            rawFormatsAndSizes = rawSizes,
            aeTargetFpsRanges = aeRanges,
            sensorTimestampSourceCode = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE),
            blackLevelPattern = blackList,
            whiteLevel = whiteLevel,
            cfaPattern = cfaStr,
            colorMatrices = colorMatrices,
            isoMin = isoRange?.lower ?: 0,
            isoMax = isoRange?.upper ?: 0,
            exposureTimeMinNs = expRange?.lower ?: 0L,
            exposureTimeMaxNs = expRange?.upper ?: 0L,
            maxFrameDurationNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L,
            minimumFocusDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            hyperfocalDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0f,
            focusDistanceCalibration = focusCal,
            availableApertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList() ?: emptyList(),
            availableFocalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList() ?: emptyList(),
            availableOisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() ?: emptyList(),
            activeArrayWidth = activeRect?.width() ?: 0,
            activeArrayHeight = activeRect?.height() ?: 0,
            pixelArrayWidth = pixelSize?.width ?: 0,
            pixelArrayHeight = pixelSize?.height ?: 0,
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            aeLockAvailable = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false,
            awbLockAvailable = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false,
            manualSensorAvailable = capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
            manualPostProcessingAvailable = capsArr.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING),
            physicalWidthMm = physicalSize?.width ?: 0f,
            physicalHeightMm = physicalSize?.height ?: 0f,
            highSpeedVideoConfigs = highSpeedConfigs,
            surface1080MaxFps = surface1080Max,
            surface4kMaxFps = surface4kMax,
            aeCompMin = aeCompRange?.lower ?: 0,
            aeCompMax = aeCompRange?.upper ?: 0,
            aeCompStep = aeCompStepFloat,
            maxAeRegions = maxAeRegions,
            maxAfRegions = maxAfRegions,
            flashAvailable = flashAvailable,
            supportsHlg10Profile = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                        ?.supportedProfiles
                        ?.contains(android.hardware.camera2.params.DynamicRangeProfiles.HLG10) == true
                }.getOrDefault(false)
            } else {
                false
            }
        )
    }

    private fun transformToFloats(transform: ColorSpaceTransform?): List<Float> {
        if (transform == null) return emptyList()
        val result = ArrayList<Float>(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                result.add(transform.getElement(col, row).toFloat())
            }
        }
        return result
    }

    private fun capabilityName(code: Int): String = when (code) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            code == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME
        ) "MONOCHROME" else "CAP_$code"
    }

    private fun probeAudioInputs(context: Context): List<AudioInputCapability> {
        val audioManager = runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
            ?: return emptyList()
        return runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).map { dev ->
                AudioInputCapability(
                    id = dev.id,
                    productName = dev.productName?.toString() ?: "Audio Input",
                    typeName = audioTypeName(dev.type),
                    sampleRates = dev.sampleRates?.toList() ?: emptyList(),
                    channelCounts = dev.channelCounts?.toList() ?: emptyList()
                )
            }
        }.getOrElse { emptyList() }
    }

    private fun audioTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        else -> "TYPE_$type"
    }

    private fun probeImuSensors(context: Context): List<ImuSensorCapability> {
        val sensorManager = runCatching { context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }.getOrNull()
            ?: return emptyList()
        val types = buildList {
            add(Sensor.TYPE_GYROSCOPE to "GYROSCOPE")
            add(Sensor.TYPE_GYROSCOPE_UNCALIBRATED to "GYROSCOPE_UNCALIBRATED")
            add(Sensor.TYPE_ACCELEROMETER to "ACCELEROMETER")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(Sensor.TYPE_ACCELEROMETER_UNCALIBRATED to "ACCELEROMETER_UNCALIBRATED")
            }
        }
        val out = mutableListOf<ImuSensorCapability>()
        for ((type, label) in types) {
            runCatching {
                val sensor = sensorManager.getDefaultSensor(type)
                if (sensor != null) {
                    out.add(
                        ImuSensorCapability(
                            typeName = label,
                            name = sensor.name ?: label,
                            vendor = sensor.vendor ?: "unknown",
                            minDelayUs = sensor.minDelay,
                            maxDelayUs = sensor.maxDelay,
                            resolution = sensor.resolution
                        )
                    )
                }
            }
        }
        return out
    }

    private fun probeStorage(context: Context, safUri: Uri?): StorageCapability {
        val extDir: File? = runCatching { context.getExternalFilesDir(null) }.getOrNull()
        var freeBytes = 0L
        var totalBytes = 0L
        if (extDir != null && extDir.exists()) {
            runCatching {
                val stat = StatFs(extDir.absolutePath)
                freeBytes = stat.availableBytes
                totalBytes = stat.totalBytes
            }
        }
        val safWritable = if (safUri != null) {
            runCatching {
                val doc = DocumentFile.fromTreeUri(context, safUri)
                doc != null && doc.exists() && doc.canWrite()
            }.getOrDefault(false)
        } else false

        return StorageCapability(
            appExternalPath = extDir?.absolutePath,
            freeBytes = freeBytes,
            totalBytes = totalBytes,
            safUri = safUri?.toString(),
            safWritable = safWritable
        )
    }

    private fun probeGlesVersion(context: Context): Pair<Int, String> {
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val info = runCatching { am?.deviceConfigurationInfo }.getOrNull()
        val reqVersion = info?.reqGlEsVersion ?: 0x00020000
        val major = (reqVersion shr 16) and 0xFFFF
        val minor = reqVersion and 0xFFFF
        return major to "$major.$minor"
    }

    private fun probeTotalRamBytes(context: Context): Long {
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
            ?: return 0L
        val memInfo = ActivityManager.MemoryInfo()
        return runCatching {
            am.getMemoryInfo(memInfo)
            memInfo.totalMem
        }.getOrDefault(0L)
    }
}
