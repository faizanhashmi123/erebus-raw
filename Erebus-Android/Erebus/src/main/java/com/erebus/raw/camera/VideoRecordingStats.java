package com.erebus.raw.camera;

public class VideoRecordingStats {
    public final float fps;
    public final float memoryUse;
    public final long size;
    public final int droppedFrames;
    public final int writtenFrames;
    public final boolean writeError;

    public VideoRecordingStats(float memoryUse, float fps, long size) {
        this(memoryUse, fps, size, 0, 0, false);
    }

    public VideoRecordingStats(float memoryUse, float fps, long size, int droppedFrames, int writtenFrames) {
        this(memoryUse, fps, size, droppedFrames, writtenFrames, false);
    }

    public VideoRecordingStats(float memoryUse, float fps, long size, int droppedFrames, int writtenFrames, boolean writeError) {
        this.memoryUse = memoryUse;
        this.fps = fps;
        this.size = size;
        this.droppedFrames = droppedFrames;
        this.writtenFrames = writtenFrames;
        this.writeError = writeError;
    }
}
