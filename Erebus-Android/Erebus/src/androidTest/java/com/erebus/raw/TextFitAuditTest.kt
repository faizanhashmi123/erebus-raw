package com.erebus.raw

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.erebus.raw.ui.TextFitHelper
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Automated UI layout & text-fit audit across all screens, sheets, and panels in:
 * - Portrait & Landscape orientations
 * - System font_scale 1.0 & 1.3 (via settings put system font_scale when permitted, plus Context fallback)
 * - Display sizes Small & Large (wm density override where supported)
 *
 * Fails if any visible TextView has ellipsisCount > 0, mid-word / non-whitespace line break,
 * text clipped beyond its box or non-scrolling ancestor bounds, or if landscape Menu/Export sheet
 * violates the <=420dp scrollable side sheet / >=56dp row rule.
 */
@RunWith(AndroidJUnit4::class)
class TextFitAuditTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        android.Manifest.permission.CAMERA,
        android.Manifest.permission.RECORD_AUDIO
    )

    @Test
    fun allScreensPanelsAndSheets_neverCutOrSplitText_acrossOrientationsFontScalesAndDisplaySizes() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        ctx.getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("use_fake_camera", true)
            .putBoolean("ui_sounds_enabled", false)
            .commit()

        val initialDensity = queryInitialDensity()
        val initialFontScale = querySystemFontScale()

        val displayProfiles = if (canChangeDensity()) {
            listOf(
                "small_display" to (initialDensity * 0.85f).toInt().coerceAtLeast(320),
                "large_display" to (initialDensity * 1.28f).toInt().coerceAtMost(560)
            )
        } else {
            listOf("device_default_display" to initialDensity)
        }

        val allViolations = mutableListOf<String>()

        try {
            // 1. Test default display at font_scale = 1.0, and font_scale = 1.3 across Small & Large display
            val matrix = mutableListOf<Triple<String, Float, Int?>>()
            matrix += Triple("scale1.0_default", 1.0f, null)
            for ((dispName, dpi) in displayProfiles) {
                matrix += Triple("scale1.3_$dispName", 1.3f, dpi)
            }

            for ((profileName, fontScale, dpi) in matrix) {
                if (dpi != null) {
                    runShell("wm density $dpi")
                    Thread.sleep(300L)
                }
                val shellScaleOk = applySystemFontScale(fontScale)
                Thread.sleep(300L)

                for (orientation in listOf(
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "portrait",
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "landscape"
                )) {
                    val tag = "${profileName}_${orientation.second}"
                    auditCinemaCamera(tag, orientation.first, if (shellScaleOk) null else fontScale, allViolations)
                    auditDiagnostics(tag, orientation.first, if (shellScaleOk) null else fontScale, allViolations)
                    auditClipBrowser(tag, orientation.first, if (shellScaleOk) null else fontScale, allViolations)
                    auditSettingsScreen(tag, orientation.first, if (shellScaleOk) null else fontScale, allViolations)
                    auditSplash(tag, orientation.first, if (shellScaleOk) null else fontScale, allViolations)
                }
            }
        } finally {
            runShell("wm density reset")
            if (initialFontScale != null) {
                applySystemFontScale(initialFontScale)
            } else {
                applySystemFontScale(1.0f)
            }
        }

        assertTrue(
            "Found ${allViolations.size} text-fit violations:\n" + allViolations.take(80).joinToString("\n"),
            allViolations.isEmpty()
        )
    }

    private fun auditCinemaCamera(
        tag: String,
        orientation: Int,
        fallbackFontScale: Float?,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = orientation
                if (fallbackFontScale != null) forceActivityFontScale(act, fallbackFontScale)
            }
            instr.waitForIdleSync()
            Thread.sleep(250L)

            // Home screen (RAW VIDEO)
            auditActivityRoot("$tag/CameraHome", scenario, outViolations)

            // Format chips strips (Res, FPS, Aspect)
            for ((chipId, name) in listOf(
                R.id.chipResolutionBtn to "FormatRes",
                R.id.chipFpsBtn to "FormatFps",
                R.id.chipAspectBtn to "FormatAspect"
            )) {
                scenario.onActivity { act ->
                    act.findViewById<View>(chipId).performClick()
                }
                instr.waitForIdleSync()
                auditActivityRoot("$tag/$name", scenario, outViolations)
                scenario.onActivity { act ->
                    if (act.findViewById<View>(R.id.formatStripContainer).visibility == View.VISIBLE) {
                        act.findViewById<View>(chipId).performClick()
                    }
                }
                instr.waitForIdleSync()
            }

            // Dial sheets: EI, Shutter, WB (Kelvin + Tint), Focus
            for ((tileId, name) in listOf(
                R.id.tileEi to "DialEI",
                R.id.tileShutter to "DialShutter",
                R.id.tileWb to "DialWB",
                R.id.tileFocus to "DialFocus"
            )) {
                scenario.onActivity { act -> act.findViewById<View>(tileId).performClick() }
                instr.waitForIdleSync()
                auditActivityRoot("$tag/$name", scenario, outViolations)
                scenario.onActivity { act ->
                    if (act.findViewById<View>(R.id.bottomSheetPanel).visibility == View.VISIBLE) {
                        act.findViewById<View>(tileId).performClick()
                    }
                }
                instr.waitForIdleSync()
            }

            // Monitor 2x4 panel
            scenario.onActivity { act -> act.findViewById<View>(R.id.tileMonitor).performClick() }
            instr.waitForIdleSync()
            auditActivityRoot("$tag/MonitorSheet", scenario, outViolations)
            scenario.onActivity { act -> act.findViewById<View>(R.id.tileMonitor).performClick() }
            instr.waitForIdleSync()

            // Look strip in LOG VIDEO & Photo Filter strip in RAW PHOTO
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeLogVideoBtn).performClick()
                act.findViewById<View>(R.id.tileLut).performClick()
            }
            instr.waitForIdleSync()
            auditActivityRoot("$tag/LookStrip", scenario, outViolations)
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeRawPhotoBtn).performClick()
                if (act.findViewById<View>(R.id.bottomSheetPanel).visibility != View.VISIBLE) {
                    act.findViewById<View>(R.id.tileLut).performClick()
                }
            }
            instr.waitForIdleSync()
            auditActivityRoot("$tag/PhotoFilterStrip", scenario, outViolations)
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeRawVideoBtn).performClick()
            }
            instr.waitForIdleSync()

            // Menu / Settings sheet across all 5 tabs + verify landscape side-sheet & >=56dp rows
            scenario.onActivity { act -> act.findViewById<View>(R.id.menuBtn).performClick() }
            instr.waitForIdleSync()

            var tabCount = 0
            scenario.onActivity { act ->
                tabCount = act.findViewById<LinearLayout>(R.id.menuTabsColumn).childCount
            }
            for (t in 0 until tabCount) {
                scenario.onActivity { act ->
                    val tabs = act.findViewById<LinearLayout>(R.id.menuTabsColumn)
                    if (t < tabs.childCount) tabs.getChildAt(t).performClick()
                }
                instr.waitForIdleSync()
                auditActivityRoot("$tag/MenuTab$t", scenario, outViolations)

                scenario.onActivity { act ->
                    val dm = act.resources.displayMetrics
                    val sheet = act.findViewById<View>(R.id.menuSheetCard)
                    if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE && sheet.visibility == View.VISIBLE) {
                        val widthDp = sheet.width / dm.density
                        if (widthDp > 422f) {
                            outViolations += "[$tag/MenuTab$t] Landscape menu side-sheet width ${widthDp}dp exceeds 420dp"
                        }
                        if (sheet.height < (dm.heightPixels * 0.7f)) {
                            outViolations += "[$tag/MenuTab$t] Landscape menu looks like short bottom sheet instead of full-height side sheet (${sheet.height}px vs ${dm.heightPixels}px)"
                        }
                    }
                    val rows = act.findViewById<LinearLayout>(R.id.menuRowsContainer)
                    val minRowPx = (55.5f * dm.density).toInt()
                    for (r in 0 until rows.childCount) {
                        val child = rows.getChildAt(r)
                        if (child is ViewGroup && child.isClickable && child.visibility == View.VISIBLE) {
                            if (child.height < minRowPx) {
                                outViolations += "[$tag/MenuTab$t] Menu row $r height ${child.height}px < 56dp (${minRowPx}px)"
                            }
                        }
                    }
                }
            }

            scenario.onActivity { act -> act.findViewById<View>(R.id.menuCloseBtn).performClick() }
            instr.waitForIdleSync()
        }
    }

    private fun auditDiagnostics(
        tag: String,
        orientation: Int,
        fallbackFontScale: Float?,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(DiagnosticsActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = orientation
                if (fallbackFontScale != null) forceActivityFontScale(act, fallbackFontScale)
            }
            instr.waitForIdleSync()
            Thread.sleep(200L)
            auditActivityRoot("$tag/Diagnostics", scenario, outViolations)
        }
    }

    private fun auditClipBrowser(
        tag: String,
        orientation: Int,
        fallbackFontScale: Float?,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(ConvertVideoActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = orientation
                if (fallbackFontScale != null) forceActivityFontScale(act, fallbackFontScale)
            }
            instr.waitForIdleSync()
            Thread.sleep(200L)
            auditActivityRoot("$tag/ClipBrowser", scenario, outViolations)

            // Also inspect Detail + Export sheet overlays if shown
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.clipDetailOverlay)?.visibility = View.VISIBLE
                act.findViewById<TextView>(R.id.detailClipName)?.text = "A001_C004_121401_S_LOG3_MON709"
                act.findViewById<View>(R.id.exportSheetOverlay)?.visibility = View.VISIBLE
            }
            instr.waitForIdleSync()
            auditActivityRoot("$tag/ClipExportSheet", scenario, outViolations)
        }
    }

    private fun auditSettingsScreen(
        tag: String,
        orientation: Int,
        fallbackFontScale: Float?,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = orientation
                if (fallbackFontScale != null) forceActivityFontScale(act, fallbackFontScale)
            }
            instr.waitForIdleSync()
            Thread.sleep(150L)
            auditActivityRoot("$tag/Settings", scenario, outViolations)
        }
    }

    private fun auditSplash(
        tag: String,
        orientation: Int,
        fallbackFontScale: Float?,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instr.targetContext, SplashActivity::class.java).apply {
            putExtra("stay_for_test", true)
        }
        ActivityScenario.launch<SplashActivity>(intent).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = orientation
                if (fallbackFontScale != null) forceActivityFontScale(act, fallbackFontScale)
            }
            instr.waitForIdleSync()
            auditActivityRoot("$tag/Splash", scenario, outViolations)
        }
    }

    private fun <T : android.app.Activity> auditActivityRoot(
        screenLabel: String,
        scenario: ActivityScenario<T>,
        outViolations: MutableList<String>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        instr.waitForIdleSync()
        Thread.sleep(50L)
        instr.waitForIdleSync()
        scenario.onActivity { act ->
            val root = act.window.decorView.findViewById<View>(android.R.id.content) ?: act.window.decorView
            if (root.isLayoutRequested && root.width > 0 && root.height > 0) {
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY)
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            val list = TextFitHelper.auditViewHierarchy(screenLabel, root)
            list.forEach { outViolations += it.toString() }
        }
    }

    @Suppress("DEPRECATION")
    private fun forceActivityFontScale(activity: android.app.Activity, fontScale: Float) {
        val res = activity.resources
        val cfg = Configuration(res.configuration)
        cfg.fontScale = fontScale
        res.updateConfiguration(cfg, res.displayMetrics)
        activity.window.decorView.requestLayout()
    }

    private fun runShell(cmd: String): String {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        return try {
            val pfd = uiAuto.executeShellCommand(cmd)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun applySystemFontScale(scale: Float): Boolean {
        val out = runShell("settings put system font_scale $scale")
        val check = querySystemFontScale()
        return out.isEmpty() && check != null && kotlin.math.abs(check - scale) < 0.05f
    }

    private fun querySystemFontScale(): Float? =
        runShell("settings get system font_scale").trim().toFloatOrNull()

    private fun queryInitialDensity(): Int {
        val out = runShell("wm density")
        val regex = Regex("(\\d+)")
        return regex.find(out)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 420
    }

    private fun canChangeDensity(): Boolean {
        val out = runShell("wm density")
        return out.contains("density", ignoreCase = true)
    }
}
