package com.erebus.raw.camera;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.util.Size;
import android.view.Surface;

import com.erebus.raw.processor.NativeBitmapListener;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Moshi;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

public class NativeCamera implements Closeable, NativeCameraSessionListener, NativeCameraRawPreviewListener {

    // Camera states
    public enum CameraState {
        INVALID(-1),
        READY(0),
        ACTIVE(1),
        CLOSED(2);

        private final int mState;

        CameraState(int state) {
            mState = state;
        }

        static public CameraState FromInt(int state) {
            for(CameraState cameraState : CameraState.values()) {
                if(cameraState.mState == state)
                    return cameraState;
            }

            return INVALID;
        }
    }

    public enum CameraFocusState {
        INVALID(-1),
        INACTIVE(0),
        PASSIVE_SCAN(1),
        PASSIVE_FOCUSED(2),
        ACTIVE_SCAN(3),
        FOCUS_LOCKED(4),
        NOT_FOCUS_LOCKED(5),
        PASSIVE_UNFOCUSED(6);

        private final int mState;

        CameraFocusState(int state) {
            mState = state;
        }

        static public CameraFocusState FromInt(int state) {
            for(CameraFocusState cameraFocusState : CameraFocusState.values()) {
                if(cameraFocusState.mState == state)
                    return cameraFocusState;
            }

            return INVALID;
        }
    }

    public enum CameraExposureState {
        INVALID(-1),
        INACTIVE(0),
        SEARCHING(1),
        CONVERGED(2),
        LOCKED(3),
        FLASH_REQUIRED(4),
        PRECAPTURE(5);

        private final int mState;

        CameraExposureState(int state) {
            mState = state;
        }

        static public CameraExposureState FromInt(int state) {
            for(CameraExposureState cameraExposureState : CameraExposureState.values()) {
                if(cameraExposureState.mState == state)
                    return cameraExposureState;
            }

            return INVALID;
        }
    }

    public interface CameraSessionListener {
        void onCameraStarted();
        void onCameraDisconnected();
        void onCameraError(int error);
        void onCameraSessionStateChanged(CameraState state);
        void onCameraExposureStatus(int iso, long exposureTime);
        void onCameraAutoFocusStateChanged(CameraFocusState state, float focusDistance);
        void onCameraAutoExposureStateChanged(CameraExposureState state);
        void onCameraHdrImageCaptureProgress(int progress);
        void onCameraHdrImageCaptureFailed();
        void onCameraHdrImageCaptureCompleted();

        void onMemoryAdjusting();
        void onMemoryStable();
    }

    public interface CameraRawPreviewListener {
        void onRawPreviewCreated(Bitmap bitmap);
        void onRawPreviewUpdated();
    }

    public interface RawFrameAvailableListener {
        void onRawPreviewFrameAvailable();
    }

    public interface BurstCaptureProgressListener {
        void onBurstCaptureProgress(int captured, int total);
    }

    public interface MergeProgressListener {
        void onMergeProgress(int percent);
    }

    public static class CameraException extends RuntimeException {
        CameraException(String error) {
            super(error);
        }
    }

    private static int SESSION_ID = 1000;

    private final Moshi mJson = new Moshi.Builder().build();
    private CameraSessionListener mListener;
    private CameraRawPreviewListener mRawPreviewListener;
    private volatile RawFrameAvailableListener mRawFrameListener;
    private final int mSessionId;

    public NativeCamera() {
        mSessionId = -1;
    }

    public NativeCamera(CameraSessionListener cameraListener) {
        mListener = cameraListener;
        mSessionId = ++SESSION_ID;

        Create();
    }

    @Override
    public void close() throws IOException {
        if(mSessionId > 0) {
            Destroy();

            mListener = null;
        }
    }

    public void startCapture(
            NativeCameraInfo cameraInfo,
            Surface previewOutput,
            boolean setupForRawPreview,
            boolean preferRaw12,
            boolean preferRaw16,
            CameraStartupSettings startupSettings,
            long maxMemoryUsageBytes)
    {
        JsonAdapter<CameraStartupSettings> jsonAdapter = mJson.adapter(CameraStartupSettings.class);
        String startupSettingsJson = jsonAdapter.toJson(startupSettings);

        if(!StartCapture(
                cameraInfo.cameraId,
                previewOutput,
                setupForRawPreview,
                preferRaw12,
                preferRaw16,
                startupSettingsJson,
                this,
                maxMemoryUsageBytes))
        {
            throw new CameraException(GetLastError());
        }
    }

    public void startFakeCapture(
            int width,
            int height,
            double fps,
            int pixelFormatCode,
            long maxMemoryUsageBytes)
    {
        if(!StartFakeCapture(width, height, fps, pixelFormatCode, this, maxMemoryUsageBytes)) {
            throw new CameraException("Failed to start FakeCameraSource");
        }
    }

    public boolean isFakeCaptureActive() {
        return IsFakeCaptureActive();
    }

    public void stopCapture() {
        if(!StopCapture()) {
            throw new CameraException(GetLastError());
        }
    }

    public void pauseCapture() {
        PauseCapture();
    }

    public void resumeCapture() {
        ResumeCapture();
    }

    public void setAutoExposure() {
        SetAutoExposure();
    }

    public void setOIS(boolean ois) {
        SetOIS(ois);
    }

    public void setManualFocus(float focusDistance) {
        SetManualFocus(focusDistance);
    }

    public void setFocusForVideo(boolean focusForVideo) {
        SetFocusForVideo(focusForVideo);
    }

    public void setAWBLock(boolean lock) {
        SetAWBLock(lock);
    }

    public void setAELock(boolean lock) {
        SetAELock(lock);
    }

    public void setManualExposureValues(int iso, long exposureValue) {
        SetManualExposure(iso, exposureValue);
    }

    public void setExposureCompensation(float value) {
        SetExposureCompensation(value);
    }

    public PostProcessSettings getRawPreviewEstimatedPostProcessSettings() throws IOException {
        String settingsJson = GetRawPreviewEstimatedSettings();

        if(settingsJson == null) {
            return null;
        }

        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        return jsonAdapter.fromJson(settingsJson);
    }

    public void prepareHdrCapture(int iso, long exposure) {
        PrepareHdrCapture(iso, exposure);
    }

    public void captureImage(long bufferHandle, int numSaveImages, PostProcessSettings settings, String outputPath) {
        // Serialize settings to json and pass to native code
        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        String json = jsonAdapter.toJson(settings);

        CaptureImage(bufferHandle, numSaveImages, json, outputPath);
    }

    public void captureZslHdrImage(int numSaveImages, PostProcessSettings settings, String outputPath) {
        // Serialize settings to json and pass to native code
        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        String json = jsonAdapter.toJson(settings);

        CaptureZslHdrImage(numSaveImages, json, outputPath);
    }

    public void captureHdrImage(int numSaveImages, int baseIso, long baseExposure, int hdrIso, long hdrExposure, PostProcessSettings settings, String outputPath) {
        // Serialize settings to json and pass to native code
        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        String json = jsonAdapter.toJson(settings);

        CaptureHdrImage(numSaveImages, baseIso, baseExposure, hdrIso, hdrExposure, json, outputPath);
    }

    public Size getPreviewSize(int downscaleFactor) {
        return GetPreviewSize(downscaleFactor);
    }

    public void createPreviewImage(long bufferHandle, PostProcessSettings settings, int downscaleFactor, Bitmap dst) {
        // Serialize settings to json and pass to native code
        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        String json = jsonAdapter.toJson(settings);

        CreateImagePreview(bufferHandle, json, downscaleFactor, dst);
    }

    public NativeCameraBuffer[] getAvailableImages() {
        return GetAvailableImages();
    }

    public PostProcessSettings estimatePostProcessSettings(float shadowsBias) throws IOException {
        String settingsJson = EstimatePostProcessSettings(shadowsBias);
        if(settingsJson == null) {
            return null;
        }

        JsonAdapter<PostProcessSettings> jsonAdapter = mJson.adapter(PostProcessSettings.class);
        return jsonAdapter.fromJson(settingsJson);
    }

    public float estimateShadows(float bias) {
        return EstimateShadows(bias);
    }

    public double measureSharpness(long bufferHandle) {
        return MeasureSharpness(bufferHandle);
    }

    public void enableRawPreview(CameraRawPreviewListener listener, int previewQuality, boolean overrideWb) {
        mRawPreviewListener = listener;

        EnableRawPreview(this, previewQuality, overrideWb);
    }

    public void setRawPreviewSettings(
            float shadows,
            float contrast,
            float saturation,
            float blacks,
            float whitePoint,
            float tempOffset,
            float tintOffset,
            boolean useVideoPreview)
    {
        SetRawPreviewSettings(shadows, contrast, saturation, blacks, whitePoint, tempOffset, tintOffset, useVideoPreview);
    }

    public void disableRawPreview() {
        DisableRawPreview();
    }

    public void setRawFrameAvailableListener(RawFrameAvailableListener listener) {
        mRawFrameListener = listener;
    }

    public boolean capturePhotoDngToFd(
            int dngFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression)
    {
        return CapturePhotoDngToFd(dngFd, orientation.value, enableCompression);
    }

    public boolean capturePhotoDngWithLutToFd(
            int dngFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3)
    {
        if (mSessionId <= 0) return false;
        return CapturePhotoDngWithLutToFd(
                dngFd, orientation.value, enableCompression,
                curveMode, monitorAsRec709, rec709ToTarget3x3, targetToRec7093x3,
                lutSize, lutRgbData, domainMin3, domainMax3);
    }

    public boolean capturePhotoWithOptionsToFds(
            int dngFd,
            int jpegFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression,
            boolean useLut,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3)
    {
        return CapturePhotoWithOptionsToFds(
                dngFd, jpegFd, orientation.value, enableCompression, useLut,
                curveMode, monitorAsRec709, rec709ToTarget3x3, targetToRec7093x3,
                lutSize, lutRgbData, domainMin3, domainMax3);
    }

    public boolean probeBurstStatsAndShifts(int frameCount, int timeoutMs, double[] outStats) {
        if (mSessionId <= 0) return false;
        return ProbeBurstStatsAndShifts(frameCount, timeoutMs, outStats);
    }

    public boolean captureBurstSuperResToFd(
            int frameCount,
            int timeoutMs,
            int scaleFactor,
            int dngFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression,
            double[] outStats)
    {
        if (mSessionId <= 0) return false;
        return CaptureBurstSuperResToFd(frameCount, timeoutMs, scaleFactor, dngFd, orientation.value, enableCompression, outStats);
    }

    public boolean probeLinearDngAllocAndWrite(int outW, int outH, int dngFd, boolean enableCompression, double[] outStats) {
        if (mSessionId <= 0) return false;
        return ProbeLinearDngAllocAndWrite(outW, outH, dngFd, enableCompression, outStats);
    }

    public long captureBurstSnapshot(int frameCount, int timeoutMs, BurstCaptureProgressListener listener) {
        if (mSessionId <= 0) return 0L;
        return CaptureBurstSnapshot(frameCount, timeoutMs, listener);
    }

    public void setZslRingCapacity(int capacity) {
        if (mSessionId <= 0) return;
        SetZslRingCapacity(capacity);
    }

    public void clearZslRing() {
        if (mSessionId <= 0) return;
        ClearZslRing();
    }

    public long grabZslBurstSnapshot(int maxFrames, int maxAgeMs) {
        if (mSessionId <= 0) return 0L;
        return GrabZslBurstSnapshot(maxFrames, maxAgeMs);
    }

    public static boolean hasBurstClippedHighlights(long handle) {
        if (handle <= 0L) return false;
        return HasBurstClippedHighlights(handle);
    }

    public static int getBurstSnapshotFrameCount(long handle) {
        if (handle <= 0L) return 0;
        return GetBurstSnapshotFrameCount(handle);
    }

    public static void releaseBurstSnapshot(long handle) {
        if (handle > 0L) ReleaseBurstSnapshot(handle);
    }

    public static long combineBurstSnapshots(long[] handles) {
        if (handles == null || handles.length == 0) return 0L;
        return CombineBurstSnapshots(handles);
    }

    public static boolean exportBurstSnapshotFrameDngToFd(
            long handle,
            int frameIndex,
            int dngFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression)
    {
        if (handle <= 0L) return false;
        return ExportBurstSnapshotFrameDngToFd(handle, frameIndex, dngFd, orientation.value, enableCompression);
    }

    public static boolean processBurstSnapshotToFd(
            long handle,
            int scaleFactor,
            boolean hdrBracket,
            int dngFd,
            int jpegFd,
            NativeCameraBuffer.ScreenOrientation orientation,
            boolean enableCompression,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            boolean applyLut,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3,
            double[] outStats,
            MergeProgressListener listener)
    {
        if (handle <= 0L) return false;
        return ProcessBurstSnapshotToFd(
                handle, scaleFactor, hdrBracket, dngFd, jpegFd, orientation.value, enableCompression,
                cropLeft, cropTop, cropWidth, cropHeight, burnCrop,
                applyLut, curveMode, monitorAsRec709, rec709ToTarget3x3, targetToRec7093x3,
                lutSize, lutRgbData, domainMin3, domainMax3, outStats, listener);
    }

    public boolean acquireLatestRawFrame(
            ByteBuffer dstDirectBuffer,
            int[] outInts,
            float[] outFloats,
            long[] outLongs,
            boolean onlyIfNew)
    {
        return AcquireLatestRawFrame(dstDirectBuffer, outInts, outFloats, outLongs, onlyIfNew);
    }

    public void updateOrientation(NativeCameraBuffer.ScreenOrientation orientation) {
        UpdateOrientation(orientation.value);
    }

    public void setFocusPoint(PointF focusPt, PointF exposurePt) {
        SetFocusPoint(focusPt.x, focusPt.y, exposurePt.x, exposurePt.y);
    }

    public void setAutoFocus() {
        SetAutoFocus();
    }

    public void setAperture(float aperture) {
        SetLensAperture(aperture);
    }

    public void setTorch(boolean enable) {
        SetEnableTorch(enable);
    }

    public void activateCameraSettings() {
        ActivateCameraSettings();
    }

    public void streamToFile(int[] fds, int audioFd, int audioDeviceId, int numThreads) {
        StartStreamToFile(fds, audioFd, audioDeviceId, numThreads);
    }

    public boolean streamToFileWithMetadata(int[] fds, int audioFd, int audioDeviceId, int numThreads, String extraDataJson) {
        return StartStreamToFileWithMetadata(fds, audioFd, audioDeviceId, numThreads, extraDataJson);
    }

    public void adjustMemory(long maxMemoryBytes) {
        AdjustMemoryUse(maxMemoryBytes);
    }

    public void endStream() {
        EndStream();
    }

    public float getAudioLevel() {
        return GetAudioLevel();
    }

    public void setFrameRate(int frameRate) {
        SetFrameRate(frameRate);
    }

    public void setExactFrameRate(double frameRate) {
        SetExactFrameRate(frameRate);
    }

    public void setManualWhiteBalance(boolean manual, float rGain, float gGain, float bGain) {
        SetManualWhiteBalance(manual, rGain, gGain, bGain);
    }

    public void setCinemaControlSnapshot(
            boolean manualWb,
            int wbKelvin,
            float wbTint,
            float asShotR,
            float asShotG,
            float asShotB,
            float shutterAngleDeg,
            float focusDistanceDiopters,
            boolean aeLocked,
            boolean afLocked,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop)
    {
        SetCinemaControlSnapshot(
                manualWb, wbKelvin, wbTint, asShotR, asShotG, asShotB,
                shutterAngleDeg, focusDistanceDiopters, aeLocked, afLocked,
                cropLeft, cropTop, cropWidth, cropHeight, burnCrop);
    }

    public void setAutoWbRecordingLock(boolean locked) {
        SetAutoWbRecordingLock(locked);
    }

    public void setColorAdjustments(float chroma, float shadow) {
        SetColorAdjustments(chroma, shadow);
    }

    public float[] getResolvedAsShotNeutral() {
        return GetResolvedAsShotNeutral();
    }

    public void setVideoBin(boolean bin) {
        SetVideoBin(bin);
    }

    public void setVideoLosslessCompression(boolean lossless) {
        SetVideoLosslessCompression(lossless);
    }

    public void setVideoCropPercentage(int horizontal, int vertical) {
        SetVideoCropPercentage(horizontal, vertical);
    }

    public void setVideoCropRegion(int left, int top, int width, int height) {
        SetVideoCropRegion(left, top, width, height);
    }

    public VideoRecordingStats getVideoRecordingStats() {
        return GetVideoRecordingStats();
    }

    public void generateStats(NativeBitmapListener listener) {
        GenerateStats(listener);
    }

    @Override
    public void onCameraStarted() {
        mListener.onCameraStarted();
    }

    @Override
    public void onCameraDisconnected() {
        mListener.onCameraDisconnected();
    }

    @Override
    public void onCameraError(int error) {
        mListener.onCameraError(error);
    }

    @Override
    public void onCameraSessionStateChanged(int state) {
        mListener.onCameraSessionStateChanged(CameraState.FromInt(state));
    }

    @Override
    public void onCameraExposureStatus(int iso, long exposureTime) {
        mListener.onCameraExposureStatus(iso, exposureTime);
    }

    @Override
    public void onCameraAutoFocusStateChanged(int state, float focusDistance) {
        mListener.onCameraAutoFocusStateChanged(CameraFocusState.FromInt(state), focusDistance);
    }

    @Override
    public void onCameraAutoExposureStateChanged(int state) {
        mListener.onCameraAutoExposureStateChanged(CameraExposureState.FromInt(state));
    }

    @Override
    public void onCameraHdrImageCaptureFailed() {
        mListener.onCameraHdrImageCaptureFailed();
    }

    @Override
    public void onCameraHdrImageCaptureProgress(int image) {
        mListener.onCameraHdrImageCaptureProgress(image);
    }

    @Override
    public void onCameraHdrImageCaptureCompleted() {
        mListener.onCameraHdrImageCaptureCompleted();
    }

    @Override
    public void onMemoryAdjusting() {
        mListener.onMemoryAdjusting();
    }

    @Override
    public void onMemoryStable() {
        mListener.onMemoryStable();
    }

    @Override
    public void onRawPreviewFrameAvailable() {
        RawFrameAvailableListener l = mRawFrameListener;
        if (l != null) {
            l.onRawPreviewFrameAvailable();
        }
    }

    @Override
    public Bitmap onRawPreviewBitmapNeeded(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);

        mRawPreviewListener.onRawPreviewCreated(bitmap);

        return bitmap;
    }

    @Override
    public void onRawPreviewUpdated() {
        mRawPreviewListener.onRawPreviewUpdated();
    }

    public Surface prepareReusableRawPipeline(
            String cameraId,
            int width,
            int height,
            int aImageFormat,
            boolean isFrontFacing,
            int sensorOrientationDeg,
            float[] blackLevels,
            int whiteLevel,
            int cfaCode,
            int illum1,
            int illum2,
            float[] cm1,
            float[] cm2,
            float[] cal1,
            float[] cal2,
            float[] fm1,
            float[] fm2,
            float focalMm,
            float apertureF,
            long maxMemoryUsageBytes,
            boolean[] outReusedFlag)
    {
        return PrepareReusableRawPipeline(
                cameraId, width, height, aImageFormat, isFrontFacing, sensorOrientationDeg,
                blackLevels, whiteLevel, cfaCode, illum1, illum2,
                cm1, cm2, cal1, cal2, fm1, fm2,
                focalMm, apertureF, maxMemoryUsageBytes, this, outReusedFlag);
    }

    public void stopDirectRawPipeline(boolean keepReusableReader) {
        StopDirectRawPipeline(keepReusableReader);
    }

    public void pushJavaCaptureMetadata(
            long timestampNs,
            float neutralR,
            float neutralG,
            float neutralB,
            int iso,
            long exposureTimeNs,
            int exposureCompensation,
            float focusDistanceDiopters,
            float dynBl0,
            float dynBl1,
            float dynBl2,
            float dynBl3,
            int dynWhiteLevel,
            int shadingW,
            int shadingH,
            float[] shadingFloats,
            double[] noiseDoubles,
            int screenOrientation,
            int rawTypeCode,
            int faceCount,
            float[] faceRectsNorm)
    {
        PushJavaCaptureMetadata(
                timestampNs, neutralR, neutralG, neutralB, iso, exposureTimeNs,
                exposureCompensation, focusDistanceDiopters,
                dynBl0, dynBl1, dynBl2, dynBl3, dynWhiteLevel,
                shadingW, shadingH, shadingFloats, noiseDoubles,
                screenOrientation, rawTypeCode, faceCount, faceRectsNorm);
    }

    private native boolean Create();
    private native void Destroy();

    private native String GetLastError();

    private native boolean StartCapture(
            String cameraId,
            Surface previewSurface,
            boolean setupForRawPreview,
            boolean preferRaw12,
            boolean preferRaw16,
            String cameraStartupSettingsJson,
            NativeCameraSessionListener listener,
            long maxMemoryUsageBytes);

    private native boolean StartFakeCapture(
            int width,
            int height,
            double fps,
            int pixelFormatCode,
            NativeCameraSessionListener listener,
            long maxMemoryUsageBytes);
    private native boolean IsFakeCaptureActive();

    private native boolean StopCapture();
    private native boolean PauseCapture();
    private native boolean ResumeCapture();

    private native boolean SetManualExposure(int iso, long exposureTime);
    private native boolean SetAutoExposure();
    private native boolean SetExposureCompensation(float value);
    private native boolean SetAWBLock(boolean lock);
    private native boolean SetAELock(boolean lock);
    private native boolean SetOIS(boolean on);
    private native boolean SetFocusForVideo(boolean focusForVideo);
    private native boolean SetLensAperture(float lensAperture);
    private native boolean SetEnableTorch(boolean enable);
    private native boolean SetManualFocus(float focusDistance);
    private native boolean SetFocusPoint(float focusX, float focusY, float exposureX, float exposureY);
    private native boolean SetAutoFocus();
    private native boolean ActivateCameraSettings();

    private native boolean EnableRawPreview(NativeCameraRawPreviewListener listener, int previewQuality, boolean overrideWb);
    private native boolean SetRawPreviewSettings(float shadows, float contrast, float saturation, float blacks, float whitePoint, float tempOffset, float tintOfset, boolean useVideoPreview);
    private native boolean DisableRawPreview();
    private native String GetRawPreviewEstimatedSettings();

    private native boolean UpdateOrientation(int orientation);

    private native boolean StartStreamToFile(int[] videoFds, int audioFd, int audioDeviceId, int numThreads);
    private native boolean StartStreamToFileWithMetadata(int[] videoFds, int audioFd, int audioDeviceId, int numThreads, String extraDataJson);
    private native void EndStream();
    private native float GetAudioLevel();

    private native void PrepareHdrCapture(int iso, long exposure);
    private native boolean CaptureImage(long bufferHandle, int numSaveImages, String settings, String outputPath);

    private native boolean CaptureZslHdrImage(int numImages, String settings, String outputPath);
    private native boolean CaptureHdrImage(int numImages, int baseIso, long baseExposure, int hdrIso, long hdrExposure, String settings, String outputPath);

    private native NativeCameraBuffer[] GetAvailableImages();
    private native Size GetPreviewSize(int downscaleFactor);
    private native boolean CreateImagePreview(long bufferHandle, String settings, int downscaleFactor, Bitmap dst);

    private native double MeasureSharpness(long bufferHandle);

    private native float EstimateShadows(float bias);
    private native String EstimatePostProcessSettings(float shadowsBias);

    private native void SetFrameRate(int frameRate);
    private native void SetExactFrameRate(double frameRate);
    private native void SetManualWhiteBalance(boolean manual, float rGain, float gGain, float bGain);
    private native void SetCinemaControlSnapshot(
            boolean manualWb,
            int wbKelvin,
            float wbTint,
            float asShotR,
            float asShotG,
            float asShotB,
            float shutterAngleDeg,
            float focusDistanceDiopters,
            boolean aeLocked,
            boolean afLocked,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop);
    private native void SetAutoWbRecordingLock(boolean locked);
    private native float[] GetResolvedAsShotNeutral();
    private native void SetVideoCropPercentage(int horizontal, int vertical);
    private native void SetVideoCropRegion(int left, int top, int width, int height);
    private native VideoRecordingStats GetVideoRecordingStats();
    private native void SetVideoBin(boolean bin);
    private native void SetVideoLosslessCompression(boolean lossless);

    private native void AdjustMemoryUse(long maxUseBytes);

    private native boolean AcquireLatestRawFrame(
            ByteBuffer dstDirectBuffer,
            int[] outInts,
            float[] outFloats,
            long[] outLongs,
            boolean onlyIfNew);
    private native boolean CapturePhotoDngToFd(
            int dngFd,
            int screenOrientation,
            boolean enableCompression);
    private native boolean CapturePhotoDngWithLutToFd(
            int dngFd,
            int screenOrientation,
            boolean enableCompression,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3);
    private native boolean CapturePhotoWithOptionsToFds(
            int dngFd,
            int jpegFd,
            int screenOrientation,
            boolean enableCompression,
            boolean useLut,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3);
    private native boolean ProbeBurstStatsAndShifts(int frameCount, int timeoutMs, double[] outStats);
    private native boolean CaptureBurstSuperResToFd(
            int frameCount,
            int timeoutMs,
            int scaleFactor,
            int dngFd,
            int screenOrientation,
            boolean enableCompression,
            double[] outStats);
    private native boolean ProbeLinearDngAllocAndWrite(int outW, int outH, int dngFd, boolean enableCompression, double[] outStats);
    private native long CaptureBurstSnapshot(int frameCount, int timeoutMs, BurstCaptureProgressListener listener);
    private static native int GetBurstSnapshotFrameCount(long handle);
    private static native void ReleaseBurstSnapshot(long handle);
    private static native long CombineBurstSnapshots(long[] handles);
    private static native boolean ExportBurstSnapshotFrameDngToFd(
            long handle,
            int frameIndex,
            int dngFd,
            int screenOrientation,
            boolean enableCompression);
    private static native boolean ProcessBurstSnapshotToFd(
            long handle,
            int scaleFactor,
            boolean hdrBracket,
            int dngFd,
            int jpegFd,
            int screenOrientation,
            boolean enableCompression,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            boolean applyLut,
            int curveMode,
            boolean monitorAsRec709,
            float[] rec709ToTarget3x3,
            float[] targetToRec7093x3,
            int lutSize,
            float[] lutRgbData,
            float[] domainMin3,
            float[] domainMax3,
            double[] outStats,
            MergeProgressListener listener);

    private native void GenerateStats(NativeBitmapListener listener);

    private native Surface PrepareReusableRawPipeline(
            String cameraId,
            int width,
            int height,
            int aImageFormat,
            boolean isFrontFacing,
            int sensorOrientationDeg,
            float[] blackLevels,
            int whiteLevel,
            int cfaCode,
            int illum1,
            int illum2,
            float[] cm1,
            float[] cm2,
            float[] cal1,
            float[] cal2,
            float[] fm1,
            float[] fm2,
            float focalMm,
            float apertureF,
            long maxMemoryUsageBytes,
            NativeCameraSessionListener listener,
            boolean[] outReusedFlag);

    private native void StopDirectRawPipeline(boolean keepReusableReader);

    private native void SetColorAdjustments(float chroma, float shadow);
    private native void SetZslRingCapacity(int capacity);
    private native void ClearZslRing();
    private native long GrabZslBurstSnapshot(int maxFrames, int maxAgeMs);
    private static native boolean HasBurstClippedHighlights(long handle);

    private native void PushJavaCaptureMetadata(
            long timestampNs,
            float neutralR,
            float neutralG,
            float neutralB,
            int iso,
            long exposureTimeNs,
            int exposureCompensation,
            float focusDistanceDiopters,
            float dynBl0,
            float dynBl1,
            float dynBl2,
            float dynBl3,
            int dynWhiteLevel,
            int shadingW,
            int shadingH,
            float[] shadingFloats,
            double[] noiseDoubles,
            int screenOrientation,
            int rawTypeCode,
            int faceCount,
            float[] faceRectsNorm);
}
