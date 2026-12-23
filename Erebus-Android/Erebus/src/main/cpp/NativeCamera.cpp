#include <jni.h>
#include <string>
#include <android/native_window_jni.h>
#include <android/bitmap.h>

#include <motioncam/Settings.h>
#include <motioncam/ImageProcessor.h>
#include <motioncam/RawBufferManager.h>
#include <motioncam/RawImageBuffer.h>
#include <motioncam/Util.h>
#include <motioncam/FakeCameraSource.h>
#include <motioncam/SuperResEngine.h>
#include <unistd.h>
#include <dlfcn.h>
#include <media/NdkImageReader.h>
#include <mutex>
#include <unordered_map>
#include <atomic>
#include <json11/json11.hpp>

#include "NativeCameraBridgeListener.h"
#include "NativeRawPreviewListener.h"
#include "AudioRecorder.h"

#include "camera/CameraSession.h"
#include "camera/Exceptions.h"
#include "camera/FakeCameraDriver.h"
#include "camera/Logger.h"
#include "camera/CameraSessionListener.h"
#include "camera/RawPreviewListener.h"
#include "camera/RawImageConsumer.h"
#include "camera/CaptureSessionManager.h"
#include "camera/CameraSession.h"
#include "JavaUtils.h"

#ifndef EREBUS_JNI_TRY
#define EREBUS_JNI_TRY try {
#define EREBUS_JNI_CATCH_RET(name, retVal) \
    } catch (const std::exception& e) { \
        LOGE(name " threw std::exception: %s", e.what()); \
        return (retVal); \
    } catch (...) { \
        LOGE(name " threw unknown exception"); \
        return (retVal); \
    }
#define EREBUS_JNI_CATCH_VOID(name) \
    } catch (const std::exception& e) { \
        LOGE(name " threw std::exception: %s", e.what()); \
    } catch (...) { \
        LOGE(name " threw unknown exception"); \
    }
#endif

using namespace motioncam;

static const int TYPE_RAW_PREVIEW = 0;
static const int TYPE_WHITE_LEVEL = 1;
static const int TYPE_BLACK_LEVEL = 2;

namespace {
    static std::shared_ptr<CaptureSessionManager> gCaptureSessionManager = nullptr;
    static std::shared_ptr<CameraDescription> gActiveCameraDescription = nullptr;
    static std::shared_ptr<CameraSession> gCameraSession = nullptr;
    static std::shared_ptr<FakeCameraDriver> gFakeCameraDriver = nullptr;
    static std::shared_ptr<motioncam::AudioInterface> gAudioRecorder = nullptr;

    struct PooledReaderEntry {
        AImageReader* reader = nullptr;
        ANativeWindow* window = nullptr;
        jobject surfaceRef = nullptr;
        int w = 0;
        int h = 0;
        int fmt = 0;
    };

    static std::mutex gDirectConsumerLock;
    static std::shared_ptr<RawImageConsumer> gDirectRawConsumer = nullptr;
    static std::vector<PooledReaderEntry> gReaderPool;
    static AImageReader* gReusableReader = nullptr;
    static ANativeWindow* gReusableWindow = nullptr;
    static jobject gReusableSurfaceRef = nullptr;
    static int gReusableW = 0;
    static int gReusableH = 0;
    static int gReusableFmt = 0;
    static AImageReader_ImageListener gReusableListener{};
    static CinemaControlSnapshot gLastCinemaSnapshot{};
    static bool gHasCinemaSnapshot = false;

    static std::string gLastError;

    static std::shared_ptr<RawImageConsumer> activeImageConsumer() {
        if (gFakeCameraDriver && gFakeCameraDriver->consumer()) {
            return gFakeCameraDriver->consumer();
        }
        {
            std::lock_guard<std::mutex> lock(gDirectConsumerLock);
            if (gDirectRawConsumer) {
                return gDirectRawConsumer;
            }
        }
        if (gCameraSession) {
            return gCameraSession->imageConsumer();
        }
        return nullptr;
    }

    static std::shared_ptr<CameraDescription> activeCameraDescription() {
        if (gFakeCameraDriver) {
            return gFakeCameraDriver->cameraDescription();
        }
        {
            std::lock_guard<std::mutex> lock(gDirectConsumerLock);
            if (gDirectRawConsumer && gActiveCameraDescription) {
                return gActiveCameraDescription;
            }
        }
        if (gCameraSession && gCameraSession->cameraDescription()) {
            return gCameraSession->cameraDescription();
        }
        return gActiveCameraDescription;
    }

    static void OnDirectImageAvailable(void*, AImageReader* reader) {
        std::shared_ptr<RawImageConsumer> consumer;
        {
            std::lock_guard<std::mutex> lock(gDirectConsumerLock);
            consumer = gDirectRawConsumer;
        }
        AImage* img = nullptr;
        while (AImageReader_acquireNextImage(reader, &img) == AMEDIA_OK) {
            if (consumer) {
                consumer->queueImage(img);
            } else if (img) {
                AImage_delete(img);
            }
            img = nullptr;
        }
    }

    static jobject createJavaSurfaceFromWindow(JNIEnv* env, ANativeWindow* window) {
        if (!window) return nullptr;
        using PfnWindowToSurface = jobject (*)(JNIEnv*, ANativeWindow*);
        static PfnWindowToSurface pfn = []() -> PfnWindowToSurface {
            void* sym = dlsym(RTLD_DEFAULT, "ANativeWindow_toSurface");
            if (!sym) {
                void* handle = dlopen("libandroid.so", RTLD_NOW);
                if (handle) sym = dlsym(handle, "ANativeWindow_toSurface");
            }
            return reinterpret_cast<PfnWindowToSurface>(sym);
        }();
        return pfn ? pfn(env, window) : nullptr;
    }

    static cv::Mat floatsToMat3x3(const float* v) {
        cv::Mat m(3, 3, CV_32F);
        if (!v) {
            cv::setIdentity(m);
            return m;
        }
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                m.at<float>(r, c) = v[r * 3 + c];
            }
        }
        return m;
    }

    static color::Illuminant mapIlluminantCode(int code) {
        switch (code) {
            case 17: return color::StandardA;
            case 18: return color::StandardB;
            case 19: return color::StandardC;
            case 23: return color::D50;
            case 20: return color::D55;
            case 21: return color::D65;
            case 22: return color::D75;
            default: return color::D65;
        }
    }

    static ColorFilterArrangment mapCfaCode(int cfaCode) {
        switch (cfaCode) {
            case 0: return ColorFilterArrangment::RGGB;
            case 1: return ColorFilterArrangment::GRBG;
            case 2: return ColorFilterArrangment::GBRG;
            case 3: return ColorFilterArrangment::BGGR;
            case 4: return ColorFilterArrangment::RGB;
            case 5: return ColorFilterArrangment::MONO;
            default: return ColorFilterArrangment::RGGB;
        }
    }

    static void releaseReusableReaderLocked(JNIEnv* env) {
        for (auto& entry : gReaderPool) {
            if (entry.reader) {
                AImageReader_setImageListener(entry.reader, nullptr);
                AImageReader_delete(entry.reader);
            }
            if (entry.surfaceRef && env) {
                env->DeleteGlobalRef(entry.surfaceRef);
            }
        }
        gReaderPool.clear();
        gReusableReader = nullptr;
        gReusableWindow = nullptr;
        gReusableSurfaceRef = nullptr;
        gReusableW = 0;
        gReusableH = 0;
        gReusableFmt = 0;
    }

    static void stopDirectRawConsumer(JNIEnv* env, bool keepReusableReader) {
        if (gReusableReader) {
            AImageReader_setImageListener(gReusableReader, nullptr);
        }
        std::shared_ptr<RawImageConsumer> oldConsumer;
        {
            std::lock_guard<std::mutex> lock(gDirectConsumerLock);
            oldConsumer.swap(gDirectRawConsumer);
        }
        if (oldConsumer) {
            oldConsumer->stop();
        }
        if (!keepReusableReader) {
            releaseReusableReaderLocked(env);
            RawBufferManager::get().reset();
        }
    }
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_Create(
        JNIEnv* env, jobject instance) {

    if(gCameraSession != nullptr) {
        gLastError = "Capture session already exists";
        return JNI_FALSE;
    }

    // Try to create the session
    try {
        gCameraSession = std::make_shared<CameraSession>();
    }
    catch(const CameraSessionException& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }

    return reinterpret_cast<long> (gCaptureSessionManager.get());
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_Acquire(JNIEnv *env, jobject thiz)
{
    return JNI_FALSE;
}

extern "C" JNIEXPORT
void JNICALL Java_com_erebus_raw_camera_NativeCamera_Destroy(JNIEnv *env, jobject instance) {
    if(gFakeCameraDriver) {
        gFakeCameraDriver->stop();
        gFakeCameraDriver = nullptr;
    }

    stopDirectRawConsumer(env, false);

    if(gCameraSession) {
        gCameraSession = nullptr;
    }
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_StartFakeCapture(
        JNIEnv *env,
        jobject instance,
        jint width,
        jint height,
        jdouble fps,
        jint pixelFormatCode,
        jobject listener,
        jlong maxMemoryUsageBytes)
{
    if(gFakeCameraDriver) {
        gFakeCameraDriver->stop();
        gFakeCameraDriver = nullptr;
    }

    RawBufferManager::get().reset();

    FakeCameraConfig cfg;
    cfg.width = width;
    cfg.height = height;
    cfg.fps = fps;
    cfg.pixelFormat = (pixelFormatCode == 1) ? PixelFormat::RAW12
                    : (pixelFormatCode == 2) ? PixelFormat::RAW16
                    : PixelFormat::RAW10;
    cfg.blackLevel = (cfg.pixelFormat == PixelFormat::RAW16) ? std::vector<float>{1024.f,1024.f,1024.f,1024.f}
                   : (cfg.pixelFormat == PixelFormat::RAW12) ? std::vector<float>{256.f,256.f,256.f,256.f}
                   : std::vector<float>{64.f,64.f,64.f,64.f};
    cfg.whiteLevel = (cfg.pixelFormat == PixelFormat::RAW16) ? 65535
                   : (cfg.pixelFormat == PixelFormat::RAW12) ? 4095
                   : 1023;
    cfg.startTimestampNs = 0; // Use live CLOCK_BOOTTIME

    auto nativeListener = std::make_shared<NativeCameraBridgeListener>(env, listener);
    gFakeCameraDriver = std::make_shared<FakeCameraDriver>();
    gFakeCameraDriver->start(cfg, nativeListener, static_cast<size_t>(maxMemoryUsageBytes));
    gActiveCameraDescription = gFakeCameraDriver->cameraDescription();

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_IsFakeCaptureActive(JNIEnv *env, jobject instance) {
    return (gFakeCameraDriver && gFakeCameraDriver->isRunning()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT
jstring JNICALL Java_com_erebus_raw_camera_NativeCamera_GetLastError(JNIEnv *env, jobject instance) {
    return env->NewStringUTF(gLastError.c_str());
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_StartCapture(
        JNIEnv *env,
        jobject instance,
        jstring jcameraId,
        jobject previewSurface,
        jboolean setupForRawPreview,
        jboolean preferRaw12,
        jboolean preferRaw16,
        jstring jcameraStartupSettingsJson,
        jobject listener,
        jlong maxMemoryUsageBytes)
{
    if(!gCaptureSessionManager || !gCameraSession) {
        return JNI_FALSE;
    }

    const char* cameraIdChars = env->GetStringUTFChars(jcameraId, nullptr);
    if(cameraIdChars == nullptr) {
        LOGE("Failed to get camera id");
        return JNI_FALSE;
    }

    std::string cameraId(cameraIdChars);
    env->ReleaseStringUTFChars(jcameraId, cameraIdChars);

    // Get startup settings
    const char* jstartupSettingsChar = env->GetStringUTFChars(jcameraStartupSettingsJson, nullptr);
    if(jstartupSettingsChar == nullptr) {
        LOGE("Failed to get startup settings");
        return JNI_FALSE;
    }

    std::string startupSettingsStr(jstartupSettingsChar);
    env->ReleaseStringUTFChars(jcameraStartupSettingsJson, jstartupSettingsChar);

    // If there's an error parsing these settings, it doesn't matter we'll ignore them
    // later on
    std::string err;
    json11::Json cameraStartupSettings = json11::Json::parse(startupSettingsStr, err);

    try {
        LOGD("Clearing buffer manager");
        RawBufferManager::get().reset();

        OutputConfiguration outputConfig, previewOutputConfig;
        auto cameraDesc = gCaptureSessionManager->getCameraDescription(cameraId);

        if(!cameraDesc)
            throw CameraSessionException("Invalid camera");

        const int targetRawW = cameraStartupSettings["targetRawWidth"].int_value();
        const int targetRawH = cameraStartupSettings["targetRawHeight"].int_value();
        if(!gCaptureSessionManager->getRawConfiguration(*cameraDesc, preferRaw12, preferRaw16, outputConfig, targetRawW, targetRawH)) {
            throw CameraSessionException("Failed to get output configuration");
        }

        LOGD("RAW output %dx%d format: %d",
             outputConfig.outputSize.width(), outputConfig.outputSize.height(), outputConfig.format);

        if(!gCaptureSessionManager->getPreviewConfiguration(*cameraDesc, outputConfig.outputSize, outputConfig.outputSize, previewOutputConfig)) {
            throw CameraSessionException("Failed to get preview configuration");
        }

        LOGD("Preview output %dx%d format: %d",
             previewOutputConfig.outputSize.width(), previewOutputConfig.outputSize.height(), outputConfig.format);

        // Create image consumer if we have not done so
        auto nativeListener = std::make_shared<NativeCameraBridgeListener>(env, listener);

        std::shared_ptr<ANativeWindow> window;
        if (previewSurface != nullptr) {
            ANativeWindow* rawWin = ANativeWindow_fromSurface(env, previewSurface);
            if (rawWin != nullptr) {
                window = std::shared_ptr<ANativeWindow>(
                    rawWin,
                    [](ANativeWindow* w) {
                        if (w != nullptr) {
                            ANativeWindow_release(w);
                        }
                    });
            } else {
                LOGW("ANativeWindow_fromSurface returned nullptr; continuing with RAW-only output");
            }
        }

        LOGD("Starting camera %s", cameraId.c_str());

        // Keep camera description
        gActiveCameraDescription = cameraDesc;

        gCameraSession->openCamera(
                nativeListener,
                cameraDesc,
                outputConfig,
                previewOutputConfig,
                gCaptureSessionManager->cameraManager(),
                window,
                setupForRawPreview,
                cameraStartupSettings,
                maxMemoryUsageBytes);
    }
    catch(const CameraSessionException& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_StopCapture(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        gFakeCameraDriver->stop();
        gFakeCameraDriver = nullptr;
        return JNI_TRUE;
    }

    if(!gCameraSession) {
        return JNI_FALSE;
    }

    try {
        LOGD("Stopping camera");
        gCameraSession->closeCamera();
    }
    catch(const CameraSessionException& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }

    LOGD("Clearing camera session");
    gCameraSession = nullptr;

    LOGD("Stop capture completed");

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_PauseCapture(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        gFakeCameraDriver->pause();
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->pauseCapture();

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ResumeCapture(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        gFakeCameraDriver->resume();
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->resumeCapture();

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_SetManualExposure(
        JNIEnv* env,
        jobject thiz,
        jint iso,
        jlong exposure_time) {

    if(gFakeCameraDriver) {
        gFakeCameraDriver->setManualExposure(iso, exposure_time);
        return JNI_TRUE;
    }

    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setManualExposure(iso, exposure_time);

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_SetAutoExposure(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setAutoExposure();

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_EnableRawPreview(
        JNIEnv *env, jobject thiz, jobject listener, jint previewQuality, jboolean overrideWb)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    auto rawListener = std::make_shared<NativeRawPreviewListener>(env, listener);
    gCameraSession->enableRawPreview(rawListener, previewQuality);

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_DisableRawPreview(JNIEnv *env, jobject thiz) {
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->disableRawPreview();

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_UpdateOrientation(JNIEnv *env, jobject thiz, jint orientation) {
    const auto screenOrientation = static_cast<ScreenOrientation>(orientation);
    const bool updated = [&]() {
        bool any = false;
        if (gFakeCameraDriver) {
            gFakeCameraDriver->setScreenOrientation(screenOrientation);
            any = true;
        }
        if (gActiveCameraDescription && activeImageConsumer()) {
            any = true;
        }
        if (gCameraSession) {
            gCameraSession->updateOrientation(screenOrientation);
            any = true;
        }
        return any;
    }();
    return updated ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetFocusPoint(
        JNIEnv *env, jobject thiz, jfloat focusX, jfloat focusY, jfloat exposureX, jfloat exposureY)
{
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setFocusPoint(focusX, focusY, exposureX, exposureY);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetAutoFocus(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setAutoFocus();

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jobjectArray JNICALL Java_com_erebus_raw_camera_NativeCamera_GetAvailableImages(JNIEnv *env, jobject thiz)
{
    // Construct result
    jclass nativeCameraBufferClass = env->FindClass("com/erebus/raw/camera/NativeCameraBuffer");
    jobjectArray result;

    // Return available buffers
    auto lockedBuffers = RawBufferManager::get().consumeAllBuffers();
    if(!lockedBuffers)
        return nullptr;

    auto buffers = lockedBuffers->getBuffers();

    result = env->NewObjectArray(static_cast<jsize>(buffers.size()), nativeCameraBufferClass, nullptr);
    if(result == nullptr)
        return nullptr;

    for (size_t i = 0; i < buffers.size(); i++) {
        jobject obj =
                env->NewObject(
                        nativeCameraBufferClass,
                        env->GetMethodID(nativeCameraBufferClass, "<init>", "(JIJIII)V"),
                        buffers[i]->metadata.timestampNs,
                        buffers[i]->metadata.iso,
                        buffers[i]->metadata.exposureTime,
                        static_cast<int>(buffers[i]->metadata.screenOrientation),
                        buffers[i]->width,
                        buffers[i]->height);

        env->SetObjectArrayElement(result, i, obj);
    }

    return result;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_erebus_raw_camera_NativeCamera_GetPreviewSize(JNIEnv *env, jobject thiz, jint downscaleFactor)
{
    // Get first available buffer and return size divided by downscale factor
    jobject captureSize;

    auto lockedBuffer = RawBufferManager::get().consumeLatestBuffer();
    if(!lockedBuffer || lockedBuffer->getBuffers().empty())
        return nullptr;

    auto imageBuffer = lockedBuffer->getBuffers().front();

    // Return as Size instance
    jclass cls = env->FindClass("android/util/Size");
    captureSize =
            env->NewObject(
                    cls,
                    env->GetMethodID(cls, "<init>", "(II)V"),
                    imageBuffer->width / downscaleFactor / 2,
                    imageBuffer->height / downscaleFactor / 2
            );

    return captureSize;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_CreateImagePreview(
        JNIEnv *env,
        jobject thiz,
        jlong bufferHandle,
        jstring postProcessSettings_,
        jint downscaleFactor,
        jobject dst)
{
    if(!gActiveCameraDescription) {
        return JNI_FALSE;
    }

    // Parse post process settings
    const char* cJsonString = env->GetStringUTFChars(postProcessSettings_, nullptr);
    if(cJsonString == nullptr) {
        LOGE("Failed to get settings");
        return JNI_FALSE;
    }

    std::string jsonString(cJsonString);

    env->ReleaseStringUTFChars(postProcessSettings_, cJsonString);

    std::string err;
    json11::Json json = json11::Json::parse(jsonString, err);

    // Can't parse the settings
    if(!err.empty()) {
        return JNI_FALSE;
    }

    motioncam::PostProcessSettings settings(json);

    auto lockedBuffer = RawBufferManager::get().consumeBuffer(bufferHandle);
    if(!lockedBuffer || lockedBuffer->getBuffers().empty()) {
        LOGE("Failed to get image buffer");
        return JNI_FALSE;
    }

    auto imageBuffer = lockedBuffer->getBuffers().front();

    // Create preview from image buffer
    auto output = ImageProcessor::createPreview(*imageBuffer, downscaleFactor, gActiveCameraDescription->metadata, settings);

    motioncam::CopyBitmap(env, output, dst);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jdouble JNICALL Java_com_erebus_raw_camera_NativeCamera_MeasureSharpness(
        JNIEnv *env,
        jobject thiz,
        jlong bufferHandle)
{
    if(!gActiveCameraDescription)
        return 0;

    auto lockedBuffer = RawBufferManager::get().consumeBuffer(bufferHandle);
    if(!lockedBuffer || lockedBuffer->getBuffers().empty())
        return -1e10;

    auto imageBuffer = lockedBuffer->getBuffers().front();

    return ImageProcessor::measureSharpness(gActiveCameraDescription->metadata, *imageBuffer);
}

extern "C"
JNIEXPORT jstring JNICALL Java_com_erebus_raw_camera_NativeCamera_EstimatePostProcessSettings(
        JNIEnv *env, jobject thiz, jfloat shadowsBias)
{
    if(!gActiveCameraDescription)
        return nullptr;

    motioncam::PostProcessSettings settings;

    auto lockedBuffer = RawBufferManager::get().consumeLatestBuffer();
    if(!lockedBuffer || lockedBuffer->getBuffers().empty())
        return nullptr;

    auto imageBuffer = lockedBuffer->getBuffers().front();

    ImageProcessor::estimateSettings(*imageBuffer, gActiveCameraDescription->metadata, settings);

    json11::Json::object settingsJson;

    settings.toJson(settingsJson);

    return env->NewStringUTF(json11::Json(settingsJson).dump().c_str());
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_SetExposureCompensation(JNIEnv *env, jobject thiz, jfloat value)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setExposureCompensation(value);

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jfloat JNICALL Java_com_erebus_raw_camera_NativeCamera_EstimateShadows(JNIEnv *env, jobject thiz, jfloat bias) {
    if(!gActiveCameraDescription) {
        return -1.0f;
    }

    auto lockedBuffer = RawBufferManager::get().consumeLatestBuffer();
    if(!lockedBuffer || lockedBuffer->getBuffers().empty())
        return -1;

    auto imageBuffer = lockedBuffer->getBuffers().front();

    cv::Mat histogram = motioncam::ImageProcessor::calcHistogram(gActiveCameraDescription->metadata, *imageBuffer, false, 4);

    float ev = motioncam::ImageProcessor::calcEv(gActiveCameraDescription->metadata, imageBuffer->metadata);
    float keyValue = 1.03f - bias / (bias + std::log10(std::pow(10.0f, ev) + 1));

    return motioncam::ImageProcessor::estimateShadows(histogram, keyValue);
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_SetRawPreviewSettings(
        JNIEnv *env,
        jobject thiz,
        jfloat shadows,
        jfloat contrast,
        jfloat saturation,
        jfloat blacks,
        jfloat whitePoint,
        jfloat tempOffset,
        jfloat tintOffset,
        jboolean useVideoPreview)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->updateRawPreviewSettings(
            shadows,
            contrast,
            saturation,
            blacks,
            whitePoint,
            tempOffset,
            tintOffset,
            useVideoPreview);

    return JNI_TRUE;
}


extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CaptureImage(
        JNIEnv *env,
        jobject instance,
        jlong bufferHandle,
        jint saveNumImages,
        jstring postProcessSettings_,
        jstring outputPath_)
{
    if(!gActiveCameraDescription) {
        return JNI_FALSE;
    }

    const char *coutputPath = env->GetStringUTFChars(outputPath_, nullptr);
    if(coutputPath == nullptr) {
        LOGE("Failed to get output path");
        return JNI_FALSE;
    }

    std::string outputPath(coutputPath);

    env->ReleaseStringUTFChars(outputPath_, coutputPath);

    const char* cjsonString = env->GetStringUTFChars(postProcessSettings_, nullptr);
    if(cjsonString == nullptr) {
        LOGE("Failed to get settings");
        return JNI_FALSE;
    }

    std::string settingsJson(cjsonString);

    env->ReleaseStringUTFChars(outputPath_, cjsonString);

    // Parse post process settings
    std::string err;
    json11::Json json = json11::Json::parse(settingsJson, err);

    // Can't parse the settings
    if(!err.empty()) {
        return JNI_FALSE;
    }

    motioncam::PostProcessSettings settings(json);

    RawBufferManager::get().save(
            gActiveCameraDescription->metadata, bufferHandle, saveNumImages, settings, std::string(outputPath));

    return JNI_TRUE;
}


extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CaptureZslHdrImage(
        JNIEnv *env,
        jobject instance,
        jint numImages,
        jstring postProcessSettings_,
        jstring outputPath_)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    const char *coutputPath = env->GetStringUTFChars(outputPath_, nullptr);
    if(coutputPath == nullptr) {
        LOGE("Failed to get output path");
        return JNI_FALSE;
    }

    std::string outputPath(coutputPath);

    env->ReleaseStringUTFChars(outputPath_, coutputPath);

    const char* cjsonString = env->GetStringUTFChars(postProcessSettings_, nullptr);
    if(cjsonString == nullptr) {
        LOGE("Failed to get settings");
        return JNI_FALSE;
    }

    std::string settingsJson(cjsonString);

    env->ReleaseStringUTFChars(outputPath_, cjsonString);

    // Parse post process settings
    std::string err;
    json11::Json json = json11::Json::parse(settingsJson, err);

    // Can't parse the settings
    if(!err.empty()) {
        return JNI_FALSE;
    }

    motioncam::PostProcessSettings settings(json);

    gCameraSession->captureHdr(numImages, settings, outputPath);

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CaptureHdrImage(
    JNIEnv *env,
    jobject thiz,
    jint numImages,
    jint baseIso,
    jlong baseExposure,
    jint hdrIso,
    jlong hdrExposure,
    jstring postProcessSettings_,
    jstring outputPath_)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    const char *coutputPath = env->GetStringUTFChars(outputPath_, nullptr);
    if(coutputPath == nullptr) {
        LOGE("Failed to get output path");
        return JNI_FALSE;
    }

    std::string outputPath(coutputPath);

    env->ReleaseStringUTFChars(outputPath_, coutputPath);

    const char* cjsonString = env->GetStringUTFChars(postProcessSettings_, nullptr);
    if(cjsonString == nullptr) {
        LOGE("Failed to get settings");
        return JNI_FALSE;
    }

    std::string settingsJson(cjsonString);

    env->ReleaseStringUTFChars(outputPath_, cjsonString);

    // Parse post process settings
    std::string err;
    json11::Json json = json11::Json::parse(settingsJson, err);

    // Can't parse the settings
    if(!err.empty()) {
        return JNI_FALSE;
    }

    motioncam::PostProcessSettings settings(json);

    gCameraSession->captureHdr(numImages, baseIso, baseExposure, hdrIso, hdrExposure, settings, outputPath);

    return JNI_TRUE;
}

extern "C" JNIEXPORT
jstring JNICALL Java_com_erebus_raw_camera_NativeCamera_GetRawPreviewEstimatedSettings(JNIEnv* env, jobject thiz)
{
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    PostProcessSettings settings;

    gCameraSession->getEstimatedPostProcessSettings(settings);

    json11::Json::object settingsJson;
    settings.toJson(settingsJson);

    return env->NewStringUTF(json11::Json(settingsJson).dump().c_str());
}

extern "C" JNIEXPORT
void JNICALL Java_com_erebus_raw_camera_NativeCamera_PrepareHdrCapture(
        JNIEnv *env,
        jobject thiz,
        jint iso,
        jlong exposure)
{
    EREBUS_JNI_TRY
    if(!gCameraSession) {
        return;
    }

    gCameraSession->prepareHdr(iso, exposure);
    EREBUS_JNI_CATCH_VOID("PrepareHdrCapture")
}

static jboolean startStreamInternal(
        JNIEnv *env,
        jintArray jfds,
        jint audioFd,
        jint audioDeviceId,
        jint numThreads,
        jstring extraDataJson_)
{
    if(!gActiveCameraDescription) {
        return JNI_FALSE;
    }

    jsize len = env->GetArrayLength(jfds);
    jint* fdsArray = env->GetIntArrayElements(jfds, 0);

    std::vector<int> fds;
    for(int i = 0; i < len; i++) {
        if(fdsArray[i] >= 0)
            fds.push_back(fdsArray[i]);
    }
    env->ReleaseIntArrayElements(jfds, fdsArray, JNI_ABORT);

    if(fds.empty())
        return JNI_FALSE;

    if(gAudioRecorder)
        return JNI_FALSE;

    json11::Json extraData;
    if(extraDataJson_ != nullptr) {
        const char* extraChars = env->GetStringUTFChars(extraDataJson_, nullptr);
        if(extraChars != nullptr) {
            std::string err;
            json11::Json parsed = json11::Json::parse(extraChars, err);
            if(err.empty()) {
                extraData = parsed;
            }
            env->ReleaseStringUTFChars(extraDataJson_, extraChars);
        }
    }

    gAudioRecorder = std::make_shared<AudioRecorder>(audioDeviceId);

    RawBufferManager::get().enableStreaming(
            fds, audioFd, gAudioRecorder, numThreads, gActiveCameraDescription->metadata, extraData);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_StartStreamToFile(
        JNIEnv *env, jobject thiz,
        jintArray jfds, jint audioFd, jint audioDeviceId, jint numThreads)
{
    return startStreamInternal(env, jfds, audioFd, audioDeviceId, numThreads, nullptr);
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_StartStreamToFileWithMetadata(
        JNIEnv *env, jobject thiz,
        jintArray jfds, jint audioFd, jint audioDeviceId, jint numThreads, jstring extraDataJson)
{
    return startStreamInternal(env, jfds, audioFd, audioDeviceId, numThreads, extraDataJson);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_EndStream(JNIEnv *env, jobject thiz) {
    RawBufferManager::get().endStreaming();

    gAudioRecorder = nullptr;
}

extern "C"
JNIEXPORT jfloat JNICALL Java_com_erebus_raw_camera_NativeCamera_GetAudioLevel(JNIEnv *env, jobject thiz) {
    auto rec = std::dynamic_pointer_cast<AudioRecorder>(gAudioRecorder);
    if (!rec) return 0.0f;
    return rec->getPeakLevelNorm();
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetFrameRate(
        JNIEnv *env, jobject thiz, jint frameRate)
{
    if(gFakeCameraDriver) {
        gFakeCameraDriver->setFrameRate(static_cast<double>(frameRate));
        return;
    }
    if(!gCameraSession) {
        return;
    }

    gCameraSession->setFrameRate(frameRate);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetExactFrameRate(
        JNIEnv *env, jobject thiz, jdouble frameRate)
{
    if(gFakeCameraDriver) {
        gFakeCameraDriver->setFrameRate(frameRate);
        return;
    }
    if(!gCameraSession) {
        return;
    }

    gCameraSession->setExactFrameRate(frameRate);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetManualWhiteBalance(
        JNIEnv *env, jobject thiz,
        jboolean manual, jfloat rGain, jfloat gGain, jfloat bGain)
{
    if(gCameraSession) {
        gCameraSession->setManualWhiteBalance(manual == JNI_TRUE, rGain, gGain, bGain);
    }
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetCinemaControlSnapshot(
        JNIEnv *env, jobject thiz,
        jboolean manualWb,
        jint wbKelvin,
        jfloat wbTint,
        jfloat asShotR,
        jfloat asShotG,
        jfloat asShotB,
        jfloat shutterAngleDeg,
        jfloat focusDistanceDiopters,
        jboolean aeLocked,
        jboolean afLocked,
        jint cropLeft,
        jint cropTop,
        jint cropWidth,
        jint cropHeight,
        jboolean burnCrop)
{
    EREBUS_JNI_TRY
    motioncam::CinemaControlSnapshot snap;
    snap.manualWb = (manualWb == JNI_TRUE);
    snap.wbKelvin = wbKelvin;
    snap.wbTint = wbTint;
    snap.asShotR = asShotR;
    snap.asShotG = asShotG;
    snap.asShotB = asShotB;
    snap.shutterAngleDeg = shutterAngleDeg;
    snap.focusDistanceDiopters = focusDistanceDiopters;
    snap.aeLocked = (aeLocked == JNI_TRUE);
    snap.afLocked = (afLocked == JNI_TRUE);
    snap.cropLeft = cropLeft;
    snap.cropTop = cropTop;
    snap.cropWidth = cropWidth;
    snap.cropHeight = cropHeight;
    snap.burnCropIntoExport = (burnCrop == JNI_TRUE);

    gLastCinemaSnapshot = snap;
    gHasCinemaSnapshot = true;

    if(gFakeCameraDriver) {
        gFakeCameraDriver->setCinemaControlSnapshot(snap);
    }
    {
        std::lock_guard<std::mutex> lock(gDirectConsumerLock);
        if (gDirectRawConsumer) {
            gDirectRawConsumer->setCinemaControlSnapshot(snap);
        }
    }
    if(gCameraSession) {
        gCameraSession->setCinemaControlSnapshot(snap);
    }
    EREBUS_JNI_CATCH_VOID("SetCinemaControlSnapshot")
}

static std::atomic<float> gColorChroma{1.0f};
static std::atomic<float> gColorShadow{0.0f};

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetColorAdjustments(
        JNIEnv *env, jobject thiz, jfloat chroma, jfloat shadow)
{
    gColorChroma.store(std::max(0.0f, std::min(2.0f, static_cast<float>(chroma))));
    gColorShadow.store(std::max(-1.0f, std::min(1.0f, static_cast<float>(shadow))));
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetAutoWbRecordingLock(
        JNIEnv *env, jobject thiz, jboolean locked)
{
    const bool lockBool = (locked == JNI_TRUE);
    if (gFakeCameraDriver && gFakeCameraDriver->consumer()) {
        gFakeCameraDriver->consumer()->setAutoWbRecordingLock(lockBool);
    }
    {
        std::shared_ptr<RawImageConsumer> direct;
        {
            std::lock_guard<std::mutex> lock(gDirectConsumerLock);
            direct = gDirectRawConsumer;
        }
        if (direct) {
            direct->setAutoWbRecordingLock(lockBool);
        }
    }
    if (gCameraSession) {
        gCameraSession->setAutoWbRecordingLock(lockBool);
    }
}

extern "C"
JNIEXPORT jfloatArray JNICALL Java_com_erebus_raw_camera_NativeCamera_GetResolvedAsShotNeutral(
        JNIEnv *env, jobject thiz)
{
    float asShot[3] = { 0.55f, 1.0f, 0.61f };
    auto consumer = activeImageConsumer();
    if (consumer) {
        consumer->getResolvedAsShot(asShot);
    }
    jfloatArray out = env->NewFloatArray(3);
    if (out) {
        env->SetFloatArrayRegion(out, 0, 3, asShot);
    }
    return out;
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetVideoCropPercentage(JNIEnv *env, jobject thiz, jint horizontal, jint vertical)
{
    RawBufferManager::get().setCropAmount(horizontal, vertical);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetVideoCropRegion(
        JNIEnv *env, jobject thiz, jint left, jint top, jint width, jint height)
{
    RawBufferManager::get().setCropRegion(left, top, width, height);
}

extern "C"
JNIEXPORT jobject JNICALL Java_com_erebus_raw_camera_NativeCamera_GetVideoRecordingStats(JNIEnv *env, jobject thiz) {

    size_t memoryUseBytes = 0, writtenBytes = 0;
    float fps = 0.0f;
    int droppedFrames = 0, writtenFrames = 0;

    RawBufferManager::get().recordingStats(memoryUseBytes, fps, writtenBytes, droppedFrames, writtenFrames);
    float bufferUse = RawBufferManager::get().bufferSpaceUse();
    jboolean writeError = RawBufferManager::get().hasStreamWriteError() ? JNI_TRUE : JNI_FALSE;

    jclass nativeClass = env->FindClass("com/erebus/raw/camera/VideoRecordingStats");
    return env->NewObject(
            nativeClass,
            env->GetMethodID(nativeClass, "<init>", "(FFJIIZ)V"),
            bufferUse,
            fps,
            static_cast<jlong>(writtenBytes),
            static_cast<jint>(droppedFrames),
            static_cast<jint>(writtenFrames),
            writeError);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetAWBLock(JNIEnv *env, jobject thiz, jboolean lock)
{
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setAWBLock(lock);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_SetAELock(JNIEnv *env, jobject thiz, jboolean lock)
{
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setAELock(lock);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetOIS(JNIEnv *env, jobject thiz, jboolean on)
{
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setOIS(on);

    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetManualFocus(JNIEnv *env, jobject thiz, jfloat focusDistance) {
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setFocusDistance(focusDistance);

    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetFocusForVideo(JNIEnv *env, jobject thiz, jboolean focusForVideo) {
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setFocusForVideo(focusForVideo);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_AdjustMemoryUse(
        JNIEnv *env, jobject thiz, jlong maxUseBytes) {

    if(!gCameraSession) {
        return;
    }

    gCameraSession->growMemory(maxUseBytes);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetVideoBin(JNIEnv *env, jobject thiz, jboolean bin) {
    RawBufferManager::get().setVideoBin(bin);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetVideoLosslessCompression(JNIEnv *env, jobject thiz, jboolean lossless) {
    RawBufferManager::get().setVideoLosslessCompression(lossless);
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CapturePhotoDngToFd(
        JNIEnv *env,
        jobject thiz,
        jint dngFd,
        jint screenOrientation,
        jboolean enableCompression)
{
    if (dngFd < 0) {
        return JNI_FALSE;
    }

    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();

    if (!consumer || !desc) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    auto frame = consumer->captureNextRawFrame(2000);
    if (!frame || frame->width <= 0 || frame->height <= 0 || !frame->data) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    std::vector<uint16_t> bayerU16;
    motioncam::FakeCameraSource::unpackBayerToU16(*frame, bayerU16);
    if (bayerU16.size() < static_cast<size_t>(frame->width) * static_cast<size_t>(frame->height)) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    cv::Mat bayerMat(frame->height, frame->width, CV_16U, bayerU16.data());
    auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
    frame->metadata.screenOrientation = orient;

    // dng_fd_stream owns and closes dngFd in its destructor (~dng_fd_stream) even on exception.
    try {
        motioncam::util::WriteDng(
                bayerMat,
                desc->metadata,
                frame->metadata,
                orient,
                enableCompression == JNI_TRUE,
                true,
                dngFd);
        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CapturePhotoDngWithLutToFd(
        JNIEnv *env,
        jobject thiz,
        jint dngFd,
        jint screenOrientation,
        jboolean enableCompression,
        jint curveMode,
        jboolean monitorAsRec709,
        jfloatArray rec709ToTargetArr,
        jfloatArray targetToRec709Arr,
        jint lutSize,
        jfloatArray lutDataArr,
        jfloatArray domainMinArr,
        jfloatArray domainMaxArr)
{
    if (dngFd < 0) {
        return JNI_FALSE;
    }

    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();

    if (!consumer || !desc) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    auto frame = consumer->captureNextRawFrame(2000);
    if (!frame || frame->width <= 0 || frame->height <= 0 || !frame->data) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    std::vector<uint16_t> bayerU16;
    motioncam::FakeCameraSource::unpackBayerToU16(*frame, bayerU16);
    if (bayerU16.size() < static_cast<size_t>(frame->width) * static_cast<size_t>(frame->height)) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    cv::Mat bayerMat(frame->height, frame->width, CV_16U, bayerU16.data());
    auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
    frame->metadata.screenOrientation = orient;

    try {
        jfloat* r2tPtr = (rec709ToTargetArr && env->GetArrayLength(rec709ToTargetArr) >= 9)
                ? env->GetFloatArrayElements(rec709ToTargetArr, nullptr) : nullptr;
        jfloat* t2rPtr = (targetToRec709Arr && env->GetArrayLength(targetToRec709Arr) >= 9)
                ? env->GetFloatArrayElements(targetToRec709Arr, nullptr) : nullptr;
        jfloat* lutPtr = (lutDataArr && lutSize >= 2 && env->GetArrayLength(lutDataArr) >= lutSize * lutSize * lutSize * 3)
                ? env->GetFloatArrayElements(lutDataArr, nullptr) : nullptr;
        jfloat* dMinPtr = (domainMinArr && env->GetArrayLength(domainMinArr) >= 3)
                ? env->GetFloatArrayElements(domainMinArr, nullptr) : nullptr;
        jfloat* dMaxPtr = (domainMaxArr && env->GetArrayLength(domainMaxArr) >= 3)
                ? env->GetFloatArrayElements(domainMaxArr, nullptr) : nullptr;

        motioncam::util::DngLutProfileConfig lutCfg;
        lutCfg.profileName = "Erebus Film LUT";
        lutCfg.curveMode = curveMode;
        lutCfg.monitorAsRec709 = (monitorAsRec709 == JNI_TRUE);
        lutCfg.rec709ToTarget3x3 = r2tPtr;
        lutCfg.targetToRec7093x3 = t2rPtr;
        lutCfg.lutSize = (lutPtr && lutSize >= 2) ? lutSize : 0;
        lutCfg.lutRgbData = lutPtr;
        lutCfg.domainMin3 = dMinPtr;
        lutCfg.domainMax3 = dMaxPtr;
        lutCfg.colorChroma = gColorChroma.load();
        lutCfg.colorShadow = gColorShadow.load();

        motioncam::util::WriteDngWithLut(
                bayerMat,
                desc->metadata,
                frame->metadata,
                orient,
                enableCompression == JNI_TRUE,
                true,
                lutCfg,
                dngFd);

        if (r2tPtr) env->ReleaseFloatArrayElements(rec709ToTargetArr, r2tPtr, JNI_ABORT);
        if (t2rPtr) env->ReleaseFloatArrayElements(targetToRec709Arr, t2rPtr, JNI_ABORT);
        if (lutPtr) env->ReleaseFloatArrayElements(lutDataArr, lutPtr, JNI_ABORT);
        if (dMinPtr) env->ReleaseFloatArrayElements(domainMinArr, dMinPtr, JNI_ABORT);
        if (dMaxPtr) env->ReleaseFloatArrayElements(domainMaxArr, dMaxPtr, JNI_ABORT);

        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CapturePhotoWithOptionsToFds(
        JNIEnv *env,
        jobject thiz,
        jint dngFd,
        jint jpegFd,
        jint screenOrientation,
        jboolean enableCompression,
        jboolean useLut,
        jint curveMode,
        jboolean monitorAsRec709,
        jfloatArray rec709ToTargetArr,
        jfloatArray targetToRec709Arr,
        jint lutSize,
        jfloatArray lutDataArr,
        jfloatArray domainMinArr,
        jfloatArray domainMaxArr)
{
    auto closeUnused = [&]() {
        if (dngFd >= 0) ::close(dngFd);
        if (jpegFd >= 0) ::close(jpegFd);
    };

    if (dngFd < 0 && jpegFd < 0) {
        return JNI_FALSE;
    }

    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!consumer || !desc) {
        closeUnused();
        return JNI_FALSE;
    }

    auto frame = consumer->captureNextRawFrame(2000);
    if (!frame || frame->width <= 0 || frame->height <= 0 || !frame->data) {
        closeUnused();
        return JNI_FALSE;
    }

    std::vector<uint16_t> bayerU16;
    motioncam::FakeCameraSource::unpackBayerToU16(*frame, bayerU16);
    if (bayerU16.size() < static_cast<size_t>(frame->width) * static_cast<size_t>(frame->height)) {
        closeUnused();
        return JNI_FALSE;
    }

    cv::Mat bayerMat(frame->height, frame->width, CV_16U, bayerU16.data());
    auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
    frame->metadata.screenOrientation = orient;

    jfloat* r2tPtr = (rec709ToTargetArr && env->GetArrayLength(rec709ToTargetArr) >= 9)
            ? env->GetFloatArrayElements(rec709ToTargetArr, nullptr) : nullptr;
    jfloat* t2rPtr = (targetToRec709Arr && env->GetArrayLength(targetToRec709Arr) >= 9)
            ? env->GetFloatArrayElements(targetToRec709Arr, nullptr) : nullptr;
    jfloat* lutPtr = (lutDataArr && lutSize >= 2 && env->GetArrayLength(lutDataArr) >= lutSize * lutSize * lutSize * 3)
            ? env->GetFloatArrayElements(lutDataArr, nullptr) : nullptr;
    jfloat* dMinPtr = (domainMinArr && env->GetArrayLength(domainMinArr) >= 3)
            ? env->GetFloatArrayElements(domainMinArr, nullptr) : nullptr;
    jfloat* dMaxPtr = (domainMaxArr && env->GetArrayLength(domainMaxArr) >= 3)
            ? env->GetFloatArrayElements(domainMaxArr, nullptr) : nullptr;

    auto releaseArrays = [&]() {
        if (r2tPtr) env->ReleaseFloatArrayElements(rec709ToTargetArr, r2tPtr, JNI_ABORT);
        if (t2rPtr) env->ReleaseFloatArrayElements(targetToRec709Arr, t2rPtr, JNI_ABORT);
        if (lutPtr) env->ReleaseFloatArrayElements(lutDataArr, lutPtr, JNI_ABORT);
        if (dMinPtr) env->ReleaseFloatArrayElements(domainMinArr, dMinPtr, JNI_ABORT);
        if (dMaxPtr) env->ReleaseFloatArrayElements(domainMaxArr, dMaxPtr, JNI_ABORT);
    };

    bool ok = true;
    try {
        if (dngFd >= 0) {
            if (useLut == JNI_TRUE && lutPtr && lutSize >= 2) {
                motioncam::util::DngLutProfileConfig lutCfg;
                lutCfg.profileName = "Erebus Film LUT";
                lutCfg.curveMode = curveMode;
                lutCfg.monitorAsRec709 = (monitorAsRec709 == JNI_TRUE);
                lutCfg.rec709ToTarget3x3 = r2tPtr;
                lutCfg.targetToRec7093x3 = t2rPtr;
                lutCfg.lutSize = lutSize;
                lutCfg.lutRgbData = lutPtr;
                lutCfg.domainMin3 = dMinPtr;
                lutCfg.domainMax3 = dMaxPtr;
                lutCfg.colorChroma = gColorChroma.load();
                lutCfg.colorShadow = gColorShadow.load();
                motioncam::util::WriteDngWithLut(
                        bayerMat, desc->metadata, frame->metadata, orient,
                        enableCompression == JNI_TRUE, true, lutCfg, dngFd);
            } else {
                motioncam::util::WriteDng(
                        bayerMat, desc->metadata, frame->metadata, orient,
                        enableCompression == JNI_TRUE, true, dngFd);
            }
        }

        if (jpegFd >= 0) {
            const bool applyFilter = (useLut == JNI_TRUE && lutPtr && lutSize >= 2);
            cv::Mat bgr = motioncam::ImageProcessor::renderReadyToShareJpegBgr16(
                    bayerMat,
                    desc->metadata,
                    frame->metadata,
                    orient,
                    applyFilter ? curveMode : 0,
                    applyFilter ? (monitorAsRec709 == JNI_TRUE) : false,
                    applyFilter ? r2tPtr : nullptr,
                    applyFilter ? t2rPtr : nullptr,
                    applyFilter ? lutSize : 0,
                    applyFilter ? lutPtr : nullptr,
                    applyFilter ? dMinPtr : nullptr,
                    applyFilter ? dMaxPtr : nullptr,
                    gColorChroma.load(),
                    gColorShadow.load());
            std::vector<uchar> encoded;
            if (!bgr.empty() && cv::imencode(".jpg", bgr, encoded, {cv::IMWRITE_JPEG_QUALITY, 95})) {
                size_t total = 0;
                while (total < encoded.size()) {
                    ssize_t w = ::write(jpegFd, encoded.data() + total, encoded.size() - total);
                    if (w <= 0) { ok = false; break; }
                    total += static_cast<size_t>(w);
                }
            } else {
                ok = false;
            }
            ::close(jpegFd);
        }
    } catch (const std::exception& e) {
        gLastError = e.what();
        ok = false;
        if (jpegFd >= 0) ::close(jpegFd);
    }

    releaseArrays();
    return ok ? JNI_TRUE : JNI_FALSE;
}

namespace {
    double readProcStatusVmHwmMb() {
        FILE* f = std::fopen("/proc/self/status", "r");
        if (!f) return 0.0;
        char line[256];
        double mb = 0.0;
        while (std::fgets(line, sizeof(line), f)) {
            long kb = 0;
            if (std::sscanf(line, "VmHWM: %ld kB", &kb) == 1) {
                mb = static_cast<double>(kb) / 1024.0;
                break;
            }
        }
        std::fclose(f);
        return mb;
    }

    struct BurstSnapshotData {
        std::vector<std::shared_ptr<motioncam::RawImageBuffer>> frames;
        motioncam::RawCameraMetadata cameraMetadata;
        double burstWallMs = 0.0;
        double sensorSpanMs = 0.0;
        double burstFps = 0.0;
    };

    std::mutex gBurstSnapshotMutex;
    std::unordered_map<jlong, std::shared_ptr<BurstSnapshotData>> gBurstSnapshots;
    std::atomic<jlong> gNextBurstHandle{1};
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ProbeBurstStatsAndShifts(
        JNIEnv *env,
        jobject thiz,
        jint frameCount,
        jint timeoutMs,
        jdoubleArray outStatsArr)
{
    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!consumer || !desc) return JNI_FALSE;

    const auto t0 = std::chrono::steady_clock::now();
    auto frames = consumer->captureBurstRawFrames(frameCount, timeoutMs);
    const double wallMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    if (frames.empty()) return JNI_FALSE;

    auto res = motioncam::SuperResEngine::analyzeBurst(frames, desc->metadata);
    double stats[10] = {
        static_cast<double>(res.frameCount),
        static_cast<double>(res.refIndex),
        res.captureSpanMs,
        res.measuredFps,
        wallMs,
        res.meanAbsDxPx,
        res.meanAbsDyPx,
        res.maxShiftPx,
        res.subpixelRmsPx,
        res.hasSubpixelMotion ? 1.0 : 0.0
    };
    if (outStatsArr && env->GetArrayLength(outStatsArr) >= 10) {
        env->SetDoubleArrayRegion(outStatsArr, 0, 10, stats);
    }
    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_CaptureBurstSuperResToFd(
        JNIEnv *env,
        jobject thiz,
        jint frameCount,
        jint timeoutMs,
        jint scaleFactor,
        jint dngFd,
        jint screenOrientation,
        jboolean enableCompression,
        jdoubleArray outStatsArr)
{
    if (dngFd < 0) return JNI_FALSE;
    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!consumer || !desc) {
        ::close(dngFd);
        return JNI_FALSE;
    }

    try {
        const auto t0 = std::chrono::steady_clock::now();
        auto frames = consumer->captureBurstRawFrames(frameCount, timeoutMs);
        const double burstWallMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        if (frames.empty()) {
            ::close(dngFd);
            return JNI_FALSE;
        }
        int64_t tMin = frames[0]->metadata.timestampNs;
        int64_t tMax = frames[0]->metadata.timestampNs;
        for (const auto& f : frames) {
            if (f) {
                tMin = std::min(tMin, f->metadata.timestampNs);
                tMax = std::max(tMax, f->metadata.timestampNs);
            }
        }
        const double sensorSpanMs = static_cast<double>(tMax - tMin) / 1.0e6;
        const double burstFps = (frames.size() > 1 && tMax > tMin)
                ? (static_cast<double>(frames.size() - 1) * 1.0e9 / static_cast<double>(tMax - tMin))
                : 0.0;

        motioncam::SuperResMergeConfig cfg;
        cfg.scaleFactor = std::max(1, std::min(3, static_cast<int>(scaleFactor)));
        cfg.hdrBracket = false;
        auto merged = motioncam::SuperResEngine::mergeBurst(frames, desc->metadata, cfg);
        frames.clear();
        frames.shrink_to_fit();
        if (!merged.success) {
            ::close(dngFd);
            return JNI_FALSE;
        }

        const auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
        merged.refMetadata.screenOrientation = orient;
        const auto tw0 = std::chrono::steady_clock::now();
        if (merged.isLinearRgb) {
            motioncam::util::WriteFilteredLinearDngOwned(
                    merged.outLinearRgb16,
                    desc->metadata,
                    merged.refMetadata,
                    orient,
                    enableCompression == JNI_TRUE,
                    dngFd);
        } else {
            motioncam::util::WriteDng(
                    merged.outBayerU16,
                    desc->metadata,
                    merged.refMetadata,
                    orient,
                    enableCompression == JNI_TRUE,
                    true,
                    dngFd);
        }
        const double writeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tw0).count();
        const double vmHwmMb = readProcStatusVmHwmMb();
        double stats[12] = {
            static_cast<double>(merged.mergedFrames),
            burstFps,
            burstWallMs,
            sensorSpanMs,
            merged.alignMs,
            merged.mergeMs,
            writeMs,
            vmHwmMb,
            merged.subpixelRmsPx,
            merged.meanGhostFraction,
            static_cast<double>(merged.outWidth),
            static_cast<double>(merged.outHeight)
        };
        if (outStatsArr && env->GetArrayLength(outStatsArr) >= 12) {
            env->SetDoubleArrayRegion(outStatsArr, 0, 12, stats);
        }
        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ProbeLinearDngAllocAndWrite(
        JNIEnv *env,
        jobject thiz,
        jint outW,
        jint outH,
        jint dngFd,
        jboolean enableCompression,
        jdoubleArray outStatsArr)
{
    if (dngFd < 0 || outW <= 0 || outH <= 0) {
        if (dngFd >= 0) ::close(dngFd);
        return JNI_FALSE;
    }
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!desc) {
        ::close(dngFd);
        return JNI_FALSE;
    }
    try {
        const auto t0 = std::chrono::steady_clock::now();
        cv::Mat testRgb(outH, outW, CV_16UC3);
        for (int y = 0; y < outH; ++y) {
            uint16_t* row = testRgb.ptr<uint16_t>(y);
            const uint16_t yv = static_cast<uint16_t>((y * 40000L) / std::max(1, outH));
            for (int x = 0; x < outW; ++x) {
                const uint16_t xv = static_cast<uint16_t>((x * 40000L) / std::max(1, outW));
                row[x * 3 + 0] = xv;
                row[x * 3 + 1] = yv;
                row[x * 3 + 2] = static_cast<uint16_t>((xv + yv) / 2);
            }
        }
        const double synthMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        motioncam::RawImageMetadata meta;
        meta.exposureTime = 10000000;
        meta.iso = 100;
        meta.asShot = cv::Vec3f(1.0f, 1.0f, 1.0f);
        const auto tw0 = std::chrono::steady_clock::now();
        motioncam::util::WriteFilteredLinearDngOwned(
                testRgb,
                desc->metadata,
                meta,
                motioncam::ScreenOrientation::PORTRAIT,
                enableCompression == JNI_TRUE,
                dngFd);
        const double writeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tw0).count();
        const double vmHwmMb = readProcStatusVmHwmMb();
        double stats[4] = { synthMs, writeMs, vmHwmMb, 1.0 };
        if (outStatsArr && env->GetArrayLength(outStatsArr) >= 4) {
            env->SetDoubleArrayRegion(outStatsArr, 0, 4, stats);
        }
        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jlong JNICALL Java_com_erebus_raw_camera_NativeCamera_CaptureBurstSnapshot(
        JNIEnv *env,
        jobject thiz,
        jint frameCount,
        jint timeoutMs,
        jobject progressListener)
{
    EREBUS_JNI_TRY
    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!consumer || !desc) return 0L;

    JavaVM* jvm = nullptr;
    jobject globalCb = nullptr;
    jmethodID onProgressMid = nullptr;
    if (progressListener && env->GetJavaVM(&jvm) == JNI_OK && jvm) {
        jclass cls = env->GetObjectClass(progressListener);
        if (cls) {
            onProgressMid = env->GetMethodID(cls, "onBurstCaptureProgress", "(II)V");
            env->DeleteLocalRef(cls);
        }
        if (onProgressMid) {
            globalCb = env->NewGlobalRef(progressListener);
        }
    }

    auto onFrameCb = [jvm, globalCb, onProgressMid](int captured, int total) {
        if (!jvm || !globalCb || !onProgressMid) return;
        motioncam::JavaEnv jenv(jvm);
        JNIEnv* e = jenv.getEnv();
        if (e) {
            e->CallVoidMethod(globalCb, onProgressMid, static_cast<jint>(captured), static_cast<jint>(total));
        }
    };

    const auto t0 = std::chrono::steady_clock::now();
    auto frames = consumer->captureBurstRawFramesWithProgress(frameCount, timeoutMs, onFrameCb);
    const double wallMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();

    if (globalCb) {
        env->DeleteGlobalRef(globalCb);
        globalCb = nullptr;
    }

    if (frames.empty()) return 0L;

    int64_t tMin = frames[0]->metadata.timestampNs;
    int64_t tMax = frames[0]->metadata.timestampNs;
    for (const auto& f : frames) {
        if (f) {
            tMin = std::min(tMin, f->metadata.timestampNs);
            tMax = std::max(tMax, f->metadata.timestampNs);
        }
    }
    const double spanMs = static_cast<double>(tMax - tMin) / 1.0e6;
    const double fps = (frames.size() > 1 && tMax > tMin)
            ? (static_cast<double>(frames.size() - 1) * 1.0e9 / static_cast<double>(tMax - tMin))
            : 0.0;

    auto snap = std::make_shared<BurstSnapshotData>();
    snap->frames = std::move(frames);
    snap->cameraMetadata = desc->metadata;
    snap->burstWallMs = wallMs;
    snap->sensorSpanMs = spanMs;
    snap->burstFps = fps;

    const jlong handle = gNextBurstHandle.fetch_add(1);
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        gBurstSnapshots[handle] = snap;
    }
    return handle;
    EREBUS_JNI_CATCH_RET("CaptureBurstSnapshot", 0L)
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_SetZslRingCapacity(
        JNIEnv *env, jobject thiz, jint capacity)
{
    if (auto consumer = activeImageConsumer()) {
        consumer->setZslRingCapacity(capacity);
    }
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_ClearZslRing(
        JNIEnv *env, jobject thiz)
{
    if (auto consumer = activeImageConsumer()) {
        consumer->clearZslRing();
    }
}

extern "C"
JNIEXPORT jlong JNICALL Java_com_erebus_raw_camera_NativeCamera_GrabZslBurstSnapshot(
        JNIEnv *env, jobject thiz, jint maxFrames, jint maxAgeMs)
{
    std::shared_ptr<motioncam::RawImageConsumer> consumer = activeImageConsumer();
    std::shared_ptr<motioncam::CameraDescription> desc = activeCameraDescription();
    if (!consumer || !desc || maxFrames <= 0) return 0L;

    auto frames = consumer->grabZslBurstFrames(maxFrames, maxAgeMs);
    if (frames.empty()) return 0L;

    int64_t tMin = frames[0]->metadata.timestampNs;
    int64_t tMax = frames[0]->metadata.timestampNs;
    for (const auto& f : frames) {
        if (f) {
            tMin = std::min(tMin, f->metadata.timestampNs);
            tMax = std::max(tMax, f->metadata.timestampNs);
        }
    }
    const double spanMs = static_cast<double>(tMax - tMin) / 1.0e6;
    const double fps = (frames.size() > 1 && tMax > tMin)
            ? (static_cast<double>(frames.size() - 1) * 1.0e9 / static_cast<double>(tMax - tMin))
            : 0.0;

    auto snap = std::make_shared<BurstSnapshotData>();
    snap->frames = std::move(frames);
    snap->cameraMetadata = desc->metadata;
    snap->burstWallMs = 1.0;
    snap->sensorSpanMs = spanMs;
    snap->burstFps = fps;

    const jlong handle = gNextBurstHandle.fetch_add(1);
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        gBurstSnapshots[handle] = snap;
    }
    return handle;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_HasBurstClippedHighlights(
        JNIEnv *env, jclass clazz, jlong handle)
{
    std::shared_ptr<BurstSnapshotData> snap;
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        auto it = gBurstSnapshots.find(handle);
        if (it != gBurstSnapshots.end()) snap = it->second;
    }
    if (!snap || snap->frames.empty()) return JNI_FALSE;
    const auto& ref = snap->frames.back();
    if (!ref || ref->width < 32 || ref->height < 32 || !ref->data) return JNI_FALSE;

    std::vector<uint16_t> bayer;
    motioncam::FakeCameraSource::unpackBayerToU16(*ref, bayer);
    if (bayer.size() < static_cast<size_t>(ref->width) * static_cast<size_t>(ref->height)) return JNI_FALSE;

    const int whiteLevel = snap->cameraMetadata.getWhiteLevel(ref->metadata);
    const auto& blVec = snap->cameraMetadata.getBlackLevel(ref->metadata);
    const float bl0 = blVec.empty() ? 0.0f : blVec[0];
    const float clipThresh = bl0 + 0.90f * std::max(1.0f, static_cast<float>(whiteLevel) - bl0);

    size_t sampled = 0;
    size_t clipped = 0;
    const int stepY = std::max(4, ref->height / 48);
    const int stepX = std::max(4, ref->width / 64);
    for (int y = 0; y < ref->height; y += stepY) {
        const uint16_t* row = bayer.data() + static_cast<size_t>(y) * static_cast<size_t>(ref->width);
        for (int x = 0; x < ref->width; x += stepX) {
            ++sampled;
            if (static_cast<float>(row[x]) >= clipThresh) ++clipped;
        }
    }
    return (clipped >= 2 && sampled > 0 && (static_cast<double>(clipped) / static_cast<double>(sampled)) >= 0.0004)
            ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jint JNICALL Java_com_erebus_raw_camera_NativeCamera_GetBurstSnapshotFrameCount(
        JNIEnv *env,
        jclass clazz,
        jlong handle)
{
    std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
    auto it = gBurstSnapshots.find(handle);
    if (it == gBurstSnapshots.end() || !it->second) return 0;
    return static_cast<jint>(it->second->frames.size());
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_ReleaseBurstSnapshot(
        JNIEnv *env,
        jclass clazz,
        jlong handle)
{
    std::shared_ptr<BurstSnapshotData> victim;
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        auto it = gBurstSnapshots.find(handle);
        if (it != gBurstSnapshots.end()) {
            victim = std::move(it->second);
            gBurstSnapshots.erase(it);
        }
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ExportBurstSnapshotFrameDngToFd(
        JNIEnv *env,
        jclass clazz,
        jlong handle,
        jint frameIndex,
        jint dngFd,
        jint screenOrientation,
        jboolean enableCompression)
{
    if (dngFd < 0) return JNI_FALSE;
    std::shared_ptr<BurstSnapshotData> snap;
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        auto it = gBurstSnapshots.find(handle);
        if (it != gBurstSnapshots.end()) snap = it->second;
    }
    if (!snap || frameIndex < 0 || static_cast<size_t>(frameIndex) >= snap->frames.size()) {
        ::close(dngFd);
        return JNI_FALSE;
    }
    auto frame = snap->frames[static_cast<size_t>(frameIndex)];
    if (!frame || frame->width <= 0 || frame->height <= 0 || !frame->data) {
        ::close(dngFd);
        return JNI_FALSE;
    }
    std::vector<uint16_t> bayerU16;
    motioncam::FakeCameraSource::unpackBayerToU16(*frame, bayerU16);
    if (bayerU16.size() < static_cast<size_t>(frame->width) * static_cast<size_t>(frame->height)) {
        ::close(dngFd);
        return JNI_FALSE;
    }
    cv::Mat bayerMat(frame->height, frame->width, CV_16U, bayerU16.data());
    motioncam::RawImageMetadata meta = frame->metadata;
    auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
    meta.screenOrientation = orient;
    try {
        motioncam::util::WriteDng(
                bayerMat,
                snap->cameraMetadata,
                meta,
                orient,
                enableCompression == JNI_TRUE,
                true,
                dngFd);
        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jlong JNICALL Java_com_erebus_raw_camera_NativeCamera_CombineBurstSnapshots(
        JNIEnv *env, jclass clazz, jlongArray handlesArr)
{
    if (!handlesArr) return 0;
    jsize len = env->GetArrayLength(handlesArr);
    if (len <= 0) return 0;
    jlong* ptr = env->GetLongArrayElements(handlesArr, nullptr);
    if (!ptr) return 0;

    auto combined = std::make_shared<BurstSnapshotData>();
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        for (jsize i = 0; i < len; ++i) {
            auto it = gBurstSnapshots.find(ptr[i]);
            if (it != gBurstSnapshots.end() && it->second) {
                if (combined->frames.empty()) {
                    combined->cameraMetadata = it->second->cameraMetadata;
                }
                for (auto& f : it->second->frames) {
                    if (f) combined->frames.push_back(f);
                }
                gBurstSnapshots.erase(it);
            }
        }
        if (combined->frames.empty()) {
            env->ReleaseLongArrayElements(handlesArr, ptr, JNI_ABORT);
            return 0;
        }
        const jlong newId = gNextBurstHandle.fetch_add(1);
        gBurstSnapshots[newId] = combined;
        env->ReleaseLongArrayElements(handlesArr, ptr, JNI_ABORT);
        return newId;
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ProcessBurstSnapshotToFd(
        JNIEnv *env,
        jclass clazz,
        jlong handle,
        jint scaleFactor,
        jboolean hdrBracket,
        jint dngFd,
        jint jpegFd,
        jint screenOrientation,
        jboolean enableCompression,
        jint cropLeft,
        jint cropTop,
        jint cropWidth,
        jint cropHeight,
        jboolean burnCrop,
        jboolean applyLut,
        jint curveMode,
        jboolean monitorAsRec709,
        jfloatArray rec709ToTargetArr,
        jfloatArray targetToRec709Arr,
        jint lutSize,
        jfloatArray lutDataArr,
        jfloatArray domainMinArr,
        jfloatArray domainMaxArr,
        jdoubleArray outStatsArr,
        jobject progressListener)
{
    auto closeBurstFds = [&]() {
        if (dngFd >= 0) ::close(dngFd);
        if (jpegFd >= 0) ::close(jpegFd);
    };
    if (dngFd < 0 && jpegFd < 0) return JNI_FALSE;
    std::shared_ptr<BurstSnapshotData> snap;
    {
        std::lock_guard<std::mutex> lock(gBurstSnapshotMutex);
        auto it = gBurstSnapshots.find(handle);
        if (it != gBurstSnapshots.end()) snap = it->second;
    }
    if (!snap || snap->frames.empty()) {
        closeBurstFds();
        return JNI_FALSE;
    }

    JavaVM* jvm = nullptr;
    jobject globalCb = nullptr;
    jmethodID onMergeMid = nullptr;
    if (progressListener && env->GetJavaVM(&jvm) == JNI_OK && jvm) {
        jclass cls = env->GetObjectClass(progressListener);
        if (cls) {
            onMergeMid = env->GetMethodID(cls, "onMergeProgress", "(I)V");
            env->DeleteLocalRef(cls);
        }
        if (onMergeMid) {
            globalCb = env->NewGlobalRef(progressListener);
        }
    }

    auto onProg = [jvm, globalCb, onMergeMid](int pct) {
        if (!jvm || !globalCb || !onMergeMid) return;
        motioncam::JavaEnv jenv(jvm);
        JNIEnv* e = jenv.getEnv();
        if (e) {
            e->CallVoidMethod(globalCb, onMergeMid, static_cast<jint>(pct));
        }
    };

    jfloat* r2tPtr = (rec709ToTargetArr && env->GetArrayLength(rec709ToTargetArr) >= 9)
            ? env->GetFloatArrayElements(rec709ToTargetArr, nullptr) : nullptr;
    jfloat* t2rPtr = (targetToRec709Arr && env->GetArrayLength(targetToRec709Arr) >= 9)
            ? env->GetFloatArrayElements(targetToRec709Arr, nullptr) : nullptr;
    jfloat* lutPtr = (lutDataArr && lutSize >= 2)
            ? env->GetFloatArrayElements(lutDataArr, nullptr) : nullptr;
    jfloat* dMinPtr = (domainMinArr && env->GetArrayLength(domainMinArr) >= 3)
            ? env->GetFloatArrayElements(domainMinArr, nullptr) : nullptr;
    jfloat* dMaxPtr = (domainMaxArr && env->GetArrayLength(domainMaxArr) >= 3)
            ? env->GetFloatArrayElements(domainMaxArr, nullptr) : nullptr;

    auto releaseJniArrays = [&]() {
        if (r2tPtr) env->ReleaseFloatArrayElements(rec709ToTargetArr, r2tPtr, JNI_ABORT);
        if (t2rPtr) env->ReleaseFloatArrayElements(targetToRec709Arr, t2rPtr, JNI_ABORT);
        if (lutPtr) env->ReleaseFloatArrayElements(lutDataArr, lutPtr, JNI_ABORT);
        if (dMinPtr) env->ReleaseFloatArrayElements(domainMinArr, dMinPtr, JNI_ABORT);
        if (dMaxPtr) env->ReleaseFloatArrayElements(domainMaxArr, dMaxPtr, JNI_ABORT);
        if (globalCb) env->DeleteGlobalRef(globalCb);
    };

    try {
        motioncam::SuperResMergeConfig cfg;
        cfg.scaleFactor = std::max(1, std::min(3, static_cast<int>(scaleFactor)));
        cfg.hdrBracket = (hdrBracket == JNI_TRUE);
        cfg.applyLut = (applyLut == JNI_TRUE) && lutPtr != nullptr && lutSize >= 2;
        cfg.curveMode = static_cast<int>(curveMode);
        cfg.monitorAsRec709 = (monitorAsRec709 == JNI_TRUE);
        cfg.rec709ToTarget3x3 = r2tPtr;
        cfg.targetToRec7093x3 = t2rPtr;
        cfg.lutSize = static_cast<int>(lutSize);
        cfg.lutRgbData = lutPtr;
        cfg.domainMin3 = dMinPtr;
        cfg.domainMax3 = dMaxPtr;
        cfg.colorChroma = gColorChroma.load();
        cfg.colorShadow = gColorShadow.load();

        auto merged = motioncam::SuperResEngine::mergeBurst(snap->frames, snap->cameraMetadata, cfg, onProg);
        snap->frames.clear();
        snap->frames.shrink_to_fit();

        if (!merged.success) {
            releaseJniArrays();
            closeBurstFds();
            return JNI_FALSE;
        }

        const auto orient = static_cast<motioncam::ScreenOrientation>(screenOrientation);
        merged.refMetadata.screenOrientation = orient;

        const int effScale = merged.isLinearRgb ? std::max(1, cfg.scaleFactor) : 1;
        const bool hasCrop = (cropWidth >= 16 && cropHeight >= 16);
        if (hasCrop) {
            const int scL = std::max(0, std::min(merged.outWidth - 16, static_cast<int>(cropLeft) * effScale)) & ~1;
            const int scT = std::max(0, std::min(merged.outHeight - 16, static_cast<int>(cropTop) * effScale)) & ~1;
            const int scW = std::max(16, std::min(merged.outWidth - scL, static_cast<int>(cropWidth) * effScale)) & ~1;
            const int scH = std::max(16, std::min(merged.outHeight - scT, static_cast<int>(cropHeight) * effScale)) & ~1;
            if (burnCrop == JNI_TRUE) {
                merged.refMetadata.exportCropLeft = 0;
                merged.refMetadata.exportCropTop = 0;
                merged.refMetadata.exportCropWidth = 0;
                merged.refMetadata.exportCropHeight = 0;
                merged.refMetadata.exportBurnCrop = false;
                if (merged.isLinearRgb) {
                    cv::Mat cropped = merged.outLinearRgb16(cv::Rect(scL, scT, scW, scH)).clone();
                    merged.outLinearRgb16 = cropped;
                    if (!merged.outFinishedBgr8.empty()) {
                        cv::Mat croppedPrev = merged.outFinishedBgr8(cv::Rect(scL, scT, scW, scH)).clone();
                        merged.outFinishedBgr8 = croppedPrev;
                    }
                } else {
                    cv::Mat cropped = merged.outBayerU16(cv::Rect(scL, scT, scW, scH)).clone();
                    merged.outBayerU16 = cropped;
                }
                merged.outWidth = scW;
                merged.outHeight = scH;
            } else {
                merged.refMetadata.exportCropLeft = scL;
                merged.refMetadata.exportCropTop = scT;
                merged.refMetadata.exportCropWidth = scW;
                merged.refMetadata.exportCropHeight = scH;
                merged.refMetadata.exportBurnCrop = false;
            }
        }

        if (onMergeMid) onProg(96);
        const auto tw0 = std::chrono::steady_clock::now();
        bool writeOk = true;

        if (jpegFd >= 0) {
            cv::Mat bgr8;
            if (merged.isLinearRgb && !merged.outFinishedBgr8.empty()) {
                switch (orient) {
                    case motioncam::ScreenOrientation::PORTRAIT:
                        cv::rotate(merged.outFinishedBgr8, bgr8, cv::ROTATE_90_CLOCKWISE);
                        break;
                    case motioncam::ScreenOrientation::REVERSE_PORTRAIT:
                        cv::rotate(merged.outFinishedBgr8, bgr8, cv::ROTATE_90_COUNTERCLOCKWISE);
                        break;
                    case motioncam::ScreenOrientation::REVERSE_LANDSCAPE:
                        cv::rotate(merged.outFinishedBgr8, bgr8, cv::ROTATE_180);
                        break;
                    case motioncam::ScreenOrientation::LANDSCAPE:
                    default:
                        bgr8 = merged.outFinishedBgr8;
                        break;
                }
            } else if (merged.isLinearRgb && !merged.outLinearRgb16.empty()) {
                const int w = merged.outLinearRgb16.cols;
                const int h = merged.outLinearRgb16.rows;
                cv::Mat unrotBgr(h, w, CV_8UC3);
                for (int y = 0; y < h; ++y) {
                    const uint16_t* sRow = merged.outLinearRgb16.ptr<uint16_t>(y);
                    uint8_t* dRow = unrotBgr.ptr<uint8_t>(y);
                    for (int x = 0; x < w; ++x) {
                        for (int c = 0; c < 3; ++c) {
                            const float lin = static_cast<float>(sRow[x * 3 + c]) / 65535.0f;
                            const float srgb = (lin <= 0.0031308f)
                                    ? (12.92f * lin)
                                    : (1.055f * std::pow(std::max(lin, 1e-6f), 1.0f / 2.4f) - 0.055f);
                            dRow[x * 3 + (2 - c)] = static_cast<uint8_t>(
                                    std::max(0.0f, std::min(255.0f, srgb * 255.0f + 0.5f)));
                        }
                    }
                }
                switch (orient) {
                    case motioncam::ScreenOrientation::PORTRAIT:
                        cv::rotate(unrotBgr, bgr8, cv::ROTATE_90_CLOCKWISE);
                        break;
                    case motioncam::ScreenOrientation::REVERSE_PORTRAIT:
                        cv::rotate(unrotBgr, bgr8, cv::ROTATE_90_COUNTERCLOCKWISE);
                        break;
                    case motioncam::ScreenOrientation::REVERSE_LANDSCAPE:
                        cv::rotate(unrotBgr, bgr8, cv::ROTATE_180);
                        break;
                    case motioncam::ScreenOrientation::LANDSCAPE:
                    default:
                        bgr8 = unrotBgr;
                        break;
                }
                // Merged/HDR JPEG is already tone-mapped: apply light colour + optional LUT + sharpen only.
                motioncam::ImageProcessor::finishMergedJpegBgr8(
                        bgr8,
                        merged.refMetadata.iso,
                        cfg.applyLut ? cfg.lutSize : 0,
                        cfg.applyLut ? cfg.lutRgbData : nullptr,
                        cfg.applyLut ? cfg.domainMin3 : nullptr,
                        cfg.applyLut ? cfg.domainMax3 : nullptr,
                        cfg.applyLut ? cfg.curveMode : 0,
                        cfg.applyLut ? cfg.monitorAsRec709 : false,
                        cfg.applyLut ? cfg.rec709ToTarget3x3 : nullptr,
                        cfg.applyLut ? cfg.targetToRec7093x3 : nullptr);
            } else if (!merged.outBayerU16.empty()) {
                bgr8 = motioncam::ImageProcessor::renderReadyToShareJpegBgr16(
                        merged.outBayerU16,
                        snap->cameraMetadata,
                        merged.refMetadata,
                        orient,
                        cfg.applyLut ? cfg.curveMode : 0,
                        cfg.applyLut ? cfg.monitorAsRec709 : false,
                        cfg.applyLut ? cfg.rec709ToTarget3x3 : nullptr,
                        cfg.applyLut ? cfg.targetToRec7093x3 : nullptr,
                        cfg.applyLut ? cfg.lutSize : 0,
                        cfg.applyLut ? cfg.lutRgbData : nullptr,
                        cfg.applyLut ? cfg.domainMin3 : nullptr,
                        cfg.applyLut ? cfg.domainMax3 : nullptr,
                        cfg.colorChroma,
                        cfg.colorShadow);
            }
            std::vector<uchar> encoded;
            if (!bgr8.empty() && cv::imencode(".jpg", bgr8, encoded, {cv::IMWRITE_JPEG_QUALITY, 95})) {
                size_t total = 0;
                while (total < encoded.size()) {
                    ssize_t w = ::write(jpegFd, encoded.data() + total, encoded.size() - total);
                    if (w <= 0) { writeOk = false; break; }
                    total += static_cast<size_t>(w);
                }
            } else {
                writeOk = false;
            }
            ::close(jpegFd);
        }

        if (dngFd >= 0) {
            if (merged.isLinearRgb) {
                const cv::Mat* previewPtr = (!merged.outFinishedBgr8.empty()) ? &merged.outFinishedBgr8 : nullptr;
                motioncam::util::WriteFilteredLinearDngOwned(
                        merged.outLinearRgb16,
                        snap->cameraMetadata,
                        merged.refMetadata,
                        orient,
                        enableCompression == JNI_TRUE,
                        dngFd,
                        previewPtr);
            } else if (cfg.applyLut && lutPtr && lutSize >= 2) {
                motioncam::util::DngLutProfileConfig lutCfg;
                lutCfg.profileName = "Erebus Film LUT";
                lutCfg.curveMode = cfg.curveMode;
                lutCfg.monitorAsRec709 = cfg.monitorAsRec709;
                lutCfg.rec709ToTarget3x3 = cfg.rec709ToTarget3x3;
                lutCfg.targetToRec7093x3 = cfg.targetToRec7093x3;
                lutCfg.lutSize = cfg.lutSize;
                lutCfg.lutRgbData = cfg.lutRgbData;
                lutCfg.domainMin3 = cfg.domainMin3;
                lutCfg.domainMax3 = cfg.domainMax3;
                lutCfg.colorChroma = gColorChroma.load();
                lutCfg.colorShadow = gColorShadow.load();
                motioncam::util::WriteDngWithLut(
                        merged.outBayerU16,
                        snap->cameraMetadata,
                        merged.refMetadata,
                        orient,
                        enableCompression == JNI_TRUE,
                        true,
                        lutCfg,
                        dngFd);
                merged.outBayerU16.release();
            } else {
                motioncam::util::WriteDng(
                        merged.outBayerU16,
                        snap->cameraMetadata,
                        merged.refMetadata,
                        orient,
                        enableCompression == JNI_TRUE,
                        true,
                        dngFd);
                merged.outBayerU16.release();
            }
        } else {
            merged.outLinearRgb16.release();
            merged.outBayerU16.release();
        }
        if (onMergeMid) onProg(100);
        if (!writeOk) {
            releaseJniArrays();
            return JNI_FALSE;
        }

        const double writeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - tw0).count();
        const double vmHwmMb = readProcStatusVmHwmMb();
        double stats[12] = {
            static_cast<double>(merged.mergedFrames),
            snap->burstFps,
            snap->burstWallMs,
            snap->sensorSpanMs,
            merged.alignMs,
            merged.mergeMs,
            writeMs,
            vmHwmMb,
            merged.subpixelRmsPx,
            merged.meanGhostFraction,
            static_cast<double>(merged.outWidth),
            static_cast<double>(merged.outHeight)
        };
        if (outStatsArr && env->GetArrayLength(outStatsArr) >= 12) {
            env->SetDoubleArrayRegion(outStatsArr, 0, 12, stats);
        }
        releaseJniArrays();
        return JNI_TRUE;
    } catch (const std::exception& e) {
        gLastError = e.what();
        releaseJniArrays();
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_AcquireLatestRawFrame(
        JNIEnv *env,
        jobject thiz,
        jobject dstDirectBuffer,
        jintArray outInts_,
        jfloatArray outFloats_,
        jlongArray outLongs_,
        jboolean onlyIfNew)
{
    EREBUS_JNI_TRY
    if (!dstDirectBuffer || !outInts_ || !outFloats_ || !outLongs_) {
        return JNI_FALSE;
    }

    std::shared_ptr<motioncam::RawPreviewTripleBuffer> tap;
    if (auto consumer = activeImageConsumer()) {
        tap = consumer->previewTap();
    }
    if (!tap) {
        return JNI_FALSE;
    }

    void* dstPtr = env->GetDirectBufferAddress(dstDirectBuffer);
    jlong dstCapacity = env->GetDirectBufferCapacity(dstDirectBuffer);
    if (!dstPtr || dstCapacity <= 0) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(outInts_) < 8 ||
        env->GetArrayLength(outFloats_) < 17 ||
        env->GetArrayLength(outLongs_) < 3) {
        return JNI_FALSE;
    }

    jboolean copied = JNI_FALSE;
    jint ints[8] = {0};
    jfloat floats[17] = {0.0f};
    jlong longs[3] = {0};

    const bool gotFrame = tap->consumeLatest([&](const motioncam::RawPreviewFrameData& frame) {
        ints[0] = frame.width;
        ints[1] = frame.height;
        ints[2] = frame.rowStride;
        ints[3] = frame.pixelFormatCode;
        ints[4] = frame.cfaPatternCode;
        ints[5] = frame.sensorOrientationDeg;
        ints[6] = frame.iso;
        ints[7] = static_cast<jint>(frame.validBytes);

        for (int i = 0; i < 4; ++i) floats[i] = frame.blackLevel[i];
        floats[4] = static_cast<jfloat>(frame.whiteLevel);
        for (int i = 0; i < 3; ++i) floats[5 + i] = frame.asShot[i];
        for (int i = 0; i < 9; ++i) floats[8 + i] = frame.camToSrgb[i];

        longs[0] = frame.timestampNs;
        longs[1] = static_cast<jlong>(frame.exposureTimeSec * 1e9);
        longs[2] = static_cast<jlong>(frame.sequence);

        if (static_cast<size_t>(dstCapacity) >= frame.validBytes) {
            std::memcpy(dstPtr, frame.bytes.data(), frame.validBytes);
            copied = JNI_TRUE;
        }
    }, onlyIfNew == JNI_TRUE);

    if (!gotFrame) {
        return JNI_FALSE;
    }

    env->SetIntArrayRegion(outInts_, 0, 8, ints);
    env->SetFloatArrayRegion(outFloats_, 0, 17, floats);
    env->SetLongArrayRegion(outLongs_, 0, 3, longs);
    return copied;
    EREBUS_JNI_CATCH_RET("AcquireLatestRawFrame", JNI_FALSE)
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_GenerateStats(
        JNIEnv *env, jobject thiz, jobject listener) {

    jobject listenerClass = env->GetObjectClass(listener);
    if(!listenerClass)
        return;

    jmethodID callbackMethod = env->GetMethodID(
            reinterpret_cast<jclass>(listenerClass), "createBitmap", "(III)Landroid/graphics/Bitmap;");

    if(!callbackMethod)
        return;

    if(!gActiveCameraDescription) {
        return;
    }

    auto lockedBuffer = RawBufferManager::get().consumeLatestBuffer();
    if(!lockedBuffer || lockedBuffer->getBuffers().empty())
        return;

    auto imageBuffer = lockedBuffer->getBuffers().front();

    Halide::Runtime::Buffer<uint8_t> whiteLevelBuffer;
    Halide::Runtime::Buffer<uint8_t> blackLevelBuffer;

    ImageProcessor::generateStats(*imageBuffer, 8, 8, gActiveCameraDescription->metadata, whiteLevelBuffer, blackLevelBuffer);

    jobject whiteLevelDst = env->CallObjectMethod(
            listener, callbackMethod, whiteLevelBuffer.width(), whiteLevelBuffer.height(), TYPE_WHITE_LEVEL);

    if(!whiteLevelDst)
        return;

    jobject blackLevelDst = env->CallObjectMethod(
            listener, callbackMethod, blackLevelBuffer.width(), blackLevelBuffer.height(), TYPE_BLACK_LEVEL);

    if(!blackLevelDst)
        return;

    motioncam::CopyAlphaBitmap(env, whiteLevelBuffer, whiteLevelDst);
    motioncam::CopyAlphaBitmap(env, blackLevelBuffer, blackLevelDst);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetLensAperture(JNIEnv *env, jobject thiz, jfloat lensAperture) {
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setLensAperture(lensAperture);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_erebus_raw_camera_NativeCamera_SetEnableTorch(JNIEnv *env, jobject thiz, jboolean enable) {
    if(!gCameraSession) {
        return JNI_FALSE;
    }

    gCameraSession->setTorch(enable);

    return JNI_TRUE;
}

extern "C"
JNIEXPORT jboolean JNICALL Java_com_erebus_raw_camera_NativeCamera_ActivateCameraSettings(JNIEnv *env, jobject thiz) {
    if(gFakeCameraDriver) {
        return JNI_TRUE;
    }
    if(gCameraSession) {
        gCameraSession->activateCameraSettings();
        return JNI_TRUE;
    }
    return activeImageConsumer() != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT jobject JNICALL Java_com_erebus_raw_camera_NativeCamera_PrepareReusableRawPipeline(
        JNIEnv *env,
        jobject thiz,
        jstring jcameraId,
        jint width,
        jint height,
        jint aImageFormat,
        jboolean isFrontFacing,
        jint sensorOrientationDeg,
        jfloatArray jblackLevels,
        jint whiteLevel,
        jint cfaCode,
        jint illum1,
        jint illum2,
        jfloatArray jcm1,
        jfloatArray jcm2,
        jfloatArray jcal1,
        jfloatArray jcal2,
        jfloatArray jfm1,
        jfloatArray jfm2,
        jfloat focalMm,
        jfloat apertureF,
        jlong maxMemoryUsageBytes,
        jobject listener,
        jbooleanArray joutReused)
{
    EREBUS_JNI_TRY
    if (gFakeCameraDriver) {
        gFakeCameraDriver->stop();
        gFakeCameraDriver = nullptr;
    }
    if (gCameraSession) {
        gCameraSession->closeCamera();
        gCameraSession = nullptr;
    }

    stopDirectRawConsumer(env, true);

    std::string cameraId = "0";
    if (jcameraId) {
        const char* chars = env->GetStringUTFChars(jcameraId, nullptr);
        if (chars) {
            cameraId = chars;
            env->ReleaseStringUTFChars(jcameraId, chars);
        }
    }

    auto desc = std::make_shared<CameraDescription>();
    desc->id = cameraId;
    desc->lensFacing = (isFrontFacing == JNI_TRUE) ? ACAMERA_LENS_FACING_FRONT : ACAMERA_LENS_FACING_BACK;
    desc->sensorOrientation = sensorOrientationDeg;
    desc->sensorSize = { 0, 0, width, height };
    desc->metadata.sensorArrangment = mapCfaCode(cfaCode);
    desc->metadata.colorIlluminant1 = mapIlluminantCode(illum1);
    desc->metadata.colorIlluminant2 = mapIlluminantCode(illum2);
    if (focalMm > 0.0f) desc->metadata.focalLengths.push_back(focalMm);
    if (apertureF > 0.0f) desc->metadata.apertures.push_back(apertureF);

    std::vector<float> bl(4, 64.0f);
    if (jblackLevels && env->GetArrayLength(jblackLevels) >= 4) {
        env->GetFloatArrayRegion(jblackLevels, 0, 4, bl.data());
    }
    desc->metadata.updateBayerOffsets(bl, static_cast<float>(whiteLevel > 0 ? whiteLevel : 1023));

    auto copy3x3 = [&](jfloatArray arr, cv::Mat& dst) {
        if (arr && env->GetArrayLength(arr) >= 9) {
            float buf[9];
            env->GetFloatArrayRegion(arr, 0, 9, buf);
            dst = floatsToMat3x3(buf);
        } else {
            cv::setIdentity(dst);
        }
    };
    copy3x3(jcm1, desc->metadata.colorMatrix1);
    copy3x3(jcm2, desc->metadata.colorMatrix2);
    copy3x3(jcal1, desc->metadata.calibrationMatrix1);
    copy3x3(jcal2, desc->metadata.calibrationMatrix2);
    copy3x3(jfm1, desc->metadata.forwardMatrix1);
    copy3x3(jfm2, desc->metadata.forwardMatrix2);

    bool reused = false;
    int matchIdx = -1;
    for (int idx = 0; idx < static_cast<int>(gReaderPool.size()); ++idx) {
        const auto& e = gReaderPool[idx];
        if (e.reader != nullptr && e.surfaceRef != nullptr &&
            e.w == width && e.h == height && e.fmt == aImageFormat) {
            matchIdx = idx;
            break;
        }
    }

    if (matchIdx >= 0) {
        auto& entry = gReaderPool[matchIdx];
        gReusableReader = entry.reader;
        gReusableWindow = entry.window;
        gReusableSurfaceRef = entry.surfaceRef;
        gReusableW = entry.w;
        gReusableH = entry.h;
        gReusableFmt = entry.fmt;

        AImage* stale = nullptr;
        while (AImageReader_acquireNextImage(gReusableReader, &stale) == AMEDIA_OK) {
            if (stale) AImage_delete(stale);
            stale = nullptr;
        }
        RawBufferManager::get().recycleReadyBuffersForReuse();
        reused = true;
    } else {
        // Evict oldest pooled entry only if exceeding 4 cached sensor surfaces; keep RawBufferManager memory pool intact!
        if (gReaderPool.size() >= 4) {
            auto oldest = gReaderPool.front();
            gReaderPool.erase(gReaderPool.begin());
            if (oldest.reader) {
                AImageReader_setImageListener(oldest.reader, nullptr);
                AImageReader_delete(oldest.reader);
            }
            if (oldest.surfaceRef && env) {
                env->DeleteGlobalRef(oldest.surfaceRef);
            }
        }
        RawBufferManager::get().recycleReadyBuffersForReuse();

        AImageReader* reader = nullptr;
        if (AImageReader_new(width, height, aImageFormat, 8, &reader) != AMEDIA_OK || !reader) {
            gLastError = "AImageReader_new failed";
            return nullptr;
        }
        ANativeWindow* window = nullptr;
        if (AImageReader_getWindow(reader, &window) != AMEDIA_OK || !window) {
            AImageReader_delete(reader);
            gLastError = "AImageReader_getWindow failed";
            return nullptr;
        }
        jobject localSurface = createJavaSurfaceFromWindow(env, window);
        if (!localSurface) {
            AImageReader_delete(reader);
            gLastError = "ANativeWindow_toSurface unavailable on this Android version";
            return nullptr;
        }
        PooledReaderEntry entry;
        entry.reader = reader;
        entry.window = window;
        entry.surfaceRef = env->NewGlobalRef(localSurface);
        entry.w = width;
        entry.h = height;
        entry.fmt = aImageFormat;
        env->DeleteLocalRef(localSurface);

        gReaderPool.push_back(entry);
        gReusableReader = entry.reader;
        gReusableWindow = entry.window;
        gReusableSurfaceRef = entry.surfaceRef;
        gReusableW = width;
        gReusableH = height;
        gReusableFmt = aImageFormat;
    }

    auto nativeListener = std::make_shared<NativeCameraBridgeListener>(env, listener);
    auto consumer = std::make_shared<RawImageConsumer>(desc, nativeListener, static_cast<uint64_t>(maxMemoryUsageBytes));
    if (gHasCinemaSnapshot) {
        consumer->setCinemaControlSnapshot(gLastCinemaSnapshot);
    }

    {
        std::lock_guard<std::mutex> lock(gDirectConsumerLock);
        gActiveCameraDescription = desc;
        gDirectRawConsumer = consumer;
    }

    consumer->start();
    gReusableListener.context = nullptr;
    gReusableListener.onImageAvailable = OnDirectImageAvailable;
    AImageReader_setImageListener(gReusableReader, &gReusableListener);

    if (joutReused && env->GetArrayLength(joutReused) >= 1) {
        jboolean flag = reused ? JNI_TRUE : JNI_FALSE;
        env->SetBooleanArrayRegion(joutReused, 0, 1, &flag);
    }
    return env->NewLocalRef(gReusableSurfaceRef);
    EREBUS_JNI_CATCH_RET("PrepareReusableRawPipeline", nullptr)
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_StopDirectRawPipeline(
        JNIEnv *env, jobject thiz, jboolean keepReusableReader)
{
    stopDirectRawConsumer(env, keepReusableReader == JNI_TRUE);
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCamera_PushJavaCaptureMetadata(
        JNIEnv *env,
        jobject thiz,
        jlong timestampNs,
        jfloat neutralR,
        jfloat neutralG,
        jfloat neutralB,
        jint iso,
        jlong exposureTimeNs,
        jint exposureCompensation,
        jfloat focusDistanceDiopters,
        jfloat dynBl0,
        jfloat dynBl1,
        jfloat dynBl2,
        jfloat dynBl3,
        jint dynWhiteLevel,
        jint shadingW,
        jint shadingH,
        jfloatArray jshadingFloats,
        jdoubleArray jnoiseDoubles,
        jint screenOrientation,
        jint rawTypeCode,
        jint faceCount,
        jfloatArray jfaceRectsNorm)
{
    EREBUS_JNI_TRY
    std::shared_ptr<RawImageConsumer> consumer;
    {
        std::lock_guard<std::mutex> lock(gDirectConsumerLock);
        consumer = gDirectRawConsumer;
    }
    if (!consumer) return;

    RawImageMetadata md;
    md.timestampNs = timestampNs;
    md.asShot = { neutralR, neutralG, neutralB };
    md.iso = iso;
    md.exposureTime = exposureTimeNs;
    md.exposureCompensation = exposureCompensation;
    md.focusDistanceDiopters = focusDistanceDiopters;
    if (dynBl0 >= 0.0f) {
        md.dynamicBlackLevel = { dynBl0, dynBl1, dynBl2, dynBl3 };
    }
    if (dynWhiteLevel > 0) {
        md.dynamicWhiteLevel = dynWhiteLevel;
    }

    const int sw = shadingW > 0 ? shadingW : 1;
    const int sh = shadingH > 0 ? shadingH : 1;
    std::vector<cv::Mat> shadingMap(4);
    for (int i = 0; i < 4; i++) {
        shadingMap[i] = cv::Mat(sh, sw, CV_32F, cv::Scalar(1.0f));
    }
    const int needed = sw * sh * 4;
    if (jshadingFloats && env->GetArrayLength(jshadingFloats) >= needed) {
        std::vector<float> tmp(needed);
        env->GetFloatArrayRegion(jshadingFloats, 0, needed, tmp.data());
        for (int y = 0; y < sh; y++) {
            int rowBase = y * sw * 4;
            for (int x = 0; x < sw; x++) {
                int idx = rowBase + x * 4;
                shadingMap[0].at<float>(y, x) = tmp[idx];
                shadingMap[1].at<float>(y, x) = tmp[idx + 1];
                shadingMap[2].at<float>(y, x) = tmp[idx + 2];
                shadingMap[3].at<float>(y, x) = tmp[idx + 3];
            }
        }
    }
    md.updateShadingMap(shadingMap);

    if (jnoiseDoubles) {
        jsize n = env->GetArrayLength(jnoiseDoubles);
        if (n > 0) {
            md.noiseProfile.resize(n);
            env->GetDoubleArrayRegion(jnoiseDoubles, 0, n, md.noiseProfile.data());
        }
    }

    if (jfaceRectsNorm && faceCount > 0) {
        const jsize len = env->GetArrayLength(jfaceRectsNorm);
        const int capped = std::min<int>(faceCount, static_cast<int>(len) / 4);
        if (capped > 0) {
            std::vector<float> tmp(static_cast<size_t>(capped) * 4u);
            env->GetFloatArrayRegion(jfaceRectsNorm, 0, capped * 4, tmp.data());
            md.faceRectsNorm.reserve(static_cast<size_t>(capped));
            for (int i = 0; i < capped; ++i) {
                const float l = tmp[static_cast<size_t>(i) * 4u + 0];
                const float t = tmp[static_cast<size_t>(i) * 4u + 1];
                const float r = tmp[static_cast<size_t>(i) * 4u + 2];
                const float b = tmp[static_cast<size_t>(i) * 4u + 3];
                if (r > l + 0.01f && b > t + 0.01f) {
                    md.faceRectsNorm.emplace_back(l, t, r, b);
                }
            }
        }
    }

    md.screenOrientation = static_cast<ScreenOrientation>(screenOrientation);
    md.rawType = static_cast<RawType>(rawTypeCode);
    md.recvdTimestampMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::system_clock::now().time_since_epoch()).count();

    consumer->queueRawMetadata(std::move(md));
    EREBUS_JNI_CATCH_VOID("PushJavaCaptureMetadata")
}

//
// Camera manager
//

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCameraManager_CreateCameraManager(JNIEnv *env, jobject thiz) {
    gCaptureSessionManager = std::make_shared<CaptureSessionManager>();
}

extern "C"
JNIEXPORT void JNICALL Java_com_erebus_raw_camera_NativeCameraManager_DestroyCameraManager(JNIEnv *env, jobject thiz) {
    if(gCaptureSessionManager)
        gCaptureSessionManager = nullptr;
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_erebus_raw_camera_NativeCameraManager_GetSupportedCameras(JNIEnv *env, jobject thiz) {
    EREBUS_JNI_TRY
    if(!gCaptureSessionManager) {
        return nullptr;
    }

    auto supportedCameras = gCaptureSessionManager->getSupportedCameras();

    jclass nativeCameraInfoClass = env->FindClass("com/erebus/raw/camera/NativeCameraInfo");

    jobjectArray result = env->NewObjectArray(static_cast<jsize>(supportedCameras.size()), nativeCameraInfoClass, nullptr);
    if(result == nullptr)
        return nullptr;

    for(size_t i = 0; i < supportedCameras.size(); i++) {
        auto desc = gCaptureSessionManager->getCameraDescription(supportedCameras[i]);

        jstring jcameraId = env->NewStringUTF(supportedCameras[i].c_str());

        // Find supported fixed frame rates
        auto it = desc->availableFpsRange.begin();
        std::vector<int> fixedFpsRange;

        while(it != desc->availableFpsRange.end()) {
            if(it->first == it->second) {
                fixedFpsRange.push_back(it->first);
            }
            ++it;
        }

        // Make sure there's at least one entry
        if(fixedFpsRange.empty())
            fixedFpsRange.push_back(30);

        jintArray fpsRanges = env->NewIntArray(fixedFpsRange.size());
        if(fpsRanges != nullptr) {
            env->SetIntArrayRegion(fpsRanges, 0, fixedFpsRange.size(), fixedFpsRange.data());
        }

        jobject obj =
                env->NewObject(
                        nativeCameraInfoClass,
                        env->GetMethodID(nativeCameraInfoClass, "<init>", "(Ljava/lang/String;ZIIII[I)V"),
                        jcameraId,
                        desc->lensFacing == ACAMERA_LENS_FACING_FRONT,
                        desc->exposureCompensationRange[0],
                        desc->exposureCompensationRange[1],
                        desc->exposureCompensationStepFraction[0],
                        desc->exposureCompensationStepFraction[1],
                        fpsRanges);

        env->DeleteLocalRef(jcameraId);

        env->SetObjectArrayElement(result, i, obj);
    }

    return result;
    EREBUS_JNI_CATCH_RET("GetSupportedCameras", nullptr)
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_erebus_raw_camera_NativeCameraManager_GetMetadata(JNIEnv *env, jobject thiz, jstring jcameraId) {
    EREBUS_JNI_TRY
    if(!gCaptureSessionManager) {
        LOGW("Session manager null. Failed to get metadata");
        return nullptr;
    }

    const char* cameraIdChars = env->GetStringUTFChars(jcameraId, nullptr);
    if(cameraIdChars == nullptr) {
        LOGE("Failed to get camera id");
        gLastError = "Failed to get camera id";
        return nullptr;
    }

    std::string cameraId(cameraIdChars);
    env->ReleaseStringUTFChars(jcameraId, cameraIdChars);

    auto cameraDesc = gCaptureSessionManager->getCameraDescription(cameraId);

    // Construct result
    jclass nativeCameraMetadataClass = env->FindClass("com/erebus/raw/camera/NativeCameraMetadata");

    jfloatArray apertures = env->NewFloatArray(cameraDesc->metadata.apertures.size());
    env->SetFloatArrayRegion(
            apertures,
            0,
            cameraDesc->metadata.apertures.size(),
            &cameraDesc->metadata.apertures[0]);

    jfloatArray focalLengths = env->NewFloatArray(cameraDesc->metadata.focalLengths.size());
    env->SetFloatArrayRegion(
            focalLengths,
            0,
            cameraDesc->metadata.focalLengths.size(),
            &cameraDesc->metadata.focalLengths[0]);

    bool oisSupport = true;
    for(auto& mode : cameraDesc->oisModes) {
        if(mode == ACAMERA_LENS_OPTICAL_STABILIZATION_MODE_ON)
            oisSupport = true;
    }

    jobject obj =
            env->NewObject(
                    nativeCameraMetadataClass,
                    env->GetMethodID(nativeCameraMetadataClass, "<init>", "(IIIJJII[F[FFFZ)V"),
                    cameraDesc->sensorOrientation,
                    cameraDesc->isoRange[0],
                    cameraDesc->isoRange[1],
                    cameraDesc->exposureRange[0],
                    cameraDesc->exposureRange[1],
                    cameraDesc->maxAfRegions,
                    cameraDesc->maxAeRegions,
                    apertures,
                    focalLengths,
                    cameraDesc->minimumFocusDistance,
                    cameraDesc->hyperFocalDistance,
                    !cameraDesc->oisModes.empty());

    return obj;
    EREBUS_JNI_CATCH_RET("GetMetadata", nullptr)
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_erebus_raw_camera_NativeCameraManager_GetRawOutputSize(JNIEnv *env, jobject thiz, jstring jcameraId) {
    if(!gCaptureSessionManager) {
        return nullptr;
    }

    const char* cameraIdChars = env->GetStringUTFChars(jcameraId, nullptr);
    if(cameraIdChars == nullptr) {
        LOGE("Failed to get camera id");
        gLastError = "Failed to get camera id";
        return nullptr;
    }

    std::string cameraId(cameraIdChars);
    env->ReleaseStringUTFChars(jcameraId, cameraIdChars);

    try {
        motioncam::OutputConfiguration rawOutputConfig;
        auto cameraDesc = gCaptureSessionManager->getCameraDescription(cameraId);

        if(gCaptureSessionManager->getRawConfiguration(*cameraDesc, false, false, rawOutputConfig)) {
            jclass cls = env->FindClass("android/util/Size");

            jobject captureSize =
                    env->NewObject(
                            cls,
                            env->GetMethodID(cls, "<init>", "(II)V"),
                            rawOutputConfig.outputSize.width(),
                            rawOutputConfig.outputSize.height());

            return captureSize;
        }

    }
    catch(const CameraSessionException& e) {
        gLastError = e.what();
    }

    return nullptr;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_erebus_raw_camera_NativeCameraManager_GetPreviewOutputSize(JNIEnv *env,
                                                                   jobject thiz,
                                                                   jstring jcameraId,
                                                                   jobject captureSize,
                                                                   jobject displaySize) {
    if(!gCaptureSessionManager) {
        return nullptr;
    }

    jclass sizeClass = env->GetObjectClass(captureSize);

    jmethodID getWidthMethod = env->GetMethodID(sizeClass, "getWidth", "()I");
    jmethodID getHeightMethod = env->GetMethodID(sizeClass, "getHeight", "()I");

    int captureWidth = env->CallIntMethod(captureSize, getWidthMethod);
    int captureHeight = env->CallIntMethod(captureSize, getHeightMethod);

    int displayWidth = env->CallIntMethod(displaySize, getWidthMethod);
    int displayHeight = env->CallIntMethod(displaySize, getHeightMethod);

    const char* cameraIdChars = env->GetStringUTFChars(jcameraId, nullptr);
    if(cameraIdChars == nullptr) {
        LOGE("Failed to get camera id");
        gLastError = "Failed to get camera id";
        return nullptr;
    }

    std::string cameraId(cameraIdChars);
    env->ReleaseStringUTFChars(jcameraId, cameraIdChars);

    try {
        DisplayDimension captureDimens = DisplayDimension(captureWidth, captureHeight);
        DisplayDimension displayDimens = DisplayDimension(displayWidth, displayHeight);
        auto cameraDesc = gCaptureSessionManager->getCameraDescription(cameraId);

        motioncam::OutputConfiguration previewSize;

        if(gCaptureSessionManager->getPreviewConfiguration(*cameraDesc, captureDimens, displayDimens, previewSize)) {
            jobject previewSizeInstance =
                    env->NewObject(
                            sizeClass,
                            env->GetMethodID(sizeClass, "<init>", "(II)V"),
                            previewSize.outputSize.width(),
                            previewSize.outputSize.height());

            return previewSizeInstance;
        }
    }
    catch(const CameraSessionException& e) {
        gLastError = e.what();
    }

    return nullptr;
}
