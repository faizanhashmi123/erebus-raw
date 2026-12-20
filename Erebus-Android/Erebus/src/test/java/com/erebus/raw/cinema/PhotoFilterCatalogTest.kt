/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.monitoring.CubeLutParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class PhotoFilterCatalogTest {

    private fun findFilmAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets/luts/film"),
            File("MotionCam/src/main/assets/luts/film"),
            File("MotionCam-Android/MotionCam/src/main/assets/luts/film")
        )
        return candidates.first { it.isDirectory }
    }

    @Test
    fun parsesAll24BundledFilmPackLutsCleanly() {
        assertEquals(24, PhotoFilterCatalog.FILTERS.size)
        val assetsRoot = findFilmAssetsDir().parentFile!!.parentFile!! // assets/
        for (spec in PhotoFilterCatalog.FILTERS) {
            val f = File(assetsRoot, spec.assetPath)
            assertTrue("Missing asset file: ${f.absolutePath}", f.isFile)
            val lut = f.inputStream().use {
                if (spec.assetPath.endsWith(".lut")) CubeLutParser.parseBinary(it, spec.displayName)
                else CubeLutParser.parse(it, spec.displayName)
            }
            assertEquals("Expected 33^3 lattice for ${spec.id}", 33, lut.size)
            assertEquals(33 * 33 * 33 * 3, lut.data.size)
        }
    }

    @Test
    fun dwgWorkingSpaceAndFLog2FilmMathPreserveNeutralGreyAndColor() {
        val assetsRoot = findFilmAssetsDir().parentFile!!.parentFile!!
        val dwg = PhotoFilterCatalog.findById("dwg_master")
        val dwgLut = File(assetsRoot, dwg.assetPath).inputStream().use {
            if (dwg.assetPath.endsWith(".lut")) CubeLutParser.parseBinary(it) else CubeLutParser.parse(it)
        }
        val toDwg = PhotoFilterCatalog.rec709ToTargetMatrix(dwg)
        val to709 = PhotoFilterCatalog.targetToRec709Matrix(dwg)

        val greyDwg = LogProfileMath.mulMat3(toDwg, floatArrayOf(0.18f, 0.18f, 0.18f))
        val outDwg = FloatArray(3)
        dwgLut.sampleTrilinear(
            LogProfileMath.encodeScalar(dwg.inputCurve, greyDwg[0]),
            LogProfileMath.encodeScalar(dwg.inputCurve, greyDwg[1]),
            LogProfileMath.encodeScalar(dwg.inputCurve, greyDwg[2]),
            outDwg
        )
        assertTrue(dwg.outputIsWorkingSpace)
        val dec = floatArrayOf(
            LogProfileMath.decodeScalar(dwg.inputCurve, outDwg[0]),
            LogProfileMath.decodeScalar(dwg.inputCurve, outDwg[1]),
            LogProfileMath.decodeScalar(dwg.inputCurve, outDwg[2])
        )
        val recLin = LogProfileMath.mulMat3(to709, dec)
        val r709 = LogProfileMath.encodeScalar(PreviewCurve.REC709, recLin[0])
        val g709 = LogProfileMath.encodeScalar(PreviewCurve.REC709, recLin[1])
        val b709 = LogProfileMath.encodeScalar(PreviewCurve.REC709, recLin[2])
        assertTrue("Neutral grey should stay close to mid-grey, got $r709", r709 in 0.35f..0.48f)
        assertTrue("Neutral grey channels should match: $r709 $g709 $b709", abs(r709 - g709) < 0.02f && abs(g709 - b709) < 0.02f)

        // Verify F-Gamut C red stays vivid in Velvia C
        val velviaC = PhotoFilterCatalog.findById("flog2c_velvia")
        val velLut = File(assetsRoot, velviaC.assetPath).inputStream().use {
            if (velviaC.assetPath.endsWith(".lut")) CubeLutParser.parseBinary(it) else CubeLutParser.parse(it)
        }
        val redTarget = LogProfileMath.mulMat3(PhotoFilterCatalog.rec709ToTargetMatrix(velviaC), floatArrayOf(0.50f, 0.05f, 0.05f))
        val outVel = FloatArray(3)
        velLut.sampleTrilinear(
            LogProfileMath.encodeScalar(velviaC.inputCurve, redTarget[0]),
            LogProfileMath.encodeScalar(velviaC.inputCurve, redTarget[1]),
            LogProfileMath.encodeScalar(velviaC.inputCurve, redTarget[2]),
            outVel
        )
        assertTrue("Velvia C red channel should exceed green significantly: $outVel", outVel[0] > outVel[1] + 0.5f)
    }
}
