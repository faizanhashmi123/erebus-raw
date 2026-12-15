/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef MOTIONCAM_RAWPREVIEWTAP_H
#define MOTIONCAM_RAWPREVIEWTAP_H

#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/Temperature.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace motioncam {

struct RawPreviewFrameData {
    std::vector<uint8_t> bytes;
    size_t validBytes = 0;
    int width = 0;
    int height = 0;
    int rowStride = 0;
    int pixelFormatCode = 0; // 0 = RAW10, 1 = RAW12, 2 = RAW16
    int cfaPatternCode = 0;  // 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
    int sensorOrientationDeg = 0;
    int iso = 0;
    int whiteLevel = 1023;
    float blackLevel[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    float asShot[3] = {0.5f, 1.0f, 0.5f};
    float camToSrgb[9] = {
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };
    double exposureTimeSec = 0.0;
    int64_t timestampNs = 0;
    uint64_t sequence = 0;
};

namespace preview_detail {

inline bool invert3x3(const float m[9], float out[9]) {
    double a00 = m[0], a01 = m[1], a02 = m[2];
    double a10 = m[3], a11 = m[4], a12 = m[5];
    double a20 = m[6], a21 = m[7], a22 = m[8];

    double c00 = a11 * a22 - a12 * a21;
    double c01 = a12 * a20 - a10 * a22;
    double c02 = a10 * a21 - a11 * a20;

    double det = a00 * c00 + a01 * c01 + a02 * c02;
    if (std::abs(det) < 1e-8) {
        return false;
    }
    double invDet = 1.0 / det;
    out[0] = static_cast<float>(c00 * invDet);
    out[1] = static_cast<float>((a02 * a21 - a01 * a22) * invDet);
    out[2] = static_cast<float>((a01 * a12 - a02 * a11) * invDet);
    out[3] = static_cast<float>(c01 * invDet);
    out[4] = static_cast<float>((a00 * a22 - a02 * a20) * invDet);
    out[5] = static_cast<float>((a02 * a10 - a00 * a12) * invDet);
    out[6] = static_cast<float>(c02 * invDet);
    out[7] = static_cast<float>((a01 * a20 - a00 * a21) * invDet);
    out[8] = static_cast<float>((a00 * a11 - a01 * a10) * invDet);
    return true;
}

inline void mul3x3(const float a[9], const float b[9], float out[9]) {
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            out[r * 3 + c] =
                a[r * 3 + 0] * b[0 * 3 + c] +
                a[r * 3 + 1] * b[1 * 3 + c] +
                a[r * 3 + 2] * b[2 * 3 + c];
        }
    }
}

inline void extractMat3(const cv::Mat& m, float out[9], bool& valid) {
    if (m.rows == 3 && m.cols == 3 && m.type() == CV_32F) {
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                out[r * 3 + c] = m.at<float>(r, c);
            }
        }
        valid = true;
    } else {
        valid = false;
    }
}

inline float safeIlluminantKelvin(const color::Illuminant illum, const float fallbackKelvin) {
    switch (illum) {
        case color::StandardA: return 2856.0f;
        case color::StandardB: return 4874.0f;
        case color::StandardC: return 6774.0f;
        case color::D50:       return 5003.0f;
        case color::D55:       return 5503.0f;
        case color::D65:       return 6504.0f;
        case color::D75:       return 7504.0f;
        default:               return fallbackKelvin;
    }
}

inline void computeBradfordAdapt(const float srcXy[2], const float dstXy[2], float outMat[9]) {
    static constexpr float B[9] = {
         0.8951f,  0.2664f, -0.1614f,
        -0.7502f,  1.7135f,  0.0367f,
         0.0389f, -0.0685f,  1.0296f
    };
    float invB[9];
    if (!invert3x3(B, invB)) {
        outMat[0] = 1; outMat[1] = 0; outMat[2] = 0;
        outMat[3] = 0; outMat[4] = 1; outMat[5] = 0;
        outMat[6] = 0; outMat[7] = 0; outMat[8] = 1;
        return;
    }
    const float sx = srcXy[0], sy = std::max(1e-4f, srcXy[1]);
    const float dx = dstXy[0], dy = std::max(1e-4f, dstXy[1]);
    const float srcXyz[3] = { sx / sy, 1.0f, (1.0f - sx - sy) / sy };
    const float dstXyz[3] = { dx / dy, 1.0f, (1.0f - dx - dy) / dy };

    float srcCone[3], dstCone[3];
    for (int i = 0; i < 3; ++i) {
        srcCone[i] = B[i * 3 + 0] * srcXyz[0] + B[i * 3 + 1] * srcXyz[1] + B[i * 3 + 2] * srcXyz[2];
        dstCone[i] = B[i * 3 + 0] * dstXyz[0] + B[i * 3 + 1] * dstXyz[1] + B[i * 3 + 2] * dstXyz[2];
    }
    float diag[9] = {
        dstCone[0] / std::max(1e-4f, srcCone[0]), 0.0f, 0.0f,
        0.0f, dstCone[1] / std::max(1e-4f, srcCone[1]), 0.0f,
        0.0f, 0.0f, dstCone[2] / std::max(1e-4f, srcCone[2])
    };
    float tmp[9];
    mul3x3(diag, B, tmp);
    mul3x3(invB, tmp, outMat);
}

/**
 * Converts a chosen Kelvin correlated colour temperature and tint (-50..+50) into camera-space
 * AsShotNeutral [R_cam, 1.0, B_cam] using DNG mired interpolation over the sensor's
 * ColorMatrix1/2 (without double-applying CalibrationMatrix onto already-scaled ColorTransform).
 */
inline bool computeCameraAsShotFromKelvinTint(
    const RawCameraMetadata& camMeta,
    int kelvin,
    float tint,
    float outAsShot[3])
{
    float cm1[9] = {0}, cm2[9] = {0};
    bool has1 = false, has2 = false;
    extractMat3(camMeta.colorMatrix1, cm1, has1);
    extractMat3(camMeta.colorMatrix2, cm2, has2);
    if (!has1 && !has2) {
        return false;
    }
    if (!has1) { std::memcpy(cm1, cm2, sizeof(cm1)); }
    if (!has2) { std::memcpy(cm2, cm1, sizeof(cm2)); }

    float t1 = safeIlluminantKelvin(camMeta.colorIlluminant1, 2856.0f);
    float t2 = safeIlluminantKelvin(camMeta.colorIlluminant2, 6504.0f);
    if (t1 > t2) {
        std::swap(t1, t2);
        for (int i = 0; i < 9; ++i) std::swap(cm1[i], cm2[i]);
    }

    const double clampedK = std::max(1800.0, std::min(15000.0, static_cast<double>(kelvin)));
    const float clampedTint = std::max(-50.0f, std::min(50.0f, tint));
    double g;
    if (clampedK <= t1) {
        g = 1.0;
    } else if (clampedK >= t2 || std::abs(t2 - t1) < 1.0f) {
        g = 0.0;
    } else {
        double invT = 1.0 / clampedK;
        g = (invT - (1.0 / t2)) / ((1.0 / t1) - (1.0 / t2));
        g = std::max(0.0, std::min(1.0, g));
    }

    float cm[9];
    for (int i = 0; i < 9; ++i) {
        cm[i] = static_cast<float>(g * cm1[i] + (1.0 - g) * cm2[i]);
    }

    const XYCoord xy = Temperature(clampedK, static_cast<double>(clampedTint)).getXyCoord();
    const float ySafe = std::max(1e-4f, xy[1]);
    const float xyz[3] = {
        xy[0] / ySafe,
        1.0f,
        (1.0f - xy[0] - ySafe) / ySafe
    };

    float camWhite[3];
    for (int r = 0; r < 3; ++r) {
        camWhite[r] = std::max(1e-4f, cm[r * 3 + 0] * xyz[0] + cm[r * 3 + 1] * xyz[1] + cm[r * 3 + 2] * xyz[2]);
    }
    const float invG = 1.0f / std::max(1e-4f, camWhite[1]);
    outAsShot[0] = std::max(0.05f, camWhite[0] * invG);
    outAsShot[1] = 1.0f;
    outAsShot[2] = std::max(0.05f, camWhite[2] * invG);
    return true;
}

inline double computeIlluminantWeightForXy(
    const RawCameraMetadata& camMeta,
    const RawImageMetadata& frameMeta,
    const float xy[2],
    float outCm[9],
    bool& outHasCm)
{
    float cm1[9] = {0}, cm2[9] = {0};
    bool has1 = false, has2 = false;
    extractMat3(frameMeta.colorMatrix1, cm1, has1);
    if (!has1) extractMat3(camMeta.colorMatrix1, cm1, has1);
    extractMat3(frameMeta.colorMatrix2, cm2, has2);
    if (!has2) extractMat3(camMeta.colorMatrix2, cm2, has2);
    outHasCm = has1 || has2;
    if (!has1 && has2) std::memcpy(cm1, cm2, sizeof(cm1));
    if (!has2 && has1) std::memcpy(cm2, cm1, sizeof(cm2));

    float t1 = safeIlluminantKelvin(camMeta.colorIlluminant1, 2856.0f);
    float t2 = safeIlluminantKelvin(camMeta.colorIlluminant2, 6504.0f);
    if (t1 > t2) {
        std::swap(t1, t2);
        for (int i = 0; i < 9; ++i) std::swap(cm1[i], cm2[i]);
    }

    const Temperature tempObj(XYCoord{xy[0], xy[1]});
    const double t = tempObj.temperature();
    double g;
    if (t <= t1) {
        g = 1.0;
    } else if (t >= t2 || std::abs(t2 - t1) < 1.0f) {
        g = 0.0;
    } else {
        const double invT = 1.0 / t;
        g = (invT - (1.0 / t2)) / ((1.0 / t1) - (1.0 / t2));
        g = std::max(0.0, std::min(1.0, g));
    }
    if (outHasCm) {
        for (int i = 0; i < 9; ++i) {
            outCm[i] = static_cast<float>(g * cm1[i] + (1.0 - g) * cm2[i]);
        }
    }
    return g;
}

inline void solveNeutralToXy(
    const RawCameraMetadata& camMeta,
    const RawImageMetadata& frameMeta,
    const float asShot[3],
    float outXy[2],
    float outCm[9],
    bool& outHasCm,
    double& outWeight1)
{
    outXy[0] = 0.3457f;
    outXy[1] = 0.3585f;
    float cm[9] = {0};
    bool hasCm = false;
    double weight = 0.5;
    for (int iter = 0; iter < 30; ++iter) {
        weight = computeIlluminantWeightForXy(camMeta, frameMeta, outXy, cm, hasCm);
        if (!hasCm) break;
        float invCm[9];
        if (!invert3x3(cm, invCm)) break;
        const float X = invCm[0] * asShot[0] + invCm[1] * asShot[1] + invCm[2] * asShot[2];
        const float Y = invCm[3] * asShot[0] + invCm[4] * asShot[1] + invCm[5] * asShot[2];
        const float Z = invCm[6] * asShot[0] + invCm[7] * asShot[1] + invCm[8] * asShot[2];
        const float sum = X + Y + Z;
        if (sum <= 1e-5f) break;
        const float nx = std::max(0.15f, std::min(0.70f, X / sum));
        const float ny = std::max(0.15f, std::min(0.70f, Y / sum));
        const float diff = std::abs(nx - outXy[0]) + std::abs(ny - outXy[1]);
        outXy[0] = nx;
        outXy[1] = ny;
        if (diff < 1e-6f) break;
    }
    weight = computeIlluminantWeightForXy(camMeta, frameMeta, outXy, outCm, outHasCm);
    outWeight1 = weight;
}

inline void computeCamToSrgb(
    const RawCameraMetadata& camMeta,
    const RawImageMetadata& frameMeta,
    const float asShot[3],
    float outMat[9])
{
    // CIE XYZ (D50 PCS) -> Linear sRGB (Bradford adapted)
    static constexpr float kXyzD50ToSrgb[9] = {
         3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f,  1.9161415f,  0.0334540f,
         0.0719453f, -0.2289914f,  1.4052427f
    };
    static constexpr float kD50Xyz[3] = { 0.96422f, 1.00000f, 0.82521f };

    float whiteXy[2] = { 0.3457f, 0.3585f };
    float cm[9] = {0};
    bool hasCm = false;
    double g = 0.5;
    solveNeutralToXy(camMeta, frameMeta, asShot, whiteXy, cm, hasCm, g);

    float fm1[9] = {0}, fm2[9] = {0};
    bool hasFm1 = false, hasFm2 = false;
    extractMat3(frameMeta.forwardMatrix1, fm1, hasFm1);
    if (!hasFm1) extractMat3(camMeta.forwardMatrix1, fm1, hasFm1);
    extractMat3(frameMeta.forwardMatrix2, fm2, hasFm2);
    if (!hasFm2) extractMat3(camMeta.forwardMatrix2, fm2, hasFm2);

    if (hasFm1 || hasFm2) {
        if (!hasFm1) std::memcpy(fm1, fm2, sizeof(fm1));
        if (!hasFm2) std::memcpy(fm2, fm1, sizeof(fm2));
        float t1 = safeIlluminantKelvin(camMeta.colorIlluminant1, 2856.0f);
        float t2 = safeIlluminantKelvin(camMeta.colorIlluminant2, 6504.0f);
        if (t1 > t2) {
            for (int i = 0; i < 9; ++i) std::swap(fm1[i], fm2[i]);
        }
        float fm[9];
        for (int i = 0; i < 9; ++i) {
            fm[i] = static_cast<float>(g * fm1[i] + (1.0 - g) * fm2[i]);
        }
        float invTest[9];
        if (invert3x3(fm, invTest)) {
            // Normalize ForwardMatrix columns/rows to map balanced white [1,1,1] to exact D50 PCS XYZ
            for (int r = 0; r < 3; ++r) {
                const float wSum = fm[r * 3 + 0] + fm[r * 3 + 1] + fm[r * 3 + 2];
                if (std::abs(wSum) > 1e-4f) {
                    const float s = kD50Xyz[r] / wSum;
                    fm[r * 3 + 0] *= s;
                    fm[r * 3 + 1] *= s;
                    fm[r * 3 + 2] *= s;
                }
            }
            mul3x3(kXyzD50ToSrgb, fm, outMat);
            return;
        }
    }

    float camToXyz[9];
    if (hasCm && invert3x3(cm, camToXyz)) {
        // Unbalanced sensor RGB = diag(asShot) * balanced RGB -> convert balanced RGB cleanly to XYZ -> adapt to D50
        float diagAsShot[9] = {
            std::max(1e-4f, asShot[0]), 0.0f, 0.0f,
            0.0f, std::max(1e-4f, asShot[1]), 0.0f,
            0.0f, 0.0f, std::max(1e-4f, asShot[2])
        };
        float balancedCamToXyz[9];
        mul3x3(camToXyz, diagAsShot, balancedCamToXyz);

        float whiteXyz[3] = {
            balancedCamToXyz[0] + balancedCamToXyz[1] + balancedCamToXyz[2],
            balancedCamToXyz[3] + balancedCamToXyz[4] + balancedCamToXyz[5],
            balancedCamToXyz[6] + balancedCamToXyz[7] + balancedCamToXyz[8]
        };
        float xyzSum = whiteXyz[0] + whiteXyz[1] + whiteXyz[2];
        float adapt[9] = {1,0,0, 0,1,0, 0,0,1};
        if (xyzSum > 1e-4f) {
            float srcXy[2] = { whiteXyz[0] / xyzSum, whiteXyz[1] / xyzSum };
            float dstD50[2] = { 0.3457f, 0.3585f };
            computeBradfordAdapt(srcXy, dstD50, adapt);
        }
        float adaptedCamToXyz[9];
        mul3x3(adapt, balancedCamToXyz, adaptedCamToXyz);
        mul3x3(kXyzD50ToSrgb, adaptedCamToXyz, outMat);

        // Normalize rows so neutral balanced camera RGB (1, 1, 1) renders neutral white
        for (int r = 0; r < 3; ++r) {
            float sum = outMat[r * 3 + 0] + outMat[r * 3 + 1] + outMat[r * 3 + 2];
            if (std::abs(sum) > 1e-4f) {
                outMat[r * 3 + 0] /= sum;
                outMat[r * 3 + 1] /= sum;
                outMat[r * 3 + 2] /= sum;
            }
        }
        return;
    }

    // Fallback identity
    outMat[0] = 1.0f; outMat[1] = 0.0f; outMat[2] = 0.0f;
    outMat[3] = 0.0f; outMat[4] = 1.0f; outMat[5] = 0.0f;
    outMat[6] = 0.0f; outMat[7] = 0.0f; outMat[8] = 1.0f;
}

} // namespace preview_detail

/**
 * Lock-free 3-slot triple buffer for passing live RAW frames from RawImageConsumer
 * directly into the OpenGL ES 3.0 texture uploader without blocking recording or allocating per frame.
 * Single producer (camera consumer thread), single consumer (GL render thread).
 */
class RawPreviewTripleBuffer {
public:
    RawPreviewTripleBuffer() = default;

    void publish(
        const RawImageBuffer& buffer,
        const RawCameraMetadata& camMeta,
        int sensorOrientationDeg)
    {
        if (!buffer.data || buffer.width <= 0 || buffer.height <= 0 || buffer.rowStride <= 0) {
            return;
        }
        const size_t copyBytes = static_cast<size_t>(buffer.rowStride) * static_cast<size_t>(buffer.height);
        auto& dst = mSlots[mWriteIdx];
        if (dst.bytes.size() < copyBytes) {
            dst.bytes.resize(copyBytes);
        }

        const uint8_t* srcPtr = const_cast<RawImageBuffer&>(buffer).data->lock(false);
        if (srcPtr && const_cast<RawImageBuffer&>(buffer).data->len() >= copyBytes) {
            std::memcpy(dst.bytes.data(), srcPtr, copyBytes);
            dst.validBytes = copyBytes;
        } else {
            const_cast<RawImageBuffer&>(buffer).data->unlock();
            return;
        }
        const_cast<RawImageBuffer&>(buffer).data->unlock();

        dst.width = buffer.width;
        dst.height = buffer.height;
        dst.rowStride = buffer.rowStride;
        dst.pixelFormatCode = (buffer.pixelFormat == PixelFormat::RAW12) ? 1
                            : (buffer.pixelFormat == PixelFormat::RAW16) ? 2
                            : 0;
        dst.cfaPatternCode = static_cast<int>(camMeta.sensorArrangment);
        if (dst.cfaPatternCode < 0 || dst.cfaPatternCode > 3) {
            dst.cfaPatternCode = 0;
        }
        dst.sensorOrientationDeg = sensorOrientationDeg;
        dst.iso = buffer.metadata.iso;
        dst.exposureTimeSec = static_cast<double>(buffer.metadata.exposureTime) / 1e9;
        dst.timestampNs = buffer.metadata.timestampNs;

        const float wl = camMeta.getWhiteLevel(buffer.metadata);
        dst.whiteLevel = wl > 0.0f ? static_cast<int>(std::lround(wl))
                       : (dst.pixelFormatCode == 1 ? 4095 : dst.pixelFormatCode == 2 ? 65535 : 1023);

        const auto& bl = camMeta.getBlackLevel(buffer.metadata);
        if (bl.size() >= 4) {
            for (int i = 0; i < 4; ++i) dst.blackLevel[i] = bl[i];
        } else {
            for (int i = 0; i < 4; ++i) dst.blackLevel[i] = 0.0f;
        }

        for (int i = 0; i < 3; ++i) {
            dst.asShot[i] = (buffer.metadata.asShot[i] > 1e-4f) ? buffer.metadata.asShot[i] : 1.0f;
        }
        preview_detail::computeCamToSrgb(camMeta, buffer.metadata, dst.asShot, dst.camToSrgb);
        dst.sequence = ++mSeq;

        const int prev = mShared.exchange(0x4 | mWriteIdx, std::memory_order_acq_rel);
        mWriteIdx = prev & 0x3;
    }

    template <typename Fn>
    bool consumeLatest(Fn&& readerFn, bool onlyIfNew) {
        const int state = mShared.load(std::memory_order_acquire);
        const bool hasNew = (state & 0x4) != 0;
        if (onlyIfNew && !hasNew) {
            return false;
        }
        if (hasNew) {
            const int prev = mShared.exchange(mReadIdx, std::memory_order_acq_rel);
            mReadIdx = prev & 0x3;
        }
        const auto& frame = mSlots[mReadIdx];
        if (frame.validBytes == 0 || frame.width <= 0 || frame.height <= 0) {
            return false;
        }
        readerFn(frame);
        return true;
    }

    uint64_t latestSequence() const {
        return mSeq.load(std::memory_order_acquire);
    }

private:
    std::array<RawPreviewFrameData, 3> mSlots;
    int mWriteIdx = 0;
    int mReadIdx = 2;
    std::atomic<int> mShared{1};
    std::atomic<uint64_t> mSeq{0};
};

} // namespace motioncam

#endif // MOTIONCAM_RAWPREVIEWTAP_H
