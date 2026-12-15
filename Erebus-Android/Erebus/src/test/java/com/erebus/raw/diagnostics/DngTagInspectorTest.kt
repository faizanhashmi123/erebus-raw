/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DngTagInspectorTest {
    @Rule
    @JvmField
    val tmp = TemporaryFolder()

    @Test
    fun parsesSyntheticCinemaDngWithAllRequiredTags() {
        val dng = tmp.newFile("sample.dng")
        val bytes = buildMinimalLittleEndianDng()
        dng.writeBytes(bytes)

        val report = DngTagInspector.inspectDng(dng)
        assertTrue(report.validTiffHeader)
        assertEquals("Erebus RAW", report.uniqueCameraModel)
        assertEquals(640, report.width)
        assertEquals(360, report.height)
        assertEquals(4, report.blackLevelCount)
        assertTrue(report.hasWhiteLevel)
        assertEquals(listOf(0, 1, 1, 2), report.cfaPatternBytes)
        assertTrue(report.hasColorMatrix1)
        assertTrue(report.hasAsShotNeutral)
        assertEquals(1.0 / 48.0, report.exposureTimeSec!!, 1e-4)
        assertEquals(400, report.isoSpeed)
        assertEquals(24000.0 / 1001.0, report.frameRate!!, 1e-4)
        assertEquals("00:01:02:05", report.timeCodeText)
        assertTrue(report.allRequiredTagsPresent())
    }

    @Test
    fun validatesWavHeaderAudioSyncAndGcsvFile() {
        val wav = tmp.newFile("test.wav")
        val sr = 48000
        val ch = 2
        val dataBytes = sr * ch * 2 // 1.0 second stereo PCM16
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(ch.toShort())
            putInt(sr)
            putInt(sr * ch * 2)
            putShort((ch * 2).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(dataBytes)
        }.array()
        RandomAccessFile(wav, "rw").use {
            it.write(hdr)
            it.setLength(44L + dataBytes)
        }

        val wr = DngTagInspector.inspectWav(wav)
        assertTrue(wr.valid)
        assertEquals(48000, wr.sampleRate)
        assertEquals(2, wr.channels)
        assertEquals(1.0, wr.durationSec, 1e-4)
        assertTrue(DngTagInspector.audioSyncOk(wr.durationSec, 1.05))
        assertFalse(DngTagInspector.audioSyncOk(wr.durationSec, 2.5))

        val gcsv = tmp.newFile("test.gcsv")
        gcsv.writeText(
            """
            GYROFLOW IMU LOG
            version,1.3
            id,Erebus_RAW
            orientation,XYZ
            note,timestamp_source=REALTIME
            tscale,0.000000001
            gscale,1.0
            ascale,1.0
            t,gx,gy,gz,ax,ay,az
            1000,0.01,0.02,0.03,0.1,0.2,9.8
            2000,0.01,0.02,0.03,0.1,0.2,9.8
            """.trimIndent()
        )
        val gr = DngTagInspector.inspectGcsv(gcsv)
        assertTrue(gr.validHeader)
        assertEquals(2, gr.sampleCount)
        assertTrue(gr.strictlyMonotonicTimestamps)
    }

    private fun buildMinimalLittleEndianDng(): ByteArray {
        val entriesCount = 12
        val ifdStart = 8
        val dataStart = ifdStart + 2 + entriesCount * 12 + 4
        val buf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)

        // Header: II, 42, IFD0 @ 8
        buf.put('I'.code.toByte()).put('I'.code.toByte())
        buf.putShort(42)
        buf.putInt(ifdStart)

        var dataCursor = dataStart
        fun allocBytes(b: ByteArray): Int {
            val pos = dataCursor
            buf.position(pos)
            buf.put(b)
            dataCursor += b.size
            return pos
        }
        fun allocRat(num: Int, den: Int): Int {
            val pos = dataCursor
            buf.position(pos)
            buf.putInt(num).putInt(den)
            dataCursor += 8
            return pos
        }
        fun allocDummyWords(count: Int, bytesPerWord: Int): Int {
            val pos = dataCursor
            dataCursor += count * bytesPerWord
            return pos
        }

        val offExp = allocRat(1, 48)
        val offModel = allocBytes("Erebus RAW\u0000".toByteArray(Charsets.US_ASCII))
        val offBlack = allocDummyWords(4, 8)
        val offCm1 = allocDummyWords(9, 8)
        val offWb = allocDummyWords(3, 8)
        // SMPTE TimeCode BCD: 00:01:02:05 -> byte0=0x05, byte1=0x02, byte2=0x01, byte3=0x00
        val offTc = allocBytes(byteArrayOf(0x05, 0x02, 0x01, 0x00, 0, 0, 0, 0))
        val offFps = allocRat(24000, 1001)

        buf.position(ifdStart)
        buf.putShort(entriesCount.toShort())

        fun writeEntry(tag: Int, type: Int, count: Int, valOrOff: Int) {
            buf.putShort(tag.toShort())
            buf.putShort(type.toShort())
            buf.putInt(count)
            buf.putInt(valOrOff)
        }
        fun writeEntryBytes4(tag: Int, type: Int, b0: Byte, b1: Byte, b2: Byte, b3: Byte) {
            buf.putShort(tag.toShort())
            buf.putShort(type.toShort())
            buf.putInt(4)
            buf.put(b0).put(b1).put(b2).put(b3)
        }

        writeEntry(0x0100, 4, 1, 640) // ImageWidth
        writeEntry(0x0101, 4, 1, 360) // ImageLength
        writeEntryBytes4(0x828E, 1, 0, 1, 1, 2) // CFAPattern2
        writeEntry(0x829A, 5, 1, offExp) // ExposureTime
        writeEntry(0x8827, 3, 1, 400) // ISO
        writeEntry(0xC614, 2, 11, offModel) // UniqueCameraModel
        writeEntry(0xC61A, 5, 4, offBlack) // BlackLevel
        writeEntry(0xC61D, 4, 1, 16384) // WhiteLevel
        writeEntry(0xC621, 10, 9, offCm1) // ColorMatrix1
        writeEntry(0xC628, 5, 3, offWb) // AsShotNeutral
        writeEntry(0xC763, 1, 8, offTc) // TimeCodes
        writeEntry(0xC764, 10, 1, offFps) // FrameRate

        buf.putInt(0) // next IFD = 0
        return buf.array().copyOf(dataCursor)
    }
}
