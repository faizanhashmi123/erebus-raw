/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.erebus.raw.capability.HighSpeedVideoConfig
import com.erebus.raw.logging.ErebusLogger
import kotlin.math.roundToLong

/**
 * Drives Camera2 constrained high-speed capture sessions (e.g. 1920x1080 @ 60/120 fps)
 * into a GPU SurfaceTexture so LOG VIDEO reaches true 50/60p on phones whose RAW stream
 * hardware caps at 30 fps.
 */
class HighSpeedLogCameraSession(
    private val context: Context,
    private val cameraId: String,
    private val config: HighSpeedVideoConfig,
    private val sharedHandler: Handler? = null,
    private val useConstrainedHighSpeed: Boolean = true,
    private val aeTargetFpsRanges: List<Pair<Int, Int>> = emptyList(),
    private val useUncookedIsp: Boolean = false,
    private val onReady: () -> Unit,
    private val onFailed: (String) -> Unit
) {
    companion object {
        private const val TAG = "HighSpeedCamSession"
    }

    private var ownedThread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var regularSession: CameraCaptureSession? = null
    private var highSpeedSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var outputSurface: Surface? = null
    private var companionEncodeReader: ImageReader? = null
    private var companionEncodeSurface: Surface? = null
    private var onClosedCallback: (() -> Unit)? = null

    @Volatile
    private var closed = false
    @Volatile
    private var autoExposure = true
    @Volatile
    private var iso = 400
    @Volatile
    private var exposureNs = 8_333_333L
    @Volatile
    private var autoFocus = true
    @Volatile
    private var focusDiopters = 0f
    @Volatile
    private var oisEnabled = false
    @Volatile
    private var aeLocked = false
    @Volatile
    private var awbLocked = false
    @Volatile
    private var exposureCompSteps = 0
    @Volatile
    private var flashTorchEnabled = false

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onFailed("Camera permission missing")
            return
        }
        val h = sharedHandler ?: HandlerThread("ErebusHighSpeedCam").also {
            it.start()
            ownedThread = it
        }.let { Handler(it.looper) }
        handler = h

        val surf = Surface(surfaceTexture)
        outputSurface = surf
        // Qualcomm CamX selects PreviewVideoHFRNo3ANoPreview (which disables 3A and leaves ~0.09ms black frames)
        // when SESSION_HIGH_SPEED only has a preview surface. Adding a private USAGE_VIDEO_ENCODE drain
        // ImageReader triggers full PreviewVideoHFR with active AE/AWB/AF and zero codec overhead.
        val encReader = if (useConstrainedHighSpeed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                ImageReader.newInstance(
                    config.width,
                    config.height,
                    ImageFormat.PRIVATE,
                    4,
                    HardwareBuffer.USAGE_VIDEO_ENCODE
                ).apply {
                    setOnImageAvailableListener({ r ->
                        runCatching { r.acquireLatestImage()?.close() }
                    }, h)
                }
            }.onFailure { err ->
                ErebusLogger.w(TAG, "Companion encode ImageReader unavailable: ${err.message}")
            }.getOrNull()
        } else null
        companionEncodeReader = encReader
        companionEncodeSurface = encReader?.surface

        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (mgr == null) {
            onFailed("CameraManager unavailable")
            close()
            return
        }

        h.post {
            if (closed) return@post
            runCatching {
                mgr.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (closed) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            createSession(camera, surf, h)
                        }

                        override fun onClosed(camera: CameraDevice) {
                            if (cameraDevice === camera) cameraDevice = null
                            runCatching { outputSurface?.release() }
                            outputSurface = null
                            runCatching { companionEncodeReader?.close() }
                            companionEncodeReader = null
                            companionEncodeSurface = null
                            onClosedCallback?.invoke()
                            onClosedCallback = null
                            ownedThread?.quitSafely()
                            ownedThread = null
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            val wasClosed = closed
                            closed = true
                            runCatching { camera.close() }
                            if (!wasClosed) {
                                onFailed("High-speed camera disconnected")
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            val wasClosed = closed
                            closed = true
                            runCatching { camera.close() }
                            if (!wasClosed) {
                                onFailed("High-speed camera error ($error)")
                            }
                        }
                    },
                    h
                )
            }.onFailure { err ->
                onFailed("openCamera failed: ${err.message}")
                close()
            }
        }
    }

    fun updateSettings(
        autoExposure: Boolean,
        iso: Int,
        exposureNs: Long,
        autoFocus: Boolean,
        focusDiopters: Float,
        oisEnabled: Boolean,
        aeLocked: Boolean,
        awbLocked: Boolean,
        exposureCompSteps: Int = 0,
        flashTorchEnabled: Boolean = false
    ) {
        if (closed) return
        this.autoExposure = autoExposure
        this.iso = iso
        this.exposureNs = exposureNs
        this.autoFocus = autoFocus
        this.focusDiopters = focusDiopters
        this.oisEnabled = oisEnabled
        this.aeLocked = aeLocked
        this.awbLocked = awbLocked
        this.exposureCompSteps = exposureCompSteps
        this.flashTorchEnabled = flashTorchEnabled
        val dev = cameraDevice ?: return
        val hs = highSpeedSession
        val reg = regularSession
        if (hs == null && reg == null) return
        val surf = outputSurface ?: return
        val h = handler ?: return
        h.post {
            if (!closed && cameraDevice === dev) {
                if (hs != null && highSpeedSession === hs) applyRepeatingBurst(dev, hs, surf, h)
                else if (reg != null && regularSession === reg) applyRegularRepeating(dev, reg, surf, h)
            }
        }
    }

    fun close(onClosed: (() -> Unit)? = null) {
        closed = true
        val h = handler
        if (h == null) {
            onClosed?.invoke()
            return
        }
        h.post {
            closed = true
            val dev = cameraDevice
            onClosedCallback = onClosed
            runCatching { regularSession?.stopRepeating() }
            runCatching { regularSession?.close() }
            regularSession = null
            runCatching { highSpeedSession?.stopRepeating() }
            runCatching { highSpeedSession?.close() }
            highSpeedSession = null
            if (dev != null) {
                runCatching { dev.close() }
            } else {
                runCatching { outputSurface?.release() }
                outputSurface = null
                runCatching { companionEncodeReader?.close() }
                companionEncodeReader = null
                companionEncodeSurface = null
                onClosedCallback?.invoke()
                onClosedCallback = null
                ownedThread?.quitSafely()
                ownedThread = null
            }
        }
    }

    private fun createSession(
        camera: CameraDevice,
        surf: Surface,
        h: Handler,
        allowCompanion: Boolean = true
    ) {
        val usingCompanion = useConstrainedHighSpeed && allowCompanion && companionEncodeSurface != null
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (closed) {
                    runCatching { session.close() }
                    return
                }
                if (useConstrainedHighSpeed) {
                    val hs = session as? CameraConstrainedHighSpeedCaptureSession
                    if (hs == null) {
                        onFailed("Camera did not return high-speed session")
                        return
                    }
                    highSpeedSession = hs
                    if (applyRepeatingBurst(camera, hs, surf, h)) {
                        ErebusLogger.i(TAG, "High-speed variant active: withCompanion=$usingCompanion")
                        onReady()
                    }
                } else {
                    regularSession = session
                    if (applyRegularRepeating(camera, session, surf, h)) {
                        ErebusLogger.i(TAG, "Regular OES variant active: fps=${config.fpsMax}")
                        onReady()
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (!closed && usingCompanion) {
                    ErebusLogger.w(TAG, "Constrained HFR configure with companion surface failed; retrying preview-only")
                    runCatching { companionEncodeReader?.close() }
                    companionEncodeReader = null
                    companionEncodeSurface = null
                    createSession(camera, surf, h, allowCompanion = false)
                    return
                }
                if (!closed) {
                    onFailed("High-speed session configure failed (${config.width}x${config.height}@${config.fpsMax})")
                }
            }
        }

        runCatching {
            val sessionSurfaces = if (usingCompanion) {
                listOfNotNull(surf, companionEncodeSurface)
            } else {
                listOf(surf)
            }
            if (useConstrainedHighSpeed) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val cfg = SessionConfiguration(
                        SessionConfiguration.SESSION_HIGH_SPEED,
                        sessionSurfaces.map { OutputConfiguration(it) },
                        { r -> h.post(r) },
                        stateCallback
                    )
                    camera.createCaptureSession(cfg)
                } else {
                    @Suppress("DEPRECATION")
                    camera.createConstrainedHighSpeedCaptureSession(sessionSurfaces, stateCallback, h)
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val cfg = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        listOf(OutputConfiguration(surf)),
                        { r -> h.post(r) },
                        stateCallback
                    )
                    camera.createCaptureSession(cfg)
                } else {
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(surf), stateCallback, h)
                }
            }
        }.onFailure { err ->
            onFailed("High-speed session creation threw: ${err.message}")
        }
    }

    private fun applyRegularRepeating(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surf: Surface,
        h: Handler
    ): Boolean {
        val candidates = ArrayList<Range<Int>>()
        candidates.add(Range(config.fpsMax, config.fpsMax))
        candidates.add(Range(config.fpsMin, config.fpsMax))
        aeTargetFpsRanges
            .filter { it.second >= config.fpsMax }
            .sortedWith(compareBy<Pair<Int, Int>>({ it.second - config.fpsMax }, { it.second - it.first }))
            .forEach { candidates.add(Range(it.first, it.second)) }
        candidates.add(Range(30, config.fpsMax.coerceAtLeast(30)))
        if (aeTargetFpsRanges.isNotEmpty()) {
            val highest = aeTargetFpsRanges.maxByOrNull { it.second }!!
            candidates.add(Range(highest.first, highest.second))
        }
        val ranges = candidates.distinct()
        for (fpsRange in ranges) {
            val ok = runCatching {
                if (closed) return false
                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                builder.addTarget(surf)
                companionEncodeSurface?.let { builder.addTarget(it) }
                builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (flashTorchEnabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
                )
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                if (autoExposure) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                    runCatching {
                        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCompSteps)
                    }
                } else {
                    val maxPeriodNs = (1_000_000_000.0 / config.fpsMax.coerceAtLeast(30)).roundToLong()
                    val clampedExp = exposureNs.coerceIn(100_000L, maxPeriodNs)
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(50, 6400))
                }
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
                if (autoFocus) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                } else {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceAtLeast(0f))
                }
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (oisEnabled) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
                runCatching {
                    val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                    val chars = mgr?.getCameraCharacteristics(cameraId)
                    val stabModes = chars?.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    val hasEis = stabModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
                    if (hasEis) {
                        builder.set(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        )
                    }
                    // Dial back OEM video oversharpening halos (e.g. Lap var 17k+) while keeping natural ISP detail.
                    val edgeModes = chars?.get(android.hardware.camera2.CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                    when {
                        edgeModes?.contains(CameraMetadata.EDGE_MODE_OFF) == true ->
                            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                        edgeModes?.contains(CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG) == true ->
                            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG)
                    }
                    if (useUncookedIsp) {
                        // Disable OEM scene/effect filters and keep FAST noise reduction (avoids speckled shadow grain
                        // from MINIMAL on indoor high-ISO video). Avoid custom sRGB TonemapCurve which caused crushed shadows.
                        builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF)
                        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
                        val nrModes = chars?.get(android.hardware.camera2.CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                        when {
                            nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) == true ->
                                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                            nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true ->
                                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                        }
                    }
                }
                session.setRepeatingRequest(builder.build(), null, h)
                ErebusLogger.i(TAG, "Standard OES video active: ${config.width}x${config.height} range=[${fpsRange.lower},${fpsRange.upper}]")
                true
            }.onFailure { err ->
                ErebusLogger.w(TAG, "applyRegularRepeating range=$fpsRange failed: ${err.message}")
            }.getOrDefault(false)
            if (ok) return true
        }
        if (!closed) {
            onFailed("Unable to start video at ${config.width}x${config.height}@${config.fpsMax} fps")
        }
        return false
    }

    private fun applyRepeatingBurst(
        camera: CameraDevice,
        session: CameraConstrainedHighSpeedCaptureSession,
        surf: Surface,
        h: Handler
    ): Boolean {
        val ranges = listOf(
            Range(config.fpsMax, config.fpsMax),
            Range(config.fpsMin, config.fpsMax)
        )
        for (fpsRange in ranges) {
            val ok = runCatching {
                if (closed) return false
                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                builder.addTarget(surf)
                companionEncodeSurface?.let { builder.addTarget(it) }
                builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (flashTorchEnabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
                )
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                if (autoExposure) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                    runCatching {
                        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCompSteps)
                    }
                } else {
                    val maxPeriodNs = (1_000_000_000.0 / config.fpsMax.coerceAtLeast(30)).roundToLong()
                    val clampedExp = exposureNs.coerceIn(100_000L, maxPeriodNs)
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(50, 6400))
                }
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
                if (autoFocus) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                } else {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceAtLeast(0f))
                }
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (oisEnabled) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
                val burst = session.createHighSpeedRequestList(builder.build())
                if (closed) return false
                session.setRepeatingBurst(burst, null, h)
                ErebusLogger.i(TAG, "High-speed burst active: ${config.width}x${config.height} range=[${fpsRange.lower},${fpsRange.upper}]")
                true
            }.onFailure { err ->
                ErebusLogger.w(TAG, "applyRepeatingBurst range=$fpsRange failed: ${err.message}")
            }.getOrDefault(false)
            if (closed) return false
            if (ok) return true
        }
        if (!closed) {
            onFailed("Unable to start repeating burst at ${config.fpsMax} fps")
        }
        return false
    }
}
