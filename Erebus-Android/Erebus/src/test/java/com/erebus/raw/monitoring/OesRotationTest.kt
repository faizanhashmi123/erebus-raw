/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import org.junit.Assert.assertEquals
import org.junit.Test

class OesRotationTest {
    @Test
    fun decomposesStandardAndHalBakedOesMatricesAcrossRotations() {
        // Standard SurfaceTexture (0 deg HAL rot, Y-flipped bottom-up->top-down)
        val stdMat = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )
        assertEquals(90 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(90, stdMat))
        assertEquals(0 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(0, stdMat))
        assertEquals(270 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(270, stdMat))

        // HAL baked 90 deg rotation inside oesTexMatrix -> shader uvRot becomes 0 when effectiveRot=90
        val rot90Mat = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f
        )
        assertEquals(0 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(90, rot90Mat))
        assertEquals(270 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(0, rot90Mat))

        // HAL baked 270 deg rotation inside oesTexMatrix
        val rot270Mat = floatArrayOf(
            0f, 1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        assertEquals(180 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(90, rot270Mat))
        assertEquals(0 to 1, ErebusRawGlRenderer.resolveOesRotationAndFlip(270, rot270Mat))

        // Identity matrix lacking Y-flip -> drops pre-invert so image isn't upside down
        val identityMat = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        assertEquals(90 to 0, ErebusRawGlRenderer.resolveOesRotationAndFlip(90, identityMat))
        assertEquals(0 to 0, ErebusRawGlRenderer.resolveOesRotationAndFlip(0, identityMat))
    }
}
