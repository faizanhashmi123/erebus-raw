/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.erebus.raw

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import com.erebus.raw.capability.CameraCapabilityProbe
import com.erebus.raw.capability.CameraDeviceCapability
import com.erebus.raw.capability.ColorMatricesReport
import com.erebus.raw.capability.DeviceCapabilityReport
import com.erebus.raw.capability.HighSpeedVideoConfig
import com.erebus.raw.capability.LensPillInfo
import com.erebus.raw.capability.LogVideoEncoderProbe
import com.erebus.raw.camera.CameraControlParams
import com.erebus.raw.camera.CameraManualControl
import com.erebus.raw.camera.CameraStartupSettings
import com.erebus.raw.camera.HardwareRawCameraController
import com.erebus.raw.camera.HighSpeedLogCameraSession
import com.erebus.raw.camera.LensSwitchTelemetry
import com.erebus.raw.camera.NativeCamera
import com.erebus.raw.camera.NativeCameraBuffer
import com.erebus.raw.camera.NativeCameraInfo
import com.erebus.raw.camera.NativeCameraManager
import com.erebus.raw.cinema.AppleLookPreset
import com.erebus.raw.cinema.BurstProgressRingView
import com.erebus.raw.cinema.CameraPreset
import com.erebus.raw.cinema.CameraPresetManager
import com.erebus.raw.cinema.CaptureMode
import com.erebus.raw.cinema.CinemaUiState
import com.erebus.raw.cinema.ClipMetadata
import com.erebus.raw.cinema.ControlStateKind
import com.erebus.raw.cinema.CropGeometry
import com.erebus.raw.cinema.CropPreset
import com.erebus.raw.cinema.CropRectPx
import com.erebus.raw.cinema.DynamicCapabilityResolver
import com.erebus.raw.cinema.ErebusSoundEffects
import com.erebus.raw.cinema.ExposureMath
import com.erebus.raw.cinema.FlashMode
import com.erebus.raw.cinema.FormatChipKind
import com.erebus.raw.cinema.FrameGuide
import android.view.ViewConfiguration
import com.erebus.raw.cinema.HomeSheetKind
import com.erebus.raw.cinema.ImportedLutEntry
import com.erebus.raw.cinema.LogBitratePreset
import com.erebus.raw.cinema.LogVideoCodec
import com.erebus.raw.cinema.LogVideoContainer
import com.erebus.raw.cinema.LogVideoResolution
import com.erebus.raw.cinema.NormalVideoResolution
import com.erebus.raw.cinema.LookCardBitmapPair
import com.erebus.raw.cinema.LookThumbnailGenerator
import com.erebus.raw.cinema.MenuRowItem
import com.erebus.raw.cinema.MenuTab
import com.erebus.raw.cinema.ParameterTile
import com.erebus.raw.cinema.PhotoFilterCatalog
import com.erebus.raw.cinema.CameraOrientationMath
import com.erebus.raw.cinema.PhotoFilterSpec
import com.erebus.raw.cinema.PhotoMergeFrames
import com.erebus.raw.cinema.PhotoOutputFormat
import com.erebus.raw.cinema.PhotoResolutionMode
import com.erebus.raw.cinema.PhotoSuperResMath
import com.erebus.raw.cinema.PreviewCurve
import com.erebus.raw.cinema.RawQualityTier
import com.erebus.raw.cinema.ReferencePhotoId
import com.erebus.raw.cinema.RulerDialView
import com.erebus.raw.cinema.SensorCropDiscovery
import com.erebus.raw.cinema.SensorCropOption
import com.erebus.raw.cinema.TimecodeMode
import com.erebus.raw.logging.ErebusLogger
import com.erebus.raw.monitoring.CubeLut3D
import com.erebus.raw.monitoring.CubeLutParser
import com.erebus.raw.monitoring.EncoderSurfaceSink
import com.erebus.raw.monitoring.ErebusOverlayView
import com.erebus.raw.monitoring.ErebusRawGlRenderer
import com.erebus.raw.monitoring.ErebusRecordableEglConfigChooser
import com.erebus.raw.monitoring.GlMonitoringConfig
import com.erebus.raw.recording.CheckStatus
import com.erebus.raw.recording.ClipNamer
import com.erebus.raw.recording.GuardAction
import com.erebus.raw.recording.GyroRecorder
import com.erebus.raw.recording.LogVideoNamer
import com.erebus.raw.recording.LogVideoRecorder
import com.erebus.raw.recording.PhotoMediaStoreHelper
import com.erebus.raw.recording.PreRecordChecker
import com.erebus.raw.recording.ThermalBatteryGuard
import com.erebus.raw.ui.TextFitHelper
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Primary matte landscape cinema camera UI for Erebus RAW.
 * Hosts live RAW camera or FakeCameraSource, top telemetry bar, right REC edge bar,
 * bottom 7 parameter tiles with anchored inline pickers, and ARRI-style 5-tab menu.
 */
class CinemaCameraActivity : AppCompatActivity(),
    NativeCamera.CameraSessionListener,
    NativeCamera.CameraRawPreviewListener {

    companion object {
        private const val TAG = "CinemaCameraActivity"
        private const val PREFS_NAME = "erebus_cinema_prefs"
        private const val KEY_SAF_URI = "saf_tree_uri"
        private const val KEY_FAKE_MODE = "use_fake_camera"
        private const val KEY_TIMECODE_MODE = "timecode_mode"
        private const val KEY_CAPTURE_MODE = "capture_mode"
        private const val KEY_ORIENTATION_LOCKED = "orientation_locked"
        private const val KEY_LOCKED_ORIENTATION = "locked_screen_orientation"
        private const val KEY_MON_HIST = "mon_hist"
        private const val KEY_MON_WAVE = "mon_wave"
        private const val KEY_MON_FALSE = "mon_false"
        private const val KEY_MON_ZEBRA = "mon_zebra"
        private const val KEY_MON_PEAK = "mon_peak"
        private const val KEY_MON_GUIDE = "mon_guide"
        private const val KEY_MON_SAFE = "mon_safe"
        private const val KEY_MON_REC709 = "mon_rec709"
        private const val KEY_MON_LUT = "mon_lut"
        private const val KEY_MON_CURVE = "mon_curve"
        private const val KEY_LOOK_REF_PHOTO = "look_ref_photo"
        private const val KEY_SELECTED_LUT_ID = "selected_lut_id"
        private const val KEY_CROP_PRESET = "crop_preset"
        private const val KEY_CROP_BURN = "crop_burn_v2"
        private const val KEY_PHOTO_BURST = "photo_burst_count"
        private const val KEY_PHOTO_TIMER = "photo_timer_sec"
        private const val KEY_PHOTO_OUTPUT_FORMAT = "photo_output_format"
        private const val KEY_PHOTO_RES_MODE = "photo_res_mode"
        private const val KEY_PHOTO_MERGE_FRAMES = "photo_merge_frames"
        private const val KEY_PHOTO_MERGE_SCALE = "photo_merge_scale"
        private const val KEY_PHOTO_HDR_BRACKET = "photo_hdr_bracket"
        private const val KEY_ANTI_FLICKER_50HZ = "anti_flicker_50hz"
        private const val KEY_KEEP_BURST_FRAMES = "keep_burst_frames"
        private const val KEY_NORMAL_RES = "normal_video_res"
        private const val KEY_NORMAL_FILTER_ENABLED = "normal_filter_enabled"
        private const val KEY_NORMAL_FILTER_ID = "normal_filter_id"
        private const val KEY_APPLE_RES = "apple_video_res"
        private const val KEY_APPLE_HDR = "apple_hdr_enabled"
        private const val KEY_APPLE_LOOK = "apple_look_preset"
        private const val KEY_PHOTO_FILTER_ENABLED = "photo_filter_enabled"
        private const val MERGE_NOTIF_CHANNEL_ID = "erebus_superres_merge"
        private const val MERGE_NOTIF_ID = 4802
        private const val KEY_PHOTO_FILTER_ID = "photo_filter_id"
        private const val KEY_MON_LEVEL = "mon_level"
        private const val KEY_UI_SOUNDS = "ui_sounds_enabled"
        private const val KEY_CAPTURE_REPORT = "capture_report_enabled"
        private const val KEY_WARMUP_FIXES = "warmup_fixes_enabled"
        private const val KEY_JPEG_LOOK = "photo_jpeg_look_id"
        private const val KEY_WB_AUTO = "wb_auto_global"
        private const val KEY_WB_KELVIN = "wb_kelvin_global"
        private const val KEY_WB_TINT = "wb_tint_global"
        private const val KEY_CAP_CACHE_KEY = "cap_cache_build_key"
        private const val KEY_CAP_CACHE_CAM_ID = "cap_cache_cam_id"
        private const val KEY_CAP_CACHE_W = "cap_cache_w"
        private const val KEY_CAP_CACHE_H = "cap_cache_h"
        private const val KEY_CAP_CACHE_FMT = "cap_cache_fmt"
        private const val KEY_CAP_CACHE_BPP = "cap_cache_bpp"
        private const val RING_BUFFER_BYTES = 256L * 1024L * 1024L

        init {
            System.loadLibrary("native-camera-host")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)
    // Dedicated thread for copying finished clips into Movies/Erebus (hundreds of MB) so it never blocks telemetry/thumbnails
    private val publishExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val burstMergeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ErebusSuperResMerge").apply { priority = Thread.NORM_PRIORITY }
    }
    private val activeMergeJobs = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var deferredDestroyNativeCleanup: Boolean = false
    private var notifPermRequested: Boolean = false
    @Volatile private var latestMeteredIso: Int = 100
    @Volatile private var latestMeteredExpNs: Long = 10_000_000L
    @Volatile private var latestMeteredFocusD: Float = 0f

    private fun isActivityStoppedOrDead(): Boolean = isDestroyed || isFinishing

    private fun clipsDirOrFallback(): File =
        (getExternalFilesDir("clips") ?: File(filesDir, "clips")).apply { mkdirs() }

    private fun runInBackground(task: () -> Unit) {
        if (isActivityStoppedOrDead() || backgroundExecutor.isShutdown) return
        runCatching {
            backgroundExecutor.execute {
                if (!isActivityStoppedOrDead()) {
                    task()
                }
            }
        }
    }

    private fun postToMainIfAlive(task: () -> Unit) {
        if (isActivityStoppedOrDead()) return
        mainHandler.post {
            if (!isActivityStoppedOrDead()) {
                task()
            }
        }
    }

    private var uiState = CinemaUiState()
    private var capabilityReport: DeviceCapabilityReport? = null
    private var nativeCameraManager: NativeCameraManager? = null
    private var nativeCamera: NativeCamera? = null
    private var hardwareCameraController: HardwareRawCameraController? = null
    private var highSpeedSession: HighSpeedLogCameraSession? = null
    private var cameraInfos: List<NativeCameraInfo> = emptyList()
    private var activeCameraInfo: NativeCameraInfo? = null
    private var lastExposureUiUpdateMs: Long = 0L
    private var lastLensPillsKey: String? = null
    private var glSurfaceView: GLSurfaceView? = null
    private var glRenderer: ErebusRawGlRenderer? = null
    private var dummySurfaceTexture: SurfaceTexture? = null
    private var dummyPreviewSurface: Surface? = null
    private var customLut: CubeLut3D? = null
    private var safTreeUri: Uri? = null

    private var recordStartWallMs = 0L
    private var lastStallEncCount: Long = -1L
    private var lastStallAdvanceMs: Long = 0L
    private var currentClipName: String? = null
    private var activeContainerFd: Int = -1
    private var activeAudioFd: Int = -1
    private var gyroRecorder: GyroRecorder? = null
    private var logVideoRecorder: LogVideoRecorder? = null
    private var logVideoPendingFile: File? = null
    private var logVideoTargetFilename: String? = null
    private var logVideoJsonFilename: String? = null
    private var logVideoSafDoc: DocumentFile? = null
    private var logVideoSafDir: DocumentFile? = null
    private var logVideoSidecarJson: String? = null
    private var rawRecordingLocalFile: File? = null
    private var rawRecordingSafDoc: DocumentFile? = null
    private var edgeMode: Int = 0 // 0=none, 1=brightness, 2=zoom
    private var edgeLocked: Boolean = false
    private var edgeStartY: Float = 0f
    private var edgeStartSteps: Int = 0
    private var edgeStartZoom: Float = 1.0f
    private var edgeHintShown: Boolean = false
    private var lastAppleTapMs: Long = 0L
    private var pendingSingleTapRunnable: Runnable? = null
    private var lastZoomHapticStep: Int = 10
    private var lastZoomHapticMs: Long = 0L
    private val hideZoomBarRunnable = Runnable {
        zoomSliderOpen = false
        renderState()
    }
    private fun scheduleHideZoomBar() {
        mainHandler.removeCallbacks(hideZoomBarRunnable)
        mainHandler.postDelayed(hideZoomBarRunnable, 3500L)
    }
    private fun maybePlayZoomTick(@Suppress("UNUSED_PARAMETER") nextZoom: Float) {
        // Dragging zoom/EV stays silent; only shutter/button clicks play sound.
    }
    private var hdrSavedJpegHintShown: Boolean = false
    private var photoTimerRunnable: Runnable? = null
    private lateinit var presetManager: CameraPresetManager
    private var thermalListener: Any? = null
    private var currentThermalStatus: Int = 0
    private var lastTelemetryBgMs: Long = 0L
    private var focusNormX: Float = 0.5f
    private var focusNormY: Float = 0.5f
    private var orientationListener: OrientationEventListener? = null
    private var lastDisplayRotationDeg: Int = -1
    private var sensorManager: SensorManager? = null
    private var levelSensor: Sensor? = null
    private var levelSensorRegistered = false
    private var burstGyroSensor: Sensor? = null
    private var burstGyroSensorRegistered = false
    private val burstGyroMags = FloatArray(24)
    private var burstGyroCursor = 0
    private var burstGyroFilled = 0
    private var lastGyroUiUpdateMs = 0L
    private lateinit var soundFx: ErebusSoundEffects
    private val erebusInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var lastCachedProbeKey: String? = null
    private var lookCardThumbViews: Map<String, Pair<ImageView, View>> = emptyMap()
    private var importedLutCards: List<ImportedLutEntry> = emptyList()
    private var activeImportedLutId: String? = null
    private var activeRefPhoto: ReferencePhotoId = ReferencePhotoId.FRUIT
    private var lookCardBitmaps: Map<String, LookCardBitmapPair> = emptyMap()
    private var lookBitmapsPhotoId: ReferencePhotoId? = null
    private var lookBitmapsCurve: PreviewCurve? = null
    private var builtStripMode: CaptureMode? = null
    private var builtStripLutCount: Int = -1
    private var dialEditWbTintMode = false
    private var activePhotoFilterLut: CubeLut3D? = null
    private var activePhotoFilterLutId: String? = null
    private var uploadedRendererLutTag: String? = null
    private val cameraProbeGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var lastShownEiText: String = ""
    private var lastShownShutterText: String = ""
    private var lastShownFocusText: String = ""
    private var camOpenRequestedMs: Long = 0L
    @Volatile
    private var lastFacePushMs: Long = 0L
    @Volatile
    private var lastPushedFaceGain: Float = 1.0f
    @Volatile
    private var lastPushedFaceValid: Boolean = false
    private val lastPushedFaceRect = floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f)

    // Views
    private lateinit var cinemaRoot: ConstraintLayout
    private lateinit var landscapeLeftRail: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var portraitMenuSlot: FrameLayout
    private lateinit var menuBtn: ImageButton
    private lateinit var formatChipsGroup: LinearLayout
    private lateinit var chipResolutionBtn: View
    private lateinit var chipResolutionIcon: ImageView
    private lateinit var chipResolutionText: TextView
    private lateinit var chipFpsBtn: View
    private lateinit var chipFpsIcon: ImageView
    private lateinit var chipFpsText: TextView
    private lateinit var chipAspectBtn: View
    private lateinit var chipAspectIcon: ImageView
    private lateinit var chipAspectText: TextView
    private lateinit var recordingTimecodeGroup: View
    private lateinit var timecodeText: TextView
    private lateinit var recordRateText: TextView
    private lateinit var audioLevelBarContainer: View
    private lateinit var audioLevelBarFill: View
    private lateinit var storageStatusGroup: View
    private lateinit var storageTelemetryTexts: LinearLayout
    private lateinit var recordingZoomContainer: View
    private lateinit var recordingZoomValueText: TextView
    private lateinit var recordingZoomSeekBar: SeekBar
    private lateinit var recordingZoomResetBtn: TextView
    private lateinit var evCompContainer: View
    private lateinit var evCompValueText: TextView
    private lateinit var evCompSeekBar: SeekBar
    private lateinit var evCompResetBtn: TextView
    private var evCompBarVisible: Boolean = false
    private lateinit var flashToggleBtn: ImageButton
    private lateinit var zoomPillBtn: TextView
    private var zoomSliderOpen: Boolean = false
    private lateinit var mediaRemainingText: TextView
    private lateinit var storageIcon: ImageView
    private lateinit var batteryTempText: TextView

    private lateinit var viewfinderContainer: FrameLayout
    private lateinit var viewfinderSurfaceHost: FrameLayout
    private lateinit var blurredHoldImageView: ImageView
    private lateinit var cinemaOverlayView: ErebusOverlayView
    private lateinit var focusReticleView: View
    private lateinit var recBorderOverlay: View
    private lateinit var frameTagPill: TextView
    private lateinit var formatStripContainer: View
    private lateinit var formatStripOptionsRow: LinearLayout
    private lateinit var formatStripSubContainer: View
    private lateinit var formatStripSizeScroll: View
    private lateinit var formatStripSizeRow: LinearLayout
    private lateinit var formatStripFramesScroll: View
    private lateinit var formatStripFramesRow: LinearLayout
    private lateinit var formatStripCaptionText: TextView
    private lateinit var backgroundMergeBadge: View
    private lateinit var backgroundMergeText: TextView
    private lateinit var warningCardContainer: View
    private lateinit var simulatedCameraBanner: TextView
    private lateinit var crashNoticeBanner: View
    private lateinit var crashExportLogsBtn: TextView
    private lateinit var crashDismissBtn: TextView
    private lateinit var statusBannerText: TextView
    private lateinit var firstStartLoadingGroup: View
    private lateinit var cameraFailedOverlay: View
    private lateinit var cameraFailedDetail: TextView
    private lateinit var cameraFailedRetryBtn: View
    private lateinit var cameraFailedExportLogsBtn: View
    private lateinit var portraitLensHost: LinearLayout
    private lateinit var lensDetailBadgeText: TextView
    private lateinit var lensPillsContainer: LinearLayout
    private lateinit var cleanFeedExitHint: TextView

    private lateinit var bottomSheetPanel: LinearLayout
    private lateinit var dialSheetContent: View
    private lateinit var dialTitleText: TextView
    private lateinit var dialValueText: TextView
    private lateinit var dialStateText: TextView
    private lateinit var dialSubText: TextView
    private lateinit var dialAutoBtn: TextView
    private lateinit var dialPresetsScroll: View
    private lateinit var dialPresetsRow: LinearLayout
    private lateinit var rulerDialView: RulerDialView
    private lateinit var lookStripContent: View
    private lateinit var lookStripCaptionText: TextView
    private lateinit var lookSelectedNameText: TextView
    private lateinit var lookRefPhotoBtn: TextView
    private lateinit var lookLoadCubeBtn: View
    private lateinit var lookMonitorRec709Btn: TextView
    private lateinit var lookStripActionsRow: View
    private lateinit var lookCardsRow: LinearLayout
    private lateinit var lookStripFlatCaption: TextView
    private lateinit var monitorSheetContent: View
    private lateinit var monitorHideAllBtn: View
    private lateinit var monHistCard: View
    private lateinit var monHistIcon: ImageView
    private lateinit var monHistLabel: TextView
    private lateinit var monWaveCard: View
    private lateinit var monWaveIcon: ImageView
    private lateinit var monWaveLabel: TextView
    private lateinit var monZebraCard: View
    private lateinit var monZebraIcon: ImageView
    private lateinit var monZebraLabel: TextView
    private lateinit var monPeakCard: View
    private lateinit var monPeakIcon: ImageView
    private lateinit var monPeakLabel: TextView
    private lateinit var monFalseCard: View
    private lateinit var monFalseIcon: ImageView
    private lateinit var monFalseLabel: TextView
    private lateinit var monGuideCard: View
    private lateinit var monGuideIcon: ImageView
    private lateinit var monGuideLabel: TextView
    private lateinit var monLevelCard: View
    private lateinit var monLevelIcon: ImageView
    private lateinit var monLevelLabel: TextView
    private lateinit var monMagnifyCard: View
    private lateinit var monMagnifyIcon: ImageView
    private lateinit var monMagnifyLabel: TextView

    private lateinit var valueTilesBar: LinearLayout
    private lateinit var tileEiValue: TextView
    private lateinit var tileShutterValue: TextView
    private lateinit var tileWbValue: TextView
    private lateinit var tileFocusValue: TextView
    private lateinit var tileLutValue: TextView
    private lateinit var tileMonitorValue: TextView
    private lateinit var tileEiIcon: ImageView
    private lateinit var tileShutterIcon: ImageView
    private lateinit var tileWbIcon: ImageView
    private lateinit var tileFocusIcon: ImageView
    private lateinit var tileLutIcon: ImageView
    private lateinit var tileMonitorIcon: ImageView
    private lateinit var tileStateViews: Map<ParameterTile, TextView>
    private lateinit var tileViews: Map<ParameterTile, View>

    private lateinit var modeSelectorRow: LinearLayout
    private lateinit var modeRawPhotoWrap: View
    private lateinit var modeRawVideoWrap: View
    private lateinit var modeLogVideoWrap: View
    private lateinit var modeNormalWrap: View
    private lateinit var modeAppleWrap: View
    private lateinit var modeRawPhotoBtn: TextView
    private lateinit var modeRawVideoBtn: TextView
    private lateinit var modeLogVideoBtn: TextView
    private lateinit var modeNormalBtn: TextView
    private lateinit var modeAppleBtn: TextView
    private lateinit var modeRawPhotoDot: View
    private lateinit var modeRawVideoDot: View
    private lateinit var modeLogVideoDot: View
    private lateinit var modeNormalDot: View
    private lateinit var modeAppleDot: View

    @Volatile
    private var appleFaceValid: Boolean = false
    private val appleFaceRect = floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f)
    @Volatile
    private var appleFaceGainEma: Float = 1.0f

    private lateinit var actionStrip: LinearLayout
    private lateinit var lastClipBtn: View
    private lateinit var lastClipThumb: ImageView
    private lateinit var lastClipFallbackIcon: View
    private lateinit var recordBtn: ImageButton
    private lateinit var photoBurstProgressRing: BurstProgressRingView
    private lateinit var portraitFlipSlot: FrameLayout
    private lateinit var flipCameraBtn: ImageButton

    private lateinit var cinemaMenuInclude: View
    private lateinit var menuSheetCard: View
    private lateinit var menuDragHandle: View
    private lateinit var menuSubtitle: TextView
    private lateinit var menuTabsColumn: LinearLayout
    private lateinit var menuRowsScrollView: ScrollView
    private lateinit var menuRowsContainer: LinearLayout

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            uiState = uiState.copy(cameraFailedMessage = null, cameraStarting = true)
            renderState()
            startCapabilityProbeAndCamera()
        } else {
            uiState = uiState.copy(
                cameraStarting = false,
                cameraFailedMessage = "Camera permission is required to open RAW sensors."
            )
            renderState()
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            uiState = uiState.copy(recordAudio = true)
            renderState()
            showBanner("Microphone allowed – tap Record")
        } else {
            uiState = uiState.copy(recordAudio = false)
            renderState()
            showBanner("Microphone denied – tap Record to record without sound")
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensureAudioPermissionForRecord(@Suppress("UNUSED_PARAMETER") proceed: () -> Unit): Boolean {
        if (!uiState.recordAudio || hasRecordAudioPermission()) return true
        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        return false
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification progress is best-effort; merges continue regardless. */ }

    private fun maybeRequestNotificationPermissionOnce() {
        if (notifPermRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            notifPermRequested = true
            return
        }
        notifPermRequested = true
        runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private val safFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            safTreeUri = uri
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_SAF_URI, uri.toString())
                .apply()
            val label = DocumentFile.fromTreeUri(this, uri)?.name ?: "Picked Folder"
            uiState = uiState.copy(safTreeLabel = label)
            refreshTelemetryAndUi()
            showBanner("Recording folder set: $label")
        }
    }

    private val exportLogsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            runInBackground {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        ErebusLogger.exportLogs(out, capabilityReport?.formatTextReport())
                    }
                    true
                }.getOrDefault(false)
                postToMainIfAlive {
                    if (ok) {
                        ErebusLogger.clearPendingCrashNotice()
                        refreshCrashNoticeBanner()
                    }
                    showBanner(if (ok) "Logs exported" else "Failed exporting logs")
                }
            }
        }
    }

    private val exportCaptureReportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            runInBackground {
                val count = runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        com.erebus.raw.logging.CaptureTrace.exportRecentZip(out, maxFiles = 5)
                    } ?: 0
                }.getOrDefault(0)
                postToMainIfAlive {
                    showBanner(
                        if (count > 0) "Exported $count capture report(s)" else "No capture reports yet"
                    )
                }
            }
        }
    }

    private val customLutPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runInBackground {
                val loadResult = runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Unable to read selected file")
                    val fallbackTitle = DocumentFile.fromSingleUri(this, uri)?.name
                        ?.substringBeforeLast('.')
                        ?: "Custom LUT"
                    val entry = LookThumbnailGenerator.saveAndLoadImportedLut(this, fallbackTitle, bytes)
                        ?: throw IllegalArgumentException("Invalid .cube 3D LUT file")
                    val updatedList = LookThumbnailGenerator.listPersistedAndBundledLuts(this)
                    entry to updatedList
                }
                postToMainIfAlive {
                    val pair = loadResult.getOrNull()
                    if (pair != null) {
                        val (entry, updatedList) = pair
                        importedLutCards = updatedList
                        activeImportedLutId = entry.id
                        customLut = entry.lut
                        uploadedRendererLutTag = "custom:${entry.id}:${entry.versionHash}"
                        glRenderer?.setCubeLut(entry.lut)
                        uiState = uiState.copy(lutEnabled = true, lutName = entry.title, normalFilterEnabled = false)
                        persistMonitoringPrefs()
                        builtStripLutCount = -1
                        renderState()
                        renderMenu()
                        warmLookThumbnailsAsync(forceRebuildStrip = true)
                        showBanner("Loaded 3D LUT: ${entry.title} (${entry.lut.size}³)")
                    } else {
                        val msg = loadResult.exceptionOrNull()?.message ?: "Invalid .cube file"
                        ErebusLogger.w(TAG, "Failed loading .cube LUT: $msg")
                        showBanner("LUT error: $msg")
                    }
                }
            }
        }
    }

    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (isActivityStoppedOrDead()) return
            if (uiState.isRecording) {
                pollRecordingStats()
            } else {
                if (uiState.cameraStarting) {
                    if (glRenderer?.hasValidFrame() == true) {
                        uiState = uiState.copy(cameraStarting = false, cameraFailedMessage = null)
                        dismissBlurredHoldOverlay()
                        renderState()
                    } else {
                        glSurfaceView?.requestRender()
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastTelemetryBgMs >= 1500L) {
                    lastTelemetryBgMs = now
                    refreshTelemetrySnapshot(runDiskBenchmark = false)
                }
            }
            if (!isActivityStoppedOrDead()) {
                mainHandler.postDelayed(this, 200L)
            }
        }
    }

    private var warningCardTransient = false
    private val hideBannerRunnable = Runnable {
        statusBannerText.visibility = View.GONE
    }
    private val hideLensBadgeRunnable = Runnable {
        lensDetailBadgeText.visibility = View.GONE
    }
    private val hideWarningCardRunnable = Runnable {
        warningCardTransient = false
        if (!uiState.useFakeCamera && uiState.logFallbackWarning.isNullOrEmpty()) {
            warningCardContainer.visibility = View.GONE
        }
    }
    private val levelSensorListener = object : SensorEventListener {
        private var smoothRoll = 0f
        override fun onSensorChanged(event: SensorEvent) {
            if (!uiState.levelEnabled) return
            val x = event.values.getOrNull(0) ?: return
            val y = event.values.getOrNull(1) ?: return
            val rot = currentDisplayRotationDegrees()
            val rawRoll = when (rot) {
                90 -> Math.toDegrees(atan2(-y.toDouble(), x.toDouble())).toFloat()
                180 -> Math.toDegrees(atan2(x.toDouble(), -y.toDouble())).toFloat()
                270 -> Math.toDegrees(atan2(y.toDouble(), -x.toDouble())).toFloat()
                else -> Math.toDegrees(atan2(-x.toDouble(), y.toDouble())).toFloat()
            }
            smoothRoll = smoothRoll * 0.72f + rawRoll * 0.28f
            val flat = abs(smoothRoll) <= 1.2f
            if (abs(smoothRoll - uiState.levelRollDeg) > 0.25f || flat != uiState.levelFlat) {
                uiState = uiState.copy(levelRollDeg = smoothRoll, levelFlat = flat)
                val effectiveRot = currentEffectiveRotationDeg()
                val dispW = if (effectiveRot == 90 || effectiveRot == 270) uiState.height else uiState.width
                val dispH = if (effectiveRot == 90 || effectiveRot == 270) uiState.width else uiState.height
                cinemaOverlayView.updateOverlayState(
                    guide = uiState.frameGuide,
                    crop = uiState.cropPreset,
                    cropPanX = uiState.cropPanXNorm,
                    cropPanY = uiState.cropPanYNorm,
                    safeArea = uiState.safeAreaEnabled,
                    histogram = uiState.histogramEnabled,
                    waveform = uiState.waveformEnabled,
                    cleanFeed = uiState.cleanFeedEnabled,
                    level = uiState.levelEnabled,
                    rollDeg = uiState.levelRollDeg,
                    isLevelFlat = uiState.levelFlat,
                    burnCrop = uiState.burnCropIntoExport,
                    dispWidth = dispW,
                    dispHeight = dispH
                )
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private var isSecureCameraMode: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isSecureCameraMode = intent?.action == MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
        if (isSecureCameraMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
        com.erebus.raw.logging.StartupTrace.mark("activity.onCreate.start")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_cinema_camera)
        applyImmersiveSystemBars()

        val logsDir = getExternalFilesDir("logs") ?: File(filesDir, "logs")
        ErebusLogger.init(logsDir)
        presetManager = CameraPresetManager(File(filesDir, "erebus_presets.json"))
        soundFx = ErebusSoundEffects(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        levelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        burstGyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        restorePreferences()
        bindViews()
        setupListeners()
        setupBackNavigation()
        setupOrientationListener()
        ensureLookOrFilterStripBuilt()
        if (uiState.captureMode == CaptureMode.RAW_PHOTO && uiState.photoFilterEnabled) {
            ensureActivePhotoFilterLutLoaded()
        }
        applyResponsiveOrientationLayout(
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        )
        renderState()
        refreshCrashNoticeBanner()
        // Initialize GL surface/context/shaders in parallel with the capability probe.
        ensureGlSurfaceView()
        com.erebus.raw.logging.StartupTrace.mark("activity.onCreate.end")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveSystemBars()
        applyResponsiveOrientationLayout(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        syncOrientationToCamera()
    }

    override fun onResume() {
        super.onResume()
        com.erebus.raw.logging.StartupTrace.mark("activity.onResume")
        if (::blurredHoldImageView.isInitialized) {
            blurredHoldImageView.animate().cancel()
            blurredHoldImageView.visibility = View.GONE
            blurredHoldImageView.alpha = 1f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) blurredHoldImageView.setRenderEffect(null)
        }
        glSurfaceView?.onResume()
        applyImmersiveSystemBars()
        orientationListener?.enable()
        syncLevelSensorRegistration()
        applyResponsiveOrientationLayout(
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        )
        registerThermalGuard()
        refreshCrashNoticeBanner()
        refreshLastClipThumbnail()
        startCapabilityProbeAndCamera()
        applyWarmupFixesState()
        mainHandler.removeCallbacks(telemetryTicker)
        mainHandler.post(telemetryTicker)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(telemetryTicker)
        cancelPendingPhotoTimer()
        orientationListener?.disable()
        unregisterLevelSensor()
        unregisterThermalGuard()
        if (uiState.isRecording) {
            stopRecordingSession(reason = "Activity paused", syncForPause = true)
        }
        releaseWarmupResources()
        unregisterBurstGyroSensor()
        teardownCamera()
        glSurfaceView?.onPause()
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            appleLutCache.clear()
            bundledLutCache.clear()
            ErebusLogger.i(TAG, "onTrimMemory(level=$level): cleared LUT caches")
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        unregisterLevelSensor()
        unregisterBurstGyroSensor()
        runCatching { gyroRecorder?.stop() }
        gyroRecorder = null
        teardownCamera()
        soundFx.release()
        backgroundExecutor.shutdownNow()
        publishExecutor.shutdown()
        if (activeMergeJobs.get() > 0) {
            // Keep nativeCameraManager/hardwareCameraController/burstMergeExecutor alive until active merges finish.
            deferredDestroyNativeCleanup = true
        } else {
            runCatching { hardwareCameraController?.shutdown() }
            hardwareCameraController = null
            runCatching { nativeCameraManager?.close() }
            nativeCameraManager = null
            burstMergeExecutor.shutdown()
        }
        super.onDestroy()
    }

    private fun restorePreferences() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSaf = prefs.getString(KEY_SAF_URI, null)
        if (!savedSaf.isNullOrBlank()) {
            val uri = Uri.parse(savedSaf)
            val doc = runCatching { DocumentFile.fromTreeUri(this, uri) }.getOrNull()
            if (doc != null && doc.exists() && doc.canWrite()) {
                safTreeUri = uri
                uiState = uiState.copy(safTreeLabel = doc.name ?: "SAF Folder")
            }
        }
        val useFake = BuildConfig.DEBUG && prefs.getBoolean(KEY_FAKE_MODE, false)
        val savedTc = prefs.getString(KEY_TIMECODE_MODE, TimecodeMode.TIME_OF_DAY.name)
        val tcMode = TimecodeMode.entries.firstOrNull { it.name == savedTc } ?: TimecodeMode.TIME_OF_DAY
        val savedMode = prefs.getString(KEY_CAPTURE_MODE, CaptureMode.RAW_VIDEO.name)
        val capMode = CaptureMode.entries.firstOrNull { it.name == savedMode } ?: CaptureMode.RAW_VIDEO

        val orientLocked = prefs.getBoolean(KEY_ORIENTATION_LOCKED, false)
        val lockedOrient = prefs.getInt(KEY_LOCKED_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
        requestedOrientation = if (orientLocked) lockedOrient else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR

        val savedGuide = FrameGuide.entries.firstOrNull {
            it.name == prefs.getString(KEY_MON_GUIDE, FrameGuide.OFF.name)
        } ?: FrameGuide.OFF
        val savedCurve = PreviewCurve.fromStorageName(
            prefs.getString(KEY_MON_CURVE, PreviewCurve.DEFAULT_LOG.name)
        )
        activeRefPhoto = ReferencePhotoId.fromId(prefs.getString(KEY_LOOK_REF_PHOTO, ReferencePhotoId.FRUIT.id))
        activeImportedLutId = prefs.getString(KEY_SELECTED_LUT_ID, null)
        val savedBurst = when (prefs.getInt(KEY_PHOTO_BURST, 1)) {
            3 -> 3
            5 -> 5
            else -> 1
        }
        val savedTimer = if (prefs.getInt(KEY_PHOTO_TIMER, 0) > 0) 2 else 0
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val memTotalMb = memInfo.totalMem / (1024.0 * 1024.0)
        val memAvailMb = memInfo.availMem / (1024.0 * 1024.0)
        val safeMaxScale = PhotoSuperResMath.computeSafeMaxSuperResScale(memTotalMb, memAvailMb)
        val savedPhotoFmt = PhotoOutputFormat.fromId(prefs.getString(KEY_PHOTO_OUTPUT_FORMAT, PhotoOutputFormat.RAW.id))
        val rawSavedResMode = PhotoResolutionMode.entries.firstOrNull {
            it.name == prefs.getString(KEY_PHOTO_RES_MODE, PhotoResolutionMode.SINGLE_12MP.name)
        } ?: PhotoResolutionMode.SINGLE_12MP
        val savedResMode = if (rawSavedResMode == PhotoResolutionMode.SUPER_RES_48MP_PLUS) {
            PhotoResolutionMode.MERGE_12MP_PLUS
        } else rawSavedResMode
        val savedMergeFrames = PhotoMergeFrames.entries.firstOrNull {
            it.name == prefs.getString(KEY_PHOTO_MERGE_FRAMES, PhotoMergeFrames.MEDIUM.name)
        } ?: PhotoMergeFrames.MEDIUM
        val savedMergeScale = prefs.getInt(KEY_PHOTO_MERGE_SCALE, 2).coerceIn(2, safeMaxScale)
        val savedHdrBracket = prefs.getBoolean(KEY_PHOTO_HDR_BRACKET, false)
        val savedAntiFlicker = prefs.getBoolean(KEY_ANTI_FLICKER_50HZ, false)
        val savedKeepBurst = prefs.getBoolean(KEY_KEEP_BURST_FRAMES, false)
        val savedNormalRes = NormalVideoResolution.entries.firstOrNull {
            it.name == prefs.getString(KEY_NORMAL_RES, NormalVideoResolution.UHD_4K.name)
        } ?: NormalVideoResolution.UHD_4K
        val savedNormalFilterEnabled = prefs.getBoolean(KEY_NORMAL_FILTER_ENABLED, false)
        val savedNormalFilterId = prefs.getString(KEY_NORMAL_FILTER_ID, PhotoFilterCatalog.DEFAULT_FILTER_ID)
            ?: PhotoFilterCatalog.DEFAULT_FILTER_ID
        val savedAppleRes = NormalVideoResolution.entries.firstOrNull {
            it.name == prefs.getString(KEY_APPLE_RES, NormalVideoResolution.UHD_4K.name)
        } ?: NormalVideoResolution.UHD_4K
        val savedAppleHdr = prefs.getBoolean(KEY_APPLE_HDR, true)
        val savedAppleLook = AppleLookPreset.fromId(prefs.getString(KEY_APPLE_LOOK, AppleLookPreset.NATURAL.id))
        val savedFilterEnabled = prefs.getBoolean(KEY_PHOTO_FILTER_ENABLED, false)
        val savedFilterId = prefs.getString(KEY_PHOTO_FILTER_ID, PhotoFilterCatalog.DEFAULT_FILTER_ID)
            ?: PhotoFilterCatalog.DEFAULT_FILTER_ID
        val savedCropPreset = CropPreset.fromStorageName(prefs.getString(KEY_CROP_PRESET, CropPreset.FULL.name))
        val savedBurnCrop = prefs.getBoolean(KEY_CROP_BURN, true)
        val uiSounds = prefs.getBoolean(KEY_UI_SOUNDS, true)
        val savedCaptureReport = prefs.getBoolean(KEY_CAPTURE_REPORT, true)
        val savedWarmupFixes = prefs.getBoolean(KEY_WARMUP_FIXES, true)
        val savedJpegLookId = prefs.getString(KEY_JPEG_LOOK, null)
            ?: if (savedFilterEnabled) "film" else "natural"
        com.erebus.raw.logging.CaptureTrace.init(this)
        com.erebus.raw.logging.CaptureTrace.enabled = savedCaptureReport
        com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled = savedWarmupFixes
        val savedAutoWb = prefs.getBoolean(KEY_WB_AUTO, true)
        val savedKelvin = prefs.getInt(KEY_WB_KELVIN, 5600).coerceIn(2500, 10000)
        val savedTint = prefs.getFloat(KEY_WB_TINT, 0f).coerceIn(-50f, 50f)
        soundFx.enabled = uiSounds

        // Restore cached device capability geometry immediately (< 300ms home shell render)
        val cacheBuildKey = "${Build.FINGERPRINT}_${BuildConfig.VERSION_CODE}"
        val cachedValid = prefs.getString(KEY_CAP_CACHE_KEY, null) == cacheBuildKey
        val cachedCamId = if (cachedValid) prefs.getString(KEY_CAP_CACHE_CAM_ID, "0") ?: "0" else "0"
        val cachedW = if (cachedValid) prefs.getInt(KEY_CAP_CACHE_W, 1280) else 1280
        val cachedH = if (cachedValid) prefs.getInt(KEY_CAP_CACHE_H, 720) else 720
        val cachedFmt = if (cachedValid) prefs.getString(KEY_CAP_CACHE_FMT, "RAW 10-bit") ?: "RAW 10-bit" else "RAW 10-bit"
        val cachedBpp = if (cachedValid) prefs.getInt(KEY_CAP_CACHE_BPP, 10) else 10

        uiState = uiState.copy(
            cameraId = cachedCamId,
            width = cachedW,
            height = cachedH,
            rawFormatName = cachedFmt,
            bitsPerPixel = cachedBpp,
            useFakeCamera = useFake,
            timecodeMode = tcMode,
            captureMode = capMode,
            autoWb = savedAutoWb,
            wbKelvin = savedKelvin,
            tint = savedTint,
            orientationLocked = orientLocked,
            orientationLabel = if (orientLocked) currentDisplayOrientationLabel() else "AUTO",
            photoBurstCount = savedBurst,
            photoTimerSec = savedTimer,
            photoOutputFormat = savedPhotoFmt,
            photoResolutionMode = savedResMode,
            photoMergeFrames = savedMergeFrames,
            photoMergeScale = savedMergeScale,
            maxPhotoSuperResScale = safeMaxScale,
            photoHdrBracketEnabled = savedHdrBracket,
            antiFlicker50HzEnabled = savedAntiFlicker,
            keepBurstFramesEnabled = savedKeepBurst,
            normalVideoResolution = savedNormalRes,
            normalFilterEnabled = savedNormalFilterEnabled,
            selectedNormalFilterId = savedNormalFilterId,
            appleVideoResolution = savedAppleRes,
            appleHdrEnabled = savedAppleHdr,
            appleLookPreset = savedAppleLook,
            photoFilterEnabled = savedFilterEnabled,
            selectedPhotoFilterId = savedFilterId,
            cropPreset = savedCropPreset,
            burnCropIntoExport = savedBurnCrop,
            manualTrayOpen = false,
            monitorBarOpen = false,
            homeSheetKind = HomeSheetKind.NONE,
            histogramEnabled = prefs.getBoolean(KEY_MON_HIST, false),
            waveformEnabled = prefs.getBoolean(KEY_MON_WAVE, false),
            falseColourEnabled = prefs.getBoolean(KEY_MON_FALSE, false),
            zebraThresholdPct = prefs.getInt(KEY_MON_ZEBRA, 0),
            focusPeakingLevel = prefs.getInt(KEY_MON_PEAK, 0),
            frameGuide = savedGuide,
            safeAreaEnabled = prefs.getBoolean(KEY_MON_SAFE, false),
            levelEnabled = prefs.getBoolean(KEY_MON_LEVEL, false),
            monitorAsRec709 = prefs.getBoolean(KEY_MON_REC709, false),
            lutEnabled = prefs.getBoolean(KEY_MON_LUT, false),
            previewCurve = savedCurve,
            uiSoundsEnabled = uiSounds,
            captureReportEnabled = savedCaptureReport,
            warmupFixesEnabled = savedWarmupFixes,
            photoJpegLookId = savedJpegLookId,
            cameraStarting = true
        )
        restorePerModeSettings(capMode)
    }

    private fun savePerModeSettings(mode: CaptureMode) {
        val p = mode.name
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("mode_${p}_fps", uiState.fps.toFloat())
            .putFloat("mode_${p}_angle", uiState.shutterAngleDeg.toFloat())
            .putLong("mode_${p}_exp_ns", uiState.exposureNs)
            .putBoolean("mode_${p}_auto_exp", uiState.autoExposure)
            .putInt("mode_${p}_manual_ei", when (uiState.manualEiActive) { true -> 1; false -> 0; null -> -1 })
            .putBoolean("mode_${p}_manual_shutter_photo", uiState.manualShutterPhotoActive)
            .putInt("mode_${p}_iso", uiState.eiIso)
            .putBoolean("mode_${p}_auto_focus", uiState.autoFocus)
            .putFloat("mode_${p}_focus_d", uiState.focusDistanceDiopters)
            .putString("mode_${p}_crop", uiState.cropPreset.name)
            .apply()
    }

    private fun restorePerModeSettings(mode: CaptureMode) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val p = mode.name
        if (!prefs.contains("mode_${p}_exp_ns")) {
            // Reset per-mode exposure & focus back to clean defaults when entering a pristine mode
            val defFps = if (mode == CaptureMode.APPLE) 30.0 else uiState.fps
            val defExpNs = ExposureMath.shutterAngleToExposureNs(180.0, defFps)
            uiState = uiState.copy(
                fps = defFps,
                shutterAngleDeg = 180.0,
                exposureNs = if (mode == CaptureMode.RAW_PHOTO) 8_000_000L else defExpNs,
                autoExposure = true,
                manualEiActive = false,
                manualShutterPhotoActive = false,
                eiIso = 400,
                autoFocus = true,
                focusDistanceDiopters = 0f,
                aeLocked = false,
                afLocked = false,
                cropPreset = if (mode == CaptureMode.APPLE) CropPreset.RATIO_16_9 else CropPreset.FULL
            )
            return
        }
        val mFps = prefs.getFloat("mode_${p}_fps", uiState.fps.toFloat()).toDouble()
        val mAngle = prefs.getFloat("mode_${p}_angle", uiState.shutterAngleDeg.toFloat()).toDouble()
        val mExpNs = prefs.getLong("mode_${p}_exp_ns", uiState.exposureNs)
        val mAutoExp = prefs.getBoolean("mode_${p}_auto_exp", true)
        val mManualEi = when (prefs.getInt("mode_${p}_manual_ei", -1)) { 1 -> true; 0 -> false; else -> null }
        val mManualShutterPhoto = prefs.getBoolean("mode_${p}_manual_shutter_photo", false)
        val mIso = prefs.getInt("mode_${p}_iso", uiState.eiIso)
        val mAutoFocus = prefs.getBoolean("mode_${p}_auto_focus", true)
        val mFocusD = prefs.getFloat("mode_${p}_focus_d", 0f)
        val mCrop = CropPreset.fromStorageName(prefs.getString("mode_${p}_crop", uiState.cropPreset.name))
        uiState = uiState.copy(
            fps = mFps,
            shutterAngleDeg = mAngle,
            exposureNs = mExpNs,
            autoExposure = mAutoExp,
            manualEiActive = mManualEi,
            manualShutterPhotoActive = mManualShutterPhoto,
            eiIso = mIso,
            autoFocus = mAutoFocus,
            focusDistanceDiopters = mFocusD,
            cropPreset = mCrop
        )
    }

    private fun persistMonitoringPrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_MON_HIST, uiState.histogramEnabled)
            .putBoolean(KEY_MON_WAVE, uiState.waveformEnabled)
            .putBoolean(KEY_MON_FALSE, uiState.falseColourEnabled)
            .putInt(KEY_MON_ZEBRA, uiState.zebraThresholdPct)
            .putInt(KEY_MON_PEAK, uiState.focusPeakingLevel)
            .putString(KEY_MON_GUIDE, uiState.frameGuide.name)
            .putBoolean(KEY_MON_SAFE, uiState.safeAreaEnabled)
            .putBoolean(KEY_MON_LEVEL, uiState.levelEnabled)
            .putBoolean(KEY_MON_REC709, uiState.monitorAsRec709)
            .putBoolean(KEY_MON_LUT, uiState.lutEnabled)
            .putString(KEY_MON_CURVE, uiState.previewCurve.name)
            .putString(KEY_LOOK_REF_PHOTO, activeRefPhoto.id)
            .apply {
                if (activeImportedLutId != null) putString(KEY_SELECTED_LUT_ID, activeImportedLutId)
                else remove(KEY_SELECTED_LUT_ID)
            }
            .putBoolean(KEY_PHOTO_FILTER_ENABLED, uiState.photoFilterEnabled)
            .putString(KEY_PHOTO_FILTER_ID, uiState.selectedPhotoFilterId)
            .putString(KEY_PHOTO_OUTPUT_FORMAT, uiState.photoOutputFormat.id)
            .putString(KEY_PHOTO_RES_MODE, uiState.photoResolutionMode.name)
            .putString(KEY_PHOTO_MERGE_FRAMES, uiState.photoMergeFrames.name)
            .putInt(KEY_PHOTO_MERGE_SCALE, uiState.photoMergeScale)
            .putBoolean(KEY_PHOTO_HDR_BRACKET, uiState.photoHdrBracketEnabled)
            .putBoolean(KEY_ANTI_FLICKER_50HZ, uiState.antiFlicker50HzEnabled)
            .putBoolean(KEY_KEEP_BURST_FRAMES, uiState.keepBurstFramesEnabled)
            .putString(KEY_NORMAL_RES, uiState.normalVideoResolution.name)
            .putBoolean(KEY_NORMAL_FILTER_ENABLED, uiState.normalFilterEnabled)
            .putString(KEY_NORMAL_FILTER_ID, uiState.selectedNormalFilterId)
            .putString(KEY_APPLE_RES, uiState.appleVideoResolution.name)
            .putBoolean(KEY_APPLE_HDR, uiState.appleHdrEnabled)
            .putString(KEY_APPLE_LOOK, uiState.appleLookPreset.id)
            .putString(KEY_CROP_PRESET, uiState.cropPreset.name)
            .putBoolean(KEY_CROP_BURN, uiState.burnCropIntoExport)
            .putBoolean(KEY_UI_SOUNDS, uiState.uiSoundsEnabled)
            .putBoolean(KEY_CAPTURE_REPORT, uiState.captureReportEnabled)
            .putBoolean(KEY_WARMUP_FIXES, uiState.warmupFixesEnabled)
            .putString(KEY_JPEG_LOOK, uiState.photoJpegLookId)
            .apply()
        syncLevelSensorRegistration()
    }

    private fun syncLevelSensorRegistration() {
        val mgr = sensorManager ?: return
        val sensor = levelSensor ?: return
        if (uiState.levelEnabled && !levelSensorRegistered) {
            runCatching {
                mgr.registerListener(levelSensorListener, sensor, SensorManager.SENSOR_DELAY_UI)
                levelSensorRegistered = true
            }
        } else if (!uiState.levelEnabled && levelSensorRegistered) {
            unregisterLevelSensor()
        }
    }

    private fun unregisterLevelSensor() {
        if (levelSensorRegistered) {
            runCatching { sensorManager?.unregisterListener(levelSensorListener) }
            levelSensorRegistered = false
        }
    }

    private val burstGyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (uiState.captureMode != CaptureMode.RAW_PHOTO ||
                uiState.activeFormatChip != FormatChipKind.RESOLUTION ||
                uiState.photoResolutionMode == PhotoResolutionMode.SINGLE_12MP
            ) return
            val gx = event.values.getOrNull(0) ?: return
            val gy = event.values.getOrNull(1) ?: return
            val gz = event.values.getOrNull(2) ?: return
            val mag = kotlin.math.sqrt((gx * gx + gy * gy + gz * gz).toDouble()).toFloat()
            burstGyroMags[burstGyroCursor] = mag
            burstGyroCursor = (burstGyroCursor + 1) % burstGyroMags.size
            if (burstGyroFilled < burstGyroMags.size) burstGyroFilled += 1

            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastGyroUiUpdateMs >= 180L && burstGyroFilled > 0) {
                lastGyroUiUpdateMs = now
                var sumSq = 0.0
                for (i in 0 until burstGyroFilled) {
                    val v = burstGyroMags[i].toDouble()
                    sumSq += v * v
                }
                val rmsDegS = Math.toDegrees(kotlin.math.sqrt(sumSq / burstGyroFilled.toDouble())).toFloat()
                uiState = uiState.copy(liveGyroRmsDegPerSec = rmsDegS)
                if (uiState.activeFormatChip == FormatChipKind.RESOLUTION &&
                    uiState.captureMode == CaptureMode.RAW_PHOTO &&
                    uiState.photoResolutionMode != PhotoResolutionMode.SINGLE_12MP
                ) {
                    formatStripCaptionText.text = PhotoSuperResMath.holdReadoutLine(
                        uiState.photoResolutionMode,
                        uiState.photoMergeFrames,
                        uiState.exposureNs,
                        uiState.liveGyroRmsDegPerSec
                    )
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun syncBurstGyroSensorRegistration() {
        val wantGyro = uiState.captureMode == CaptureMode.RAW_PHOTO &&
            uiState.activeFormatChip == FormatChipKind.RESOLUTION &&
            uiState.photoResolutionMode != PhotoResolutionMode.SINGLE_12MP
        val mgr = sensorManager ?: return
        val sensor = burstGyroSensor ?: return
        if (wantGyro && !burstGyroSensorRegistered) {
            runCatching {
                mgr.registerListener(burstGyroListener, sensor, SensorManager.SENSOR_DELAY_UI)
                burstGyroSensorRegistered = true
            }
        } else if (!wantGyro && burstGyroSensorRegistered) {
            unregisterBurstGyroSensor()
        }
    }

    private fun unregisterBurstGyroSensor() {
        if (burstGyroSensorRegistered) {
            runCatching { sensorManager?.unregisterListener(burstGyroListener) }
            burstGyroSensorRegistered = false
        }
    }

    private fun bindViews() {
        cinemaRoot = findViewById(R.id.cinemaRoot)
        landscapeLeftRail = findViewById(R.id.landscapeLeftRail)
        topBar = findViewById(R.id.topBar)
        portraitMenuSlot = findViewById(R.id.portraitMenuSlot)
        menuBtn = findViewById(R.id.menuBtn)
        formatChipsGroup = findViewById(R.id.formatChipsGroup)
        chipResolutionBtn = findViewById(R.id.chipResolutionBtn)
        chipResolutionIcon = findViewById(R.id.chipResolutionIcon)
        chipResolutionText = findViewById(R.id.chipResolutionText)
        chipFpsBtn = findViewById(R.id.chipFpsBtn)
        chipFpsIcon = findViewById(R.id.chipFpsIcon)
        chipFpsText = findViewById(R.id.chipFpsText)
        chipAspectBtn = findViewById(R.id.chipAspectBtn)
        chipAspectIcon = findViewById(R.id.chipAspectIcon)
        chipAspectText = findViewById(R.id.chipAspectText)
        recordingTimecodeGroup = findViewById(R.id.recordingTimecodeGroup)
        timecodeText = findViewById(R.id.timecodeText)
        recordRateText = findViewById(R.id.recordRateText)
        audioLevelBarContainer = findViewById(R.id.audioLevelBarContainer)
        audioLevelBarFill = findViewById(R.id.audioLevelBarFill)
        storageStatusGroup = findViewById(R.id.storageStatusGroup)
        storageTelemetryTexts = findViewById(R.id.storageTelemetryTexts)
        recordingZoomContainer = findViewById(R.id.recordingZoomContainer)
        recordingZoomValueText = findViewById(R.id.recordingZoomValueText)
        recordingZoomSeekBar = findViewById(R.id.recordingZoomSeekBar)
        recordingZoomResetBtn = findViewById(R.id.recordingZoomResetBtn)
        evCompContainer = findViewById(R.id.evCompContainer)
        evCompValueText = findViewById(R.id.evCompValueText)
        evCompSeekBar = findViewById(R.id.evCompSeekBar)
        evCompResetBtn = findViewById(R.id.evCompResetBtn)
        flashToggleBtn = findViewById(R.id.flashToggleBtn)
        zoomPillBtn = findViewById(R.id.zoomPillBtn)
        mediaRemainingText = findViewById(R.id.mediaRemainingText)
        storageIcon = findViewById(R.id.storageIcon)
        batteryTempText = findViewById(R.id.batteryTempText)

        viewfinderContainer = findViewById(R.id.viewfinderContainer)
        viewfinderSurfaceHost = findViewById(R.id.viewfinderSurfaceHost)
        blurredHoldImageView = findViewById(R.id.blurredHoldImageView)
        cinemaOverlayView = findViewById(R.id.cinemaOverlayView)
        focusReticleView = findViewById(R.id.focusReticleView)
        recBorderOverlay = findViewById(R.id.recBorderOverlay)
        frameTagPill = findViewById(R.id.frameTagPill)
        formatStripContainer = findViewById(R.id.formatStripContainer)
        formatStripOptionsRow = findViewById(R.id.formatStripOptionsRow)
        formatStripSubContainer = findViewById(R.id.formatStripSubContainer)
        formatStripSizeScroll = findViewById(R.id.formatStripSizeScroll)
        formatStripSizeRow = findViewById(R.id.formatStripSizeRow)
        formatStripFramesScroll = findViewById(R.id.formatStripFramesScroll)
        formatStripFramesRow = findViewById(R.id.formatStripFramesRow)
        formatStripCaptionText = findViewById(R.id.formatStripCaptionText)
        backgroundMergeBadge = findViewById(R.id.backgroundMergeBadge)
        backgroundMergeText = findViewById(R.id.backgroundMergeText)
        warningCardContainer = findViewById(R.id.warningCardContainer)
        simulatedCameraBanner = findViewById(R.id.simulatedCameraBanner)
        crashNoticeBanner = findViewById(R.id.crashNoticeBanner)
        crashExportLogsBtn = findViewById(R.id.crashExportLogsBtn)
        crashDismissBtn = findViewById(R.id.crashDismissBtn)
        statusBannerText = findViewById(R.id.statusBannerText)
        firstStartLoadingGroup = findViewById(R.id.firstStartLoadingGroup)
        cameraFailedOverlay = findViewById(R.id.cameraFailedOverlay)
        cameraFailedDetail = findViewById(R.id.cameraFailedDetail)
        cameraFailedRetryBtn = findViewById(R.id.cameraFailedRetryBtn)
        cameraFailedExportLogsBtn = findViewById(R.id.cameraFailedExportLogsBtn)
        portraitLensHost = findViewById(R.id.portraitLensHost)
        lensDetailBadgeText = findViewById(R.id.lensDetailBadgeText)
        lensPillsContainer = findViewById(R.id.lensPillsContainer)
        cleanFeedExitHint = findViewById(R.id.cleanFeedExitHint)

        bottomSheetPanel = findViewById(R.id.bottomSheetPanel)
        dialSheetContent = findViewById(R.id.dialSheetContent)
        dialTitleText = findViewById(R.id.dialTitleText)
        dialValueText = findViewById(R.id.dialValueText)
        dialStateText = findViewById(R.id.dialStateText)
        dialSubText = findViewById(R.id.dialSubText)
        dialAutoBtn = findViewById(R.id.dialAutoBtn)
        dialPresetsScroll = findViewById(R.id.dialPresetsScroll)
        dialPresetsRow = findViewById(R.id.dialPresetsRow)
        rulerDialView = findViewById(R.id.rulerDialView)
        lookStripContent = findViewById(R.id.lookStripContent)
        lookStripCaptionText = findViewById(R.id.lookStripCaptionText)
        lookSelectedNameText = findViewById(R.id.lookSelectedNameText)
        lookRefPhotoBtn = findViewById(R.id.lookRefPhotoBtn)
        lookLoadCubeBtn = findViewById(R.id.lookLoadCubeBtn)
        lookMonitorRec709Btn = findViewById(R.id.lookMonitorRec709Btn)
        lookStripActionsRow = findViewById(R.id.lookStripActionsRow)
        lookCardsRow = findViewById(R.id.lookCardsRow)
        lookStripFlatCaption = findViewById(R.id.lookStripFlatCaption)
        TextFitHelper.enforceNoMidWordCut(lookStripFlatCaption)
        monitorSheetContent = findViewById(R.id.monitorSheetContent)
        monitorHideAllBtn = findViewById(R.id.monitorHideAllBtn)
        monHistCard = findViewById(R.id.monHistCard)
        monHistIcon = findViewById(R.id.monHistIcon)
        monHistLabel = findViewById(R.id.monHistLabel)
        monWaveCard = findViewById(R.id.monWaveCard)
        monWaveIcon = findViewById(R.id.monWaveIcon)
        monWaveLabel = findViewById(R.id.monWaveLabel)
        monZebraCard = findViewById(R.id.monZebraCard)
        monZebraIcon = findViewById(R.id.monZebraIcon)
        monZebraLabel = findViewById(R.id.monZebraLabel)
        monPeakCard = findViewById(R.id.monPeakCard)
        monPeakIcon = findViewById(R.id.monPeakIcon)
        monPeakLabel = findViewById(R.id.monPeakLabel)
        monFalseCard = findViewById(R.id.monFalseCard)
        monFalseIcon = findViewById(R.id.monFalseIcon)
        monFalseLabel = findViewById(R.id.monFalseLabel)
        monGuideCard = findViewById(R.id.monGuideCard)
        monGuideIcon = findViewById(R.id.monGuideIcon)
        monGuideLabel = findViewById(R.id.monGuideLabel)
        monLevelCard = findViewById(R.id.monLevelCard)
        monLevelIcon = findViewById(R.id.monLevelIcon)
        monLevelLabel = findViewById(R.id.monLevelLabel)
        monMagnifyCard = findViewById(R.id.monMagnifyCard)
        monMagnifyIcon = findViewById(R.id.monMagnifyIcon)
        monMagnifyLabel = findViewById(R.id.monMagnifyLabel)

        valueTilesBar = findViewById(R.id.valueTilesBar)
        tileEiValue = findViewById(R.id.tileEiValue)
        tileShutterValue = findViewById(R.id.tileShutterValue)
        tileWbValue = findViewById(R.id.tileWbValue)
        tileFocusValue = findViewById(R.id.tileFocusValue)
        tileLutValue = findViewById(R.id.tileLutValue)
        tileMonitorValue = findViewById(R.id.tileMonitorValue)
        tileEiIcon = findViewById(R.id.tileEiIcon)
        tileShutterIcon = findViewById(R.id.tileShutterIcon)
        tileWbIcon = findViewById(R.id.tileWbIcon)
        tileFocusIcon = findViewById(R.id.tileFocusIcon)
        tileLutIcon = findViewById(R.id.tileLutIcon)
        tileMonitorIcon = findViewById(R.id.tileMonitorIcon)
        tileStateViews = mapOf(
            ParameterTile.EI to findViewById(R.id.tileEiState),
            ParameterTile.SHUTTER to findViewById(R.id.tileShutterState),
            ParameterTile.WB to findViewById(R.id.tileWbState),
            ParameterTile.FOCUS to findViewById(R.id.tileFocusState),
            ParameterTile.LUT to findViewById(R.id.tileLutState),
            ParameterTile.MONITOR to findViewById(R.id.tileMonitorState)
        )
        tileViews = mapOf(
            ParameterTile.EI to findViewById(R.id.tileEi),
            ParameterTile.SHUTTER to findViewById(R.id.tileShutter),
            ParameterTile.WB to findViewById(R.id.tileWb),
            ParameterTile.FOCUS to findViewById(R.id.tileFocus),
            ParameterTile.LUT to findViewById(R.id.tileLut),
            ParameterTile.MONITOR to findViewById(R.id.tileMonitor)
        )

        modeSelectorRow = findViewById(R.id.modeSelectorRow)
        modeRawPhotoWrap = findViewById(R.id.modeRawPhotoWrap)
        modeRawVideoWrap = findViewById(R.id.modeRawVideoWrap)
        modeLogVideoWrap = findViewById(R.id.modeLogVideoWrap)
        modeNormalWrap = findViewById(R.id.modeNormalWrap)
        modeAppleWrap = findViewById(R.id.modeAppleWrap)
        modeRawPhotoBtn = findViewById(R.id.modeRawPhotoBtn)
        modeRawVideoBtn = findViewById(R.id.modeRawVideoBtn)
        modeLogVideoBtn = findViewById(R.id.modeLogVideoBtn)
        modeNormalBtn = findViewById(R.id.modeNormalBtn)
        modeAppleBtn = findViewById(R.id.modeAppleBtn)
        modeRawPhotoDot = findViewById(R.id.modeRawPhotoDot)
        modeRawVideoDot = findViewById(R.id.modeRawVideoDot)
        modeLogVideoDot = findViewById(R.id.modeLogVideoDot)
        modeNormalDot = findViewById(R.id.modeNormalDot)
        modeAppleDot = findViewById(R.id.modeAppleDot)

        actionStrip = findViewById(R.id.actionStrip)
        lastClipBtn = findViewById(R.id.lastClipBtn)
        lastClipThumb = findViewById(R.id.lastClipThumb)
        lastClipFallbackIcon = findViewById(R.id.lastClipFallbackIcon)
        recordBtn = findViewById(R.id.recordBtn)
        photoBurstProgressRing = findViewById(R.id.photoBurstProgressRing)
        portraitFlipSlot = findViewById(R.id.portraitFlipSlot)
        flipCameraBtn = findViewById(R.id.flipCameraBtn)

        cinemaMenuInclude = findViewById(R.id.cinemaMenuInclude)
        menuSheetCard = findViewById(R.id.menuSheetCard)
        menuDragHandle = findViewById(R.id.menuDragHandle)
        menuSubtitle = findViewById(R.id.menuSubtitle)
        menuTabsColumn = findViewById(R.id.menuTabsColumn)
        menuRowsScrollView = findViewById(R.id.menuRowsScrollView)
        menuRowsContainer = findViewById(R.id.menuRowsContainer)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        cleanFeedExitHint.setOnClickListener {
            uiState = uiState.copy(cleanFeedEnabled = false)
            renderState()
        }
        crashExportLogsBtn.setOnClickListener {
            safeLaunch(exportLogsLauncher, "erebus_logs.txt", "Export logs")
        }
        crashDismissBtn.setOnClickListener {
            ErebusLogger.clearPendingCrashNotice()
            refreshCrashNoticeBanner()
        }

        // Swipes on live picture: Horizontal switches mode (220ms); Vertical hides/restores all overlays
        var downX = 0f
        var downY = 0f
        recordingZoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val nextZoom = (1.0f + (progress / 100f)).coerceIn(1.0f, 5.0f)
                uiState = uiState.copy(zoomRatio = nextZoom)
                recordingZoomValueText.text = String.format(Locale.US, "%.1fx", nextZoom)
                recordingZoomResetBtn.visibility = if (nextZoom > 1.02f) View.VISIBLE else View.GONE
                maybePlayZoomTick(nextZoom)
                pushGlMonitoringState()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                mainHandler.removeCallbacks(hideZoomBarRunnable)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleHideZoomBar()
            }
        })
        recordingZoomResetBtn.setOnClickListener {
            uiState = uiState.copy(zoomRatio = 1.0f)
            soundFx.playTick(recordingZoomResetBtn)
            pushGlMonitoringState()
            renderState()
        }

        evCompSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val (minStep, maxStep, stepEv) = currentAeCompBounds()
                val newSteps = (minStep + progress).coerceIn(minStep, maxStep)
                if (newSteps == uiState.exposureCompSteps) return
                uiState = uiState.copy(autoExposure = true, exposureCompSteps = newSteps)
                evCompValueText.text = formatEvLabel(newSteps, stepEv)
                evCompResetBtn.visibility = if (newSteps != 0) View.VISIBLE else View.GONE
                syncCinemaSnapshotToNative(uiState)
                renderState()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                mainHandler.removeCallbacks(hideEvCompRunnable)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleHideEvComp()
            }
        })
        evCompResetBtn.setOnClickListener {
            uiState = uiState.copy(autoExposure = true, exposureCompSteps = 0)
            soundFx.playTick(evCompResetBtn)
            syncCinemaSnapshotToNative(uiState)
            scheduleHideEvComp()
            renderState()
        }

        flashToggleBtn.setOnClickListener {
            val nextFlash = if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
                when (uiState.flashMode) {
                    FlashMode.OFF -> FlashMode.ON
                    FlashMode.ON -> FlashMode.TORCH
                    FlashMode.TORCH -> FlashMode.OFF
                }
            } else {
                if (uiState.flashMode == FlashMode.TORCH) FlashMode.OFF else FlashMode.TORCH
            }
            uiState = uiState.copy(flashMode = nextFlash)
            soundFx.playTick(flashToggleBtn)
            updateHighSpeedSessionSettings(uiState)
            renderState()
            showBanner("Flash: ${nextFlash.label}")
        }

        zoomPillBtn.setOnClickListener {
            zoomSliderOpen = !zoomSliderOpen
            soundFx.playTick(zoomPillBtn)
            renderState()
        }

        var pinchActive = false
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pinchActive = true
                return true
            }
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nextZoom = (uiState.zoomRatio * detector.scaleFactor).coerceIn(1.0f, 5.0f)
                uiState = uiState.copy(zoomRatio = nextZoom)
                pushGlMonitoringState()
                renderState()
                return true
            }
            override fun onScaleEnd(detector: ScaleGestureDetector) {
            }
        })

        val applyEdgeBrightness = { dy: Float, h: Int ->
            if (!uiState.autoExposure) {
                if (!edgeHintShown) {
                    edgeHintShown = true
                    showBanner("Brightness swipe works in Auto exposure")
                }
            } else if (h > 0) {
                val (minS, maxS, stepEv) = currentAeCompBounds()
                val deltaEv = (dy / (h * 0.5f)) * 3f
                val steps = (edgeStartSteps + (deltaEv / stepEv).roundToInt()).coerceIn(minS, maxS)
                if (steps != uiState.exposureCompSteps) {
                    uiState = uiState.copy(autoExposure = true, exposureCompSteps = steps)
                    syncCinemaSnapshotToNative(uiState)
                    renderState()
                }
            }
        }

        val applyEdgeZoom = { dy: Float, h: Int ->
            if (h > 0) {
                val nextZoom = (edgeStartZoom + (dy / (h * 0.45f)) * 4.0f).coerceIn(1.0f, 5.0f)
                uiState = uiState.copy(zoomRatio = nextZoom)
                pushGlMonitoringState()
                renderState()
            }
        }

        viewfinderSurfaceHost.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress) {
                edgeMode = 0
                edgeLocked = false
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pinchActive = false
                    downX = event.x
                    downY = event.y
                    edgeMode = if (v.width > 0) {
                        when {
                            event.x < v.width * 0.22f -> 1
                            event.x > v.width * 0.78f -> 2
                            else -> 0
                        }
                    } else 0
                    edgeStartY = event.y
                    edgeStartSteps = uiState.exposureCompSteps
                    edgeStartZoom = uiState.zoomRatio
                    edgeLocked = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pinchActive) return@setOnTouchListener true
                    if (edgeMode != 0) {
                        val dy = edgeStartY - event.y
                        val lockPx = 14f * resources.displayMetrics.density
                        if (!edgeLocked && abs(dy) > lockPx) {
                            edgeLocked = true
                        }
                        if (edgeLocked) {
                            if (edgeMode == 1) applyEdgeBrightness(dy, v.height) else applyEdgeZoom(dy, v.height)
                        }
                        return@setOnTouchListener true
                    }
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pinchActive) {
                        pinchActive = false
                        edgeMode = 0
                        edgeLocked = false
                        return@setOnTouchListener true
                    }
                    val activeEdge = edgeMode
                    val wasEdgeLocked = edgeLocked
                    edgeMode = 0
                    edgeLocked = false
                    if (wasEdgeLocked) {
                        if (activeEdge == 1) scheduleHideEvComp()
                        else if (activeEdge == 2) scheduleHideZoomBar()
                        return@setOnTouchListener true
                    }
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) return@setOnTouchListener true
                    val dx = event.x - downX
                    val dy = event.y - downY
                    when {
                        activeEdge == 0 && abs(dx) > 75f && abs(dx) > abs(dy) * 1.3f -> {
                            stepCaptureMode(if (dx < 0f) +1 else -1)
                        }
                        activeEdge == 0 && abs(dy) > 75f && abs(dy) > abs(dx) * 1.3f -> {
                            uiState = uiState.copy(
                                cleanFeedEnabled = !uiState.cleanFeedEnabled,
                                homeSheetKind = HomeSheetKind.NONE,
                                activeTile = null,
                                activeFormatChip = null
                            )
                            soundFx.playTick(v)
                            renderState()
                        }
                        abs(dx) < 24f && abs(dy) < 24f -> when {
                            uiState.homeSheetKind != HomeSheetKind.NONE || uiState.activeFormatChip != null -> {
                                closeActiveSheetOrStrip()
                            }
                            uiState.captureMode == CaptureMode.APPLE -> {
                                val nowMs = android.os.SystemClock.uptimeMillis()
                                val pending = pendingSingleTapRunnable
                                if (pending != null && (nowMs - lastAppleTapMs) <= 260L) {
                                    // Double tap: toggle hide/show all overlays & info without changing focus.
                                    mainHandler.removeCallbacks(pending)
                                    pendingSingleTapRunnable = null
                                    lastAppleTapMs = 0L
                                    uiState = uiState.copy(cleanFeedEnabled = !uiState.cleanFeedEnabled)
                                    soundFx.playTick(v)
                                    renderState()
                                } else {
                                    // Single tap: focus (delayed briefly so a double tap cancels it cleanly).
                                    pending?.let { mainHandler.removeCallbacks(it) }
                                    val tapX = event.x
                                    val tapY = event.y
                                    val vw = v.width
                                    val vh = v.height
                                    lastAppleTapMs = nowMs
                                    val r = Runnable {
                                        pendingSingleTapRunnable = null
                                        if (!isActivityStoppedOrDead()) {
                                            onViewfinderTap(tapX, tapY, vw, vh)
                                        }
                                    }
                                    pendingSingleTapRunnable = r
                                    mainHandler.postDelayed(r, 260L)
                                }
                            }
                            uiState.cleanFeedEnabled -> {
                                uiState = uiState.copy(cleanFeedEnabled = false)
                                soundFx.playTick(v)
                                renderState()
                            }
                            else -> onViewfinderTap(event.x, event.y, v.width, v.height)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        val attachModeWrapTouch = { wrap: View, btn: TextView, mode: CaptureMode ->
            var mDownX = 0f
            var mDownY = 0f
            wrap.setOnClickListener { setCaptureMode(mode) }
            btn.setOnClickListener { setCaptureMode(mode) }
            val touchListener = View.OnTouchListener { view, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mDownX = ev.rawX
                        mDownY = ev.rawY
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = ev.rawX - mDownX
                        val dy = ev.rawY - mDownY
                        if (abs(dx) > 60f && abs(dx) > abs(dy) * 1.3f) {
                            stepCaptureMode(if (dx < 0f) +1 else -1)
                            true
                        } else if (abs(dy) > 60f && abs(dy) > abs(dx) * 1.3f && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                            stepCaptureMode(if (dy < 0f) +1 else -1)
                            true
                        } else {
                            view.performClick()
                            true
                        }
                    }
                    else -> false
                }
            }
            wrap.setOnTouchListener(touchListener)
            btn.setOnTouchListener(touchListener)
        }
        attachModeWrapTouch(modeRawPhotoWrap, modeRawPhotoBtn, CaptureMode.RAW_PHOTO)
        attachModeWrapTouch(modeRawVideoWrap, modeRawVideoBtn, CaptureMode.RAW_VIDEO)
        attachModeWrapTouch(modeLogVideoWrap, modeLogVideoBtn, CaptureMode.LOG_VIDEO)
        attachModeWrapTouch(modeNormalWrap, modeNormalBtn, CaptureMode.NORMAL)
        attachModeWrapTouch(modeAppleWrap, modeAppleBtn, CaptureMode.APPLE)

        chipResolutionBtn.setOnClickListener { toggleFormatChip(FormatChipKind.RESOLUTION) }
        chipFpsBtn.setOnClickListener { toggleFormatChip(FormatChipKind.FPS) }
        chipAspectBtn.setOnClickListener {
            if (uiState.captureMode == CaptureMode.APPLE) {
                soundFx.playTick(chipAspectBtn)
                val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
                if (!uiState.appleHdrEnabled) {
                    if (!isTrueHlg10SupportedForActiveCamera(encCap = encCap)) {
                        val msg = when {
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ->
                                "Real HLG10 requires Android 13+ — using SDR"
                            currentCameraCapability()?.supportsHlg10Profile != true ->
                                "Camera does not advertise HLG10 — using SDR"
                            encCap.hevc10BitSupported ->
                                "8-bit encoder detected — using SDR for accurate color"
                            else -> "HDR HEVC unsupported on this device"
                        }
                        showBanner(msg)
                    } else {
                        val hadCustomLook = uiState.appleLookPreset != AppleLookPreset.NATURAL
                        uiState = uiState.copy(appleHdrEnabled = true, appleLookPreset = AppleLookPreset.NATURAL)
                        glRenderer?.setAppleCubeLut(null)
                        if (hadCustomLook) showBanner("HDR uses Standard look")
                    }
                } else {
                    uiState = uiState.copy(appleHdrEnabled = false)
                }
                persistMonitoringPrefs()
                syncCinemaSnapshotToNative(uiState)
                pushGlMonitoringState()
                renderState()
            } else {
                toggleFormatChip(FormatChipKind.ASPECT)
            }
        }
        frameTagPill.setOnClickListener {
            if (uiState.captureMode == CaptureMode.APPLE) {
                showBanner("Quick Share uses fixed 16:9 / 9:16")
            } else {
                toggleFormatChip(FormatChipKind.ASPECT)
            }
        }

        menuBtn.setOnClickListener {
            soundFx.playTick(menuBtn)
            uiState = uiState.copy(
                menuOpen = true,
                homeSheetKind = HomeSheetKind.MENU,
                activeTile = null,
                activeFormatChip = null
            )
            renderState()
            renderMenu()
        }
        findViewById<View>(R.id.menuCloseBtn).setOnClickListener {
            uiState = uiState.copy(menuOpen = false, homeSheetKind = HomeSheetKind.NONE)
            renderState()
        }
        cinemaMenuInclude.setOnClickListener {
            uiState = uiState.copy(menuOpen = false, homeSheetKind = HomeSheetKind.NONE)
            renderState()
        }

        lastClipBtn.setOnClickListener {
            if (uiState.isRecording) {
                showBanner("Stop recording before opening Clips")
                return@setOnClickListener
            }
            if (uiState.photoCapturing) {
                showBanner("Wait for photo capture to finish")
                return@setOnClickListener
            }
            soundFx.playTick(lastClipBtn)
            startActivity(Intent(this, ConvertVideoActivity::class.java))
        }

        flipCameraBtn.setOnClickListener { handleFlipCameraClick() }

        cameraFailedRetryBtn.setOnClickListener {
            soundFx.playTick(it)
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } else {
                uiState = uiState.copy(cameraFailedMessage = null, cameraStarting = true)
                renderState()
                startCapabilityProbeAndCamera()
            }
        }
        cameraFailedExportLogsBtn.setOnClickListener {
            safeLaunch(exportLogsLauncher, "erebus_logs.txt", "Export logs")
        }

        dialAutoBtn.setOnClickListener {
            val active = uiState.activeTile ?: return@setOnClickListener
            if (uiState.controlState(active, active == ParameterTile.WB && dialEditWbTintMode) != ControlStateKind.MANUAL) {
                return@setOnClickListener
            }
            soundFx.playTick(dialAutoBtn)
            if (active == ParameterTile.WB && dialEditWbTintMode) {
                uiState = applyWhiteBalance(
                    auto = !uiState.wbKelvinManual,
                    kelvin = uiState.wbKelvin,
                    tint = 0f,
                    kelvinEdited = uiState.wbKelvinManual
                )
                syncCinemaSnapshotToNative(uiState)
                persistMonitoringPrefs()
                renderState()
                populateDialSheet(ParameterTile.WB)
            } else {
                onTileLongPressed(active)
            }
        }
        lookRefPhotoBtn.setOnClickListener {
            soundFx.playTick(it)
            activeRefPhoto = activeRefPhoto.next()
            persistMonitoringPrefs()
            renderLookStrip()
            warmLookThumbnailsAsync(forceRefreshImages = true)
        }
        lookLoadCubeBtn.setOnClickListener {
            safeLaunch(customLutPickerLauncher, arrayOf("*/*"), "Import .cube LUT")
        }
        lookMonitorRec709Btn.setOnClickListener {
            soundFx.playTick(it)
            when (uiState.captureMode) {
                CaptureMode.RAW_PHOTO -> togglePhotoFilterEnabled()
                CaptureMode.NORMAL -> {
                    if (uiState.lutEnabled) {
                        uiState = uiState.copy(lutEnabled = false, normalFilterEnabled = false)
                    } else {
                        val next = !uiState.normalFilterEnabled
                        uiState = uiState.copy(
                            normalFilterEnabled = next,
                            selectedNormalFilterId = if (uiState.selectedNormalFilterId == "standard") PhotoFilterCatalog.DEFAULT_FILTER_ID else uiState.selectedNormalFilterId
                        )
                        if (next) ensureActivePhotoFilterLutLoaded(PhotoFilterCatalog.findById(uiState.selectedNormalFilterId))
                    }
                    persistMonitoringPrefs()
                    refreshLutUiFast()
                }
                else -> toggleMonitoringFlag { copy(monitorAsRec709 = !monitorAsRec709) }
            }
        }
        monitorHideAllBtn.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag {
                copy(
                    histogramEnabled = false,
                    waveformEnabled = false,
                    zebraThresholdPct = 0,
                    focusPeakingLevel = 0,
                    falseColourEnabled = false,
                    frameGuide = FrameGuide.OFF,
                    safeAreaEnabled = false,
                    levelEnabled = false,
                    focusMagnifyEnabled = false
                )
            }
        }

        monHistCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag {
                copy(histogramEnabled = !histogramEnabled, waveformEnabled = if (!histogramEnabled) false else waveformEnabled)
            }
        }
        monWaveCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag {
                copy(waveformEnabled = !waveformEnabled, histogramEnabled = if (!waveformEnabled) false else histogramEnabled)
            }
        }
        monZebraCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag {
                val levels = listOf(0, 95, 90, 80, 70, 100)
                val nextIdx = (levels.indexOf(zebraThresholdPct) + 1) % levels.size
                copy(zebraThresholdPct = levels[nextIdx])
            }
        }
        monPeakCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag { copy(focusPeakingLevel = (focusPeakingLevel + 1) % 3) }
        }
        monFalseCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag { copy(falseColourEnabled = !falseColourEnabled) }
        }
        monGuideCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag { copy(safeAreaEnabled = !safeAreaEnabled) }
        }
        monLevelCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag { copy(levelEnabled = !levelEnabled) }
        }
        monMagnifyCard.setOnClickListener {
            soundFx.playTick(it)
            toggleMonitoringFlag { copy(focusMagnifyEnabled = !focusMagnifyEnabled) }
        }

        recordBtn.isSoundEffectsEnabled = false
        recordBtn.setOnClickListener {
            when (uiState.captureMode) {
                CaptureMode.RAW_VIDEO -> {
                    soundFx.playRecordCue(recordBtn)
                    if (uiState.isRecording) stopRecordingSession("User stop")
                    else if (ensureAudioPermissionForRecord { startRecordingSession() }) startRecordingSession()
                }
                CaptureMode.RAW_PHOTO -> {
                    soundFx.playShutterClick(recordBtn)
                    triggerRawPhotoCapture()
                }
                CaptureMode.LOG_VIDEO -> {
                    soundFx.playRecordCue(recordBtn)
                    if (uiState.isRecording) stopRecordingSession("User stop")
                    else if (ensureAudioPermissionForRecord { startLogVideoSession() }) startLogVideoSession()
                }
                CaptureMode.NORMAL -> {
                    soundFx.playRecordCue(recordBtn)
                    if (uiState.isRecording) stopRecordingSession("User stop")
                    else if (ensureAudioPermissionForRecord { startNormalVideoSession() }) startNormalVideoSession()
                }
                CaptureMode.APPLE -> {
                    soundFx.playRecordCue(recordBtn)
                    if (uiState.isRecording) stopRecordingSession("User stop")
                    else if (ensureAudioPermissionForRecord { startAppleVideoSession() }) startAppleVideoSession()
                }
            }
        }

        for ((tile, view) in tileViews) {
            view.setOnClickListener { onTileClicked(tile) }
            view.setOnLongClickListener {
                soundFx.playTick(view)
                onTileLongPressed(tile)
                true
            }
        }
    }

    private var lookCatalogWarmStarted = false
    private val bundledLutCache = java.util.concurrent.ConcurrentHashMap<String, CubeLut3D>()

    private fun startCapabilityProbeAndCamera() {
        val hasCamera = uiState.useFakeCamera ||
            ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasCamera) {
            uiState = uiState.copy(
                cameraStarting = false,
                cameraFailedMessage = "Camera permission is missing. Tap Retry after granting Camera access."
            )
            renderState()
            return
        }

        val probeGen = cameraProbeGeneration.incrementAndGet()
        uiState = uiState.copy(cameraStarting = true, cameraFailedMessage = null)
        renderState()

        val cached = com.erebus.raw.capability.CapabilityCache.report
        if (cached != null) {
            com.erebus.raw.logging.StartupTrace.mark("probe.cacheHit")
            capabilityReport = cached
            applyProbeReport(cached, probeGen)
            // Quietly refresh storage/SAF state after first frame settles.
            com.erebus.raw.capability.CapabilityCache.refreshAsync(this, safTreeUri) { fresh ->
                capabilityReport = fresh
                postToMainIfAlive {
                    if (!isActivityStoppedOrDead()) {
                        ensureHardwareCameraController().updateCachedCapabilities(fresh.cameras, RING_BUFFER_BYTES)
                        refreshTelemetrySnapshot(runDiskBenchmark = false)
                    }
                }
            }
            return
        }

        Thread({
            val report = com.erebus.raw.capability.CapabilityCache.getOrProbe(this, safTreeUri)
            capabilityReport = report
            postToMainIfAlive {
                applyProbeReport(report, probeGen)
            }
        }, "ErebusProbeWait").apply { isDaemon = true }.start()
    }

    private fun applyProbeReport(report: DeviceCapabilityReport, probeGen: Int) {
        if (probeGen != cameraProbeGeneration.get()) return
        val gate = report.featureGate
        val buildKey = "${Build.FINGERPRINT}_${BuildConfig.VERSION_CODE}"
        if (!gate.rawVideoSupported && !uiState.useFakeCamera) {
            ErebusLogger.w(TAG, "No hardware RAW sensor detected; enabling FakeCameraSource fallback")
            uiState = uiState.copy(
                useFakeCamera = true,
                cameraId = "fake-0",
                rawFormatName = "RAW 10-bit",
                width = 1280,
                height = 720,
                bitsPerPixel = 10,
                lensPills = emptyList()
            )
            showBanner("No RAW sensor found — running simulated test chart")
        } else if (!uiState.useFakeCamera && gate.selectedCameraId != null) {
            val chosenCamId = if (report.cameras.any { it.cameraId == uiState.cameraId && it.supportsRawSensor && !it.hiddenFromLensRow }) {
                uiState.cameraId
            } else {
                gate.selectedCameraId
            }
            val camCap = report.cameras.firstOrNull { it.cameraId == chosenCamId }
            val bestRaw = camCap?.rawFormatsAndSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            val cropOptions = SensorCropDiscovery.discoverOptions(camCap?.rawFormatsAndSizes ?: emptyList())
            val activeCropOpt = cropOptions.firstOrNull { it.id == uiState.selectedSensorCropId } ?: cropOptions.firstOrNull()
            val lensPills = CameraCapabilityProbe.discoverSelectableLensPills(
                cameras = report.cameras,
                preferredMainId = chosenCamId,
                includeFront = true
            )
            ensureHardwareCameraController().updateCachedCapabilities(report.cameras, RING_BUFFER_BYTES)
            val selW = activeCropOpt?.width ?: bestRaw?.width ?: 1280
            val selH = activeCropOpt?.height ?: bestRaw?.height ?: 720
            val selFmt = bestRaw?.formatName ?: "RAW"
            val selBpp = when (selFmt) {
                "RAW12" -> 12
                "RAW16" -> 16
                else -> 10
            }

            // Persist capability cache keyed by device build & app version (Page 18)
            if (lastCachedProbeKey != buildKey) {
                lastCachedProbeKey = buildKey
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CAP_CACHE_KEY, buildKey)
                    .putString(KEY_CAP_CACHE_CAM_ID, chosenCamId)
                    .putInt(KEY_CAP_CACHE_W, selW)
                    .putInt(KEY_CAP_CACHE_H, selH)
                    .putString(KEY_CAP_CACHE_FMT, selFmt)
                    .putInt(KEY_CAP_CACHE_BPP, selBpp)
                    .apply()
            }

            val canTrueHdr = isTrueHlg10SupportedForActiveCamera(camCap = camCap, encCap = gate.logVideoEncoder)
            uiState = uiState.copy(
                cameraId = chosenCamId,
                rawFormatName = selFmt,
                width = selW,
                height = selH,
                bitsPerPixel = selBpp,
                sensorCropOptions = cropOptions,
                selectedSensorCropId = activeCropOpt?.id ?: "1x",
                sensorCropFactor = activeCropOpt?.cropFactor ?: 1.0f,
                lensPills = lensPills,
                appleHdrEnabled = uiState.appleHdrEnabled && canTrueHdr
            )
            if (!canTrueHdr) {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_APPLE_HDR, false)
                    .apply()
            }
        }
        refreshTelemetrySnapshot(runDiskBenchmark = false)
        setupTextureAndOpenCamera()
    }

    private fun currentCameraCapability(): CameraDeviceCapability? =
        capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }

    /**
     * True only when the active camera advertises API 33+ DynamicRangeProfiles.HLG10 AND the
     * device has a non-legacy Codec2 HEVC Main10 encoder. Never label SDR-sourced HLG as HDR.
     * TODO(hlg10-stream): Wire real OutputConfiguration.setDynamicRangeProfile(HLG10) once
     * testable on a real HLG10 phone.
     */
    private fun isTrueHlg10SupportedForActiveCamera(
        camCap: CameraDeviceCapability? = currentCameraCapability(),
        encCap: com.erebus.raw.capability.LogEncoderCapability? = capabilityReport?.featureGate?.logVideoEncoder
    ): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            camCap?.supportsHlg10Profile == true &&
            encCap?.trueHdr10SurfaceSupported == true

    private fun selectOesConfigFor(
        mode: CaptureMode = uiState.captureMode,
        fps: Double = uiState.fps,
        camCap: CameraDeviceCapability? = currentCameraCapability()
    ): Pair<HighSpeedVideoConfig, Boolean>? {
        if (uiState.useFakeCamera || camCap == null) return null
        if (mode == CaptureMode.LOG_VIDEO) {
            if (camCap.supportsRawAtFps(fps)) return null
            val hs = camCap.bestHighSpeed1080pConfig() ?: return null
            return hs to true
        }

        if (mode == CaptureMode.NORMAL) {
            val needOes = !camCap.supportsRawAtFps(fps) || !camCap.supportsRawSensor
            if (!needOes) return null
            val roundFps = kotlin.math.round(fps).toInt().coerceIn(24, 60)
            if (uiState.normalVideoResolution == NormalVideoResolution.UHD_4K) {
                return HighSpeedVideoConfig(3840, 2160, minOf(30, roundFps), roundFps) to false
            }
            val hs = if (roundFps > 30) camCap.bestHighSpeed1080pConfig() else null
            return if (hs != null) hs to true else (HighSpeedVideoConfig(1920, 1080, minOf(30, roundFps), roundFps) to false)
        }
        // Quick Share (APPLE): use the hardware ISP stream directly (0 MB/s RAW upload, locked 24/30 fps,
        // hardware edge-directed demosaic, denoise, sharpening & EIS across all Android phones).
        // Query actual SurfaceTexture output sizes so selfie/secondary cameras without 4K gracefully use 1080p.
        if (mode == CaptureMode.APPLE) {
            val roundFps = kotlin.math.round(fps).toInt().coerceIn(24, 30)
            val want4k = uiState.appleVideoResolution == NormalVideoResolution.UHD_4K
            val (tgtW, tgtH) = resolveSupportedOesVideoSize(camCap.parentLogicalCameraId ?: camCap.cameraId, want4k)
            return HighSpeedVideoConfig(tgtW, tgtH, roundFps, roundFps) to false
        }
        return null
    }

    private val oesSizeSupportCache = HashMap<String, Pair<Boolean, Boolean>>()

    private fun resolveSupportedOesVideoSize(cameraId: String, want4k: Boolean): Pair<Int, Int> {
        val (has4k, has1080) = oesSizeSupportCache.getOrPut(cameraId) {
            runCatching {
                val mgr = getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
                val chars = mgr?.getCameraCharacteristics(cameraId)
                val map = chars?.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                val s4k = sizes.any { it.width == 3840 && it.height == 2160 }
                val s1080 = sizes.any { it.width == 1920 && it.height == 1080 }
                s4k to s1080
            }.getOrDefault(false to true)
        }
        return when {
            want4k && has4k -> 3840 to 2160
            has1080 -> 1920 to 1080
            else -> 1280 to 720
        }
    }

    private fun shouldUseHighSpeedOes(mode: CaptureMode = uiState.captureMode, fps: Double = uiState.fps): Boolean =
        selectOesConfigFor(mode, fps) != null

    private fun rawSensorDimensionsForCap(camCap: CameraDeviceCapability?): Triple<Int, Int, String> {
        val cropOpt = uiState.sensorCropOptions.firstOrNull { it.id == uiState.selectedSensorCropId }
            ?: uiState.sensorCropOptions.firstOrNull()
        val bestRaw = camCap?.rawFormatsAndSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val w = cropOpt?.width ?: bestRaw?.width ?: uiState.width
        val h = cropOpt?.height ?: bestRaw?.height ?: uiState.height
        val fmt = bestRaw?.formatName ?: "RAW10"
        return Triple(w, h, fmt)
    }

    private fun setupTextureAndOpenCamera() {
        camOpenRequestedMs = android.os.SystemClock.elapsedRealtime()
        ensureGlSurfaceView()
        if (uiState.useFakeCamera) {
            openFakeCamera()
        } else {
            val camCap = currentCameraCapability()
            val oesSel = selectOesConfigFor(uiState.captureMode, uiState.fps, camCap)
            if (oesSel != null && camCap != null) {
                openHighSpeedLogCamera(oesSel.first, camCap, useConstrainedHighSpeed = oesSel.second)
                return
            }
            if (camCap != null) {
                val (rw, rh, rfmt) = rawSensorDimensionsForCap(camCap)
                if (uiState.width != rw || uiState.height != rh || uiState.rawFormatName.startsWith("HS ")) {
                    uiState = uiState.copy(width = rw, height = rh, rawFormatName = rfmt)
                }
            }
            openHardwareCamera()
        }
    }

    private fun ensureHardwareCameraController(): HardwareRawCameraController {
        hardwareCameraController?.let { return it }
        return HardwareRawCameraController(
            context = this,
            onPipelinePrepared = { nativeCam, _ ->
                postToMainIfAlive {
                    nativeCamera = nativeCam
                    glRenderer?.setNativeCamera(nativeCam)
                    syncCinemaSnapshotToNative(uiState)
                    glSurfaceView?.requestRender()
                }
            },
            onFirstFrameReady = { target, _ ->
                postToMainIfAlive {
                    com.erebus.raw.logging.StartupTrace.mark("camera.firstFrameReady")
                    ErebusLogger.i(TAG, "Camera first frame ${android.os.SystemClock.elapsedRealtime() - camOpenRequestedMs} ms after open/switch request (camera ${target.cameraId})")
                    uiState = uiState.copy(
                        cameraId = target.cameraId,
                        useFakeCamera = false,
                        cameraStarting = false,
                        cameraFailedMessage = null
                    )
                    glSurfaceView?.requestRender()
                    renderState()
                }
            },
            onSwitchStarted = { _ ->
                postToMainIfAlive {
                    if (uiState.cameraFailedMessage != null) {
                        uiState = uiState.copy(cameraFailedMessage = null)
                    }
                    captureAndHoldBlurredPreview()
                    renderState()
                }
            },
            onFatalCameraError = { reason ->
                postToMainIfAlive {
                    if (uiState.isRecording) stopRecordingSession("Camera error: $reason")
                    dismissBlurredHoldOverlay()
                    uiState = uiState.copy(
                        cameraStarting = false,
                        cameraFailedMessage = "$reason Tap Retry or Export logs."
                    )
                    renderState()
                }
            },
            onExposureUpdate = { iso, exposureNs, focusDiopters ->
                latestMeteredIso = iso
                latestMeteredExpNs = exposureNs
                if (focusDiopters >= 0f) latestMeteredFocusD = focusDiopters
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastExposureUiUpdateMs >= 100L) {
                    lastExposureUiUpdateMs = now
                    postToMainIfAlive {
                        val needExp = uiState.autoExposure && (uiState.eiIso != iso || uiState.exposureNs != exposureNs)
                        val needFocus = uiState.autoFocus && focusDiopters >= 0f && kotlin.math.abs(uiState.focusDistanceDiopters - focusDiopters) > 0.05f
                        if (needExp || needFocus) {
                            uiState = uiState.copy(
                                eiIso = if (uiState.autoExposure) iso else uiState.eiIso,
                                exposureNs = if (uiState.autoExposure) exposureNs else uiState.exposureNs,
                                focusDistanceDiopters = if (uiState.autoFocus && focusDiopters >= 0f) focusDiopters else uiState.focusDistanceDiopters
                            )
                            val eiStr = uiState.homeTileDisplayValue(ParameterTile.EI)
                            if (eiStr != lastShownEiText) {
                                lastShownEiText = eiStr
                                TextFitHelper.fitWhenLaidOut(tileEiValue, eiStr, 13f, 11f, maxLines = 2)
                            }
                            val shStr = uiState.homeTileDisplayValue(ParameterTile.SHUTTER)
                            if (shStr != lastShownShutterText) {
                                lastShownShutterText = shStr
                                TextFitHelper.fitWhenLaidOut(tileShutterValue, shStr, 13f, 11f, maxLines = 2)
                            }
                            if (needFocus) {
                                val focStr = uiState.homeTileDisplayValue(ParameterTile.FOCUS)
                                if (focStr != lastShownFocusText) {
                                    lastShownFocusText = focStr
                                    TextFitHelper.fitWhenLaidOut(tileFocusValue, focStr, 13f, 11f, maxLines = 2)
                                }
                            }
                        }
                    }
                }
            },
            onNativeFrameAvailable = {
                glSurfaceView?.requestRender()
            },
            onFaceUpdate = { valid, cx, cy, rx, ry ->
                val targetGain = if (valid) 1.35f else 1.0f
                val alpha = 0.08f
                appleFaceGainEma = (appleFaceGainEma + alpha * (targetGain - appleFaceGainEma)).coerceIn(1.0f, 1.35f)
                appleFaceValid = valid || appleFaceGainEma > 1.01f
                if (valid) {
                    appleFaceRect[0] = cx
                    appleFaceRect[1] = cy
                    appleFaceRect[2] = rx
                    appleFaceRect[3] = ry
                }
                if (uiState.captureMode == CaptureMode.APPLE) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val gainChanged = kotlin.math.abs(appleFaceGainEma - lastPushedFaceGain) > 0.01f
                    val moved = valid && (
                        kotlin.math.abs(cx - lastPushedFaceRect[0]) > 0.015f ||
                        kotlin.math.abs(cy - lastPushedFaceRect[1]) > 0.015f ||
                        kotlin.math.abs(rx - lastPushedFaceRect[2]) > 0.015f ||
                        kotlin.math.abs(ry - lastPushedFaceRect[3]) > 0.015f
                    )
                    val validChanged = appleFaceValid != lastPushedFaceValid
                    if ((now - lastFacePushMs >= 100L) && (gainChanged || moved || validChanged)) {
                        lastFacePushMs = now
                        lastPushedFaceGain = appleFaceGainEma
                        lastPushedFaceValid = appleFaceValid
                        lastPushedFaceRect[0] = appleFaceRect[0]
                        lastPushedFaceRect[1] = appleFaceRect[1]
                        lastPushedFaceRect[2] = appleFaceRect[2]
                        lastPushedFaceRect[3] = appleFaceRect[3]
                        postToMainIfAlive {
                            if (uiState.captureMode == CaptureMode.APPLE) {
                                pushGlMonitoringState()
                            }
                        }
                    }
                }
            }
        ).also {
            hardwareCameraController = it
            capabilityReport?.let { rep -> it.updateCachedCapabilities(rep.cameras, RING_BUFFER_BYTES) }
        }
    }

    private fun openHighSpeedLogCamera(
        hsCfg: HighSpeedVideoConfig,
        camCap: CameraDeviceCapability,
        useConstrainedHighSpeed: Boolean = true
    ) {
        val controller = ensureHardwareCameraController()
        val probeGen = cameraProbeGeneration.incrementAndGet()
        val prevHs = highSpeedSession
        highSpeedSession = null
        val renderer = glRenderer ?: run {
            showBanner("GL renderer unavailable for High-Speed 60p")
            return
        }
        val enc10 = capabilityReport?.featureGate?.logVideoEncoder?.hevc10BitSupported == true
        val hsFmt = if (uiState.captureMode == CaptureMode.NORMAL) "STD 8-bit" else if (enc10) "HS 10-bit" else "HS 8-bit"
        uiState = uiState.copy(
            width = hsCfg.width,
            height = hsCfg.height,
            rawFormatName = hsFmt,
            cameraStarting = true,
            cameraFailedMessage = null
        )
        pushGlMonitoringState()
        renderState()

        val startNewHighSpeed = {
            if (probeGen == cameraProbeGeneration.get() && !isActivityStoppedOrDead()) {
                renderer.disableExternalOesSource(glSurfaceView)
                controller.stopCameraAsync(keepReusableReader = true) {
                    postToMainIfAlive {
                        if (probeGen != cameraProbeGeneration.get() || isActivityStoppedOrDead()) return@postToMainIfAlive
                        renderer.enableExternalOesSource(
                            width = hsCfg.width,
                            height = hsCfg.height,
                            sensorOrientDeg = camCap.sensorOrientationDeg,
                            hwFps = hsCfg.fpsMax.toDouble(),
                            targetFps = uiState.fps,
                            glView = glSurfaceView
                        ) { st ->
                            if (probeGen != cameraProbeGeneration.get() || isActivityStoppedOrDead()) {
                                return@enableExternalOesSource
                            }
                            val openCamId = camCap.parentLogicalCameraId ?: camCap.cameraId
                            val physicalChildId = if (camCap.parentLogicalCameraId != null) camCap.cameraId else null
                            val session = HighSpeedLogCameraSession(
                                context = this,
                                cameraId = openCamId,
                                config = hsCfg,
                                sharedHandler = controller.cameraHandler,
                                useConstrainedHighSpeed = useConstrainedHighSpeed,
                                aeTargetFpsRanges = camCap.aeTargetFpsRanges,
                                useUncookedIsp = uiState.captureMode == CaptureMode.APPLE,
                                physicalCameraId = physicalChildId,
                                onReady = {
                                    postToMainIfAlive {
                                        if (probeGen != cameraProbeGeneration.get()) return@postToMainIfAlive
                                        uiState = uiState.copy(cameraStarting = false, cameraFailedMessage = null)
                                        dismissBlurredHoldOverlay()
                                        renderState()
                                    }
                                },
                                onFailed = { reason ->
                                    ErebusLogger.w(TAG, "HighSpeedLogCameraSession failed (open=$openCamId phys=$physicalChildId): $reason")
                                    postToMainIfAlive {
                                        if (uiState.isRecording) stopRecordingSession("Camera error: $reason")
                                        if (probeGen != cameraProbeGeneration.get()) return@postToMainIfAlive
                                        val fallbackMainId = capabilityReport?.featureGate?.selectedCameraId
                                        when {
                                            hsCfg.fpsMax > 30 -> {
                                                showBanner("High-Speed ${hsCfg.fpsMax}p failed ($reason); falling back to 30p")
                                                uiState = applyFps(30.0, syncSession = false)
                                                setupTextureAndOpenCamera()
                                            }
                                            !fallbackMainId.isNullOrBlank() && camCap.cameraId != fallbackMainId -> {
                                                showBanner("Lens unavailable on this device ($reason); returning to Main")
                                                switchToCameraSensor(fallbackMainId)
                                            }
                                            else -> {
                                                uiState = uiState.copy(cameraStarting = false, cameraFailedMessage = reason)
                                                showBanner("Camera failed ($reason)")
                                                renderState()
                                            }
                                        }
                                    }
                                }
                            )
                            highSpeedSession = session
                            updateHighSpeedSessionSettings(uiState)
                            session.start(st)
                        }
                    }
                }
            }
        }

        if (prevHs != null) {
            prevHs.close {
                postToMainIfAlive {
                    if (probeGen == cameraProbeGeneration.get() && !isActivityStoppedOrDead()) {
                        startNewHighSpeed()
                    }
                }
            }
        } else {
            startNewHighSpeed()
        }
    }

    private fun ensureGlSurfaceView() {
        if (glSurfaceView != null) return
        com.erebus.raw.logging.StartupTrace.mark("gl.ensureGlSurfaceView")
        val renderer = ErebusRawGlRenderer { rgba, w, h ->
            cinemaOverlayView.submitGpuScopeFrame(rgba, w, h)
        }.apply {
            onFirstFrameListener = {
                postToMainIfAlive {
                    if (uiState.cameraStarting) {
                        uiState = uiState.copy(cameraStarting = false, cameraFailedMessage = null)
                    }
                    dismissBlurredHoldOverlay()
                    firstStartLoadingGroup.visibility = View.GONE
                    renderState()
                    if (!lookCatalogWarmStarted && uiState.captureMode != CaptureMode.APPLE) {
                        lookCatalogWarmStarted = true
                        initLookCatalogAndWarmThumbnailsAsync()
                    }
                }
            }
        }
        val glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(ErebusRecordableEglConfigChooser())
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        glRenderer = renderer
        glSurfaceView = glView
        viewfinderSurfaceHost.removeAllViews()
        viewfinderSurfaceHost.addView(
            glView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        loadBundledAssetLut("luts/Erebus_Cinema_Rec709.cube")
    }

    private fun isReducedMotionEnabled(): Boolean = runCatching {
        AndroidSettings.Global.getFloat(contentResolver, AndroidSettings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private fun animDurationMs(targetMs: Long): Long = if (isReducedMotionEnabled()) 0L else targetMs

    private fun captureAndHoldBlurredPreview() {
        val glView = glSurfaceView ?: return
        val w = glView.width
        val h = glView.height
        if (w < 8 || h < 8 || !glView.holder.surface.isValid) return
        val scaleW = 160
        val scaleH = ((160f * h.toFloat()) / w.toFloat()).roundToInt().coerceIn(80, 480)
        val bmp = runCatching { Bitmap.createBitmap(scaleW, scaleH, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        runCatching {
            PixelCopy.request(glView, bmp, { result ->
                if (result == PixelCopy.SUCCESS && !isActivityStoppedOrDead()) {
                    blurredHoldImageView.setImageBitmap(bmp)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        blurredHoldImageView.setRenderEffect(
                            RenderEffect.createBlurEffect(28f, 28f, Shader.TileMode.CLAMP)
                        )
                    }
                    blurredHoldImageView.alpha = 1f
                    blurredHoldImageView.visibility = View.VISIBLE
                }
            }, mainHandler)
        }
    }

    private fun dismissBlurredHoldOverlay() {
        if (blurredHoldImageView.visibility != View.VISIBLE) return
        val dur = animDurationMs(100L)
        if (dur <= 0L) {
            blurredHoldImageView.visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) blurredHoldImageView.setRenderEffect(null)
            return
        }
        blurredHoldImageView.animate()
            .alpha(0f)
            .setDuration(dur)
            .setInterpolator(erebusInterpolator)
            .withEndAction {
                blurredHoldImageView.visibility = View.GONE
                blurredHoldImageView.alpha = 1f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) blurredHoldImageView.setRenderEffect(null)
            }
            .start()
    }

    private fun loadBundledAssetLut(assetPath: String) {
        runInBackground {
            val parsed = bundledLutCache[assetPath] ?: runCatching {
                assets.open(assetPath).use { CubeLutParser.parse(it) }
            }.getOrNull()?.also { bundledLutCache[assetPath] = it } ?: return@runInBackground
            val list = if (importedLutCards.isEmpty()) {
                LookThumbnailGenerator.listPersistedAndBundledLuts(this)
            } else importedLutCards
            val matchedEntry = list.firstOrNull { it.lut.title.equals(parsed.title, ignoreCase = true) }
            postToMainIfAlive {
                if (importedLutCards.isEmpty()) {
                    importedLutCards = list
                }
                if (customLut == null || uiState.lutName == parsed.title || uiState.lutName == "OFF") {
                    customLut = matchedEntry?.lut ?: parsed
                    activeImportedLutId = matchedEntry?.id ?: activeImportedLutId
                    if (uiState.captureMode != CaptureMode.RAW_PHOTO || !uiState.photoFilterEnabled) {
                        uploadedRendererLutTag = "custom:${customLut?.title ?: ""}:${activeImportedLutId ?: ""}"
                        glRenderer?.setCubeLut(customLut)
                    }
                    if (!uiState.lutEnabled) {
                        uiState = uiState.copy(lutName = parsed.title)
                    }
                    renderState()
                }
            }
        }
    }

    private fun openHardwareCamera(forceReopen: Boolean = false) {
        com.erebus.raw.logging.StartupTrace.mark("camera.openHardwareCamera")
        val report = capabilityReport
        if (report == null) {
            return
        }
        val camCap = report.cameras.firstOrNull { it.cameraId == uiState.cameraId && it.supportsRawSensor && !it.hiddenFromLensRow }
            ?: report.cameras.firstOrNull { it.supportsRawSensor && !it.hiddenFromLensRow }
            ?: report.cameras.firstOrNull { it.supportsRawSensor }

        if (camCap == null) {
            ErebusLogger.w(TAG, "No hardware RAW sensor detected; enabling FakeCameraSource fallback")
            if (BuildConfig.DEBUG) {
                showBanner("No RAW sensor found — running simulated test chart")
                uiState = uiState.copy(useFakeCamera = true, cameraFailedMessage = null)
                openFakeCamera()
            } else {
                uiState = uiState.copy(
                    cameraStarting = false,
                    cameraFailedMessage = "No RAW camera sensor is available on this phone."
                )
                dismissBlurredHoldOverlay()
                renderState()
            }
            return
        }

        val controller = ensureHardwareCameraController()
        controller.updateCachedCapabilities(report.cameras, RING_BUFFER_BYTES)

        val pill = uiState.lensPills.firstOrNull { it.cameraId == camCap.cameraId }
        val roleLabel = pill?.roleName ?: if (camCap.lensFacing == "FRONT") "Front" else "Main"
        val controls = buildCameraControlParams(uiState)

        val prevHs = highSpeedSession
        if (prevHs != null) {
            highSpeedSession = null
            val snapGen = cameraProbeGeneration.incrementAndGet()
            prevHs.close {
                postToMainIfAlive {
                    if (snapGen == cameraProbeGeneration.get() && !isActivityStoppedOrDead()) {
                        glRenderer?.disableExternalOesSource(glSurfaceView)
                        controller.requestLens(
                            camCap = camCap,
                            roleLabel = roleLabel,
                            bitsPerPixel = uiState.bitsPerPixel,
                            requestedWidth = uiState.width,
                            requestedHeight = uiState.height,
                            controls = controls,
                            forceReopen = true
                        )
                    }
                }
            }
            return
        }
        glRenderer?.disableExternalOesSource(glSurfaceView)

        controller.requestLens(
            camCap = camCap,
            roleLabel = roleLabel,
            bitsPerPixel = uiState.bitsPerPixel,
            requestedWidth = uiState.width,
            requestedHeight = uiState.height,
            controls = controls,
            forceReopen = forceReopen
        )
    }

    private fun openFakeCamera() {
        teardownCamera()
        try {
            val cam = NativeCamera(this)
            nativeCamera = cam
            cam.setRawFrameAvailableListener { glSurfaceView?.requestRender() }
            glRenderer?.setNativeCamera(cam)
            cam.startFakeCapture(uiState.width, uiState.height, uiState.fps, 0, RING_BUFFER_BYTES)
            glSurfaceView?.requestRender()
            syncCinemaSnapshotToNative(uiState)
            syncOrientationToCamera()
            uiState = uiState.copy(cameraFailedMessage = null)
            ErebusLogger.i(TAG, "Started FakeCameraSource ${uiState.width}x${uiState.height} @ ${uiState.fps}p (GPU RAW preview)")
            renderState()
        } catch (t: Throwable) {
            ErebusLogger.e(TAG, "Failed starting FakeCameraSource", t)
            uiState = uiState.copy(
                cameraStarting = false,
                cameraFailedMessage = "Simulated sensor error: ${t.message}"
            )
            dismissBlurredHoldOverlay()
            renderState()
        }
    }

    private fun teardownCamera() {
        cameraProbeGeneration.incrementAndGet()
        runCatching { highSpeedSession?.close() }
        highSpeedSession = null
        glRenderer?.disableExternalOesSource(glSurfaceView)
        glRenderer?.setNativeCamera(null)
        hardwareCameraController?.stopCameraAsync(keepReusableReader = !isFinishing)
        runCatching {
            val activeFromController = hardwareCameraController?.getActiveNativeCamera()
            if (nativeCamera != null && nativeCamera !== activeFromController) {
                nativeCamera?.setRawFrameAvailableListener(null)
                nativeCamera?.stopCapture()
                nativeCamera?.close()
            }
        }.onFailure {
            ErebusLogger.w(TAG, "Error stopping camera: ${it.message}")
        }
        nativeCamera = null
        runCatching { dummyPreviewSurface?.release() }
        dummyPreviewSurface = null
        runCatching { dummySurfaceTexture?.release() }
        dummySurfaceTexture = null
    }

    private fun closeActiveSheetOrStrip() {
        uiState = uiState.copy(
            homeSheetKind = HomeSheetKind.NONE,
            activeTile = null,
            activeFormatChip = null,
            menuOpen = false
        )
        renderState()
    }

    private fun toggleFormatChip(chip: FormatChipKind) {
        soundFx.playTick()
        val next = if (uiState.activeFormatChip == chip) null else chip
        uiState = uiState.copy(
            activeFormatChip = next,
            homeSheetKind = HomeSheetKind.NONE,
            activeTile = null,
            menuOpen = false
        )
        renderState()
        if (next != null) {
            populateFormatStrip(next)
        }
    }

    private fun handleFlipCameraClick() {
        if (uiState.isRecording) return
        val report = capabilityReport
        if (uiState.useFakeCamera || report == null) {
            showBanner("Camera flip unavailable in simulated chart mode")
            return
        }
        val currentFacing = report.cameras.firstOrNull { it.cameraId == uiState.cameraId }?.lensFacing ?: "BACK"
        val wantFront = currentFacing != "FRONT"
        val candidates = report.cameras.filter {
            !it.hiddenFromLensRow && (if (wantFront) it.lensFacing == "FRONT" else it.lensFacing == "BACK") && it.parentLogicalCameraId == null
        }
        val target = candidates.firstOrNull { it.supportsRawSensor } ?: candidates.firstOrNull()
        if (target == null) {
            showBanner(if (wantFront) "No front camera detected" else "No rear camera detected")
            return
        }
        val pill = uiState.lensPills.firstOrNull { it.cameraId == target.cameraId }
        val roleName = pill?.roleName ?: if (wantFront) "Front" else "Main"
        if ((uiState.captureMode == CaptureMode.RAW_PHOTO || uiState.captureMode == CaptureMode.RAW_VIDEO) && !target.supportsRawSensor) {
            showWarningToastCard("$roleName has no RAW stream on this phone.")
            return
        }
        soundFx.playTick(flipCameraBtn)
        switchToCameraSensor(target.cameraId, badgeText = pill?.detailBadge ?: roleName)
    }

    private fun switchToCameraSensor(targetCamId: String, badgeText: String? = null) {
        if (uiState.isRecording) {
            showBanner("Stop recording first")
            return
        }
        if (uiState.useFakeCamera) return
        camOpenRequestedMs = android.os.SystemClock.elapsedRealtime()
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == targetCamId }
        if (camCap == null) {
            showBanner("Selected lens unavailable")
            return
        }
        val pill = uiState.lensPills.firstOrNull { it.cameraId == targetCamId }
        val friendlyName = pill?.selectedLabel ?: if (camCap.lensFacing == "FRONT") "Front 1x" else "Main 1x"
        val isIspMode = uiState.captureMode == CaptureMode.APPLE || uiState.captureMode == CaptureMode.NORMAL
        if (!camCap.supportsRawSensor && !isIspMode) {
            showWarningToastCard("$friendlyName has no RAW stream on this phone. Use Main 1x and crop.")
            return
        }
        captureAndHoldBlurredPreview()
        val bestRaw = camCap.rawFormatsAndSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val cropOptions = SensorCropDiscovery.discoverOptions(camCap.rawFormatsAndSizes)
        val activeCropOpt = cropOptions.firstOrNull()
        uiState = uiState.copy(
            cameraId = targetCamId,
            rawFormatName = bestRaw?.formatName ?: "RAW",
            width = activeCropOpt?.width ?: bestRaw?.width ?: uiState.width,
            height = activeCropOpt?.height ?: bestRaw?.height ?: uiState.height,
            bitsPerPixel = when (bestRaw?.formatName) {
                "RAW12" -> 12
                "RAW_SENSOR", "RAW16" -> 16
                else -> 10
            },
            sensorCropOptions = cropOptions,
            selectedSensorCropId = activeCropOpt?.id ?: "1x",
            sensorCropFactor = activeCropOpt?.cropFactor ?: 1.0f,
            cameraStarting = true
        )
        if (!badgeText.isNullOrBlank()) {
            showLensDetailBadge(badgeText)
        }
        renderState()
        setupTextureAndOpenCamera()
    }

    private fun showLensDetailBadge(text: String) {
        lensDetailBadgeText.text = text
        lensDetailBadgeText.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideLensBadgeRunnable)
        mainHandler.postDelayed(hideLensBadgeRunnable, 2000L)
    }

    private fun showWarningToastCard(message: String) {
        warningCardTransient = true
        simulatedCameraBanner.text = message
        warningCardContainer.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideWarningCardRunnable)
        mainHandler.postDelayed(hideWarningCardRunnable, 3500L)
    }

    private fun onTileClicked(tile: ParameterTile) {
        soundFx.playTick(tileViews[tile])
        val nextKind = when (tile) {
            ParameterTile.MONITOR -> HomeSheetKind.MONITOR
            ParameterTile.LUT -> HomeSheetKind.LOOK_STRIP
            else -> HomeSheetKind.DIAL
        }
        val alreadyOpen = uiState.homeSheetKind == nextKind &&
            (nextKind != HomeSheetKind.DIAL || uiState.activeTile == tile)
        if (alreadyOpen) {
            uiState = uiState.copy(homeSheetKind = HomeSheetKind.NONE, activeTile = null)
            renderState()
            return
        }

        uiState = uiState.copy(
            homeSheetKind = nextKind,
            activeTile = tile,
            activeFormatChip = null,
            menuOpen = false
        )
        renderState()
        when (nextKind) {
            HomeSheetKind.DIAL -> populateDialSheet(tile)
            HomeSheetKind.LOOK_STRIP -> {
                ensureLookOrFilterStripBuilt()
                warmLookThumbnailsAsync(forceRefreshImages = lookBitmapsPhotoId != activeRefPhoto)
                renderLookStrip()
            }
            else -> {}
        }
    }

    private fun onTileLongPressed(tile: ParameterTile) {
        if (tile == ParameterTile.FPS) {
            selectCinemaFps(24.0)
            persistMonitoringPrefs()
            return
        }
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val minExp = camCap?.exposureTimeMinNs ?: 1_000L
        val maxExp = camCap?.exposureTimeMaxNs ?: 1_000_000_000L
        val defaultVidExpNs = ExposureMath.shutterAngleToExposureNs(180.0, uiState.fps, minExp, maxExp)
        uiState = when (tile) {
            ParameterTile.SHUTTER, ParameterTile.EI -> {
                val next = uiState.withControlReset(tile, defaultExpNs = defaultVidExpNs)
                runCatching {
                    if (next.autoExposure) {
                        nativeCamera?.setAutoExposure()
                    } else {
                        nativeCamera?.setManualExposureValues(next.eiIso, next.exposureNs)
                    }
                    nativeCamera?.activateCameraSettings()
                }
                next
            }
            ParameterTile.WB, ParameterTile.TINT -> {
                dialEditWbTintMode = false
                applyWhiteBalance(auto = true, kelvin = 5600, tint = 0f, kelvinEdited = false)
            }
            ParameterTile.FOCUS -> applyFocus(auto = true, diopters = 0f)
            ParameterTile.LUT -> uiState.withControlReset(tile).also {
                if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
                    postToMainIfAlive { showBanner("RAW Photo filter: OFF") }
                }
            }
            ParameterTile.MONITOR, ParameterTile.FPS -> uiState.withControlReset(tile)
        }
        syncCinemaSnapshotToNative(uiState)
        persistMonitoringPrefs()
        renderState()
        when (uiState.homeSheetKind) {
            HomeSheetKind.DIAL -> uiState.activeTile?.let { populateDialSheet(it) }
            HomeSheetKind.LOOK_STRIP -> renderLookStrip()
            else -> {}
        }
    }

    private fun populateFormatStrip(kind: FormatChipKind) {
        formatStripOptionsRow.removeAllViews()
        formatStripSizeRow.removeAllViews()
        formatStripFramesRow.removeAllViews()
        formatStripSubContainer.visibility = View.GONE
        formatStripSizeScroll.visibility = View.GONE

        val addPillTo = { row: LinearLayout, label: String, selected: Boolean, onClick: () -> Unit ->
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                TextFitHelper.enforceNoMidWordCut(this)
                setPadding(28, 12, 28, 12)
                minHeight = (38f * resources.displayMetrics.density).toInt()
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setBackgroundResource(if (selected) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill)
                setTextColor(if (selected) Color.BLACK else ContextCompat.getColor(context, R.color.erebus_text_primary))
                setOnClickListener {
                    soundFx.playTick(it)
                    onClick()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8f * resources.displayMetrics.density).toInt() }
            row.addView(tv, lp)
        }
        val addStripPill = { label: String, selected: Boolean, onClick: () -> Unit ->
            addPillTo(formatStripOptionsRow, label, selected, onClick)
        }

        when (kind) {
            FormatChipKind.RESOLUTION -> {
                if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
                    val baseMp = ((uiState.width.toLong() * uiState.height.toLong()) / 1_000_000.0).roundToInt().coerceAtLeast(1)
                    val srMp = baseMp * uiState.photoMergeScale.coerceIn(2, uiState.maxPhotoSuperResScale) *
                        uiState.photoMergeScale.coerceIn(2, uiState.maxPhotoSuperResScale)
                    addStripPill("$baseMp MP", uiState.photoResolutionMode == PhotoResolutionMode.SINGLE_12MP) {
                        uiState = uiState.copy(photoResolutionMode = PhotoResolutionMode.SINGLE_12MP)
                        persistMonitoringPrefs()
                        renderState()
                        populateFormatStrip(FormatChipKind.RESOLUTION)
                    }
                    addStripPill("$baseMp MP+", uiState.photoResolutionMode == PhotoResolutionMode.MERGE_12MP_PLUS) {
                        maybeRequestNotificationPermissionOnce()
                        uiState = uiState.copy(photoResolutionMode = PhotoResolutionMode.MERGE_12MP_PLUS)
                        persistMonitoringPrefs()
                        renderState()
                        populateFormatStrip(FormatChipKind.RESOLUTION)
                    }
                    // 48 MP+ hidden from UI for now (keep implementation intact)
                    if (false) {
                        addStripPill("$srMp MP+", uiState.photoResolutionMode == PhotoResolutionMode.SUPER_RES_48MP_PLUS) {
                            maybeRequestNotificationPermissionOnce()
                            uiState = uiState.copy(photoResolutionMode = PhotoResolutionMode.SUPER_RES_48MP_PLUS)
                            persistMonitoringPrefs()
                            renderState()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }

                    if (uiState.photoResolutionMode == PhotoResolutionMode.SINGLE_12MP) {
                        addStripPill("Burst ${uiState.photoBurstCount}x", uiState.photoBurstCount > 1) {
                            cyclePhotoBurstCount()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                        addStripPill(if (uiState.photoTimerSec > 0) "Timer 2s" else "Timer Off", uiState.photoTimerSec > 0) {
                            togglePhotoTimer()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                        formatStripSubContainer.visibility = View.VISIBLE
                        formatStripSizeScroll.visibility = View.GONE
                        PhotoOutputFormat.entries.forEach { outFmt ->
                            addPillTo(formatStripFramesRow, outFmt.label, uiState.photoOutputFormat == outFmt) {
                                uiState = uiState.copy(photoOutputFormat = outFmt)
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                        }
                        if (uiState.photoOutputFormat.savesJpeg) {
                            val jpegLookEntries = AppleLookPreset.entries.filter { p ->
                                p.lutAsset == null || hasAsset(p.lutAsset)
                            }
                            jpegLookEntries.forEach { preset ->
                                addPillTo(formatStripFramesRow, preset.label, uiState.photoJpegLookId == preset.id) {
                                    uiState = uiState.copy(photoJpegLookId = preset.id)
                                    persistMonitoringPrefs()
                                    renderState()
                                    populateFormatStrip(FormatChipKind.RESOLUTION)
                                }
                            }
                        }
                        formatStripCaptionText.text = if (uiState.photoOutputFormat.savesJpeg) {
                            val lookLbl = AppleLookPreset.fromId(uiState.photoJpegLookId).label
                            "${uiState.formatSensorResolutionText()} · ${uiState.photoOutputFormat.label} · JPEG look: $lookLbl"
                        } else {
                            "${uiState.formatSensorResolutionText()} · ${uiState.photoOutputFormat.label}"
                        }
                    } else {
                        formatStripSubContainer.visibility = View.VISIBLE
                        formatStripSizeScroll.visibility = View.VISIBLE
                        if (uiState.photoResolutionMode == PhotoResolutionMode.SUPER_RES_48MP_PLUS) {
                            addPillTo(formatStripSizeRow, "2x (${baseMp * 4} MP)", uiState.photoMergeScale == 2) {
                                uiState = uiState.copy(photoMergeScale = 2)
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                            if (uiState.maxPhotoSuperResScale >= 3) {
                                addPillTo(formatStripSizeRow, "3x (${baseMp * 9} MP)", uiState.photoMergeScale == 3) {
                                    uiState = uiState.copy(photoMergeScale = 3)
                                    persistMonitoringPrefs()
                                    renderState()
                                    populateFormatStrip(FormatChipKind.RESOLUTION)
                                }
                            }
                        }
                        addPillTo(
                            formatStripSizeRow,
                            if (uiState.photoHdrBracketEnabled) "HDR Bracket ON" else "HDR Off",
                            uiState.photoHdrBracketEnabled
                        ) {
                            uiState = uiState.copy(photoHdrBracketEnabled = !uiState.photoHdrBracketEnabled)
                            persistMonitoringPrefs()
                            renderState()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                        addPillTo(
                            formatStripSizeRow,
                            if (uiState.photoTimerSec > 0) "Timer ${uiState.photoTimerSec}s" else "Timer Off",
                            uiState.photoTimerSec > 0
                        ) {
                            togglePhotoTimer()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                        PhotoOutputFormat.entries.forEach { outFmt ->
                            addPillTo(formatStripSizeRow, outFmt.label, uiState.photoOutputFormat == outFmt) {
                                uiState = uiState.copy(photoOutputFormat = outFmt)
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                        }
                        PhotoMergeFrames.entries.forEach { fm ->
                            val lbl = if (fm.fixedCount > 0) "${fm.label} (${fm.fixedCount})" else fm.label
                            addPillTo(formatStripFramesRow, lbl, uiState.photoMergeFrames == fm) {
                                uiState = uiState.copy(photoMergeFrames = fm)
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                        }
                        formatStripCaptionText.text = PhotoSuperResMath.holdReadoutLine(
                            uiState.photoResolutionMode,
                            uiState.photoMergeFrames,
                            uiState.exposureNs,
                            uiState.liveGyroRmsDegPerSec
                        )
                    }
                    syncBurstGyroSensorRegistration()
                    return
                }

                if (uiState.captureMode == CaptureMode.LOG_VIDEO) {
                    val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
                    LogVideoResolution.entries.forEach { resOpt ->
                        val sel = uiState.logVideoResolution == resOpt
                        addStripPill(resOpt.label, sel) {
                            uiState = uiState.copy(logVideoResolution = resOpt)
                            revalidateFpsForCurrentConfig()
                            persistMonitoringPrefs()
                            renderState()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }
                    listOf(10, 8).forEach { bd ->
                        val supported = encCap.isCodecSupported(uiState.logVideoCodec.id, bd)
                        if (supported) {
                            addPillTo(formatStripSizeRow, "$bd-bit", uiState.logVideoBitDepth == bd) {
                                val nextCodec = if (bd == 8 && uiState.logVideoCodec == LogVideoCodec.HEVC_MAIN10) {
                                    LogVideoCodec.HEVC_8
                                } else if (bd == 10 && uiState.logVideoCodec == LogVideoCodec.HEVC_8) {
                                    LogVideoCodec.HEVC_MAIN10
                                } else {
                                    uiState.logVideoCodec
                                }
                                uiState = uiState.copy(logVideoBitDepth = bd, logVideoCodec = nextCodec)
                                revalidateFpsForCurrentConfig()
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                        }
                    }
                    LogVideoCodec.entries.forEach { codecOpt ->
                        val sup10 = encCap.isCodecSupported(codecOpt.id, 10)
                        val sup8 = encCap.isCodecSupported(codecOpt.id, 8)
                        if (sup10 || sup8) {
                            addPillTo(formatStripFramesRow, codecOpt.label, uiState.logVideoCodec == codecOpt) {
                                val nextBd = if (codecOpt.bitDepth >= 10 && sup10) 10 else 8
                                uiState = uiState.copy(logVideoCodec = codecOpt, logVideoBitDepth = nextBd)
                                revalidateFpsForCurrentConfig()
                                persistMonitoringPrefs()
                                renderState()
                                populateFormatStrip(FormatChipKind.RESOLUTION)
                            }
                        }
                    }
                    formatStripSubContainer.visibility = View.VISIBLE
                    formatStripSizeScroll.visibility = View.VISIBLE
                    val aspectStr = uiState.logVideoResolution.let {
                        if (it == LogVideoResolution.FULL_SENSOR) "Full sensor (no crop)" else it.label
                    }
                    val profileModeStr = if (uiState.previewCurve == PreviewCurve.REC709) {
                        "Standard Rec.709 MP4"
                    } else {
                        uiState.previewCurve.label
                    }
                    formatStripCaptionText.text = "$aspectStr · $profileModeStr · ${uiState.logVideoCodec.label} ${uiState.logVideoBitDepth}-bit"
                    return
                }

                if (uiState.captureMode == CaptureMode.NORMAL) {
                    NormalVideoResolution.entries.forEach { resOpt ->
                        val sel = uiState.normalVideoResolution == resOpt
                        addStripPill(resOpt.label, sel) {
                            val wasOes = highSpeedSession != null
                            uiState = uiState.copy(normalVideoResolution = resOpt)
                            revalidateFpsForCurrentConfig()
                            persistMonitoringPrefs()
                            val needOes = shouldUseHighSpeedOes(uiState.captureMode, uiState.fps)
                            if (wasOes != needOes || needOes) {
                                captureAndHoldBlurredPreview()
                                renderState()
                                setupTextureAndOpenCamera()
                            } else {
                                renderState()
                            }
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }
                    val filterLabel = when {
                        uiState.normalFilterEnabled -> PhotoFilterCatalog.findById(uiState.selectedNormalFilterId).shortName
                        uiState.lutEnabled && uiState.lutName != "OFF" -> uiState.lutName
                        else -> "Standard"
                    }
                    formatStripCaptionText.text = "${uiState.normalVideoResolution.label} · H.264 8-bit · $filterLabel"
                    return
                }

                if (uiState.captureMode == CaptureMode.APPLE) {
                    val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
                    NormalVideoResolution.entries.forEach { resOpt ->
                        val sel = uiState.appleVideoResolution == resOpt
                        addStripPill(resOpt.label, sel) {
                            if (uiState.appleVideoResolution != resOpt) {
                                uiState = uiState.copy(appleVideoResolution = resOpt)
                                persistMonitoringPrefs()
                                captureAndHoldBlurredPreview()
                                renderState()
                                setupTextureAndOpenCamera()
                            }
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }
                    addPillTo(formatStripSizeRow, "HDR", uiState.appleHdrEnabled) {
                        if (!encCap.hevc10BitSupported) {
                            uiState = uiState.copy(appleHdrEnabled = false)
                            showBanner("10-bit HEVC Main10 unavailable; using SDR")
                        } else {
                            // APPLE LUT filters are SDR-only; turning HDR on resets filter to Standard.
                            uiState = uiState.copy(appleHdrEnabled = true, appleLookPreset = AppleLookPreset.NATURAL)
                            glRenderer?.setAppleCubeLut(null)
                        }
                        persistMonitoringPrefs()
                        renderState()
                        populateFormatStrip(FormatChipKind.RESOLUTION)
                    }
                    addPillTo(formatStripSizeRow, "SDR", !uiState.appleHdrEnabled) {
                        uiState = uiState.copy(appleHdrEnabled = false)
                        persistMonitoringPrefs()
                        renderState()
                        populateFormatStrip(FormatChipKind.RESOLUTION)
                    }
                    formatStripSubContainer.visibility = View.VISIBLE
                    formatStripSizeScroll.visibility = View.VISIBLE
                    val fmtStr = if (uiState.appleHdrEnabled) "HLG 10-bit HEVC" else "SDR 8-bit H.264"
                    formatStripCaptionText.text = "${uiState.appleVideoResolution.label} · $fmtStr · ${uiState.appleLookPreset.label}"
                    return
                }

                // RAW VIDEO: quality tiers (High/Medium/Low) + sensor crop options
                RawQualityTier.entries.forEach { tier ->
                    val binSupported = !uiState.useFakeCamera
                    if (tier != RawQualityTier.LOW || binSupported) {
                        addStripPill(tier.label, uiState.rawQualityTier == tier) {
                            val lossless = tier != RawQualityTier.HIGH
                            val bin = tier == RawQualityTier.LOW
                            runCatching {
                                nativeCamera?.setVideoBin(bin)
                                nativeCamera?.setVideoLosslessCompression(lossless)
                            }
                            uiState = uiState.copy(
                                rawQualityTier = tier,
                                losslessCompression = lossless,
                                binEnabled = bin
                            )
                            persistMonitoringPrefs()
                            renderState()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }
                }
                val options = uiState.sensorCropOptions
                if (options.size > 1 && !uiState.useFakeCamera) {
                    options.forEach { opt ->
                        val sel = opt.id == uiState.selectedSensorCropId
                        addPillTo(formatStripSizeRow, opt.label, sel) {
                            captureAndHoldBlurredPreview()
                            uiState = uiState.copy(
                                selectedSensorCropId = opt.id,
                                width = opt.width,
                                height = opt.height,
                                sensorCropFactor = opt.cropFactor,
                                cameraStarting = true
                            )
                            setupTextureAndOpenCamera()
                            populateFormatStrip(FormatChipKind.RESOLUTION)
                        }
                    }
                    formatStripSubContainer.visibility = View.VISIBLE
                    formatStripSizeScroll.visibility = View.VISIBLE
                }
                formatStripCaptionText.text = "${uiState.width} × ${uiState.height} px · ${uiState.rawQualityTier.detail}"
            }
            FormatChipKind.FPS -> {
                val options = DynamicCapabilityResolver.availableFpsFor(uiState, capabilityReport)
                options.forEach { f ->
                    val label = if (abs(f - 23.976) < 0.01) "23.98" else "${f.toInt()}"
                    val sel = abs(f - uiState.fps) < 0.05
                    addStripPill(label, sel) {
                        selectCinemaFps(f)
                        populateFormatStrip(FormatChipKind.FPS)
                    }
                }
                val eff = ExposureMath.exactFpsValue(uiState.fps)
                formatStripCaptionText.text = String.format(
                    Locale.US,
                    "%.3f fps · 180° = %s · %.1f GB/min",
                    eff,
                    ExposureMath.formatShutterSpeed(uiState.exposureNs),
                    uiState.estimatedGbPerMin
                )
            }
            FormatChipKind.ASPECT -> {
                CropPreset.entries.forEach { preset ->
                    val sel = preset == uiState.cropPreset
                    addStripPill(preset.label.removeSuffix(":1"), sel) {
                        uiState = uiState.copy(cropPreset = preset, cropPanXNorm = 0f, cropPanYNorm = 0f)
                        persistMonitoringPrefs()
                        syncCinemaSnapshotToNative(uiState)
                        renderState()
                        populateFormatStrip(FormatChipKind.ASPECT)
                    }
                }
                val cropPx = activeSensorCropRect()
                val shortLabel = if (uiState.cropPreset == CropPreset.FULL) "Full" else uiState.cropPreset.label.removeSuffix(":1")
                formatStripCaptionText.text = "$shortLabel · ${cropPx.width} × ${cropPx.height} px · the crop is live in the viewfinder"
            }
        }
    }

    private fun populateDialSheet(tile: ParameterTile) {
        dialPresetsRow.removeAllViews()
        dialPresetsScroll.visibility = View.GONE
        val addPresetPill = { label: String, selected: Boolean, onClick: () -> Unit ->
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                TextFitHelper.enforceNoMidWordCut(this)
                setPadding(28, 12, 28, 12)
                minHeight = (34f * resources.displayMetrics.density).toInt()
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setBackgroundResource(if (selected) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill)
                setTextColor(if (selected) Color.BLACK else ContextCompat.getColor(context, R.color.erebus_text_primary))
                setOnClickListener {
                    soundFx.playTick(it)
                    onClick()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8f * resources.displayMetrics.density).toInt() }
            dialPresetsRow.addView(tv, lp)
        }

        when (tile) {
            ParameterTile.EI -> {
                val cam = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
                val steps = ExposureMath.generateIsoSteps((cam?.isoMin ?: 100).coerceAtLeast(1), (cam?.isoMax ?: 6400).coerceAtLeast(100))
                val (minEvStep, maxEvStep, evStepSize) = currentAeCompBounds()
                dialTitleText.text = "Exposure Index"
                dialValueText.text = "${uiState.eiIso}"
                dialSubText.text = if (uiState.autoExposure && uiState.exposureCompSteps != 0) {
                    "${ExposureMath.formatShutterSpeed(uiState.exposureNs)} · ${formatEvLabel(uiState.exposureCompSteps, evStepSize)}"
                } else {
                    ExposureMath.formatShutterSpeed(uiState.exposureNs)
                }
                dialAutoBtn.visibility = View.VISIBLE
                if (uiState.autoExposure && maxEvStep > minEvStep) {
                    dialPresetsScroll.visibility = View.VISIBLE
                    val evPresets = listOf(-2.0f, -1.0f, 0.0f, 1.0f, 2.0f)
                    for (ev in evPresets) {
                        val stepTarget = (ev / evStepSize).roundToInt().coerceIn(minEvStep, maxEvStep)
                        val selected = uiState.exposureCompSteps == stepTarget
                        val label = if (abs(ev) < 0.05f) "0 EV" else String.format(Locale.US, "%+.0f EV", ev)
                        addPresetPill(label, selected) {
                            uiState = uiState.copy(autoExposure = true, exposureCompSteps = stepTarget)
                            syncCinemaSnapshotToNative(uiState)
                            renderState()
                            populateDialSheet(ParameterTile.EI)
                        }
                    }
                }
                updateDialStateAndResetUi(ParameterTile.EI)
                val stops = steps.mapIndexed { idx, iso ->
                    RulerDialView.TickStop(iso.toString(), iso.toString(), idx % 2 == 0 || iso == uiState.eiIso || steps.size <= 10)
                }
                val curIdx = steps.indexOf(ExposureMath.clampIso(uiState.eiIso, steps.first(), steps.last())).coerceAtLeast(0)
                rulerDialView.configureStops(stops, curIdx) { _, stop, fromUser ->
                    if (!fromUser) return@configureStops
                    val iso = stop.id.toIntOrNull() ?: return@configureStops
                    soundFx.playTick(rulerDialView)
                    uiState = applyExposureMode(auto = false, iso = iso)
                    dialValueText.text = "${uiState.eiIso}"
                    dialSubText.text = ExposureMath.formatShutterSpeed(uiState.exposureNs)
                    updateDialStateAndResetUi(ParameterTile.EI)
                    renderState()
                }
            }
            ParameterTile.SHUTTER -> {
                if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
                    val speeds = listOf(
                        4_000_000_000L to "4s",
                        1_000_000_000L to "1s",
                        250_000_000L to "1/4",
                        66_666_667L to "1/15",
                        33_333_333L to "1/30",
                        16_666_667L to "1/60",
                        8_000_000L to "1/125",
                        4_000_000L to "1/250",
                        2_000_000L to "1/500",
                        1_000_000L to "1/1000",
                        500_000L to "1/2000"
                    )
                    dialTitleText.text = "Shutter speed"
                    dialValueText.text = ExposureMath.formatShutterSpeed(uiState.exposureNs)
                    dialSubText.text = "ISO ${uiState.eiIso}"
                    dialAutoBtn.visibility = View.VISIBLE
                    updateDialStateAndResetUi(ParameterTile.SHUTTER)
                    val curIdx = speeds.indices.minByOrNull { abs(speeds[it].first - uiState.exposureNs) } ?: 6
                    rulerDialView.configureStops(speeds.map { RulerDialView.TickStop(it.first.toString(), it.second) }, curIdx) { _, stop, fromUser ->
                        if (!fromUser) return@configureStops
                        val ns = stop.id.toLongOrNull() ?: return@configureStops
                        soundFx.playTick(rulerDialView)
                        uiState = applyShutterSpeedNs(ns)
                        dialValueText.text = ExposureMath.formatShutterSpeed(uiState.exposureNs)
                        dialSubText.text = "ISO ${uiState.eiIso}"
                        updateDialStateAndResetUi(ParameterTile.SHUTTER)
                        renderState()
                    }
                } else {
                    val angles = listOf(90.0, 120.0, 144.0, 172.8, 180.0, 216.0, 270.0, 360.0)
                    dialTitleText.text = "Shutter angle"
                    dialValueText.text = ExposureMath.formatShutterAngle(uiState.shutterAngleDeg)
                    dialSubText.text = "${ExposureMath.formatShutterSpeed(uiState.exposureNs)} at ${uiState.formatFpsChipLabel()} fps"
                    dialAutoBtn.visibility = View.VISIBLE
                    updateDialStateAndResetUi(ParameterTile.SHUTTER)
                    val curIdx = angles.indices.minByOrNull { abs(angles[it] - uiState.shutterAngleDeg) } ?: 4
                    val stops = angles.map { ang -> RulerDialView.TickStop(ang.toString(), ExposureMath.formatShutterAngle(ang)) }
                    rulerDialView.configureStops(stops, curIdx) { _, stop, fromUser ->
                        if (!fromUser) return@configureStops
                        val ang = stop.id.toDoubleOrNull() ?: return@configureStops
                        soundFx.playTick(rulerDialView)
                        uiState = applyShutterAngle(ang)
                        dialValueText.text = ExposureMath.formatShutterAngle(uiState.shutterAngleDeg)
                        dialSubText.text = "${ExposureMath.formatShutterSpeed(uiState.exposureNs)} at ${uiState.formatFpsChipLabel()} fps"
                        updateDialStateAndResetUi(ParameterTile.SHUTTER)
                        renderState()
                    }
                }
            }
            ParameterTile.WB, ParameterTile.TINT -> {
                val wbPresets = listOf(3200 to "Tungsten", 5600 to "Daylight", 6500 to "Cloudy", 7500 to "Shade")
                val wbSub = if (uiState.autoWb && uiState.isRecording) {
                    "Auto, locked"
                } else {
                    wbPresets.minByOrNull { abs(it.first - uiState.wbKelvin) }
                        ?.takeIf { abs(it.first - uiState.wbKelvin) <= 200 }?.second ?: "Custom"
                }
                dialTitleText.text = "White balance"
                dialValueText.text = if (dialEditWbTintMode) {
                    val ti = uiState.tint.roundToInt()
                    if (ti == 0) "Tint 0" else String.format(Locale.US, "Tint %+d", ti)
                } else {
                    "${uiState.wbKelvin}K"
                }
                dialValueText.setOnClickListener { promptTypedWbDialog() }
                dialSubText.text = if (dialEditWbTintMode) {
                    val gmLabel = when {
                        uiState.tint < -1f -> "Green (${uiState.tint.roundToInt()})"
                        uiState.tint > 1f -> "Magenta (+${uiState.tint.roundToInt()})"
                        else -> "Neutral (0)"
                    }
                    "${uiState.wbKelvin}K · $gmLabel"
                } else if (abs(uiState.tint) >= 0.5f) {
                    "$wbSub · Tint ${String.format(Locale.US, "%+d", uiState.tint.roundToInt())}"
                } else {
                    wbSub
                }
                dialAutoBtn.visibility = View.VISIBLE
                updateDialStateAndResetUi(ParameterTile.WB, dialEditWbTintMode)
                dialPresetsScroll.visibility = View.VISIBLE
                wbPresets.forEach { (k, lbl) ->
                    val sel = !uiState.autoWb && !dialEditWbTintMode && uiState.wbKelvin == k
                    addPresetPill(lbl, sel) {
                        dialEditWbTintMode = false
                        uiState = applyWhiteBalance(auto = false, kelvin = k, tint = uiState.tint, kelvinEdited = true)
                        renderState()
                        populateDialSheet(ParameterTile.WB)
                    }
                }
                val tintLabel = if (abs(uiState.tint) < 0.5f) "Tint 0" else String.format(Locale.US, "Tint %+d", uiState.tint.roundToInt())
                addPresetPill(tintLabel, dialEditWbTintMode || abs(uiState.tint) >= 0.5f) {
                    dialEditWbTintMode = !dialEditWbTintMode
                    populateDialSheet(ParameterTile.WB)
                }
                addPresetPill("Type", false) { promptTypedWbDialog() }

                if (dialEditWbTintMode) {
                    val tints = (-50..50 step 2).toList()
                    val stops = tints.map { t ->
                        val showLbl = (t % 10 == 0)
                        val lbl = if (t == 0) "0" else String.format(Locale.US, "%+d", t)
                        RulerDialView.TickStop(t.toString(), lbl, showLbl)
                    }
                    val curIdx = tints.indices.minByOrNull { abs(tints[it] - uiState.tint.roundToInt()) } ?: 25
                    rulerDialView.configureStops(stops, curIdx) { _, stop, fromUser ->
                        if (!fromUser) return@configureStops
                        val nextT = (stop.id.toIntOrNull() ?: 0).coerceIn(-50, 50).toFloat()
                        soundFx.playTick(rulerDialView)
                        val keepAuto = !uiState.wbKelvinManual && abs(nextT) < 0.5f
                        uiState = applyWhiteBalance(
                            auto = keepAuto,
                            kelvin = uiState.wbKelvin,
                            tint = nextT,
                            kelvinEdited = uiState.wbKelvinManual
                        )
                        val ti = nextT.roundToInt()
                        dialValueText.text = if (ti == 0) "Tint 0" else String.format(Locale.US, "Tint %+d", ti)
                        val gmLabel = when {
                            ti < 0 -> "Green ($ti)"
                            ti > 0 -> "Magenta (+$ti)"
                            else -> "Neutral (0)"
                        }
                        dialSubText.text = "${uiState.wbKelvin}K · $gmLabel"
                        updateDialStateAndResetUi(ParameterTile.WB, true)
                        renderState()
                    }
                } else {
                    val kelvins = (2500..10000 step 250).toMutableList().apply {
                        if (!contains(3200)) add(3200)
                        if (!contains(5600)) add(5600)
                        sort()
                    }
                    val stops = kelvins.map { k ->
                        val label = k == 2500 || k == 3200 || k == 4000 || k == 5600 || k == 6500 || k == 7500 || k == 9000 || k == 10000
                        RulerDialView.TickStop(k.toString(), k.toString(), label)
                    }
                    val curIdx = kelvins.indices.minByOrNull { abs(kelvins[it] - uiState.wbKelvin) } ?: 7
                    rulerDialView.configureStops(stops, curIdx) { _, stop, fromUser ->
                        if (!fromUser) return@configureStops
                        val k = stop.id.toIntOrNull() ?: return@configureStops
                        soundFx.playTick(rulerDialView)
                        uiState = applyWhiteBalance(auto = false, kelvin = k, tint = uiState.tint, kelvinEdited = true)
                        val sub = wbPresets.minByOrNull { abs(it.first - k) }
                            ?.takeIf { abs(it.first - k) <= 200 }?.second ?: "Custom"
                        dialValueText.text = "${k}K"
                        dialSubText.text = if (abs(uiState.tint) >= 0.5f) {
                            "$sub · Tint ${String.format(Locale.US, "%+d", uiState.tint.roundToInt())}"
                        } else sub
                        updateDialStateAndResetUi(ParameterTile.WB, false)
                        renderState()
                    }
                }
            }
            ParameterTile.FOCUS -> {
                val cam = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
                val maxD = cam?.minimumFocusDistanceDiopters?.takeIf { it > 0f } ?: 10f
                dialTitleText.text = "Focus"
                dialValueText.text = if (uiState.focusDistanceDiopters <= 0.01f) "∞" else String.format(Locale.US, "%.1f m", 1.0f / uiState.focusDistanceDiopters)
                dialSubText.text = when {
                    uiState.autoFocus -> "Tap picture to lock"
                    uiState.focusPeakingLevel > 0 -> "Peaking ON"
                    else -> "Manual focus"
                }
                dialAutoBtn.visibility = View.VISIBLE
                updateDialStateAndResetUi(ParameterTile.FOCUS)
                dialPresetsScroll.visibility = View.VISIBLE
                addPresetPill("Magnify 4x", uiState.focusMagnifyEnabled) {
                    uiState = uiState.copy(focusMagnifyEnabled = !uiState.focusMagnifyEnabled)
                    renderState()
                    populateDialSheet(ParameterTile.FOCUS)
                }
                addPresetPill("Peaking", uiState.focusPeakingLevel > 0) {
                    uiState = uiState.copy(focusPeakingLevel = if (uiState.focusPeakingLevel > 0) 0 else 2)
                    persistMonitoringPrefs()
                    renderState()
                    populateDialSheet(ParameterTile.FOCUS)
                }

                val rawStops = listOf(
                    0.10f to "0.1",
                    0.15f to "0.15",
                    0.20f to "0.2",
                    0.30f to "0.3",
                    0.40f to "0.4",
                    0.60f to "0.6",
                    0.80f to "0.8",
                    1.00f to "1.0",
                    1.50f to "1.5",
                    2.00f to "2.0",
                    3.00f to "3.0",
                    5.00f to "5.0",
                    Float.POSITIVE_INFINITY to "∞"
                ).map { (meters, lbl) ->
                    val d = if (meters.isInfinite()) 0f else (1.0f / meters).coerceAtMost(maxD)
                    d to lbl
                }.filter { it.first <= maxD + 0.01f }
                    .distinctBy { it.second }

                val curIdx = rawStops.indices.minByOrNull { abs(rawStops[it].first - uiState.focusDistanceDiopters) } ?: rawStops.lastIndex.coerceAtLeast(0)
                rulerDialView.configureStops(rawStops.map { RulerDialView.TickStop(it.first.toString(), it.second) }, curIdx) { _, stop, fromUser ->
                    if (!fromUser) return@configureStops
                    val d = stop.id.toFloatOrNull() ?: return@configureStops
                    soundFx.playTick(rulerDialView)
                    uiState = applyFocus(auto = false, diopters = d)
                    dialValueText.text = if (d <= 0.01f) "∞" else String.format(Locale.US, "%.1f m", 1.0f / d)
                    dialSubText.text = if (uiState.focusPeakingLevel > 0) "Peaking ON" else "Manual focus"
                    updateDialStateAndResetUi(ParameterTile.FOCUS)
                    renderState()
                }
            }
            else -> {}
        }
    }

    private fun initLookCatalogAndWarmThumbnailsAsync() {
        runInBackground {
            val list = LookThumbnailGenerator.listPersistedAndBundledLuts(this)
            val savedId = activeImportedLutId
            val matched = if (savedId != null) list.firstOrNull { it.id == savedId } else null
            postToMainIfAlive {
                importedLutCards = list
                if (matched != null) {
                    customLut = matched.lut
                    if (uiState.lutEnabled) {
                        uiState = uiState.copy(lutName = matched.title)
                        uploadedRendererLutTag = "custom:${matched.title}:${matched.id}"
                        glRenderer?.setCubeLut(matched.lut)
                    }
                }
                if (uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP && uiState.captureMode != CaptureMode.RAW_PHOTO) {
                    builtStripLutCount = -1
                    ensureLookOrFilterStripBuilt()
                    renderLookStrip()
                }
                warmLookThumbnailsAsync(forceRefreshImages = true)
            }
        }
    }

    private fun <I> safeLaunch(
        launcher: androidx.activity.result.ActivityResultLauncher<I>,
        input: I,
        label: String
    ) {
        try {
            launcher.launch(input)
        } catch (t: android.content.ActivityNotFoundException) {
            ErebusLogger.w(TAG, "No activity available for $label: ${t.message}")
            showBanner("System file picker unavailable ($label)")
        }
    }

    private fun warmLookThumbnailsAsync(
        forceRefreshImages: Boolean = false,
        forceRebuildStrip: Boolean = false,
        includePhotoFilters: Boolean = (uiState.captureMode == CaptureMode.RAW_PHOTO || uiState.captureMode == CaptureMode.NORMAL)
    ) {
        if (uiState.captureMode == CaptureMode.APPLE) return
        val photo = activeRefPhoto
        val curve = if (uiState.captureMode == CaptureMode.NORMAL) PreviewCurve.REC709 else uiState.previewCurve
        val luts = importedLutCards
        LookThumbnailGenerator.preRenderAllForPhotoAsync(
            context = this,
            photoId = photo,
            activeLogCurve = curve,
            importedLuts = luts,
            filterSubset = if (includePhotoFilters) PhotoFilterCatalog.FILTERS else emptyList()
        ) { renderedMap ->
            postToMainIfAlive {
                if (activeRefPhoto != photo) return@postToMainIfAlive
                val merged = if (lookBitmapsPhotoId == photo) {
                    LinkedHashMap(lookCardBitmaps).apply { putAll(renderedMap) }
                } else {
                    renderedMap
                }
                lookCardBitmaps = merged
                lookBitmapsPhotoId = photo
                lookBitmapsCurve = curve
                if (forceRebuildStrip ||
                    (uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP &&
                        uiState.captureMode != CaptureMode.RAW_PHOTO &&
                        builtStripLutCount != importedLutCards.size)
                ) {
                    ensureLookOrFilterStripBuilt()
                    renderLookStrip()
                } else if (forceRefreshImages || uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP) {
                    for ((key, pair) in lookCardThumbViews) {
                        merged[key]?.let { pair.first.setImageBitmap(it.rec709) }
                    }
                }
            }
        }
    }

    private fun ensureLookOrFilterStripBuilt() {
        val mode = uiState.captureMode
        val wantLutCount = if (mode == CaptureMode.RAW_PHOTO) 0 else importedLutCards.size
        if (builtStripMode == mode &&
            builtStripLutCount == wantLutCount &&
            lookCardsRow.childCount > 0
        ) {
            return
        }
        builtStripMode = mode
        builtStripLutCount = wantLutCount
        lookCardsRow.removeAllViews()
        val density = resources.displayMetrics.density
        val cardImgW = (84f * density).toInt()
        val cardImgH = (75f * density).toInt() // 156:140 reference thumbnail aspect ratio
        val cardW = (92f * density).toInt()
        val gap = (8f * density).toInt()
        val pairsReady = if (lookBitmapsPhotoId == activeRefPhoto) lookCardBitmaps else emptyMap()
        val thumbMap = LinkedHashMap<String, Pair<ImageView, View>>()

        fun addLookCard(
            cardKey: String,
            label: String,
            accentHex: Int?,
            onSelect: () -> Unit
        ) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
            }
            val frame = FrameLayout(this).apply {
                setBackgroundResource(R.drawable.bg_erebus_card)
                clipToOutline = true
                setPadding(0, 0, 0, 0)
            }
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(ContextCompat.getColor(context, R.color.erebus_panel_elevated))
                pairsReady[cardKey]?.let { setImageBitmap(it.rec709) }
            }
            frame.addView(iv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            if (accentHex != null) {
                val accentBar = View(this).apply { setBackgroundColor(accentHex) }
                frame.addView(
                    accentBar,
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (3f * density).toInt(), Gravity.BOTTOM)
                )
            }
            col.addView(frame, LinearLayout.LayoutParams(cardImgW, cardImgH))

            val lbl = TextView(this).apply {
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(context, R.color.erebus_text_secondary))
                setPadding((2f * density).toInt(), (5f * density).toInt(), (2f * density).toInt(), 0)
                TextFitHelper.applyProgressiveFit(this, cardW, label, 11.5f, 11f, maxLines = 3)
            }
            col.addView(lbl, LinearLayout.LayoutParams(cardW, LinearLayout.LayoutParams.WRAP_CONTENT))

            var downX = 0f
            var downY = 0f
            var suppressNextClickFromHold = false
            col.setOnTouchListener { v, ev ->
                val pair = lookCardBitmaps[cardKey]
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        suppressNextClickFromHold = false
                        if (pair != null) iv.setImageBitmap(pair.flat)
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawX - downX) > 24f || abs(ev.rawY - downY) > 24f) {
                            if (pair != null) iv.setImageBitmap(pair.rec709)
                        }
                        false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (pair != null) iv.setImageBitmap(pair.rec709)
                        suppressNextClickFromHold = false
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        if (pair != null) iv.setImageBitmap(pair.rec709)
                        val holdMs = ev.eventTime - ev.downTime
                        val moved = abs(ev.rawX - downX) > 24f || abs(ev.rawY - downY) > 24f
                        if (!moved && holdMs >= ViewConfiguration.getLongPressTimeout().toLong()) {
                            v.isPressed = false
                            suppressNextClickFromHold = true
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            col.setOnClickListener {
                if (suppressNextClickFromHold) {
                    suppressNextClickFromHold = false
                    return@setOnClickListener
                }
                soundFx.playTick(it)
                onSelect()
            }

            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = gap
            }
            lookCardsRow.addView(col, lp)
            thumbMap[cardKey] = iv to frame
        }

        if (mode == CaptureMode.RAW_PHOTO) {
            for (spec in PhotoFilterCatalog.FILTERS) {
                val cardKey = LookThumbnailGenerator.filterLookId(spec)
                addLookCard(cardKey, spec.shortName, spec.accentHex) {
                    selectPhotoFilter(spec)
                }
            }
            lookCardThumbViews = thumbMap
            return
        }

        if (mode == CaptureMode.APPLE) {
            val accentByPreset = mapOf(
                AppleLookPreset.NATURAL to 0xFFE5E7EB.toInt(),
                AppleLookPreset.VIVID to 0xFFF43F5E.toInt(),
                AppleLookPreset.VIVID_WARM to 0xFFFB923C.toInt(),
                AppleLookPreset.VIVID_COOL to 0xFF60A5FA.toInt(),
                AppleLookPreset.DRAMATIC to 0xFFF59E0B.toInt(),
                AppleLookPreset.DRAMATIC_WARM to 0xFFD97706.toInt(),
                AppleLookPreset.DRAMATIC_COOL to 0xFF38BDF8.toInt(),
                AppleLookPreset.MONO to 0xFF9CA3AF.toInt(),
                AppleLookPreset.SILVERTONE to 0xFFD1D5DB.toInt(),
                AppleLookPreset.NOIR to 0xFF6B7280.toInt()
            )
            val availablePresets = AppleLookPreset.entries.filter { preset ->
                val asset = preset.lutAsset
                if (asset == null) true else hasAsset(asset)
            }
            for (preset in availablePresets) {
                addLookCard("apple:${preset.id}", preset.label, accentByPreset[preset]) {
                    val turningOffHdr = preset != AppleLookPreset.NATURAL && uiState.appleHdrEnabled
                    uiState = uiState.copy(
                        appleLookPreset = preset,
                        appleHdrEnabled = if (preset != AppleLookPreset.NATURAL) false else uiState.appleHdrEnabled,
                        lutEnabled = false
                    )
                    if (turningOffHdr) {
                        showBanner("Filters use SDR")
                    }
                    ensureActiveAppleLutLoaded()
                    persistMonitoringPrefs()
                    refreshLutUiFast()
                }
            }
            lookCardThumbViews = thumbMap
            renderAppleLookThumbsAsync(thumbMap, availablePresets)
            return
        }

        if (mode == CaptureMode.NORMAL) {
            // NORMAL mode: ONLY Standard (Rec.709 / None), built-in 35mm Film Filters, and user .cube LUTs (NO Log curves!)
            addLookCard(LookThumbnailGenerator.curveLookId(PreviewCurve.REC709), "Standard", null) {
                uiState = uiState.copy(normalFilterEnabled = false, selectedNormalFilterId = "standard", lutEnabled = false)
                persistMonitoringPrefs()
                refreshLutUiFast()
            }
            for (spec in PhotoFilterCatalog.FILTERS) {
                val cardKey = LookThumbnailGenerator.filterLookId(spec)
                addLookCard(cardKey, spec.shortName, spec.accentHex) {
                    uiState = uiState.copy(
                        normalFilterEnabled = true,
                        selectedNormalFilterId = spec.id,
                        lutEnabled = false
                    )
                    persistMonitoringPrefs()
                    ensureActivePhotoFilterLutLoaded(spec)
                    refreshLutUiFast()
                }
            }
            for (entry in importedLutCards) {
                addLookCard(entry.id, entry.title, null) {
                    activeImportedLutId = entry.id
                    customLut = entry.lut
                    uploadedRendererLutTag = "custom:${entry.title}:${entry.id}"
                    glRenderer?.setCubeLut(entry.lut)
                    uiState = uiState.copy(normalFilterEnabled = false, lutEnabled = true, lutName = entry.title)
                    persistMonitoringPrefs()
                    refreshLutUiFast()
                }
            }
            lookCardThumbViews = thumbMap
            return
        }

        for (curve in PreviewCurve.entries) {
            val cardKey = LookThumbnailGenerator.curveLookId(curve)
            addLookCard(cardKey, curve.label, null) {
                if (uiState.previewCurve == curve && !uiState.lutEnabled) return@addLookCard
                uiState = uiState.copy(previewCurve = curve, lutEnabled = false)
                persistMonitoringPrefs()
                refreshLutUiFast()
                if (lookBitmapsCurve != curve && importedLutCards.isNotEmpty()) {
                    warmLookThumbnailsAsync(forceRefreshImages = true)
                }
            }
        }
        for (entry in importedLutCards) {
            addLookCard(entry.id, entry.title, null) {
                activeImportedLutId = entry.id
                customLut = entry.lut
                uploadedRendererLutTag = "custom:${entry.title}:${entry.id}"
                glRenderer?.setCubeLut(entry.lut)
                uiState = uiState.copy(lutEnabled = true, lutName = entry.title)
                persistMonitoringPrefs()
                refreshLutUiFast()
            }
        }
        lookCardThumbViews = thumbMap
    }

    private fun refreshLutUiFast() {
        val stateWord = uiState.tileStateLabel(ParameterTile.LUT)
        val isManual = uiState.controlState(ParameterTile.LUT) == ControlStateKind.MANUAL
        val col = ContextCompat.getColor(
            this,
            if (isManual) R.color.erebus_amber else R.color.erebus_text_secondary
        )
        TextFitHelper.fitWhenLaidOut(tileLutValue, uiState.homeTileDisplayValue(ParameterTile.LUT), 13f, 11f, maxLines = 2)
        tileLutValue.setTextColor(col)
        tileLutIcon.setColorFilter(col)
        tileStateViews[ParameterTile.LUT]?.let { stv ->
            TextFitHelper.fitWhenLaidOut(stv, stateWord, 11f, 11f, maxLines = 2)
            stv.setTextColor(col)
        }
        pushGlMonitoringState()
        glSurfaceView?.requestRender()
        renderLookStrip()
    }

    private fun togglePhotoFilterEnabled() {
        val next = !uiState.photoFilterEnabled
        uiState = uiState.copy(photoFilterEnabled = next)
        persistMonitoringPrefs()
        if (next) {
            ensureActivePhotoFilterLutLoaded()
        }
        refreshLutUiFast()
    }

    private fun selectPhotoFilter(spec: PhotoFilterSpec) {
        if (uiState.photoFilterEnabled && uiState.selectedPhotoFilterId == spec.id) return
        uiState = uiState.copy(photoFilterEnabled = true, selectedPhotoFilterId = spec.id)
        persistMonitoringPrefs()
        ensureActivePhotoFilterLutLoaded(spec)
        refreshLutUiFast()
    }

    private fun ensureActivePhotoFilterLutLoaded(spec: PhotoFilterSpec = PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId)) {
        val cached = PhotoFilterCatalog.getCachedLut(spec.id)
        if (cached != null) {
            activePhotoFilterLut = cached
            activePhotoFilterLutId = spec.id
            val wantFilterActive = (uiState.captureMode == CaptureMode.RAW_PHOTO && uiState.photoFilterEnabled) ||
                (uiState.captureMode == CaptureMode.NORMAL && uiState.normalFilterEnabled)
            if (wantFilterActive) {
                uploadedRendererLutTag = "filter:${spec.id}"
                glRenderer?.setCubeLut(cached)
                pushGlMonitoringState()
                glSurfaceView?.requestRender()
            }
            return
        }
        runInBackground {
            val loaded = PhotoFilterCatalog.getOrLoadLut(assets, spec) ?: return@runInBackground
            postToMainIfAlive {
                activePhotoFilterLut = loaded
                activePhotoFilterLutId = spec.id
                val matchPhoto = uiState.captureMode == CaptureMode.RAW_PHOTO && uiState.photoFilterEnabled &&
                    uiState.selectedPhotoFilterId == spec.id
                val matchNormal = uiState.captureMode == CaptureMode.NORMAL && uiState.normalFilterEnabled &&
                    uiState.selectedNormalFilterId == spec.id
                if (matchPhoto || matchNormal) {
                    uploadedRendererLutTag = "filter:${spec.id}"
                    glRenderer?.setCubeLut(loaded)
                    pushGlMonitoringState()
                    glSurfaceView?.requestRender()
                }
            }
        }
    }

    private val appleLutCache = java.util.concurrent.ConcurrentHashMap<String, CubeLut3D>()

    private fun hasAsset(path: String): Boolean =
        runCatching { assets.open(path).use { true } }.getOrDefault(false)

    private fun loadAppleLutCached(preset: AppleLookPreset): CubeLut3D? {
        val assetPath = preset.lutAsset ?: return null
        appleLutCache[assetPath]?.let { return it }
        val parsed = runCatching {
            assets.open(assetPath).use { CubeLutParser.parseBinary(it, fallbackTitle = preset.label) }
        }.getOrNull() ?: return null
        appleLutCache[assetPath] = parsed
        return parsed
    }

    private fun ensureActiveAppleLutLoaded() {
        if (uiState.captureMode != CaptureMode.APPLE || uiState.appleHdrEnabled) {
            glRenderer?.setAppleCubeLut(null)
            return
        }
        val preset = uiState.appleLookPreset
        val assetPath = preset.lutAsset
        if (assetPath == null) {
            glRenderer?.setAppleCubeLut(null)
            return
        }
        appleLutCache[assetPath]?.let {
            glRenderer?.setAppleCubeLut(it)
            glSurfaceView?.requestRender()
            return
        }
        runInBackground {
            val loaded = loadAppleLutCached(preset)
            postToMainIfAlive {
                if (uiState.captureMode == CaptureMode.APPLE && !uiState.appleHdrEnabled && uiState.appleLookPreset == preset) {
                    glRenderer?.setAppleCubeLut(loaded)
                    glSurfaceView?.requestRender()
                }
            }
        }
    }

    private fun renderAppleLookThumbsAsync(
        views: Map<String, Pair<ImageView, View>>,
        presets: List<AppleLookPreset> = AppleLookPreset.entries
    ) {
        val photo = activeRefPhoto
        runInBackground {
            val rawRef = runCatching { LookThumbnailGenerator.loadScaledReferenceBitmap(assets, photo) }.getOrNull()
                ?: return@runInBackground
            val ref = if (rawRef.width > 160) {
                val h = ((160f * rawRef.height) / rawRef.width).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(rawRef, 160, h, true)
            } else rawRef
            val out = presets.associate { preset ->
                "apple:${preset.id}" to appleLookBitmap(ref, loadAppleLutCached(preset))
            }
            postToMainIfAlive { for ((k, bmp) in out) views[k]?.first?.setImageBitmap(bmp) }
        }
    }

    private fun appleLookBitmap(src: Bitmap, lut: CubeLut3D?): Bitmap {
        if (lut == null || lut.size < 2) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val outRgb = FloatArray(3)
        val inv = 1f / 255f
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = ((c ushr 16) and 0xFF) * inv
            val g = ((c ushr 8) and 0xFF) * inv
            val b = (c and 0xFF) * inv
            lut.sampleTrilinear(r, g, b, outRgb)
            val rr = (outRgb[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val gg = (outRgb[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val bb = (outRgb[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (c and -0x1000000) or (rr shl 16) or (gg shl 8) or bb
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun renderLookStrip() {
        ensureLookOrFilterStripBuilt()
        val isApple = uiState.captureMode == CaptureMode.APPLE
        lookStripActionsRow.visibility = if (isApple) View.GONE else View.VISIBLE
        lookStripFlatCaption.visibility = if (isApple) View.GONE else View.VISIBLE
        TextFitHelper.fitWhenLaidOut(
            lookRefPhotoBtn,
            "Photo: ${activeRefPhoto.label}",
            11.5f,
            11f,
            maxLines = 1,
            shortLabel = activeRefPhoto.label
        )
        TextFitHelper.enforceNoMidWordCut(lookStripFlatCaption)

        if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
            val spec = PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId)
            lookStripCaptionText.text = "Filter"
            val titleTxt = if (uiState.photoFilterEnabled) spec.displayName else "Off (Natural RAW)"
            val shortTitle = if (uiState.photoFilterEnabled) spec.shortName else "Off"
            TextFitHelper.fitWhenLaidOut(lookSelectedNameText, titleTxt, 17f, 11f, maxLines = 2, shortLabel = shortTitle)
            lookLoadCubeBtn.visibility = View.GONE
            val on = uiState.photoFilterEnabled
            val pillTxt = if (on) "Filter: ON" else "Filter: OFF"
            TextFitHelper.fitWhenLaidOut(lookMonitorRec709Btn, pillTxt, 11.5f, 11f, maxLines = 1, shortLabel = if (on) "ON" else "OFF")
            lookMonitorRec709Btn.setBackgroundResource(
                if (on) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill
            )
            lookMonitorRec709Btn.setTextColor(
                if (on) Color.BLACK else ContextCompat.getColor(this, R.color.erebus_text_primary)
            )
            for ((key, pair) in lookCardThumbViews) {
                val frame = pair.second
                val selected = on && key == LookThumbnailGenerator.filterLookId(PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId))
                frame.setBackgroundResource(if (selected) R.drawable.bg_erebus_card_amber else R.drawable.bg_erebus_card)
                frame.foreground = if (selected) ContextCompat.getDrawable(this, R.drawable.bg_look_card_selected_border) else null
                val parentCol = frame.parent as? LinearLayout
                val lbl = parentCol?.getChildAt(1) as? TextView
                lbl?.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (selected) R.color.erebus_amber else R.color.erebus_text_secondary
                    )
                )
            }
            return
        }

        if (isApple) {
            lookStripCaptionText.text = "Filter"
            val p = uiState.appleLookPreset
            TextFitHelper.fitWhenLaidOut(lookSelectedNameText, p.label, 17f, 11f, maxLines = 1)
            val selKey = "apple:${p.id}"
            for ((key, pair) in lookCardThumbViews) {
                val frame = pair.second
                val selected = key == selKey
                frame.setBackgroundResource(if (selected) R.drawable.bg_erebus_card_amber else R.drawable.bg_erebus_card)
                frame.foreground = if (selected) ContextCompat.getDrawable(this, R.drawable.bg_look_card_selected_border) else null
                ((frame.parent as? LinearLayout)?.getChildAt(1) as? TextView)?.setTextColor(
                    ContextCompat.getColor(this, if (selected) R.color.erebus_amber else R.color.erebus_text_secondary)
                )
            }
            return
        }

        if (uiState.captureMode == CaptureMode.NORMAL) {
            lookStripCaptionText.text = "Filter"
            lookLoadCubeBtn.visibility = View.VISIBLE
            val spec = PhotoFilterCatalog.findById(uiState.selectedNormalFilterId)
            val titleTxt = when {
                uiState.normalFilterEnabled -> spec.displayName
                uiState.lutEnabled && uiState.lutName != "OFF" -> uiState.lutName
                else -> "Standard (Rec.709)"
            }
            val shortTitle = when {
                uiState.normalFilterEnabled -> spec.shortName
                uiState.lutEnabled && uiState.lutName != "OFF" -> uiState.lutName
                else -> "Standard"
            }
            TextFitHelper.fitWhenLaidOut(lookSelectedNameText, titleTxt, 17f, 11f, maxLines = 2, shortLabel = shortTitle)
            val anyFilterOn = uiState.normalFilterEnabled || uiState.lutEnabled
            val pillTxt = if (anyFilterOn) "Filter: ON" else "Filter: OFF"
            TextFitHelper.fitWhenLaidOut(lookMonitorRec709Btn, pillTxt, 11.5f, 11f, maxLines = 1, shortLabel = if (anyFilterOn) "ON" else "OFF")
            lookMonitorRec709Btn.setBackgroundResource(
                if (anyFilterOn) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill
            )
            lookMonitorRec709Btn.setTextColor(
                if (anyFilterOn) Color.BLACK else ContextCompat.getColor(this, R.color.erebus_text_primary)
            )
            val stdKey = LookThumbnailGenerator.curveLookId(PreviewCurve.REC709)
            val activeFilterKey = if (uiState.normalFilterEnabled) {
                LookThumbnailGenerator.filterLookId(PhotoFilterCatalog.findById(uiState.selectedNormalFilterId))
            } else null
            for ((key, pair) in lookCardThumbViews) {
                val frame = pair.second
                val selected = when {
                    uiState.lutEnabled ->
                        key == activeImportedLutId || importedLutCards.any { it.id == key && it.title == uiState.lutName }
                    uiState.normalFilterEnabled -> key == activeFilterKey
                    else -> key == stdKey
                }
                frame.setBackgroundResource(if (selected) R.drawable.bg_erebus_card_amber else R.drawable.bg_erebus_card)
                frame.foreground = if (selected) ContextCompat.getDrawable(this, R.drawable.bg_look_card_selected_border) else null
                val parentCol = frame.parent as? LinearLayout
                val lbl = parentCol?.getChildAt(1) as? TextView
                lbl?.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (selected) R.color.erebus_amber else R.color.erebus_text_secondary
                    )
                )
            }
            return
        }

        lookStripCaptionText.text = "Look"
        lookLoadCubeBtn.visibility = View.VISIBLE
        TextFitHelper.fitWhenLaidOut(lookMonitorRec709Btn, "Monitor Rec.709", 11.5f, 11f, maxLines = 1, shortLabel = "Rec.709")
        val lookName = if (uiState.lutEnabled) uiState.lutName else uiState.previewCurve.label
        TextFitHelper.fitWhenLaidOut(lookSelectedNameText, lookName, 17f, 11f, maxLines = 2)
        val monOn = uiState.monitorAsRec709 && uiState.previewCurve != PreviewCurve.REC709
        lookMonitorRec709Btn.setBackgroundResource(
            if (monOn) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill
        )
        lookMonitorRec709Btn.setTextColor(
            if (monOn) Color.BLACK else ContextCompat.getColor(this, R.color.erebus_text_primary)
        )
        val selectedCurveKey = LookThumbnailGenerator.curveLookId(uiState.previewCurve)
        for ((key, pair) in lookCardThumbViews) {
            val frame = pair.second
            val selected = if (uiState.lutEnabled) {
                key == activeImportedLutId ||
                    importedLutCards.any { it.id == key && it.title == uiState.lutName }
            } else {
                key == selectedCurveKey
            }
            frame.setBackgroundResource(if (selected) R.drawable.bg_erebus_card_amber else R.drawable.bg_erebus_card)
            frame.foreground = if (selected) ContextCompat.getDrawable(this, R.drawable.bg_look_card_selected_border) else null
            val parentCol = frame.parent as? LinearLayout
            val lbl = parentCol?.getChildAt(1) as? TextView
            lbl?.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.erebus_amber else R.color.erebus_text_secondary
                )
            )
        }
    }

    private fun applyShutterSpeedNs(exposureNs: Long): CinemaUiState {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val minExp = camCap?.exposureTimeMinNs ?: 10_000L
        val maxExp = camCap?.exposureTimeMaxNs ?: 4_000_000_000L
        val safeNs = exposureNs.coerceIn(minExp, maxExp)
        val nextIso = ExposureMath.clampIso(uiState.eiIso, camCap?.isoMin ?: 100, camCap?.isoMax ?: 6400)
        val next = uiState.copy(eiIso = nextIso).withPhotoShutterSpeed(safeNs)
        runCatching {
            nativeCamera?.setManualExposureValues(next.eiIso, next.exposureNs)
            nativeCamera?.activateCameraSettings()
        }
        return next.also { syncCinemaSnapshotToNative(it) }
    }

    private fun applyFps(newFps: Double, syncSession: Boolean = true): CinemaUiState {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val minExp = camCap?.exposureTimeMinNs ?: 1_000L
        val maxExp = camCap?.exposureTimeMaxNs ?: 1_000_000_000L
        val exactFps = ExposureMath.exactFpsValue(newFps)
        val newExp = ExposureMath.shutterAngleToExposureNs(uiState.shutterAngleDeg, newFps, minExp, maxExp)
        runCatching {
            nativeCamera?.setExactFrameRate(exactFps)
            if (!uiState.autoExposure) {
                nativeCamera?.setManualExposureValues(uiState.eiIso, newExp)
            }
            nativeCamera?.activateCameraSettings()
        }
        val next = uiState.copy(fps = newFps, exposureNs = newExp)
        if (syncSession) {
            syncCinemaSnapshotToNative(next)
        }
        return next
    }

    private fun applyShutterAngle(angleDeg: Double, keepAuto: Boolean = false): CinemaUiState {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val minExp = camCap?.exposureTimeMinNs ?: 1_000L
        val maxExp = camCap?.exposureTimeMaxNs ?: 1_000_000_000L
        val newExp = ExposureMath.shutterAngleToExposureNs(angleDeg, uiState.fps, minExp, maxExp)
        val nextIso = ExposureMath.clampIso(uiState.eiIso, camCap?.isoMin ?: 100, camCap?.isoMax ?: 6400)
        val next = if (keepAuto) {
            uiState.copy(eiIso = nextIso).withControlReset(ParameterTile.SHUTTER, defaultExpNs = newExp)
        } else {
            uiState.copy(eiIso = nextIso).withShutterAngle(angleDeg, newExp)
        }
        runCatching {
            if (next.autoExposure) {
                nativeCamera?.setAutoExposure()
            } else {
                nativeCamera?.setManualExposureValues(next.eiIso, next.exposureNs)
            }
            nativeCamera?.activateCameraSettings()
        }
        return next.also { syncCinemaSnapshotToNative(it) }
    }

    private fun applyExposureMode(auto: Boolean, iso: Int): CinemaUiState {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val safeIso = ExposureMath.clampIso(iso, camCap?.isoMin ?: 100, camCap?.isoMax ?: 6400)
        val next = if (auto) {
            uiState.withControlReset(ParameterTile.EI)
        } else {
            uiState.withManualEi(safeIso)
        }
        runCatching {
            if (next.autoExposure) {
                nativeCamera?.setAutoExposure()
            } else {
                nativeCamera?.setManualExposureValues(next.eiIso, next.exposureNs)
            }
            nativeCamera?.activateCameraSettings()
        }
        return next.also { syncCinemaSnapshotToNative(it) }
    }

    private fun activeColorMatrices(): ColorMatricesReport? {
        if (uiState.useFakeCamera) return ExposureMath.FAKE_CAMERA_COLOR_MATRICES
        return capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }?.colorMatrices
    }

    private fun promptTypedWbDialog() {
        val editingTint = dialEditWbTintMode
        val input = android.widget.EditText(this).apply {
            inputType = if (editingTint) {
                android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            } else {
                android.text.InputType.TYPE_CLASS_NUMBER
            }
            setText(if (editingTint) uiState.tint.roundToInt().toString() else uiState.wbKelvin.toString())
            setSelection(text.length)
            setTextColor(Color.WHITE)
            setHintTextColor(ContextCompat.getColor(context, R.color.erebus_text_secondary))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (editingTint) "Tint (-50 Green to +50 Magenta)" else "Kelvin (2500K - 10000K)")
            .setView(input)
            .setPositiveButton("Apply") { _, _ ->
                val num = input.text?.toString()?.trim()?.toIntOrNull() ?: return@setPositiveButton
                uiState = if (editingTint) {
                    val nextT = num.coerceIn(-50, 50).toFloat()
                    applyWhiteBalance(
                        auto = !uiState.wbKelvinManual && abs(nextT) < 0.5f,
                        kelvin = uiState.wbKelvin,
                        tint = nextT,
                        kelvinEdited = uiState.wbKelvinManual
                    )
                } else {
                    applyWhiteBalance(
                        auto = false,
                        kelvin = num.coerceIn(2500, 10000),
                        tint = uiState.tint,
                        kelvinEdited = true
                    )
                }
                renderState()
                populateDialSheet(ParameterTile.WB)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyWhiteBalance(
        auto: Boolean,
        kelvin: Int,
        tint: Float,
        kelvinEdited: Boolean = !auto
    ): CinemaUiState {
        val safeKelvin = kelvin.coerceIn(2500, 10000)
        val safeTint = tint.coerceIn(-50f, 50f)
        val next = uiState.withWbAndTint(auto, safeKelvin, safeTint, kelvinEdited)
        val asShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(next.wbKelvin, next.tint, activeColorMatrices())
        val gains = ExposureMath.asShotNeutralToRgbGains(asShot)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_WB_AUTO, next.autoWb)
            .putInt(KEY_WB_KELVIN, next.wbKelvin)
            .putFloat(KEY_WB_TINT, next.tint)
            .apply()
        runCatching {
            nativeCamera?.setManualWhiteBalance(!next.autoWb, gains[0], gains[1], gains[2])
            nativeCamera?.setAWBLock(!next.autoWb || next.isRecording)
            nativeCamera?.activateCameraSettings()
        }
        return next.also {
            syncCinemaSnapshotToNative(it)
            pushGlMonitoringState()
        }
    }

    private fun applyFocus(auto: Boolean, diopters: Float): CinemaUiState {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val maxDiopters = camCap?.minimumFocusDistanceDiopters?.takeIf { it > 0f } ?: 10f
        val safeDiopters = diopters.coerceIn(0f, maxDiopters)
        runCatching {
            if (auto) {
                nativeCamera?.setAutoFocus()
            } else {
                nativeCamera?.setManualFocus(safeDiopters)
            }
            nativeCamera?.activateCameraSettings()
        }
        return uiState.copy(autoFocus = auto, focusDistanceDiopters = safeDiopters, afLocked = false)
            .also { syncCinemaSnapshotToNative(it) }
    }

    private fun toggleAeLock() {
        val next = !uiState.aeLocked
        runCatching {
            nativeCamera?.setAELock(next)
            nativeCamera?.activateCameraSettings()
        }
        uiState = uiState.copy(aeLocked = next)
        syncCinemaSnapshotToNative(uiState)
        renderState()
    }

    private fun toggleAfLock() {
        val next = !uiState.afLocked
        runCatching {
            if (next) {
                nativeCamera?.setManualFocus(uiState.focusDistanceDiopters.coerceAtLeast(0f))
            } else if (uiState.autoFocus) {
                nativeCamera?.setAutoFocus()
            } else {
                nativeCamera?.setManualFocus(uiState.focusDistanceDiopters.coerceAtLeast(0f))
            }
            nativeCamera?.activateCameraSettings()
        }
        uiState = uiState.copy(afLocked = next)
        syncCinemaSnapshotToNative(uiState)
        renderState()
    }

    private fun syncCinemaSnapshotToNative(state: CinemaUiState) {
        val matrices = if (state.useFakeCamera) {
            ExposureMath.FAKE_CAMERA_COLOR_MATRICES
        } else {
            capabilityReport?.cameras?.firstOrNull { it.cameraId == state.cameraId }?.colorMatrices
        }
        val effTint = (state.tint + state.colorMagenta).coerceIn(-100f, 100f)
        val asShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(state.wbKelvin, effTint, matrices)
        val cropRect = activeSensorCropRect(state)
        runCatching {
            nativeCamera?.setCinemaControlSnapshot(
                !state.autoWb,
                state.wbKelvin,
                effTint,
                asShot[0],
                asShot[1],
                asShot[2],
                state.shutterAngleDeg.toFloat(),
                if (state.autoFocus && !state.afLocked) -1f else state.focusDistanceDiopters,
                state.aeLocked,
                state.afLocked,
                cropRect.left,
                cropRect.top,
                cropRect.width,
                cropRect.height,
                state.burnCropIntoExport && state.cropPreset != CropPreset.FULL
            )
            nativeCamera?.setColorAdjustments(state.colorChroma, state.colorShadow)
            val wantZslCap = if (state.captureMode == CaptureMode.RAW_PHOTO &&
                state.photoResolutionMode != PhotoResolutionMode.SINGLE_12MP &&
                !state.isRecording) 8 else 0
            nativeCamera?.setZslRingCapacity(wantZslCap)
        }
        updateHighSpeedSessionSettings(state)
    }

    private fun buildCameraControlParams(state: CinemaUiState = uiState): CameraControlParams {
        val camCap = currentCameraCapability()
        // Let hardware AE meter cleanly at 0 EV in APPLE mode so the sensor collects full photons
        // (avoids underexposing shadows down to 1/450s in mixed sky/street scenes; HLG/AgX shoulders protect highlights).
        val appleHighlightSteps = 0
        return CameraControlParams(
            autoExposure = state.autoExposure,
            iso = state.eiIso,
            exposureNs = state.exposureNs,
            fps = state.fps,
            autoWb = state.autoWb,
            recordingAwbLocked = state.isRecording,
            autoFocus = state.autoFocus,
            afLocked = state.afLocked,
            focusDiopters = state.focusDistanceDiopters,
            focusForVideo = state.captureMode != CaptureMode.RAW_PHOTO,
            aeLocked = state.aeLocked,
            oisEnabled = state.oisEnabled,
            exposureCompSteps = state.exposureCompSteps + appleHighlightSteps,
            screenOrientationCode = currentScreenOrientation().value,
            focusRegionNormX = focusNormX,
            focusRegionNormY = focusNormY,
            tapRegionCwRotationDeg = currentEffectiveRotationDeg(state),
            flashTorchEnabled = state.flashMode == FlashMode.TORCH,
            enableFaceDetect = state.captureMode == CaptureMode.APPLE
        )
    }

    private fun updateHighSpeedSessionSettings(
        state: CinemaUiState = uiState,
        forceAwbLock: Boolean? = null
    ) {
        hardwareCameraController?.updateControls(buildCameraControlParams(state))
        highSpeedSession?.updateSettings(
            autoExposure = state.autoExposure,
            iso = state.eiIso,
            exposureNs = state.exposureNs,
            autoFocus = state.autoFocus && !state.afLocked,
            focusDiopters = state.focusDistanceDiopters,
            oisEnabled = state.oisEnabled,
            aeLocked = state.aeLocked,
            awbLocked = forceAwbLock ?: (!state.autoWb || state.isRecording),
            exposureCompSteps = state.exposureCompSteps,
            flashTorchEnabled = state.flashMode == FlashMode.TORCH
        )
    }

    private fun selectCinemaFps(newFps: Double) {
        val camCap = currentCameraCapability()
        val needsHighSpeedLog = !uiState.useFakeCamera &&
            camCap != null &&
            uiState.captureMode != CaptureMode.NORMAL &&
            uiState.captureMode != CaptureMode.LOG_VIDEO &&
            !camCap.supportsRawAtFps(newFps) &&
            camCap.bestHighSpeed1080pConfig() != null
        val wasHighSpeed = highSpeedSession != null

        if (needsHighSpeedLog && uiState.captureMode != CaptureMode.LOG_VIDEO) {
            captureAndHoldBlurredPreview()
            savePerModeSettings(uiState.captureMode)
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_CAPTURE_MODE, CaptureMode.LOG_VIDEO.name)
                .apply()
            uiState = uiState.copy(captureMode = CaptureMode.LOG_VIDEO)
            restorePerModeSettings(CaptureMode.LOG_VIDEO)
            uiState = applyFps(newFps, syncSession = false)
            showBanner("Switched to 1080p ${newFps.toInt()}p High-Speed LOG (hardware RAW caps at ${camCap?.rawMaxFps?.toInt() ?: 30}p)")
            renderState()
            setupTextureAndOpenCamera()
            return
        }

        val nowNeedsHighSpeed = shouldUseHighSpeedOes(uiState.captureMode, newFps)
        if (wasHighSpeed != nowNeedsHighSpeed || nowNeedsHighSpeed) {
            captureAndHoldBlurredPreview()
            uiState = applyFps(newFps, syncSession = false)
            renderState()
            setupTextureAndOpenCamera()
        } else {
            uiState = applyFps(newFps, syncSession = true)
            dismissBlurredHoldOverlay()
            renderState()
        }
    }

    private fun isFrontCameraActive(state: CinemaUiState = uiState): Boolean {
        if (state.useFakeCamera) return false
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == state.cameraId }
        return camCap?.lensFacing == "FRONT"
    }

    private fun currentEffectiveRotationDeg(state: CinemaUiState = uiState): Int {
        if (state.useFakeCamera) return 0
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == state.cameraId }
        val sensorRot = camCap?.sensorOrientationDeg ?: 90
        val isFront = camCap?.lensFacing == "FRONT"
        return CameraOrientationMath.computeClockwiseOutputDegrees(
            sensorOrientationDeg = sensorRot,
            displayRotationDeg = currentDisplayRotationDegrees(),
            isFrontCamera = isFront,
            isFakeCamera = false
        )
    }

    private fun activeSensorCropRect(state: CinemaUiState = uiState): CropRectPx {
        return CropGeometry.computeSensorCropRect(
            sensorWidth = state.width,
            sensorHeight = state.height,
            preset = state.cropPreset,
            effectiveRotationDeg = currentEffectiveRotationDeg(state),
            panXNorm = state.cropPanXNorm,
            panYNorm = state.cropPanYNorm
        )
    }

    private fun onViewfinderTap(xPx: Float, yPx: Float, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val nx = (xPx / width.toFloat()).coerceIn(0.05f, 0.95f)
        val ny = (yPx / height.toFloat()).coerceIn(0.05f, 0.95f)
        focusNormX = nx
        focusNormY = ny

        val canAf = !uiState.afLocked && uiState.autoFocus
        val canAe = uiState.autoExposure && !uiState.aeLocked
        if (canAf || canAe) {
            val effectiveNx = if (isFrontCameraActive(uiState)) (1f - nx) else nx
            val (sx, sy) = CameraOrientationMath.viewfinderTapToSensorUv(
                effectiveNx, ny, currentEffectiveRotationDeg(uiState)
            )
            runCatching {
                val pt = PointF(sx, sy)
                nativeCamera?.setFocusPoint(pt, pt)
                nativeCamera?.activateCameraSettings()
            }
            highSpeedSession?.setFocusAndMeteringPoint(sx, sy, triggerAf = canAf, meterAe = canAe)
            val tapParams = buildCameraControlParams(uiState).copy(
                focusRegionNormX = effectiveNx,
                focusRegionNormY = ny
            )
            hardwareCameraController?.triggerTapToFocus(tapParams)
        }
        focusReticleView.visibility = View.VISIBLE
        val size = focusReticleView.width.takeIf { it > 0 } ?: 112
        focusReticleView.translationX = (xPx - size / 2f).coerceIn(0f, (width - size).toFloat().coerceAtLeast(0f))
        focusReticleView.translationY = (yPx - size / 2f).coerceIn(0f, (height - size).toFloat().coerceAtLeast(0f))
        mainHandler.removeCallbacks(hideReticleRunnable)
        if (!uiState.focusMagnifyEnabled) {
            mainHandler.postDelayed(hideReticleRunnable, 1800L)
        }
        applyViewportMagnification()
    }

    private val hideReticleRunnable = Runnable {
        focusReticleView.visibility = View.GONE
    }

    private val hideEvCompRunnable = Runnable {
        evCompBarVisible = false
        evCompContainer.visibility = View.GONE
    }

    private fun scheduleHideEvComp() {
        mainHandler.removeCallbacks(hideEvCompRunnable)
        mainHandler.postDelayed(hideEvCompRunnable, 4500L)
    }

    private fun currentAeCompBounds(): Triple<Int, Int, Float> {
        val camCap = currentCameraCapability()
        return if (camCap != null && camCap.aeCompMax > camCap.aeCompMin) {
            Triple(camCap.aeCompMin, camCap.aeCompMax, camCap.aeCompStep.takeIf { it > 0f } ?: (1f / 3f))
        } else {
            Triple(-12, 12, 1f / 6f)
        }
    }

    private fun formatEvLabel(steps: Int, stepEv: Float): String {
        val ev = steps * stepEv
        return if (abs(ev) < 0.04f) "0.0 EV" else String.format(Locale.US, "%+.1f EV", ev)
    }

    private fun applyViewportMagnification() {
        viewfinderSurfaceHost.scaleX = 1.0f
        viewfinderSurfaceHost.scaleY = 1.0f
        pushGlMonitoringState()
    }

    private fun setCaptureMode(mode: CaptureMode) {
        if (uiState.captureMode == mode) return
        if (uiState.isRecording) {
            showBanner("Stop recording before switching mode")
            return
        }
        savePerModeSettings(uiState.captureMode)
        captureAndHoldBlurredPreview()
        soundFx.playTick(modeSelectorRow)

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_CAPTURE_MODE, mode.name)
            .apply()
        uiState = uiState.copy(
            captureMode = mode,
            activeTile = null,
            homeSheetKind = HomeSheetKind.NONE,
            activeFormatChip = null
        )
        restorePerModeSettings(mode)
        val wasHs = highSpeedSession != null
        val camCap = currentCameraCapability()
        val needHs = shouldUseHighSpeedOes(mode, uiState.fps)
        if (wasHs && !needHs) {
            highSpeedSession?.close()
            highSpeedSession = null
        }
        if (mode == CaptureMode.APPLE) {
            val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
            if (uiState.appleHdrEnabled && !isTrueHlg10SupportedForActiveCamera(encCap = encCap)) {
                uiState = uiState.copy(appleHdrEnabled = false)
                persistMonitoringPrefs()
            }
            if (abs(uiState.fps - 24.0) > 0.05 && abs(uiState.fps - 30.0) > 0.05) {
                uiState = applyFps(30.0, syncSession = false)
            }
        } else if (mode != CaptureMode.LOG_VIDEO && mode != CaptureMode.NORMAL && !uiState.useFakeCamera && camCap != null && !camCap.supportsRawAtFps(uiState.fps)) {
            val maxRawFps = camCap.rawFormatsAndSizes.maxOfOrNull { it.maxFps }?.takeIf { it > 0.0 } ?: 30.0
            val safeFps = ExposureMath.STANDARD_CINEMA_FPS.lastOrNull { it <= maxRawFps + 0.5 } ?: 30.0
            uiState = applyFps(safeFps)
            showBanner("${mode.name.replace('_', ' ')} at ${safeFps.toInt()}p (60p uses LOG / NORMAL)")
        }
        if (mode == CaptureMode.RAW_PHOTO) {
            if (uiState.photoFilterEnabled) {
                ensureActivePhotoFilterLutLoaded()
            }
            warmLookThumbnailsAsync(includePhotoFilters = true)
        } else if (mode == CaptureMode.NORMAL) {
            if (uiState.normalFilterEnabled) {
                ensureActivePhotoFilterLutLoaded(PhotoFilterCatalog.findById(uiState.selectedNormalFilterId))
            }
            warmLookThumbnailsAsync(includePhotoFilters = true)
        }
        if (wasHs != needHs) {
            renderState()
            setupTextureAndOpenCamera()
            return
        }
        syncCinemaSnapshotToNative(uiState)
        renderState()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hintKey = "mode_hint_seen_${mode.name}"
        if (!prefs.getBoolean(hintKey, false)) {
            prefs.edit().putBoolean(hintKey, true).apply()
            val hint = when (mode) {
                CaptureMode.RAW_PHOTO -> "16-bit DNG photos with multi-frame HDR"
                CaptureMode.RAW_VIDEO -> "12-bit DNG, full control"
                CaptureMode.LOG_VIDEO -> "10-bit Log & cinema gamuts for grading"
                CaptureMode.NORMAL -> "Standard H.264 video with live film looks"
                CaptureMode.APPLE -> "Ready-to-share 4K, HDR or SDR"
            }
            showBanner(hint)
        }

        // Smoothly cross-fade off blurred hold in 220ms since GL stream re-renders next frame immediately
        glSurfaceView?.requestRender()
        mainHandler.postDelayed({ if (!isActivityStoppedOrDead()) dismissBlurredHoldOverlay() }, animDurationMs(180L))
    }

    private fun stepCaptureMode(delta: Int) {
        val modes = CaptureMode.entries
        val idx = modes.indexOf(uiState.captureMode)
        val next = modes[(idx + delta).coerceIn(0, modes.lastIndex)]
        setCaptureMode(next)
    }

    private fun toggleMonitoringFlag(transform: CinemaUiState.() -> CinemaUiState) {
        uiState = uiState.transform()
        persistMonitoringPrefs()
        renderState()
        if (uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP) renderLookStrip()
        if (uiState.menuOpen) renderMenu()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (uiState.isRecording) {
                    showBanner("Stop recording before leaving camera")
                    return
                }
                if (uiState.photoCapturing) {
                    showBanner("Wait for photo capture to finish")
                    return
                }
                if (uiState.cleanFeedEnabled) {
                    uiState = uiState.copy(cleanFeedEnabled = false)
                    pushGlMonitoringState()
                    renderState()
                    return
                }
                if (uiState.menuOpen ||
                    uiState.homeSheetKind != HomeSheetKind.NONE ||
                    uiState.activeFormatChip != null
                ) {
                    uiState = uiState.copy(
                        menuOpen = false,
                        homeSheetKind = HomeSheetKind.NONE,
                        activeTile = null,
                        activeFormatChip = null
                    )
                    renderState()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    private fun setupOrientationListener() {
        runCatching {
            orientationListener = object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_NORMAL) {
                override fun onOrientationChanged(orientation: Int) {
                    if (orientation == ORIENTATION_UNKNOWN) return
                    val currentRot = currentDisplayRotationDegrees()
                    if (currentRot != lastDisplayRotationDeg) {
                        lastDisplayRotationDeg = currentRot
                        syncOrientationToCamera()
                        if (uiState.menuOpen) renderMenu()
                    }
                }
            }
        }
    }

    private fun currentDisplayOrientationLabel(): String =
        when (currentDisplayRotationDegrees()) {
            90 -> "LANDSCAPE"
            180 -> "REVERSE_PORTRAIT"
            270 -> "REVERSE_LANDSCAPE"
            else -> "PORTRAIT"
        }

    private fun currentCameraOutputClockwiseDegrees(state: CinemaUiState = uiState): Int {
        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == state.cameraId }
        val sensorRot = camCap?.sensorOrientationDeg ?: 90
        val isFront = camCap?.lensFacing == "FRONT"
        return CameraOrientationMath.computeClockwiseOutputDegrees(
            sensorOrientationDeg = sensorRot,
            displayRotationDeg = currentDisplayRotationDegrees(),
            isFrontCamera = isFront,
            isFakeCamera = state.useFakeCamera
        )
    }

    private fun currentScreenOrientation(): NativeCameraBuffer.ScreenOrientation =
        CameraOrientationMath.toScreenOrientation(currentCameraOutputClockwiseDegrees())

    private fun syncOrientationToCamera() {
        val screenOrient = currentScreenOrientation()
        lastDisplayRotationDeg = currentDisplayRotationDegrees()
        runCatching { nativeCamera?.updateOrientation(screenOrient) }
        if (!uiState.orientationLocked) {
            uiState = uiState.copy(orientationLabel = currentDisplayOrientationLabel())
        }
        pushGlMonitoringState()
    }

    private fun toggleOrientationLock() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!uiState.orientationLocked) {
            val rot = currentDisplayRotationDegrees()
            val lockedActivityOrient = when (rot) {
                90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
                270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            val label = currentDisplayOrientationLabel()
            requestedOrientation = lockedActivityOrient
            prefs.edit()
                .putBoolean(KEY_ORIENTATION_LOCKED, true)
                .putInt(KEY_LOCKED_ORIENTATION, lockedActivityOrient)
                .apply()
            uiState = uiState.copy(orientationLocked = true, orientationLabel = label)
            showBanner("Orientation locked ($label)")
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            prefs.edit()
                .putBoolean(KEY_ORIENTATION_LOCKED, false)
                .apply()
            uiState = uiState.copy(orientationLocked = false, orientationLabel = "AUTO")
            showBanner("Orientation unlocked (all 4 rotations)")
        }
        syncOrientationToCamera()
    }

    private fun moveViewToParent(view: View, newParent: ViewGroup, insertIndex: Int = -1, lp: ViewGroup.LayoutParams? = null) {
        if (view.parent === newParent) return
        (view.parent as? ViewGroup)?.removeView(view)
        if (lp != null) {
            newParent.addView(view, insertIndex, lp)
        } else {
            newParent.addView(view, insertIndex)
        }
    }

    private fun applyResponsiveOrientationLayout(isLandscape: Boolean) {
        val dm = resources.displayMetrics
        val density = dm.density
        val fontScale = resources.configuration.fontScale
        val widthDp = dm.widthPixels / density
        val set = ConstraintSet()
        set.clone(cinemaRoot)

        // Stack storage telemetry lines cleanly in narrow portrait widths or high font scale
        val stackTelemetry = !isLandscape && (widthDp < 400f || fontScale > 1.1f)
        storageTelemetryTexts.orientation = if (stackTelemetry) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        (batteryTempText.layoutParams as? LinearLayout.LayoutParams)?.let { blp ->
            blp.marginStart = if (stackTelemetry) 0 else (8f * density).toInt()
            batteryTempText.layoutParams = blp
        }

        // Bottom sheet max height adapts cleanly so short landscape viewports scroll inside sheet instead of clipping
        val sheetMaxH = if (isLandscape) {
            (dm.heightPixels - (124f * density).toInt()).coerceAtLeast((170f * density).toInt())
        } else {
            (dm.heightPixels * 0.45f).toInt()
        }
        set.constrainMaxHeight(R.id.bottomSheetPanel, sheetMaxH)

        // Landscape Menu: scrollable side sheet (<= 420dp wide); Portrait: bottom sheet
        (menuSheetCard.layoutParams as? FrameLayout.LayoutParams)?.let { mlp ->
            if (isLandscape) {
                val sideW = minOf((420f * density).toInt(), (dm.widthPixels * 0.56f).toInt().coerceAtLeast((300f * density).toInt()))
                mlp.width = sideW
                mlp.height = FrameLayout.LayoutParams.MATCH_PARENT
                mlp.gravity = Gravity.START
                mlp.topMargin = 0
                mlp.bottomMargin = 0
                menuDragHandle.visibility = View.GONE
            } else {
                mlp.width = minOf((580f * density).toInt(), dm.widthPixels)
                mlp.height = FrameLayout.LayoutParams.WRAP_CONTENT
                mlp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                mlp.topMargin = (96f * density).toInt()
                mlp.bottomMargin = 0
                menuDragHandle.visibility = View.VISIBLE
            }
            menuSheetCard.layoutParams = mlp
        }
        (menuRowsScrollView.layoutParams as? LinearLayout.LayoutParams)?.let { slp ->
            if (isLandscape) {
                slp.height = 0
                slp.weight = 1f
            } else {
                slp.height = (dm.heightPixels * 0.50f).toInt().coerceAtMost((360f * density).toInt())
                slp.weight = 0f
            }
            menuRowsScrollView.layoutParams = slp
        }

        if (isLandscape) {
            set.setVisibility(R.id.landscapeLeftRail, View.VISIBLE)
            set.setVisibility(R.id.portraitMenuSlot, View.GONE)
            set.setVisibility(R.id.portraitLensHost, View.GONE)
            set.setVisibility(R.id.portraitFlipSlot, View.GONE)

            // Reparent Menu (top), Lens Pills (vertical middle), and Flip (bottom) to Left Rail
            landscapeLeftRail.removeAllViews()
            moveViewToParent(menuBtn, landscapeLeftRail, lp = LinearLayout.LayoutParams((48f * density).toInt(), (48f * density).toInt()))
            val railTopSpace = Space(this)
            landscapeLeftRail.addView(railTopSpace, LinearLayout.LayoutParams(1, 0, 1f))
            lensPillsContainer.orientation = LinearLayout.VERTICAL
            moveViewToParent(lensPillsContainer, landscapeLeftRail, lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            val railBotSpace = Space(this)
            landscapeLeftRail.addView(railBotSpace, LinearLayout.LayoutParams(1, 0, 1f))
            moveViewToParent(flipCameraBtn, landscapeLeftRail, lp = LinearLayout.LayoutParams((48f * density).toInt(), (48f * density).toInt()))

            // Right rail geometry: mode list vertically beside shutter rail (single line per label)
            val rightRailW = (88f * density).toInt()
            actionStrip.orientation = LinearLayout.VERTICAL
            actionStrip.setPadding(0, (12f * density).toInt(), (8f * density).toInt(), (12f * density).toInt())
            modeSelectorRow.orientation = LinearLayout.VERTICAL
            modeSelectorRow.setBackgroundColor(Color.TRANSPARENT)

            set.clear(R.id.actionStrip, ConstraintSet.START)
            set.constrainWidth(R.id.actionStrip, rightRailW)
            set.constrainHeight(R.id.actionStrip, ConstraintSet.MATCH_CONSTRAINT)
            set.connect(R.id.actionStrip, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            set.connect(R.id.actionStrip, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            set.connect(R.id.actionStrip, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)

            set.clear(R.id.modeSelectorRow, ConstraintSet.START)
            set.clear(R.id.modeSelectorRow, ConstraintSet.BOTTOM)
            set.constrainWidth(R.id.modeSelectorRow, ConstraintSet.WRAP_CONTENT)
            set.constrainHeight(R.id.modeSelectorRow, ConstraintSet.WRAP_CONTENT)
            set.connect(R.id.modeSelectorRow, ConstraintSet.END, R.id.actionStrip, ConstraintSet.START)
            set.connect(R.id.modeSelectorRow, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            set.connect(R.id.modeSelectorRow, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)

            // Center Viewfinder full height between Left Rail and Vertical Mode List
            set.connect(R.id.viewfinderContainer, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            set.connect(R.id.viewfinderContainer, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            set.connect(R.id.viewfinderContainer, ConstraintSet.START, R.id.landscapeLeftRail, ConstraintSet.END)
            set.connect(R.id.viewfinderContainer, ConstraintSet.END, R.id.modeSelectorRow, ConstraintSet.START)

            // Format Chips + Storage float over top of picture; Value Tiles pill floats over bottom of picture
            topBar.setBackgroundColor(Color.parseColor("#88000000"))
            set.connect(R.id.topBar, ConstraintSet.TOP, R.id.viewfinderContainer, ConstraintSet.TOP)
            set.connect(R.id.topBar, ConstraintSet.START, R.id.viewfinderContainer, ConstraintSet.START)
            set.connect(R.id.topBar, ConstraintSet.END, R.id.viewfinderContainer, ConstraintSet.END)
            set.setElevation(R.id.topBar, 12f * density)

            valueTilesBar.setBackgroundResource(R.drawable.bg_erebus_floating_pill)
            set.constrainHeight(R.id.valueTilesBar, ConstraintSet.WRAP_CONTENT)
            set.constrainMinHeight(R.id.valueTilesBar, (50f * density).toInt())
            set.connect(R.id.valueTilesBar, ConstraintSet.START, R.id.viewfinderContainer, ConstraintSet.START, (14f * density).toInt())
            set.connect(R.id.valueTilesBar, ConstraintSet.END, R.id.viewfinderContainer, ConstraintSet.END, (14f * density).toInt())
            set.connect(R.id.valueTilesBar, ConstraintSet.BOTTOM, R.id.viewfinderContainer, ConstraintSet.BOTTOM, (10f * density).toInt())
            set.setElevation(R.id.valueTilesBar, 12f * density)
            set.setElevation(R.id.bottomSheetPanel, 16f * density)
            set.setElevation(R.id.cinemaMenuInclude, 24f * density)
        } else {
            set.setVisibility(R.id.landscapeLeftRail, View.GONE)
            set.setVisibility(R.id.portraitMenuSlot, View.VISIBLE)
            set.setVisibility(R.id.portraitLensHost, View.VISIBLE)
            set.setVisibility(R.id.portraitFlipSlot, View.VISIBLE)

            moveViewToParent(menuBtn, portraitMenuSlot, lp = FrameLayout.LayoutParams((48f * density).toInt(), (48f * density).toInt()))
            lensPillsContainer.orientation = LinearLayout.HORIZONTAL
            moveViewToParent(lensPillsContainer, portraitLensHost, lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            moveViewToParent(flipCameraBtn, portraitFlipSlot, lp = FrameLayout.LayoutParams((48f * density).toInt(), (48f * density).toInt()))

            val dockH = (96f * density).toInt()
            actionStrip.orientation = LinearLayout.HORIZONTAL
            actionStrip.setPadding((24f * density).toInt(), 0, (24f * density).toInt(), (8f * density).toInt())
            modeSelectorRow.orientation = LinearLayout.HORIZONTAL
            modeSelectorRow.setBackgroundColor(ContextCompat.getColor(this, R.color.erebus_bg))

            topBar.setBackgroundColor(ContextCompat.getColor(this, R.color.erebus_bg))
            set.connect(R.id.topBar, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            set.connect(R.id.topBar, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            set.connect(R.id.topBar, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            set.setElevation(R.id.topBar, 0f)

            set.clear(R.id.actionStrip, ConstraintSet.TOP)
            set.constrainWidth(R.id.actionStrip, ConstraintSet.MATCH_CONSTRAINT)
            set.constrainHeight(R.id.actionStrip, dockH)
            set.connect(R.id.actionStrip, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            set.connect(R.id.actionStrip, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            set.connect(R.id.actionStrip, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)

            set.constrainWidth(R.id.modeSelectorRow, ConstraintSet.MATCH_CONSTRAINT)
            set.constrainHeight(R.id.modeSelectorRow, ConstraintSet.WRAP_CONTENT)
            set.constrainMinHeight(R.id.modeSelectorRow, (36f * density).toInt())
            set.clear(R.id.modeSelectorRow, ConstraintSet.TOP)
            set.connect(R.id.modeSelectorRow, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            set.connect(R.id.modeSelectorRow, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            set.connect(R.id.modeSelectorRow, ConstraintSet.BOTTOM, R.id.actionStrip, ConstraintSet.TOP)

            valueTilesBar.setBackgroundColor(ContextCompat.getColor(this, R.color.erebus_bg))
            set.constrainHeight(R.id.valueTilesBar, ConstraintSet.WRAP_CONTENT)
            set.constrainMinHeight(R.id.valueTilesBar, (58f * density).toInt())
            set.connect(R.id.valueTilesBar, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, 0)
            set.connect(R.id.valueTilesBar, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, 0)
            set.connect(R.id.valueTilesBar, ConstraintSet.BOTTOM, R.id.modeSelectorRow, ConstraintSet.TOP, 0)
            set.setElevation(R.id.valueTilesBar, 0f)

            set.connect(R.id.viewfinderContainer, ConstraintSet.TOP, R.id.topBar, ConstraintSet.BOTTOM)
            set.connect(R.id.viewfinderContainer, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            set.connect(R.id.viewfinderContainer, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            set.connect(R.id.viewfinderContainer, ConstraintSet.BOTTOM, R.id.valueTilesBar, ConstraintSet.TOP)
        }
        set.applyTo(cinemaRoot)

        val hPad = ((if (isLandscape) 4f else if (widthDp < 370f || fontScale > 1.15f) 3.5f else 5f) * density).toInt()
        for ((wrap, btn) in listOf(
            modeRawPhotoWrap to modeRawPhotoBtn,
            modeRawVideoWrap to modeRawVideoBtn,
            modeLogVideoWrap to modeLogVideoBtn,
            modeNormalWrap to modeNormalBtn,
            modeAppleWrap to modeAppleBtn
        )) {
            wrap.layoutParams = (wrap.layoutParams as? LinearLayout.LayoutParams)?.apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                height = LinearLayout.LayoutParams.WRAP_CONTENT
            } ?: LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            wrap.minimumHeight = (36f * density).toInt()
            wrap.setPadding(hPad, (4f * density).toInt(), hPad, (4f * density).toInt())
            TextFitHelper.enforceNoMidWordCut(btn)
            btn.maxLines = if (isLandscape) 2 else 1
            val targetSp = if (isLandscape) 10.5f else if (widthDp < 370f || fontScale > 1.15f) 9.5f else 10.5f
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetSp)
        }

        (frameTagPill.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = ((if (isLandscape) 58f else 10f) * density).toInt()
            frameTagPill.layoutParams = lp
        }
        (formatStripContainer.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = ((if (isLandscape) 56f else 6f) * density).toInt()
            formatStripContainer.layoutParams = lp
        }

        for (i in 0 until actionStrip.childCount) {
            val child = actionStrip.getChildAt(i)
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            if (child is Space) {
                lp.width = if (isLandscape) 1 else 0
                lp.height = if (isLandscape) 0 else 1
                lp.weight = 1f
            } else if (child.id == R.id.portraitFlipSlot) {
                lp.width = if (isLandscape) (48f * density).toInt() else (48f * density).toInt()
                lp.height = if (isLandscape) (48f * density).toInt() else (48f * density).toInt()
                child.visibility = if (isLandscape) View.INVISIBLE else View.VISIBLE
            } else if (child.id == R.id.lastClipBtn) {
                lp.width = (48f * density).toInt()
                lp.height = (48f * density).toInt()
            } else if (child.id == R.id.recordBtn) {
                lp.width = (76f * density).toInt()
                lp.height = (76f * density).toInt()
            }
            child.layoutParams = lp
        }
        populateLensPills()
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotationDegrees(): Int {
        val rot = if (Build.VERSION.SDK_INT >= 30) display?.rotation else windowManager.defaultDisplay?.rotation
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun appleCropPresetForOrientation(effectiveRotDeg: Int): CropPreset {
        val rot = ((effectiveRotDeg % 360) + 360) % 360
        return if (rot == 90 || rot == 270) CropPreset.RATIO_9_16 else CropPreset.RATIO_16_9
    }

    private fun pushGlMonitoringState() {
        val effTint = (uiState.tint + uiState.colorMagenta).coerceIn(-100f, 100f)
        val asShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(
            uiState.wbKelvin,
            effTint,
            activeColorMatrices()
        )
        val gains = ExposureMath.asShotNeutralToRgbGains(asShot)
        val effectiveRot = currentEffectiveRotationDeg()
        val dispW = if (effectiveRot == 90 || effectiveRot == 270) uiState.height else uiState.width
        val dispH = if (effectiveRot == 90 || effectiveRot == 270) uiState.width else uiState.height
        val effCropPreset = if (uiState.captureMode == CaptureMode.APPLE) {
            appleCropPresetForOrientation(effectiveRot)
        } else {
            uiState.cropPreset
        }
        val effBurnCrop = if (uiState.captureMode == CaptureMode.APPLE) true else uiState.burnCropIntoExport
        val cropNorm = CropGeometry.computeNormalizedDisplayCrop(
            dispW, dispH, effCropPreset, uiState.cropPanXNorm, uiState.cropPanYNorm
        )
        val refAsShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(5600, 0f, activeColorMatrices())
        val curAsShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(uiState.wbKelvin, effTint, activeColorMatrices())
        val oesDelta = floatArrayOf(
            (refAsShot[0] / curAsShot[0].coerceAtLeast(1e-3f)).coerceIn(0.4f, 2.5f),
            (refAsShot[1] / curAsShot[1].coerceAtLeast(1e-3f)).coerceIn(0.4f, 2.5f),
            (refAsShot[2] / curAsShot[2].coerceAtLeast(1e-3f)).coerceIn(0.4f, 2.5f)
        )

        val effCurve: PreviewCurve
        val effMonitorRec709: Boolean
        val effLutEnabled: Boolean
        val effCustomRecToTgt: FloatArray?
        if (uiState.captureMode == CaptureMode.RAW_PHOTO) {
            if (uiState.photoFilterEnabled) {
                val spec = PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId)
                val wantTag = "filter:${spec.id}"
                if (activePhotoFilterLut == null || activePhotoFilterLutId != spec.id) {
                    ensureActivePhotoFilterLutLoaded(spec)
                } else if (uploadedRendererLutTag != wantTag) {
                    uploadedRendererLutTag = wantTag
                    glRenderer?.setCubeLut(activePhotoFilterLut)
                }
                effCurve = spec.inputCurve
                effMonitorRec709 = spec.outputIsWorkingSpace
                effLutEnabled = (activePhotoFilterLut != null && activePhotoFilterLutId == spec.id)
                effCustomRecToTgt = PhotoFilterCatalog.rec709ToTargetMatrix(spec)
            } else {
                effCurve = PreviewCurve.REC709
                effMonitorRec709 = false
                effLutEnabled = false
                effCustomRecToTgt = null
            }
        } else if (uiState.captureMode == CaptureMode.NORMAL) {
            if (uiState.normalFilterEnabled) {
                val spec = PhotoFilterCatalog.findById(uiState.selectedNormalFilterId)
                val wantTag = "filter:${spec.id}"
                if (activePhotoFilterLut == null || activePhotoFilterLutId != spec.id) {
                    ensureActivePhotoFilterLutLoaded(spec)
                } else if (uploadedRendererLutTag != wantTag) {
                    uploadedRendererLutTag = wantTag
                    glRenderer?.setCubeLut(activePhotoFilterLut)
                }
                effCurve = spec.inputCurve
                effMonitorRec709 = spec.outputIsWorkingSpace
                effLutEnabled = (activePhotoFilterLut != null && activePhotoFilterLutId == spec.id)
                effCustomRecToTgt = PhotoFilterCatalog.rec709ToTargetMatrix(spec)
            } else {
                val wantLutTag = "custom:${customLut?.title ?: ""}:${activeImportedLutId ?: ""}"
                if (uploadedRendererLutTag != wantLutTag && customLut != null) {
                    uploadedRendererLutTag = wantLutTag
                    glRenderer?.setCubeLut(customLut)
                }
                effCurve = PreviewCurve.REC709
                effMonitorRec709 = false
                effLutEnabled = uiState.lutEnabled && customLut != null
                effCustomRecToTgt = null
            }
        } else {
            val wantLutTag = "custom:${customLut?.title ?: ""}:${activeImportedLutId ?: ""}"
            if (uploadedRendererLutTag != wantLutTag && customLut != null) {
                uploadedRendererLutTag = wantLutTag
                glRenderer?.setCubeLut(customLut)
            }
            effCurve = uiState.previewCurve
            effMonitorRec709 = uiState.monitorAsRec709
            effLutEnabled = uiState.lutEnabled && customLut != null
            effCustomRecToTgt = null
        }

        if (uiState.captureMode == CaptureMode.APPLE && !uiState.appleHdrEnabled && uiState.appleLookPreset.lutAsset != null) {
            val cachedApple = appleLutCache[uiState.appleLookPreset.lutAsset]
            if (cachedApple != null) {
                glRenderer?.setAppleCubeLut(cachedApple)
            } else {
                ensureActiveAppleLutLoaded()
            }
        } else {
            glRenderer?.setAppleCubeLut(null)
        }
        val allowProScopes = uiState.captureMode != CaptureMode.APPLE
        glRenderer?.updateMonitoringConfig(
            GlMonitoringConfig(
                previewCurve = effCurve,
                monitorAsRec709 = effMonitorRec709,
                lutEnabled = effLutEnabled,
                manualWb = !uiState.autoWb,
                manualWbGains = gains,
                falseColourEnabled = allowProScopes && uiState.falseColourEnabled,
                zebraThresholdPct = if (allowProScopes) uiState.zebraThresholdPct else 0,
                focusPeakingLevel = if (allowProScopes) uiState.focusPeakingLevel else 0,
                histogramEnabled = allowProScopes && uiState.histogramEnabled && !uiState.cleanFeedEnabled,
                waveformEnabled = allowProScopes && uiState.waveformEnabled && !uiState.cleanFeedEnabled,
                magnifyEnabled = uiState.focusMagnifyEnabled,
                focusPivotX = focusNormX,
                focusPivotY = focusNormY,
                displayRotationDeg = currentDisplayRotationDegrees(),
                isFakeCamera = uiState.useFakeCamera,
                isFrontCamera = isFrontCameraActive(),
                cropPreset = effCropPreset,
                cropNormRect = cropNorm,
                burnCropIntoExport = effBurnCrop,
                oesManualWbDelta = oesDelta,
                customRec709ToTarget = effCustomRecToTgt,
                colorChroma = uiState.colorChroma,
                colorShadow = uiState.colorShadow,
                zoomRatio = uiState.zoomRatio,
                bakeLutInEncoder = (uiState.activeRecordingMode == CaptureMode.NORMAL || uiState.captureMode == CaptureMode.NORMAL),
                appleModeEnabled = uiState.captureMode == CaptureMode.APPLE,
                appleHdrHlg = uiState.captureMode == CaptureMode.APPLE && uiState.appleHdrEnabled,
                appleExpCompGain = if (uiState.captureMode == CaptureMode.APPLE && uiState.autoExposure) 1.30f else 1.0f,
                appleFaceValid = appleFaceValid,
                appleFaceRect = appleFaceRect.copyOf(),
                appleFaceGain = appleFaceGainEma
            )
        )
        cinemaOverlayView.updateOverlayState(
            guide = uiState.frameGuide,
            crop = effCropPreset,
            cropPanX = uiState.cropPanXNorm,
            cropPanY = uiState.cropPanYNorm,
            safeArea = uiState.safeAreaEnabled,
            histogram = allowProScopes && uiState.histogramEnabled,
            waveform = allowProScopes && uiState.waveformEnabled,
            cleanFeed = uiState.cleanFeedEnabled,
            level = uiState.levelEnabled,
            rollDeg = uiState.levelRollDeg,
            isLevelFlat = uiState.levelFlat,
            burnCrop = effBurnCrop,
            dispWidth = dispW,
            dispHeight = dispH
        )
        glSurfaceView?.requestRender()
    }

    private fun refreshCrashNoticeBanner() {
        if (!::crashNoticeBanner.isInitialized) return
        crashNoticeBanner.visibility = if (ErebusLogger.hasPendingCrashNotice()) View.VISIBLE else View.GONE
    }

    private fun populateLensPills() {
        val pills = uiState.lensPills.ifEmpty {
            listOf(
                LensPillInfo(
                    cameraId = uiState.cameraId,
                    label = "Main",
                    selectedLabel = "Main 1x",
                    multiplierLabel = "1x",
                    roleName = "Main",
                    facing = "BACK",
                    zoomFactor = 1f,
                    focalMm = 4.745f,
                    equivalent35Mm = 26f,
                    aperture = 1.75f,
                    physicalWidthMm = 6.40f,
                    physicalHeightMm = 4.80f,
                    hasRaw = true,
                    detailBadge = if (uiState.useFakeCamera) "Simulated · 26 mm" else "Main · 26 mm"
                )
            )
        }
        val isVert = lensPillsContainer.orientation == LinearLayout.VERTICAL
        val density = resources.displayMetrics.density
        val availWidth = if (isVert) {
            (92f * density).toInt()
        } else {
            (viewfinderContainer.width - (24f * density).toInt()).coerceAtLeast((260f * density).toInt())
        }
        val key = "${uiState.cameraId}_${isVert}_${uiState.useFakeCamera}_${availWidth}_${pills.joinToString("|") { "${it.cameraId}:${it.selectedLabel}:${it.hasRaw}" }}"
        if (lastLensPillsKey == key && lensPillsContainer.childCount == pills.size) {
            return
        }
        lastLensPillsKey = key

        val measurePaint = android.graphics.Paint().apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, resources.displayMetrics)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        val useCompactUnselected = if (!isVert) {
            val fullSum = pills.sumOf { p ->
                val txt = if (p.cameraId == uiState.cameraId) p.selectedLabel else p.label
                (measurePaint.measureText(txt) + 28f * density).toInt()
            }
            fullSum > availWidth
        } else {
            false
        }

        lensPillsContainer.removeAllViews()
        for (pill in pills) {
            val selected = pill.cameraId == uiState.cameraId
            val displayText = when {
                selected -> pill.selectedLabel
                useCompactUnselected -> pill.multiplierLabel
                else -> pill.label
            }
            val tv = TextView(this).apply {
                text = displayText
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (selected) 12.5f else 11.5f)
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium",
                    if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
                )
                fontFeatureSettings = "tnum"
                maxLines = if (isVert) 2 else 1
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                }
                hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                val hPad = (10f * density).toInt()
                val vPad = (6f * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                minHeight = (34f * density).toInt()
                isClickable = true
                isFocusable = true
                setBackgroundResource(
                    when {
                        !pill.hasRaw -> R.drawable.bg_erebus_lens_dashed
                        selected -> R.drawable.bg_erebus_lens_selected
                        else -> R.drawable.bg_erebus_lens_idle
                    }
                )
                setTextColor(
                    when {
                        !pill.hasRaw -> Color.parseColor("#6E6E78")
                        selected -> ContextCompat.getColor(context, R.color.erebus_amber)
                        else -> ContextCompat.getColor(context, R.color.erebus_text_primary)
                    }
                )
                setOnClickListener {
                    if (!pill.hasRaw) {
                        soundFx.playTick(it)
                        showWarningToastCard(pill.unavailableReason ?: "${pill.roleName} (${pill.multiplierLabel}) has no RAW stream on this phone. Use Main 1x and crop.")
                    } else if (pill.cameraId != uiState.cameraId) {
                        soundFx.playTick(it)
                        switchToCameraSensor(pill.cameraId, badgeText = pill.detailBadge)
                    } else {
                        showLensDetailBadge(pill.detailBadge)
                    }
                }
                setOnLongClickListener {
                    soundFx.playTick(it)
                    showLensSpecCard(pill)
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = (6f * density).toInt()
                if (isVert) bottomMargin = m else marginEnd = m
            }
            lensPillsContainer.addView(tv, lp)
        }
    }

    private fun showLensSpecCard(pill: LensPillInfo) {
        val focalStr = if (pill.focalMm > 0f) {
            String.format(Locale.US, "%.2f mm (%d mm eq.)", pill.focalMm, pill.equivalent35Mm.roundToInt())
        } else {
            "${pill.equivalent35Mm.roundToInt()} mm eq."
        }
        val apertureStr = if (pill.aperture > 0f) String.format(Locale.US, "f/%.2f", pill.aperture) else "Fixed"
        val idLine = if (!pill.parentLogicalCameraId.isNullOrBlank()) {
            "${pill.cameraId} (physical under logical ${pill.parentLogicalCameraId})"
        } else {
            pill.cameraId
        }
        val msg = buildString {
            appendLine("Name: ${pill.selectedLabel}")
            appendLine("Focal length: $focalStr")
            appendLine("Aperture: $apertureStr")
            appendLine("Sensor size: ${pill.sensorSizeLabel()}")
            append("Camera ID: $idLine")
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Lens Details")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun updateDialStateAndResetUi(tile: ParameterTile, wbTintMode: Boolean = false) {
        val st = uiState.controlState(tile, wbTintMode)
        val isManual = st == ControlStateKind.MANUAL
        dialStateText.text = uiState.tileStateLabel(tile, wbTintMode)
        dialStateText.setTextColor(
            ContextCompat.getColor(
                this,
                if (isManual) R.color.erebus_amber else R.color.erebus_text_secondary
            )
        )
        dialAutoBtn.text = "Reset"
        dialAutoBtn.isEnabled = isManual
        dialAutoBtn.alpha = if (isManual) 1.0f else 0.40f
        dialAutoBtn.setBackgroundResource(
            if (isManual) R.drawable.bg_erebus_pill_amber else R.drawable.bg_erebus_pill
        )
        dialAutoBtn.setTextColor(
            ContextCompat.getColor(
                this,
                if (isManual) R.color.erebus_amber else R.color.erebus_text_secondary
            )
        )
    }

    private fun renderMenu() {
        menuSubtitle.text = uiState.activeMenuTab.title
        val density = resources.displayMetrics.density
        menuTabsColumn.removeAllViews()
        for (tab in MenuTab.entries) {
            val selected = tab == uiState.activeMenuTab
            val shortTabTitle = when (tab) {
                MenuTab.CAMERA -> "Camera"
                MenuTab.RECORDING -> "Record"
                MenuTab.MONITORING -> "Monitor"
                MenuTab.AUDIO -> "Audio"
                MenuTab.SYSTEM -> "System"
            }
            val tabView = TextView(this).apply {
                text = shortTabTitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = android.graphics.Typeface.create("sans-serif-medium", if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                TextFitHelper.enforceNoMidWordCut(this)
                minHeight = (36f * density).toInt()
                setPadding((12f * density).toInt(), (7f * density).toInt(), (12f * density).toInt(), (7f * density).toInt())
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setBackgroundResource(if (selected) R.drawable.bg_erebus_pill_solid_amber else R.drawable.bg_erebus_pill)
                setTextColor(
                    if (selected) Color.BLACK else ContextCompat.getColor(context, R.color.erebus_text_primary)
                )
                setOnClickListener {
                    soundFx.playTick(it)
                    uiState = uiState.copy(activeMenuTab = tab, selectedMenuRowId = null)
                    renderMenu()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6f * density).toInt() }
            menuTabsColumn.addView(tabView, lp)
        }

        menuRowsContainer.removeAllViews()
        val rows = uiState.buildMenuRows(uiState.activeMenuTab, capabilityReport)
        val sheetW = (menuSheetCard.width.takeIf { it > 0 }
            ?: minOf((420f * density).toInt(), resources.displayMetrics.widthPixels))
        val innerRowW = (sheetW - (52f * density).toInt()).coerceAtLeast((220f * density).toInt())
        val valueMaxW = (innerRowW * 0.44f).toInt().coerceAtMost((172f * density).toInt())
        for (row in rows) {
            val isRowSelected = row.id == uiState.selectedMenuRowId
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                minimumHeight = (56f * density).toInt()
                setPadding((10f * density).toInt(), (10f * density).toInt(), (10f * density).toInt(), (10f * density).toInt())
                setBackgroundColor(
                    when {
                        isRowSelected -> ContextCompat.getColor(context, R.color.erebus_panel_elevated)
                        else -> Color.TRANSPARENT
                    }
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    soundFx.playTick(it)
                    onMenuRowClicked(row)
                }
            }

            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, (10f * density).toInt(), 0)
            }
            val labelTv = TextView(this).apply {
                setTextColor(
                    when {
                        !row.enabled -> ContextCompat.getColor(context, R.color.erebus_text_secondary)
                        else -> ContextCompat.getColor(context, R.color.erebus_text_primary)
                    }
                )
                TextFitHelper.fitWhenLaidOut(this, row.label, 14f, 11f, maxLines = 4)
            }
            leftCol.addView(labelTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            if (!row.enabled && !row.disabledReason.isNullOrBlank()) {
                val reasonTv = TextView(this).apply {
                    setTextColor(ContextCompat.getColor(context, R.color.erebus_text_secondary))
                    setPadding(0, (2f * density).toInt(), 0, 0)
                    TextFitHelper.fitWhenLaidOut(this, row.disabledReason, 11.5f, 11f, maxLines = 4)
                }
                leftCol.addView(reasonTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            val labelLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

            val valueTv = TextView(this).apply {
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                maxWidth = valueMaxW
                setPadding((8f * density).toInt(), (6f * density).toInt(), (8f * density).toInt(), (6f * density).toInt())
                val isPositive = row.value.startsWith("ON") || row.value.startsWith("LOCKED") || row.value.contains("12") || row.value == "OPEN"
                setBackgroundResource(if (isPositive && row.enabled) R.drawable.bg_erebus_pill_amber else R.drawable.bg_erebus_pill)
                setTextColor(
                    when {
                        !row.enabled -> ContextCompat.getColor(context, R.color.erebus_text_secondary)
                        isPositive -> ContextCompat.getColor(context, R.color.erebus_amber)
                        else -> ContextCompat.getColor(context, R.color.erebus_text_primary)
                    }
                )
                TextFitHelper.fitWhenLaidOut(this, row.value, 12.5f, 11f, maxLines = 4, shortLabel = row.shortValue)
            }

            rowLayout.addView(leftCol, labelLp)
            rowLayout.addView(valueTv)
            menuRowsContainer.addView(rowLayout, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            val divider = View(this).apply {
                setBackgroundColor(ContextCompat.getColor(context, R.color.erebus_border))
            }
            menuRowsContainer.addView(
                divider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            )
        }
    }

    private fun onMenuRowClicked(row: MenuRowItem) {
        uiState = uiState.copy(selectedMenuRowId = row.id)
        if (!row.enabled) {
            showBanner(row.disabledReason ?: "Feature unavailable on current hardware")
            renderMenu()
            return
        }

        when (row.id) {
            "cam_source" -> {
                if (uiState.isRecording) {
                    showBanner("Stop recording first")
                    return
                }
                val nextFake = !uiState.useFakeCamera
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_FAKE_MODE, nextFake)
                    .apply()
                uiState = uiState.copy(useFakeCamera = nextFake, cameraStarting = true)
                setupTextureAndOpenCamera()
            }
            "cam_id" -> {
                if (uiState.isRecording) {
                    showBanner("Stop recording first")
                    return
                }
                val rawPills = uiState.lensPills.filter { it.hasRaw }
                if (rawPills.size > 1 && !uiState.useFakeCamera) {
                    val idx = rawPills.indexOfFirst { it.cameraId == uiState.cameraId }.let { if (it < 0) 0 else it }
                    val next = rawPills[(idx + 1) % rawPills.size]
                    switchToCameraSensor(next.cameraId, badgeText = next.detailBadge)
                }
            }
            "cam_raw_mode" -> {
                val cam = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
                val formats = cam?.rawFormatsAndSizes?.map { it.formatName }?.distinct().orEmpty()
                val nextBpp = when (uiState.bitsPerPixel) {
                    10 -> if (formats.contains("RAW12")) 12 else if (formats.contains("RAW_SENSOR")) 16 else 10
                    12 -> if (formats.contains("RAW_SENSOR")) 16 else 10
                    else -> 10
                }
                if (nextBpp != uiState.bitsPerPixel && !uiState.useFakeCamera) {
                    captureAndHoldBlurredPreview()
                    uiState = uiState.copy(bitsPerPixel = nextBpp, rawFormatName = "RAW $nextBpp-bit", cameraStarting = true)
                    setupTextureAndOpenCamera()
                }
            }
            "cam_ae_lock" -> toggleAeLock()
            "cam_af_lock" -> toggleAfLock()
            "cam_ois" -> {
                val next = !uiState.oisEnabled
                runCatching {
                    nativeCamera?.setOIS(next)
                    nativeCamera?.activateCameraSettings()
                }
                uiState = uiState.copy(oisEnabled = next)
                hardwareCameraController?.updateControls(buildCameraControlParams(uiState))
            }
            "cam_sensor_crop" -> promptSelectSensorCropDialog()
            "cam_lock_orientation" -> toggleOrientationLock()
            "rec_crop" -> promptSelectCropPresetDialog()
            "rec_burn_crop" -> {
                uiState = uiState.copy(burnCropIntoExport = !uiState.burnCropIntoExport)
                persistMonitoringPrefs()
                syncCinemaSnapshotToNative(uiState)
            }
            "cam_photo_format" -> {
                val values = PhotoOutputFormat.entries
                val next = values[(values.indexOf(uiState.photoOutputFormat) + 1) % values.size]
                uiState = uiState.copy(photoOutputFormat = next)
                persistMonitoringPrefs()
            }
            "cam_photo_burst" -> cyclePhotoBurstCount()
            "cam_photo_timer" -> togglePhotoTimer()
            "cam_log_encoder" -> {
                val enc = capabilityReport?.featureGate?.logVideoEncoder
                showBanner(enc?.summaryLabel ?: "LOG encoder probe unavailable")
            }
            "cam_log_profile", "mon_curve" -> promptSelectLogProfileDialog()
            "cam_log_bitdepth" -> {
                val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
                val nextBd = if (uiState.logVideoBitDepth >= 10) 8 else 10
                if (encCap.isCodecSupported(uiState.logVideoCodec.id, nextBd)) {
                    val nextCodec = if (nextBd == 8 && uiState.logVideoCodec == LogVideoCodec.HEVC_MAIN10) {
                        LogVideoCodec.HEVC_8
                    } else if (nextBd == 10 && uiState.logVideoCodec == LogVideoCodec.HEVC_8) {
                        LogVideoCodec.HEVC_MAIN10
                    } else {
                        uiState.logVideoCodec
                    }
                    uiState = uiState.copy(logVideoBitDepth = nextBd, logVideoCodec = nextCodec)
                    revalidateFpsForCurrentConfig()
                    persistMonitoringPrefs()
                } else {
                    showBanner("$nextBd-bit unsupported for ${uiState.logVideoCodec.label}")
                }
            }
            "rec_log_codec" -> promptSelectLogCodecDialog()
            "rec_log_container" -> {
                if (uiState.logVideoContainer == LogVideoContainer.MP4) {
                    val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
                    if (encCap.proresSupported || encCap.dnxhrSupported) {
                        uiState = uiState.copy(logVideoContainer = LogVideoContainer.MOV)
                        persistMonitoringPrefs()
                    } else {
                        showBanner("MOV container requires ProRes/DNxHR encoder (not present on this device)")
                    }
                } else {
                    uiState = uiState.copy(logVideoContainer = LogVideoContainer.MP4)
                    persistMonitoringPrefs()
                }
            }
            "rec_log_res" -> promptSelectLogResolutionDialog()
            "rec_log_bitrate" -> promptSelectLogBitrateDialog()
            "rec_raw_quality" -> promptSelectRawQualityDialog()
            "cam_color_chroma" -> promptColorSliderDialog(
                title = "Chroma",
                minVal = 0.0f,
                maxVal = 2.0f,
                current = uiState.colorChroma,
                defaultVal = 1.0f,
                format = { String.format(Locale.US, "%.2fx", it) },
                onChanged = { v ->
                    uiState = uiState.copy(colorChroma = v)
                    syncCinemaSnapshotToNative(uiState)
                    pushGlMonitoringState()
                    renderState()
                }
            )
            "cam_color_shadow" -> promptColorSliderDialog(
                title = "Shadow",
                minVal = -1.0f,
                maxVal = 1.0f,
                current = uiState.colorShadow,
                defaultVal = 0.0f,
                format = { String.format(Locale.US, "%+.2f", it) },
                onChanged = { v ->
                    uiState = uiState.copy(colorShadow = v)
                    syncCinemaSnapshotToNative(uiState)
                    pushGlMonitoringState()
                    renderState()
                }
            )
            "cam_color_magenta" -> promptColorSliderDialog(
                title = "Magenta Shift",
                minVal = -50.0f,
                maxVal = 50.0f,
                current = uiState.colorMagenta,
                defaultVal = 0.0f,
                format = { String.format(Locale.US, "%+d", it.roundToInt()) },
                onChanged = { v ->
                    uiState = uiState.copy(colorMagenta = v.roundToInt().toFloat())
                    syncCinemaSnapshotToNative(uiState)
                    pushGlMonitoringState()
                    renderState()
                }
            )
            "cam_monitor_rec709", "mon_rec709" -> {
                uiState = uiState.copy(monitorAsRec709 = !uiState.monitorAsRec709)
                persistMonitoringPrefs()
            }
            "rec_compression" -> {
                val next = !uiState.losslessCompression
                runCatching { nativeCamera?.setVideoLosslessCompression(next) }
                val syncedTier = when {
                    uiState.binEnabled -> RawQualityTier.LOW
                    next -> RawQualityTier.MEDIUM
                    else -> RawQualityTier.HIGH
                }
                uiState = uiState.copy(losslessCompression = next, rawQualityTier = syncedTier)
                persistMonitoringPrefs()
            }
            "rec_bin" -> {
                val next = !uiState.binEnabled
                runCatching { nativeCamera?.setVideoBin(next) }
                val syncedTier = when {
                    next -> RawQualityTier.LOW
                    uiState.losslessCompression -> RawQualityTier.MEDIUM
                    else -> RawQualityTier.HIGH
                }
                uiState = uiState.copy(binEnabled = next, rawQualityTier = syncedTier)
                persistMonitoringPrefs()
            }
            "rec_50hz_flicker" -> {
                uiState = uiState.copy(antiFlicker50HzEnabled = !uiState.antiFlicker50HzEnabled)
                persistMonitoringPrefs()
            }
            "rec_keep_burst" -> {
                uiState = uiState.copy(keepBurstFramesEnabled = !uiState.keepBurstFramesEnabled)
                persistMonitoringPrefs()
            }
            "rec_timecode" -> {
                val next = if (uiState.timecodeMode == TimecodeMode.TIME_OF_DAY) {
                    TimecodeMode.REC_RUN
                } else {
                    TimecodeMode.TIME_OF_DAY
                }
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_TIMECODE_MODE, next.name)
                    .apply()
                uiState = uiState.copy(timecodeMode = next)
            }
            "rec_storage" -> safeLaunch(safFolderPickerLauncher, safTreeUri, "Storage folder")
            "rec_benchmark" -> {
                runInBackground {
                    val dir = clipsDirOrFallback()
                    val speed = PreRecordChecker.benchmarkWriteSpeedMbPerSec(dir)
                    postToMainIfAlive {
                        showBanner(String.format(Locale.US, "Storage write speed: %.1f MB/s", speed))
                    }
                }
            }
            "rec_preset_save" -> promptSavePresetDialog()
            "rec_preset_load" -> promptLoadPresetDialog()
            "mon_lut" -> {
                if (!uiState.lutEnabled && customLut == null) {
                    loadBundledAssetLut("luts/Erebus_Cinema_Rec709.cube")
                }
                uiState = uiState.copy(lutEnabled = !uiState.lutEnabled)
                persistMonitoringPrefs()
            }
            "mon_lut_load" -> safeLaunch(customLutPickerLauncher, arrayOf("*/*"), "Import .cube LUT")
            "mon_histogram" -> {
                uiState = uiState.copy(histogramEnabled = !uiState.histogramEnabled)
                persistMonitoringPrefs()
            }
            "mon_waveform" -> {
                uiState = uiState.copy(waveformEnabled = !uiState.waveformEnabled)
                persistMonitoringPrefs()
            }
            "mon_false_colour" -> {
                uiState = uiState.copy(falseColourEnabled = !uiState.falseColourEnabled)
                persistMonitoringPrefs()
            }
            "mon_zebras" -> {
                val levels = listOf(0, 70, 80, 90, 95, 100)
                val nextIdx = (levels.indexOf(uiState.zebraThresholdPct) + 1) % levels.size
                uiState = uiState.copy(zebraThresholdPct = levels[nextIdx])
                persistMonitoringPrefs()
            }
            "mon_peaking" -> {
                uiState = uiState.copy(focusPeakingLevel = (uiState.focusPeakingLevel + 1) % 3)
                persistMonitoringPrefs()
            }
            "mon_guides" -> {
                val list = FrameGuide.entries
                uiState = uiState.copy(frameGuide = list[(list.indexOf(uiState.frameGuide) + 1) % list.size])
                persistMonitoringPrefs()
            }
            "mon_safe" -> {
                uiState = uiState.copy(safeAreaEnabled = !uiState.safeAreaEnabled)
                persistMonitoringPrefs()
            }
            "mon_clean" -> uiState = uiState.copy(cleanFeedEnabled = !uiState.cleanFeedEnabled, menuOpen = false, homeSheetKind = HomeSheetKind.NONE)
            "aud_enable" -> {
                if (!uiState.recordAudio && !hasRecordAudioPermission()) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    uiState = uiState.copy(recordAudio = !uiState.recordAudio)
                }
            }
            "aud_input" -> cycleAudioInputDevice()
            "aud_ui_sounds" -> {
                val next = !uiState.uiSoundsEnabled
                soundFx.enabled = next
                uiState = uiState.copy(uiSoundsEnabled = next)
                persistMonitoringPrefs()
            }
            "sys_gyro" -> uiState = uiState.copy(recordGyroGcsv = !uiState.recordGyroGcsv)
            "sys_clips" -> startActivity(Intent(this, ConvertVideoActivity::class.java))
            "sys_capture_report" -> {
                val next = !uiState.captureReportEnabled
                com.erebus.raw.logging.CaptureTrace.enabled = next
                uiState = uiState.copy(captureReportEnabled = next)
                persistMonitoringPrefs()
            }
            "sys_warmup_fixes" -> {
                val next = !uiState.warmupFixesEnabled
                com.erebus.raw.logging.CaptureTrace.warmupFixesEnabled = next
                uiState = uiState.copy(warmupFixesEnabled = next)
                persistMonitoringPrefs()
                applyWarmupFixesState()
            }
            "sys_export_logs" -> safeLaunch(exportLogsLauncher, "erebus_logs.txt", "Export logs")
            "sys_export_capture_report" -> safeLaunch(exportCaptureReportLauncher, "erebus_capture_reports.zip", "Export capture report")
            "sys_diagnostics" -> startActivity(Intent(this, DiagnosticsActivity::class.java))
            "sys_about" -> startActivity(Intent(this, AboutErebusActivity::class.java))
        }
        renderState()
        renderMenu()
    }

    private fun cycleAudioInputDevice() {
        val inputs = capabilityReport?.audioInputs ?: emptyList()
        if (inputs.isEmpty()) return
        val ids = listOf(-1 to "System Default") + inputs.map { it.id to "${it.productName} (${it.typeName})" }
        val idx = ids.indexOfFirst { it.first == uiState.selectedAudioDeviceId }.let { if (it < 0) 0 else it }
        val next = ids[(idx + 1) % ids.size]
        uiState = uiState.copy(selectedAudioDeviceId = next.first, selectedAudioDeviceName = next.second)
    }

    private fun startRecordingSession() {
        val cam = nativeCamera
        if (cam == null) {
            showBanner("Camera source not ready")
            return
        }
        if (uiState.useFakeCamera && !BuildConfig.DEBUG) {
            val msg = "NO RAW CAMERA – SIMULATED: Recording disabled outside debug builds"
            ErebusLogger.w(TAG, msg)
            showBanner(msg)
            return
        }

        val clipsDir = clipsDirOrFallback()
        if (!clipsDir.exists()) clipsDir.mkdirs()

        val check = PreRecordChecker.runLiveCheck(
            context = this,
            storageDir = clipsDir,
            width = uiState.width,
            height = uiState.height,
            bitsPerPixel = uiState.bitsPerPixel,
            fps = uiState.fps,
            compressionFactor = if (uiState.losslessCompression) 0.55 else 1.0,
            safTreeUri = safTreeUri
        )
        if (check.status == CheckStatus.BLOCKED) {
            val msg = check.blockers.firstOrNull() ?: "Recording blocked by pre-record check"
            ErebusLogger.w(TAG, "Recording blocked: $msg")
            showBanner(msg)
            return
        }
        if (check.warnings.isNotEmpty()) {
            showBanner(check.warnings.first())
        }

        val clipName = ClipNamer.nextClipName(this, existingDir = clipsDir)
        currentClipName = clipName

        val fds = openOutputFds(clipsDir, clipName)
        if (fds.first < 0) {
            showBanner("Failed creating clip output file descriptor")
            return
        }

        activeContainerFd = fds.first
        activeAudioFd = fds.second

        val recEpochMs = System.currentTimeMillis()
        val startTcFrames = if (uiState.timecodeMode == TimecodeMode.TIME_OF_DAY) {
            ExposureMath.timeOfDayStartFrames(recEpochMs, uiState.fps)
        } else {
            0L
        }
        val recCrop = activeSensorCropRect()
        val cropContainer = uiState.burnCropIntoExport && uiState.cropPreset != CropPreset.FULL &&
            (recCrop.left > 0 || recCrop.top > 0 || recCrop.width < uiState.width || recCrop.height < uiState.height)
        val streamW = if (cropContainer) (recCrop.width and 3.inv()).coerceAtLeast(16) else uiState.width
        val streamH = if (cropContainer) (recCrop.height and 1.inv()).coerceAtLeast(16) else uiState.height
        val clipStateSnapshot = if (cropContainer) uiState.copy(width = streamW, height = streamH) else uiState
        if (uiState.autoWb) {
            runCatching {
                cam.setAutoWbRecordingLock(true)
                cam.setAWBLock(true)
                cam.activateCameraSettings()
            }
            hardwareCameraController?.updateAutoWbRecordingLock(true, true)
        }
        val resolvedAutoAsShot = if (uiState.autoWb) {
            runCatching { cam.resolvedAsShotNeutral }.getOrNull()
        } else null
        val clipMetadata = ClipMetadata.fromUiState(
            clipName = clipName,
            state = clipStateSnapshot,
            recordedAtMs = recEpochMs,
            colorMatrices = activeColorMatrices(),
            startTimecodeFramesOverride = startTcFrames,
            screenOrientationName = currentScreenOrientation().name,
            effectiveRotationDeg = currentEffectiveRotationDeg(),
            resolvedAsShotOverride = resolvedAutoAsShot
        )
        runCatching {
            cam.setVideoBin(uiState.binEnabled)
            cam.setVideoLosslessCompression(uiState.losslessCompression)
            if (cropContainer) {
                cam.setVideoCropRegion(recCrop.left and 3.inv(), recCrop.top and 1.inv(), streamW, streamH)
            } else {
                cam.setVideoCropRegion(0, 0, 0, 0)
            }
        }
        syncOrientationToCamera()
        syncCinemaSnapshotToNative(uiState)
        runCatching {
            openSidecarOutputStream(clipsDir, "$clipName.json", "application/json")?.use {
                it.write(clipMetadata.toSidecarJson().toByteArray(Charsets.UTF_8))
            }
        }.onFailure { ErebusLogger.w(TAG, "Failed writing sidecar metadata: ${it.message}") }

        if (uiState.recordGyroGcsv) {
            val realtimeOk = uiState.useFakeCamera || (capabilityReport?.featureGate?.timestampRealtimeOk ?: false)
            if (!realtimeOk) {
                showBanner("WARNING: Camera timestamp source != REALTIME; .gcsv sync may drift")
            }
            runCatching {
                openSidecarOutputStream(clipsDir, "$clipName.gcsv", "text/csv")?.let { gcsvOut ->
                    gyroRecorder = GyroRecorder(this).also {
                        it.start(gcsvOut, realtimeOk, uiState.useFakeCamera)
                    }
                }
            }.onFailure { ErebusLogger.w(TAG, "Failed starting gyro recorder: ${it.message}") }
        }

        val audioDevice = if (uiState.recordAudio) uiState.selectedAudioDeviceId else -1
        val streamResult = runCatching {
            cam.streamToFileWithMetadata(
                intArrayOf(activeContainerFd),
                if (uiState.recordAudio) activeAudioFd else -1,
                audioDevice,
                2,
                clipMetadata.toExtraDataJson()
            )
        }
        val started = streamResult.getOrDefault(false)
        if (!started) {
            runCatching { gyroRecorder?.stop() }
            gyroRecorder = null
            if (activeContainerFd >= 0) {
                runCatching { ParcelFileDescriptor.adoptFd(activeContainerFd).close() }
                activeContainerFd = -1
            }
            if (activeAudioFd >= 0) {
                runCatching { ParcelFileDescriptor.adoptFd(activeAudioFd).close() }
                activeAudioFd = -1
            }
            val msg = streamResult.exceptionOrNull()?.message ?: "native stream rejected"
            ErebusLogger.e(TAG, "streamToFile failed for $clipName: $msg", streamResult.exceptionOrNull())
            showBanner("Failed starting native video stream")
            return
        }

        recordStartWallMs = recEpochMs
        uiState = uiState.copy(
            isRecording = true,
            activeRecordingMode = CaptureMode.RAW_VIDEO,
            logFallbackWarning = null,
            recordedFrames = 0L,
            recStartTimecodeFrames = startTcFrames,
            writtenFps = 0f,
            droppedFrames = 0,
            recordingBytesWritten = 0L,
            activeTile = null
        )
        ErebusLogger.i(TAG, "REC START RAW $clipName (${uiState.width}x${uiState.height} @ ${uiState.fps}p)")
        renderState()
    }

    private fun startNormalVideoSession() {
        if (nativeCamera == null && highSpeedSession == null) {
            showBanner("Camera source not ready")
            return
        }
        if (uiState.useFakeCamera && !BuildConfig.DEBUG) {
            val msg = "NO RAW CAMERA – SIMULATED: Recording disabled outside debug builds"
            ErebusLogger.w(TAG, msg)
            showBanner(msg)
            return
        }

        val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
        if (!encCap.h264Supported) {
            showBanner("H.264 encoder unavailable on this device")
            return
        }

        val clipsDir = clipsDirOrFallback()
        clipsDir.mkdirs()

        val effectiveRot = currentEffectiveRotationDeg()
        val (srcW, srcH, encRotForNamer) = if (uiState.burnCropIntoExport && uiState.cropPreset != CropPreset.FULL) {
            val (cw, ch) = CropGeometry.computeDisplayedCropDimensions(uiState.width, uiState.height, effectiveRot, uiState.cropPreset)
            Triple(cw, ch, 0)
        } else {
            Triple(uiState.width, uiState.height, effectiveRot)
        }
        val (encW, encH) = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = srcW,
            sensorHeight = srcH,
            effectiveRotationDeg = encRotForNamer,
            encoderMaxWidth = encCap.h264MaxWidth.coerceAtLeast(1920),
            encoderMaxHeight = encCap.h264MaxHeight.coerceAtLeast(1080),
            targetLongEdge = uiState.normalVideoResolution.targetLongEdge
        )

        val normalBpsOverride = LogVideoRecorder.estimateEncodedBytesPerSecond(
            w = encW,
            h = encH,
            fps = uiState.fps,
            requestedBitrateMbps = uiState.logVideoBitrate.mbps,
            includeAudio = uiState.recordAudio
        )
        val check = PreRecordChecker.runLiveCheck(
            context = this,
            storageDir = clipsDir,
            width = uiState.width,
            height = uiState.height,
            bitsPerPixel = 1,
            fps = uiState.fps,
            compressionFactor = 0.25,
            safTreeUri = safTreeUri,
            bytesPerSecondOverride = normalBpsOverride
        )
        if (check.status == CheckStatus.BLOCKED) {
            val msg = check.blockers.firstOrNull() ?: "Recording blocked by pre-record check"
            ErebusLogger.w(TAG, "NORMAL video blocked: $msg")
            showBanner(msg)
            return
        }

        val clipPrefix = ClipNamer.nextClipName(this, existingDir = clipsDir)
        currentClipName = clipPrefix
        beginVideoCaptureTrace(
            clipId = clipPrefix,
            resolution = "${encW}x${encH}",
            codecInfo = "h264 (8-bit)",
            hdrEnabled = false,
            filterOrLutId = if (uiState.normalFilterEnabled) uiState.selectedNormalFilterId else "standard",
            storageTarget = if (safTreeUri != null) "SAF" else "local"
        )
        com.erebus.raw.logging.CaptureTrace.mark("preRecordCheck.done")

        var pendingPfd: ParcelFileDescriptor? = null
        var safDoc: DocumentFile? = null
        var safRoot: DocumentFile? = null
        var localPendingFile: File? = null

        val pendingName = "${clipPrefix}_NORMAL_PENDING.mp4"
        val tree = safTreeUri
        if (tree != null) {
            safRoot = runCatching { DocumentFile.fromTreeUri(this, tree) }.getOrNull()
            if (safRoot != null && safRoot.exists() && safRoot.canWrite()) {
                safDoc = safRoot.createFile("video/mp4", pendingName)
                if (safDoc != null) {
                    pendingPfd = runCatching { contentResolver.openFileDescriptor(safDoc.uri, "rw") }.getOrNull()
                }
            }
        }
        if (pendingPfd == null) {
            safDoc = null
            safRoot = null
            localPendingFile = File(clipsDir, pendingName)
            pendingPfd = runCatching {
                ParcelFileDescriptor.open(
                    localPendingFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull()
        }
        if (pendingPfd == null) {
            showBanner("Failed creating NORMAL video output file")
            return
        }

        syncOrientationToCamera()
        syncCinemaSnapshotToNative(uiState)
        if (uiState.autoWb) {
            runCatching {
                nativeCamera?.setAutoWbRecordingLock(true)
                nativeCamera?.setAWBLock(true)
                nativeCamera?.activateCameraSettings()
            }
            hardwareCameraController?.updateAutoWbRecordingLock(true, true)
            updateHighSpeedSessionSettings(uiState, forceAwbLock = true)
        }
        pushGlMonitoringState()

        val recorder = LogVideoRecorder()
        val startResult = runCatching {
            recorder.start(
                context = this,
                pfd = pendingPfd,
                capability = encCap,
                width = encW,
                height = encH,
                fps = uiState.fps,
                curve = PreviewCurve.REC709,
                recordAudio = uiState.recordAudio,
                audioDeviceId = uiState.selectedAudioDeviceId,
                codecId = LogVideoCodec.H264_8.id,
                requestedBitDepth = 8,
                requestedBitrateMbps = uiState.logVideoBitrate.mbps,
                allowFallback = false
            )
        }.onFailure { err ->
            ErebusLogger.e(TAG, "NORMAL video start failed: ${err.message}", err)
            runCatching { recorder.stop() }
            runCatching { pendingPfd.close() }
            runCatching { localPendingFile?.delete() }
            runCatching { safDoc?.delete() }
            showBanner("NORMAL video error: ${err.message ?: "H.264 encoder unavailable"}")
        }.getOrNull() ?: return

        val (stem, videoFilename, jsonFilename) = LogVideoNamer.buildNormalFilenames(clipPrefix)
        currentClipName = stem
        logVideoRecorder = recorder
        logVideoPendingFile = localPendingFile
        logVideoSafDoc = safDoc
        logVideoSafDir = safRoot
        logVideoTargetFilename = videoFilename
        logVideoJsonFilename = jsonFilename

        val recEpochMs = System.currentTimeMillis()
        val startTcFrames = if (uiState.timecodeMode == TimecodeMode.TIME_OF_DAY) {
            ExposureMath.timeOfDayStartFrames(recEpochMs, uiState.fps)
        } else 0L
        val filterLabel = when {
            uiState.normalFilterEnabled -> PhotoFilterCatalog.findById(uiState.selectedNormalFilterId).shortName
            uiState.lutEnabled && uiState.lutName != "OFF" -> uiState.lutName
            else -> "Standard"
        }

        if (uiState.recordAudio && !startResult.audioActive) {
            showBanner("Microphone unavailable – recording without audio")
        }
        // Attach GL encoder sink immediately after recorder.start() for fastest first frame.
        glRenderer?.attachEncoderSink(
            EncoderSurfaceSink(
                surface = startResult.inputSurface,
                width = encW,
                height = encH,
                rotationDeg = effectiveRot,
                startMonoNs = startResult.startMonoNs,
                targetFps = ExposureMath.exactFpsValue(uiState.fps),
                bitDepth = 8,
                codecName = startResult.codecName,
                onFrameEncoded = { recorder.noteFrameSubmitted() }
            ),
            glSurfaceView
        )
        com.erebus.raw.logging.CaptureTrace.mark("sink.attached")

        val sidecarStateSnap = uiState.copy(previewCurve = PreviewCurve.REC709)
        val sidecarCrop = activeSensorCropRect()
        val sidecarOrient = currentScreenOrientation().name
        val recordGyroNow = uiState.recordGyroGcsv
        val realtimeOk = uiState.useFakeCamera || (capabilityReport?.featureGate?.timestampRealtimeOk ?: false)
        val fakeCamNow = uiState.useFakeCamera
        runInBackground {
            val sidecar = LogVideoNamer.buildSidecar(
                clipStem = stem,
                videoFilename = videoFilename,
                state = sidecarStateSnap,
                codecMime = startResult.codecMime,
                codecName = startResult.codecName,
                bitDepth = 8,
                fallbackUsed = startResult.fallbackUsed,
                fallbackReason = startResult.fallbackReason,
                claimedColorStandard = startResult.claimedColorStandard,
                claimedColorTransfer = startResult.claimedColorTransfer,
                width = encW,
                height = encH,
                cropRect = sidecarCrop,
                screenOrientation = sidecarOrient
            ).copy(logCurveLabel = filterLabel)
            val jsonText = sidecar.toJsonString().replace("\"mode\": \"LOG_VIDEO\"", "\"mode\": \"NORMAL\"")
            logVideoSidecarJson = jsonText
            runCatching {
                openSidecarOutputStream(clipsDir, jsonFilename, "application/json")?.use {
                    it.write(jsonText.toByteArray(Charsets.UTF_8))
                }
                com.erebus.raw.logging.CaptureTrace.mark("sidecar.written")
            }.onFailure { ErebusLogger.w(TAG, "Failed writing NORMAL sidecar JSON: ${it.message}") }

            if (recordGyroNow && logVideoRecorder === recorder) {
                runCatching {
                    openSidecarOutputStream(clipsDir, "$stem.gcsv", "text/csv")?.let { gcsvOut ->
                        gyroRecorder = GyroRecorder(this).also {
                            it.start(gcsvOut, realtimeOk, fakeCamNow)
                        }
                    }
                }.onFailure { ErebusLogger.w(TAG, "Failed starting gyro recorder for NORMAL: ${it.message}") }
            }
        }

        recordStartWallMs = recEpochMs
        uiState = uiState.copy(
            isRecording = true,
            activeRecordingMode = CaptureMode.NORMAL,
            logFallbackWarning = null,
            recordedFrames = 0L,
            recStartTimecodeFrames = startTcFrames,
            writtenFps = 0f,
            droppedFrames = 0,
            recordingBytesWritten = 0L,
            activeTile = null
        )
        ErebusLogger.i(TAG, "REC START NORMAL $videoFilename (${encW}x${encH} @ ${uiState.fps}p filter=$filterLabel)")
        renderState()
    }

    private var glAdpfSession: Any? = null

    private fun applyWarmupFixesState() {
        val isVideoMode = uiState.captureMode != CaptureMode.RAW_PHOTO
        if (!uiState.warmupFixesEnabled || !isVideoMode) {
            releaseWarmupResources()
            return
        }
        val want10Bit = (uiState.captureMode == CaptureMode.APPLE && uiState.appleHdrEnabled) ||
            (uiState.captureMode == CaptureMode.LOG_VIDEO && uiState.logVideoBitDepth >= 10)
        if (uiState.captureMode == CaptureMode.APPLE || uiState.captureMode == CaptureMode.LOG_VIDEO || uiState.captureMode == CaptureMode.NORMAL) {
            glRenderer?.requestPrewarmEncoderGl(want10Bit)
            glSurfaceView?.requestRender()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (glAdpfSession == null) {
                val phm = getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? android.os.PerformanceHintManager
                val targetNs = (1_000_000_000.0 / uiState.fps.coerceAtLeast(24.0)).toLong()
                val tids = intArrayOf(android.os.Process.myTid())
                glAdpfSession = runCatching { phm?.createHintSession(tids, targetNs) }.getOrNull()
                glRenderer?.attachAdpfSession(glAdpfSession, targetNs)
            }
        }
    }

    private fun releaseWarmupResources() {
        glRenderer?.requestReleasePrewarmedEncoderGl()
        glRenderer?.attachAdpfSession(null, 33_333_333L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (glAdpfSession as? android.os.PerformanceHintManager.Session)?.let { s ->
                runCatching { s.close() }
            }
        }
        glAdpfSession = null
    }

    private fun beginVideoCaptureTrace(
        clipId: String,
        resolution: String,
        codecInfo: String,
        hdrEnabled: Boolean,
        filterOrLutId: String,
        storageTarget: String
    ) {
        com.erebus.raw.logging.CaptureTrace.begin(
            kind = "video",
            modeName = uiState.captureMode.name,
            clipId = clipId,
            appVersion = BuildConfig.VERSION_NAME,
            buildType = BuildConfig.BUILD_TYPE,
            cameraId = uiState.cameraId,
            physicalId = "",
            resolution = resolution,
            targetFps = uiState.fps,
            codecInfo = codecInfo,
            hdrEnabled = hdrEnabled,
            filterOrLutId = filterOrLutId,
            storageTarget = storageTarget,
            audioEnabled = uiState.recordAudio
        )
    }

    private fun startAppleVideoSession(forceSdrFallback: Boolean = false) {
        if (nativeCamera == null && highSpeedSession == null) {
            showBanner("Camera source not ready")
            return
        }
        if (uiState.useFakeCamera && !BuildConfig.DEBUG) {
            val msg = "NO RAW CAMERA – SIMULATED: Recording disabled outside debug builds"
            ErebusLogger.w(TAG, msg)
            showBanner(msg)
            return
        }

        val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
        val trueHlg10 = isTrueHlg10SupportedForActiveCamera(encCap = encCap)
        var useHdr = uiState.appleHdrEnabled && !forceSdrFallback
        if (useHdr && !trueHlg10) {
            useHdr = false
            uiState = uiState.copy(appleHdrEnabled = false)
            persistMonitoringPrefs()
            showBanner("HLG10 unavailable on this device, recording SDR")
        }
        if (!useHdr && !encCap.h264Supported) {
            showBanner("H.264 encoder unavailable on this device")
            return
        }

        val clipsDir = clipsDirOrFallback()
        clipsDir.mkdirs()

        val effectiveRot = currentEffectiveRotationDeg()
        val appleCrop = appleCropPresetForOrientation(effectiveRot)
        val (cw, ch) = CropGeometry.computeDisplayedCropDimensions(uiState.width, uiState.height, effectiveRot, appleCrop)
        val srcW = cw
        val srcH = ch
        val encRotForNamer = 0
        val encMaxW = if (useHdr) encCap.hevcMaxWidth.coerceAtLeast(1920) else encCap.h264MaxWidth.coerceAtLeast(1920)
        val encMaxH = if (useHdr) encCap.hevcMaxHeight.coerceAtLeast(1080) else encCap.h264MaxHeight.coerceAtLeast(1080)
        val (encW, encH) = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = srcW,
            sensorHeight = srcH,
            effectiveRotationDeg = encRotForNamer,
            encoderMaxWidth = encMaxW,
            encoderMaxHeight = encMaxH,
            targetLongEdge = uiState.appleVideoResolution.targetLongEdge
        )

        val is4k = uiState.appleVideoResolution == NormalVideoResolution.UHD_4K
        val bitrateMbps = if (useHdr) {
            if (is4k) 65 else 30
        } else {
            if (is4k) 50 else 22
        }
        val bpsOverride = LogVideoRecorder.estimateEncodedBytesPerSecond(
            w = encW,
            h = encH,
            fps = uiState.fps,
            requestedBitrateMbps = bitrateMbps,
            includeAudio = uiState.recordAudio
        )
        val check = PreRecordChecker.runLiveCheck(
            context = this,
            storageDir = clipsDir,
            width = uiState.width,
            height = uiState.height,
            bitsPerPixel = 1,
            fps = uiState.fps,
            compressionFactor = 0.25,
            safTreeUri = safTreeUri,
            bytesPerSecondOverride = bpsOverride
        )
        if (check.status == CheckStatus.BLOCKED) {
            val msg = check.blockers.firstOrNull() ?: "Recording blocked by pre-record check"
            ErebusLogger.w(TAG, "APPLE video blocked: $msg")
            showBanner(msg)
            return
        }

        val clipPrefix = ClipNamer.nextClipName(this, existingDir = clipsDir)
        currentClipName = clipPrefix
        beginVideoCaptureTrace(
            clipId = clipPrefix,
            resolution = "${encW}x${encH}",
            codecInfo = "${if (useHdr) "hevc10" else "h264"} (${bitrateMbps}Mbps)",
            hdrEnabled = useHdr,
            filterOrLutId = uiState.appleLookPreset.id,
            storageTarget = if (safTreeUri != null) "SAF" else "local"
        )
        com.erebus.raw.logging.CaptureTrace.mark("preRecordCheck.done")

        var pendingPfd: ParcelFileDescriptor? = null
        var safDoc: DocumentFile? = null
        var safRoot: DocumentFile? = null
        var localPendingFile: File? = null

        val pendingName = "${clipPrefix}_APPLE_PENDING.mp4"
        val tree = safTreeUri
        if (tree != null) {
            safRoot = runCatching { DocumentFile.fromTreeUri(this, tree) }.getOrNull()
            if (safRoot != null && safRoot.exists() && safRoot.canWrite()) {
                safDoc = safRoot.createFile("video/mp4", pendingName)
                if (safDoc != null) {
                    pendingPfd = runCatching { contentResolver.openFileDescriptor(safDoc.uri, "rw") }.getOrNull()
                }
            }
        }
        if (pendingPfd == null) {
            safDoc = null
            safRoot = null
            localPendingFile = File(clipsDir, pendingName)
            pendingPfd = runCatching {
                ParcelFileDescriptor.open(
                    localPendingFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull()
        }
        if (pendingPfd == null) {
            showBanner("Cannot open output MP4 file")
            com.erebus.raw.logging.CaptureTrace.end("open_fd_failed")
            return
        }
        com.erebus.raw.logging.CaptureTrace.mark("outputFds.opened")

        if (uiState.autoWb) {
            hardwareCameraController?.updateAutoWbRecordingLock(true, true)
        }
        pushGlMonitoringState()

        val recorder = LogVideoRecorder()
        val encodeCurve = if (useHdr) PreviewCurve.HLG else PreviewCurve.REC709
        val encodeCodecId = if (useHdr) "hevc10" else "h264"
        val encodeBitDepth = if (useHdr) 10 else 8
        val startResult = runCatching {
            recorder.start(
                context = this,
                pfd = pendingPfd,
                capability = encCap,
                width = encW,
                height = encH,
                fps = uiState.fps,
                curve = encodeCurve,
                recordAudio = uiState.recordAudio,
                audioDeviceId = uiState.selectedAudioDeviceId,
                codecId = encodeCodecId,
                requestedBitDepth = encodeBitDepth,
                requestedBitrateMbps = bitrateMbps,
                allowFallback = false
            )
        }.getOrElse { err ->
            runCatching { recorder.stop() }
            runCatching { pendingPfd.close() }
            runCatching { safDoc?.delete() }
            runCatching { localPendingFile?.delete() }
            if (useHdr && !forceSdrFallback && encCap.h264Supported) {
                ErebusLogger.e(TAG, "APPLE HDR encoder start failed (${err.message}); falling back to SDR", err)
                uiState = uiState.copy(appleHdrEnabled = false)
                persistMonitoringPrefs()
                showBanner("HDR not supported, recording SDR")
                startAppleVideoSession(forceSdrFallback = true)
            } else {
                showBanner("APPLE video error: ${err.message ?: "Encoder unavailable"}")
            }
            return
        }

        val (stem, videoFilename, jsonFilename) = LogVideoNamer.buildAppleFilenames(clipPrefix, useHdr && trueHlg10)
        if (uiState.recordAudio && !startResult.audioActive) {
            showBanner("Microphone unavailable – recording without audio")
        }
        currentClipName = stem
        logVideoRecorder = recorder
        logVideoPendingFile = localPendingFile
        logVideoSafDoc = safDoc
        logVideoSafDir = safRoot
        logVideoTargetFilename = videoFilename
        logVideoJsonFilename = jsonFilename

        val recEpochMs = System.currentTimeMillis()
        val startTcFrames = if (uiState.timecodeMode == TimecodeMode.TIME_OF_DAY) {
            ExposureMath.timeOfDayStartFrames(recEpochMs, uiState.fps)
        } else 0L

        // Attach the GL encoder sink IMMEDIATELY after recorder.start() so encoding begins
        // without waiting on sidecar JSON disk I/O or IMU sensor registration.
        glRenderer?.attachEncoderSink(
            EncoderSurfaceSink(
                surface = startResult.inputSurface,
                width = encW,
                height = encH,
                rotationDeg = effectiveRot,
                startMonoNs = startResult.startMonoNs,
                targetFps = ExposureMath.exactFpsValue(uiState.fps),
                bitDepth = encodeBitDepth,
                codecName = startResult.codecName,
                onSurfaceSetupFailed = { reason ->
                    ErebusLogger.e(TAG, "APPLE encoder EGL setup failed (useHdr=$useHdr): $reason")
                    postToMainIfAlive {
                        if (uiState.isRecording && uiState.activeRecordingMode == CaptureMode.APPLE && logVideoRecorder === recorder) {
                            glRenderer?.detachEncoderSink(glSurfaceView)
                            runCatching { gyroRecorder?.stop() }
                            gyroRecorder = null
                            runCatching { recorder.stop() }
                            logVideoRecorder = null
                            runCatching { localPendingFile?.delete() }
                            runCatching { safDoc?.delete() }
                            runCatching { File(clipsDir, jsonFilename).delete() }
                            runCatching { File(clipsDir, "$stem.gcsv").delete() }
                            logVideoPendingFile = null
                            logVideoSafDoc = null
                            logVideoSafDir = null
                            logVideoTargetFilename = null
                            logVideoJsonFilename = null
                            uiState = uiState.copy(isRecording = false, activeRecordingMode = null)
                            if (useHdr && !forceSdrFallback && encCap.h264Supported) {
                                uiState = uiState.copy(appleHdrEnabled = false)
                                persistMonitoringPrefs()
                                showBanner("HDR not supported, recording SDR")
                                renderState()
                                startAppleVideoSession(forceSdrFallback = true)
                            } else {
                                showBanner("Encoder setup failed: $reason")
                                renderState()
                            }
                        }
                    }
                },
                onFrameEncoded = { recorder.noteFrameSubmitted() }
            ),
            glSurfaceView
        )
        com.erebus.raw.logging.CaptureTrace.mark("sink.attached")

        // Write sidecar JSON & start IMU capture off the critical REC-to-first-frame path.
        val sidecarStateSnap = uiState.copy(previewCurve = encodeCurve)
        val sidecarCrop = activeSensorCropRect()
        val sidecarOrient = currentScreenOrientation().name
        val recordGyroNow = uiState.recordGyroGcsv
        val realtimeOk = uiState.useFakeCamera || (capabilityReport?.featureGate?.timestampRealtimeOk ?: false)
        val fakeCamNow = uiState.useFakeCamera
        runInBackground {
            val sidecar = LogVideoNamer.buildSidecar(
                clipStem = stem,
                videoFilename = videoFilename,
                state = sidecarStateSnap,
                codecMime = startResult.codecMime,
                codecName = startResult.codecName,
                bitDepth = startResult.bitDepth,
                fallbackUsed = startResult.fallbackUsed,
                fallbackReason = startResult.fallbackReason,
                claimedColorStandard = startResult.claimedColorStandard,
                claimedColorTransfer = startResult.claimedColorTransfer,
                width = encW,
                height = encH,
                cropRect = sidecarCrop,
                screenOrientation = sidecarOrient
            ).copy(logCurveLabel = if (useHdr) "HLG 10-bit" else "SDR")
            val jsonText = sidecar.toJsonString().replace("\"mode\": \"LOG_VIDEO\"", "\"mode\": \"APPLE\"")
            logVideoSidecarJson = jsonText
            runCatching {
                openSidecarOutputStream(clipsDir, jsonFilename, "application/json")?.use {
                    it.write(jsonText.toByteArray(Charsets.UTF_8))
                }
                com.erebus.raw.logging.CaptureTrace.mark("sidecar.written")
            }.onFailure { ErebusLogger.w(TAG, "Failed writing APPLE sidecar JSON: ${it.message}") }

            if (recordGyroNow && logVideoRecorder === recorder) {
                runCatching {
                    openSidecarOutputStream(clipsDir, "$stem.gcsv", "text/csv")?.let { gcsvOut ->
                        gyroRecorder = GyroRecorder(this).also {
                            it.start(gcsvOut, realtimeOk, fakeCamNow)
                        }
                    }
                }.onFailure { ErebusLogger.w(TAG, "Failed starting gyro recorder for APPLE: ${it.message}") }
            }
        }

        recordStartWallMs = recEpochMs
        uiState = uiState.copy(
            isRecording = true,
            activeRecordingMode = CaptureMode.APPLE,
            logFallbackWarning = null,
            recordedFrames = 0L,
            recStartTimecodeFrames = startTcFrames,
            writtenFps = 0f,
            droppedFrames = 0,
            recordingBytesWritten = 0L,
            activeTile = null
        )
        ErebusLogger.i(TAG, "REC START APPLE $videoFilename (${encW}x${encH} @ ${uiState.fps}p hdr=$useHdr preset=${uiState.appleLookPreset.label})")
        renderState()
    }

    private fun startLogVideoSession() {
        if (nativeCamera == null && highSpeedSession == null) {
            showBanner("Camera source not ready")
            return
        }
        if (uiState.useFakeCamera && !BuildConfig.DEBUG) {
            val msg = "NO RAW CAMERA – SIMULATED: Recording disabled outside debug builds"
            ErebusLogger.w(TAG, msg)
            showBanner(msg)
            return
        }

        val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
        if (!encCap.logVideoSupported) {
            val reason = capabilityReport?.featureGate?.disabledReasons?.get("log_video")
                ?: "No hardware/software Surface video encoder available"
            ErebusLogger.w(TAG, "LOG VIDEO unsupported: $reason")
            showBanner(reason)
            return
        }
        val reqCodec = uiState.logVideoCodec
        val reqBitDepth = uiState.logVideoBitDepth
        if (!encCap.isCodecSupported(reqCodec.id, reqBitDepth)) {
            val reason = "${reqCodec.label} ${reqBitDepth}-bit is not supported by this device encoder"
            ErebusLogger.w(TAG, "LOG VIDEO blocked (no silent fallback): $reason")
            showBanner(reason)
            return
        }

        val clipsDir = clipsDirOrFallback()
        if (!clipsDir.exists()) clipsDir.mkdirs()

        val maxEncW = if (reqBitDepth >= 10 || reqCodec == LogVideoCodec.HEVC_MAIN10 || reqCodec == LogVideoCodec.HEVC_8) {
            encCap.hevcMaxWidth
        } else {
            encCap.h264MaxWidth
        }
        val maxEncH = if (reqBitDepth >= 10 || reqCodec == LogVideoCodec.HEVC_MAIN10 || reqCodec == LogVideoCodec.HEVC_8) {
            encCap.hevcMaxHeight
        } else {
            encCap.h264MaxHeight
        }
        val effectiveRot = currentEffectiveRotationDeg()
        val cropRect = activeSensorCropRect()
        val (srcLogW, srcLogH, encRotForNamer) = if (uiState.burnCropIntoExport && uiState.cropPreset != CropPreset.FULL) {
            val (cw, ch) = CropGeometry.computeDisplayedCropDimensions(uiState.width, uiState.height, effectiveRot, uiState.cropPreset)
            Triple(cw, ch, 0)
        } else {
            Triple(uiState.width, uiState.height, effectiveRot)
        }
        val targetEdge = if (uiState.logVideoResolution == LogVideoResolution.FULL_SENSOR) {
            maxOf(srcLogW, srcLogH)
        } else {
            uiState.logVideoResolution.targetLongEdge
        }
        val (encW, encH) = LogVideoNamer.chooseEncodeDimensions(
            sensorWidth = srcLogW,
            sensorHeight = srcLogH,
            effectiveRotationDeg = encRotForNamer,
            encoderMaxWidth = maxEncW,
            encoderMaxHeight = maxEncH,
            targetLongEdge = targetEdge
        )

        val logBpsOverride = LogVideoRecorder.estimateEncodedBytesPerSecond(
            w = encW,
            h = encH,
            fps = uiState.fps,
            requestedBitrateMbps = uiState.logVideoBitrate.mbps,
            includeAudio = uiState.recordAudio
        )
        val check = PreRecordChecker.runLiveCheck(
            context = this,
            storageDir = clipsDir,
            width = uiState.width,
            height = uiState.height,
            bitsPerPixel = if (reqBitDepth >= 10) 2 else 1,
            fps = uiState.fps,
            compressionFactor = 0.25,
            safTreeUri = safTreeUri,
            bytesPerSecondOverride = logBpsOverride
        )
        if (check.status == CheckStatus.BLOCKED) {
            val msg = check.blockers.firstOrNull() ?: "Recording blocked by pre-record check"
            ErebusLogger.w(TAG, "LOG VIDEO blocked: $msg")
            showBanner(msg)
            return
        }

        val clipPrefix = ClipNamer.nextClipName(this, existingDir = clipsDir)
        currentClipName = clipPrefix
        beginVideoCaptureTrace(
            clipId = clipPrefix,
            resolution = "${encW}x${encH}",
            codecInfo = "${uiState.logVideoCodec.id} (${uiState.logVideoBitDepth}-bit, ${uiState.logVideoBitrate.label})",
            hdrEnabled = uiState.logVideoBitDepth >= 10,
            filterOrLutId = uiState.previewCurve.name,
            storageTarget = if (safTreeUri != null) "SAF" else "local"
        )
        com.erebus.raw.logging.CaptureTrace.mark("preRecordCheck.done")

        var pendingPfd: ParcelFileDescriptor? = null
        var safDoc: DocumentFile? = null
        var safRoot: DocumentFile? = null
        var localPendingFile: File? = null

        val pendingName = "${clipPrefix}_LOG_PENDING.mp4"
        val tree = safTreeUri
        if (tree != null) {
            safRoot = runCatching { DocumentFile.fromTreeUri(this, tree) }.getOrNull()
            if (safRoot != null && safRoot.exists() && safRoot.canWrite()) {
                safDoc = safRoot.createFile("video/mp4", pendingName)
                if (safDoc != null) {
                    pendingPfd = runCatching { contentResolver.openFileDescriptor(safDoc.uri, "rw") }.getOrNull()
                }
            }
        }
        if (pendingPfd == null) {
            safDoc = null
            safRoot = null
            localPendingFile = File(clipsDir, pendingName)
            pendingPfd = runCatching {
                ParcelFileDescriptor.open(
                    localPendingFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull()
        }

        if (pendingPfd == null) {
            showBanner("Failed creating LOG VIDEO output file")
            return
        }

        syncOrientationToCamera()
        syncCinemaSnapshotToNative(uiState)
        if (uiState.autoWb) {
            runCatching {
                nativeCamera?.setAutoWbRecordingLock(true)
                nativeCamera?.setAWBLock(true)
                nativeCamera?.activateCameraSettings()
            }
            hardwareCameraController?.updateAutoWbRecordingLock(true, true)
            updateHighSpeedSessionSettings(uiState, forceAwbLock = true)
        }
        pushGlMonitoringState()

        val recorder = LogVideoRecorder()
        val startResult = runCatching {
            recorder.start(
                context = this,
                pfd = pendingPfd,
                capability = encCap,
                width = encW,
                height = encH,
                fps = uiState.fps,
                curve = uiState.previewCurve,
                recordAudio = uiState.recordAudio,
                audioDeviceId = uiState.selectedAudioDeviceId,
                codecId = reqCodec.id,
                requestedBitDepth = reqBitDepth,
                requestedBitrateMbps = uiState.logVideoBitrate.mbps,
                allowFallback = false
            )
        }.onFailure { err ->
            ErebusLogger.e(TAG, "LOG VIDEO start failed: ${err.message}", err)
            runCatching { recorder.stop() }
            runCatching { pendingPfd.close() }
            runCatching { localPendingFile?.delete() }
            runCatching { safDoc?.delete() }
            showBanner("LOG VIDEO error: ${err.message ?: "encoder unavailable"}")
        }.getOrNull() ?: return

        val (stem, videoFilename, jsonFilename) = LogVideoNamer.buildBaseAndFilenames(
            clipPrefix = clipPrefix,
            curveToken = uiState.previewCurve.label,
            bitDepth = startResult.bitDepth,
            codecMime = startResult.codecMime
        )
        currentClipName = stem
        logVideoRecorder = recorder
        logVideoPendingFile = localPendingFile
        logVideoSafDoc = safDoc
        logVideoSafDir = safRoot
        logVideoTargetFilename = videoFilename
        logVideoJsonFilename = jsonFilename

        val recEpochMs = System.currentTimeMillis()
        val startTcFrames = if (uiState.timecodeMode == TimecodeMode.TIME_OF_DAY) {
            ExposureMath.timeOfDayStartFrames(recEpochMs, uiState.fps)
        } else {
            0L
        }

        if (uiState.recordAudio && !startResult.audioActive) {
            showBanner("Microphone unavailable – recording without audio")
        }
        // Attach GL encoder sink immediately after recorder.start() for fastest first frame.
        glRenderer?.attachEncoderSink(
            EncoderSurfaceSink(
                surface = startResult.inputSurface,
                width = encW,
                height = encH,
                rotationDeg = effectiveRot,
                startMonoNs = startResult.startMonoNs,
                targetFps = ExposureMath.exactFpsValue(uiState.fps),
                bitDepth = startResult.bitDepth,
                codecName = startResult.codecName,
                onFrameEncoded = { recorder.noteFrameSubmitted() }
            ),
            glSurfaceView
        )
        com.erebus.raw.logging.CaptureTrace.mark("sink.attached")

        val sidecarStateSnap = uiState
        val sidecarOrient = currentScreenOrientation().name
        val recordGyroNow = uiState.recordGyroGcsv
        val realtimeOk = uiState.useFakeCamera || (capabilityReport?.featureGate?.timestampRealtimeOk ?: false)
        val fakeCamNow = uiState.useFakeCamera
        runInBackground {
            val sidecar = LogVideoNamer.buildSidecar(
                clipStem = stem,
                videoFilename = videoFilename,
                state = sidecarStateSnap,
                codecMime = startResult.codecMime,
                codecName = startResult.codecName,
                bitDepth = startResult.bitDepth,
                fallbackUsed = startResult.fallbackUsed,
                fallbackReason = startResult.fallbackReason,
                claimedColorStandard = startResult.claimedColorStandard,
                claimedColorTransfer = startResult.claimedColorTransfer,
                width = encW,
                height = encH,
                cropRect = cropRect,
                screenOrientation = sidecarOrient,
                recordedAtMs = recEpochMs
            )
            val sidecarJson = sidecar.toJsonString()
            logVideoSidecarJson = sidecarJson
            runCatching {
                openSidecarOutputStream(clipsDir, jsonFilename, "application/json")?.use {
                    it.write(sidecarJson.toByteArray(Charsets.UTF_8))
                }
                com.erebus.raw.logging.CaptureTrace.mark("sidecar.written")
            }.onFailure { ErebusLogger.w(TAG, "Failed writing LOG sidecar: ${it.message}") }

            if (recordGyroNow && logVideoRecorder === recorder) {
                runCatching {
                    openSidecarOutputStream(clipsDir, "$stem.gcsv", "text/csv")?.let { gcsvOut ->
                        gyroRecorder = GyroRecorder(this).also {
                            it.start(gcsvOut, realtimeOk, fakeCamNow)
                        }
                    }
                }.onFailure { ErebusLogger.w(TAG, "Failed starting gyro recorder for LOG: ${it.message}") }
            }
        }

        val fallbackMsg = if (startResult.fallbackUsed) {
            startResult.fallbackReason ?: "Fallback to H.264 8-bit encoder"
        } else null
        if (fallbackMsg != null) {
            showBanner(fallbackMsg)
        }

        recordStartWallMs = recEpochMs
        uiState = uiState.copy(
            isRecording = true,
            activeRecordingMode = CaptureMode.LOG_VIDEO,
            logFallbackWarning = fallbackMsg,
            recordedFrames = 0L,
            recStartTimecodeFrames = startTcFrames,
            writtenFps = 0f,
            droppedFrames = 0,
            recordingBytesWritten = 0L,
            activeTile = null
        )
        ErebusLogger.i(TAG, "REC START LOG $videoFilename (${encW}x$encH @ ${uiState.fps}p fallback=${startResult.fallbackUsed})")
        renderState()
    }

    private fun cancelPendingPhotoTimer() {
        photoTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        photoTimerRunnable = null
        if (uiState.photoCapturing) {
            uiState = uiState.copy(photoCapturing = false)
            renderState()
        }
    }

    private fun cyclePhotoBurstCount() {
        val next = when (uiState.photoBurstCount) {
            1 -> 3
            3 -> 5
            else -> 1
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_PHOTO_BURST, next)
            .apply()
        uiState = uiState.copy(photoBurstCount = next)
        renderState()
        if (uiState.menuOpen) renderMenu()
        showBanner(if (next <= 1) "RAW Photo: Single shot" else "RAW Photo: Burst x$next")
    }

    private fun togglePhotoTimer() {
        val next = if (uiState.photoTimerSec > 0) 0 else 2
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_PHOTO_TIMER, next)
            .apply()
        uiState = uiState.copy(photoTimerSec = next)
        renderState()
        if (uiState.menuOpen) renderMenu()
        showBanner(if (next > 0) "RAW Photo timer: ${next}s" else "RAW Photo timer: OFF")
    }

    private fun triggerRawPhotoCapture() {
        val cam = nativeCamera
        if (cam == null) {
            showBanner("Camera source not ready")
            return
        }
        if (uiState.useFakeCamera && !BuildConfig.DEBUG) {
            val msg = "NO RAW CAMERA – SIMULATED: Capture disabled outside debug builds"
            ErebusLogger.w(TAG, msg)
            showBanner(msg)
            return
        }
        if (photoTimerRunnable != null) {
            cancelPendingPhotoTimer()
            showBanner("Photo timer cancelled")
            return
        }
        if (uiState.photoCapturing) return

        val timerSec = uiState.photoTimerSec
        if (timerSec > 0) {
            uiState = uiState.copy(photoCapturing = true)
            renderState()
            var remaining = timerSec
            showBanner("RAW Photo in ${remaining}s...")
            val ticker = object : Runnable {
                override fun run() {
                    if (isActivityStoppedOrDead()) return
                    remaining -= 1
                    if (remaining > 0) {
                        showBanner("RAW Photo in ${remaining}s...")
                        mainHandler.postDelayed(this, 1000L)
                    } else {
                        photoTimerRunnable = null
                        executeRawPhotoBurst(cam)
                    }
                }
            }
            photoTimerRunnable = ticker
            mainHandler.postDelayed(ticker, 1000L)
        } else {
            executeRawPhotoBurst(cam)
        }
    }

    private fun photoCaptureCropRect(state: CinemaUiState): CropRectPx {
        val base = activeSensorCropRect(state)
        val z = state.zoomRatio.coerceIn(1.0f, 5.0f)
        if (z <= 1.01f) return base
        val zw = (base.width / z).roundToInt().coerceAtLeast(16) and 1.inv()
        val zh = (base.height / z).roundToInt().coerceAtLeast(16) and 1.inv()
        val zl = (base.left + (base.width - zw) / 2) and 1.inv()
        val zt = (base.top + (base.height - zh) / 2) and 1.inv()
        return CropRectPx(zl, zt, zw, zh, base.preset)
    }

    private fun executeRawPhotoBurst(cam: NativeCamera) {
        if (uiState.photoResolutionMode != PhotoResolutionMode.SINGLE_12MP) {
            executeMultiFrameSuperResBurst(cam)
            return
        }
        val burstCount = uiState.photoBurstCount.coerceIn(1, 5)
        // Use fast uncompressed DNG writes for still captures so shutter turnaround stays sub-second (~50-180ms vs ~3s lossless JPEG encode)
        val enableCompression = false
        val applyFilmFilter = uiState.photoFilterEnabled
        val filterSpec = PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId)
        val outFormat = uiState.photoOutputFormat
        val photoZoomed = uiState.zoomRatio > 1.01f
        val needTempFlash = uiState.flashMode == FlashMode.ON && (currentCameraCapability()?.flashAvailable == true)
        syncOrientationToCamera()
        syncCinemaSnapshotToNative(uiState)
        if (photoZoomed) {
            val zCrop = photoCaptureCropRect(uiState)
            val effTint = (uiState.tint + uiState.colorMagenta).coerceIn(-100f, 100f)
            val matrices = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }?.colorMatrices
            val asShot = ExposureMath.kelvinAndTintToCameraAsShotNeutral(uiState.wbKelvin, effTint, matrices)
            runCatching {
                cam.setCinemaControlSnapshot(
                    !uiState.autoWb, uiState.wbKelvin, effTint, asShot[0], asShot[1], asShot[2],
                    uiState.shutterAngleDeg.toFloat(),
                    if (uiState.autoFocus && !uiState.afLocked) -1f else uiState.focusDistanceDiopters,
                    uiState.aeLocked, uiState.afLocked,
                    zCrop.left, zCrop.top, zCrop.width, zCrop.height, true
                )
            }
        }
        val screenOrient = currentScreenOrientation()
        uiState = uiState.copy(photoCapturing = true)
        renderState()
        com.erebus.raw.logging.CaptureTrace.begin(
            kind = "photo",
            modeName = uiState.captureMode.name,
            clipId = "photo_${System.currentTimeMillis()}",
            appVersion = BuildConfig.VERSION_NAME,
            buildType = BuildConfig.BUILD_TYPE,
            cameraId = uiState.cameraId,
            physicalId = "",
            resolution = "${uiState.width}x${uiState.height}",
            targetFps = uiState.fps,
            codecInfo = outFormat.name,
            hdrEnabled = uiState.photoHdrBracketEnabled,
            filterOrLutId = if (applyFilmFilter) filterSpec.id else "none",
            storageTarget = "MediaStore",
            audioEnabled = false
        )
        com.erebus.raw.logging.CaptureTrace.mark("request.submitted")

        runInBackground {
            if (needTempFlash) {
                hardwareCameraController?.updateControls(buildCameraControlParams(uiState).copy(flashTorchEnabled = true))
                Thread.sleep(180L)
            }
            val loadedLut = if (applyFilmFilter) PhotoFilterCatalog.getOrLoadLut(assets, filterSpec) else null
            val baseName = PhotoMediaStoreHelper.photoBaseName(System.currentTimeMillis())
            val savedNames = ArrayList<String>(burstCount)
            try {
            for (shotIdx in 0 until burstCount) {
                if (isActivityStoppedOrDead()) break
                val useLut = applyFilmFilter && loadedLut != null
                com.erebus.raw.logging.CaptureTrace.mark("process.start")
                val dngFilename = if (useLut) {
                    PhotoMediaStoreHelper.photoFilteredDngFilename(baseName, filterSpec.id, shotIdx, burstCount)
                } else {
                    PhotoMediaStoreHelper.photoFilename(baseName, shotIdx, burstCount)
                }
                val jpgFilename = PhotoMediaStoreHelper.photoJpegFilename(dngFilename)
                // JPEGs from native capture are already physically rotated upright (EXIF-free),
                // so MediaStore ORIENTATION must stay 0 while DNG uses EXIF Orientation = orientDeg.
                val orientDeg = when (screenOrient) {
                    NativeCameraBuffer.ScreenOrientation.PORTRAIT -> 90
                    NativeCameraBuffer.ScreenOrientation.REVERSE_PORTRAIT -> 270
                    NativeCameraBuffer.ScreenOrientation.REVERSE_LANDSCAPE -> 180
                    NativeCameraBuffer.ScreenOrientation.LANDSCAPE -> 0
                }
                val pendingDng = if (outFormat.savesDng) {
                    PhotoMediaStoreHelper.createPendingDng(this, dngFilename, orientDeg)
                } else null
                val pendingJpg = if (outFormat.savesJpeg) {
                    PhotoMediaStoreHelper.createPendingJpeg(this, jpgFilename, 0)
                } else null
                if ((outFormat.savesDng && pendingDng == null) || (outFormat.savesJpeg && pendingJpg == null)) {
                    pendingDng?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    pendingJpg?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    ErebusLogger.e(TAG, "Failed creating MediaStore entry for $dngFilename")
                    continue
                }
                val rawFd = pendingDng?.pfd?.detachFd() ?: -1
                val jpgFd = pendingJpg?.pfd?.detachFd() ?: -1

                val ok = runCatching {
                    cam.capturePhotoWithOptionsToFds(
                        rawFd,
                        jpgFd,
                        screenOrient,
                        enableCompression,
                        useLut,
                        filterSpec.inputCurve.id,
                        filterSpec.outputIsWorkingSpace,
                        PhotoFilterCatalog.rec709ToTargetMatrix(filterSpec),
                        PhotoFilterCatalog.targetToRec709Matrix(filterSpec),
                        loadedLut?.size ?: 0,
                        loadedLut?.data,
                        loadedLut?.domainMin,
                        loadedLut?.domainMax
                    )
                }.getOrDefault(false)
                if (ok) {
                    pendingDng?.let {
                        PhotoMediaStoreHelper.publishPendingDng(this, it)
                        savedNames.add(dngFilename)
                    }
                    pendingJpg?.let {
                        PhotoMediaStoreHelper.publishPendingDng(this, it)
                        if (!outFormat.savesDng) savedNames.add(jpgFilename)
                    }
                    ErebusLogger.i(TAG, "Saved photo ($outFormat, lut=$useLut) to Pictures/Erebus/$dngFilename (orient=$screenOrient)")
                    com.erebus.raw.logging.CaptureTrace.mark("jpeg.finish.done")
                } else {
                    pendingDng?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    pendingJpg?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    ErebusLogger.e(TAG, "Native photo capture failed for $dngFilename")
                }
            }
            } finally {
                if (needTempFlash) {
                    hardwareCameraController?.updateControls(buildCameraControlParams(uiState))
                }
                if (photoZoomed) {
                    syncCinemaSnapshotToNative(uiState)
                }
            }
            postToMainIfAlive {
                uiState = uiState.copy(photoCapturing = false)
                refreshTelemetrySnapshot(runDiskBenchmark = false)
                refreshLastClipThumbnail()
                renderState()
                com.erebus.raw.logging.CaptureTrace.mark("ui.idle")
                com.erebus.raw.logging.CaptureTrace.end(if (savedNames.isNotEmpty()) "ok" else "failed")
                val summary = if (savedNames.isNotEmpty()) {
                    "Saved"
                } else {
                    "RAW photo capture failed"
                }
                showBanner(summary)
            }
        }
    }

    /**
     * Camera2 applies new settings a few frames late, so a fixed sleep can capture the old exposure.
     * Waits until capture results report the requested exposure (within 25%).
     */
    private fun awaitSensorExposure(expNs: Long, iso: Int, timeoutMs: Long = 700L): Boolean {
        val wanted = expNs.toDouble() * iso
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val got = latestMeteredExpNs.toDouble() * latestMeteredIso
            if (kotlin.math.abs(got / wanted - 1.0) < 0.25) return true
            Thread.sleep(8L)
        }
        return false
    }

    private fun executeMultiFrameSuperResBurst(cam: NativeCamera) {
        val resMode = uiState.photoResolutionMode
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val memTotalMb = memInfo.totalMem / (1024.0 * 1024.0)
        val memAvailMb = memInfo.availMem / (1024.0 * 1024.0)
        val safeScaleAtShot = PhotoSuperResMath.computeSafeMaxSuperResScale(memTotalMb, memAvailMb)
        var scaleFactor = if (resMode == PhotoResolutionMode.SUPER_RES_48MP_PLUS) {
            uiState.photoMergeScale.coerceIn(2, uiState.maxPhotoSuperResScale)
        } else 1
        var targetFrames = PhotoSuperResMath.effectiveFrameCount(
            uiState.photoMergeFrames,
            uiState.exposureNs,
            uiState.liveGyroRmsDegPerSec
        )
        if (memInfo.lowMemory || memAvailMb < 1400.0 || scaleFactor > safeScaleAtShot) {
            val critical = memInfo.lowMemory || memAvailMb < 900.0
            scaleFactor = if (critical) 1 else minOf(scaleFactor, safeScaleAtShot.coerceAtLeast(1))
            targetFrames = minOf(targetFrames, if (critical) 3 else 4)
            ErebusLogger.w(
                TAG,
                "Low memory at shot time (avail=${memAvailMb.toInt()}MB low=${memInfo.lowMemory}): using lighter merge scale=$scaleFactor frames=$targetFrames"
            )
            showBanner("Low memory – using lighter merge")
        }
        val applyFilmFilter = uiState.photoFilterEnabled
        val filterSpec = PhotoFilterCatalog.findById(uiState.selectedPhotoFilterId)
        val screenOrient = currentScreenOrientation()
        val resLabel = uiState.formatResolutionChipLabel()
        val keepSourceFrames = uiState.keepBurstFramesEnabled
        val lossless = if (scaleFactor >= 2) true else uiState.losslessCompression
        val activeCrop = photoCaptureCropRect(uiState)
        val hasCrop = (uiState.cropPreset != CropPreset.FULL || uiState.zoomRatio > 1.01f) &&
            (activeCrop.left > 0 || activeCrop.top > 0 || activeCrop.width < uiState.width || activeCrop.height < uiState.height)
        val burnCrop = uiState.burnCropIntoExport || uiState.zoomRatio > 1.01f
        val prevStateSnapshot = uiState
        val prevControls = buildCameraControlParams(prevStateSnapshot)

        val camCap = capabilityReport?.cameras?.firstOrNull { it.cameraId == uiState.cameraId }
        val minIso = camCap?.isoMin?.coerceAtLeast(50) ?: 100
        val maxIso = camCap?.isoMax?.coerceAtLeast(minIso) ?: 6400
        val minExp = camCap?.exposureTimeMinNs?.coerceAtLeast(10_000L) ?: 10_000L
        val maxExp = camCap?.exposureTimeMaxNs?.coerceAtLeast(minExp) ?: 500_000_000L
        val hasMeteredStats = latestMeteredIso >= minIso && latestMeteredExpNs >= 100_000L
        val baseExp = (if (uiState.autoExposure) latestMeteredExpNs else uiState.exposureNs).coerceIn(minExp, maxExp)
        val baseIso = (if (uiState.autoExposure) latestMeteredIso else uiState.eiIso).coerceIn(minIso, maxIso)
        val lockAeViaManual = !uiState.autoExposure || (uiState.antiFlicker50HzEnabled && hasMeteredStats)
        val (lockedExp, lockedIso) = if (uiState.antiFlicker50HzEnabled && hasMeteredStats) {
            PhotoSuperResMath.snapExposureFor50HzFlicker(baseExp, baseIso, minExp, maxExp, minIso, maxIso)
        } else {
            baseExp to baseIso
        }
        val lockedFocus = (if (uiState.autoFocus) latestMeteredFocusD else uiState.focusDistanceDiopters).coerceAtLeast(0f)
        val burstFps = (1_000_000_000.0 / maxOf(33_333_333L, lockedExp).toDouble()).coerceIn(15.0, 30.0)

        syncOrientationToCamera()
        syncCinemaSnapshotToNative(uiState)
        uiState = uiState.copy(
            photoCapturing = true,
            photoBurstCaptureIndex = 0,
            photoBurstCaptureTotal = targetFrames
        )
        renderState()

        runInBackground {
            val hdrBracket = uiState.photoHdrBracketEnabled
            // Phase 2 ZSL: grab recent sharp viewfinder frames FIRST before touching AE/shutter
            val maxZslGrab = if (hdrBracket) (targetFrames / 2).coerceIn(2, 8) else targetFrames.coerceAtMost(8)
            val zslHandle = runCatching { cam.grabZslBurstSnapshot(maxZslGrab, 850) }.getOrDefault(0L)
            val zslCount = NativeCamera.getBurstSnapshotFrameCount(zslHandle)
            if (zslCount > 0) {
                postToMainIfAlive {
                    uiState = uiState.copy(photoBurstCaptureIndex = zslCount, photoBurstCaptureTotal = targetFrames)
                    photoBurstProgressRing.updateProgress(zslCount, targetFrames)
                }
            }

            // Lock AE/ISO/AWB/Focus cleanly across any remaining forward burst frames
            val lockedControls = if (lockAeViaManual) {
                prevControls.copy(
                    autoExposure = false,
                    iso = lockedIso,
                    exposureNs = lockedExp,
                    fps = burstFps,
                    recordingAwbLocked = true,
                    autoFocus = false,
                    afLocked = true,
                    focusDiopters = lockedFocus,
                    flashTorchEnabled = uiState.flashMode == FlashMode.ON || uiState.flashMode == FlashMode.TORCH
                )
            } else {
                prevControls.copy(
                    autoExposure = true,
                    aeLocked = true,
                    fps = burstFps,
                    recordingAwbLocked = true,
                    autoFocus = false,
                    afLocked = true,
                    focusDiopters = lockedFocus,
                    flashTorchEnabled = uiState.flashMode == FlashMode.ON || uiState.flashMode == FlashMode.TORCH
                )
            }
            if (uiState.useFakeCamera) {
                runCatching {
                    cam.setManualExposureValues(lockedIso, lockedExp)
                    cam.setAWBLock(true)
                    cam.setAutoWbRecordingLock(true)
                }
            } else {
                hardwareCameraController?.updateControls(lockedControls)
                runCatching {
                    cam.setAutoWbRecordingLock(true)
                    cam.setAWBLock(true)
                }
            }

            val timeoutMs = maxOf(5000, targetFrames * 110 + 3000)
            val burstHandle = if (!hdrBracket) {
                val remFrames = (targetFrames - zslCount).coerceAtLeast(0)
                if (remFrames == 0 && zslHandle > 0L) {
                    zslHandle
                } else {
                    Thread.sleep(60L)
                    val fwdHandle = runCatching {
                        cam.captureBurstSnapshot(remFrames, timeoutMs) { captured, _ ->
                            val tot = (zslCount + captured).coerceAtMost(targetFrames)
                            postToMainIfAlive {
                                uiState = uiState.copy(photoBurstCaptureIndex = tot, photoBurstCaptureTotal = targetFrames)
                                photoBurstProgressRing.updateProgress(tot, targetFrames)
                            }
                        }
                    }.getOrDefault(0L)
                    when {
                        zslHandle > 0L && fwdHandle > 0L ->
                            NativeCamera.combineBurstSnapshots(longArrayOf(zslHandle, fwdHandle))
                        fwdHandle > 0L -> fwdHandle
                        else -> zslHandle
                    }
                }
            } else {
                // Shasta hybrid bracketing:
                // - ZSL base frames give highlight-safe zero-wait alignment anchor
                // - Only capture short -3 EV highlight tier if ZSL base shows clipped highlights (>= 93%)
                // - Always capture compact +2.5 EV shadow frames for clean backlit faces (per-pixel deghosted in C++)
                val zslClipped = (zslCount == 0) || NativeCamera.hasBurstClippedHighlights(zslHandle)
                val darkCount = if (zslClipped) (targetFrames / 4).coerceIn(2, 4) else 0
                val brightCount = (targetFrames / 4).coerceIn(2, 4)
                val baseDesired = (targetFrames - darkCount - brightCount).coerceAtLeast(4)
                val baseForwardNeed = (baseDesired - zslCount).coerceAtLeast(0)

                val anchorExp = if (hasMeteredStats) lockedExp else 20_000_000L.coerceIn(minExp, maxExp)
                val anchorIso = if (hasMeteredStats) lockedIso else 400.coerceIn(minIso, maxIso)
                val anchorProd = anchorExp.toDouble() * anchorIso.toDouble()
                val targetDarkProd = anchorProd / 8.0
                val darkExp = (targetDarkProd / anchorIso.toDouble()).toLong().coerceIn(minExp, anchorExp)
                val darkIso = kotlin.math.round(targetDarkProd / darkExp.coerceAtLeast(1L).toDouble())
                    .toInt().coerceIn(minIso, anchorIso)
                val targetBrightProd = anchorProd * 5.6
                // The repeating request cannot expose longer than one frame (1/30 s), so compute ISO for that.
                val brightExpCap = maxOf(anchorExp, 33_333_333L).coerceAtMost(maxExp)
                val brightExp = (anchorExp * 5L).coerceAtMost(brightExpCap).coerceAtLeast(minExp)
                val brightIso = kotlin.math.round(targetBrightProd / brightExp.coerceAtLeast(1L).toDouble())
                    .toInt().coerceIn(minIso, maxIso)

                val tiers = buildList {
                    if (darkCount > 0) add(Triple(darkCount, darkExp, darkIso))
                    if (baseForwardNeed > 0) add(Triple(baseForwardNeed, anchorExp, anchorIso))
                    add(Triple(brightCount, brightExp, brightIso))
                }
                val subHandles = ArrayList<Long>(4)
                if (zslHandle > 0L) subHandles.add(zslHandle)
                var capturedOffset = zslCount
                for ((tCount, tExp, tIso) in tiers) {
                    val tierCtrl = lockedControls.copy(autoExposure = false, exposureNs = tExp, iso = tIso)
                    if (uiState.useFakeCamera) {
                        runCatching { cam.setManualExposureValues(tIso, tExp) }
                    } else {
                        hardwareCameraController?.updateControls(tierCtrl)
                    }
                    if (uiState.useFakeCamera) {
                        Thread.sleep(95L)
                    } else {
                        val frameNs = (1_000_000_000.0 / burstFps).toLong()
                        if (!awaitSensorExposure(minOf(tExp, frameNs), tIso)) {
                            ErebusLogger.w(TAG, "HDR tier exposure not confirmed: exp=$tExp iso=$tIso")
                        }
                        Thread.sleep(70L) // let frames taken with the old settings drain
                    }
                    val h = runCatching {
                        cam.captureBurstSnapshot(tCount, maxOf(3500, tCount * 160 + 2000)) { c, _ ->
                            postToMainIfAlive {
                                val totDone = (capturedOffset + c).coerceAtMost(targetFrames)
                                uiState = uiState.copy(photoBurstCaptureIndex = totDone, photoBurstCaptureTotal = targetFrames)
                                photoBurstProgressRing.updateProgress(totDone, targetFrames)
                            }
                        }
                    }.getOrDefault(0L)
                    if (h > 0L) subHandles.add(h)
                    capturedOffset += tCount
                }
                ErebusLogger.i(
                    TAG,
                    "Shasta HDR burst: zslBase=$zslCount, clipped=$zslClipped, dark=$darkCount, baseFwd=$baseForwardNeed, long=$brightCount"
                )
                if (subHandles.isNotEmpty()) NativeCamera.combineBurstSnapshots(subHandles.toLongArray()) else 0L
            }

            // Clear ZSL ring after bracket capture so next shot won't mix leftover bracket exposures
            runCatching { cam.clearZslRing() }

            // Unlock controls & shutter IMMEDIATELY after capture finishes!
            if (uiState.useFakeCamera) {
                runCatching {
                    cam.setAutoWbRecordingLock(false)
                    cam.setAWBLock(false)
                    if (prevStateSnapshot.autoExposure) cam.setAutoExposure()
                    else cam.setManualExposureValues(prevStateSnapshot.eiIso, prevStateSnapshot.exposureNs)
                }
            } else {
                hardwareCameraController?.updateControls(prevControls)
                runCatching {
                    cam.setAutoWbRecordingLock(false)
                    cam.setAWBLock(false)
                }
            }

            postToMainIfAlive {
                uiState = uiState.copy(
                    photoCapturing = false,
                    photoBurstCaptureIndex = 0,
                    photoBurstCaptureTotal = 0
                )
                photoBurstProgressRing.updateProgress(0, 0)
                renderState()
            }

            if (burstHandle <= 0L) {
                postToMainIfAlive { showBanner("RAW burst capture failed") }
                return@runInBackground
            }

            val effectiveOutFormat = uiState.effectiveBurstOutputFormat(hdrBracket)
            if (hdrBracket && uiState.photoOutputFormat == PhotoOutputFormat.RAW && !hdrSavedJpegHintShown) {
                hdrSavedJpegHintShown = true
                postToMainIfAlive { showBanner("HDR saves RAW + JPEG") }
            }

            enqueueBurstMergeJob(
                burstHandle = burstHandle,
                scaleFactor = scaleFactor,
                hdrBracket = hdrBracket,
                resLabel = if (hdrBracket) "${resLabel}HDR" else resLabel,
                screenOrient = screenOrient,
                lossless = lossless,
                cropLeft = if (hasCrop) activeCrop.left else 0,
                cropTop = if (hasCrop) activeCrop.top else 0,
                cropWidth = if (hasCrop) activeCrop.width else 0,
                cropHeight = if (hasCrop) activeCrop.height else 0,
                burnCrop = burnCrop,
                applyFilmFilter = applyFilmFilter,
                filterSpec = filterSpec,
                outFormat = effectiveOutFormat,
                keepBurstFrames = keepSourceFrames
            )
        }
    }

    private fun enqueueBurstMergeJob(
        burstHandle: Long,
        scaleFactor: Int,
        hdrBracket: Boolean,
        resLabel: String,
        screenOrient: NativeCameraBuffer.ScreenOrientation,
        lossless: Boolean,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        burnCrop: Boolean,
        applyFilmFilter: Boolean,
        filterSpec: PhotoFilterSpec,
        outFormat: PhotoOutputFormat,
        keepBurstFrames: Boolean
    ) {
        val pendingJobs = activeMergeJobs.incrementAndGet()
        if (pendingJobs == 1) {
            com.erebus.raw.recording.MergeForegroundService.startOrUpdate(applicationContext, resLabel, 0)
        }
        mainHandler.post {
            if (!isActivityStoppedOrDead()) {
                uiState = uiState.copy(backgroundMergeCount = pendingJobs, backgroundMergePercent = 0)
                renderState()
            }
        }
        updateMergeProgressNotification(resLabel, 0, done = false)

        burstMergeExecutor.execute {
            try {
                val baseName = PhotoMediaStoreHelper.photoBaseName(System.currentTimeMillis())
                val loadedLut = if (applyFilmFilter) PhotoFilterCatalog.getOrLoadLut(assets, filterSpec) else null
                val useLut = applyFilmFilter && loadedLut != null

                if (keepBurstFrames) {
                    val count = NativeCamera.getBurstSnapshotFrameCount(burstHandle)
                    val burstRoot = File(getExternalFilesDir("bursts") ?: File(filesDir, "bursts"), baseName)
                    burstRoot.mkdirs()
                    for (idx in 0 until count) {
                        val fOut = File(burstRoot, String.format(Locale.US, "frame_%02d.dng", idx + 1))
                        runCatching {
                            ParcelFileDescriptor.open(
                                fOut,
                                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                            ).let { pfd ->
                                NativeCamera.exportBurstSnapshotFrameDngToFd(
                                    burstHandle, idx, pfd.detachFd(), screenOrient, false
                                )
                            }
                        }
                    }
                    ErebusLogger.i(TAG, "Kept $count raw burst source frames in ${burstRoot.absolutePath}")
                }

                val filename = PhotoMediaStoreHelper.photoSuperResFilename(
                    baseName,
                    resLabel,
                    if (useLut) filterSpec.id else null
                )
                val jpgFilename = PhotoMediaStoreHelper.photoJpegFilename(filename)
                val orientDeg = when (screenOrient) {
                    NativeCameraBuffer.ScreenOrientation.PORTRAIT -> 90
                    NativeCameraBuffer.ScreenOrientation.REVERSE_PORTRAIT -> 270
                    NativeCameraBuffer.ScreenOrientation.REVERSE_LANDSCAPE -> 180
                    NativeCameraBuffer.ScreenOrientation.LANDSCAPE -> 0
                }
                val pendingDng = if (outFormat.savesDng) {
                    PhotoMediaStoreHelper.createPendingDng(this, filename, orientDeg)
                } else null
                val pendingJpg = if (outFormat.savesJpeg) {
                    PhotoMediaStoreHelper.createPendingJpeg(this, jpgFilename, 0)
                } else null
                if ((outFormat.savesDng && pendingDng == null) || (outFormat.savesJpeg && pendingJpg == null)) {
                    pendingDng?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    pendingJpg?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    ErebusLogger.e(TAG, "Failed creating MediaStore entry for $filename")
                    return@execute
                }
                val rawFd = pendingDng?.pfd?.detachFd() ?: -1
                val jpgFd = pendingJpg?.pfd?.detachFd() ?: -1
                val stats = DoubleArray(12)
                var lastNotifiedPct = -1
                val ok = runCatching {
                    NativeCamera.processBurstSnapshotToFd(
                        burstHandle,
                        scaleFactor,
                        hdrBracket,
                        rawFd,
                        jpgFd,
                        screenOrient,
                        lossless,
                        cropLeft,
                        cropTop,
                        cropWidth,
                        cropHeight,
                        burnCrop,
                        useLut,
                        filterSpec.inputCurve.id,
                        filterSpec.outputIsWorkingSpace,
                        PhotoFilterCatalog.rec709ToTargetMatrix(filterSpec),
                        PhotoFilterCatalog.targetToRec709Matrix(filterSpec),
                        loadedLut?.size ?: 0,
                        loadedLut?.data,
                        loadedLut?.domainMin,
                        loadedLut?.domainMax,
                        stats,
                        NativeCamera.MergeProgressListener { pct ->
                            if (pct >= lastNotifiedPct + 5 || pct >= 96) {
                                lastNotifiedPct = pct
                                mainHandler.post {
                                    if (!isActivityStoppedOrDead()) {
                                        uiState = uiState.copy(backgroundMergePercent = pct)
                                        renderState()
                                    }
                                }
                                updateMergeProgressNotification(resLabel, pct, done = false)
                                com.erebus.raw.recording.MergeForegroundService.startOrUpdate(applicationContext, resLabel, pct)
                            }
                        }
                    )
                }.getOrDefault(false)

                val savedLabel = if (outFormat.savesDng) filename else jpgFilename
                if (ok) {
                    pendingDng?.let { PhotoMediaStoreHelper.publishPendingDng(this, it) }
                    pendingJpg?.let { PhotoMediaStoreHelper.publishPendingDng(this, it) }
                    ErebusLogger.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "Merged %d frames -> %s (%s, %dx%d, subpx=%.3fpx, ghost=%.2f%%, align=%.0fms, merge=%.0fms, write=%.0fms)",
                            stats[0].toInt(),
                            savedLabel,
                            outFormat.id,
                            stats[10].toInt(),
                            stats[11].toInt(),
                            stats[8],
                            stats[9] * 100.0,
                            stats[4],
                            stats[5],
                            stats[6]
                        )
                    )
                } else {
                    pendingDng?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    pendingJpg?.let { PhotoMediaStoreHelper.abortPendingDng(this, it) }
                    ErebusLogger.e(TAG, "Super-Resolution merge failed for $savedLabel")
                }

                updateMergeProgressNotification(if (ok) savedLabel else "Merge failed", 100, done = true)
                mainHandler.post {
                    if (!isActivityStoppedOrDead()) {
                        refreshTelemetrySnapshot(runDiskBenchmark = false)
                        refreshLastClipThumbnail()
                        showBanner(if (ok) "Saved" else "RAW merge failed")
                    }
                }
            } finally {
                NativeCamera.releaseBurstSnapshot(burstHandle)
                val remaining = activeMergeJobs.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0) {
                    com.erebus.raw.recording.MergeForegroundService.stop(applicationContext)
                    if (deferredDestroyNativeCleanup) {
                        deferredDestroyNativeCleanup = false
                        runCatching { hardwareCameraController?.shutdown() }
                        hardwareCameraController = null
                        runCatching { nativeCameraManager?.close() }
                        nativeCameraManager = null
                        burstMergeExecutor.shutdown()
                    }
                }
                mainHandler.post {
                    if (!isActivityStoppedOrDead()) {
                        uiState = uiState.copy(backgroundMergeCount = remaining, backgroundMergePercent = if (remaining == 0) 0 else uiState.backgroundMergePercent)
                        renderState()
                    }
                }
            }
        }
    }

    private fun updateMergeProgressNotification(label: String, @Suppress("UNUSED_PARAMETER") pct: Int, done: Boolean) {
        if (!done) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(MERGE_NOTIF_CHANNEL_ID, "RAW Photo Merge", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val builder = NotificationCompat.Builder(this, MERGE_NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_erebus_clips)
            .setOnlyAlertOnce(true)
        if (done) {
            builder.setContentTitle("Erebus RAW Merge Complete")
                .setContentText(label)
                .setProgress(0, 0, false)
                .setAutoCancel(true)
        } else {
            builder.setContentTitle("Merging $label")
                .setContentText("Aligning & writing Linear DNG ($pct%)")
                .setProgress(100, pct.coerceIn(0, 100), pct == 0)
                .setOngoing(true)
        }
        runCatching { nm.notify(MERGE_NOTIF_ID, builder.build()) }
    }

    private fun stopRecordingSession(reason: String, syncForPause: Boolean = false) {
        if (!uiState.isRecording) return
        val wasLog = uiState.activeRecordingMode == CaptureMode.LOG_VIDEO ||
            uiState.activeRecordingMode == CaptureMode.NORMAL ||
            uiState.activeRecordingMode == CaptureMode.APPLE
        com.erebus.raw.logging.CaptureTrace.mark("stop.tap")
        val imuSamples = runCatching { gyroRecorder?.stop() }.getOrNull() ?: 0L
        gyroRecorder = null

        if (wasLog) {
            glRenderer?.detachEncoderSink(glSurfaceView)
            com.erebus.raw.logging.CaptureTrace.mark("sink.detached")
            val recRef = logVideoRecorder
            val encCountBefore = recRef?.encodedFrameCount() ?: uiState.recordedFrames
            val targetName = logVideoTargetFilename
            val pendingLocal = logVideoPendingFile
            val pendingSaf = logVideoSafDoc
            val jsonName = logVideoJsonFilename
            val clipNameSnap = currentClipName ?: ""

            logVideoRecorder = null
            logVideoPendingFile = null
            logVideoSafDoc = null
            logVideoSafDir = null
            logVideoTargetFilename = null
            logVideoJsonFilename = null
            logVideoSidecarJson = null

            // Switch UI to idle immediately so the main thread never blocks on codec/muxer drain.
            uiState = uiState.copy(
                isRecording = false,
                activeRecordingMode = null,
                recordedFrames = encCountBefore,
                audioLevelNorm = 0f
            )

            val finalizeLogClip = { quickPause: Boolean ->
                runCatching { recRef?.stop(quickPauseStop = quickPause) }
                    .onFailure { ErebusLogger.e(TAG, "Error stopping LOG VIDEO: ${it.message}", it) }
                val encCount = maxOf(encCountBefore, recRef?.encodedFrameCount() ?: 0L)
                if (encCount <= 0L) {
                    // An MP4 with no video frames must never reach the Gallery (shows as a black / wrong clip)
                    ErebusLogger.e(TAG, "Clip has 0 encoded frames; discarding instead of publishing to Gallery")
                    runCatching { pendingLocal?.delete() }
                    runCatching { pendingSaf?.delete() }
                    runCatching { File(clipsDirOrFallback(), jsonName ?: "_none_").delete() }
                    mainHandler.post {
                        if (!isActivityStoppedOrDead()) {
                            showBanner("Nothing was recorded (no video frames). Try again.")
                        }
                    }
                } else if (!targetName.isNullOrBlank()) {
                    if (pendingLocal != null && pendingLocal.exists()) {
                        val dst = File(pendingLocal.parentFile, targetName)
                        val renamed = runCatching { pendingLocal.renameTo(dst) }.getOrDefault(false)
                        val publishSrc = if (renamed && dst.exists()) dst else pendingLocal
                        val publishedUri = PhotoMediaStoreHelper.publishVideoFileToMoviesErebus(
                            applicationContext,
                            publishSrc,
                            targetName
                        )
                        if (publishedUri != null) {
                            runCatching { publishSrc.delete() }
                            ErebusLogger.i(TAG, "Published MP4 to MediaStore Movies/Erebus: $publishedUri")
                            refreshLastClipThumbnail()
                        } else {
                            ErebusLogger.w(TAG, "MediaStore MP4 publish failed; kept local file ${publishSrc.absolutePath}")
                        }
                    } else if (pendingSaf != null) {
                        runCatching { pendingSaf.renameTo(targetName) }
                    }
                }
                ErebusLogger.i(
                    TAG,
                    "REC STOP LOG $clipNameSnap ($reason) encodedFrames=$encCount imuSamples=$imuSamples"
                )
                com.erebus.raw.logging.CaptureTrace.mark("file.finalized")
                com.erebus.raw.logging.CaptureTrace.mark("ui.idle")
                com.erebus.raw.logging.CaptureTrace.end(reason)
            }

            if (syncForPause) {
                finalizeLogClip(true)
            } else {
                recordBtn.isEnabled = false
                recordBtn.alpha = 0.45f
                showBanner("Saving…")
                publishExecutor.execute {
                    try {
                        finalizeLogClip(false)
                    } finally {
                        mainHandler.post {
                            if (!isActivityStoppedOrDead()) {
                                recordBtn.isEnabled = true
                                recordBtn.alpha = 1.0f
                                renderState()
                            }
                        }
                    }
                }
            }
        } else {
            runCatching {
                nativeCamera?.endStream()
                nativeCamera?.setVideoCropRegion(0, 0, 0, 0)
            }.onFailure {
                ErebusLogger.e(TAG, "Error ending stream: ${it.message}", it)
            }
            ErebusLogger.i(
                TAG,
                "REC STOP ${currentClipName ?: ""} ($reason) frames=${uiState.recordedFrames} dropped=${uiState.droppedFrames} fps=${uiState.writtenFps} imuSamples=$imuSamples"
            )
            uiState = uiState.copy(isRecording = false, activeRecordingMode = null, audioLevelNorm = 0f)
            com.erebus.raw.logging.CaptureTrace.mark("file.finalized")
            com.erebus.raw.logging.CaptureTrace.mark("ui.idle")
            com.erebus.raw.logging.CaptureTrace.end(reason)
        }
        rawRecordingLocalFile = null
        rawRecordingSafDoc = null
        activeContainerFd = -1
        activeAudioFd = -1
        runCatching {
            nativeCamera?.setAutoWbRecordingLock(false)
            hardwareCameraController?.updateAutoWbRecordingLock(false, uiState.autoWb)
            if (uiState.autoWb) {
                nativeCamera?.setAWBLock(false)
                nativeCamera?.activateCameraSettings()
                updateHighSpeedSessionSettings(uiState, forceAwbLock = false)
            }
        }
        refreshLastClipThumbnail()
        renderState()
    }

    private fun openOutputFds(fallbackDir: File, clipName: String): Pair<Int, Int> {
        rawRecordingLocalFile = null
        rawRecordingSafDoc = null
        val tree = safTreeUri
        if (tree != null) {
            val rootDoc = runCatching { DocumentFile.fromTreeUri(this, tree) }.getOrNull()
            if (rootDoc != null && rootDoc.exists() && rootDoc.canWrite()) {
                val vidDoc = rootDoc.createFile("application/octet-stream", "$clipName.container")
                val audDoc = if (uiState.recordAudio) rootDoc.createFile("audio/wav", "$clipName.wav") else null
                if (vidDoc != null) {
                    val vPfd = contentResolver.openFileDescriptor(vidDoc.uri, "rw")
                    val aPfd = audDoc?.let { contentResolver.openFileDescriptor(it.uri, "rw") }
                    if (vPfd != null) {
                        rawRecordingSafDoc = vidDoc
                        val vFd = vPfd.detachFd()
                        val aFd = aPfd?.detachFd() ?: -1
                        return vFd to aFd
                    }
                    runCatching { aPfd?.close() }
                }
            }
        }

        val vFile = File(fallbackDir, "$clipName.container")
        val aFile = File(fallbackDir, "$clipName.wav")
        rawRecordingLocalFile = vFile
        val vPfd = ParcelFileDescriptor.open(
            vFile,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
        )
        val aPfd = if (uiState.recordAudio) {
            ParcelFileDescriptor.open(
                aFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            )
        } else null
        return vPfd.detachFd() to (aPfd?.detachFd() ?: -1)
    }

    private fun openSidecarOutputStream(fallbackDir: File, fileName: String, mimeType: String): OutputStream? {
        val tree = safTreeUri
        if (tree != null) {
            val safOut = runCatching {
                val rootDoc = DocumentFile.fromTreeUri(this, tree)
                val doc = rootDoc?.createFile(mimeType, fileName)
                doc?.let { contentResolver.openOutputStream(it.uri) }
            }.getOrNull()
            if (safOut != null) return safOut
        }
        return FileOutputStream(File(fallbackDir, fileName))
    }

    private fun pollRecordingStats() {
        if (uiState.activeRecordingMode == CaptureMode.LOG_VIDEO ||
            uiState.activeRecordingMode == CaptureMode.NORMAL ||
            uiState.activeRecordingMode == CaptureMode.APPLE
        ) {
            val encFrames = logVideoRecorder?.encodedFrameCount() ?: uiState.recordedFrames
            val nowMs = System.currentTimeMillis()
            if (encFrames <= 0L && uiState.isRecording && (nowMs - recordStartWallMs) > 3000L) {
                ErebusLogger.e(TAG, "No video frames reached the encoder after 3 s (mode=${uiState.activeRecordingMode}); stopping")
                stopRecordingSession(reason = "No frames reached the encoder")
                return
            }
            if (lastStallEncCount < 0L || encFrames > lastStallEncCount || encFrames < lastStallEncCount) {
                lastStallEncCount = encFrames
                lastStallAdvanceMs = nowMs
            } else if (uiState.isRecording && encFrames > 0L && (nowMs - lastStallAdvanceMs) >= 2500L) {
                ErebusLogger.e(TAG, "Recording stalled at $encFrames frames for >=2500ms (mode=${uiState.activeRecordingMode}); stopping safely")
                stopRecordingSession(reason = "Camera stopped delivering frames – clip saved")
                return
            }
            val droppedLog = logVideoRecorder?.droppedFrameCount() ?: 0
            val elapsedSec = ((System.currentTimeMillis() - recordStartWallMs) / 1000.0).coerceAtLeast(0.25)
            val measuredFps = (encFrames / elapsedSec).toFloat()
            val bytes = (logVideoPendingFile?.length() ?: logVideoSafDoc?.length() ?: 0L).coerceAtLeast(0L)
            val audioLvl = if (uiState.recordAudio) (logVideoRecorder?.currentAudioLevel() ?: 0f).coerceIn(0f, 1f) else 0f
            uiState = uiState.copy(
                recordedFrames = encFrames,
                writtenFps = measuredFps,
                droppedFrames = droppedLog,
                bufferFillRatio = 0f,
                recordingBytesWritten = bytes,
                audioLevelNorm = audioLvl
            )
            renderState()
            if (logVideoRecorder?.hasWriteError() == true && uiState.isRecording) {
                ErebusLogger.e(TAG, "MP4 muxer write error — stopping recording safely")
                stopRecordingSession(reason = "Storage full or write error — clip saved safely")
                return
            }
        } else {
            val stats = runCatching { nativeCamera?.videoRecordingStats }.getOrNull() ?: return
            val nowMs = System.currentTimeMillis()
            val rawWrittenFrames = stats.writtenFrames.toLong()
            if (lastStallEncCount < 0L || rawWrittenFrames > lastStallEncCount || rawWrittenFrames < lastStallEncCount) {
                lastStallEncCount = rawWrittenFrames
                lastStallAdvanceMs = nowMs
            } else if (uiState.isRecording && rawWrittenFrames > 0L && (nowMs - lastStallAdvanceMs) >= 5000L) {
                ErebusLogger.e(TAG, "RAW recording stalled at $rawWrittenFrames frames for >=5000ms; stopping safely")
                stopRecordingSession(reason = "Camera stopped delivering frames – clip saved")
                return
            }
            val elapsedSec = (nowMs - recordStartWallMs) / 1000.0
            val approxFrames = if (stats.writtenFrames > 0) {
                stats.writtenFrames.toLong()
            } else {
                (elapsedSec * ExposureMath.exactFpsValue(uiState.fps)).toLong()
            }
            val rawBytes = (rawRecordingLocalFile?.length() ?: rawRecordingSafDoc?.length() ?: 0L).coerceAtLeast(0L)
            val audioLvl = if (uiState.recordAudio) runCatching { nativeCamera?.audioLevel ?: 0f }.getOrDefault(0f).coerceIn(0f, 1f) else 0f
            uiState = uiState.copy(
                recordedFrames = approxFrames,
                writtenFps = stats.fps,
                droppedFrames = stats.droppedFrames,
                bufferFillRatio = stats.memoryUse,
                recordingBytesWritten = rawBytes,
                audioLevelNorm = audioLvl
            )
            renderState()
            if (stats.writeError && uiState.isRecording) {
                ErebusLogger.e(TAG, "Stream write error detected — stopping recording safely")
                stopRecordingSession(reason = "Storage full or write error — clip saved safely")
                return
            }
        }
        val now = System.currentTimeMillis()
        if (now - lastTelemetryBgMs >= 2000L) {
            lastTelemetryBgMs = now
            refreshTelemetrySnapshot(runDiskBenchmark = false)
        }
    }

    private fun refreshTelemetrySnapshot(runDiskBenchmark: Boolean) {
        val clipsDir = clipsDirOrFallback()
        val widthSnapshot = uiState.width
        val heightSnapshot = uiState.height
        val bppSnapshot = uiState.bitsPerPixel
        val fpsSnapshot = uiState.fps
        val compSnapshot = if (uiState.losslessCompression) 0.55 else 1.0
        val activeSafTree = safTreeUri
        val modeSnapshot = uiState.captureMode
        val bitrateMbpsSnapshot = uiState.logVideoBitrate.mbps
        val audioSnapshot = uiState.recordAudio
        val encCapSnapshot = capabilityReport?.featureGate?.logVideoEncoder
        val normalResSnapshot = uiState.normalVideoResolution
        val logResSnapshot = uiState.logVideoResolution
        val logCodecSnapshot = uiState.logVideoCodec
        val logBitDepthSnapshot = uiState.logVideoBitDepth
        val cropSnapshot = uiState.cropPreset
        val burnCropSnapshot = uiState.burnCropIntoExport
        val effRotSnapshot = currentEffectiveRotationDeg()
        val appleResSnapshot = uiState.appleVideoResolution
        val appleHdrSnapshot = uiState.appleHdrEnabled

        val bpsOverride: Double? = when (modeSnapshot) {
            CaptureMode.NORMAL, CaptureMode.LOG_VIDEO -> {
                val (srcW, srcH, encRotForNamer) = if (burnCropSnapshot && cropSnapshot != CropPreset.FULL) {
                    val (cw, ch) = CropGeometry.computeDisplayedCropDimensions(widthSnapshot, heightSnapshot, effRotSnapshot, cropSnapshot)
                    Triple(cw, ch, 0)
                } else {
                    Triple(widthSnapshot, heightSnapshot, effRotSnapshot)
                }
                val isNormal = modeSnapshot == CaptureMode.NORMAL
                val targetEdge = if (isNormal) {
                    normalResSnapshot.targetLongEdge
                } else if (logResSnapshot == LogVideoResolution.FULL_SENSOR) {
                    maxOf(srcW, srcH)
                } else {
                    logResSnapshot.targetLongEdge
                }
                val maxW = if (isNormal || (logBitDepthSnapshot < 10 && logCodecSnapshot != LogVideoCodec.HEVC_MAIN10 && logCodecSnapshot != LogVideoCodec.HEVC_8)) {
                    (encCapSnapshot?.h264MaxWidth ?: 3840).coerceAtLeast(1920)
                } else {
                    (encCapSnapshot?.hevcMaxWidth ?: 3840).coerceAtLeast(1920)
                }
                val maxH = if (isNormal || (logBitDepthSnapshot < 10 && logCodecSnapshot != LogVideoCodec.HEVC_MAIN10 && logCodecSnapshot != LogVideoCodec.HEVC_8)) {
                    (encCapSnapshot?.h264MaxHeight ?: 2160).coerceAtLeast(1080)
                } else {
                    (encCapSnapshot?.hevcMaxHeight ?: 2160).coerceAtLeast(1080)
                }
                val (encW, encH) = LogVideoNamer.chooseEncodeDimensions(
                    sensorWidth = srcW,
                    sensorHeight = srcH,
                    effectiveRotationDeg = encRotForNamer,
                    encoderMaxWidth = maxW,
                    encoderMaxHeight = maxH,
                    targetLongEdge = targetEdge
                )
                LogVideoRecorder.estimateEncodedBytesPerSecond(
                    w = encW,
                    h = encH,
                    fps = fpsSnapshot,
                    requestedBitrateMbps = bitrateMbpsSnapshot,
                    includeAudio = audioSnapshot
                )
            }
            CaptureMode.APPLE -> {
                val (srcW, srcH, encRotForNamer) = if (burnCropSnapshot && cropSnapshot != CropPreset.FULL) {
                    val (cw, ch) = CropGeometry.computeDisplayedCropDimensions(widthSnapshot, heightSnapshot, effRotSnapshot, cropSnapshot)
                    Triple(cw, ch, 0)
                } else {
                    Triple(widthSnapshot, heightSnapshot, effRotSnapshot)
                }
                val maxW = if (appleHdrSnapshot) (encCapSnapshot?.hevcMaxWidth ?: 3840) else (encCapSnapshot?.h264MaxWidth ?: 3840)
                val maxH = if (appleHdrSnapshot) (encCapSnapshot?.hevcMaxHeight ?: 2160) else (encCapSnapshot?.h264MaxHeight ?: 2160)
                val (encW, encH) = LogVideoNamer.chooseEncodeDimensions(
                    sensorWidth = srcW,
                    sensorHeight = srcH,
                    effectiveRotationDeg = encRotForNamer,
                    encoderMaxWidth = maxW.coerceAtLeast(1920),
                    encoderMaxHeight = maxH.coerceAtLeast(1080),
                    targetLongEdge = appleResSnapshot.targetLongEdge
                )
                val is4k = appleResSnapshot == NormalVideoResolution.UHD_4K
                val appleMbps = if (appleHdrSnapshot) { if (is4k) 55 else 22 } else { if (is4k) 40 else 16 }
                LogVideoRecorder.estimateEncodedBytesPerSecond(
                    w = encW,
                    h = encH,
                    fps = fpsSnapshot,
                    requestedBitrateMbps = appleMbps,
                    includeAudio = audioSnapshot
                )
            }
            else -> null
        }

        runInBackground {
            val check = PreRecordChecker.runLiveCheck(
                context = this,
                storageDir = clipsDir,
                width = widthSnapshot,
                height = heightSnapshot,
                bitsPerPixel = bppSnapshot,
                fps = fpsSnapshot,
                compressionFactor = compSnapshot,
                runWriteBenchmark = runDiskBenchmark,
                safTreeUri = activeSafTree,
                bytesPerSecondOverride = bpsOverride
            )
            postToMainIfAlive {
                uiState = uiState.copy(
                    remainingSeconds = check.remainingSeconds,
                    estimatedGbPerMin = check.estimatedGbPerMin,
                    batteryPercent = check.batteryPercent,
                    batteryTempC = check.batteryTempC,
                    thermalStatusLabel = check.thermalStatusLabel
                )
                if (uiState.isRecording && (check.freeBytes in 1L..(384L * 1024L * 1024L) || check.remainingSeconds in 1L..5L)) {
                    ErebusLogger.w(TAG, "Low storage (${check.freeBytes / (1024 * 1024)} MiB, ${check.remainingSeconds}s) — auto-stopping safely")
                    stopRecordingSession(reason = "Low storage — recording stopped & saved safely")
                    return@postToMainIfAlive
                }
                evaluateThermalBatteryGuards()
                renderState()
            }
        }
    }

    private fun registerThermalGuard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        currentThermalStatus = pm.currentThermalStatus
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            postToMainIfAlive {
                currentThermalStatus = status
                evaluateThermalBatteryGuards()
            }
        }
        thermalListener = listener
        runCatching { pm.addThermalStatusListener(listener) }
    }

    private fun unregisterThermalGuard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        runCatching { pm.removeThermalStatusListener(listener) }
        thermalListener = null
    }

    private fun evaluateThermalBatteryGuards() {
        val eval = ThermalBatteryGuard.evaluate(
            thermalStatus = currentThermalStatus,
            batteryTempC = uiState.batteryTempC,
            batteryPercent = uiState.batteryPercent,
            isRecording = uiState.isRecording,
            currentFps = uiState.fps,
            losslessCompression = uiState.losslessCompression
        )
        when (eval.action) {
            GuardAction.NONE -> {}
            GuardAction.WARN -> eval.message?.let {
                ErebusLogger.w(TAG, it)
                showBanner(it)
            }
            GuardAction.THROTTLE_LOWER_SETTINGS -> {
                var updated = uiState
                if (eval.forceLosslessCompression) {
                    updated = updated.copy(losslessCompression = true)
                }
                eval.fallbackFps?.let { safeFps ->
                    uiState = updated
                    updated = applyFps(safeFps)
                }
                uiState = updated
                eval.message?.let {
                    ErebusLogger.w(TAG, it)
                    showBanner(it)
                }
                renderState()
            }
            GuardAction.EMERGENCY_STOP_AND_SAVE -> {
                val msg = eval.message ?: "Critical thermal/battery threshold — stopping capture"
                ErebusLogger.e(TAG, msg)
                showBanner(msg)
                if (uiState.isRecording) {
                    stopRecordingSession(msg)
                }
            }
        }
    }

    private fun promptSelectCropPresetDialog() {
        val presets = CropPreset.entries
        val labels = presets.map { it.label }.toTypedArray()
        val checkedIdx = presets.indexOf(uiState.cropPreset).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Crop Preset (Non-destructive)")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = presets[which]
                uiState = uiState.copy(cropPreset = chosen, cropPanXNorm = 0f, cropPanYNorm = 0f)
                persistMonitoringPrefs()
                syncCinemaSnapshotToNative(uiState)
                renderState()
                renderMenu()
                showBanner("Crop preset: ${chosen.label}")
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptSelectSensorCropDialog() {
        val options = uiState.sensorCropOptions
        if (options.size <= 1) return
        val labels = options.map { it.label }.toTypedArray()
        val checkedIdx = options.indexOfFirst { it.id == uiState.selectedSensorCropId }.coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Driver Sensor Crop Mode")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options[which]
                uiState = uiState.copy(
                    selectedSensorCropId = chosen.id,
                    width = chosen.width,
                    height = chosen.height,
                    sensorCropFactor = chosen.cropFactor
                )
                uiState = uiState.copy(menuOpen = false)
                renderState()
                setupTextureAndOpenCamera()
                showBanner("Sensor crop: ${chosen.label}")
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptSelectLogProfileDialog() {
        val curves = PreviewCurve.entries
        val labels = curves.map { it.compatLabel }.toTypedArray()
        val checkedIdx = curves.indexOf(uiState.previewCurve).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Log / Color Profile")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = curves[which]
                uiState = uiState.copy(previewCurve = chosen, lutEnabled = false)
                persistMonitoringPrefs()
                renderState()
                renderMenu()
                showBanner("Profile: ${chosen.compatLabel}")
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun revalidateFpsForCurrentConfig() {
        val allowed = DynamicCapabilityResolver.availableFpsFor(uiState, capabilityReport)
        if (allowed.isNotEmpty() && allowed.none { abs(it - uiState.fps) < 0.05 }) {
            val nextFps = allowed.filter { it <= uiState.fps + 0.05 }.maxOrNull() ?: allowed.first()
            selectCinemaFps(nextFps)
            showBanner("FPS adjusted to ${if (abs(nextFps - 23.976) < 0.01) "23.98" else "${nextFps.toInt()}"}p")
        }
    }

    private fun promptSelectLogCodecDialog() {
        val encCap = capabilityReport?.featureGate?.logVideoEncoder ?: LogVideoEncoderProbe.probe()
        val codecs = LogVideoCodec.entries.filter {
            encCap.isCodecSupported(it.id, 10) || encCap.isCodecSupported(it.id, 8)
        }.ifEmpty { listOf(LogVideoCodec.HEVC_8, LogVideoCodec.H264_8) }
        val labels = codecs.map { c ->
            val bdStr = if (c.bitDepth >= 10 && encCap.isCodecSupported(c.id, 10)) "10-bit" else "8-bit"
            "${c.label} ($bdStr)"
        }.toTypedArray()
        val checkedIdx = codecs.indexOf(uiState.logVideoCodec).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Log Video Codec")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = codecs[which]
                val nextBd = if (chosen.bitDepth >= 10 && encCap.isCodecSupported(chosen.id, 10)) 10 else 8
                uiState = uiState.copy(logVideoCodec = chosen, logVideoBitDepth = nextBd)
                revalidateFpsForCurrentConfig()
                persistMonitoringPrefs()
                renderState()
                renderMenu()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptSelectLogResolutionDialog() {
        val items = LogVideoResolution.entries
        val labels = items.map { it.label }.toTypedArray()
        val checkedIdx = items.indexOf(uiState.logVideoResolution).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Log Video Resolution")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = items[which]
                uiState = uiState.copy(logVideoResolution = chosen)
                revalidateFpsForCurrentConfig()
                persistMonitoringPrefs()
                renderState()
                renderMenu()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptSelectLogBitrateDialog() {
        val items = LogBitratePreset.entries
        val labels = items.map { it.label }.toTypedArray()
        val checkedIdx = items.indexOf(uiState.logVideoBitrate).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("HEVC / Log Bitrate")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = items[which]
                uiState = uiState.copy(logVideoBitrate = chosen)
                persistMonitoringPrefs()
                renderState()
                renderMenu()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptSelectRawQualityDialog() {
        val items = RawQualityTier.entries.filter { it != RawQualityTier.LOW || !uiState.useFakeCamera }
        val labels = items.map { "${it.label} (${it.detail})" }.toTypedArray()
        val checkedIdx = items.indexOf(uiState.rawQualityTier).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("RAW Quality")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = items[which]
                val lossless = chosen != RawQualityTier.HIGH
                val bin = chosen == RawQualityTier.LOW
                runCatching {
                    nativeCamera?.setVideoBin(bin)
                    nativeCamera?.setVideoLosslessCompression(lossless)
                }
                uiState = uiState.copy(rawQualityTier = chosen, losslessCompression = lossless, binEnabled = bin)
                persistMonitoringPrefs()
                renderState()
                renderMenu()
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun promptColorSliderDialog(
        title: String,
        minVal: Float,
        maxVal: Float,
        current: Float,
        defaultVal: Float,
        format: (Float) -> String,
        onChanged: (Float) -> Unit
    ) {
        val pad = (20f * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val readout = TextView(this).apply {
            text = format(current)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val steps = 200
        val seek = android.widget.SeekBar(this).apply {
            max = steps
            progress = (((current - minVal) / (maxVal - minVal)).coerceIn(0f, 1f) * steps).roundToInt()
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = minVal + (p / steps.toFloat()) * (maxVal - minVal)
                    readout.text = format(v)
                    onChanged(v)
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    persistMonitoringPrefs()
                    renderMenu()
                }
            })
        }
        container.addView(readout)
        container.addView(seek)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(container)
            .setNeutralButton("Reset") { _, _ ->
                onChanged(defaultVal)
                persistMonitoringPrefs()
                renderMenu()
            }
            .setPositiveButton("Done") { _, _ ->
                persistMonitoringPrefs()
                renderMenu()
            }
            .show()
    }

    private fun promptSavePresetDialog() {
        val input = EditText(this).apply {
            hint = "Preset name (e.g. Daylight 24p)"
            setTextColor(Color.WHITE)
            setHintTextColor(ContextCompat.getColor(context, R.color.erebus_text_secondary))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Save Camera Preset")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val rawName = input.text?.toString()?.trim().orEmpty()
                if (rawName.isNotEmpty()) {
                    val preset = CameraPreset.fromState(rawName, uiState)
                    runInBackground {
                        presetManager.savePreset(preset)
                        postToMainIfAlive { showBanner("Saved preset: $rawName") }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptLoadPresetDialog() {
        runInBackground {
            val presets = presetManager.listPresets()
            postToMainIfAlive {
                if (presets.isEmpty()) {
                    showBanner("No saved presets yet")
                    return@postToMainIfAlive
                }
                val names = presets.map { "${it.name} (${it.fps}p / ${ExposureMath.formatShutterAngle(it.shutterAngleDeg)})" }.toTypedArray()
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Load Camera Preset")
                    .setItems(names) { _, which ->
                        applySavedPreset(presets[which])
                    }
                    .setNeutralButton("Delete Last") { _, _ ->
                        val target = presets.last().name
                        runInBackground {
                            presetManager.deletePreset(target)
                            postToMainIfAlive { showBanner("Deleted preset: $target") }
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun applySavedPreset(preset: CameraPreset) {
        uiState = preset.applyToState(uiState)
        uiState = applyFps(uiState.fps)
        uiState = applyExposureMode(uiState.autoExposure, uiState.eiIso)
        uiState = applyWhiteBalance(uiState.autoWb, uiState.wbKelvin, uiState.tint)
        runCatching {
            nativeCamera?.setOIS(uiState.oisEnabled)
            nativeCamera?.setVideoBin(uiState.binEnabled)
            nativeCamera?.setVideoLosslessCompression(uiState.losslessCompression)
            nativeCamera?.activateCameraSettings()
        }
        if (uiState.lutEnabled && uiState.lutName.contains("Bleach", ignoreCase = true)) {
            loadBundledAssetLut("luts/Erebus_Bleach_Bypass.cube")
        } else if (uiState.lutEnabled) {
            loadBundledAssetLut("luts/Erebus_Cinema_Rec709.cube")
        }
        uiState = uiState.copy(menuOpen = false)
        renderState()
        showBanner("Applied preset: ${preset.name}")
    }

    private fun refreshLastClipThumbnail() {
        if (isSecureCameraMode) return
        runInBackground {
            var loadedThumb: Bitmap? = null
            // 1. Check latest LOG MP4 in clips directory
            val clipsDir = clipsDirOrFallback()
            val latestMp4 = clipsDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") && !f.name.contains("_PENDING") }
                ?.maxByOrNull { it.lastModified() }
            val latestVideoMs = runCatching {
                var bestUri: Uri? = null
                var bestDate = 0L
                val relSel = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
                } else {
                    "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
                }
                val relArg = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) "%Erebus%" else "%.mp4"
                contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_MODIFIED),
                    relSel,
                    arrayOf(relArg),
                    "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        bestDate = c.getLong(1) * 1000L
                        bestUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                    }
                }
                bestUri to bestDate
            }.getOrDefault(null to 0L)
            val latestPhotoMs = runCatching {
                var bestUri: Uri? = null
                var bestDate = 0L
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_MODIFIED, MediaStore.Images.Media.RELATIVE_PATH),
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("%Erebus%"),
                    "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        bestDate = c.getLong(1) * 1000L
                        bestUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                    }
                }
                bestUri to bestDate
            }.getOrDefault(null to 0L)

            val localMp4Ms = latestMp4?.lastModified() ?: 0L
            if (latestMp4 != null && localMp4Ms >= latestPhotoMs.second && localMp4Ms >= latestVideoMs.second) {
                val mmr = MediaMetadataRetriever()
                runCatching {
                    mmr.setDataSource(latestMp4.absolutePath)
                    loadedThumb = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
                runCatching { mmr.release() }
            }
            if (loadedThumb == null && latestVideoMs.first != null && latestVideoMs.second >= latestPhotoMs.second) {
                val mmr = MediaMetadataRetriever()
                runCatching {
                    mmr.setDataSource(this, latestVideoMs.first!!)
                    loadedThumb = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
                runCatching { mmr.release() }
            }
            if (loadedThumb == null && latestPhotoMs.first != null) {
                runCatching {
                    contentResolver.openInputStream(latestPhotoMs.first!!)?.use { s ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        loadedThumb = BitmapFactory.decodeStream(s, null, opts)
                    }
                }
            }

            postToMainIfAlive {
                if (loadedThumb != null) {
                    lastClipThumb.setImageBitmap(loadedThumb)
                    lastClipThumb.visibility = View.VISIBLE
                    lastClipFallbackIcon.visibility = View.GONE
                } else {
                    lastClipThumb.setImageBitmap(null)
                    lastClipThumb.visibility = View.GONE
                    lastClipFallbackIcon.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun refreshTelemetryAndUi() {
        refreshTelemetrySnapshot(runDiskBenchmark = false)
        renderState()
    }

    private fun renderState() {
        val clean = uiState.cleanFeedEnabled
        val hudVis = if (clean) View.GONE else View.VISIBLE
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val recClean = !clean && uiState.isRecording
        val isAppleSimple = uiState.captureMode == CaptureMode.APPLE
        topBar.visibility = hudVis
        valueTilesBar.visibility = if (!clean && !uiState.isRecording && !isAppleSimple) View.VISIBLE else View.GONE
        modeSelectorRow.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.GONE
        actionStrip.visibility = hudVis
        menuBtn.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.GONE
        storageStatusGroup.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.GONE
        lastClipBtn.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.INVISIBLE
        lensPillsContainer.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.GONE
        if (isLand) {
            landscapeLeftRail.visibility = hudVis
        }
        cleanFeedExitHint.visibility = if (clean) View.VISIBLE else View.GONE

        val canFlash = !clean && (currentCameraCapability()?.flashAvailable == true)
        flashToggleBtn.visibility = if (canFlash) View.VISIBLE else View.GONE
        if (canFlash) {
            val activeFlash = uiState.flashMode != FlashMode.OFF
            flashToggleBtn.setImageResource(if (activeFlash) R.drawable.ic_erebus_flash_on else R.drawable.ic_erebus_flash_off)
            flashToggleBtn.setColorFilter(
                ContextCompat.getColor(
                    this,
                    if (activeFlash) R.color.erebus_amber else R.color.erebus_text_secondary
                )
            )
            flashToggleBtn.setBackgroundResource(
                if (activeFlash) R.drawable.bg_erebus_pill_amber else R.drawable.bg_erebus_pill
            )
        }

        zoomPillBtn.visibility = View.GONE
        zoomPillBtn.text = String.format(Locale.US, "%.1fx", uiState.zoomRatio)

        recordingZoomContainer.visibility = View.GONE
        evCompContainer.visibility = View.GONE

        firstStartLoadingGroup.visibility = if (uiState.cameraStarting && uiState.cameraFailedMessage == null && blurredHoldImageView.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        cameraFailedOverlay.visibility = if (!uiState.cameraFailedMessage.isNullOrBlank()) {
            cameraFailedDetail.text = uiState.cameraFailedMessage
            View.VISIBLE
        } else View.GONE

        // Top Bar: Format Chips vs Red Recording Timecode
        formatChipsGroup.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.GONE
        recordingTimecodeGroup.visibility = if (!clean && uiState.isRecording) View.VISIBLE else View.GONE
        chipFpsBtn.visibility = if (uiState.captureMode == CaptureMode.RAW_PHOTO) View.GONE else View.VISIBLE

        val isAppleChipMode = uiState.captureMode == CaptureMode.APPLE
        chipResolutionText.text = uiState.formatResolutionChipLabel()
        chipFpsText.text = uiState.formatFpsChipLabel()
        chipAspectBtn.visibility = if (isAppleChipMode && !isTrueHlg10SupportedForActiveCamera()) {
            View.GONE
        } else {
            View.VISIBLE
        }
        chipAspectText.text = if (isAppleChipMode) {
            if (uiState.appleHdrEnabled && isTrueHlg10SupportedForActiveCamera()) "HDR" else "SDR"
        } else {
            uiState.formatAspectChipLabel()
        }
        chipAspectIcon.visibility = if (isAppleChipMode) View.GONE else View.VISIBLE

        val styleFormatChip = { chip: View, textView: TextView, icon: ImageView, open: Boolean ->
            chip.setBackgroundResource(if (open) R.drawable.bg_erebus_pill_amber else R.drawable.bg_erebus_pill)
            val col = ContextCompat.getColor(this, if (open) R.color.erebus_amber else R.color.erebus_text_primary)
            textView.setTextColor(col)
            icon.setColorFilter(ContextCompat.getColor(this, if (open) R.color.erebus_amber else R.color.erebus_text_secondary))
        }
        styleFormatChip(chipResolutionBtn, chipResolutionText, chipResolutionIcon, uiState.activeFormatChip == FormatChipKind.RESOLUTION)
        styleFormatChip(chipFpsBtn, chipFpsText, chipFpsIcon, uiState.activeFormatChip == FormatChipKind.FPS)
        val aspectHighlighted = if (isAppleChipMode) {
            uiState.appleHdrEnabled
        } else {
            uiState.activeFormatChip == FormatChipKind.ASPECT || uiState.cropPreset != CropPreset.FULL
        }
        styleFormatChip(chipAspectBtn, chipAspectText, chipAspectIcon, aspectHighlighted)

        // Make floating landscape HUD slightly more see-through in Quick Share so framing stays readable.
        topBar.alpha = if (isLand && isAppleChipMode) 0.90f else 1.0f
        valueTilesBar.alpha = if (isLand && isAppleChipMode) 0.72f else 1.0f

        // Format strip visibility & frame tag
        formatStripContainer.visibility = if (!clean && !uiState.isRecording && uiState.activeFormatChip != null) View.VISIBLE else View.GONE
        frameTagPill.text = when {
            isAppleChipMode -> appleCropPresetForOrientation(currentEffectiveRotationDeg()).label
            uiState.captureMode == CaptureMode.RAW_PHOTO && uiState.cropPreset == CropPreset.FULL -> "4:3"
            uiState.cropPreset == CropPreset.FULL -> "Full"
            else -> uiState.cropPreset.label
        }
        (frameTagPill.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val desiredStart = if (!isLand && isAppleChipMode && viewfinderContainer.width > 0 && viewfinderContainer.height > 0) {
                val boxW = viewfinderContainer.height * 9f / 16f
                val inset = ((viewfinderContainer.width - boxW) * 0.5f).coerceAtLeast(0f).toInt()
                inset + (10f * resources.displayMetrics.density).toInt()
            } else {
                (12f * resources.displayMetrics.density).toInt()
            }
            if (lp.marginStart != desiredStart) {
                lp.marginStart = desiredStart
                frameTagPill.layoutParams = lp
            }
        }
        frameTagPill.visibility = if (!clean && !uiState.isRecording && uiState.activeFormatChip == null) View.VISIBLE else View.GONE

        // Storage Remaining / Shots Left & Color Thresholds (< 5m orange, <= 1m red)
        mediaRemainingText.text = uiState.formatStorageRemainingLabel()
        val remColor = when {
            uiState.captureMode != CaptureMode.RAW_PHOTO && uiState.remainingSeconds in 1..60 -> R.color.erebus_red
            uiState.captureMode != CaptureMode.RAW_PHOTO && uiState.remainingSeconds in 61..299 -> R.color.erebus_warning_orange
            else -> R.color.erebus_text_secondary
        }
        mediaRemainingText.setTextColor(ContextCompat.getColor(this, remColor))
        storageIcon.setColorFilter(ContextCompat.getColor(this, remColor))

        batteryTempText.text = if (uiState.isRecording || uiState.batteryTempC >= 43f) {
            String.format(Locale.US, "%d%% · %.0f°C", uiState.batteryPercent, uiState.batteryTempC)
        } else {
            "${uiState.batteryPercent}%"
        }
        batteryTempText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    uiState.batteryPercent <= 15 || uiState.batteryTempC >= 44f -> R.color.erebus_warning_orange
                    else -> R.color.erebus_text_secondary
                }
            )
        )

        // Warnings Card Stack
        val simWarning = uiState.simulatedWarningText(BuildConfig.DEBUG)
        val fallbackWarn = if (uiState.captureMode == CaptureMode.LOG_VIDEO) {
            uiState.logFallbackWarning ?: capabilityReport?.featureGate?.logVideoEncoder?.let { cap ->
                when {
                    !cap.logVideoSupported -> "LOG VIDEO UNSUPPORTED (NO SURFACE ENCODER)"
                    !cap.hevc10BitSupported && cap.h264Supported -> "H.264 8-BIT FALLBACK (NO HEVC 10-BIT)"
                    else -> null
                }
            }
        } else null
        val persistentBannerText = listOfNotNull(simWarning, fallbackWarn).joinToString(" · ")
        if (persistentBannerText.isNotEmpty()) {
            simulatedCameraBanner.text = persistentBannerText
            warningCardContainer.visibility = View.VISIBLE
        } else if (!warningCardTransient) {
            warningCardContainer.visibility = View.GONE
        }

        // Timecode (20sp Red when recording) + live FPS · Drop · Size meter
        timecodeText.text = ExposureMath.formatTimecode(
            uiState.recordedFrames,
            uiState.fps,
            uiState.recStartTimecodeFrames
        )
        recordRateText.visibility = if (uiState.isRecording) View.VISIBLE else View.GONE
        audioLevelBarContainer.visibility = if (uiState.isRecording && uiState.recordAudio) View.VISIBLE else View.GONE
        if (uiState.isRecording) {
            val fpsShown = if (uiState.writtenFps > 0.1f) uiState.writtenFps else uiState.fps.toFloat()
            recordRateText.text = String.format(
                Locale.US,
                "%.1f fps · Drop %d · %s",
                fpsShown,
                uiState.droppedFrames,
                uiState.formatRecordingBytesLabel()
            )
            recordRateText.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (uiState.droppedFrames > 0) R.color.erebus_red else R.color.erebus_text_primary
                )
            )
            if (uiState.recordAudio) {
                val trackPx = audioLevelBarContainer.width.takeIf { it > 0 }
                    ?: (36f * resources.displayMetrics.density).roundToInt()
                val fillPx = (trackPx * uiState.audioLevelNorm.coerceIn(0f, 1f)).roundToInt().coerceAtLeast(2)
                val lp = audioLevelBarFill.layoutParams
                if (lp.width != fillPx) {
                    lp.width = fillPx
                    audioLevelBarFill.layoutParams = lp
                }
                val barColor = when {
                    uiState.audioLevelNorm > 0.92f -> ContextCompat.getColor(this, R.color.erebus_red)
                    uiState.audioLevelNorm > 0.75f -> ContextCompat.getColor(this, R.color.erebus_amber)
                    else -> Color.parseColor("#4CAF50")
                }
                audioLevelBarFill.setBackgroundColor(barColor)
            }
        }

        recBorderOverlay.visibility = View.GONE

        // Hasselblad Orange Video Shutter / White Photo Shutter / Red Stop Square
        recordBtn.alpha = if (uiState.photoCapturing) 0.55f else 1.0f
        photoBurstProgressRing.updateProgress(uiState.photoBurstCaptureIndex, uiState.photoBurstCaptureTotal)
        photoBurstProgressRing.setIndeterminateBusy(uiState.photoCapturing && uiState.photoBurstCaptureTotal <= 1)
        if (uiState.backgroundMergeCount > 0) {
            backgroundMergeBadge.visibility = View.VISIBLE
            val qExtra = if (uiState.backgroundMergeCount > 1) " (+${uiState.backgroundMergeCount - 1})" else ""
            backgroundMergeText.text = "Merging ${uiState.formatResolutionChipLabel()} · ${uiState.backgroundMergePercent}%$qExtra"
        } else {
            backgroundMergeBadge.visibility = View.GONE
        }
        syncBurstGyroSensorRegistration()
        recordBtn.setBackgroundResource(
            when {
                uiState.captureMode == CaptureMode.RAW_PHOTO -> R.drawable.bg_shutter_photo
                uiState.isRecording -> R.drawable.bg_rec_active
                else -> R.drawable.bg_rec_circle
            }
        )

        // Mode Carousel
        modeSelectorRow.alpha = if (uiState.isRecording) 0.42f else 1.0f
        val updateModeItem = { tv: TextView, dot: View, mode: CaptureMode ->
            if (tv.text?.toString() != mode.label) {
                tv.text = mode.label
            }
            val selected = uiState.captureMode == mode
            tv.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.erebus_amber else R.color.erebus_text_secondary
                )
            )
            dot.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
        updateModeItem(modeRawPhotoBtn, modeRawPhotoDot, CaptureMode.RAW_PHOTO)
        updateModeItem(modeRawVideoBtn, modeRawVideoDot, CaptureMode.RAW_VIDEO)
        updateModeItem(modeLogVideoBtn, modeLogVideoDot, CaptureMode.LOG_VIDEO)
        updateModeItem(modeNormalBtn, modeNormalDot, CaptureMode.NORMAL)
        updateModeItem(modeAppleBtn, modeAppleDot, CaptureMode.APPLE)

        // Disable & dim Camera Flip in RAW modes when front has no RAW
        val hasFrontRaw = capabilityReport?.cameras?.any { it.lensFacing == "FRONT" && it.supportsRawSensor } ?: false
        val flipDimmed = (uiState.captureMode == CaptureMode.RAW_PHOTO || uiState.captureMode == CaptureMode.RAW_VIDEO) && !hasFrontRaw && !uiState.useFakeCamera
        flipCameraBtn.visibility = if (!clean && !uiState.isRecording) View.VISIBLE else View.INVISIBLE
        flipCameraBtn.alpha = if (flipDimmed) 0.35f else 1.0f

        // Bottom Value Tiles (EI | Shutter | WB | Focus | [Look in LOG] | Monitor)
        TextFitHelper.fitWhenLaidOut(tileEiValue, uiState.homeTileDisplayValue(ParameterTile.EI), 13f, 11f, maxLines = 2)
        TextFitHelper.fitWhenLaidOut(tileShutterValue, uiState.homeTileDisplayValue(ParameterTile.SHUTTER), 13f, 11f, maxLines = 2)
        TextFitHelper.fitWhenLaidOut(tileWbValue, uiState.homeTileDisplayValue(ParameterTile.WB), 13f, 11f, maxLines = 2)
        TextFitHelper.fitWhenLaidOut(tileFocusValue, uiState.homeTileDisplayValue(ParameterTile.FOCUS), 13f, 11f, maxLines = 2)
        TextFitHelper.fitWhenLaidOut(tileLutValue, uiState.homeTileDisplayValue(ParameterTile.LUT), 13f, 11f, maxLines = 2)
        TextFitHelper.fitWhenLaidOut(tileMonitorValue, uiState.homeTileDisplayValue(ParameterTile.MONITOR), 13f, 11f, maxLines = 2)

        tileViews[ParameterTile.LUT]?.visibility = View.VISIBLE
        val isAppleMode = uiState.captureMode == CaptureMode.APPLE
        tileViews[ParameterTile.MONITOR]?.visibility = if (isAppleMode) View.GONE else View.VISIBLE
        if (isAppleMode && uiState.homeSheetKind == HomeSheetKind.MONITOR) {
            uiState = uiState.copy(homeSheetKind = HomeSheetKind.NONE)
        }

        val styleValueTile = { tile: ParameterTile, tv: TextView, icon: ImageView ->
            val stateTv = tileStateViews[tile]
            val stateWord = uiState.tileStateLabel(tile)
            val isManual = uiState.controlState(tile) == ControlStateKind.MANUAL
            val col = ContextCompat.getColor(
                this,
                if (isManual) R.color.erebus_amber else R.color.erebus_text_secondary
            )
            tv.setTextColor(col)
            icon.setColorFilter(col)
            stateTv?.let { stv ->
                TextFitHelper.fitWhenLaidOut(stv, stateWord, 11f, 11f, maxLines = 2)
                stv.setTextColor(col)
            }
        }
        styleValueTile(ParameterTile.EI, tileEiValue, tileEiIcon)
        styleValueTile(ParameterTile.SHUTTER, tileShutterValue, tileShutterIcon)
        styleValueTile(ParameterTile.WB, tileWbValue, tileWbIcon)
        styleValueTile(ParameterTile.FOCUS, tileFocusValue, tileFocusIcon)
        styleValueTile(ParameterTile.LUT, tileLutValue, tileLutIcon)
        styleValueTile(ParameterTile.MONITOR, tileMonitorValue, tileMonitorIcon)

        // Bottom Interactive Sheets: Dial | Look Strip | Monitor Grid
        val showBottomSheet = !clean && !uiState.isRecording &&
            (uiState.homeSheetKind == HomeSheetKind.DIAL ||
                uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP ||
                uiState.homeSheetKind == HomeSheetKind.MONITOR)
        bottomSheetPanel.visibility = if (showBottomSheet) View.VISIBLE else View.GONE
        dialSheetContent.visibility = if (uiState.homeSheetKind == HomeSheetKind.DIAL) View.VISIBLE else View.GONE
        lookStripContent.visibility = if (uiState.homeSheetKind == HomeSheetKind.LOOK_STRIP) View.VISIBLE else View.GONE
        monitorSheetContent.visibility = if (uiState.homeSheetKind == HomeSheetKind.MONITOR) View.VISIBLE else View.GONE

        // Update 2x4 Monitor Grid Cards
        val styleMonCard = { card: View, icon: ImageView, labelTv: TextView, label: String, active: Boolean ->
            TextFitHelper.fitWhenLaidOut(labelTv, label, 11.5f, 11f, maxLines = 2)
            card.setBackgroundResource(if (active) R.drawable.bg_erebus_card_amber else R.drawable.bg_erebus_card)
            val tintCol = ContextCompat.getColor(this, if (active) R.color.erebus_amber else R.color.erebus_text_secondary)
            icon.setColorFilter(tintCol)
            labelTv.setTextColor(ContextCompat.getColor(this, if (active) R.color.erebus_amber else R.color.erebus_text_primary))
        }
        styleMonCard(monHistCard, monHistIcon, monHistLabel, "Histogram", uiState.histogramEnabled)
        styleMonCard(monWaveCard, monWaveIcon, monWaveLabel, "Waveform", uiState.waveformEnabled)
        styleMonCard(monZebraCard, monZebraIcon, monZebraLabel, if (uiState.zebraThresholdPct > 0) "Zebra ${uiState.zebraThresholdPct}%" else "Zebra", uiState.zebraThresholdPct > 0)
        styleMonCard(monPeakCard, monPeakIcon, monPeakLabel, when (uiState.focusPeakingLevel) { 1 -> "Peaking lo"; 2 -> "Peaking"; else -> "Peaking" }, uiState.focusPeakingLevel > 0)
        styleMonCard(monFalseCard, monFalseIcon, monFalseLabel, "False colour", uiState.falseColourEnabled)
        styleMonCard(monGuideCard, monGuideIcon, monGuideLabel, "Guides", uiState.safeAreaEnabled)
        styleMonCard(monLevelCard, monLevelIcon, monLevelLabel, "Level", uiState.levelEnabled)
        styleMonCard(monMagnifyCard, monMagnifyIcon, monMagnifyLabel, "Magnify", uiState.focusMagnifyEnabled)

        populateLensPills()
        applyViewportMagnification()

        cinemaMenuInclude.visibility = if (!clean && uiState.menuOpen) View.VISIBLE else View.GONE
    }

    private fun showBanner(message: String) {
        statusBannerText.text = message
        statusBannerText.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideBannerRunnable)
        mainHandler.postDelayed(hideBannerRunnable, 4000L)
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // NativeCamera.CameraSessionListener
    override fun onCameraStarted() {}

    override fun onCameraDisconnected() {
        postToMainIfAlive {
            showBanner("Camera disconnected; switching to safe idle")
            if (uiState.isRecording) stopRecordingSession("Camera disconnected")
        }
    }

    override fun onCameraError(error: Int) {
        postToMainIfAlive {
            ErebusLogger.e(TAG, "Camera session error code=$error")
            showBanner("Camera error $error")
        }
    }

    override fun onCameraSessionStateChanged(state: NativeCamera.CameraState?) {}

    override fun onCameraExposureStatus(iso: Int, exposureTime: Long) {
        postToMainIfAlive {
            if (uiState.autoExposure) {
                uiState = uiState.copy(eiIso = iso, exposureNs = exposureTime)
                renderState()
            }
        }
    }

    override fun onCameraAutoFocusStateChanged(state: NativeCamera.CameraFocusState?, focusDistance: Float) {
        postToMainIfAlive {
            if (uiState.autoFocus && focusDistance >= 0f) {
                uiState = uiState.copy(focusDistanceDiopters = focusDistance)
                renderState()
            }
        }
    }

    override fun onCameraAutoExposureStateChanged(state: NativeCamera.CameraExposureState?) {}
    override fun onCameraHdrImageCaptureProgress(progress: Int) {}
    override fun onCameraHdrImageCaptureFailed() {}
    override fun onCameraHdrImageCaptureCompleted() {}
    override fun onMemoryAdjusting() {}
    override fun onMemoryStable() {}

    // Hardware volume keys act as shutter/record trigger (ignore long-press repeats)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            !uiState.menuOpen
        ) {
            if (event?.repeatCount == 0 && recordBtn.isEnabled) {
                recordBtn.performClick()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            !uiState.menuOpen
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // NativeCamera.CameraRawPreviewListener
    override fun onRawPreviewCreated(bitmap: Bitmap?) {}
    override fun onRawPreviewUpdated() {}
}
