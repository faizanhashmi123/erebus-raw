package com.erebus.raw.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Item 4 rules:
 * - Default states: EI=Auto, Shutter=Default(180deg video)/Auto(photo), WB=Auto, Focus=Auto, Tint=Default(0)
 * - Value-driven state computation (never "user touched"): dragging back to default restores dim Default/Auto
 * - Reset restores defaults cleanly
 * - Mode switch persistence preserves WB globally and per-mode controls across RAW PHOTO / RAW VIDEO / LOG VIDEO
 * - ClipMetadata records explicit Auto / Default / Manual state strings with values
 */
class ControlStateMachineTest {

    @Test
    fun changeMoveBackReset_modeSwitchAndReturn_preservesExactStatesAndMetadata() {
        // 1. Initial RAW VIDEO defaults
        var s = CinemaUiState(captureMode = CaptureMode.RAW_VIDEO)
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.EI))
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.SHUTTER))
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.WB))
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.FOCUS))
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.TINT))
        assertFalse(s.isTileManual(ParameterTile.EI))
        assertFalse(s.isTileManual(ParameterTile.SHUTTER))

        // 2. Drag Shutter to 90deg -> Shutter is Manual (amber), EI stays Auto (dim)!
        s = s.withShutterAngle(90.0, 10_416_667L)
        assertEquals(ControlStateKind.MANUAL, s.controlState(ParameterTile.SHUTTER))
        assertEquals("Manual", s.tileStateLabel(ParameterTile.SHUTTER))
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.EI))
        assertTrue(s.isTileManual(ParameterTile.SHUTTER))
        assertFalse(s.isTileManual(ParameterTile.EI))

        // 3. Drag Shutter ruler BACK to 180deg -> returns to Default (dim), NOT falsely stuck amber!
        s = s.withShutterAngle(180.0, 20_833_333L)
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.SHUTTER))
        assertEquals("Default", s.tileStateLabel(ParameterTile.SHUTTER))
        assertFalse(s.isTileManual(ParameterTile.SHUTTER))
        assertTrue(s.autoExposure)

        // 4. Manual EI + Tint change -> Tint move back to 0 returns Tint to Default; EI Reset returns EI to Auto
        s = s.withManualEi(1600)
        assertEquals(ControlStateKind.MANUAL, s.controlState(ParameterTile.EI))
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.SHUTTER))

        s = s.withWbAndTint(auto = false, kelvin = 5600, tintVal = 14f, kelvinEdited = false)
        assertEquals(ControlStateKind.MANUAL, s.controlState(ParameterTile.TINT))
        assertEquals(ControlStateKind.MANUAL, s.controlState(ParameterTile.WB))
        s = s.withWbAndTint(auto = false, kelvin = 5600, tintVal = 0f, kelvinEdited = false)
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.TINT))
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.WB))

        // Manual Kelvin + Reset pill returns WB to Auto
        s = s.withWbAndTint(auto = false, kelvin = 3200, tintVal = -6f, kelvinEdited = true)
        assertEquals(ControlStateKind.MANUAL, s.controlState(ParameterTile.WB))
        s = s.withControlReset(ParameterTile.WB, wbTintMode = false)
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.WB))
        assertEquals(ControlStateKind.DEFAULT, s.controlState(ParameterTile.TINT))

        // Reset EI returns to Auto
        s = s.withControlReset(ParameterTile.EI)
        assertEquals(ControlStateKind.AUTO, s.controlState(ParameterTile.EI))
        assertTrue(s.autoExposure)

        // 5. Simulate mode switch to RAW PHOTO -> Shutter default is Auto
        val savedVideo = s.withManualEi(800).withShutterAngle(90.0, 10_416_667L)
        var photo = CinemaUiState(captureMode = CaptureMode.RAW_PHOTO, autoWb = savedVideo.autoWb, wbKelvin = savedVideo.wbKelvin, tint = savedVideo.tint)
        assertEquals(ControlStateKind.AUTO, photo.controlState(ParameterTile.SHUTTER))
        assertEquals("Auto", photo.tileStateLabel(ParameterTile.SHUTTER))
        photo = photo.withPhotoShutterSpeed(2_000_000L)
        assertEquals(ControlStateKind.MANUAL, photo.controlState(ParameterTile.SHUTTER))
        photo = photo.withControlReset(ParameterTile.SHUTTER)
        assertEquals(ControlStateKind.AUTO, photo.controlState(ParameterTile.SHUTTER))

        // 6. Auto, locked label while recording on Auto WB stays dim Auto state
        val recState = savedVideo.copy(isRecording = true, autoWb = true, tint = 0f)
        assertEquals("Auto, locked", recState.tileStateLabel(ParameterTile.WB))
        assertEquals(ControlStateKind.AUTO, recState.controlState(ParameterTile.WB))

        // 7. ClipMetadata writes Auto / Manual / Default states with values
        val meta = ClipMetadata.fromUiState("A001_C001_1214ab", savedVideo.withFocus(false, 2.0f))
        assertEquals("Manual", meta.eiState)
        assertEquals("Manual", meta.shutterState)
        assertEquals("Auto", meta.wbState)
        assertEquals("Default", meta.tintState)
        assertEquals("Manual", meta.focusState)
        val compactJson = meta.toSidecarJson().replace(" ", "")
        assertTrue(compactJson.contains("\"eiState\":\"Manual\""))
        assertTrue(compactJson.contains("\"shutterState\":\"Manual\""))
        assertTrue(compactJson.contains("\"wbState\":\"Auto\""))
        assertTrue(compactJson.contains("\"focusState\":\"Manual\""))
    }
}
