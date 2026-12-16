#ifndef RawImageConsumer_hpp
#define RawImageConsumer_hpp

#include <vector>
#include <thread>
#include <mutex>
#include <deque>
#include <array>
#include <future>
#include <map>
#include <string>
#include <chrono>

#include <motioncam/RawImageMetadata.h>
#include <motioncam/RawPreviewTap.h>

#ifdef GPU_CAMERA_PREVIEW
    #include <HalideBuffer.h>
#endif

#include <queue/blockingconcurrentqueue.h>
#include <camera/NdkCameraMetadata.h>
#include <media/NdkImage.h>

namespace motioncam {
    // Forward declarations
    class RawPreviewListener;
    class CameraSessionListener;

    struct CameraDescription;
    struct RawImageMetadata;
    struct RawImageBuffer;
    struct PostProcessSettings;

    struct CinemaControlSnapshot {
        bool manualWb = false;
        int wbKelvin = 5600;
        float wbTint = 0.0f;
        float asShotR = 0.5f;
        float asShotG = 1.0f;
        float asShotB = 0.5f;
        float shutterAngleDeg = 180.0f;
        float focusDistanceDiopters = -1.0f;
        bool aeLocked = false;
        bool afLocked = false;
        int cropLeft = 0;
        int cropTop = 0;
        int cropWidth = 0;
        int cropHeight = 0;
        bool burnCropIntoExport = false;
    };

    class RawImageConsumer {
    public:
        RawImageConsumer(std::shared_ptr<CameraDescription> cameraDescription,
                         std::shared_ptr<CameraSessionListener> listener,
                         const size_t maxMemoryUsageBytes);
        ~RawImageConsumer();

        void start();
        void stop();

        void grow(uint64_t memoryLimitBytes);

        void queueImage(AImage* image);
        void queueMetadata(const ACameraMetadata* metadata, ScreenOrientation screenOrientation, RawType rawType);
        void queueRawMetadata(RawImageMetadata&& metadata);
        void injectFakeBuffer(const std::shared_ptr<RawImageBuffer>& buffer);
        void setCinemaControlSnapshot(const CinemaControlSnapshot& snapshot);
        void setAutoWbRecordingLock(bool locked);
        void getResolvedAsShot(float outAsShot[3]);
        std::shared_ptr<RawImageBuffer> captureNextRawFrame(int timeoutMs = 1500);
        std::vector<std::shared_ptr<RawImageBuffer>> captureBurstRawFrames(int count, int timeoutMs = 4000);
        std::vector<std::shared_ptr<RawImageBuffer>> captureBurstRawFramesWithProgress(
                int count,
                int timeoutMs,
                const std::function<void(int captured, int total)>& onProgress);
        void setZslRingCapacity(int maxFrames);
        void clearZslRing();
        std::vector<std::shared_ptr<RawImageBuffer>> grabZslBurstFrames(int maxFrames, int maxAgeMs = 900);
        std::shared_ptr<RawPreviewTripleBuffer> previewTap() const { return mPreviewTap; }

        void enableRawPreview(std::shared_ptr<RawPreviewListener> listener, const int previewQuality);
        void disableRawPreview();

        void getEstimatedSettings(PostProcessSettings& outSettings);

    private:
        bool copyMetadata(RawImageMetadata& dst, const ACameraMetadata* src);
        void onBufferReady(const std::shared_ptr<RawImageBuffer>& buffer);

        void doSetupBuffers(const size_t bufferSize);
        void doCopyImage();
        void doMatchMetadata();
        void doPreprocess();

#ifdef GPU_CAMERA_PREVIEW
        static Halide::Runtime::Buffer<uint8_t> createCameraPreviewOutputBuffer(const RawImageBuffer& buffer, const int downscaleFactor);
        static void releaseCameraPreviewOutputBuffer(Halide::Runtime::Buffer<uint8_t>& buffer);

        static Halide::Runtime::Buffer<uint8_t> wrapCameraPreviewInputBuffer(const RawImageBuffer& buffer);
        static void unwrapCameraPreviewInputBuffer(Halide::Runtime::Buffer<uint8_t>& buffer);
#endif

    private:
        std::shared_ptr<CameraSessionListener> mListener;
        uint64_t mMaximumMemoryUsageBytes;
        std::unique_ptr<std::thread> mConsumerThread;
        std::unique_ptr<std::thread> mPreprocessThread;
        std::atomic<bool> mRunning;
        std::atomic<bool> mEnableRawPreview;

        std::atomic<bool> mRequestSetupBuffers;

        PostProcessSettings mEstimatedSettings;

        std::shared_ptr<CameraDescription> mCameraDesc;
        int mRawPreviewQuality;
        bool mCopyCaptureColorTransform;
        int mFramesSinceEstimatedSettings;

        moodycamel::BlockingConcurrentQueue<std::shared_ptr<AImage>> mImageQueue;
        moodycamel::ConcurrentQueue<RawImageMetadata> mPendingMetadata;
        moodycamel::BlockingConcurrentQueue<std::shared_ptr<RawImageBuffer>> mPreprocessQueue;

        std::map<int64_t, std::shared_ptr<RawImageBuffer>> mPendingBuffers;

        std::mutex mSnapshotMutex;
        CinemaControlSnapshot mCinemaSnapshot;
        std::array<std::array<float, 3>, 10> mAutoWbWindow{};
        int mAutoWbCursor = 0;
        int mAutoWbCount = 0;
        std::array<float, 3> mAutoWbSmoothed{0.55f, 1.0f, 0.61f};
        bool mAutoWbLockedForRec = false;
        std::array<float, 3> mLockedAutoAsShot{0.55f, 1.0f, 0.61f};
        std::array<float, 3> mLastResolvedAsShot{0.55f, 1.0f, 0.61f};
        std::shared_ptr<RawPreviewTripleBuffer> mPreviewTap;

        struct PhotoSnapshotRequest {
            std::promise<std::shared_ptr<RawImageBuffer>> promise;
            std::atomic<bool> fulfilled{false};
        };
        struct BurstSnapshotRequest {
            int targetCount = 1;
            std::vector<std::shared_ptr<RawImageBuffer>> frames;
            std::promise<std::vector<std::shared_ptr<RawImageBuffer>>> promise;
            std::atomic<bool> fulfilled{false};
            std::function<void(int captured, int total)> onProgress;
        };
        std::mutex mPhotoReqMutex;
        std::deque<std::shared_ptr<PhotoSnapshotRequest>> mPhotoRequests;
        std::shared_ptr<BurstSnapshotRequest> mBurstRequest;

        struct ZslRingEntry {
            int64_t arrivalMonoMs = 0;
            std::shared_ptr<RawImageBuffer> frame;
        };
        std::mutex mZslMutex;
        std::atomic<int> mZslMaxFrames{0};
        std::deque<ZslRingEntry> mZslRing;
        int64_t mZslMinMonoMs{0};

        std::shared_ptr<RawPreviewListener> mPreviewListener;
    };
}

#endif /* RawImageConsumer_hpp */
