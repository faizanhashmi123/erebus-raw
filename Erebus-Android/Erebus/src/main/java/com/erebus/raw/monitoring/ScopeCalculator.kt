/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Reusable zero-allocation container holding GPU-sampled 256-bin RGB+Y histogram
 * and N-column by M-row luma waveform distributions.
 */
class ScopeDataBuffer(
    val waveformColumns: Int = DEFAULT_WAVEFORM_COLS,
    val waveformRows: Int = DEFAULT_WAVEFORM_ROWS
) {
    val histR = IntArray(256)
    val histG = IntArray(256)
    val histB = IntArray(256)
    val histY = IntArray(256)
    var maxHistPeak: Int = 1

    /** Flattened column-major counts: index = col * waveformRows + row (row 0 = IRE 0%, top = IRE 100%). */
    val waveform = IntArray(waveformColumns * waveformRows)
    var maxWaveCell: Int = 1
    var pixelCount: Int = 0

    fun clear() {
        histR.fill(0)
        histG.fill(0)
        histB.fill(0)
        histY.fill(0)
        waveform.fill(0)
        maxHistPeak = 1
        maxWaveCell = 1
        pixelCount = 0
    }

    companion object {
        const val DEFAULT_WAVEFORM_COLS = 96
        const val DEFAULT_WAVEFORM_ROWS = 48
    }
}

/**
 * Zero-allocation calculator translating GPU FBO downsampled RGBA8 frames into histogram & waveform scopes,
 * alongside reference CPU equivalents of GPU monitoring transfer curves & false colour IRE stops.
 */
object ScopeCalculator {
    fun computeFromRgbaBuffer(
        rgba: ByteBuffer,
        width: Int,
        height: Int,
        out: ScopeDataBuffer
    ) {
        out.clear()
        if (width <= 0 || height <= 0 || rgba.capacity() < width * height * 4) return

        val cols = out.waveformColumns
        val rows = out.waveformRows
        var peakHist = 1
        var peakWave = 1

        // Note: glReadPixels places bottom scanline first (row 0 = bottom). Horizontally x goes left->right.
        for (y in 0 until height) {
            val rowOffset = y * width * 4
            for (x in 0 until width) {
                val base = rowOffset + x * 4
                val r = rgba.get(base).toInt() and 0xFF
                val g = rgba.get(base + 1).toInt() and 0xFF
                val b = rgba.get(base + 2).toInt() and 0xFF
                val luma = ((r * 54 + g * 183 + b * 19) shr 8).coerceIn(0, 255)

                val cr = ++out.histR[r]
                val cg = ++out.histG[g]
                val cb = ++out.histB[b]
                val cy = ++out.histY[luma]
                if (cr > peakHist) peakHist = cr
                if (cg > peakHist) peakHist = cg
                if (cb > peakHist) peakHist = cb
                if (cy > peakHist) peakHist = cy

                val wfCol = (x * cols) / width
                val wfRow = ((luma * (rows - 1)) / 255).coerceIn(0, rows - 1)
                val wfIdx = wfCol * rows + wfRow
                val cw = ++out.waveform[wfIdx]
                if (cw > peakWave) peakWave = cw
            }
        }
        out.maxHistPeak = max(1, peakHist)
        out.maxWaveCell = max(1, peakWave)
        out.pixelCount = width * height
    }

    /** Reference cinema log encoding curve matching GPU preview fragment shader (0..1 linear -> 0..1 log IRE). */
    fun encodeCinemaLog(linear: Float): Float {
        val x = linear.coerceIn(0f, 1f)
        // Filmic Log curve: maps 0 -> 0, 18% mid-grey -> ~0.48 IRE, and 1.0 -> 1.0 cleanly.
        return (ln(1f + 16.0f * x) / ln(17.0f)).coerceIn(0f, 1f)
    }

    /** Reference BT.709 / sRGB viewing curve matching GPU shader. */
    fun encodeRec709(linear: Float): Float {
        val x = linear.coerceIn(0f, 1f)
        return if (x < 0.018f) {
            4.5f * x
        } else {
            (1.099f * x.toDouble().pow(0.45) - 0.099).toFloat().coerceIn(0f, 1f)
        }
    }

    /**
     * Maps normalized display IRE [0..1] into deterministic cinema False Colour RGB (0..1):
     * Purple (<2%), Blue (<14%), Teal (<36%), Green (38-44% 18% grey), Pink (44-54% skin),
     * Greyscale band (54-70%), Yellow (70-88%), Orange (88-98%), Red (>=98% clip).
     */
    fun falseColourRgb(ire: Float): FloatArray {
        val v = ire.coerceIn(0f, 1f)
        return when {
            v < 0.02f -> floatArrayOf(0.42f, 0.12f, 0.72f)
            v < 0.14f -> floatArrayOf(0.12f, 0.35f, 0.88f)
            v < 0.36f -> floatArrayOf(0.16f, 0.65f, 0.65f)
            v < 0.44f -> floatArrayOf(0.18f, 0.74f, 0.36f)
            v < 0.54f -> floatArrayOf(0.88f, 0.48f, 0.62f)
            v < 0.70f -> floatArrayOf(v * 0.85f, v * 0.85f, v * 0.85f)
            v < 0.88f -> floatArrayOf(0.90f, 0.72f, 0.08f)
            v < 0.98f -> floatArrayOf(0.92f, 0.42f, 0.10f)
            else -> floatArrayOf(0.88f, 0.14f, 0.14f)
        }
    }
}
