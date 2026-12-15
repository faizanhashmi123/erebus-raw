package com.erebus.raw.cinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookThumbnailGeneratorTest {

    @Test
    fun cacheKeyIncludesLookIdVersionPhotoIdAndVariant() {
        val k1 = LookThumbnailGenerator.cacheFileName("curve_ARRI_LOGC3", "2", "fruit", isFlat = false)
        val k2 = LookThumbnailGenerator.cacheFileName("curve_ARRI_LOGC3", "2", "skin", isFlat = false)
        val k3 = LookThumbnailGenerator.cacheFileName("curve_ARRI_LOGC3", "3", "fruit", isFlat = false)
        val k4 = LookThumbnailGenerator.cacheFileName("curve_ARRI_LOGC3", "2", "fruit", isFlat = true)

        assertTrue(k1.contains("curve_ARRI_LOGC3"))
        assertTrue(k1.contains("v2"))
        assertTrue(k1.contains("fruit"))
        assertTrue(k1.endsWith("_rec709.png"))
        assertTrue(k4.endsWith("_flat.png"))
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
        assertNotEquals(k1, k4)
    }

    @Test
    fun thumbnailDimensionsAndReferencePhotosMatchSpec() {
        assertEquals(156, LookThumbnailGenerator.THUMB_WIDTH)
        assertEquals(140, LookThumbnailGenerator.THUMB_HEIGHT)
        assertEquals(3, ReferencePhotoId.entries.size)
        assertEquals(ReferencePhotoId.SKIN, ReferencePhotoId.FRUIT.next())
        assertEquals(ReferencePhotoId.SKY, ReferencePhotoId.SKIN.next())
        assertEquals(ReferencePhotoId.FRUIT, ReferencePhotoId.SKY.next())
    }
}
