package com.erebus.raw

import android.content.ContentUris
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.erebus.raw.cinema.CaptureMode
import com.erebus.raw.cinema.CropPreset
import com.erebus.raw.capability.LogVideoEncoderProbe
import com.erebus.raw.cinema.RulerDialView
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.ui.CropDragOverlayView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Instrumented UI crash & regression suite for the redesigned Erebus interface:
 * 1. Verifies default minimal home chrome (no open sheets/strips, no timecode, Look tile only in LOG).
 * 2. Taps format chips/strips, lens pills, every bottom tile (EI/Shutter/WB/Focus/Look/Monitor),
 *    drags RulerDialView, toggles all Monitor cards, Look cards, and Menu sheet rows across
 *    Landscape, Portrait, and Reverse Landscape with zero uncaught exceptions.
 * 3. Reproduces tight viewport clamping for EI & Look panels (EI crash regression).
 * 4. Verifies crash banner + Export Logs CTA on relaunch after an uncaught crash.
 * 5. Exercises RAW PHOTO DNG + LOG VIDEO capture and redesigned Clip Browser filters/detail/export sheet.
 * 6. Exercises the 8-check Diagnostics Self-Test end-to-end with FakeCameraSource.
 */
@RunWith(AndroidJUnit4::class)
class CinemaCameraUiCrashTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        android.Manifest.permission.CAMERA,
        android.Manifest.permission.RECORD_AUDIO
    )

    @Test
    fun defaultScreenAndAllControlsAcrossRotations_noCrash() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        ctx.getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("use_fake_camera", true)
            .putBoolean("ui_sounds_enabled", false)
            .commit()

        val uncaught = AtomicReference<Throwable?>(null)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            uncaught.compareAndSet(null, e)
            prevHandler?.uncaughtException(t, e)
        }

        try {
            ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
                instr.waitForIdleSync()

                // Verify minimal default screen: format chips + tiles visible, sheets & recording timecode closed
                scenario.onActivity { activity ->
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.chipResolutionBtn).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.chipFpsBtn).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.chipAspectBtn).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.mediaRemainingText).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.batteryTempText).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.viewfinderContainer).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.lensPillsContainer).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.valueTilesBar).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.tileLut).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.modeSelectorRow).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.recordBtn).visibility)

                    assertEquals(View.GONE, activity.findViewById<View>(R.id.recordingTimecodeGroup).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.bottomSheetPanel).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.formatStripContainer).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.cinemaMenuInclude).visibility)
                }

                exerciseOrientation(scenario, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, uncaught)
                exerciseOrientation(scenario, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, uncaught)
                exerciseOrientation(scenario, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, uncaught)

                // Restore unlocked orientation and inspect tight container clamping on EI dial & LOG Look strip
                scenario.onActivity { activity ->
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    val vc = activity.findViewById<View>(R.id.viewfinderContainer)
                    vc.layoutParams = vc.layoutParams.apply { width = 520 }
                    vc.requestLayout()
                    activity.findViewById<View>(R.id.tileEi).performClick()
                }
                instr.waitForIdleSync()
                Thread.sleep(150L)
                checkNoCrash(uncaught)

                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.modeLogVideoBtn).performClick()
                    activity.findViewById<View>(R.id.tileLut).performClick()
                }
                instr.waitForIdleSync()
                Thread.sleep(150L)
                checkNoCrash(uncaught)
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(prevHandler)
        }

        val err = uncaught.get()
        assertNull("Uncaught UI/background exception: ${err?.stackTraceToString()}", err)
    }

    @Test
    fun crashNoticeBannerAppearsOnNextLaunchWithExportLogsButton() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        ctx.getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("use_fake_camera", true)
            .commit()

        val logsDir = ctx.getExternalFilesDir("logs") ?: File(ctx.filesDir, "logs")
        ErebusLogger.init(logsDir)
        ErebusLogger.recordCrash("main", RuntimeException("Synthetic instrumented crash notice check"))
        assertTrue(ErebusLogger.hasPendingCrashNotice())

        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { activity ->
                val banner = activity.findViewById<View>(R.id.crashNoticeBanner)
                val msg = activity.findViewById<TextView>(R.id.crashNoticeText)
                val exportBtn = activity.findViewById<View>(R.id.crashExportLogsBtn)
                val dismissBtn = activity.findViewById<View>(R.id.crashDismissBtn)
                assertEquals(View.VISIBLE, banner.visibility)
                assertTrue(msg.text.toString().contains("Erebus crashed"))
                assertEquals(View.VISIBLE, exportBtn.visibility)
                assertTrue(exportBtn.isClickable)
                dismissBtn.performClick()
                assertEquals(View.GONE, banner.visibility)
            }
            assertFalse(ErebusLogger.hasPendingCrashNotice())
        }
    }

    @Test
    fun clipBrowserGridAndExportSheetWorkInPortraitAndLandscape() {
        val instr = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(ConvertVideoActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.filterAllChip).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.filterRawChip).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.filterLogChip).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.filterPhotoChip).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.clipsSummaryText).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.setExportFolderBtn).visibility)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.queueAllBtn).visibility)
                assertEquals(View.GONE, act.findViewById<View>(R.id.clipDetailOverlay).visibility)
                assertEquals(View.GONE, act.findViewById<View>(R.id.exportSheetOverlay).visibility)
            }
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.filterRawChip).performClick()
                act.findViewById<View>(R.id.filterLogChip).performClick()
                act.findViewById<View>(R.id.filterPhotoChip).performClick()
                act.findViewById<View>(R.id.filterAllChip).performClick()
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.fileList).visibility)
            }
            instr.waitForIdleSync()
        }
    }

    private fun exerciseOrientation(
        scenario: ActivityScenario<CinemaCameraActivity>,
        orientation: Int,
        uncaught: AtomicReference<Throwable?>
    ) {
        val instr = InstrumentationRegistry.getInstrumentation()
        scenario.onActivity { activity ->
            activity.requestedOrientation = orientation
        }
        instr.waitForIdleSync()
        Thread.sleep(220L)
        checkNoCrash(uncaught)

        // 1. Mode switcher clicks + verify Filter/Look tile visibility in RAW PHOTO & LOG VIDEO
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.modeRawPhotoBtn).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tileLut).visibility)
            activity.findViewById<View>(R.id.modeLogVideoBtn).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tileLut).visibility)
            activity.findViewById<View>(R.id.modeRawVideoBtn).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.tileLut).visibility)
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)

        // 2. Top format chips & sub-strips (Resolution / FPS / Aspect Ratio)
        for (chipId in intArrayOf(R.id.chipResolutionBtn, R.id.chipFpsBtn, R.id.chipAspectBtn)) {
            scenario.onActivity { activity ->
                activity.findViewById<View>(chipId).performClick()
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.formatStripContainer).visibility)
                val row = activity.findViewById<LinearLayout>(R.id.formatStripOptionsRow)
                if (row.childCount > 0) {
                    row.getChildAt(row.childCount - 1).performClick()
                }
                // Close format strip if still open
                if (activity.findViewById<View>(R.id.formatStripContainer).visibility == View.VISIBLE) {
                    activity.findViewById<View>(chipId).performClick()
                }
            }
            instr.waitForIdleSync()
            checkNoCrash(uncaught)
        }

        // 3. Lens pills (including first/second if present)
        scenario.onActivity { activity ->
            val lensRow = activity.findViewById<LinearLayout>(R.id.lensPillsContainer)
            for (i in 0 until lensRow.childCount) {
                lensRow.getChildAt(i).performClick()
            }
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)

        // 4. 2x4 Monitor sheet & cards + Hide all
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.tileMonitor).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.bottomSheetPanel).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.monitorSheetContent).visibility)
            intArrayOf(
                R.id.monHistCard,
                R.id.monWaveCard,
                R.id.monZebraCard,
                R.id.monPeakCard,
                R.id.monFalseCard,
                R.id.monGuideCard,
                R.id.monLevelCard,
                R.id.monMagnifyCard
            ).forEach { id -> activity.findViewById<View>(id).performClick() }
            activity.findViewById<View>(R.id.monitorHideAllBtn).performClick()
            // Close monitor sheet
            activity.findViewById<View>(R.id.tileMonitor).performClick()
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)

        // 5. Look strip in LOG VIDEO mode (Look cards + Monitor Rec.709)
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.modeLogVideoBtn).performClick()
            activity.findViewById<View>(R.id.tileLut).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.lookStripContent).visibility)
            val lookRow = activity.findViewById<LinearLayout>(R.id.lookCardsRow)
            for (i in 0 until minOf(4, lookRow.childCount)) {
                lookRow.getChildAt(i).performClick()
            }
            activity.findViewById<View>(R.id.lookMonitorRec709Btn).performClick()
            activity.findViewById<View>(R.id.lookMonitorRec709Btn).performClick()
            activity.findViewById<View>(R.id.tileLut).performClick()
            // Also verify 35mm Film Filter strip appears strictly in RAW PHOTO mode (hidden in RAW VIDEO)
            activity.findViewById<View>(R.id.modeRawPhotoBtn).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tileLut).visibility)
            activity.findViewById<View>(R.id.tileLut).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.lookStripContent).visibility)
            assertEquals(24, lookRow.childCount)
            if (lookRow.childCount > 0) {
                lookRow.getChildAt(0).performClick()
            }
            if (lookRow.childCount > 4) {
                lookRow.getChildAt(4).performClick()
            }
            activity.findViewById<View>(R.id.lookMonitorRec709Btn).performClick() // Toggle OFF
            activity.findViewById<View>(R.id.tileLut).performClick()
            activity.findViewById<View>(R.id.modeRawVideoBtn).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.tileLut).visibility)
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)

        // 6. All Ruler Dial sheets (EI, Shutter, WB, Focus) + Auto pill + presets + drag + long-press reset
        val dialTileIds = intArrayOf(
            R.id.tileEi,
            R.id.tileShutter,
            R.id.tileWb,
            R.id.tileFocus
        )
        for (tileId in dialTileIds) {
            scenario.onActivity { activity ->
                activity.findViewById<View>(tileId).performClick()
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.bottomSheetPanel).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.dialSheetContent).visibility)
            }
            instr.waitForIdleSync()
            checkNoCrash(uncaught)

            scenario.onActivity { activity ->
                val presets = activity.findViewById<LinearLayout>(R.id.dialPresetsRow)
                for (i in 0 until presets.childCount) {
                    presets.getChildAt(i).performClick()
                }
                val dial = activity.findViewById<RulerDialView>(R.id.rulerDialView)
                if (dial.width > 40 && dial.height > 20) {
                    val downTime = SystemClock.uptimeMillis()
                    val cy = dial.height / 2f
                    val startX = dial.width * 0.65f
                    val endX = dial.width * 0.35f
                    dial.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, cy, 0))
                    dial.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime + 20, MotionEvent.ACTION_MOVE, endX, cy, 0))
                    dial.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, endX, cy, 0))
                }
                activity.findViewById<View>(R.id.dialAutoBtn).performClick()
                activity.findViewById<View>(tileId).performLongClick()
                // Dismiss dial sheet cleanly
                if (activity.findViewById<View>(R.id.bottomSheetPanel).visibility == View.VISIBLE) {
                    activity.findViewById<View>(tileId).performClick()
                }
            }
            instr.waitForIdleSync()
            checkNoCrash(uncaught)
        }

        // 7. Open Settings bottom sheet & tap all tabs + non-external rows (including Lock orientation + Clean Feed)
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.menuBtn).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.cinemaMenuInclude).visibility)
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)

        var tabCount = 0
        scenario.onActivity { activity ->
            tabCount = activity.findViewById<LinearLayout>(R.id.menuTabsColumn).childCount
        }
        for (t in 0 until tabCount) {
            var rowCount = 0
            scenario.onActivity { activity ->
                val tabs = activity.findViewById<LinearLayout>(R.id.menuTabsColumn)
                if (t < tabs.childCount) {
                    tabs.getChildAt(t).performClick()
                }
                rowCount = activity.findViewById<LinearLayout>(R.id.menuRowsContainer).childCount
            }
            instr.waitForIdleSync()
            checkNoCrash(uncaught)

            for (r in 0 until rowCount) {
                scenario.onActivity { activity ->
                    val container = activity.findViewById<LinearLayout>(R.id.menuRowsContainer)
                    if (r < container.childCount) {
                        val rowView = container.getChildAt(r)
                        if (rowView.isClickable) {
                            fun collectText(view: View, sb: StringBuilder) {
                                if (view is TextView) {
                                    sb.append(view.text).append(' ')
                                } else if (view is ViewGroup) {
                                    for (c in 0 until view.childCount) {
                                        collectText(view.getChildAt(c), sb)
                                    }
                                }
                            }
                            val rowText = buildString { collectText(rowView, this) }
                            val skipsExternal = rowText.contains("Destination", ignoreCase = true) ||
                                rowText.contains("Import Custom", ignoreCase = true) ||
                                rowText.contains("Diagnostics", ignoreCase = true) ||
                                rowText.contains("Clip Browser", ignoreCase = true) ||
                                rowText.contains("Export Rotating", ignoreCase = true) ||
                                rowText.contains("Preset", ignoreCase = true) ||
                                rowText.contains("Profile", ignoreCase = true) ||
                                rowText.contains("Crop Preset", ignoreCase = true) ||
                                rowText.contains("Sensor Crop", ignoreCase = true) ||
                                rowText.contains("Input Source", ignoreCase = true)
                            if (!skipsExternal) {
                                rowView.performClick()
                                if (rowText.contains("Lock orientation", ignoreCase = true)) {
                                    rowView.performClick()
                                }
                                if (rowText.contains("Clean Feed", ignoreCase = true)) {
                                    val hint = activity.findViewById<View>(R.id.cleanFeedExitHint)
                                    if (hint.visibility == View.VISIBLE) {
                                        hint.performClick()
                                    }
                                    activity.findViewById<View>(R.id.menuBtn).performClick()
                                }
                            }
                        }
                    }
                }
                instr.waitForIdleSync()
                checkNoCrash(uncaught)
            }
        }

        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.menuCloseBtn).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.cinemaMenuInclude).visibility)
        }
        instr.waitForIdleSync()
        checkNoCrash(uncaught)
    }

    @Test
    fun rawPhotoAndLogVideoModesCaptureWithFakeSource() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        ctx.getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean("use_fake_camera", true)
            .putBoolean("ui_sounds_enabled", false)
            .commit()

        val testStartSec = System.currentTimeMillis() / 1000L - 5L
        ActivityScenario.launch(CinemaCameraActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            // Wait for camera source & GL surface to finish starting (instead of a brittle fixed sleep)
            val readyDeadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < readyDeadline) {
                var ready = false
                scenario.onActivity { act ->
                    ready = act.findViewById<View>(R.id.firstStartLoadingGroup).visibility != View.VISIBLE
                }
                if (ready) break
                Thread.sleep(200L)
            }

            // 1. Switch to RAW PHOTO mode and capture DNG
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeRawPhotoBtn).performClick()
                val amber = androidx.core.content.ContextCompat.getColor(act, R.color.erebus_amber)
                assertEquals(amber, act.findViewById<TextView>(R.id.modeRawPhotoBtn).currentTextColor)
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            instr.waitForIdleSync()

            var foundDngSize = 0L
            val dngDeadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < dngDeadline && foundDngSize <= 100_000L) {
                Thread.sleep(300L)
                ctx.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DISPLAY_NAME,
                        MediaStore.Images.Media.SIZE,
                        MediaStore.Images.Media.RELATIVE_PATH
                    ),
                    "${MediaStore.Images.Media.DATE_ADDED} >= ?",
                    arrayOf(testStartSec.toString()),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1).orEmpty()
                        val size = cursor.getLong(2)
                        val rel = cursor.getString(3).orEmpty()
                        if (name.startsWith("EREBUS_") && name.endsWith(".dng") && rel.contains("Erebus") && size > 100_000L) {
                            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                                val header = ByteArray(4)
                                if (stream.read(header) == 4) {
                                    assertEquals('I'.code.toByte(), header[0])
                                    assertEquals('I'.code.toByte(), header[1])
                                    assertEquals(42.toByte(), header[2])
                                }
                            }
                            foundDngSize = size
                            break
                        }
                    }
                }
            }
            assertTrue("Expected real DNG saved in Pictures/Erebus (>100KB), got $foundDngSize", foundDngSize > 100_000L)

            // 2. Switch to LOG VIDEO mode, select S-Log3 via Look strip + MON Rec.709, apply 2.39:1 crop, record
            val encCap = LogVideoEncoderProbe.probe()
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.modeLogVideoBtn).performClick()
                val amber = androidx.core.content.ContextCompat.getColor(act, R.color.erebus_amber)
                assertEquals(amber, act.findViewById<TextView>(R.id.modeLogVideoBtn).currentTextColor)
                assertEquals(View.VISIBLE, act.findViewById<View>(R.id.tileLut).visibility)

                act.getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE).edit()
                    .putString("crop_preset", CropPreset.RATIO_239_1.name)
                    .putBoolean("crop_burn", true)
                    .commit()

                act.findViewById<View>(R.id.tileLut).performClick()
            }
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                val cardsRow = act.findViewById<LinearLayout>(R.id.lookCardsRow)
                for (i in 0 until cardsRow.childCount) {
                    val col = cardsRow.getChildAt(i) as? ViewGroup ?: continue
                    val label = (0 until col.childCount)
                        .mapNotNull { (col.getChildAt(it) as? TextView)?.text?.toString() }
                        .firstOrNull().orEmpty()
                    if (label.contains("S-Log3", ignoreCase = true)) {
                        col.performClick()
                        break
                    }
                }
                assertTrue("Expected >= 14 Look cards (12 curves + bundled .cube LUTs)", cardsRow.childCount >= 14)
                val flatCap = act.findViewById<TextView>(R.id.lookStripFlatCaption).text.toString()
                assertEquals("Preview on a test photo. Hold to see it flat.", flatCap)
                val refBtn = act.findViewById<TextView>(R.id.lookRefPhotoBtn)
                assertTrue("Expected Fruit ref photo initially", refBtn.text.toString().contains("Fruit"))
                refBtn.performClick()
                assertTrue("Expected Skin after switch", refBtn.text.toString().contains("Skin"))
                refBtn.performClick()
                refBtn.performClick() // cycle Sky -> Fruit back
                assertTrue(
                    "Expected tileLutValue to reflect S-Log3, got ${act.findViewById<TextView>(R.id.tileLutValue).text}",
                    act.findViewById<TextView>(R.id.tileLutValue).text.toString().contains("S-Log3", ignoreCase = true)
                )
                act.findViewById<View>(R.id.lookMonitorRec709Btn).performClick()
                // Close look sheet & start recording
                act.findViewById<View>(R.id.tileLut).performClick()
                act.findViewById<View>(R.id.recordBtn).performClick()
            }
            instr.waitForIdleSync()
            Thread.sleep(2800L)
            scenario.onActivity { act ->
                if (encCap.logVideoSupported) {
                    act.findViewById<View>(R.id.recordBtn).performClick()
                }
            }
            instr.waitForIdleSync()
            Thread.sleep(600L)

            if (encCap.logVideoSupported) {
                val clipsDir = ctx.getExternalFilesDir("clips") ?: File(ctx.filesDir, "clips")
                val mp4Files = clipsDir.listFiles { f -> f.name.contains("S_LOG3") && f.name.endsWith(".mp4") && !f.name.endsWith("_LOG_PENDING.mp4") }.orEmpty()
                val jsonFiles = clipsDir.listFiles { f -> f.name.contains("S_LOG3") && f.name.endsWith(".json") }.orEmpty()
                assertTrue("Expected S-Log3 LOG .mp4 in ${clipsDir.absolutePath}", mp4Files.isNotEmpty() && mp4Files.first().length() > 1024L)
                assertTrue("Expected S-Log3 LOG sidecar .json in ${clipsDir.absolutePath}", jsonFiles.isNotEmpty())

                ActivityScenario.launch(ConvertVideoActivity::class.java).use { browserScenario ->
                    instr.waitForIdleSync()
                    Thread.sleep(600L)
                    browserScenario.onActivity { act ->
                        val rv = act.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.fileList)
                        assertTrue("Clip Browser should list recorded LOG VIDEO", (rv.adapter?.itemCount ?: 0) >= 1)
                        val cropOverlay = act.findViewById<CropDragOverlayView>(R.id.detailCropOverlay)
                        cropOverlay.setCropState(CropPreset.RATIO_239_1, 1280, 720, 0f, 0.5f)
                        cropOverlay.invalidate()

                        // Verify Export sheet radio cards are interactive
                        act.findViewById<View>(R.id.exportOptMlvCard).performClick()
                        act.findViewById<View>(R.id.exportOptBothCard).performClick()
                        act.findViewById<View>(R.id.exportOptDngCard).performClick()
                    }
                }
            }
        }
    }

    @Test
    fun diagnosticsSelfTestRunsAllChecksWithFakeSource() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        val diagDir = ctx.getExternalFilesDir("diagnostics") ?: File(ctx.filesDir, "diagnostics")

        ActivityScenario.launch(DiagnosticsActivity::class.java).use { scenario ->
            instr.waitForIdleSync()
            scenario.onActivity { act ->
                act.findViewById<View>(R.id.runSelfTestBtn).performClick()
            }
            val deadline = System.currentTimeMillis() + 90_000L
            var badgeText = "RUNNING"
            var reportSnapshot = ""
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(500L)
                scenario.onActivity { act ->
                    badgeText = act.findViewById<TextView>(R.id.diagOverallBadge).text.toString()
                    reportSnapshot = act.findViewById<TextView>(R.id.diagReportOutputText).text.toString()
                }
                if (badgeText == "PASS" || badgeText == "FAIL") {
                    break
                }
            }
            assertEquals("Diagnostics self-test should finish with PASS (badge=$badgeText report=$reportSnapshot)", "PASS", badgeText)
            assertTrue("Expected self_test_frame0.dng", File(diagDir, "self_test_frame0.dng").length() > 1024L)
            assertTrue("Expected self_test_clip.MLV", File(diagDir, "self_test_clip.MLV").length() > 512L)
            assertTrue("Expected self_test_clip.gcsv", File(diagDir, "self_test_clip.gcsv").length() > 64L)
        }
    }

    private fun checkNoCrash(uncaught: AtomicReference<Throwable?>) {
        val err = uncaught.get()
        if (err != null) {
            throw AssertionError("Crash observed during UI interaction", err)
        }
    }
}
