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
import org.junit.Assert.assertTrue
import org.junit.Test

class GyroRecorderTest {
    @Test
    fun buildsValidGyroflowHeaderWithRealtimeFlagAndWarning() {
        val okHeader = GcsvFormat.buildHeader(timestampRealtimeOk = true)
        val warnHeader = GcsvFormat.buildHeader(timestampRealtimeOk = false)

        val okLines = okHeader.trimEnd().lines()
        assertEquals("GYROFLOW IMU LOG", okLines[0])
        assertEquals("version,1.3", okLines[1])
        assertEquals("tscale,0.000000001", okLines[5])
        assertEquals("t,gx,gy,gz,ax,ay,az", okLines[8])
        assertTrue(okLines[4].contains("REALTIME"))
        assertTrue(warnHeader.contains("WARNING_timestamp_source_NOT_REALTIME"))
    }

    @Test
    fun formatsStrictlyMonotonicNanosecondSamples() {
        val sb = StringBuilder()
        sb.append(GcsvFormat.buildHeader(timestampRealtimeOk = true))
        var t = 1_000_000_000_000L
        repeat(50) { i ->
            sb.append(GcsvFormat.formatSample(t, 0.01f * i, -0.02f, 0.005f, 0.1f, -0.2f, 9.81f))
            t += 5_000_000L
        }
        val lines = sb.toString().trimEnd().lines()
        assertEquals(59, lines.size)
        val firstSample = lines[9].split(",")
        assertEquals(7, firstSample.size)
        assertEquals(1_000_000_000_000L, firstSample[0].toLong())
        val lastSample = lines.last().split(",")
        assertTrue(lastSample[0].toLong() > firstSample[0].toLong())
    }
}
