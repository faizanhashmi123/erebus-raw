/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.monitoring.CubeLut3D
import com.erebus.raw.monitoring.CubeLutParser
import com.erebus.raw.monitoring.GpuLookThumbnailRenderer
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

enum class ReferencePhotoId(
    val id: String,
    val label: String,
    val assetPath: String
) {
    FRUIT("fruit", "Fruit", "ref_photos/ref_fruit_oranges.jpg"),
    SKIN("skin", "Skin", "ref_photos/ref_skin_portrait.jpg"),
    SKY("sky", "Sky", "ref_photos/ref_sky_shadows.jpg");

    fun next(): ReferencePhotoId {
        val list = entries
        return list[(list.indexOf(this) + 1) % list.size]
    }

    companion object {
        fun fromId(id: String?): ReferencePhotoId =
            entries.firstOrNull { it.id == id } ?: FRUIT
    }
}

data class ImportedLutEntry(
    val id: String,
    val title: String,
    val versionHash: String,
    val file: File,
    val lut: CubeLut3D
)

data class LookCardBitmapPair(
    val rec709: Bitmap,
    val flat: Bitmap
)

/**
 * Renders 156x140 Look & Filter card thumbnails from bundled CC0 reference photos off the main
 * thread via [GpuLookThumbnailRenderer] (using the live preview GLSL shader & table code, with an
 * exact [LogProfileMath] + [CubeLut3D] fallback), cached on disk by (lookId, lookVersion, photoId).
 */
object LookThumbnailGenerator {

    private const val TAG = "LookThumbnailGenerator"
    const val THUMB_WIDTH = 156
    const val THUMB_HEIGHT = 140
    const val LOOK_VERSION = 3

    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ErebusLookThumbGen").apply { isDaemon = true }
    }
    private val memoryCache = ConcurrentHashMap<String, LookCardBitmapPair>()

    @JvmStatic
    fun cacheFileName(
        lookId: String,
        lookVersion: String,
        photoId: String,
        isFlat: Boolean
    ): String {
        val safeId = lookId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val safeVer = lookVersion.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val safePhoto = photoId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val suffix = if (isFlat) "flat" else "rec709"
        return "${safeId}_v${safeVer}_${safePhoto}_${suffix}.png"
    }

    @JvmStatic
    fun memoryKey(lookId: String, lookVersion: String, photoId: String): String =
        "$lookId|$lookVersion|$photoId"

    @JvmStatic
    fun getCachedPairSync(
        context: Context,
        lookId: String,
        lookVersion: String,
        photoId: String
    ): LookCardBitmapPair? {
        val mKey = memoryKey(lookId, lookVersion, photoId)
        memoryCache[mKey]?.let { return it }

        val dir = cacheDir(context)
        val recFile = File(dir, cacheFileName(lookId, lookVersion, photoId, isFlat = false))
        val flatFile = File(dir, cacheFileName(lookId, lookVersion, photoId, isFlat = true))
        if (recFile.isFile && flatFile.isFile) {
            val recBmp = runCatching { BitmapFactory.decodeFile(recFile.absolutePath) }.getOrNull()
            val flatBmp = runCatching { BitmapFactory.decodeFile(flatFile.absolutePath) }.getOrNull()
            if (recBmp != null && flatBmp != null) {
                return LookCardBitmapPair(recBmp, flatBmp).also { memoryCache[mKey] = it }
            }
        }
        return null
    }

    fun cacheDir(context: Context): File =
        File(context.cacheDir, "look_thumbs_v$LOOK_VERSION").apply { if (!exists()) mkdirs() }

    fun importedLutsDir(context: Context): File =
        File(context.filesDir, "imported_luts").apply { if (!exists()) mkdirs() }

    fun saveAndLoadImportedLut(context: Context, title: String, rawCubeBytes: ByteArray): ImportedLutEntry? {
        val lut = runCatching {
            rawCubeBytes.inputStream().use { CubeLutParser.parse(it, title) }
        }.getOrNull() ?: return null
        val hash = shortSha256(rawCubeBytes)
        val safeName = lut.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "custom_lut" }
        val targetFile = File(importedLutsDir(context), "${safeName}_$hash.cube")
        runCatching { targetFile.writeBytes(rawCubeBytes) }
        return ImportedLutEntry(
            id = "lut_${safeName}_$hash",
            title = lut.title,
            versionHash = "${LOOK_VERSION}_$hash",
            file = targetFile,
            lut = lut
        )
    }

    fun listPersistedAndBundledLuts(context: Context): List<ImportedLutEntry> {
        val entries = mutableListOf<ImportedLutEntry>()
        // 1. User-imported .cube files persisted under filesDir/imported_luts/
        val dir = importedLutsDir(context)
        dir.listFiles { f -> f.isFile && f.extension.equals("cube", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { file ->
                runCatching {
                    val bytes = file.readBytes()
                    val lut = bytes.inputStream().use { CubeLutParser.parse(it, file.nameWithoutExtension) }
                    val hash = shortSha256(bytes)
                    entries += ImportedLutEntry(
                        id = "lut_${file.nameWithoutExtension}",
                        title = lut.title,
                        versionHash = "${LOOK_VERSION}_$hash",
                        file = file,
                        lut = lut
                    )
                }
            }
        // 2. Built-in cinema .cube LUTs in assets/luts/
        for ((assetPath, fallbackTitle) in listOf(
            "luts/Erebus_Cinema_Rec709.cube" to "Erebus Cinema 709",
            "luts/Erebus_Bleach_Bypass.cube" to "Erebus Bleach Bypass"
        )) {
            runCatching {
                val bytes = context.assets.open(assetPath).use { it.readBytes() }
                val lut = bytes.inputStream().use { CubeLutParser.parse(it, fallbackTitle) }
                val hash = shortSha256(bytes)
                val safeId = "lut_asset_${fallbackTitle.lowercase().replace(' ', '_')}"
                if (entries.none { it.title.equals(lut.title, ignoreCase = true) }) {
                    entries += ImportedLutEntry(
                        id = safeId,
                        title = lut.title,
                        versionHash = "${LOOK_VERSION}_$hash",
                        file = File(assetPath),
                        lut = lut
                    )
                }
            }
        }
        return entries
    }

    /**
     * Pre-renders (off the main thread) all Log Curve cards, imported/bundled 3D LUT cards,
     * and RAW Photo Film Filter cards for [photoId] into memory & disk cache, then invokes
     * [onReady] on the calling executor's callback (dispatch back to main in caller).
     */
    @JvmOverloads
    fun preRenderAllForPhotoAsync(
        context: Context,
        photoId: ReferencePhotoId,
        activeLogCurve: PreviewCurve,
        importedLuts: List<ImportedLutEntry>,
        filterSubset: List<PhotoFilterSpec> = PhotoFilterCatalog.FILTERS,
        onReady: (Map<String, LookCardBitmapPair>) -> Unit
    ) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val out = LinkedHashMap<String, LookCardBitmapPair>()
            val cDir = cacheDir(appCtx)

            val missingCurves = mutableListOf<PreviewCurve>()
            for (c in PreviewCurve.entries) {
                val id = curveLookId(c)
                val ver = LOOK_VERSION.toString()
                val hit = getCachedPairSync(appCtx, id, ver, photoId.id)
                if (hit != null) {
                    out[id] = hit
                } else {
                    missingCurves += c
                }
            }

            val missingLuts = mutableListOf<ImportedLutEntry>()
            for (entry in importedLuts) {
                val lutLookId = "${entry.id}_${activeLogCurve.name}"
                val hit = getCachedPairSync(appCtx, lutLookId, entry.versionHash, photoId.id)
                if (hit != null) {
                    out[entry.id] = hit
                } else {
                    missingLuts += entry
                }
            }

            val missingFilters = mutableListOf<PhotoFilterSpec>()
            for (spec in filterSubset) {
                val id = filterLookId(spec)
                val ver = LOOK_VERSION.toString()
                val hit = getCachedPairSync(appCtx, id, ver, photoId.id)
                if (hit != null) {
                    out[id] = hit
                } else {
                    missingFilters += spec
                }
            }

            if (missingCurves.isNotEmpty() || missingLuts.isNotEmpty() || missingFilters.isNotEmpty()) {
                val refBmp = loadScaledReferenceBitmap(appCtx.assets, photoId)
                val viewLut = runCatching {
                    appCtx.assets.open("luts/Erebus_Cinema_Rec709.cube").use { CubeLutParser.parse(it, "Erebus Cinema 709") }
                }.getOrNull()

                var gpu: GpuLookThumbnailRenderer? = null
                val gpuOk = runCatching {
                    val g = GpuLookThumbnailRenderer(THUMB_WIDTH, THUMB_HEIGHT)
                    if (g.init()) {
                        g.uploadReferenceBitmap(refBmp)
                        gpu = g
                        true
                    } else {
                        g.close()
                        false
                    }
                }.getOrDefault(false)

                try {
                    if (gpuOk && viewLut != null) {
                        gpu?.uploadCubeLut(viewLut)
                    }

                    // 1. 12 Log curves: default = curve -> Erebus_Cinema_Rec709 look; hold = flat Log
                    for (curve in missingCurves) {
                        val id = curveLookId(curve)
                        val ver = LOOK_VERSION.toString()
                        val rec709 = if (gpuOk) {
                            gpu!!.render(curve, monitorAsRec709 = (viewLut == null && curve != PreviewCurve.REC709), lut = viewLut)
                        } else null
                        val flat = if (gpuOk) {
                            gpu!!.render(curve, monitorAsRec709 = false, lut = null)
                        } else null
                        val pair = LookCardBitmapPair(
                            rec709 = rec709 ?: cpuRenderLook(refBmp, curve, monitorAsRec709 = (viewLut == null), lut = viewLut),
                            flat = flat ?: cpuRenderLook(refBmp, curve, monitorAsRec709 = false, lut = null)
                        )
                        savePairToDiskAndMem(cDir, id, ver, photoId.id, pair)
                        out[id] = pair
                    }

                    // 2. Imported & bundled .cube LUTs: default = activeLogCurve -> LUT; hold = flat activeLogCurve
                    for (entry in missingLuts) {
                        val lutLookId = "${entry.id}_${activeLogCurve.name}"
                        if (gpuOk) gpu?.uploadCubeLut(entry.lut)
                        val rec709 = if (gpuOk) {
                            gpu!!.render(activeLogCurve, monitorAsRec709 = false, lut = entry.lut)
                        } else null
                        val flat = getCachedPairSync(appCtx, curveLookId(activeLogCurve), LOOK_VERSION.toString(), photoId.id)?.flat
                            ?: if (gpuOk) gpu!!.render(activeLogCurve, monitorAsRec709 = false, lut = null) else null
                        val pair = LookCardBitmapPair(
                            rec709 = rec709 ?: cpuRenderLook(refBmp, activeLogCurve, monitorAsRec709 = false, lut = entry.lut),
                            flat = flat ?: cpuRenderLook(refBmp, activeLogCurve, monitorAsRec709 = false, lut = null)
                        )
                        savePairToDiskAndMem(cDir, lutLookId, entry.versionHash, photoId.id, pair)
                        out[entry.id] = pair
                    }

                    // 3. RAW Photo 35mm Film Filter LUTs: default = filter Look in Rec.709; hold = flat Rec.709 reference
                    val flatPhotoRef by lazy {
                        if (gpuOk) gpu!!.render(PreviewCurve.REC709, monitorAsRec709 = false, lut = null)
                            ?: cpuRenderLook(refBmp, PreviewCurve.REC709, monitorAsRec709 = false, lut = null)
                        else cpuRenderLook(refBmp, PreviewCurve.REC709, monitorAsRec709 = false, lut = null)
                    }
                    for (spec in missingFilters) {
                        val lut = PhotoFilterCatalog.getOrLoadLut(appCtx.assets, spec)
                        val id = filterLookId(spec)
                        val ver = LOOK_VERSION.toString()
                        val preMat = if (spec.useFGamutC) PhotoFilterCatalog.MAT_REC709_TO_FGAMUTC else null
                        val monRec709 = spec.outputIsWorkingSpace && spec.inputCurve != PreviewCurve.REC709
                        if (gpuOk && lut != null) {
                            gpu?.uploadCubeLut(lut)
                        }
                        val rec709 = if (gpuOk && lut != null) {
                            gpu!!.render(spec.inputCurve, monitorAsRec709 = monRec709, lut = lut, preInputMatrixRowMajor = preMat)
                        } else null
                        val pair = LookCardBitmapPair(
                            rec709 = rec709 ?: cpuRenderLook(refBmp, spec.inputCurve, monitorAsRec709 = monRec709, lut = lut, preMat = preMat),
                            flat = flatPhotoRef
                        )
                        savePairToDiskAndMem(cDir, id, ver, photoId.id, pair)
                        out[id] = pair
                    }
                } finally {
                    gpu?.close()
                    if (!refBmp.isRecycled) refBmp.recycle()
                }
            }

            onReady(out)
        }
    }

    @JvmStatic
    fun curveLookId(curve: PreviewCurve): String = "curve_${curve.name}"

    @JvmStatic
    fun filterLookId(spec: PhotoFilterSpec): String = "filter_${spec.id}"

    private fun savePairToDiskAndMem(
        dir: File,
        lookId: String,
        lookVersion: String,
        photoId: String,
        pair: LookCardBitmapPair
    ) {
        memoryCache[memoryKey(lookId, lookVersion, photoId)] = pair
        runCatching {
            FileOutputStream(File(dir, cacheFileName(lookId, lookVersion, photoId, isFlat = false))).use {
                pair.rec709.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            FileOutputStream(File(dir, cacheFileName(lookId, lookVersion, photoId, isFlat = true))).use {
                pair.flat.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }.onFailure { t ->
            ErebusLogger.w(TAG, "Failed writing thumbnail cache for $lookId: ${t.message}")
        }
    }

    internal fun loadScaledReferenceBitmap(assets: AssetManager, photoId: ReferencePhotoId): Bitmap {
        val raw = runCatching {
            assets.open(photoId.assetPath).use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
        if (raw != null && raw.width > 0 && raw.height > 0) {
            if (raw.width == THUMB_WIDTH && raw.height == THUMB_HEIGHT) return raw
            val targetAspect = THUMB_WIDTH.toFloat() / THUMB_HEIGHT.toFloat()
            val srcAspect = raw.width.toFloat() / raw.height.toFloat()
            val cropW: Int
            val cropH: Int
            if (srcAspect > targetAspect) {
                cropH = raw.height
                cropW = (raw.height * targetAspect).toInt().coerceIn(1, raw.width)
            } else {
                cropW = raw.width
                cropH = (raw.width / targetAspect).toInt().coerceIn(1, raw.height)
            }
            val left = ((raw.width - cropW) / 2).coerceAtLeast(0)
            val top = ((raw.height - cropH) / 2).coerceAtLeast(0)
            val out = Bitmap.createBitmap(THUMB_WIDTH, THUMB_HEIGHT, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(
                raw,
                Rect(left, top, left + cropW, top + cropH),
                RectF(0f, 0f, THUMB_WIDTH.toFloat(), THUMB_HEIGHT.toFloat()),
                paint
            )
            raw.recycle()
            return out
        }
        // Fallback neutral gradient only if assets missing in isolated test context
        val bmp = Bitmap.createBitmap(THUMB_WIDTH, THUMB_HEIGHT, Bitmap.Config.ARGB_8888)
        for (y in 0 until THUMB_HEIGHT) {
            val yf = y.toFloat() / (THUMB_HEIGHT - 1)
            for (x in 0 until THUMB_WIDTH) {
                val xf = x.toFloat() / (THUMB_WIDTH - 1)
                bmp.setPixel(x, y, Color.rgb((40 + 180 * xf).toInt(), (70 + 120 * yf).toInt(), (180 - 120 * xf).toInt()))
            }
        }
        return bmp
    }

    /**
     * Pure Kotlin mirror of [ErebusRawGlRenderer]'s `finishMonitoringPass` GLSL shader,
     * used only as fallback if headless EGL3 context is unavailable.
     */
    fun cpuRenderLook(
        srcBitmap: Bitmap,
        curve: PreviewCurve,
        monitorAsRec709: Boolean,
        lut: CubeLut3D?,
        preMat: FloatArray? = null
    ): Bitmap {
        val w = srcBitmap.width
        val h = srcBitmap.height
        val px = IntArray(w * h)
        srcBitmap.getPixels(px, 0, w, 0, 0, w, h)
        val r2t = LogProfileMath.rec709ToTargetMatrix(curve)
        val t2r = LogProfileMath.targetToRec709Matrix(curve)
        val tmpLut = FloatArray(3)
        val out = IntArray(w * h)

        for (i in px.indices) {
            val c = px[i]
            var lr = LogProfileMath.decodeScalar(PreviewCurve.REC709, ((c ushr 16) and 0xFF) / 255f)
            var lg = LogProfileMath.decodeScalar(PreviewCurve.REC709, ((c ushr 8) and 0xFF) / 255f)
            var lb = LogProfileMath.decodeScalar(PreviewCurve.REC709, (c and 0xFF) / 255f)
            if (preMat != null) {
                val pr = preMat[0] * lr + preMat[1] * lg + preMat[2] * lb
                val pg = preMat[3] * lr + preMat[4] * lg + preMat[5] * lb
                val pb = preMat[6] * lr + preMat[7] * lg + preMat[8] * lb
                lr = pr; lg = pg; lb = pb
            }
            val cr = (r2t[0] * lr + r2t[1] * lg + r2t[2] * lb).let { if (curve == PreviewCurve.APPLE_LOG) it else it.coerceAtLeast(0f) }
            val cg = (r2t[3] * lr + r2t[4] * lg + r2t[5] * lb).let { if (curve == PreviewCurve.APPLE_LOG) it else it.coerceAtLeast(0f) }
            val cb = (r2t[6] * lr + r2t[7] * lg + r2t[8] * lb).let { if (curve == PreviewCurve.APPLE_LOG) it else it.coerceAtLeast(0f) }

            var gr = LogProfileMath.encodeScalar(curve, cr)
            var gg = LogProfileMath.encodeScalar(curve, cg)
            var gb = LogProfileMath.encodeScalar(curve, cb)

            if (lut != null && lut.size >= 2) {
                lut.sampleTrilinear(gr, gg, gb, tmpLut)
                gr = tmpLut[0].coerceIn(0f, 1f)
                gg = tmpLut[1].coerceIn(0f, 1f)
                gb = tmpLut[2].coerceIn(0f, 1f)
            }
            if (monitorAsRec709 && curve != PreviewCurve.REC709) {
                val dr = LogProfileMath.decodeScalar(curve, gr)
                val dg = LogProfileMath.decodeScalar(curve, gg)
                val db = LogProfileMath.decodeScalar(curve, gb)
                val rr = (t2r[0] * dr + t2r[1] * dg + t2r[2] * db).coerceAtLeast(0f)
                val rg = (t2r[3] * dr + t2r[4] * dg + t2r[5] * db).coerceAtLeast(0f)
                val rb = (t2r[6] * dr + t2r[7] * dg + t2r[8] * db).coerceAtLeast(0f)
                gr = LogProfileMath.encodeScalar(PreviewCurve.REC709, rr)
                gg = LogProfileMath.encodeScalar(PreviewCurve.REC709, rg)
                gb = LogProfileMath.encodeScalar(PreviewCurve.REC709, rb)
            }
            out[i] = Color.rgb(
                (gr.coerceIn(0f, 1f) * 255f).roundToInt(),
                (gg.coerceIn(0f, 1f) * 255f).roundToInt(),
                (gb.coerceIn(0f, 1f) * 255f).roundToInt()
            )
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(out, 0, w, 0, 0, w, h)
        }
    }

    private fun shortSha256(bytes: ByteArray): String {
        val dig = MessageDigest.getInstance("SHA-256").digest(bytes)
        return dig.take(6).joinToString("") { "%02x".format(it) }
    }
}
