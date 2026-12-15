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
}
