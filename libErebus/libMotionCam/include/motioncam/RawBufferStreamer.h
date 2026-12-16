#ifndef RawBufferStreamer_hpp
#define RawBufferStreamer_hpp

#include "motioncam/RawImageMetadata.h"

#include <json11/json11.hpp>
#include <string>
#include <memory>
#include <vector>
#include <thread>

#include <queue/blockingconcurrentqueue.h>

namespace motioncam {
    struct RawCameraMetadata;
    struct RawImageBuffer;
    class AudioInterface;

    class RawBufferStreamer {
    public:
        RawBufferStreamer();
        ~RawBufferStreamer();
        
        void start(const std::vector<int>& fds,
                   const int& audioFd,
                   const std::shared_ptr<AudioInterface>& audioInterface,
                   const int numThreads,
                   const RawCameraMetadata& cameraMetadata,
                   const json11::Json& extraData = json11::Json());
        
        void add(const std::shared_ptr<RawImageBuffer>& frame);
        void stop();
        
        void setCropAmount(int width, int height);
        void setCropRegion(int left, int top, int width, int height);
        void setBin(bool bin);
        void setLosslessCompression(bool lossless);
        bool isRunning() const;
        float estimateFps() const;
        size_t writenOutputBytes() const;
        int droppedFrames() const;
        int writtenFrames() const;
        bool hasWriteError() const;

        void cropAndBin(RawImageBuffer& buffer) const;
        void crop(RawImageBuffer& buffer) const;

    private:
        void doProcess();
        void doStream(const int fd, const RawCameraMetadata& cameraMetadata, const int numContainers, const json11::Json& extraData);
        
        void processBuffer(const std::shared_ptr<RawImageBuffer>& buffer) const;
        
    private:
        std::shared_ptr<AudioInterface> mAudioInterface;
        int mAudioFd;
        
        std::vector<std::unique_ptr<std::thread>> mIoThreads;
        std::vector<std::unique_ptr<std::thread>> mProcessThreads;

        int mCropHeight;
        int mCropWidth;
        int mCropRectLeft;
        int mCropRectTop;
        int mCropRectWidth;
        int mCropRectHeight;
        bool mBin;
        bool mLosslessCompression;
        
        std::atomic<bool> mRunning;
        std::atomic<bool> mProcessingRunning;
        std::atomic<int> mWrittenFrames;
        std::atomic<int> mAcceptedFrames;
        std::atomic<size_t> mWrittenBytes;
        std::atomic<int> mDroppedFrames;
        std::atomic<bool> mWriteError;
        std::chrono::steady_clock::time_point mStartTime;
        
        moodycamel::BlockingConcurrentQueue<std::shared_ptr<RawImageBuffer>> mUnprocessedBuffers;
        moodycamel::BlockingConcurrentQueue<std::shared_ptr<RawImageBuffer>> mReadyBuffers;
    };
}

#endif
