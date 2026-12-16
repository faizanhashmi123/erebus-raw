package com.erebus.raw.worker;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.erebus.raw.R;
import com.erebus.raw.Util;
import com.erebus.raw.processor.NativeDngConverterListener;
import com.erebus.raw.processor.NativeProcessor;
import com.erebus.raw.recording.ExportEstimator;
import com.erebus.raw.recording.ExportFormat;
import com.erebus.raw.recording.ExportSpaceCheck;
import com.erebus.raw.recording.RawToMp4Exporter;

import org.apache.commons.io.IOUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class VideoProcessWorker extends Worker implements NativeDngConverterListener {
    public static final String TAG = "ErebusVideoWorker";

    public enum WorkerMode {
        EXPORT,
        EXPORT_MLV,
        EXPORT_BOTH,
        EXPORT_MP4,
        MOVE
    }

    public static boolean isExportMode(WorkerMode mode) {
        return mode == WorkerMode.EXPORT
                || mode == WorkerMode.EXPORT_MLV
                || mode == WorkerMode.EXPORT_BOTH
                || mode == WorkerMode.EXPORT_MP4;
    }

    public static ExportFormat toExportFormat(WorkerMode mode) {
        if (mode == WorkerMode.EXPORT_MLV) return ExportFormat.MLV;
        if (mode == WorkerMode.EXPORT_BOTH) return ExportFormat.BOTH;
        if (mode == WorkerMode.EXPORT_MP4) return ExportFormat.MP4;
        return ExportFormat.DNG_SEQUENCE;
    }

    public static final String INPUT_MODE_KEY = "input_mode";
    public static final String INPUT_NAME_KEY = "input_name";
    public static final String INPUT_VIDEO_URI_KEY = "input_video_uri";
    public static final String INPUT_AUDIO_URI_KEY = "input_audio_uri";
    public static final String INPUT_DELETE_AFTER_EXPORT_KEY = "delete_after_export";
    public static final String INPUT_CORRECT_VIGNETTE_KEY = "correct_vignette";
    public static final String INPUT_NUM_FRAMES_TO_MERGE = "num_frames_to_merge";
    public static final String INPUT_CROP_LEFT = "crop_left";
    public static final String INPUT_CROP_TOP = "crop_top";
    public static final String INPUT_CROP_WIDTH = "crop_width";
    public static final String INPUT_CROP_HEIGHT = "crop_height";
    public static final String INPUT_BURN_CROP = "burn_crop";

    public static final String OUTPUT_URI_KEY = "output_uri";

    public static final int NOTIFICATION_ID = 0x90005002;
    public static final String VIDEOS_PATH = "videos";

    private NativeProcessor mNativeProcessor;
    private int mCropLeft = 0;
    private int mCropTop = 0;
    private int mCropWidth = 0;
    private int mCropHeight = 0;
    private boolean mBurnCrop = false;
    private volatile boolean mCreatingMlvChunks = false;
    private volatile WorkerMode mCurrentMode = WorkerMode.EXPORT;
    private volatile int mProgressBase = 0;
    private volatile int mProgressScale = 100;
    private NotificationCompat.Builder mNotificationBuilder;
    private NotificationManager mNotifyManager;
    private List<Uri> mInputUris;
    private String mInputName;
    private DocumentFile mOutputDocument;

    public VideoProcessWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    private String getName(Uri uri) {
        if(uri.getScheme().equalsIgnoreCase("file")) {
            return new File(uri.getPath()).getName();
        }
        else {
            return DocumentFile.fromSingleUri(getApplicationContext(), uri).getName();
        }
    }

    private void moveVideo(List<Uri> inputUris) throws IOException {
        ContentResolver resolver = getApplicationContext().getContentResolver();

        for(Uri uri : inputUris) {
            File videoPath = new File(uri.getPath());
            if(!videoPath.exists())
                continue;

            DocumentFile output = mOutputDocument.createFile("application/octet-stream", videoPath.getName() + ".tmp");

            try(InputStream inputStream = new FileInputStream(videoPath);
                OutputStream outputStream = resolver.openOutputStream(output.getUri()))
            {
                IOUtils.copy(inputStream, outputStream);
            }

            // Rename once we have deleted the original
            output.renameTo(videoPath.getName());
        }
    }

    private int[] openInputFds(List<Uri> inputUris) throws IOException {
        mInputUris = inputUris;
        ContentResolver resolver = getApplicationContext().getContentResolver();
        List<Integer> fds = new ArrayList<>();

        for (Uri uri : inputUris) {
            try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r", null)) {
                if (pfd == null) {
                    continue;
                }
                int fd = pfd.detachFd();
                if (fd >= 0) {
                    fds.add(fd);
                } else {
                    Log.e(TAG, "Failed to open " + uri);
                }
            }
        }

        if (fds.size() != inputUris.size()) {
            for (Integer fd : fds) {
                if (fd != null) NativeProcessor.closeFd(fd);
            }
            throw new RuntimeException("Failed to open inputs");
        }
        return fds.stream().mapToInt(i -> i).toArray();
    }

    private void processVideo(List<Uri> inputUris, int numFramesToMerge, boolean correctVignette) throws IOException {
        mCreatingMlvChunks = false;
        final int[] finalFds = openInputFds(inputUris);
        if (mCropWidth > 0 && mCropHeight > 0) {
            mNativeProcessor.processRawVideoWithCrop(
                    finalFds, numFramesToMerge, correctVignette, true, -1, -1,
                    mCropLeft, mCropTop, mCropWidth, mCropHeight, mBurnCrop, this);
        } else {
            mNativeProcessor.processRawVideo(finalFds, numFramesToMerge, correctVignette, this);
        }
    }

    private boolean processVideoToMlv(List<Uri> inputUris, Uri audioInputUri) throws IOException {
        mCreatingMlvChunks = true;
        final int[] finalFds = openInputFds(inputUris);
        ContentResolver resolver = getApplicationContext().getContentResolver();
        if (audioInputUri != null) {
            try (ParcelFileDescriptor audioPfd = resolver.openFileDescriptor(audioInputUri, "r", null)) {
                int audioFd = audioPfd != null ? audioPfd.getFd() : -1;
                return mNativeProcessor.processRawVideoToMlv(
                        finalFds, audioFd, 0, -1,
                        mCropLeft, mCropTop, mCropWidth, mCropHeight, mBurnCrop, this);
            }
        }
        return mNativeProcessor.processRawVideoToMlv(
                finalFds, -1, 0, -1,
                mCropLeft, mCropTop, mCropWidth, mCropHeight, mBurnCrop, this);
    }

    private boolean processVideoToMp4(List<Uri> inputUris, Uri audioInputUri) throws IOException {
        mCreatingMlvChunks = false;
        final int[] finalFds = openInputFds(inputUris);
        DocumentFile outFile = mOutputDocument.createFile("video/mp4", mInputName + ".mp4");
        if (outFile == null) {
            for (int fd : finalFds) NativeProcessor.closeFd(fd);
            return false;
        }
        ContentResolver resolver = getApplicationContext().getContentResolver();
        ParcelFileDescriptor outPfd = resolver.openFileDescriptor(outFile.getUri(), "rw");
        if (outPfd == null) {
            for (int fd : finalFds) NativeProcessor.closeFd(fd);
            return false;
        }
        ParcelFileDescriptor audioPfd = audioInputUri != null
                ? resolver.openFileDescriptor(audioInputUri, "r", null)
                : null;
        try {
            return RawToMp4Exporter.INSTANCE.exportToMp4(
                    mNativeProcessor,
                    finalFds,
                    audioPfd,
                    outPfd,
                    mCropLeft,
                    mCropTop,
                    mCropWidth,
                    mCropHeight,
                    mBurnCrop,
                    new RawToMp4Exporter.Listener() {
                        @Override
                        public void onProgress(int percent) {
                            VideoProcessWorker.this.onProgressUpdate(percent);
                        }

                        @Override
                        public boolean isCancelled() {
                            return VideoProcessWorker.this.isStopped();
                        }
                    });
        } finally {
            try { outPfd.close(); } catch (Exception ignored) {}
            if (audioPfd != null) {
                try { audioPfd.close(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean init() {
        Context context = getApplicationContext();
        mNotifyManager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ImageProcessWorker.createChannel(mNotifyManager);
        }

        PendingIntent cancelIntent = WorkManager.getInstance(getApplicationContext()).
                createCancelPendingIntent(getId());

        mNotificationBuilder = new NotificationCompat.Builder(context, ImageProcessWorker.NOTIFICATION_CHANNEL_ID)
                .setContentTitle(context.getString(R.string.please_wait))
                .setContentText(context.getString(R.string.processing_video))
                .setTicker(context.getString(R.string.app_name))
                .setLargeIcon(BitmapFactory.decodeResource(context.getResources(), R.mipmap.icon))
                .setSmallIcon(R.drawable.ic_erebus_notification)
                .addAction(R.drawable.baseline_cancel_24, context.getString(R.string.cancel), cancelIntent)
                .setOngoing(true);

        mNativeProcessor = new NativeProcessor();

        return true;
    }

    private Result succeed(Data result) {
        mNotifyManager.cancel(NOTIFICATION_ID);

        return Result.success(result);
    }

    private Result fail(String reason) {
        mNotifyManager.cancel(NOTIFICATION_ID);

        Log.e(TAG, "Failed: " + reason);

        return Result.failure();
    }

    private Result failWithError(String reason) {
        mNotifyManager.cancel(NOTIFICATION_ID);
        Log.e(TAG, "Failed: " + reason);
        return Result.failure(new Data.Builder()
                .putInt(State.PROGRESS_STATE_KEY, State.STATE_ERROR)
                .putString(State.PROGRESS_ERROR_KEY, reason)
                .putString(State.PROGRESS_NAME_KEY, mInputName)
                .build());
    }

    @Override
    public void onStopped() {
        super.onStopped();
    }

    @NonNull
    @Override
    public Result doWork() {
        if(!init()) {
            return fail("Failed to initialise");
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setForegroundAsync(new ForegroundInfo(NOTIFICATION_ID, mNotificationBuilder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC));
        } else {
            setForegroundAsync(new ForegroundInfo(NOTIFICATION_ID, mNotificationBuilder.build()));
        }

        Log.d(TAG, "Starting video worker");

        Data inputData = getInputData();

        // Figure out if we are exporting or moving this video
        String workerModeString = inputData.getString(INPUT_MODE_KEY);
        WorkerMode workerMode = WorkerMode.EXPORT;

        if(workerModeString != null) {
            workerMode = WorkerMode.valueOf(workerModeString);
        }
        mCurrentMode = workerMode;

        int numFramesToMerge = inputData.getInt(INPUT_NUM_FRAMES_TO_MERGE, 0);
        boolean correctVignette = inputData.getBoolean(INPUT_CORRECT_VIGNETTE_KEY, true);
        mCropLeft = inputData.getInt(INPUT_CROP_LEFT, 0);
        mCropTop = inputData.getInt(INPUT_CROP_TOP, 0);
        mCropWidth = inputData.getInt(INPUT_CROP_WIDTH, 0);
        mCropHeight = inputData.getInt(INPUT_CROP_HEIGHT, 0);
        mBurnCrop = inputData.getBoolean(INPUT_BURN_CROP, false);

        String name = inputData.getString(INPUT_NAME_KEY);
        String inputAudioUriString = inputData.getString(INPUT_AUDIO_URI_KEY);
        String[] inputVideoUriString = inputData.getStringArray(INPUT_VIDEO_URI_KEY);
        boolean deleteAfterExport = inputData.getBoolean(INPUT_DELETE_AFTER_EXPORT_KEY, false);

        if(name == null) {
            return fail("Invalid name");
        }

        // Keep input name
        mInputName = name;

        if(inputAudioUriString == null && inputVideoUriString == null) {
            Log.d(TAG, "Nothing to do");
            return succeed(new Data.Builder().build());
        }

        String outputUriString = inputData.getString(OUTPUT_URI_KEY);
        if(outputUriString == null) {
            return fail("Invalid output uri");
        }

        Uri outputUri = Uri.parse(outputUriString);
        DocumentFile output = DocumentFile.fromTreeUri(getApplicationContext(), outputUri);
        if(output == null) {
            return fail("Invalid output root");
        }

        if(isExportMode(workerMode) && inputVideoUriString != null) {
            List<Uri> checkUris = new ArrayList<>();
            for (String s : inputVideoUriString) checkUris.add(Uri.parse(s));
            long containerBytes = ExportEstimator.INSTANCE.querySourceBytes(getApplicationContext(), checkUris);
            long audioBytes = 0L;
            if (inputAudioUriString != null) {
                audioBytes = ExportEstimator.INSTANCE.querySourceBytes(
                        getApplicationContext(), java.util.Collections.singletonList(Uri.parse(inputAudioUriString)));
            }
            long requiredBytes = ExportEstimator.INSTANCE.estimateRequiredBytesForFormat(
                    containerBytes, audioBytes, toExportFormat(workerMode), workerMode != WorkerMode.EXPORT_MLV);
            long availableBytes = ExportEstimator.INSTANCE.queryUriFreeBytes(getApplicationContext(), outputUri);
            ExportSpaceCheck spaceCheck = ExportEstimator.INSTANCE.checkFreeSpace(availableBytes, requiredBytes);
            if (!spaceCheck.getOk()) {
                return failWithError(spaceCheck.getMessage());
            }
        }

        Uri audioInputUri = null;
        if(inputAudioUriString != null)
            audioInputUri = Uri.parse(inputAudioUriString);

        if(isExportMode(workerMode)) {
            String finalOutputDirectoryName = name;

            int i = 1;
            while (output.findFile(finalOutputDirectoryName) != null) {
                finalOutputDirectoryName = name + "-" + i;
                ++i;
            }

            mOutputDocument = output.createDirectory(finalOutputDirectoryName);
        }
        else {
            mOutputDocument = output;
        }

        if(mOutputDocument == null || !mOutputDocument.exists() ) {
            return fail("Failed to create output directory");
        }

        // Process video first
        List<Uri> videoUris = new ArrayList<>();
        boolean exportOk = true;

        if(inputVideoUriString != null) {
            for (String uri : inputVideoUriString)
                videoUris.add(Uri.parse(uri));

            try {
                if(workerMode == WorkerMode.EXPORT) {
                    Log.i(TAG, "Exporting CinemaDNG " + TextUtils.join(",", inputVideoUriString));
                    mProgressBase = 0;
                    mProgressScale = 100;
                    processVideo(videoUris, numFramesToMerge, correctVignette);
                }
                else if(workerMode == WorkerMode.EXPORT_MLV) {
                    Log.i(TAG, "Exporting MLV " + TextUtils.join(",", inputVideoUriString));
                    mProgressBase = 0;
                    mProgressScale = 100;
                    exportOk = processVideoToMlv(videoUris, audioInputUri);
                }
                else if(workerMode == WorkerMode.EXPORT_BOTH) {
                    Log.i(TAG, "Exporting CinemaDNG + MLV " + TextUtils.join(",", inputVideoUriString));
                    mProgressBase = 0;
                    mProgressScale = 50;
                    processVideo(videoUris, numFramesToMerge, correctVignette);
                    if (!isStopped()) {
                        mProgressBase = 50;
                        mProgressScale = 50;
                        exportOk = processVideoToMlv(videoUris, audioInputUri);
                    }
                }
                else if(workerMode == WorkerMode.EXPORT_MP4) {
                    Log.i(TAG, "Exporting MP4 " + TextUtils.join(",", inputVideoUriString));
                    mProgressBase = 0;
                    mProgressScale = 100;
                    exportOk = processVideoToMp4(videoUris, audioInputUri);
                }
                else if(workerMode == WorkerMode.MOVE) {
                    Log.i(TAG, "Moving video segments " + TextUtils.join(",", inputVideoUriString));
                    moveVideo(videoUris);
                }
            }
            catch (Exception e) {
                Log.e(TAG, "Error while processing video segments", e);
                exportOk = false;
            }
        }

        if (!exportOk && !isStopped()) {
            return failWithError("Export failed (" + workerMode.name() + ")");
        }

        if(!isStopped()) {
            if (audioInputUri != null && workerMode != WorkerMode.EXPORT_MLV) {
                try {
                    Log.i(TAG, "Moving " + audioInputUri);
                    moveAudio(audioInputUri);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to move audio from " + inputAudioUriString, e);
                }
            }

            if (isExportMode(workerMode) && !videoUris.isEmpty()) {
                copyCompanionSidecar(videoUris.get(0), name + ".gcsv", "text/csv");
                copyCompanionSidecar(videoUris.get(0), name + ".json", "application/json");
            }

            // Remove all files
            boolean isDeleted = false;

            if (deleteAfterExport || workerMode == WorkerMode.MOVE) {
                for (Uri videoUri : videoUris) {
                    isDeleted |= Util.DeleteUri(getApplicationContext(), videoUri);
                }

                isDeleted |= Util.DeleteUri(getApplicationContext(), audioInputUri);
            }

            // Reset deleted flag when we are moving the video
            isDeleted = workerMode == WorkerMode.MOVE ? false : isDeleted;

            Log.i(TAG, "Stopping video worker");

            Data result = new Data.Builder()
                    .putString(State.PROGRESS_MODE_KEY, workerMode.name())
                    .putInt(State.PROGRESS_STATE_KEY, State.STATE_COMPLETED)
                    .putBoolean(State.PROGRESS_DELETED, isDeleted)
                    .putString(State.PROGRESS_NAME_KEY, name)
                    .build();

            return succeed(result);
        }

        Log.i(TAG, "Video export has been cancelled");
        return Result.failure();
    }

    private void moveAudio(Uri audioInputUri) throws IOException {
        DocumentFile dstAudioFile = mOutputDocument.createFile("audio/wav", getName(audioInputUri));
        if(dstAudioFile == null) {
            Log.e(TAG, "Failed to create destination audio file");
            return;
        }

        InputStream inputStream;

        if(audioInputUri.getScheme().equalsIgnoreCase("file")) {
            inputStream = new FileInputStream(audioInputUri.getPath());
        }
        else {
            DocumentFile audioFile = DocumentFile.fromSingleUri(getApplicationContext(), audioInputUri);
            inputStream = getApplicationContext().getContentResolver().openInputStream(audioFile.getUri());
        }

        try (OutputStream outputStream = getApplicationContext().getContentResolver().openOutputStream(dstAudioFile.getUri())) {
            if(inputStream != null && outputStream != null)
                IOUtils.copy(inputStream, outputStream);
        }
        finally {
            if(inputStream != null)
                inputStream.close();
        }
    }

    private void copyCompanionSidecar(Uri primaryVideoUri, String fileName, String mimeType) {
        if (!"file".equalsIgnoreCase(primaryVideoUri.getScheme())) {
            return;
        }
        String path = primaryVideoUri.getPath();
        if (path == null) return;
        File parent = new File(path).getParentFile();
        if (parent == null) return;
        File sidecar = new File(parent, fileName);
        if (!sidecar.isFile()) return;
        DocumentFile dst = mOutputDocument.createFile(mimeType, fileName);
        if (dst == null) return;
        try (InputStream in = new FileInputStream(sidecar);
             OutputStream out = getApplicationContext().getContentResolver().openOutputStream(dst.getUri())) {
            if (out != null) {
                IOUtils.copy(in, out);
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed copying sidecar " + fileName + ": " + e.getMessage());
        }
    }

    @Override
    public int onNeedFd(int itemIndex) {
        if(mInputUris == null)
            return -1;

        if(isStopped())
            return -1;

        ContentResolver resolver = getApplicationContext().getContentResolver();
        DocumentFile outputFile;
        String openMode;
        if (mCreatingMlvChunks) {
            String chunkName = ExportEstimator.INSTANCE.mlvChunkFilename(mInputName, itemIndex);
            // Custom unregistered MIME avoids SAF MimeTypeMap appending ".bin" to .MLV/.M00 extensions
            outputFile = mOutputDocument.createFile("application/x-mlv", chunkName);
            openMode = "rw";
        } else {
            String dngOutputName = String.format(Locale.US, "frame-%06d.dng", itemIndex);
            outputFile = mOutputDocument.createFile("image/x-adobe-dng", dngOutputName);
            openMode = "w";
        }

        if(outputFile == null)
            return -1;

        try {
            ParcelFileDescriptor pfd = resolver.openFileDescriptor(outputFile.getUri(), openMode, null);
            if(pfd != null) {
                return pfd.detachFd();
            }
        }
        catch (FileNotFoundException | IllegalArgumentException | UnsupportedOperationException e) {
            Log.e(TAG, "Failed opening output FD mode=" + openMode, e);
            return -1;
        }

        return -1;
    }

    @Override
    public boolean onProgressUpdate(int progress) {
        int scaled = Math.max(0, Math.min(100, mProgressBase + (progress * mProgressScale) / 100));
        setProgressAsync(new Data.Builder()
                .putString(State.PROGRESS_MODE_KEY, mCurrentMode.name())
                .putInt(State.PROGRESS_STATE_KEY, State.STATE_PROCESSING)
                .putInt(State.PROGRESS_PROGRESS_KEY, scaled)
                .putString(State.PROGRESS_NAME_KEY, mInputName)
                .build());

        mNotificationBuilder
                .setProgress(100, scaled, false)
                .setContentText(getApplicationContext().getString(R.string.processing_video));

        mNotifyManager.notify(NOTIFICATION_ID, mNotificationBuilder.build());

        return !isStopped();
    }

    @Override
    public void onCompleted() {
    }

    @Override
    public void onAttemptingRecovery() {
        mNotificationBuilder.setContentText(
                getApplicationContext().getString(R.string.video_recovery_progress));

        mNotifyManager.notify(NOTIFICATION_ID, mNotificationBuilder.build());
    }

    @Override
    public void onError(String error) {
    }
}
