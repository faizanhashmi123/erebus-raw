/*
 * Copyright (C) 2022-2026 MotionCam & Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef MOTIONCAM_ANDROID_AUDIORECORDER_H
#define MOTIONCAM_ANDROID_AUDIORECORDER_H

#include <motioncam/AudioInterface.h>

#include <atomic>
#include <oboe/Oboe.h>
#include <thread>
#include <vector>

/**
 * Lock-free Oboe audio capture using a fixed SPSC ring buffer inside the real-time
 * audio callback (zero heap allocations, zero locks) and a background drain thread.
 */
class AudioRecorder : public motioncam::AudioInterface, public oboe::AudioStreamDataCallback {
public:
    explicit AudioRecorder(int audioDeviceId);
    ~AudioRecorder() override;

    bool start(const int sampleRateHz, const int channels) override;
    void stop() override;

    int getSampleRate() const override;
    int getChannels() const override;
    int64_t getFirstFrameTimestampNs() const override;
    uint32_t getXRunCount() const override;
    float getPeakLevelNorm() const { return mPeakLevelNorm.load(std::memory_order_relaxed); }
    const std::vector<int16_t>& getAudioData(uint32_t& outNumFrames) const override;

private:
    void destroy();
    void drainLoop();

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *audioStream, void *audioData, int32_t numFrames) override;

private:
    static constexpr size_t kRingCapacitySamples = (1u << 20); // ~2 MiB (~10.9s @ 48kHz stereo)
    static constexpr size_t kRingMask = kRingCapacitySamples - 1u;

    std::shared_ptr<oboe::AudioStream> mActiveAudioStream;
    std::atomic<bool> mRunning;
    std::atomic<bool> mDrainRunning;

    std::vector<int16_t> mRingBuffer;
    std::atomic<size_t> mRingWriteIdx;
    std::atomic<size_t> mRingReadIdx;
    std::atomic<uint32_t> mRingOverflowSamples;
    std::atomic<int64_t> mFirstSampleTimestampNs;
    std::atomic<uint32_t> mXRunCount;
    std::atomic<float> mPeakLevelNorm;

    std::vector<int16_t> mAudioData;
    std::thread mCollectorThread;
    int mSampleRate;
    int mChannelCount;
    int mAudioDeviceId;
};

#endif
