package com.erebus.raw.capability

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilityProbeTest {

    private fun makeFlagshipSnapshot(
        id: String = "0",
        facing: String = "BACK",
        physIds: List<String> = listOf("2", "3"),
        hasRaw: Boolean = true,
        minFrameDurNs: Long = 16_666_667L, // 60 fps max
        timestampSource: Int? = CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
        minFocusDist: Float = 10.0f
    ) = CameraCapabilityProbe.RawCameraSnapshot(
        cameraId = id,
        isLogicalMultiCamera = physIds.isNotEmpty(),
        physicalCameraIds = physIds,
        parentLogicalCameraId = null,
        lensFacing = facing,
        hardwareLevel = "LEVEL_3",
        capabilities = if (hasRaw) {
            listOf("BACKWARD_COMPATIBLE", "RAW", "MANUAL_SENSOR", "MANUAL_POST_PROCESSING")
        } else {
            listOf("BACKWARD_COMPATIBLE")
        },
        hasRawCapability = hasRaw,
        rawFormatsAndSizes = if (hasRaw) {
            listOf(
                RawSizeCapability(ImageFormat.RAW_SENSOR, "RAW_SENSOR", 4000, 3000, minFrameDurNs, 0L, 1e9 / minFrameDurNs),
                RawSizeCapability(ImageFormat.RAW10, "RAW10", 4000, 3000, minFrameDurNs, 0L, 1e9 / minFrameDurNs)
            )
        } else emptyList(),
        aeTargetFpsRanges = listOf(15 to 30, 24 to 24, 30 to 60),
        sensorTimestampSourceCode = timestampSource,
        blackLevelPattern = listOf(64, 64, 64, 64),
        whiteLevel = 1023,
        cfaPattern = "RGGB",
        colorMatrices = ColorMatricesReport(
            illuminant1 = 17,
            illuminant2 = 21,
            colorTransform1 = List(9) { 0f },
            colorTransform2 = List(9) { 0f },
            calibrationTransform1 = List(9) { 0f },
            calibrationTransform2 = List(9) { 0f },
            forwardMatrix1 = List(9) { 0f },
            forwardMatrix2 = List(9) { 0f }
        ),
        isoMin = 100,
        isoMax = 6400,
        exposureTimeMinNs = 10_000L,
        exposureTimeMaxNs = 1_000_000_000L,
        maxFrameDurationNs = 1_000_000_000L,
        minimumFocusDistanceDiopters = minFocusDist,
        hyperfocalDistanceDiopters = 0.25f,
        focusDistanceCalibration = "CALIBRATED",
        availableApertures = listOf(1.79f),
        availableFocalLengths = listOf(4.73f),
        availableOisModes = listOf(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON),
        activeArrayWidth = 4000,
        activeArrayHeight = 3000,
        pixelArrayWidth = 4000,
        pixelArrayHeight = 3000,
        sensorOrientationDeg = 90,
        aeLockAvailable = true,
        awbLockAvailable = true,
        manualSensorAvailable = hasRaw,
        manualPostProcessingAvailable = hasRaw,
        physicalWidthMm = 6.4f,
        physicalHeightMm = 4.8f
    )

    @Test
    fun evaluatesFlagshipRawCameraCorrectly() {
        val cam = CameraCapabilityProbe.evaluateCameraSnapshot(makeFlagshipSnapshot())
        assertTrue(cam.supportsRawSensor)
        assertTrue(cam.isTimestampRealtime)
        assertEquals(listOf(23.976, 24.0, 25.0, 30.0, 50.0, 60.0), cam.supportedCinemaFps)
        assertTrue(cam.gatingReasons.isEmpty())

        val gate = CameraCapabilityProbe.computeFeatureGate(
            cameras = listOf(cam),
            audioInputs = listOf(AudioInputCapability(1, "Internal Mic", "BUILTIN_MIC", listOf(48000), listOf(2))),
            imuSensors = listOf(
                ImuSensorCapability("GYROSCOPE", "bmi260", "Bosch", 2500, 100000, 0.001f),
                ImuSensorCapability("ACCELEROMETER", "bmi260", "Bosch", 2500, 100000, 0.001f)
            ),
            storage = StorageCapability("/sdcard/Android/data/com.erebus.raw/files", 10_000_000_000L, 64_000_000_000L, null, false),
            glesMajorVersion = 3
        )
        assertTrue(gate.rawVideoSupported)
        assertEquals("0", gate.selectedCameraId)
        assertTrue(gate.manualControlsSupported)
        assertTrue(gate.manualFocusSupported)
        assertTrue(gate.oisSupported)
        assertTrue(gate.timestampRealtimeOk)
        assertTrue(gate.imuAvailable)
        assertTrue(gate.audioInputAvailable)
        assertTrue(gate.warnings.isEmpty())
        assertTrue(gate.disabledReasons.isEmpty())
    }

    @Test
    fun gatesUnsupportedHardwareAndWarnsOnUnknownTimestamp() {
        val nonRealtimeFixedFocus = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(
                id = "2",
                physIds = emptyList(),
                minFrameDurNs = 33_333_333L, // max 30fps
                timestampSource = CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN,
                minFocusDist = 0f
            ).copy(aeTargetFpsRanges = listOf(15 to 30, 30 to 30), availableOisModes = emptyList())
        )
        assertEquals(listOf(23.976, 24.0, 25.0, 30.0), nonRealtimeFixedFocus.supportedCinemaFps)
        assertFalse(nonRealtimeFixedFocus.isTimestampRealtime)

        val noRawCam = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "1", facing = "FRONT", hasRaw = false)
        )
        assertFalse(noRawCam.supportsRawSensor)

        val gateWithWarnings = CameraCapabilityProbe.computeFeatureGate(
            cameras = listOf(nonRealtimeFixedFocus, noRawCam),
            audioInputs = emptyList(),
            imuSensors = emptyList(),
            storage = StorageCapability(null, 0L, 0L, null, false),
            glesMajorVersion = 2,
            logVideoEncoder = LogEncoderCapability(
                hevc10BitSupported = false,
                hevcCodecName = null,
                hevcMaxWidth = 0,
                hevcMaxHeight = 0,
                h264Supported = false,
                h264CodecName = null,
                h264MaxWidth = 0,
                h264MaxHeight = 0
            )
        )
        assertFalse(gateWithWarnings.rawVideoSupported) // GLES 2 fails GLES >= 3 gate
        assertFalse(gateWithWarnings.manualFocusSupported)
        assertFalse(gateWithWarnings.oisSupported)
        assertFalse(gateWithWarnings.timestampRealtimeOk)
        assertTrue(gateWithWarnings.warnings.any { it.contains("UNKNOWN") })
        assertTrue(gateWithWarnings.disabledReasons.containsKey("gpu_monitoring"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("audio_recording"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("gyro_gcsv"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("storage_write"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("manual_focus"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("ois"))
        assertTrue(gateWithWarnings.disabledReasons.containsKey("log_video"))
    }

    @Test
    fun reportSerializesTextAndJsonCleanly() {
        val cam = CameraCapabilityProbe.evaluateCameraSnapshot(makeFlagshipSnapshot())
        val report = DeviceCapabilityReport(
            generatedIsoUtc = "2026-12-12T00:00:00Z",
            deviceManufacturer = "OnePlus",
            deviceModel = "LE2101",
            androidRelease = "14",
            sdkInt = 34,
            abis = listOf("arm64-v8a"),
            totalRamBytes = 8L * 1024 * 1024 * 1024,
            glesVersion = "3.2",
            cameras = listOf(cam),
            audioInputs = emptyList(),
            imuSensors = emptyList(),
            storage = StorageCapability("/data", 1_000_000L, 2_000_000L, null, false),
            featureGate = CameraCapabilityProbe.computeFeatureGate(listOf(cam), emptyList(), emptyList(), StorageCapability("/data", 1L, 2L, null, false), 3)
        )
        val txt = report.formatTextReport()
        assertTrue(txt.contains("OnePlus LE2101"))
        assertTrue(txt.contains("Camera ID 0"))
        assertTrue(txt.contains("REALTIME"))
        val json = report.toJsonString()
        assertTrue(json.contains("\"deviceModel\": \"LE2101\""))
        assertTrue(json.contains("\"rawVideoSupported\": true"))
    }

    @Test
    fun discoversLensRolesAndHidesMonochromeAndDepthSensors() {
        val main = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "0", physIds = emptyList(), hasRaw = true)
                .copy(
                    availableFocalLengths = listOf(4.73f),
                    availableApertures = listOf(1.8f),
                    physicalWidthMm = 6.4f,
                    physicalHeightMm = 4.8f,
                    minimumFocusDistanceDiopters = 12.5f // Main wide can focus at 8cm too, must remain Main because large sensor
                )
        )
        val uw = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "2", physIds = emptyList(), hasRaw = true)
                .copy(availableFocalLengths = listOf(1.9f), availableApertures = listOf(2.2f), physicalWidthMm = 4.9f, physicalHeightMm = 3.7f)
        )
        val teleNoRaw = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "3", physIds = emptyList(), hasRaw = false)
                .copy(availableFocalLengths = listOf(9.5f), availableApertures = listOf(2.4f), physicalWidthMm = 6.4f, physicalHeightMm = 4.8f)
        )
        val macroSmall = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "4", physIds = emptyList(), hasRaw = true)
                .copy(
                    availableFocalLengths = listOf(2.1f),
                    availableApertures = listOf(2.4f),
                    physicalWidthMm = 2.9f,
                    physicalHeightMm = 2.2f,
                    pixelArrayWidth = 2592,
                    pixelArrayHeight = 1944,
                    minimumFocusDistanceDiopters = 20.0f
                )
        )
        val monoHidden = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "5", physIds = emptyList(), hasRaw = true)
                .copy(
                    capabilities = listOf("BACKWARD_COMPATIBLE", "RAW", "MONOCHROME"),
                    cfaPattern = "MONO",
                    physicalWidthMm = 2.8f,
                    physicalHeightMm = 2.1f
                )
        )
        val depthHidden = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "6", physIds = emptyList(), hasRaw = false)
                .copy(
                    capabilities = listOf("DEPTH_OUTPUT"),
                    physicalWidthMm = 2.0f,
                    physicalHeightMm = 1.5f,
                    pixelArrayWidth = 640,
                    pixelArrayHeight = 480
                )
        )
        val front = CameraCapabilityProbe.evaluateCameraSnapshot(
            makeFlagshipSnapshot(id = "1", physIds = emptyList(), hasRaw = true)
                .copy(
                    lensFacing = "FRONT",
                    availableFocalLengths = listOf(3.74f),
                    availableApertures = listOf(2.45f),
                    physicalWidthMm = 4.656f,
                    physicalHeightMm = 3.496f
                )
        )

        assertTrue(monoHidden.isMonochrome)
        assertTrue(monoHidden.hiddenFromLensRow)
        assertTrue(depthHidden.isDepthOnly)
        assertTrue(depthHidden.hiddenFromLensRow)

        val pills = CameraCapabilityProbe.discoverSelectableLensPills(
            listOf(main, uw, teleNoRaw, macroSmall, monoHidden, depthHidden, front),
            preferredMainId = "0",
            includeFront = true
        )
        assertEquals(5, pills.size)
        assertEquals("Ultra wide", pills[0].label)
        assertEquals("Ultra wide 0.5x", pills[0].selectedLabel)
        assertEquals("0.5x", pills[0].multiplierLabel)
        assertTrue(pills[0].hasRaw)

        assertEquals("Main", pills[1].label)
        assertEquals("Main 1x", pills[1].selectedLabel)
        assertEquals("1x", pills[1].multiplierLabel)
        assertTrue(pills[1].hasRaw)

        assertEquals("Telephoto", pills[2].label)
        assertEquals("Telephoto 2x", pills[2].selectedLabel)
        assertEquals("2x", pills[2].multiplierLabel)
        assertFalse(pills[2].hasRaw)
        assertTrue(pills[2].unavailableReason!!.contains("no RAW stream"))

        assertEquals("Macro", pills[3].label)
        assertEquals("Macro 1x", pills[3].selectedLabel)
        assertTrue(pills[3].hasRaw)

        assertEquals("Front", pills[4].label)
        assertEquals("Front 1x", pills[4].selectedLabel)
    }

    @Test
    fun enables60fpsHighSpeedLogWhenRawCapsAt30fpsAndHighSpeedSupports120fps() {
        val snap = makeFlagshipSnapshot(
            id = "0",
            physIds = emptyList(),
            minFrameDurNs = 33_222_591L // ~30.1 fps max RAW
        ).copy(
            aeTargetFpsRanges = listOf(15 to 15, 8 to 30, 30 to 30),
            highSpeedVideoConfigs = listOf(
                HighSpeedVideoConfig(1920, 1080, 30, 120),
                HighSpeedVideoConfig(1920, 1080, 120, 120),
                HighSpeedVideoConfig(1920, 1080, 240, 240),
                HighSpeedVideoConfig(1280, 720, 120, 120)
            )
        )
        val cam = CameraCapabilityProbe.evaluateCameraSnapshot(snap)
        assertEquals(listOf(23.976, 24.0, 25.0, 30.0, 50.0, 60.0), cam.supportedCinemaFps)
        assertTrue(cam.supportsRawAtFps(30.0))
        assertFalse(cam.supportsRawAtFps(60.0))
        val bestHs = cam.bestHighSpeed1080pConfig()
        assertNotNull(bestHs)
        assertEquals(1920, bestHs!!.width)
        assertEquals(1080, bestHs.height)
        assertEquals(120, bestHs.fpsMin)
        assertEquals(120, bestHs.fpsMax)
    }
}
