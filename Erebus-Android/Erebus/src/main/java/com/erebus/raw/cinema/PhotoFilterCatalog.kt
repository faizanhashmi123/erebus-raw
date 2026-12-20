/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.content.res.AssetManager
import com.erebus.raw.monitoring.CubeLut3D
import com.erebus.raw.monitoring.CubeLutParser
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Film simulation 3D LUT pack bundled strictly for RAW PHOTO mode.
 * Each entry declares its exact expected working input space, gamut conversion matrix,
 * and whether the LUT outputs display Rec.709 directly or stays in working log space.
 */
data class PhotoFilterSpec(
    val id: String,
    val shortName: String,
    val displayName: String,
    val seriesLabel: String,
    val assetPath: String,
    val inputCurve: PreviewCurve,
    val outputIsWorkingSpace: Boolean,
    val useFGamutC: Boolean,
    val accentHex: Int
)

object PhotoFilterCatalog {
    const val DEFAULT_FILTER_ID = "dwg_master"

    // Exact CIE 1931 Linear Rec.709 (D65) -> Fujifilm F-Gamut C (D65) 3x3 conversion matrix.
    val MAT_REC709_TO_FGAMUTC = floatArrayOf(
        0.61537831f, 0.39482550f, -0.01020381f,
        0.09128755f, 0.83563333f,  0.07307913f,
        0.01402524f, 0.07266504f,  0.91330972f
    )

    val FILTERS: List<PhotoFilterSpec> = listOf(
        // 35mm DaVinci Wide Gamut / DaVinci Intermediate Working-Space Print Looks
        PhotoFilterSpec(
            id = "dwg_master",
            shortName = "35mm",
            displayName = "35mm Master",
            seriesLabel = "2000s 35mm",
            assetPath = "luts/film/DWG_2000s_35mm_Master_SkinAndNature.lut",
            inputCurve = PreviewCurve.DAVINCI_INTERMEDIATE,
            outputIsWorkingSpace = true,
            useFGamutC = false,
            accentHex = 0xFFE8984C.toInt()
        ),
        PhotoFilterSpec(
            id = "dwg_skin",
            shortName = "35mm Skin",
            displayName = "35mm Skin Focus",
            seriesLabel = "2000s 35mm",
            assetPath = "luts/film/DWG_2000s_35mm_IndianSkin_Focus.lut",
            inputCurve = PreviewCurve.DAVINCI_INTERMEDIATE,
            outputIsWorkingSpace = true,
            useFGamutC = false,
            accentHex = 0xFFD97D54.toInt()
        ),
        PhotoFilterSpec(
            id = "dwg_nature",
            shortName = "35mm Nature",
            displayName = "35mm Nature",
            seriesLabel = "2000s 35mm",
            assetPath = "luts/film/DWG_2000s_35mm_NatureFoliage_Focus.lut",
            inputCurve = PreviewCurve.DAVINCI_INTERMEDIATE,
            outputIsWorkingSpace = true,
            useFGamutC = false,
            accentHex = 0xFF59B370.toInt()
        ),
        // Classic Cinema Print Film
        PhotoFilterSpec(
            id = "kodak_2383",
            shortName = "2383",
            displayName = "Print 2383",
            seriesLabel = "Cinema Print",
            assetPath = "luts/film/Kodak_2383.lut",
            inputCurve = PreviewCurve.REC709,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFE3AC2B.toInt()
        ),
        // Fujifilm F-Log2C (Wide F-Gamut C) Film Simulations
        PhotoFilterSpec(
            id = "flog2c_velvia",
            shortName = "Velvia C",
            displayName = "Velvia C (Vivid)",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Velvia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFFE55365.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_classic_chrome",
            shortName = "Chrome C",
            displayName = "Classic Chrome C",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Classic_Chrome_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFF5D99B3.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_classic_neg",
            shortName = "Neg C",
            displayName = "Classic Neg C",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Classic_Neg_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFFD16D4A.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_provia",
            shortName = "Provia C",
            displayName = "Provia C (Std)",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Provia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFF4CA4E8.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_astia",
            shortName = "Astia C",
            displayName = "Astia C (Soft)",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Astia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFFE683A8.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_reala_ace",
            shortName = "Reala C",
            displayName = "Reala Ace C",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Reala_Ace_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFF72BA63.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_eterna",
            shortName = "Eterna C",
            displayName = "Eterna C (Cine)",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Eterna_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFF6B8F89.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_bleach",
            shortName = "Bleach C",
            displayName = "Bleach Bypass C",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Eterna_Bleach_Bypass_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFF9EA6AD.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_pro_neg",
            shortName = "ProNeg C",
            displayName = "PRO Neg Std C",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Pro_Neg_Std_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFFB88F73.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2c_acros",
            shortName = "Acros C",
            displayName = "Acros C (B&W)",
            seriesLabel = "F-Gamut C",
            assetPath = "luts/film/FLog2C_Acros_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = true,
            accentHex = 0xFFC8CBD1.toInt()
        ),
        // Fujifilm F-Log2 (BT.2020 F-Gamut) Film Simulations
        PhotoFilterSpec(
            id = "flog2_velvia",
            shortName = "Velvia",
            displayName = "Velvia",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Velvia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFDE4B5D.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_classic_chrome",
            shortName = "Chrome",
            displayName = "Classic Chrome",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Classic_Chrome_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFF568FA6.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_classic_neg",
            shortName = "Classic Neg",
            displayName = "Classic Neg",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Classic_Neg_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFC76644.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_provia",
            shortName = "Provia",
            displayName = "Provia",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Provia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFF479BD9.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_astia",
            shortName = "Astia",
            displayName = "Astia",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Astia_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFDE7A9F.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_reala_ace",
            shortName = "Reala Ace",
            displayName = "Reala Ace",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Reala_Ace_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFF69AD5A.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_eterna",
            shortName = "Eterna",
            displayName = "Eterna",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Eterna_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFF61827C.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_bleach",
            shortName = "Bleach",
            displayName = "Bleach Bypass",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Eterna_Bleach_Bypass_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFF939AA1.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_pro_neg",
            shortName = "Pro Neg",
            displayName = "PRO Neg Std",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Pro_Neg_Std_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFAB856B.toInt()
        ),
        PhotoFilterSpec(
            id = "flog2_acros",
            shortName = "Acros",
            displayName = "Acros (B&W)",
            seriesLabel = "F-Gamut",
            assetPath = "luts/film/FLog2_Acros_Look.lut",
            inputCurve = PreviewCurve.FUJI_FLOG2,
            outputIsWorkingSpace = false,
            useFGamutC = false,
            accentHex = 0xFFBCBEC4.toInt()
        )
    )

    private val cacheLock = Any()
    private val preloadStarted = AtomicBoolean(false)
    private val preloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ErebusLutPreload").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val lutCache = object : LinkedHashMap<String, CubeLut3D>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CubeLut3D>?): Boolean =
            size > 64
    }

    /**
     * Parses and caches all bundled .cube LUTs asynchronously once so tapping back and forth
     * between film filters is instantaneous with zero asset I/O or GC stalls.
     */
    fun preloadAllAsync(assets: AssetManager) {
        if (!preloadStarted.compareAndSet(false, true)) return
        preloadExecutor.execute {
            for (spec in FILTERS) {
                getOrLoadLut(assets, spec)
            }
        }
    }

    fun findById(id: String?): PhotoFilterSpec =
        FILTERS.firstOrNull { it.id == id } ?: FILTERS.first()

    fun rec709ToTargetMatrix(spec: PhotoFilterSpec): FloatArray =
        if (spec.useFGamutC) MAT_REC709_TO_FGAMUTC else LogProfileMath.rec709ToTargetMatrix(spec.inputCurve)

    fun targetToRec709Matrix(spec: PhotoFilterSpec): FloatArray =
        LogProfileMath.targetToRec709Matrix(spec.inputCurve)

    fun getOrLoadLut(assets: AssetManager, spec: PhotoFilterSpec): CubeLut3D? {
        synchronized(cacheLock) {
            lutCache.get(spec.id)?.let { return it }
        }
        val parsed = runCatching {
            assets.open(spec.assetPath).use { stream ->
                if (spec.assetPath.endsWith(".lut")) {
                    CubeLutParser.parseBinary(stream, fallbackTitle = spec.displayName)
                } else {
                    CubeLutParser.parse(stream, fallbackTitle = spec.displayName)
                }
            }
        }.getOrNull() ?: return null
        synchronized(cacheLock) {
            lutCache.put(spec.id, parsed)
        }
        return parsed
    }

    fun getCachedLut(specId: String): CubeLut3D? = synchronized(cacheLock) {
        lutCache.get(specId)
    }
}
