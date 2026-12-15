#include <jni.h>
#include <string>

#include <motioncam/MlvExporter.h>
#include <motioncam/MotionCam.h>
#include <motioncam/ImageProcessor.h>
#include <motioncam/RawBufferManager.h>
#include <motioncam/RawContainer.h>
#include <motioncam/Util.h>

#include "ImageProcessorListener.h"
#include "DngConverterListener.h"
#include "JavaUtils.h"
#include "camera/Logger.h"

#include <android/bitmap.h>
#include <unistd.h>

static std::string gLastError;

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessInMemory(
        JNIEnv *env,
        jobject instance,
        jstring outputPath_,
        jobject progressListener)
{
    const char *javaOutputPath = env->GetStringUTFChars(outputPath_, nullptr);
    std::string outputPath(javaOutputPath);

    env->ReleaseStringUTFChars(outputPath_, javaOutputPath);

    auto container = motioncam::RawBufferManager::get().popPendingContainer();
    if(!container)
        return JNI_FALSE;

    try {
        ImageProcessListener listener(env, progressListener);

        motioncam::MotionCam::ProcessImage(*container, outputPath, listener);
    }
    catch(std::runtime_error& e) {
        jclass exClass = env->FindClass("java/lang/RuntimeException");
        if (exClass == nullptr) {
            return JNI_FALSE;
        }

        gLastError = e.what();
        env->ThrowNew(exClass, e.what());
    }

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessFile(
    JNIEnv *env,
    jobject instance,
    jstring inputPath_,
    jstring outputPath_,
    jobject progressListener) {

    const char* javaInputPath = env->GetStringUTFChars(inputPath_, nullptr);
    std::string inputPath(javaInputPath);

    const char *javaOutputPath = env->GetStringUTFChars(outputPath_, nullptr);
    std::string outputPath(javaOutputPath);

    env->ReleaseStringUTFChars(inputPath_, javaInputPath);
    env->ReleaseStringUTFChars(outputPath_, javaOutputPath);

    // Process the image
    try {
        ImageProcessListener listener(env, progressListener);

        motioncam::MotionCam::ProcessImage(inputPath, outputPath, listener);
    }
    catch(std::runtime_error& e) {
        jclass exClass = env->FindClass("java/lang/RuntimeException");
        if (exClass == nullptr) {
            return JNI_FALSE;
        }

        gLastError = e.what();
        env->ThrowNew(exClass, e.what());
    }

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jstring JNICALL Java_com_erebus_raw_processor_NativeProcessor_GetLastError(JNIEnv *env, __unused jobject instance) {
    return env->NewStringUTF(gLastError.c_str());
}

static jboolean processRawVideoInternal(
        JNIEnv *env,
        jintArray jfds,
        jint numFramesToMerge,
        jboolean correctVignette,
        jboolean enableCompression,
        jint fromFrameNumber,
        jint toFrameNumber,
        jint cropLeft,
        jint cropTop,
        jint cropWidth,
        jint cropHeight,
        jboolean burnCrop,
        jobject progressListener)
{
    try {
        DngConverterListener listener(env, progressListener);

        jsize len = env->GetArrayLength(jfds);
        jint* fdsArray = env->GetIntArrayElements(jfds, 0);

        std::vector<int> fds;
        fds.reserve(len);
        for(int i = 0; i < len; i++)
            fds.push_back(fdsArray[i]);

        env->ReleaseIntArrayElements(jfds, fdsArray, JNI_ABORT);

        motioncam::MotionCam m;
        const std::vector<float> weights = { 0, 0, 0, 0 };

        m.convertVideoToDNG(
                fds,
                listener,
                weights,
                2,
                numFramesToMerge,
                enableCompression == JNI_TRUE,
                correctVignette == JNI_TRUE,
                true,
                fromFrameNumber,
                toFrameNumber,
                true,
                cropLeft,
                cropTop,
                cropWidth,
                cropHeight,
                burnCrop == JNI_TRUE);
    }
    catch(std::runtime_error& e) {
        jclass exClass = env->FindClass("java/lang/RuntimeException");
        if (exClass == nullptr) {
            return JNI_FALSE;
        }

        gLastError = e.what();
        env->ThrowNew(exClass, e.what());
    }

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessRawVideo(
        JNIEnv *env,
        jobject thiz,
        jintArray jfds,
        jint numFramesToMerge,
        jboolean correctVignette,
        jobject progressListener)
{
    return processRawVideoInternal(env, jfds, numFramesToMerge, correctVignette, JNI_TRUE, -1, -1, 0, 0, 0, 0, JNI_FALSE, progressListener);
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessRawVideoRange(
        JNIEnv *env,
        jobject thiz,
        jintArray jfds,
        jint numFramesToMerge,
        jboolean correctVignette,
        jboolean enableCompression,
        jint fromFrame,
        jint toFrame,
        jobject progressListener)
{
    return processRawVideoInternal(
            env, jfds, numFramesToMerge, correctVignette, enableCompression, fromFrame, toFrame, 0, 0, 0, 0, JNI_FALSE, progressListener);
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessRawVideoWithCrop(
        JNIEnv *env,
        jobject thiz,
        jintArray jfds,
        jint numFramesToMerge,
        jboolean correctVignette,
        jboolean enableCompression,
        jint fromFrame,
        jint toFrame,
        jint cropLeft,
        jint cropTop,
        jint cropWidth,
        jint cropHeight,
        jboolean burnCrop,
        jobject progressListener)
{
    return processRawVideoInternal(
            env, jfds, numFramesToMerge, correctVignette, enableCompression, fromFrame, toFrame,
            cropLeft, cropTop, cropWidth, cropHeight, burnCrop, progressListener);
}

namespace {
    class JniMlvExportListener : public motioncam::MlvExportListener {
    public:
        explicit JniMlvExportListener(DngConverterListener& delegate) : mDelegate(delegate) {}

        int onNeedChunkFd(int chunkIndex) override {
            return mDelegate.onNeedFd(chunkIndex);
        }
        bool onProgressUpdate(int progress) override {
            return mDelegate.onProgressUpdate(progress);
        }
        void onAttemptingRecovery() override {
            mDelegate.onAttemptingRecovery();
        }
        void onCompleted() override {
            mDelegate.onCompleted();
        }
        void onError(const std::string& error) override {
            mLastError = error;
            mDelegate.onError(error);
        }

        const std::string& lastError() const { return mLastError; }

    private:
        DngConverterListener& mDelegate;
        std::string mLastError;
    };
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_ProcessRawVideoToMlv(
        JNIEnv *env,
        jobject thiz,
        jintArray jfds,
        jint audioFd,
        jint fromFrame,
        jint toFrame,
        jint cropLeft,
        jint cropTop,
        jint cropWidth,
        jint cropHeight,
        jboolean burnCrop,
        jobject progressListener)
{
    try {
        DngConverterListener baseListener(env, progressListener);
        JniMlvExportListener mlvListener(baseListener);

        jsize len = env->GetArrayLength(jfds);
        jint* fdsArray = env->GetIntArrayElements(jfds, 0);

        std::vector<int> fds;
        fds.reserve(len);
        for(int i = 0; i < len; i++)
            fds.push_back(fdsArray[i]);

        env->ReleaseIntArrayElements(jfds, fdsArray, JNI_ABORT);

        motioncam::MlvCropConfig crop;
        crop.left = cropLeft;
        crop.top = cropTop;
        crop.width = cropWidth;
        crop.height = cropHeight;
        crop.burnCrop = (burnCrop == JNI_TRUE);

        const bool ok = motioncam::MlvExporter::exportContainersToMlv(
                fds,
                audioFd,
                fromFrame,
                toFrame,
                crop,
                mlvListener);
        if (!ok) {
            if (!mlvListener.lastError().empty()) {
                gLastError = mlvListener.lastError();
            }
            return JNI_FALSE;
        }
        return JNI_TRUE;
    }
    catch(std::runtime_error& e) {
        jclass exClass = env->FindClass("java/lang/RuntimeException");
        if (exClass == nullptr) {
            return JNI_FALSE;
        }
        gLastError = e.what();
        env->ThrowNew(exClass, e.what());
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT jobject JNICALL Java_com_erebus_raw_processor_NativeProcessor_GetRawVideoMetadata(
        JNIEnv *env,
        jobject thiz,
        jintArray jfds)
{
    jclass nativeClass = env->FindClass("com/erebus/raw/processor/ContainerMetadata");

    float frameRate = 0;
    float duration = 0;
    int numFrames = 0;
    int numSegments = 0;
    int droppedFrames = 0;
    int width = 0;
    int height = 0;
    int bitsPerPixel = 10;
    int screenOrientation = 2; // LANDSCAPE

    try {
        jsize len = env->GetArrayLength(jfds);
        jint* fdsArray = env->GetIntArrayElements(jfds, 0);

        std::vector<int> fds;
        fds.reserve(len);
        for(int i = 0; i < len; i++)
            fds.push_back(fdsArray[i]);

        env->ReleaseIntArrayElements(jfds, fdsArray, JNI_ABORT);

        motioncam::MotionCam::GetMetadata(
            fds, duration, frameRate, numFrames, numSegments, droppedFrames,
            &width, &height, &bitsPerPixel, &screenOrientation);
    }
    catch(std::runtime_error& error) {
        gLastError = error.what();
    }

    return env->NewObject(
            nativeClass,
            env->GetMethodID(nativeClass, "<init>", "(FFIIIIIII)V"),
            frameRate,
            duration,
            numFrames,
            numSegments,
            droppedFrames,
            width,
            height,
            bitsPerPixel,
            screenOrientation);
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_processor_NativeProcessor_GenerateRawVideoPreview(
        JNIEnv *env,
        jobject thiz,
        jint fd,
        jint numPreviews,
        jobject listener)
{
    if(numPreviews == 0)
        return JNI_FALSE;

    jobject listenerClass = env->GetObjectClass(listener);
    if(!listenerClass)
        return JNI_FALSE;

    jmethodID callbackMethod = env->GetMethodID(
            reinterpret_cast<jclass>(listenerClass), "createBitmap", "(III)Landroid/graphics/Bitmap;");

    if(!callbackMethod)
        return JNI_FALSE;

    try {
        auto container = motioncam::RawContainer::Open(fd);
        if(!container)
            return JNI_FALSE;

        motioncam::PostProcessSettings settings;

        auto& cameraMetadata = container->getCameraMetadata();
        auto frames = container->getFrames();

        int step = std::max(1, (int) frames.size() / numPreviews);

        for(int i = 0; i < frames.size(); i+=step) {
            auto frame = container->loadFrame(frames[i]);
            if(!frame)
                continue;

            auto output = motioncam::ImageProcessor::createFastPreview(*frame, 8, 8, cameraMetadata);
            jobject dst = env->CallObjectMethod(listener, callbackMethod, output.width(), output.height(), 0);

            if(!dst)
                return JNI_FALSE;

            if(!motioncam::CopyBitmap(env, output, dst))
                return JNI_FALSE;
        }
    }
    catch(std::runtime_error& error) {
        gLastError = error.what();
    }

    return JNI_TRUE;
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_processor_NativeProcessor_CloseFd(JNIEnv *env, jclass thiz, jint fd) {
    close(fd);
}