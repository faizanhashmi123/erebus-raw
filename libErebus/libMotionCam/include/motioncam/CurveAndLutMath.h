/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>

namespace motioncam {

    /**
     * Exact vendor whitepaper OETF (linear -> encoded [0,1]) shared across live GPU shader,
     * single LUT-baked Linear DNG export, and Super-Resolution Linear DNG finalization.
     */
    inline float encodeCurveCpp(float xIn, int mode) {
        if (mode == 0) {
            float c = std::max(0.0f, std::min(1.0f, xIn));
            return (c < 0.018f) ? (4.5f * c) : std::max(0.0f, std::min(1.0f, 1.099f * std::pow(std::max(c, 1e-6f), 0.45f) - 0.099f));
        }
        if (mode == 1) {
            return std::max(0.0f, std::min(1.0f, xIn));
        }
        float x = (mode == 9) ? xIn : std::max(0.0f, xIn);
        float outVal = 0.0f;
        if (mode == 2) {
            const float linEnd = 0.005f;
            if (x < linEnd) {
                outVal = 8.28360593f * x + 0.09246575f;
            } else {
                outVal = 0.08692876f * std::log(std::max(x + 0.00549407f, 1e-6f)) + 0.53001334f;
            }
        } else if (mode == 3) {
            outVal = (x > 0.010591f)
                ? (0.247190f * std::log10(std::max(5.555556f * x + 0.052272f, 1e-6f)) + 0.385537f)
                : (5.367655f * x + 0.092809f);
        } else if (mode == 4) {
            const float s = (x >= 0.01125000f)
                ? ((420.0f + std::log10(std::max((x + 0.01f) / 0.19f, 1e-6f)) * 261.5f) / 1023.0f)
                : ((x * (171.2102946929f - 95.0f) / 0.01125000f + 95.0f) / 1023.0f);
            outVal = s;
        } else if (mode == 5) {
            outVal = (x < 0.01f)
                ? (5.6f * x + 0.125f)
                : (0.241514f * std::log10(std::max(x + 0.00873f, 1e-6f)) + 0.598206f);
        } else if (mode == 6) {
            const float t = x / 0.9f;
            outVal = (t < 0.014f)
                ? (1.9754798f * t + 0.12512219f)
                : (0.36726845f * std::log10(std::max(t * 14.98325f + 1.0f, 1e-6f)) + 0.12240537f);
        } else if (mode == 7) {
            outVal = (x < 0.00089f)
                ? (8.799461f * x + 0.092864f)
                : (0.245281f * std::log10(std::max(5.555556f * x + 0.064829f, 1e-6f)) + 0.384316f);
        } else if (mode == 8) {
            outVal = (x <= 0.00262409f)
                ? (x * 10.44426855f)
                : ((std::log2(std::max(x + 0.0075f, 1e-6f)) + 7.0f) * 0.07329248f);
        } else if (mode == 9) {
            const float r0 = -0.05641088f;
            if (x < r0) {
                outVal = 0.0f;
            } else if (x < 0.01f) {
                const float d = x - r0;
                outVal = 47.28711236f * d * d;
            } else {
                outVal = 0.08550479f * std::log2(std::max(x + 0.00964052f, 1e-6f)) + 0.69336945f;
            }
        } else if (mode == 10) {
            outVal = (x <= 0.0078125f)
                ? (10.54023774f * x + 0.07290553f)
                : ((std::log2(std::max(x, 1e-6f)) + 9.72f) / 17.52f);
        } else {
            const float c = std::max(0.0f, std::min(1.0f, x));
            outVal = (c <= 0.08333333f)
                ? std::sqrt(std::max(3.0f * c, 0.0f))
                : (0.17883277f * std::log(std::max(12.0f * c - 0.28466892f, 1e-6f)) + 0.55991073f);
        }
        return std::max(0.0f, std::min(1.0f, outVal));
    }

    /**
     * Exact vendor inverse OETF (encoded [0,1] -> scene-linear).
     */
    inline float decodeCurveCpp(float yIn, int mode) {
        const float y = std::max(0.0f, std::min(1.0f, yIn));
        if (mode == 0) return (y < 0.081f) ? (y / 4.5f) : std::pow(std::max((y + 0.099f) / 1.099f, 1e-6f), 1.0f / 0.45f);
        if (mode == 1) return y;
        if (mode == 2) return (y < 0.13388378f) ? ((y - 0.09246575f) / 8.28360593f) : (std::exp(std::max(-15.0f, std::min(8.0f, (y - 0.53001334f) / 0.08692876f))) - 0.00549407f);
        if (mode == 3) return (y <= 0.14965783f) ? ((y - 0.092809f) / 5.367655f) : ((std::pow(10.0f, std::max(-10.0f, std::min(4.0f, (y - 0.385537f) / 0.247190f))) - 0.052272f) / 5.555556f);
        if (mode == 4) return (y < (171.2102947f / 1023.0f)) ? ((y * 1023.0f - 95.0f) * 0.01125f / (171.2102947f - 95.0f)) : (std::pow(10.0f, std::max(-10.0f, std::min(4.0f, (y * 1023.0f - 420.0f) / 261.5f))) * 0.19f - 0.01f);
        if (mode == 5) return (y < 0.181f) ? ((y - 0.125f) / 5.6f) : (std::pow(10.0f, std::max(-10.0f, std::min(4.0f, (y - 0.598206f) / 0.241514f))) - 0.00873f);
        if (mode == 6) {
            const float t = (y <= 0.15277891f) ? ((y - 0.12512219f) / 1.9754798f) : ((std::pow(10.0f, std::max(-10.0f, std::min(4.0f, (y - 0.12240537f) / 0.36726845f))) - 1.0f) / 14.98325f);
            return t * 0.9f;
        }
        if (mode == 7) return (y < 0.10068669f) ? ((y - 0.092864f) / 8.799461f) : ((std::pow(10.0f, std::max(-10.0f, std::min(4.0f, (y - 0.384316f) / 0.245281f))) - 0.064829f) / 5.555556f);
        if (mode == 8) return (y <= 0.02740668f) ? (y / 10.44426855f) : (std::exp2(std::max(-20.0f, std::min(10.0f, y / 0.07329248f - 7.0f))) - 0.0075f);
        if (mode == 9) {
            const float r0 = -0.05641088f;
            if (y <= 0.0f) return r0;
            if (y < 0.20813634f) return r0 + std::sqrt(std::max(0.0f, y / 47.28711236f));
            return std::exp2(std::max(-20.0f, std::min(10.0f, (y - 0.69336945f) / 0.08550479f))) - 0.00964052f;
        }
        if (mode == 10) return (y <= 0.15525114f) ? ((y - 0.07290553f) / 10.54023774f) : std::exp2(std::max(-20.0f, std::min(10.0f, y * 17.52f - 9.72f)));
        return (y <= 0.5f) ? ((y * y) / 3.0f) : ((std::exp(std::max(-15.0f, std::min(10.0f, (y - 0.55991073f) / 0.17883277f))) + 0.28466892f) / 12.0f);
    }

    /**
     * 3D .cube LUT trilinear sampler in Red-fastest layout matching GLSL sampler3D.
     */
    inline void sampleLut3DTrilinear(
        float rIn, float gIn, float bIn,
        int size, const float* data, const float* dmin, const float* dmax,
        float& outR, float& outG, float& outB)
    {
        const float sx = std::max(1e-4f, dmax[0] - dmin[0]);
        const float sy = std::max(1e-4f, dmax[1] - dmin[1]);
        const float sz = std::max(1e-4f, dmax[2] - dmin[2]);
        const float rn = std::max(0.0f, std::min(1.0f, (rIn - dmin[0]) / sx)) * (size - 1);
        const float gn = std::max(0.0f, std::min(1.0f, (gIn - dmin[1]) / sy)) * (size - 1);
        const float bn = std::max(0.0f, std::min(1.0f, (bIn - dmin[2]) / sz)) * (size - 1);

        const int maxIdx = size - 1;
        const int r0 = std::max(0, std::min(maxIdx - 1, static_cast<int>(rn)));
        const int g0 = std::max(0, std::min(maxIdx - 1, static_cast<int>(gn)));
        const int b0 = std::max(0, std::min(maxIdx - 1, static_cast<int>(bn)));
        const int r1 = std::min(maxIdx, r0 + 1);
        const int g1 = std::min(maxIdx, g0 + 1);
        const int b1 = std::min(maxIdx, b0 + 1);
        const float dr = rn - r0;
        const float dg = gn - g0;
        const float db = bn - b0;
        const float omr = 1.0f - dr, omg = 1.0f - dg, omb = 1.0f - db;

        const size_t i000 = (static_cast<size_t>((b0 * size + g0) * size + r0)) * 3u;
        const size_t i100 = (static_cast<size_t>((b0 * size + g0) * size + r1)) * 3u;
        const size_t i010 = (static_cast<size_t>((b0 * size + g1) * size + r0)) * 3u;
        const size_t i110 = (static_cast<size_t>((b0 * size + g1) * size + r1)) * 3u;
        const size_t i001 = (static_cast<size_t>((b1 * size + g0) * size + r0)) * 3u;
        const size_t i101 = (static_cast<size_t>((b1 * size + g0) * size + r1)) * 3u;
        const size_t i011 = (static_cast<size_t>((b1 * size + g1) * size + r0)) * 3u;
        const size_t i111 = (static_cast<size_t>((b1 * size + g1) * size + r1)) * 3u;

        float res[3];
        for (int c = 0; c < 3; ++c) {
            const float c00 = data[i000 + c] * omr + data[i100 + c] * dr;
            const float c10 = data[i010 + c] * omr + data[i110 + c] * dr;
            const float c01 = data[i001 + c] * omr + data[i101 + c] * dr;
            const float c11 = data[i011 + c] * omr + data[i111 + c] * dr;
            const float c0 = c00 * omg + c10 * dg;
            const float c1 = c01 * omg + c11 * dg;
            res[c] = std::max(0.0f, std::min(1.0f, c0 * omb + c1 * db));
        }
        outR = res[0];
        outG = res[1];
        outB = res[2];
    }

} // namespace motioncam
