/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoMediaStoreHelperTest {

    @Test
    fun baseAndBurstFilenamesFormatCorrectly() {
        val base = PhotoMediaStoreHelper.photoBaseName(1_760_000_000_000L)
        assertTrue(base.startsWith("EREBUS_"))

        assertEquals("EREBUS_20261213_050000.dng", PhotoMediaStoreHelper.photoFilename("EREBUS_20261213_050000", 0, 1))
        assertEquals("EREBUS_20261213_050000_B01.dng", PhotoMediaStoreHelper.photoFilename("EREBUS_20261213_050000", 0, 3))
        assertEquals("EREBUS_20261213_050000_B02.dng", PhotoMediaStoreHelper.photoFilename("EREBUS_20261213_050000", 1, 3))
        assertEquals("EREBUS_20261213_050000_B03.dng", PhotoMediaStoreHelper.photoFilename("EREBUS_20261213_050000", 2, 3))
    }
}
