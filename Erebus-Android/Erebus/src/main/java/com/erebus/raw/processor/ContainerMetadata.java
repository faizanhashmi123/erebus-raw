package com.erebus.raw.processor;

public class ContainerMetadata {
    public final float frameRate;
    public final float durationMs;
    public final int numFrames;
    public final int numSegments;
    public final int droppedFrames;
    public final int width;
    public final int height;
    public final int bitsPerPixel;
    public final int screenOrientation;

    public ContainerMetadata(float frameRate, int numFrames, int numSegments) {
        this(frameRate, 0.0f, numFrames, numSegments, 0, 0, 0, 10, 2);
    }

    public ContainerMetadata(float frameRate, float durationMs, int numFrames, int numSegments, int droppedFrames) {
        this(frameRate, durationMs, numFrames, numSegments, droppedFrames, 0, 0, 10, 2);
    }

    public ContainerMetadata(
            float frameRate,
            float durationMs,
            int numFrames,
            int numSegments,
            int droppedFrames,
            int width,
            int height,
            int bitsPerPixel,
            int screenOrientation) {
        this.frameRate = frameRate;
        this.durationMs = durationMs;
        this.numFrames = numFrames;
        this.numSegments = numSegments;
        this.droppedFrames = droppedFrames;
        this.width = width;
        this.height = height;
        this.bitsPerPixel = bitsPerPixel;
        this.screenOrientation = screenOrientation;
    }
}
