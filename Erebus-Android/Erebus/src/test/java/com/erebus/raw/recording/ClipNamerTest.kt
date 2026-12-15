package com.erebus.raw.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date

class ClipNamerTest {

    @Test
    fun formatClipName_followsCameraStyleSpec() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 12, 14, 0, 0)
        }
        val name = ClipNamer.formatClipName(reelNumber = 1, clipNumber = 7, date = Date(cal.timeInMillis), suffix = "k4")
        assertEquals("A001_C007_1212k4", name)
        assertTrue(Regex("""^A\d{3}_C\d{3}_\d{4}[a-z0-9]{2}$""").matches(name))

        val autoSuffix = ClipNamer.formatClipName(reelNumber = 12, clipNumber = 123, date = Date(cal.timeInMillis))
        assertTrue(Regex("""^A012_C123_1212[a-z0-9]{2}$""").matches(autoSuffix))
    }
}
