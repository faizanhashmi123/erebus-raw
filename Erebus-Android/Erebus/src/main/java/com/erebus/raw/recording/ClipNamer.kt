/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import android.content.Context
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cinema camera-style clip naming generator: `A001_C001_<MMDD><xx>`.
 */
object ClipNamer {
    private const val PREFS_NAME = "erebus_clip_namer"
    private const val KEY_REEL = "reel_number"
    private const val KEY_CLIP = "clip_number"
    private const val SUFFIX_ALPHABET = "0123456789abcdefghjkmnpqrstuvwxyz"
    private val rng = SecureRandom()

    fun formatClipName(
        reelNumber: Int,
        clipNumber: Int,
        date: Date = Date(),
        suffix: String? = null
    ): String {
        val reel = reelNumber.coerceIn(1, 999)
        val clip = clipNumber.coerceIn(1, 999)
        val mmdd = SimpleDateFormat("MMdd", Locale.US).format(date)
        val tag = suffix ?: randomSuffix()
        return String.format(Locale.US, "A%03d_C%03d_%s%s", reel, clip, mmdd, tag)
    }

    fun nextClipName(context: Context, existingNames: Set<String> = emptySet(), existingDir: File? = null): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var reel = prefs.getInt(KEY_REEL, 1).coerceIn(1, 999)
        var clip = prefs.getInt(KEY_CLIP, 1).coerceIn(1, 999)

        val taken = existingNames.toMutableSet()
        existingDir?.listFiles()?.forEach { f ->
            taken.add(f.nameWithoutExtension)
        }

        val now = Date()
        var candidate = formatClipName(reel, clip, now)
        var guard = 0
        while (taken.any { it.startsWith(candidate.substring(0, 9)) } && guard < 1000) {
            clip++
            if (clip > 999) {
                clip = 1
                reel = (reel % 999) + 1
            }
            candidate = formatClipName(reel, clip, now)
            guard++
        }

        // Advance stored counter for next take
        var nextClip = clip + 1
        var nextReel = reel
        if (nextClip > 999) {
            nextClip = 1
            nextReel = (reel % 999) + 1
        }
        prefs.edit()
            .putInt(KEY_REEL, nextReel)
            .putInt(KEY_CLIP, nextClip)
            .apply()

        return candidate
    }

    fun peekNextClipNumber(context: Context): Pair<Int, Int> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val reel = prefs.getInt(KEY_REEL, 1).coerceIn(1, 999)
        val clip = prefs.getInt(KEY_CLIP, 1).coerceIn(1, 999)
        return reel to clip
    }

    private fun randomSuffix(): String {
        val c1 = SUFFIX_ALPHABET[rng.nextInt(SUFFIX_ALPHABET.length)]
        val c2 = SUFFIX_ALPHABET[rng.nextInt(SUFFIX_ALPHABET.length)]
        return "$c1$c2"
    }
}
