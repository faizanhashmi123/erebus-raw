/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * Host-platform RAW encoder/decoder implementing the RawEncoder interface for
 * computer verification of RawContainer, RawBufferStreamer, recovery, and DNG export.
 * On Android arm64-v8a targets, the app links upstream libmotioncam-encoder.a.
 */

#include "motioncam/RawEncoder.h"
#include <zstd.h>

#include <algorithm>
#include <cstring>
#include <stdexcept>
#include <vector>

namespace motioncam {
namespace encoder {

namespace {

constexpr uint8_t kMagic[4] = {'E', 'R', 'Z', '1'};

void unpackRowToU16(
    const uint8_t* srcRow,
    PixelFormat pixelFormat,
    int xstart,
    int xend,
    uint16_t* dst)
{
    int idx = 0;
    if (pixelFormat == ANDROID_RAW10) {
        for (int x = xstart; x < xend; ++x) {
            int group = x / 4;
            int p = x & 3;
            const uint8_t* in = srcRow + group * 5;
            dst[idx++] = static_cast<uint16_t>(
                (static_cast<uint16_t>(in[p]) << 2) |
                ((in[4] >> (p * 2)) & 0x03u));
        }
    } else if (pixelFormat == ANDROID_RAW12) {
        for (int x = xstart; x < xend; ++x) {
            int group = x / 2;
            int p = x & 1;
            const uint8_t* in = srcRow + group * 3;
            dst[idx++] = static_cast<uint16_t>(
                (static_cast<uint16_t>(in[p]) << 4) |
                ((in[2] >> (p * 4)) & 0x0Fu));
        }
    } else {
        for (int x = xstart; x < xend; ++x) {
            dst[idx++] = static_cast<uint16_t>(srcRow[x * 2]) |
                         (static_cast<uint16_t>(srcRow[x * 2 + 1]) << 8);
        }
    }
}

size_t compressU16InPlace(uint8_t* data, const std::vector<uint16_t>& pixels, size_t maxDstBytes) {
    const size_t rawBytes = pixels.size() * sizeof(uint16_t);
    std::vector<uint8_t> compressed(ZSTD_compressBound(rawBytes));
    size_t cSize = ZSTD_compress(compressed.data(), compressed.size(), pixels.data(), rawBytes, 3);
    if (ZSTD_isError(cSize)) {
        throw std::runtime_error(std::string("Host ZSTD_compress failed: ") + ZSTD_getErrorName(cSize));
    }

    const size_t total = 8 + cSize;
    if (total > maxDstBytes) {
        throw std::runtime_error("Host ZSTD compressed payload exceeds input buffer capacity");
    }

    std::memcpy(data, kMagic, 4);
    uint32_t rawLen32 = static_cast<uint32_t>(rawBytes);
    std::memcpy(data + 4, &rawLen32, 4);
    std::memcpy(data + 8, compressed.data(), cSize);
    return total;
}

} // namespace

size_t encode(uint8_t* data,
              PixelFormat pixelFormat,
              const int xstart,
              const int xend,
              const int ystart,
              const int yend,
              const int rowStride)
{
    const int width = xend - xstart;
    const int height = yend - ystart;
    if (width <= 0 || height <= 0) {
        return 0;
    }

    std::vector<uint16_t> unpacked(static_cast<size_t>(width) * static_cast<size_t>(height));
    for (int y = ystart; y < yend; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * static_cast<size_t>(rowStride);
        unpackRowToU16(row, pixelFormat, xstart, xend, unpacked.data() + static_cast<size_t>(y - ystart) * width);
    }

    const size_t maxCap = static_cast<size_t>(rowStride) * static_cast<size_t>(yend);
    return compressU16InPlace(data, unpacked, maxCap);
}

size_t encodeAndBin(uint8_t* data,
                    PixelFormat pixelFormat,
                    const int xstart,
                    const int xend,
                    const int ystart,
                    const int yend,
                    const int rowStride)
{
    const int width = xend - xstart;
    const int height = yend - ystart;
    const int binW = width / 2;
    const int binH = height / 2;
    if (binW <= 0 || binH <= 0) {
        return 0;
    }

    std::vector<uint16_t> full(static_cast<size_t>(width) * static_cast<size_t>(height));
    for (int y = ystart; y < yend; ++y) {
        const uint8_t* row = data + static_cast<size_t>(y) * static_cast<size_t>(rowStride);
        unpackRowToU16(row, pixelFormat, xstart, xend, full.data() + static_cast<size_t>(y - ystart) * width);
    }

    std::vector<uint16_t> binned(static_cast<size_t>(binW) * static_cast<size_t>(binH));
    for (int by = 0; by < binH; by += 2) {
        for (int bx = 0; bx < binW; bx += 2) {
            for (int cy = 0; cy < 2 && (by + cy) < binH; ++cy) {
                for (int cx = 0; cx < 2 && (bx + cx) < binW; ++cx) {
                    int sx = bx * 2 + cx;
                    int sy = by * 2 + cy;
                    uint32_t sum = 0;
                    int count = 0;
                    for (int dy = 0; dy <= 2; dy += 2) {
                        for (int dx = 0; dx <= 2; dx += 2) {
                            if (sy + dy < height && sx + dx < width) {
                                sum += full[static_cast<size_t>(sy + dy) * width + (sx + dx)];
                                ++count;
                            }
                        }
                    }
                    binned[static_cast<size_t>(by + cy) * binW + (bx + cx)] =
                        static_cast<uint16_t>(sum / std::max(1, count));
                }
            }
        }
    }

    const size_t maxCap = static_cast<size_t>(rowStride) * static_cast<size_t>(yend);
    return compressU16InPlace(data, binned, maxCap);
}

size_t decode(uint16_t* output, const int width, const int height, const uint8_t* input, const size_t len) {
    const size_t expectedBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * sizeof(uint16_t);
    if (len < 8 || std::memcmp(input, kMagic, 4) != 0) {
        throw std::runtime_error("Host encoder decode: invalid magic or header");
    }

    uint32_t storedBytes = 0;
    std::memcpy(&storedBytes, input + 4, 4);
    if (storedBytes != expectedBytes) {
        throw std::runtime_error("Host encoder decode: frame dimension mismatch");
    }

    size_t res = ZSTD_decompress(output, expectedBytes, input + 8, len - 8);
    if (ZSTD_isError(res)) {
        throw std::runtime_error(std::string("Host ZSTD_decompress failed: ") + ZSTD_getErrorName(res));
    }
    return res;
}

} // namespace encoder
} // namespace motioncam
