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
import java.util.Locale

enum class GuardAction {
    NONE,
    WARN,
    THROTTLE_LOWER_SETTINGS,
    EMERGENCY_STOP_AND_SAVE
}

data class GuardEvaluation(
    val action: GuardAction,
    val message: String? = null,
    val fallbackFps: Double? = null,
    val forceLosslessCompression: Boolean = false
)

/**
 * Pure thermal and low-battery protection evaluator.
 * Automatically steps down high frame rates / forces compression under severe thermal pressure
 * and halts recording cleanly before critical thermal shutdown or total battery depletion.
 */
object ThermalBatteryGuard {
    fun evaluate(
        thermalStatus: Int,
        batteryTempC: Float,
        batteryPercent: Int,
        isRecording: Boolean,
        currentFps: Double,
        losslessCompression: Boolean
    ): GuardEvaluation {
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL ||
            batteryTempC >= 49.0f ||
            batteryPercent in 1..4
        ) {
            val reason = when {
                batteryPercent in 1..4 -> "CRITICAL BATTERY (${batteryPercent}%)"
                batteryTempC >= 49.0f -> String.format(Locale.US, "CRITICAL TEMP (%.1f°C)", batteryTempC)
                else -> "CRITICAL THERMAL STATUS"
            }
            return GuardEvaluation(
                action = GuardAction.EMERGENCY_STOP_AND_SAVE,
                message = "$reason — stopping & saving clip safely"
            )
        }

        if ((thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE && (isRecording || batteryTempC >= 45.0f)) ||
            batteryTempC >= 46.0f
        ) {
            val lowerFps = if (currentFps > 24.5) 24.0 else null
            val needCompression = !losslessCompression
            if (lowerFps != null || needCompression) {
                return GuardEvaluation(
                    action = GuardAction.THROTTLE_LOWER_SETTINGS,
                    message = String.format(
                        Locale.US,
                        "Thermal guard (%.1f°C): automatically lowered settings to reduce heat",
                        batteryTempC
                    ),
                    fallbackFps = lowerFps,
                    forceLosslessCompression = true
                )
            }
            return GuardEvaluation(
                action = GuardAction.WARN,
                message = String.format(Locale.US, "Severe thermal warning (%.1f°C)", batteryTempC)
            )
        }

        if (thermalStatus == PowerManager.THERMAL_STATUS_MODERATE ||
            batteryTempC >= 43.0f ||
            (batteryPercent in 5..10 && isRecording)
        ) {
            val msg = if (batteryPercent in 5..10) {
                "Low battery warning (${batteryPercent}%)"
            } else {
                String.format(Locale.US, "Elevated device temperature (%.1f°C)", batteryTempC)
            }
            return GuardEvaluation(action = GuardAction.WARN, message = msg)
        }

        return GuardEvaluation(action = GuardAction.NONE)
    }
}
