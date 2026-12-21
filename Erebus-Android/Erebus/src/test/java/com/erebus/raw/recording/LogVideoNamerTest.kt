/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.media.MediaFormat
import com.erebus.raw.cinema.CinemaUiState
import com.erebus.raw.cinema.CropPreset
import com.erebus.raw.cinema.CropRectPx
import com.erebus.raw.cinema.PreviewCurve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogVideoNamerTest {

    @Test
    fun filenamesContainCurveTokenAndCodecTag() {
        val (hevcStem, hevcMp4, hevcJson) = LogVideoNamer.buildBaseAndFilenames(
            clipPrefix = "A001_C001_1213AB",
            curveToken = "Log",
            bitDepth = 10,
            codecMime = MediaFormat.MIMETYPE_VIDEO_HEVC
        )
        assertEquals("A001_C001_1213AB_LOG_HEVC10", hevcStem)
        assertEquals("A001_C001_1213AB_LOG_HEVC10.mp4", hevcMp4)
        assertEquals("A001_C001_1213AB_LOG_HEVC10.json", hevcJson)

        val (avcStem, avcMp4, avcJson) = LogVideoNamer.buildBaseAndFilenames(
            clipPrefix = "A001_C002_1213AB",
            curveToken = "Rec.709",
            bitDepth = 8,
            codecMime = MediaFormat.MIMETYPE_VIDEO_AVC
        )
        assertEquals("A001_C002_1213AB_REC_709_H264", avcStem)
        assertEquals("A001_C002_1213AB_REC_709_H264.mp4", avcMp4)
        assertEquals("A001_C002_1213AB_REC_709_H264.json", avcJson)
    }

    @Test
    fun chooseEncodeDimensionsRespectsRotationAndEvenBounds() {
        val landscapeDims = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = 4032,
            sensorHeight = 3024,
            effectiveRotationDeg = 0,
            encoderMaxWidth = 3840,
            encoderMaxHeight = 2160
        )
        assertEquals(0, landscapeDims.first % 2)
        assertEquals(0, landscapeDims.second % 2)
        assertTrue(landscapeDims.first <= 3840 && landscapeDims.second <= 2160)
        assertTrue(landscapeDims.first > landscapeDims.second)

        val portraitDims = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = 4032,
            sensorHeight = 3024,
            effectiveRotationDeg = 90,
            encoderMaxWidth = 1920,
            encoderMaxHeight = 1920
        )
        assertEquals(0, portraitDims.first % 2)
        assertEquals(0, portraitDims.second % 2)
        assertTrue(portraitDims.second > portraitDims.first)
    }

    @Test
    fun chooseEncodeDimensionsPreservesExact1080p() {
        val land = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = 1920,
            sensorHeight = 1080,
            effectiveRotationDeg = 0,
            encoderMaxWidth = 3840,
            encoderMaxHeight = 2160,
            targetLongEdge = 1920
        )
        assertEquals(1920 to 1080, land)

        val port = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = 1920,
            sensorHeight = 1080,
            effectiveRotationDeg = 90,
            encoderMaxWidth = 3840,
            encoderMaxHeight = 2160,
            targetLongEdge = 1920
        )
        assertEquals(1080 to 1920, port)
    }

    @Test
    fun sidecarJsonRecordsHonestColorClaimAndFallbackReason() {
        val state = CinemaUiState(
            previewCurve = PreviewCurve.ARRI_LOGC3,
            cropPreset = CropPreset.RATIO_4_3,
            wbKelvin = 5600,
            tint = 2.0f,
            eiIso = 800,
            fps = 24.0
        )
        val sidecar = LogVideoNamer.buildSidecar(
            clipStem = "A001_C003_1213AB_LOGC3_H264",
            videoFilename = "A001_C003_1213AB_LOGC3_H264.mp4",
            state = state,
            codecMime = MediaFormat.MIMETYPE_VIDEO_AVC,
            codecName = "c2.android.avc.encoder",
            bitDepth = 8,
            fallbackUsed = true,
            fallbackReason = "HEVC 10-bit unsupported; using H.264 8-bit",
            claimedColorStandard = "UNSPECIFIED",
            claimedColorTransfer = "UNSPECIFIED (ARRI LogC3 (EI 800)-compatible via sidecar)",
            width = 1280,
            height = 720,
            cropRect = CropRectPx(160, 0, 960, 720, CropPreset.RATIO_4_3),
            screenOrientation = "LANDSCAPE",
            recordedAtMs = 1_760_000_000_000L
        )
        val json = sidecar.toJsonString()
        assertTrue(json.contains("\"mode\": \"LOG_VIDEO\""))
        assertTrue(json.contains("\"logCurveId\": \"ARRI_LOGC3\""))
        assertTrue(json.contains("\"gamutName\": \"ARRI Wide Gamut 3-compatible\""))
        assertTrue(json.contains("\"fallbackUsed\": true"))
        assertTrue(json.contains("\"cropPreset\": \"4:3\""))
        assertTrue(json.contains("\"cropOriginX\": 160"))
        assertTrue(json.contains("\"cropWidth\": 960"))
        assertTrue(json.contains("\"burnCropIntoExport\": true"))
        assertTrue(json.contains("\"claimedColorTransfer\": \"UNSPECIFIED (ARRI LogC3 (EI 800)-compatible via sidecar)\""))
        assertFalse(json.contains("PQ"))
        assertFalse(json.contains("HLG"))
    }
}
