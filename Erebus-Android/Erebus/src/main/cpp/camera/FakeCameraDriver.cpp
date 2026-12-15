/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#include "FakeCameraDriver.h"
#include "CameraSessionListener.h"
#include "CameraSessionState.h"
#include "RawImageConsumer.h"
#include "Logger.h"

#include <motioncam/RawBufferManager.h>
#include <motioncam/RawImageBuffer.h>

#include <chrono>
#include <cmath>
#include <ctime>

namespace motioncam {

namespace {

int64_t nowBoottimeNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

std::shared_ptr<CameraDescription> buildFakeDescription(const FakeCameraConfig& cfg, const RawCameraMetadata& camMeta) {
    auto desc = std::make_shared<CameraDescription>();
    desc->id = "fake-0";
    desc->hardwareLevel = ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL_3;
    desc->lensFacing = ACAMERA_LENS_FACING_BACK;
    desc->metadata = camMeta;
    desc->isoRange[0] = 100;
    desc->isoRange[1] = 6400;
    desc->exposureRange[0] = 10000LL;
    desc->exposureRange[1] = 1000000000LL;
    desc->minimumFocusDistance = 10.0f;
    desc->hyperFocalDistance = 0.25f;
    desc->focalLength = camMeta.focalLengths;
    desc->sensorSize = {0, 0, cfg.width, cfg.height};
    desc->sensorOrientation = 0;
    desc->availableFpsRange = {{24, 24}, {24, 30}, {30, 30}, {60, 60}};

    int32_t fmt = (cfg.pixelFormat == PixelFormat::RAW12) ? AIMAGE_FORMAT_RAW12
                : (cfg.pixelFormat == PixelFormat::RAW16) ? AIMAGE_FORMAT_RAW16
                : AIMAGE_FORMAT_RAW10;
    OutputConfiguration rawCfg{fmt, DisplayDimension(cfg.width, cfg.height)};
    desc->outputConfigs[fmt] = {rawCfg};
    return desc;
}

} // namespace

FakeCameraDriver::FakeCameraDriver()
    : mRunning(false),
      mPaused(false)
{
}

FakeCameraDriver::~FakeCameraDriver() {
    stop();
}

void FakeCameraDriver::start(
    const FakeCameraConfig& config,
    const std::shared_ptr<CameraSessionListener>& listener,
    size_t maxMemoryUsageBytes)
{
    stop();

    {
        std::lock_guard<std::mutex> lock(mConfigMutex);
        mConfig = config;
        if (mConfig.startTimestampNs <= 0) {
            mConfig.startTimestampNs = nowBoottimeNs();
        }
        mSource = std::make_unique<FakeCameraSource>(mConfig);
        mCameraDesc = buildFakeDescription(mConfig, mSource->buildCameraMetadata());
    }

    mMaxMemoryUsageBytes = maxMemoryUsageBytes;
    mListener = listener;
    mPaused = false;

    mConsumer = std::make_shared<RawImageConsumer>(mCameraDesc, mListener, mMaxMemoryUsageBytes);
    {
        std::lock_guard<std::mutex> lock(mConfigMutex);
        mConsumer->setCinemaControlSnapshot(mLastSnapshot);
    }
    mConsumer->start();

    mRunning = true;
    mWorker = std::thread(&FakeCameraDriver::runLoop, this);
}

void FakeCameraDriver::stop() {
    mRunning = false;
    if (mWorker.joinable()) {
        mWorker.join();
    }
    if (mConsumer) {
        mConsumer->stop();
        mConsumer.reset();
    }
    if (mListener) {
        mListener->onCameraStateChanged(CameraCaptureSessionState::CLOSED);
    }
}

void FakeCameraDriver::pause() {
    mPaused = true;
}

void FakeCameraDriver::resume() {
    mPaused = false;
}

void FakeCameraDriver::setFrameRate(double fps) {
    std::lock_guard<std::mutex> lock(mConfigMutex);
    mConfig.fps = std::max(1.0, fps);
    mSource = std::make_unique<FakeCameraSource>(mConfig);
}

void FakeCameraDriver::setManualExposure(int32_t iso, int64_t exposureTimeNs) {
    int64_t expNs = exposureTimeNs;
    int32_t clampedIso = iso;
    {
        std::lock_guard<std::mutex> lock(mConfigMutex);
        mConfig.iso = std::max(50, iso);
        double exactFps = mConfig.fps;
        double angle = (static_cast<double>(exposureTimeNs) / 1e9) * exactFps * 360.0;
        mConfig.shutterAngleDeg = std::max(1.0, std::min(360.0, angle));
        mSource = std::make_unique<FakeCameraSource>(mConfig);
        expNs = mSource->exposureTimeNs();
        clampedIso = mConfig.iso;
    }
    if (mListener) {
        mListener->onCameraExposureStatus(clampedIso, expNs);
    }
}

void FakeCameraDriver::setCinemaControlSnapshot(const CinemaControlSnapshot& snapshot) {
    {
        std::lock_guard<std::mutex> lock(mConfigMutex);
        mLastSnapshot = snapshot;
        bool rebuild = false;
        if (snapshot.shutterAngleDeg > 0.0f && std::abs(snapshot.shutterAngleDeg - static_cast<float>(mConfig.shutterAngleDeg)) > 0.1f) {
            mConfig.shutterAngleDeg = snapshot.shutterAngleDeg;
            rebuild = true;
        }
        if (rebuild) {
            mSource = std::make_unique<FakeCameraSource>(mConfig);
        }
    }
    if (mConsumer) {
        mConsumer->setCinemaControlSnapshot(snapshot);
    }
}

void FakeCameraDriver::setScreenOrientation(ScreenOrientation orientation) {
    mScreenOrientation.store(orientation);
}

void FakeCameraDriver::runLoop() {
    LOGI("FakeCameraDriver started: %dx%d @ %.3f fps", mConfig.width, mConfig.height, mConfig.fps);

    if (mListener) {
        mListener->onCameraStateChanged(CameraCaptureSessionState::ACTIVE);
        mListener->onCameraStarted();
    }

    int64_t frameIndex = 0;
    auto startWall = std::chrono::steady_clock::now();

    while (mRunning) {
        double fpsCopy;
        size_t neededBytes;
        int32_t isoCopy;
        int64_t expNsCopy;

        std::shared_ptr<RawImageBuffer> buf = RawBufferManager::get().dequeueUnusedBuffer();

        {
            std::lock_guard<std::mutex> lock(mConfigMutex);
            fpsCopy = mConfig.fps;
            neededBytes = mSource->frameByteSize();
            isoCopy = mConfig.iso;
            expNsCopy = mSource->exposureTimeNs();
            if (!buf) {
                buf = std::make_shared<RawImageBuffer>(std::make_unique<NativeHostBuffer>(neededBytes));
            }
            if (!mPaused) {
                mSource->fillBuffer(frameIndex, *buf);
                buf->metadata.screenOrientation = mScreenOrientation.load();
                buf->metadata.timestampNs = nowBoottimeNs();
            }
        }

        if (!mPaused && mConsumer) {
            mConsumer->injectFakeBuffer(buf);
            if (mListener && (frameIndex % 10 == 0)) {
                mListener->onCameraExposureStatus(isoCopy, expNsCopy);
            }
            ++frameIndex;
        } else if (buf) {
            RawBufferManager::get().discardBuffer(buf);
        }

        double exactFps = (std::abs(fpsCopy - 23.976) < 0.01) ? (24000.0 / 1001.0) : fpsCopy;
        auto period = std::chrono::duration_cast<std::chrono::steady_clock::duration>(
            std::chrono::duration<double>(1.0 / std::max(1.0, exactFps)));
        auto nextWake = startWall + period * frameIndex;
        auto now = std::chrono::steady_clock::now();
        if (nextWake > now) {
            std::this_thread::sleep_until(nextWake);
        }
    }

    LOGI("FakeCameraDriver stopped after %lld frames", static_cast<long long>(frameIndex));
}

} // namespace motioncam
