#include "motioncam/RawBufferStreamer.h"
#include "motioncam/RawContainer.h"
#include "motioncam/RawBufferManager.h"
#include "motioncam/Logger.h"
#include "motioncam/Util.h"
#include "motioncam/Measure.h"
#include "motioncam/AudioInterface.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawEncoder.h"

#include <tinywav.h>
#include <memory>

#if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
    #include <unistd.h>
#endif

namespace motioncam {
    const int SoundSampleRateHz       = 48000;
    const int SoundChannelCount       = 2;

    RawBufferStreamer::RawBufferStreamer() :
        mRunning(false),
        mProcessingRunning(false),
        mAudioFd(-1),
        mCropHeight(0),
        mCropWidth(0),
        mCropRectLeft(0),
        mCropRectTop(0),
        mCropRectWidth(0),
        mCropRectHeight(0),
        mBin(false),
        mWrittenFrames(0),
        mAcceptedFrames(0),
        mWrittenBytes(0),
        mDroppedFrames(0)
    {
    }

    RawBufferStreamer::~RawBufferStreamer() {
        stop();
    }

    void RawBufferStreamer::start(const std::vector<int>& fds,
                                  const int& audioFd,
                                  const std::shared_ptr<AudioInterface>& audioInterface,
                                  const int numThreads,
                                  const RawCameraMetadata& cameraMetadata,
                                  const json11::Json& extraData) {
        stop();
        
        if(fds.empty()) {
            logger::log("No file descriptors found");
            return;
        }
        
        mRunning = true;
        mProcessingRunning = true;
        mWrittenFrames = 0;
        mWrittenBytes = 0;
        mAcceptedFrames = 0;
        mDroppedFrames = 0;
        
        // Start audio interface
        if(audioInterface && audioFd >= 0) {
            mAudioInterface = audioInterface;
            mAudioFd = audioFd;
            
            mAudioInterface->start(SoundSampleRateHz, SoundChannelCount);
        }

        mStartTime = std::chrono::steady_clock::now();
        
        // Create IO threads with maximum priority
        for(int i = 0; i < fds.size(); i++) {
            auto ioThread = std::unique_ptr<std::thread>(new std::thread(&RawBufferStreamer::doStream, this, fds[i], cameraMetadata, (int)fds.size(), extraData));

        #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
            // Update priority
            sched_param priority{};
            priority.sched_priority = 99;

            pthread_setschedparam(ioThread->native_handle(), SCHED_FIFO, &priority);
        #endif

            mIoThreads.push_back(std::move(ioThread));
        }
                
        // Create process threads
        int processThreads = (std::max)(numThreads, 1);

        for(int i = 0; i < processThreads; i++) {
            auto t = std::unique_ptr<std::thread>(new std::thread(&RawBufferStreamer::doProcess, this));
            
            mProcessThreads.push_back(std::move(t));
        }
    }

    static const size_t MAX_QUEUED_STREAM_BUFFERS = 128;

    void RawBufferStreamer::add(const std::shared_ptr<RawImageBuffer>& frame) {
        if (mUnprocessedBuffers.size_approx() >= MAX_QUEUED_STREAM_BUFFERS) {
            ++mDroppedFrames;
            RawBufferManager::get().discardBuffer(frame);
            return;
        }
        mUnprocessedBuffers.enqueue(frame);
        mAcceptedFrames++;
    }

    void RawBufferStreamer::stop() {
        // Stop processing threads first so all queued/in-flight buffers are encoded and
        // pushed into mReadyBuffers before IO threads drain and commit containers.
        mProcessingRunning = false;

        for(auto& thread : mProcessThreads) {
            thread->join();
        }
        mProcessThreads.clear();

        mRunning = false;

        if(mAudioInterface) {
            mAudioInterface->stop();
            
            // Flush to disk
            uint32_t numFrames = 0;
            auto& buffer = mAudioInterface->getAudioData(numFrames);

            FILE* audioFile = fdopen(mAudioFd, "w");
            if(audioFile != nullptr) {
                TinyWav tw = {nullptr};

                if(tinywav_open_write_f(
                    &tw,
                    mAudioInterface->getChannels(),
                    mAudioInterface->getSampleRate(),
                    TW_INT16,
                    TW_INTERLEAVED,
                    audioFile) == 0)
                {
                    tinywav_write_f(&tw, (void*)buffer.data(), (int)(numFrames));
                }
                
                tinywav_close_write(&tw);
            }
            else {
                #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                    close(mAudioFd);
                #endif
            }
        }
        
        mAudioInterface = nullptr;
        mAudioFd = -1;

        for(auto& thread : mIoThreads) {
            thread->join();
        }
        
        mIoThreads.clear();
    }

    void RawBufferStreamer::setCropAmount(int width, int height) {
        // Only allow cropping when not running
        if(!mRunning) {
            mCropHeight = height;
            mCropWidth = width;
        }
    }

    void RawBufferStreamer::setCropRegion(int left, int top, int width, int height) {
        if(!mRunning) {
            mCropRectLeft = left;
            mCropRectTop = top;
            mCropRectWidth = width;
            mCropRectHeight = height;
        }
    }

    void RawBufferStreamer::setBin(bool bin) {
        mBin = bin;
    }

    static void resolveAlignedCropBounds(
        const int bufW,
        const int bufH,
        const int cropWidthPct,
        const int cropHeightPct,
        const int rectLeft,
        const int rectTop,
        const int rectWidth,
        const int rectHeight,
        int& outXStart,
        int& outYStart,
        int& outCroppedW,
        int& outCroppedH,
        bool& outUsedExplicitRegion)
    {
        if (rectWidth >= 16 && rectHeight >= 16 && bufW >= 16 && bufH >= 16) {
            const int x0 = (std::max(0, std::min(bufW - 16, rectLeft))) & ~3;
            const int y0 = (std::max(0, std::min(bufH - 16, rectTop))) & ~1;
            const int cw = (std::max(16, std::min(bufW - x0, rectWidth))) & ~3;
            const int ch = (std::max(16, std::min(bufH - y0, rectHeight))) & ~1;
            outXStart = x0;
            outYStart = y0;
            outCroppedW = cw;
            outCroppedH = ch;
            outUsedExplicitRegion = true;
            return;
        }
        const int horizontalCrop = static_cast<int>(4 * (lround(0.5 * (cropWidthPct / 100.0 * bufW)) / 4));
        const int verticalCrop   = static_cast<int>(2 * (lround(0.5 * (cropHeightPct / 100.0 * bufH)) / 2));
        outXStart = horizontalCrop;
        outYStart = verticalCrop;
        outCroppedW = bufW - horizontalCrop * 2;
        outCroppedH = bufH - verticalCrop * 2;
        outUsedExplicitRegion = false;
    }

    void RawBufferStreamer::cropAndBin(RawImageBuffer& buffer) const {
        //Measure m("cropAndBin");
        int xstart = 0, ystart = 0, croppedWidth = buffer.width, croppedHeight = buffer.height;
        bool explicitRegion = false;
        resolveAlignedCropBounds(
            buffer.width, buffer.height,
            mCropWidth, mCropHeight,
            mCropRectLeft, mCropRectTop, mCropRectWidth, mCropRectHeight,
            xstart, ystart, croppedWidth, croppedHeight, explicitRegion);
        const int xend = xstart + croppedWidth;
        const int yend = ystart + croppedHeight;
        if (explicitRegion) {
            buffer.metadata.exportCropLeft = 0;
            buffer.metadata.exportCropTop = 0;
            buffer.metadata.exportCropWidth = 0;
            buffer.metadata.exportCropHeight = 0;
            buffer.metadata.exportBurnCrop = false;
        }

        auto data = buffer.data->lock(true);
        size_t end;
        bool isCompressed = true;
        CompressionType compressionType = CompressionType::MOTIONCAM;

        if(buffer.pixelFormat == PixelFormat::RAW10) {
            end = encoder::encodeAndBin(data, encoder::ANDROID_RAW10, xstart, xend, ystart, yend, buffer.rowStride);
        }
        else if(buffer.pixelFormat == PixelFormat::RAW12) {
            end = encoder::encodeAndBin(data, encoder::ANDROID_RAW12, xstart, xend, ystart, yend, buffer.rowStride);
        }
        else if(buffer.pixelFormat == PixelFormat::RAW16) {
            // Prebuilt libmotioncam-encoder's RAW16 path corrupts AIMAGE_FORMAT_RAW16 payloads;
            // store a clean 2x2 Bayer-phase-preserving uncompressed bin instead.
            const int binWidth = croppedWidth / 2;
            const int binHeight = croppedHeight / 2;
            for(int outY = 0; outY < binHeight; ++outY) {
                const int y0 = ystart + ((outY & ~1) * 2) + (outY & 1);
                const int y1 = (y0 + 2 < yend) ? (y0 + 2) : y0;
                const auto* row0 = reinterpret_cast<const uint16_t*>(data + static_cast<size_t>(y0) * buffer.rowStride);
                const auto* row1 = reinterpret_cast<const uint16_t*>(data + static_cast<size_t>(y1) * buffer.rowStride);
                auto* dstRow = reinterpret_cast<uint16_t*>(data) + static_cast<size_t>(outY) * binWidth;
                for(int outX = 0; outX < binWidth; ++outX) {
                    const int x0 = xstart + ((outX & ~1) * 2) + (outX & 1);
                    const int x1 = (x0 + 2 < xend) ? (x0 + 2) : x0;
                    const uint32_t sum =
                        static_cast<uint32_t>(row0[x0]) +
                        static_cast<uint32_t>(row0[x1]) +
                        static_cast<uint32_t>(row1[x0]) +
                        static_cast<uint32_t>(row1[x1]) + 2u;
                    dstRow[outX] = static_cast<uint16_t>(sum >> 2);
                }
            }
            end = static_cast<size_t>(binWidth) * static_cast<size_t>(binHeight) * 2u;
            isCompressed = false;
            compressionType = CompressionType::UNCOMPRESSED;
        }
        else {
            // Not supported
            buffer.data->unlock();
            return;
        }

        buffer.data->unlock();

        buffer.width = croppedWidth / 2;
        buffer.height = croppedHeight / 2;
        buffer.isBinned = true;
        buffer.pixelFormat = PixelFormat::RAW16;
        buffer.isCompressed = isCompressed;
        buffer.compressionType = compressionType;
        buffer.rowStride = 2 * buffer.width;
        
        // Update valid range
        buffer.data->setValidRange(0, end);
    }

    void RawBufferStreamer::crop(RawImageBuffer& buffer) const {
        //Measure m("crop");

        int xstart = 0, ystart = 0, croppedWidth = buffer.width, croppedHeight = buffer.height;
        bool explicitRegion = false;
        resolveAlignedCropBounds(
            buffer.width, buffer.height,
            mCropWidth, mCropHeight,
            mCropRectLeft, mCropRectTop, mCropRectWidth, mCropRectHeight,
            xstart, ystart, croppedWidth, croppedHeight, explicitRegion);
        const int xend = xstart + croppedWidth;
        const int yend = ystart + croppedHeight;
        if (explicitRegion) {
            buffer.metadata.exportCropLeft = 0;
            buffer.metadata.exportCropTop = 0;
            buffer.metadata.exportCropWidth = 0;
            buffer.metadata.exportCropHeight = 0;
            buffer.metadata.exportBurnCrop = false;
        }

        auto data = buffer.data->lock(true);
        
        size_t end = 0;
        bool isCompressed = true;
        CompressionType compressionType = CompressionType::MOTIONCAM;
        
        if(buffer.pixelFormat == PixelFormat::RAW10) {
            end = encoder::encode(data, encoder::ANDROID_RAW10, xstart, xend, ystart, yend, buffer.rowStride);
        }
        else if(buffer.pixelFormat == PixelFormat::RAW12) {
            end = encoder::encode(data, encoder::ANDROID_RAW12, xstart, xend, ystart, yend, buffer.rowStride);
        }
        else if(buffer.pixelFormat == PixelFormat::RAW16) {
            // Prebuilt libmotioncam-encoder's RAW16 path corrupts AIMAGE_FORMAT_RAW16 frames;
            // compact cropped RAW16 rows tightly and store UNCOMPRESSED (supported natively by RawContainer).
            for(int y = ystart; y < yend; ++y) {
                const auto* srcRow = reinterpret_cast<const uint16_t*>(data + static_cast<size_t>(y) * buffer.rowStride) + xstart;
                auto* dstRow = reinterpret_cast<uint16_t*>(data) + static_cast<size_t>(y - ystart) * croppedWidth;
                if(dstRow != srcRow) {
                    for(int x = 0; x < croppedWidth; ++x) {
                        dstRow[x] = srcRow[x];
                    }
                }
            }
            end = static_cast<size_t>(croppedWidth) * static_cast<size_t>(croppedHeight) * 2u;
            isCompressed = false;
            compressionType = CompressionType::UNCOMPRESSED;
        }
        else {
            // Not supported
            buffer.data->unlock();
            return;
        }

        buffer.data->unlock();

        // Update buffer
        buffer.pixelFormat = PixelFormat::RAW16;
        buffer.rowStride = croppedWidth*2;
        buffer.width = croppedWidth;
        buffer.height = croppedHeight;
        buffer.isCompressed = isCompressed;
        buffer.isBinned = false;
        buffer.compressionType = compressionType;

        buffer.data->setValidRange(0, end);
    }

    void RawBufferStreamer::processBuffer(const std::shared_ptr<RawImageBuffer>& buffer) const {
        if(mBin)
            cropAndBin(*buffer);
        else {
            crop(*buffer);
        }
    }

    void RawBufferStreamer::doProcess() {
        std::shared_ptr<RawImageBuffer> buffer;
        
        while(mProcessingRunning) {
            if(!mUnprocessedBuffers.wait_dequeue_timed(buffer, std::chrono::milliseconds(20))) {
                continue;
            }
            
            processBuffer(buffer);
            
            // Add to the ready list
            mReadyBuffers.enqueue(buffer);
        }

        // Drain any frames already queued before stop()
        while(mUnprocessedBuffers.try_dequeue(buffer)) {
            processBuffer(buffer);
            mReadyBuffers.enqueue(buffer);
        }
    }

    void RawBufferStreamer::doStream(const int fd, const RawCameraMetadata& cameraMetadata, const int numContainers, const json11::Json& extraData) {
        std::shared_ptr<RawImageBuffer> buffer;
        size_t start, end;

        auto container = RawContainer::Create(fd, cameraMetadata, numContainers, extraData);
        auto lastCheckpoint = std::chrono::steady_clock::now();
        int framesSinceCheckpoint = 0;

        while(mRunning) {
            if(!mReadyBuffers.wait_dequeue_timed(buffer, std::chrono::milliseconds(100))) {
                continue;
            }

            container->add(*buffer, true);

            start = end = 0;
            buffer->data->getValidRange(start, end);

            // Return the buffer after it has been written
            RawBufferManager::get().discardBuffer(buffer);

            mWrittenBytes += (end - start);
            mWrittenFrames++;
            framesSinceCheckpoint++;

            auto now = std::chrono::steady_clock::now();
            if(framesSinceCheckpoint >= 24 ||
               std::chrono::duration_cast<std::chrono::milliseconds>(now - lastCheckpoint).count() >= 1000)
            {
                container->checkpointIndex();
                lastCheckpoint = now;
                framesSinceCheckpoint = 0;
            }
        }

        //
        // Flush buffers
        //

        // Ready buffers
        while(mReadyBuffers.try_dequeue(buffer)) {
            container->add(*buffer, true);
            
            buffer->data->getValidRange(start, end);
            mWrittenBytes += (end - start);
            mWrittenFrames++;

            RawBufferManager::get().discardBuffer(buffer);
        }

        // Unprocessed buffers
        while(mUnprocessedBuffers.try_dequeue(buffer)) {
            processBuffer(buffer);
            
            container->add(*buffer, true);

            buffer->data->getValidRange(start, end);
            mWrittenBytes += (end - start);
            mWrittenFrames++;

            RawBufferManager::get().discardBuffer(buffer);
        }

        container->commit();
    }

    bool RawBufferStreamer::isRunning() const {
        return mRunning;
    }

    float RawBufferStreamer::estimateFps() const {
        auto now = std::chrono::steady_clock::now();
        float durationSecs = std::chrono::duration <float>(now - mStartTime).count();
        
        return mWrittenFrames.load() / (1e-5f + durationSecs);
    }

    size_t RawBufferStreamer::writenOutputBytes() const {
        return mWrittenBytes;
    }

    int RawBufferStreamer::droppedFrames() const {
        return mDroppedFrames;
    }

    int RawBufferStreamer::writtenFrames() const {
        return mWrittenFrames;
    }
}
