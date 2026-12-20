/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.monitoring

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

data class CubeLut3D(
    val title: String,
    val size: Int,
    val domainMin: FloatArray,
    val domainMax: FloatArray,
    /** Interleaved RGB float triplets in standard Adobe .cube order (R fastest, then G, then B): length == size^3 * 3. */
    val data: FloatArray
) {
    /**
     * Evaluates trilinear interpolation on this 3D LUT in normalized [domainMin..domainMax] space.
     */
    fun sampleTrilinear(rIn: Float, gIn: Float, bIn: Float, outRgb: FloatArray) {
        val rn = ((rIn - domainMin[0]) / (domainMax[0] - domainMin[0]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val gn = ((gIn - domainMin[1]) / (domainMax[1] - domainMin[1]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val bn = ((bIn - domainMin[2]) / (domainMax[2] - domainMin[2]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val maxIdx = (size - 1).coerceAtLeast(1)
        val rf = rn * maxIdx
        val gf = gn * maxIdx
        val bf = bn * maxIdx
        val r0 = rf.toInt().coerceIn(0, maxIdx - 1)
        val g0 = gf.toInt().coerceIn(0, maxIdx - 1)
        val b0 = bf.toInt().coerceIn(0, maxIdx - 1)
        val r1 = (r0 + 1).coerceAtMost(maxIdx)
        val g1 = (g0 + 1).coerceAtMost(maxIdx)
        val b1 = (b0 + 1).coerceAtMost(maxIdx)
        val dr = rf - r0
        val dg = gf - g0
        val db = bf - b0

        val s = size
        val i000 = ((b0 * s + g0) * s + r0) * 3
        val i100 = ((b0 * s + g0) * s + r1) * 3
        val i010 = ((b0 * s + g1) * s + r0) * 3
        val i110 = ((b0 * s + g1) * s + r1) * 3
        val i001 = ((b1 * s + g0) * s + r0) * 3
        val i101 = ((b1 * s + g0) * s + r1) * 3
        val i011 = ((b1 * s + g1) * s + r0) * 3
        val i111 = ((b1 * s + g1) * s + r1) * 3

        for (c in 0..2) {
            val c00 = data[i000 + c] * (1f - dr) + data[i100 + c] * dr
            val c10 = data[i010 + c] * (1f - dr) + data[i110 + c] * dr
            val c01 = data[i001 + c] * (1f - dr) + data[i101 + c] * dr
            val c11 = data[i011 + c] * (1f - dr) + data[i111 + c] * dr
            val c0 = c00 * (1f - dg) + c10 * dg
            val c1 = c01 * (1f - dg) + c11 * dg
            outRgb[c] = (c0 * (1f - db) + c1 * db).coerceIn(0f, 1f)
        }
    }

    /**
     * Converts float LUT into unsigned RGB8 byte array for compact GL_RGB8 GL_TEXTURE_3D upload.
     */
    fun toRgb8Bytes(): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            val v = (data[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            out[i] = v.toByte()
        }
        return out
    }

    /**
     * Converts float LUT into a direct IEEE 754 binary16 ByteBuffer for GL_RGB16F GL_TEXTURE_3D upload.
     */
    fun toRgb16FBuffer(): java.nio.ByteBuffer {
        val n = data.size
        val halves = java.nio.ByteBuffer.allocateDirect(n * 2).order(java.nio.ByteOrder.nativeOrder())
        val sb = halves.asShortBuffer()
        for (i in 0 until n) sb.put(floatToHalfBits(data[i].coerceIn(0f, 1f)))
        halves.position(0)
        return halves
    }

    companion object {
        fun floatToHalfBits(f: Float): Short {
            val b = java.lang.Float.floatToIntBits(f)
            val sign = (b ushr 16) and 0x8000
            val exp = ((b ushr 23) and 0xFF) - 127 + 15
            val mant = b and 0x7FFFFF
            if (exp <= 0) {
                if (exp < -10) return sign.toShort()
                return (sign or (((mant or 0x800000) shr (1 - exp)) + 0x1000 shr 13)).toShort()
            }
            if (exp >= 31) return (sign or 0x7C00).toShort()
            return (sign or ((exp shl 10) + ((mant + 0x1000) shr 13))).toShort()
        }
    }
}

class CubeLutParseException(message: String) : IllegalArgumentException(message)

/**
 * Pure Kotlin parser for Adobe / DaVinci Resolve 3D .cube LUT files.
 */
object CubeLutParser {
    private const val MAX_LUT_SIZE = 65

    fun parse(inputStream: InputStream, fallbackTitle: String = "Custom LUT"): CubeLut3D {
        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
            return parseLines(reader.lineSequence(), fallbackTitle)
        }
    }

    fun parseText(text: String, fallbackTitle: String = "Custom LUT"): CubeLut3D {
        return parseLines(text.lineSequence(), fallbackTitle)
    }

    /**
     * Parses a compact ELUT binary 3D LUT produced by tools/convert_luts.py:
     * 4-byte magic "ELUT", int32 size, 6x float32 domainMin/domainMax, size^3*3 uint16 LE.
     */
    fun parseBinary(inputStream: InputStream, fallbackTitle: String = "Custom LUT"): CubeLut3D {
        val bytes = inputStream.readBytes()
        if (bytes.size < 32) throw CubeLutParseException("ELUT file too short (${bytes.size} bytes)")
        val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val m0 = bb.get().toInt()
        val m1 = bb.get().toInt()
        val m2 = bb.get().toInt()
        val m3 = bb.get().toInt()
        if (m0 != 'E'.code || m1 != 'L'.code || m2 != 'U'.code || m3 != 'T'.code) {
            throw CubeLutParseException("Invalid ELUT magic header")
        }
        val size = bb.int
        if (size < 2 || size > MAX_LUT_SIZE) {
            throw CubeLutParseException("ELUT size=$size out of valid range 2..$MAX_LUT_SIZE")
        }
        val domainMin = floatArrayOf(bb.float, bb.float, bb.float)
        val domainMax = floatArrayOf(bb.float, bb.float, bb.float)
        val count = size * size * size * 3
        val expectedBytes = 32 + count * 2
        if (bytes.size < expectedBytes) {
            throw CubeLutParseException("Truncated ELUT payload: expected $expectedBytes bytes, got ${bytes.size}")
        }
        val floats = FloatArray(count)
        val inv = 1f / 65535f
        for (i in 0 until count) {
            floats[i] = (bb.short.toInt() and 0xFFFF) * inv
        }
        return CubeLut3D(
            title = fallbackTitle,
            size = size,
            domainMin = domainMin,
            domainMax = domainMax,
            data = floats
        )
    }

    fun parseLines(lines: Sequence<String>, fallbackTitle: String = "Custom LUT"): CubeLut3D {
        var title = fallbackTitle
        var lutSize = -1
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        var expectedTriplets = 0
        var floats = FloatArray(0)
        var cursor = 0

        val tokenList = ArrayList<String>(4)
        for (rawLine in lines) {
            val commentIdx = rawLine.indexOf('#')
            val endLimit = if (commentIdx >= 0) commentIdx else rawLine.length
            tokenList.clear()
            var pos = 0
            while (pos < endLimit) {
                while (pos < endLimit && rawLine[pos] <= ' ') pos++
                if (pos >= endLimit) break
                val start = pos
                while (pos < endLimit && rawLine[pos] > ' ') pos++
                tokenList.add(rawLine.substring(start, pos))
                if (tokenList.size >= 4) break
            }
            if (tokenList.isEmpty()) continue

            val first = tokenList[0]
            val c0 = first[0]
            val looksNumeric = (c0 in '0'..'9') || c0 == '-' || c0 == '+' || c0 == '.'
            if (looksNumeric) {
                if (tokenList.size < 3) {
                    throw CubeLutParseException("Unexpected .cube directive or incomplete triplet: '${rawLine.trim()}'")
                }
                if (lutSize < 2) {
                    throw CubeLutParseException("RGB sample data encountered before LUT_3D_SIZE declaration")
                }
                val r = tokenList[0].toFloatOrNull()
                val g = tokenList[1].toFloatOrNull()
                val b = tokenList[2].toFloatOrNull()
                if (r == null || g == null || b == null || !r.isFinite() || !g.isFinite() || !b.isFinite()) {
                    throw CubeLutParseException("Invalid non-numeric RGB entry: '${rawLine.trim()}'")
                }
                if (cursor + 3 > floats.size) {
                    throw CubeLutParseException("Too many RGB entries (expected $expectedTriplets for size $lutSize)")
                }
                floats[cursor++] = r
                floats[cursor++] = g
                floats[cursor++] = b
                continue
            }

            when (first.uppercase()) {
                "TITLE" -> {
                    val clean = rawLine.substring(0, endLimit).trim()
                    val quoted = clean.substringAfter("TITLE", "").trim().trim('"')
                    if (quoted.isNotEmpty()) title = quoted
                }
                "LUT_1D_SIZE" -> {
                    throw CubeLutParseException("1D .cube LUTs are not supported; supply a 3D LUT (LUT_3D_SIZE)")
                }
                "LUT_3D_SIZE" -> {
                    if (tokenList.size < 2) throw CubeLutParseException("Missing LUT_3D_SIZE value")
                    val n = tokenList[1].toIntOrNull()
                        ?: throw CubeLutParseException("Invalid LUT_3D_SIZE: ${tokenList[1]}")
                    if (n < 2 || n > MAX_LUT_SIZE) {
                        throw CubeLutParseException("LUT_3D_SIZE=$n out of valid range 2..$MAX_LUT_SIZE")
                    }
                    lutSize = n
                    expectedTriplets = n * n * n
                    floats = FloatArray(expectedTriplets * 3)
                }
                "DOMAIN_MIN" -> domainMin = parseVec3(tokenList, "DOMAIN_MIN")
                "DOMAIN_MAX" -> domainMax = parseVec3(tokenList, "DOMAIN_MAX")
                else -> {
                    throw CubeLutParseException("Unexpected .cube directive or incomplete triplet: '${rawLine.trim()}'")
                }
            }
        }

        if (lutSize < 2) {
            throw CubeLutParseException("Missing LUT_3D_SIZE declaration")
        }
        val actualTriplets = cursor / 3
        if (actualTriplets != expectedTriplets) {
            throw CubeLutParseException("Expected $expectedTriplets RGB triplets for LUT_3D_SIZE=$lutSize, got $actualTriplets")
        }
        for (c in 0..2) {
            if (domainMax[c] <= domainMin[c]) {
                throw CubeLutParseException("Invalid LUT domain bounds: min[${domainMin[c]}] >= max[${domainMax[c]}]")
            }
        }
        return CubeLut3D(title, lutSize, domainMin, domainMax, floats)
    }

    private fun parseVec3(tokens: List<String>, name: String): FloatArray {
        if (tokens.size < 4) throw CubeLutParseException("$name requires 3 floats")
        return floatArrayOf(
            tokens[1].toFloatOrNull() ?: throw CubeLutParseException("Invalid $name float: ${tokens[1]}"),
            tokens[2].toFloatOrNull() ?: throw CubeLutParseException("Invalid $name float: ${tokens[2]}"),
            tokens[3].toFloatOrNull() ?: throw CubeLutParseException("Invalid $name float: ${tokens[3]}")
        )
    }
}
