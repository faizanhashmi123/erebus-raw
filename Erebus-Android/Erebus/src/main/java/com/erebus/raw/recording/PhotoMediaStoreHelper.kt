/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PendingPhotoTarget(
    val filename: String,
    val mediaUri: Uri?,
    val legacyFile: File?,
    val pfd: ParcelFileDescriptor
)

/**
 * Generates Cinema-style still DNG names and opens pending MediaStore descriptors
 * under Pictures/Erebus (scoped storage compatible).
 */
object PhotoMediaStoreHelper {

    fun photoBaseName(epochMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return "EREBUS_${fmt.format(Date(epochMs))}"
    }

    fun photoFilename(baseName: String, shotIndex: Int = 0, burstCount: Int = 1): String {
        return if (burstCount <= 1) {
            "$baseName.dng"
        } else {
            String.format(Locale.US, "%s_B%02d.dng", baseName, shotIndex + 1)
        }
    }

    fun photoJpegFilename(dngFilename: String): String =
        dngFilename.replace(Regex("\\.dng$", RegexOption.IGNORE_CASE), "") + ".jpg"

    fun photoFilteredDngFilename(baseName: String, filterId: String, shotIndex: Int = 0, burstCount: Int = 1): String {
        val safeId = filterId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (burstCount <= 1) {
            "${baseName}_LUT_${safeId}.dng"
        } else {
            String.format(Locale.US, "%s_B%02d_LUT_%s.dng", baseName, shotIndex + 1, safeId)
        }
    }

    fun photoSuperResFilename(baseName: String, resLabel: String, filterId: String? = null): String {
        val safeRes = resLabel.replace(" ", "").replace("+", "Plus")
        return if (filterId.isNullOrBlank()) {
            "${baseName}_${safeRes}.dng"
        } else {
            val safeId = filterId.replace(Regex("[^A-Za-z0-9_-]"), "_")
            "${baseName}_${safeRes}_LUT_${safeId}.dng"
        }
    }

    @Suppress("DEPRECATION")
    private fun createPendingImage(
        context: Context,
        filename: String,
        mimeType: String,
        orientationDeg: Int = 0
    ): PendingPhotoTarget? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver: ContentResolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Erebus")
                put(MediaStore.Images.Media.ORIENTATION, orientationDeg)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val pfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
            if (pfd == null) {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            PendingPhotoTarget(filename = filename, mediaUri = uri, legacyFile = null, pfd = pfd)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Erebus"
            )
            if (!dir.exists() && !dir.mkdirs()) return null
            val file = File(dir, filename)
            val pfd = runCatching {
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull() ?: return null
            PendingPhotoTarget(filename = filename, mediaUri = null, legacyFile = file, pfd = pfd)
        }
    }

    fun createPendingDng(context: Context, filename: String, orientationDeg: Int = 0): PendingPhotoTarget? =
        createPendingImage(context, filename, "image/x-adobe-dng", orientationDeg)

    fun createPendingJpeg(context: Context, filename: String, orientationDeg: Int = 0): PendingPhotoTarget? =
        createPendingImage(context, filename, "image/jpeg", orientationDeg)

    fun publishPendingDng(context: Context, target: PendingPhotoTarget) {
        runCatching { target.pfd.close() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.mediaUri != null) {
            val done = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(target.mediaUri, done, null, null) }
        }
    }

    fun abortPendingDng(context: Context, target: PendingPhotoTarget) {
        runCatching { target.pfd.close() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.mediaUri != null) {
            runCatching { context.contentResolver.delete(target.mediaUri, null, null) }
        } else {
            target.legacyFile?.delete()
        }
    }

    /**
     * Copies a finished MP4 clip into MediaStore.Video under Movies/Erebus so it appears
     * immediately in Android Gallery / Google Photos and survives app uninstalls.
     * Returns the published Uri on success, or null if copy failed (caller must keep source).
     */
    @Suppress("DEPRECATION")
    fun publishVideoFileToMoviesErebus(
        context: Context,
        sourceFile: File,
        displayName: String
    ): Uri? {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Erebus")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            val copied = runCatching {
                resolver.openOutputStream(uri, "w")?.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                    out.flush()
                } ?: throw IllegalStateException("openOutputStream returned null")
            }.isSuccess
            if (!copied) {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { resolver.update(uri, done, null, null) }
            uri
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "Erebus"
            )
            if (!dir.exists() && !dir.mkdirs()) return null
            val dst = File(dir, displayName)
            val copied = runCatching {
                dst.outputStream().use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                    out.flush()
                }
            }.isSuccess
            if (!copied) {
                dst.delete()
                return null
            }
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(dst.absolutePath),
                arrayOf("video/mp4"),
                null
            )
            Uri.fromFile(dst)
        }
    }
}
