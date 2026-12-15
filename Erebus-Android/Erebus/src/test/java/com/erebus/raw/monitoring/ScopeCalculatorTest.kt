/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ScopeCalculatorTest {
    @Test
    fun computesExactHistogramAndWaveformFromGpuRgbaBuffer() {
        val w = 4
        val h = 2
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        // Left half dark (R=20,G=20,B=20), right half bright green (R=20,G=240,B=20)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = 20
                val g = if (x < 2) 20 else 240
                val b = 20
                buf.put(r.toByte())
                buf.put(g.toByte())
                buf.put(b.toByte())
                buf.put(0xFF.toByte())
            }
        }
        buf.rewind()

        val out = ScopeDataBuffer(waveformColumns = 4, waveformRows = 16)
        ScopeCalculator.computeFromRgbaBuffer(buf, w, h, out)

        assertEquals(8, out.pixelCount)
        assertEquals(8, out.histR[20])
        assertEquals(4, out.histG[20])
        assertEquals(4, out.histG[240])
        // Left columns low row, right columns high row
        assertTrue(out.waveform[0 * 16 + 1] > 0)
        assertTrue(out.waveform[3 * 16 + 10] > 0 || out.waveform[3 * 16 + 11] > 0)
    }

    @Test
    fun transferCurvesAreMonotonicAndFalseColourCoversAllIreStops() {
        assertEquals(0f, ScopeCalculator.encodeCinemaLog(0f), 1e-5f)
        assertEquals(1f, ScopeCalculator.encodeCinemaLog(1f), 1e-4f)
        assertTrue(ScopeCalculator.encodeCinemaLog(0.18f) in 0.40f..0.55f)
        assertTrue(ScopeCalculator.encodeRec709(0.5f) > ScopeCalculator.encodeRec709(0.18f))

        val crushed = ScopeCalculator.falseColourRgb(0.01f)
        val midGrey = ScopeCalculator.falseColourRgb(0.40f)
        val clipped = ScopeCalculator.falseColourRgb(0.99f)
        assertTrue(crushed[2] > crushed[1])
        assertTrue(midGrey[1] > midGrey[0] && midGrey[1] > midGrey[2])
        assertTrue(clipped[0] > clipped[1] && clipped[0] > clipped[2])
    }
}
