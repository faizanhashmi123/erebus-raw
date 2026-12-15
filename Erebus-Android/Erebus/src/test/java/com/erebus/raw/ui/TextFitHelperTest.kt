package com.erebus.raw.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFitHelperTest {

    // Simple deterministic proportional font model (~0.58 * textPx per char)
    private val monoMeasure: (String, Float) -> Float = { s, px -> s.length * px * 0.58f }

    @Test
    fun computeProgressiveFit_step1WrapsAtSpacesBeforeShrinking() {
        // Width fits "Shutter" (7 chars) and "angle" (5 chars) on separate lines at 13 sp (2.0 density -> 182 px)
        val res = TextFitHelper.computeProgressiveFit(
            fullText = "Shutter angle",
            availableWidthPx = 120f,
            scaledDensity = 2.0f,
            maxTextSp = 13f,
            minTextSp = 11f,
            maxLines = 2,
            measureTextPx = monoMeasure
        )
        assertEquals("Shutter angle", res.text)
        assertEquals(13f, res.textSizeSp, 0.01f)
        assertFalse(res.usedShortLabel)
    }

    @Test
    fun computeProgressiveFit_step2AutosizesDownTo11SpWhenNeeded() {
        // 13sp*2.0*0.58*9 ("Histogram") = 135.72px > 120px, while 11sp*2.0*0.58*9 = 114.84px <= 120px
        val res = TextFitHelper.computeProgressiveFit(
            fullText = "Histogram",
            availableWidthPx = 120f,
            scaledDensity = 2.0f,
            maxTextSp = 13f,
            minTextSp = 11f,
            maxLines = 2,
            measureTextPx = monoMeasure
        )
        assertEquals("Histogram", res.text)
        assertTrue("Expected autosize shrink below 13sp, got ${res.textSizeSp}", res.textSizeSp < 13f)
        assertTrue("Expected floor >= 11sp, got ${res.textSizeSp}", res.textSizeSp >= 11f)
        assertFalse(res.usedShortLabel)
    }

    @Test
    fun computeProgressiveFit_step3UsesShortLabelWhenStillTooNarrowAt11Sp() {
        // "Shutter" even at 11sp*2.6 (1.3 fontScale * 2 density) * 0.58 = ~16.6px/char:
        // Wait: test "White balance" or "Shutter angle" forced onto 1 line in 110px at high fontScale (3.0)
        // "Shutter" = 7*11*3*0.58 = 133.9px vs "Shutter angle" on 1 line -> if "White balance" vs "WB":
        val res = TextFitHelper.computeProgressiveFit(
            fullText = "White balance",
            availableWidthPx = 85f,
            scaledDensity = 2.6f,
            maxTextSp = 13f,
            minTextSp = 11f,
            maxLines = 1,
            measureTextPx = monoMeasure
        )
        assertEquals("WB", res.text)
        assertTrue(res.usedShortLabel)
    }
}
