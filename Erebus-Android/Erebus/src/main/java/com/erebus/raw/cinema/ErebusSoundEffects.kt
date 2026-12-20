/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.cinema

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zero-asset synthesized mechanical leaf-shutter and tactile dial-tick audio feedback.
 * Safe against headless/no-audio environments and silent ringer modes.
 */
class ErebusSoundEffects(context: Context) {

    @Volatile
    var enabled: Boolean = true

    private val appContext: Context = context.applicationContext
    @Volatile
    private var audioManager: AudioManager? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ErebusSoundFx").apply { isDaemon = true }
    }
    private val released = AtomicBoolean(false)

    @Volatile private var shutterPcm: ShortArray? = null
    @Volatile private var tickPcm: ShortArray? = null
    @Volatile private var recordStartPcm: ShortArray? = null

    fun playShutterClick(anchor: View? = null) {
        triggerHaptic(anchor, HapticFeedbackConstants.CONTEXT_CLICK)
        playLazy { shutterPcm ?: synthesizeLeafShutterClick(44_100).also { shutterPcm = it } }
    }

    fun playRecordCue(anchor: View? = null) {
        triggerHaptic(anchor, HapticFeedbackConstants.LONG_PRESS)
        playLazy { recordStartPcm ?: synthesizeRecordTone(44_100).also { recordStartPcm = it } }
    }

    fun playTick(anchor: View? = null) {
        triggerHaptic(anchor, HapticFeedbackConstants.CLOCK_TICK)
        playLazy { tickPcm ?: synthesizeDialTick(44_100).also { tickPcm = it } }
    }

    fun release() {
        released.set(true)
        executor.shutdownNow()
    }

    private fun triggerHaptic(anchor: View?, constant: Int) {
        anchor?.performHapticFeedback(constant)
    }

    private fun isAudioAllowed(): Boolean {
        if (!enabled || released.get()) return false
        val am = audioManager ?: runCatching {
            appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()?.also { audioManager = it } ?: return false
        return am.ringerMode == AudioManager.RINGER_MODE_NORMAL
    }

    private fun playLazy(provider: () -> ShortArray) {
        if (!isAudioAllowed()) return
        runCatching {
            executor.execute {
                if (released.get() || !isAudioAllowed()) return@execute
                val samples = provider()
                var track: AudioTrack? = null
                try {
                    val bytes = samples.size * 2
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(44_100)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(bytes)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(samples, 0, samples.size)
                    track.play()
                    // Allow HAL output buffer to fully drain before stopping/releasing AudioTrack
                    Thread.sleep((samples.size * 1000L / 44_100L) + 180L)
                } catch (_: Throwable) {
                } finally {
                    runCatching {
                        track?.stop()
                        track?.release()
                    }
                }
            }
        }
    }

    private fun synthesizeLeafShutterClick(sampleRate: Int): ShortArray {
        val durMs = 26
        val count = sampleRate * durMs / 1000
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            // Crisp two-stage mechanical transient (blade open + dampened seat at 11ms)
            val env1 = exp(-t * 360.0)
            val s1 = sin(2.0 * PI * 1950.0 * t) * 0.55 + sin(2.0 * PI * 4200.0 * t) * 0.35
            val t2 = t - 0.011
            val s2 = if (t2 > 0.0) {
                exp(-t2 * 420.0) * (sin(2.0 * PI * 1350.0 * t2) * 0.45 + sin(2.0 * PI * 3100.0 * t2) * 0.25)
            } else 0.0
            val sample = ((env1 * s1 + s2) * 0.42 * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = sample.toShort()
        }
        return out
    }

    private fun synthesizeRecordTone(sampleRate: Int): ShortArray {
        val durMs = 22
        val count = sampleRate * durMs / 1000
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            val env = exp(-t * 280.0)
            val wave = sin(2.0 * PI * 1480.0 * t) * 0.6 + sin(2.0 * PI * 2960.0 * t) * 0.28
            out[i] = ((env * wave) * 0.35 * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }

    private fun synthesizeDialTick(sampleRate: Int): ShortArray {
        val durMs = 6
        val count = sampleRate * durMs / 1000
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / sampleRate
            val env = exp(-t * 950.0)
            val wave = sin(2.0 * PI * 2600.0 * t)
            out[i] = ((env * wave) * 0.24 * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }
}
