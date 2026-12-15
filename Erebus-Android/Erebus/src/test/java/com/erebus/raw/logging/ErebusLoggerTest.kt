package com.erebus.raw.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class ErebusLoggerTest {

    @Test
    fun writesRotatesAndExportsLogs() {
        val dir = Files.createTempDirectory("erebus-log-test").toFile()
        try {
            ErebusLogger.setAndroidLogEnabledForTest(false)
            ErebusLogger.init(dir, maxBytesPerFile = 1024L, maxRotatedFiles = 3)
            // 20 lines * ~110 bytes = ~2200 bytes -> rotates into .1, .2 and keeps Line 0 in oldest archive
            for (i in 0 until 20) {
                ErebusLogger.i("TestTag", "Line $i with deterministic payload to exceed 1KiB threshold cleanly")
            }

            val files = ErebusLogger.getLogFiles()
            assertTrue("Expected rotated files, found ${files.map { it.name }}", files.size in 2..3)
            assertEquals("erebus.log", files.last().name)

            val baos = ByteArrayOutputStream()
            val written = ErebusLogger.exportLogs(baos, "Device: Test")
            assertTrue(written > 100)
            val exported = baos.toString("UTF-8")
            assertTrue(exported.contains("Device: Test"))
            assertTrue(exported.contains("Line 0"))
            assertTrue(exported.contains("Line 19"))

            // Overflow beyond maxRotatedFiles * maxFileBytes purges oldest log without growing unbounded
            for (i in 20 until 80) {
                ErebusLogger.i("TestTag", "Line $i with deterministic payload to exceed 1KiB threshold cleanly")
            }
            assertEquals(3, ErebusLogger.getLogFiles().size)

            ErebusLogger.clearLogs()
            assertTrue(ErebusLogger.getLogFiles().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun recordsUncaughtCrashWithFullStackAndNoticePersistence() {
        val dir = Files.createTempDirectory("erebus-crash-test").toFile()
        try {
            ErebusLogger.setAndroidLogEnabledForTest(false)
            ErebusLogger.init(dir, maxBytesPerFile = 64 * 1024L, maxRotatedFiles = 2)
            assertTrue(!ErebusLogger.hasPendingCrashNotice())

            val exception = IllegalArgumentException("Simulated EI coerceIn crash")
            ErebusLogger.recordCrash("main", exception)

            assertTrue(ErebusLogger.hasPendingCrashNotice())
            val summary = ErebusLogger.readPendingCrashSummary().orEmpty()
            assertTrue(summary.contains("Simulated EI coerceIn crash"))
            assertTrue(summary.contains("recordsUncaughtCrashWithFullStackAndNoticePersistence"))

            val baos = ByteArrayOutputStream()
            ErebusLogger.exportLogs(baos, "CrashTest")
            val exported = baos.toString("UTF-8")
            assertTrue(exported.contains("FATAL exception on thread 'main'"))
            assertTrue(exported.contains("IllegalArgumentException: Simulated EI coerceIn crash"))

            ErebusLogger.clearPendingCrashNotice()
            assertTrue(!ErebusLogger.hasPendingCrashNotice())
        } finally {
            dir.deleteRecursively()
        }
    }
}
