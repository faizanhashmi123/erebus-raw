package com.erebus.raw

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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

    private fun dispatchDrag(host: View, xFrac: Float, startYFrac: Float, endYFrac: Float, steps: Int = 10) {
        val w = host.width.toFloat().coerceAtLeast(100f)
        val h = host.height.toFloat().coerceAtLeast(100f)
        val x = w * xFrac
        val y0 = h * startYFrac
        val y1 = h * endYFrac
        val t0 = SystemClock.uptimeMillis()
        host.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y0, 0))
        for (i in 1..steps) {
            val t = t0 + i * 25L
            val y = y0 + (y1 - y0) * (i.toFloat() / steps)
            host.dispatchTouchEvent(MotionEvent.obtain(t0, t, MotionEvent.ACTION_MOVE, x, y, 0))
        }
        val tEnd = t0 + (steps + 1) * 25L
        host.dispatchTouchEvent(MotionEvent.obtain(t0, tEnd, MotionEvent.ACTION_UP, x, y1, 0))
    }

    private fun dispatchTap(host: View, xFrac: Float, yFrac: Float) {
        val w = host.width.toFloat().coerceAtLeast(100f)
        val h = host.height.toFloat().coerceAtLeast(100f)
        val x = w * xFrac
        val y = h * yFrac
        val t0 = SystemClock.uptimeMillis()
        host.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0))
        host.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 30L, MotionEvent.ACTION_UP, x, y, 0))
    }

    private fun dispatchHorizSwipe(host: View, startXFrac: Float, endXFrac: Float, yFrac: Float = 0.5f) {
        val w = host.width.toFloat().coerceAtLeast(100f)
        val h = host.height.toFloat().coerceAtLeast(100f)
        val x0 = w * startXFrac
        val x1 = w * endXFrac
        val y = h * yFrac
        val t0 = SystemClock.uptimeMillis()
        host.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x0, y, 0))
        for (i in 1..6) {
            val t = t0 + i * 20L
            val x = x0 + (x1 - x0) * (i / 6f)
            host.dispatchTouchEvent(MotionEvent.obtain(t0, t, MotionEvent.ACTION_MOVE, x, y, 0))
        }
        host.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 140L, MotionEvent.ACTION_UP, x1, y, 0))
    }

    @Test
    fun verifyEdgeSwipesAndQuickSharePerfAndClips() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            "CAMERA permission required",
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            Thread.sleep(2500)

            var gl: GLSurfaceView? = null
            for (attempt in 0 until 20) {
                scenario.onActivity { act ->
                    gl = findGlView(act.window.decorView)
                }
                if (gl != null) break
                Thread.sleep(300)
            }
            val glView = gl!!

            // 1. Task 1: Edge swipes (left brightness up/down, right zoom up/down, idle + recording, tap focus, center swipe)
            var evAfterUp = ""
            var evAfterDown = ""
            var zoomAfterUp = ""
            var zoomAfterDown = ""
            scenario.onActivity { act ->
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                dispatchDrag(host, xFrac = 0.10f, startYFrac = 0.70f, endYFrac = 0.35f)
            }
            Thread.sleep(400)
            scenario.onActivity { act ->
                evAfterUp = act.findViewById<TextView>(R.id.evCompValueText).text?.toString() ?: ""
                val evVis = act.findViewById<View>(R.id.evCompContainer).visibility == View.VISIBLE
                assertTrue("Left-edge up must show EV bar; vis=$evVis label=$evAfterUp", evVis && evAfterUp.startsWith("+"))
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                dispatchDrag(host, xFrac = 0.10f, startYFrac = 0.35f, endYFrac = 0.75f)
            }
            Thread.sleep(400)
            scenario.onActivity { act ->
                evAfterDown = act.findViewById<TextView>(R.id.evCompValueText).text?.toString() ?: ""
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                dispatchDrag(host, xFrac = 0.90f, startYFrac = 0.75f, endYFrac = 0.35f)
            }
            Thread.sleep(400)
            scenario.onActivity { act ->
                zoomAfterUp = act.findViewById<TextView>(R.id.zoomPillBtn).text?.toString() ?: ""
                assertTrue("Right-edge up while idle must zoom > 1.0x, got $zoomAfterUp", zoomAfterUp != "1.0x")
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                dispatchDrag(host, xFrac = 0.90f, startYFrac = 0.35f, endYFrac = 0.85f)
            }
            Thread.sleep(400)
            scenario.onActivity { act ->
                zoomAfterDown = act.findViewById<TextView>(R.id.zoomPillBtn).text?.toString() ?: ""
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                dispatchTap(host, 0.50f, 0.50f)
            }
            Thread.sleep(300)
            scenario.onActivity { act ->
                val reticleVis = act.findViewById<View>(R.id.focusReticleView).visibility == View.VISIBLE
                assertTrue("Center tap to focus must show reticle", reticleVis)
                val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                // Start in RAW_VIDEO, center swipe left moves to LOG_VIDEO
                dispatchHorizSwipe(host, 0.70f, 0.30f)
            }
            Thread.sleep(800)
            Log.e(
                "EREBUS_APPLE_TEST",
                "Edge swipes idle: evUp=$evAfterUp evDown=$evAfterDown zoomUp=$zoomAfterUp zoomDown=$zoomAfterDown"
            )

            // 2. Switch to QUICK SHARE (CaptureMode.APPLE) and verify non-black preview
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeAppleBtn).performClick()
            }
            Thread.sleep(2500)
            val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
            val copyLatch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                PixelCopy.request(glView, bmp, { copyLatch.countDown() }, Handler(Looper.getMainLooper()))
            }
            copyLatch.await(2000, TimeUnit.MILLISECONDS)
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            var sumLum = 0.0
            for (c in px) sumLum += ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF)) / 3.0
            val meanLum = sumLum / px.size
            bmp.recycle()
            Log.e("EREBUS_APPLE_TEST", "QUICK SHARE preview meanLum=${"%.1f".format(meanLum)}")
            assertTrue("QUICK SHARE preview pitch black: meanLum=$meanLum", meanLum > 5.0)

            // Helper to record in QUICK SHARE
            fun recordClip(resLabel: String, fmtLabel: String, durMs: Long, testEdgeDuringRec: Boolean = false) {
                scenario.onActivity { act ->
                    act.findViewById<View>(R.id.chipResolutionBtn).performClick()
                }
                Thread.sleep(300)
                scenario.onActivity { act ->
                    findTextView(act.window.decorView, resLabel)?.performClick()
                    findTextView(act.window.decorView, fmtLabel)?.performClick()
                }
                Thread.sleep(400)
                scenario.onActivity { act ->
                    act.findViewById<View>(R.id.chipResolutionBtn).performClick()
                }
                Thread.sleep(400)
                scenario.onActivity { act ->
                    act.findViewById<View>(R.id.recordBtn).performClick()
                }
                if (testEdgeDuringRec) {
                    Thread.sleep(2000)
                    scenario.onActivity { act ->
                        val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                        dispatchDrag(host, xFrac = 0.10f, startYFrac = 0.70f, endYFrac = 0.40f)
                        dispatchDrag(host, xFrac = 0.90f, startYFrac = 0.75f, endYFrac = 0.45f)
                    }
                    Thread.sleep(400)
                    scenario.onActivity { act ->
                        val evVisRec = act.findViewById<View>(R.id.evCompContainer).visibility == View.VISIBLE
                        val recZoom = act.findViewById<TextView>(R.id.recordingZoomValueText).text?.toString() ?: ""
                        Log.e("EREBUS_APPLE_TEST", "Edge swipes during rec: evVis=$evVisRec zoom=$recZoom")
                        assertTrue("EV bar must show on left-edge swipe during recording", evVisRec)
                        val host = act.findViewById<View>(R.id.viewfinderSurfaceHost)
                        dispatchDrag(host, xFrac = 0.90f, startYFrac = 0.45f, endYFrac = 0.85f)
                    }
                    Thread.sleep((durMs - 2400L).coerceAtLeast(1000L))
                } else {
                    Thread.sleep(durMs)
                }
                scenario.onActivity { act ->
                    act.findViewById<View>(R.id.recordBtn).performClick()
                }
                Thread.sleep(1500)
            }

            // Record 1080p SDR (4.5s for perf), 1080p HDR (4.5s for perf), 4K HDR (10.5s for Task 7 + edge test), 4K SDR (10.5s for Task 7)
            recordClip("1080p", "SDR", 4500L)
            recordClip("1080p", "HDR", 4500L)
            recordClip("4K", "HDR", 10_500L, testEdgeDuringRec = true)
            recordClip("4K", "SDR", 10_500L)
        }
    }
}
