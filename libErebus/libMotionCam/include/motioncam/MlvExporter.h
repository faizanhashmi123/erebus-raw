/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#ifndef MlvExporter_h
#define MlvExporter_h

#include "motioncam/Types.h"

#include <cstdint>
#include <string>
#include <vector>

namespace motioncam {

    struct MlvCropConfig {
        int left = 0;
        int top = 0;
        int width = 0;
        int height = 0;
        bool burnCrop = false;
    };

    struct MlvExportSummary {
        int chunkCount = 0;
        int videoFrames = 0;
        int audioFrames = 0;
        int width = 0;
        int height = 0;
        int bitsPerPixel = 10;
        uint32_t cfaPattern = 0x02010100;
        int32_t fpsNum = 24;
        int32_t fpsDen = 1;
        int blackLevel = 0;
        int whiteLevel = 1023;
        int orientationDeg = 0;
        std::vector<std::string> chunkPaths;
    };

    class MlvExportListener {
    public:
        virtual ~MlvExportListener() = default;
        virtual int onNeedChunkFd(int chunkIndex) = 0;
        virtual bool onProgressUpdate(int progress) = 0;
        virtual void onAttemptingRecovery() = 0;
        virtual void onCompleted() = 0;
        virtual void onError(const std::string& error) = 0;
    };

    /**
     * Exports a MotionCam RAW container clip (+ optional PCM WAV audio) to a Magic Lantern
     * MLV v2.0 sequence (.MLV, spanned across .M00, .M01, ... when exceeding maxChunkBytes).
     *
     * Emits MLVI, RTCI, IDNT, RAWI, EXPO, WBAL, [WAVI/AUDF], [ELVL], INFO, VIDF, XREF (+ trailing NULL) blocks.
     */
    class MlvExporter {
    public:
        // Safe FAT32 / Android storage split limit (~3.97 GiB)
        static constexpr uint64_t kDefaultMaxChunkBytes =
            4ULL * 1024ULL * 1024ULL * 1024ULL - 32ULL * 1024ULL * 1024ULL;

        static std::string chunkExtensionForIndex(int chunkIndex);
        static uint32_t cfaPatternFor(ColorFilterArrangment cfa);
        static int inferBitsPerPixel(PixelFormat format, int whiteLevel);

        static void packBits(
            const uint16_t* srcPixels,
            uint8_t* dstBytes,
            size_t pixelCount,
            int bitsPerPixel);

        static void unpackBits(
            const uint8_t* srcBytes,
            uint16_t* dstPixels,
            size_t pixelCount,
            int bitsPerPixel);

        /**
         * Export open container FDs to MLV chunks requested via listener.onNeedChunkFd(chunkIndex).
         * Note: Does NOT take ownership of audioFd (caller closes audioFd). Owns containerFds via RawContainer.
         */
        static bool exportContainersToMlv(
            const std::vector<int>& containerFds,
            int audioFd,
            int fromFrameNumber,
            int toFrameNumber,
            const MlvCropConfig& crop,
            MlvExportListener& listener,
            uint64_t maxChunkBytes = kDefaultMaxChunkBytes,
            MlvExportSummary* outSummary = nullptr);

        /**
         * Host / file-path convenience wrapper creating <outputDir>/<clipName>.MLV (+ .M00, .M01...).
         */
        static bool exportContainersToMlvPaths(
            const std::vector<std::string>& containerPaths,
            const std::string& audioWavPath,
            const std::string& outputDir,
            const std::string& clipName,
            int fromFrameNumber,
            int toFrameNumber,
            const MlvCropConfig& crop,
            uint64_t maxChunkBytes = kDefaultMaxChunkBytes,
            MlvExportSummary* outSummary = nullptr);
    };

} // namespace motioncam

#endif // MlvExporter_h
