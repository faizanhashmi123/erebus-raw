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
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogVideoEncoderProbeTest {

    @Test
    fun prefersHardwareHevcMain10WhenAvailable() {
        val codecs = listOf(
            EncoderCodecSnapshot(
                name = "c2.android.hevc.encoder",
                mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                isEncoder = true,
                isHardwareAccelerated = false,
                supportsSurfaceInput = true,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10),
                maxWidth = 1920,
                maxHeight = 1080
            ),
            EncoderCodecSnapshot(
                name = "c2.qti.hevc.encoder",
                mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                isEncoder = true,
                isHardwareAccelerated = true,
                supportsSurfaceInput = true,
                profileIds = listOf(
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                ),
                maxWidth = 3840,
                maxHeight = 2160
            ),
            EncoderCodecSnapshot(
                name = "c2.qti.avc.encoder",
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                isEncoder = true,
                isHardwareAccelerated = true,
                supportsSurfaceInput = true,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh),
                maxWidth = 3840,
                maxHeight = 2160
            )
        )

        val cap = LogVideoEncoderProbe.evaluateCodecs(codecs)
        assertTrue(cap.hevc10BitSupported)
        assertEquals("c2.qti.hevc.encoder", cap.hevcCodecName)
        assertTrue(cap.h264Supported)
        assertEquals("c2.qti.avc.encoder", cap.h264CodecName)
        assertTrue(cap.logVideoSupported)
        assertFalse(cap.requiresFallbackH264)
        assertEquals("HEVC 10-bit (c2.qti.hevc.encoder)", cap.summaryLabel)
    }

    @Test
    fun fallsBackToH264WhenOnlyHevc8BitOrAvcAvailable() {
        val codecs = listOf(
            // HEVC Main 8-bit only — must NOT count as 10-bit HEVC
            EncoderCodecSnapshot(
                name = "c2.vendor.hevc8",
                mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                isEncoder = true,
                isHardwareAccelerated = true,
                supportsSurfaceInput = true,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain),
                maxWidth = 3840,
                maxHeight = 2160
            ),
            EncoderCodecSnapshot(
                name = "c2.vendor.avc",
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                isEncoder = true,
                isHardwareAccelerated = true,
                supportsSurfaceInput = true,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh),
                maxWidth = 1920,
                maxHeight = 1080
            )
        )

        val cap = LogVideoEncoderProbe.evaluateCodecs(codecs)
        assertFalse(cap.hevc10BitSupported)
        assertTrue(cap.hevc8BitSupported)
        assertEquals("c2.vendor.hevc8", cap.hevcCodecName)
        assertTrue(cap.h264Supported)
        assertEquals("c2.vendor.avc", cap.h264CodecName)
        assertTrue(cap.logVideoSupported)
        assertFalse(cap.requiresFallbackH264)
        assertTrue(cap.summaryLabel.contains("HEVC 8-bit"))
    }

    @Test
    fun gatesLogVideoWhenNoSurfaceEncoderExists() {
        val codecs = listOf(
            EncoderCodecSnapshot(
                name = "c2.no.surface",
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                isEncoder = true,
                isHardwareAccelerated = false,
                supportsSurfaceInput = false,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline),
                maxWidth = 1280,
                maxHeight = 720
            ),
            EncoderCodecSnapshot(
                name = "c2.decoder.only",
                mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                isEncoder = false,
                isHardwareAccelerated = true,
                supportsSurfaceInput = true,
                profileIds = listOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10),
                maxWidth = 3840,
                maxHeight = 2160
            )
        )

        val cap = LogVideoEncoderProbe.evaluateCodecs(codecs)
        assertFalse(cap.hevc10BitSupported)
        assertFalse(cap.h264Supported)
        assertFalse(cap.logVideoSupported)
        assertFalse(cap.requiresFallbackH264)
        assertEquals("UNSUPPORTED (no Surface encoder)", cap.summaryLabel)
    }
}
