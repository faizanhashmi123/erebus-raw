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
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AppleColorPipelineMathTest {

    @Test
    fun agxMatrixInverseIsIdentityWithin1e3() {
        val prod = AppleColorPipelineMath.mulMat3ColMajorMat(
            AppleColorPipelineMath.AGX_MAT,
            AppleColorPipelineMath.AGX_MAT_INV
        )
        for (col in 0..2) {
            for (row in 0..2) {
                val expected = if (col == row) 1.0 else 0.0
                val err = abs(prod[col * 3 + row] - expected)
                assertTrue("Element ($row,$col) err=$err exceeds 1e-3", err < 1e-3)
            }
        }
    }

    @Test
    fun rec709ToRec2020PreservesWhiteWithin1e4() {
        val white2020 = AppleColorPipelineMath.mulMat3ColMajor(
            AppleColorPipelineMath.REC709_TO_REC2020,
            Vec3d(1.0, 1.0, 1.0)
        )
        assertEquals(1.0, white2020.x, 1e-4)
        assertEquals(1.0, white2020.y, 1e-4)
        assertEquals(1.0, white2020.z, 1e-4)
    }

    @Test
    fun applyAgxSdrIsMonotonicNeutralAndDesaturatesHighlights() {
        var prev = -1.0
        for (i in 0..64) {
            val v = 0.001 + (16.0 - 0.001) * (i.toDouble() / 64.0)
            val out = AppleColorPipelineMath.applyAgxSdr(Vec3d(v, v, v))
            val luma = out.x * 0.2126 + out.y * 0.7152 + out.z * 0.0722
            assertTrue("Non-monotonic at v=$v: $luma <= $prev", luma > prev)
            prev = luma

            val neutralErr = maxOf(abs(out.x - out.y), abs(out.y - out.z))
            assertTrue("Neutrality error $neutralErr >= 2e-3 at v=$v", neutralErr < 2e-3)
        }

        val midSaturated = AppleColorPipelineMath.applyAgxSdr(Vec3d(1.0, 0.05, 0.02))
        val brightSaturated = AppleColorPipelineMath.applyAgxSdr(Vec3d(10.0, 0.5, 0.2))
        val satMid = AppleColorPipelineMath.rgbToHsv(midSaturated).y
        val satBright = AppleColorPipelineMath.rgbToHsv(brightSaturated).y
        assertTrue(
            "Highlight desaturation failed: satBright=$satBright >= satMid=$satMid",
            satBright < satMid
        )
    }

    @Test
    fun applyHlgHdrMatchesBt2100AndBt2408Checkpoints() {
        val atBoundary = AppleColorPipelineMath.hlgOetfChannel(1.0 / 12.0)
        assertEquals(0.500, atBoundary, 0.001)

        val grey18 = AppleColorPipelineMath.applyHlgHdr(Vec3d(0.18, 0.18, 0.18))
        assertEquals(0.378, grey18.x, 0.005)
        assertEquals(0.378, grey18.y, 0.005)
        assertEquals(0.378, grey18.z, 0.005)

        val white10 = AppleColorPipelineMath.applyHlgHdr(Vec3d(1.0, 1.0, 1.0))
        assertEquals(0.750, white10.x, 0.005)
        assertEquals(0.750, white10.y, 0.005)
        assertEquals(0.750, white10.z, 0.005)

        val peak20 = AppleColorPipelineMath.applyHlgHdr(Vec3d(20.0, 20.0, 20.0))
        assertTrue(peak20.x in 0.99..1.00 && peak20.y in 0.99..1.00 && peak20.z in 0.99..1.00)
        assertTrue(peak20.x.isFinite() && peak20.y.isFinite() && peak20.z.isFinite())
    }

    @Test
    fun memoryColorSculptingProtectsGreysAndSculptsSkinFoliageSky() {
        // 1. Neutral grey ramp zero tint
        for (i in 0..20) {
            val v = i / 20.0
            val out = AppleColorPipelineMath.applyMemoryColorSculpting(Vec3d(v, v, v))
            assertEquals(v, out.x, 1e-5)
            assertEquals(v, out.y, 1e-5)
            assertEquals(v, out.z, 1e-5)
        }

        // 2. Foliage patch (H=95, S=0.7, V=0.6) -> hue > 100, sat decreases, luma decreases
        val foliageIn = AppleColorPipelineMath.hsvToRgb(Vec3d(95.0, 0.7, 0.6))
        val foliageOut = AppleColorPipelineMath.applyMemoryColorSculpting(foliageIn)
        val foliageHsvOut = AppleColorPipelineMath.rgbToHsv(foliageOut)
        val foliageLumaIn = foliageIn.x * 0.2126 + foliageIn.y * 0.7152 + foliageIn.z * 0.0722
        val foliageLumaOut = foliageOut.x * 0.2126 + foliageOut.y * 0.7152 + foliageOut.z * 0.0722
        assertTrue("Foliage hue ${foliageHsvOut.x} <= 100", foliageHsvOut.x > 100.0)
        assertTrue("Foliage sat ${foliageHsvOut.y} >= 0.7", foliageHsvOut.y < 0.7)
        assertTrue("Foliage luma $foliageLumaOut >= $foliageLumaIn", foliageLumaOut < foliageLumaIn)

        // 3. Sky patch (H=212, S=0.5, V=0.75) -> luma decreases, sat increases slightly
        val skyIn = AppleColorPipelineMath.hsvToRgb(Vec3d(212.0, 0.5, 0.75))
        val skyOut = AppleColorPipelineMath.applyMemoryColorSculpting(skyIn)
        val skyHsvOut = AppleColorPipelineMath.rgbToHsv(skyOut)
        val skyLumaIn = skyIn.x * 0.2126 + skyIn.y * 0.7152 + skyIn.z * 0.0722
        val skyLumaOut = skyOut.x * 0.2126 + skyOut.y * 0.7152 + skyOut.z * 0.0722
        assertTrue("Sky luma $skyLumaOut >= $skyLumaIn", skyLumaOut < skyLumaIn)
        assertTrue("Sky sat ${skyHsvOut.y} <= 0.5", skyHsvOut.y > 0.5)

        // 4. Skin patch (H=26, S=0.45, V=0.65) -> hue slightly warmer (+), sat stays bounded
        val skinIn = AppleColorPipelineMath.hsvToRgb(Vec3d(26.0, 0.45, 0.65))
        val skinOut = AppleColorPipelineMath.applyMemoryColorSculpting(skinIn)
        val skinHsvOut = AppleColorPipelineMath.rgbToHsv(skinOut)
        assertTrue("Skin hue ${skinHsvOut.x} <= 26", skinHsvOut.x > 26.0)
        assertTrue("Skin sat ${skinHsvOut.y} > 0.45", skinHsvOut.y <= 0.45)
    }

    @Test
    fun edgeAndNonFiniteInputsProduceStrictlyFiniteUnitRange() {
        val inputs = listOf(
            Vec3d(-0.1, 0.0, 0.0),
            Vec3d(0.0, 0.0, 0.0),
            Vec3d(100.0, 100.0, 100.0),
            Vec3d(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        )
        for (inp in inputs) {
            for (hdr in listOf(false, true)) {
                val out = AppleColorPipelineMath.processLinearPixel(inp, hdrHlg = hdr)
                assertTrue(out.x.isFinite() && out.y.isFinite() && out.z.isFinite())
                assertTrue(out.x in 0.0..1.0 && out.y in 0.0..1.0 && out.z in 0.0..1.0)
            }
        }
    }
}
