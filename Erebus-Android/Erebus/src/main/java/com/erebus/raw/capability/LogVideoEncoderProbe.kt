/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.capability

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

data class EncoderCodecSnapshot(
    val name: String,
    val mimeType: String,
    val isEncoder: Boolean,
    val isHardwareAccelerated: Boolean,
    val supportsSurfaceInput: Boolean,
    val profileIds: List<Int>,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFps1080: Double = 60.0,
    val maxFps4k: Double = 30.0
)

data class LogEncoderCapability(
    val hevc10BitSupported: Boolean,
    val hevcCodecName: String?,
    val hevcMaxWidth: Int,
    val hevcMaxHeight: Int,
    val h264Supported: Boolean,
    val h264CodecName: String?,
    val h264MaxWidth: Int,
    val h264MaxHeight: Int,
    val hevc8BitSupported: Boolean = hevc10BitSupported,
    val proresSupported: Boolean = false,
    val proresCodecName: String? = null,
    val proresMaxWidth: Int = 0,
    val proresMaxHeight: Int = 0,
    val dnxhrSupported: Boolean = false,
    val dnxhrCodecName: String? = null,
    val dnxhrMaxWidth: Int = 0,
    val dnxhrMaxHeight: Int = 0,
    val hevcMaxFps1080: Double = 60.0,
    val hevcMaxFps4k: Double = 30.0,
    val h264MaxFps1080: Double = 60.0,
    val h264MaxFps4k: Double = 30.0
) {
    val logVideoSupported: Boolean get() = proresSupported || dnxhrSupported || hevc10BitSupported || hevc8BitSupported || h264Supported
    val requiresFallbackH264: Boolean get() = !hevc10BitSupported && !hevc8BitSupported && h264Supported
    /**
     * True when the device exposes a modern Codec2 (non-legacy OMX) HEVC Main10 encoder
     * capable of true 10-bit surface input (e.g. Galaxy S23+, Pixel 7+, Xiaomi 13+).
     * Legacy OMX.* encoders only accept 8-bit RGBA_8888 input surfaces, causing washed-out HLG playback.
     */
    val trueHdr10SurfaceSupported: Boolean
        get() = hevc10BitSupported && hevcCodecName?.startsWith("OMX.", ignoreCase = true) != true

    fun isCodecSupported(codecId: String, bitDepth: Int): Boolean = when (codecId) {
        "prores422", "prores422hq" -> proresSupported && bitDepth == 10
        "dnxhr_hqx" -> dnxhrSupported && bitDepth == 10
        "hevc10" -> hevc10BitSupported && bitDepth == 10
        "hevc8" -> (hevc8BitSupported || hevc10BitSupported) && bitDepth == 8
        "h264" -> h264Supported && bitDepth == 8
        else -> false
    }

    fun maxWidthFor(codecId: String): Int = when (codecId) {
        "prores422", "prores422hq" -> proresMaxWidth
        "dnxhr_hqx" -> dnxhrMaxWidth
        "hevc10", "hevc8" -> hevcMaxWidth
        "h264" -> h264MaxWidth
        else -> 0
    }

    fun maxHeightFor(codecId: String): Int = when (codecId) {
        "prores422", "prores422hq" -> proresMaxHeight
        "dnxhr_hqx" -> dnxhrMaxHeight
        "hevc10", "hevc8" -> hevcMaxHeight
        "h264" -> h264MaxHeight
        else -> 0
    }

    fun maxFpsFor(codecId: String, width: Int, height: Int): Double {
        val pixels = width.toLong() * height.toLong()
        val is4kPlus = pixels > 1920L * 1440L
        return when (codecId) {
            "prores422", "prores422hq" -> if (proresSupported) 30.0 else 0.0
            "dnxhr_hqx" -> if (dnxhrSupported) 30.0 else 0.0
            "hevc10", "hevc8" -> if (is4kPlus) hevcMaxFps4k else hevcMaxFps1080
            "h264" -> if (is4kPlus) h264MaxFps4k else h264MaxFps1080
            else -> 0.0
        }
    }

    val summaryLabel: String
        get() = when {
            proresSupported -> "ProRes 422 (${proresCodecName ?: "encoder"})"
            dnxhrSupported -> "DNxHR HQX (${dnxhrCodecName ?: "encoder"})"
            hevc10BitSupported -> "HEVC 10-bit (${hevcCodecName ?: "encoder"})"
            hevc8BitSupported -> "HEVC 8-bit (${hevcCodecName ?: "encoder"})"
            h264Supported -> "H.264 8-bit (${h264CodecName ?: "encoder"})"
            else -> "UNSUPPORTED (no Surface encoder)"
        }

    val pillLabel: String
        get() = when {
            proresSupported -> "ProRes 422"
            dnxhrSupported -> "DNxHR HQX"
            hevc10BitSupported -> "HEVC 10-bit"
            hevc8BitSupported -> "HEVC 8-bit"
            h264Supported -> "H.264 8-bit"
            else -> "UNSUPPORTED"
        }
}

/**
 * Probes MediaCodec surface encoders for LOG VIDEO capability across ProRes, DNxHR,
 * HEVC (Main10 10-bit & Main 8-bit), and H.264, including per-resolution frame-rate bounds.
 */
object LogVideoEncoderProbe {

    private const val MIME_PRORES = "video/prores"
    private const val MIME_DNXHD = "video/dnxhd"
    private const val MIME_VC3 = "video/vc3"

    fun probe(): LogEncoderCapability {
        val list = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }
            .getOrElse { emptyList() }
        val snapshots = mutableListOf<EncoderCodecSnapshot>()
        for (info in list) {
            if (!info.isEncoder) continue
            val hwAccel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                    !info.name.startsWith("c2.android.", ignoreCase = true)
            }
            for (mime in info.supportedTypes) {
                val lower = mime.lowercase()
                if (lower != MediaFormat.MIMETYPE_VIDEO_HEVC &&
                    lower != MediaFormat.MIMETYPE_VIDEO_AVC &&
                    lower != MIME_PRORES &&
                    lower != MIME_DNXHD &&
                    lower != MIME_VC3
                ) {
                    continue
                }
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val colorFormats = caps.colorFormats ?: IntArray(0)
                val supportsSurface = colorFormats.any {
                    it == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                }
                val profiles = caps.profileLevels?.map { it.profile } ?: emptyList()
                val vCaps = caps.videoCapabilities
                val maxW = vCaps?.supportedWidths?.upper ?: 3840
                val maxH = vCaps?.supportedHeights?.upper ?: 2160
                val fps1080 = runCatching { vCaps?.getSupportedFrameRatesFor(1920, 1080)?.upper }.getOrNull() ?: 60.0
                val fps4k = runCatching { vCaps?.getSupportedFrameRatesFor(3840, 2160)?.upper }.getOrNull() ?: 30.0
                snapshots.add(
                    EncoderCodecSnapshot(
                        name = info.name,
                        mimeType = lower,
                        isEncoder = true,
                        isHardwareAccelerated = hwAccel,
                        supportsSurfaceInput = supportsSurface,
                        profileIds = profiles,
                        maxWidth = maxW,
                        maxHeight = maxH,
                        maxFps1080 = fps1080,
                        maxFps4k = fps4k
                    )
                )
            }
        }
        return evaluateCodecs(snapshots)
    }

    fun evaluateCodecs(codecs: List<EncoderCodecSnapshot>): LogEncoderCapability {
        val hevcMain10 = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
        val hevcMain10Hdr = 0x1000 // HEVCProfileMain10HDR10 (API 24+)

        val hevc10Candidates = codecs.filter {
            it.isEncoder &&
                it.supportsSurfaceInput &&
                it.mimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) &&
                (it.profileIds.contains(hevcMain10) || it.profileIds.contains(hevcMain10Hdr))
        }.sortedWith(
            compareByDescending<EncoderCodecSnapshot> { it.isHardwareAccelerated }
                .thenByDescending { it.maxWidth.toLong() * it.maxHeight.toLong() }
        )

        val hevc8Candidates = codecs.filter {
            it.isEncoder &&
                it.supportsSurfaceInput &&
                it.mimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
        }.sortedWith(
            compareByDescending<EncoderCodecSnapshot> { it.isHardwareAccelerated }
                .thenByDescending { it.maxWidth.toLong() * it.maxHeight.toLong() }
        )

        val h264Candidates = codecs.filter {
            it.isEncoder &&
                it.supportsSurfaceInput &&
                it.mimeType.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
        }.sortedWith(
            compareByDescending<EncoderCodecSnapshot> { it.isHardwareAccelerated }
                .thenByDescending { it.maxWidth.toLong() * it.maxHeight.toLong() }
        )

        val proresCandidates = codecs.filter {
            it.isEncoder &&
                it.supportsSurfaceInput &&
                it.mimeType.equals(MIME_PRORES, ignoreCase = true)
        }.sortedWith(compareByDescending<EncoderCodecSnapshot> { it.isHardwareAccelerated })

        val dnxhrCandidates = codecs.filter {
            it.isEncoder &&
                it.supportsSurfaceInput &&
                (it.mimeType.equals(MIME_DNXHD, ignoreCase = true) ||
                    it.mimeType.equals(MIME_VC3, ignoreCase = true))
        }.sortedWith(compareByDescending<EncoderCodecSnapshot> { it.isHardwareAccelerated })

        val bestHevc10 = hevc10Candidates.firstOrNull()
        val bestHevc8 = hevc8Candidates.firstOrNull()
        val bestHevc = bestHevc10 ?: bestHevc8
        val bestAvc = h264Candidates.firstOrNull()
        val bestProRes = proresCandidates.firstOrNull()
        val bestDnx = dnxhrCandidates.firstOrNull()

        return LogEncoderCapability(
            hevc10BitSupported = bestHevc10 != null,
            hevcCodecName = bestHevc?.name,
            hevcMaxWidth = bestHevc?.maxWidth ?: 0,
            hevcMaxHeight = bestHevc?.maxHeight ?: 0,
            h264Supported = bestAvc != null,
            h264CodecName = bestAvc?.name,
            h264MaxWidth = bestAvc?.maxWidth ?: 0,
            h264MaxHeight = bestAvc?.maxHeight ?: 0,
            hevc8BitSupported = bestHevc8 != null,
            proresSupported = bestProRes != null,
            proresCodecName = bestProRes?.name,
            proresMaxWidth = bestProRes?.maxWidth ?: 0,
            proresMaxHeight = bestProRes?.maxHeight ?: 0,
            dnxhrSupported = bestDnx != null,
            dnxhrCodecName = bestDnx?.name,
            dnxhrMaxWidth = bestDnx?.maxWidth ?: 0,
            dnxhrMaxHeight = bestDnx?.maxHeight ?: 0,
            hevcMaxFps1080 = bestHevc?.maxFps1080 ?: 0.0,
            hevcMaxFps4k = bestHevc?.maxFps4k ?: 0.0,
            h264MaxFps1080 = bestAvc?.maxFps1080 ?: 0.0,
            h264MaxFps4k = bestAvc?.maxFps4k ?: 0.0
        )
    }
}
