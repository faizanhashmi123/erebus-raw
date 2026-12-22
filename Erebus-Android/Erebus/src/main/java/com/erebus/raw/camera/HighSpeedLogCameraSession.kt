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
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import com.erebus.raw.capability.HighSpeedVideoConfig
import com.erebus.raw.logging.ErebusLogger
import kotlin.math.abs
import kotlin.math.roundToInt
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
    private val physicalCameraId: String? = null,
    private val onReady: () -> Unit,
    private val onFailed: (String) -> Unit
) {
    companion object {
        private const val TAG = "HighSpeedCamSession"
        private const val TAP_PRIORITY_DURATION_MS = 6_000L
        private const val FACE_METERING_MIN_INTERVAL_MS = 450L
        private const val FACE_LOST_RESET_DELAY_MS = 1_200L
        private const val FACE_MOVE_THRESHOLD_NORM = 0.06f
        private const val FACE_SIZE_CHANGE_THRESHOLD = 0.15f
        private const val TAP_REGION_FRACTION = 0.20f
        private const val TAP_WEIGHT = 1000
        private const val FACE_WEIGHT = 900
        private const val FACE_EXPAND_FACTOR = 1.35f
    }

    private data class CachedCameraCaps(
        val activeArray: Rect?,
        val maxAeRegions: Int,
        val maxAfRegions: Int,
        val hasEis: Boolean,
        val preferredEdgeMode: Int?,
        val preferredNrMode: Int?,
        val faceDetectMode: Int,
        val awbLockSupported: Boolean,
        val aeLockSupported: Boolean,
        val supportsVideoAf: Boolean,
        val supportsAutoAf: Boolean
    )

    private var ownedThread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var regularSession: CameraCaptureSession? = null
    private var highSpeedSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var outputSurface: Surface? = null
    private var companionEncodeReader: ImageReader? = null
    private var companionEncodeSurface: Surface? = null
    private var onClosedCallback: (() -> Unit)? = null
    private var cachedCaps: CachedCameraCaps? = null
    private var activeRegularFpsRange: Range<Int>? = null

    // Tap-to-focus / AE metering state (accessed on camera handler thread)
    private var tapMeteringRect: MeteringRectangle? = null
    private var tapMeterAe: Boolean = true
    private var tapFocusUntilMs: Long = 0L
    private var tapAfOneShotActive: Boolean = false
    private var regularCaptureCallback: CameraCaptureSession.CaptureCallback? = null
    private val resumeContinuousAfRunnable = Runnable {
        if (closed) return@Runnable
        val dev = cameraDevice ?: return@Runnable
        val reg = regularSession ?: return@Runnable
        val surf = outputSurface ?: return@Runnable
        val h = handler ?: return@Runnable
        if (tapAfOneShotActive) {
            tapAfOneShotActive = false
            applyRegularRepeating(dev, reg, surf, h, triggerAfNow = false)
        }
    }

    // Smooth face-priority AE metering state (accessed on camera handler thread only)
    private var activeFaceAeRect: MeteringRectangle? = null
    private var lastFaceCxNorm: Float = -1f
    private var lastFaceCyNorm: Float = -1f
    private var lastFaceSizeNorm: Float = -1f
    private var lastFaceUpdateMs: Long = 0L
    private var lastFaceSeenMs: Long = 0L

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
        cachedCaps = runCatching {
            val physId = physicalCameraId
            val chars = if (!physId.isNullOrBlank()) {
                runCatching { mgr.getCameraCharacteristics(physId) }.getOrNull()
                    ?: mgr.getCameraCharacteristics(cameraId)
            } else {
                mgr.getCameraCharacteristics(cameraId)
            }
            val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            val fdModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            CachedCameraCaps(
                activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
                maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
                hasEis = stabModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                preferredEdgeMode = when {
                    useUncookedIsp && edgeModes?.contains(CameraMetadata.EDGE_MODE_FAST) == true -> CameraMetadata.EDGE_MODE_FAST
                    edgeModes?.contains(CameraMetadata.EDGE_MODE_OFF) == true -> CameraMetadata.EDGE_MODE_OFF
                    edgeModes?.contains(CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG) == true -> CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG
                    else -> null
                },
                preferredNrMode = when {
                    nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) == true -> CameraMetadata.NOISE_REDUCTION_MODE_FAST
                    nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true -> CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    else -> null
                },
                faceDetectMode = if (fdModes?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true) {
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                } else {
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
                },
                awbLockSupported = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: true,
                aeLockSupported = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: true,
                supportsVideoAf = afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) != false,
                supportsAutoAf = afModes?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
            )
        }.onFailure { err ->
            ErebusLogger.w(TAG, "Failed to cache camera characteristics for $cameraId: ${err.message}")
        }.getOrNull()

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
            if (!autoFocus) {
                tapAfOneShotActive = false
                tapMeteringRect = null
                tapFocusUntilMs = 0L
                h.removeCallbacks(resumeContinuousAfRunnable)
            }
            if (!closed && cameraDevice === dev) {
                if (hs != null && highSpeedSession === hs) applyRepeatingBurst(dev, hs, surf, h)
                else if (reg != null && regularSession === reg) applyRegularRepeating(dev, reg, surf, h)
            }
        }
    }

    /**
     * Applies a real tap-to-focus / AE metering region in normalized active-array sensor coordinates [0..1].
     * On regular OES sessions (Quick Share / Standard), also fires a one-shot AF trigger so the lens
     * immediately locks onto the tapped subject before smoothly returning to continuous tracking.
     */
    fun setFocusAndMeteringPoint(
        sensorNormX: Float,
        sensorNormY: Float,
        triggerAf: Boolean = true,
        meterAe: Boolean = true
    ) {
        if (closed) return
        val dev = cameraDevice ?: return
        val hs = highSpeedSession
        val reg = regularSession
        if (hs == null && reg == null) return
        val surf = outputSurface ?: return
        val h = handler ?: return
        val sx = sensorNormX.coerceIn(0f, 1f)
        val sy = sensorNormY.coerceIn(0f, 1f)
        h.post {
            if (closed || cameraDevice !== dev) return@post
            val caps = cachedCaps ?: return@post
            val aa = caps.activeArray ?: return@post
            val rect = buildNormalizedMeteringRect(aa, sx, sy, TAP_REGION_FRACTION, TAP_WEIGHT) ?: return@post
            tapMeteringRect = rect
            tapMeterAe = meterAe
            tapFocusUntilMs = SystemClock.elapsedRealtime() + TAP_PRIORITY_DURATION_MS
            val shouldTriggerAf = triggerAf && autoFocus && caps.maxAfRegions > 0
            tapAfOneShotActive = shouldTriggerAf && caps.supportsAutoAf
            h.removeCallbacks(resumeContinuousAfRunnable)
            if (tapAfOneShotActive) {
                h.postDelayed(resumeContinuousAfRunnable, TAP_PRIORITY_DURATION_MS)
            }
            // Clear stale face AE rect so the user's explicit tap takes immediate priority.
            activeFaceAeRect = null
            lastFaceCxNorm = -1f
            lastFaceCyNorm = -1f
            lastFaceSizeNorm = -1f
            if (reg != null && regularSession === reg) {
                applyRegularRepeating(dev, reg, surf, h, triggerAfNow = shouldTriggerAf)
            } else if (hs != null && highSpeedSession === hs) {
                applyRepeatingBurst(dev, hs, surf, h)
            }
        }
    }

    fun clearFocusAndMeteringPoint() {
        if (closed) return
        val dev = cameraDevice ?: return
        val reg = regularSession
        val hs = highSpeedSession
        val surf = outputSurface ?: return
        val h = handler ?: return
        h.post {
            if (closed || cameraDevice !== dev) return@post
            if (tapMeteringRect == null && !tapAfOneShotActive) return@post
            tapMeteringRect = null
            tapFocusUntilMs = 0L
            tapAfOneShotActive = false
            h.removeCallbacks(resumeContinuousAfRunnable)
            if (reg != null && regularSession === reg) applyRegularRepeating(dev, reg, surf, h)
            else if (hs != null && highSpeedSession === hs) applyRepeatingBurst(dev, hs, surf, h)
        }
    }

    private fun buildNormalizedMeteringRect(
        aa: Rect,
        sx: Float,
        sy: Float,
        fraction: Float,
        weight: Int
    ): MeteringRectangle? {
        val aw = aa.width()
        val ah = aa.height()
        if (aw <= 1 || ah <= 1) return null
        val rw = (aw * fraction).roundToInt().coerceAtLeast(8)
        val rh = (ah * fraction).roundToInt().coerceAtLeast(8)
        val cx = aa.left + (aw * sx).roundToInt()
        val cy = aa.top + (ah * sy).roundToInt()
        val left = (cx - rw / 2).coerceIn(aa.left, aa.right - 1)
        val top = (cy - rh / 2).coerceIn(aa.top, aa.bottom - 1)
        val right = (cx + rw / 2).coerceIn(left + 1, aa.right)
        val bottom = (cy + rh / 2).coerceIn(top + 1, aa.bottom)
        return MeteringRectangle(Rect(left, top, right, bottom), weight.coerceIn(1, 1000))
    }

    private fun buildExpandedFaceMeteringRect(aa: Rect, faceBounds: Rect): MeteringRectangle? {
        val aw = aa.width()
        val ah = aa.height()
        if (aw <= 1 || ah <= 1) return null
        val fw = faceBounds.width()
        val fh = faceBounds.height()
        if (fw <= 4 || fh <= 4) return null
        val cx = faceBounds.centerX()
        val cy = faceBounds.centerY()
        val halfW = ((fw * FACE_EXPAND_FACTOR) * 0.5f).roundToInt().coerceAtLeast(aw / 16)
        val halfH = ((fh * FACE_EXPAND_FACTOR) * 0.5f).roundToInt().coerceAtLeast(ah / 16)
        val left = (cx - halfW).coerceIn(aa.left, aa.right - 1)
        val top = (cy - halfH).coerceIn(aa.top, aa.bottom - 1)
        val right = (cx + halfW).coerceIn(left + 1, aa.right)
        val bottom = (cy + halfH).coerceIn(top + 1, aa.bottom)
        return MeteringRectangle(Rect(left, top, right, bottom), FACE_WEIGHT)
    }

    private fun handleRegularCaptureResult(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surf: Surface,
        h: Handler,
        result: TotalCaptureResult
    ) {
        if (closed || !useUncookedIsp || cameraDevice !== camera || regularSession !== session) return
        val caps = cachedCaps ?: return
        if (caps.faceDetectMode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF || caps.maxAeRegions <= 0) return
        val aa = caps.activeArray ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < tapFocusUntilMs) return
        if (!autoExposure || aeLocked) {
            if (activeFaceAeRect != null) {
                activeFaceAeRect = null
                lastFaceCxNorm = -1f
                lastFaceCyNorm = -1f
                lastFaceSizeNorm = -1f
            }
            return
        }
        val faces = result.get(CaptureResult.STATISTICS_FACES)
        if (faces == null || faces.isEmpty()) {
            // Hold face metering briefly so blinks/turns don't make exposure pump.
            if (activeFaceAeRect != null && (now - lastFaceSeenMs) >= FACE_LOST_RESET_DELAY_MS &&
                (now - lastFaceUpdateMs) >= FACE_METERING_MIN_INTERVAL_MS
            ) {
                activeFaceAeRect = null
                lastFaceCxNorm = -1f
                lastFaceCyNorm = -1f
                lastFaceSizeNorm = -1f
                lastFaceUpdateMs = now
                applyRegularRepeating(camera, session, surf, h)
            }
            return
        }
        var best = faces[0]
        var bestArea = best.bounds.width().toLong() * best.bounds.height().toLong()
        for (i in 1 until faces.size) {
            val f = faces[i]
            val area = f.bounds.width().toLong() * f.bounds.height().toLong()
            if (area > bestArea) {
                best = f
                bestArea = area
            }
        }
        val b = best.bounds
        val aw = aa.width().coerceAtLeast(1).toFloat()
        val ah = aa.height().coerceAtLeast(1).toFloat()
        val cxNorm = (b.centerX() - aa.left) / aw
        val cyNorm = (b.centerY() - aa.top) / ah
        val sizeNorm = (b.width().toFloat() * b.height().toFloat()) / (aw * ah)
        if (sizeNorm < 0.002f) return
        lastFaceSeenMs = now
        if ((now - lastFaceUpdateMs) < FACE_METERING_MIN_INTERVAL_MS) return

        val movedEnough = lastFaceCxNorm < 0f ||
            abs(cxNorm - lastFaceCxNorm) > FACE_MOVE_THRESHOLD_NORM ||
            abs(cyNorm - lastFaceCyNorm) > FACE_MOVE_THRESHOLD_NORM
        val resizedEnough = lastFaceSizeNorm <= 0f ||
            abs(sizeNorm - lastFaceSizeNorm) / lastFaceSizeNorm > FACE_SIZE_CHANGE_THRESHOLD
        if (!movedEnough && !resizedEnough) return

        val nextRect = buildExpandedFaceMeteringRect(aa, b) ?: return
        activeFaceAeRect = nextRect
        lastFaceCxNorm = cxNorm
        lastFaceCyNorm = cyNorm
        lastFaceSizeNorm = sizeNorm
        lastFaceUpdateMs = now
        applyRegularRepeating(camera, session, surf, h)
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
            h.removeCallbacks(resumeContinuousAfRunnable)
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
        allowCompanion: Boolean = true,
        allowPhysicalId: Boolean = true
    ) {
        val usingCompanion = useConstrainedHighSpeed && allowCompanion && companionEncodeSurface != null
        val usingPhysicalId = !useConstrainedHighSpeed && allowPhysicalId && !physicalCameraId.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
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
                        ErebusLogger.i(TAG, "Regular OES variant active: fps=${config.fpsMax} cam=$cameraId phys=${if (usingPhysicalId) physicalCameraId else "none"}")
                        onReady()
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (!closed && usingPhysicalId) {
                    ErebusLogger.w(TAG, "Regular OES configure with physicalCameraId=$physicalCameraId failed; retrying logical camera $cameraId")
                    createSession(camera, surf, h, allowCompanion = allowCompanion, allowPhysicalId = false)
                    return
                }
                if (!closed && usingCompanion) {
                    ErebusLogger.w(TAG, "Constrained HFR configure with companion surface failed; retrying preview-only")
                    runCatching { companionEncodeReader?.close() }
                    companionEncodeReader = null
                    companionEncodeSurface = null
                    createSession(camera, surf, h, allowCompanion = false, allowPhysicalId = allowPhysicalId)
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
                    val outCfg = OutputConfiguration(surf).apply {
                        if (usingPhysicalId) {
                            runCatching { setPhysicalCameraId(physicalCameraId) }
                                .onFailure { ErebusLogger.w(TAG, "setPhysicalCameraId($physicalCameraId) unsupported: ${it.message}") }
                        }
                        // TODO(hlg10-stream): Real camera-to-encoder HLG10 capture is intentionally
                        // NOT enabled yet (cannot be verified on OnePlus 9R, which exposes no HLG10
                        // dynamic range profile). When enabling on an API 33+ HLG10 device:
                        //   1. Call setDynamicRangeProfile(DynamicRangeProfiles.HLG10) here when
                        //      Apple HDR is active and cachedCaps confirms HLG10 support.
                        //   2. Bypass decodeRec709 -> REC709_TO_REC2020 -> hlgOetfChannel() in
                        //      ErebusRawGlRenderer.OES_FRAGMENT_SHADER so the HLG buffer is not
                        //      double-encoded.
                    }
                    val cfg = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        listOf(outCfg),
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

    private fun buildRegularRequestBuilder(
        camera: CameraDevice,
        surf: Surface,
        fpsRange: Range<Int>,
        caps: CachedCameraCaps?,
        afTrigger: Int = CaptureRequest.CONTROL_AF_TRIGGER_IDLE
    ): CaptureRequest.Builder {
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
            if (caps?.aeLockSupported != false) {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            }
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
        if (caps?.awbLockSupported != false) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
        }
        val tapActive = tapMeteringRect != null && SystemClock.elapsedRealtime() < tapFocusUntilMs
        val effectiveTapRect = if (tapActive) tapMeteringRect else null
        if (effectiveTapRect != null && autoFocus && (caps?.maxAfRegions ?: 0) > 0) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(effectiveTapRect))
        }
        val aeRect = when {
            !autoExposure || aeLocked || (caps?.maxAeRegions ?: 0) <= 0 -> null
            effectiveTapRect != null && tapMeterAe -> effectiveTapRect
            useUncookedIsp -> activeFaceAeRect
            else -> null
        }
        if (aeRect != null) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRect))
        }
        if (autoFocus) {
            val useAutoAf = tapAfOneShotActive && caps?.supportsAutoAf == true
            val afMode = when {
                useAutoAf -> CameraMetadata.CONTROL_AF_MODE_AUTO
                caps?.supportsVideoAf != false -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else -> CameraMetadata.CONTROL_AF_MODE_AUTO
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, afTrigger)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceAtLeast(0f))
        }
        // Strictly follow the user's stabilization setting and NEVER turn on both OIS and EIS
        // simultaneously (some Camera2 HALs conflict/wobble when both are enabled).
        val useEis = oisEnabled && (caps?.hasEis == true)
        val useOis = oisEnabled && !useEis
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (useOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
        if (caps?.hasEis == true) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (useEis) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }
        // Quick Share uses EDGE_MODE_FAST (A/B/C winner: 4.2x sharper than OFF with 0 GPU cost & no halos).
        caps?.preferredEdgeMode?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
        if (useUncookedIsp) {
            // Disable OEM scene/effect filters and keep FAST noise reduction (avoids speckled shadow grain
            // from MINIMAL on indoor high-ISO video). Avoid custom sRGB TonemapCurve which caused crushed shadows.
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
            caps?.preferredNrMode?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            if (caps != null && caps.faceDetectMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, caps.faceDetectMode)
            }
        }
        return builder
    }

    private fun applyRegularRepeating(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surf: Surface,
        h: Handler,
        triggerAfNow: Boolean = false
    ): Boolean {
        val caps = cachedCaps
        val existingRange = activeRegularFpsRange
        val ranges: List<Range<Int>> = if (existingRange != null) {
            listOf(existingRange)
        } else {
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
            candidates.distinct()
        }
        val callback: CameraCaptureSession.CaptureCallback? = if (
            useUncookedIsp && caps != null &&
            caps.faceDetectMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF &&
            caps.maxAeRegions > 0
        ) {
            regularCaptureCallback ?: object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    cbSession: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    handleRegularCaptureResult(camera, cbSession, surf, h, result)
                }
            }.also { regularCaptureCallback = it }
        } else null
        for (fpsRange in ranges) {
            val ok = runCatching {
                if (closed) return false
                val builder = buildRegularRequestBuilder(camera, surf, fpsRange, caps)
                session.setRepeatingRequest(builder.build(), callback, h)
                if (triggerAfNow) {
                    runCatching {
                        // Cancel any prior AF lock before firing START under AF_MODE_AUTO so the lens
                        // motor actually scans to the tapped object on Qualcomm/Samsung/Pixel HALs.
                        val cancelBuilder = buildRegularRequestBuilder(
                            camera, surf, fpsRange, caps,
                            afTrigger = CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                        )
                        session.capture(cancelBuilder.build(), null, h)
                        val trigBuilder = buildRegularRequestBuilder(
                            camera, surf, fpsRange, caps,
                            afTrigger = CaptureRequest.CONTROL_AF_TRIGGER_START
                        )
                        session.capture(trigBuilder.build(), null, h)
                        ErebusLogger.i(TAG, "Tap-to-focus AF scan started (autoAf=$tapAfOneShotActive)")
                    }.onFailure { err ->
                        ErebusLogger.w(TAG, "One-shot AF trigger failed: ${err.message}")
                    }
                }
                if (existingRange == null) {
                    activeRegularFpsRange = fpsRange
                    ErebusLogger.i(
                        TAG,
                        "Standard OES video active: ${config.width}x${config.height} range=[${fpsRange.lower},${fpsRange.upper}] " +
                            "edge=${caps?.preferredEdgeMode ?: -1} faceDetect=${if (callback != null) "SIMPLE" else "OFF"} aeRegions=${caps?.maxAeRegions ?: 0} afRegions=${caps?.maxAfRegions ?: 0}"
                    )
                }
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
                val caps = cachedCaps
                val useEis = oisEnabled && (caps?.hasEis == true)
                val useOis = oisEnabled && !useEis
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (useOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
                if (caps?.hasEis == true) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        if (useEis) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    )
                }
                val tapActive = tapMeteringRect != null && SystemClock.elapsedRealtime() < tapFocusUntilMs
                if (tapActive) {
                    val rect = tapMeteringRect!!
                    if (autoFocus && (caps?.maxAfRegions ?: 0) > 0) {
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    }
                    if (autoExposure && !aeLocked && (caps?.maxAeRegions ?: 0) > 0) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    }
                }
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
