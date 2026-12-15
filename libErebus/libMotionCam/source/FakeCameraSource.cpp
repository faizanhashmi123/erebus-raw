/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#include "motioncam/FakeCameraSource.h"
#include "motioncam/NativeBuffer.h"
#include "motioncam/Temperature.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace motioncam {

namespace {

inline float clampf(float v, float lo, float hi) {
    return std::max(lo, std::min(hi, v));
}

int alignUp(int value, int alignment) {
    return ((value + alignment - 1) / alignment) * alignment;
}

// Neutral response of our synthetic sensor under D65 (R, G, B)
constexpr float kNeutralR = 0.65f;
constexpr float kNeutralG = 1.00f;
constexpr float kNeutralB = 0.80f;

// 12 calibrated linear sRGB patches (2 rows x 6 cols)
struct PatchRgb {
    float r, g, b;
};

constexpr PatchRgb kPatches[12] = {
    // Row 0: primaries & secondaries
    {0.45f, 0.04f, 0.03f}, // Red
    {0.08f, 0.35f, 0.05f}, // Green
    {0.03f, 0.08f, 0.42f}, // Blue
    {0.05f, 0.32f, 0.38f}, // Cyan
    {0.36f, 0.06f, 0.30f}, // Magenta
    {0.58f, 0.46f, 0.04f}, // Yellow
    // Row 1: gray scale & memory colors
    {0.03f, 0.03f, 0.03f}, // Dark Charcoal (~3%)
    {0.18f, 0.18f, 0.18f}, // 18% Middle Gray
    {0.50f, 0.50f, 0.50f}, // 50% Gray
    {0.82f, 0.82f, 0.82f}, // White patch
    {0.42f, 0.22f, 0.14f}, // Warm skin tone
    {0.11f, 0.22f, 0.45f}, // Sky blue
};

cv::Mat makeMat3x3(const float v[9]) {
    cv::Mat m(3, 3, CV_32F);
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            m.at<float>(r, c) = v[r * 3 + c];
        }
    }
    return m;
}

} // namespace

FakeCameraSource::FakeCameraSource(const FakeCameraConfig& config)
    : mConfig(config)
{
    if (mConfig.width < 64) mConfig.width = 64;
    if (mConfig.height < 64) mConfig.height = 64;
    if (mConfig.width % 4 != 0) mConfig.width = (mConfig.width / 4) * 4;
    if (mConfig.height % 2 != 0) mConfig.height = (mConfig.height / 2) * 2;
    if (mConfig.fps <= 0.0) mConfig.fps = 24.0;
    if (mConfig.blackLevel.size() != 4) {
        float b = (mConfig.pixelFormat == PixelFormat::RAW16) ? 1024.0f
                : (mConfig.pixelFormat == PixelFormat::RAW12) ? 256.0f
                : 64.0f;
        mConfig.blackLevel = {b, b, b, b};
    }
    if (mConfig.whiteLevel <= static_cast<int>(mConfig.blackLevel[0])) {
        mConfig.whiteLevel = (mConfig.pixelFormat == PixelFormat::RAW16) ? 65535
                           : (mConfig.pixelFormat == PixelFormat::RAW12) ? 4095
                           : 1023;
    }

    // Precompute static test-chart Bayer u16 canvas (everything except moving bar & frame barcode)
    const size_t n = static_cast<size_t>(mConfig.width) * static_cast<size_t>(mConfig.height);
    mStaticChartTemplate.resize(n);

    const float whiteF = static_cast<float>(mConfig.whiteLevel);
    const int yRampEnd = (mConfig.height * 35) / 100;
    const int yPatchEnd = (mConfig.height * 75) / 100;
    const int yFocusEnd = (mConfig.height * 90) / 100;

    for (int y = 0; y < mConfig.height; ++y) {
        for (int x = 0; x < mConfig.width; ++x) {
            float r = 0.0f, g = 0.0f, b = 0.0f;

            if (y < yRampEnd) {
                // Smooth luminance gradient left-to-right (2% to 85% white)
                float t = static_cast<float>(x) / static_cast<float>(mConfig.width - 1);
                float lum = 0.02f + t * 0.83f;
                r = lum;
                g = lum;
                b = lum;
            } else if (y < yPatchEnd) {
                // 2 x 6 Macbeth-inspired calibrated patches with neutral surround
                int py = y - yRampEnd;
                int ph = std::max(1, yPatchEnd - yRampEnd);
                int row = (py * 2) / ph;
                int col = (x * 6) / mConfig.width;
                row = std::min(1, std::max(0, row));
                col = std::min(5, std::max(0, col));

                // Cell margins (10% dark border around each patch)
                int cellW = mConfig.width / 6;
                int cellH = ph / 2;
                int lx = x - col * cellW;
                int ly = py - row * cellH;
                bool border = (lx < cellW / 10 || lx > (cellW * 9) / 10 ||
                               ly < cellH / 10 || ly > (cellH * 9) / 10);
                if (border) {
                    r = g = b = 0.02f;
                } else {
                    const PatchRgb& p = kPatches[row * 6 + col];
                    r = p.r;
                    g = p.g;
                    b = p.b;
                }
            } else if (y < yFocusEnd) {
                // High-contrast resolution bar chart (1px, 2px, 4px bars) for focus peaking tests
                int third = mConfig.width / 3;
                int period = (x < third) ? 2 : (x < 2 * third) ? 4 : 8;
                bool hi = ((x / (period / 2)) % 2) == 0;
                float val = hi ? 0.88f : 0.04f;
                r = g = b = val;
            } else {
                // Dark baseline under moving timecode/frame indicator band
                r = g = b = 0.03f;
            }

            // Convert linear sRGB into sensor response (applying neutral sensitivity + black/white range)
            int ch = bayerChannelAt(x, y);
            float resp = (ch == 0) ? (r * kNeutralR)
                       : (ch == 2) ? (b * kNeutralB)
                       : (g * kNeutralG);

            float blk = mConfig.blackLevel[static_cast<size_t>((y & 1) * 2 + (x & 1))];
            float valF = blk + clampf(resp, 0.0f, 1.0f) * (whiteF - blk);
            int val = static_cast<int>(std::lround(valF));
            val = std::max(0, std::min(mConfig.whiteLevel, val));
            mStaticChartTemplate[static_cast<size_t>(y) * mConfig.width + x] = static_cast<uint16_t>(val);
        }
    }
}

int FakeCameraSource::bayerChannelAt(int x, int y) const {
    int px = x & 1;
    int py = y & 1;
    // Returns 0=R, 1=G, 2=B
    switch (mConfig.cfa) {
        case ColorFilterArrangment::RGGB:
            if (py == 0 && px == 0) return 0;
            if (py == 1 && px == 1) return 2;
            return 1;
        case ColorFilterArrangment::GRBG:
            if (py == 0 && px == 1) return 0;
            if (py == 1 && px == 0) return 2;
            return 1;
        case ColorFilterArrangment::GBRG:
            if (py == 1 && px == 0) return 0;
            if (py == 0 && px == 1) return 2;
            return 1;
        case ColorFilterArrangment::BGGR:
            if (py == 1 && px == 1) return 0;
            if (py == 0 && px == 0) return 2;
            return 1;
        default:
            return 1;
    }
}

int FakeCameraSource::rowStrideBytes() const {
    switch (mConfig.pixelFormat) {
        case PixelFormat::RAW10:
            return alignUp((mConfig.width * 10 + 7) / 8, 16);
        case PixelFormat::RAW12:
            return alignUp((mConfig.width * 12 + 7) / 8, 16);
        case PixelFormat::RAW16:
        default:
            return mConfig.width * 2;
    }
}

size_t FakeCameraSource::frameByteSize() const {
    return static_cast<size_t>(rowStrideBytes()) * static_cast<size_t>(mConfig.height);
}

int64_t FakeCameraSource::exposureTimeNs() const {
    double exactFps = mConfig.fps;
    if (std::abs(exactFps - 23.976) < 0.01) {
        exactFps = 24000.0 / 1001.0;
    } else if (std::abs(exactFps - 29.97) < 0.01) {
        exactFps = 30000.0 / 1001.0;
    } else if (std::abs(exactFps - 59.94) < 0.01) {
        exactFps = 60000.0 / 1001.0;
    }
    double sec = (mConfig.shutterAngleDeg / 360.0) / exactFps;
    return std::max<int64_t>(1000LL, static_cast<int64_t>(std::llround(sec * 1e9)));
}

int64_t FakeCameraSource::frameTimestampNs(int64_t frameIndex) const {
    double exactFps = mConfig.fps;
    if (std::abs(exactFps - 23.976) < 0.01) {
        exactFps = 24000.0 / 1001.0;
    }
    int64_t deltaNs = static_cast<int64_t>(std::llround((static_cast<double>(frameIndex) * 1e9) / exactFps));
    return mConfig.startTimestampNs + deltaNs;
}

RawCameraMetadata FakeCameraSource::buildCameraMetadata() const {
    RawCameraMetadata meta;
    meta.sensorArrangment = mConfig.cfa;
    meta.updateBayerOffsets(mConfig.blackLevel, static_cast<float>(mConfig.whiteLevel));

    // CIE XYZ D65 -> linear sRGB D65, pre-scaled by diag(kNeutralR, kNeutralG, kNeutralB)
    // so CM2 * XYToXYZ(D65) equals exact sensor D65 white [kNeutralR, kNeutralG, kNeutralB] per DNG spec.
    const float cm2[9] = {
        3.2404542f * kNeutralR, -1.5371385f * kNeutralR, -0.4985314f * kNeutralR,
       -0.9692660f * kNeutralG,  1.8760108f * kNeutralG,  0.0415560f * kNeutralG,
        0.0556434f * kNeutralB, -0.2040259f * kNeutralB,  1.0572252f * kNeutralB
    };
    // StandardA calibration matrix modeling warm spectral shift
    const float cm1[9] = {
        3.3500f * kNeutralR, -1.5900f * kNeutralR, -0.5100f * kNeutralR,
       -0.9500f * kNeutralG,  1.8900f * kNeutralG,  0.0300f * kNeutralG,
        0.0580f * kNeutralB, -0.2200f * kNeutralB,  1.1200f * kNeutralB
    };
    const float ident[9] = {
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };
    // ForwardMatrix: sRGB D65 -> XYZ D50 PCS (row sums == [0.96422, 1.00000, 0.82521])
    const float fm[9] = {
        0.4360747f, 0.3850649f, 0.1430804f,
        0.2225045f, 0.7168786f, 0.0606169f,
        0.0139322f, 0.0971045f, 0.7141733f
    };

    meta.colorIlluminant1 = color::StandardA;
    meta.colorIlluminant2 = color::D65;
    meta.colorMatrix1 = makeMat3x3(cm1);
    meta.colorMatrix2 = makeMat3x3(cm2);
    meta.calibrationMatrix1 = makeMat3x3(ident);
    meta.calibrationMatrix2 = makeMat3x3(ident);
    meta.forwardMatrix1 = makeMat3x3(fm);
    meta.forwardMatrix2 = makeMat3x3(fm);
    meta.apertures = {1.8f};
    meta.focalLengths = {4.73f};

    return meta;
}

RawImageMetadata FakeCameraSource::buildFrameMetadata(int64_t frameIndex) const {
    RawCameraMetadata cam = buildCameraMetadata();
    RawImageMetadata imgMeta;
    imgMeta.dynamicBlackLevel = mConfig.blackLevel;
    imgMeta.dynamicWhiteLevel = static_cast<float>(mConfig.whiteLevel);
    imgMeta.asShot = cv::Vec3f(kNeutralR, kNeutralG, kNeutralB);
    imgMeta.colorMatrix1 = cam.colorMatrix1.clone();
    imgMeta.colorMatrix2 = cam.colorMatrix2.clone();
    imgMeta.calibrationMatrix1 = cam.calibrationMatrix1.clone();
    imgMeta.calibrationMatrix2 = cam.calibrationMatrix2.clone();
    imgMeta.forwardMatrix1 = cam.forwardMatrix1.clone();
    imgMeta.forwardMatrix2 = cam.forwardMatrix2.clone();
    imgMeta.exposureTime = exposureTimeNs();
    imgMeta.iso = mConfig.iso;
    imgMeta.exposureCompensation = 0;
    imgMeta.shutterAngleDeg = static_cast<float>(mConfig.shutterAngleDeg);
    imgMeta.wbKelvin = mConfig.kelvin;
    imgMeta.wbTint = mConfig.tint;
    imgMeta.timestampNs = frameTimestampNs(frameIndex);
    imgMeta.recvdTimestampMs = imgMeta.timestampNs / 1000000LL;
    imgMeta.screenOrientation = ScreenOrientation::LANDSCAPE;
    imgMeta.rawType = RawType::ZSL;
    imgMeta.noiseProfile = {1.2e-6, 3.5e-8};
    {
        std::vector<cv::Mat> flatShadingMap;
        flatShadingMap.reserve(4);
        cv::Mat plane(24, 18, CV_32F, cv::Scalar(1.0f));
        for (int c = 0; c < 4; ++c) {
            flatShadingMap.push_back(plane.clone());
        }
        imgMeta.updateShadingMap(flatShadingMap);
    }
    return imgMeta;
}

void FakeCameraSource::renderBayerU16(int64_t frameIndex, std::vector<uint16_t>& outBayer) const {
    outBayer = mStaticChartTemplate;

    const int yBandStart = (mConfig.height * 90) / 100;
    const int yBandEnd = mConfig.height - 8;
    const int blockW = 36;
    const int span = std::max(1, mConfig.width - blockW - 16);
    const int moveX = 8 + static_cast<int>((frameIndex * 18) % span);

    const float whiteF = static_cast<float>(mConfig.whiteLevel);
    for (int y = yBandStart; y < yBandEnd; ++y) {
        for (int x = moveX; x < moveX + blockW && x < mConfig.width; ++x) {
            int ch = bayerChannelAt(x, y);
            // Bright amber-orange moving bar
            float resp = (ch == 0) ? (0.95f * kNeutralR)
                       : (ch == 1) ? (0.65f * kNeutralG)
                       : (0.10f * kNeutralB);
            float blk = mConfig.blackLevel[static_cast<size_t>((y & 1) * 2 + (x & 1))];
            int val = static_cast<int>(std::lround(blk + resp * (whiteF - blk)));
            outBayer[static_cast<size_t>(y) * mConfig.width + x] =
                static_cast<uint16_t>(std::max(0, std::min(mConfig.whiteLevel, val)));
        }
    }

    // Encode 16-bit frameIndex pattern in bottom 8 rows (each bit is a 16px-wide block)
    const int bitWidth = std::max(4, std::min(16, mConfig.width / 20));
    for (int bit = 0; bit < 16; ++bit) {
        bool isSet = ((frameIndex >> bit) & 1LL) != 0;
        if (!isSet) continue;
        int bx0 = bit * bitWidth;
        int bx1 = std::min(mConfig.width, bx0 + bitWidth - 2);
        for (int y = mConfig.height - 6; y < mConfig.height; ++y) {
            for (int x = bx0; x < bx1; ++x) {
                outBayer[static_cast<size_t>(y) * mConfig.width + x] =
                    static_cast<uint16_t>((mConfig.whiteLevel * 85) / 100);
            }
        }
    }
}

void FakeCameraSource::packBayerU16(const std::vector<uint16_t>& bayer, uint8_t* dst, int stride) const {
    for (int y = 0; y < mConfig.height; ++y) {
        uint8_t* row = dst + static_cast<size_t>(y) * static_cast<size_t>(stride);
        const uint16_t* srcRow = bayer.data() + static_cast<size_t>(y) * static_cast<size_t>(mConfig.width);

        if (mConfig.pixelFormat == PixelFormat::RAW10) {
            for (int x = 0; x < mConfig.width; x += 4) {
                uint16_t p0 = srcRow[x + 0] & 0x3FFu;
                uint16_t p1 = srcRow[x + 1] & 0x3FFu;
                uint16_t p2 = srcRow[x + 2] & 0x3FFu;
                uint16_t p3 = srcRow[x + 3] & 0x3FFu;

                uint8_t* out = row + (x / 4) * 5;
                out[0] = static_cast<uint8_t>(p0 >> 2);
                out[1] = static_cast<uint8_t>(p1 >> 2);
                out[2] = static_cast<uint8_t>(p2 >> 2);
                out[3] = static_cast<uint8_t>(p3 >> 2);
                out[4] = static_cast<uint8_t>(
                    (p0 & 0x03u) |
                    ((p1 & 0x03u) << 2) |
                    ((p2 & 0x03u) << 4) |
                    ((p3 & 0x03u) << 6));
            }
        } else if (mConfig.pixelFormat == PixelFormat::RAW12) {
            for (int x = 0; x < mConfig.width; x += 2) {
                uint16_t p0 = srcRow[x + 0] & 0xFFFu;
                uint16_t p1 = srcRow[x + 1] & 0xFFFu;
                uint8_t* out = row + (x / 2) * 3;
                out[0] = static_cast<uint8_t>(p0 >> 4);
                out[1] = static_cast<uint8_t>(p1 >> 4);
                out[2] = static_cast<uint8_t>((p0 & 0x0Fu) | ((p1 & 0x0Fu) << 4));
            }
        } else {
            // RAW16 little-endian
            for (int x = 0; x < mConfig.width; ++x) {
                uint16_t v = srcRow[x];
                row[x * 2 + 0] = static_cast<uint8_t>(v & 0xFFu);
                row[x * 2 + 1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
            }
        }
    }
}

void FakeCameraSource::fillBuffer(int64_t frameIndex, RawImageBuffer& dst) const {
    const int stride = rowStrideBytes();
    const size_t needed = frameByteSize();

    if (!dst.data || dst.data->len() < needed) {
        dst.data = std::make_unique<NativeHostBuffer>(needed);
    }

    std::vector<uint16_t> bayer;
    renderBayerU16(frameIndex, bayer);

    uint8_t* ptr = dst.data->lock(true);
    std::memset(ptr, 0, needed);
    packBayerU16(bayer, ptr, stride);
    dst.data->unlock();
    dst.data->setValidRange(0, needed);

    dst.pixelFormat = mConfig.pixelFormat;
    dst.width = mConfig.width;
    dst.height = mConfig.height;
    dst.originalWidth = mConfig.width;
    dst.originalHeight = mConfig.height;
    dst.isBinned = false;
    dst.rowStride = stride;
    dst.isCompressed = false;
    dst.compressionType = CompressionType::UNCOMPRESSED;
    dst.metadata = buildFrameMetadata(frameIndex);
}

std::shared_ptr<RawImageBuffer> FakeCameraSource::generateFrame(int64_t frameIndex) const {
    auto buf = std::make_shared<RawImageBuffer>(std::make_unique<NativeHostBuffer>(frameByteSize()));
    fillBuffer(frameIndex, *buf);
    return buf;
}

void FakeCameraSource::unpackBayerToU16(
    const RawImageBuffer& buffer,
    std::vector<uint16_t>& outPixels)
{
    outPixels.resize(static_cast<size_t>(buffer.width) * static_cast<size_t>(buffer.height));
    NativeBuffer* nb = buffer.data.get();
    if (!nb) return;

    const uint8_t* src = nb->lock(false);
    for (int y = 0; y < buffer.height; ++y) {
        const uint8_t* row = src + static_cast<size_t>(y) * static_cast<size_t>(buffer.rowStride);
        uint16_t* dstRow = outPixels.data() + static_cast<size_t>(y) * static_cast<size_t>(buffer.width);

        if (buffer.pixelFormat == PixelFormat::RAW10) {
            for (int x = 0; x < buffer.width; ++x) {
                int group = x / 4;
                int p = x & 3;
                const uint8_t* in = row + group * 5;
                dstRow[x] = static_cast<uint16_t>(
                    (static_cast<uint16_t>(in[p]) << 2) |
                    ((in[4] >> (p * 2)) & 0x03u));
            }
        } else if (buffer.pixelFormat == PixelFormat::RAW12) {
            for (int x = 0; x < buffer.width; ++x) {
                int group = x / 2;
                int p = x & 1;
                const uint8_t* in = row + group * 3;
                dstRow[x] = static_cast<uint16_t>(
                    (static_cast<uint16_t>(in[p]) << 4) |
                    ((in[2] >> (p * 4)) & 0x0Fu));
            }
        } else {
            for (int x = 0; x < buffer.width; ++x) {
                dstRow[x] = static_cast<uint16_t>(row[x * 2]) |
                            (static_cast<uint16_t>(row[x * 2 + 1]) << 8);
            }
        }
    }
    nb->unlock();
}

std::vector<int16_t> FakeCameraSource::generateSyncAudioPcm(
    int sampleRateHz,
    int channels,
    int numFramesVideo,
    double fps)
{
    double exactFps = (std::abs(fps - 23.976) < 0.01) ? (24000.0 / 1001.0) : fps;
    double durationSec = static_cast<double>(numFramesVideo) / exactFps;
    size_t audioFrames = static_cast<size_t>(std::llround(durationSec * sampleRateHz));
    std::vector<int16_t> pcm(audioFrames * static_cast<size_t>(channels), 0);

    constexpr double kTwoPi = 6.283185307179586;
    for (size_t i = 0; i < audioFrames; ++i) {
        double t = static_cast<double>(i) / sampleRateHz;
        // 1 kHz slate pip on exact 1-second boundaries (first 30ms of each second), quiet 440 Hz tone otherwise
        double frac = t - std::floor(t);
        double env = (frac < 0.03) ? 0.50 : 0.05;
        double freq = (frac < 0.03) ? 1000.0 : 440.0;
        int16_t sample = static_cast<int16_t>(std::lround(env * 32767.0 * std::sin(kTwoPi * freq * t)));
        for (int ch = 0; ch < channels; ++ch) {
            pcm[i * static_cast<size_t>(channels) + static_cast<size_t>(ch)] = sample;
        }
    }
    return pcm;
}

std::vector<SyntheticImuSample> FakeCameraSource::generateSyncImuSamples(
    int64_t startTimestampNs,
    int numFramesVideo,
    double fps,
    double imuRateHz)
{
    double exactFps = (std::abs(fps - 23.976) < 0.01) ? (24000.0 / 1001.0) : fps;
    double durationSec = static_cast<double>(numFramesVideo) / exactFps;
    size_t count = static_cast<size_t>(std::llround(durationSec * imuRateHz)) + 1;
    std::vector<SyntheticImuSample> samples;
    samples.reserve(count);

    constexpr double kTwoPi = 6.283185307179586;
    for (size_t i = 0; i < count; ++i) {
        double t = static_cast<double>(i) / imuRateHz;
        int64_t ts = startTimestampNs + static_cast<int64_t>(std::llround(t * 1e9));
        SyntheticImuSample s{};
        s.timestampNs = ts;
        s.gx = static_cast<float>(0.05 * std::sin(kTwoPi * 0.5 * t));
        s.gy = static_cast<float>(0.03 * std::cos(kTwoPi * 0.5 * t));
        s.gz = 0.01f;
        s.ax = 0.0f;
        s.ay = 0.0f;
        s.az = 9.80665f;
        samples.push_back(s);
    }
    return samples;
}

} // namespace motioncam
