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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.erebus.raw.logging.ErebusLogger
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.sin

object GcsvFormat {
    fun buildHeader(timestampRealtimeOk: Boolean, deviceLabel: String = "Erebus_RAW"): String {
        val note = if (timestampRealtimeOk) {
            "timestamp_source=REALTIME"
        } else {
            "WARNING_timestamp_source_NOT_REALTIME"
        }
        return buildString {
            append("GYROFLOW IMU LOG\n")
            append("version,1.3\n")
            append("id,").append(deviceLabel.replace(',', '_')).append('\n')
            append("orientation,XYZ\n")
            append("note,").append(note).append('\n')
            append("tscale,0.000000001\n")
            append("gscale,1.0\n")
            append("ascale,1.0\n")
            append("t,gx,gy,gz,ax,ay,az\n")
        }
    }

    fun formatSample(
        timestampNs: Long,
        gx: Float,
        gy: Float,
        gz: Float,
        ax: Float,
        ay: Float,
        az: Float
    ): String {
        return String.format(
            Locale.US,
            "%d,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f\n",
            timestampNs,
            gx,
            gy,
            gz,
            ax,
            ay,
            az
        )
    }
}

/**
 * Records hardware gyroscope and accelerometer telemetry into Gyroflow-compatible .gcsv format
 * using nanosecond timestamps on CLOCK_BOOTTIME (SensorEvent.timestamp), matching Camera2 REALTIME frames.
 * When FakeCameraSource is active, synthesizes 200Hz IMU samples on SystemClock.elapsedRealtimeNanos().
 */
class GyroRecorder(private val context: Context) : SensorEventListener {
    companion object {
        private const val TAG = "GyroRecorder"
    }

    private val running = AtomicBoolean(false)
    private val sampleCounter = AtomicLong(0L)
    private val writeLock = Any()

    private var sensorManager: SensorManager? = null
    private var gyroSensor: Sensor? = null
    private var accelSensor: Sensor? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var syntheticThread: Thread? = null
    private var writer: BufferedWriter? = null

    @Volatile
    private var lastAx = 0f
    @Volatile
    private var lastAy = 0f
    @Volatile
    private var lastAz = 9.80665f
    private var lastWrittenNs = -1L

    var sampleCount: Long
        get() = sampleCounter.get()
        private set(value) = sampleCounter.set(value)

    fun start(
        outputStream: OutputStream,
        timestampRealtimeOk: Boolean,
        useFakeSynthetic: Boolean
    ) {
        startWithWriter(OutputStreamWriter(outputStream, Charsets.UTF_8), timestampRealtimeOk, useFakeSynthetic)
    }

    fun startWithWriter(
        rawWriter: Writer,
        timestampRealtimeOk: Boolean,
        useFakeSynthetic: Boolean
    ) {
        stop()

        val bw = BufferedWriter(rawWriter, 16384)
        bw.write(GcsvFormat.buildHeader(timestampRealtimeOk))
        bw.flush()

        synchronized(writeLock) {
            writer = bw
            lastWrittenNs = -1L
        }
        sampleCounter.set(0L)
        running.set(true)

        if (!timestampRealtimeOk) {
            ErebusLogger.w(TAG, "Camera2 SENSOR_INFO_TIMESTAMP_SOURCE is NOT REALTIME; gyro sync may drift")
        }

        if (useFakeSynthetic) {
            startSyntheticLoop()
            return
        }

        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || gyro == null) {
            ErebusLogger.w(TAG, "Hardware gyroscope unavailable; no IMU samples will be written")
            return
        }

        sensorManager = sm
        gyroSensor = gyro
        accelSensor = accel

        val ht = HandlerThread("ErebusImuThread").apply { start() }
        val h = Handler(ht.looper)
        sensorThread = ht
        sensorHandler = h

        try {
            accel?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
            sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_FASTEST, h)
            ErebusLogger.i(TAG, "Started hardware IMU capture @ FASTEST (gyro=${gyro.name}, accel=${accel?.name})")
        } catch (sec: SecurityException) {
            ErebusLogger.w(TAG, "FASTEST IMU rate restricted (${sec.message}); falling back to 200Hz (5000us)")
            runCatching { sm.unregisterListener(this) }
            accel?.let { sm.registerListener(this, it, 5000, h) }
            sm.registerListener(this, gyro, 5000, h)
            ErebusLogger.i(TAG, "Started hardware IMU capture @ 200Hz (gyro=${gyro.name}, accel=${accel?.name})")
        }
    }

    private fun startSyntheticLoop() {
        val t = Thread({
            var idx = 0L
            val t0 = SystemClock.elapsedRealtimeNanos()
            while (running.get()) {
                val ts = maxOf(SystemClock.elapsedRealtimeNanos(), t0 + idx * 5_000_000L)
                val sec = (ts - t0) / 1_000_000_000.0
                val gx = (0.04 * sin(sec * 2.0)).toFloat()
                val gy = (-0.02 * cos(sec * 1.4)).toFloat()
                val gz = (0.01 * sin(sec * 3.1)).toFloat()
                writeSample(ts, gx, gy, gz, 0.05f, -0.03f, 9.80665f)
                idx++
                try {
                    Thread.sleep(5L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ErebusFakeImuThread")
        syntheticThread = t
        t.start()
        ErebusLogger.i(TAG, "Started synthetic 200Hz IMU capture on CLOCK_BOOTTIME")
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !running.get()) return
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                lastAx = event.values[0]
                lastAy = event.values[1]
                lastAz = event.values[2]
            }
            Sensor.TYPE_GYROSCOPE -> {
                writeSample(
                    event.timestamp,
                    event.values[0],
                    event.values[1],
                    event.values[2],
                    lastAx,
                    lastAy,
                    lastAz
                )
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun writeSample(
        tsNs: Long,
        gx: Float,
        gy: Float,
        gz: Float,
        ax: Float,
        ay: Float,
        az: Float
    ) {
        synchronized(writeLock) {
            val bw = writer ?: return
            if (!running.get() || tsNs <= lastWrittenNs) return
            lastWrittenNs = tsNs
            try {
                bw.write(GcsvFormat.formatSample(tsNs, gx, gy, gz, ax, ay, az))
                val count = sampleCounter.incrementAndGet()
                if (count % 100L == 0L) {
                    bw.flush()
                }
            } catch (t: Throwable) {
                ErebusLogger.w(TAG, "Failed writing .gcsv sample: ${t.message}")
            }
        }
    }

    fun stop(): Long {
        if (!running.getAndSet(false)) {
            return sampleCounter.get()
        }
        runCatching { sensorManager?.unregisterListener(this) }
        sensorManager = null
        gyroSensor = null
        accelSensor = null

        syntheticThread?.let { t ->
            t.interrupt()
            runCatching { t.join(500L) }
        }
        syntheticThread = null

        sensorThread?.let { ht ->
            ht.quitSafely()
            runCatching { ht.join(500L) }
        }
        sensorThread = null
        sensorHandler = null

        synchronized(writeLock) {
            runCatching {
                writer?.flush()
                writer?.close()
            }
            writer = null
        }
        val written = sampleCounter.get()
        ErebusLogger.i(TAG, "Stopped IMU capture ($written samples written)")
        return written
    }
}
