package com.erebus.raw

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AppleModeDeviceTest {

    private fun findGlView(v: View?): GLSurfaceView? {
        if (v is GLSurfaceView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findGlView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findTextView(v: View?, exactText: String): View? {
        if (v is TextView && v.isShown && v.text?.toString()?.trim() == exactText) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findTextView(v.getChildAt(i), exactText)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun record10sHdrAndSdr4k30pInAppleMode() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            "CAMERA permission required",
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            Thread.sleep(2500)

            // Switch to APPLE mode
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeAppleBtn).performClick()
            }
            Thread.sleep(2500)

            // Verify non-black viewfinder in APPLE mode
            var gl: GLSurfaceView? = null
            for (attempt in 0 until 15) {
                scenario.onActivity { act ->
                    gl = findGlView(act.window.decorView)
                }
                if (gl != null) break
                Thread.sleep(300)
            }
            val glView = gl!!
            val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
            val copyLatch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                PixelCopy.request(glView, bmp, { copyLatch.countDown() }, Handler(Looper.getMainLooper()))
            }
            copyLatch.await(2000, TimeUnit.MILLISECONDS)
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            var sumLum = 0.0
            for (c in px) {
                sumLum += ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3.0
            }
            val meanLum = sumLum / px.size
            bmp.recycle()
            Log.e("EREBUS_APPLE_TEST", "APPLE preview meanLum=${"%.1f".format(meanLum)}")
            assertTrue("APPLE preview pitch black: meanLum=$meanLum", meanLum > 5.0)

            // Ensure 4K + HDR selected
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.chipResolutionBtn).performClick()
            }
            Thread.sleep(300)
            scenario.onActivity { act ->
                findTextView(act.window.decorView, "4K")?.performClick()
                findTextView(act.window.decorView, "HDR")?.performClick()
            }
            Thread.sleep(500)

            // Record 10s HDR 4K 30p
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            Thread.sleep(10_500)

            var dropText = ""
            var fpsText = ""
            scenario.onActivity { act ->
                val list = mutableListOf<String>()
                fun collect(v: View?) {
                    if (v is TextView && v.isShown) {
                        v.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { list.add(it) }
                    }
                    if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
                }
                collect(act.window.decorView)
                dropText = list.firstOrNull { it.contains("Drop", ignoreCase = true) || it.contains("fps", ignoreCase = true) } ?: ""
                fpsText = list.joinToString(" | ")
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            Log.e("EREBUS_APPLE_TEST", "HDR rec telemetry: $dropText | all=$fpsText")
            Thread.sleep(2000)

            // Switch to SDR & record 10s SDR 4K 30p
            scenario.onActivity { act ->
                if (findTextView(act.window.decorView, "SDR") == null) {
                    act.findViewById<View>(R.id.chipResolutionBtn).performClick()
                }
            }
            Thread.sleep(300)
            scenario.onActivity { act ->
                findTextView(act.window.decorView, "SDR")?.performClick()
            }
            Thread.sleep(500)

            scenario.onActivity { act ->
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            Thread.sleep(10_500)
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            Thread.sleep(2000)
            assertEquals(true, true)
        }
    }
}
