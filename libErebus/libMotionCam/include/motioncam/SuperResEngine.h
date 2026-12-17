/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef MOTIONCAM_SUPERRES_ENGINE_H
#define MOTIONCAM_SUPERRES_ENGINE_H

#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawImageBuffer.h"
#include <opencv2/core.hpp>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace motioncam {

    struct BurstFrameMetrics {
        int frameIndex = 0;
        int64_t timestampNs = 0;
        double sharpness = 0.0;
        float shiftDxPx = 0.0f;
        float shiftDyPx = 0.0f;
        float subpixelFracPx = 0.0f;
        float ghostFraction = 0.0f;
        bool hasShift = false;
    };

    struct SuperResProbeResult {
        int frameCount = 0;
        int width = 0;
        int height = 0;
        int refIndex = 0;
        double captureSpanMs = 0.0;
        double measuredFps = 0.0;
        double meanAbsDxPx = 0.0;
        double meanAbsDyPx = 0.0;
        double maxShiftPx = 0.0;
        double subpixelRmsPx = 0.0;
        bool hasSubpixelMotion = false;
        std::vector<BurstFrameMetrics> perFrame;
    };

    struct SuperResMergeConfig {
        /** 1 = native Bayer 12 MP+ merge, 2 = 2x Linear RGB Super-Resolution (48 MP) */
        int scaleFactor = 2;
        bool applyLut = false;
        int curveMode = 0;
        bool monitorAsRec709 = false;
        const float* rec709ToTarget3x3 = nullptr;
        const float* targetToRec7093x3 = nullptr;
        int lutSize = 0;
        const float* lutRgbData = nullptr;
        const float* domainMin3 = nullptr;
        const float* domainMax3 = nullptr;
        float motionRejectThresh = 0.085f;
        float colorChroma = 1.0f;
        float colorShadow = 0.0f;
        bool hdrBracket = false;
        /** Phase 3: finish HDR with full-resolution edge-aware (guided filter) tone mapping (false falls back to GuidedLogMap). */
        bool useLaplacianFusion = true;
        /** Optional face bounding boxes [left, top, right, bottom] in normalized active sensor coords [0..1]. */
        std::vector<cv::Vec4f> faceRectsNorm;
    };

    struct SuperResMergeResult {
        bool success = false;
        bool isLinearRgb = false;
        bool usedSubpixelRes = false;
        int outWidth = 0;
        int outHeight = 0;
        int refIndex = 0;
        int mergedFrames = 0;
        double subpixelRmsPx = 0.0;
        double meanGhostFraction = 0.0;
        double alignMs = 0.0;
        double mergeMs = 0.0;
        float baselineExposureEv = 0.0f;
        cv::Mat outBayerU16;      // Valid when !isLinearRgb (scaleFactor == 1)
        cv::Mat outLinearRgb16;   // Unbaked Linear RGB (CV_16UC3) when isLinearRgb
        cv::Mat outFinishedBgr8;  // Laplacian-fused / face-lifted sRGB BGR8 for JPEG & embedded DNG preview
        RawImageMetadata refMetadata;
    };

    class SuperResEngine {
    public:
        /** Estimates image sharpness from green-plane gradient variance. */
        static double computeBayerSharpness(const cv::Mat& bayerU16);

        /** Extracts 1 normalized luminance/green sample per 2x2 quad -> half-res (gw = w/2, gh = h/2). */
        static std::vector<float> extractGreenHalfRes(
                const cv::Mat& bayerU16,
                const RawCameraMetadata& camMeta,
                const RawImageMetadata& imgMeta,
                int& outGw,
                int& outGh);

        /**
         * Estimates dense coarse-to-fine sub-pixel tile shifts (in full sensor pixels) from [cmpG] onto [refG].
         * Tile coordinates cover [gridCols x gridRows] matching tileSizeG = 16 half-res px (= 32x32 sensor px).
         */
        static void estimateTileShifts(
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
                float& outMedDyFull);

        /** Probes sharpness and sub-pixel hand-tremor displacement across a captured RAW burst. */
        static SuperResProbeResult analyzeBurst(
                const std::vector<std::shared_ptr<RawImageBuffer>>& frames,
                const RawCameraMetadata& camMeta);

        /**
         * Aligns and merges a multi-frame RAW burst into either:
         * - 1x native Bayer RAW (`CV_16U`) when `cfg.scaleFactor == 1` (12 MP+), or
         * - 2x Linear RGB (`CV_16UC3`) when `cfg.scaleFactor == 2` (48 MP+).
         * Processes output in memory-bounded row bands and rejects moving-subject tiles cleanly.
         */
        static SuperResMergeResult mergeBurst(
                const std::vector<std::shared_ptr<RawImageBuffer>>& frames,
                const RawCameraMetadata& camMeta,
                const SuperResMergeConfig& cfg,
                const std::function<void(int pct)>& onProgress = nullptr);
    };
}

#endif // MOTIONCAM_SUPERRES_ENGINE_H
