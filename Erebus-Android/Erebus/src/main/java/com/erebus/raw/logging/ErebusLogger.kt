/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.logging

import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe rotating file logger for field diagnostics and offline debugging.
 */
object ErebusLogger {
    private const val ACTIVE_LOG_NAME = "erebus.log"
    private const val CRASH_NOTICE_NAME = "last_crash.txt"
    private const val DEFAULT_MAX_FILE_BYTES = 1024 * 1024L // 1 MiB per file
    private const val DEFAULT_MAX_FILES = 5

    private val lock = Any()
    private val crashHandlerInstalled = AtomicBoolean(false)
    @Volatile
    private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
    private val dateFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES

    @Volatile
    private var maxFiles: Int = DEFAULT_MAX_FILES

    @Volatile
    private var forwardToAndroidLog: Boolean = true

    fun init(directory: File, maxBytesPerFile: Long = DEFAULT_MAX_FILE_BYTES, maxRotatedFiles: Int = DEFAULT_MAX_FILES) {
        val alreadySame: Boolean
        synchronized(lock) {
            alreadySame = logDir?.absolutePath == directory.absolutePath &&
                maxFileBytes == maxBytesPerFile.coerceAtLeast(1024L) &&
                maxFiles == maxRotatedFiles.coerceAtLeast(1)
            if (!directory.exists()) {
                directory.mkdirs()
            }
            logDir = directory
            maxFileBytes = maxBytesPerFile.coerceAtLeast(1024L)
            maxFiles = maxRotatedFiles.coerceAtLeast(1)
        }
        if (!alreadySame) {
            i("ErebusLogger", "Logger initialized dir=${directory.absolutePath}")
        }
    }

    /**
     * Installs an app-wide uncaught exception handler that records the full stack trace synchronously
     * to the rotating log file and persists a crash marker for next launch, then delegates cleanly.
     */
    fun installGlobalCrashHandler() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        previousUncaughtHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                recordCrash(thread.name, throwable)
            }
            previousUncaughtHandler?.uncaughtException(thread, throwable)
        }
        i("ErebusLogger", "Global uncaught-exception handler installed")
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        val stack = formatThrowable(throwable)
        e("UncaughtException", "FATAL exception on thread '$threadName'", throwable)
        synchronized(lock) {
            val dir = logDir ?: return
            if (!dir.exists() && !dir.mkdirs()) return
            val marker = File(dir, CRASH_NOTICE_NAME)
            val ts = synchronized(dateFormatter) { dateFormatter.format(Date()) }
            val payload = "$ts thread=$threadName\n$stack\n"
            runCatching {
                FileOutputStream(marker, false).use { fos ->
                    fos.write(payload.toByteArray(StandardCharsets.UTF_8))
                    fos.fd.sync()
                }
            }
        }
    }

    fun hasPendingCrashNotice(): Boolean {
        synchronized(lock) {
            val dir = logDir ?: return false
            val marker = File(dir, CRASH_NOTICE_NAME)
            return marker.exists() && marker.length() > 0L
        }
    }

    fun readPendingCrashSummary(): String? {
        synchronized(lock) {
            val dir = logDir ?: return null
            val marker = File(dir, CRASH_NOTICE_NAME)
            if (!marker.exists() || marker.length() == 0L) return null
            return runCatching { marker.readText(StandardCharsets.UTF_8) }.getOrNull()
        }
    }

    fun clearPendingCrashNotice() {
        synchronized(lock) {
            val dir = logDir ?: return
            val marker = File(dir, CRASH_NOTICE_NAME)
            if (marker.exists()) {
                marker.delete()
            }
        }
    }

    internal fun setAndroidLogEnabledForTest(enabled: Boolean) {
        forwardToAndroidLog = enabled
    }

    fun i(tag: String, message: String) {
        writeLine("I", tag, message, null)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        writeLine("W", tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        writeLine("E", tag, message, throwable)
    }

    fun getLogFiles(): List<File> {
        synchronized(lock) {
            val dir = logDir ?: return emptyList()
            if (!dir.exists()) return emptyList()

            val result = mutableListOf<File>()
            for (index in (maxFiles - 1) downTo 1) {
                val rotated = File(dir, "$ACTIVE_LOG_NAME.$index")
                if (rotated.exists() && rotated.length() > 0) {
                    result.add(rotated)
                }
            }
            val active = File(dir, ACTIVE_LOG_NAME)
            if (active.exists() && active.length() > 0) {
                result.add(active)
            }
            return result
        }
    }

    fun exportLogs(output: OutputStream, headerText: String? = null): Int {
        var totalBytes = 0
        synchronized(lock) {
            if (!headerText.isNullOrBlank()) {
                val headerBytes = (headerText.trimEnd() + "\n\n").toByteArray(StandardCharsets.UTF_8)
                output.write(headerBytes)
                totalBytes += headerBytes.size
            }
            val buffer = ByteArray(8192)
            for (file in getLogFiles()) {
                val marker = "=== ${file.name} ===\n".toByteArray(StandardCharsets.UTF_8)
                output.write(marker)
                totalBytes += marker.size
                BufferedInputStream(FileInputStream(file)).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        totalBytes += read
                    }
                }
                output.write('\n'.code)
                totalBytes += 1
            }
            output.flush()
        }
        return totalBytes
    }

    fun clearLogs() {
        synchronized(lock) {
            val dir = logDir ?: return
            for (index in 1 until maxFiles) {
                val f = File(dir, "$ACTIVE_LOG_NAME.$index")
                if (f.exists()) f.delete()
            }
            val active = File(dir, ACTIVE_LOG_NAME)
            if (active.exists()) active.delete()
            val crashMarker = File(dir, CRASH_NOTICE_NAME)
            if (crashMarker.exists()) crashMarker.delete()
        }
    }

    private fun formatThrowable(throwable: Throwable): String {
        val sw = StringWriter()
        PrintWriter(sw).use { pw ->
            throwable.printStackTrace(pw)
            pw.flush()
        }
        return sw.toString().ifBlank { throwable.toString() }
    }

    private fun writeLine(level: String, tag: String, message: String, throwable: Throwable?) {
        if (forwardToAndroidLog) {
            runCatching {
                when (level) {
                    "E" -> Log.e(tag, message, throwable)
                    "W" -> Log.w(tag, message, throwable)
                    else -> Log.i(tag, message)
                }
            }
        }

        synchronized(lock) {
            val dir = logDir ?: return
            if (!dir.exists() && !dir.mkdirs()) return

            val activeFile = File(dir, ACTIVE_LOG_NAME)
            val ts = synchronized(dateFormatter) { dateFormatter.format(Date()) }
            val lineBuilder = StringBuilder(message.length + 64)
            lineBuilder.append(ts)
                .append(" [")
                .append(level)
                .append("] ")
                .append(tag)
                .append(": ")
                .append(message)
                .append('\n')

            if (throwable != null) {
                lineBuilder.append(formatThrowable(throwable))
                if (!lineBuilder.endsWith("\n")) {
                    lineBuilder.append('\n')
                }
            }

            val bytes = lineBuilder.toString().toByteArray(StandardCharsets.UTF_8)
            if (activeFile.exists() && activeFile.length() + bytes.size > maxFileBytes) {
                rotateLocked(dir)
            }

            runCatching {
                FileOutputStream(activeFile, true).use { fos ->
                    fos.write(bytes)
                }
            }
        }
    }

    private fun rotateLocked(dir: File) {
        val oldest = File(dir, "$ACTIVE_LOG_NAME.${maxFiles - 1}")
        if (oldest.exists()) {
            oldest.delete()
        }
        for (i in (maxFiles - 2) downTo 1) {
            val src = File(dir, "$ACTIVE_LOG_NAME.$i")
            val dst = File(dir, "$ACTIVE_LOG_NAME.${i + 1}")
            if (src.exists()) {
                src.renameTo(dst)
            }
        }
        val active = File(dir, ACTIVE_LOG_NAME)
        if (active.exists() && maxFiles > 1) {
            active.renameTo(File(dir, "$ACTIVE_LOG_NAME.1"))
        } else if (active.exists()) {
            active.delete()
        }
    }
}
