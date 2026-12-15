/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

#include "motioncam/MlvExporter.h"

#include "motioncam/FakeCameraSource.h"
#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawContainer.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/RawImageMetadata.h"
#include "motioncam/Util.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <unistd.h>

namespace motioncam {

#pragma pack(push, 1)
    struct MlvBlockHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
    };

    struct MlvFileHdr {
        uint8_t fileMagic[4];
        uint32_t blockSize;
        uint8_t versionString[8];
        uint64_t fileGuid;
        uint16_t fileNum;
        uint16_t fileCount;
        uint32_t fileFlags;
        uint16_t videoClass;
        uint16_t audioClass;
        uint32_t videoFrameCount;
        uint32_t audioFrameCount;
        uint32_t sourceFpsNom;
        uint32_t sourceFpsDenom;
    };

    // Magic Lantern canonical raw_info block (32-bit pointer replaced with uint32_t placeholder)
    struct MlvRawInfo {
        uint32_t api_version;
        uint32_t do_not_use_this;
        int32_t height;
        int32_t width;
        int32_t pitch;
        int32_t frame_size;
        int32_t bits_per_pixel;
        int32_t black_level;
        int32_t white_level;
        int32_t crop_origin[2];
        int32_t crop_size[2];
        int32_t dng_active_area[4]; // y1, x1, y2, x2
        int32_t exposure_bias[2];
        int32_t cfa_pattern;
        int32_t calibration_illuminant1;
        int32_t color_matrix1[18];
        int32_t dynamic_range;
    };

    struct MlvRawiHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint16_t xRes;
        uint16_t yRes;
        MlvRawInfo raw_info;
    };

    struct MlvVidfHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t frameNumber;
        uint16_t cropPosX;
        uint16_t cropPosY;
        uint16_t panPosX;
        uint16_t panPosY;
        uint32_t frameSpace;
    };

    struct MlvAudfHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t frameNumber;
        uint32_t frameSpace;
    };

    struct MlvWaviHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint16_t format;
        uint16_t channels;
        uint32_t samplingRate;
        uint32_t bytesPerSecond;
        uint16_t blockAlign;
        uint16_t bitsPerSample;
    };

    struct MlvExpoHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t isoMode;
        uint32_t isoValue;
        uint32_t isoAnalog;
        uint32_t digitalGain;
        uint64_t shutterValue;
    };

    struct MlvWbalHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t wb_mode;
        uint32_t kelvin;
        uint32_t wbgain_r;
        uint32_t wbgain_g;
        uint32_t wbgain_b;
        uint32_t wbs_gm;
        uint32_t wbs_ba;
    };

    struct MlvRtciHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint16_t tm_sec;
        uint16_t tm_min;
        uint16_t tm_hour;
        uint16_t tm_mday;
        uint16_t tm_mon;
        uint16_t tm_year;
        uint16_t tm_wday;
        uint16_t tm_yday;
        uint16_t tm_isdst;
        uint16_t tm_gmtoff;
        uint8_t tm_zone[8];
    };

    struct MlvIdntHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint8_t cameraName[32];
        uint32_t cameraModel;
        uint8_t cameraSerial[32];
    };

    struct MlvElvlHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t roll;
        uint32_t pitch;
    };

    struct MlvXrefEntry {
        uint16_t fileNumber;
        uint8_t empty;
        uint8_t frameType; // 1 = VIDF, 2 = AUDF
        uint64_t frameOffset;
    };

    struct MlvXrefHdr {
        uint8_t blockType[4];
        uint32_t blockSize;
        uint64_t timestamp;
        uint32_t frameType; // bitmask 1=video, 2=audio
        uint32_t entryCount;
    };
#pragma pack(pop)

    static_assert(sizeof(MlvBlockHdr) == 16, "MLV block header size must be 16");
    static_assert(sizeof(MlvFileHdr) == 52, "MLVI header size must be 52");
    static_assert(sizeof(MlvRawInfo) == 160, "raw_info size must be 160");
    static_assert(sizeof(MlvRawiHdr) == 180, "RAWI header size must be 180");
    static_assert(sizeof(MlvVidfHdr) == 32, "VIDF header size must be 32");
    static_assert(sizeof(MlvAudfHdr) == 24, "AUDF header size must be 24");
    static_assert(sizeof(MlvWaviHdr) == 32, "WAVI header size must be 32");
    static_assert(sizeof(MlvExpoHdr) == 40, "EXPO header size must be 40");
    static_assert(sizeof(MlvWbalHdr) == 44, "WBAL header size must be 44");
    static_assert(sizeof(MlvRtciHdr) == 44, "RTCI header size must be 44");
    static_assert(sizeof(MlvIdntHdr) == 84, "IDNT header size must be 84");
    static_assert(sizeof(MlvElvlHdr) == 24, "ELVL header size must be 24");
    static_assert(sizeof(MlvXrefEntry) == 12, "XREF entry size must be 12");
    static_assert(sizeof(MlvXrefHdr) == 24, "XREF header size must be 24");

    namespace {
        struct WavInfo {
            bool valid = false;
            uint16_t format = 1;
            uint16_t channels = 0;
            uint32_t sampleRate = 0;
            uint32_t bytesPerSecond = 0;
            uint16_t blockAlign = 0;
            uint16_t bitsPerSample = 16;
            uint64_t dataOffset = 0;
            uint64_t dataBytes = 0;
        };

        struct ChunkState {
            int fd = -1;
            uint16_t fileNum = 0;
            uint64_t bytesWritten = 0;
            uint32_t videoFrames = 0;
            uint32_t audioFrames = 0;
            MlvFileHdr header{};
        };

        bool readAtExact(int fd, uint64_t offset, void* dst, size_t len) {
            uint8_t* out = static_cast<uint8_t*>(dst);
            size_t done = 0;
            while (done < len) {
                const ssize_t n = ::pread(fd, out + done, len - done, static_cast<off_t>(offset + done));
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) return false;
                done += static_cast<size_t>(n);
            }
            return true;
        }

        bool writeAll(int fd, const void* src, size_t len) {
            const uint8_t* ptr = static_cast<const uint8_t*>(src);
            size_t done = 0;
            while (done < len) {
                const ssize_t n = ::write(fd, ptr + done, len - done);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) return false;
                done += static_cast<size_t>(n);
            }
            return true;
        }

        bool pwriteAll(int fd, uint64_t offset, const void* src, size_t len) {
            const uint8_t* ptr = static_cast<const uint8_t*>(src);
            size_t done = 0;
            while (done < len) {
                const ssize_t n = ::pwrite(fd, ptr + done, len - done, static_cast<off_t>(offset + done));
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) return false;
                done += static_cast<size_t>(n);
            }
            return true;
        }

        uint16_t readLe16(const uint8_t* p) {
            return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
        }

        uint32_t readLe32(const uint8_t* p) {
            return static_cast<uint32_t>(p[0]) |
                   (static_cast<uint32_t>(p[1]) << 8) |
                   (static_cast<uint32_t>(p[2]) << 16) |
                   (static_cast<uint32_t>(p[3]) << 24);
        }

        WavInfo parseWavFd(int audioFd) {
            WavInfo info;
            if (audioFd < 0) return info;

            uint8_t riff[12];
            if (!readAtExact(audioFd, 0, riff, sizeof(riff))) return info;
            if (std::memcmp(riff, "RIFF", 4) != 0 || std::memcmp(riff + 8, "WAVE", 4) != 0) {
                return info;
            }

            const off_t fileLen = ::lseek(audioFd, 0, SEEK_END);
            if (fileLen < 12) return info;

            uint64_t pos = 12;
            bool foundFmt = false;
            bool foundData = false;
            while (pos + 8 <= static_cast<uint64_t>(fileLen)) {
                uint8_t chunkHdr[8];
                if (!readAtExact(audioFd, pos, chunkHdr, 8)) break;
                const uint32_t chunkSize = readLe32(chunkHdr + 4);
                pos += 8;
                if (pos + chunkSize > static_cast<uint64_t>(fileLen)) break;

                if (std::memcmp(chunkHdr, "fmt ", 4) == 0 && chunkSize >= 16) {
                    uint8_t fmt[16];
                    if (!readAtExact(audioFd, pos, fmt, 16)) break;
                    info.format = readLe16(fmt + 0);
                    info.channels = readLe16(fmt + 2);
                    info.sampleRate = readLe32(fmt + 4);
                    info.bytesPerSecond = readLe32(fmt + 8);
                    info.blockAlign = readLe16(fmt + 12);
                    info.bitsPerSample = readLe16(fmt + 14);
                    foundFmt = true;
                } else if (std::memcmp(chunkHdr, "data", 4) == 0) {
                    info.dataOffset = pos;
                    info.dataBytes = chunkSize;
                    foundData = true;
                }
                if (foundFmt && foundData) break;
                pos += chunkSize + (chunkSize & 1u);
            }

            if (foundFmt && foundData && info.format == 1 && info.channels > 0 &&
                info.sampleRate > 0 && info.blockAlign > 0 && info.dataBytes >= info.blockAlign) {
                info.valid = true;
            }
            return info;
        }

        int orientationDegrees(ScreenOrientation orientation) {
            switch (orientation) {
                case ScreenOrientation::PORTRAIT: return 90;
                case ScreenOrientation::REVERSE_LANDSCAPE: return 180;
                case ScreenOrientation::REVERSE_PORTRAIT: return 270;
                case ScreenOrientation::LANDSCAPE:
                default: return 0;
            }
        }

        uint64_t makeFileGuid(const RawContainer& container, int totalFrames) {
            uint64_t h = 0x4552454255533230ULL; // "EREBUS20"
            const auto& extra = container.getExtraData().dump();
            for (unsigned char c : extra) {
                h = (h * 1315423911ULL) ^ c;
            }
            h ^= static_cast<uint64_t>(totalFrames) << 32;
            h ^= static_cast<uint64_t>(std::time(nullptr));
            return h == 0 ? 1ULL : h;
        }

        inline void bitInsertWord(uint16_t* dst, size_t pos, int depth, uint16_t val) {
            const size_t dstPos = (pos * static_cast<size_t>(depth)) / 16;
            const int bitsLeft = static_cast<int>((pos * static_cast<size_t>(depth)) % 16);
            const int shiftRight = 16 - depth - bitsLeft;
            const uint16_t clamped = static_cast<uint16_t>(val & ((1u << depth) - 1u));

            if (shiftRight >= 0) {
                const uint16_t mask = static_cast<uint16_t>(((1u << depth) - 1u) << shiftRight);
                dst[dstPos] = static_cast<uint16_t>((dst[dstPos] & ~mask) | ((clamped << shiftRight) & mask));
            } else {
                const uint16_t mask1 = static_cast<uint16_t>((1u << (depth + shiftRight)) - 1u);
                const uint16_t mask2 = static_cast<uint16_t>(((1u << (-shiftRight)) - 1u) << (16 + shiftRight));
                dst[dstPos] = static_cast<uint16_t>((dst[dstPos] & ~mask1) | ((clamped >> (-shiftRight)) & mask1));
                dst[dstPos + 1] = static_cast<uint16_t>((dst[dstPos + 1] & ~mask2) | ((clamped << (16 + shiftRight)) & mask2));
            }
        }

        inline uint16_t bitExtractWord(const uint16_t* src, size_t pos, int depth) {
            const size_t srcPos = (pos * static_cast<size_t>(depth)) / 16;
            const int bitsLeft = static_cast<int>((pos * static_cast<size_t>(depth)) % 16);
            const int shiftRight = 16 - depth - bitsLeft;
            uint32_t value = src[srcPos];
            if (shiftRight >= 0) {
                value >>= shiftRight;
            } else {
                value <<= (-shiftRight);
                value |= src[srcPos + 1] >> (16 + shiftRight);
            }
            return static_cast<uint16_t>(value & ((1u << depth) - 1u));
        }
    } // namespace

    std::string MlvExporter::chunkExtensionForIndex(int chunkIndex) {
        if (chunkIndex <= 0) return ".MLV";
        char ext[8];
        std::snprintf(ext, sizeof(ext), ".M%02d", chunkIndex - 1);
        return std::string(ext);
    }

    uint32_t MlvExporter::cfaPatternFor(ColorFilterArrangment cfa) {
        switch (cfa) {
            case ColorFilterArrangment::GRBG: return 0x01020001u;
            case ColorFilterArrangment::GBRG: return 0x01000201u;
            case ColorFilterArrangment::BGGR: return 0x00010102u;
            case ColorFilterArrangment::RGGB:
            default: return 0x02010100u;
        }
    }

    int MlvExporter::inferBitsPerPixel(PixelFormat format, int whiteLevel) {
        switch (format) {
            case PixelFormat::RAW10: return 10;
            case PixelFormat::RAW12: return 12;
            case PixelFormat::RAW16:
                if (whiteLevel > 0 && whiteLevel <= 1023) return 10;
                if (whiteLevel > 0 && whiteLevel <= 4095) return 12;
                if (whiteLevel > 0 && whiteLevel <= 16383) return 14;
                return 16;
            default: return 10;
        }
    }

    void MlvExporter::packBits(
        const uint16_t* srcPixels,
        uint8_t* dstBytes,
        size_t pixelCount,
        int bitsPerPixel)
    {
        if (pixelCount == 0) return;
        const size_t totalBytes = (pixelCount * static_cast<size_t>(bitsPerPixel) + 7) / 8;
        if (bitsPerPixel == 16) {
            std::memcpy(dstBytes, srcPixels, pixelCount * sizeof(uint16_t));
            return;
        }

        std::memset(dstBytes, 0, totalBytes + (totalBytes & 1u));
        uint16_t* dstWords = reinterpret_cast<uint16_t*>(dstBytes);
        size_t i = 0;

        if (bitsPerPixel == 12) {
            const size_t groups = pixelCount / 4;
            for (size_t g = 0; g < groups; g++) {
                const uint16_t* p = srcPixels + g * 4;
                const uint16_t p0 = p[0] & 0x0FFFu;
                const uint16_t p1 = p[1] & 0x0FFFu;
                const uint16_t p2 = p[2] & 0x0FFFu;
                const uint16_t p3 = p[3] & 0x0FFFu;
                dstWords[0] = static_cast<uint16_t>((p0 << 4) | (p1 >> 8));
                dstWords[1] = static_cast<uint16_t>((p1 << 8) | (p2 >> 4));
                dstWords[2] = static_cast<uint16_t>((p2 << 12) | p3);
                dstWords += 3;
            }
            i = groups * 4;
        } else if (bitsPerPixel == 10) {
            const size_t groups = pixelCount / 8;
            for (size_t g = 0; g < groups; g++) {
                const uint16_t* p = srcPixels + g * 8;
                const uint16_t p0 = p[0] & 0x03FFu;
                const uint16_t p1 = p[1] & 0x03FFu;
                const uint16_t p2 = p[2] & 0x03FFu;
                const uint16_t p3 = p[3] & 0x03FFu;
                const uint16_t p4 = p[4] & 0x03FFu;
                const uint16_t p5 = p[5] & 0x03FFu;
                const uint16_t p6 = p[6] & 0x03FFu;
                const uint16_t p7 = p[7] & 0x03FFu;
                dstWords[0] = static_cast<uint16_t>((p0 << 6) | (p1 >> 4));
                dstWords[1] = static_cast<uint16_t>((p1 << 12) | (p2 << 2) | (p3 >> 8));
                dstWords[2] = static_cast<uint16_t>((p3 << 8) | (p4 >> 2));
                dstWords[3] = static_cast<uint16_t>((p4 << 14) | (p5 << 4) | (p6 >> 6));
                dstWords[4] = static_cast<uint16_t>((p6 << 10) | p7);
                dstWords += 5;
            }
            i = groups * 8;
        } else if (bitsPerPixel == 14) {
            const size_t groups = pixelCount / 8;
            for (size_t g = 0; g < groups; g++) {
                const uint16_t* p = srcPixels + g * 8;
                const uint16_t p0 = p[0] & 0x3FFFu;
                const uint16_t p1 = p[1] & 0x3FFFu;
                const uint16_t p2 = p[2] & 0x3FFFu;
                const uint16_t p3 = p[3] & 0x3FFFu;
                const uint16_t p4 = p[4] & 0x3FFFu;
                const uint16_t p5 = p[5] & 0x3FFFu;
                const uint16_t p6 = p[6] & 0x3FFFu;
                const uint16_t p7 = p[7] & 0x3FFFu;
                dstWords[0] = static_cast<uint16_t>((p0 << 2) | (p1 >> 12));
                dstWords[1] = static_cast<uint16_t>((p1 << 4) | (p2 >> 10));
                dstWords[2] = static_cast<uint16_t>((p2 << 6) | (p3 >> 8));
                dstWords[3] = static_cast<uint16_t>((p3 << 8) | (p4 >> 6));
                dstWords[4] = static_cast<uint16_t>((p4 << 10) | (p5 >> 4));
                dstWords[5] = static_cast<uint16_t>((p5 << 12) | (p6 >> 2));
                dstWords[6] = static_cast<uint16_t>((p6 << 14) | p7);
                dstWords += 7;
            }
            i = groups * 8;
        }

        uint16_t* allWords = reinterpret_cast<uint16_t*>(dstBytes);
        for (; i < pixelCount; i++) {
            bitInsertWord(allWords, i, bitsPerPixel, srcPixels[i]);
        }
    }

    void MlvExporter::unpackBits(
        const uint8_t* srcBytes,
        uint16_t* dstPixels,
        size_t pixelCount,
        int bitsPerPixel)
    {
        if (pixelCount == 0) return;
        if (bitsPerPixel == 16) {
            std::memcpy(dstPixels, srcBytes, pixelCount * sizeof(uint16_t));
            return;
        }
        const uint16_t* srcWords = reinterpret_cast<const uint16_t*>(srcBytes);
        for (size_t i = 0; i < pixelCount; i++) {
            dstPixels[i] = bitExtractWord(srcWords, i, bitsPerPixel);
        }
    }

    bool MlvExporter::exportContainersToMlv(
        const std::vector<int>& containerFds,
        int audioFd,
        int fromFrameNumber,
        int toFrameNumber,
        const MlvCropConfig& crop,
        MlvExportListener& listener,
        uint64_t maxChunkBytes,
        MlvExportSummary* outSummary)
    {
        std::vector<std::unique_ptr<RawContainer>> containers;
        containers.reserve(containerFds.size());
        for (int fd : containerFds) {
            try {
                containers.push_back(RawContainer::Open(fd));
            } catch (const std::exception& e) {
                listener.onError(std::string("Failed opening RAW container: ") + e.what());
                return false;
            }
        }
        if (containers.empty()) {
            listener.onError("No RAW containers provided for MLV export");
            return false;
        }

        for (const auto& c : containers) {
            if (c->isCorrupted()) {
                listener.onAttemptingRecovery();
                c->recover();
            }
        }

        std::vector<util::ContainerFrame> orderedFrames;
        util::GetOrderedFrames(containers, orderedFrames);
        if (orderedFrames.empty()) {
            listener.onError("Container contains no RAW frames");
            return false;
        }

        const int startIdx = std::max(0, fromFrameNumber);
        const int endIdx = (toFrameNumber < 0)
            ? static_cast<int>(orderedFrames.size()) - 1
            : std::min(static_cast<int>(orderedFrames.size()) - 1, toFrameNumber);
        if (endIdx < startIdx) {
            listener.onError("Invalid frame range for MLV export");
            return false;
        }

        const int totalFrames = endIdx - startIdx + 1;
        auto firstFrame = containers[orderedFrames[startIdx].containerIndex]->loadFrame(orderedFrames[startIdx].frameName);
        if (!firstFrame || firstFrame->width <= 0 || firstFrame->height <= 0) {
            listener.onError("Failed to load first RAW frame for MLV header");
            return false;
        }

        const int fullW = firstFrame->width;
        const int fullH = firstFrame->height;
        int effCropL = 0, effCropT = 0, effCropW = 0, effCropH = 0;
        bool effBurn = false;
        util::ResolveCinemaCropSpec(containers, crop.left, crop.top, crop.width, crop.height, crop.burnCrop,
                                    effCropL, effCropT, effCropW, effCropH, effBurn);

        if (effCropW <= 0 || effCropH <= 0) {
            effCropL = 0;
            effCropT = 0;
            effCropW = fullW;
            effCropH = fullH;
        } else {
            effCropL = std::max(0, std::min(fullW - 16, effCropL)) & ~1;
            effCropT = std::max(0, std::min(fullH - 16, effCropT)) & ~1;
            effCropW = std::max(16, std::min(fullW - effCropL, effCropW)) & ~1;
            effCropH = std::max(16, std::min(fullH - effCropT, effCropH)) & ~1;
        }

        const bool physicalCrop = effBurn &&
            (effCropL > 0 || effCropT > 0 || effCropW < fullW || effCropH < fullH);
        const int outW = physicalCrop ? effCropW : fullW;
        const int outH = physicalCrop ? effCropH : fullH;

        const auto& cameraMetadata = containers[0]->getCameraMetadata();
        const int whiteLevel = static_cast<int>(std::llround(cameraMetadata.getWhiteLevel(firstFrame->metadata)));
        const auto& blacks = cameraMetadata.getBlackLevel(firstFrame->metadata);
        double blackSum = 0.0;
        for (float b : blacks) blackSum += b;
        const int blackLevel = blacks.empty() ? 0 : static_cast<int>(std::llround(blackSum / blacks.size()));
        const int bpp = inferBitsPerPixel(firstFrame->pixelFormat, whiteLevel);
        const uint32_t cfaPattern = cfaPatternFor(cameraMetadata.sensorArrangment);

        int32_t fpsNum = 24, fpsDen = 1;
        util::ResolveCinemaFpsRational(containers, orderedFrames, fpsNum, fpsDen);
        const uint32_t mlvFpsNom = (fpsDen == 1) ? static_cast<uint32_t>(fpsNum * 1000) : static_cast<uint32_t>(fpsNum);
        const uint32_t mlvFpsDen = (fpsDen == 1) ? 1000u : static_cast<uint32_t>(fpsDen);

        const WavInfo wav = parseWavFd(audioFd);
        const uint64_t totalAudioSamples = wav.valid ? (wav.dataBytes / wav.blockAlign) : 0;

        const uint64_t fileGuid = makeFileGuid(*containers[0], totalFrames);
        const uint64_t baseTimestampNs = static_cast<uint64_t>(firstFrame->metadata.timestampNs);
        const int orientDeg = orientationDegrees(firstFrame->metadata.screenOrientation);

        std::vector<ChunkState> chunks;
        std::vector<MlvXrefEntry> xrefs;
        xrefs.reserve(static_cast<size_t>(totalFrames) * (wav.valid ? 2u : 1u));

        auto closeAllChunks = [&](bool finalizeHeaders) -> bool {
            bool ok = true;
            const uint16_t count = static_cast<uint16_t>(chunks.size());
            for (auto& ch : chunks) {
                if (finalizeHeaders && ch.fd >= 0) {
                    ch.header.fileCount = count;
                    ch.header.videoFrameCount = ch.videoFrames;
                    ch.header.audioFrameCount = ch.audioFrames;
                    if (!pwriteAll(ch.fd, 0, &ch.header, sizeof(MlvFileHdr))) {
                        ok = false;
                    }
                }
                if (ch.fd >= 0) {
                    ::close(ch.fd);
                    ch.fd = -1;
                }
            }
            return ok;
        };

        auto openNextChunk = [&]() -> bool {
            const uint16_t idx = static_cast<uint16_t>(chunks.size());
            const int fd = listener.onNeedChunkFd(static_cast<int>(idx));
            if (fd < 0) {
                listener.onError("Failed creating MLV chunk #" + std::to_string(idx));
                return false;
            }
            ChunkState ch;
            ch.fd = fd;
            ch.fileNum = idx;
            std::memset(&ch.header, 0, sizeof(ch.header));
            std::memcpy(ch.header.fileMagic, "MLVI", 4);
            ch.header.blockSize = sizeof(MlvFileHdr);
            std::memcpy(ch.header.versionString, "v2.0\0\0\0\0", 8);
            ch.header.fileGuid = fileGuid;
            ch.header.fileNum = idx;
            ch.header.fileCount = idx + 1;
            ch.header.fileFlags = 0;
            ch.header.videoClass = 0x0001; // MLV_VIDEO_CLASS_RAW
            ch.header.audioClass = wav.valid ? 0x0001 : 0x0000;
            ch.header.videoFrameCount = 0;
            ch.header.audioFrameCount = 0;
            ch.header.sourceFpsNom = mlvFpsNom;
            ch.header.sourceFpsDenom = mlvFpsDen;
            if (!writeAll(ch.fd, &ch.header, sizeof(MlvFileHdr))) {
                ::close(ch.fd);
                listener.onError("Failed writing MLVI header");
                return false;
            }
            ch.bytesWritten = sizeof(MlvFileHdr);
            chunks.push_back(ch);
            return true;
        };

        auto appendBlock = [&](ChunkState& ch, const void* data, size_t size, uint64_t* outOffset = nullptr) -> bool {
            if (outOffset) *outOffset = ch.bytesWritten;
            if (!writeAll(ch.fd, data, size)) {
                listener.onError("Disk write error while writing MLV block (storage full?)");
                return false;
            }
            ch.bytesWritten += size;
            return true;
        };

        if (!openNextChunk()) {
            return false;
        }

        // Write primary metadata blocks at start of chunk 0
        {
            ChunkState& ch0 = chunks[0];

            // 1. RTCI
            MlvRtciHdr rtci{};
            std::memcpy(rtci.blockType, "RTCI", 4);
            rtci.blockSize = sizeof(MlvRtciHdr);
            rtci.timestamp = 0;
            std::time_t rawSec = firstFrame->metadata.recvdTimestampMs > 0
                ? static_cast<std::time_t>(firstFrame->metadata.recvdTimestampMs / 1000LL)
                : std::time(nullptr);
            std::tm tmVal{};
            gmtime_r(&rawSec, &tmVal);
            rtci.tm_sec = static_cast<uint16_t>(tmVal.tm_sec);
            rtci.tm_min = static_cast<uint16_t>(tmVal.tm_min);
            rtci.tm_hour = static_cast<uint16_t>(tmVal.tm_hour);
            rtci.tm_mday = static_cast<uint16_t>(tmVal.tm_mday);
            rtci.tm_mon = static_cast<uint16_t>(tmVal.tm_mon);
            rtci.tm_year = static_cast<uint16_t>(tmVal.tm_year);
            rtci.tm_wday = static_cast<uint16_t>(tmVal.tm_wday);
            rtci.tm_yday = static_cast<uint16_t>(tmVal.tm_yday);
            rtci.tm_isdst = static_cast<uint16_t>(tmVal.tm_isdst);
            rtci.tm_gmtoff = 0;
            std::memcpy(rtci.tm_zone, "UTC\0\0\0\0\0", 8);
            if (!appendBlock(ch0, &rtci, sizeof(rtci))) { closeAllChunks(false); return false; }

            // 2. IDNT
            MlvIdntHdr idnt{};
            std::memcpy(idnt.blockType, "IDNT", 4);
            idnt.blockSize = sizeof(MlvIdntHdr);
            idnt.timestamp = 0;
            std::string camName = "Erebus RAW";
            const auto& extra = containers[0]->getExtraData();
            if (extra["cinemaMetadata"]["deviceModel"].is_string()) {
                camName = "Erebus " + extra["cinemaMetadata"]["deviceModel"].string_value();
            }
            std::strncpy(reinterpret_cast<char*>(idnt.cameraName), camName.c_str(), 31);
            idnt.cameraModel = 0x45524542u; // 'EREB'
            std::strncpy(reinterpret_cast<char*>(idnt.cameraSerial), "EREBUS-ANDROID", 31);
            if (!appendBlock(ch0, &idnt, sizeof(idnt))) { closeAllChunks(false); return false; }

            // 3. RAWI
            MlvRawiHdr rawi{};
            std::memcpy(rawi.blockType, "RAWI", 4);
            rawi.blockSize = sizeof(MlvRawiHdr);
            rawi.timestamp = 0;
            rawi.xRes = static_cast<uint16_t>(outW);
            rawi.yRes = static_cast<uint16_t>(outH);
            rawi.raw_info.api_version = 1;
            rawi.raw_info.do_not_use_this = 0;
            rawi.raw_info.height = outH;
            rawi.raw_info.width = outW;
            rawi.raw_info.pitch = (outW * bpp) / 8;
            rawi.raw_info.frame_size = rawi.raw_info.pitch * outH;
            rawi.raw_info.bits_per_pixel = bpp;
            rawi.raw_info.black_level = blackLevel;
            rawi.raw_info.white_level = whiteLevel;
            rawi.raw_info.crop_origin[0] = 0;
            rawi.raw_info.crop_origin[1] = 0;
            rawi.raw_info.crop_size[0] = physicalCrop ? outW : effCropW;
            rawi.raw_info.crop_size[1] = physicalCrop ? outH : effCropH;
            if (physicalCrop) {
                rawi.raw_info.dng_active_area[0] = 0;
                rawi.raw_info.dng_active_area[1] = 0;
                rawi.raw_info.dng_active_area[2] = outH;
                rawi.raw_info.dng_active_area[3] = outW;
            } else {
                rawi.raw_info.dng_active_area[0] = effCropT;
                rawi.raw_info.dng_active_area[1] = effCropL;
                rawi.raw_info.dng_active_area[2] = effCropT + effCropH;
                rawi.raw_info.dng_active_area[3] = effCropL + effCropW;
            }
            rawi.raw_info.cfa_pattern = cfaPattern;
            rawi.raw_info.calibration_illuminant1 = 21; // D65
            const cv::Mat& cm = !cameraMetadata.colorMatrix1.empty()
                ? cameraMetadata.colorMatrix1
                : cameraMetadata.colorMatrix2;
            for (int r = 0; r < 3; r++) {
                for (int c = 0; c < 3; c++) {
                    const int i = r * 3 + c;
                    double val = (r == c) ? 1.0 : 0.0;
                    if (!cm.empty() && cm.rows >= 3 && cm.cols >= 3) {
                        val = (cm.type() == CV_64F) ? cm.at<double>(r, c) : static_cast<double>(cm.at<float>(r, c));
                    }
                    rawi.raw_info.color_matrix1[i * 2 + 0] = static_cast<int32_t>(std::llround(val * 10000.0));
                    rawi.raw_info.color_matrix1[i * 2 + 1] = 10000;
                }
            }
            rawi.raw_info.dynamic_range = 1100;
            if (!appendBlock(ch0, &rawi, sizeof(rawi))) { closeAllChunks(false); return false; }

            // 4. EXPO
            MlvExpoHdr expo{};
            std::memcpy(expo.blockType, "EXPO", 4);
            expo.blockSize = sizeof(MlvExpoHdr);
            expo.timestamp = 0;
            expo.isoMode = firstFrame->metadata.aeLocked ? 0u : 1u;
            expo.isoValue = static_cast<uint32_t>(std::max(0, firstFrame->metadata.iso));
            expo.isoAnalog = expo.isoValue;
            expo.digitalGain = 1024;
            expo.shutterValue = static_cast<uint64_t>(std::max<int64_t>(1, firstFrame->metadata.exposureTime / 1000LL));
            if (!appendBlock(ch0, &expo, sizeof(expo))) { closeAllChunks(false); return false; }

            // 5. WBAL
            MlvWbalHdr wbal{};
            std::memcpy(wbal.blockType, "WBAL", 4);
            wbal.blockSize = sizeof(MlvWbalHdr);
            wbal.timestamp = 0;
            wbal.wb_mode = 6; // WB_CUSTOM (AsShotNeutral directly, compatible with MLV-App + mlv_dump)
            wbal.kelvin = static_cast<uint32_t>(firstFrame->metadata.wbKelvin > 0 ? firstFrame->metadata.wbKelvin : 5500);
            const auto& asShot = firstFrame->metadata.asShot;
            wbal.wbgain_r = asShot[0] > 0.0f ? static_cast<uint32_t>(std::llround(asShot[0] * 1024.0)) : 1024u;
            wbal.wbgain_g = asShot[1] > 0.0f ? static_cast<uint32_t>(std::llround(asShot[1] * 1024.0)) : 1024u;
            wbal.wbgain_b = asShot[2] > 0.0f ? static_cast<uint32_t>(std::llround(asShot[2] * 1024.0)) : 1024u;
            wbal.wbs_gm = static_cast<uint32_t>(std::llround(firstFrame->metadata.wbTint));
            wbal.wbs_ba = 0;
            if (!appendBlock(ch0, &wbal, sizeof(wbal))) { closeAllChunks(false); return false; }

            // 6. ELVL (Electronic Level / Orientation)
            MlvElvlHdr elvl{};
            std::memcpy(elvl.blockType, "ELVL", 4);
            elvl.blockSize = sizeof(MlvElvlHdr);
            elvl.timestamp = 0;
            elvl.roll = static_cast<uint32_t>(orientDeg * 100);
            elvl.pitch = 0;
            if (!appendBlock(ch0, &elvl, sizeof(elvl))) { closeAllChunks(false); return false; }

            // 7. INFO (Erebus human/ffprobe readable metadata including orientation + crop)
            char infoText[160];
            std::snprintf(infoText, sizeof(infoText),
                          "Erebus RAW orient=%d crop=%d,%d,%dx%d burn=%d",
                          orientDeg, effCropL, effCropT, effCropW, effCropH, physicalCrop ? 1 : 0);
            const size_t infoLen = std::strlen(infoText) + 1;
            std::vector<uint8_t> infoBuf(sizeof(MlvBlockHdr) + infoLen, 0);
            MlvBlockHdr* infoHdr = reinterpret_cast<MlvBlockHdr*>(infoBuf.data());
            std::memcpy(infoHdr->blockType, "INFO", 4);
            infoHdr->blockSize = static_cast<uint32_t>(infoBuf.size());
            infoHdr->timestamp = 0;
            std::memcpy(infoBuf.data() + sizeof(MlvBlockHdr), infoText, infoLen);
            if (!appendBlock(ch0, infoBuf.data(), infoBuf.size())) { closeAllChunks(false); return false; }

            // 8. WAVI (if WAV audio valid)
            if (wav.valid) {
                MlvWaviHdr wavi{};
                std::memcpy(wavi.blockType, "WAVI", 4);
                wavi.blockSize = sizeof(MlvWaviHdr);
                wavi.timestamp = 1; // Non-zero so mlv_dump marks WAVI valid before AUDF
                wavi.format = wav.format;
                wavi.channels = wav.channels;
                wavi.samplingRate = wav.sampleRate;
                wavi.bytesPerSecond = wav.bytesPerSecond;
                wavi.blockAlign = wav.blockAlign;
                wavi.bitsPerSample = wav.bitsPerSample;
                if (!appendBlock(ch0, &wavi, sizeof(wavi))) { closeAllChunks(false); return false; }
            }
        }

        const size_t outPixels = static_cast<size_t>(outW) * static_cast<size_t>(outH);
        const size_t packedFrameBytes = (outPixels * static_cast<size_t>(bpp) + 7) / 8;

        std::vector<uint16_t> unpackedFull;
        std::vector<uint16_t> unpackedCropped(outPixels);
        std::vector<uint8_t> packedPayload(packedFrameBytes + 4, 0);
        std::vector<uint8_t> audioChunkBuf;

        uint64_t nextAudioSample = 0;
        const uint64_t effectiveMaxChunk = std::max<uint64_t>(4096ULL, maxChunkBytes);

        for (int i = 0; i < totalFrames; i++) {
            const int progressPct = (i * 100) / std::max(1, totalFrames);
            if (!listener.onProgressUpdate(progressPct)) {
                closeAllChunks(false);
                return false;
            }

            const auto& frameRef = orderedFrames[startIdx + i];
            auto frame = containers[frameRef.containerIndex]->loadFrame(frameRef.frameName);
            if (!frame || frame->width != fullW || frame->height != fullH) {
                continue;
            }

            FakeCameraSource::unpackBayerToU16(*frame, unpackedFull);
            const uint16_t* pixelSrc = nullptr;
            if (physicalCrop) {
                for (int r = 0; r < outH; r++) {
                    std::memcpy(
                        &unpackedCropped[static_cast<size_t>(r) * outW],
                        &unpackedFull[static_cast<size_t>(effCropT + r) * fullW + effCropL],
                        static_cast<size_t>(outW) * sizeof(uint16_t));
                }
                pixelSrc = unpackedCropped.data();
            } else {
                pixelSrc = unpackedFull.data();
            }

            packBits(pixelSrc, packedPayload.data(), outPixels, bpp);

            uint64_t relTsUs = 0;
            if (static_cast<uint64_t>(frame->metadata.timestampNs) >= baseTimestampNs) {
                relTsUs = (static_cast<uint64_t>(frame->metadata.timestampNs) - baseTimestampNs) / 1000ULL;
            }

            // Determine paired AUDF byte count for frame i
            size_t audioSliceBytes = 0;
            uint64_t audioFileOffset = 0;
            if (wav.valid) {
                const uint64_t perFrameSamples = totalAudioSamples / static_cast<uint64_t>(totalFrames);
                uint64_t endSample = (i == totalFrames - 1)
                    ? totalAudioSamples
                    : std::min<uint64_t>(totalAudioSamples, nextAudioSample + perFrameSamples);
                if (endSample < nextAudioSample) endSample = nextAudioSample;
                const uint64_t sampleCount = endSample - nextAudioSample;
                audioSliceBytes = static_cast<size_t>(sampleCount * wav.blockAlign);
                audioFileOffset = wav.dataOffset + nextAudioSample * wav.blockAlign;
                nextAudioSample = endSample;
            }

            const uint64_t blockPairSize = sizeof(MlvVidfHdr) + packedFrameBytes +
                (wav.valid ? (sizeof(MlvAudfHdr) + audioSliceBytes) : 0ULL);

            // Span to .M00, .M01, ... before exceeding maxChunkBytes (keep >= 1 VIDF in previous chunk)
            if (chunks.back().videoFrames > 0 &&
                chunks.back().bytesWritten + blockPairSize > effectiveMaxChunk) {
                if (!openNextChunk()) {
                    closeAllChunks(false);
                    return false;
                }
            }

            ChunkState& ch = chunks.back();

            // Write VIDF
            MlvVidfHdr vidf{};
            std::memcpy(vidf.blockType, "VIDF", 4);
            vidf.blockSize = static_cast<uint32_t>(sizeof(MlvVidfHdr) + packedFrameBytes);
            vidf.timestamp = relTsUs;
            vidf.frameNumber = static_cast<uint32_t>(i);
            vidf.cropPosX = physicalCrop ? 0u : static_cast<uint16_t>(effCropL);
            vidf.cropPosY = physicalCrop ? 0u : static_cast<uint16_t>(effCropT);
            vidf.panPosX = vidf.cropPosX;
            vidf.panPosY = vidf.cropPosY;
            vidf.frameSpace = 0;

            uint64_t vidfOffset = 0;
            if (!appendBlock(ch, &vidf, sizeof(vidf), &vidfOffset) ||
                !appendBlock(ch, packedPayload.data(), packedFrameBytes)) {
                closeAllChunks(false);
                return false;
            }
            ch.videoFrames++;
            xrefs.push_back(MlvXrefEntry{ ch.fileNum, 0, 1, vidfOffset });

            // Write paired AUDF (1:1 index correspondence with VIDF for FFmpeg & MLV-App)
            if (wav.valid) {
                MlvAudfHdr audf{};
                std::memcpy(audf.blockType, "AUDF", 4);
                audf.blockSize = static_cast<uint32_t>(sizeof(MlvAudfHdr) + audioSliceBytes);
                audf.timestamp = relTsUs;
                audf.frameNumber = static_cast<uint32_t>(i);
                audf.frameSpace = 0;

                if (audioSliceBytes > audioChunkBuf.size()) {
                    audioChunkBuf.resize(audioSliceBytes);
                }
                if (audioSliceBytes > 0 && !readAtExact(audioFd, audioFileOffset, audioChunkBuf.data(), audioSliceBytes)) {
                    listener.onError("Failed reading WAV PCM audio slice");
                    closeAllChunks(false);
                    return false;
                }

                uint64_t audfOffset = 0;
                if (!appendBlock(ch, &audf, sizeof(audf), &audfOffset) ||
                    (audioSliceBytes > 0 && !appendBlock(ch, audioChunkBuf.data(), audioSliceBytes))) {
                    closeAllChunks(false);
                    return false;
                }
                ch.audioFrames++;
                xrefs.push_back(MlvXrefEntry{ ch.fileNum, 0, 2, audfOffset });
            }
        }

        // Write XREF block + trailing NULL terminator block in the final chunk
        {
            ChunkState& chLast = chunks.back();
            MlvXrefHdr xrefHdr{};
            std::memcpy(xrefHdr.blockType, "XREF", 4);
            xrefHdr.blockSize = static_cast<uint32_t>(sizeof(MlvXrefHdr) + xrefs.size() * sizeof(MlvXrefEntry));
            xrefHdr.timestamp = 0;
            xrefHdr.frameType = wav.valid ? 3u : 1u;
            xrefHdr.entryCount = static_cast<uint32_t>(xrefs.size());

            if (!appendBlock(chLast, &xrefHdr, sizeof(xrefHdr)) ||
                (!xrefs.empty() && !appendBlock(chLast, xrefs.data(), xrefs.size() * sizeof(MlvXrefEntry)))) {
                closeAllChunks(false);
                return false;
            }

            // Trailing NULL block allows MLV-App's sequential parser to skip XREF cleanly to EOF
            MlvBlockHdr nullEnd{};
            std::memcpy(nullEnd.blockType, "NULL", 4);
            nullEnd.blockSize = sizeof(MlvBlockHdr);
            nullEnd.timestamp = 0;
            if (!appendBlock(chLast, &nullEnd, sizeof(nullEnd))) {
                closeAllChunks(false);
                return false;
            }
        }

        int totalVideoOut = 0;
        int totalAudioOut = 0;
        for (const auto& ch : chunks) {
            totalVideoOut += static_cast<int>(ch.videoFrames);
            totalAudioOut += static_cast<int>(ch.audioFrames);
        }

        if (!closeAllChunks(true)) {
            listener.onError("Failed finalizing MLVI frame counters");
            return false;
        }

        if (outSummary) {
            outSummary->chunkCount = static_cast<int>(chunks.size());
            outSummary->videoFrames = totalVideoOut;
            outSummary->audioFrames = totalAudioOut;
            outSummary->width = outW;
            outSummary->height = outH;
            outSummary->bitsPerPixel = bpp;
            outSummary->cfaPattern = cfaPattern;
            outSummary->fpsNum = static_cast<int32_t>(mlvFpsNom);
            outSummary->fpsDen = static_cast<int32_t>(mlvFpsDen);
            outSummary->blackLevel = blackLevel;
            outSummary->whiteLevel = whiteLevel;
            outSummary->orientationDeg = orientDeg;
        }

        listener.onProgressUpdate(100);
        listener.onCompleted();
        return totalVideoOut > 0;
    }

    namespace {
        class PathMlvExportListener : public MlvExportListener {
        public:
            PathMlvExportListener(const std::string& outputDir, const std::string& clipName)
                : mOutputDir(outputDir), mClipName(clipName) {}

            int onNeedChunkFd(int chunkIndex) override {
                const std::string path = mOutputDir + "/" + mClipName + MlvExporter::chunkExtensionForIndex(chunkIndex);
                const int fd = ::open(path.c_str(), O_CREAT | O_TRUNC | O_RDWR, 0644);
                if (fd >= 0) {
                    mCreatedPaths.push_back(path);
                }
                return fd;
            }

            bool onProgressUpdate(int) override { return true; }
            void onAttemptingRecovery() override {}
            void onCompleted() override {}
            void onError(const std::string& error) override { mLastError = error; }

            const std::vector<std::string>& createdPaths() const { return mCreatedPaths; }
            const std::string& lastError() const { return mLastError; }

        private:
            std::string mOutputDir;
            std::string mClipName;
            std::vector<std::string> mCreatedPaths;
            std::string mLastError;
        };
    }

    bool MlvExporter::exportContainersToMlvPaths(
        const std::vector<std::string>& containerPaths,
        const std::string& audioWavPath,
        const std::string& outputDir,
        const std::string& clipName,
        int fromFrameNumber,
        int toFrameNumber,
        const MlvCropConfig& crop,
        uint64_t maxChunkBytes,
        MlvExportSummary* outSummary)
    {
        std::vector<int> containerFds;
        containerFds.reserve(containerPaths.size());
        for (const auto& p : containerPaths) {
            const int fd = ::open(p.c_str(), O_RDONLY);
            if (fd < 0) {
                for (int openFd : containerFds) ::close(openFd);
                return false;
            }
            containerFds.push_back(fd);
        }

        int audioFd = -1;
        if (!audioWavPath.empty()) {
            audioFd = ::open(audioWavPath.c_str(), O_RDONLY);
        }

        PathMlvExportListener listener(outputDir, clipName);
        MlvExportSummary localSummary;
        const bool ok = exportContainersToMlv(
            containerFds, audioFd, fromFrameNumber, toFrameNumber, crop, listener, maxChunkBytes, &localSummary);

        if (audioFd >= 0) {
            ::close(audioFd);
        }
        if (ok && outSummary) {
            localSummary.chunkPaths = listener.createdPaths();
            *outSummary = localSummary;
        }
        return ok;
    }

} // namespace motioncam
