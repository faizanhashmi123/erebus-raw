/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

data class Vec3d(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3d) = Vec3d(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3d) = Vec3d(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3d(x * s, y * s, z * s)
}

/**
 * Pure Kotlin reference mirror of the GLSL ES 3.00 CameraMode.APPLE color pipeline
 * (Stage A LTM, Stage B1 Minimal AgX SDR, Stage B2 BT.2020/BT.2100 HLG HDR, Stage C 6-Zone
 * Memory-Color Sculpting).
 */
object AppleColorPipelineMath {

    // Column-major 3x3 matrices matching GLSL `mat3(col0, col1, col2)`
    val AGX_MAT: DoubleArray = doubleArrayOf(
        0.842479062253094, 0.0423282422610123, 0.0423756549057051,
        0.0784335999999992, 0.878468636469772, 0.0784336,
        0.0792237451477643, 0.0791661274605434, 0.879142973793104
    )

    val AGX_MAT_INV: DoubleArray = doubleArrayOf(
        1.19687900512017, -0.0528968517574562, -0.0529716355144438,
        -0.0980208811401368, 1.15190312990417, -0.0980434501171241,
        -0.0990297440797205, -0.0989611768448433, 1.15107367264116
    )

    val REC709_TO_REC2020: DoubleArray = doubleArrayOf(
        0.6274039, 0.0690973, 0.0163914,
        0.3292830, 0.9195404, 0.0880133,
        0.0433131, 0.0113623, 0.8955953
    )

    val G5_WEIGHTS: DoubleArray = doubleArrayOf(0.06136, 0.24477, 0.38774, 0.24477, 0.06136)

    const val AGX_MIN_EV = -12.47393
    const val AGX_MAX_EV = 4.026069

    const val HLG_A = 0.17883277
    const val HLG_B = 0.28466892
    const val HLG_C = 0.55991073

    fun sanitizeFinite(v: Double, fallback: Double = 0.0): Double =
        if (v.isFinite()) v else fallback

    fun mulMat3ColMajor(m: DoubleArray, v: Vec3d): Vec3d = Vec3d(
        m[0] * v.x + m[3] * v.y + m[6] * v.z,
        m[1] * v.x + m[4] * v.y + m[7] * v.z,
        m[2] * v.x + m[5] * v.y + m[8] * v.z
    )

    fun mulMat3ColMajorMat(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (col in 0..2) {
            for (row in 0..2) {
                out[col * 3 + row] =
                    a[0 * 3 + row] * b[col * 3 + 0] +
                    a[1 * 3 + row] * b[col * 3 + 1] +
                    a[2 * 3 + row] * b[col * 3 + 2]
            }
        }
        return out
    }

    private fun clamp(v: Double, lo: Double, hi: Double): Double =
        min(hi, max(lo, sanitizeFinite(v, lo)))

    private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        val t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun mix(a: Double, b: Double, t: Double): Double = a + (b - a) * t

    private fun mix(a: Vec3d, b: Vec3d, t: Double): Vec3d = Vec3d(
        mix(a.x, b.x, t),
        mix(a.y, b.y, t),
        mix(a.z, b.z, t)
    )

    private fun agxDefaultContrastApproxChannel(x: Double): Double {
        val x2 = x * x
        val x4 = x2 * x2
        val x6 = x4 * x2
        return -17.86 * x6 * x +
            78.01 * x6 -
            126.7 * x4 * x +
            92.06 * x4 -
            28.72 * x2 * x +
            4.361 * x2 -
            0.1718 * x +
            0.002857
    }

    fun applyAgxSdr(linRec709: Vec3d): Vec3d {
        val safe = Vec3d(
            max(sanitizeFinite(linRec709.x), 0.0),
            max(sanitizeFinite(linRec709.y), 0.0),
            max(sanitizeFinite(linRec709.z), 0.0)
        )
        var v = mulMat3ColMajor(AGX_MAT, safe)
        v = Vec3d(
            clamp(log2(max(v.x, 1e-6)), AGX_MIN_EV, AGX_MAX_EV),
            clamp(log2(max(v.y, 1e-6)), AGX_MIN_EV, AGX_MAX_EV),
            clamp(log2(max(v.z, 1e-6)), AGX_MIN_EV, AGX_MAX_EV)
        )
        val span = AGX_MAX_EV - AGX_MIN_EV
        v = Vec3d(
            (v.x - AGX_MIN_EV) / span,
            (v.y - AGX_MIN_EV) / span,
            (v.z - AGX_MIN_EV) / span
        )
        v = Vec3d(
            agxDefaultContrastApproxChannel(v.x),
            agxDefaultContrastApproxChannel(v.y),
            agxDefaultContrastApproxChannel(v.z)
        )
        v = mulMat3ColMajor(AGX_MAT_INV, v)
        return Vec3d(
            clamp(v.x, 0.0, 1.0),
            clamp(v.y, 0.0, 1.0),
            clamp(v.z, 0.0, 1.0)
        )
    }

    fun hlgOetfChannel(E: Double): Double {
        val e = clamp(E, 0.0, 1.0)
        return if (e <= 1.0 / 12.0) {
            sqrt(3.0 * e)
        } else {
            HLG_A * ln(12.0 * e - HLG_B) + HLG_C
        }
    }

    fun applyHlgHdr(linRec709: Vec3d): Vec3d {
        val safe = Vec3d(
            max(sanitizeFinite(linRec709.x), 0.0),
            max(sanitizeFinite(linRec709.y), 0.0),
            max(sanitizeFinite(linRec709.z), 0.0)
        )
        val raw2020 = mulMat3ColMajor(REC709_TO_REC2020, safe)
        val lin2020 = Vec3d(max(raw2020.x, 0.0), max(raw2020.y, 0.0), max(raw2020.z, 0.0))
        val x = lin2020 * 0.265

        fun shoulder(c: Double): Double =
            if (c >= 0.70) 0.70 + 0.30 * tanh(max(c - 0.70, 0.0) / 0.30) else c

        var e = Vec3d(shoulder(x.x), shoulder(x.y), shoulder(x.z))
        val y2020 = e.x * 0.2627 + e.y * 0.6780 + e.z * 0.0593
        val hiDesat = smoothstep(0.55, 0.98, y2020) * 0.65
        e = mix(e, Vec3d(y2020, y2020, y2020), hiDesat)
        return Vec3d(
            clamp(hlgOetfChannel(e.x), 0.0, 1.0),
            clamp(hlgOetfChannel(e.y), 0.0, 1.0),
            clamp(hlgOetfChannel(e.z), 0.0, 1.0)
        )
    }

    fun rgbToHsv(rgb: Vec3d): Vec3d {
        val r = clamp(rgb.x, 0.0, 1.0)
        val g = clamp(rgb.y, 0.0, 1.0)
        val b = clamp(rgb.z, 0.0, 1.0)
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val d = maxC - minC
        val s = if (maxC > 1e-6) d / maxC else 0.0
        var h = 0.0
        if (d > 1e-6) {
            h = when (maxC) {
                r -> 60.0 * (((g - b) / d) % 6.0)
                g -> 60.0 * (((b - r) / d) + 2.0)
                else -> 60.0 * (((r - g) / d) + 4.0)
            }
            if (h < 0.0) h += 360.0
        }
        return Vec3d(h, s, maxC)
    }

    fun hsvToRgb(hsv: Vec3d): Vec3d {
        val h = ((hsv.x % 360.0) + 360.0) % 360.0
        val s = clamp(hsv.y, 0.0, 1.0)
        val v = clamp(hsv.z, 0.0, 1.0)
        val c = v * s
        val x = c * (1.0 - abs(((h / 60.0) % 2.0) - 1.0))
        val m = v - c
        val (r1, g1, b1) = when {
            h < 60.0 -> Triple(c, x, 0.0)
            h < 120.0 -> Triple(x, c, 0.0)
            h < 180.0 -> Triple(0.0, c, x)
            h < 240.0 -> Triple(0.0, x, c)
            h < 300.0 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return Vec3d(
            clamp(r1 + m, 0.0, 1.0),
            clamp(g1 + m, 0.0, 1.0),
            clamp(b1 + m, 0.0, 1.0)
        )
    }

    private fun angDist(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return min(d, 360.0 - d)
    }

    fun hueWeight(h: Double, center: Double, halfWidth: Double): Double {
        val t = clamp(angDist(h, center) / halfWidth, 0.0, 1.0)
        return 0.5 + 0.5 * cos(PI * t)
    }

    fun applyMemoryColorSculpting(
        displayRgb: Vec3d,
        contrast: Double = 1.0,
        satBoost: Double = 1.0,
        warmth: Double = 0.0
    ): Vec3d {
        val safeRgb = Vec3d(
            clamp(displayRgb.x, 0.0, 1.0),
            clamp(displayRgb.y, 0.0, 1.0),
            clamp(displayRgb.z, 0.0, 1.0)
        )
        val hsv = rgbToHsv(safeRgb)
        val H = hsv.x
        val S = hsv.y
        val V = hsv.z

        val chromaGate = smoothstep(0.05, 0.18, S) *
            smoothstep(0.06, 0.18, V) *
            (1.0 - smoothstep(0.88, 0.98, V))

        val wSkin = hueWeight(H, 26.0, 18.0)
        val wFol = hueWeight(H, 95.0, 35.0)
        val wSky = hueWeight(H, 212.0, 32.0)

        val dH = wSkin * 1.5 + wFol * 9.0 + wSky * (-2.0)
        val dS = wSkin * (-0.04 * S) + wFol * (-0.12 * S) + wSky * (0.08 * S * (1.0 - S))
        val dV = wSkin * (0.02 * (1.0 - V)) +
            wFol * (-0.05 * V) +
            wSky * (-0.08 * V * smoothstep(0.40, 0.85, V))

        val hOut = ((H + chromaGate * dH) % 360.0 + 360.0) % 360.0
        val sOut = clamp(S + chromaGate * dS, 0.0, 1.0)
        val vOut = clamp(V + chromaGate * dV, 0.0, 1.0)

        var rgb = hsvToRgb(Vec3d(hOut, sOut, vOut))

        // Preset multipliers
        if (abs(contrast - 1.0) > 1e-6) {
            rgb = Vec3d(
                (rgb.x - 0.5) * contrast + 0.5,
                (rgb.y - 0.5) * contrast + 0.5,
                (rgb.z - 0.5) * contrast + 0.5
            )
        }
        if (abs(satBoost - 1.0) > 1e-6) {
            val luma = rgb.x * 0.2126 + rgb.y * 0.7152 + rgb.z * 0.0722
            rgb = mix(Vec3d(luma, luma, luma), rgb, satBoost)
        }
        if (abs(warmth) > 1e-6) {
            rgb = Vec3d(
                rgb.x * (1.0 + warmth),
                rgb.y,
                rgb.z * (1.0 - warmth)
            )
        }
        return Vec3d(
            clamp(rgb.x, 0.0, 1.0),
            clamp(rgb.y, 0.0, 1.0),
            clamp(rgb.z, 0.0, 1.0)
        )
    }

    /**
     * Full end-to-end reference transform from Linear Rec.709 RGB (with optional +0.5 EV AE
     * highlight compensation) through Stage B and Stage C.
     */
    fun processLinearPixel(
        linRec709: Vec3d,
        hdrHlg: Boolean,
        contrast: Double = 1.0,
        satBoost: Double = 1.0,
        warmth: Double = 0.0
    ): Vec3d {
        val staged = if (hdrHlg) applyHlgHdr(linRec709) else applyAgxSdr(linRec709)
        return applyMemoryColorSculpting(staged, contrast = contrast, satBoost = satBoost, warmth = warmth)
    }
}
