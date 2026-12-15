package com.erebus.raw.processor;

import java.util.Objects;

public class NativeProcessor {
    static public void closeFd(int fd) {
        CloseFd(fd);
    }

    public boolean processInMemory(String outputPath, NativeProcessorProgressListener listener) {
        return ProcessInMemory(outputPath, listener);
    }

    public void processFile(String inputPath, String outputPath, NativeProcessorProgressListener listener) {
        ProcessFile(inputPath, outputPath, listener);
    }

    public void processRawVideo(int fds[], int numFramesToMerge, boolean correctVignette, NativeDngConverterListener listener) {
        Objects.requireNonNull(fds);

        ProcessRawVideo(fds, numFramesToMerge, correctVignette, listener);
    }

    public boolean processRawVideoRange(
            int[] fds,
            int numFramesToMerge,
            boolean correctVignette,
            boolean enableCompression,
            int fromFrame,
            int toFrame,
            NativeDngConverterListener listener)
    {
        Objects.requireNonNull(fds);
        return ProcessRawVideoRange(fds, numFramesToMerge, correctVignette, enableCompression, fromFrame, toFrame, listener);
    }

    public boolean processRawVideoWithCrop(
            int[] fds,
            int numFramesToMerge,
            boolean correctVignette,
            boolean enableCompression,
            int fromFrame,
            int toFrame,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            NativeDngConverterListener listener)
    {
        Objects.requireNonNull(fds);
        return ProcessRawVideoWithCrop(
                fds, numFramesToMerge, correctVignette, enableCompression, fromFrame, toFrame,
                cropLeft, cropTop, cropWidth, cropHeight, burnCrop, listener);
    }

    public boolean processRawVideoToMlv(
            int[] fds,
            int audioFd,
            int fromFrame,
            int toFrame,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            NativeDngConverterListener listener)
    {
        Objects.requireNonNull(fds);
        return ProcessRawVideoToMlv(
                fds, audioFd, fromFrame, toFrame,
                cropLeft, cropTop, cropWidth, cropHeight, burnCrop, listener);
    }

    public ContainerMetadata getRawVideoMetadata(int fds[]) {
        Objects.requireNonNull(fds);

        return GetRawVideoMetadata(fds);
    }

    public boolean generateRawVideoPreview(final int fd, int numPreviews, NativeBitmapListener listener) {
        return GenerateRawVideoPreview(fd, numPreviews, listener);
    }

    native boolean ProcessInMemory(String outputPath, NativeProcessorProgressListener progressListener);
    native boolean ProcessFile(String inputPath, String outputPath, NativeProcessorProgressListener progressListener);

    native boolean ProcessRawVideo(int fds[], int numFramesToMerge, boolean correctVignette, NativeDngConverterListener progressListener);
    native boolean ProcessRawVideoRange(
            int fds[],
            int numFramesToMerge,
            boolean correctVignette,
            boolean enableCompression,
            int fromFrame,
            int toFrame,
            NativeDngConverterListener progressListener);
    native boolean ProcessRawVideoWithCrop(
            int fds[],
            int numFramesToMerge,
            boolean correctVignette,
            boolean enableCompression,
            int fromFrame,
            int toFrame,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            NativeDngConverterListener progressListener);
    native boolean ProcessRawVideoToMlv(
            int fds[],
            int audioFd,
            int fromFrame,
            int toFrame,
            int cropLeft,
            int cropTop,
            int cropWidth,
            int cropHeight,
            boolean burnCrop,
            NativeDngConverterListener progressListener);
    native ContainerMetadata GetRawVideoMetadata(int fds[]);
    native boolean GenerateRawVideoPreview(int fd, int numPreviews, NativeBitmapListener listener);

    static native void CloseFd(int fd);

    native String GetLastError();
}
