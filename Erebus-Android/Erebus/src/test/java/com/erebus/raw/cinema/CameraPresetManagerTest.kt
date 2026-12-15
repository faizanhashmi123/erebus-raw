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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CameraPresetManagerTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    @Test
    fun savesRecallsAndDeletesNamedCinemaPresets() {
        val store = tmp.newFile("erebus_presets.json")
        val manager = CameraPresetManager(store)

        val baseState = CinemaUiState(
            fps = 23.976,
            shutterAngleDeg = 172.8,
            autoExposure = false,
            eiIso = 800,
            autoWb = false,
            wbKelvin = 3200,
            tint = -10f,
            previewCurve = PreviewCurve.REC709,
            lutEnabled = true,
            lutName = "Erebus Cinema 709",
            frameGuide = FrameGuide.RATIO_239_1,
            safeAreaEnabled = true,
            zebraThresholdPct = 90,
            focusPeakingLevel = 2
        )

        manager.savePreset(CameraPreset.fromState("Night Tungsten 23.976", baseState))
        manager.savePreset(CameraPreset.fromState("Daylight 60p", baseState.copy(fps = 60.0, wbKelvin = 5600)))

        val listed = manager.listPresets()
        assertEquals(2, listed.size)
        val loaded = listed.first { it.name == "Night Tungsten 23.976" }.applyToState(CinemaUiState())
        assertEquals(23.976, loaded.fps, 0.001)
        assertEquals(800, loaded.eiIso)
        assertFalse(loaded.autoExposure)
        assertEquals(3200, loaded.wbKelvin)
        assertEquals(FrameGuide.RATIO_239_1, loaded.frameGuide)
        assertEquals(90, loaded.zebraThresholdPct)
        assertTrue(loaded.lutEnabled)

        manager.deletePreset("Daylight 60p")
        assertEquals(1, manager.listPresets().size)
    }
}
