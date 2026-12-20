package com.erebus.raw.cinema

import com.erebus.raw.capability.CameraCapabilityProbe
import com.erebus.raw.capability.CameraDeviceCapability
import com.erebus.raw.capability.DeviceCapabilityReport
import com.erebus.raw.capability.FeatureGate
import com.erebus.raw.capability.HighSpeedVideoConfig
import com.erebus.raw.capability.LogEncoderCapability
import com.erebus.raw.capability.StorageCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaUiStateTest {

    @Test
    fun formatBadgeReflectsModeFpsAndRecordingState() {
        val idle24 = CinemaUiState(fps = 24.0, bitsPerPixel = 12, isRecording = false, useFakeCamera = false)
        assertEquals("RAW · 24p · 12-bit", idle24.formatBadgeText())

        val rec24 = idle24.copy(isRecording = true)
        assertEquals("REC · 24p · 12-bit", rec24.formatBadgeText())

        val ntsc = idle24.copy(fps = 23.976)
        assertEquals("RAW · 23.98p · 12-bit", ntsc.formatBadgeText())

        val photo = idle24.copy(captureMode = CaptureMode.RAW_PHOTO)
        assertEquals("PHOTO · 12-bit", photo.formatBadgeText())

        val logVid = idle24.copy(captureMode = CaptureMode.LOG_VIDEO, bitsPerPixel = 10)
        assertEquals("LOG · 24p · 10-bit", logVid.formatBadgeText())

        val simIdle = idle24.copy(useFakeCamera = true, bitsPerPixel = 10)
        assertEquals("NO RAW · SIM · 24p · 10-bit", simIdle.formatBadgeText())
        assertEquals("NO RAW CAMERA – SIMULATED", simIdle.simulatedWarningText(isDebugBuild = true))
        assertEquals("NO RAW CAMERA – SIMULATED (REC DISABLED)", simIdle.simulatedWarningText(isDebugBuild = false))

        val simRec = simIdle.copy(isRecording = true)
        assertEquals("SIM · REC · 24p · 10-bit", simRec.formatBadgeText())
        assertEquals(null, idle24.simulatedWarningText(isDebugBuild = true))
    }

    @Test
    fun defaultsHideManualTrayMonitorAndScopes() {
        val defaults = CinemaUiState()
        assertFalse(defaults.manualTrayOpen)
        assertFalse(defaults.monitorBarOpen)
        assertFalse(defaults.histogramEnabled)
        assertFalse(defaults.waveformEnabled)
        assertFalse(defaults.falseColourEnabled)
        assertEquals(0, defaults.zebraThresholdPct)
        assertEquals(0, defaults.focusPeakingLevel)
        assertEquals(FrameGuide.OFF, defaults.frameGuide)
        assertFalse(defaults.orientationLocked)
        assertEquals(CaptureMode.RAW_VIDEO, defaults.captureMode)
    }

    @Test
    fun tileValuesAndMenuTabsReflectStateAndGating() {
        val state = CinemaUiState(
            fps = 25.0,
            shutterAngleDeg = 172.8,
            autoExposure = false,
            eiIso = 800,
            autoWb = false,
            wbKelvin = 3200,
            tint = -15f,
            autoFocus = false,
            focusDistanceDiopters = 0.5f,
            previewCurve = PreviewCurve.REC709,
            orientationLocked = true,
            orientationLabel = "PORTRAIT"
        )

        assertEquals("25", state.tileDisplayValue(ParameterTile.FPS))
        assertEquals("172.8°", state.tileDisplayValue(ParameterTile.SHUTTER))
        assertEquals("800", state.tileDisplayValue(ParameterTile.EI))
        assertEquals("3200K", state.tileDisplayValue(ParameterTile.WB))
        assertEquals("-15", state.tileDisplayValue(ParameterTile.TINT))
        assertEquals("2.00m", state.tileDisplayValue(ParameterTile.FOCUS))
        assertEquals("REC.709", state.tileDisplayValue(ParameterTile.LUT))

        val noAudioOrOisReport = com.erebus.raw.capability.DeviceCapabilityReport(
            generatedIsoUtc = "2026-12-12T00:00:00Z",
            deviceManufacturer = "Test",
            deviceModel = "Model",
            androidRelease = "14",
            sdkInt = 34,
            abis = listOf("arm64-v8a"),
            totalRamBytes = 8L shl 30,
            glesVersion = "3.2",
            cameras = emptyList(),
            audioInputs = emptyList(),
            imuSensors = emptyList(),
            storage = StorageCapability("/tmp", 1L shl 30, 2L shl 30, null, false),
            featureGate = CameraCapabilityProbe.computeFeatureGate(
                emptyList(),
                emptyList(),
                emptyList(),
                StorageCapability("/tmp", 1L shl 30, 2L shl 30, null, false),
                3
            )
        )

        val camRows = state.buildMenuRows(MenuTab.CAMERA, noAudioOrOisReport)
        val oisRow = camRows.first { it.id == "cam_ois" }
        assertFalse(oisRow.enabled)
        val orientRow = camRows.first { it.id == "cam_lock_orientation" }
        assertEquals("Lock orientation", orientRow.label)
        assertTrue(orientRow.value.contains("LOCKED"))

        val audioRows = state.buildMenuRows(MenuTab.AUDIO, noAudioOrOisReport)
        assertFalse(audioRows.first { it.id == "aud_enable" }.enabled)

        assertEquals(5, MenuTab.entries.size)
        assertTrue(state.buildMenuRows(MenuTab.RECORDING, noAudioOrOisReport).any { it.id == "rec_timecode" })
        assertTrue(state.buildMenuRows(MenuTab.AUDIO, noAudioOrOisReport).any { it.id == "aud_ui_sounds" })
        assertTrue(state.buildMenuRows(MenuTab.SYSTEM, noAudioOrOisReport).any { it.id == "sys_export_logs" })
    }

    @Test
    fun formatChipsAndHomeTileHelpersMatchUiSpec() {
        val rawVideo4k = CinemaUiState(
            captureMode = CaptureMode.RAW_VIDEO,
            width = 4032,
            height = 2268,
            fps = 23.976,
            cropPreset = CropPreset.RATIO_239_1,
            remainingSeconds = 2520L,
            eiIso = 400,
            wbKelvin = 5600,
            autoFocus = true,
            previewCurve = PreviewCurve.ARRI_LOGC3,
            levelEnabled = true
        )
        assertEquals("4K", rawVideo4k.formatResolutionChipLabel())
        assertEquals("23.98", rawVideo4k.formatFpsChipLabel())
        assertEquals("2.39", rawVideo4k.formatAspectChipLabel())
        assertEquals("42 min", rawVideo4k.formatStorageRemainingLabel())
        assertEquals("400", rawVideo4k.homeTileDisplayValue(ParameterTile.EI))
        assertEquals("5600K", rawVideo4k.homeTileDisplayValue(ParameterTile.WB))
        assertEquals("AF", rawVideo4k.homeTileDisplayValue(ParameterTile.FOCUS))
        assertEquals("LogC3", rawVideo4k.homeTileDisplayValue(ParameterTile.LUT))
        assertEquals("On", rawVideo4k.homeTileDisplayValue(ParameterTile.MONITOR))
        assertTrue(rawVideo4k.hasAnyMonitorToolActive())

        val rawPhoto12Mp = rawVideo4k.copy(
            captureMode = CaptureMode.RAW_PHOTO,
            cropPreset = CropPreset.FULL,
            remainingSeconds = 600L,
            estimatedGbPerMin = 1.8,
            levelEnabled = false
        )
        assertEquals("9 MP", rawPhoto12Mp.formatResolutionChipLabel())
        assertEquals("4:3", rawPhoto12Mp.formatAspectChipLabel())
        assertEquals("Full", rawVideo4k.copy(cropPreset = CropPreset.FULL).formatAspectChipLabel())
        assertEquals("1,024", rawPhoto12Mp.formatStorageRemainingLabel())
        assertEquals("Off", rawPhoto12Mp.homeTileDisplayValue(ParameterTile.MONITOR))
        assertFalse(rawPhoto12Mp.hasAnyMonitorToolActive())
    }

    @Test
    fun menuDeduplicationAndPhotoFormatState() {
        val st = CinemaUiState(photoOutputFormat = PhotoOutputFormat.RAW_AND_JPEG)
        assertTrue(st.photoOutputFormat.savesDng)
        assertTrue(st.photoOutputFormat.savesJpeg)
        assertEquals(PhotoOutputFormat.JPEG, PhotoOutputFormat.fromId("jpeg"))

        val camRows = st.buildMenuRows(MenuTab.CAMERA, null).map { it.id }
        val monRows = st.buildMenuRows(MenuTab.MONITORING, null).map { it.id }
        val recRows = st.buildMenuRows(MenuTab.RECORDING, null)
        assertTrue(camRows.contains("cam_photo_format"))
        assertFalse(camRows.contains("cam_log_profile"))
        assertFalse(camRows.contains("cam_monitor_rec709"))
        assertTrue(monRows.contains("mon_curve"))
        assertTrue(monRows.contains("mon_rec709"))
        assertTrue(recRows.first { it.id == "rec_compression" }.value.contains("ZSTD"))
    }

    @Test
    fun logVideoResolutionChipAndRecordingBytes() {
        val logFull = CinemaUiState(
            captureMode = CaptureMode.LOG_VIDEO,
            width = 4000,
            height = 3000,
            logVideoResolution = LogVideoResolution.FULL_SENSOR
        )
        assertEquals("Full", logFull.formatResolutionChipLabel())
        assertEquals("4K", logFull.copy(logVideoResolution = LogVideoResolution.UHD_4K).formatResolutionChipLabel())
        assertEquals("1080p", logFull.copy(logVideoResolution = LogVideoResolution.FHD_1080).formatResolutionChipLabel())
        assertEquals("512 B", logFull.copy(recordingBytesWritten = 512L).formatRecordingBytesLabel())
        assertEquals("25 MB", logFull.copy(recordingBytesWritten = 25L * 1048576L).formatRecordingBytesLabel())
        assertEquals("1.50 GB", logFull.copy(recordingBytesWritten = (1.5 * 1073741824.0).toLong()).formatRecordingBytesLabel())
    }

    @Test
    fun normalModeResolutionFps60AndCleanFilterList() {
        // 1. NORMAL mode selection, resolution pills (1080p / 4K), and 4K 60fps support
        val normBase = CinemaUiState(
            cameraId = "0",
            captureMode = CaptureMode.NORMAL,
            fps = 60.0,
            normalVideoResolution = NormalVideoResolution.UHD_4K
        )
        assertEquals("4K", normBase.formatResolutionChipLabel())
        assertEquals("1080p", normBase.copy(normalVideoResolution = NormalVideoResolution.FHD_1080).formatResolutionChipLabel())
        assertEquals("STD · 60p · 8-bit", normBase.formatBadgeText())

        val encCap = LogEncoderCapability(
            hevc10BitSupported = true,
            hevcCodecName = "c2.qti.hevc.encoder",
            hevcMaxWidth = 3840,
            hevcMaxHeight = 2160,
            h264Supported = true,
            h264CodecName = "c2.qti.avc.encoder",
            h264MaxWidth = 3840,
            h264MaxHeight = 2160,
            h264MaxFps1080 = 60.0,
            h264MaxFps4k = 60.0
        )
        val camCap = CameraDeviceCapability(
            cameraId = "0",
            isLogicalMultiCamera = false,
            physicalCameraIds = emptyList(),
            parentLogicalCameraId = null,
            lensFacing = "BACK",
            hardwareLevel = "FULL",
            capabilities = listOf("RAW"),
            supportsRawSensor = true,
            rawFormatsAndSizes = emptyList(),
            aeTargetFpsRanges = listOf(15 to 30, 30 to 60, 60 to 60),
            supportedCinemaFps = listOf(24.0, 30.0, 60.0),
            sensorTimestampSource = "REALTIME",
            isTimestampRealtime = true,
            blackLevelPattern = listOf(64, 64, 64, 64),
            whiteLevel = 1023,
            cfaPattern = "RGGB",
            colorMatrices = null,
            isoMin = 100,
            isoMax = 6400,
            exposureTimeMinNs = 10_000L,
            exposureTimeMaxNs = 1_000_000_000L,
            maxFrameDurationNs = 1_000_000_000L,
            minimumFocusDistanceDiopters = 10f,
            hyperfocalDistanceDiopters = 0.2f,
            focusDistanceCalibration = "CALIBRATED",
            availableApertures = listOf(1.8f),
            availableFocalLengths = listOf(4.75f),
            availableOisModes = listOf(0, 1),
            activeArrayWidth = 4000,
            activeArrayHeight = 3000,
            pixelArrayWidth = 4000,
            pixelArrayHeight = 3000,
            sensorOrientationDeg = 90,
            aeLockAvailable = true,
            awbLockAvailable = true,
            manualSensorAvailable = true,
            manualPostProcessingAvailable = true,
            gatingReasons = emptyList(),
            highSpeedVideoConfigs = listOf(HighSpeedVideoConfig(1920, 1080, 60, 60)),
            rawMaxFps = 30.0,
            surface1080MaxFps = 60.0,
            surface4kMaxFps = 60.0
        )
        val report = DeviceCapabilityReport(
            generatedIsoUtc = "2026-12-16T00:00:00Z",
            deviceManufacturer = "OnePlus",
            deviceModel = "LE2101",
            androidRelease = "14",
            sdkInt = 34,
            abis = listOf("arm64-v8a"),
            totalRamBytes = 8_000_000_000L,
            glesVersion = "3.0",
            cameras = listOf(camCap),
            audioInputs = emptyList(),
            imuSensors = emptyList(),
            storage = StorageCapability("/tmp", 10_000_000_000L, 100_000_000_000L, null, false),
            featureGate = FeatureGate(
                rawVideoSupported = true,
                selectedCameraId = "0",
                maxSupportedRawSize = "4000x3000",
                allowedCinemaFps = listOf(24.0, 30.0, 60.0),
                manualControlsSupported = true,
                manualFocusSupported = true,
                aeLockSupported = true,
                awbLockSupported = true,
                oisSupported = true,
                timestampRealtimeOk = true,
                imuAvailable = true,
                audioInputAvailable = true,
                glesMajorVersion = 3,
                warnings = emptyList(),
                disabledReasons = emptyMap(),
                logVideoEncoder = encCap
            )
        )
        val fps4k = DynamicCapabilityResolver.availableFpsFor(normBase, report)
        val fps1080 = DynamicCapabilityResolver.availableFpsFor(
            normBase.copy(normalVideoResolution = NormalVideoResolution.FHD_1080),
            report
        )
        assertTrue(fps4k.contains(60.0))
        assertTrue(fps1080.contains(60.0))

        // 2. RAW VIDEO no longer carries companion MP4 option
        val rawFieldNames = CinemaUiState::class.java.declaredFields.map { it.name }
        assertFalse(rawFieldNames.contains("rawVideoSaveLutMp4"))

        // 3. NORMAL mode excludes ALL Log curves (DWG, F-Log2, S-Log3, etc.) while keeping Rec.709, 35mm filters, and user LUTs
        val normalCurves = DynamicCapabilityResolver.availableCurvesFor(CaptureMode.NORMAL)
        assertEquals(listOf(PreviewCurve.REC709), normalCurves)
        assertFalse(normalCurves.contains(PreviewCurve.SONY_SLOG3))
        assertFalse(normalCurves.contains(PreviewCurve.FUJI_FLOG2))
        assertFalse(normalCurves.contains(PreviewCurve.DAVINCI_INTERMEDIATE))
        assertTrue(PhotoFilterCatalog.FILTERS.isNotEmpty())
        assertEquals("Standard", normBase.homeTileDisplayValue(ParameterTile.LUT))
        assertEquals(ControlStateKind.DEFAULT, normBase.controlState(ParameterTile.LUT))
        val normFiltered = normBase.copy(normalFilterEnabled = true, selectedNormalFilterId = PhotoFilterCatalog.FILTERS.first().id)
        assertEquals(ControlStateKind.MANUAL, normFiltered.controlState(ParameterTile.LUT))
        val normCustomLut = normBase.copy(lutEnabled = true, lutName = "MyLut")
        assertEquals("MyLut", normCustomLut.homeTileDisplayValue(ParameterTile.LUT))
        assertEquals(ControlStateKind.MANUAL, normCustomLut.controlState(ParameterTile.LUT))
        // LOG VIDEO still retains all 12 curves
        assertEquals(PreviewCurve.entries.size, DynamicCapabilityResolver.availableCurvesFor(CaptureMode.LOG_VIDEO).size)
    }

    @Test
    fun tapToSensorCoordinatesInvertClockwiseDisplayRotation() {
        // Portrait 90 deg CW: top-center of screen (0.5, 0.1) maps to left edge of sensor (0.1, 0.5)
        val p90 = CameraOrientationMath.viewfinderTapToSensorUv(0.5f, 0.1f, 90)
        assertEquals(0.1f, p90.first, 1e-4f)
        assertEquals(0.5f, p90.second, 1e-4f)

        // Landscape 0 deg: unchanged
        val p0 = CameraOrientationMath.viewfinderTapToSensorUv(0.25f, 0.75f, 0)
        assertEquals(0.25f, p0.first, 1e-4f)
        assertEquals(0.75f, p0.second, 1e-4f)

        // Reverse landscape 180 deg: both axes flip
        val p180 = CameraOrientationMath.viewfinderTapToSensorUv(0.2f, 0.3f, 180)
        assertEquals(0.8f, p180.first, 1e-4f)
        assertEquals(0.7f, p180.second, 1e-4f)

        // Reverse portrait 270 deg
        val p270 = CameraOrientationMath.viewfinderTapToSensorUv(0.25f, 0.2f, 270)
        assertEquals(0.8f, p270.first, 1e-4f)
        assertEquals(0.25f, p270.second, 1e-4f)
    }

    @Test
    fun hdrBurstUpgradesRawOnlyToRawAndJpegWhilePreservingOtherFormats() {
        val rawState = CinemaUiState(photoOutputFormat = PhotoOutputFormat.RAW)
        assertEquals(PhotoOutputFormat.RAW, rawState.effectiveBurstOutputFormat(hdrBracket = false))
        assertEquals(PhotoOutputFormat.RAW_AND_JPEG, rawState.effectiveBurstOutputFormat(hdrBracket = true))

        val jpgState = CinemaUiState(photoOutputFormat = PhotoOutputFormat.JPEG)
        assertEquals(PhotoOutputFormat.JPEG, jpgState.effectiveBurstOutputFormat(hdrBracket = true))

        val bothState = CinemaUiState(photoOutputFormat = PhotoOutputFormat.RAW_AND_JPEG)
        assertEquals(PhotoOutputFormat.RAW_AND_JPEG, bothState.effectiveBurstOutputFormat(hdrBracket = true))
    }

    @Test
    fun appleModeFpsResolutionsAndLooksMatchSpec() {
        val appleState = CinemaUiState(
            captureMode = CaptureMode.APPLE,
            fps = 30.0
        )
        assertEquals(CaptureMode.APPLE, CaptureMode.valueOf("APPLE"))
        assertEquals(listOf(24.0, 30.0), DynamicCapabilityResolver.availableFpsFor(appleState, null))
        assertEquals(NormalVideoResolution.UHD_4K, appleState.appleVideoResolution)
        assertEquals("4K", appleState.formatResolutionChipLabel())
        assertEquals(
            listOf(NormalVideoResolution.FHD_1080, NormalVideoResolution.UHD_4K),
            NormalVideoResolution.entries
        )
        assertTrue(DynamicCapabilityResolver.availableCurvesFor(CaptureMode.APPLE).isEmpty())
        assertEquals(
            listOf("Standard", "Vivid", "Vivid Warm", "Dramatic", "Mono", "Noir"),
            AppleLookPreset.entries.filter { it.isStripPreset }.map { it.label }
        )
        assertEquals(AppleLookPreset.NATURAL, AppleLookPreset.fromId("rich"))
        assertEquals(AppleLookPreset.NATURAL, AppleLookPreset.fromId("warm"))
        assertEquals(AppleLookPreset.NATURAL, AppleLookPreset.fromId("cool"))
        assertEquals(AppleLookPreset.NATURAL, AppleLookPreset.fromId("film"))
        assertEquals("Standard", appleState.homeTileDisplayValue(ParameterTile.LUT))
        assertEquals(ControlStateKind.DEFAULT, appleState.controlState(ParameterTile.LUT))
        val vividState = appleState.copy(appleLookPreset = AppleLookPreset.VIVID)
        assertEquals("Vivid", vividState.homeTileDisplayValue(ParameterTile.LUT))
        assertEquals(ControlStateKind.MANUAL, vividState.controlState(ParameterTile.LUT))

        // Validate any bundled APPLE .lut assets when present (skipped cleanly before user supplies files)
        val appleLutDir = listOf(
            java.io.File("src/main/assets/luts/apple"),
            java.io.File("Erebus-Android/Erebus/src/main/assets/luts/apple")
        ).firstOrNull { it.isDirectory }
        if (appleLutDir != null) {
            for (preset in AppleLookPreset.entries) {
                val asset = preset.lutAsset ?: continue
                val f = java.io.File(appleLutDir, java.io.File(asset).name)
                if (!f.isFile) continue
                val lut = f.inputStream().use { com.erebus.raw.monitoring.CubeLutParser.parseBinary(it, preset.label) }
                assertEquals("Expected 33^3 LUT for ${preset.id}", 33, lut.size)
                if (preset in setOf(AppleLookPreset.MONO, AppleLookPreset.NOIR, AppleLookPreset.SILVERTONE)) {
                    val out = FloatArray(3)
                    lut.sampleTrilinear(0f, 0f, 0f, out)
                    assertTrue("${preset.id} black corner=$out", out.all { it <= 0.02f })
                    lut.sampleTrilinear(1f, 1f, 1f, out)
                    assertTrue("${preset.id} white corner=$out", out.all { it >= 0.98f })
                }
            }
        }
    }
}
