/*
 * Copyright (C) 2022-2026 MotionCam & Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#include "AudioRecorder.h"
#include "camera/Logger.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <ctime>
#include <stdexcept>

namespace {

int64_t nowBoottimeNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

} // namespace

AudioRecorder::AudioRecorder(int audioDeviceId) :
    mRunning(false),
    mDrainRunning(false),
    mRingWriteIdx(0),
    mRingReadIdx(0),
    mRingOverflowSamples(0),
    mFirstSampleTimestampNs(0),
    mXRunCount(0),
    mPeakLevelNorm(0.0f),
    mSampleRate(0),
    mChannelCount(0),
    mAudioDeviceId(audioDeviceId)
{
}

AudioRecorder::~AudioRecorder() {
    destroy();
}

bool AudioRecorder::start(const int sampleRateHz, const int channels) {
    if(mRunning)
        return false;

    mRingBuffer.assign(kRingCapacitySamples, 0);
    mRingWriteIdx.store(0, std::memory_order_relaxed);
    mRingReadIdx.store(0, std::memory_order_relaxed);
    mRingOverflowSamples.store(0, std::memory_order_relaxed);
    mFirstSampleTimestampNs.store(0, std::memory_order_relaxed);
    mXRunCount.store(0, std::memory_order_relaxed);
    mPeakLevelNorm.store(0.0f, std::memory_order_relaxed);

    mAudioData.clear();
    // Pre-reserve 5 minutes of PCM outside the audio callback
    mAudioData.reserve(static_cast<size_t>(channels) * static_cast<size_t>(sampleRateHz) * 60u * 5u);

    oboe::AudioStreamBuilder builder;
    int deviceId = mAudioDeviceId < 0 ? oboe::kUnspecified : mAudioDeviceId;

    oboe::Result result = builder
        .setSharingMode(oboe::SharingMode::Shared)
        ->setPerformanceMode(oboe::PerformanceMode::None)
        ->setUsage(oboe::Usage::Media)
        ->setDirection(oboe::Direction::Input)
        ->setFormat(oboe::AudioFormat::I16)
        ->setChannelCount(channels)
        ->setSampleRate(sampleRateHz)
        ->setInputPreset(oboe::InputPreset::Camcorder)
        ->setDataCallback(this)
        ->setDeviceId(deviceId)
        ->openStream(mActiveAudioStream);

    if(result != oboe::Result::OK) {
        LOGE("Failed to open Oboe input stream (deviceId=%d): %s", deviceId, oboe::convertToText(result));
        return false;
    }

    mSampleRate = mActiveAudioStream->getSampleRate();
    mChannelCount = mActiveAudioStream->getChannelCount();

    mRunning.store(true, std::memory_order_release);
    mDrainRunning.store(true, std::memory_order_release);
    mCollectorThread = std::thread(&AudioRecorder::drainLoop, this);

    result = mActiveAudioStream->requestStart();
    if(result != oboe::Result::OK) {
        LOGE("Failed to start Oboe input stream: %s", oboe::convertToText(result));
        destroy();
        return false;
    }

    LOGI("AudioRecorder started: sampleRate=%d channels=%d deviceId=%d", mSampleRate, mChannelCount, deviceId);
    return true;
}

void AudioRecorder::stop() {
    destroy();
}

void AudioRecorder::destroy() {
    mRunning.store(false, std::memory_order_release);

    if(mActiveAudioStream) {
        auto xruns = mActiveAudioStream->getXRunCount();
        if (xruns) {
            mXRunCount.store(static_cast<uint32_t>(xruns.value()), std::memory_order_relaxed);
        }
        mActiveAudioStream->stop();
        mActiveAudioStream->close();
        mActiveAudioStream.reset();
    }

    mDrainRunning.store(false, std::memory_order_release);
    if(mCollectorThread.joinable()) {
        mCollectorThread.join();
    }
}

void AudioRecorder::drainLoop() {
    std::vector<int16_t> scratch(16384);

    while(mDrainRunning.load(std::memory_order_acquire) ||
          mRingReadIdx.load(std::memory_order_acquire) != mRingWriteIdx.load(std::memory_order_acquire))
    {
        const size_t r = mRingReadIdx.load(std::memory_order_relaxed);
        const size_t w = mRingWriteIdx.load(std::memory_order_acquire);
        size_t avail = w - r;

        if(avail == 0) {
            std::this_thread::sleep_for(std::chrono::milliseconds(8));
            continue;
        }

        while(avail > 0) {
            size_t chunk = std::min(avail, scratch.size());
            int maxAbs = 0;
            for(size_t i = 0; i < chunk; ++i) {
                const int16_t s = mRingBuffer[(r + i) & kRingMask];
                scratch[i] = s;
                const int a = s < 0 ? -static_cast<int>(s) : static_cast<int>(s);
                if (a > maxAbs) maxAbs = a;
            }
            const float inst = std::sqrt(std::min(1.0f, static_cast<float>(maxAbs) / 32768.0f));
            const float prev = mPeakLevelNorm.load(std::memory_order_relaxed);
            mPeakLevelNorm.store(std::max(inst, prev * 0.72f), std::memory_order_relaxed);
            mRingReadIdx.store(r + chunk, std::memory_order_release);
            mAudioData.insert(mAudioData.end(), scratch.begin(), scratch.begin() + static_cast<ptrdiff_t>(chunk));
            avail -= chunk;
            break; // recompute w/r on next iteration
        }
    }
}

const std::vector<int16_t>& AudioRecorder::getAudioData(uint32_t& outNumFrames) const {
    if(mRunning.load(std::memory_order_acquire)) {
        throw std::runtime_error("Device still running");
    }

    outNumFrames = (mChannelCount > 0)
        ? static_cast<uint32_t>(mAudioData.size() / static_cast<size_t>(mChannelCount))
        : 0u;
    return mAudioData;
}

int AudioRecorder::getSampleRate() const {
    return mSampleRate;
}

int AudioRecorder::getChannels() const {
    return mChannelCount;
}

int64_t AudioRecorder::getFirstFrameTimestampNs() const {
    return mFirstSampleTimestampNs.load(std::memory_order_acquire);
}

uint32_t AudioRecorder::getXRunCount() const {
    return mXRunCount.load(std::memory_order_acquire) + mRingOverflowSamples.load(std::memory_order_acquire);
}

oboe::DataCallbackResult AudioRecorder::onAudioReady(oboe::AudioStream* /*audioStream*/, void* audioData, int32_t numFrames) {
    if (!mRunning.load(std::memory_order_acquire)) {
        return oboe::DataCallbackResult::Stop;
    }
    if (numFrames <= 0 || audioData == nullptr) {
        return oboe::DataCallbackResult::Continue;
    }

    // Record CLOCK_BOOTTIME timestamp aligned to Camera2 SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    int64_t expectedZero = 0;
    if (mFirstSampleTimestampNs.load(std::memory_order_relaxed) == 0 && mSampleRate > 0) {
        int64_t callbackEndNs = nowBoottimeNs();
        int64_t batchDurNs = (static_cast<int64_t>(numFrames) * 1000000000LL) / mSampleRate;
        mFirstSampleTimestampNs.compare_exchange_strong(expectedZero, callbackEndNs - batchDurNs, std::memory_order_release);
    }

    const auto* src = static_cast<const int16_t*>(audioData);
    const size_t totalSamples = static_cast<size_t>(numFrames) * static_cast<size_t>(std::max(1, mChannelCount));
    const size_t w = mRingWriteIdx.load(std::memory_order_relaxed);
    const size_t r = mRingReadIdx.load(std::memory_order_acquire);
    const size_t freeSamples = kRingCapacitySamples - (w - r);

    const size_t toCopy = std::min(totalSamples, freeSamples);
    if (toCopy < totalSamples) {
        mRingOverflowSamples.fetch_add(static_cast<uint32_t>(totalSamples - toCopy), std::memory_order_relaxed);
    }

    for (size_t i = 0; i < toCopy; ++i) {
        mRingBuffer[(w + i) & kRingMask] = src[i];
    }
    mRingWriteIdx.store(w + toCopy, std::memory_order_release);

    return oboe::DataCallbackResult::Continue;
}
