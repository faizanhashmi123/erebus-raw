package com.erebus.raw.cinema

import com.erebus.raw.capability.CameraCapabilityProbe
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
}
