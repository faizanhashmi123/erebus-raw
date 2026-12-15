/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ThermalBatteryGuardTest {
    @Test
    fun escalatesGracefullyFromModerateThroughCriticalThermalAndBattery() {
        val nominal = ThermalBatteryGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 32f,
            batteryPercent = 80,
            isRecording = true,
            currentFps = 60.0,
            losslessCompression = true
        )
        assertEquals(GuardAction.NONE, nominal.action)

        val moderate = ThermalBatteryGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            batteryTempC = 43.5f,
            batteryPercent = 50,
            isRecording = true,
            currentFps = 60.0,
            losslessCompression = true
        )
        assertEquals(GuardAction.WARN, moderate.action)

        val severe = ThermalBatteryGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            batteryTempC = 46.5f,
            batteryPercent = 40,
            isRecording = true,
            currentFps = 60.0,
            losslessCompression = false
        )
        assertEquals(GuardAction.THROTTLE_LOWER_SETTINGS, severe.action)
        assertEquals(24.0, severe.fallbackFps!!, 0.01)
        assertEquals(true, severe.forceLosslessCompression)

        val criticalBat = ThermalBatteryGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 35f,
            batteryPercent = 4,
            isRecording = true,
            currentFps = 24.0,
            losslessCompression = true
        )
        assertEquals(GuardAction.EMERGENCY_STOP_AND_SAVE, criticalBat.action)
        assertNotNull(criticalBat.message)
    }
}
