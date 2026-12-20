/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.logging

import android.os.Process
import android.os.SystemClock

object StartupTrace {
    fun mark(name: String) {
        val t = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        ErebusLogger.i("Startup", "+${t}ms $name")
    }
}
