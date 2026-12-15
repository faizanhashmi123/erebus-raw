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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CubeLutParserTest {
    @Test
    fun parsesValid2x2x2CubeLutAndDomain() {
        val text = """
            # Test LUT
            TITLE "Test Filmic 2x2x2"
            LUT_3D_SIZE 2
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0

            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()

        val lut = CubeLutParser.parseText(text)
        assertEquals("Test Filmic 2x2x2", lut.title)
        assertEquals(2, lut.size)
        assertEquals(8 * 3, lut.data.size)
        val bytes = lut.toRgb8Bytes()
        assertEquals(8 * 3, bytes.size)
        assertEquals(0, bytes[0].toInt() and 0xFF)
        assertEquals(255, bytes[bytes.size - 1].toInt() and 0xFF)
    }

    @Test
    fun parsesBundledCinemaAndBleachAssets() {
        val assetDir = findAssetsLutsDir()
        val files = listOf("Erebus_Cinema_Rec709.cube", "Erebus_Bleach_Bypass.cube")
        for (name in files) {
            val f = File(assetDir, name)
            assertTrue("Missing asset LUT $f", f.isFile)
            val lut = f.inputStream().use { CubeLutParser.parse(it) }
            assertEquals(17, lut.size)
            assertEquals(17 * 17 * 17 * 3, lut.data.size)
        }
    }

    @Test
    fun rejectsMalformedOrWrongTripletCountLuts() {
        assertThrows(CubeLutParseException::class.java) {
            CubeLutParser.parseText("LUT_1D_SIZE 256\n0.0 0.0 0.0\n")
        }
        assertThrows(CubeLutParseException::class.java) {
            CubeLutParser.parseText("LUT_3D_SIZE 2\n0.0 0.0 0.0\n")
        }
        assertThrows(CubeLutParseException::class.java) {
            CubeLutParser.parseText("LUT_3D_SIZE 2\nDOMAIN_MIN 1.0 0.0 0.0\nDOMAIN_MAX 0.0 1.0 1.0\n" + "0 0 0\n".repeat(8))
        }
    }

    private fun findAssetsLutsDir(): File {
        val candidates = listOf(
            File("src/main/assets/luts"),
            File("MotionCam/src/main/assets/luts"),
            File("MotionCam-Android/MotionCam/src/main/assets/luts")
        )
        return candidates.first { it.isDirectory }
    }
}
