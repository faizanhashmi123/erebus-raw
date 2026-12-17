package com.erebus.raw.ui;

import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.LifecycleObserver;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import com.erebus.raw.BuildConfig;
import com.erebus.raw.CameraActivity;
import com.erebus.raw.R;
import com.erebus.raw.Util;
import com.erebus.raw.camera.NativeCameraBuffer;
import com.erebus.raw.cinema.CropGeometry;
import com.erebus.raw.cinema.CropPreset;
import com.erebus.raw.cinema.CropRectPx;
import com.erebus.raw.model.SettingsViewModel;
import com.erebus.raw.recording.ExportEstimator;
import com.erebus.raw.recording.ExportSpaceCheck;
import com.erebus.raw.ui.TextFitHelper;
import com.erebus.raw.worker.State;
import com.erebus.raw.worker.VideoProcessWorker;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import kotlin.Unit;

public class ConvertVideoFragment extends Fragment implements LifecycleObserver, RawVideoAdapter.OnClipActionListener {
    private ActivityResultLauncher<Intent> mSelectDocumentLauncher;
    private RecyclerView mFileList;
    private View mNoFiles;
    private View mLoading;
    private TextView mClipsSummaryText;
    private TextView mFilterAllChip;
    private TextView mFilterRawChip;
    private TextView mFilterLogChip;
    private TextView mFilterNormalChip;
    private TextView mFilterPhotoChip;
    private String mActiveFilter = "ALL";

    private RawVideoAdapter mAdapter;
    private VideoEntry mSelectedVideo;
    private VideoEntry mDetailEntry;
    private VideoProcessWorker.WorkerMode mWorkerMode;
    private int mNumFramesToMerge;
    private boolean mDeleteAfterExport;
    private boolean mCorrectVignette;

    // Detail screen views (Screen 2)
    private View mDetailOverlay;
    private TextView mDetailClipName;
    private com.github.chrisbanes.photoview.PhotoView mDetailThumbnail;
    private TextureView mDetailVideoTexture;
    private CropDragOverlayView mDetailCropOverlay;
    private View mDetailScrubRow;
    private ImageButton mDetailPlayPauseBtn;
    private SeekBar mDetailScrubSeekBar;
    private TextView mDetailScrubCurText;
    private TextView mDetailScrubDurText;
    private final Handler mPlaybackHandler = new Handler(Looper.getMainLooper());
    private MediaPlayer mDetailMediaPlayer;
    private Surface mDetailVideoSurface;
    private MediaPlayer mDetailRawAudioPlayer;
    private boolean mIsPlayingDetail = false;
    private long mRawPlayStartWallMs = 0L;
    private float mRawPlayOffsetMs = 0f;
    private final com.erebus.raw.processor.NativeProcessor mPlaybackProcessor = new com.erebus.raw.processor.NativeProcessor();
    private final java.util.concurrent.ExecutorService mRawDecodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile long mRawPlaybackSessionHandle = 0L;
    private volatile int mRawPlaybackFrameCount = 0;
    private final java.util.concurrent.atomic.AtomicBoolean mRawDecodeInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile int mLastDecodedFrameIdx = -1;
    private Bitmap mRawPlaybackReusableBmp = null;
    private View mDetailCropControlsPanel;
    private LinearLayout mDetailCropPresetsRow;
    private TextView mDetailCropSummaryText;
    private LinearLayout mDetailMetaPillsRow;
    private TextView mDetailMetaPrimary;
    private TextView mDetailMetaSecondary;
    private ProgressBar mDetailProgressBar;
    private TextView mDetailStatusText;
    private TextView mDetailExportDngBtn;
    private TextView mDetailExportMlvBtn;
    private TextView mDetailOpenWithBtn;
    private TextView mDetailShareBtn;
    private TextView mDetailDeleteBtn;
    private TextView mDetailMoveBtn;
    private TextView mSelectModeChip;
    private View mMultiSelectBar;
    private TextView mMultiSelectCountText;
    private TextView mMultiSelectAllBtn;
    private TextView mMultiSelectDeleteBtn;
    private TextView mMultiSelectCancelBtn;

    // Export clip bottom sheet (Screen 3)
    private View mExportSheetOverlay;
    private TextView mExportSheetTitleText;
    private View mExportOptDngCard;
    private View mExportOptMlvCard;
    private View mExportOptBothCard;
    private View mExportOptMp4Card;
    private View mExportOptDngRadio;
    private View mExportOptMlvRadio;
    private View mExportOptBothRadio;
    private View mExportOptMp4Radio;
    private CheckBox mDetailBurnCropCheckbox;
    private TextView mExportSheetSpaceText;
    private View mExportSheetConfirmBtn;

    private CropPreset mDetailCropPreset = CropPreset.FULL;
    private float mDetailCropPanX = 0f;
    private float mDetailCropPanY = 0f;
    private boolean mDetailBurnCrop = false;
    private VideoProcessWorker.WorkerMode mChosenSheetMode = VideoProcessWorker.WorkerMode.EXPORT;
    private VideoProcessWorker.WorkerMode mActiveExportMode = VideoProcessWorker.WorkerMode.EXPORT;
    private boolean mQueueAllPending = false;

    static final String AUDIO_TAG = "audio";
    static final String VIDEO_TAG = "video";

    public static ConvertVideoFragment newInstance() {
        return new ConvertVideoFragment();
    }

    private static String normalisedName(String name) {
        if (name == null) return null;
        String[] parts = name.split("\\.");
        if (parts.length == 3) {
            return parts[0].toUpperCase(Locale.ROOT);
        }
        if (name.contains(".")) {
            name = name.substring(0, name.lastIndexOf('.'));
        }
        return name.toUpperCase(Locale.ROOT);
    }

    private static boolean isVideo(Util.DocumentFileEntry file) {
        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(file.mimeType)) return false;
        String name = file.displayName;
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith("_log_pending.mp4") || lower.endsWith("_normal_pending.mp4")) return false;
        return lower.endsWith("zip") || lower.endsWith("container") || lower.endsWith(".mp4");
    }

    private static boolean isAudio(Util.DocumentFileEntry file) {
        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(file.mimeType)) return false;
        String name = file.displayName;
        return name != null && name.toLowerCase(Locale.ROOT).endsWith("wav");
    }

    private static boolean isGcsv(Util.DocumentFileEntry file) {
        String name = file.displayName;
        return name != null && name.toLowerCase(Locale.ROOT).endsWith("gcsv");
    }

    private static boolean isSidecarJson(Util.DocumentFileEntry file) {
        String name = file.displayName;
        return name != null && name.toLowerCase(Locale.ROOT).endsWith("json");
    }

    private boolean deleteEntry(VideoEntry entry) {
        boolean deleted = false;
        if (entry.isRawPhoto()) {
            for (Uri uri : entry.getVideoUris()) {
                try {
                    int rows = requireContext().getContentResolver().delete(uri, null, null);
                    deleted |= (rows > 0);
                } catch (Exception ignored) {
                    deleted |= Util.DeleteUri(requireContext(), uri);
                }
            }
            if (entry.getCompanionPreviewUri() != null) {
                try {
                    int rows = requireContext().getContentResolver().delete(entry.getCompanionPreviewUri(), null, null);
                    deleted |= (rows > 0);
                } catch (Exception ignored) {
                    deleted |= Util.DeleteUri(requireContext(), entry.getCompanionPreviewUri());
                }
            }
            return deleted;
        }
        deleted = Util.DeleteUri(requireContext(), entry.getAudioUri());
        deleted |= Util.DeleteUri(requireContext(), entry.getGcsvUri());
        deleted |= Util.DeleteUri(requireContext(), entry.getSidecarJsonUri());
        for (Uri uri : entry.getVideoUris()) {
            boolean mediaDeleted = false;
            if ("content".equals(uri.getScheme()) && uri.toString().contains("/media/")) {
                try {
                    mediaDeleted = requireContext().getContentResolver().delete(uri, null, null) > 0;
                } catch (Exception ignored) {
                }
            }
            deleted |= mediaDeleted || Util.DeleteUri(requireContext(), uri);
        }
        return deleted;
    }

    private void loadSettings(SharedPreferences sharedPrefs) {
        ProgressBar mergeFramesSeekBar = requireView().findViewById(R.id.mergeFramesSeekBar);
        CheckBox deleteAfterExportCheckbox = requireView().findViewById(R.id.deleteAfterExport);
        CheckBox correctVignetteCheckbox = requireView().findViewById(R.id.correctVignette);

        mDeleteAfterExport = sharedPrefs.getBoolean(SettingsViewModel.PREFS_KEY_RAW_VIDEO_DELETE_AFTER_EXPORT, false);
        mCorrectVignette = sharedPrefs.getBoolean(SettingsViewModel.PREFS_KEY_RAW_VIDEO_CORRECT_VIGNETTE, true);
        mNumFramesToMerge = sharedPrefs.getInt(SettingsViewModel.PREFS_KEY_RAW_VIDEO_MERGE_FRAMES, 0);

        deleteAfterExportCheckbox.setChecked(mDeleteAfterExport);
        correctVignetteCheckbox.setChecked(mCorrectVignette);
        mergeFramesSeekBar.setProgress(mNumFramesToMerge / 4);
    }

    private void saveSettings(SharedPreferences sharedPrefs) {
        sharedPrefs.edit()
                .putBoolean(SettingsViewModel.PREFS_KEY_RAW_VIDEO_DELETE_AFTER_EXPORT, mDeleteAfterExport)
                .putBoolean(SettingsViewModel.PREFS_KEY_RAW_VIDEO_CORRECT_VIGNETTE, mCorrectVignette)
                .putInt(SettingsViewModel.PREFS_KEY_RAW_VIDEO_MERGE_FRAMES, mNumFramesToMerge)
                .apply();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.convert_video_fragment, container, false);
    }

    private Uri getExportUri() {
        SharedPreferences sharedPrefs =
                requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
        String exportUriString = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, null);
        return exportUriString == null ? null : Uri.parse(exportUriString);
    }

    @Override
    public void onAttach(@NonNull Context context) {
        super.onAttach(context);
        mSelectDocumentLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK) {
                        Intent data = result.getData();
                        if (data != null && data.getData() != null) {
                            final int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                            Uri uri = data.getData();
                            if (getActivity() != null) {
                                getActivity().getContentResolver().takePersistableUriPermission(uri, takeFlags);
                                SharedPreferences sharedPrefs =
                                        getActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
                                sharedPrefs.edit()
                                        .putString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, uri.toString())
                                        .apply();

                                if (mQueueAllPending && mAdapter != null) {
                                    VideoProcessWorker.WorkerMode pendingMode = mWorkerMode != null
                                            ? mWorkerMode : VideoProcessWorker.WorkerMode.EXPORT;
                                    for (VideoEntry item : mAdapter.getItems()) {
                                        if (!item.isLogVideo() && !item.isRawPhoto()) {
                                            doQueueItemWithMode(item, pendingMode);
                                        }
                                    }
                                    mQueueAllPending = false;
                                } else if (mSelectedVideo != null) {
                                    startWorker(mSelectedVideo, uri, mNumFramesToMerge, mWorkerMode);
                                    if (mAdapter != null) {
                                        mAdapter.update(mSelectedVideo.getName(), true, null, -1);
                                    }
                                }
                            }
                        }
                        mSelectedVideo = null;
                        mQueueAllPending = false;
                        mWorkerMode = null;
                    }
                });
    }

    private void addVideoEntries(Map<String, VideoEntry> entries, DocumentFile root, boolean isInternal) {
        if (root == null || !root.exists()) return;

        ArrayList<Util.DocumentFileEntry> documentFiles = Util.listFiles(getContext(), root.getUri());
        Uri exportUri = getExportUri();
        DocumentFile exportDocumentFile = exportUri != null ? DocumentFile.fromTreeUri(requireContext(), exportUri) : null;

        for (Util.DocumentFileEntry documentFile : documentFiles) {
            String name = normalisedName(documentFile.displayName);
            if (name == null) continue;

            Uri uri = documentFile.uri;
            VideoEntry entry = entries.get(name);
            boolean isVideo = isVideo(documentFile);
            boolean isAudio = isAudio(documentFile);
            boolean gcsv = isGcsv(documentFile);
            boolean sidecar = isSidecarJson(documentFile);

            if (entry == null && (isAudio || isVideo)) {
                entry = new VideoEntry(name);
                entries.put(name, entry);
                entry.setIsInternal(isInternal);
                entry.setAlreadyExported(exportDocumentFile != null && exportDocumentFile.findFile(name) != null);
            }

            if (entry != null) {
                if (isVideo) {
                    if (entry.getVideoUris().isEmpty()) {
                        entry.addVideoUri(uri);
                        entry.setCreatedAt(documentFile.lastModified);
                        entry.addSizeBytes(documentFile.sizeBytes);
                    }
                    if (documentFile.displayName != null
                            && documentFile.displayName.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
                        entry.setIsLogVideo(true);
                        if (documentFile.displayName.toUpperCase(Locale.ROOT).contains("_NORMAL")) {
                            entry.setIsNormalVideo(true);
                        }
                    }
                } else if (isAudio) {
                    entry.setAudioUri(uri);
                    entry.addSizeBytes(documentFile.sizeBytes);
                } else if (gcsv) {
                    entry.setGcsvUri(uri);
                } else if (sidecar) {
                    entry.setSidecarJsonUri(uri);
                }
            }
        }
    }

    private void addRawPhotoEntries(Map<String, VideoEntry> entries) {
        if (getContext() == null) return;
        String[] projection = new String[] {
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT
        };
        String selection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Images.Media.RELATIVE_PATH + " LIKE ? AND (" + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ? OR " + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?)"
                : "(" + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ? OR " + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?)";
        String[] args = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? new String[] {"%Erebus%", "%.dng", "%.jpg"}
                : new String[] {"EREBUS_%.dng", "EREBUS_%.jpg"};

        final class PendingJpg {
            final Uri uri;
            final String disp;
            final long size;
            final long createdMs;
            final int w;
            final int h;
            PendingJpg(Uri uri, String disp, long size, long createdMs, int w, int h) {
                this.uri = uri; this.disp = disp; this.size = size; this.createdMs = createdMs; this.w = w; this.h = h;
            }
        }
        Map<String, PendingJpg> jpgCandidates = new HashMap<>();
        try (Cursor c = requireContext().getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                MediaStore.Images.Media.DATE_MODIFIED + " DESC"
        )) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String disp = c.getString(1);
                long size = c.getLong(2);
                long dateModSec = c.getLong(3);
                int w = c.getInt(4);
                int h = c.getInt(5);
                if (disp == null) continue;
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                String lower = disp.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                    int fltIdx = disp.toUpperCase(Locale.ROOT).indexOf("_FLT_");
                    String rawBase = (fltIdx > 0) ? disp.substring(0, fltIdx) : disp;
                    String jpgKey = normalisedName(rawBase);
                    if (jpgKey != null && !jpgCandidates.containsKey(jpgKey)) {
                        jpgCandidates.put(jpgKey, new PendingJpg(uri, disp, size, dateModSec * 1000L, w, h));
                    }
                    continue;
                }
                String key = normalisedName(disp);
                if (key == null || entries.containsKey(key)) continue;
                VideoEntry entry = new VideoEntry(key);
                entry.addVideoUri(uri);
                entry.addSizeBytes(size);
                entry.setCreatedAt(dateModSec * 1000L);
                entry.setRawPhotoInfo(w, h, "4:3");
                entries.put(key, entry);
            }
            for (Map.Entry<String, PendingJpg> pair : jpgCandidates.entrySet()) {
                PendingJpg jpg = pair.getValue();
                VideoEntry owner = entries.get(pair.getKey());
                if (owner != null) {
                    owner.setCompanionPreviewUri(jpg.uri);
                    owner.addSizeBytes(jpg.size);
                } else if (!entries.containsKey(pair.getKey())) {
                    VideoEntry jpgOnly = new VideoEntry(pair.getKey());
                    jpgOnly.addVideoUri(jpg.uri);
                    jpgOnly.addSizeBytes(jpg.size);
                    jpgOnly.setCreatedAt(jpg.createdMs);
                    jpgOnly.setRawPhotoInfo(jpg.w, jpg.h, "JPEG");
                    entries.put(pair.getKey(), jpgOnly);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void addMediaStoreVideoEntries(Map<String, VideoEntry> entries) {
        if (getContext() == null) return;
        String[] projection = new String[] {
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_MODIFIED
        };
        String selection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Video.Media.RELATIVE_PATH + " LIKE ? AND " + MediaStore.Video.Media.DISPLAY_NAME + " LIKE ?"
                : MediaStore.Video.Media.DISPLAY_NAME + " LIKE ?";
        String[] args = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? new String[] {"%Erebus%", "%.mp4"}
                : new String[] {"%.mp4"};
        try (Cursor c = requireContext().getContentResolver().query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                MediaStore.Video.Media.DATE_MODIFIED + " DESC"
        )) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String disp = c.getString(1);
                long size = c.getLong(2);
                long dateModSec = c.getLong(3);
                if (disp == null) continue;
                String name = normalisedName(disp);
                if (name == null) continue;
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                VideoEntry entry = entries.get(name);
                if (entry == null) {
                    entry = new VideoEntry(name);
                    entries.put(name, entry);
                    entry.setIsInternal(true);
                }
                if (entry.getVideoUris().isEmpty()) {
                    entry.addVideoUri(uri);
                    entry.setCreatedAt(dateModSec * 1000L);
                    entry.addSizeBytes(size);
                }
                entry.setIsLogVideo(true);
                if (disp.toUpperCase(Locale.ROOT).contains("_NORMAL")) {
                    entry.setIsNormalVideo(true);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private Collection<VideoEntry> getVideos() {
        SharedPreferences sharedPrefs =
                requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
        Map<String, VideoEntry> entries = new HashMap<>();

        addMediaStoreVideoEntries(entries);

        String tempUri1 = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_TEMP_OUTPUT_URI, null);
        if (tempUri1 != null && !tempUri1.isEmpty()) {
            addVideoEntries(entries, DocumentFile.fromTreeUri(requireContext(), Uri.parse(tempUri1)), false);
        }

        String tempUri2 = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_TEMP_OUTPUT_URI_2, null);
        if (tempUri2 != null && !tempUri2.isEmpty()) {
            addVideoEntries(entries, DocumentFile.fromTreeUri(requireContext(), Uri.parse(tempUri2)), false);
        }

        if (getActivity() != null) {
            File outputDir = new File(getActivity().getFilesDir(), VideoProcessWorker.VIDEOS_PATH);
            addVideoEntries(entries, DocumentFile.fromFile(outputDir), true);

            File extClipsDir = getActivity().getExternalFilesDir("clips");
            if (extClipsDir != null && extClipsDir.exists()) {
                addVideoEntries(entries, DocumentFile.fromFile(extClipsDir), true);
            }

            SharedPreferences cinemaPrefs = requireActivity().getSharedPreferences("erebus_cinema_prefs", Context.MODE_PRIVATE);
            String cinemaSaf = cinemaPrefs.getString("saf_tree_uri", null);
            if (cinemaSaf != null && !cinemaSaf.isEmpty()) {
                addVideoEntries(entries, DocumentFile.fromTreeUri(requireContext(), Uri.parse(cinemaSaf)), false);
            }
        }

        String exportUriString = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, null);
        if (exportUriString != null) {
            addVideoEntries(entries, DocumentFile.fromTreeUri(requireContext(), Uri.parse(exportUriString)), false);
        }

        addRawPhotoEntries(entries);

        return entries.values().stream()
                .sorted(Comparator.comparingLong(VideoEntry::getCreatedAt).reversed())
                .collect(Collectors.toList());
    }

    private int gridSpanCount() {
        int orientation = getResources().getConfiguration().orientation;
        return orientation == Configuration.ORIENTATION_LANDSCAPE ? 5 : 3;
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mFileList != null && mFileList.getLayoutManager() instanceof GridLayoutManager) {
            ((GridLayoutManager) mFileList.getLayoutManager()).setSpanCount(gridSpanCount());
        }
        applyResponsiveExportSheetLayout();
    }

    private void applyResponsiveExportSheetLayout() {
        if (getView() == null || getContext() == null) return;
        View card = getView().findViewById(R.id.exportSheetCard);
        if (card == null || !(card.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isLandscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (isLandscape) {
            int sideW = Math.min(Math.round(420f * density), Math.max(Math.round(300f * density), Math.round(dm.widthPixels * 0.56f)));
            lp.width = sideW;
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.gravity = Gravity.END;
        } else {
            lp.width = Math.min(Math.round(560f * density), dm.widthPixels);
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        }
        card.setLayoutParams(lp);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        mFileList = view.findViewById(R.id.fileList);
        mNoFiles = view.findViewById(R.id.noFiles);
        mLoading = view.findViewById(R.id.loading);
        mClipsSummaryText = view.findViewById(R.id.clipsSummaryText);
        mFilterAllChip = view.findViewById(R.id.filterAllChip);
        mFilterRawChip = view.findViewById(R.id.filterRawChip);
        mFilterLogChip = view.findViewById(R.id.filterLogChip);
        mFilterNormalChip = view.findViewById(R.id.filterNormalChip);
        mFilterPhotoChip = view.findViewById(R.id.filterPhotoChip);
        mSelectModeChip = view.findViewById(R.id.selectModeChip);
        mMultiSelectBar = view.findViewById(R.id.multiSelectBar);
        mMultiSelectCountText = view.findViewById(R.id.multiSelectCountText);
        mMultiSelectAllBtn = view.findViewById(R.id.multiSelectAllBtn);
        mMultiSelectDeleteBtn = view.findViewById(R.id.multiSelectDeleteBtn);
        mMultiSelectCancelBtn = view.findViewById(R.id.multiSelectCancelBtn);

        mDetailOverlay = view.findViewById(R.id.clipDetailOverlay);
        mDetailClipName = view.findViewById(R.id.detailClipName);
        mDetailThumbnail = view.findViewById(R.id.detailThumbnail);
        mDetailVideoTexture = view.findViewById(R.id.detailVideoTexture);
        mDetailCropOverlay = view.findViewById(R.id.detailCropOverlay);
        mDetailScrubRow = view.findViewById(R.id.detailScrubRow);
        mDetailPlayPauseBtn = view.findViewById(R.id.detailPlayPauseBtn);
        mDetailScrubSeekBar = view.findViewById(R.id.detailScrubSeekBar);
        mDetailScrubCurText = view.findViewById(R.id.detailScrubCurText);
        mDetailScrubDurText = view.findViewById(R.id.detailScrubDurText);
        mDetailCropControlsPanel = view.findViewById(R.id.detailCropControlsPanel);
        mDetailCropPresetsRow = view.findViewById(R.id.detailCropPresetsRow);
        mDetailCropSummaryText = view.findViewById(R.id.detailCropSummaryText);
        mDetailMetaPillsRow = view.findViewById(R.id.detailMetaPillsRow);
        mDetailMetaPrimary = view.findViewById(R.id.detailMetaPrimary);
        mDetailMetaSecondary = view.findViewById(R.id.detailMetaSecondary);
        mDetailProgressBar = view.findViewById(R.id.detailProgressBar);
        mDetailStatusText = view.findViewById(R.id.detailStatusText);
        mDetailExportDngBtn = view.findViewById(R.id.detailExportDngBtn);
        mDetailExportMlvBtn = view.findViewById(R.id.detailExportMlvBtn);
        mDetailOpenWithBtn = view.findViewById(R.id.detailOpenWithBtn);
        mDetailShareBtn = view.findViewById(R.id.detailShareBtn);
        mDetailDeleteBtn = view.findViewById(R.id.detailDeleteBtn);
        mDetailMoveBtn = view.findViewById(R.id.detailMoveBtn);

        mExportSheetOverlay = view.findViewById(R.id.exportSheetOverlay);
        mExportSheetTitleText = view.findViewById(R.id.exportSheetTitleText);
        mExportOptDngCard = view.findViewById(R.id.exportOptDngCard);
        mExportOptMlvCard = view.findViewById(R.id.exportOptMlvCard);
        mExportOptBothCard = view.findViewById(R.id.exportOptBothCard);
        mExportOptMp4Card = view.findViewById(R.id.exportOptMp4Card);
        mExportOptDngRadio = view.findViewById(R.id.exportOptDngRadio);
        mExportOptMlvRadio = view.findViewById(R.id.exportOptMlvRadio);
        mExportOptBothRadio = view.findViewById(R.id.exportOptBothRadio);
        mExportOptMp4Radio = view.findViewById(R.id.exportOptMp4Radio);
        mDetailBurnCropCheckbox = view.findViewById(R.id.detailBurnCropCheckbox);
        mExportSheetSpaceText = view.findViewById(R.id.exportSheetSpaceText);
        mExportSheetConfirmBtn = view.findViewById(R.id.exportSheetConfirmBtn);

        TextFitHelper.enforceNoMidWordCut(mDetailOpenWithBtn);
        TextFitHelper.enforceNoMidWordCut(mDetailShareBtn);
        TextFitHelper.enforceNoMidWordCut(mDetailBurnCropCheckbox);
        CheckBox vignetteCb = view.findViewById(R.id.correctVignette);
        CheckBox deleteCb = view.findViewById(R.id.deleteAfterExport);
        TextFitHelper.enforceNoMidWordCut(vignetteCb);
        TextFitHelper.enforceNoMidWordCut(deleteCb);
        TextFitHelper.fitWhenLaidOut(mDetailBurnCropCheckbox, "Burn crop", 11.5f, 11f, 2, "Burn");
        TextFitHelper.fitWhenLaidOut(vignetteCb, "Vignette", 11.5f, 11f, 2, "Vig");
        TextFitHelper.fitWhenLaidOut(deleteCb, "Delete src", 11.5f, 11f, 2, "Del src");
        applyResponsiveExportSheetLayout();

        mNumFramesToMerge = 0;
        final TextView mergeFramesText = view.findViewById(R.id.mergeFrames);
        ((SeekBar) view.findViewById(R.id.mergeFramesSeekBar)).setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                        mNumFramesToMerge = progress * 4;
                        mergeFramesText.setText(String.format(Locale.US, "%d", mNumFramesToMerge));
                    }
                    @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                    @Override public void onStopTrackingTouch(SeekBar seekBar) {}
                });

        ((CheckBox) view.findViewById(R.id.deleteAfterExport)).setOnCheckedChangeListener(
                (buttonView, isChecked) -> mDeleteAfterExport = isChecked);
        ((CheckBox) view.findViewById(R.id.correctVignette)).setOnCheckedChangeListener(
                (buttonView, isChecked) -> mCorrectVignette = isChecked);

        if (mFileList.getItemAnimator() instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) mFileList.getItemAnimator()).setSupportsChangeAnimations(false);
        }

        mFilterAllChip.setOnClickListener(v -> applyFilter("ALL"));
        mFilterRawChip.setOnClickListener(v -> applyFilter("RAW"));
        mFilterLogChip.setOnClickListener(v -> applyFilter("LOG"));
        mFilterNormalChip.setOnClickListener(v -> applyFilter("NORMAL"));
        mFilterPhotoChip.setOnClickListener(v -> applyFilter("PHOTO"));
        mSelectModeChip.setOnClickListener(v -> {
            if (mAdapter == null) return;
            mAdapter.setSelectionMode(!mAdapter.isSelectionMode());
        });
        mMultiSelectAllBtn.setOnClickListener(v -> {
            if (mAdapter != null) mAdapter.selectAllVisible();
        });
        mMultiSelectCancelBtn.setOnClickListener(v -> {
            if (mAdapter != null) mAdapter.setSelectionMode(false);
        });
        mMultiSelectDeleteBtn.setOnClickListener(v -> confirmAndDeleteSelected());

        view.findViewById(R.id.clipsBackBtn).setOnClickListener(e -> {
            if (getActivity() != null) getActivity().finish();
        });
        view.findViewById(R.id.setExportFolderBtn).setOnClickListener(e -> selectExportFolder());
        view.findViewById(R.id.queueAllBtn).setOnClickListener(e -> onQueueAll());
        view.findViewById(R.id.detailCloseBtn).setOnClickListener(e -> closeDetailOverlay());
        mDetailPlayPauseBtn.setOnClickListener(e -> toggleDetailPlayback());

        mDetailScrubSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || mDetailEntry == null || mAdapter == null) return;
                float totalMs = resolvePlaybackDurationMs(mDetailEntry);
                long targetMs = Math.round(totalMs * (progress / 100f));
                mDetailScrubCurText.setText(formatPlaybackTimeMs(targetMs));
                if (mDetailEntry.isLogVideo()) {
                    if (mDetailMediaPlayer != null) {
                        try {
                            mDetailMediaPlayer.seekTo((int) targetMs);
                        } catch (Exception ignored) {}
                    }
                    return;
                }
                List<Bitmap> frames = mAdapter.getPreviewFramesForName(mDetailEntry.getName());
                if (!frames.isEmpty()) {
                    int idx = Math.min(frames.size() - 1, Math.round((progress / 100f) * (frames.size() - 1)));
                    mDetailThumbnail.setImageBitmap(frames.get(idx));
                }
                mRawPlayOffsetMs = targetMs;
                mRawPlayStartWallMs = SystemClock.uptimeMillis();
                if (mDetailRawAudioPlayer != null) {
                    try {
                        mDetailRawAudioPlayer.seekTo((int) targetMs);
                    } catch (Exception ignored) {}
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        mDetailExportDngBtn.setOnClickListener(v -> {
            if (mDetailEntry == null) return;
            if (mAdapter != null && mAdapter.isQueued(mDetailEntry)) {
                doQueueItem(mDetailEntry);
            } else {
                openExportSheet(mDetailEntry);
            }
        });
        mDetailExportMlvBtn.setOnClickListener(v -> {
            if (mDetailEntry != null) {
                doQueueItemWithMode(mDetailEntry, VideoProcessWorker.WorkerMode.EXPORT_MLV);
            }
        });
        mDetailOpenWithBtn.setOnClickListener(v -> {
            if (mDetailEntry != null) openEntryWithExternalViewer(mDetailEntry, false);
        });
        mDetailOpenWithBtn.setOnLongClickListener(v -> {
            if (mDetailEntry != null) {
                openEntryWithExternalViewer(mDetailEntry, true);
                return true;
            }
            return false;
        });
        mDetailShareBtn.setOnClickListener(v -> {
            if (mDetailEntry != null) shareEntry(mDetailEntry);
        });
        mDetailDeleteBtn.setOnClickListener(v -> {
            if (mDetailEntry != null) confirmDeleteEntry(mDetailEntry);
        });
        mDetailMoveBtn.setOnClickListener(v -> {
            if (mDetailEntry != null) onMoveClicked(mDetailEntry);
        });

        mExportSheetOverlay.setOnClickListener(v -> closeExportSheet());
        mExportOptDngCard.setOnClickListener(v -> selectSheetExportMode(VideoProcessWorker.WorkerMode.EXPORT));
        mExportOptMlvCard.setOnClickListener(v -> selectSheetExportMode(VideoProcessWorker.WorkerMode.EXPORT_MLV));
        mExportOptBothCard.setOnClickListener(v -> selectSheetExportMode(VideoProcessWorker.WorkerMode.EXPORT_BOTH));
        mExportOptMp4Card.setOnClickListener(v -> selectSheetExportMode(VideoProcessWorker.WorkerMode.EXPORT_MP4));
        mDetailBurnCropCheckbox.setOnCheckedChangeListener((btn, checked) -> {
            if (mDetailBurnCrop != checked) {
                mDetailBurnCrop = checked;
                updateDetailCropUi();
            }
        });
        mExportSheetConfirmBtn.setOnClickListener(v -> {
            if (mDetailEntry == null) return;
            VideoEntry target = mDetailEntry;
            VideoProcessWorker.WorkerMode chosen = mChosenSheetMode;
            closeExportSheet();
            doQueueItemWithMode(target, chosen);
        });

        mDetailCropOverlay.setOnPanChangedListener((panX, panY) -> {
            mDetailCropPanX = panX;
            mDetailCropPanY = panY;
            updateDetailCropUi();
            return Unit.INSTANCE;
        });
        buildDetailCropPresetChips();

        if (getContext() != null) {
            WorkManager.getInstance(getContext())
                    .getWorkInfosForUniqueWorkLiveData(CameraActivity.WORKER_VIDEO_PROCESSOR)
                    .observe(getViewLifecycleOwner(), this::onProgressChanged);
            SharedPreferences sharedPrefs =
                    requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
            loadSettings(sharedPrefs);
        }
    }

    private void applyFilter(String category) {
        mActiveFilter = category;
        styleFilterChip(mFilterAllChip, "ALL".equals(category));
        styleFilterChip(mFilterRawChip, "RAW".equals(category));
        styleFilterChip(mFilterLogChip, "LOG".equals(category));
        styleFilterChip(mFilterNormalChip, "NORMAL".equals(category));
        styleFilterChip(mFilterPhotoChip, "PHOTO".equals(category));
        if (mAdapter != null) {
            mAdapter.setFilter(category);
            updateSummaryHeader();
        }
    }

    private void styleFilterChip(TextView chip, boolean selected) {
        chip.setBackgroundResource(selected ? R.drawable.bg_erebus_pill_solid_white : R.drawable.bg_erebus_pill);
        chip.setTextColor(selected ? Color.BLACK : ContextCompat.getColor(requireContext(), R.color.erebus_text_secondary));
    }

    private void updateSummaryHeader() {
        if (mAdapter == null) {
            mClipsSummaryText.setText("0 clips · 0 MB used");
            mNoFiles.setVisibility(View.VISIBLE);
            return;
        }
        int count = mAdapter.getItemCount();
        long totalBytes = mAdapter.getFilteredTotalBytes();
        String sizeStr = totalBytes >= (1024L * 1024L * 1024L)
                ? String.format(Locale.US, "%.1f GB", totalBytes / (1024.0 * 1024.0 * 1024.0))
                : String.format(Locale.US, "%.0f MB", totalBytes / (1024.0 * 1024.0));
        mClipsSummaryText.setText(String.format(Locale.US, "%d %s · %s used", count, count == 1 ? "clip" : "clips", sizeStr));
        mNoFiles.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
    }

    private void openExportSheet(VideoEntry entry) {
        if (entry == null || entry.isLogVideo() || entry.isRawPhoto()) return;
        mExportSheetTitleText.setText(String.format(Locale.US, "Export %s", entry.getName()));
        selectSheetExportMode(mChosenSheetMode);
        mExportSheetOverlay.setVisibility(View.VISIBLE);
    }

    private void closeExportSheet() {
        mExportSheetOverlay.setVisibility(View.GONE);
    }

    private void selectSheetExportMode(VideoProcessWorker.WorkerMode mode) {
        mChosenSheetMode = mode;
        boolean dng = mode == VideoProcessWorker.WorkerMode.EXPORT;
        boolean mlv = mode == VideoProcessWorker.WorkerMode.EXPORT_MLV;
        boolean both = mode == VideoProcessWorker.WorkerMode.EXPORT_BOTH;
        boolean mp4 = mode == VideoProcessWorker.WorkerMode.EXPORT_MP4;

        mExportOptDngCard.setBackgroundResource(dng ? R.drawable.bg_erebus_card_amber : R.drawable.bg_erebus_card);
        mExportOptMlvCard.setBackgroundResource(mlv ? R.drawable.bg_erebus_card_amber : R.drawable.bg_erebus_card);
        mExportOptBothCard.setBackgroundResource(both ? R.drawable.bg_erebus_card_amber : R.drawable.bg_erebus_card);
        mExportOptMp4Card.setBackgroundResource(mp4 ? R.drawable.bg_erebus_card_amber : R.drawable.bg_erebus_card);

        mExportOptDngRadio.setBackgroundResource(dng ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_lens_dashed);
        mExportOptMlvRadio.setBackgroundResource(mlv ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_lens_dashed);
        mExportOptBothRadio.setBackgroundResource(both ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_lens_dashed);
        mExportOptMp4Radio.setBackgroundResource(mp4 ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_lens_dashed);

        if (mDetailEntry != null && getContext() != null) {
            long srcBytes = ExportEstimator.INSTANCE.querySourceBytes(requireContext(), mDetailEntry.getVideoUris());
            long audBytes = mDetailEntry.getAudioUri() != null
                    ? ExportEstimator.INSTANCE.querySourceBytes(requireContext(), java.util.Collections.singletonList(mDetailEntry.getAudioUri()))
                    : 0L;
            long req = ExportEstimator.INSTANCE.estimateRequiredBytesForFormat(
                    srcBytes, audBytes, VideoProcessWorker.toExportFormat(mode), mode != VideoProcessWorker.WorkerMode.EXPORT_MLV
            );
            Uri dstUri = getExportUri();
            long avail = dstUri != null ? ExportEstimator.INSTANCE.queryUriFreeBytes(requireContext(), dstUri) : -1L;
            String reqStr = formatBytesCompact(req);
            if (avail > 0L) {
                String availStr = formatBytesCompact(avail);
                mExportSheetSpaceText.setText(String.format(Locale.US, "Needs %s · %s free", reqStr, availStr));
                mExportSheetSpaceText.setTextColor(ContextCompat.getColor(
                        requireContext(),
                        avail >= req ? R.color.erebus_warning_orange : R.color.erebus_red
                ));
            } else {
                mExportSheetSpaceText.setText(String.format(Locale.US, "Needs %s · Select export folder when prompted", reqStr));
                mExportSheetSpaceText.setTextColor(ContextCompat.getColor(requireContext(), R.color.erebus_warning_orange));
            }
        }
    }

    private static String formatBytesCompact(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.0f MB", Math.max(1.0, bytes / (1024.0 * 1024.0)));
    }

    private void onQueueAll() {
        if (mAdapter == null || mAdapter.getItems().isEmpty()) return;
        promptExportFormat(mode -> {
            SharedPreferences sharedPrefs =
                    requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
            String dstUriString = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, null);
            if (dstUriString == null) {
                mQueueAllPending = true;
                mWorkerMode = mode;
                selectExportFolder();
                return;
            }
            for (VideoEntry item : mAdapter.getItems()) {
                if (!item.isLogVideo() && !item.isRawPhoto()) {
                    doQueueItemWithMode(item, mode);
                }
            }
        });
    }

    private void promptExportFormat(java.util.function.Consumer<VideoProcessWorker.WorkerMode> onChosen) {
        final String[] options = new String[] {
                getString(R.string.export_choice_dng),
                getString(R.string.export_choice_mlv),
                getString(R.string.export_choice_both)
        };
        final VideoProcessWorker.WorkerMode[] modes = new VideoProcessWorker.WorkerMode[] {
                VideoProcessWorker.WorkerMode.EXPORT,
                VideoProcessWorker.WorkerMode.EXPORT_MLV,
                VideoProcessWorker.WorkerMode.EXPORT_BOTH
        };
        new AlertDialog.Builder(requireActivity(), R.style.BasicDialog)
                .setTitle(R.string.export_choice_title)
                .setItems(options, (dialog, which) -> onChosen.accept(modes[which]))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void selectExportFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        try {
            mSelectDocumentLauncher.launch(intent);
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(requireContext(), "No folder picker available on this device", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void updateQueuedWork() {
        ListenableFuture<List<WorkInfo>> queuedWorkPromise = WorkManager.getInstance(requireContext())
                .getWorkInfosForUniqueWork(CameraActivity.WORKER_VIDEO_PROCESSOR);
        try {
            List<WorkInfo> queuedWork = queuedWorkPromise.get(500, TimeUnit.MILLISECONDS);
            if (queuedWork != null) onProgressChanged(queuedWork);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void refresh() {
        mLoading.setVisibility(View.VISIBLE);
        mFileList.setAdapter(null);
        mAdapter = null;

        CompletableFuture
                .supplyAsync(this::getVideos)
                .thenAccept(videoFiles -> {
                    Activity act = getActivity();
                    if (act == null || act.isDestroyed()) return;
                    act.runOnUiThread(() -> {
                        if (!isAdded()) return;
                        mLoading.setVisibility(View.GONE);
                        mAdapter = new RawVideoAdapter(requireContext(), videoFiles, this);
                        mFileList.setLayoutManager(new GridLayoutManager(requireContext(), gridSpanCount()));
                        mFileList.setAdapter(mAdapter);
                        applyFilter(mActiveFilter);
                    });
                });
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh();
        updateQueuedWork();
    }

    @Override
    public void onPause() {
        super.onPause();
        stopDetailPlayback();
        SharedPreferences sharedPrefs =
                requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
        saveSettings(sharedPrefs);
    }

    @Override
    public void onDestroyView() {
        stopDetailPlayback();
        closeRawPlaybackSessionAsync();
        mRawDecodeExecutor.shutdownNow();
        super.onDestroyView();
    }

    @Override
    public void onClipClicked(VideoEntry entry, Bitmap thumbnail) {
        stopDetailPlayback();
        closeRawPlaybackSessionAsync();
        mRawPlayOffsetMs = 0f;
        mDetailEntry = entry;
        loadInitialCropForDetailEntry(entry);
        mExportSheetOverlay.setVisibility(View.GONE);
        mDetailOverlay.setVisibility(View.VISIBLE);
        boolean queued = mAdapter != null && mAdapter.isQueued(entry);
        int progress = mAdapter != null ? mAdapter.getProgress(entry) : -1;
        bindDetailOverlay(entry, thumbnail, queued, progress);
        if (entry.isRawPhoto()) {
            mDetailThumbnail.setZoomable(true);
            loadFullResPhotoDetailAsync(entry);
        } else {
            mDetailThumbnail.setZoomable(false);
            if (!entry.isLogVideo()) {
                openRawPlaybackSessionAsync(entry);
            }
        }
    }

    @Override
    public void onClipLongPressed(VideoEntry entry) {
        updateMultiSelectUi(mAdapter != null ? mAdapter.getSelectedCount() : 0);
    }

    @Override
    public void onSelectionChanged(int selectedCount) {
        updateMultiSelectUi(selectedCount);
    }

    private void updateMultiSelectUi(int selectedCount) {
        boolean active = mAdapter != null && mAdapter.isSelectionMode();
        mMultiSelectBar.setVisibility(active ? View.VISIBLE : View.GONE);
        mMultiSelectCountText.setText(selectedCount + " selected");
        mMultiSelectDeleteBtn.setText("Delete (" + selectedCount + ")");
        mMultiSelectDeleteBtn.setAlpha(selectedCount > 0 ? 1.0f : 0.4f);
        mMultiSelectDeleteBtn.setEnabled(selectedCount > 0);
        mSelectModeChip.setBackgroundResource(active ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_pill);
        mSelectModeChip.setTextColor(active ? android.graphics.Color.BLACK :
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.erebus_amber));
    }

    private void confirmAndDeleteSelected() {
        if (mAdapter == null) return;
        List<VideoEntry> selected = mAdapter.getSelectedEntries();
        if (selected.isEmpty()) return;
        new AlertDialog.Builder(requireContext())
                .setTitle("Delete " + selected.size() + " items?")
                .setMessage("This permanently removes the selected clips and photos.")
                .setPositiveButton("Delete", (d, w) -> {
                    for (VideoEntry entry : selected) {
                        if (deleteEntry(entry) && mAdapter != null) {
                            mAdapter.remove(entry.getName());
                        }
                    }
                    if (mAdapter != null) {
                        mAdapter.setSelectionMode(false);
                    }
                    updateSummaryHeader();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void buildDetailCropPresetChips() {
        mDetailCropPresetsRow.removeAllViews();
        for (final CropPreset preset : CropPreset.values()) {
            TextView chip = new TextView(requireContext());
            chip.setText(preset.getLabel().replace(":1", ""));
            chip.setTextSize(12f);
            chip.setGravity(Gravity.CENTER);
            TextFitHelper.enforceNoMidWordCut(chip);
            chip.setPadding(24, 10, 24, 10);
            chip.setTag(preset);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            lp.setMarginEnd(10);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                mDetailCropPreset = preset;
                mDetailCropPanX = 0f;
                mDetailCropPanY = 0f;
                updateDetailCropUi();
            });
            mDetailCropPresetsRow.addView(chip);
        }
    }

    private void loadInitialCropForDetailEntry(VideoEntry entry) {
        mDetailCropPreset = CropPreset.FULL;
        mDetailCropPanX = 0f;
        mDetailCropPanY = 0f;
        mDetailBurnCrop = false;
        Uri sidecarUri = entry.getSidecarJsonUri();
        if (sidecarUri == null) return;
        try (InputStream is = requireContext().getContentResolver().openInputStream(sidecarUri)) {
            if (is == null) return;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[2048];
            int n;
            while ((n = is.read(tmp)) > 0) buf.write(tmp, 0, n);
            JSONObject obj = new JSONObject(buf.toString(StandardCharsets.UTF_8.name()));
            String presetLbl = obj.optString("cropPreset", "");
            for (CropPreset p : CropPreset.values()) {
                if (p.getLabel().equalsIgnoreCase(presetLbl) || p.name().equalsIgnoreCase(presetLbl)) {
                    mDetailCropPreset = p;
                    break;
                }
            }
            mDetailBurnCrop = obj.optBoolean("burnCropIntoExport", false);
        } catch (Exception ignored) {
        }
    }

    private int clipEffectiveRotationDeg(VideoEntry entry) {
        if (entry == null || entry.getMetadata() == null) return 0;
        NativeCameraBuffer.ScreenOrientation orient =
                NativeCameraBuffer.ScreenOrientation.FromInt(entry.getMetadata().screenOrientation);
        if (orient == NativeCameraBuffer.ScreenOrientation.PORTRAIT ||
                orient == NativeCameraBuffer.ScreenOrientation.REVERSE_PORTRAIT) {
            return 90;
        }
        return 0;
    }

    private CropRectPx computeActiveDetailCropRect(VideoEntry entry) {
        int rawW = (entry != null && entry.getMetadata() != null && entry.getMetadata().width > 0)
                ? entry.getMetadata().width : 1280;
        int rawH = (entry != null && entry.getMetadata() != null && entry.getMetadata().height > 0)
                ? entry.getMetadata().height : 720;
        return CropGeometry.INSTANCE.computeSensorCropRect(
                rawW, rawH, mDetailCropPreset, clipEffectiveRotationDeg(entry), mDetailCropPanX, mDetailCropPanY
        );
    }

    private void updateDetailCropUi() {
        if (mDetailEntry == null || mDetailEntry.isLogVideo() || mDetailEntry.isRawPhoto()) {
            mDetailCropOverlay.setVisibility(View.GONE);
            mDetailCropControlsPanel.setVisibility(View.GONE);
            return;
        }
        mDetailCropOverlay.setVisibility(View.VISIBLE);
        mDetailCropControlsPanel.setVisibility(View.VISIBLE);
        mDetailBurnCropCheckbox.setChecked(mDetailBurnCrop);
        mDetailBurnCropCheckbox.setEnabled(mDetailCropPreset != CropPreset.FULL);

        int rawW = (mDetailEntry.getMetadata() != null && mDetailEntry.getMetadata().width > 0)
                ? mDetailEntry.getMetadata().width : 1280;
        int rawH = (mDetailEntry.getMetadata() != null && mDetailEntry.getMetadata().height > 0)
                ? mDetailEntry.getMetadata().height : 720;
        int rotDeg = clipEffectiveRotationDeg(mDetailEntry);
        int dispW = (rotDeg == 90 || rotDeg == 270) ? rawH : rawW;
        int dispH = (rotDeg == 90 || rotDeg == 270) ? rawW : rawH;
        mDetailCropOverlay.setCropState(mDetailCropPreset, dispW, dispH, mDetailCropPanX, mDetailCropPanY);

        CropRectPx cropPx = computeActiveDetailCropRect(mDetailEntry);
        if (mDetailCropPreset == CropPreset.FULL) {
            mDetailCropSummaryText.setText(String.format(Locale.US, "Crop: Full sensor (%d × %d)", rawW, rawH));
        } else {
            mDetailCropSummaryText.setText(String.format(
                    Locale.US,
                    "Crop %s: %d × %d @ (%d,%d) — drag preview",
                    mDetailCropPreset.getLabel(),
                    cropPx.getWidth(), cropPx.getHeight(), cropPx.getLeft(), cropPx.getTop()
            ));
        }

        for (int i = 0; i < mDetailCropPresetsRow.getChildCount(); i++) {
            View child = mDetailCropPresetsRow.getChildAt(i);
            if (child instanceof TextView && child.getTag() instanceof CropPreset) {
                TextView tv = (TextView) child;
                boolean selected = child.getTag() == mDetailCropPreset;
                tv.setBackgroundResource(selected ? R.drawable.bg_erebus_pill_solid_amber : R.drawable.bg_erebus_pill);
                tv.setTextColor(selected ? Color.BLACK : ContextCompat.getColor(requireContext(), R.color.erebus_text_primary));
            }
        }
    }

    @Override
    public void onMetadataOrPreviewUpdated(VideoEntry entry, Bitmap thumbnail, boolean isQueued, int progress) {
        updateSummaryHeader();
        if (mDetailOverlay.getVisibility() == View.VISIBLE && mDetailEntry != null
                && mDetailEntry.getName().equals(entry.getName())) {
            mDetailEntry = entry;
            bindDetailOverlay(entry, thumbnail, isQueued, progress);
        }
    }

    private void closeDetailOverlay() {
        stopDetailPlayback();
        mExportSheetOverlay.setVisibility(View.GONE);
        mDetailEntry = null;
        mDetailOverlay.setVisibility(View.GONE);
    }

    private final Runnable mPlaybackTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mIsPlayingDetail || mDetailEntry == null || !isAdded()) return;
            float totalMs = resolvePlaybackDurationMs(mDetailEntry);
            if (mDetailEntry.isLogVideo() && mDetailMediaPlayer != null) {
                try {
                    int dur = mDetailMediaPlayer.getDuration();
                    if (dur > 0) totalMs = dur;
                    int pos = Math.max(0, mDetailMediaPlayer.getCurrentPosition());
                    int pct = totalMs > 0f ? Math.min(100, Math.round((pos * 100f) / totalMs)) : 0;
                    mDetailScrubSeekBar.setProgress(pct);
                    mDetailScrubCurText.setText(formatPlaybackTimeMs(pos));
                } catch (Exception ignored) {}
                mPlaybackHandler.postDelayed(this, 50L);
                return;
            }

            // RAW VIDEO frame-stepper + synced WAV audio
            float posMs;
            if (mDetailRawAudioPlayer != null) {
                try {
                    posMs = mDetailRawAudioPlayer.getCurrentPosition();
                } catch (Exception ignored) {
                    posMs = mRawPlayOffsetMs + (SystemClock.uptimeMillis() - mRawPlayStartWallMs);
                }
            } else {
                posMs = mRawPlayOffsetMs + (SystemClock.uptimeMillis() - mRawPlayStartWallMs);
            }

            if (posMs >= totalMs) {
                mRawPlayOffsetMs = 0f;
                stopDetailPlayback();
                mDetailScrubSeekBar.setProgress(0);
                mDetailScrubCurText.setText("00:00:00");
                return;
            }

            if (mRawPlaybackSessionHandle != 0L && mRawPlaybackFrameCount > 0) {
                float frac = Math.max(0f, Math.min(1f, posMs / Math.max(1f, totalMs)));
                int idx = Math.min(mRawPlaybackFrameCount - 1, Math.round(frac * (mRawPlaybackFrameCount - 1)));
                requestDecodeRawSessionFrame(idx);
            } else if (mAdapter != null) {
                List<Bitmap> frames = mAdapter.getPreviewFramesForName(mDetailEntry.getName());
                if (!frames.isEmpty()) {
                    float frac = Math.max(0f, Math.min(1f, posMs / Math.max(1f, totalMs)));
                    int idx = Math.min(frames.size() - 1, Math.round(frac * (frames.size() - 1)));
                    mDetailThumbnail.setImageBitmap(frames.get(idx));
                }
            }
            int pct = totalMs > 0f ? Math.min(100, Math.round((posMs * 100f) / totalMs)) : 0;
            mDetailScrubSeekBar.setProgress(pct);
            mDetailScrubCurText.setText(formatPlaybackTimeMs(Math.round(posMs)));
            mPlaybackHandler.postDelayed(this, 45L);
        }
    };

    private float resolvePlaybackDurationMs(VideoEntry entry) {
        if (entry == null) return 1000f;
        if (entry.getDurationMs() > 0f) return entry.getDurationMs();
        if (mAdapter != null) {
            int n = mAdapter.getPreviewFramesForName(entry.getName()).size();
            if (n > 1) return n * 250f;
        }
        return 1000f;
    }

    private static String formatPlaybackTimeMs(long ms) {
        long totalSecs = Math.max(0L, ms / 1000L);
        long mins = totalSecs / 60L;
        long secs = totalSecs % 60L;
        return String.format(Locale.US, "00:%02d:%02d", mins, secs);
    }

    private void toggleDetailPlayback() {
        if (mDetailEntry == null || mDetailEntry.isRawPhoto()) return;
        if (mIsPlayingDetail) {
            pauseDetailPlayback();
        } else {
            startDetailPlayback();
        }
    }

    private void startDetailPlayback() {
        if (mDetailEntry == null || !isAdded()) return;
        if (mDetailEntry.isLogVideo()) {
            startLogVideoPlayback(mDetailEntry);
        } else {
            startRawVideoPlayback(mDetailEntry);
        }
    }

    private void pauseDetailPlayback() {
        mIsPlayingDetail = false;
        mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
        if (mDetailPlayPauseBtn != null) {
            mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_play);
        }
        if (mDetailMediaPlayer != null) {
            try {
                if (mDetailMediaPlayer.isPlaying()) {
                    mRawPlayOffsetMs = mDetailMediaPlayer.getCurrentPosition();
                    mDetailMediaPlayer.pause();
                }
            } catch (Exception ignored) {}
        }
        if (mDetailRawAudioPlayer != null) {
            try {
                if (mDetailRawAudioPlayer.isPlaying()) {
                    mRawPlayOffsetMs = mDetailRawAudioPlayer.getCurrentPosition();
                    mDetailRawAudioPlayer.pause();
                }
            } catch (Exception ignored) {}
        } else {
            mRawPlayOffsetMs = Math.max(0f, mRawPlayOffsetMs + (SystemClock.uptimeMillis() - mRawPlayStartWallMs));
        }
    }

    private void stopDetailPlayback() {
        mIsPlayingDetail = false;
        mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
        if (mDetailPlayPauseBtn != null) {
            mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_play);
        }
        if (mDetailMediaPlayer != null) {
            try { mDetailMediaPlayer.stop(); } catch (Exception ignored) {}
            try { mDetailMediaPlayer.release(); } catch (Exception ignored) {}
            mDetailMediaPlayer = null;
        }
        if (mDetailVideoSurface != null) {
            try { mDetailVideoSurface.release(); } catch (Exception ignored) {}
            mDetailVideoSurface = null;
        }
        if (mDetailRawAudioPlayer != null) {
            try { mDetailRawAudioPlayer.stop(); } catch (Exception ignored) {}
            try { mDetailRawAudioPlayer.release(); } catch (Exception ignored) {}
            mDetailRawAudioPlayer = null;
        }
        if (mDetailVideoTexture != null) {
            mDetailVideoTexture.setTransform(null);
            mDetailVideoTexture.setVisibility(View.GONE);
        }
        if (mDetailThumbnail != null) {
            mDetailThumbnail.setVisibility(View.VISIBLE);
        }
    }

    private void startLogVideoPlayback(VideoEntry entry) {
        Uri videoUri = entry.getVideoUris().isEmpty() ? null : entry.getVideoUris().iterator().next();
        if (videoUri == null) return;

        if (mDetailMediaPlayer != null) {
            try {
                mDetailVideoTexture.setVisibility(View.VISIBLE);
                mDetailThumbnail.setVisibility(View.GONE);
                mDetailMediaPlayer.start();
                mIsPlayingDetail = true;
                mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_pause);
                mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
                mPlaybackHandler.post(mPlaybackTickRunnable);
                return;
            } catch (Exception ignored) {
                stopDetailPlayback();
            }
        }

        mDetailVideoTexture.setVisibility(View.VISIBLE);
        if (mDetailVideoTexture.isAvailable() && mDetailVideoTexture.getSurfaceTexture() != null) {
            openLogMediaPlayerOnSurface(videoUri, mDetailVideoTexture.getSurfaceTexture());
        } else {
            mDetailVideoTexture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
                    if (mDetailEntry == entry && mDetailMediaPlayer == null) {
                        openLogMediaPlayerOnSurface(videoUri, surface);
                    }
                }
                @Override public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture s, int w, int h) {
                    if (mDetailMediaPlayer != null) {
                        applyTextureAspectMatrix(mDetailMediaPlayer.getVideoWidth(), mDetailMediaPlayer.getVideoHeight());
                    }
                }
                @Override public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture s) {
                    stopDetailPlayback();
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(@NonNull SurfaceTexture s) {}
            });
        }
    }

    private void openLogMediaPlayerOnSurface(Uri videoUri, SurfaceTexture st) {
        if (!isAdded()) return;
        try {
            if (mDetailVideoSurface != null) {
                mDetailVideoSurface.release();
            }
            mDetailVideoSurface = new Surface(st);
            MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(requireContext(), videoUri);
            mp.setSurface(mDetailVideoSurface);
            mp.setOnVideoSizeChangedListener((player, w, h) -> applyTextureAspectMatrix(w, h));
            mp.setOnPreparedListener(player -> {
                if (!isAdded() || mDetailVideoTexture.getVisibility() != View.VISIBLE) {
                    try { player.release(); } catch (Exception ignored) {}
                    return;
                }
                applyTextureAspectMatrix(player.getVideoWidth(), player.getVideoHeight());
                int dur = player.getDuration();
                if (dur > 0) {
                    mDetailScrubDurText.setText(formatPlaybackTimeMs(dur));
                }
                if (mRawPlayOffsetMs > 0f && dur > 0) {
                    player.seekTo(Math.min(dur - 1, Math.round(mRawPlayOffsetMs)));
                }
                mDetailThumbnail.setVisibility(View.GONE);
                player.start();
                mIsPlayingDetail = true;
                mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_pause);
                mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
                mPlaybackHandler.post(mPlaybackTickRunnable);
            });
            mp.setOnCompletionListener(player -> {
                mRawPlayOffsetMs = 0f;
                mIsPlayingDetail = false;
                mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
                if (mDetailPlayPauseBtn != null) {
                    mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_play);
                }
                mDetailScrubSeekBar.setProgress(0);
                mDetailScrubCurText.setText("00:00:00");
                try { player.seekTo(0); } catch (Exception ignored) {}
            });
            mp.setOnErrorListener((player, what, extra) -> {
                stopDetailPlayback();
                if (isAdded()) {
                    Toast.makeText(requireContext(), "Unable to play video clip", Toast.LENGTH_SHORT).show();
                }
                return true;
            });
            mDetailMediaPlayer = mp;
            mp.prepareAsync();
        } catch (Exception e) {
            stopDetailPlayback();
            if (isAdded()) {
                Toast.makeText(requireContext(), "Playback error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void applyTextureAspectMatrix(int videoW, int videoH) {
        if (mDetailVideoTexture == null || videoW <= 0 || videoH <= 0) return;
        int viewW = mDetailVideoTexture.getWidth();
        int viewH = mDetailVideoTexture.getHeight();
        if (viewW <= 0 || viewH <= 0) return;
        float videoAspect = (float) videoW / (float) videoH;
        float viewAspect = (float) viewW / (float) viewH;
        float sx = 1f;
        float sy = 1f;
        if (videoAspect > viewAspect) {
            sy = viewAspect / videoAspect;
        } else {
            sx = videoAspect / viewAspect;
        }
        Matrix m = new Matrix();
        m.setScale(sx, sy, viewW / 2f, viewH / 2f);
        mDetailVideoTexture.setTransform(m);
    }

    private void startRawVideoPlayback(VideoEntry entry) {
        List<Bitmap> frames = mAdapter != null ? mAdapter.getPreviewFramesForName(entry.getName()) : java.util.Collections.emptyList();
        Uri audioUri = entry.getAudioUri();
        if (mRawPlaybackSessionHandle == 0L && frames.isEmpty() && audioUri == null) {
            Toast.makeText(requireContext(), "Opening RAW clip...", Toast.LENGTH_SHORT).show();
            return;
        }

        if (audioUri != null) {
            if (mDetailRawAudioPlayer != null) {
                try {
                    mDetailRawAudioPlayer.start();
                } catch (Exception ignored) {
                    try { mDetailRawAudioPlayer.release(); } catch (Exception ignored2) {}
                    mDetailRawAudioPlayer = null;
                }
            }
            if (mDetailRawAudioPlayer == null) {
                try {
                    MediaPlayer ap = new MediaPlayer();
                    ap.setDataSource(requireContext(), audioUri);
                    ap.prepare();
                    if (mRawPlayOffsetMs > 0f && mRawPlayOffsetMs < ap.getDuration()) {
                        ap.seekTo(Math.round(mRawPlayOffsetMs));
                    }
                    ap.start();
                    mDetailRawAudioPlayer = ap;
                } catch (Exception ignored) {
                    mDetailRawAudioPlayer = null;
                }
            }
        }

        mRawPlayStartWallMs = SystemClock.uptimeMillis();
        mIsPlayingDetail = true;
        mDetailPlayPauseBtn.setImageResource(R.drawable.ic_erebus_pause);
        mPlaybackHandler.removeCallbacks(mPlaybackTickRunnable);
        mPlaybackHandler.post(mPlaybackTickRunnable);
    }

    private void addDetailMetaPill(String text, boolean highlight) {
        TextView tv = new TextView(requireContext());
        tv.setText(text);
        tv.setTextSize(12f);
        tv.setFontFeatureSettings("tnum");
        TextFitHelper.enforceNoMidWordCut(tv);
        tv.setPadding(24, 10, 24, 10);
        tv.setBackgroundResource(R.drawable.bg_erebus_pill);
        tv.setTextColor(ContextCompat.getColor(
                requireContext(),
                highlight ? R.color.erebus_warning_orange : R.color.erebus_text_primary
        ));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.setMarginEnd(12);
        mDetailMetaPillsRow.addView(tv, lp);
    }

    private void bindDetailOverlay(VideoEntry entry, Bitmap thumb, boolean isQueued, int progress) {
        mDetailClipName.setText(entry.getName());
        if (!mIsPlayingDetail) {
            if (thumb != null) {
                mDetailThumbnail.setImageBitmap(thumb);
            } else if (mAdapter != null) {
                mDetailThumbnail.setImageBitmap(mAdapter.getThumbnailForName(entry.getName()));
            } else {
                mDetailThumbnail.setImageBitmap(null);
            }

            // Scrubber row
            if (entry.isRawPhoto()) {
                mDetailScrubRow.setVisibility(View.GONE);
            } else {
                mDetailScrubRow.setVisibility(View.VISIBLE);
                if (mDetailMediaPlayer == null && mDetailRawAudioPlayer == null) {
                    mDetailScrubSeekBar.setProgress(0);
                    mDetailScrubCurText.setText("00:00:00");
                }
                String dur = entry.getDurationLabel();
                mDetailScrubDurText.setText("00:" + (dur.isEmpty() ? "00:00" : dur));
            }
        }

        // Pill tags matching Screen 2 of 09.41.57
        mDetailMetaPillsRow.removeAllViews();
        addDetailMetaPill(entry.getFormatLabel(), false);
        addDetailMetaPill(entry.getResolutionLabel(), false);
        addDetailMetaPill(entry.getFpsLabel(), false);
        if (!entry.isRawPhoto() && !entry.isLogVideo()) {
            addDetailMetaPill(mDetailCropPreset == CropPreset.FULL ? "Full" : mDetailCropPreset.getLabel().replace(":1", ""), false);
        }
        addDetailMetaPill(entry.getSizeLabel(), false);
        if (entry.getGcsvUri() != null) {
            addDetailMetaPill("Gyro", true);
        }

        mDetailMetaSecondary.setText(entry.getCaptureDetailsSummary());

        if (entry.isLogVideo() || entry.isRawPhoto()) {
            mDetailExportDngBtn.setVisibility(View.GONE);
            mDetailExportMlvBtn.setVisibility(View.GONE);
            mDetailOpenWithBtn.setVisibility(View.VISIBLE);
            String prefLabel = getPreferredViewerLabel(entry.isRawPhoto());
            mDetailOpenWithBtn.setText(prefLabel != null && !prefLabel.isEmpty()
                    ? ("Open in " + prefLabel + " (hold to change)")
                    : "Open With...");
        } else {
            mDetailExportDngBtn.setVisibility(View.VISIBLE);
            mDetailExportMlvBtn.setVisibility(View.GONE);
            mDetailOpenWithBtn.setVisibility(View.GONE);
            mDetailExportDngBtn.setText(isQueued ? getString(R.string.cancel) : "Export");
        }
        mDetailDeleteBtn.setEnabled(!isQueued);
        mDetailMoveBtn.setVisibility(entry.isInternal() && !entry.isRawPhoto() && !isQueued ? View.VISIBLE : View.GONE);

        if (progress >= 0) {
            mDetailProgressBar.setVisibility(View.VISIBLE);
            mDetailProgressBar.setProgress(progress);
            mDetailStatusText.setVisibility(View.VISIBLE);
            String label = mActiveExportMode == VideoProcessWorker.WorkerMode.EXPORT_MLV
                    ? "Exporting MLV... %d%%"
                    : (mActiveExportMode == VideoProcessWorker.WorkerMode.EXPORT_BOTH
                        ? "Exporting DNG + MLV... %d%%"
                        : "Exporting CinemaDNG... %d%%");
            mDetailStatusText.setText(String.format(Locale.US, label, progress));
        } else if (entry.isAlreadyExported()) {
            mDetailProgressBar.setVisibility(View.GONE);
            mDetailStatusText.setVisibility(View.VISIBLE);
            mDetailStatusText.setText(R.string.this_video_has_been_exported);
        } else {
            mDetailProgressBar.setVisibility(View.GONE);
            mDetailStatusText.setVisibility(View.GONE);
        }
        updateDetailCropUi();
    }

    private Uri toShareableUri(Uri rawUri) {
        if (rawUri == null) return null;
        if ("file".equalsIgnoreCase(rawUri.getScheme()) && rawUri.getPath() != null) {
            try {
                return FileProvider.getUriForFile(
                        requireContext(),
                        BuildConfig.APPLICATION_ID + ".provider",
                        new File(rawUri.getPath())
                );
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return rawUri;
    }

    private String viewerPrefsKeyPkg(boolean isPhoto) {
        return isPhoto ? "erebus_default_photo_viewer_pkg" : "erebus_default_video_viewer_pkg";
    }

    private String viewerPrefsKeyLabel(boolean isPhoto) {
        return isPhoto ? "erebus_default_photo_viewer_label" : "erebus_default_video_viewer_label";
    }

    private String getPreferredViewerPkg(boolean isPhoto) {
        if (getContext() == null) return null;
        return requireContext().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE)
                .getString(viewerPrefsKeyPkg(isPhoto), null);
    }

    private String getPreferredViewerLabel(boolean isPhoto) {
        if (getContext() == null) return null;
        return requireContext().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE)
                .getString(viewerPrefsKeyLabel(isPhoto), null);
    }

    private void savePreferredViewer(boolean isPhoto, String pkg, String label) {
        if (getContext() == null) return;
        SharedPreferences.Editor ed = requireContext()
                .getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE)
                .edit();
        if (pkg == null || pkg.isEmpty()) {
            ed.remove(viewerPrefsKeyPkg(isPhoto)).remove(viewerPrefsKeyLabel(isPhoto));
        } else {
            ed.putString(viewerPrefsKeyPkg(isPhoto), pkg).putString(viewerPrefsKeyLabel(isPhoto), label);
        }
        ed.apply();
    }

    private void openEntryWithExternalViewer(VideoEntry entry, boolean forceChooser) {
        if (getContext() == null || entry == null) return;
        Uri rawTarget = null;
        if (entry.isRawPhoto()) {
            // Prefer companion JPEG if present so gallery viewers show full preview fast; fallback to primary DNG/JPEG URI
            if (entry.getCompanionPreviewUri() != null) {
                rawTarget = entry.getCompanionPreviewUri();
            } else if (!entry.getVideoUris().isEmpty()) {
                rawTarget = entry.getVideoUris().iterator().next();
            }
        } else if (!entry.getVideoUris().isEmpty()) {
            rawTarget = entry.getVideoUris().iterator().next();
        }
        Uri viewUri = toShareableUri(rawTarget);
        if (viewUri == null) {
            Toast.makeText(requireContext(), "No viewable media file found", Toast.LENGTH_SHORT).show();
            return;
        }
        String mime;
        if (entry.isRawPhoto()) {
            boolean isJpeg = entry.getCompanionPreviewUri() != null || "JPEG".equalsIgnoreCase(entry.getFpsLabel());
            mime = isJpeg ? "image/jpeg" : "image/x-adobe-dng";
        } else {
            mime = "video/*";
        }

        Intent baseIntent = new Intent(Intent.ACTION_VIEW);
        baseIntent.setDataAndType(viewUri, mime);
        baseIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

        final boolean isPhoto = entry.isRawPhoto();
        String savedPkg = forceChooser ? null : getPreferredViewerPkg(isPhoto);
        if (savedPkg != null && !savedPkg.isEmpty()) {
            Intent direct = new Intent(baseIntent);
            direct.setPackage(savedPkg);
            try {
                startActivity(direct);
                return;
            } catch (Exception ignored) {
                savePreferredViewer(isPhoto, null, null);
            }
        }

        android.content.pm.PackageManager pm = requireContext().getPackageManager();
        java.util.List<android.content.pm.ResolveInfo> handlers = pm.queryIntentActivities(baseIntent, 0);
        if ((handlers == null || handlers.isEmpty()) && "image/x-adobe-dng".equals(mime)) {
            baseIntent.setDataAndType(viewUri, "image/*");
            handlers = pm.queryIntentActivities(baseIntent, 0);
        }
        if (handlers == null || handlers.isEmpty()) {
            try {
                startActivity(Intent.createChooser(baseIntent, "Open With..."));
            } catch (Exception e) {
                Toast.makeText(requireContext(), "No compatible viewer app found", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        final java.util.List<android.content.pm.ResolveInfo> deduped = new java.util.ArrayList<>();
        final java.util.Set<String> seenPkgs = new java.util.HashSet<>();
        for (android.content.pm.ResolveInfo ri : handlers) {
            if (ri.activityInfo != null && ri.activityInfo.packageName != null && !seenPkgs.contains(ri.activityInfo.packageName)) {
                seenPkgs.add(ri.activityInfo.packageName);
                deduped.add(ri);
            }
        }

        final CharSequence[] titles = new CharSequence[deduped.size()];
        for (int i = 0; i < deduped.size(); i++) {
            titles[i] = deduped.get(i).loadLabel(pm);
        }

        LinearLayout header = new LinearLayout(requireContext());
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(48, 36, 48, 8);
        TextView titleTv = new TextView(requireContext());
        titleTv.setText("Open With");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(titleTv.getTypeface(), android.graphics.Typeface.BOLD);
        titleTv.setTextColor(ContextCompat.getColor(requireContext(), R.color.erebus_text_primary));
        header.addView(titleTv);
        CheckBox alwaysCb = new CheckBox(requireContext());
        alwaysCb.setText("Set as default for full preview");
        alwaysCb.setChecked(true);
        alwaysCb.setTextColor(ContextCompat.getColor(requireContext(), R.color.erebus_amber));
        header.addView(alwaysCb);

        new AlertDialog.Builder(requireActivity(), R.style.BasicDialog)
                .setCustomTitle(header)
                .setItems(titles, (dialog, which) -> {
                    android.content.pm.ResolveInfo chosen = deduped.get(which);
                    String pkg = chosen.activityInfo.packageName;
                    String label = chosen.loadLabel(pm).toString();
                    if (alwaysCb.isChecked()) {
                        savePreferredViewer(isPhoto, pkg, label);
                        if (mDetailEntry != null) {
                            mDetailOpenWithBtn.setText("Open in " + label + " (hold to change)");
                        }
                    } else if (forceChooser) {
                        savePreferredViewer(isPhoto, null, null);
                        if (mDetailEntry != null) {
                            mDetailOpenWithBtn.setText("Open With...");
                        }
                    }
                    Intent launch = new Intent(baseIntent);
                    launch.setPackage(pkg);
                    try {
                        startActivity(launch);
                    } catch (Exception ex) {
                        Toast.makeText(requireContext(), "Unable to open in " + label, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void shareEntry(VideoEntry entry) {
        ArrayList<Uri> shareUris = new ArrayList<>();
        for (Uri u : entry.getVideoUris()) {
            Uri s = toShareableUri(u);
            if (s != null) shareUris.add(s);
        }
        Uri comp = toShareableUri(entry.getCompanionPreviewUri());
        if (comp != null) shareUris.add(comp);
        Uri aud = toShareableUri(entry.getAudioUri());
        if (aud != null) shareUris.add(aud);
        Uri gcsv = toShareableUri(entry.getGcsvUri());
        if (gcsv != null) shareUris.add(gcsv);
        Uri json = toShareableUri(entry.getSidecarJsonUri());
        if (json != null) shareUris.add(json);

        if (shareUris.isEmpty()) {
            Toast.makeText(requireContext(), "No shareable clip files found", Toast.LENGTH_SHORT).show();
            return;
        }

        Intent intent = new Intent(shareUris.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (shareUris.size() == 1) {
            intent.putExtra(Intent.EXTRA_STREAM, shareUris.get(0));
        } else {
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, shareUris);
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, entry.getName());
        startActivity(Intent.createChooser(intent, "Share " + entry.getName()));
    }

    private void openRawPlaybackSessionAsync(VideoEntry entry) {
        if (entry == null || entry.getVideoUris().isEmpty() || getContext() == null) return;
        final List<Uri> uris = new ArrayList<>(entry.getVideoUris());
        final String targetName = entry.getName();
        mRawDecodeExecutor.execute(() -> {
            if (!isAdded() || mDetailEntry == null || !targetName.equals(mDetailEntry.getName())) return;
            List<Integer> fds = new ArrayList<>(uris.size());
            try {
                for (Uri u : uris) {
                    ParcelFileDescriptor pfd = requireContext().getContentResolver().openFileDescriptor(u, "r");
                    if (pfd != null) fds.add(pfd.detachFd());
                }
                if (fds.isEmpty()) return;
                int[] fdArr = new int[fds.size()];
                for (int i = 0; i < fds.size(); i++) fdArr[i] = fds.get(i);
                long handle = mPlaybackProcessor.openRawVideoSession(fdArr);
                if (handle != 0L) {
                    int count = mPlaybackProcessor.getRawVideoSessionFrameCount(handle);
                    mRawPlaybackSessionHandle = handle;
                    mRawPlaybackFrameCount = count;
                    mLastDecodedFrameIdx = -1;
                } else {
                    for (int fd : fdArr) com.erebus.raw.processor.NativeProcessor.closeFd(fd);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void closeRawPlaybackSessionAsync() {
        final long handle = mRawPlaybackSessionHandle;
        mRawPlaybackSessionHandle = 0L;
        mRawPlaybackFrameCount = 0;
        mLastDecodedFrameIdx = -1;
        if (handle != 0L) {
            mRawDecodeExecutor.execute(() -> mPlaybackProcessor.closeRawVideoSession(handle));
        }
    }

    private void requestDecodeRawSessionFrame(final int frameIdx) {
        final long handle = mRawPlaybackSessionHandle;
        if (handle == 0L || frameIdx == mLastDecodedFrameIdx || !mRawDecodeInFlight.compareAndSet(false, true)) {
            return;
        }
        mRawDecodeExecutor.execute(() -> {
            try {
                if (handle != mRawPlaybackSessionHandle || !isAdded()) return;
                boolean ok = mPlaybackProcessor.renderRawVideoSessionFrame(handle, frameIdx, 4, (w, h, type) -> {
                    if (mRawPlaybackReusableBmp == null || mRawPlaybackReusableBmp.isRecycled()
                            || mRawPlaybackReusableBmp.getWidth() != w || mRawPlaybackReusableBmp.getHeight() != h) {
                        mRawPlaybackReusableBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    }
                    return mRawPlaybackReusableBmp;
                });
                if (ok && mRawPlaybackReusableBmp != null && handle == mRawPlaybackSessionHandle) {
                    mLastDecodedFrameIdx = frameIdx;
                    final Bitmap frameBmp = Bitmap.createBitmap(mRawPlaybackReusableBmp);
                    mPlaybackHandler.post(() -> {
                        if (isAdded() && mDetailThumbnail != null && handle == mRawPlaybackSessionHandle) {
                            mDetailThumbnail.setImageBitmap(frameBmp);
                        }
                    });
                }
            } catch (Exception ignored) {
            } finally {
                mRawDecodeInFlight.set(false);
            }
        });
    }

    private void loadFullResPhotoDetailAsync(final VideoEntry entry) {
        if (entry == null || getContext() == null) return;
        final Uri photoUri = entry.getCompanionPreviewUri() != null
                ? entry.getCompanionPreviewUri()
                : (entry.getVideoUris().isEmpty() ? null : entry.getVideoUris().iterator().next());
        if (photoUri == null) return;
        final String targetName = entry.getName();
        mRawDecodeExecutor.execute(() -> {
            if (!isAdded()) return;
            try {
                int exifOrient = androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL;
                try (InputStream exifIs = requireContext().getContentResolver().openInputStream(photoUri)) {
                    if (exifIs != null) {
                        androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(exifIs);
                        exifOrient = exif.getAttributeInt(
                                androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                                androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
                        );
                    }
                } catch (Exception ignored) {}

                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream bs = requireContext().getContentResolver().openInputStream(photoUri)) {
                    if (bs != null) BitmapFactory.decodeStream(bs, null, bounds);
                }
                int maxEdge = Math.max(bounds.outWidth, bounds.outHeight);
                int sample = 1;
                while (maxEdge > 4096 && (maxEdge / (sample * 2)) >= 2048) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                Bitmap fullBmp = null;
                try (InputStream is = requireContext().getContentResolver().openInputStream(photoUri)) {
                    if (is != null) fullBmp = BitmapFactory.decodeStream(is, null, opts);
                }
                if (fullBmp != null) {
                    int deg = 0;
                    if (exifOrient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
                    else if (exifOrient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
                    else if (exifOrient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
                    if (deg != 0) {
                        Matrix m = new Matrix();
                        m.postRotate(deg);
                        Bitmap rotated = Bitmap.createBitmap(fullBmp, 0, 0, fullBmp.getWidth(), fullBmp.getHeight(), m, true);
                        if (rotated != fullBmp) {
                            fullBmp.recycle();
                            fullBmp = rotated;
                        }
                    }
                    final Bitmap readyBmp = fullBmp;
                    mPlaybackHandler.post(() -> {
                        if (isAdded() && mDetailThumbnail != null && mDetailEntry != null && targetName.equals(mDetailEntry.getName())) {
                            mDetailThumbnail.setImageBitmap(readyBmp);
                        }
                    });
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void confirmDeleteEntry(VideoEntry entry) {
        String prompt = entry.isRawPhoto()
                ? "Are you sure you want to delete this photo?"
                : getString(R.string.confirm_delete);
        new AlertDialog.Builder(requireActivity(), R.style.BasicDialog)
                .setTitle(R.string.delete)
                .setMessage(prompt)
                .setPositiveButton(R.string.yes, (dialog, which) -> {
                    if (deleteEntry(entry)) {
                        closeDetailOverlay();
                        if (mAdapter != null) {
                            mAdapter.remove(entry.getName());
                            updateSummaryHeader();
                        }
                    }
                })
                .setNegativeButton(R.string.no, null)
                .show();
    }

    private void startWorker(VideoEntry videoEntry, Uri outputUri, int numFramesToMerge, VideoProcessWorker.WorkerMode workerMode) {
        if (videoEntry == null || (videoEntry.getAudioUri() == null && videoEntry.getVideoUris().isEmpty())) {
            return;
        }

        Data.Builder inputDataBuilder = new Data.Builder()
                .putString(VideoProcessWorker.INPUT_MODE_KEY, workerMode.name())
                .putString(VideoProcessWorker.OUTPUT_URI_KEY, outputUri.toString())
                .putString(VideoProcessWorker.INPUT_NAME_KEY, videoEntry.getName())
                .putBoolean(VideoProcessWorker.INPUT_DELETE_AFTER_EXPORT_KEY, mDeleteAfterExport)
                .putBoolean(VideoProcessWorker.INPUT_CORRECT_VIGNETTE_KEY, mCorrectVignette)
                .putInt(VideoProcessWorker.INPUT_NUM_FRAMES_TO_MERGE, numFramesToMerge);

        if (VideoProcessWorker.isExportMode(workerMode)
                && mDetailEntry != null
                && mDetailEntry.getName().equals(videoEntry.getName())) {
            CropRectPx crop = computeActiveDetailCropRect(videoEntry);
            inputDataBuilder
                    .putInt(VideoProcessWorker.INPUT_CROP_LEFT, crop.getLeft())
                    .putInt(VideoProcessWorker.INPUT_CROP_TOP, crop.getTop())
                    .putInt(VideoProcessWorker.INPUT_CROP_WIDTH, crop.getWidth())
                    .putInt(VideoProcessWorker.INPUT_CROP_HEIGHT, crop.getHeight())
                    .putBoolean(VideoProcessWorker.INPUT_BURN_CROP, mDetailBurnCrop && mDetailCropPreset != CropPreset.FULL);
        }

        OneTimeWorkRequest.Builder requestBuilder = new OneTimeWorkRequest.Builder(VideoProcessWorker.class);
        String[] videoUris = videoEntry.getVideoUris().stream().map(Uri::toString).toArray(String[]::new);
        inputDataBuilder.putStringArray(VideoProcessWorker.INPUT_VIDEO_URI_KEY, videoUris);
        requestBuilder.addTag(VIDEO_TAG + "=" + videoEntry.getName());

        if (videoEntry.getAudioUri() != null) {
            inputDataBuilder.putString(VideoProcessWorker.INPUT_AUDIO_URI_KEY, videoEntry.getAudioUri().toString());
            requestBuilder.addTag(AUDIO_TAG + "=" + videoEntry.getName());
        }

        requestBuilder.setInputData(inputDataBuilder.build());
        WorkManager.getInstance(requireActivity())
                .enqueueUniqueWork(
                        CameraActivity.WORKER_VIDEO_PROCESSOR,
                        ExistingWorkPolicy.APPEND_OR_REPLACE,
                        requestBuilder.build());
    }

    private void doQueueItem(VideoEntry entry) {
        doQueueItemWithMode(entry, VideoProcessWorker.WorkerMode.EXPORT);
    }

    private void doQueueItemWithMode(VideoEntry entry, VideoProcessWorker.WorkerMode exportMode) {
        if (mAdapter == null || entry == null || entry.isLogVideo() || entry.isRawPhoto()) return;

        if (mAdapter.isQueued(entry)) {
            WorkManager.getInstance(requireActivity()).cancelAllWorkByTag(VIDEO_TAG + "=" + entry.getName());
            mAdapter.update(entry.getName(), false, null, -1);
            return;
        }

        mSelectedVideo = entry;
        mWorkerMode = exportMode;
        mActiveExportMode = exportMode;

        SharedPreferences sharedPrefs =
                requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
        String dstUriString = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, null);
        if (dstUriString == null) {
            selectExportFolder();
        } else {
            Uri dstUri = Uri.parse(dstUriString);
            DocumentFile dstDoc = DocumentFile.fromTreeUri(requireContext(), dstUri);
            if (dstDoc == null || !dstDoc.exists()) {
                selectExportFolder();
            } else {
                long containerBytes = ExportEstimator.INSTANCE.querySourceBytes(requireContext(), entry.getVideoUris());
                long audioBytes = entry.getAudioUri() != null
                        ? ExportEstimator.INSTANCE.querySourceBytes(requireContext(), java.util.Collections.singletonList(entry.getAudioUri()))
                        : 0L;
                long requiredBytes = ExportEstimator.INSTANCE.estimateRequiredBytesForFormat(
                        containerBytes,
                        audioBytes,
                        VideoProcessWorker.toExportFormat(exportMode),
                        exportMode != VideoProcessWorker.WorkerMode.EXPORT_MLV
                );
                long availableBytes = ExportEstimator.INSTANCE.queryUriFreeBytes(requireContext(), dstUri);
                ExportSpaceCheck check = ExportEstimator.INSTANCE.checkFreeSpace(availableBytes, requiredBytes);
                if (!check.getOk()) {
                    new AlertDialog.Builder(requireActivity(), R.style.BasicDialog)
                            .setTitle(R.string.app_name)
                            .setMessage(check.getMessage())
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    return;
                }
                startWorker(entry, dstUri, mNumFramesToMerge, exportMode);
            }
        }

        mAdapter.update(entry.getName(), true, null, -1);
    }

    private void onMoveClicked(VideoEntry entry) {
        mSelectedVideo = entry;
        mWorkerMode = VideoProcessWorker.WorkerMode.MOVE;

        SharedPreferences sharedPrefs =
                requireActivity().getSharedPreferences(SettingsViewModel.CAMERA_SHARED_PREFS, Context.MODE_PRIVATE);
        String dstUriString = sharedPrefs.getString(SettingsViewModel.PREFS_KEY_RAW_VIDEO_EXPORT_URI, null);
        if (dstUriString == null) {
            selectExportFolder();
        } else {
            Uri dstUri = Uri.parse(dstUriString);
            DocumentFile dst = DocumentFile.fromTreeUri(requireContext(), dstUri);
            if (dst == null || !dst.exists()) {
                selectExportFolder();
            } else {
                startWorker(entry, dstUri, -1, VideoProcessWorker.WorkerMode.MOVE);
            }
        }
        if (mAdapter != null) {
            mAdapter.update(entry.getName(), true, null, -1);
        }
    }

    private void onProgressChanged(List<WorkInfo> workInfos) {
        if (mAdapter == null) return;

        WorkInfo currentWorkInfo = null;
        for (WorkInfo workInfo : workInfos) {
            if (workInfo.getState() == WorkInfo.State.RUNNING) {
                currentWorkInfo = workInfo;
                break;
            }
        }

        String videoInProgress = null;
        if (currentWorkInfo != null) {
            Data progress = currentWorkInfo.getProgress();
            int state = progress.getInt(State.PROGRESS_STATE_KEY, -1);
            String name = progress.getString(State.PROGRESS_NAME_KEY);
            if (name != null) {
                videoInProgress = name;
                String modeStr = progress.getString(State.PROGRESS_MODE_KEY);
                if (modeStr != null) {
                    try {
                        mActiveExportMode = VideoProcessWorker.WorkerMode.valueOf(modeStr);
                    } catch (IllegalArgumentException ignored) {}
                }
                if (state == State.STATE_PROCESSING) {
                    int progressAmount = progress.getInt(State.PROGRESS_PROGRESS_KEY, 0);
                    mAdapter.update(name, true, null, progressAmount);
                }
            }
        }

        Set<String> queued = new HashSet<>();
        for (WorkInfo workInfo : workInfos) {
            boolean enqueued = workInfo.getState() == WorkInfo.State.ENQUEUED
                    || workInfo.getState() == WorkInfo.State.BLOCKED;
            if (enqueued) {
                for (String tag : workInfo.getTags()) {
                    tag = tag.replace(VIDEO_TAG + "=", "").replace(AUDIO_TAG + "=", "");
                    queued.add(tag);
                }
            }
        }

        for (WorkInfo workInfo : workInfos) {
            String audioNameTag = null;
            String videoNameTag = null;
            for (String tag : workInfo.getTags()) {
                if (tag.startsWith(AUDIO_TAG)) {
                    audioNameTag = tag.replace(AUDIO_TAG + "=", "");
                } else if (tag.startsWith(VIDEO_TAG)) {
                    videoNameTag = tag.replace(VIDEO_TAG + "=", "");
                }
            }

            if (videoNameTag != null && videoNameTag.equals(videoInProgress)) continue;
            if (!mAdapter.isValid(videoNameTag)) continue;

            if (audioNameTag != null && queued.contains(audioNameTag)) {
                mAdapter.update(audioNameTag, true, null, -1);
            } else if (videoNameTag != null && queued.contains(videoNameTag)) {
                mAdapter.update(videoNameTag, true, null, -1);
            } else if (workInfo.getState() == WorkInfo.State.SUCCEEDED
                    || workInfo.getState() == WorkInfo.State.CANCELLED
                    || workInfo.getState() == WorkInfo.State.FAILED) {
                if (workInfo.getState() == WorkInfo.State.FAILED) {
                    String errMsg = workInfo.getOutputData().getString(State.PROGRESS_ERROR_KEY);
                    if (errMsg != null && isAdded()) {
                        new AlertDialog.Builder(requireActivity(), R.style.BasicDialog)
                                .setTitle(R.string.app_name)
                                .setMessage(errMsg)
                                .setPositiveButton(android.R.string.ok, null)
                                .show();
                    }
                }
                String name = audioNameTag != null ? audioNameTag : videoNameTag;
                if (name != null) {
                    Data outputData = workInfo.getOutputData();
                    VideoProcessWorker.WorkerMode workerMode = VideoProcessWorker.WorkerMode.EXPORT;
                    boolean isDeleted = outputData.getBoolean(State.PROGRESS_DELETED, false);
                    String workerModeString = outputData.getString(State.PROGRESS_MODE_KEY);
                    if (workerModeString != null) {
                        workerMode = VideoProcessWorker.WorkerMode.valueOf(workerModeString);
                    }
                    if (workerMode == VideoProcessWorker.WorkerMode.MOVE) {
                        VideoEntry entry = mAdapter.getItemFromName(name);
                        if (entry != null && entry.isInternal()) {
                            refresh();
                            break;
                        }
                    } else {
                        if (isDeleted) {
                            closeDetailOverlay();
                            mAdapter.remove(name);
                            updateSummaryHeader();
                        } else {
                            mAdapter.update(name, false, null, -1);
                        }
                    }
                }
            }
        }
    }
}
