/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import java.io.File
import java.util.Locale

data class ExportSpaceCheck(
    val ok: Boolean,
    val requiredBytes: Long,
    val availableBytes: Long,
    val message: String
)

enum class ExportFormat {
    DNG_SEQUENCE,
    MLV,
    BOTH,
    MP4
}

/**
 * Estimates CinemaDNG + WAV / MLV output disk footprint prior to export and validates target free space.
 */
object ExportEstimator {
    private const val UNCOMPRESSED_DNG_EXPANSION_FACTOR = 2.5
    private const val COMPRESSED_DNG_EXPANSION_FACTOR = 1.65
    private const val MLV_EXPANSION_FACTOR = 1.15

    fun mlvChunkFilename(clipName: String, chunkIndex: Int): String {
        val cleanName = clipName.trim().ifEmpty { "erebus_clip" }
        return if (chunkIndex <= 0) {
            "$cleanName.MLV"
        } else {
            String.format(Locale.US, "%s.M%02d", cleanName, chunkIndex - 1)
        }
    }

    fun estimateRequiredBytes(
        containerBytes: Long,
        audioBytes: Long = 0L,
        compressedDng: Boolean = false
    ): Long {
        val factor = if (compressedDng) COMPRESSED_DNG_EXPANSION_FACTOR else UNCOMPRESSED_DNG_EXPANSION_FACTOR
        val estDngs = (containerBytes.coerceAtLeast(0L).toDouble() * factor).toLong()
        return estDngs + audioBytes.coerceAtLeast(0L) + 16L * 1024L * 1024L
    }

    fun estimateRequiredBytesForFormat(
        containerBytes: Long,
        audioBytes: Long = 0L,
        format: ExportFormat = ExportFormat.DNG_SEQUENCE,
        compressedDng: Boolean = false
    ): Long {
        val safeContainer = containerBytes.coerceAtLeast(0L).toDouble()
        val safeAudio = audioBytes.coerceAtLeast(0L)
        return when (format) {
            ExportFormat.DNG_SEQUENCE -> estimateRequiredBytes(containerBytes, audioBytes, compressedDng)
            ExportFormat.MLV ->
                (safeContainer * MLV_EXPANSION_FACTOR).toLong() + safeAudio + 16L * 1024L * 1024L
            ExportFormat.BOTH -> {
                val dngFactor = if (compressedDng) COMPRESSED_DNG_EXPANSION_FACTOR else UNCOMPRESSED_DNG_EXPANSION_FACTOR
                (safeContainer * (dngFactor + MLV_EXPANSION_FACTOR)).toLong() + safeAudio * 2L + 16L * 1024L * 1024L
            }
            ExportFormat.MP4 ->
                // Encoded H.264/AAC MP4 is typically much smaller than the RAW container (~0.2x)
                (safeContainer * 0.25).toLong() + 16L * 1024L * 1024L
        }
    }

    fun checkFreeSpace(availableBytes: Long, requiredBytes: Long): ExportSpaceCheck {
        if (availableBytes <= 0L) {
            return ExportSpaceCheck(
                ok = true,
                requiredBytes = requiredBytes,
                availableBytes = availableBytes,
                message = "Available space unknown; proceeding with caution"
            )
        }
        val reqGb = requiredBytes / (1024.0 * 1024.0 * 1024.0)
        val availGb = availableBytes / (1024.0 * 1024.0 * 1024.0)
        return if (availableBytes < requiredBytes) {
            ExportSpaceCheck(
                ok = false,
                requiredBytes = requiredBytes,
                availableBytes = availableBytes,
                message = String.format(
                    Locale.US,
                    "Insufficient storage for export: need ~%.2f GB, only %.2f GB available",
                    reqGb,
                    availGb
                )
            )
        } else {
            ExportSpaceCheck(
                ok = true,
                requiredBytes = requiredBytes,
                availableBytes = availableBytes,
                message = String.format(
                    Locale.US,
                    "Storage OK: need ~%.2f GB, %.2f GB available",
                    reqGb,
                    availGb
                )
            )
        }
    }

    fun queryUriFreeBytes(context: Context, treeOrFileUri: Uri): Long {
        if (treeOrFileUri.scheme.equals("file", ignoreCase = true)) {
            val path = treeOrFileUri.path ?: return -1L
            return runCatching { StatFs(File(path).absolutePath).availableBytes }.getOrDefault(-1L)
        }
        return runCatching {
            val rootDoc = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeOrFileUri)
                ?: return@runCatching -1L
            // Fast path: stat the root tree document FD directly without creating temp probe files.
            runCatching {
                context.contentResolver.openFileDescriptor(rootDoc.uri, "r")?.use { pfd ->
                    val stat = Os.fstatvfs(pfd.fileDescriptor)
                    val avail = stat.f_bavail * stat.f_frsize
                    if (avail > 0L) return@runCatching avail
                }
            }
            val probe = rootDoc.createFile("application/octet-stream", ".erebus_space_probe") ?: return@runCatching -1L
            try {
                val pfd = context.contentResolver.openFileDescriptor(probe.uri, "r") ?: return@runCatching -1L
                pfd.use {
                    val stat = Os.fstatvfs(it.fileDescriptor)
                    stat.f_bavail * stat.f_frsize
                }
            } finally {
                probe.delete()
            }
        }.getOrDefault(-1L)
    }

    fun querySourceBytes(context: Context, uris: Collection<Uri>): Long {
        var total = 0L
        for (uri in uris) {
            total += if (uri.scheme.equals("file", ignoreCase = true)) {
                uri.path?.let { File(it).length() } ?: 0L
            } else {
                runCatching {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd: ParcelFileDescriptor ->
                        pfd.statSize.coerceAtLeast(0L)
                    } ?: 0L
                }.getOrDefault(0L)
            }
        }
        return total
    }
}
