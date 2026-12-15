/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import com.erebus.raw.capability.ColorMatricesReport
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure cinema exposure, shutter angle, EI/ISO, Kelvin/Tint, timecode, and storage rate maths.
 */
object ExposureMath {
    val STANDARD_CINEMA_FPS: List<Double> = listOf(23.976, 24.0, 25.0, 30.0, 50.0, 60.0)
    val STANDARD_SHUTTER_ANGLES: List<Double> = listOf(
        11.25, 22.5, 45.0, 90.0, 144.0, 172.8, 180.0, 216.0, 270.0, 360.0
    )
    private val CINEMA_ISO_LADDER: IntArray = intArrayOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640,
        800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400,
        8000, 10000, 12800, 25600
    )

    val FAKE_CAMERA_COLOR_MATRICES: ColorMatricesReport = ColorMatricesReport(
        illuminant1 = 17, // Standard A
        illuminant2 = 21, // D65
        colorTransform1 = listOf(
            3.3500f * 0.65f, -1.5900f * 0.65f, -0.5100f * 0.65f,
           -0.9500f,          1.8900f,          0.0300f,
            0.0580f * 0.80f, -0.2200f * 0.80f,  1.1200f * 0.80f
        ),
        colorTransform2 = listOf(
            3.2404542f * 0.65f, -1.5371385f * 0.65f, -0.4985314f * 0.65f,
           -0.9692660f,          1.8760108f,          0.0415560f,
            0.0556434f * 0.80f, -0.2040259f * 0.80f,  1.0572252f * 0.80f
        ),
        calibrationTransform1 = listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
        calibrationTransform2 = listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
        forwardMatrix1 = listOf(
            0.4360747f, 0.3850649f, 0.1430804f,
            0.2225045f, 0.7168786f, 0.0606169f,
            0.0139322f, 0.0971045f, 0.7141733f
        ),
        forwardMatrix2 = listOf(
            0.4360747f, 0.3850649f, 0.1430804f,
            0.2225045f, 0.7168786f, 0.0606169f,
            0.0139322f, 0.0971045f, 0.7141733f
        )
    )

    fun exactFpsValue(nominalFps: Double): Double = when {
        abs(nominalFps - 23.976) < 0.01 -> 24000.0 / 1001.0
        abs(nominalFps - 29.97) < 0.01 -> 30000.0 / 1001.0
        abs(nominalFps - 59.94) < 0.01 -> 60000.0 / 1001.0
        else -> nominalFps
    }

    fun shutterAngleToExposureNs(
        angleDeg: Double,
        fps: Double,
        minExposureNs: Long = 1_000L,
        maxExposureNs: Long = 1_000_000_000L
    ): Long {
        val safeFps = exactFpsValue(fps.coerceAtLeast(1.0))
        val clampedAngle = angleDeg.coerceIn(1.0, 360.0)
        val safeMinExp = minExposureNs.coerceAtLeast(1L)
        val safeMaxExp = maxExposureNs.coerceAtLeast(safeMinExp)
        val maxFrameDurationNs = (1_000_000_000.0 / safeFps).roundToLong().coerceAtLeast(safeMinExp)
        val rawNs = ((clampedAngle / 360.0) * (1_000_000_000.0 / safeFps)).roundToLong()
        val effectiveMax = minOf(safeMaxExp, maxFrameDurationNs).coerceAtLeast(safeMinExp)
        return rawNs.coerceIn(safeMinExp, effectiveMax)
    }

    fun exposureNsToShutterAngle(exposureNs: Long, fps: Double): Double {
        val safeFps = exactFpsValue(fps.coerceAtLeast(1.0))
        val angle = (exposureNs.toDouble() / 1_000_000_000.0) * safeFps * 360.0
        return angle.coerceIn(0.1, 360.0)
    }

    fun formatShutterAngle(angleDeg: Double): String {
        val roundedHalf = (angleDeg * 10.0).roundToInt() / 10.0
        return if (abs(roundedHalf - roundedHalf.toInt()) < 0.05) {
            String.format(Locale.US, "%d°", roundedHalf.toInt())
        } else {
            String.format(Locale.US, "%.1f°", roundedHalf)
        }
    }

    fun formatShutterSpeed(exposureNs: Long): String {
        if (exposureNs <= 0L) return "AUTO"
        val sec = exposureNs.toDouble() / 1_000_000_000.0
        if (sec >= 0.5) {
            return String.format(Locale.US, "%.2fs", sec)
        }
        val reciprocal = (1.0 / sec).roundToInt().coerceAtLeast(1)
        return "1/$reciprocal"
    }

    fun generateIsoSteps(isoMin: Int, isoMax: Int): List<Int> {
        val lo = isoMin.coerceAtLeast(1)
        val hi = isoMax.coerceAtLeast(lo)
        val steps = CINEMA_ISO_LADDER.filter { it in lo..hi }.toMutableList()
        if (!steps.contains(lo)) steps.add(0, lo)
        if (!steps.contains(hi)) steps.add(hi)
        return steps.distinct().sorted()
    }

    fun clampIso(desiredIso: Int, isoMin: Int, isoMax: Int): Int {
        val lo = isoMin.coerceAtLeast(1)
        val hi = isoMax.coerceAtLeast(lo)
        val steps = generateIsoSteps(lo, hi)
        if (steps.isEmpty()) return desiredIso.coerceIn(lo, hi)
        return steps.minByOrNull { abs(it - desiredIso) } ?: desiredIso.coerceIn(lo, hi)
    }

    private val TEMP_TABLE: Array<DoubleArray> = arrayOf(
        doubleArrayOf(  0.0, 0.18006, 0.26352,  -0.24341),
        doubleArrayOf( 10.0, 0.18066, 0.26589,  -0.25479),
        doubleArrayOf( 20.0, 0.18133, 0.26846,  -0.26876),
        doubleArrayOf( 30.0, 0.18208, 0.27119,  -0.28539),
        doubleArrayOf( 40.0, 0.18293, 0.27407,  -0.30470),
        doubleArrayOf( 50.0, 0.18388, 0.27709,  -0.32675),
        doubleArrayOf( 60.0, 0.18494, 0.28021,  -0.35156),
        doubleArrayOf( 70.0, 0.18611, 0.28342,  -0.37915),
        doubleArrayOf( 80.0, 0.18740, 0.28668,  -0.40955),
        doubleArrayOf( 90.0, 0.18880, 0.28997,  -0.44278),
        doubleArrayOf(100.0, 0.19032, 0.29326,  -0.47888),
        doubleArrayOf(125.0, 0.19462, 0.30141,  -0.58204),
        doubleArrayOf(150.0, 0.19962, 0.30921,  -0.70471),
        doubleArrayOf(175.0, 0.20525, 0.31647,  -0.84901),
        doubleArrayOf(200.0, 0.21142, 0.32312,  -1.0182),
        doubleArrayOf(225.0, 0.21807, 0.32909,  -1.2168),
        doubleArrayOf(250.0, 0.22511, 0.33439,  -1.4512),
        doubleArrayOf(275.0, 0.23247, 0.33904,  -1.7298),
        doubleArrayOf(300.0, 0.24010, 0.34308,  -2.0637),
        doubleArrayOf(325.0, 0.24702, 0.34655,  -2.4681),
        doubleArrayOf(350.0, 0.25591, 0.34951,  -2.9641),
        doubleArrayOf(375.0, 0.26400, 0.35200,  -3.5814),
        doubleArrayOf(400.0, 0.27218, 0.35407,  -4.3633),
        doubleArrayOf(425.0, 0.28039, 0.35577,  -5.3762),
        doubleArrayOf(450.0, 0.28863, 0.35714,  -6.7262),
        doubleArrayOf(475.0, 0.29685, 0.35823,  -8.5955),
        doubleArrayOf(500.0, 0.30505, 0.35907, -11.324),
        doubleArrayOf(525.0, 0.31320, 0.35968, -15.628),
        doubleArrayOf(550.0, 0.32129, 0.36011, -23.325),
        doubleArrayOf(575.0, 0.32931, 0.36038, -40.770),
        doubleArrayOf(600.0, 0.33724, 0.36051, -116.45)
    )

    /**
     * Converts correlated color temperature (Kelvin) and tint (-50..+50)
     * into CIE 1931 (x, y) chromaticity coordinates using the Adobe DNG SDK / Wyszecki & Stiles
     * CIE 1960 uv isotherm table (identical to C++ motioncam::Temperature).
     */
    fun kelvinAndTintToXy(kelvin: Int, tint: Float): Pair<Double, Double> {
        val r = 1.0e6 / kelvin.coerceIn(1667, 25000).toDouble()
        val offset = tint.coerceIn(-50f, 50f).toDouble() / -3000.0
        for (index in 0..29) {
            if (r < TEMP_TABLE[index + 1][0] || index == 29) {
                val f = (TEMP_TABLE[index + 1][0] - r) / (TEMP_TABLE[index + 1][0] - TEMP_TABLE[index][0])
                var u = TEMP_TABLE[index][1] * f + TEMP_TABLE[index + 1][1] * (1.0 - f)
                var v = TEMP_TABLE[index][2] * f + TEMP_TABLE[index + 1][2] * (1.0 - f)

                val vv1 = TEMP_TABLE[index][3]
                val vv2 = TEMP_TABLE[index + 1][3]
                val len1 = kotlin.math.hypot(1.0, vv1)
                val len2 = kotlin.math.hypot(1.0, vv2)
                var uu3 = (1.0 / len1) * f + (1.0 / len2) * (1.0 - f)
                var vv3 = (vv1 / len1) * f + (vv2 / len2) * (1.0 - f)
                val len3 = kotlin.math.hypot(uu3, vv3)
                uu3 /= len3
                vv3 /= len3

                u += uu3 * offset
                v += vv3 * offset

                val denom = (u - 4.0 * v + 2.0).coerceAtLeast(1e-6)
                val xOut = (1.5 * u / denom).coerceIn(0.15, 0.70)
                val yOut = (v / denom).coerceIn(0.15, 0.70)
                return xOut to yOut
            }
        }
        return 0.3457 to 0.3585
    }

    /**
     * Exact inverse of [kelvinAndTintToXy] using the Wyszecki & Stiles CIE 1960 uv table
     * (identical to C++ motioncam::Temperature(XYCoord)).
     */
    fun xyToKelvinAndTint(x: Double, y: Double): Pair<Int, Float> {
        val denom = (1.5 - x + 6.0 * y).coerceAtLeast(1e-6)
        val u = 2.0 * x / denom
        val v = 3.0 * y / denom
        var lastDt = 0.0
        var lastDu = 0.0
        var lastDv = 0.0
        for (index in 1..30) {
            var du = 1.0
            var dv = TEMP_TABLE[index][3]
            val len = kotlin.math.hypot(du, dv)
            du /= len
            dv /= len
            val uu = u - TEMP_TABLE[index][1]
            val vv = v - TEMP_TABLE[index][2]
            var dt = -uu * dv + vv * du
            if (dt <= 0.0 || index == 30) {
                if (dt > 0.0) dt = 0.0
                dt = -dt
                val f = if (index == 1) 0.0 else dt / (lastDt + dt).coerceAtLeast(1e-12)
                val temp = 1.0e6 / (TEMP_TABLE[index - 1][0] * f + TEMP_TABLE[index][0] * (1.0 - f))
                val duu = u - (TEMP_TABLE[index - 1][1] * f + TEMP_TABLE[index][1] * (1.0 - f))
                val dvv = v - (TEMP_TABLE[index - 1][2] * f + TEMP_TABLE[index][2] * (1.0 - f))
                var idu = du * (1.0 - f) + lastDu * f
                var idv = dv * (1.0 - f) + lastDv * f
                val ilen = kotlin.math.hypot(idu, idv).coerceAtLeast(1e-9)
                idu /= ilen
                idv /= ilen
                val tint = ((duu * idu + dvv * idv) * -3000.0).toFloat().coerceIn(-50f, 50f)
                return temp.roundToInt().coerceIn(1800, 15000) to tint
            }
            lastDt = dt
            lastDu = du
            lastDv = dv
        }
        return 5600 to 0f
    }

    /**
     * Converts CIE 1931 (x, y) chromaticity to linear sRGB-normalized reciprocal channel gains (R, G, B)
     * normalized so Green gain == 1.0f (useful for Camera2 RggbChannelVector / white balance preview).
     */
    fun xyToRgbGains(x: Double, y: Double): FloatArray {
        val safeY = y.coerceAtLeast(1e-5)
        val X = x / safeY
        val Y = 1.0
        val Z = (1.0 - x - safeY) / safeY

        // XYZ D65 -> linear sRGB
        val r = (3.2404542 * X - 1.5371385 * Y - 0.4985314 * Z).coerceAtLeast(1e-4)
        val g = (-0.9692660 * X + 1.8760108 * Y + 0.0415560 * Z).coerceAtLeast(1e-4)
        val b = (0.0556434 * X - 0.2040259 * Y + 1.0572252 * Z).coerceAtLeast(1e-4)

        val gainR = (g / r).toFloat()
        val gainG = 1.0f
        val gainB = (g / b).toFloat()
        return floatArrayOf(gainR, gainG, gainB)
    }

    /**
     * Converts correlated color temperature (Kelvin) and tint into DNG-style AsShotNeutral
     * chromaticity multipliers (inverse of channel gains, green normalized to 1.0).
     */
    fun kelvinAndTintToAsShotNeutral(kelvin: Int, tint: Float): FloatArray {
        val xy = kelvinAndTintToXy(kelvin, tint)
        val gains = xyToRgbGains(xy.first, xy.second)
        return floatArrayOf(
            (1.0f / gains[0].coerceAtLeast(1e-4f)),
            1.0f,
            (1.0f / gains[2].coerceAtLeast(1e-4f))
        )
    }

    fun illuminantCodeToKelvin(code: Int, fallbackKelvin: Double): Double = when (code) {
        1 -> 5500.0   // DAYLIGHT
        2 -> 4200.0   // FLUORESCENT
        3, 17, 24 -> 2856.0 // TUNGSTEN / STANDARD_A / ISO_STUDIO_TUNGSTEN
        14 -> 5000.0  // DAY_WHITE_FLUORESCENT
        15 -> 4150.0  // COOL_WHITE_FLUORESCENT
        16 -> 3450.0  // WHITE_FLUORESCENT
        18 -> 4874.0  // STANDARD_B
        19 -> 6774.0  // STANDARD_C
        20 -> 5503.0  // D55
        21 -> 6504.0  // D65
        22 -> 7504.0  // D75
        23 -> 5003.0  // D50
        else -> fallbackKelvin
    }

    /**
     * Converts (kelvin, tint) into sensor-space AsShotNeutral [R_cam, 1.0, B_cam] using DNG mired
     * interpolation over the sensor's ColorMatrix1/2 (Camera neutral = ColorMatrix x XYZ white,
     * normalised so green = 1).
     */
    fun kelvinAndTintToCameraAsShotNeutral(
        kelvin: Int,
        tint: Float,
        colorMatrices: ColorMatricesReport?
    ): FloatArray {
        if (colorMatrices == null ||
            (colorMatrices.colorTransform1.size != 9 && colorMatrices.colorTransform2.size != 9)
        ) {
            return kelvinAndTintToAsShotNeutral(kelvin, tint)
        }
        val (cm1, cm2, t1, t2) = orderedColorMatrices(colorMatrices)

        val clampedK = kelvin.coerceIn(1800, 15000).toDouble()
        val g = miredWeight(clampedK, t1, t2)

        val xy = kelvinAndTintToXy(kelvin, tint.coerceIn(-50f, 50f))
        val ySafe = xy.second.coerceAtLeast(1e-5)
        val xyzX = (xy.first / ySafe).toFloat()
        val xyzY = 1.0f
        val xyzZ = ((1.0 - xy.first - ySafe) / ySafe).toFloat()

        val camWhite = FloatArray(3)
        for (r in 0 until 3) {
            val m0 = (g * cm1[r * 3 + 0] + (1.0 - g) * cm2[r * 3 + 0]).toFloat()
            val m1 = (g * cm1[r * 3 + 1] + (1.0 - g) * cm2[r * 3 + 1]).toFloat()
            val m2 = (g * cm1[r * 3 + 2] + (1.0 - g) * cm2[r * 3 + 2]).toFloat()
            camWhite[r] = (m0 * xyzX + m1 * xyzY + m2 * xyzZ).coerceAtLeast(1e-4f)
        }
        val invG = 1.0f / camWhite[1].coerceAtLeast(1e-4f)
        return floatArrayOf(
            (camWhite[0] * invG).coerceAtLeast(0.05f),
            1.0f,
            (camWhite[2] * invG).coerceAtLeast(0.05f)
        )
    }

    /**
     * Inverts sensor-space AsShotNeutral [R_cam, G_cam, B_cam] back to (Kelvin, Tint)
     * via iterative mired-interpolated DNG ColorMatrix inversion.
     */
    fun cameraNeutralToKelvinAndTint(
        asShot: FloatArray,
        colorMatrices: ColorMatricesReport?
    ): Pair<Int, Float> {
        val neutralR = asShot.getOrNull(0)?.coerceAtLeast(1e-4f) ?: 1f
        val neutralG = asShot.getOrNull(1)?.coerceAtLeast(1e-4f) ?: 1f
        val neutralB = asShot.getOrNull(2)?.coerceAtLeast(1e-4f) ?: 1f
        if (colorMatrices == null ||
            (colorMatrices.colorTransform1.size != 9 && colorMatrices.colorTransform2.size != 9)
        ) {
            // Linear sRGB inverse when no sensor ColorMatrix is available
            val invR = 0.4124564 * neutralR + 0.3575761 * neutralG + 0.1804375 * neutralB
            val invG = 0.2126729 * neutralR + 0.7151522 * neutralG + 0.0721750 * neutralB
            val invB = 0.0193339 * neutralR + 0.1191920 * neutralG + 0.9503041 * neutralB
            val s = (invR + invG + invB).coerceAtLeast(1e-5)
            return xyToKelvinAndTint(invR / s, invG / s)
        }

        val (cm1, cm2, t1, t2) = orderedColorMatrices(colorMatrices)
        var lastX = 0.3457
        var lastY = 0.3585
        for (iter in 0 until 30) {
            val (estK, _) = xyToKelvinAndTint(lastX, lastY)
            val g = miredWeight(estK.toDouble(), t1, t2)
            val cm = DoubleArray(9) { i -> g * cm1[i] + (1.0 - g) * cm2[i] }
            val invCm = invert3x3Double(cm) ?: break
            val X = invCm[0] * neutralR + invCm[1] * neutralG + invCm[2] * neutralB
            val Y = invCm[3] * neutralR + invCm[4] * neutralG + invCm[5] * neutralB
            val Z = invCm[6] * neutralR + invCm[7] * neutralG + invCm[8] * neutralB
            val sum = (X + Y + Z).coerceAtLeast(1e-6)
            val nx = (X / sum).coerceIn(0.15, 0.70)
            val ny = (Y / sum).coerceIn(0.15, 0.70)
            val diff = abs(nx - lastX) + abs(ny - lastY)
            lastX = nx
            lastY = ny
            if (diff < 1e-7) break
        }
        return xyToKelvinAndTint(lastX, lastY)
    }

    private data class OrderedCm(
        val cm1: FloatArray,
        val cm2: FloatArray,
        val t1: Double,
        val t2: Double
    )

    private fun orderedColorMatrices(colorMatrices: ColorMatricesReport): OrderedCm {
        val raw1 = (if (colorMatrices.colorTransform1.size == 9) colorMatrices.colorTransform1 else colorMatrices.colorTransform2).toFloatArray()
        val raw2 = (if (colorMatrices.colorTransform2.size == 9) colorMatrices.colorTransform2 else colorMatrices.colorTransform1).toFloatArray()
        val t1 = illuminantCodeToKelvin(colorMatrices.illuminant1, 2856.0)
        val t2 = illuminantCodeToKelvin(colorMatrices.illuminant2, 6504.0)
        return if (t1 <= t2) OrderedCm(raw1, raw2, t1, t2) else OrderedCm(raw2, raw1, t2, t1)
    }

    private fun miredWeight(kelvin: Double, t1: Double, t2: Double): Double = when {
        kelvin <= t1 -> 1.0
        kelvin >= t2 || abs(t2 - t1) < 1.0 -> 0.0
        else -> ((1.0 / kelvin - 1.0 / t2) / (1.0 / t1 - 1.0 / t2)).coerceIn(0.0, 1.0)
    }

    private fun invert3x3Double(m: DoubleArray): DoubleArray? {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]
        val a10 = m[3]; val a11 = m[4]; val a12 = m[5]
        val a20 = m[6]; val a21 = m[7]; val a22 = m[8]
        val c00 = a11 * a22 - a12 * a21
        val c01 = a12 * a20 - a10 * a22
        val c02 = a10 * a21 - a11 * a20
        val det = a00 * c00 + a01 * c01 + a02 * c02
        if (abs(det) < 1e-10) return null
        val inv = 1.0 / det
        return doubleArrayOf(
            c00 * inv, (a02 * a21 - a01 * a22) * inv, (a01 * a12 - a02 * a11) * inv,
            c01 * inv, (a00 * a22 - a02 * a20) * inv, (a02 * a10 - a00 * a12) * inv,
            c02 * inv, (a01 * a20 - a00 * a21) * inv, (a00 * a11 - a01 * a10) * inv
        )
    }

    fun asShotNeutralToRgbGains(asShot: FloatArray): FloatArray {
        val r = asShot.getOrNull(0)?.coerceAtLeast(1e-4f) ?: 1.0f
        val g = asShot.getOrNull(1)?.coerceAtLeast(1e-4f) ?: 1.0f
        val b = asShot.getOrNull(2)?.coerceAtLeast(1e-4f) ?: 1.0f
        return floatArrayOf(g / r, 1.0f, g / b)
    }

    private fun mul3x3(a: List<Float>, b: List<Float>): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    fun estimateBytesPerSecond(
        width: Int,
        height: Int,
        bitsPerPixel: Int,
        fps: Double,
        compressionFactor: Double = 1.0
    ): Double {
        if (width <= 0 || height <= 0 || fps <= 0.0 || bitsPerPixel <= 0) return 0.0
        val rawFrameBytes = width.toDouble() * height.toDouble() * (bitsPerPixel.toDouble() / 8.0)
        return rawFrameBytes * exactFpsValue(fps) * compressionFactor.coerceIn(0.25, 2.0)
    }

    fun timeOfDayStartFrames(
        epochMs: Long,
        fps: Double,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val nominalFps = exactFpsValue(fps).roundToInt().coerceAtLeast(1)
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        val hh = cal.get(Calendar.HOUR_OF_DAY)
        val mm = cal.get(Calendar.MINUTE)
        val ss = cal.get(Calendar.SECOND)
        val ms = cal.get(Calendar.MILLISECOND)
        val ff = ((ms * nominalFps) / 1000).coerceIn(0, nominalFps - 1)
        return ((hh.toLong() * 3600L + mm.toLong() * 60L + ss.toLong()) * nominalFps.toLong()) + ff.toLong()
    }

    fun formatTimecode(totalFrames: Long, fps: Double, startOffsetFrames: Long = 0L): String {
        val nominalFps = exactFpsValue(fps).roundToInt().coerceAtLeast(1)
        val dayFrames = 24L * 3600L * nominalFps.toLong()
        val combined = (startOffsetFrames.coerceAtLeast(0L) + totalFrames.coerceAtLeast(0L)) % dayFrames
        val ff = combined % nominalFps
        val totalSec = combined / nominalFps
        val ss = totalSec % 60
        val mm = (totalSec / 60) % 60
        val hh = (totalSec / 3600) % 24
        return String.format(Locale.US, "%02d:%02d:%02d:%02d", hh, mm, ss, ff)
    }
}
