/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.graphics.ImageFormat
import com.erebus.raw.capability.RawSizeCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropModelsTest {

    @Test
    fun allElevenResolveCropPresetsAreBayerEvenAcrossAllRotationsAndPans() {
        assertEquals(11, CropPreset.entries.size)
        val rotations = listOf(0, 90, 180, 270)
        val pans = listOf(-1f to -1f, 0f to 0f, 1f to 1f)

        for (preset in CropPreset.entries) {
            for (rot in rotations) {
                for ((px, py) in pans) {
                    val rect = CropGeometry.computeSensorCropRect(4032, 3024, preset, rot, px, py)
                    assertEquals("even left ($preset rot=$rot)", 0, rect.left % 2)
                    assertEquals("even top ($preset rot=$rot)", 0, rect.top % 2)
                    assertEquals("even width ($preset rot=$rot)", 0, rect.width % 2)
                    assertEquals("even height ($preset rot=$rot)", 0, rect.height % 2)
                    assertTrue(rect.left >= 0 && rect.top >= 0)
                    assertTrue(rect.right <= 4032 && rect.bottom <= 3024)
                    assertTrue(rect.width >= 16 && rect.height >= 16)
                }
            }
        }

        val scopeCentered = CropGeometry.computeSensorCropRect(1280, 720, CropPreset.RATIO_239_1, 0, 0f, 0f)
        assertEquals(0, scopeCentered.left)
        assertEquals(1280, scopeCentered.width)
        assertEquals(536, scopeCentered.height)
        assertEquals(92, scopeCentered.top)

        val scopeTopPanned = CropGeometry.computeSensorCropRect(1280, 720, CropPreset.RATIO_239_1, 0, 0f, -1f)
        assertEquals(0, scopeTopPanned.top)
        assertEquals(536, scopeTopPanned.height)

        val scopeBotPanned = CropGeometry.computeSensorCropRect(1280, 720, CropPreset.RATIO_239_1, 0, 0f, 1f)
        assertEquals(720 - 536, scopeBotPanned.top)
        assertEquals(536, scopeBotPanned.height)
    }

    @Test
    fun sensorCropDiscoveryHidesUnsupportedAndDetectsMatchingDriverSizes() {
        val singleSizeOnly = listOf(
            RawSizeCapability(ImageFormat.RAW10, "RAW10", 4000, 3000, 16_666_667L, 0L, 60.0)
        )
        val singleOptions = SensorCropDiscovery.discoverOptions(singleSizeOnly)
        assertEquals(1, singleOptions.size)
        assertEquals("1x", singleOptions[0].id)
        assertEquals(1.0f, singleOptions[0].cropFactor, 0.001f)

        val multiSize = listOf(
            RawSizeCapability(ImageFormat.RAW10, "RAW10", 4000, 3000, 16_666_667L, 0L, 60.0),
            RawSizeCapability(ImageFormat.RAW10, "RAW10", 2664, 2000, 16_666_667L, 0L, 60.0), // 1.5x
            RawSizeCapability(ImageFormat.RAW10, "RAW10", 2000, 1500, 8_333_333L, 0L, 120.0),  // 2.0x
            RawSizeCapability(ImageFormat.RAW10, "RAW10", 1280, 960, 8_333_333L, 0L, 120.0)    // 1:1 smaller window (~3.125x)
        )
        val multiOptions = SensorCropDiscovery.discoverOptions(multiSize)
        assertEquals(4, multiOptions.size)
        assertEquals("1x", multiOptions[0].id)
        assertEquals("1.5x", multiOptions[1].id)
        assertEquals(1.5f, multiOptions[1].cropFactor, 0.02f)
        assertEquals("2x", multiOptions[2].id)
        assertEquals(2.0f, multiOptions[2].cropFactor, 0.01f)
        assertTrue(multiOptions[3].id.startsWith("1:1"))
        assertEquals(3.125f, multiOptions[3].cropFactor, 0.02f)
    }
}
