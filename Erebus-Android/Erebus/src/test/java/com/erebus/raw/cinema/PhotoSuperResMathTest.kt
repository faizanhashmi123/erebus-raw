/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoSuperResMathTest {

    @Test
    fun burstFpsAndAutoFrameSelection_followExposureAndTripodState() {
        val brightExpNs = 5_000_000L // 1/200s
        val dimExpNs = 66_666_667L // 1/15s

        assertTrue(PhotoSuperResMath.estimateBurstFps(brightExpNs) >= 26.0)
        assertEquals(15.0, PhotoSuperResMath.estimateBurstFps(dimExpNs), 0.2)

        assertEquals(8, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.SMALL, dimExpNs, 1.0f))
        assertEquals(16, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.MEDIUM, dimExpNs, 1.0f))
        assertEquals(24, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.HIGH, dimExpNs, 1.0f))

        // Auto handheld in bright light -> 24 frames (~0.9s <= 1.25s)
        assertEquals(24, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.AUTO, brightExpNs, 1.2f))
        // Auto handheld in dim 1/15s light -> drops to 16 (~1.07s <= 1.25s)
        assertEquals(16, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.AUTO, dimExpNs, 1.2f))
        // Auto on tripod in dim light -> full 24 frames
        assertEquals(24, PhotoSuperResMath.effectiveFrameCount(PhotoMergeFrames.AUTO, dimExpNs, 0.1f))
    }

    @Test
    fun holdReadoutAndTripodThreshold_triggerAbove1500ms() {
        val dimExpNs = 66_666_667L
        val highDim = PhotoSuperResMath.holdReadoutLine(
            PhotoResolutionMode.SUPER_RES_48MP_PLUS,
            PhotoMergeFrames.HIGH,
            dimExpNs,
            gyroRmsDegS = 1.5f
        )
        assertTrue(highDim.contains("24 frames"))
        assertTrue(highDim.contains("Use tripod"))

        val medBright = PhotoSuperResMath.holdReadoutLine(
            PhotoResolutionMode.SUPER_RES_48MP_PLUS,
            PhotoMergeFrames.MEDIUM,
            5_000_000L,
            gyroRmsDegS = 1.5f
        )
        assertTrue(medBright.contains("16 frames"))
        assertTrue(medBright.contains("Handheld OK"))
    }

    @Test
    fun antiFlicker50Hz_snapsTo10msMultiplesAndCompensatesIso() {
        val (exp1, iso1) = PhotoSuperResMath.snapExposureFor50HzFlicker(
            exposureNs = 12_000_000L,
            iso = 200,
            minExpNs = 100_000L,
            maxExpNs = 500_000_000L,
            minIso = 100,
            maxIso = 6400
        )
        assertEquals(10_000_000L, exp1)
        assertEquals(240, iso1)

        // Fast shutter < 7.5 ms is left untouched
        val (fastExp, fastIso) = PhotoSuperResMath.snapExposureFor50HzFlicker(
            exposureNs = 4_000_000L,
            iso = 100,
            minExpNs = 100_000L,
            maxExpNs = 500_000_000L,
            minIso = 100,
            maxIso = 6400
        )
        assertEquals(4_000_000L, fastExp)
        assertEquals(100, fastIso)
    }

    @Test
    fun memoryGate_hides3xOn8GbDeviceAndUpdatesOnlyRawPhotoChip() {
        // LE2101 measured ~7525 MB total / ~3570 MB avail -> stays 2x
        assertEquals(2, PhotoSuperResMath.computeSafeMaxSuperResScale(7525.0, 3570.0))
        // 12+ GB RAM with >=4 GB avail -> allows 3x
        assertEquals(3, PhotoSuperResMath.computeSafeMaxSuperResScale(12000.0, 4500.0))

        val photoBase = CinemaUiState(
            captureMode = CaptureMode.RAW_PHOTO,
            width = 4000,
            height = 3000,
            photoResolutionMode = PhotoResolutionMode.SINGLE_12MP
        )
        assertEquals("12 MP", photoBase.formatResolutionChipLabel())
        assertEquals(
            "12 MP+",
            photoBase.copy(photoResolutionMode = PhotoResolutionMode.MERGE_12MP_PLUS).formatResolutionChipLabel()
        )
        assertEquals(
            "48 MP+",
            photoBase.copy(photoResolutionMode = PhotoResolutionMode.SUPER_RES_48MP_PLUS).formatResolutionChipLabel()
        )

        // RAW VIDEO and LOG VIDEO resolution chips remain unaffected
        val video4k = photoBase.copy(
            captureMode = CaptureMode.RAW_VIDEO,
            width = 4000,
            height = 3000,
            photoResolutionMode = PhotoResolutionMode.SUPER_RES_48MP_PLUS
        )
        assertEquals("4K", video4k.formatResolutionChipLabel())

        val recRows = photoBase.copy(antiFlicker50HzEnabled = true, keepBurstFramesEnabled = true)
            .buildMenuRows(MenuTab.RECORDING, null)
        assertEquals("ON (1/100s)", recRows.first { it.id == "rec_50hz_flicker" }.value)
        assertEquals("ON (RAW DNGs)", recRows.first { it.id == "rec_keep_burst" }.value)
        assertFalse(photoBase.antiFlicker50HzEnabled)
    }

    @Test
    fun cameraOrientationMath_handlesFront270AndRear90AcrossAllDisplayRotations() {
        // Front camera (270 deg sensor) in Portrait (display=0) must resolve to 270 deg (REVERSE_PORTRAIT)
        // so DNG/JPEG do not save 180 deg upside down.
        val frontPortrait = CameraOrientationMath.computeClockwiseOutputDegrees(270, 0, isFrontCamera = true, isFakeCamera = false)
        assertEquals(270, frontPortrait)
        assertEquals(com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.REVERSE_PORTRAIT, CameraOrientationMath.toScreenOrientation(frontPortrait))

        val frontLand = CameraOrientationMath.computeClockwiseOutputDegrees(270, 90, isFrontCamera = true, isFakeCamera = false)
        assertEquals(0, frontLand)
        assertEquals(com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.LANDSCAPE, CameraOrientationMath.toScreenOrientation(frontLand))

        val frontRevLand = CameraOrientationMath.computeClockwiseOutputDegrees(270, 270, isFrontCamera = true, isFakeCamera = false)
        assertEquals(180, frontRevLand)
        assertEquals(com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.REVERSE_LANDSCAPE, CameraOrientationMath.toScreenOrientation(frontRevLand))

        val rearPortrait = CameraOrientationMath.computeClockwiseOutputDegrees(90, 0, isFrontCamera = false, isFakeCamera = false)
        assertEquals(90, rearPortrait)
        assertEquals(com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.PORTRAIT, CameraOrientationMath.toScreenOrientation(rearPortrait))

        val rearLand = CameraOrientationMath.computeClockwiseOutputDegrees(90, 90, isFrontCamera = false, isFakeCamera = false)
        assertEquals(0, rearLand)
        assertEquals(com.erebus.raw.camera.NativeCameraBuffer.ScreenOrientation.LANDSCAPE, CameraOrientationMath.toScreenOrientation(rearLand))
    }
}
