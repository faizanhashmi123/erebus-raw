/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#include "motioncam/SuperResEngine.h"
#include "motioncam/CurveAndLutMath.h"
#include "motioncam/FakeCameraSource.h"
#include "motioncam/ImageProcessor.h"
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <limits>
#include <thread>

namespace motioncam {

    namespace {
        inline float clampf(float v, float lo, float hi) {
            return std::max(lo, std::min(hi, v));
        }

        inline int cfaAtPhase(ColorFilterArrangment cfa, int oddX, int oddY) {
            // 0=R, 1=G, 2=B
            switch (cfa) {
                case ColorFilterArrangment::RGGB:
                    return oddY == 0 ? (oddX == 0 ? 0 : 1) : (oddX == 0 ? 1 : 2);
                case ColorFilterArrangment::GRBG:
                    return oddY == 0 ? (oddX == 0 ? 1 : 0) : (oddX == 0 ? 2 : 1);
                case ColorFilterArrangment::GBRG:
                    return oddY == 0 ? (oddX == 0 ? 1 : 2) : (oddX == 0 ? 0 : 1);
                case ColorFilterArrangment::BGGR:
                default:
                    return oddY == 0 ? (oddX == 0 ? 2 : 1) : (oddX == 0 ? 1 : 0);
            }
        }

        void downsample2x(const float* src, int sw, int sh, std::vector<float>& dst, int& dw, int& dh) {
            dw = std::max(1, sw / 2);
            dh = std::max(1, sh / 2);
            dst.resize(static_cast<size_t>(dw) * static_cast<size_t>(dh));
            for (int y = 0; y < dh; ++y) {
                const int sy = std::min(sh - 2, y * 2);
                const float* r0 = src + static_cast<size_t>(sy) * static_cast<size_t>(sw);
                const float* r1 = src + static_cast<size_t>(sy + 1) * static_cast<size_t>(sw);
                float* out = dst.data() + static_cast<size_t>(y) * static_cast<size_t>(dw);
                for (int x = 0; x < dw; ++x) {
                    const int sx = std::min(sw - 2, x * 2);
                    out[x] = 0.25f * (r0[sx] + r0[sx + 1] + r1[sx] + r1[sx + 1]);
                }
            }
        }

        inline float quadSymFitOffset(float fm, float f0, float fp) {
            const float denom = 2.0f * (fm - 2.0f * f0 + fp);
            if (denom <= 1e-9f) return 0.0f;
            return clampf((fm - fp) / denom, -0.5f, 0.5f);
        }

        // Fast row-range RAW10 / RAW12 / RAW16 unpacker (zero full-frame copies during banded merges)
        bool unpackRowsToU16(
                const RawImageBuffer& buf,
                int rowStart,
                int rowCount,
                std::vector<uint16_t>& outRows)
        {
            if (buf.width <= 0 || buf.height <= 0 || !buf.data || rowCount <= 0) return false;
            const int r0 = std::max(0, rowStart);
            const int r1 = std::min(buf.height, rowStart + rowCount);
            if (r1 <= r0) return false;

            const int w = buf.width;
            const int cnt = r1 - r0;
            outRows.resize(static_cast<size_t>(cnt) * static_cast<size_t>(w));

            NativeBuffer* nb = buf.data.get();
            const uint8_t* src = nb->lock(false);
            if (!src) {
                nb->unlock();
                return false;
            }

            for (int i = 0; i < cnt; ++i) {
                const uint8_t* row = src + static_cast<size_t>(r0 + i) * static_cast<size_t>(buf.rowStride);
                uint16_t* dstRow = outRows.data() + static_cast<size_t>(i) * static_cast<size_t>(w);

                if (buf.pixelFormat == PixelFormat::RAW10) {
                    const int groups = w / 4;
                    int x = 0;
                    const uint8_t* in = row;
                    for (int g = 0; g < groups; ++g, in += 5, x += 4) {
                        const uint8_t lsb = in[4];
                        dstRow[x + 0] = static_cast<uint16_t>((static_cast<uint16_t>(in[0]) << 2) | (lsb & 0x03u));
                        dstRow[x + 1] = static_cast<uint16_t>((static_cast<uint16_t>(in[1]) << 2) | ((lsb >> 2) & 0x03u));
                        dstRow[x + 2] = static_cast<uint16_t>((static_cast<uint16_t>(in[2]) << 2) | ((lsb >> 4) & 0x03u));
                        dstRow[x + 3] = static_cast<uint16_t>((static_cast<uint16_t>(in[3]) << 2) | ((lsb >> 6) & 0x03u));
                    }
                    for (; x < w; ++x) {
                        const int group = x / 4;
                        const int p = x & 3;
                        const uint8_t* gIn = row + group * 5;
                        dstRow[x] = static_cast<uint16_t>((static_cast<uint16_t>(gIn[p]) << 2) | ((gIn[4] >> (p * 2)) & 0x03u));
                    }
                } else if (buf.pixelFormat == PixelFormat::RAW12) {
                    const int groups = w / 2;
                    int x = 0;
                    const uint8_t* in = row;
                    for (int g = 0; g < groups; ++g, in += 3, x += 2) {
                        const uint8_t lsb = in[2];
                        dstRow[x + 0] = static_cast<uint16_t>((static_cast<uint16_t>(in[0]) << 4) | (lsb & 0x0Fu));
                        dstRow[x + 1] = static_cast<uint16_t>((static_cast<uint16_t>(in[1]) << 4) | ((lsb >> 4) & 0x0Fu));
                    }
                    for (; x < w; ++x) {
                        const int group = x / 2;
                        const int p = x & 1;
                        const uint8_t* gIn = row + group * 3;
                        dstRow[x] = static_cast<uint16_t>((static_cast<uint16_t>(gIn[p]) << 4) | ((gIn[2] >> (p * 4)) & 0x0Fu));
                    }
                } else {
                    for (int x = 0; x < w; ++x) {
                        dstRow[x] = static_cast<uint16_t>(row[x * 2]) |
                                    (static_cast<uint16_t>(row[x * 2 + 1]) << 8);
                    }
                }
            }
            nb->unlock();
            return true;
        }

        // Fast sharpness score computed directly over ROI rows without allocating full-frame u16!
        double computeBufferSharpnessFast(const RawImageBuffer& buf) {
            if (buf.width < 32 || buf.height < 32 || !buf.data) return 0.0;
            const int w = buf.width;
            const int h = buf.height;
            const int y0 = (h / 5) & ~1;
            const int y1 = (h - y0 - 4) & ~1;
            if (y1 <= y0) return 0.0;

            std::vector<uint16_t> roi;
            if (!unpackRowsToU16(buf, y0, y1 - y0 + 2, roi)) return 0.0;
            const int x0 = (w / 5) & ~1;
            const int x1 = (w - x0 - 4) & ~1;
            const int roiH = y1 - y0;

            double sumEnergy = 0.0;
            int64_t count = 0;
            for (int ry = 0; ry < roiH; ry += 4) {
                const uint16_t* r0 = roi.data() + static_cast<size_t>(ry) * w;
                const uint16_t* r2 = roi.data() + static_cast<size_t>(ry + 2) * w;
                for (int x = x0; x < x1; x += 4) {
                    const double g00 = static_cast<double>(r0[x]) + static_cast<double>(r0[x + 1]);
                    const double gx = static_cast<double>(r0[x + 2]) + static_cast<double>(r0[x + 3]) - g00;
                    const double gy = static_cast<double>(r2[x]) + static_cast<double>(r2[x + 1]) - g00;
                    sumEnergy += gx * gx + gy * gy;
                    ++count;
                }
            }
            return count > 0 ? (sumEnergy / static_cast<double>(count)) : 0.0;
        }

        // Extract normalized half-res green plane directly from packed RAW frame (minimal temp memory!)
        std::vector<float> extractGreenHalfResFromBuffer(
                const RawImageBuffer& buf,
                const RawCameraMetadata& camMeta,
                int& outGw,
                int& outGh)
        {
            outGw = buf.width / 2;
            outGh = buf.height / 2;
            std::vector<float> gPlane(static_cast<size_t>(outGw) * static_cast<size_t>(outGh), 0.0f);
            if (outGw < 8 || outGh < 8 || !buf.data) return gPlane;

            const auto& blVec = camMeta.getBlackLevel(buf.metadata);
            const float bl0 = blVec.empty() ? 0.0f : blVec[0];
            const float wl = static_cast<float>(std::max<int>(1, camMeta.getWhiteLevel(buf.metadata)));
            const float invDenom = 1.0f / std::max(1.0f, wl - bl0);

            const int p00 = cfaAtPhase(camMeta.sensorArrangment, 0, 0);
            const bool gOnDiag00 = (p00 == 1);

            std::vector<uint16_t> twoRows;
            for (int gy = 0; gy < outGh; ++gy) {
                if (!unpackRowsToU16(buf, gy * 2, 2, twoRows)) continue;
                const uint16_t* row0 = twoRows.data();
                const uint16_t* row1 = twoRows.data() + buf.width;
                float* dst = gPlane.data() + static_cast<size_t>(gy) * static_cast<size_t>(outGw);
                for (int gx = 0; gx < outGw; ++gx) {
                    const int bx = gx * 2;
                    const float gSum = gOnDiag00
                            ? (static_cast<float>(row0[bx]) + static_cast<float>(row1[bx + 1]))
                            : (static_cast<float>(row0[bx + 1]) + static_cast<float>(row1[bx]));
                    dst[gx] = clampf((0.5f * gSum - bl0) * invDenom, 0.0f, 1.0f);
                }
            }
            return gPlane;
        }

        inline float srgbEncode01(float lin) {
            const float c = clampf(lin, 0.0f, 1.0f);
            return (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(std::max(c, 1e-6f), 1.0f / 2.4f) - 0.055f);
        }

        inline float srgbDecode01(float srgb) {
            const float c = clampf(srgb, 0.0f, 1.0f);
            return (c <= 0.04045f) ? (c / 12.92f) : std::pow((c + 0.055f) / 1.055f, 2.4f);
        }

        void edgeDirectedDemosaicBayerNorm(
                const float* bayer,
                int w,
                int h,
                ColorFilterArrangment cfa,
                cv::Mat& outCamRgb32f,
                cv::Mat& outGrad32fc3)
        {
            outCamRgb32f = cv::Mat(h, w, CV_32FC3);
            outGrad32fc3 = cv::Mat(h, w, CV_32FC3);
            if (!bayer || w < 4 || h < 4) {
                outCamRgb32f.setTo(0);
                outGrad32fc3.setTo(0);
                return;
            }
            auto atB = [&](int y, int x) -> float {
                const int cy = std::max(0, std::min(h - 1, y));
                const int cx = std::max(0, std::min(w - 1, x));
                return bayer[static_cast<size_t>(cy) * static_cast<size_t>(w) + static_cast<size_t>(cx)];
            };

            // 1. Edge-directed green interpolation (Hamilton-Adams)
            std::vector<float> green(static_cast<size_t>(w) * static_cast<size_t>(h), 0.0f);
            for (int y = 0; y < h; ++y) {
                const int oy = y & 1;
                float* gRow = green.data() + static_cast<size_t>(y) * static_cast<size_t>(w);
                for (int x = 0; x < w; ++x) {
                    if (cfaAtPhase(cfa, x & 1, oy) == 1) {
                        gRow[x] = atB(y, x);
                    } else {
                        const float c0 = atB(y, x);
                        const float gl = atB(y, x - 1), gr = atB(y, x + 1);
                        const float gu = atB(y - 1, x), gd = atB(y + 1, x);
                        const float cl2 = atB(y, x - 2), cr2 = atB(y, x + 2);
                        const float cu2 = atB(y - 2, x), cd2 = atB(y + 2, x);
                        const float dh = std::abs(gl - gr) + std::abs(2.0f * c0 - cl2 - cr2);
                        const float dv = std::abs(gu - gd) + std::abs(2.0f * c0 - cu2 - cd2);
                        const float gh = 0.5f * (gl + gr) + 0.25f * (2.0f * c0 - cl2 - cr2);
                        const float gv = 0.5f * (gu + gd) + 0.25f * (2.0f * c0 - cu2 - cd2);
                        float gVal;
                        if (dh < dv * 0.85f) gVal = gh;
                        else if (dv < dh * 0.85f) gVal = gv;
                        else gVal = 0.5f * (gh + gv);
                        gRow[x] = clampf(gVal, 0.0f, 1.0f);
                    }
                }
            }

            // 2. Green-guided R/B color-difference interpolation (zero zippering across edges)
            auto atG = [&](int y, int x) -> float {
                const int cy = std::max(0, std::min(h - 1, y));
                const int cx = std::max(0, std::min(w - 1, x));
                return green[static_cast<size_t>(cy) * static_cast<size_t>(w) + static_cast<size_t>(cx)];
            };
            for (int y = 0; y < h; ++y) {
                const int oy = y & 1;
                cv::Vec3f* dRow = outCamRgb32f.ptr<cv::Vec3f>(y);
                for (int x = 0; x < w; ++x) {
                    const int ox = x & 1;
                    const int cfaC = cfaAtPhase(cfa, ox, oy);
                    const float g = atG(y, x);
                    float r = g, b = g;
                    if (cfaC == 0) {
                        r = atB(y, x);
                        const float db = 0.25f * (
                            (atB(y - 1, x - 1) - atG(y - 1, x - 1)) +
                            (atB(y - 1, x + 1) - atG(y - 1, x + 1)) +
                            (atB(y + 1, x - 1) - atG(y + 1, x - 1)) +
                            (atB(y + 1, x + 1) - atG(y + 1, x + 1)));
                        b = clampf(g + db, 0.0f, 1.0f);
                    } else if (cfaC == 2) {
                        b = atB(y, x);
                        const float dr = 0.25f * (
                            (atB(y - 1, x - 1) - atG(y - 1, x - 1)) +
                            (atB(y - 1, x + 1) - atG(y - 1, x + 1)) +
                            (atB(y + 1, x - 1) - atG(y + 1, x - 1)) +
                            (atB(y + 1, x + 1) - atG(y + 1, x + 1)));
                        r = clampf(g + dr, 0.0f, 1.0f);
                    } else {
                        const int cfaH = cfaAtPhase(cfa, ox ^ 1, oy);
                        const float dH = 0.5f * ((atB(y, x - 1) - atG(y, x - 1)) + (atB(y, x + 1) - atG(y, x + 1)));
                        const float dV = 0.5f * ((atB(y - 1, x) - atG(y - 1, x)) + (atB(y + 1, x) - atG(y + 1, x)));
                        if (cfaH == 0) {
                            r = clampf(g + dH, 0.0f, 1.0f);
                            b = clampf(g + dV, 0.0f, 1.0f);
                        } else {
                            b = clampf(g + dH, 0.0f, 1.0f);
                            r = clampf(g + dV, 0.0f, 1.0f);
                        }
                    }
                    dRow[x] = cv::Vec3f(r, g, b);
                }
            }

            // 3. Gradient orientation + normalized edge strength on luma for anisotropic 2x kernel
            for (int y = 0; y < h; ++y) {
                const int ym = std::max(0, y - 1);
                const int yp = std::min(h - 1, y + 1);
                const cv::Vec3f* rm = outCamRgb32f.ptr<cv::Vec3f>(ym);
                const cv::Vec3f* r0 = outCamRgb32f.ptr<cv::Vec3f>(y);
                const cv::Vec3f* rp = outCamRgb32f.ptr<cv::Vec3f>(yp);
                cv::Vec3f* gOut = outGrad32fc3.ptr<cv::Vec3f>(y);
                for (int x = 0; x < w; ++x) {
                    const int xm = std::max(0, x - 1);
                    const int xp = std::min(w - 1, x + 1);
                    auto lum = [](const cv::Vec3f& v) -> float {
                        return 0.25f * v[0] + 0.50f * v[1] + 0.25f * v[2];
                    };
                    const float gx = 0.5f * (lum(r0[xp]) - lum(r0[xm]));
                    const float gy = 0.5f * (lum(rp[x]) - lum(rm[x]));
                    const float mag = std::sqrt(gx * gx + gy * gy);
                    const float inv = (mag > 1e-5f) ? (1.0f / mag) : 0.0f;
                    const float edgeStr = clampf((mag - 0.015f) / 0.08f, 0.0f, 1.0f);
                    gOut[x] = cv::Vec3f(gx * inv, gy * inv, edgeStr);
                }
            }
        }

        // Phase 3: Hasinoff/Mertens 2-Exposure Laplacian Pyramid Exposure Fusion + Camera2 Hardware Face Lift.
        // Inputs:
        //   hdrLum   (CV_32FC1, size fH x fW): unbaked merged linear scene luminance [0 .. hiScale]
        //   linear16 (CV_16UC3, size outH x outW): untouched linear HDR RGB scaled by 1/hiScale
        // Output:
        //   outBgr8  (CV_8UC3, size outH x outW): natural sRGB finished frame preserving exact WB/skin chroma
        void buildLaplacianHdrFinishedBgr8(
                const cv::Mat& hdrLum,
                const cv::Mat& linear16,
                float hiScale,
                const std::vector<cv::Vec4f>& faceRectsNorm,
                cv::Mat& outBgr8)
        {
            const int fW = hdrLum.cols;
            const int fH = hdrLum.rows;
            const int outW = linear16.cols;
            const int outH = linear16.rows;
            if (fW < 16 || fH < 16 || outW < 16 || outH < 16) return;

            // 1. Sample scene luminance percentiles (p10, p50, p99) + median luminance inside Camera2 face rects
            std::vector<float> sceneSamples;
            sceneSamples.reserve(16384);
            const int sStepY = std::max(1, fH / 96);
            const int sStepX = std::max(1, fW / 128);
            for (int y = 0; y < fH; y += sStepY) {
                const float* row = hdrLum.ptr<float>(y);
                for (int x = 0; x < fW; x += sStepX) {
                    const float v = row[x];
                    if (v > 0.0f) sceneSamples.push_back(v);
                }
            }
            float p10 = 0.03f, p50 = 0.20f, p99 = 1.0f;
            if (!sceneSamples.empty()) {
                std::sort(sceneSamples.begin(), sceneSamples.end());
                p10 = sceneSamples[(sceneSamples.size() * 10) / 100];
                p50 = sceneSamples[(sceneSamples.size() * 50) / 100];
                p99 = sceneSamples[(sceneSamples.size() * 99) / 100];
            }

            float faceMedLum = -1.0f;
            if (!faceRectsNorm.empty()) {
                std::vector<float> faceSamples;
                faceSamples.reserve(4096);
                for (const auto& fr : faceRectsNorm) {
                    const float fw = fr[2] - fr[0];
                    const float fh = fr[3] - fr[1];
                    if (fw <= 0.01f || fh <= 0.01f) continue;
                    // Inset 15% from bounds so background bright bulbs/ceilings near hair don't skew face metering
                    const int x0 = std::max(0, static_cast<int>(std::floor((fr[0] + 0.15f * fw) * fW)));
                    const int x1 = std::min(fW, static_cast<int>(std::ceil((fr[2] - 0.15f * fw) * fW)));
                    const int y0 = std::max(0, static_cast<int>(std::floor((fr[1] + 0.15f * fh) * fH)));
                    const int y1 = std::min(fH, static_cast<int>(std::ceil((fr[3] - 0.15f * fh) * fH)));
                    const int fStepX = std::max(1, (x1 - x0) / 32);
                    const int fStepY = std::max(1, (y1 - y0) / 32);
                    for (int y = y0; y < y1; y += fStepY) {
                        const float* row = hdrLum.ptr<float>(y);
                        for (int x = x0; x < x1; x += fStepX) {
                            faceSamples.push_back(row[x]);
                        }
                    }
                }
                if (!faceSamples.empty()) {
                    std::nth_element(faceSamples.begin(), faceSamples.begin() + faceSamples.size() / 2, faceSamples.end());
                    faceMedLum = faceSamples[faceSamples.size() / 2];
                }
            }

            // 2. Choose dynamic short (highlight-protect) & long (shadow/face-lift) exposure gains
            const float gShort = 1.0f / std::max(1.0f, 0.40f * p99 + 0.35f);
            const float gShadow = 0.14f / std::max(0.012f, p10);
            float gFace = 0.0f;
            if (faceMedLum > 0.0f) {
                // Target ~0.48 sRGB (~0.20 linear post-tonemap) inside backlit face boxes
                const bool backlit = (faceMedLum < 0.18f) || (faceMedLum < p50 * 0.85f);
                gFace = backlit ? (0.24f / std::max(0.014f, faceMedLum)) : 1.0f;
            }
            const float gLong = clampf(std::max(gShadow, gFace), 2.2f, 11.5f);

            // 3. Build elliptical Gaussian face mask [0..1] in fusion resolution
            cv::Mat faceMask;
            if (!faceRectsNorm.empty()) {
                faceMask = cv::Mat::zeros(fH, fW, CV_32FC1);
                for (const auto& fr : faceRectsNorm) {
                    const float fw = fr[2] - fr[0];
                    const float fh = fr[3] - fr[1];
                    if (fw <= 0.01f || fh <= 0.01f) continue;
                    const float cx = 0.5f * (fr[0] + fr[2]) * static_cast<float>(fW);
                    const float cy = 0.5f * (fr[1] + fr[3]) * static_cast<float>(fH);
                    const float invRx2 = 1.0f / std::max(4.0f, (0.58f * fw * fW) * (0.58f * fw * fW));
                    const float invRy2 = 1.0f / std::max(4.0f, (0.58f * fh * fH) * (0.58f * fh * fH));
                    const int x0 = std::max(0, static_cast<int>(std::floor((fr[0] - 0.35f * fw) * fW)));
                    const int x1 = std::min(fW, static_cast<int>(std::ceil((fr[2] + 0.35f * fw) * fW)));
                    const int y0 = std::max(0, static_cast<int>(std::floor((fr[1] - 0.35f * fh) * fH)));
                    const int y1 = std::min(fH, static_cast<int>(std::ceil((fr[3] + 0.35f * fh) * fH)));
                    for (int y = y0; y < y1; ++y) {
                        const float dy = static_cast<float>(y) - cy;
                        const float dy2 = dy * dy * invRy2;
                        float* mRow = faceMask.ptr<float>(y);
                        for (int x = x0; x < x1; ++x) {
                            const float dx = static_cast<float>(x) - cx;
                            const float d2 = dx * dx * invRx2 + dy2;
                            if (d2 < 6.0f) {
                                const float w = std::exp(-0.5f * d2);
                                if (w > mRow[x]) mRow[x] = w;
                            }
                        }
                    }
                }
            }

            // 4. Synthesize E_short, E_long (sRGB [0..1]) and Mertens quality weights W_short, W_long
            cv::Mat eShort(fH, fW, CV_32FC1);
            cv::Mat eLong(fH, fW, CV_32FC1);
            cv::Mat wShort(fH, fW, CV_32FC1);
            cv::Mat wLong(fH, fW, CV_32FC1);

            auto synthToneSrgb = [](float yLin) -> float {
                // Filmic black toe preserves shadow blacks (no milky haze) + smooth highlight rolloff
                const float toe = (yLin > 1e-6f) ? (yLin * (yLin / (yLin + 0.0020f))) : 0.0f;
                const float comp = (toe * 1.12f) / (1.0f + 0.70f * toe);
                return srgbEncode01(comp);
            };

            for (int y = 0; y < fH; ++y) {
                const float* yRow = hdrLum.ptr<float>(y);
                float* es = eShort.ptr<float>(y);
                float* el = eLong.ptr<float>(y);
                for (int x = 0; x < fW; ++x) {
                    const float yv = yRow[x];
                    es[x] = synthToneSrgb(yv * gShort);
                    el[x] = synthToneSrgb(yv * gLong);
                }
            }

            constexpr float kInv2Sigma2 = 1.0f / (2.0f * 0.22f * 0.22f);
            const float satGuard = 0.78f * hiScale;
            for (int y = 0; y < fH; ++y) {
                const int ym1 = std::max(0, y - 1);
                const int yp1 = std::min(fH - 1, y + 1);
                const float* yRow = hdrLum.ptr<float>(y);
                const float* esM = eShort.ptr<float>(ym1);
                const float* esC = eShort.ptr<float>(y);
                const float* esP = eShort.ptr<float>(yp1);
                const float* elM = eLong.ptr<float>(ym1);
                const float* elC = eLong.ptr<float>(y);
                const float* elP = eLong.ptr<float>(yp1);
                const float* fmRow = !faceMask.empty() ? faceMask.ptr<float>(y) : nullptr;
                float* ws = wShort.ptr<float>(y);
                float* wl = wLong.ptr<float>(y);

                for (int x = 0; x < fW; ++x) {
                    const int xm1 = std::max(0, x - 1);
                    const int xp1 = std::min(fW - 1, x + 1);
                    const float vs = esC[x];
                    const float vl = elC[x];

                    const float ds = vs - 0.50f;
                    const float dl = vl - 0.50f;
                    const float cs = std::abs(esC[xp1] - esC[xm1]) + std::abs(esP[x] - esM[x]);
                    const float cl = std::abs(elC[xp1] - elC[xm1]) + std::abs(elP[x] - elM[x]);

                    float q0 = std::exp(-ds * ds * kInv2Sigma2) * (1.0f + 0.30f * cs) + 1e-4f;
                    float q1 = std::exp(-dl * dl * kInv2Sigma2) * (1.0f + 0.30f * cl) + 1e-4f;
                    if (fmRow && fmRow[x] > 1e-3f && yRow[x] < satGuard && vs < 0.85f) {
                        q1 *= (1.0f + 2.8f * fmRow[x]);
                    }
                    const float invSum = 1.0f / (q0 + q1);
                    ws[x] = q0 * invSum;
                    wl[x] = q1 * invSum;
                }
            }
            faceMask.release();

            // 5. Build 6..7 level Burt-Adelson Gaussian & Laplacian pyramids and fuse cleanly
            int levels = 1;
            int minDim = std::min(fW, fH);
            while (levels < 7 && (minDim / 2) >= 6) {
                minDim /= 2;
                ++levels;
            }
            std::vector<cv::Mat> gShortPyr(levels), gLongPyr(levels), gW0Pyr(levels), gW1Pyr(levels);
            gShortPyr[0] = eShort;
            gLongPyr[0] = eLong;
            gW0Pyr[0] = wShort;
            gW1Pyr[0] = wLong;
            for (int k = 1; k < levels; ++k) {
                cv::pyrDown(gShortPyr[k - 1], gShortPyr[k]);
                cv::pyrDown(gLongPyr[k - 1], gLongPyr[k]);
                cv::pyrDown(gW0Pyr[k - 1], gW0Pyr[k]);
                cv::pyrDown(gW1Pyr[k - 1], gW1Pyr[k]);
            }

            std::vector<cv::Mat> lFusePyr(levels);
            lFusePyr[levels - 1] = gShortPyr[levels - 1].mul(gW0Pyr[levels - 1]) + gLongPyr[levels - 1].mul(gW1Pyr[levels - 1]);
            for (int k = 0; k < levels - 1; ++k) {
                cv::Mat upS, upL;
                cv::pyrUp(gShortPyr[k + 1], upS, gShortPyr[k].size());
                cv::pyrUp(gLongPyr[k + 1], upL, gLongPyr[k].size());
                cv::Mat lapS = gShortPyr[k] - upS;
                cv::Mat lapL = gLongPyr[k] - upL;
                lFusePyr[k] = lapS.mul(gW0Pyr[k]) + lapL.mul(gW1Pyr[k]);
            }
            cv::Mat fusedSrgb = lFusePyr[levels - 1];
            for (int k = levels - 2; k >= 0; --k) {
                cv::Mat up;
                cv::pyrUp(fusedSrgb, up, lFusePyr[k].size());
                fusedSrgb = up + lFusePyr[k];
            }

            cv::Mat fusedFullSrgb;
            if (fusedSrgb.cols == outW && fusedSrgb.rows == outH) {
                fusedFullSrgb = fusedSrgb;
            } else {
                cv::resize(fusedSrgb, fusedFullSrgb, cv::Size(outW, outH), 0.0, 0.0, cv::INTER_LINEAR);
            }

            // 6. Reconstruct chrominance-preserving sRGB BGR8 from untouched linear RGB16 + fused luminance
            outBgr8 = cv::Mat(outH, outW, CV_8UC3);
            const float linScaleFromU16 = hiScale / 65535.0f;
            const int hwT = static_cast<int>(std::thread::hardware_concurrency());
            const int workers = std::max(1, std::min(8, hwT > 0 ? hwT : 4));
            auto reconBand = [&](int y0, int y1) {
                for (int y = y0; y < y1; ++y) {
                    const uint16_t* sRgb16 = linear16.ptr<uint16_t>(y);
                    const float* fLumSrgb = fusedFullSrgb.ptr<float>(y);
                    uint8_t* dstBgr = outBgr8.ptr<uint8_t>(y);
                    for (int x = 0; x < outW; ++x) {
                        const float lr = static_cast<float>(sRgb16[x * 3 + 0]) * linScaleFromU16;
                        const float lg = static_cast<float>(sRgb16[x * 3 + 1]) * linScaleFromU16;
                        const float lb = static_cast<float>(sRgb16[x * 3 + 2]) * linScaleFromU16;
                        const float lumIn = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                        const float targetY = srgbDecode01(fLumSrgb[x]);
                        float outR, outG, outB;
                        if (lumIn > 1e-6f) {
                            const float ratio = clampf(targetY / lumIn, 0.03f, 14.0f);
                            outR = lr * ratio;
                            outG = lg * ratio;
                            outB = lb * ratio;
                            const float maxC = std::max(outR, std::max(outG, outB));
                            if (maxC > 0.98f) {
                                const float cRatio = 0.98f + 0.02f * ((maxC - 0.98f) / (1.0f + (maxC - 0.98f)));
                                const float s = cRatio / maxC;
                                outR *= s;
                                outG *= s;
                                outB *= s;
                            }
                        } else {
                            outR = outG = outB = targetY;
                        }
                        dstBgr[x * 3 + 0] = static_cast<uint8_t>(clampf(srgbEncode01(outB) * 255.0f + 0.5f, 0.0f, 255.0f));
                        dstBgr[x * 3 + 1] = static_cast<uint8_t>(clampf(srgbEncode01(outG) * 255.0f + 0.5f, 0.0f, 255.0f));
                        dstBgr[x * 3 + 2] = static_cast<uint8_t>(clampf(srgbEncode01(outR) * 255.0f + 0.5f, 0.0f, 255.0f));
                    }
                }
            };
            if (workers == 1 || outH < 64) {
                reconBand(0, outH);
            } else {
                std::vector<std::thread> ts;
                for (int t = 0; t < workers; ++t) ts.emplace_back(reconBand, (outH * t) / workers, (outH * (t + 1)) / workers);
                for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
            }
        }

        // Smooth O(W*H) separable box filter on a single-channel float plane using partial prefix sums.
        void boxFilterFloat2D(
                const std::vector<float>& src,
                int w,
                int h,
                int radius,
                std::vector<float>& dst)
        {
            dst.assign(static_cast<size_t>(w) * static_cast<size_t>(h), 0.0f);
            if (w <= 0 || h <= 0) return;
            const int r = std::max(1, radius);
            std::vector<float> tmp(static_cast<size_t>(w) * static_cast<size_t>(h), 0.0f);
            std::vector<double> line(static_cast<size_t>(std::max(w, h)) + 1u, 0.0);

            // Horizontal pass
            for (int y = 0; y < h; ++y) {
                const float* s = src.data() + static_cast<size_t>(y) * static_cast<size_t>(w);
                float* d = tmp.data() + static_cast<size_t>(y) * static_cast<size_t>(w);
                line[0] = 0.0;
                for (int x = 0; x < w; ++x) line[x + 1] = line[x] + static_cast<double>(s[x]);
                for (int x = 0; x < w; ++x) {
                    const int x0 = std::max(0, x - r);
                    const int x1 = std::min(w - 1, x + r);
                    d[x] = static_cast<float>((line[x1 + 1] - line[x0]) / static_cast<double>(x1 - x0 + 1));
                }
            }
            // Vertical pass
            for (int x = 0; x < w; ++x) {
                line[0] = 0.0;
                for (int y = 0; y < h; ++y) {
                    line[y + 1] = line[y] + static_cast<double>(tmp[static_cast<size_t>(y) * static_cast<size_t>(w) + static_cast<size_t>(x)]);
                }
                for (int y = 0; y < h; ++y) {
                    const int y0 = std::max(0, y - r);
                    const int y1 = std::min(h - 1, y + r);
                    dst[static_cast<size_t>(y) * static_cast<size_t>(w) + static_cast<size_t>(x)] =
                        static_cast<float>((line[y1 + 1] - line[y0]) / static_cast<double>(y1 - y0 + 1));
                }
            }
        }

        // Fast Guided Filter coefficients (meanA, meanB) computed at low resolution for zero-halo HDR local tone mapping.
        struct GuidedLogMap {
            int gw = 0;
            int gh = 0;
            std::vector<float> meanA;
            std::vector<float> meanB;
            float whiteRef = 4.0f;
            bool valid = false;

            inline void evalBaseLog(float oxNorm, float oyNorm, float guideLog, float& outBaseLog) const {
                const float fx = clampf(oxNorm * static_cast<float>(gw) - 0.5f, 0.0f, static_cast<float>(gw - 1));
                const float fy = clampf(oyNorm * static_cast<float>(gh) - 0.5f, 0.0f, static_cast<float>(gh - 1));
                const int x0 = static_cast<int>(fx);
                const int y0 = static_cast<int>(fy);
                const int x1 = std::min(gw - 1, x0 + 1);
                const int y1 = std::min(gh - 1, y0 + 1);
                const float wx = fx - static_cast<float>(x0);
                const float wy = fy - static_cast<float>(y0);
                const float w00 = (1.0f - wy) * (1.0f - wx);
                const float w10 = (1.0f - wy) * wx;
                const float w01 = wy * (1.0f - wx);
                const float w11 = wy * wx;
                const size_t i00 = static_cast<size_t>(y0) * static_cast<size_t>(gw) + static_cast<size_t>(x0);
                const size_t i10 = static_cast<size_t>(y0) * static_cast<size_t>(gw) + static_cast<size_t>(x1);
                const size_t i01 = static_cast<size_t>(y1) * static_cast<size_t>(gw) + static_cast<size_t>(x0);
                const size_t i11 = static_cast<size_t>(y1) * static_cast<size_t>(gw) + static_cast<size_t>(x1);
                const float a = meanA[i00] * w00 + meanA[i10] * w10 + meanA[i01] * w01 + meanA[i11] * w11;
                const float b = meanB[i00] * w00 + meanB[i10] * w10 + meanB[i01] * w01 + meanB[i11] * w11;
                outBaseLog = a * guideLog + b;
            }
        };

        void estimateTileShiftsSerial(
                const float* refG,
                const float* cmpG,
                int gw,
                int gh,
                int gridCols,
                int gridRows,
                int tileSizeG,
                std::vector<float>& outDxFullPx,
                std::vector<float>& outDyFullPx,
                std::vector<float>& outTileError,
                float& outMedDxFull,
                float& outMedDyFull,
                const float evGain = 1.0f,
                const bool hdrBracket = false)
        {
            const size_t numTiles = static_cast<size_t>(gridCols) * static_cast<size_t>(gridRows);
            outDxFullPx.assign(numTiles, 0.0f);
            outDyFullPx.assign(numTiles, 0.0f);
            outTileError.assign(numTiles, 0.0f);
            outMedDxFull = 0.0f;
            outMedDyFull = 0.0f;
            if (!refG || !cmpG || gw < 32 || gh < 32 || numTiles == 0) return;

            const float cmpClipScaled = (hdrBracket && evGain < 0.96f) ? (0.92f * evGain) : 2.0f;

            int qw = 0, qh = 0;
            std::vector<float> refQ, cmpQ;
            downsample2x(refG, gw, gh, refQ, qw, qh);
            downsample2x(cmpG, gw, gh, cmpQ, qw, qh);

            float globalDxG = 0.0f, globalDyG = 0.0f;
            {
                const int roiX0 = std::max(8, qw / 4);
                const int roiX1 = std::min(qw - 8, (3 * qw) / 4);
                const int roiY0 = std::max(8, qh / 4);
                const int roiY1 = std::min(qh - 8, (3 * qh) / 4);
                double bestErr = std::numeric_limits<double>::max();
                int bestQx = 0, bestQy = 0;
                for (int dy = -6; dy <= 6; ++dy) {
                    for (int dx = -6; dx <= 6; ++dx) {
                        double err = 0.0;
                        int cnt = 0;
                        for (int y = roiY0; y < roiY1; y += 3) {
                            const float* rp = refQ.data() + static_cast<size_t>(y) * static_cast<size_t>(qw);
                            const float* cp = cmpQ.data() + static_cast<size_t>(y + dy) * static_cast<size_t>(qw) + dx;
                            for (int x = roiX0; x < roiX1; x += 3) {
                                if (hdrBracket && (rp[x] >= 0.92f || cp[x] >= cmpClipScaled)) continue;
                                err += std::abs(rp[x] - cp[x]);
                                ++cnt;
                            }
                        }
                        const double avg = cnt >= 8 ? err / cnt : 1e9;
                        if (avg < bestErr) {
                            bestErr = avg;
                            bestQx = dx;
                            bestQy = dy;
                        }
                    }
                }
                globalDxG = static_cast<float>(bestQx * 2);
                globalDyG = static_cast<float>(bestQy * 2);
            }

            const int stepX = std::max(8, (gw - tileSizeG) / std::max(1, gridCols));
            const int stepY = std::max(8, (gh - tileSizeG) / std::max(1, gridRows));
            const int initDxG = static_cast<int>(std::llround(globalDxG));
            const int initDyG = static_cast<int>(std::llround(globalDyG));

            std::vector<uint8_t> tileSatWeak(numTiles, 0);
            float costs[49];
            for (int tr = 0; tr < gridRows; ++tr) {
                const int ty0 = std::min(gh - tileSizeG - 4, std::max(4, tr * stepY + 4));
                for (int tc = 0; tc < gridCols; ++tc) {
                    const int tx0 = std::min(gw - tileSizeG - 4, std::max(4, tc * stepX + 4));
                    const size_t tIdx = static_cast<size_t>(tr) * static_cast<size_t>(gridCols) + static_cast<size_t>(tc);

                    int bestLocalIdx = 24;
                    float bestCost = std::numeric_limits<float>::max();
                    int bestDxG = initDxG, bestDyG = initDyG;
                    int bestValidSamples = 0;

                    for (int oy = -3; oy <= 3; ++oy) {
                        for (int ox = -3; ox <= 3; ++ox) {
                            const int dxG = initDxG + ox;
                            const int dyG = initDyG + oy;
                            const int c = (oy + 3) * 7 + (ox + 3);
                            if (tx0 + dxG < 0 || tx0 + dxG + tileSizeG > gw ||
                                ty0 + dyG < 0 || ty0 + dyG + tileSizeG > gh)
                            {
                                costs[c] = 1e6f;
                                continue;
                            }
                            float sad = 0.0f;
                            int validCnt = 0;
                            for (int py = 0; py < tileSizeG; ++py) {
                                const float* rp = refG + static_cast<size_t>(ty0 + py) * static_cast<size_t>(gw) + tx0;
                                const float* cp = cmpG + static_cast<size_t>(ty0 + py + dyG) * static_cast<size_t>(gw) + (tx0 + dxG);
                                for (int px = 0; px < tileSizeG; ++px) {
                                    if (hdrBracket && (rp[px] >= 0.92f || cp[px] >= cmpClipScaled)) continue;
                                    sad += std::abs(rp[px] - cp[px]);
                                    ++validCnt;
                                }
                            }
                            const float normSad = (validCnt >= 24) ? (sad / static_cast<float>(validCnt)) : 1e5f;
                            costs[c] = normSad;
                            if (normSad < bestCost) {
                                bestCost = normSad;
                                bestLocalIdx = c;
                                bestDxG = dxG;
                                bestDyG = dyG;
                                bestValidSamples = validCnt;
                            }
                        }
                    }

                    if (hdrBracket && bestValidSamples < 24) {
                        tileSatWeak[tIdx] = 1;
                        outDxFullPx[tIdx] = 2.0f * static_cast<float>(initDxG);
                        outDyFullPx[tIdx] = 2.0f * static_cast<float>(initDyG);
                        outTileError[tIdx] = 0.0f;
                    } else {
                        // Tight full-res 1-sensor-pixel (0.5 half-res px) refinement around half-res peak
                        auto evalHalfResSad = [&](float fdxG, float fdyG, int& outCnt) -> float {
                            const int ix0 = static_cast<int>(std::floor(fdxG));
                            const int iy0 = static_cast<int>(std::floor(fdyG));
                            const float ax = fdxG - static_cast<float>(ix0);
                            const float ay = fdyG - static_cast<float>(iy0);
                            if (tx0 + ix0 < 0 || tx0 + ix0 + tileSizeG + 1 >= gw ||
                                ty0 + iy0 < 0 || ty0 + iy0 + tileSizeG + 1 >= gh) {
                                outCnt = 0;
                                return 1e5f;
                            }
                            const float w00 = (1.0f - ay) * (1.0f - ax);
                            const float w10 = (1.0f - ay) * ax;
                            const float w01 = ay * (1.0f - ax);
                            const float w11 = ay * ax;
                            float sad = 0.0f;
                            int cnt = 0;
                            for (int py = 0; py < tileSizeG; ++py) {
                                const float* rp = refG + static_cast<size_t>(ty0 + py) * static_cast<size_t>(gw) + tx0;
                                const float* cp0 = cmpG + static_cast<size_t>(ty0 + py + iy0) * static_cast<size_t>(gw) + (tx0 + ix0);
                                const float* cp1 = cp0 + gw;
                                for (int px = 0; px < tileSizeG; ++px) {
                                    const float cVal = cp0[px] * w00 + cp0[px + 1] * w10 + cp1[px] * w01 + cp1[px + 1] * w11;
                                    if (hdrBracket && (rp[px] >= 0.92f || cVal >= cmpClipScaled)) continue;
                                    sad += std::abs(rp[px] - cVal);
                                    ++cnt;
                                }
                            }
                            outCnt = cnt;
                            return (cnt >= 24) ? (sad / static_cast<float>(cnt)) : 1e5f;
                        };

                        float fineCosts[9];
                        int bestFineIdx = 4;
                        float bestFineCost = bestCost;
                        int bestFineDxHalf = 0, bestFineDyHalf = 0;
                        for (int syHalf = -1; syHalf <= 1; ++syHalf) {
                            for (int sxHalf = -1; sxHalf <= 1; ++sxHalf) {
                                const int idx = (syHalf + 1) * 3 + (sxHalf + 1);
                                if (sxHalf == 0 && syHalf == 0) {
                                    fineCosts[idx] = bestCost;
                                    continue;
                                }
                                int fCnt = 0;
                                const float fc = evalHalfResSad(
                                    static_cast<float>(bestDxG) + 0.5f * static_cast<float>(sxHalf),
                                    static_cast<float>(bestDyG) + 0.5f * static_cast<float>(syHalf),
                                    fCnt);
                                fineCosts[idx] = fc;
                                if (fc < bestFineCost) {
                                    bestFineCost = fc;
                                    bestFineIdx = idx;
                                    bestFineDxHalf = sxHalf;
                                    bestFineDyHalf = syHalf;
                                }
                            }
                        }
                        float subFullX = 0.0f, subFullY = 0.0f;
                        const float peakDxG = static_cast<float>(bestDxG) + 0.5f * static_cast<float>(bestFineDxHalf);
                        const float peakDyG = static_cast<float>(bestDyG) + 0.5f * static_cast<float>(bestFineDyHalf);
                        int cCntTmp = 0;
                        const float cxm = (bestFineDxHalf == 0) ? fineCosts[bestFineIdx - 1] : evalHalfResSad(peakDxG - 0.5f, peakDyG, cCntTmp);
                        const float cxp = (bestFineDxHalf == 0) ? fineCosts[bestFineIdx + 1] : evalHalfResSad(peakDxG + 0.5f, peakDyG, cCntTmp);
                        if (cxm < 1e4f && cxp < 1e4f && bestFineCost < 1e4f) {
                            subFullX = quadSymFitOffset(cxm, bestFineCost, cxp);
                        }
                        const float cym = (bestFineDyHalf == 0) ? fineCosts[bestFineIdx - 3] : evalHalfResSad(peakDxG, peakDyG - 0.5f, cCntTmp);
                        const float cyp = (bestFineDyHalf == 0) ? fineCosts[bestFineIdx + 3] : evalHalfResSad(peakDxG, peakDyG + 0.5f, cCntTmp);
                        if (cym < 1e4f && cyp < 1e4f && bestFineCost < 1e4f) {
                            subFullY = quadSymFitOffset(cym, bestFineCost, cyp);
                        }
                        outDxFullPx[tIdx] = 2.0f * static_cast<float>(bestDxG) + static_cast<float>(bestFineDxHalf) + subFullX;
                        outDyFullPx[tIdx] = 2.0f * static_cast<float>(bestDyG) + static_cast<float>(bestFineDyHalf) + subFullY;
                        outTileError[tIdx] = bestFineCost;
                    }
                }
            }

            std::vector<float> sx, sy;
            sx.reserve(numTiles);
            sy.reserve(numTiles);
            for (size_t i = 0; i < numTiles; ++i) {
                if (!tileSatWeak[i]) {
                    sx.push_back(outDxFullPx[i]);
                    sy.push_back(outDyFullPx[i]);
                }
            }
            if (sx.empty()) {
                outMedDxFull = 2.0f * static_cast<float>(initDxG);
                outMedDyFull = 2.0f * static_cast<float>(initDyG);
            } else {
                std::nth_element(sx.begin(), sx.begin() + sx.size() / 2, sx.end());
                std::nth_element(sy.begin(), sy.begin() + sy.size() / 2, sy.end());
                outMedDxFull = sx[sx.size() / 2];
                outMedDyFull = sy[sy.size() / 2];
            }
            if (hdrBracket) {
                for (size_t i = 0; i < numTiles; ++i) {
                    if (tileSatWeak[i]) {
                        outDxFullPx[i] = outMedDxFull;
                        outDyFullPx[i] = outMedDyFull;
                    }
                }
            }
        }
    }

    double SuperResEngine::computeBayerSharpness(const cv::Mat& bayerU16) {
        if (bayerU16.empty() || bayerU16.type() != CV_16U || bayerU16.cols < 32 || bayerU16.rows < 32) {
            return 0.0;
        }
        const int w = bayerU16.cols;
        const int h = bayerU16.rows;
        const int x0 = (w / 5) & ~1;
        const int x1 = (w - x0 - 4) & ~1;
        const int y0 = (h / 5) & ~1;
        const int y1 = (h - y0 - 4) & ~1;

        double sumEnergy = 0.0;
        int64_t count = 0;
        for (int y = y0; y < y1; y += 4) {
            const uint16_t* r0 = bayerU16.ptr<uint16_t>(y);
            const uint16_t* r2 = bayerU16.ptr<uint16_t>(y + 2);
            for (int x = x0; x < x1; x += 4) {
                const double g00 = static_cast<double>(r0[x]) + static_cast<double>(r0[x + 1]);
                const double gx = static_cast<double>(r0[x + 2]) + static_cast<double>(r0[x + 3]) - g00;
                const double gy = static_cast<double>(r2[x]) + static_cast<double>(r2[x + 1]) - g00;
                sumEnergy += gx * gx + gy * gy;
                ++count;
            }
        }
        return count > 0 ? (sumEnergy / static_cast<double>(count)) : 0.0;
    }

    std::vector<float> SuperResEngine::extractGreenHalfRes(
            const cv::Mat& bayerU16,
            const RawCameraMetadata& camMeta,
            const RawImageMetadata& imgMeta,
            int& outGw,
            int& outGh)
    {
        outGw = bayerU16.cols / 2;
        outGh = bayerU16.rows / 2;
        std::vector<float> gPlane(static_cast<size_t>(outGw) * static_cast<size_t>(outGh), 0.0f);
        if (outGw < 8 || outGh < 8) return gPlane;

        const auto& blVec = camMeta.getBlackLevel(imgMeta);
        const float bl0 = blVec.empty() ? 0.0f : blVec[0];
        const float wl = static_cast<float>(std::max<int>(1, camMeta.getWhiteLevel(imgMeta)));
        const float invDenom = 1.0f / std::max(1.0f, wl - bl0);

        const int p00 = cfaAtPhase(camMeta.sensorArrangment, 0, 0);
        const bool gOnDiag00 = (p00 == 1);

        const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
        const int workers = (outGh >= 128) ? std::max(1, std::min(8, hwThreads > 0 ? hwThreads : 4)) : 1;

        auto work = [&](int yStart, int yEnd) {
            for (int gy = yStart; gy < yEnd; ++gy) {
                const uint16_t* row0 = bayerU16.ptr<uint16_t>(gy * 2);
                const uint16_t* row1 = bayerU16.ptr<uint16_t>(gy * 2 + 1);
                float* dst = gPlane.data() + static_cast<size_t>(gy) * static_cast<size_t>(outGw);
                for (int gx = 0; gx < outGw; ++gx) {
                    const int bx = gx * 2;
                    const float gSum = gOnDiag00
                            ? (static_cast<float>(row0[bx]) + static_cast<float>(row1[bx + 1]))
                            : (static_cast<float>(row0[bx + 1]) + static_cast<float>(row1[bx]));
                    dst[gx] = clampf((0.5f * gSum - bl0) * invDenom, 0.0f, 1.0f);
                }
            }
        };

        if (workers == 1) {
            work(0, outGh);
        } else {
            std::vector<std::thread> threads;
            threads.reserve(static_cast<size_t>(workers));
            for (int t = 0; t < workers; ++t) {
                threads.emplace_back(work, (outGh * t) / workers, (outGh * (t + 1)) / workers);
            }
            for (size_t t = 0; t < threads.size(); ++t) threads[t].join();
        }
        return gPlane;
    }

    void SuperResEngine::estimateTileShifts(
            const float* refG,
            const float* cmpG,
            int gw,
            int gh,
            int gridCols,
            int gridRows,
            int tileSizeG,
            std::vector<float>& outDxFullPx,
            std::vector<float>& outDyFullPx,
            std::vector<float>& outTileError,
            float& outMedDxFull,
            float& outMedDyFull)
    {
        estimateTileShiftsSerial(refG, cmpG, gw, gh, gridCols, gridRows, tileSizeG,
                                 outDxFullPx, outDyFullPx, outTileError, outMedDxFull, outMedDyFull);
    }

    SuperResProbeResult SuperResEngine::analyzeBurst(
            const std::vector<std::shared_ptr<RawImageBuffer>>& frames,
            const RawCameraMetadata& camMeta)
    {
        SuperResProbeResult res;
        if (frames.empty() || !frames[0]) return res;

        res.frameCount = static_cast<int>(frames.size());
        res.width = frames[0]->width;
        res.height = frames[0]->height;
        res.perFrame.resize(frames.size());

        const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
        const int workers = std::max(1, std::min(6, hwThreads > 0 ? hwThreads : 4));

        // 1. Parallel per-frame sharpness evaluation directly from packed rows
        {
            std::atomic<size_t> nextIdx(0);
            auto sharpWorker = [&]() {
                while (true) {
                    const size_t i = nextIdx.fetch_add(1);
                    if (i >= frames.size()) break;
                    res.perFrame[i].frameIndex = static_cast<int>(i);
                    res.perFrame[i].timestampNs = frames[i] ? frames[i]->metadata.timestampNs : 0;
                    res.perFrame[i].sharpness = frames[i] ? computeBufferSharpnessFast(*frames[i]) : 0.0;
                }
            };
            std::vector<std::thread> ts;
            for (int t = 0; t < workers; ++t) ts.emplace_back(sharpWorker);
            for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
        }

        int64_t tMin = frames[0]->metadata.timestampNs;
        int64_t tMax = frames[0]->metadata.timestampNs;
        double bestSharp = -1.0;
        int bestIdx = 0;
        for (size_t i = 0; i < frames.size(); ++i) {
            if (frames[i]) {
                tMin = std::min(tMin, frames[i]->metadata.timestampNs);
                tMax = std::max(tMax, frames[i]->metadata.timestampNs);
            }
            if (res.perFrame[i].sharpness > bestSharp) {
                bestSharp = res.perFrame[i].sharpness;
                bestIdx = static_cast<int>(i);
            }
        }
        res.refIndex = bestIdx;
        if (res.frameCount > 1 && tMax > tMin) {
            res.captureSpanMs = static_cast<double>(tMax - tMin) / 1.0e6;
            res.measuredFps = static_cast<double>(res.frameCount - 1) * 1.0e9 / static_cast<double>(tMax - tMin);
        }

        if (!frames[bestIdx]) return res;
        int gw = 0, gh = 0;
        std::vector<float> refG = extractGreenHalfResFromBuffer(*frames[bestIdx], camMeta, gw, gh);
        if (gw < 32 || gh < 32) return res;

        const int tileSizeG = 16;
        const int gridCols = std::max(4, (gw - 8) / 32);
        const int gridRows = std::max(4, (gh - 8) / 32);

        // 2. Parallel green extraction + tile alignment across all non-ref frames
        {
            std::atomic<size_t> nextIdx(0);
            auto alignWorker = [&]() {
                while (true) {
                    const size_t i = nextIdx.fetch_add(1);
                    if (i >= frames.size()) break;
                    if (static_cast<int>(i) == bestIdx || !frames[i]) continue;

                    int cgw = 0, cgh = 0;
                    std::vector<float> cmpG = extractGreenHalfResFromBuffer(*frames[i], camMeta, cgw, cgh);
                    if (cgw != gw || cgh != gh) continue;

                    std::vector<float> dxT, dyT, errT;
                    float medDx = 0.0f, medDy = 0.0f;
                    estimateTileShiftsSerial(refG.data(), cmpG.data(), gw, gh, gridCols, gridRows, tileSizeG,
                                             dxT, dyT, errT, medDx, medDy);

                    const float fracX = medDx - std::floor(medDx);
                    const float fracY = medDy - std::floor(medDy);
                    const float distFracX = std::min(fracX, 1.0f - fracX);
                    const float distFracY = std::min(fracY, 1.0f - fracY);
                    const float subFrac = std::sqrt(distFracX * distFracX + distFracY * distFracY);

                    res.perFrame[i].shiftDxPx = medDx;
                    res.perFrame[i].shiftDyPx = medDy;
                    res.perFrame[i].subpixelFracPx = subFrac;
                    res.perFrame[i].hasShift = (std::abs(medDx) + std::abs(medDy) >= 0.06f);
                }
            };
            std::vector<std::thread> ts;
            for (int t = 0; t < workers; ++t) ts.emplace_back(alignWorker);
            for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
        }

        double sumAbsDx = 0.0, sumAbsDy = 0.0, maxShift = 0.0, sumFracSq = 0.0;
        int nonRefCount = 0;
        for (size_t i = 0; i < frames.size(); ++i) {
            if (static_cast<int>(i) == bestIdx || !frames[i]) continue;
            const float medDx = res.perFrame[i].shiftDxPx;
            const float medDy = res.perFrame[i].shiftDyPx;
            const float subFrac = res.perFrame[i].subpixelFracPx;
            sumAbsDx += std::abs(medDx);
            sumAbsDy += std::abs(medDy);
            maxShift = std::max(maxShift, static_cast<double>(std::sqrt(medDx * medDx + medDy * medDy)));
            sumFracSq += static_cast<double>(subFrac * subFrac);
            ++nonRefCount;
        }
        if (nonRefCount > 0) {
            res.meanAbsDxPx = sumAbsDx / nonRefCount;
            res.meanAbsDyPx = sumAbsDy / nonRefCount;
            res.maxShiftPx = maxShift;
            res.subpixelRmsPx = std::sqrt(sumFracSq / nonRefCount);
            res.hasSubpixelMotion = (res.subpixelRmsPx >= 0.05 || res.maxShiftPx >= 0.12);
        }
        return res;
    }

    SuperResMergeResult SuperResEngine::mergeBurst(
            const std::vector<std::shared_ptr<RawImageBuffer>>& frames,
            const RawCameraMetadata& camMeta,
            const SuperResMergeConfig& cfg,
            const std::function<void(int pct)>& onProgress)
    {
        SuperResMergeResult out;
        if (frames.empty() || !frames[0]) return out;

        const auto tStart = std::chrono::steady_clock::now();
        const int numFrames = static_cast<int>(frames.size());
        const int rawW = frames[0]->width;
        const int rawH = frames[0]->height;
        if (rawW < 32 || rawH < 32) return out;

        const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
        const int workers = std::max(1, std::min(8, hwThreads > 0 ? hwThreads : 4));

        // 1. Parallel sharpness score across all frames
        std::vector<double> sharps(static_cast<size_t>(numFrames), 0.0);
        {
            std::atomic<int> nextF(0);
            auto sw = [&]() {
                while (true) {
                    const int i = nextF.fetch_add(1);
                    if (i >= numFrames) break;
                    sharps[i] = frames[i] ? computeBufferSharpnessFast(*frames[i]) : 0.0;
                }
            };
            std::vector<std::thread> ts;
            for (int t = 0; t < std::min(workers, numFrames); ++t) ts.emplace_back(sw);
            for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
        }
        double bestSharp = -1.0;
        int refIdx = 0;
        if (cfg.hdrBracket && numFrames >= 3) {
            std::vector<std::pair<double, int>> evList;
            evList.reserve(static_cast<size_t>(numFrames));
            for (int i = 0; i < numFrames; ++i) {
                if (!frames[i]) continue;
                const double ev = std::max(1.0, static_cast<double>(frames[i]->metadata.exposureTime)) *
                                  std::max(1, frames[i]->metadata.iso);
                evList.emplace_back(ev, i);
            }
            std::sort(evList.begin(), evList.end());
            // Shasta anchor selection: prefer base/short exposure tier over slow blurred long frames
            const double anchorEv = evList[(evList.size() * 2) / 5].first;
            for (const auto& kv : evList) {
                if (std::abs(kv.first - anchorEv) <= anchorEv * 0.25 && sharps[kv.second] > bestSharp) {
                    bestSharp = sharps[kv.second];
                    refIdx = kv.second;
                }
            }
            if (bestSharp < 0.0 && !evList.empty()) {
                refIdx = evList[(evList.size() * 2) / 5].second;
            }
        } else {
            for (int i = 0; i < numFrames; ++i) {
                if (sharps[i] > bestSharp) {
                    bestSharp = sharps[i];
                    refIdx = i;
                }
            }
        }
        out.refIndex = refIdx;
        out.refMetadata = frames[refIdx]->metadata;

        std::vector<float> frameEvGain(static_cast<size_t>(numFrames), 1.0f);
        if (cfg.hdrBracket) {
            const double refEv = std::max(1.0, static_cast<double>(out.refMetadata.exposureTime)) *
                                 std::max(1, out.refMetadata.iso);
            for (int i = 0; i < numFrames; ++i) {
                if (!frames[i]) continue;
                const double fEv = std::max(1.0, static_cast<double>(frames[i]->metadata.exposureTime)) *
                                   std::max(1, frames[i]->metadata.iso);
                frameEvGain[static_cast<size_t>(i)] = clampf(static_cast<float>(refEv / fEv), 0.05f, 20.0f);
            }
        }

        int gw = 0, gh = 0;
        std::vector<float> refG = extractGreenHalfResFromBuffer(*frames[refIdx], camMeta, gw, gh);
        if (gw < 16 || gh < 16) return out;

        const int tileSizeG = 16; // 32x32 sensor pixels per tile
        const int tileSensorSize = tileSizeG * 2;
        const int gridCols = std::max(2, (rawW + tileSensorSize - 1) / tileSensorSize);
        const int gridRows = std::max(2, (rawH + tileSensorSize - 1) / tileSensorSize);
        const size_t numTiles = static_cast<size_t>(gridCols) * static_cast<size_t>(gridRows);

        struct FrameShiftData {
            std::vector<float> dx;
            std::vector<float> dy;
            std::vector<float> err;
            float medDx = 0.0f;
            float medDy = 0.0f;
        };
        std::vector<FrameShiftData> shifts(static_cast<size_t>(numFrames));
        shifts[refIdx].dx.assign(numTiles, 0.0f);
        shifts[refIdx].dy.assign(numTiles, 0.0f);
        shifts[refIdx].err.assign(numTiles, 0.0f);

        // 2. Parallel alignment across all frames
        {
            std::atomic<int> nextF(0);
            std::atomic<int> doneCnt(1);
            auto aw = [&]() {
                while (true) {
                    const int i = nextF.fetch_add(1);
                    if (i >= numFrames) break;
                    if (i == refIdx || !frames[i]) continue;
                    int cgw = 0, cgh = 0;
                    std::vector<float> cmpG = extractGreenHalfResFromBuffer(*frames[i], camMeta, cgw, cgh);
                    if (cgw == gw && cgh == gh) {
                        if (cfg.hdrBracket && std::abs(frameEvGain[static_cast<size_t>(i)] - 1.0f) > 0.02f) {
                            const float gScale = frameEvGain[static_cast<size_t>(i)];
                            for (size_t k = 0; k < cmpG.size(); ++k) {
                                cmpG[k] = clampf(cmpG[k] * gScale, 0.0f, 1.0f);
                            }
                        }
                        estimateTileShiftsSerial(
                            refG.data(), cmpG.data(), gw, gh, gridCols, gridRows, tileSizeG,
                            shifts[i].dx, shifts[i].dy, shifts[i].err, shifts[i].medDx, shifts[i].medDy,
                            frameEvGain[static_cast<size_t>(i)], cfg.hdrBracket);
                    }
                    const int d = doneCnt.fetch_add(1) + 1;
                    if (onProgress) onProgress(10 + (30 * std::min(numFrames, d)) / std::max(1, numFrames));
                }
            };
            std::vector<std::thread> ts;
            for (int t = 0; t < std::min(workers, numFrames); ++t) ts.emplace_back(aw);
            for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
        }
        refG.clear();
        refG.shrink_to_fit();

        double sumSubSq = 0.0;
        int subCount = 0;
        int lowMotionFrames = 0;
        for (int i = 0; i < numFrames; ++i) {
            if (i == refIdx || shifts[i].dx.size() != numTiles) continue;
            const float fx = std::min(shifts[i].medDx - std::floor(shifts[i].medDx),
                                      1.0f - (shifts[i].medDx - std::floor(shifts[i].medDx)));
            const float fy = std::min(shifts[i].medDy - std::floor(shifts[i].medDy),
                                      1.0f - (shifts[i].medDy - std::floor(shifts[i].medDy)));
            sumSubSq += static_cast<double>(fx * fx + fy * fy);
            if (std::hypot(fx, fy) < 0.06f) ++lowMotionFrames;
            ++subCount;
        }
        out.subpixelRmsPx = subCount > 0 ? std::sqrt(sumSubSq / subCount) : 0.0;
        const bool isTripodLowMotion = (subCount == 0) ||
            (static_cast<double>(lowMotionFrames) / std::max(1, subCount) > 0.70) ||
            (out.subpixelRmsPx < 0.045);
        const bool subpixelDetected = !isTripodLowMotion;

        const auto tAfterAlign = std::chrono::steady_clock::now();
        out.alignMs = std::chrono::duration<double, std::milli>(tAfterAlign - tStart).count();

        // 3A. 1x Native Bayer Merge (12 MP+): smooth bilinear confidence feathering + CFA-phase-preserving 2-px shifts (zero tile seams!)
        if (cfg.scaleFactor <= 1 && !cfg.hdrBracket) {
            out.isLinearRgb = false;
            out.usedSubpixelRes = false;
            out.outWidth = rawW;
            out.outHeight = rawH;
            out.outBayerU16 = cv::Mat(rawH, rawW, CV_16U);

            std::vector<uint16_t> refFullVec;
            if (!unpackRowsToU16(*frames[refIdx], 0, rawH, refFullVec)) return out;

            const int bandH = 256;
            std::atomic<double> totalRejected(0.0);
            std::atomic<double> totalTilePairs(0.0);
            std::vector<float> sumBand(static_cast<size_t>(bandH) * static_cast<size_t>(rawW));
            std::vector<float> wBand(static_cast<size_t>(bandH) * static_cast<size_t>(rawW));

            for (int yBase = 0; yBase < rawH; yBase += bandH) {
                const int rows = std::min(bandH, rawH - yBase);
                for (int y = 0; y < rows; ++y) {
                    const uint16_t* src = refFullVec.data() + static_cast<size_t>(yBase + y) * rawW;
                    float* dstSum = sumBand.data() + static_cast<size_t>(y) * rawW;
                    float* dstW = wBand.data() + static_cast<size_t>(y) * rawW;
                    for (int x = 0; x < rawW; ++x) {
                        dstSum[x] = static_cast<float>(src[x]);
                        dstW[x] = 1.0f;
                    }
                }

                // Compute safe padding for integer-snapped vertical shifts (+-28 px)
                const int srcY0 = std::max(0, yBase - 28);
                const int srcY1 = std::min(rawH, yBase + rows + 28);

                for (int f = 0; f < numFrames; ++f) {
                    if (f == refIdx || !frames[f] || shifts[f].dx.size() != numTiles) continue;
                    std::vector<uint16_t> cmpRows;
                    if (!unpackRowsToU16(*frames[f], srcY0, srcY1 - srcY0, cmpRows)) continue;

                    std::vector<float> effTileDx(numTiles);
                    std::vector<float> effTileDy(numTiles);
                    std::vector<float> effTileConf(numTiles);
                    for (size_t tIdx = 0; tIdx < numTiles; ++tIdx) {
                        const float err = shifts[f].err[tIdx];
                        if (err > cfg.motionRejectThresh) {
                            effTileDx[tIdx] = shifts[f].medDx;
                            effTileDy[tIdx] = shifts[f].medDy;
                            effTileConf[tIdx] = 0.0f;
                        } else {
                            effTileDx[tIdx] = shifts[f].dx[tIdx];
                            effTileDy[tIdx] = shifts[f].dy[tIdx];
                            effTileConf[tIdx] = clampf(1.0f - (err / std::max(1e-4f, cfg.motionRejectThresh)), 0.15f, 1.0f);
                        }
                    }

                    auto mergeSubRows = [&](int rStart, int rEnd) {
                        double locRej = 0.0, locPairs = 0.0;
                        const float invTileSz = 1.0f / static_cast<float>(tileSensorSize);
                        for (int y = rStart; y < rEnd; ++y) {
                            const int sy = yBase + y;
                            const float fyCoord = static_cast<float>(sy) * invTileSz - 0.5f;
                            const int tr0 = std::max(0, std::min(gridRows - 1, static_cast<int>(std::floor(fyCoord))));
                            const int tr1 = std::min(gridRows - 1, tr0 + 1);
                            const float wy1 = clampf(fyCoord - static_cast<float>(tr0), 0.0f, 1.0f);
                            const float wy0 = 1.0f - wy1;

                            const int trCount = std::min(gridRows - 1, sy / tileSensorSize);
                            for (int tc = 0; tc < gridCols; ++tc) {
                                locPairs += 1.0;
                                if (shifts[f].err[static_cast<size_t>(trCount) * gridCols + tc] > cfg.motionRejectThresh) {
                                    locRej += 1.0;
                                }
                            }

                            float* dstSum = sumBand.data() + static_cast<size_t>(y) * rawW;
                            float* dstW = wBand.data() + static_cast<size_t>(y) * rawW;
                            for (int x = 0; x < rawW; ++x) {
                                const float fxCoord = static_cast<float>(x) * invTileSz - 0.5f;
                                const int tc0 = std::max(0, std::min(gridCols - 1, static_cast<int>(std::floor(fxCoord))));
                                const int tc1 = std::min(gridCols - 1, tc0 + 1);
                                const float wx1 = clampf(fxCoord - static_cast<float>(tc0), 0.0f, 1.0f);
                                const float wx0 = 1.0f - wx1;

                                const size_t i00 = static_cast<size_t>(tr0) * gridCols + tc0;
                                const size_t i10 = static_cast<size_t>(tr0) * gridCols + tc1;
                                const size_t i01 = static_cast<size_t>(tr1) * gridCols + tc0;
                                const size_t i11 = static_cast<size_t>(tr1) * gridCols + tc1;
                                const float w00 = wy0 * wx0, w10 = wy0 * wx1, w01 = wy1 * wx0, w11 = wy1 * wx1;

                                const float tileConf = effTileConf[i00] * w00 + effTileConf[i10] * w10 +
                                                       effTileConf[i01] * w01 + effTileConf[i11] * w11;
                                if (tileConf <= 1e-4f) continue;

                                const float dx = effTileDx[i00] * w00 + effTileDx[i10] * w10 +
                                                 effTileDx[i01] * w01 + effTileDx[i11] * w11;
                                const float dy = effTileDy[i00] * w00 + effTileDy[i10] * w10 +
                                                 effTileDy[i01] * w01 + effTileDy[i11] * w11;

                                const int shiftX = (static_cast<int>(std::llround(dx * 0.5f))) * 2;
                                const int shiftY = (static_cast<int>(std::llround(dy * 0.5f))) * 2;
                                const int srcY = sy + shiftY;
                                const int sx = x + shiftX;
                                if (srcY >= srcY0 && srcY < srcY1 && sx >= 0 && sx < rawW) {
                                    const uint16_t* cmpRow = cmpRows.data() + static_cast<size_t>(srcY - srcY0) * rawW;
                                    dstSum[x] += tileConf * static_cast<float>(cmpRow[sx]);
                                    dstW[x] += tileConf;
                                }
                            }
                        }
                        if (locPairs > 0.0) {
                            double curP = totalTilePairs.load();
                            while (!totalTilePairs.compare_exchange_weak(curP, curP + locPairs)) {}
                            double curR = totalRejected.load();
                            while (!totalRejected.compare_exchange_weak(curR, curR + locRej)) {}
                        }
                    };

                    if (workers == 1) {
                        mergeSubRows(0, rows);
                    } else {
                        std::vector<std::thread> ts;
                        for (int t = 0; t < workers; ++t) {
                            ts.emplace_back(mergeSubRows, (rows * t) / workers, (rows * (t + 1)) / workers);
                        }
                        for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
                    }
                }

                for (int y = 0; y < rows; ++y) {
                    const float* s = sumBand.data() + static_cast<size_t>(y) * rawW;
                    const float* w = wBand.data() + static_cast<size_t>(y) * rawW;
                    uint16_t* dst = out.outBayerU16.ptr<uint16_t>(yBase + y);
                    for (int x = 0; x < rawW; ++x) {
                        const float avg = (w[x] > 0.0f) ? (s[x] / w[x]) : 0.0f;
                        dst[x] = static_cast<uint16_t>(clampf(avg + 0.5f, 0.0f, 65535.0f));
                    }
                }
                if (onProgress) onProgress(40 + (55 * std::min(rawH, yBase + rows)) / rawH);
            }
            out.mergedFrames = numFrames;
            const double tp = totalTilePairs.load();
            out.meanGhostFraction = tp > 0.0 ? (totalRejected.load() / tp) : 0.0;
            out.mergeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tAfterAlign).count();
            out.success = true;
            return out;
        }

        // 3B. Multi-Frame Super-Resolution / HDR Linear RGB Merge (1x HDR, 2x = 48 MP, 3x = 108 MP)
        const int scale = (cfg.scaleFactor >= 3) ? 3 : ((cfg.scaleFactor <= 1 && cfg.hdrBracket) ? 1 : 2);
        const int outW = (rawW & ~1) * scale;
        const int outH = (rawH & ~1) * scale;
        out.isLinearRgb = true;
        out.usedSubpixelRes = subpixelDetected;
        out.outWidth = outW;
        out.outHeight = outH;
        out.outLinearRgb16 = cv::Mat(outH, outW, CV_16UC3);

        cv::Mat cameraToPcs, pcsToSrgb;
        cv::Vec3f cameraWhite;
        ImageProcessor::createSrgbMatrix(camMeta, out.refMetadata, out.refMetadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        cv::Mat camToSrgb = pcsToSrgb * cameraToPcs;
        const float m00 = camToSrgb.at<float>(0,0), m01 = camToSrgb.at<float>(0,1), m02 = camToSrgb.at<float>(0,2);
        const float m10 = camToSrgb.at<float>(1,0), m11 = camToSrgb.at<float>(1,1), m12 = camToSrgb.at<float>(1,2);
        const float m20 = camToSrgb.at<float>(2,0), m21 = camToSrgb.at<float>(2,1), m22 = camToSrgb.at<float>(2,2);

        const int whiteLevel = camMeta.getWhiteLevel(out.refMetadata);
        const auto& blVec = camMeta.getBlackLevel(out.refMetadata);
        const float bl[4] = {
            blVec.size() > 0 ? blVec[0] : 0.0f,
            blVec.size() > 1 ? blVec[1] : (blVec.empty() ? 0.0f : blVec[0]),
            blVec.size() > 2 ? blVec[2] : (blVec.empty() ? 0.0f : blVec[0]),
            blVec.size() > 3 ? blVec[3] : (blVec.empty() ? 0.0f : blVec[0])
        };
        const float invDen[4] = {
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[0]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[1]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[2]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[3])
        };
        const float cw0 = cameraWhite[0] > 0.0f ? cameraWhite[0] : (out.refMetadata.asShot[0] > 0.0f ? out.refMetadata.asShot[0] : 1.0f);
        const float cw1 = cameraWhite[1] > 0.0f ? cameraWhite[1] : (out.refMetadata.asShot[1] > 0.0f ? out.refMetadata.asShot[1] : 1.0f);
        const float cw2 = cameraWhite[2] > 0.0f ? cameraWhite[2] : (out.refMetadata.asShot[2] > 0.0f ? out.refMetadata.asShot[2] : 1.0f);
        const float maxCw = std::max(cw0, std::max(cw1, cw2));
        const float cap0 = cw0 / maxCw, cap1 = cw1 / maxCw, cap2 = cw2 / maxCw;

        // Unpack + normalize reference Bayer once (~48 MB float scratch)
        std::vector<float> refNorm(static_cast<size_t>(rawW) * rawH);
        {
            std::vector<uint16_t> refFull;
            if (!unpackRowsToU16(*frames[refIdx], 0, rawH, refFull)) return out;
            auto normRef = [&](int y0, int y1) {
                for (int y = y0; y < y1; ++y) {
                    const uint16_t* sRow = refFull.data() + static_cast<size_t>(y) * rawW;
                    float* dRow = refNorm.data() + static_cast<size_t>(y) * rawW;
                    const int pb = (y & 1) * 2;
                    for (int x = 0; x < rawW; ++x) {
                        const int p = pb + (x & 1);
                        dRow[x] = clampf((static_cast<float>(sRow[x]) - bl[p]) * invDen[p], 0.0f, 1.0f);
                    }
                }
            };
            if (workers == 1) normRef(0, rawH);
            else {
                std::vector<std::thread> ts;
                for (int t = 0; t < workers; ++t) ts.emplace_back(normRef, (rawH * t) / workers, (rawH * (t + 1)) / workers);
                for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
            }
        }

        // Row-banded running accumulator (scale=2: 256 rows -> ~49 MB; scale=3: 192 rows -> ~55 MB)
        const int outBandH = (scale >= 3) ? 192 : 256;
        std::vector<float> acc6(static_cast<size_t>(outBandH) * static_cast<size_t>(outW) * 6u);
        std::atomic<double> totalRejected(0.0);
        std::atomic<double> totalTilesChecked(0.0);

        const ColorFilterArrangment cfa = camMeta.sensorArrangment;
        auto sampleRefBilinear = [&](int iy, int ix, int targetChan) -> float {
            const int x0 = std::max(1, std::min(rawW - 2, ix));
            const int y0 = std::max(1, std::min(rawH - 2, iy));
            float s = 0.0f, cnt = 0.0f;
            for (int dy = -1; dy <= 1; ++dy) {
                const float* row = refNorm.data() + static_cast<size_t>(y0 + dy) * rawW;
                const int ody = (y0 + dy) & 1;
                for (int dx = -1; dx <= 1; ++dx) {
                    const int px = x0 + dx;
                    if (cfaAtPhase(cfa, px & 1, ody) == targetChan) {
                        s += row[px];
                        cnt += 1.0f;
                    }
                }
            }
            return cnt > 0.0f ? (s / cnt) : refNorm[static_cast<size_t>(y0) * rawW + x0];
        };

        const float scaleF = static_cast<float>(scale);
        const float effMotionThresh = cfg.hdrBracket ? std::max(cfg.motionRejectThresh, 0.28f) : cfg.motionRejectThresh;
        const bool useTripodPath = (scale >= 2 && isTripodLowMotion);
        const float effSplatScaleF = useTripodPath ? 1.0f : scaleF;
        const int effOutW = useTripodPath ? rawW : outW;
        const int effOutH = useTripodPath ? rawH : outH;
        const float splatSlope = (scale >= 3) ? 0.31f : (scale == 2 ? 0.40f : 0.60f);
        const float splatRadiusOut = useTripodPath ? 1.15f : ((scale >= 3) ? 2.60f : (scale == 2 ? 2.00f : 1.65f));
        const float splatPadIn = 26.0f; // +-24px alignment offset + 2px kernel margin
        float maxFrameEvGain = 1.0f;
        for (float eg : frameEvGain) maxFrameEvGain = std::max(maxFrameEvGain, eg);

        cv::Mat refDemosaic, refGrad;
        edgeDirectedDemosaicBayerNorm(refNorm.data(), rawW, rawH, cfa, refDemosaic, refGrad);
        const float refEvGain = cfg.hdrBracket ? frameEvGain[static_cast<size_t>(refIdx)] : 1.0f;

        const bool useLutTop = cfg.applyLut && cfg.lutSize >= 2 && cfg.lutRgbData != nullptr;
        const bool keepUnbakedLinearDng = cfg.hdrBracket && !useLutTop;
        const bool needGuidedMap = cfg.hdrBracket && (!cfg.useLaplacianFusion || useLutTop);
        const float hiScale = keepUnbakedLinearDng ? std::max(1.0f, maxFrameEvGain) : 1.0f;
        out.baselineExposureEv = (keepUnbakedLinearDng && hiScale > 1.01f) ? std::log2(hiScale) : 0.0f;
        out.refMetadata.baselineExposureEv = out.baselineExposureEv;

        const int fuseDiv = (static_cast<int64_t>(outW) * static_cast<int64_t>(outH) > 18000000LL) ? 2 : 1;
        const int fuseW = std::max(16, (fuseDiv == 2) ? ((outW + 1) / 2) : outW);
        const int fuseH = std::max(16, (fuseDiv == 2) ? ((outH + 1) / 2) : outH);
        cv::Mat hdrLumPlanar;
        if (cfg.hdrBracket && cfg.useLaplacianFusion && !useLutTop) {
            hdrLumPlanar = cv::Mat::zeros(fuseH, fuseW, CV_32FC1);
        }
        cv::Mat finishedUnrotBgr8;
        if (keepUnbakedLinearDng && !cfg.useLaplacianFusion) {
            finishedUnrotBgr8 = cv::Mat(outH, outW, CV_8UC3);
        }

        // Fallback GuidedLogMap only when Laplacian fusion is explicitly disabled or LUT baking needs pre-tonemap
        GuidedLogMap guideMap;
        if (needGuidedMap) {
            const int subStride = std::max(2, (std::max(rawW, rawH) / 384) & ~1);
            const int gw = std::max(16, (rawW - 2) / subStride);
            const int gh = std::max(16, (rawH - 2) / subStride);
            const size_t nPix = static_cast<size_t>(gw) * static_cast<size_t>(gh);
            std::vector<float> accR(nPix, 0.0f), accG(nPix, 0.0f), accB(nPix, 0.0f), accW(nPix, 0.0f);

            const int p00 = cfaAtPhase(cfa, 0, 0);
            const int p10 = cfaAtPhase(cfa, 1, 0);
            const int p01 = cfaAtPhase(cfa, 0, 1);
            const int p11 = cfaAtPhase(cfa, 1, 1);

            for (int f = 0; f < numFrames; ++f) {
                if (!frames[f] || shifts[f].dx.size() != numTiles) continue;
                const bool isRef = (f == refIdx);
                const float fEvGain = frameEvGain[static_cast<size_t>(f)];
                const bool isDarkest = (fEvGain >= maxFrameEvGain * 0.82f);
                const float shadowPref = clampf(1.0f / std::max(0.35f, fEvGain), 0.40f, 3.0f);
                const int sdx = isRef ? 0 : (static_cast<int>(std::llround(shifts[f].medDx * 0.5f)) * 2);
                const int sdy = isRef ? 0 : (static_cast<int>(std::llround(shifts[f].medDy * 0.5f)) * 2);

                std::vector<uint16_t> cmpAll;
                const uint16_t* srcFullU16 = nullptr;
                std::vector<uint16_t> pairRows;
                if (!isRef) {
                    if (!unpackRowsToU16(*frames[f], 0, rawH, cmpAll)) continue;
                    srcFullU16 = cmpAll.data();
                }

                for (int gy = 0; gy < gh; ++gy) {
                    const int syRef = std::min(rawH - 2, (gy * subStride) & ~1);
                    const int sySrc = syRef + sdy;
                    if (sySrc < 0 || sySrc >= rawH - 1) continue;
                    const float* nRow0 = isRef ? (refNorm.data() + static_cast<size_t>(syRef) * rawW) : nullptr;
                    const float* nRow1 = isRef ? (refNorm.data() + static_cast<size_t>(syRef + 1) * rawW) : nullptr;
                    const uint16_t* uRow0 = srcFullU16 ? (srcFullU16 + static_cast<size_t>(sySrc) * rawW) : nullptr;
                    const uint16_t* uRow1 = srcFullU16 ? (srcFullU16 + static_cast<size_t>(sySrc + 1) * rawW) : nullptr;

                    for (int gx = 0; gx < gw; ++gx) {
                        const int sxRef = std::min(rawW - 2, (gx * subStride) & ~1);
                        const int sxSrc = sxRef + sdx;
                        if (sxSrc < 0 || sxSrc >= rawW - 1) continue;

                        float q4[4];
                        if (isRef) {
                            q4[0] = nRow0[sxRef];
                            q4[1] = nRow0[sxRef + 1];
                            q4[2] = nRow1[sxRef];
                            q4[3] = nRow1[sxRef + 1];
                        } else {
                            q4[0] = clampf((static_cast<float>(uRow0[sxSrc]) - bl[0]) * invDen[0], 0.0f, 1.0f);
                            q4[1] = clampf((static_cast<float>(uRow0[sxSrc + 1]) - bl[1]) * invDen[1], 0.0f, 1.0f);
                            q4[2] = clampf((static_cast<float>(uRow1[sxSrc]) - bl[2]) * invDen[2], 0.0f, 1.0f);
                            q4[3] = clampf((static_cast<float>(uRow1[sxSrc + 1]) - bl[3]) * invDen[3], 0.0f, 1.0f);
                        }
                        const float qMax = std::max(std::max(q4[0], q4[1]), std::max(q4[2], q4[3]));
                        float expW = 1.0f;
                        if (!isDarkest) {
                            if (qMax >= 0.90f) continue;
                            const float u = clampf((qMax - 0.72f) / 0.18f, 0.0f, 1.0f);
                            expW = shadowPref * (1.0f - (u * u * (3.0f - 2.0f * u)));
                        } else {
                            expW = std::max(0.45f, shadowPref);
                        }
                        if (expW <= 1e-4f) continue;

                        float cRgb[3] = { 0.0f, 0.0f, 0.0f };
                        float cCnt[3] = { 0.0f, 0.0f, 0.0f };
                        const int phases[4] = { p00, p10, p01, p11 };
                        for (int k = 0; k < 4; ++k) {
                            cRgb[phases[k]] += q4[k] * fEvGain;
                            cCnt[phases[k]] += 1.0f;
                        }
                        const size_t oi = static_cast<size_t>(gy) * static_cast<size_t>(gw) + static_cast<size_t>(gx);
                        accR[oi] += expW * (cRgb[0] / std::max(1.0f, cCnt[0]));
                        accG[oi] += expW * (cRgb[1] / std::max(1.0f, cCnt[1]));
                        accB[oi] += expW * (cRgb[2] / std::max(1.0f, cCnt[2]));
                        accW[oi] += expW;
                    }
                }
            }

            std::vector<float> logY(nPix, 0.0f), logSq(nPix, 0.0f);
            for (int gy = 0; gy < gh; ++gy) {
                const int syRef = std::min(rawH - 2, (gy * subStride) & ~1);
                const float* nRow0 = refNorm.data() + static_cast<size_t>(syRef) * rawW;
                const float* nRow1 = refNorm.data() + static_cast<size_t>(syRef + 1) * rawW;
                for (int gx = 0; gx < gw; ++gx) {
                    const size_t i = static_cast<size_t>(gy) * static_cast<size_t>(gw) + static_cast<size_t>(gx);
                    float sr, sg, sb;
                    if (accW[i] > 1e-4f) {
                        const float invW = 1.0f / accW[i];
                        sr = accR[i] * invW;
                        sg = accG[i] * invW;
                        sb = accB[i] * invW;
                    } else {
                        const int sxRef = std::min(rawW - 2, (gx * subStride) & ~1);
                        const float gRef = frameEvGain[static_cast<size_t>(refIdx)];
                        float cRgb[3] = { 0.0f, 0.0f, 0.0f }, cCnt[3] = { 0.0f, 0.0f, 0.0f };
                        cRgb[p00] += nRow0[sxRef] * gRef;     cCnt[p00] += 1.0f;
                        cRgb[p10] += nRow0[sxRef + 1] * gRef; cCnt[p10] += 1.0f;
                        cRgb[p01] += nRow1[sxRef] * gRef;     cCnt[p01] += 1.0f;
                        cRgb[p11] += nRow1[sxRef + 1] * gRef; cCnt[p11] += 1.0f;
                        sr = cRgb[0] / std::max(1.0f, cCnt[0]);
                        sg = cRgb[1] / std::max(1.0f, cCnt[1]);
                        sb = cRgb[2] / std::max(1.0f, cCnt[2]);
                    }
                    sr = std::min(sr, cap0 * maxFrameEvGain);
                    sg = std::min(sg, cap1 * maxFrameEvGain);
                    sb = std::min(sb, cap2 * maxFrameEvGain);
                    const float lr = std::max(0.0f, m00 * sr + m01 * sg + m02 * sb);
                    const float lg = std::max(0.0f, m10 * sr + m11 * sg + m12 * sb);
                    const float lb = std::max(0.0f, m20 * sr + m21 * sg + m22 * sb);
                    const float lum = std::max(1e-4f, 0.2126f * lr + 0.7152f * lg + 0.0722f * lb);
                    const float lv = std::log(lum + 1e-4f);
                    logY[i] = lv;
                    logSq[i] = lv * lv;
                }
            }

            const int gRadius = std::max(6, std::min(gw, gh) / 14);
            constexpr float gEps = 0.28f;
            std::vector<float> meanI, meanII, aMap(nPix), bMap(nPix);
            boxFilterFloat2D(logY, gw, gh, gRadius, meanI);
            boxFilterFloat2D(logSq, gw, gh, gRadius, meanII);
            for (size_t i = 0; i < nPix; ++i) {
                const float var = std::max(0.0f, meanII[i] - meanI[i] * meanI[i]);
                const float a = var / (var + gEps);
                aMap[i] = a;
                bMap[i] = meanI[i] - a * meanI[i];
            }
            guideMap.gw = gw;
            guideMap.gh = gh;
            guideMap.whiteRef = std::max(4.0f, maxFrameEvGain * 1.15f);
            boxFilterFloat2D(aMap, gw, gh, gRadius, guideMap.meanA);
            boxFilterFloat2D(bMap, gw, gh, gRadius, guideMap.meanB);
            guideMap.valid = true;
        }

        cv::Mat tripodUpRgb;
        if (useTripodPath) {
            std::vector<float> tripodAcc(static_cast<size_t>(rawH) * static_cast<size_t>(rawW) * 6u, 0.0f);
            constexpr float kTripodPriorW = 0.25f;
            for (int y = 0; y < rawH; ++y) {
                const cv::Vec3f* rd = refDemosaic.ptr<cv::Vec3f>(y);
                float* dst = tripodAcc.data() + static_cast<size_t>(y) * rawW * 6u;
                for (int x = 0; x < rawW; ++x) {
                    dst[x * 6 + 0] = kTripodPriorW * rd[x][0] * refEvGain;
                    dst[x * 6 + 1] = kTripodPriorW * rd[x][1] * refEvGain;
                    dst[x * 6 + 2] = kTripodPriorW * rd[x][2] * refEvGain;
                    dst[x * 6 + 3] = kTripodPriorW;
                    dst[x * 6 + 4] = kTripodPriorW;
                    dst[x * 6 + 5] = kTripodPriorW;
                }
            }
            std::vector<uint16_t> tmpFullU16;
            for (int fIdx = 0; fIdx < numFrames; ++fIdx) {
                if (!frames[fIdx] || shifts[fIdx].dx.size() != numTiles) continue;
                const bool isRef = (fIdx == refIdx);
                const uint16_t* fullU16Ptr = nullptr;
                if (!isRef) {
                    if (!unpackRowsToU16(*frames[fIdx], 0, rawH, tmpFullU16)) continue;
                    fullU16Ptr = tmpFullU16.data();
                }
                const float fEvGain = cfg.hdrBracket ? frameEvGain[static_cast<size_t>(fIdx)] : 1.0f;
                const bool isDarkestBracket = !cfg.hdrBracket || (fEvGain >= maxFrameEvGain * 0.82f);
                const float shadowPref = clampf(1.0f / std::max(0.35f, fEvGain), 0.40f, 3.0f);

                std::vector<float> effTileDx, effTileDy, effTileConf;
                if (!isRef) {
                    effTileDx.resize(numTiles);
                    effTileDy.resize(numTiles);
                    effTileConf.resize(numTiles);
                    for (size_t tIdx = 0; tIdx < numTiles; ++tIdx) {
                        const float err = shifts[fIdx].err[tIdx];
                        if (err > effMotionThresh) {
                            effTileDx[tIdx] = shifts[fIdx].medDx;
                            effTileDy[tIdx] = shifts[fIdx].medDy;
                            effTileConf[tIdx] = 0.0f;
                        } else {
                            effTileDx[tIdx] = shifts[fIdx].dx[tIdx];
                            effTileDy[tIdx] = shifts[fIdx].dy[tIdx];
                            effTileConf[tIdx] = clampf(1.0f - (err / std::max(1e-4f, effMotionThresh)), 0.25f, 1.0f);
                        }
                    }
                }

                const float invTileSz = 1.0f / static_cast<float>(tileSensorSize);
                for (int iy = 0; iy < rawH; ++iy) {
                    const int oddY = iy & 1;
                    const int phaseBase = oddY * 2;
                    const int chanEven = cfaAtPhase(cfa, 0, oddY);
                    const int chanOdd = cfaAtPhase(cfa, 1, oddY);
                    const float fyCoord = static_cast<float>(iy) * invTileSz - 0.5f;
                    const int tr0 = std::max(0, std::min(gridRows - 1, static_cast<int>(std::floor(fyCoord))));
                    const int tr1 = std::min(gridRows - 1, tr0 + 1);
                    const float wy1 = clampf(fyCoord - static_cast<float>(tr0), 0.0f, 1.0f);
                    const float wy0 = 1.0f - wy1;
                    const float* normRow = isRef ? (refNorm.data() + static_cast<size_t>(iy) * rawW) : nullptr;
                    const uint16_t* rawRow = fullU16Ptr ? (fullU16Ptr + static_cast<size_t>(iy) * rawW) : nullptr;
                    const int iyPartner = std::max(0, std::min(rawH - 1, iy ^ 1));
                    const float* normPartnerRow = isRef ? (refNorm.data() + static_cast<size_t>(iyPartner) * rawW) : nullptr;
                    const uint16_t* rawPartnerRow = fullU16Ptr ? (fullU16Ptr + static_cast<size_t>(iyPartner) * rawW) : nullptr;
                    const int phasePartnerBase = (iyPartner & 1) * 2;
                    const cv::Vec3f* gRow = refGrad.ptr<cv::Vec3f>(iy);

                    if (!isRef) {
                        const int trCount = std::min(gridRows - 1, iy / tileSensorSize);
                        double locT = 0.0, locR = 0.0;
                        for (int tc = 0; tc < gridCols; ++tc) {
                            locT += 1.0;
                            if (shifts[fIdx].err[static_cast<size_t>(trCount) * gridCols + tc] > effMotionThresh) locR += 1.0;
                        }
                        double curT = totalTilesChecked.load();
                        while (!totalTilesChecked.compare_exchange_weak(curT, curT + locT)) {}
                        double curR = totalRejected.load();
                        while (!totalRejected.compare_exchange_weak(curR, curR + locR)) {}
                    }

                    for (int ix = 0; ix < rawW; ++ix) {
                        float dx = 0.0f, dy = 0.0f, tileConf = 1.25f;
                        if (!isRef) {
                            const float fxCoord = static_cast<float>(ix) * invTileSz - 0.5f;
                            const int tc0 = std::max(0, std::min(gridCols - 1, static_cast<int>(std::floor(fxCoord))));
                            const int tc1 = std::min(gridCols - 1, tc0 + 1);
                            const float wx1 = clampf(fxCoord - static_cast<float>(tc0), 0.0f, 1.0f);
                            const float wx0 = 1.0f - wx1;
                            const size_t i00 = static_cast<size_t>(tr0) * gridCols + tc0;
                            const size_t i10 = static_cast<size_t>(tr0) * gridCols + tc1;
                            const size_t i01 = static_cast<size_t>(tr1) * gridCols + tc0;
                            const size_t i11 = static_cast<size_t>(tr1) * gridCols + tc1;
                            const float w00 = wy0 * wx0, w10 = wy0 * wx1, w01 = wy1 * wx0, w11 = wy1 * wx1;
                            dx = effTileDx[i00] * w00 + effTileDx[i10] * w10 + effTileDx[i01] * w01 + effTileDx[i11] * w11;
                            dy = effTileDy[i00] * w00 + effTileDy[i10] * w10 + effTileDy[i01] * w01 + effTileDy[i11] * w11;
                            tileConf = effTileConf[i00] * w00 + effTileConf[i10] * w10 + effTileConf[i01] * w01 + effTileConf[i11] * w11;
                            if (tileConf <= 1e-4f) continue;
                        }
                        const int oddX = ix & 1;
                        const float valRaw = normRow
                                ? normRow[ix]
                                : clampf((static_cast<float>(rawRow[ix]) - bl[phaseBase + oddX]) * invDen[phaseBase + oddX], 0.0f, 1.0f);
                        float expW = 1.0f;
                        if (cfg.hdrBracket) {
                            if (!isDarkestBracket) {
                                const int ixP = std::max(0, std::min(rawW - 1, ix ^ 1));
                                const float q01 = normRow ? normRow[ixP]
                                        : clampf((static_cast<float>(rawRow[ixP]) - bl[phaseBase + (ixP & 1)]) * invDen[phaseBase + (ixP & 1)], 0.0f, 1.0f);
                                const float q10 = normPartnerRow ? normPartnerRow[ix]
                                        : clampf((static_cast<float>(rawPartnerRow[ix]) - bl[phasePartnerBase + oddX]) * invDen[phasePartnerBase + oddX], 0.0f, 1.0f);
                                const float q11 = normPartnerRow ? normPartnerRow[ixP]
                                        : clampf((static_cast<float>(rawPartnerRow[ixP]) - bl[phasePartnerBase + (ixP & 1)]) * invDen[phasePartnerBase + (ixP & 1)], 0.0f, 1.0f);
                                const float quadMax = std::max(std::max(valRaw, q01), std::max(q10, q11));
                                if (quadMax >= 0.90f) continue;
                                const float u = clampf((quadMax - 0.72f) / 0.18f, 0.0f, 1.0f);
                                expW = shadowPref * (1.0f - (u * u * (3.0f - 2.0f * u)));
                            } else {
                                expW = std::max(0.45f, shadowPref);
                            }
                            if (fEvGain < 0.70f) {
                                expW /= (1.0f + 18.0f * gRow[ix][2]);
                            }
                            if (expW <= 1e-4f) continue;
                        }
                        const float val = valRaw * fEvGain;
                        if (!isRef) {
                            const int rIx = std::max(0, std::min(rawW - 2, (static_cast<int>(std::llround(static_cast<float>(ix) - dx)) & ~1))) + oddX;
                            const int rIy = std::max(0, std::min(rawH - 2, (static_cast<int>(std::llround(static_cast<float>(iy) - dy)) & ~1))) + oddY;
                            const float refV = refNorm[static_cast<size_t>(rIy) * rawW + rIx];
                            if (refV < 0.85f && valRaw < 0.90f) {
                                const float diff = std::abs(val - refV);
                                const float tol = cfg.hdrBracket
                                        ? (0.08f + 0.35f * std::min(refV, val))
                                        : (0.05f + 0.25f * std::min(refV, val));
                                if (diff > tol) {
                                    const float over = (diff - tol) / tol;
                                    expW *= clampf(std::exp(-over * over * (cfg.hdrBracket ? 2.5f : 3.0f)), 0.0f, 1.0f);
                                    if (expW <= 1e-4f) continue;
                                }
                            }
                        }
                        const int chan = oddX ? chanOdd : chanEven;
                        const int tx = std::max(0, std::min(rawW - 1, static_cast<int>(std::llround(static_cast<float>(ix) - dx))));
                        const int ty = std::max(0, std::min(rawH - 1, static_cast<int>(std::llround(static_cast<float>(iy) - dy))));
                        const float w = tileConf * expW;
                        if (w > 1e-4f) {
                            float* pix = tripodAcc.data() + (static_cast<size_t>(ty) * rawW + static_cast<size_t>(tx)) * 6u;
                            pix[chan] += w * val;
                            pix[3 + chan] += w;
                        }
                    }
                }
            }
            cv::Mat tripodCamRgb1x(rawH, rawW, CV_32FC3);
            for (int y = 0; y < rawH; ++y) {
                const float* sp = tripodAcc.data() + static_cast<size_t>(y) * rawW * 6u;
                const cv::Vec3f* rd = refDemosaic.ptr<cv::Vec3f>(y);
                cv::Vec3f* dr = tripodCamRgb1x.ptr<cv::Vec3f>(y);
                for (int x = 0; x < rawW; ++x) {
                    const float* p = sp + static_cast<size_t>(x) * 6u;
                    dr[x] = cv::Vec3f(
                        p[3] > 1e-4f ? (p[0] / p[3]) : rd[x][0] * refEvGain,
                        p[4] > 1e-4f ? (p[1] / p[4]) : rd[x][1] * refEvGain,
                        p[5] > 1e-4f ? (p[2] / p[5]) : rd[x][2] * refEvGain);
                }
            }
            tripodAcc.clear();
            tripodAcc.shrink_to_fit();

            cv::resize(tripodCamRgb1x, tripodUpRgb, cv::Size(outW, outH), 0.0, 0.0, cv::INTER_LANCZOS4);
            tripodCamRgb1x.release();
            cv::Mat blurUp;
            cv::GaussianBlur(tripodUpRgb, blurUp, cv::Size(0, 0), 1.0);
            for (int y = 0; y < outH; ++y) {
                cv::Vec3f* uRow = tripodUpRgb.ptr<cv::Vec3f>(y);
                const cv::Vec3f* bRow = blurUp.ptr<cv::Vec3f>(y);
                for (int x = 0; x < outW; ++x) {
                    for (int c = 0; c < 3; ++c) {
                        uRow[x][c] = std::max(0.0f, uRow[x][c] + 0.30f * (uRow[x][c] - bRow[x][c]));
                    }
                }
            }
        }

        std::vector<uint16_t> tmpBandU16;
        for (int oyBase = 0; oyBase < outH; oyBase += outBandH) {
            const int bandRows = std::min(outBandH, outH - oyBase);
            if (!useTripodPath) {
                // Seed acc6 with edge-directed demosaiced reference prior (eliminates 4-px R/B gaps & zippering)
                constexpr float kPriorW = 0.14f;
                const float invScaleF = 1.0f / scaleF;
                for (int r = 0; r < bandRows; ++r) {
                    const float sy = clampf((static_cast<float>(oyBase + r) + 0.5f) * invScaleF - 0.5f, 0.0f, static_cast<float>(rawH - 1));
                    const int y0 = static_cast<int>(std::floor(sy));
                    const int y1 = std::min(rawH - 1, y0 + 1);
                    const float ay = sy - static_cast<float>(y0);
                    const cv::Vec3f* rd0 = refDemosaic.ptr<cv::Vec3f>(y0);
                    const cv::Vec3f* rd1 = refDemosaic.ptr<cv::Vec3f>(y1);
                    float* dst = acc6.data() + static_cast<size_t>(r) * outW * 6u;
                    for (int ox = 0; ox < outW; ++ox) {
                        const float sx = clampf((static_cast<float>(ox) + 0.5f) * invScaleF - 0.5f, 0.0f, static_cast<float>(rawW - 1));
                        const int x0 = static_cast<int>(std::floor(sx));
                        const int x1 = std::min(rawW - 1, x0 + 1);
                        const float ax = sx - static_cast<float>(x0);
                        const float w00 = (1.0f - ay) * (1.0f - ax);
                        const float w10 = (1.0f - ay) * ax;
                        const float w01 = ay * (1.0f - ax);
                        const float w11 = ay * ax;
                        const cv::Vec3f rgb = (rd0[x0] * w00 + rd0[x1] * w10 + rd1[x0] * w01 + rd1[x1] * w11) * refEvGain;
                        float* p = dst + static_cast<size_t>(ox) * 6u;
                        p[0] = kPriorW * rgb[0];
                        p[1] = kPriorW * rgb[1];
                        p[2] = kPriorW * rgb[2];
                        p[3] = kPriorW;
                        p[4] = kPriorW;
                        p[5] = kPriorW;
                    }
                }
            }

            const int iyBand0 = std::max(0, static_cast<int>(std::floor(static_cast<float>(oyBase) / effSplatScaleF - splatPadIn)));
            const int iyBand1 = std::min(rawH, static_cast<int>(std::ceil(static_cast<float>(oyBase + bandRows) / effSplatScaleF + splatPadIn)));

            // Disjoint output row sub-bands per thread -> ZERO synchronization overhead during accumulation!
            auto splatFrameParallel = [&](const uint16_t* bandU16Ptr, const float* normFullPtr, int fIdx) {
                const bool isRef = (fIdx == refIdx);
                const float fEvGain = cfg.hdrBracket ? frameEvGain[static_cast<size_t>(fIdx)] : 1.0f;
                const bool isDarkestBracket = !cfg.hdrBracket || (fEvGain >= maxFrameEvGain * 0.82f);
                const float shadowPref = clampf(1.0f / std::max(0.35f, fEvGain), 0.40f, 3.0f);

                // Precompute smoothed per-tile shift & confidence table for continuous C0 warp interpolation (eliminates 32px box seams)
                std::vector<float> effTileDx, effTileDy, effTileConf;
                if (!isRef) {
                    effTileDx.resize(numTiles);
                    effTileDy.resize(numTiles);
                    effTileConf.resize(numTiles);
                    for (size_t tIdx = 0; tIdx < numTiles; ++tIdx) {
                        const float err = shifts[fIdx].err[tIdx];
                        if (err > effMotionThresh) {
                            effTileDx[tIdx] = shifts[fIdx].medDx;
                            effTileDy[tIdx] = shifts[fIdx].medDy;
                            effTileConf[tIdx] = 0.0f;
                        } else {
                            effTileDx[tIdx] = shifts[fIdx].dx[tIdx];
                            effTileDy[tIdx] = shifts[fIdx].dy[tIdx];
                            effTileConf[tIdx] = clampf(1.0f - (err / std::max(1e-4f, effMotionThresh)), 0.25f, 1.0f);
                        }
                    }
                }

                auto subWorker = [&](int subOy0, int subOy1) {
                    if (subOy1 <= subOy0) return;
                    const int subIy0 = std::max(iyBand0, static_cast<int>(std::floor(static_cast<float>(subOy0) / scaleF - splatPadIn)));
                    const int subIy1 = std::min(iyBand1, static_cast<int>(std::ceil(static_cast<float>(subOy1) / scaleF + splatPadIn)));
                    double locRej = 0.0, locTiles = 0.0;
                    const float invTileSz = 1.0f / static_cast<float>(tileSensorSize);

                    for (int iy = subIy0; iy < subIy1; ++iy) {
                        const uint16_t* rawRow = bandU16Ptr ? (bandU16Ptr + static_cast<size_t>(iy - iyBand0) * rawW) : nullptr;
                        const float* normRow = normFullPtr ? (normFullPtr + static_cast<size_t>(iy) * rawW) : nullptr;
                        const int oddY = iy & 1;
                        const int iyPartner = rawRow
                                ? std::max(iyBand0, std::min(iyBand1 - 1, iy ^ 1))
                                : std::max(0, std::min(rawH - 1, iy ^ 1));
                        const uint16_t* rawPartnerRow = bandU16Ptr ? (bandU16Ptr + static_cast<size_t>(iyPartner - iyBand0) * rawW) : nullptr;
                        const float* normPartnerRow = normFullPtr ? (normFullPtr + static_cast<size_t>(iyPartner) * rawW) : nullptr;
                        const int phaseBase = oddY * 2;
                        const int phasePartnerBase = (iyPartner & 1) * 2;
                        const int chanEven = cfaAtPhase(cfa, 0, oddY);
                        const int chanOdd = cfaAtPhase(cfa, 1, oddY);

                        // Vertical bilinear coordinate between tile centers
                        const float fyCoord = static_cast<float>(iy) * invTileSz - 0.5f;
                        const int tr0 = std::max(0, std::min(gridRows - 1, static_cast<int>(std::floor(fyCoord))));
                        const int tr1 = std::min(gridRows - 1, tr0 + 1);
                        const float wy1 = clampf(fyCoord - static_cast<float>(tr0), 0.0f, 1.0f);
                        const float wy0 = 1.0f - wy1;

                        if (!isRef) {
                            const int trCount = std::min(gridRows - 1, iy / tileSensorSize);
                            for (int tc = 0; tc < gridCols; ++tc) {
                                locTiles += 1.0;
                                if (shifts[fIdx].err[static_cast<size_t>(trCount) * gridCols + tc] > effMotionThresh) {
                                    locRej += 1.0;
                                }
                            }
                        }

                        for (int ix = 0; ix < rawW; ++ix) {
                            float dx = 0.0f, dy = 0.0f, tileConf = 1.25f;
                            if (!isRef) {
                                const float fxCoord = static_cast<float>(ix) * invTileSz - 0.5f;
                                const int tc0 = std::max(0, std::min(gridCols - 1, static_cast<int>(std::floor(fxCoord))));
                                const int tc1 = std::min(gridCols - 1, tc0 + 1);
                                const float wx1 = clampf(fxCoord - static_cast<float>(tc0), 0.0f, 1.0f);
                                const float wx0 = 1.0f - wx1;

                                const size_t i00 = static_cast<size_t>(tr0) * gridCols + tc0;
                                const size_t i10 = static_cast<size_t>(tr0) * gridCols + tc1;
                                const size_t i01 = static_cast<size_t>(tr1) * gridCols + tc0;
                                const size_t i11 = static_cast<size_t>(tr1) * gridCols + tc1;
                                const float w00 = wy0 * wx0, w10 = wy0 * wx1, w01 = wy1 * wx0, w11 = wy1 * wx1;

                                dx = effTileDx[i00] * w00 + effTileDx[i10] * w10 + effTileDx[i01] * w01 + effTileDx[i11] * w11;
                                dy = effTileDy[i00] * w00 + effTileDy[i10] * w10 + effTileDy[i01] * w01 + effTileDy[i11] * w11;
                                tileConf = effTileConf[i00] * w00 + effTileConf[i10] * w10 + effTileConf[i01] * w01 + effTileConf[i11] * w11;
                                if (tileConf <= 1e-4f) continue;
                            }

                            const float targetY = (static_cast<float>(iy) - dy) * scaleF;
                            const int cy0 = std::max(subOy0, static_cast<int>(std::floor(targetY - splatRadiusOut)));
                            const int cy1 = std::min(subOy1 - 1, static_cast<int>(std::ceil(targetY + splatRadiusOut)));
                            if (cy1 < cy0) continue;

                            const int oddX = ix & 1;
                            const float valRaw = normRow
                                    ? normRow[ix]
                                    : clampf((static_cast<float>(rawRow[ix]) - bl[phaseBase + oddX]) * invDen[phaseBase + oddX], 0.0f, 1.0f);

                            float expW = 1.0f;
                            if (cfg.hdrBracket) {
                                if (!isDarkestBracket) {
                                    // Check full 2x2 Bayer quad so G clipping never leaves R/B behind (prevents magenta highlights)
                                    const int ixP = std::max(0, std::min(rawW - 1, ix ^ 1));
                                    const float q01 = normRow ? normRow[ixP]
                                            : clampf((static_cast<float>(rawRow[ixP]) - bl[phaseBase + (ixP & 1)]) * invDen[phaseBase + (ixP & 1)], 0.0f, 1.0f);
                                    const float q10 = normPartnerRow ? normPartnerRow[ix]
                                            : clampf((static_cast<float>(rawPartnerRow[ix]) - bl[phasePartnerBase + oddX]) * invDen[phasePartnerBase + oddX], 0.0f, 1.0f);
                                    const float q11 = normPartnerRow ? normPartnerRow[ixP]
                                            : clampf((static_cast<float>(rawPartnerRow[ixP]) - bl[phasePartnerBase + (ixP & 1)]) * invDen[phasePartnerBase + (ixP & 1)], 0.0f, 1.0f);
                                    const float quadMax = std::max(std::max(valRaw, q01), std::max(q10, q11));
                                    if (quadMax >= 0.90f) continue;
                                    const float u = clampf((quadMax - 0.72f) / 0.18f, 0.0f, 1.0f);
                                    const float hiKeep = 1.0f - (u * u * (3.0f - 2.0f * u));
                                    expW = shadowPref * hiKeep;
                                } else {
                                    expW = std::max(0.45f, shadowPref);
                                }
                                if (expW <= 1e-4f) continue;
                            }

                            const float val = valRaw * fEvGain;
                            if (cfg.hdrBracket && scale >= 2 && fEvGain < 0.70f) {
                                // Protect 2x fine edge/text sharpness from +2.5 EV long-exposure blur
                                const float edgeStr = refGrad.ptr<cv::Vec3f>(iy)[ix][2];
                                expW /= (1.0f + 18.0f * edgeStr);
                                if (expW <= 1e-4f) continue;
                            }
                            if (!isRef) {
                                // Per-pixel spatial deghosting (active for both HDR and non-HDR 48 MP+)
                                const int rIx = std::max(0, std::min(rawW - 2, (static_cast<int>(std::llround(static_cast<float>(ix) - dx)) & ~1))) + oddX;
                                const int rIy = std::max(0, std::min(rawH - 2, (static_cast<int>(std::llround(static_cast<float>(iy) - dy)) & ~1))) + oddY;
                                const float refV = refNorm[static_cast<size_t>(rIy) * rawW + rIx];
                                if (refV < 0.85f && valRaw < 0.90f) {
                                    const float diff = std::abs(val - refV);
                                    const float tol = cfg.hdrBracket
                                            ? (0.08f + 0.35f * std::min(refV, val))
                                            : (0.05f + 0.25f * std::min(refV, val));
                                    if (diff > tol) {
                                        const float over = (diff - tol) / tol;
                                        expW *= clampf(std::exp(-over * over * (cfg.hdrBracket ? 2.5f : 3.0f)), 0.0f, 1.0f);
                                        if (expW <= 1e-4f) continue;
                                    }
                                }
                            }
                            const int chan = oddX ? chanOdd : chanEven;
                            const float targetX = (static_cast<float>(ix) - dx) * scaleF;
                            const int cx0 = std::max(0, static_cast<int>(std::floor(targetX - splatRadiusOut)));
                            const int cx1 = std::min(outW - 1, static_cast<int>(std::ceil(targetX + splatRadiusOut)));
                            if (scale >= 2) {
                                // Gradient-guided anisotropic Gaussian kernel (Wronski et al. style: crisp across edges, fills along edges)
                                const cv::Vec3f grad = refGrad.ptr<cv::Vec3f>(iy)[ix];
                                const float nx = grad[0], ny = grad[1], edgeStr = grad[2];
                                const float tx = -ny, ty = nx;
                                const float sigmaPerp = 0.85f - 0.35f * edgeStr;
                                const float sigmaPara = 0.85f + 0.30f * edgeStr;
                                const float inv2Perp2 = 0.5f / (sigmaPerp * sigmaPerp);
                                const float inv2Para2 = 0.5f / (sigmaPara * sigmaPara);
                                const float baseW = tileConf * expW;
                                for (int cy = cy0; cy <= cy1; ++cy) {
                                    const float ddy = static_cast<float>(cy) - targetY;
                                    float* dRow = acc6.data() + static_cast<size_t>(cy - oyBase) * outW * 6u;
                                    for (int cx = cx0; cx <= cx1; ++cx) {
                                        const float ddx = static_cast<float>(cx) - targetX;
                                        const float dPerp = ddx * nx + ddy * ny;
                                        const float dPara = ddx * tx + ddy * ty;
                                        const float exponent = dPerp * dPerp * inv2Perp2 + dPara * dPara * inv2Para2;
                                        if (exponent > 6.5f) continue;
                                        const float w = baseW * std::exp(-exponent);
                                        if (w > 1e-4f) {
                                            float* pix = dRow + static_cast<size_t>(cx) * 6u;
                                            pix[chan] += w * val;
                                            pix[3 + chan] += w;
                                        }
                                    }
                                }
                            } else {
                                for (int cy = cy0; cy <= cy1; ++cy) {
                                    const float wy = std::max(0.0f, 1.0f - splatSlope * std::abs(static_cast<float>(cy) - targetY));
                                    if (wy <= 1e-3f) continue;
                                    float* dRow = acc6.data() + static_cast<size_t>(cy - oyBase) * outW * 6u;
                                    const float confY = tileConf * wy * expW;
                                    for (int cx = cx0; cx <= cx1; ++cx) {
                                        const float wx = std::max(0.0f, 1.0f - splatSlope * std::abs(static_cast<float>(cx) - targetX));
                                        const float w = confY * wx;
                                        if (w > 1e-4f) {
                                            float* pix = dRow + static_cast<size_t>(cx) * 6u;
                                            pix[chan] += w * val;
                                            pix[3 + chan] += w;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!isRef && locTiles > 0.0) {
                        double curT = totalTilesChecked.load();
                        while (!totalTilesChecked.compare_exchange_weak(curT, curT + locTiles)) {}
                        double curR = totalRejected.load();
                        while (!totalRejected.compare_exchange_weak(curR, curR + locRej)) {}
                    }
                };

                if (workers == 1 || bandRows < 32) {
                    subWorker(oyBase, oyBase + bandRows);
                } else {
                    std::vector<std::thread> ts;
                    for (int t = 0; t < workers; ++t) {
                        const int s0 = oyBase + (bandRows * t) / workers;
                        const int s1 = oyBase + (bandRows * (t + 1)) / workers;
                        ts.emplace_back(subWorker, s0, s1);
                    }
                    for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
                }
            };

            if (!useTripodPath) {
                splatFrameParallel(nullptr, refNorm.data(), refIdx);
                for (int f = 0; f < numFrames; ++f) {
                    if (f == refIdx || !frames[f] || shifts[f].dx.size() != numTiles) continue;
                    if (unpackRowsToU16(*frames[f], iyBand0, iyBand1 - iyBand0, tmpBandU16)) {
                        splatFrameParallel(tmpBandU16.data(), nullptr, f);
                    }
                }
            }

            // Convert accumulated sensor R,G,B -> Linear sRGB (with exact shared CurveAndLutMath LUT support!)
            auto finalizeBand = [&](int rStart, int rEnd) {
                static const float kIdent[9] = { 1,0,0, 0,1,0, 0,0,1 };
                const float* tMat = cfg.rec709ToTarget3x3 ? cfg.rec709ToTarget3x3 : kIdent;
                const float* invMat = cfg.targetToRec7093x3 ? cfg.targetToRec7093x3 : kIdent;
                const float dMinDef[3] = { 0.0f, 0.0f, 0.0f };
                const float dMaxDef[3] = { 1.0f, 1.0f, 1.0f };
                const float* dMin = cfg.domainMin3 ? cfg.domainMin3 : dMinDef;
                const float* dMax = cfg.domainMax3 ? cfg.domainMax3 : dMaxDef;
                const bool useLut = cfg.applyLut && cfg.lutSize >= 2 && cfg.lutRgbData != nullptr;

                for (int r = rStart; r < rEnd; ++r) {
                    const int oy = oyBase + r;
                    const int iyApprox = oy / scale;
                    const float* sPix = acc6.data() + static_cast<size_t>(r) * outW * 6u;
                    const cv::Vec3f* tRow = useTripodPath ? tripodUpRgb.ptr<cv::Vec3f>(oy) : nullptr;
                    uint16_t* dstRow = out.outLinearRgb16.ptr<uint16_t>(oy);

                    for (int ox = 0; ox < outW; ++ox) {
                        float sr, sg, sb;
                        if (tRow) {
                            sr = tRow[ox][0];
                            sg = tRow[ox][1];
                            sb = tRow[ox][2];
                        } else {
                            const float* p = sPix + static_cast<size_t>(ox) * 6u;
                            const int ixApprox = ox / scale;
                            auto resolveChan = [&](int c) -> float {
                                if (p[3 + c] > 0.005f) return p[c] / p[3 + c];
                                float nSum = 0.0f, nW = 0.0f;
                                for (int dr = -1; dr <= 1; ++dr) {
                                    const int nr = r + dr;
                                    if (nr < 0 || nr >= bandRows) continue;
                                    const float* nRow = acc6.data() + static_cast<size_t>(nr) * outW * 6u;
                                    for (int dx = -1; dx <= 1; ++dx) {
                                        const int nx = ox + dx;
                                        if (nx < 0 || nx >= outW) continue;
                                        const float* np = nRow + static_cast<size_t>(nx) * 6u;
                                        if (np[3 + c] > 0.005f) {
                                            nSum += np[c];
                                            nW += np[3 + c];
                                        }
                                    }
                                }
                                return (nW > 0.005f) ? (nSum / nW) : sampleRefBilinear(iyApprox, ixApprox, c);
                            };
                            sr = resolveChan(0);
                            sg = resolveChan(1);
                            sb = resolveChan(2);
                        }

                        const float hiMax = cfg.hdrBracket ? maxFrameEvGain : 1.0f;
                        const float rawPeakRatio = std::max(sr, std::max(sg, sb)) / std::max(1e-4f, hiMax);
                        sr = std::min(sr, cap0 * hiMax);
                        sg = std::min(sg, cap1 * hiMax);
                        sb = std::min(sb, cap2 * hiMax);

                        float linR = std::max(0.0f, m00 * sr + m01 * sg + m02 * sb);
                        float linG = std::max(0.0f, m10 * sr + m11 * sg + m12 * sb);
                        float linB = std::max(0.0f, m20 * sr + m21 * sg + m22 * sb);
                        // Smooth neutral desaturation when sensor channels hit ceiling (>= 90% ADU) so G clipping never turns highlights magenta
                        if (rawPeakRatio > 0.90f) {
                            const float desatU = clampf((rawPeakRatio - 0.90f) / 0.09f, 0.0f, 1.0f);
                            const float sDesat = desatU * desatU * (3.0f - 2.0f * desatU);
                            const float lPeak = std::max(linR, std::max(linG, linB));
                            linR = linR + (lPeak - linR) * sDesat;
                            linG = linG + (lPeak - linG) * sDesat;
                            linB = linB + (lPeak - linB) * sDesat;
                        }
                        if (cfg.hdrBracket && needGuidedMap && !keepUnbakedLinearDng) {
                            const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                            if (lum > 1e-6f) {
                                const float guideLog = std::log(lum + 1e-4f);
                                float baseLog = guideLog;
                                if (guideMap.valid) {
                                    guideMap.evalBaseLog(
                                        (static_cast<float>(ox) + 0.5f) / static_cast<float>(outW),
                                        (static_cast<float>(oy) + 0.5f) / static_cast<float>(outH),
                                        guideLog,
                                        baseLog);
                                }
                                const float detailLog = clampf(guideLog - baseLog, -0.65f, 0.65f);
                                const float yBase = std::max(1e-5f, std::exp(baseLog) - 1e-4f);
                                const float baseBoost = 1.0f + 6.0f / std::pow(1.0f + yBase / 0.085f, 1.45f);
                                const float yLift = yBase * baseBoost;
                                const float w2 = guideMap.whiteRef * guideMap.whiteRef;
                                const float yBaseOut = std::min(0.985f, (yLift * (1.0f + yLift / w2)) / (1.0f + yLift));
                                const float yOut = std::min(1.0f, yBaseOut * std::exp(detailLog * 1.08f));
                                const float k = clampf(yOut / lum, 0.04f, 8.5f);
                                linR *= k;
                                linG *= k;
                                linB *= k;
                                const float maxC = std::max(linR, std::max(linG, linB));
                                if (maxC > 0.98f) {
                                    const float cRatio = 0.98f + 0.02f * ((maxC - 0.98f) / (1.0f + (maxC - 0.98f)));
                                    const float s = cRatio / maxC;
                                    linR *= s;
                                    linG *= s;
                                    linB *= s;
                                }
                            }
                        }
                        if (std::abs(cfg.colorShadow) > 1e-4f) {
                            const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                            const float shadowMask = std::exp(-lum * 8.0f);
                            const float lift = cfg.colorShadow * 0.08f * shadowMask * hiScale;
                            linR = std::max(0.0f, linR + lift);
                            linG = std::max(0.0f, linG + lift);
                            linB = std::max(0.0f, linB + lift);
                        }
                        if (std::abs(cfg.colorChroma - 1.0f) > 1e-4f) {
                            const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                            linR = std::max(0.0f, lum + (linR - lum) * cfg.colorChroma);
                            linG = std::max(0.0f, lum + (linG - lum) * cfg.colorChroma);
                            linB = std::max(0.0f, lum + (linB - lum) * cfg.colorChroma);
                        }

                        if (!hdrLumPlanar.empty() && ((fuseDiv == 1) || (((oy & 1) == 0) && ((ox & 1) == 0)))) {
                            const int fx = (fuseDiv == 2) ? (ox >> 1) : ox;
                            const int fy = (fuseDiv == 2) ? (oy >> 1) : oy;
                            if (fx < fuseW && fy < fuseH) {
                                hdrLumPlanar.ptr<float>(fy)[fx] = std::max(0.0f, 0.2126f * linR + 0.7152f * linG + 0.0722f * linB);
                            }
                        }

                        if (keepUnbakedLinearDng && !cfg.useLaplacianFusion && !finishedUnrotBgr8.empty()) {
                            float gr = linR, gg = linG, gb = linB;
                            const float lum = 0.2126f * gr + 0.7152f * gg + 0.0722f * gb;
                            if (lum > 1e-6f) {
                                const float guideLog = std::log(lum + 1e-4f);
                                float baseLog = guideLog;
                                if (guideMap.valid) {
                                    guideMap.evalBaseLog(
                                        (static_cast<float>(ox) + 0.5f) / static_cast<float>(outW),
                                        (static_cast<float>(oy) + 0.5f) / static_cast<float>(outH),
                                        guideLog,
                                        baseLog);
                                }
                                const float detailLog = clampf(guideLog - baseLog, -0.65f, 0.65f);
                                const float yBase = std::max(1e-5f, std::exp(baseLog) - 1e-4f);
                                const float baseBoost = 1.0f + 6.0f / std::pow(1.0f + yBase / 0.085f, 1.45f);
                                const float yLift = yBase * baseBoost;
                                const float w2 = guideMap.whiteRef * guideMap.whiteRef;
                                const float yBaseOut = std::min(0.985f, (yLift * (1.0f + yLift / w2)) / (1.0f + yLift));
                                const float yOut = std::min(1.0f, yBaseOut * std::exp(detailLog * 1.08f));
                                const float k = clampf(yOut / lum, 0.04f, 8.5f);
                                gr *= k; gg *= k; gb *= k;
                            }
                            uint8_t* dstB = finishedUnrotBgr8.ptr<uint8_t>(oy);
                            dstB[ox * 3 + 0] = static_cast<uint8_t>(clampf(srgbEncode01(gb) * 255.0f + 0.5f, 0.0f, 255.0f));
                            dstB[ox * 3 + 1] = static_cast<uint8_t>(clampf(srgbEncode01(gg) * 255.0f + 0.5f, 0.0f, 255.0f));
                            dstB[ox * 3 + 2] = static_cast<uint8_t>(clampf(srgbEncode01(gr) * 255.0f + 0.5f, 0.0f, 255.0f));
                        }

                        if (useLut) {
                            const float tR = (cfg.curveMode == 9) ? (tMat[0]*linR + tMat[1]*linG + tMat[2]*linB) : std::max(0.0f, tMat[0]*linR + tMat[1]*linG + tMat[2]*linB);
                            const float tG = (cfg.curveMode == 9) ? (tMat[3]*linR + tMat[4]*linG + tMat[5]*linB) : std::max(0.0f, tMat[3]*linR + tMat[4]*linG + tMat[5]*linB);
                            const float tB = (cfg.curveMode == 9) ? (tMat[6]*linR + tMat[7]*linG + tMat[8]*linB) : std::max(0.0f, tMat[6]*linR + tMat[7]*linG + tMat[8]*linB);

                            float gr = encodeCurveCpp(tR, cfg.curveMode);
                            float gg = encodeCurveCpp(tG, cfg.curveMode);
                            float gb = encodeCurveCpp(tB, cfg.curveMode);

                            sampleLut3DTrilinear(gr, gg, gb, cfg.lutSize, cfg.lutRgbData, dMin, dMax, gr, gg, gb);
                            if (cfg.monitorAsRec709 && cfg.curveMode != 0) {
                                const float dR = decodeCurveCpp(gr, cfg.curveMode);
                                const float dG = decodeCurveCpp(gg, cfg.curveMode);
                                const float dB = decodeCurveCpp(gb, cfg.curveMode);
                                const float rr = std::max(0.0f, invMat[0]*dR + invMat[1]*dG + invMat[2]*dB);
                                const float rg = std::max(0.0f, invMat[3]*dR + invMat[4]*dG + invMat[5]*dB);
                                const float rb = std::max(0.0f, invMat[6]*dR + invMat[7]*dG + invMat[8]*dB);
                                gr = encodeCurveCpp(rr, 0);
                                gg = encodeCurveCpp(rg, 0);
                                gb = encodeCurveCpp(rb, 0);
                            }
                            linR = decodeCurveCpp(gr, 0);
                            linG = decodeCurveCpp(gg, 0);
                            linB = decodeCurveCpp(gb, 0);
                        }

                        const float invHiScale = 1.0f / hiScale;
                        const int dIdx = ox * 3;
                        dstRow[dIdx + 0] = static_cast<uint16_t>(clampf((linR * invHiScale) * 65535.0f + 0.5f, 0.0f, 65535.0f));
                        dstRow[dIdx + 1] = static_cast<uint16_t>(clampf((linG * invHiScale) * 65535.0f + 0.5f, 0.0f, 65535.0f));
                        dstRow[dIdx + 2] = static_cast<uint16_t>(clampf((linB * invHiScale) * 65535.0f + 0.5f, 0.0f, 65535.0f));
                    }
                }
            };

            if (workers == 1) {
                finalizeBand(0, bandRows);
            } else {
                std::vector<std::thread> ts;
                for (int t = 0; t < workers; ++t) ts.emplace_back(finalizeBand, (bandRows * t) / workers, (bandRows * (t + 1)) / workers);
                for (size_t t = 0; t < ts.size(); ++t) ts[t].join();
            }

            if (onProgress) onProgress(40 + (48 * std::min(outH, oyBase + bandRows)) / outH);
        }

        // Free band working memory before Laplacian pyramid finishing
        refNorm.clear();
        refNorm.shrink_to_fit();
        acc6.clear();
        acc6.shrink_to_fit();

        if (!hdrLumPlanar.empty()) {
            const auto& effFaces = !cfg.faceRectsNorm.empty() ? cfg.faceRectsNorm : out.refMetadata.faceRectsNorm;
            buildLaplacianHdrFinishedBgr8(hdrLumPlanar, out.outLinearRgb16, hiScale, effFaces, out.outFinishedBgr8);
            hdrLumPlanar.release();
        } else if (!finishedUnrotBgr8.empty()) {
            out.outFinishedBgr8 = finishedUnrotBgr8;
        }
        if (onProgress) onProgress(95);

        out.mergedFrames = numFrames;
        const double tcTot = totalTilesChecked.load();
        out.meanGhostFraction = tcTot > 0.0 ? (totalRejected.load() / tcTot) : 0.0;
        out.mergeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tAfterAlign).count();
        out.success = true;
        return out;
    }
}
