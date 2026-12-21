/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import com.erebus.raw.capability.CameraDeviceCapability
import com.erebus.raw.logging.ErebusLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class CameraControlParams(
    val autoExposure: Boolean = true,
    val iso: Int = 400,
    val exposureNs: Long = 30_000_000L,
    val fps: Double = 24.0,
    val autoWb: Boolean = true,
    val recordingAwbLocked: Boolean = false,
    val autoFocus: Boolean = true,
    val afLocked: Boolean = false,
    val focusDiopters: Float = 0f,
    val focusForVideo: Boolean = true,
    val aeLocked: Boolean = false,
    val oisEnabled: Boolean = true,
    val exposureCompSteps: Int = 0,
    val screenOrientationCode: Int = 0,
    val focusRegionNormX: Float = -1f,
    val focusRegionNormY: Float = -1f,
    val tapRegionCwRotationDeg: Int = 0,
    val flashTorchEnabled: Boolean = false,
    val enableFaceDetect: Boolean = false
)

/**
 * Serialized single-HandlerThread Camera2 controller backing RAW capture & fast lens switching:
 * - Waits strictly for CameraDevice.StateCallback.onClosed before opening another device
 * - Switches between physical sub-sensors of a logical multi-camera via setPhysicalCameraId
 * - Reuses the native C++ AImageReader + RawBufferManager memory pool when (w, h, format) matches
 * - Coalesces rapid taps to only the last requested lens once STREAMING
 * - Enforces a 3-second first-frame watchdog with 1 automatic retry before surfacing error UI
 */
class HardwareRawCameraController(
    private val context: Context,
    private val onPipelinePrepared: (NativeCamera, LensSwitchTarget) -> Unit,
    private val onFirstFrameReady: (LensSwitchTarget, LensSwitchTimingSample) -> Unit,
    private val onSwitchStarted: (LensSwitchTarget) -> Unit,
    private val onFatalCameraError: (String) -> Unit,
    private val onExposureUpdate: (iso: Int, exposureNs: Long, focusDiopters: Float) -> Unit,
    private val onNativeFrameAvailable: () -> Unit,
    private val onFaceUpdate: ((valid: Boolean, cx: Float, cy: Float, rx: Float, ry: Float) -> Unit)? = null
) {
    companion object {
        private const val TAG = "ErebusLens"
        private const val WATCHDOG_TIMEOUT_MS = 3000L
        private const val DEFAULT_RING_MEM_BYTES = 1024L * 1024L * 1024L
    }

    private val cameraThread = HandlerThread("ErebusCameraOps").apply { start() }
    val cameraHandler = Handler(cameraThread.looper)
    private val handlerExecutor = Executor { runnable ->
        if (cameraThread.isAlive) {
            runCatching { cameraHandler.post(runnable) }
        }
    }

    private val cameraManager: CameraManager? =
        runCatching { context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager }.getOrNull()

    private val stateMachine = LensSwitchStateMachine()

    // Cached capability map & open state (accessed ONLY on cameraHandler)
    private var cachedCapsById: Map<String, CameraDeviceCapability> = emptyMap()
    private var activeNativeCamera: NativeCamera? = null
    private var activeDevice: CameraDevice? = null
    private var activeDeviceId: String? = null
    private var activeSession: CameraCaptureSession? = null
    private var activeRawSurface: Surface? = null
    private var activeReusedReader: Boolean = false
    private var fallbackDummyTexture: SurfaceTexture? = null
    private var fallbackDummySurface: Surface? = null
    private var needFallbackPreviewStream: Boolean = false

    private var controlParams = CameraControlParams()
    private var memoryBudgetBytes: Long = DEFAULT_RING_MEM_BYTES

    // Phase timing state (confined to cameraHandler)
    private var fromIdForTiming: String = "none"
    private var switchModeForTiming: String = "cold"
    private var tSwitchStartMs: Long = 0L
    private var tCloseDoneMs: Long = 0L
    private var tOpenDoneMs: Long = 0L
    private var tPrepareDoneMs: Long = 0L
    private var tConfigureDoneMs: Long = 0L
    private var awaitFirstFrame: Boolean = false

    // Pre-allocated scratch buffers on cameraHandler to minimize GC per frame
    private var shadingScratch = FloatArray(1)
    private var noiseScratch = DoubleArray(8)
    private val faceNormScratch = FloatArray(16)
    private val faceDetectSupportedCache = HashMap<String, Boolean>()
    private val autoAfSupportedCache = HashMap<String, Boolean>()
    private val activeArrayRectCache = HashMap<String, Rect>()
    private var tapAfOneShotActive: Boolean = false
    private var tapFocusHoldUntilMs: Long = 0L
    private val resumeContinuousAfRunnable = Runnable {
        if (tapAfOneShotActive) {
            tapAfOneShotActive = false
            tapFocusHoldUntilMs = 0L
            if (stateMachine.state == CameraSwitchState.STREAMING) {
                applyRepeatingRequestOnHandler(triggerAfNow = false)
            }
        }
    }

    private var activeSessionGeneration: Long = 0L
    private var watchdogGeneration: Long = 0L

    private val watchdogRunnable = Runnable {
        val currentState = stateMachine.state
        if (currentState != CameraSwitchState.IDLE && awaitFirstFrame) {
            val target = stateMachine.inflightTarget ?: stateMachine.activeTarget
            ErebusLogger.w(TAG, "Watchdog (${WATCHDOG_TIMEOUT_MS}ms): no first frame in state=$currentState target=${target?.cameraId}")
            Log.w(TAG, "Watchdog (${WATCHDOG_TIMEOUT_MS}ms): no first frame in state=$currentState target=${target?.cameraId}")
            handleFailureOnHandler("Camera timed out waiting for RAW frames on ${target?.roleLabel ?: "sensor"}.", deviceAlreadyGone = false)
        }
    }

    fun updateCachedCapabilities(cameras: List<CameraDeviceCapability>, maxMemoryBytes: Long) {
        val map = cameras.associateBy { it.cameraId }
        cameraHandler.post {
            cachedCapsById = map
            memoryBudgetBytes = maxMemoryBytes
        }
    }

    fun getActiveNativeCamera(): NativeCamera? = activeNativeCamera

    fun requestLens(
        camCap: CameraDeviceCapability,
        roleLabel: String,
        bitsPerPixel: Int,
        requestedWidth: Int,
        requestedHeight: Int,
        controls: CameraControlParams,
        forceReopen: Boolean = false
    ) {
        val pickedFormat = chooseRawFormat(camCap, bitsPerPixel, requestedWidth, requestedHeight)
        val target = LensSwitchTarget(
            cameraId = camCap.cameraId,
            physicalCameraId = if (camCap.parentLogicalCameraId != null) camCap.cameraId else null,
            parentLogicalCameraId = camCap.parentLogicalCameraId,
            width = pickedFormat.first,
            height = pickedFormat.second,
            rawFormat = pickedFormat.third,
            roleLabel = roleLabel
        )
        cameraHandler.post {
            controlParams = controls
            executeSwitchRequestOnHandler(target, forceReopen)
        }
    }

    fun updateControls(controls: CameraControlParams) {
        cameraHandler.post {
            val prevOrient = controlParams.screenOrientationCode
            controlParams = controls
            if (!controls.autoFocus || controls.afLocked) {
                tapAfOneShotActive = false
                tapFocusHoldUntilMs = 0L
                cameraHandler.removeCallbacks(resumeContinuousAfRunnable)
            }
            if (prevOrient != controls.screenOrientationCode) {
                runCatching {
                    activeNativeCamera?.updateOrientation(
                        NativeCameraBuffer.ScreenOrientation.FromInt(controls.screenOrientationCode)
                    )
                }
            }
            if (stateMachine.state == CameraSwitchState.STREAMING ||
                (stateMachine.state == CameraSwitchState.CONFIGURING && activeSession != null)
            ) {
                applyRepeatingRequestOnHandler(triggerAfNow = false)
            }
        }
    }

    /**
     * Universal Camera2 tap-to-focus sequence: switches repeating request to AF_MODE_AUTO with
     * the tapped AF/AE regions, cancels any stale AF lock, and fires a one-shot AF_TRIGGER_START
     * so the lens motor reliably focuses across all Android HALs before resuming continuous AF.
     */
    fun triggerTapToFocus(controls: CameraControlParams) {
        cameraHandler.post {
            controlParams = controls
            if (controls.autoFocus && !controls.afLocked) {
                tapAfOneShotActive = true
                tapFocusHoldUntilMs = SystemClock.elapsedRealtime() + 6_000L
                cameraHandler.removeCallbacks(resumeContinuousAfRunnable)
                cameraHandler.postDelayed(resumeContinuousAfRunnable, 6_000L)
            } else {
                tapAfOneShotActive = false
                tapFocusHoldUntilMs = 0L
                cameraHandler.removeCallbacks(resumeContinuousAfRunnable)
            }
            if (stateMachine.state == CameraSwitchState.STREAMING ||
                (stateMachine.state == CameraSwitchState.CONFIGURING && activeSession != null)
            ) {
                applyRepeatingRequestOnHandler(triggerAfNow = controls.autoFocus && !controls.afLocked)
            }
        }
    }

    private fun supportsAutoAfMode(cameraId: String): Boolean {
        return autoAfSupportedCache.getOrPut(cameraId) {
            runCatching {
                val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                val modes = mgr?.getCameraCharacteristics(cameraId)
                    ?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                modes?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
            }.getOrDefault(false)
        }
    }

    fun updateAutoWbRecordingLock(locked: Boolean, aWBAutoMode: Boolean) {
        cameraHandler.post {
            controlParams = controlParams.copy(recordingAwbLocked = locked, autoWb = aWBAutoMode)
            runCatching {
                activeNativeCamera?.setAutoWbRecordingLock(locked)
            }
            if (activeSession != null && activeDevice != null) {
                applyRepeatingRequestOnHandler()
            }
        }
    }

    fun stopCameraAsync(keepReusableReader: Boolean = true, onStopped: (() -> Unit)? = null) {
        cameraHandler.post {
            disarmWatchdog()
            awaitFirstFrame = false
            val action = stateMachine.requestStopAll()
            closeCurrentHardwareOnHandler(keepReusableReader = keepReusableReader)
            if (action is SwitchAction.Noop || activeDevice == null) {
                onStopped?.invoke()
            } else {
                // Wait briefly on handler via callback once onClosed runs
                pendingIdleCallback = { onStopped?.invoke() }
            }
        }
    }

    fun stopCameraBlocking(keepReusableReader: Boolean = false, timeoutMs: Long = 1500L) {
        val latch = CountDownLatch(1)
        stopCameraAsync(keepReusableReader = keepReusableReader) {
            latch.countDown()
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    fun shutdown() {
        stopCameraBlocking(keepReusableReader = false, timeoutMs = 1500L)
        cameraHandler.post {
            runCatching { activeNativeCamera?.close() }
            activeNativeCamera = null
            runCatching { fallbackDummySurface?.release() }
            fallbackDummySurface = null
            runCatching { fallbackDummyTexture?.release() }
            fallbackDummyTexture = null
        }
        cameraThread.quitSafely()
    }

    private var pendingIdleCallback: (() -> Unit)? = null

    private fun executeSwitchRequestOnHandler(target: LensSwitchTarget, forceReopen: Boolean) {
        val currentStateBefore = stateMachine.state
        val currentId = stateMachine.activeTarget?.cameraId ?: activeDeviceId ?: "none"
        val action = stateMachine.requestSwitch(target, forceReopen)
        when (action) {
            is SwitchAction.Noop -> {
                if (stateMachine.state == CameraSwitchState.STREAMING && !awaitFirstFrame) {
                    applyRepeatingRequestOnHandler()
                }
            }
            is SwitchAction.Coalesced -> {
                Log.d(TAG, "Busy ($currentStateBefore); coalesced tap -> ${action.pendingTarget.cameraId}")
            }
            is SwitchAction.OpenDevice -> {
                fromIdForTiming = "none"
                switchModeForTiming = "cold"
                tSwitchStartMs = SystemClock.elapsedRealtime()
                tCloseDoneMs = tSwitchStartMs
                onSwitchStarted(action.target)
                armWatchdog()
                openDeviceOnHandler(action.target)
            }
            is SwitchAction.CloseDeviceFirst -> {
                fromIdForTiming = currentId
                switchModeForTiming = "device"
                tSwitchStartMs = SystemClock.elapsedRealtime()
                onSwitchStarted(action.nextTarget)
                armWatchdog()
                closeCurrentHardwareOnHandler(keepReusableReader = true)
            }
            is SwitchAction.ReconfigurePhysical -> {
                fromIdForTiming = currentId
                switchModeForTiming = "physicalId"
                tSwitchStartMs = SystemClock.elapsedRealtime()
                tCloseDoneMs = tSwitchStartMs
                tOpenDoneMs = tSwitchStartMs
                onSwitchStarted(action.target)
                armWatchdog()
                reconfigureExistingDeviceOnHandler(action.target)
            }
            else -> Unit
        }
    }

    private fun armWatchdog() {
        cameraHandler.removeCallbacks(watchdogRunnable)
        watchdogGeneration++
        cameraHandler.postDelayed(watchdogRunnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun disarmWatchdog() {
        cameraHandler.removeCallbacks(watchdogRunnable)
    }

    private fun closeCurrentHardwareOnHandler(keepReusableReader: Boolean) {
        activeSessionGeneration++
        awaitFirstFrame = false

        val sess = activeSession
        activeSession = null
        val dev = activeDevice
        if (dev != null) {
            // Calling dev.close() directly tears down active sessions in CameraService without redundant blocking abort
            if (sess != null) {
                runCatching { sess.stopRepeating() }
            }
            runCatching { dev.close() }
            // Wait for CameraDevice.StateCallback.onClosed before advancing stateMachine
        } else {
            if (sess != null) {
                runCatching { sess.stopRepeating() }
                runCatching { sess.close() }
            }
            runCatching { activeNativeCamera?.stopDirectRawPipeline(keepReusableReader) }
            tCloseDoneMs = SystemClock.elapsedRealtime()
            val action = stateMachine.onDeviceClosed()
            handlePostClosedActionOnHandler(action, keepReusableReader)
        }
    }

    private fun handlePostClosedActionOnHandler(action: SwitchAction, keepReusableReader: Boolean) {
        when (action) {
            is SwitchAction.OpenDevice -> openDeviceOnHandler(action.target)
            is SwitchAction.RetryTarget -> {
                ErebusLogger.w(TAG, "Retrying camera ${action.target.cameraId} after close (${action.reason})")
                armWatchdog()
                openDeviceOnHandler(action.target)
            }
            is SwitchAction.FatalError -> {
                disarmWatchdog()
                LensSwitchTelemetry.record(
                    LensSwitchTimingSample(
                        fromId = fromIdForTiming,
                        toId = action.target?.cameraId ?: "?",
                        mode = switchModeForTiming,
                        closeMs = (tCloseDoneMs - tSwitchStartMs).coerceAtLeast(0L),
                        openMs = 0L,
                        configureMs = 0L,
                        firstFrameMs = 0L,
                        totalMs = (SystemClock.elapsedRealtime() - tSwitchStartMs).coerceAtLeast(0L),
                        reusedImageReader = activeReusedReader,
                        success = false
                    )
                )
                runCatching { activeNativeCamera?.stopDirectRawPipeline(keepReusableReader) }
                onFatalCameraError(action.reason)
            }
            is SwitchAction.EnterIdle -> {
                disarmWatchdog()
                runCatching { activeNativeCamera?.stopDirectRawPipeline(keepReusableReader) }
                pendingIdleCallback?.invoke()
                pendingIdleCallback = null
            }
            else -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun openDeviceOnHandler(target: LensSwitchTarget) {
        val mgr = cameraManager
        if (mgr == null) {
            handleFailureOnHandler("Camera service is unavailable.", deviceAlreadyGone = true)
            return
        }
        val devId = target.openDeviceId
        val openCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                tOpenDoneMs = SystemClock.elapsedRealtime()
                com.erebus.raw.logging.StartupTrace.mark("camera.onOpened")
                activeDevice = camera
                activeDeviceId = devId
                val action = stateMachine.onDeviceOpened()
                if (action is SwitchAction.ConfigureSession) {
                    configureSessionOnHandler(camera, action.target)
                } else {
                    // Closed / cancelled while opening
                    runCatching { camera.close() }
                    activeDevice = null
                    activeDeviceId = null
                }
            }

            override fun onClosed(camera: CameraDevice) {
                if (activeDevice === camera) {
                    activeDevice = null
                    activeDeviceId = null
                }
                tCloseDoneMs = SystemClock.elapsedRealtime()
                runCatching { activeNativeCamera?.stopDirectRawPipeline(true) }
                val action = stateMachine.onDeviceClosed()
                handlePostClosedActionOnHandler(action, keepReusableReader = true)
            }

            override fun onDisconnected(camera: CameraDevice) {
                if (activeDevice === camera) {
                    activeDevice = null
                    activeDeviceId = null
                }
                activeSession = null
                runCatching { camera.close() }
                handleFailureOnHandler("Camera disconnected while active.", deviceAlreadyGone = true)
            }

            override fun onError(camera: CameraDevice, error: Int) {
                val msg = when (error) {
                    ERROR_CAMERA_IN_USE -> "Camera is currently in use by another app."
                    ERROR_MAX_CAMERAS_IN_USE -> "Too many camera sensors open simultaneously."
                    ERROR_CAMERA_DISABLED -> "Camera access was disabled by device policy."
                    ERROR_CAMERA_DEVICE -> "Camera hardware encountered a fatal error."
                    ERROR_CAMERA_SERVICE -> "Android camera service encountered an error."
                    else -> "Camera error ($error)."
                }
                if (activeDevice === camera) {
                    activeDevice = null
                    activeDeviceId = null
                }
                activeSession = null
                runCatching { camera.close() }
                ErebusLogger.e(TAG, "CameraDevice onError($error): $msg")
                handleFailureOnHandler(msg, deviceAlreadyGone = true)
            }
        }

        val ok = runCatching {
            mgr.openCamera(devId, openCallback, cameraHandler)
            true
        }.getOrElse { err ->
            val msg = when (err) {
                is SecurityException -> "Camera permission not granted."
                else -> err.message ?: "Unable to open camera."
            }
            ErebusLogger.e(TAG, "openCamera($devId) threw: ${err.message}", err)
            handleFailureOnHandler(msg, deviceAlreadyGone = true)
            false
        }
        if (!ok) return
    }

    private fun reconfigureExistingDeviceOnHandler(target: LensSwitchTarget) {
        val dev = activeDevice
        if (dev == null) {
            stateMachine.requestStopAll()
            executeSwitchRequestOnHandler(target, forceReopen = true)
            return
        }
        val prevSess = activeSession
        activeSession = null
        if (prevSess != null) {
            runCatching { prevSess.stopRepeating() }
        }
        configureSessionOnHandler(dev, target)
    }

    private fun configureSessionOnHandler(camera: CameraDevice, target: LensSwitchTarget) {
        val camCap = cachedCapsById[target.cameraId]
        if (camCap == null) {
            handleFailureOnHandler("Missing cached capability for ${target.roleLabel}.", deviceAlreadyGone = false)
            return
        }

        val nativeCam = activeNativeCamera ?: NativeCamera(EmptyNativeSessionListener).also {
            activeNativeCamera = it
        }
        nativeCam.setRawFrameAvailableListener {
            onNativeFirstOrNextFrame()
            onNativeFrameAvailable()
        }

        val cm = camCap.colorMatrices
        val reusedFlag = BooleanArray(1)
        val rawSurface = prepareRawSurfaceLocked(nativeCam, camCap, target, cm, reusedFlag)
        tPrepareDoneMs = SystemClock.elapsedRealtime()
        if (rawSurface == null) {
            handleFailureOnHandler("Failed preparing RAW ImageReader pipeline.", deviceAlreadyGone = false)
            return
        }
        activeRawSurface = rawSurface
        activeReusedReader = reusedFlag[0]
        onPipelinePrepared(nativeCam, target)

        val myGen = ++activeSessionGeneration
        val physicalId = target.effectivePhysicalId

        val stateCb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (myGen != activeSessionGeneration || stateMachine.state == CameraSwitchState.IDLE || stateMachine.state == CameraSwitchState.CLOSING) {
                    runCatching { session.close() }
                    return
                }
                tConfigureDoneMs = SystemClock.elapsedRealtime()
                com.erebus.raw.logging.StartupTrace.mark("session.onConfigured")
                activeSession = session
                awaitFirstFrame = true
                applyRepeatingRequestOnHandler()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (myGen != activeSessionGeneration) return
                if (!needFallbackPreviewStream) {
                    needFallbackPreviewStream = true
                    ErebusLogger.w(TAG, "RAW-only configure failed on ${target.roleLabel}; retrying with fallback YUV output")
                    configureSessionOnHandler(camera, target)
                    return
                }
                handleFailureOnHandler("Camera failed to configure RAW session.", deviceAlreadyGone = false)
            }
        }

        val created = runCatching {
            val outputs = ArrayList<OutputConfiguration>(2)
            val rawOut = OutputConfiguration(rawSurface)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !physicalId.isNullOrBlank()) {
                rawOut.setPhysicalCameraId(physicalId)
            }
            outputs.add(rawOut)
            if (needFallbackPreviewStream) {
                val tex = fallbackDummyTexture ?: SurfaceTexture(0).also {
                    it.setDefaultBufferSize(640, 480)
                    fallbackDummyTexture = it
                }
                val prevSurf = fallbackDummySurface ?: Surface(tex).also { fallbackDummySurface = it }
                outputs.add(OutputConfiguration(prevSurf))
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cfg = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    handlerExecutor,
                    stateCb
                )
                camera.createCaptureSession(cfg)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(outputs.mapNotNull { it.surface }, stateCb, cameraHandler)
            }
            true
        }.getOrElse { err ->
            ErebusLogger.e(TAG, "createCaptureSession failed: ${err.message}", err)
            handleFailureOnHandler("Failed to configure camera session: ${err.message}", deviceAlreadyGone = false)
            false
        }
        if (!created) return
    }

    private fun prepareRawSurfaceLocked(
        nativeCam: NativeCamera,
        camCap: CameraDeviceCapability,
        target: LensSwitchTarget,
        cm: com.erebus.raw.capability.ColorMatricesReport?,
        outReusedFlag: BooleanArray
    ): Surface? {
        val bl = if (camCap.blackLevelPattern.size >= 4) {
            FloatArray(4) { camCap.blackLevelPattern[it].toFloat() }
        } else {
            floatArrayOf(64f, 64f, 64f, 64f)
        }
        val wl = if (camCap.whiteLevel > 0) camCap.whiteLevel else 1023
        val cfaCode = when (camCap.cfaPattern) {
            "RGGB" -> 0
            "GRBG" -> 1
            "GBRG" -> 2
            "BGGR" -> 3
            "RGB" -> 4
            "MONO" -> 5
            else -> 0
        }
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        fun mat(list: List<Float>?): FloatArray =
            if (list != null && list.size >= 9) list.take(9).toFloatArray() else identity

        return nativeCam.prepareReusableRawPipeline(
            target.cameraId,
            target.width,
            target.height,
            target.rawFormat,
            camCap.lensFacing == "FRONT",
            camCap.sensorOrientationDeg,
            bl,
            wl,
            cfaCode,
            cm?.illuminant1 ?: 21,
            cm?.illuminant2 ?: 17,
            mat(cm?.colorTransform1),
            mat(cm?.colorTransform2),
            mat(cm?.calibrationTransform1),
            mat(cm?.calibrationTransform2),
            mat(cm?.forwardMatrix1),
            mat(cm?.forwardMatrix2),
            camCap.availableFocalLengths.firstOrNull() ?: 4.74f,
            camCap.availableApertures.firstOrNull() ?: 1.8f,
            memoryBudgetBytes,
            outReusedFlag
        )
    }

    private fun applyRepeatingRequestOnHandler(triggerAfNow: Boolean = false) {
        val dev = activeDevice ?: return
        val sess = activeSession ?: return
        val surf = activeRawSurface ?: return
        val target = stateMachine.inflightTarget ?: stateMachine.activeTarget ?: return
        val camCap = cachedCapsById[target.cameraId] ?: return
        val p = controlParams

        runCatching {
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surf)
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (p.flashTorchEnabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)

            val statsCamId = target.effectivePhysicalId ?: target.cameraId
            val supportsFace = faceDetectSupportedCache.getOrPut(statsCamId) {
                runCatching {
                    val chars = cameraManager?.getCameraCharacteristics(statsCamId) ?: return@getOrPut false
                    chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
                        activeArrayRectCache[statsCamId] = it
                    }
                    val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                    modes?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true
                }.getOrDefault(false)
            }
            if (supportsFace && (!p.focusForVideo || p.enableFaceDetect)) {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
            } else {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF)
            }

            val roundFps = p.fps.roundToInt().coerceIn(15, 240)
            val chosenRange = selectAeFpsRange(camCap.aeTargetFpsRanges, roundFps, manualAe = !p.autoExposure)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenRange)

            if (p.autoExposure) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, p.aeLocked)
                if (camCap.aeCompMax > camCap.aeCompMin) {
                    builder.set(
                        CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        p.exposureCompSteps.coerceIn(camCap.aeCompMin, camCap.aeCompMax)
                    )
                } else if (p.exposureCompSteps != 0) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p.exposureCompSteps)
                }
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                val frameDurNs = (1_000_000_000.0 / p.fps.coerceAtLeast(1.0)).roundToLong()
                val minIso = camCap.isoMin.coerceAtLeast(50)
                val maxIso = camCap.isoMax.coerceAtLeast(minIso)
                val minExp = camCap.exposureTimeMinNs.coerceAtLeast(10_000L)
                val maxExp = camCap.exposureTimeMaxNs.coerceAtLeast(minExp)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso.coerceIn(minIso, maxIso))
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs.coerceIn(minExp, minOf(maxExp, frameDurNs)))
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurNs)
            }

            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, !p.autoWb || p.recordingAwbLocked)

            val tapMeteringRect: MeteringRectangle? = if (
                p.focusRegionNormX in 0f..1f &&
                p.focusRegionNormY in 0f..1f &&
                camCap.activeArrayWidth > 0
            ) {
                val (sx, sy) = com.erebus.raw.cinema.CameraOrientationMath.viewfinderTapToSensorUv(
                    p.focusRegionNormX,
                    p.focusRegionNormY,
                    p.tapRegionCwRotationDeg
                )
                val aaRect = activeArrayRectCache[statsCamId]
                val aaL = aaRect?.left ?: 0
                val aaT = aaRect?.top ?: 0
                val aw = (aaRect?.width() ?: camCap.activeArrayWidth).coerceAtLeast(1)
                val ah = (aaRect?.height() ?: camCap.activeArrayHeight).coerceAtLeast(1)
                val rw = (aw * 0.25f).roundToInt().coerceAtLeast(8)
                val rh = (ah * 0.25f).roundToInt().coerceAtLeast(8)
                val cx = aaL + (aw * sx).roundToInt()
                val cy = aaT + (ah * sy).roundToInt()
                val rect = Rect(
                    (cx - rw / 2).coerceIn(aaL, aaL + aw - 1),
                    (cy - rh / 2).coerceIn(aaT, aaT + ah - 1),
                    (cx + rw / 2).coerceIn(aaL + 1, aaL + aw),
                    (cy + rh / 2).coerceIn(aaT + 1, aaT + ah)
                )
                MeteringRectangle(rect, 1000)
            } else {
                null
            }

            if (tapMeteringRect != null && p.autoExposure && !p.aeLocked && camCap.maxAeRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(tapMeteringRect))
            }

            val useAutoAf = tapAfOneShotActive &&
                p.autoFocus && !p.afLocked &&
                camCap.minimumFocusDistanceDiopters > 0f &&
                supportsAutoAfMode(statsCamId)
            val continuousAfMode = if (p.focusForVideo) {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            val effectiveAfMode = when {
                !p.autoFocus || p.afLocked || camCap.minimumFocusDistanceDiopters <= 0f -> CameraMetadata.CONTROL_AF_MODE_OFF
                useAutoAf -> CameraMetadata.CONTROL_AF_MODE_AUTO
                else -> continuousAfMode
            }
            if (effectiveAfMode != CameraMetadata.CONTROL_AF_MODE_OFF) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, effectiveAfMode)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                if (tapMeteringRect != null && camCap.maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(tapMeteringRect))
                }
            } else if (camCap.minimumFocusDistanceDiopters > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    p.focusDiopters.coerceIn(0f, camCap.minimumFocusDistanceDiopters)
                )
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }

            val oisSupported = camCap.availableOisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (oisSupported) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (p.oisEnabled) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }

            val physicalId = target.effectivePhysicalId
            sess.setRepeatingRequest(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (activeSession !== session) return
                        handleCaptureResultOnHandler(result, physicalId, statsCamId, camCap)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        // Drop single bad frame quietly unless watchdog trips
                    }
                },
                cameraHandler
            )
            if (triggerAfNow && effectiveAfMode != CameraMetadata.CONTROL_AF_MODE_OFF && camCap.maxAfRegions > 0) {
                runCatching {
                    // Cancel any previous AF lock before starting a fresh scan (required by Qualcomm/Exynos HALs).
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                    sess.capture(builder.build(), null, cameraHandler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    sess.capture(builder.build(), null, cameraHandler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    ErebusLogger.i(TAG, "Tap-to-focus AF scan started (mode=${if (useAutoAf) "AUTO" else "CONT"} norm=(${p.focusRegionNormX},${p.focusRegionNormY}))")
                }.onFailure { err ->
                    ErebusLogger.w(TAG, "Tap-to-focus trigger failed: ${err.message}")
                }
            }
        }.onFailure { err ->
            ErebusLogger.e(TAG, "setRepeatingRequest failed: ${err.message}", err)
            handleFailureOnHandler("Camera failed submitting capture request: ${err.message}", deviceAlreadyGone = false)
        }
    }

    private fun handleCaptureResultOnHandler(
        totalResult: TotalCaptureResult,
        physicalId: String?,
        statsCamId: String,
        camCap: CameraDeviceCapability
    ) {
        val result: CaptureResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !physicalId.isNullOrBlank()) {
            totalResult.physicalCameraTotalResults[physicalId] ?: totalResult
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !physicalId.isNullOrBlank()) {
            @Suppress("DEPRECATION")
            totalResult.physicalCameraResults[physicalId] ?: totalResult
        } else {
            totalResult
        }

        val timestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            ?: totalResult.get(CaptureResult.SENSOR_TIMESTAMP)
            ?: return
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            ?: totalResult.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val nR = neutral?.getOrNull(0)?.toFloat() ?: 0.55f
        val nG = neutral?.getOrNull(1)?.toFloat() ?: 1.0f
        val nB = neutral?.getOrNull(2)?.toFloat() ?: 0.61f

        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            ?: totalResult.get(CaptureResult.SENSOR_SENSITIVITY)
            ?: controlParams.iso
        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            ?: totalResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            ?: controlParams.exposureNs
        val aeComp = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
            ?: totalResult.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
            ?: 0
        val focusDiop = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            ?: totalResult.get(CaptureResult.LENS_FOCUS_DISTANCE)
            ?: controlParams.focusDiopters

        val dynBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            ?: totalResult.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val dynWl = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: totalResult.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: -1

        val shading = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            ?: totalResult.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val sw = shading?.columnCount ?: 1
        val sh = shading?.rowCount ?: 1
        val neededShading = sw * sh * 4
        if (shading != null && shadingScratch.size < neededShading) {
            shadingScratch = FloatArray(neededShading)
        }
        if (shading != null) {
            shading.copyGainFactors(shadingScratch, 0)
        } else {
            if (shadingScratch.size < 4) shadingScratch = FloatArray(4)
            shadingScratch[0] = 1f; shadingScratch[1] = 1f; shadingScratch[2] = 1f; shadingScratch[3] = 1f
        }

        val noisePairs = result.get(CaptureResult.SENSOR_NOISE_PROFILE)
            ?: totalResult.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val nDoubles = (noisePairs?.size ?: 0) * 2
        if (noiseScratch.size < nDoubles) {
            noiseScratch = DoubleArray(nDoubles)
        }
        var noiseOutLen = 0
        if (noisePairs != null) {
            for (pair in noisePairs) {
                noiseScratch[noiseOutLen++] = pair.first
                noiseScratch[noiseOutLen++] = pair.second
            }
        }
        val noiseArg = if (noiseOutLen == noiseScratch.size) noiseScratch else noiseScratch.copyOf(noiseOutLen)

        var faceCount = 0
        val rawFaces = result.get(CaptureResult.STATISTICS_FACES)
            ?: totalResult.get(CaptureResult.STATISTICS_FACES)
        if (rawFaces != null && rawFaces.isNotEmpty()) {
            val aaRect = activeArrayRectCache[statsCamId]
            val aaL = (aaRect?.left ?: 0).toFloat()
            val aaT = (aaRect?.top ?: 0).toFloat()
            val aaW = (aaRect?.width() ?: camCap.activeArrayWidth).coerceAtLeast(1).toFloat()
            val aaH = (aaRect?.height() ?: camCap.activeArrayHeight).coerceAtLeast(1).toFloat()
            val sorted = rawFaces.sortedByDescending { it.bounds.width().toLong() * it.bounds.height().toLong() }
            for (f in sorted) {
                if (faceCount >= 4) break
                val b = f.bounds
                val nl = ((b.left - aaL) / aaW).coerceIn(0f, 1f)
                val nt = ((b.top - aaT) / aaH).coerceIn(0f, 1f)
                val nr = ((b.right - aaL) / aaW).coerceIn(0f, 1f)
                val nb = ((b.bottom - aaT) / aaH).coerceIn(0f, 1f)
                if (nr > nl + 0.01f && nb > nt + 0.01f) {
                    val base = faceCount * 4
                    faceNormScratch[base + 0] = nl
                    faceNormScratch[base + 1] = nt
                    faceNormScratch[base + 2] = nr
                    faceNormScratch[base + 3] = nb
                    faceCount++
                }
            }
        }

        if (faceCount > 0) {
            val l = faceNormScratch[0]
            val t = faceNormScratch[1]
            val r = faceNormScratch[2]
            val b = faceNormScratch[3]
            onFaceUpdate?.invoke(true, (l + r) * 0.5f, (t + b) * 0.5f, ((r - l) * 0.5f).coerceAtLeast(0.02f), ((b - t) * 0.5f).coerceAtLeast(0.02f))
        } else {
            onFaceUpdate?.invoke(false, 0.5f, 0.5f, 0.1f, 0.1f)
        }

        activeNativeCamera?.pushJavaCaptureMetadata(
            timestampNs,
            nR, nG, nB,
            iso,
            expNs,
            aeComp,
            focusDiop,
            dynBl?.getOrNull(0) ?: -1f,
            dynBl?.getOrNull(1) ?: -1f,
            dynBl?.getOrNull(2) ?: -1f,
            dynBl?.getOrNull(3) ?: -1f,
            dynWl,
            sw,
            sh,
            shadingScratch,
            noiseArg,
            controlParams.screenOrientationCode,
            0,
            faceCount,
            if (faceCount > 0) faceNormScratch else null
        )

        onExposureUpdate(iso, expNs, focusDiop)
    }

    private fun onNativeFirstOrNextFrame() {
        cameraHandler.post {
            if (!awaitFirstFrame) return@post
            awaitFirstFrame = false
            disarmWatchdog()

            val tNow = SystemClock.elapsedRealtime()
            val closeMs = (tCloseDoneMs - tSwitchStartMs).coerceAtLeast(0L)
            val openMs = (tOpenDoneMs - tCloseDoneMs).coerceAtLeast(0L)
            val configureMs = (tConfigureDoneMs - tOpenDoneMs).coerceAtLeast(0L)
            val prepareMs = (tPrepareDoneMs - tOpenDoneMs).coerceIn(0L, configureMs)
            val halSessMs = (tConfigureDoneMs - tPrepareDoneMs).coerceAtLeast(0L)
            val firstFrameMs = (tNow - tConfigureDoneMs).coerceAtLeast(0L)
            val totalMs = (tNow - tSwitchStartMs).coerceAtLeast(0L)

            val active = stateMachine.inflightTarget ?: stateMachine.activeTarget ?: LensSwitchTarget("0")
            val sample = LensSwitchTimingSample(
                fromId = fromIdForTiming,
                toId = active.cameraId,
                mode = switchModeForTiming,
                closeMs = closeMs,
                openMs = openMs,
                configureMs = configureMs,
                firstFrameMs = firstFrameMs,
                totalMs = totalMs,
                reusedImageReader = activeReusedReader,
                success = true
            )
            LensSwitchTelemetry.record(sample)
            val logLine = "switch ${sample.fromId}->${sample.toId} [${sample.mode}] close=${closeMs}ms open=${openMs}ms configure=${configureMs}ms(prep=${prepareMs},hal=${halSessMs}) firstFrame=${firstFrameMs}ms total=${totalMs}ms reusedReader=${activeReusedReader}"
            Log.i(TAG, logLine)
            ErebusLogger.i(TAG, logLine)

            val nextAction = stateMachine.onFirstFrameRendered()
            onFirstFrameReady(active, sample)
            when (nextAction) {
                is SwitchAction.CloseDeviceFirst -> {
                    fromIdForTiming = active.cameraId
                    switchModeForTiming = "device"
                    tSwitchStartMs = SystemClock.elapsedRealtime()
                    onSwitchStarted(nextAction.nextTarget)
                    armWatchdog()
                    closeCurrentHardwareOnHandler(keepReusableReader = true)
                }
                is SwitchAction.ReconfigurePhysical -> {
                    fromIdForTiming = active.cameraId
                    switchModeForTiming = "physicalId"
                    tSwitchStartMs = SystemClock.elapsedRealtime()
                    tCloseDoneMs = tSwitchStartMs
                    tOpenDoneMs = tSwitchStartMs
                    onSwitchStarted(nextAction.target)
                    armWatchdog()
                    reconfigureExistingDeviceOnHandler(nextAction.target)
                }
                else -> Unit
            }
        }
    }

    private fun handleFailureOnHandler(reason: String, deviceAlreadyGone: Boolean) {
        disarmWatchdog()
        awaitFirstFrame = false
        val action = stateMachine.onFailureOrWatchdog(reason, deviceAlreadyClosingOrClosed = deviceAlreadyGone)
        when (action) {
            is SwitchAction.CloseDeviceFirst -> closeCurrentHardwareOnHandler(keepReusableReader = true)
            is SwitchAction.RetryTarget -> {
                ErebusLogger.w(TAG, "Auto-retry #1 for ${action.target.roleLabel}: ${action.reason}")
                armWatchdog()
                openDeviceOnHandler(action.target)
            }
            is SwitchAction.FatalError -> {
                LensSwitchTelemetry.record(
                    LensSwitchTimingSample(
                        fromId = fromIdForTiming,
                        toId = action.target?.cameraId ?: "?",
                        mode = switchModeForTiming,
                        closeMs = (tCloseDoneMs - tSwitchStartMs).coerceAtLeast(0L),
                        openMs = 0L,
                        configureMs = 0L,
                        firstFrameMs = 0L,
                        totalMs = (SystemClock.elapsedRealtime() - tSwitchStartMs).coerceAtLeast(0L),
                        reusedImageReader = activeReusedReader,
                        success = false
                    )
                )
                runCatching { activeNativeCamera?.stopDirectRawPipeline(false) }
                onFatalCameraError(action.reason)
            }
            else -> Unit
        }
    }

    private fun chooseRawFormat(
        camCap: CameraDeviceCapability,
        bitsPerPixel: Int,
        reqW: Int,
        reqH: Int
    ): Triple<Int, Int, Int> {
        val list = camCap.rawFormatsAndSizes
        if (list.isEmpty()) return Triple(reqW.coerceAtLeast(1280), reqH.coerceAtLeast(720), ImageFormat.RAW_SENSOR)
        val preferredOrder = when (bitsPerPixel) {
            12 -> listOf(ImageFormat.RAW12, ImageFormat.RAW_SENSOR, ImageFormat.RAW10)
            16 -> listOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12)
            else -> listOf(ImageFormat.RAW10, ImageFormat.RAW_SENSOR, ImageFormat.RAW12)
        }
        if (reqW > 0 && reqH > 0) {
            for (fmt in preferredOrder) {
                val m = list.firstOrNull { it.format == fmt && it.width == reqW && it.height == reqH }
                if (m != null) return Triple(m.width, m.height, m.format)
            }
        }
        for (fmt in preferredOrder) {
            val candidates = list.filter { it.format == fmt }
            if (candidates.isNotEmpty()) {
                val sorted = candidates.sortedByDescending { it.width.toLong() * it.height.toLong() }
                val ultra = 6000L * 5000L
                val pick = if (sorted.size > 1 && sorted[0].width.toLong() * sorted[0].height.toLong() > ultra) {
                    sorted[1]
                } else {
                    sorted[0]
                }
                return Triple(pick.width, pick.height, pick.format)
            }
        }
        val first = list[0]
        return Triple(first.width, first.height, first.format)
    }

    private fun selectAeFpsRange(ranges: List<Pair<Int, Int>>, targetFps: Int, manualAe: Boolean): Range<Int> {
        if (ranges.isEmpty()) return Range(targetFps, targetFps)
        val exact = ranges.firstOrNull { it.first == targetFps && it.second == targetFps }
        if (exact != null) return Range(exact.first, exact.second)
        if (com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled) {
            // Prefer the range containing targetFps with the HIGHEST lower bound (closest to fixed fps),
            // then smallest upper bound so auto-exposure does not dip into slow 15-30 ranges.
            val tightest = ranges
                .filter { it.second >= targetFps && it.first <= targetFps }
                .sortedWith(compareByDescending<Pair<Int, Int>> { it.first }.thenBy { it.second })
                .firstOrNull()
            if (tightest != null) return Range(tightest.first, tightest.second)
        }
        val cappedMatch = ranges
            .filter { it.second >= targetFps && it.first <= targetFps }
            .sortedWith(compareBy<Pair<Int, Int>>({ it.second - targetFps }, { it.second - it.first }))
            .firstOrNull()
        if (cappedMatch != null) return Range(cappedMatch.first, cappedMatch.second)
        val highest = ranges.maxByOrNull { it.second } ?: ranges.first()
        return Range(highest.first, highest.second)
    }

    private object EmptyNativeSessionListener : NativeCamera.CameraSessionListener {
        override fun onCameraStarted() {}
        override fun onCameraDisconnected() {}
        override fun onCameraError(error: Int) {}
        override fun onCameraSessionStateChanged(state: NativeCamera.CameraState) {}
        override fun onCameraExposureStatus(iso: Int, exposureTime: Long) {}
        override fun onCameraAutoFocusStateChanged(state: NativeCamera.CameraFocusState, focusDistance: Float) {}
        override fun onCameraAutoExposureStateChanged(state: NativeCamera.CameraExposureState) {}
        override fun onCameraHdrImageCaptureProgress(progress: Int) {}
        override fun onCameraHdrImageCaptureFailed() {}
        override fun onCameraHdrImageCaptureCompleted() {}
        override fun onMemoryAdjusting() {}
        override fun onMemoryStable() {}
    }
}
