/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.capability.RawSizeCapability
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class CropPreset(val label: String, val ratio: Float) {
    FULL("Full sensor", 0f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_17_9("17:9", 17f / 9f),
    RATIO_239_1("2.39:1", 2.39f),
    RATIO_2_1("2:1", 2.0f),
    RATIO_185_1("1.85:1", 1.85f),
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_3_2("3:2", 3f / 2f),
    RATIO_1_1("1:1", 1.0f),
    RATIO_4_5("4:5", 4f / 5f),
    RATIO_9_16("9:16", 9f / 16f);

    companion object {
        fun fromStorageName(name: String?): CropPreset {
            if (name.isNullOrBlank()) return FULL
            return entries.firstOrNull { it.name == name } ?: FULL
        }
    }
}

data class CropRectPx(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val preset: CropPreset,
    val panXNorm: Float = 0f,
    val panYNorm: Float = 0f
) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
    val isFullSensor: Boolean get() = preset == CropPreset.FULL && left == 0 && top == 0
}

data class NormRectF(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

object CropGeometry {

    /**
     * Computes normalized [0..1] display crop rectangle on the rotated preview image
     * (`top=0` at top of displayed image).
     */
    fun computeNormalizedDisplayCrop(
        dispWidth: Int,
        dispHeight: Int,
        preset: CropPreset,
        panXNorm: Float = 0f,
        panYNorm: Float = 0f
    ): NormRectF {
        if (preset == CropPreset.FULL || preset.ratio <= 0f || dispWidth <= 0 || dispHeight <= 0) {
            return NormRectF(0f, 0f, 1f, 1f)
        }
        val viewRatio = dispWidth.toFloat() / dispHeight.toFloat()
        val targetRatio = preset.ratio

        val cropFracW: Float
        val cropFracH: Float
        if (viewRatio > targetRatio) {
            cropFracH = 1f
            cropFracW = (targetRatio / viewRatio).coerceIn(0.05f, 1f)
        } else {
            cropFracW = 1f
            cropFracH = (viewRatio / targetRatio).coerceIn(0.05f, 1f)
        }

        val maxShiftX = (1f - cropFracW) * 0.5f
        val maxShiftY = (1f - cropFracH) * 0.5f
        val centerOffsetX = panXNorm.coerceIn(-1f, 1f) * maxShiftX
        val centerOffsetY = panYNorm.coerceIn(-1f, 1f) * maxShiftY

        val left = ((1f - cropFracW) * 0.5f + centerOffsetX).coerceIn(0f, 1f - cropFracW)
        val top = ((1f - cropFracH) * 0.5f + centerOffsetY).coerceIn(0f, 1f - cropFracH)
        return NormRectF(left, top, left + cropFracW, top + cropFracH)
    }

    /**
     * Converts normalized display crop rectangle back into raw sensor pixels (`even` Bayer CFA-aligned).
     */
    fun computeSensorCropRect(
        sensorWidth: Int,
        sensorHeight: Int,
        preset: CropPreset,
        effectiveRotationDeg: Int,
        panXNorm: Float = 0f,
        panYNorm: Float = 0f
    ): CropRectPx {
        val safeW = (sensorWidth and 1.inv()).coerceAtLeast(16)
        val safeH = (sensorHeight and 1.inv()).coerceAtLeast(16)
        if (preset == CropPreset.FULL || preset.ratio <= 0f) {
            return CropRectPx(0, 0, safeW, safeH, CropPreset.FULL, 0f, 0f)
        }

        val rot = ((effectiveRotationDeg % 360) + 360) % 360
        val rotated = (rot == 90 || rot == 270)
        val dispW = if (rotated) safeH else safeW
        val dispH = if (rotated) safeW else safeH
        val dispRect = computeNormalizedDisplayCrop(dispW, dispH, preset, panXNorm, panYNorm)

        // Invert ErebusRawGlRenderer.rotateScreenUv(topDownUv, deg)
        val (sLeftN, sTopN, sRightN, sBottomN) = when (rot) {
            90 -> listOf(dispRect.top, 1f - dispRect.right, dispRect.bottom, 1f - dispRect.left)
            180 -> listOf(1f - dispRect.right, 1f - dispRect.bottom, 1f - dispRect.left, 1f - dispRect.top)
            270 -> listOf(1f - dispRect.bottom, dispRect.left, 1f - dispRect.top, dispRect.right)
            else -> listOf(dispRect.left, dispRect.top, dispRect.right, dispRect.bottom)
        }

        val rawL = evenClamp((sLeftN * safeW).roundToInt(), 0, safeW - 16)
        val rawT = evenClamp((sTopN * safeH).roundToInt(), 0, safeH - 16)
        val rawR = evenClamp((sRightN * safeW).roundToInt(), rawL + 16, safeW)
        val rawB = evenClamp((sBottomN * safeH).roundToInt(), rawT + 16, safeH)
        return CropRectPx(
            left = rawL,
            top = rawT,
            width = (rawR - rawL).coerceAtLeast(16),
            height = (rawB - rawT).coerceAtLeast(16),
            preset = preset,
            panXNorm = panXNorm.coerceIn(-1f, 1f),
            panYNorm = panYNorm.coerceIn(-1f, 1f)
        )
    }

    /** Computes display cropped pixel dimensions when burning CropPreset into LOG VIDEO. */
    fun computeDisplayedCropDimensions(
        sensorWidth: Int,
        sensorHeight: Int,
        effectiveRotationDeg: Int,
        preset: CropPreset
    ): Pair<Int, Int> {
        val rot = ((effectiveRotationDeg % 360) + 360) % 360
        val rotated = (rot == 90 || rot == 270)
        val dispW = (if (rotated) sensorHeight else sensorWidth).coerceAtLeast(16)
        val dispH = (if (rotated) sensorWidth else sensorHeight).coerceAtLeast(16)
        if (preset == CropPreset.FULL || preset.ratio <= 0f) {
            return dispW to dispH
        }
        val norm = computeNormalizedDisplayCrop(dispW, dispH, preset)
        val w = (((norm.width * dispW).toInt() / 2) * 2).coerceIn(16, dispW)
        val h = (((norm.height * dispH).toInt() / 2) * 2).coerceIn(16, dispH)
        return w to h
    }

    private fun evenClamp(value: Int, minEven: Int, maxEven: Int): Int {
        val clamped = value.coerceIn(minEven, maxEven)
        val even = clamped and 1.inv()
        return even.coerceIn(minEven, maxEven)
    }
}

data class SensorCropOption(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val cropFactor: Float
)

object SensorCropDiscovery {

    /**
     * Discovers driver-offered RAW crop sizes (`1x`, `1.5x`, `2x`, `1:1 pixel crop`) strictly
     * from Camera2 RAW stream configurations. Returns empty list or single `1x` entry if no
     * smaller RAW crop sizes exist so UI hides unsupported crop modes cleanly.
     */
    fun discoverOptions(availableRawSizes: List<RawSizeCapability>): List<SensorCropOption> {
        if (availableRawSizes.isEmpty()) return emptyList()
        val distinct = availableRawSizes
            .filter { it.width > 0 && it.height > 0 }
            .distinctBy { it.width to it.height }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }

        if (distinct.isEmpty()) return emptyList()
        val full = distinct.first()
        val out = ArrayList<SensorCropOption>(distinct.size)
        out.add(
            SensorCropOption(
                id = "1x",
                label = "1x (${full.width}x${full.height})",
                width = full.width,
                height = full.height,
                cropFactor = 1.0f
            )
        )

        for (sz in distinct.drop(1)) {
            val factor = min(full.width.toFloat() / sz.width.toFloat(), full.height.toFloat() / sz.height.toFloat())
            if (factor < 1.15f) continue
            val (tag, id) = when {
                abs(factor - 1.5f) <= 0.18f -> "1.5x" to "1.5x"
                abs(factor - 2.0f) <= 0.25f -> "2x" to "2x"
                else -> "1:1" to "1:1_${sz.width}x${sz.height}"
            }
            val formattedFactor = String.format(Locale.US, "%.2fx", factor)
            val displayLabel = if (tag == "1:1") {
                "1:1 Pixel ($formattedFactor · ${sz.width}x${sz.height})"
            } else {
                "$tag Crop ($formattedFactor · ${sz.width}x${sz.height})"
            }
            if (out.none { it.id == id }) {
                out.add(SensorCropOption(id, displayLabel, sz.width, sz.height, factor))
            }
        }
        return out
    }
}
