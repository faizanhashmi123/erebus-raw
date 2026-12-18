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
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class HighSpeedProbeTest {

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

    private data class Snapshot(
        val label: String,
        val holdVis: Boolean,
        val meanRgb: Triple<Double, Double, Double>,
        val maxRgb: Int,
        val fpsText: String
    )

    private fun sampleViewfinder(
        scenario: ActivityScenario<CinemaCameraActivity>,
        label: String
    ): Snapshot {
        var gl: GLSurfaceView? = null
        var holdVis = true
        var fpsText = ""
        scenario.onActivity { act ->
            gl = findGlView(act.window.decorView)
            holdVis = act.findViewById<ImageView>(R.id.blurredHoldImageView).visibility == View.VISIBLE
            fpsText = act.findViewById<TextView>(R.id.chipFpsText).text?.toString() ?: ""
        }
        val glView = gl!!
        val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        val copyLatch = CountDownLatch(1)
        var copyRes = -1
        Handler(Looper.getMainLooper()).post {
            PixelCopy.request(glView, bmp, { res ->
                copyRes = res
                copyLatch.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        copyLatch.await(2000, TimeUnit.MILLISECONDS)
        var sr = 0L; var sg = 0L; var sb = 0L; var mx = 0
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (c in px) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            sr += r; sg += g; sb += b
            mx = maxOf(mx, r, g, b)
        }
        bmp.recycle()
        val n = px.size.toDouble()
        val snap = Snapshot(
            label = label,
            holdVis = holdVis,
            meanRgb = Triple(sr / n, sg / n, sb / n),
            maxRgb = mx,
            fpsText = fpsText
        )
        Log.e(
            "EREBUS_VF_CHECK",
            "$label: copyRes=$copyRes holdVis=$holdVis fps='$fpsText' mean=(${
                "%.1f".format(snap.meanRgb.first)
            },${"%.1f".format(snap.meanRgb.second)},${"%.1f".format(snap.meanRgb.third)}) max=$mx"
        )
        return snap
    }

    private fun switchMode(scenario: ActivityScenario<CinemaCameraActivity>, btnId: Int) {
        scenario.onActivity { act ->
            act.findViewById<View>(btnId).performClick()
        }
        Thread.sleep(2500)
    }

    private fun collectVisibleTexts(v: View?, out: MutableList<String>) {
        if (v is TextView && v.isShown) {
            val t = v.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) out.add(t)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectVisibleTexts(v.getChildAt(i), out)
        }
    }

    private fun switchStripOption(scenario: ActivityScenario<CinemaCameraActivity>, chipBtnId: Int, label: String) {
        scenario.onActivity { act ->
            val container = act.findViewById<View>(R.id.formatStripContainer)
            val alreadyInStrip = container?.isShown == true && findTextView(container, label) != null
            if (!alreadyInStrip) {
                act.findViewById<View>(chipBtnId).performClick()
            }
        }
        Thread.sleep(300)
        var clicked = false
        var seenTexts = emptyList<String>()
        scenario.onActivity { act ->
            val container = act.findViewById<View>(R.id.formatStripContainer)
            if (container?.isShown != true) {
                act.findViewById<View>(chipBtnId).performClick()
            }
            val target = findTextView(container ?: act.window.decorView, label)
            if (target != null) {
                target.performClick()
                clicked = true
            } else {
                val list = mutableListOf<String>()
                collectVisibleTexts(container ?: act.window.decorView, list)
                seenTexts = list
            }
        }
        assertTrue("Strip pill '$label' not found; visible=$seenTexts", clicked)
        Thread.sleep(2500)
    }

    private fun switchRes(scenario: ActivityScenario<CinemaCameraActivity>, label: String) =
        switchStripOption(scenario, R.id.chipResolutionBtn, label)

    private fun switchFps(scenario: ActivityScenario<CinemaCameraActivity>, label: String) =
        switchStripOption(scenario, R.id.chipFpsBtn, label)

    @Test
    fun verifyNormal50And60AndRawLogFpsSwitchesOnPhone() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            "CAMERA permission required",
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            Thread.sleep(2500)

            switchMode(scenario, R.id.modeNormalBtn)
            switchRes(scenario, "1080p")
            switchFps(scenario, "30")
            val n30 = sampleViewfinder(scenario, "NORMAL_30")

            switchFps(scenario, "50")
            val n50 = sampleViewfinder(scenario, "NORMAL_50")
            assertTrue("Expected NORMAL_50 fpsText='50', got '${n50.fpsText}'", n50.fpsText.startsWith("50"))

            switchFps(scenario, "60")
            val n60 = sampleViewfinder(scenario, "NORMAL_60")
            assertTrue("Expected NORMAL_60 fpsText='60', got '${n60.fpsText}'", n60.fpsText.startsWith("60"))

            switchFps(scenario, "30")
            val n30Back = sampleViewfinder(scenario, "NORMAL_30_BACK")
            assertTrue("Expected NORMAL_30_BACK fpsText='30', got '${n30Back.fpsText}'", n30Back.fpsText.startsWith("30"))

            switchMode(scenario, R.id.modeLogVideoBtn)
            switchRes(scenario, "1080p")
            switchFps(scenario, "25")
            val l25 = sampleViewfinder(scenario, "LOG_25")
            switchFps(scenario, "30")
            val l30 = sampleViewfinder(scenario, "LOG_30")
            switchFps(scenario, "60")
            val l60 = sampleViewfinder(scenario, "LOG_60")

            switchMode(scenario, R.id.modeRawVideoBtn)
            switchFps(scenario, "25")
            val r25 = sampleViewfinder(scenario, "RAW_25")
            switchFps(scenario, "30")
            val r30 = sampleViewfinder(scenario, "RAW_30")

            val all = listOf(n30, n50, n60, n30Back, l25, l30, l60, r25, r30)
            for (s in all) {
                assertFalse("${s.label} stuck with blurredHoldOverlay", s.holdVis)
                val lum = (s.meanRgb.first + s.meanRgb.second + s.meanRgb.third) / 3.0
                assertTrue("${s.label} viewfinder is pitch black (mean=${s.meanRgb}, max=${s.maxRgb})", lum > 5.0 || s.maxRgb > 40)
            }
        }
    }
}
