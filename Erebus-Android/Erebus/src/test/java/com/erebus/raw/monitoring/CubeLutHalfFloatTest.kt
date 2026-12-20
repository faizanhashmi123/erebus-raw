/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class CubeLutHalfFloatTest {
    private fun halfBitsToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits and 0x8000) shl 16
        val exp = (bits ushr 10) and 0x1F
        val mant = bits and 0x03FF
        return when (exp) {
            0 -> {
                if (mant == 0) java.lang.Float.intBitsToFloat(sign)
                else {
                    var m = mant
                    var e = -14
                    while ((m and 0x0400) == 0) {
                        m = m shl 1
                        e--
                    }
                    m = m and 0x03FF
                    java.lang.Float.intBitsToFloat(sign or ((e + 127) shl 23) or (m shl 13))
                }
            }
            31 -> java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
            else -> java.lang.Float.intBitsToFloat(sign or ((exp - 15 + 127) shl 23) or (mant shl 13))
        }
    }

    @Test
    fun floatToHalfBitsMatches10000RandomFloatsWithinHalfFloatPrecision() {
        val rng = Random(42)
        val tolMul = 1f / 2048f // 2^-11
        for (i in 0 until 10_000) {
            val f = rng.nextFloat()
            val h = CubeLut3D.floatToHalfBits(f)
            val roundTrip = halfBitsToFloat(h)
            val maxErr = f * tolMul + 1e-7f
            val err = abs(roundTrip - f)
            assertTrue("i=$i f=$f roundTrip=$roundTrip err=$err > maxErr=$maxErr", err <= maxErr)
        }
    }
}
