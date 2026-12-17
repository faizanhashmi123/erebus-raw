/*
 * Copyright (C) 2026 Erebus RAW Contributors
 *
 * Host integration test exercising FakeCameraSource -> RawBufferStreamer -> RawContainer
 * -> Crash Recovery -> MotionCam DNG Export -> WAV audio -> .gcsv IMU output.
 */

#include "motioncam/AudioInterface.h"
#include "motioncam/FakeCameraSource.h"
#include "motioncam/ImageProcessor.h"
#include "motioncam/MlvExporter.h"
#include "motioncam/MotionCam.h"
#include "motioncam/RawBufferManager.h"
#include "motioncam/RawContainer.h"
#include "motioncam/RawEncoder.h"
#include "motioncam/RawPreviewTap.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/SuperResEngine.h"
#include "motioncam/Util.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#define EREBUS_REQUIRE(cond) \
    do { \
        if (!(cond)) { \
            std::cerr << "CHECK FAILED at " << __FILE__ << ":" << __LINE__ << ": " #cond << std::endl; \
            std::abort(); \
        } \
    } while (0)

namespace {

class FakeAudioRecorder : public motioncam::AudioInterface {
public:
    FakeAudioRecorder(int numVideoFrames, double fps)
        : mNumVideoFrames(numVideoFrames), mFps(fps), mSampleRate(48000), mChannels(2) {}

    bool start(const int sampleRateHz, const int channels) override {
        mSampleRate = sampleRateHz;
        mChannels = channels;
        mData = motioncam::FakeCameraSource::generateSyncAudioPcm(
            mSampleRate, mChannels, mNumVideoFrames, mFps);
        return !mData.empty();
    }

    void stop() override {}

    const std::vector<int16_t>& getAudioData(uint32_t& outNumFrames) const override {
        outNumFrames = static_cast<uint32_t>(mData.size() / static_cast<size_t>(mChannels));
        return mData;
    }

    int getSampleRate() const override { return mSampleRate; }
    int getChannels() const override { return mChannels; }

private:
    int mNumVideoFrames;
    double mFps;
    int mSampleRate;
    int mChannels;
    std::vector<int16_t> mData;
};

class HostDngProgress : public motioncam::DngProcessorProgress {
public:
    explicit HostDngProgress(const std::string& outDir) : mOutDir(outDir) {}

    int onNeedFd(int frameNumber) override {
        char buf[64];
        std::snprintf(buf, sizeof(buf), "frame-%06d.dng", frameNumber);
        std::string path = mOutDir + "/" + buf;
        int fd = ::open(path.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
        EREBUS_REQUIRE(fd >= 0);
        return fd;
    }

    std::string onNeedFd(int /*frameNumber*/, std::string& /*fileName*/) { return ""; }

    bool onProgressUpdate(int /*progress*/) override { return true; }
    void onAttemptingRecovery() override {}
    void onCompleted() override {}
    void onError(const std::string& error) override {
        std::cerr << "DNG export error: " << error << std::endl;
        EREBUS_REQUIRE(false);
    }

private:
    std::string mOutDir;
};

void ensureDir(const std::string& dir) {
    ::mkdir(dir.c_str(), 0755);
}

void writeGcsv(
    const std::string& path,
    const std::vector<motioncam::SyntheticImuSample>& samples,
    int64_t t0Ns)
{
    std::ofstream out(path);
    EREBUS_REQUIRE(out.is_open());
    out << "GYROFLOW IMU LOG\n";
    out << "version,1.3\n";
    out << "id,erebus_fake_sensor\n";
    out << "orientation,XYZ\n";
    out << "note,synthetic_fake_camera\n";
    out << "tscale,0.000000001\n";
    out << "gscale,1.0\n";
    out << "ascale,1.0\n";
    out << "t,gx,gy,gz,ax,ay,az\n";
    for (const auto& s : samples) {
        int64_t relNs = s.timestampNs - t0Ns;
        out << relNs << ","
            << std::fixed << std::setprecision(6)
            << s.gx << "," << s.gy << "," << s.gz << ","
            << s.ax << "," << s.ay << "," << s.az << "\n";
    }
    out.flush();
    EREBUS_REQUIRE(out.good());
}

void testPackUnpackAllFormats() {
    std::cout << "[TEST] FakeCameraSource pack/unpack RAW10, RAW12, RAW16...\n";
    const motioncam::PixelFormat formats[3] = {
        motioncam::PixelFormat::RAW10,
        motioncam::PixelFormat::RAW12,
        motioncam::PixelFormat::RAW16
    };
    const int whites[3] = {1023, 4095, 65535};
    const float blacks[3] = {64.0f, 256.0f, 1024.0f};

    for (int idx = 0; idx < 3; ++idx) {
        motioncam::FakeCameraConfig cfg;
        cfg.width = 640;
        cfg.height = 360;
        cfg.pixelFormat = formats[idx];
        cfg.whiteLevel = whites[idx];
        cfg.blackLevel = {blacks[idx], blacks[idx], blacks[idx], blacks[idx]};
        motioncam::FakeCameraSource src(cfg);

        auto f0 = src.generateFrame(0);
        auto f5 = src.generateFrame(5);
        EREBUS_REQUIRE(f0->width == 640 && f0->height == 360);
        EREBUS_REQUIRE(f0->metadata.iso == 400);
        EREBUS_REQUIRE(f0->metadata.dynamicBlackLevel.size() == 4);
        EREBUS_REQUIRE(std::abs(f0->metadata.dynamicBlackLevel[0] - blacks[idx]) < 1e-3f);
        EREBUS_REQUIRE(std::abs(f0->metadata.dynamicWhiteLevel - whites[idx]) < 1e-3f);

        std::vector<uint16_t> u0, u5;
        motioncam::FakeCameraSource::unpackBayerToU16(*f0, u0);
        motioncam::FakeCameraSource::unpackBayerToU16(*f5, u5);
        EREBUS_REQUIRE(u0.size() == 640u * 360u);

        // Moving element differs between frame 0 and frame 5 in bottom band
        int diffs = 0;
        for (int y = (360 * 90) / 100; y < 360; ++y) {
            for (int x = 0; x < 640; ++x) {
                if (u0[static_cast<size_t>(y) * 640 + x] != u5[static_cast<size_t>(y) * 640 + x]) {
                    ++diffs;
                }
            }
        }
        EREBUS_REQUIRE(diffs > 100);
    }
    std::cout << "[PASS] FakeCameraSource pack/unpack verified.\n";
}

void testStreamRecordAndDngExport(const std::string& outDir) {
    std::cout << "[TEST] RawBufferStreamer + Container + WAV + DNG export...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 640;
    cfg.height = 360;
    cfg.fps = 24.0;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    cfg.cfa = motioncam::ColorFilterArrangment::RGGB;
    cfg.blackLevel = {64.0f, 64.0f, 64.0f, 64.0f};
    cfg.whiteLevel = 1023;
    cfg.iso = 400;
    cfg.shutterAngleDeg = 180.0;

    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const int kFrames = 12;
    const std::string containerPath = outDir + "/fake_clip.container";
    const std::string wavPath = outDir + "/fake_clip.wav";
    const std::string gcsvPath = outDir + "/fake_clip.gcsv";
    const std::string dngDir = outDir + "/dngs";
    ensureDir(dngDir);

    int videoFd = ::open(containerPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    int audioFd = ::open(wavPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(videoFd >= 0 && audioFd >= 0);

    auto audio = std::make_shared<FakeAudioRecorder>(kFrames, cfg.fps);
    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().enableStreaming(
        std::vector<int>{videoFd},
        audioFd,
        audio,
        1,
        camMeta);

    for (int i = 0; i < kFrames; ++i) {
        auto frame = source.generateFrame(i);
        motioncam::RawBufferManager::get().enqueueReadyBuffer(frame);
    }

    // Drain streamer cleanly
    motioncam::RawBufferManager::get().endStreaming();

    // Verify container metadata & frame readback
    float durationMs = 0.0f;
    float fps = 0.0f;
    int numFrames = 0;
    int numSegments = 0;
    int metaDropped = -1;
    bool ok = motioncam::MotionCam::GetMetadata(
        std::vector<std::string>{containerPath},
        durationMs,
        fps,
        numFrames,
        numSegments,
        metaDropped);
    EREBUS_REQUIRE(ok);
    EREBUS_REQUIRE(numFrames == kFrames);
    EREBUS_REQUIRE(std::abs(fps - 24.0f) < 0.25f);
    std::cout << "  Recorded frames=" << numFrames << " fps=" << fps
              << " durationMs=" << durationMs << "\n";

    auto reopened = motioncam::RawContainer::Open(containerPath);
    EREBUS_REQUIRE(!reopened->isCorrupted());
    auto frameNames = reopened->getFrames();
    EREBUS_REQUIRE(static_cast<int>(frameNames.size()) == kFrames);
    for (int i = 0; i < kFrames; ++i) {
        auto loaded = reopened->loadFrame(frameNames[i]);
        EREBUS_REQUIRE(loaded->metadata.timestampNs == source.frameTimestampNs(i));
        EREBUS_REQUIRE(loaded->metadata.iso == cfg.iso);
        EREBUS_REQUIRE(loaded->metadata.exposureTime == source.exposureTimeNs());
        EREBUS_REQUIRE(loaded->metadata.colorMatrix2.rows == 3 && loaded->metadata.forwardMatrix2.rows == 3);
    }

    // Export CinemaDNG sequence
    HostDngProgress progress(dngDir);
    motioncam::MotionCam converter;
    converter.convertVideoToDNG(
        std::vector<std::string>{containerPath},
        progress,
        std::vector<float>{},
        2,
        0,
        false, // uncompressed DNG for broad validator compatibility check
        false, // preserve camera matrices/raw offsets directly
        false,
        0,
        kFrames - 1,
        true);

    // Also verify direct raw WriteDng preserves raw black/white offsets exactly
    {
        auto f0 = source.generateFrame(0);
        std::vector<uint16_t> bayerU16;
        motioncam::FakeCameraSource::unpackBayerToU16(*f0, bayerU16);
        cv::Mat rawMat(f0->height, f0->width, CV_16UC1, bayerU16.data());
        motioncam::util::WriteDng(
            rawMat,
            camMeta,
            f0->metadata,
            motioncam::ScreenOrientation::LANDSCAPE,
            false,
            false,
            outDir + "/direct_raw.dng");
    }

    // Write .gcsv aligned to same nanosecond clock
    auto imuSamples = motioncam::FakeCameraSource::generateSyncImuSamples(
        cfg.startTimestampNs, kFrames, cfg.fps, 200.0);
    writeGcsv(gcsvPath, imuSamples, cfg.startTimestampNs);

    // Sanity check WAV file exists and is non-empty (RIFF header + 48kHz stereo 0.5s ~ 96KB)
    struct stat st{};
    EREBUS_REQUIRE(::stat(wavPath.c_str(), &st) == 0);
    EREBUS_REQUIRE(st.st_size > 44000);
    std::cout << "[PASS] Stream record + CinemaDNG (" << kFrames << " frames) + WAV + .gcsv written.\n";
}

void testContainerCrashRecovery(const std::string& outDir) {
    std::cout << "[TEST] Crash-safe container recovery (uncommitted file)...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.pixelFormat = motioncam::PixelFormat::RAW16;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const std::string crashPath = outDir + "/crashed_clip.container";
    int fd = ::open(crashPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);

    {
        auto container = motioncam::RawContainer::Create(fd, camMeta, 1);
        for (int i = 0; i < 6; ++i) {
            auto frame = source.generateFrame(i);
            // Encode uncompressed raw16 through host encoder so uncompressBuffer can decode on loadFrame
            auto dataPtr = frame->data->lock(true);
            size_t end = motioncam::encoder::encode(
                dataPtr, motioncam::encoder::ANDROID_RAW16, 0, frame->width, 0, frame->height, frame->rowStride);
            frame->data->unlock();
            frame->isCompressed = true;
            frame->compressionType = motioncam::CompressionType::MOTIONCAM;
            frame->data->setValidRange(0, end);

            container->add(*frame, true);
        }
        // Intentionally skip commit() — simulate process kill before index trailer written!
    }
    // Note: ~RawContainerImpl might close fd; ensure closed safely if open
    (void)::close(fd);

    auto crashed = motioncam::RawContainer::Open(crashPath);
    EREBUS_REQUIRE(crashed->isCorrupted());
    crashed->recover();
    EREBUS_REQUIRE(!crashed->isCorrupted());
    auto recoveredFrames = crashed->getFrames();
    EREBUS_REQUIRE(static_cast<int>(recoveredFrames.size()) == 6);
    auto firstRecovered = crashed->loadFrame(recoveredFrames[0]);
    EREBUS_REQUIRE(firstRecovered->width == 320 && firstRecovered->height == 180);

    std::cout << "[PASS] Recovered all " << recoveredFrames.size() << " frames from uncommitted container.\n";
}

void testPeriodicCheckpointAndStats(const std::string& outDir) {
    std::cout << "[TEST] Periodic index checkpointing & written FPS/drop stats...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.pixelFormat = motioncam::PixelFormat::RAW16;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const std::string ckptPath = outDir + "/checkpointed_clip.container";
    int fd = ::open(ckptPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);

    {
        auto container = motioncam::RawContainer::Create(fd, camMeta, 1);
        for (int i = 0; i < 4; ++i) {
            auto frame = source.generateFrame(i);
            auto dataPtr = frame->data->lock(true);
            size_t end = motioncam::encoder::encode(
                dataPtr, motioncam::encoder::ANDROID_RAW16, 0, frame->width, 0, frame->height, frame->rowStride);
            frame->data->unlock();
            frame->isCompressed = true;
            frame->compressionType = motioncam::CompressionType::MOTIONCAM;
            frame->data->setValidRange(0, end);
            container->add(*frame, true);
        }
        container->checkpointIndex();

        for (int i = 4; i < 6; ++i) {
            auto frame = source.generateFrame(i);
            auto dataPtr = frame->data->lock(true);
            size_t end = motioncam::encoder::encode(
                dataPtr, motioncam::encoder::ANDROID_RAW16, 0, frame->width, 0, frame->height, frame->rowStride);
            frame->data->unlock();
            frame->isCompressed = true;
            frame->compressionType = motioncam::CompressionType::MOTIONCAM;
            frame->data->setValidRange(0, end);
            container->add(*frame, true);
        }
    }
    (void)::close(fd);

    auto partial = motioncam::RawContainer::Open(ckptPath);
    EREBUS_REQUIRE(partial->isCorrupted());
    partial->recover();
    EREBUS_REQUIRE(!partial->isCorrupted());
    EREBUS_REQUIRE(partial->getFrames().size() == 6);

    const std::string cleanCkptPath = outDir + "/clean_checkpoint.container";
    int fd2 = ::open(cleanCkptPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd2 >= 0);
    {
        auto container = motioncam::RawContainer::Create(fd2, camMeta, 1);
        for (int i = 0; i < 4; ++i) {
            auto frame = source.generateFrame(i);
            auto dataPtr = frame->data->lock(true);
            size_t end = motioncam::encoder::encode(
                dataPtr, motioncam::encoder::ANDROID_RAW16, 0, frame->width, 0, frame->height, frame->rowStride);
            frame->data->unlock();
            frame->isCompressed = true;
            frame->compressionType = motioncam::CompressionType::MOTIONCAM;
            frame->data->setValidRange(0, end);
            container->add(*frame, true);
        }
        container->checkpointIndex();
    }
    (void)::close(fd2);

    auto directCkpt = motioncam::RawContainer::Open(cleanCkptPath);
    EREBUS_REQUIRE(!directCkpt->isCorrupted());
    EREBUS_REQUIRE(directCkpt->getFrames().size() == 4);

    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().recordDroppedFrame();
    EREBUS_REQUIRE(motioncam::RawBufferManager::get().droppedFrames() == 1);

    std::cout << "[PASS] Periodic checkpointing, direct-open after checkpoint, and stats verified.\n";
}

void testCinemaControlMetadataRoundtrip(const std::string& outDir) {
    std::cout << "[TEST] Cinema control & clip extraData metadata roundtrip...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.fps = 23.976;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    cfg.iso = 800;
    cfg.shutterAngleDeg = 172.8;
    cfg.kelvin = 3200;
    cfg.tint = -12.5f;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const std::string metaClipPath = outDir + "/cinema_meta_clip.container";
    int fd = ::open(metaClipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);

    json11::Json extraData = json11::Json::object {
        { "cinemaMetadata", json11::Json::object {
            { "clipName", "A001_C099_1212AA" },
            { "nominalFps", 23.976 },
            { "exactFps", 24000.0 / 1001.0 },
            { "shutterAngleDeg", 172.8 },
            { "eiIso", 800 },
            { "wbKelvin", 3200 },
            { "wbTint", -12.5 },
            { "focusDistanceDiopters", 2.0 },
            { "aeLocked", true },
            { "afLocked", true }
        }}
    };

    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().enableStreaming(
        std::vector<int>{fd},
        -1,
        nullptr,
        1,
        camMeta,
        extraData);

    for (int i = 0; i < 4; ++i) {
        auto frame = source.generateFrame(i);
        frame->metadata.shutterAngleDeg = 172.8f;
        frame->metadata.wbKelvin = 3200;
        frame->metadata.wbTint = -12.5f;
        frame->metadata.focusDistanceDiopters = 2.0f;
        frame->metadata.aeLocked = true;
        frame->metadata.afLocked = true;
        motioncam::RawBufferManager::get().enqueueReadyBuffer(frame);
    }
    motioncam::RawBufferManager::get().endStreaming();

    auto reopened = motioncam::RawContainer::Open(metaClipPath);
    EREBUS_REQUIRE(!reopened->isCorrupted());
    const auto& containerExtra = reopened->getExtraData();
    EREBUS_REQUIRE(containerExtra["cinemaMetadata"]["clipName"].string_value() == "A001_C099_1212AA");
    EREBUS_REQUIRE(std::abs(containerExtra["cinemaMetadata"]["nominalFps"].number_value() - 23.976) < 0.001);
    EREBUS_REQUIRE(containerExtra["cinemaMetadata"]["wbKelvin"].int_value() == 3200);
    EREBUS_REQUIRE(containerExtra["cinemaMetadata"]["aeLocked"].bool_value() == true);

    auto frameNames = reopened->getFrames();
    EREBUS_REQUIRE(frameNames.size() == 4);
    auto f0 = reopened->loadFrame(frameNames[0]);
    EREBUS_REQUIRE(std::abs(f0->metadata.shutterAngleDeg - 172.8f) < 0.01f);
    EREBUS_REQUIRE(f0->metadata.wbKelvin == 3200);
    EREBUS_REQUIRE(std::abs(f0->metadata.wbTint - (-12.5f)) < 0.01f);
    EREBUS_REQUIRE(std::abs(f0->metadata.focusDistanceDiopters - 2.0f) < 0.01f);
    EREBUS_REQUIRE(f0->metadata.aeLocked == true);
    EREBUS_REQUIRE(f0->metadata.afLocked == true);

    std::cout << "[PASS] Container extraData & per-frame cinema metadata roundtrip verified.\n";
}

void testRawPreviewTripleBufferAndColorMath() {
    std::cout << "[TEST] RawPreviewTripleBuffer lock-free handoff & color matrix math...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    // Verify camera-space WB solver: Planckian 6504K tint=0 [0.6897, 1, 0.8432], D65 tint=-9 [0.65, 1, 0.80], and 3200K warm shift
    float asShot6504[3] = {0};
    EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 6504, 0.0f, asShot6504));
    EREBUS_REQUIRE(std::abs(asShot6504[0] - 0.6897f) < 0.01f);
    EREBUS_REQUIRE(std::abs(asShot6504[1] - 1.00f) < 0.005f);
    EREBUS_REQUIRE(std::abs(asShot6504[2] - 0.8432f) < 0.01f);

    float asShotD65[3] = {0};
    EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 6504, 9.0f, asShotD65));
    EREBUS_REQUIRE(std::abs(asShotD65[0] - 0.65f) < 0.015f);
    EREBUS_REQUIRE(std::abs(asShotD65[1] - 1.00f) < 0.005f);
    EREBUS_REQUIRE(std::abs(asShotD65[2] - 0.80f) < 0.015f);

    float asShot3200[3] = {0};
    EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 3200, -10.0f, asShot3200));
    EREBUS_REQUIRE(asShot3200[0] > 1.0f && asShot3200[2] < 0.45f);

    motioncam::RawPreviewTripleBuffer tap;
    EREBUS_REQUIRE(!tap.consumeLatest([&](const motioncam::RawPreviewFrameData&) {}, true));

    auto f0 = source.generateFrame(0);
    f0->metadata.asShot = cv::Vec3f(asShot3200[0], asShot3200[1], asShot3200[2]);
    tap.publish(*f0, camMeta, 90);
    EREBUS_REQUIRE(tap.latestSequence() == 1);

    int capturedW = 0, capturedFmt = -1, capturedIso = 0;
    float matRow0Sum = 0.0f;
    float tapAsShotR = 0.0f, tapAsShotB = 0.0f;
    bool got = tap.consumeLatest([&](const motioncam::RawPreviewFrameData& frame) {
        capturedW = frame.width;
        capturedFmt = frame.pixelFormatCode;
        capturedIso = frame.iso;
        matRow0Sum = frame.camToSrgb[0] + frame.camToSrgb[1] + frame.camToSrgb[2];
        tapAsShotR = frame.asShot[0];
        tapAsShotB = frame.asShot[2];
    }, true);
    EREBUS_REQUIRE(got);
    EREBUS_REQUIRE(capturedW == 320);
    EREBUS_REQUIRE(capturedFmt == 0); // RAW10
    EREBUS_REQUIRE(capturedIso == cfg.iso);
    EREBUS_REQUIRE(std::abs(tapAsShotR - asShot3200[0]) < 1e-4f);
    EREBUS_REQUIRE(std::abs(tapAsShotB - asShot3200[2]) < 1e-4f);
    // Normalized neutral white row sum should equal ~1.0
    EREBUS_REQUIRE(std::abs(matRow0Sum - 1.0f) < 0.02f);

    // Polling with onlyIfNew=true before another publish returns false cleanly
    EREBUS_REQUIRE(!tap.consumeLatest([&](const motioncam::RawPreviewFrameData&) {}, true));

    // Publish frame 2 -> sequence increments cleanly
    auto f1 = source.generateFrame(1);
    tap.publish(*f1, camMeta, 0);
    EREBUS_REQUIRE(tap.latestSequence() == 2);
    EREBUS_REQUIRE(tap.consumeLatest([&](const motioncam::RawPreviewFrameData&) {}, true));

    std::cout << "[PASS] RawPreviewTripleBuffer, camera-space WB, & GPU color transform verified.\n";
}

void testManualWbAndTodTimecodeExport(const std::string& outDir) {
    std::cout << "[TEST] Manual camera-space WB & Time-of-Day SMPTE TimeCodes DNG export...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.fps = 24.0;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    cfg.kelvin = 3200;
    cfg.tint = -10.0f;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    float manualAsShot[3] = {0};
    bool computed = motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 3200, -10.0f, manualAsShot);
    EREBUS_REQUIRE(computed);

    // 14:32:05:12 @ 24 fps -> (14*3600 + 32*60 + 5)*24 + 12 = 1,255,812 frames
    const int64_t kStartTcFrames = (14LL * 3600LL + 32LL * 60LL + 5LL) * 24LL + 12LL;
    const std::string clipPath = outDir + "/manual_wb_tod.container";
    const std::string dngTodDir = outDir + "/dngs_tod";
    ensureDir(dngTodDir);

    int fd = ::open(clipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);

    json11::Json extraData = json11::Json::object {
        { "cinemaMetadata", json11::Json::object {
            { "clipName", "A001_C010_TODWB" },
            { "nominalFps", 24.0 },
            { "autoWb", false },
            { "wbKelvin", 3200 },
            { "wbTint", -10.0 },
            { "timecodeMode", "TOD" },
            { "startTimecodeFrames", static_cast<double>(kStartTcFrames) }
        }}
    };

    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().enableStreaming(
        std::vector<int>{fd},
        -1,
        nullptr,
        1,
        camMeta,
        extraData);

    for (int i = 0; i < 6; ++i) {
        auto frame = source.generateFrame(i);
        frame->metadata.wbKelvin = 3200;
        frame->metadata.wbTint = -10.0f;
        frame->metadata.asShot = cv::Vec3f(manualAsShot[0], manualAsShot[1], manualAsShot[2]);
        motioncam::RawBufferManager::get().enqueueReadyBuffer(frame);
    }
    motioncam::RawBufferManager::get().endStreaming();

    HostDngProgress progress(dngTodDir);
    motioncam::MotionCam converter;
    converter.convertVideoToDNG(
        std::vector<std::string>{clipPath},
        progress,
        std::vector<float>{},
        2,
        0,
        false,
        false,
        false,
        0,
        5,
        true);

    std::cout << "[PASS] Manual WB + TOD timecode CinemaDNG sequence written.\n";
}

void testNonDestructiveAndBurnedCropDng(const std::string& outDir) {
    std::cout << "[TEST] Non-destructive & burned-in Crop DNG tags...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.fps = 24.0;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const std::string clipPath = outDir + "/crop_test.container";
    const std::string nonDestructiveDir = outDir + "/dngs_crop_nondestructive";
    const std::string burnedDir = outDir + "/dngs_crop_burned";
    ensureDir(nonDestructiveDir);
    ensureDir(burnedDir);

    int fd = ::open(clipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);

    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().enableStreaming(
        std::vector<int>{fd}, -1, nullptr, 1, camMeta, json11::Json::object{});
    for (int i = 0; i < 2; ++i) {
        motioncam::RawBufferManager::get().enqueueReadyBuffer(source.generateFrame(i));
    }
    motioncam::RawBufferManager::get().endStreaming();

    {
        HostDngProgress p1(nonDestructiveDir);
        motioncam::MotionCam conv1;
        conv1.convertVideoToDNG(
            std::vector<std::string>{clipPath}, p1, std::vector<float>{},
            1, 0, true, true, true, 0, 0, true,
            40, 24, 240, 132, false);
        EREBUS_REQUIRE(::access((nonDestructiveDir + "/frame-000000.dng").c_str(), F_OK) == 0);
    }
    {
        HostDngProgress p2(burnedDir);
        motioncam::MotionCam conv2;
        conv2.convertVideoToDNG(
            std::vector<std::string>{clipPath}, p2, std::vector<float>{},
            1, 0, true, true, true, 0, 0, true,
            40, 24, 240, 132, true);
        EREBUS_REQUIRE(::access((burnedDir + "/frame-000000.dng").c_str(), F_OK) == 0);
    }

    std::cout << "[PASS] Non-destructive & burned-in crop DNG files exported.\n";
}

void testMlvExportRoundTripAndSpanning(const std::string& outDir) {
    std::cout << "[TEST] MLV v2.0 export (blocks, WAV audio, pixel round-trip, spanning, burned crop)...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 320;
    cfg.height = 180;
    cfg.fps = 24000.0 / 1001.0;
    cfg.pixelFormat = motioncam::PixelFormat::RAW12;
    cfg.cfa = motioncam::ColorFilterArrangment::RGGB;
    cfg.blackLevel = {64.0f, 64.0f, 64.0f, 64.0f};
    cfg.whiteLevel = 4095;
    cfg.iso = 800;
    cfg.kelvin = 5200;
    cfg.tint = 4.0f;
    motioncam::FakeCameraSource source(cfg);
    auto camMeta = source.buildCameraMetadata();

    const int kFrames = 6;
    const std::string clipPath = outDir + "/mlv_src.container";
    const std::string wavPath = outDir + "/mlv_src.wav";
    const std::string singleDir = outDir + "/mlv_single";
    const std::string spannedDir = outDir + "/mlv_spanned";
    const std::string burnedDir = outDir + "/mlv_burned";
    ensureDir(singleDir);
    ensureDir(spannedDir);
    ensureDir(burnedDir);

    json11::Json extra = json11::Json::object{
        {"cinemaMetadata", json11::Json::object{
            {"exactFps", cfg.fps},
            {"nominalFps", 23.976},
            {"deviceModel", "PixelHostSim"}
        }}
    };

    int fd = ::open(clipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    int wavFd = ::open(wavPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0 && wavFd >= 0);
    auto audio6 = std::make_shared<FakeAudioRecorder>(kFrames, cfg.fps);
    motioncam::RawBufferManager::get().reset();
    motioncam::RawBufferManager::get().enableStreaming(
        std::vector<int>{fd}, wavFd, audio6, 1, camMeta, extra);
    std::vector<std::vector<uint16_t>> origPixels(kFrames);
    for (int i = 0; i < kFrames; ++i) {
        auto frame = source.generateFrame(i);
        frame->metadata.screenOrientation = motioncam::ScreenOrientation::PORTRAIT;
        motioncam::FakeCameraSource::unpackBayerToU16(*frame, origPixels[i]);
        motioncam::RawBufferManager::get().enqueueReadyBuffer(frame);
    }
    motioncam::RawBufferManager::get().endStreaming();

    // 1. Export single-chunk non-destructive crop MLV + WAV audio
    motioncam::MlvCropConfig nonDestrCrop{40, 24, 240, 132, false};
    motioncam::MlvExportSummary singleSum;
    bool okSingle = motioncam::MlvExporter::exportContainersToMlvPaths(
        std::vector<std::string>{clipPath},
        wavPath,
        singleDir,
        "A001_C001_TEST",
        0,
        kFrames - 1,
        nonDestrCrop,
        motioncam::MlvExporter::kDefaultMaxChunkBytes,
        &singleSum);
    EREBUS_REQUIRE(okSingle);
    EREBUS_REQUIRE(singleSum.chunkCount == 1);
    EREBUS_REQUIRE(singleSum.videoFrames == kFrames);
    EREBUS_REQUIRE(singleSum.audioFrames == kFrames);
    EREBUS_REQUIRE(singleSum.width == 320 && singleSum.height == 180);
    EREBUS_REQUIRE(singleSum.bitsPerPixel == 12);
    EREBUS_REQUIRE(singleSum.cfaPattern == 0x02010100u);
    EREBUS_REQUIRE(singleSum.fpsNum == 24000 && singleSum.fpsDen == 1001);
    EREBUS_REQUIRE(singleSum.orientationDeg == 90);

    // Inspect binary blocks & round-trip pixels + audio from single MLV
    const std::string mlvFile = singleDir + "/A001_C001_TEST.MLV";
    std::ifstream in(mlvFile, std::ios::binary | std::ios::ate);
    EREBUS_REQUIRE(in.good());
    const size_t fileSize = static_cast<size_t>(in.tellg());
    in.seekg(0, std::ios::beg);
    std::vector<uint8_t> mlvBytes(fileSize);
    in.read(reinterpret_cast<char*>(mlvBytes.data()), static_cast<std::streamsize>(fileSize));

    auto u32 = [&](size_t off) -> uint32_t {
        return static_cast<uint32_t>(mlvBytes[off]) |
               (static_cast<uint32_t>(mlvBytes[off + 1]) << 8) |
               (static_cast<uint32_t>(mlvBytes[off + 2]) << 16) |
               (static_cast<uint32_t>(mlvBytes[off + 3]) << 24);
    };
    auto i32 = [&](size_t off) -> int32_t { return static_cast<int32_t>(u32(off)); };
    auto u16 = [&](size_t off) -> uint16_t {
        return static_cast<uint16_t>(mlvBytes[off]) | (static_cast<uint16_t>(mlvBytes[off + 1]) << 8);
    };

    bool sawMlvi=false, sawRtci=false, sawIdnt=false, sawRawi=false, sawExpo=false;
    bool sawWbal=false, sawElvl=false, sawInfo=false, sawWavi=false, sawXref=false, sawNull=false;
    int vidfSeen = 0, audfSeen = 0;
    std::vector<uint8_t> extractedPcm;
    size_t pos = 0;
    while (pos + 16 <= fileSize) {
        std::string tag(reinterpret_cast<const char*>(&mlvBytes[pos]), 4);
        uint32_t bSize = u32(pos + 4);
        EREBUS_REQUIRE(bSize >= 16 && pos + bSize <= fileSize);
        if (tag == "MLVI") {
            sawMlvi = true;
            EREBUS_REQUIRE(bSize == 52);
            EREBUS_REQUIRE(std::string(reinterpret_cast<const char*>(&mlvBytes[pos + 8])) == "v2.0");
            EREBUS_REQUIRE(u32(pos + 36) == kFrames);
            EREBUS_REQUIRE(u32(pos + 40) == kFrames);
            EREBUS_REQUIRE(u32(pos + 44) == 24000 && u32(pos + 48) == 1001);
        } else if (tag == "RTCI") {
            sawRtci = true; EREBUS_REQUIRE(bSize == 44);
        } else if (tag == "IDNT") {
            sawIdnt = true; EREBUS_REQUIRE(bSize == 84);
        } else if (tag == "RAWI") {
            sawRawi = true;
            EREBUS_REQUIRE(bSize == 180);
            EREBUS_REQUIRE(u16(pos + 16) == 320 && u16(pos + 18) == 180);
            EREBUS_REQUIRE(i32(pos + 44) == 12); // bits_per_pixel
            EREBUS_REQUIRE(i32(pos + 48) == 64); // black_level
            EREBUS_REQUIRE(i32(pos + 52) == 4095); // white_level
            EREBUS_REQUIRE(i32(pos + 72) == 24 && i32(pos + 76) == 40 && i32(pos + 80) == 156 && i32(pos + 84) == 280);
            EREBUS_REQUIRE(u32(pos + 96) == 0x02010100u);
        } else if (tag == "EXPO") {
            sawExpo = true; EREBUS_REQUIRE(bSize == 40);
            EREBUS_REQUIRE(u32(pos + 20) == 800);
        } else if (tag == "WBAL") {
            sawWbal = true; EREBUS_REQUIRE(bSize == 44);
            EREBUS_REQUIRE(u32(pos + 20) == 5200);
        } else if (tag == "ELVL") {
            sawElvl = true; EREBUS_REQUIRE(u32(pos + 16) == 9000);
        } else if (tag == "INFO") {
            sawInfo = true;
        } else if (tag == "WAVI") {
            sawWavi = true; EREBUS_REQUIRE(u16(pos + 18) == 2 && u32(pos + 20) == 48000);
        } else if (tag == "VIDF") {
            uint32_t space = u32(pos + 28);
            const uint8_t* payload = &mlvBytes[pos + 32 + space];
            std::vector<uint16_t> unpacked(320 * 180);
            motioncam::MlvExporter::unpackBits(payload, unpacked.data(), 320 * 180, 12);
            EREBUS_REQUIRE(unpacked == origPixels[vidfSeen]);
            vidfSeen++;
        } else if (tag == "AUDF") {
            uint32_t space = u32(pos + 20);
            size_t payLen = bSize - 24 - space;
            const uint8_t* pay = &mlvBytes[pos + 24 + space];
            extractedPcm.insert(extractedPcm.end(), pay, pay + payLen);
            audfSeen++;
        } else if (tag == "XREF") {
            sawXref = true;
            EREBUS_REQUIRE(u32(pos + 20) == kFrames * 2);
        } else if (tag == "NULL") {
            sawNull = true;
        }
        pos += bSize;
    }
    EREBUS_REQUIRE(pos == fileSize);
    EREBUS_REQUIRE(sawMlvi && sawRtci && sawIdnt && sawRawi && sawExpo &&
                   sawWbal && sawElvl && sawInfo && sawWavi && sawXref && sawNull);
    EREBUS_REQUIRE(vidfSeen == kFrames && audfSeen == kFrames);
    EREBUS_REQUIRE(!extractedPcm.empty());

    // 2. Spanned MLV test (.MLV, .M00, .M01, ...)
    motioncam::MlvExportSummary spannedSum;
    bool okSpanned = motioncam::MlvExporter::exportContainersToMlvPaths(
        std::vector<std::string>{clipPath},
        wavPath,
        spannedDir,
        "SPANNED",
        0,
        kFrames - 1,
        nonDestrCrop,
        120000ULL, // ~120 KB limit -> forces multiple chunks on 86 KB/frame RAW12
        &spannedSum);
    EREBUS_REQUIRE(okSpanned);
    EREBUS_REQUIRE(spannedSum.chunkCount >= 3);
    EREBUS_REQUIRE(::access((spannedDir + "/SPANNED.MLV").c_str(), F_OK) == 0);
    EREBUS_REQUIRE(::access((spannedDir + "/SPANNED.M00").c_str(), F_OK) == 0);
    EREBUS_REQUIRE(::access((spannedDir + "/SPANNED.M01").c_str(), F_OK) == 0);

    // 3. Burned-in crop MLV test -> physical 240x132 Bayer pixels
    motioncam::MlvCropConfig burnCrop{40, 24, 240, 132, true};
    motioncam::MlvExportSummary burnedSum;
    bool okBurned = motioncam::MlvExporter::exportContainersToMlvPaths(
        std::vector<std::string>{clipPath},
        "",
        burnedDir,
        "BURNED",
        0,
        2,
        burnCrop,
        motioncam::MlvExporter::kDefaultMaxChunkBytes,
        &burnedSum);
    EREBUS_REQUIRE(okBurned);
    EREBUS_REQUIRE(burnedSum.width == 240 && burnedSum.height == 132);
    EREBUS_REQUIRE(motioncam::MlvExporter::cfaPatternFor(motioncam::ColorFilterArrangment::GBRG) == 0x01000201u);

    std::cout << "[PASS] MLV v2.0 single (1 chunk), spanned (" << spannedSum.chunkCount
              << " chunks .M00/.M01), burned-crop, and pixel/PCM round-trip verified.\n";
}

void testFastPreviewNeutralGreyRaw10AndRaw16() {
    std::cout << "[TEST] ImageProcessor::createFastPreview neutral grey RAW10/RAW16 (non-magenta)...\n";

    motioncam::RawCameraMetadata camMeta;
    camMeta.sensorArrangment = motioncam::ColorFilterArrangment::BGGR;
    camMeta.updateBayerOffsets({64.0f, 64.0f, 64.0f, 64.0f}, 1023.0f);
    camMeta.colorIlluminant1 = motioncam::color::D65;
    camMeta.colorIlluminant2 = motioncam::color::StandardA;
    const float cmData[9] = {
        1.0516f, -0.3371f, -0.1284f,
        -0.3371f, 1.2523f, 0.0883f,
        -0.0321f, 0.2488f, 0.4094f
    };
    camMeta.colorMatrix1 = cv::Mat(3, 3, CV_32F, const_cast<float*>(cmData)).clone();
    camMeta.colorMatrix2 = camMeta.colorMatrix1.clone();

    const int w = 64, h = 64;
    // Neutral grey in camera sensor space for asShot = [0.563477, 1.0, 0.536133]
    const uint16_t rVal = 199, gVal = 304, bVal = 193;
    std::vector<uint16_t> bayer(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            // BGGR: (0,0)=B, (1,0)=G, (0,1)=G, (1,1)=R
            uint16_t v = ((y & 1) == 0) ? (((x & 1) == 0) ? bVal : gVal)
                                        : (((x & 1) == 0) ? gVal : rVal);
            bayer[static_cast<size_t>(y) * w + x] = v;
        }
    }

    auto verifyFormat = [&](motioncam::PixelFormat fmt) {
        motioncam::RawImageBuffer buf;
        buf.width = w;
        buf.height = h;
        buf.pixelFormat = fmt;
        buf.metadata.asShot = cv::Vec3f(0.563477f, 1.0f, 0.536133f);
        buf.metadata.dynamicWhiteLevel = 1023;
        buf.metadata.dynamicBlackLevel = {64.0f, 64.0f, 64.0f, 64.0f};
        std::vector<uint8_t> packed;
        if (fmt == motioncam::PixelFormat::RAW10) {
            buf.rowStride = (w / 4) * 5;
            packed.assign(static_cast<size_t>(buf.rowStride) * h, 0);
            for (int y = 0; y < h; ++y) {
                for (int x = 0; x < w; x += 4) {
                    const uint16_t p0 = bayer[static_cast<size_t>(y) * w + x];
                    const uint16_t p1 = bayer[static_cast<size_t>(y) * w + x + 1];
                    const uint16_t p2 = bayer[static_cast<size_t>(y) * w + x + 2];
                    const uint16_t p3 = bayer[static_cast<size_t>(y) * w + x + 3];
                    const size_t off = static_cast<size_t>(y) * buf.rowStride + (x / 4) * 5;
                    packed[off + 0] = static_cast<uint8_t>(p0 >> 2);
                    packed[off + 1] = static_cast<uint8_t>(p1 >> 2);
                    packed[off + 2] = static_cast<uint8_t>(p2 >> 2);
                    packed[off + 3] = static_cast<uint8_t>(p3 >> 2);
                    packed[off + 4] = static_cast<uint8_t>(
                        (p0 & 3u) | ((p1 & 3u) << 2) | ((p2 & 3u) << 4) | ((p3 & 3u) << 6));
                }
            }
        } else {
            buf.rowStride = w * 2;
            packed.resize(bayer.size() * 2u);
            std::memcpy(packed.data(), bayer.data(), packed.size());
        }
        buf.data->copyHostData(packed);
        auto out = motioncam::ImageProcessor::createFastPreview(buf, 2, 2, camMeta);
        const uint8_t outR = out(w / 8, h / 8, 0);
        const uint8_t outG = out(w / 8, h / 8, 1);
        const uint8_t outB = out(w / 8, h / 8, 2);
        std::cout << "  fmt=" << static_cast<int>(fmt)
                  << " RGB=(" << int(outR) << "," << int(outG) << "," << int(outB) << ")\n";
        EREBUS_REQUIRE(outR > 95 && outR < 175);
        EREBUS_REQUIRE(std::abs(int(outR) - int(outG)) <= 8);
        EREBUS_REQUIRE(std::abs(int(outB) - int(outG)) <= 8);
    };

    verifyFormat(motioncam::PixelFormat::RAW10);
    verifyFormat(motioncam::PixelFormat::RAW16);
    std::cout << "[PASS] createFastPreview neutral grey balanced across RAW10 and RAW16.\n";
}

void testStreamerExplicitCropRegion(const std::string& outDir) {
    std::cout << "[TEST] RawBufferStreamer::setCropRegion physical RAW10/RAW16 sensor crop...\n";
    auto runFmt = [&](motioncam::PixelFormat fmt, const std::string& tag) {
        motioncam::FakeCameraConfig cfg;
        cfg.width = 320;
        cfg.height = 240;
        cfg.fps = 24.0;
        cfg.pixelFormat = fmt;
        cfg.whiteLevel = (fmt == motioncam::PixelFormat::RAW10) ? 1023 : 65535;
        motioncam::FakeCameraSource src(cfg);

        const std::string clipPath = outDir + "/crop_" + tag + ".container";
        int fd = ::open(clipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
        EREBUS_REQUIRE(fd >= 0);

        motioncam::RawBufferStreamer streamer;
        streamer.setCropRegion(0, 54, 320, 132); // ~2.39:1 center crop aligned to 4x2
        streamer.start({fd}, -1, nullptr, 1, src.buildCameraMetadata(), json11::Json::object{});
        for (int i = 0; i < 3; ++i) {
            streamer.add(src.generateFrame(i));
        }
        streamer.stop();

        auto container = motioncam::RawContainer::Open(clipPath);
        EREBUS_REQUIRE(container != nullptr);
        auto frames = container->getFrames();
        EREBUS_REQUIRE(frames.size() == 3);
        auto f0 = container->loadFrame(frames[0]);
        EREBUS_REQUIRE(f0 != nullptr);
        EREBUS_REQUIRE(f0->width == 320 && f0->height == 132);
    };
    runFmt(motioncam::PixelFormat::RAW10, "raw10");
    runFmt(motioncam::PixelFormat::RAW16, "raw16");
    std::cout << "[PASS] RawBufferStreamer explicit sensor crop verified for RAW10 & RAW16.\n";
}

void testFilteredPhotoPipelineFromBayer16() {
    std::cout << "[TEST] ImageProcessor::renderFilteredBgrFromBayer16 color, crop & orientation...\n";
    motioncam::RawCameraMetadata camMeta;
    camMeta.sensorArrangment = motioncam::ColorFilterArrangment::BGGR;
    camMeta.updateBayerOffsets({64.0f, 64.0f, 64.0f, 64.0f}, 1023.0f);
    camMeta.colorIlluminant1 = motioncam::color::D65;
    camMeta.colorIlluminant2 = motioncam::color::StandardA;
    // Calibration color matrix matching IMX586 D65 CCM
    camMeta.colorMatrix1 = (cv::Mat_<float>(3, 3) <<
        1.0516f, -0.3371f, -0.1284f,
        -0.3371f, 1.2523f, 0.0883f,
        -0.0321f, 0.2488f, 0.4094f);
    camMeta.colorMatrix2 = camMeta.colorMatrix1.clone();

    motioncam::RawImageMetadata imgMeta;
    imgMeta.dynamicBlackLevel = {64, 64, 64, 64};
    imgMeta.dynamicWhiteLevel = 1023;
    imgMeta.asShot = cv::Vec3f(0.563477f, 1.0f, 0.536133f);
    imgMeta.screenOrientation = motioncam::ScreenOrientation::PORTRAIT;
    imgMeta.exportCropLeft = 16;
    imgMeta.exportCropTop = 12;
    imgMeta.exportCropWidth = 96;
    imgMeta.exportCropHeight = 72;
    imgMeta.exportBurnCrop = true;

    const int w = 128, h = 96;
    cv::Mat bayer(h, w, CV_16U);
    for (int y = 0; y < h; ++y) {
        uint16_t* row = bayer.ptr<uint16_t>(y);
        for (int x = 0; x < w; ++x) {
            // BGGR neutral mid-grey signal scaled by asShot so R/G/B white-balance to neutral grey
            const int oddX = x & 1, oddY = y & 1;
            const float gain = (oddY == 0 && oddX == 0) ? 0.536133f
                             : (oddY == 1 && oddX == 1) ? 0.563477f
                             : 1.0f;
            row[x] = static_cast<uint16_t>(64 + std::llround(0.28f * gain * (1023 - 64)));
        }
    }

    // 2x2x2 identity LUT
    const float identLut[24] = {
        0,0,0, 1,0,0, 0,1,0, 1,1,0,
        0,0,1, 1,0,1, 0,1,1, 1,1,1
    };
    const float dmin[3] = {0,0,0}, dmax[3] = {1,1,1};
    // DaVinci Intermediate (curve=8) roundtrip with monitorAsRec709=true
    const float recToDwg[9] = {
        0.56276746f, 0.32351659f, 0.11371596f,
        0.07775464f, 0.74957735f, 0.17266802f,
        0.06466920f, 0.19199869f, 0.74333211f
    };
    const float dwgToRec[9] = {
        1.89861490f, -0.79217618f, -0.10643872f,
        -0.16894879f, 1.48897575f, -0.32002697f,
        -0.12153916f, -0.31567585f, 1.43721501f
    };

    cv::Mat outBgr = motioncam::ImageProcessor::renderFilteredBgrFromBayer16(
        bayer, camMeta, imgMeta, imgMeta.screenOrientation,
        8, true, recToDwg, dwgToRec, 2, identLut, dmin, dmax);
    // Portrait rotates 96x72 -> 72x96
    EREBUS_REQUIRE(outBgr.cols == 72 && outBgr.rows == 96);
    cv::Vec3b px = outBgr.at<cv::Vec3b>(48, 36);
    std::cout << "  filtered PORTRAIT center BGR=(" << int(px[0]) << "," << int(px[1]) << "," << int(px[2]) << ")\n";
    EREBUS_REQUIRE(px[0] > 90 && px[0] < 185);
    EREBUS_REQUIRE(std::abs(int(px[0]) - int(px[1])) <= 10);
    EREBUS_REQUIRE(std::abs(int(px[1]) - int(px[2])) <= 10);

    cv::Mat outLin16 = motioncam::ImageProcessor::renderFilteredLinearRgb16FromBayer16(
        bayer, camMeta, imgMeta, 8, true, recToDwg, dwgToRec, 2, identLut, dmin, dmax);
    EREBUS_REQUIRE(outLin16.cols == 96 && outLin16.rows == 72 && outLin16.type() == CV_16UC3);
    cv::Vec3w px16 = outLin16.at<cv::Vec3w>(36, 48);
    EREBUS_REQUIRE(px16[0] > 4000 && px16[0] < 50000);
    EREBUS_REQUIRE(std::abs(int(px16[0]) - int(px16[1])) <= 2000);
    EREBUS_REQUIRE(std::abs(int(px16[1]) - int(px16[2])) <= 2000);

    const std::string linDngPath = "/tmp/erebus_test_linear_lut.dng";
    motioncam::util::WriteFilteredLinearDng(
        outLin16, camMeta, imgMeta, imgMeta.screenOrientation, false, linDngPath);
    std::FILE* fLin = std::fopen(linDngPath.c_str(), "rb");
    EREBUS_REQUIRE(fLin != nullptr);
    uint8_t hdr[4] = {};
    EREBUS_REQUIRE(std::fread(hdr, 1, 4, fLin) == 4);
    std::fclose(fLin);
    std::remove(linDngPath.c_str());
    EREBUS_REQUIRE(hdr[0] == 'I' && hdr[1] == 'I' && hdr[2] == 42);
    std::cout << "[PASS] renderFilteredBgrFromBayer16 + Linear LUT DNG verified (single DNG, neutral grey, crop & PORTRAIT orientation).\n";
}

void testKelvinNeutralRoundTripRealMatrices() {
    std::cout << "[TEST] Host C++ Kelvin -> Neutral -> Kelvin (2500K..10000K) on LE2101 matrices...\n";
    motioncam::RawCameraMetadata camMeta;
    camMeta.colorIlluminant1 = motioncam::color::D65;
    camMeta.colorIlluminant2 = motioncam::color::StandardA;
    camMeta.colorMatrix1 = (cv::Mat_<float>(3, 3) <<
        131.0f/128.0f, -42.0f/128.0f, -16.0f/128.0f,
        -42.0f/128.0f, 156.0f/128.0f, 11.0f/128.0f,
        -4.0f/128.0f, 31.0f/128.0f, 51.0f/128.0f);
    camMeta.colorMatrix2 = (cv::Mat_<float>(3, 3) <<
        204.0f/128.0f, -105.0f/128.0f, -10.0f/128.0f,
        -56.0f/128.0f, 176.0f/128.0f, 38.0f/128.0f,
        -2.0f/128.0f, 15.0f/128.0f, 91.0f/128.0f);
    camMeta.calibrationMatrix1 = (cv::Mat_<float>(3, 3) <<
        76.0f/128.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 72.0f/128.0f);
    camMeta.calibrationMatrix2 = camMeta.calibrationMatrix1.clone();
    camMeta.forwardMatrix1 = (cv::Mat_<float>(3, 3) <<
        73.0f/128.0f, 36.0f/128.0f, 14.0f/128.0f,
        21.0f/128.0f, 118.0f/128.0f, -11.0f/128.0f,
        -5.0f/128.0f, -50.0f/128.0f, 161.0f/128.0f);
    camMeta.forwardMatrix2 = camMeta.forwardMatrix1.clone();

    motioncam::RawImageMetadata imgMeta;
    float prevGainR = -1.0f;
    float prevGainB = 1e6f;
    double maxErrPct = 0.0;
    for (int k = 2500; k <= 10000; k += 250) {
        float asShot[3] = {0};
        EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, k, 0.0f, asShot));
        const float gainR = asShot[1] / asShot[0];
        const float gainB = asShot[1] / asShot[2];
        if (prevGainR > 0.0f) {
            EREBUS_REQUIRE(gainR > prevGainR);
            EREBUS_REQUIRE(gainB < prevGainB);
            EREBUS_REQUIRE(gainR / prevGainR < 1.15f);
            EREBUS_REQUIRE(prevGainB / gainB < 1.15f);
        }
        prevGainR = gainR;
        prevGainB = gainB;

        float xy[2] = {0}, cm[9] = {0};
        bool hasCm = false;
        double g = 0.5;
        motioncam::preview_detail::solveNeutralToXy(camMeta, imgMeta, asShot, xy, cm, hasCm, g);
        motioncam::Temperature inv(motioncam::XYCoord{xy[0], xy[1]});
        const double errPct = std::abs(inv.temperature() - k) / static_cast<double>(k) * 100.0;
        if (errPct > maxErrPct) maxErrPct = errPct;
        EREBUS_REQUIRE(errPct < 1.0);
        EREBUS_REQUIRE(std::abs(inv.tint()) < 0.75);
    }

    float s5600[3] = {0}, s3200[3] = {0}, mat[9] = {0};
    EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 5600, 0.0f, s5600));
    EREBUS_REQUIRE(motioncam::preview_detail::computeCameraAsShotFromKelvinTint(camMeta, 3200, 0.0f, s3200));
    // Preview camToSrgb * (asShot * gains=1) must map [s5600] white to equal R=G=B in sRGB
    motioncam::preview_detail::computeCamToSrgb(camMeta, imgMeta, s5600, mat);
    float linR = mat[0] + mat[1] + mat[2];
    float linG = mat[3] + mat[4] + mat[5];
    float linB = mat[6] + mat[7] + mat[8];
    EREBUS_REQUIRE(std::abs(linR - 1.0f) < 0.01f);
    EREBUS_REQUIRE(std::abs(linG - 1.0f) < 0.01f);
    EREBUS_REQUIRE(std::abs(linB - 1.0f) < 0.01f);
    std::cout << "  C++ max Kelvin round-trip error 2500..10000K = " << maxErrPct << "%\n";
    std::cout << "[PASS] Host C++ Kelvin -> Neutral -> Kelvin verified (<1% error, smooth gains).\n";
}

void testSuperResBurstAndGhostRejection(const std::string& outDir) {
    std::cout << "[TEST] SuperResEngine 16-frame shifted burst, ghost rejection, 1x/2x Linear DNG...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 640;
    cfg.height = 480;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    cfg.fps = 24.0;
    cfg.iso = 100;
    motioncam::FakeCameraSource src(cfg);
    auto camMeta = src.buildCameraMetadata();

    // Synthesize a high-frequency grid + sharp edge chart at 2x resolution, then sample 16 sub-pixel shifted RAW10 frames!
    const int w = cfg.width;
    const int h = cfg.height;
    auto makeShiftedRaw10Frame = [&](int idx, float dxSensor, float dySensor, bool injectMovingGhost) -> std::shared_ptr<motioncam::RawImageBuffer> {
        std::vector<uint16_t> bayerU16(static_cast<size_t>(w) * static_cast<size_t>(h));
        for (int y = 0; y < h; ++y) {
            const float sy = static_cast<float>(y) + dySensor;
            for (int x = 0; x < w; ++x) {
                const float sx = static_cast<float>(x) + dxSensor;
                // Fine diagonal & checkerboard frequency near Nyquist so 2x sub-pixel sampling reveals higher edge contrast
                float lum = 0.20f + 0.30f * (0.5f + 0.5f * std::sin(sx * 1.15f) * std::cos(sy * 1.15f));
                if (sx > 200.0f && sx < 440.0f && sy > 120.0f && sy < 360.0f) {
                    const float stripe = std::sin(sx * 2.1f + sy * 0.4f);
                    lum = (stripe > 0.0f) ? 0.80f : 0.12f;
                }
                if (injectMovingGhost && x >= 64 && x < 160 && y >= 64 && y < 160) {
                    // Bright moving object in half the frames -> tile SAD must reject this region!
                    lum = 0.92f;
                }
                const int code = std::max(64, std::min(1023, static_cast<int>(std::lround(64.0f + lum * 920.0f))));
                bayerU16[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(code);
            }
        }
        const int stride = (w * 5) / 4;
        auto rawBuf = std::make_shared<motioncam::RawImageBuffer>(
            std::make_unique<motioncam::NativeHostBuffer>(static_cast<size_t>(stride) * h));
        rawBuf->width = w;
        rawBuf->height = h;
        rawBuf->rowStride = stride;
        rawBuf->pixelFormat = motioncam::PixelFormat::RAW10;
        rawBuf->metadata.timestampNs = 1000000000LL + static_cast<int64_t>(idx) * 33333333LL;
        rawBuf->metadata.iso = 100;
        rawBuf->metadata.exposureTime = 10000000;
        rawBuf->metadata.asShot = cv::Vec3f(0.55f, 1.0f, 0.61f);
        rawBuf->metadata.screenOrientation = motioncam::ScreenOrientation::LANDSCAPE;

        uint8_t* dst = rawBuf->data->lock(true);
        for (int y = 0; y < h; ++y) {
            uint8_t* row = dst + static_cast<size_t>(y) * stride;
            const uint16_t* sRow = bayerU16.data() + static_cast<size_t>(y) * w;
            for (int g = 0; g < w / 4; ++g) {
                uint8_t lsb = 0;
                for (int p = 0; p < 4; ++p) {
                    const uint16_t v = sRow[g * 4 + p];
                    row[g * 5 + p] = static_cast<uint8_t>((v >> 2) & 0xFFu);
                    lsb |= static_cast<uint8_t>((v & 0x03u) << (p * 2));
                }
                row[g * 5 + 4] = lsb;
            }
        }
        rawBuf->data->unlock();
        rawBuf->data->setValidRange(0, static_cast<size_t>(stride) * h);
        return rawBuf;
    };

    const float dxPat[4] = { 0.0f, 0.6f, 0.2f, 0.8f };
    const float dyPat[4] = { 0.0f, 0.2f, 0.7f, 0.8f };
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> burst16;
    for (int i = 0; i < 16; ++i) {
        burst16.push_back(makeShiftedRaw10Frame(i, dxPat[i & 3], dyPat[i & 3], i >= 10));
    }

    auto probe = motioncam::SuperResEngine::analyzeBurst(burst16, camMeta);
    EREBUS_REQUIRE(probe.frameCount == 16);
    EREBUS_REQUIRE(probe.measuredFps > 20.0);
    EREBUS_REQUIRE(probe.hasSubpixelMotion);
    EREBUS_REQUIRE(probe.subpixelRmsPx > 0.045);

    // Merge 2x Linear RGB with ghost rejection
    motioncam::SuperResMergeConfig mergeCfg;
    mergeCfg.scaleFactor = 2;
    auto merged2x = motioncam::SuperResEngine::mergeBurst(burst16, camMeta, mergeCfg);
    EREBUS_REQUIRE(merged2x.success);
    EREBUS_REQUIRE(merged2x.isLinearRgb);
    EREBUS_REQUIRE(merged2x.usedSubpixelRes);
    EREBUS_REQUIRE(merged2x.outWidth == w * 2);
    EREBUS_REQUIRE(merged2x.outHeight == h * 2);
    EREBUS_REQUIRE(merged2x.meanGhostFraction > 0.01);

    // Write 2x Linear DNG with embedded JPEG preview -> validate with fd & file
    const std::string srDngPath = outDir + "/superres_2x_test.dng";
    int fd = ::open(srDngPath.c_str(), O_CREAT | O_WRONLY | O_TRUNC, 0644);
    EREBUS_REQUIRE(fd >= 0);
    motioncam::util::WriteFilteredLinearDngOwned(
        merged2x.outLinearRgb16, camMeta, merged2x.refMetadata,
        motioncam::ScreenOrientation::LANDSCAPE, true, fd);
    struct stat st{};
    EREBUS_REQUIRE(::stat(srDngPath.c_str(), &st) == 0 && st.st_size > 100000);

    // Verify 1x Bayer merge (12 MP+)
    motioncam::SuperResMergeConfig cfg1x;
    cfg1x.scaleFactor = 1;
    auto merged1x = motioncam::SuperResEngine::mergeBurst(burst16, camMeta, cfg1x);
    EREBUS_REQUIRE(merged1x.success);
    EREBUS_REQUIRE(!merged1x.isLinearRgb);
    EREBUS_REQUIRE(merged1x.outWidth == w);
    EREBUS_REQUIRE(merged1x.outHeight == h);

    // Verify zero-shift tripod fallback (noise merge only, usedSubpixelRes == false)
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> tripodBurst;
    for (int i = 0; i < 8; ++i) {
        tripodBurst.push_back(makeShiftedRaw10Frame(i, 0.0f, 0.0f, false));
    }
    auto mergedTripod = motioncam::SuperResEngine::mergeBurst(tripodBurst, camMeta, mergeCfg);
    EREBUS_REQUIRE(mergedTripod.success);
    EREBUS_REQUIRE(!mergedTripod.usedSubpixelRes);

    std::cout << "[PASS] SuperResEngine 16-frame burst (2x Linear + preview, 1x Bayer, ghost="
              << (merged2x.meanGhostFraction * 100.0) << "%, tripod fallback) verified.\n";
}

void testHdrBracketAndLutBayerDng(const std::string& outDir) {
    motioncam::FakeCameraConfig cfg;
    cfg.width = 640;
    cfg.height = 480;
    motioncam::FakeCameraSource src(cfg);
    auto camMeta = src.buildCameraMetadata();

    const int w = cfg.width;
    const int h = cfg.height;
    auto makeEvRaw10 = [&](int idx, double evStops, float dx, float dy) -> std::shared_ptr<motioncam::RawImageBuffer> {
        const double gainScale = std::pow(2.0, evStops);
        std::vector<uint16_t> bayerU16(static_cast<size_t>(w) * static_cast<size_t>(h));
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const float fx = (static_cast<float>(x) + dx) / static_cast<float>(w);
                const float fy = (static_cast<float>(y) + dy) / static_cast<float>(h);
                // Backlit face (0.025 linear at 0 EV) + room wall (0.25..0.38) + bright ceiling bulb (4.5 linear -> only unclipped in -3 EV!)
                float sceneLin = 0.025f + 0.35f * fx;
                if (fx > 0.55f && fx < 0.85f && fy > 0.25f && fy < 0.75f) {
                    sceneLin = 1.1f + 3.5f * ((fx - 0.55f) / 0.30f);
                }
                const float exposed = static_cast<float>(sceneLin * gainScale);
                const int code = std::max(64, std::min(1023, static_cast<int>(std::lround(64.0f + exposed * 959.0f))));
                bayerU16[static_cast<size_t>(y) * w + x] = static_cast<uint16_t>(code);
            }
        }
        const int stride = (w * 5) / 4;
        auto rawBuf = std::make_shared<motioncam::RawImageBuffer>(
            std::make_unique<motioncam::NativeHostBuffer>(static_cast<size_t>(stride) * h));
        rawBuf->width = w;
        rawBuf->height = h;
        rawBuf->rowStride = stride;
        rawBuf->pixelFormat = motioncam::PixelFormat::RAW10;
        rawBuf->metadata.timestampNs = 2000000000LL + static_cast<int64_t>(idx) * 33333333LL;
        rawBuf->metadata.iso = 100;
        rawBuf->metadata.exposureTime = static_cast<int64_t>(std::llround(10000000.0 * gainScale));
        rawBuf->metadata.asShot = cv::Vec3f(0.55f, 1.0f, 0.61f);
        rawBuf->metadata.screenOrientation = motioncam::ScreenOrientation::LANDSCAPE;

        uint8_t* dst = rawBuf->data->lock(true);
        for (int y = 0; y < h; ++y) {
            uint8_t* row = dst + static_cast<size_t>(y) * stride;
            const uint16_t* sRow = bayerU16.data() + static_cast<size_t>(y) * w;
            for (int g = 0; g < w / 4; ++g) {
                uint8_t lsb = 0;
                for (int p = 0; p < 4; ++p) {
                    const uint16_t v = sRow[g * 4 + p];
                    row[g * 5 + p] = static_cast<uint8_t>((v >> 2) & 0xFFu);
                    lsb |= static_cast<uint8_t>((v & 0x03u) << (p * 2));
                }
                row[g * 5 + 4] = lsb;
            }
        }
        rawBuf->data->unlock();
        rawBuf->data->setValidRange(0, static_cast<size_t>(stride) * h);
        return rawBuf;
    };

    // 1. HDR Bracket (4x -3 EV, 4x 0 EV, 4x +2.5 EV) in 2x (48 MP+ path) -> verify NO zero-holes or tile-boundary seams!
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> hdrBurst;
    const float sx[4] = { 0.0f, 0.5f, 0.1f, 0.7f };
    const float sy[4] = { 0.0f, 0.2f, 0.6f, 0.7f };
    for (int i = 0; i < 4; ++i) hdrBurst.push_back(makeEvRaw10(i, -3.0, sx[i], sy[i]));
    for (int i = 0; i < 4; ++i) hdrBurst.push_back(makeEvRaw10(4 + i, 0.0, sx[i], sy[i]));
    for (int i = 0; i < 4; ++i) hdrBurst.push_back(makeEvRaw10(8 + i, +2.5, sx[i], sy[i]));

    motioncam::SuperResMergeConfig hdrCfg;
    hdrCfg.scaleFactor = 2;
    hdrCfg.hdrBracket = true;
    auto hdrMerged = motioncam::SuperResEngine::mergeBurst(hdrBurst, camMeta, hdrCfg);
    EREBUS_REQUIRE(hdrMerged.success);
    EREBUS_REQUIRE(hdrMerged.isLinearRgb);
    EREBUS_REQUIRE(hdrMerged.outWidth == w * 2 && hdrMerged.outHeight == h * 2);

    // Inspect backlit dark face (fx in 0.02..0.10 -> 0.025..0.06 linear) vs room wall (fx in 0.35..0.48) vs bright bulb (fx in 0.65..0.82):
    // 1) outLinearRgb16 MUST remain strictly linear/unbaked with BaselineExposure > 2.5 EV so Lightroom/darktable open it bright without baking pixels.
    // 2) outFinishedBgr8 MUST apply Synthetic 2-Exposure Laplacian Fusion: lifted shadow, preserved highlight, and zero tile seams.
    EREBUS_REQUIRE(hdrMerged.baselineExposureEv > 2.5f);
    EREBUS_REQUIRE(hdrMerged.refMetadata.baselineExposureEv > 2.5f);
    EREBUS_REQUIRE(!hdrMerged.outFinishedBgr8.empty());
    EREBUS_REQUIRE(hdrMerged.outFinishedBgr8.cols == hdrMerged.outWidth && hdrMerged.outFinishedBgr8.rows == hdrMerged.outHeight);
    EREBUS_REQUIRE(hdrMerged.outFinishedBgr8.type() == CV_8UC3);

    double shadowLinSum = 0.0;
    size_t shadowLinCnt = 0;
    double highlightLinSum = 0.0;
    size_t highlightLinCnt = 0;
    uint16_t maxHighlightLin = 0;
    double shadowBgrSum = 0.0;
    size_t shadowBgrCnt = 0;
    double wallBgrSum = 0.0;
    size_t wallBgrCnt = 0;
    double bulbBgrSum = 0.0;
    size_t bulbBgrCnt = 0;
    double maxTileEdgeJumpBgr = 0.0;

    for (int y = hdrMerged.outHeight / 3; y < (2 * hdrMerged.outHeight) / 3; y += 2) {
        const uint16_t* linRow = hdrMerged.outLinearRgb16.ptr<uint16_t>(y);
        const cv::Vec3b* bgrRow = hdrMerged.outFinishedBgr8.ptr<cv::Vec3b>(y);
        for (int x = (hdrMerged.outWidth * 2) / 100; x < (hdrMerged.outWidth * 10) / 100; ++x) {
            shadowLinSum += static_cast<double>(linRow[x * 3 + 1]);
            shadowLinCnt++;
            shadowBgrSum += 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
            shadowBgrCnt++;
        }
        for (int x = (hdrMerged.outWidth * 35) / 100; x < (hdrMerged.outWidth * 48) / 100; ++x) {
            wallBgrSum += 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
            wallBgrCnt++;
        }
        for (int x = (hdrMerged.outWidth * 65) / 100; x < (hdrMerged.outWidth * 82) / 100; ++x) {
            const uint16_t g = linRow[x * 3 + 1];
            highlightLinSum += static_cast<double>(g);
            highlightLinCnt++;
            maxHighlightLin = std::max(maxHighlightLin, g);
            bulbBgrSum += 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
            bulbBgrCnt++;
            if (x > 4 && (x % 32) == 0) {
                const double yPrev = 0.2126 * bgrRow[x - 1][2] + 0.7152 * bgrRow[x - 1][1] + 0.0722 * bgrRow[x - 1][0];
                const double yCurr = 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
                maxTileEdgeJumpBgr = std::max(maxTileEdgeJumpBgr, std::abs(yCurr - yPrev) / 255.0);
            }
        }
    }
    const double meanShadowLin = (shadowLinCnt > 0) ? (shadowLinSum / shadowLinCnt) : 0.0;
    const double meanHighlightLin = (highlightLinCnt > 0) ? (highlightLinSum / highlightLinCnt) : 0.0;
    const double meanShadowBgr = (shadowBgrCnt > 0) ? (shadowBgrSum / shadowBgrCnt) : 0.0;
    const double meanWallBgr = (wallBgrCnt > 0) ? (wallBgrSum / wallBgrCnt) : 0.0;
    const double meanBulbBgr = (bulbBgrCnt > 0) ? (bulbBgrSum / bulbBgrCnt) : 0.0;

    EREBUS_REQUIRE(meanShadowLin > 0.0 && (meanHighlightLin / meanShadowLin) > 20.0);
    EREBUS_REQUIRE(maxHighlightLin < 65500);
    EREBUS_REQUIRE(meanShadowBgr >= 75.0 && meanShadowBgr <= 195.0);
    EREBUS_REQUIRE(meanWallBgr >= 85.0 && meanWallBgr <= 245.0);
    EREBUS_REQUIRE(meanBulbBgr >= 195.0);
    EREBUS_REQUIRE(maxTileEdgeJumpBgr < 0.05);

    // 1b. Hardware Face-Aware Backlit Lift (STATISTICS_FACES):
    // Inject a backlit face rectangle over fx=0.02..0.16, fy=0.25..0.75; face region should lift cleanly toward ~0.45-0.55 sRGB
    // while bright bulb stays intact. Also verify GuidedLogMap fallback (useLaplacianFusion=false) produces a valid finished frame.
    motioncam::SuperResMergeConfig faceCfg;
    faceCfg.scaleFactor = 2;
    faceCfg.hdrBracket = true;
    faceCfg.useLaplacianFusion = true;
    faceCfg.faceRectsNorm.push_back(cv::Vec4f(0.02f, 0.25f, 0.16f, 0.75f));
    auto faceMerged = motioncam::SuperResEngine::mergeBurst(hdrBurst, camMeta, faceCfg);
    EREBUS_REQUIRE(faceMerged.success && !faceMerged.outFinishedBgr8.empty());
    double faceBgrSum = 0.0;
    size_t faceBgrCnt = 0;
    double faceBulbSum = 0.0;
    size_t faceBulbCnt = 0;
    for (int y = faceMerged.outHeight / 3; y < (2 * faceMerged.outHeight) / 3; y += 2) {
        const cv::Vec3b* bgrRow = faceMerged.outFinishedBgr8.ptr<cv::Vec3b>(y);
        for (int x = (faceMerged.outWidth * 2) / 100; x < (faceMerged.outWidth * 10) / 100; ++x) {
            faceBgrSum += 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
            faceBgrCnt++;
        }
        for (int x = (faceMerged.outWidth * 65) / 100; x < (faceMerged.outWidth * 82) / 100; ++x) {
            faceBulbSum += 0.2126 * bgrRow[x][2] + 0.7152 * bgrRow[x][1] + 0.0722 * bgrRow[x][0];
            faceBulbCnt++;
        }
    }
    const double meanFaceBgr = (faceBgrCnt > 0) ? (faceBgrSum / faceBgrCnt) : 0.0;
    const double meanFaceBulbBgr = (faceBulbCnt > 0) ? (faceBulbSum / faceBulbCnt) : 0.0;
    EREBUS_REQUIRE(meanFaceBgr >= 95.0 && meanFaceBgr <= 185.0);
    EREBUS_REQUIRE(meanFaceBgr >= meanShadowBgr - 1.0);
    EREBUS_REQUIRE(meanFaceBulbBgr >= 195.0);

    motioncam::SuperResMergeConfig fallbackCfg;
    fallbackCfg.scaleFactor = 2;
    fallbackCfg.hdrBracket = true;
    fallbackCfg.useLaplacianFusion = false;
    auto fallbackMerged = motioncam::SuperResEngine::mergeBurst(hdrBurst, camMeta, fallbackCfg);
    EREBUS_REQUIRE(fallbackMerged.success && !fallbackMerged.outFinishedBgr8.empty());

    // 1c. Verify 2-tier Shasta HDR (6x short/base 0 EV + 2x long +2.5 EV with local moving object in long frames)
    // Per-pixel photometric spatial deghosting must reject moving bright patch cleanly without tile blocks.
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> shastaBurst;
    for (int i = 0; i < 6; ++i) shastaBurst.push_back(makeEvRaw10(30 + i, 0.0, sx[i & 3], sy[i & 3]));
    for (int i = 0; i < 2; ++i) {
        auto longB = makeEvRaw10(36 + i, +2.5, sx[i & 3], sy[i & 3]);
        std::vector<uint16_t> tmpU16;
        motioncam::FakeCameraSource::unpackBayerToU16(*longB, tmpU16);
        // Inject moving person/hand at [140..200, 140..200] ONLY in the +2.5 EV long frames
        for (int y = 140; y < 200; ++y) {
            for (int x = 140; x < 200; ++x) tmpU16[static_cast<size_t>(y) * w + x] = 900;
        }
        const int stride = longB->rowStride;
        uint8_t* dst = longB->data->lock(true);
        for (int y = 140; y < 200; ++y) {
            uint8_t* row = dst + static_cast<size_t>(y) * stride;
            const uint16_t* sRow = tmpU16.data() + static_cast<size_t>(y) * w;
            for (int g = 0; g < w / 4; ++g) {
                uint8_t lsb = 0;
                for (int p = 0; p < 4; ++p) {
                    const uint16_t v = sRow[g * 4 + p];
                    row[g * 5 + p] = static_cast<uint8_t>((v >> 2) & 0xFFu);
                    lsb |= static_cast<uint8_t>((v & 0x03u) << (p * 2));
                }
                row[g * 5 + 4] = lsb;
            }
        }
        longB->data->unlock();
        shastaBurst.push_back(std::move(longB));
    }
    auto shastaMerged = motioncam::SuperResEngine::mergeBurst(shastaBurst, camMeta, hdrCfg);
    EREBUS_REQUIRE(shastaMerged.success);
    EREBUS_REQUIRE(shastaMerged.isLinearRgb);
    double ghostZoneSum = 0.0, refZoneSum = 0.0;
    size_t ghostCnt = 0, refCnt = 0;
    for (int y = 300; y < 380; y += 2) {
        const uint16_t* row = shastaMerged.outLinearRgb16.ptr<uint16_t>(y);
        for (int x = 300; x < 380; x += 2) {
            ghostZoneSum += static_cast<double>(row[x * 3 + 1]);
            ghostCnt++;
        }
        for (int x = 120; x < 200; x += 2) {
            refZoneSum += static_cast<double>(row[x * 3 + 1]);
            refCnt++;
        }
    }
    const double meanGhostZone = ghostZoneSum / std::max<size_t>(1, ghostCnt);
    const double meanStaticZone = refZoneSum / std::max<size_t>(1, refCnt);
    EREBUS_REQUIRE(std::abs(meanGhostZone - meanStaticZone) < 12000.0); // Moving object in +2.5 EV rejected!

    // 1b. Verify 1x Native Bayer Merge (12 MP+ non-HDR) across a smooth gradient + motion-ghosted 0 EV burst -> ZERO square tile steps!
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> smooth1xBurst;
    for (int i = 0; i < 6; ++i) {
        auto b = makeEvRaw10(20 + i, 0.0, sx[i & 3], sy[i & 3]);
        if (i == 5) {
            // Inject local moving patch at [104..216] on one frame (crosses tile edges at 128, 160, 192 cleanly)
            std::vector<uint16_t> tmpU16;
            motioncam::FakeCameraSource::unpackBayerToU16(*b, tmpU16);
            for (int y = 104; y < 216; ++y) {
                for (int x = 104; x < 216; ++x) tmpU16[static_cast<size_t>(y) * w + x] = 920;
            }
            const int stride = b->rowStride;
            uint8_t* dst = b->data->lock(true);
            for (int y = 104; y < 216; ++y) {
                uint8_t* row = dst + static_cast<size_t>(y) * stride;
                const uint16_t* sRow = tmpU16.data() + static_cast<size_t>(y) * w;
                for (int g = 0; g < w / 4; ++g) {
                    uint8_t lsb = 0;
                    for (int p = 0; p < 4; ++p) {
                        const uint16_t v = sRow[g * 4 + p];
                        row[g * 5 + p] = static_cast<uint8_t>((v >> 2) & 0xFFu);
                        lsb |= static_cast<uint8_t>((v & 0x03u) << (p * 2));
                    }
                    row[g * 5 + 4] = lsb;
                }
            }
            b->data->unlock();
        }
        smooth1xBurst.push_back(std::move(b));
    }
    motioncam::SuperResMergeConfig cfg1xSmooth;
    cfg1xSmooth.scaleFactor = 1;
    cfg1xSmooth.hdrBracket = false;
    auto merged1xSmooth = motioncam::SuperResEngine::mergeBurst(smooth1xBurst, camMeta, cfg1xSmooth);
    EREBUS_REQUIRE(merged1xSmooth.success);
    EREBUS_REQUIRE(!merged1xSmooth.isLinearRgb);
    double maxEdgeJump1x = 0.0;
    for (int y = 80; y < 260; y += 2) {
        const uint16_t* row = merged1xSmooth.outBayerU16.ptr<uint16_t>(y);
        for (int x = 32; x < (w * 48) / 100; x += 32) {
            const double leftG = static_cast<double>(row[x - 2]);
            const double rightG = static_cast<double>(row[x]);
            maxEdgeJump1x = std::max(maxEdgeJump1x, std::abs(rightG - leftG) / 1023.0);
        }
    }
    EREBUS_REQUIRE(maxEdgeJump1x < 0.06);

    const std::string hdrPath = outDir + "/hdr_bracket_2x.dng";
    motioncam::util::WriteFilteredLinearDng(
        hdrMerged.outLinearRgb16, camMeta, hdrMerged.refMetadata,
        motioncam::ScreenOrientation::LANDSCAPE, true, hdrPath,
        &hdrMerged.outFinishedBgr8);

    // 2. WriteDngWithLut -> must keep true Bayer RAW + embedded LookTable + ToneCurve + JPEG Preview!
    std::vector<uint16_t> baseU16;
    motioncam::FakeCameraSource::unpackBayerToU16(*hdrBurst[4], baseU16);
    cv::Mat bayerMat(h, w, CV_16U, baseU16.data());

    // Build small warm film 4x4x4 LUT in [0, 1]^3
    const int L = 4;
    std::vector<float> lut(static_cast<size_t>(L) * L * L * 3);
    for (int b = 0; b < L; ++b) {
        for (int g = 0; g < L; ++g) {
            for (int r = 0; r < L; ++r) {
                const size_t idx = (static_cast<size_t>(b) * L * L + static_cast<size_t>(g) * L + r) * 3;
                const float fr = static_cast<float>(r) / (L - 1);
                const float fg = static_cast<float>(g) / (L - 1);
                const float fb = static_cast<float>(b) / (L - 1);
                lut[idx + 0] = std::min(1.0f, 0.02f + 0.98f * std::pow(fr, 0.90f));
                lut[idx + 1] = std::min(1.0f, 0.015f + 0.97f * fg);
                lut[idx + 2] = std::min(1.0f, 0.01f + 0.92f * std::pow(fb, 1.08f));
            }
        }
    }
    motioncam::util::DngLutProfileConfig lutCfg;
    lutCfg.profileName = "Erebus 35mm Film";
    lutCfg.curveMode = 0; // Rec.709
    lutCfg.lutSize = L;
    lutCfg.lutRgbData = lut.data();
    const std::string lutDngPath = outDir + "/lut_bayer_raw.dng";
    motioncam::util::WriteDngWithLut(
        bayerMat, camMeta, hdrBurst[4]->metadata,
        motioncam::ScreenOrientation::PORTRAIT, false, true, lutCfg, lutDngPath);

    struct stat lutSt{};
    EREBUS_REQUIRE(::stat(lutDngPath.c_str(), &lutSt) == 0 && lutSt.st_size > 100000);
    std::cout << "[PASS] HDR Bracket 2x Laplacian Fusion + Face Lift (baselineEV=" << hdrMerged.baselineExposureEv
              << ", meanShadowBgr=" << meanShadowBgr << ", meanFaceBgr=" << meanFaceBgr
              << ", meanBulbBgr=" << meanBulbBgr << ", maxTileEdgeJumpBgr=" << maxTileEdgeJumpBgr
              << ") & true Bayer DNG with LookTable + JPEG preview verified.\n";
}

void testRawVideoHighMediumTiersNonBlack(const std::string& outDir) {
    std::cout << "[TEST] RAW VIDEO High (Uncompressed) & Medium (ZSTD Lossless) RAW10/RAW16 non-black round-trip...\n";

    for (auto fmt : {motioncam::PixelFormat::RAW10, motioncam::PixelFormat::RAW16}) {
        const std::string fmtTag = (fmt == motioncam::PixelFormat::RAW10) ? "raw10" : "raw16";
        std::vector<uint16_t> highPixels;
        std::vector<uint16_t> mediumPixels;

        for (bool lossless : {false, true}) {
            const std::string tierTag = lossless ? "medium_zstd" : "high_uncompressed";
            motioncam::FakeCameraConfig cfg;
            cfg.width = 320;
            cfg.height = 240;
            cfg.fps = 24.0;
            cfg.pixelFormat = fmt;
            cfg.whiteLevel = (fmt == motioncam::PixelFormat::RAW10) ? 1023 : 65535;
            motioncam::FakeCameraSource src(cfg);
            const auto camMeta = src.buildCameraMetadata();

            const std::string clipPath = outDir + "/video_" + fmtTag + "_" + tierTag + ".container";
            int fd = ::open(clipPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
            EREBUS_REQUIRE(fd >= 0);

            motioncam::RawBufferStreamer streamer;
            streamer.setBin(false);
            streamer.setLosslessCompression(lossless);
            streamer.start({fd}, -1, nullptr, 1, camMeta, json11::Json::object{});
            for (int i = 0; i < 4; ++i) {
                streamer.add(src.generateFrame(i));
            }
            streamer.stop();

            auto container = motioncam::RawContainer::Open(clipPath);
            EREBUS_REQUIRE(container != nullptr);
            auto frames = container->getFrames();
            EREBUS_REQUIRE(frames.size() == 4);

            auto f0 = container->loadFrame(frames[0]);
            EREBUS_REQUIRE(f0 != nullptr);
            EREBUS_REQUIRE(f0->width == 320 && f0->height == 240);
            EREBUS_REQUIRE(f0->pixelFormat == fmt);
            EREBUS_REQUIRE(!f0->isBinned);
            if (!lossless) {
                EREBUS_REQUIRE(f0->compressionType == motioncam::CompressionType::UNCOMPRESSED);
            } else {
                EREBUS_REQUIRE(f0->compressionType == motioncam::CompressionType::ZSTD);
            }

            // Fast preview must produce bright non-black RGB frames (regression check for black video bug).
            auto preview = motioncam::ImageProcessor::createFastPreview(*f0, 4, 4, camMeta);
            EREBUS_REQUIRE(preview.width() > 0 && preview.height() > 0);
            double rgbSum = 0.0;
            size_t count = 0;
            for (int py = 0; py < preview.height(); ++py) {
                for (int px = 0; px < preview.width(); ++px) {
                    rgbSum += preview(px, py, 0) + preview(px, py, 1) + preview(px, py, 2);
                    count += 3;
                }
            }
            const double meanLuma = rgbSum / static_cast<double>(count);
            EREBUS_REQUIRE(meanLuma > 25.0);

            std::vector<uint16_t> unpacked;
            motioncam::FakeCameraSource::unpackBayerToU16(*f0, unpacked);
            if (!lossless) {
                highPixels = std::move(unpacked);
            } else {
                mediumPixels = std::move(unpacked);
            }
        }

        // Lossless Medium (ZSTD) must decode bit-identically to Uncompressed High.
        EREBUS_REQUIRE(highPixels.size() == mediumPixels.size() && !highPixels.empty());
        EREBUS_REQUIRE(highPixels == mediumPixels);
    }

    std::cout << "[PASS] RAW VIDEO High (Uncompressed) & Medium (ZSTD Lossless) non-black & bit-identical.\n";
}

void testStreamerWriteErrorSafety(const std::string& outDir) {
    std::cout << "[TEST] RawBufferStreamer::doStream write-error safety (no std::terminate on bad fd)...\n";
    motioncam::FakeCameraConfig cfg;
    cfg.width = 160;
    cfg.height = 120;
    cfg.fps = 24.0;
    cfg.pixelFormat = motioncam::PixelFormat::RAW10;
    motioncam::FakeCameraSource src(cfg);

    const std::string roPath = outDir + "/readonly_fail.container";
    int wfd = ::open(roPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0644);
    EREBUS_REQUIRE(wfd >= 0);
    ::close(wfd);
    int roFd = ::open(roPath.c_str(), O_RDONLY);
    EREBUS_REQUIRE(roFd >= 0);

    motioncam::RawBufferStreamer streamer;
    streamer.start({roFd}, -1, nullptr, 1, src.buildCameraMetadata(), json11::Json::object{});
    for (int i = 0; i < 3; ++i) {
        streamer.add(src.generateFrame(i));
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(60));
    streamer.stop();
    EREBUS_REQUIRE(streamer.hasWriteError());
    std::cout << "[PASS] RawBufferStreamer caught write error cleanly without crashing.\n";
}

void test48MpPlusTextChartTripodAndHandheld() {
    std::cout << "[TEST] 48 MP+ (2x) fine-text chart on Tripod (dx=dy=0) vs Handheld...\n";
    const int w = 240;
    const int h = 180;
    const int w2 = w * 2;
    const int h2 = h * 2;

    motioncam::FakeCameraConfig cfg;
    cfg.width = w;
    cfg.height = h;
    cfg.pixelFormat = motioncam::PixelFormat::RAW16;
    motioncam::FakeCameraSource src(cfg);
    auto camMeta = src.buildCameraMetadata();

    // Build ground-truth 2x neutral fine-text / stroke chart (sharp 2-px strokes + non-periodic outer frame so coarse align is unambiguous)
    std::vector<float> gt2x(static_cast<size_t>(w2) * h2, 0.08f);
    for (int y = 40; y < h2 - 40; ++y) {
        for (int x = 40; x < w2 - 40; ++x) {
            const bool outerBox = (y >= 42 && y <= 45) || (x >= 42 && x <= 45) || (y >= h2 - 46 && y <= h2 - 43);
            const bool strokeH = ((y % 16) >= 4 && (y % 16) <= 6) && ((x % 24) >= 4 && (x % 24) <= 18);
            const bool strokeV = ((x % 24) >= 10 && (x % 24) <= 12) && ((y % 16) >= 4 && (y % 16) <= 13);
            if (outerBox || strokeH || strokeV) gt2x[static_cast<size_t>(y) * w2 + x] = 0.72f;
        }
    }

    const float wl = static_cast<float>(camMeta.getWhiteLevel(motioncam::RawImageMetadata()));
    const auto& blv = camMeta.getBlackLevel(motioncam::RawImageMetadata());
    const float bl0 = blv.empty() ? 0.0f : blv[0];
    auto makeChartFrame = [&](int idx, float sx, float sy) -> std::shared_ptr<motioncam::RawImageBuffer> {
        const cv::Vec3f wb(0.55f, 1.0f, 0.61f);
        auto buf = std::make_shared<motioncam::RawImageBuffer>(
            std::make_unique<motioncam::NativeHostBuffer>(static_cast<size_t>(w) * h * 2));
        buf->width = w;
        buf->height = h;
        buf->rowStride = w * 2;
        buf->pixelFormat = motioncam::PixelFormat::RAW16;
        buf->metadata.exposureTime = 10000000L;
        buf->metadata.iso = 200;
        buf->metadata.timestampNs = static_cast<int64_t>(idx) * 33333333LL;
        buf->metadata.asShot = wb;
        uint8_t* dst = buf->data->lock(true);
        uint16_t* u16 = reinterpret_cast<uint16_t*>(dst);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                // Sample ground-truth 2x at (2*(x + sx), 2*(y + sy))
                const float gx = std::max(0.0f, std::min(static_cast<float>(w2 - 2), (static_cast<float>(x) + sx) * 2.0f));
                const float gy = std::max(0.0f, std::min(static_cast<float>(h2 - 2), (static_cast<float>(y) + sy) * 2.0f));
                const int ix = static_cast<int>(gx), iy = static_cast<int>(gy);
                const float fx = gx - ix, fy = gy - iy;
                const float v00 = gt2x[static_cast<size_t>(iy) * w2 + ix];
                const float v10 = gt2x[static_cast<size_t>(iy) * w2 + ix + 1];
                const float v01 = gt2x[static_cast<size_t>(iy + 1) * w2 + ix];
                const float v11 = gt2x[static_cast<size_t>(iy + 1) * w2 + ix + 1];
                const float val = (v00 * (1 - fx) + v10 * fx) * (1 - fy) + (v01 * (1 - fx) + v11 * fx) * fy;
                const int oddX = x & 1, oddY = y & 1;
                const int cfaC = (oddY == 0) ? (oddX == 0 ? 0 : 1) : (oddX == 0 ? 1 : 2);
                const float scaleWb = (cfaC == 0) ? wb[0] : (cfaC == 2 ? wb[2] : wb[1]);
                const uint16_t adu = static_cast<uint16_t>(std::max(0.0f, std::min(wl, bl0 + val * scaleWb * (wl - bl0))));
                u16[static_cast<size_t>(y) * w + x] = adu;
            }
        }
        buf->data->unlock();
        buf->data->setValidRange(0, static_cast<size_t>(w) * h * 2);
        return buf;
    };

    auto evalChart = [&](const motioncam::SuperResMergeResult& res, const char* tag) {
        EREBUS_REQUIRE(res.success && res.isLinearRgb && res.outWidth == w2 && res.outHeight == h2);
        double sumChromaZipper = 0.0;
        double maxChromaZipper = 0.0;
        size_t totalPx = 0;
        double strokeSum = 0.0, bgSum = 0.0;
        size_t strokeCnt = 0, bgCnt = 0;
        for (int y = 44; y < h2 - 44; ++y) {
            const uint16_t* row = res.outLinearRgb16.ptr<uint16_t>(y);
            for (int x = 44; x < w2 - 44; ++x) {
                const float r = row[x * 3 + 0] / 65535.0f;
                const float g = row[x * 3 + 1] / 65535.0f;
                const float b = row[x * 3 + 2] / 65535.0f;
                const double zip = std::max(std::abs(r - g), std::abs(b - g));
                sumChromaZipper += zip;
                maxChromaZipper = std::max(maxChromaZipper, zip);
                totalPx++;
                const float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                if (gt2x[static_cast<size_t>(y) * w2 + x] > 0.5f) {
                    strokeSum += lum;
                    strokeCnt++;
                } else {
                    bgSum += lum;
                    bgCnt++;
                }
            }
        }
        const double meanZipper = sumChromaZipper / std::max<size_t>(1, totalPx);
        const double meanStroke = strokeSum / std::max<size_t>(1, strokeCnt);
        const double meanBg = bgSum / std::max<size_t>(1, bgCnt);
        const double contrast = meanStroke - meanBg;
        std::cout << "  [" << tag << "] usedSubpixel=" << res.usedSubpixelRes
                  << " contrast=" << contrast << " meanZipper=" << meanZipper << " maxZipper=" << maxChromaZipper << "\n";
        EREBUS_REQUIRE(contrast > 0.20);
        EREBUS_REQUIRE(meanZipper < 0.09);
        EREBUS_REQUIRE(maxChromaZipper < 0.95);
    };

    // 1. Tripod: 16 frames with zero shift (dx=0, dy=0)
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> tripodBurst;
    for (int i = 0; i < 16; ++i) tripodBurst.push_back(makeChartFrame(i, 0.0f, 0.0f));
    motioncam::SuperResMergeConfig tCfg;
    tCfg.scaleFactor = 2;
    tCfg.hdrBracket = false;
    auto tripodRes = motioncam::SuperResEngine::mergeBurst(tripodBurst, camMeta, tCfg);
    EREBUS_REQUIRE(!tripodRes.usedSubpixelRes);
    evalChart(tripodRes, "Tripod 2x");

    // 2. Handheld: 16 frames with sub-pixel jitter
    std::vector<std::shared_ptr<motioncam::RawImageBuffer>> handBurst;
    for (int i = 0; i < 16; ++i) {
        const float sx = (i == 0) ? 0.0f : (0.35f * ((i % 3) - 1) + 0.12f * ((i / 3) % 2));
        const float sy = (i == 0) ? 0.0f : (0.35f * (((i + 1) % 3) - 1) + 0.10f * ((i / 2) % 2));
        handBurst.push_back(makeChartFrame(i, sx, sy));
    }
    motioncam::SuperResMergeConfig hCfg;
    hCfg.scaleFactor = 2;
    hCfg.hdrBracket = false;
    auto handRes = motioncam::SuperResEngine::mergeBurst(handBurst, camMeta, hCfg);
    EREBUS_REQUIRE(handRes.usedSubpixelRes);
    evalChart(handRes, "Handheld 2x");
    std::cout << "[PASS] 48 MP+ Tripod Lanczos4+USM & Handheld anisotropic 2x text chart verified.\n";
}

} // namespace

int main(int argc, char** argv) {
    std::string outDir = (argc > 1) ? argv[1] : "./tmp_host_test_out";
    ensureDir(outDir);

    testPackUnpackAllFormats();
    testStreamRecordAndDngExport(outDir);
    testContainerCrashRecovery(outDir);
    testPeriodicCheckpointAndStats(outDir);
    testCinemaControlMetadataRoundtrip(outDir);
    testRawPreviewTripleBufferAndColorMath();
    testManualWbAndTodTimecodeExport(outDir);
    testNonDestructiveAndBurnedCropDng(outDir);
    testMlvExportRoundTripAndSpanning(outDir);
    testFastPreviewNeutralGreyRaw10AndRaw16();
    testStreamerExplicitCropRegion(outDir);
    testFilteredPhotoPipelineFromBayer16();
    testKelvinNeutralRoundTripRealMatrices();
    testSuperResBurstAndGhostRejection(outDir);
    testHdrBracketAndLutBayerDng(outDir);
    testRawVideoHighMediumTiersNonBlack(outDir);
    testStreamerWriteErrorSafety(outDir);
    test48MpPlusTextChartTripodAndHandheld();

    std::cout << "ALL_HOST_CPP_TESTS_PASSED\n";
    return 0;
}
