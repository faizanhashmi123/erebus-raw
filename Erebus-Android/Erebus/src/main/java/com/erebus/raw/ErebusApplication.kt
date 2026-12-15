/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw

import android.app.Application
import com.erebus.raw.logging.ErebusLogger
import java.io.File

/**
 * Application entry point configuring rotating file logs and a global uncaught-exception handler
 * before any Activity initializes.
 */
class ErebusApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val logsDir = getExternalFilesDir("logs") ?: File(filesDir, "logs")
        ErebusLogger.init(logsDir)
        ErebusLogger.installGlobalCrashHandler()
    }
}
