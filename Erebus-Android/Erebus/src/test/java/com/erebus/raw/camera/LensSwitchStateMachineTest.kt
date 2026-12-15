/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LensSwitchStateMachineTest {
    private val cam0 = LensSwitchTarget(cameraId = "0", width = 4000, height = 3000, roleLabel = "Main")
    private val cam1 = LensSwitchTarget(cameraId = "1", width = 2328, height = 1748, roleLabel = "Front")

    @Test
    fun fullLifecycleWaitsForOnClosedBeforeNextOpen() {
        val sm = LensSwitchStateMachine()
        assertEquals(CameraSwitchState.IDLE, sm.state)

        // Initial open
        assertTrue(sm.requestSwitch(cam0) is SwitchAction.OpenDevice)
        assertEquals(CameraSwitchState.OPENING, sm.state)

        assertTrue(sm.onDeviceOpened() is SwitchAction.ConfigureSession)
        assertEquals(CameraSwitchState.CONFIGURING, sm.state)

        assertTrue(sm.onFirstFrameRendered() is SwitchAction.Noop)
        assertEquals(CameraSwitchState.STREAMING, sm.state)
        assertEquals(cam0, sm.activeTarget)

        // Switch cam0 -> cam1 must close first and NOT open until onDeviceClosed
        val closeAction = sm.requestSwitch(cam1)
        assertTrue(closeAction is SwitchAction.CloseDeviceFirst)
        assertEquals(CameraSwitchState.CLOSING, sm.state)

        val openAction = sm.onDeviceClosed()
        assertTrue(openAction is SwitchAction.OpenDevice)
        assertEquals("1", (openAction as SwitchAction.OpenDevice).target.cameraId)
        assertEquals(CameraSwitchState.OPENING, sm.state)

        assertTrue(sm.onDeviceOpened() is SwitchAction.ConfigureSession)
        assertEquals(CameraSwitchState.CONFIGURING, sm.state)

        assertTrue(sm.onFirstFrameRendered() is SwitchAction.Noop)
        assertEquals(CameraSwitchState.STREAMING, sm.state)
        assertEquals(cam1, sm.activeTarget)
    }

    @Test
    fun rapidTapsWhileBusyCoalesceToLastTappedLens() {
        val physUw = LensSwitchTarget(cameraId = "2", parentLogicalCameraId = "5", roleLabel = "Ultra wide")
        val physMain = LensSwitchTarget(cameraId = "0", parentLogicalCameraId = "5", roleLabel = "Main")
        val tele = LensSwitchTarget(cameraId = "3", roleLabel = "Telephoto")

        val sm = LensSwitchStateMachine()
        sm.requestSwitch(physMain) // OPENING physMain

        // Rapid taps during OPENING/CONFIGURING: only last tapped lens (tele) should execute after STREAMING
        assertTrue(sm.requestSwitch(physUw) is SwitchAction.Coalesced)
        assertTrue(sm.requestSwitch(cam1) is SwitchAction.Coalesced)
        val last = sm.requestSwitch(tele)
        assertTrue(last is SwitchAction.Coalesced)
        assertEquals(tele, (last as SwitchAction.Coalesced).pendingTarget)

        sm.onDeviceOpened()
        // Still busy in CONFIGURING -> tapping physUw overwrites pendingTarget cleanly
        sm.requestSwitch(physUw)
        val afterFirst = sm.onFirstFrameRendered()
        assertTrue(afterFirst is SwitchAction.ReconfigurePhysical)
        assertEquals("2", (afterFirst as SwitchAction.ReconfigurePhysical).target.cameraId)
        assertNull(sm.pendingTarget)
        assertEquals(CameraSwitchState.CONFIGURING, sm.state)

        // Complete reconfigure
        assertTrue(sm.onFirstFrameRendered() is SwitchAction.Noop)
        assertEquals(CameraSwitchState.STREAMING, sm.state)
        assertEquals("2", sm.activeTarget?.cameraId)
    }

    @Test
    fun logicalMultiCameraUsesPhysicalReconfigureWithoutDeviceClose() {
        val uw = LensSwitchTarget(cameraId = "2", parentLogicalCameraId = "5", roleLabel = "Ultra wide")
        val main = LensSwitchTarget(cameraId = "0", parentLogicalCameraId = "5", roleLabel = "Main")

        val sm = LensSwitchStateMachine()
        sm.requestSwitch(main)
        sm.onDeviceOpened()
        sm.onFirstFrameRendered()

        val act = sm.requestSwitch(uw)
        assertTrue(act is SwitchAction.ReconfigurePhysical)
        assertEquals(CameraSwitchState.CONFIGURING, sm.state)
        assertEquals("5", uw.openDeviceId)
        assertEquals("2", uw.effectivePhysicalId)
    }

    @Test
    fun watchdogRetriesOnceThenFailsCleanly() {
        val sm = LensSwitchStateMachine()
        sm.requestSwitch(cam0)
        val closeForRetry = sm.onFailureOrWatchdog("Watchdog 3s timeout", deviceAlreadyClosingOrClosed = false)
        assertTrue(closeForRetry is SwitchAction.CloseDeviceFirst)
        assertEquals(CameraSwitchState.CLOSING, sm.state)

        val retryAct = sm.onDeviceClosed()
        assertTrue(retryAct is SwitchAction.RetryTarget)
        assertEquals(1, (retryAct as SwitchAction.RetryTarget).attempt)
        assertEquals(CameraSwitchState.OPENING, sm.state)

        // Second failure -> fatal error to IDLE (never stuck)
        val fatal = sm.onFailureOrWatchdog("Still no frames", deviceAlreadyClosingOrClosed = true)
        assertTrue(fatal is SwitchAction.FatalError)
        assertEquals(CameraSwitchState.IDLE, sm.state)
    }
}
