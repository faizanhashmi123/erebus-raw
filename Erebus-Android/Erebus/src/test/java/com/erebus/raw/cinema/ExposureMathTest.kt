package com.erebus.raw.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ExposureMathTest {

    @Test
    fun shutterAngle_180deg_matchesCinemaFps() {
        // 180 deg at 24 fps = 1/48 s = 20,833,333 ns
        val ns24 = ExposureMath.shutterAngleToExposureNs(180.0, 24.0)
        assertEquals(20_833_333L, ns24)
        assertEquals("1/48", ExposureMath.formatShutterSpeed(ns24))

        // 180 deg at 23.976 (24000/1001) = 1001 / 48000 s = 20,854,167 ns
        val ns23976 = ExposureMath.shutterAngleToExposureNs(180.0, 23.976)
        assertTrue(abs(ns23976 - 20_854_167L) <= 2L)

        // 90 deg at 25 fps = 1/100 s = 10,000,000 ns
        val ns25 = ExposureMath.shutterAngleToExposureNs(90.0, 25.0)
        assertEquals(10_000_000L, ns25)
        assertEquals("1/100", ExposureMath.formatShutterSpeed(ns25))

        // 360 deg at 60 fps = 1/60 s = 16,666,667 ns
        val ns60 = ExposureMath.shutterAngleToExposureNs(360.0, 60.0)
        assertEquals(16_666_667L, ns60)
    }

    @Test
    fun shutterAngle_clampsToSensorLimits() {
        val clampedLow = ExposureMath.shutterAngleToExposureNs(
            angleDeg = 11.25,
            fps = 120.0,
            minExposureNs = 1_000_000L,
            maxExposureNs = 500_000_000L
        )
        assertEquals(1_000_000L, clampedLow)

        // Round-trip angle recovery
        val recovered = ExposureMath.exposureNsToShutterAngle(20_833_333L, 24.0)
        assertEquals(180.0, recovered, 0.05)
        assertEquals("180°", ExposureMath.formatShutterAngle(180.0))
        assertEquals("172.8°", ExposureMath.formatShutterAngle(172.8))
    }

    @Test
    fun isoSteps_followSensorRange() {
        val steps = ExposureMath.generateIsoSteps(100, 3200)
        assertEquals(100, steps.first())
        assertEquals(3200, steps.last())
        assertTrue(steps.contains(160))
        assertTrue(steps.contains(400))
        assertTrue(steps.contains(800))
        assertTrue(!steps.contains(64))
        assertTrue(!steps.contains(6400))

        // Non-standard min/max bounds still preserved
        val weirdSteps = ExposureMath.generateIsoSteps(55, 1900)
        assertEquals(55, weirdSteps.first())
        assertEquals(1900, weirdSteps.last())
        assertEquals(800, ExposureMath.clampIso(790, 55, 1900))
    }

    @Test
    fun kelvinAndTint_chromaticityAndGainsBehavePhysically() {
        val (x3200, y3200) = ExposureMath.kelvinAndTintToXy(3200, 0f)
        val (x5600, y5600) = ExposureMath.kelvinAndTintToXy(5600, 0f)
        val (x7500, y7500) = ExposureMath.kelvinAndTintToXy(7500, 0f)

        // Planckian locus: higher Kelvin -> smaller CIE x
        assertTrue(x3200 > x5600 && x5600 > x7500)
        // Standard 5600K Planckian ~ (0.330, 0.339)
        assertEquals(0.330, x5600, 0.01)
        assertEquals(0.339, y5600, 0.015)

        // Gains: warm light requires less red gain, more blue gain
        val gWarm = ExposureMath.xyToRgbGains(x3200, y3200)
        val gCool = ExposureMath.xyToRgbGains(x7500, y7500)
        assertTrue(gWarm[2] > gWarm[0])
        assertTrue(gCool[0] > gCool[2])

        // Following Adobe DNG SDK convention: positive tint (+50) targets magenta shift
        // (increases R & B gains vs green), negative tint (-50) targets green shift.
        val (xG, yG) = ExposureMath.kelvinAndTintToXy(5600, -50f)
        val (xM, yM) = ExposureMath.kelvinAndTintToXy(5600, +50f)
        val gGreenTint = ExposureMath.xyToRgbGains(xG, yG)
        val gMagentaTint = ExposureMath.xyToRgbGains(xM, yM)
        assertTrue(gMagentaTint[0] > gGreenTint[0] && gMagentaTint[2] > gGreenTint[2])
    }

    @Test
    fun storageEstimateAndTimecode_matchExpectations() {
        // 4032x3024 @ 12-bit, 24fps uncompressed ~ 439 MB/s
        val bps = ExposureMath.estimateBytesPerSecond(4032, 3024, 12, 24.0, 1.0)
        val expectedPerFrame = 4032.0 * 3024.0 * 1.5
        assertEquals(expectedPerFrame * 24.0, bps, 1024.0)

        assertEquals("00:00:00:00", ExposureMath.formatTimecode(0, 24.0))
        assertEquals("00:00:01:00", ExposureMath.formatTimecode(24, 24.0))
        assertEquals("01:02:03:12", ExposureMath.formatTimecode(3723L * 24L + 12L, 24.0))

        // Time-of-day offset + midnight rollover at 24fps
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            set(2026, java.util.Calendar.DECEMBER, 12, 23, 59, 59)
            set(java.util.Calendar.MILLISECOND, 500)
        }
        val todStart = ExposureMath.timeOfDayStartFrames(cal.timeInMillis, 24.0, java.util.TimeZone.getTimeZone("UTC"))
        assertEquals("23:59:59:12", ExposureMath.formatTimecode(0L, 24.0, todStart))
        assertEquals("00:00:00:00", ExposureMath.formatTimecode(12L, 24.0, todStart))
    }

    @Test
    fun cameraSpaceWhiteBalance_usesSensorColorMatrices() {
        // Planckian 6504K tint=0 gives [0.689, 1.0, 0.843]; tint=-9 matches CIE Daylight D65 [0.65, 1.0, 0.80]
        val planck6504 = ExposureMath.kelvinAndTintToCameraAsShotNeutral(6504, 0f, ExposureMath.FAKE_CAMERA_COLOR_MATRICES)
        assertEquals(0.6897f, planck6504[0], 0.01f)
        assertEquals(1.000f, planck6504[1], 0.001f)
        assertEquals(0.8432f, planck6504[2], 0.01f)

        val d65Neutral = ExposureMath.kelvinAndTintToCameraAsShotNeutral(6504, +9f, ExposureMath.FAKE_CAMERA_COLOR_MATRICES)
        assertEquals(0.65f, d65Neutral[0], 0.015f)
        assertEquals(1.00f, d65Neutral[1], 0.001f)
        assertEquals(0.80f, d65Neutral[2], 0.015f)

        val warmNeutral = ExposureMath.kelvinAndTintToCameraAsShotNeutral(3200, -10f, ExposureMath.FAKE_CAMERA_COLOR_MATRICES)
        assertTrue(warmNeutral[0] > 1.0f && warmNeutral[2] < 0.45f)
        val warmGains = ExposureMath.asShotNeutralToRgbGains(warmNeutral)
        assertTrue(warmGains[0] < 1.0f && warmGains[2] > 2.0f)
    }

    @Test
    fun realDeviceLe2101Matrices_kelvinRoundTripSmoothnessAndDirection() {
        // Real static matrices dumped from OnePlus 9R (LE2101) Camera 0
        val le2101Cam0 = com.erebus.raw.capability.ColorMatricesReport(
            illuminant1 = 21, // D65
            illuminant2 = 17, // Standard A
            colorTransform1 = listOf(
                131f / 128f, -42f / 128f, -16f / 128f,
                -42f / 128f, 156f / 128f, 11f / 128f,
                -4f / 128f, 31f / 128f, 51f / 128f
            ),
            colorTransform2 = listOf(
                204f / 128f, -105f / 128f, -10f / 128f,
                -56f / 128f, 176f / 128f, 38f / 128f,
                -2f / 128f, 15f / 128f, 91f / 128f
            ),
            calibrationTransform1 = listOf(
                76f / 128f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 72f / 128f
            ),
            calibrationTransform2 = listOf(
                76f / 128f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 72f / 128f
            ),
            forwardMatrix1 = listOf(
                73f / 128f, 36f / 128f, 14f / 128f,
                21f / 128f, 118f / 128f, -11f / 128f,
                -5f / 128f, -50f / 128f, 161f / 128f
            ),
            forwardMatrix2 = listOf(
                73f / 128f, 36f / 128f, 14f / 128f,
                21f / 128f, 118f / 128f, -11f / 128f,
                -5f / 128f, -50f / 128f, 161f / 128f
            )
        )

        var prevGainR = -1f
        var prevGainB = Float.MAX_VALUE
        for (k in 2500..10000 step 250) {
            val neutral = ExposureMath.kelvinAndTintToCameraAsShotNeutral(k, 0f, le2101Cam0)
            val gains = ExposureMath.asShotNeutralToRgbGains(neutral)
            val (backK, backTint) = ExposureMath.cameraNeutralToKelvinAndTint(neutral, le2101Cam0)
            val errPct = abs(backK - k).toDouble() / k.toDouble() * 100.0
            assertTrue("Round-trip error at ${k}K too high: $backK ($errPct%)", errPct < 1.0)
            assertTrue("Tint drift at ${k}K: $backTint", abs(backTint) < 0.75f)

            // Smooth monotonic gain progression without jumps
            if (prevGainR > 0f) {
                val stepRatioR = gains[0] / prevGainR
                val stepRatioB = prevGainB / gains[2]
                assertTrue("Non-monotonic R at ${k}K", gains[0] > prevGainR)
                assertTrue("Non-monotonic B at ${k}K", gains[2] < prevGainB)
                assertTrue("Jump in R at ${k}K: $stepRatioR", stepRatioR < 1.15f)
                assertTrue("Jump in B at ${k}K: $stepRatioB", stepRatioB < 1.15f)
            }
            prevGainR = gains[0]
            prevGainB = gains[2]
        }

        // Direction check: 3200K must give higher Blue gain & lower Red gain than 5600K
        val g3200 = ExposureMath.asShotNeutralToRgbGains(ExposureMath.kelvinAndTintToCameraAsShotNeutral(3200, 0f, le2101Cam0))
        val g5600 = ExposureMath.asShotNeutralToRgbGains(ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, 0f, le2101Cam0))
        assertTrue("3200K should boost blue more than 5600K", g3200[2] > g5600[2])
        assertTrue("3200K should boost red less than 5600K", g3200[0] < g5600[0])

        // 5600K daylight neutral on LE2101 matches real sensor characteristics (~[0.552, 1.0, 0.616])
        val n5600 = ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, 0f, le2101Cam0)
        assertEquals(0.552f, n5600[0], 0.015f)
        assertEquals(1.000f, n5600[1], 0.001f)
        assertEquals(0.616f, n5600[2], 0.015f)

        // Tint -50..+50 round-trip
        val nTintNeg = ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, -50f, le2101Cam0)
        val nTintPos = ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, +50f, le2101Cam0)
        val (kNeg, tNeg) = ExposureMath.cameraNeutralToKelvinAndTint(nTintNeg, le2101Cam0)
        val (kPos, tPos) = ExposureMath.cameraNeutralToKelvinAndTint(nTintPos, le2101Cam0)
        assertEquals(5600.0, kNeg.toDouble(), 56.0)
        assertEquals(5600.0, kPos.toDouble(), 56.0)
        assertEquals(-50.0, tNeg.toDouble(), 1.5)
        assertEquals(50.0, tPos.toDouble(), 1.5)
    }
}
