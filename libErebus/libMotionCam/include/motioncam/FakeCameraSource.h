/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef FakeCameraSource_h
#define FakeCameraSource_h

#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/Types.h"

#include <cstdint>
#include <memory>
#include <vector>

namespace motioncam {

struct FakeCameraConfig {
    int width = 1280;
    int height = 720;
    double fps = 24.0;
    PixelFormat pixelFormat = PixelFormat::RAW10;
    ColorFilterArrangment cfa = ColorFilterArrangment::RGGB;
    std::vector<float> blackLevel = {64.0f, 64.0f, 64.0f, 64.0f};
    int whiteLevel = 1023;
    int iso = 400;
    double shutterAngleDeg = 180.0;
    int kelvin = 5600;
    float tint = 0.0f;
    int64_t startTimestampNs = 1000000000000LL;
};

struct SyntheticImuSample {
    int64_t timestampNs;
    float gx;
    float gy;
    float gz;
    float ax;
    float ay;
    float az;
};

/**
 * Deterministic synthetic Bayer RAW camera source producing RAW10, RAW12, or RAW16 frames
 * containing a linear luminance ramp, calibrated ColorChecker-like patches, focus resolution
 * bars, and a moving frame-indexed marker + exact camera/frame metadata.
 */
class FakeCameraSource {
public:
    explicit FakeCameraSource(const FakeCameraConfig& config = FakeCameraConfig{});

    const FakeCameraConfig& config() const { return mConfig; }

    int rowStrideBytes() const;
    size_t frameByteSize() const;
    int64_t exposureTimeNs() const;
    int64_t frameTimestampNs(int64_t frameIndex) const;

    RawCameraMetadata buildCameraMetadata() const;
    RawImageMetadata buildFrameMetadata(int64_t frameIndex) const;

    std::shared_ptr<RawImageBuffer> generateFrame(int64_t frameIndex) const;
    void fillBuffer(int64_t frameIndex, RawImageBuffer& dst) const;

    static std::vector<int16_t> generateSyncAudioPcm(
        int sampleRateHz,
        int channels,
        int numFramesVideo,
        double fps);

    static std::vector<SyntheticImuSample> generateSyncImuSamples(
        int64_t startTimestampNs,
        int numFramesVideo,
        double fps,
        double imuRateHz = 200.0);

    static void unpackBayerToU16(
        const RawImageBuffer& buffer,
        std::vector<uint16_t>& outPixels);

private:
    void renderBayerU16(int64_t frameIndex, std::vector<uint16_t>& outBayer) const;
    void packBayerU16(const std::vector<uint16_t>& bayer, uint8_t* dst, int stride) const;
    int bayerChannelAt(int x, int y) const; // 0=R, 1=G, 2=B

    FakeCameraConfig mConfig;
    std::vector<uint16_t> mStaticChartTemplate; // Precomputed non-moving RGB triplet or quantized chart
};

} // namespace motioncam

#endif /* FakeCameraSource_h */
