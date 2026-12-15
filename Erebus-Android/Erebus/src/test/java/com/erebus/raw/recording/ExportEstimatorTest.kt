/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportEstimatorTest {

    @Test
    fun chunkNamesFollowMagicLanternConvention() {
        assertEquals("A001_C001_1213AB.MLV", ExportEstimator.mlvChunkFilename("A001_C001_1213AB", 0))
        assertEquals("A001_C001_1213AB.M00", ExportEstimator.mlvChunkFilename("A001_C001_1213AB", 1))
        assertEquals("A001_C001_1213AB.M01", ExportEstimator.mlvChunkFilename("A001_C001_1213AB", 2))
        assertEquals("A001_C001_1213AB.M12", ExportEstimator.mlvChunkFilename("A001_C001_1213AB", 13))
    }

    @Test
    fun requiredSpaceScalesPerExportFormatAndGatesShortage() {
        val containerBytes = 1000L * 1024L * 1024L // 1 GB
        val audioBytes = 10L * 1024L * 1024L
        val mlvNeed = ExportEstimator.estimateRequiredBytesForFormat(containerBytes, audioBytes, ExportFormat.MLV, compressedDng = false)
        val dngNeed = ExportEstimator.estimateRequiredBytesForFormat(containerBytes, audioBytes, ExportFormat.DNG_SEQUENCE, compressedDng = false)
        val bothNeed = ExportEstimator.estimateRequiredBytesForFormat(containerBytes, audioBytes, ExportFormat.BOTH, compressedDng = false)

        assertTrue(mlvNeed < dngNeed)
        assertTrue(bothNeed > dngNeed + mlvNeed - 32L * 1024L * 1024L)

        val failCheck = ExportEstimator.checkFreeSpace(mlvNeed - 1L, mlvNeed)
        assertFalse(failCheck.ok)
        assertTrue(failCheck.message.contains("Insufficient storage"))

        val passCheck = ExportEstimator.checkFreeSpace(bothNeed + 64L * 1024L * 1024L, bothNeed)
        assertTrue(passCheck.ok)
    }
}
