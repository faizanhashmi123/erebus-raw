package com.erebus.raw.recording

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PreRecordCheckerTest {

    @Test
    fun evaluatesHealthyWarningAndBlockedStates() {
        val ok = PreRecordChecker.evaluate(
            freeBytes = 30L * 1024L * 1024L * 1024L,
            totalBytes = 64L * 1024L * 1024L * 1024L,
            measuredWriteMbPerSec = 420.0,
            estimatedMbPerSec = 180.0,
            batteryPercent = 82,
            batteryTempC = 31.5f,
            isCharging = false,
            thermalStatusCode = PowerManager.THERMAL_STATUS_NONE
        )
        assertEquals(CheckStatus.OK, ok.status)
        assertTrue(ok.warnings.isEmpty())
        assertTrue(ok.blockers.isEmpty())
        assertTrue(ok.estimatedGbPerMin > 10.0)
        assertTrue(ok.remainingSeconds > 150)

        val slowStorage = PreRecordChecker.evaluate(
            freeBytes = 10L * 1024L * 1024L * 1024L,
            totalBytes = 64L * 1024L * 1024L * 1024L,
            measuredWriteMbPerSec = 95.0,
            estimatedMbPerSec = 180.0,
            batteryPercent = 50,
            batteryTempC = 33.0f,
            isCharging = false,
            thermalStatusCode = PowerManager.THERMAL_STATUS_NONE
        )
        assertEquals(CheckStatus.WARNING, slowStorage.status)
        assertTrue(slowStorage.warnings.any { it.contains("bottleneck") })

        val criticalThermal = PreRecordChecker.evaluate(
            freeBytes = 200L * 1024L * 1024L, // < 512 MiB
            totalBytes = 64L * 1024L * 1024L * 1024L,
            measuredWriteMbPerSec = 300.0,
            estimatedMbPerSec = 180.0,
            batteryPercent = 3,
            batteryTempC = 52.0f,
            isCharging = false,
            thermalStatusCode = PowerManager.THERMAL_STATUS_CRITICAL
        )
        assertEquals(CheckStatus.BLOCKED, criticalThermal.status)
        assertTrue(criticalThermal.blockers.size >= 4)
    }

    @Test
    fun benchmarksRealWriteSpeedAndCleansUpTempFile() {
        val dir = Files.createTempDirectory("erebus-bench-test").toFile()
        try {
            val mbPerSec = PreRecordChecker.benchmarkWriteSpeedMbPerSec(dir, totalBytes = 2L * 1024L * 1024L)
            assertTrue("Expected positive measured throughput, got $mbPerSec", mbPerSec > 0.5)
            // Temp probe file must be removed
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun estimatesCompressedLogAndNormalBytesPerSecondAccurately() {
        val autoBitrateBps = LogVideoRecorder.computeTargetBitrate(3840, 2160, 24.0)
        assertTrue(autoBitrateBps in 15_000_000..100_000_000)

        val autoBytesPerSec = LogVideoRecorder.estimateEncodedBytesPerSecond(
            w = 3840,
            h = 2160,
            fps = 24.0,
            requestedBitrateMbps = 0,
            includeAudio = true
        )
        assertEquals((autoBitrateBps + 192_000.0) / 8.0, autoBytesPerSec, 0.5)

        val fixedBytesPerSec = LogVideoRecorder.estimateEncodedBytesPerSecond(
            w = 1920,
            h = 1080,
            fps = 60.0,
            requestedBitrateMbps = 80,
            includeAudio = false
        )
        assertEquals(10_000_000.0, fixedBytesPerSec, 0.1)

        // Verify evaluate() produces realistic multi-minute remaining time for compressed stream
        val rep = PreRecordChecker.evaluate(
            freeBytes = 30L * 1024L * 1024L * 1024L,
            totalBytes = 64L * 1024L * 1024L * 1024L,
            measuredWriteMbPerSec = 400.0,
            estimatedMbPerSec = fixedBytesPerSec / (1024.0 * 1024.0),
            batteryPercent = 80,
            batteryTempC = 32.0f,
            isCharging = false,
            thermalStatusCode = PowerManager.THERMAL_STATUS_NONE
        )
        assertTrue("Expected >3000s remaining at 80 Mbps on 30GB free, got ${rep.remainingSeconds}", rep.remainingSeconds > 3000L)
    }
}
