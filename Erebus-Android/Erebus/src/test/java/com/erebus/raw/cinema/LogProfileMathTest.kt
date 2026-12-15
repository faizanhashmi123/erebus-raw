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

class LogProfileMathTest {

    @Test
    fun allTwelveProfilesExistWithCompatibleLabels() {
        assertEquals(12, PreviewCurve.entries.size)
        val required = listOf(
            PreviewCurve.REC709,
            PreviewCurve.LINEAR,
            PreviewCurve.BMD_FILM_GEN5,
            PreviewCurve.ARRI_LOGC3,
            PreviewCurve.SONY_SLOG3,
            PreviewCurve.PANASONIC_VLOG,
            PreviewCurve.CANON_CLOG3,
            PreviewCurve.FUJI_FLOG2,
            PreviewCurve.DAVINCI_INTERMEDIATE,
            PreviewCurve.APPLE_LOG,
            PreviewCurve.ACESCCT,
            PreviewCurve.HLG
        )
        assertEquals(required.toSet(), PreviewCurve.entries.toSet())
        PreviewCurve.entries.filter {
            it != PreviewCurve.REC709 && it != PreviewCurve.LINEAR
        }.forEach { curve ->
            assertTrue("Missing -compatible suffix on ${curve.compatLabel}", curve.compatLabel.contains("-compatible"))
        }
        assertEquals(PreviewCurve.DEFAULT_LOG, PreviewCurve.fromStorageName("LOG"))
    }

    @Test
    fun matchesPublishedWhitepaperBlackGreyAndClipPoints() {
        data class CurveRef(
            val curve: PreviewCurve,
            val black0: Float,
            val grey18: Float,
            val linear1: Float,
            val tol: Float = 2e-4f
        )

        // Published vendor whitepaper normalized [0..1] reference targets
        val refs = listOf(
            CurveRef(PreviewCurve.REC709, 0.0f, 0.409008f, 1.0f),
            CurveRef(PreviewCurve.LINEAR, 0.0f, 0.180000f, 1.0f),
            CurveRef(PreviewCurve.BMD_FILM_GEN5, 0.092466f, 0.383562f, 0.530490f),
            CurveRef(PreviewCurve.ARRI_LOGC3, 0.092809f, 0.391007f, 0.570632f),
            CurveRef(PreviewCurve.SONY_SLOG3, 0.092864f, 0.410557f, 0.596027f),
            CurveRef(PreviewCurve.PANASONIC_VLOG, 0.125000f, 0.423311f, 0.599118f),
            CurveRef(PreviewCurve.CANON_CLOG3, 0.125122f, 0.343389f, 0.580278f),
            CurveRef(PreviewCurve.FUJI_FLOG2, 0.092864f, 0.391007f, 0.568219f),
            CurveRef(PreviewCurve.DAVINCI_INTERMEDIATE, 0.0f, 0.336043f, 0.513837f),
            CurveRef(PreviewCurve.APPLE_LOG, 0.150476f, 0.488272f, 0.694553f),
            CurveRef(PreviewCurve.ACESCCT, 0.072906f, 0.413588f, 0.554795f),
            CurveRef(PreviewCurve.HLG, 0.0f, 0.672358f, 1.0f)
        )

        for (r in refs) {
            assertEquals("${r.curve} black(0)", r.black0, LogProfileMath.encodeScalar(r.curve, 0.0f), r.tol)
            assertEquals("${r.curve} 18% grey", r.grey18, LogProfileMath.encodeScalar(r.curve, 0.18f), r.tol)
            assertEquals("${r.curve} L=1.0", r.linear1, LogProfileMath.encodeScalar(r.curve, 1.0f), r.tol)

            val clipLin = LogProfileMath.clipLinearInput(r.curve)
            val atClip = LogProfileMath.encodeScalar(r.curve, clipLin)
            assertTrue("${r.curve} clip($clipLin) expected ~1.0 got $atClip", atClip >= 0.999f)
        }
    }

    @Test
    fun gamutMatricesAreInvertibleAndPreserveD65Neutrals() {
        for (curve in PreviewCurve.entries) {
            val fwd = LogProfileMath.rec709ToTargetMatrix(curve)
            val inv = LogProfileMath.targetToRec709Matrix(curve)

            // Forward matrix must map D65 neutral [0.18, 0.18, 0.18] -> [0.18, 0.18, 0.18]
            val neutralOut = LogProfileMath.mulMat3(fwd, floatArrayOf(0.18f, 0.18f, 0.18f))
            assertEquals(0.18f, neutralOut[0], 1e-4f)
            assertEquals(0.18f, neutralOut[1], 1e-4f)
            assertEquals(0.18f, neutralOut[2], 1e-4f)

            // Product inv * fwd must equal 3x3 identity within 1e-4
            for (r in 0..2) {
                for (c in 0..2) {
                    var sum = 0f
                    for (k in 0..2) {
                        sum += inv[r * 3 + k] * fwd[k * 3 + c]
                    }
                    val expected = if (r == c) 1f else 0f
                    assertEquals("${curve} inv*fwd[$r,$c]", expected, sum, 1e-4f)
                }
            }
        }
    }

    @Test
    fun monitorAsRec709RecoversAccurateDisplaySignalFromAllLogProfiles() {
        val linearScene = floatArrayOf(0.32f, 0.18f, 0.08f)
        val expectedRec709 = floatArrayOf(
            LogProfileMath.encodeScalar(PreviewCurve.REC709, linearScene[0]),
            LogProfileMath.encodeScalar(PreviewCurve.REC709, linearScene[1]),
            LogProfileMath.encodeScalar(PreviewCurve.REC709, linearScene[2])
        )

        for (curve in PreviewCurve.entries) {
            val logSignal = LogProfileMath.transformLinearRec709ToCurve(curve, linearScene)
            val monitored = LogProfileMath.monitorCurveAsRec709(curve, logSignal)
            assertEquals("${curve} Mon709 R", expectedRec709[0], monitored[0], 5e-4f)
            assertEquals("${curve} Mon709 G", expectedRec709[1], monitored[1], 5e-4f)
            assertEquals("${curve} Mon709 B", expectedRec709[2], monitored[2], 5e-4f)
        }
    }
}
