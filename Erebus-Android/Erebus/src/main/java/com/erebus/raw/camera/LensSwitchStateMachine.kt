/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.camera

import kotlin.math.ceil

enum class CameraSwitchState {
    IDLE,
    CLOSING,
    OPENING,
    CONFIGURING,
    STREAMING
}

data class LensSwitchTarget(
    val cameraId: String,
    val physicalCameraId: String? = null,
    val parentLogicalCameraId: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val rawFormat: Int = 0,
    val roleLabel: String = "Main"
) {
    /** Underlying Camera2 device id that CameraManager.openCamera opens. */
    val openDeviceId: String
        get() = parentLogicalCameraId?.takeIf { it.isNotBlank() } ?: cameraId

    /** Optional physical sub-sensor id passed to OutputConfiguration.setPhysicalCameraId. */
    val effectivePhysicalId: String?
        get() = when {
            !physicalCameraId.isNullOrBlank() -> physicalCameraId
            !parentLogicalCameraId.isNullOrBlank() -> cameraId
            else -> null
        }

    fun canUsePhysicalSwitchFrom(active: LensSwitchTarget?): Boolean {
        if (active == null) return false
        val logicalParent = parentLogicalCameraId?.takeIf { it.isNotBlank() } ?: return false
        return active.openDeviceId == logicalParent && this.cameraId != active.cameraId
    }
}

sealed class SwitchAction {
    object Noop : SwitchAction()
    data class Coalesced(val pendingTarget: LensSwitchTarget) : SwitchAction()
    data class OpenDevice(val target: LensSwitchTarget) : SwitchAction()
    data class CloseDeviceFirst(val nextTarget: LensSwitchTarget) : SwitchAction()
    data class ReconfigurePhysical(val target: LensSwitchTarget) : SwitchAction()
    data class ConfigureSession(val target: LensSwitchTarget) : SwitchAction()
    object EnterIdle : SwitchAction()
    data class RetryTarget(val target: LensSwitchTarget, val attempt: Int, val reason: String) : SwitchAction()
    data class FatalError(val target: LensSwitchTarget?, val reason: String) : SwitchAction()
}

data class LensSwitchTimingSample(
    val fromId: String,
    val toId: String,
    val mode: String,
    val closeMs: Long,
    val openMs: Long,
    val configureMs: Long,
    val firstFrameMs: Long,
    val totalMs: Long,
    val reusedImageReader: Boolean,
    val success: Boolean,
    val timestampUtcMs: Long = System.currentTimeMillis()
)

data class LensSwitchTelemetrySummary(
    val count: Int,
    val failures: Int,
    val medianMs: Long,
    val p95Ms: Long,
    val worstMs: Long,
    val lastSample: LensSwitchTimingSample?
)

/**
 * Thread-confined state machine ensuring strictly serialized camera close -> open -> configure -> firstFrame
 * transitions without piling up rapid taps or overlapping openCamera calls.
 */
class LensSwitchStateMachine {
    var state: CameraSwitchState = CameraSwitchState.IDLE
        private set

    var activeTarget: LensSwitchTarget? = null
        private set

    var inflightTarget: LensSwitchTarget? = null
        private set

    var pendingTarget: LensSwitchTarget? = null
        private set

    var retryAttempt: Int = 0
        private set

    private var closingForRetry: Boolean = false
    private var lastFailureReason: String = "Camera failed"

    fun requestSwitch(target: LensSwitchTarget, forceReopen: Boolean = false): SwitchAction {
        return when (state) {
            CameraSwitchState.IDLE -> {
                state = CameraSwitchState.OPENING
                inflightTarget = target
                pendingTarget = null
                retryAttempt = 0
                closingForRetry = false
                SwitchAction.OpenDevice(target)
            }
            CameraSwitchState.STREAMING -> {
                val active = activeTarget
                if (!forceReopen && active != null && active == target) {
                    SwitchAction.Noop
                } else if (!forceReopen && target.canUsePhysicalSwitchFrom(active)) {
                    state = CameraSwitchState.CONFIGURING
                    inflightTarget = target
                    pendingTarget = null
                    retryAttempt = 0
                    closingForRetry = false
                    SwitchAction.ReconfigurePhysical(target)
                } else {
                    state = CameraSwitchState.CLOSING
                    inflightTarget = target
                    pendingTarget = null
                    retryAttempt = 0
                    closingForRetry = false
                    SwitchAction.CloseDeviceFirst(target)
                }
            }
            CameraSwitchState.CLOSING,
            CameraSwitchState.OPENING,
            CameraSwitchState.CONFIGURING -> {
                val currentGoal = inflightTarget
                pendingTarget = if (!forceReopen && currentGoal != null && currentGoal == target) {
                    null
                } else {
                    target
                }
                SwitchAction.Coalesced(target)
            }
        }
    }

    fun requestStopAll(): SwitchAction {
        pendingTarget = null
        inflightTarget = null
        closingForRetry = false
        retryAttempt = 0
        return when (state) {
            CameraSwitchState.IDLE -> SwitchAction.Noop
            CameraSwitchState.CLOSING -> SwitchAction.Noop
            CameraSwitchState.OPENING,
            CameraSwitchState.CONFIGURING,
            CameraSwitchState.STREAMING -> {
                state = CameraSwitchState.CLOSING
                SwitchAction.EnterIdle
            }
        }
    }

    fun onDeviceOpened(): SwitchAction {
        val target = inflightTarget
        if (state != CameraSwitchState.OPENING || target == null) {
            return SwitchAction.Noop
        }
        state = CameraSwitchState.CONFIGURING
        return SwitchAction.ConfigureSession(target)
    }

    fun onDeviceClosed(): SwitchAction {
        if (state == CameraSwitchState.IDLE) {
            return SwitchAction.Noop
        }
        val target = inflightTarget
        if (closingForRetry) {
            closingForRetry = false
            return if (target != null && retryAttempt == 0) {
                retryAttempt = 1
                state = CameraSwitchState.OPENING
                SwitchAction.RetryTarget(target, attempt = 1, reason = lastFailureReason)
            } else {
                val failedTarget = target
                inflightTarget = null
                pendingTarget = null
                activeTarget = null
                state = CameraSwitchState.IDLE
                SwitchAction.FatalError(failedTarget, lastFailureReason)
            }
        }
        if (target == null) {
            activeTarget = null
            state = CameraSwitchState.IDLE
            return SwitchAction.EnterIdle
        }
        state = CameraSwitchState.OPENING
        return SwitchAction.OpenDevice(target)
    }

    /**
     * Called when first frame renders after session configure completes. Returns the next
     * pending target (if taps occurred while busy) so the controller immediately switches once.
     */
    fun onFirstFrameRendered(): SwitchAction {
        if (state != CameraSwitchState.CONFIGURING && state != CameraSwitchState.STREAMING) {
            return SwitchAction.Noop
        }
        val finalized = inflightTarget ?: activeTarget
        activeTarget = finalized
        inflightTarget = null
        retryAttempt = 0
        closingForRetry = false
        state = CameraSwitchState.STREAMING

        val next = pendingTarget
        pendingTarget = null
        if (next != null && next != finalized) {
            return requestSwitch(next, forceReopen = false)
        }
        return SwitchAction.Noop
    }

    /**
     * Handles 3s first-frame watchdog, onDisconnected, or CameraDevice.StateCallback.onError.
     * Closes everything cleanly first, retries once if first attempt, otherwise emits FatalError.
     */
    fun onFailureOrWatchdog(reason: String, deviceAlreadyClosingOrClosed: Boolean = false): SwitchAction {
        lastFailureReason = reason
        if (state == CameraSwitchState.IDLE) {
            return SwitchAction.Noop
        }
        val target = inflightTarget ?: activeTarget
        inflightTarget = target
        activeTarget = null

        if (deviceAlreadyClosingOrClosed) {
            closingForRetry = false
            return if (target != null && retryAttempt == 0) {
                retryAttempt = 1
                state = CameraSwitchState.OPENING
                SwitchAction.RetryTarget(target, attempt = 1, reason = reason)
            } else {
                inflightTarget = null
                pendingTarget = null
                state = CameraSwitchState.IDLE
                SwitchAction.FatalError(target, reason)
            }
        }

        state = CameraSwitchState.CLOSING
        closingForRetry = true
        return SwitchAction.CloseDeviceFirst(target ?: LensSwitchTarget("0"))
    }
}

object LensSwitchTelemetry {
    private const val MAX_SAMPLES = 128
    private val lock = Any()
    private val samples = ArrayDeque<LensSwitchTimingSample>()

    fun record(sample: LensSwitchTimingSample) {
        synchronized(lock) {
            if (samples.size >= MAX_SAMPLES) {
                samples.removeFirst()
            }
            samples.addLast(sample)
        }
    }

    fun clear() {
        synchronized(lock) { samples.clear() }
    }

    fun summary(): LensSwitchTelemetrySummary {
        val snapshot = synchronized(lock) { samples.toList() }
        if (snapshot.isEmpty()) {
            return LensSwitchTelemetrySummary(0, 0, 0L, 0L, 0L, null)
        }
        val successTotals = snapshot.filter { it.success }.map { it.totalMs }.sorted()
        val failures = snapshot.count { !it.success }
        if (successTotals.isEmpty()) {
            return LensSwitchTelemetrySummary(snapshot.size, failures, 0L, 0L, 0L, snapshot.lastOrNull())
        }
        val med = successTotals[successTotals.size / 2]
        val p95Idx = (ceil(successTotals.size * 0.95).toInt() - 1).coerceIn(0, successTotals.lastIndex)
        val p95 = successTotals[p95Idx]
        val worst = successTotals.last()
        return LensSwitchTelemetrySummary(
            count = snapshot.size,
            failures = failures,
            medianMs = med,
            p95Ms = p95,
            worstMs = worst,
            lastSample = snapshot.lastOrNull()
        )
    }
}
