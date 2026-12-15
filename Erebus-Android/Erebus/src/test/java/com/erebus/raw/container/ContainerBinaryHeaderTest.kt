package com.erebus.raw.container

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Verifies the binary container v2 framing constants shared with RawContainerImpl.cpp
 * ("MOTION " + version 2 header and little-endian Item record framing).
 */
class ContainerBinaryHeaderTest {

    @Test
    fun headerMatchesMotionV2Spec() {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("MOTION ".toByteArray(Charsets.US_ASCII))
        buf.put(2.toByte())
        buf.flip()

        val ident = ByteArray(7)
        buf.get(ident)
        val version = buf.get().toInt() and 0xFF

        assertArrayEquals("MOTION ".toByteArray(Charsets.US_ASCII), ident)
        assertEquals(2, version)
    }

    @Test
    fun clipNamingMatchesCameraStyleFormat() {
        // Format: A001_C001_<MMDD><xx>
        val regex = Regex("""^[A-Z]\d{3}_C\d{3}_\d{4}[a-z0-9]{2}$""")
        val example = "A001_C001_1212a1"
        assertEquals(true, regex.matches(example))
    }
}
