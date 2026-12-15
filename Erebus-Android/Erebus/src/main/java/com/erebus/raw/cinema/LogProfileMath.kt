/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Whitepaper-accurate OETF/EOTF transfer curves and matching 3x3 CIE 1931 gamut conversion
 * matrices (from Linear Rec.709 D65 into target Log gamut and inverse for "Monitor as Rec.709").
 *
 * Vendor trademarks are referenced purely as plain-text compatibility targets ("-compatible").
 */
object LogProfileMath {

    private val MAT_IDENTITY = floatArrayOf(
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    )

    // Blackmagic Wide Gamut Gen 4/5 (D65)
    private val MAT_REC709_TO_BMD_WG5 = floatArrayOf(
        0.65502640f, 0.26857251f, 0.07640109f,
        0.04889178f, 0.79208533f, 0.15902289f,
        0.03556349f, 0.16245504f, 0.80198146f
    )
    private val MAT_BMD_WG5_TO_REC709 = floatArrayOf(
        1.56812937f, -0.52230803f, -0.04582134f,
        -0.08634410f, 1.34476945f, -0.25842534f,
        -0.05204749f, -0.24924451f, 1.30129200f
    )

    // ARRI Wide Gamut 3 (D65)
    private val MAT_REC709_TO_AWG3 = floatArrayOf(
        0.63132102f, 0.27080073f, 0.09787825f,
        0.03681993f, 0.79303697f, 0.17014310f,
        0.01736973f, 0.14878918f, 0.83384108f
    )
    private val MAT_AWG3_TO_REC709 = floatArrayOf(
        1.61752344f, -0.53728662f, -0.08023681f,
        -0.07057274f, 1.33461306f, -0.26404032f,
        -0.02110173f, -0.22695388f, 1.24805560f
    )

    // Sony S-Gamut3.Cine (D65)
    private val MAT_REC709_TO_SGAMUT3_CINE = floatArrayOf(
        0.64567948f, 0.25911455f, 0.09520598f,
        0.08752999f, 0.75969956f, 0.15277045f,
        0.03695742f, 0.12928090f, 0.83376168f
    )
    private val MAT_SGAMUT3_CINE_TO_REC709 = floatArrayOf(
        1.62694741f, -0.54013854f, -0.08680887f,
        -0.17851553f, 1.41794093f, -0.23942540f,
        -0.04443612f, -0.19591997f, 1.24035608f
    )

    // Panasonic V-Gamut (D65)
    private val MAT_REC709_TO_VGAMUT = floatArrayOf(
        0.58519615f, 0.32264162f, 0.09216223f,
        0.07858857f, 0.81962711f, 0.10178432f,
        0.02279424f, 0.11421702f, 0.86298874f
    )
    private val MAT_VGAMUT_TO_REC709 = floatArrayOf(
        1.80657588f, -0.69569727f, -0.11087861f,
        -0.17009034f, 1.30595522f, -0.13586487f,
        -0.02520578f, -0.15446833f, 1.17967411f
    )

    // Canon Cinema Gamut (D65)
    private val MAT_REC709_TO_CANON_CINEMA = floatArrayOf(
        0.55615748f, 0.32917461f, 0.11466791f,
        0.08241325f, 0.75746979f, 0.16011696f,
        0.03310447f, 0.22581196f, 0.74108357f
    )
    private val MAT_CANON_CINEMA_TO_REC709 = floatArrayOf(
        1.92386130f, -0.79876066f, -0.12510063f,
        -0.20431085f, 1.49589851f, -0.29158766f,
        -0.02368502f, -0.42012701f, 1.44381203f
    )

    // ITU-R BT.2020 / Fujifilm F-Gamut / Apple Log (D65)
    private val MAT_REC709_TO_BT2020 = floatArrayOf(
        0.62740390f, 0.32928304f, 0.04331307f,
        0.06909729f, 0.91954040f, 0.01136232f,
        0.01639144f, 0.08801331f, 0.89559525f
    )
    private val MAT_BT2020_TO_REC709 = floatArrayOf(
        1.66049100f, -0.58764114f, -0.07284986f,
        -0.12455047f, 1.13289990f, -0.00834942f,
        -0.01815076f, -0.10057890f, 1.11872966f
    )

    // DaVinci Wide Gamut (D65)
    private val MAT_REC709_TO_DAVINCI_WG = floatArrayOf(
        0.56276746f, 0.32351659f, 0.11371596f,
        0.07775464f, 0.74957735f, 0.17266802f,
        0.06466920f, 0.19199869f, 0.74333211f
    )
    private val MAT_DAVINCI_WG_TO_REC709 = floatArrayOf(
        1.89861490f, -0.79217618f, -0.10643872f,
        -0.16894879f, 1.48897575f, -0.32002697f,
        -0.12153916f, -0.31567585f, 1.43721501f
    )

    // ACES AP1 with Bradford chromatic adaptation (D65 -> ACES white 0.32168, 0.33767)
    private val MAT_REC709_TO_ACES_AP1 = floatArrayOf(
        0.61309740f, 0.33952315f, 0.04737945f,
        0.07019372f, 0.91635388f, 0.01345240f,
        0.02061559f, 0.10956977f, 0.86981463f
    )
    private val MAT_ACES_AP1_TO_REC709 = floatArrayOf(
        1.70505099f, -0.62179212f, -0.08325887f,
        -0.13025642f, 1.14080474f, -0.01054832f,
        -0.02400336f, -0.12896898f, 1.15297233f
    )

    fun gamutName(curve: PreviewCurve): String = when (curve) {
        PreviewCurve.REC709 -> "ITU-R BT.709"
        PreviewCurve.LINEAR -> "Linear Rec.709"
        PreviewCurve.BMD_FILM_GEN5 -> "Blackmagic Wide Gamut Gen 4/5-compatible"
        PreviewCurve.ARRI_LOGC3 -> "ARRI Wide Gamut 3-compatible"
        PreviewCurve.SONY_SLOG3 -> "Sony S-Gamut3.Cine-compatible"
        PreviewCurve.PANASONIC_VLOG -> "Panasonic V-Gamut-compatible"
        PreviewCurve.CANON_CLOG3 -> "Canon Cinema Gamut-compatible"
        PreviewCurve.FUJI_FLOG2 -> "Fujifilm F-Gamut (BT.2020)-compatible"
        PreviewCurve.DAVINCI_INTERMEDIATE -> "DaVinci Wide Gamut-compatible"
        PreviewCurve.APPLE_LOG -> "BT.2020 (Apple Log-compatible)"
        PreviewCurve.ACESCCT -> "ACES AP1 (Bradford D65->D60)-compatible"
        PreviewCurve.HLG -> "ITU-R BT.2020 (HLG)"
    }

    fun rec709ToTargetMatrix(curve: PreviewCurve): FloatArray = when (curve) {
        PreviewCurve.REC709, PreviewCurve.LINEAR -> MAT_IDENTITY
        PreviewCurve.BMD_FILM_GEN5 -> MAT_REC709_TO_BMD_WG5
        PreviewCurve.ARRI_LOGC3 -> MAT_REC709_TO_AWG3
        PreviewCurve.SONY_SLOG3 -> MAT_REC709_TO_SGAMUT3_CINE
        PreviewCurve.PANASONIC_VLOG -> MAT_REC709_TO_VGAMUT
        PreviewCurve.CANON_CLOG3 -> MAT_REC709_TO_CANON_CINEMA
        PreviewCurve.FUJI_FLOG2, PreviewCurve.APPLE_LOG, PreviewCurve.HLG -> MAT_REC709_TO_BT2020
        PreviewCurve.DAVINCI_INTERMEDIATE -> MAT_REC709_TO_DAVINCI_WG
        PreviewCurve.ACESCCT -> MAT_REC709_TO_ACES_AP1
    }

    fun targetToRec709Matrix(curve: PreviewCurve): FloatArray = when (curve) {
        PreviewCurve.REC709, PreviewCurve.LINEAR -> MAT_IDENTITY
        PreviewCurve.BMD_FILM_GEN5 -> MAT_BMD_WG5_TO_REC709
        PreviewCurve.ARRI_LOGC3 -> MAT_AWG3_TO_REC709
        PreviewCurve.SONY_SLOG3 -> MAT_SGAMUT3_CINE_TO_REC709
        PreviewCurve.PANASONIC_VLOG -> MAT_VGAMUT_TO_REC709
        PreviewCurve.CANON_CLOG3 -> MAT_CANON_CINEMA_TO_REC709
        PreviewCurve.FUJI_FLOG2, PreviewCurve.APPLE_LOG, PreviewCurve.HLG -> MAT_BT2020_TO_REC709
        PreviewCurve.DAVINCI_INTERMEDIATE -> MAT_DAVINCI_WG_TO_REC709
        PreviewCurve.ACESCCT -> MAT_ACES_AP1_TO_REC709
    }

    fun encodeScalar(curve: PreviewCurve, linearIn: Float): Float {
        val x = if (curve == PreviewCurve.APPLE_LOG) linearIn.toDouble() else max(0.0, linearIn.toDouble())
        val out = when (curve) {
            PreviewCurve.REC709 -> {
                val c = x.coerceIn(0.0, 1.0)
                if (c < 0.018) 4.5 * c else (1.099 * c.pow(0.45) - 0.099).coerceIn(0.0, 1.0)
            }
            PreviewCurve.LINEAR -> x.coerceIn(0.0, 1.0)
            PreviewCurve.BMD_FILM_GEN5 -> {
                val a = 0.08692876065491224
                val b = 0.005494072432257808
                val c = 0.5300133392291939
                val d = 8.283605932402494
                val e = 0.09246575342465753
                if (x < 0.005) d * x + e else a * ln(x + b) + c
            }
            PreviewCurve.ARRI_LOGC3 -> {
                val cut = 0.010591
                if (x <= cut) 5.367655 * x + 0.092809 else 0.247190 * log10(5.555556 * x + 0.052272) + 0.385537
            }
            PreviewCurve.SONY_SLOG3 -> {
                if (x < 0.01125) {
                    (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0
                } else {
                    (420.0 + log10((x + 0.01) / 0.19) * 261.5) / 1023.0
                }
            }
            PreviewCurve.PANASONIC_VLOG -> {
                if (x < 0.01) 5.6 * x + 0.125 else 0.241514 * log10(x + 0.00873) + 0.598206
            }
            PreviewCurve.CANON_CLOG3 -> {
                val t = x / 0.9
                if (t <= 0.014) {
                    1.9754798 * t + 0.12512219
                } else {
                    0.36726845 * log10(14.98325 * t + 1.0) + 0.12240537
                }
            }
            PreviewCurve.FUJI_FLOG2 -> {
                if (x < 0.000889) {
                    8.799461 * x + 0.092864
                } else {
                    0.245281 * log10(5.555556 * x + 0.064829) + 0.384316
                }
            }
            PreviewCurve.DAVINCI_INTERMEDIATE -> {
                if (x <= 0.00262409) {
                    x * 10.44426855
                } else {
                    (log2(x + 0.0075) + 7.0) * 0.07329248
                }
            }
            PreviewCurve.APPLE_LOG -> {
                val r0 = -0.05641088
                val rt = 0.01
                val c = 47.28711236
                when {
                    x < r0 -> 0.0
                    x < rt -> c * (x - r0) * (x - r0)
                    else -> 0.08550479 * log2(x + 0.00964052) + 0.69336945
                }
            }
            PreviewCurve.ACESCCT -> {
                if (x <= 0.0078125) {
                    10.5402377416545 * x + 0.0729055341958355
                } else {
                    (log2(x) + 9.72) / 17.52
                }
            }
            PreviewCurve.HLG -> {
                val c = x.coerceIn(0.0, 1.0)
                if (c <= 1.0 / 12.0) {
                    sqrt(3.0 * c)
                } else {
                    (0.17883277 * ln(12.0 * c - 0.28466892) + 0.55991073).coerceIn(0.0, 1.0)
                }
            }
        }
        return out.coerceIn(0.0, 1.0).toFloat()
    }

    fun decodeScalar(curve: PreviewCurve, encodedIn: Float): Float {
        val y = encodedIn.toDouble().coerceIn(0.0, 1.0)
        val out = when (curve) {
            PreviewCurve.REC709 -> {
                if (y < 0.081) y / 4.5 else ((y + 0.099) / 1.099).pow(1.0 / 0.45)
            }
            PreviewCurve.LINEAR -> y
            PreviewCurve.BMD_FILM_GEN5 -> {
                val a = 0.08692876065491224
                val b = 0.005494072432257808
                val c = 0.5300133392291939
                val d = 8.283605932402494
                val e = 0.09246575342465753
                val cutOut = d * 0.005 + e
                if (y < cutOut) (y - e) / d else exp((y - c) / a) - b
            }
            PreviewCurve.ARRI_LOGC3 -> {
                val cutOut = 5.367655 * 0.010591 + 0.092809
                if (y <= cutOut) (y - 0.092809) / 5.367655 else (10.0.pow((y - 0.385537) / 0.247190) - 0.052272) / 5.555556
            }
            PreviewCurve.SONY_SLOG3 -> {
                val cutOut = 171.2102946929 / 1023.0
                if (y < cutOut) {
                    (y * 1023.0 - 95.0) * 0.01125 / (171.2102946929 - 95.0)
                } else {
                    10.0.pow((y * 1023.0 - 420.0) / 261.5) * 0.19 - 0.01
                }
            }
            PreviewCurve.PANASONIC_VLOG -> {
                val cutOut = 5.6 * 0.01 + 0.125
                if (y < cutOut) (y - 0.125) / 5.6 else 10.0.pow((y - 0.598206) / 0.241514) - 0.00873
            }
            PreviewCurve.CANON_CLOG3 -> {
                val t = if (y <= 0.15277891) {
                    (y - 0.12512219) / 1.9754798
                } else {
                    (10.0.pow((y - 0.12240537) / 0.36726845) - 1.0) / 14.98325
                }
                t * 0.9
            }
            PreviewCurve.FUJI_FLOG2 -> {
                val cutOut = 0.100686685370811
                if (y < cutOut) (y - 0.092864) / 8.799461 else (10.0.pow((y - 0.384316) / 0.245281) - 0.064829) / 5.555556
            }
            PreviewCurve.DAVINCI_INTERMEDIATE -> {
                val cutOut = 0.02740668
                if (y <= cutOut) y / 10.44426855 else 2.0.pow(y / 0.07329248 - 7.0) - 0.0075
            }
            PreviewCurve.APPLE_LOG -> {
                val r0 = -0.05641088
                val c = 47.28711236
                val pt = 0.20813634
                when {
                    y <= 0.0 -> r0
                    y < pt -> r0 + sqrt(y / c)
                    else -> 2.0.pow((y - 0.69336945) / 0.08550479) - 0.00964052
                }
            }
            PreviewCurve.ACESCCT -> {
                val cutOut = 0.155251141552511
                if (y <= cutOut) (y - 0.0729055341958355) / 10.5402377416545 else 2.0.pow(y * 17.52 - 9.72)
            }
            PreviewCurve.HLG -> {
                if (y <= 0.5) (y * y) / 3.0 else (exp((y - 0.55991073) / 0.17883277) + 0.28466892) / 12.0
            }
        }
        return out.toFloat()
    }

    fun mulMat3(mat: FloatArray, rgb: FloatArray): FloatArray = floatArrayOf(
        mat[0] * rgb[0] + mat[1] * rgb[1] + mat[2] * rgb[2],
        mat[3] * rgb[0] + mat[4] * rgb[1] + mat[5] * rgb[2],
        mat[6] * rgb[0] + mat[7] * rgb[1] + mat[8] * rgb[2]
    )

    fun transformLinearRec709ToCurve(curve: PreviewCurve, linearRec709: FloatArray): FloatArray {
        val targetLin = mulMat3(rec709ToTargetMatrix(curve), linearRec709)
        return floatArrayOf(
            encodeScalar(curve, targetLin[0]),
            encodeScalar(curve, targetLin[1]),
            encodeScalar(curve, targetLin[2])
        )
    }

    fun monitorCurveAsRec709(curve: PreviewCurve, encodedRgb: FloatArray): FloatArray {
        if (curve == PreviewCurve.REC709) return encodedRgb.copyOf()
        val targetLin = floatArrayOf(
            decodeScalar(curve, encodedRgb[0]),
            decodeScalar(curve, encodedRgb[1]),
            decodeScalar(curve, encodedRgb[2])
        )
        val rec709Lin = mulMat3(targetToRec709Matrix(curve), targetLin)
        return floatArrayOf(
            encodeScalar(PreviewCurve.REC709, rec709Lin[0]),
            encodeScalar(PreviewCurve.REC709, rec709Lin[1]),
            encodeScalar(PreviewCurve.REC709, rec709Lin[2])
        )
    }

    fun clipLinearInput(curve: PreviewCurve): Float = when (curve) {
        PreviewCurve.REC709, PreviewCurve.LINEAR, PreviewCurve.HLG -> 1.0f
        PreviewCurve.BMD_FILM_GEN5 -> 222.86095f
        PreviewCurve.ARRI_LOGC3 -> 55.07958f
        PreviewCurve.SONY_SLOG3 -> 38.42093f
        PreviewCurve.PANASONIC_VLOG -> 46.08553f
        PreviewCurve.CANON_CLOG3 -> 14.66830f
        PreviewCurve.FUJI_FLOG2 -> 58.25087f
        PreviewCurve.DAVINCI_INTERMEDIATE -> 100.00001f
        PreviewCurve.APPLE_LOG -> 12.00000f
        PreviewCurve.ACESCCT -> 222.86095f
    }
}
