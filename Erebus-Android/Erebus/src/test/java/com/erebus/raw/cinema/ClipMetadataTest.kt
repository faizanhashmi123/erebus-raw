/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipMetadataTest {
    @Test
    fun clipMetadataBuildsValidExtraDataAndSidecarJson() {
        val state = CinemaUiState(
            cameraId = "0",
            rawFormatName = "RAW 12-bit",
            width = 4032,
            height = 3024,
            bitsPerPixel = 12,
            fps = 23.976,
            shutterAngleDeg = 172.8,
            exposureNs = 20_020_000L,
            autoExposure = false,
            eiIso = 800,
            aeLocked = true,
            autoWb = false,
            wbKelvin = 3200,
            tint = -12.5f,
            autoFocus = false,
            focusDistanceDiopters = 2.0f,
            afLocked = true,
            losslessCompression = true,
            binEnabled = false,
            oisEnabled = false,
            recordAudio = true,
            selectedAudioDeviceName = "USB-C Mic",
            recordGyroGcsv = true,
            previewCurve = PreviewCurve.DEFAULT_LOG,
            lutEnabled = true,
            lutName = "Rec709.cube"
        )

        val clipMeta = ClipMetadata.fromUiState(
            "A001_C003_1212AA",
            state,
            recordedAtMs = 1700000000000L,
            colorMatrices = ExposureMath.FAKE_CAMERA_COLOR_MATRICES
        )
        assertEquals(24000.0 / 1001.0, clipMeta.exactFps, 1e-6)
        assertEquals("1/50", clipMeta.shutterSpeedText)
        assertEquals(3, clipMeta.asShotNeutral.size)
        assertEquals(4, clipMeta.rggbGains.size)
        assertEquals("TOD", clipMeta.timecodeMode)
        assertTrue(clipMeta.startTimecodeFrames > 0L)
        // 3200K tungsten should have higher blue gain than red gain and higher sensor red neutral
        assertTrue(clipMeta.asShotNeutral[0] > 1.0 && clipMeta.asShotNeutral[2] < 0.45)
        assertTrue(clipMeta.rggbGains[3] > clipMeta.rggbGains[0])

        val adapter = Moshi.Builder().build().adapter(Map::class.java)
        val sidecarMap = adapter.fromJson(clipMeta.toSidecarJson())
        assertNotNull(sidecarMap)
        assertEquals("A001_C003_1212AA", sidecarMap!!["clipName"])
        assertEquals("RAW 12-bit", sidecarMap["rawFormat"])
        assertEquals("TOD", sidecarMap["timecodeMode"])
        assertEquals(3200.0, (sidecarMap["wbKelvin"] as Number).toDouble(), 0.01)
        assertEquals(true, sidecarMap["aeLocked"])
        assertEquals(true, sidecarMap["afLocked"])
        assertEquals("Rec709.cube", sidecarMap["lutName"])

        val extraMap = adapter.fromJson(clipMeta.toExtraDataJson())
        assertNotNull(extraMap)
        @Suppress("UNCHECKED_CAST")
        val nested = extraMap!!["cinemaMetadata"] as? Map<String, Any?>
        assertNotNull(nested)
        assertEquals(800.0, (nested!!["eiIso"] as Number).toDouble(), 0.01)
        assertEquals(clipMeta.startTimecodeFrames.toDouble(), (nested["startTimecodeFrames"] as Number).toDouble(), 0.1)
    }

    @Test
    fun asShotNeutralMatchesInverseOfRgbGains() {
        val gains = ExposureMath.xyToRgbGains(
            ExposureMath.kelvinAndTintToXy(5600, 10f).first,
            ExposureMath.kelvinAndTintToXy(5600, 10f).second
        )
        val asShot = ExposureMath.kelvinAndTintToAsShotNeutral(5600, 10f)
        assertEquals(1.0, (gains[0] * asShot[0]).toDouble(), 1e-4)
        assertEquals(1.0, asShot[1].toDouble(), 1e-4)
        assertEquals(1.0, (gains[2] * asShot[2]).toDouble(), 1e-4)
    }
}
