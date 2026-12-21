#include "motioncam/ImageProcessor.h"
#include "motioncam/CurveAndLutMath.h"
#include <thread>
#include "motioncam/RawContainer.h"
#include "motioncam/CameraProfile.h"
#include "motioncam/Temperature.h"
#include "motioncam/Exceptions.h"
#include "motioncam/Util.h"
#include "motioncam/Logger.h"
#include "motioncam/Measure.h"
#include "motioncam/Settings.h"
#include "motioncam/ImageOps.h"
#include "motioncam/BlueNoiseLUT.h"
#include "motioncam/FaceClassifier.h"
#include "motioncam/RawBufferStreamer.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/RawCameraMetadata.h"

// Halide
#include "generate_stats.h"
#include "generate_edges.h"
#include "measure_image.h"
#include "deinterleave_raw.h"
#include "forward_transform.h"
#include "inverse_transform.h"
#include "fuse_image.h"
#include "fuse_denoise_3x3.h"
#include "fuse_denoise_5x5.h"
#include "fuse_denoise_7x7.h"
#include "fast_preview.h"
#include "fast_preview2.h"
#include "measure_noise.h"

#include "linear_image.h"
#include "hdr_mask.h"

#include "preview_landscape2.h"
#include "preview_portrait2.h"
#include "preview_reverse_portrait2.h"
#include "preview_reverse_landscape2.h"
#include "preview_landscape4.h"
#include "preview_portrait4.h"
#include "preview_reverse_portrait4.h"
#include "preview_reverse_landscape4.h"
#include "preview_landscape8.h"
#include "preview_portrait8.h"
#include "preview_reverse_portrait8.h"
#include "preview_reverse_landscape8.h"

#include "postprocess.h"

#include <iostream>
#include <fstream>
#include <algorithm>
#include <memory>
#include <numeric>
#include <sys/stat.h>
#include <fcntl.h>
#include <exiv2/exiv2.hpp>
#include <opencv2/core/ocl.hpp>

using std::ios;
using std::string;
using std::shared_ptr;
using std::vector;
using std::to_string;
using std::pair;

const std::vector<std::vector<float>> WEIGHTS = {
    { 12, 4,   2,   1 },
    { 8,  4,   2,   1 },
    { 6,  4,   1,   1 },
    { 4,  2,   1,   0 },
    { 2,  1,   0.5, 0 },
    { 1,  1,   0,   0 }
};

const float TONEMAP_VARIANCE = 0.25f;

extern "C" int extern_defringe(halide_buffer_t *in, int32_t width, int32_t height, halide_buffer_t *out) {
    if (in->is_bounds_query()) {
        std::memcpy(&in->dim, &out->dim, out->dimensions * sizeof(halide_dimension_t));
    }
    else {
        Halide::Runtime::Buffer<uint16_t> inBuf(*in);
        Halide::Runtime::Buffer<uint16_t> outBuf(*out);
        
        outBuf.copy_from(inBuf);

        // Disable for now. Causes too many artifacts.
        motioncam::defringe(outBuf, inBuf);
    }
    
    return 0;
}

static std::vector<Halide::Runtime::Buffer<float>> createWaveletBuffers(int width, int height) {
    std::vector<Halide::Runtime::Buffer<float>> buffers;
    
    for(int level = 0; level < motioncam::WAVELET_LEVELS; level++) {
        width = width / 2;
        height = height / 2;
        
        buffers.emplace_back(width, height, 4, 4);
    }
    
    return buffers;
}

namespace motioncam {
    const float MAX_HDR_ERROR           = 0.0001f;
    const float SHADOW_BIAS             = 6.0f;

    typedef Halide::Runtime::Buffer<float> WaveletBuffer;

    struct HdrMetadata {
        float exposureScale;
        float gain;
        float error;
        Halide::Runtime::Buffer<uint16_t> hdrInput;
        Halide::Runtime::Buffer<uint8_t> hdrMask;
    };

    struct PreviewMetadata {
        std::vector<cv::Rect> faces;
        
        PreviewMetadata(const std::string& metadata) {
            std::string err;
            json11::Json metadataJson = json11::Json::parse(metadata, err);

            if(!err.empty()) {
                return;
            }

            auto facesIt = metadataJson.object_items().find("faces");
            if(facesIt != metadataJson.object_items().end()) {
                auto facesArray = facesIt->second.array_items();
                for(auto& f : facesArray) {
                    auto data = f.object_items();
                    
                    int left = data["left"].int_value();
                    int top = data["top"].int_value();
                    int right = data["right"].int_value();
                    int bottom = data["bottom"].int_value();
                    
                    auto boundingBox = cv::Rect(left, top, right - left, bottom - top);
                    
                    faces.push_back(boundingBox);
                }
            }
        }
    };

    // https://exiv2.org/doc/geotag_8cpp-example.html
    static std::string toExifString(double d, bool isRational, bool isLatitude)
    {
        const char* NS   = d>=0.0?"N":"S";
        const char* EW   = d>=0.0?"E":"W";
        const char* NSEW = isLatitude  ? NS: EW;
        
        if ( d < 0 ) d = -d;
        
        int deg = (int) d;
            d  -= deg;
            d  *= 60;
        
        int min = (int) d ;
            d  -= min;
            d  *= 60;
        
        int sec = (int)d;
        
        char result[200];
        
        if (isRational)
            sprintf(result,"%d/1 %d/1 %d/1",deg, min, sec);
        else
            sprintf(result,"%03d%s%02d'%02d\"%s", deg, "deg", min, sec, NSEW);
        
        return std::string(result);
    }

    static std::string toExifString(double d)
    {
        char result[200];
        d *= 100;
        sprintf(result,"%d/100",abs((int)d));
        
        return std::string(result);
    }

    template<typename T>
    static Halide::Runtime::Buffer<T> ToHalideBuffer(const cv::Mat& input) {
        if(input.channels() > 1)
            return Halide::Runtime::Buffer<T>((T*) input.data, input.cols, input.rows, input.channels());
        else
            return Halide::Runtime::Buffer<T>((T*) input.data, input.cols, input.rows);
    }

    static std::vector<Halide::Runtime::Buffer<float>> BuildShadingMapBuffers(const std::vector<cv::Mat>& shadingMap) {
        std::vector<Halide::Runtime::Buffer<float>> buffers;
        buffers.reserve(4);
        cv::Mat fallback(24, 18, CV_32F, cv::Scalar(1.0f));
        for (int i = 0; i < 4; i++) {
            const bool valid = i < static_cast<int>(shadingMap.size()) && !shadingMap[i].empty();
            const cv::Mat& plane = valid ? shadingMap[i] : fallback;
            cv::Mat planeFloat;
            if (plane.type() == CV_32F) {
                planeFloat = plane;
            } else {
                plane.convertTo(planeFloat, CV_32F);
            }
            buffers.push_back(ToHalideBuffer<float>(planeFloat).copy());
        }
        return buffers;
    }

    struct NativeBufferContext {
        NativeBufferContext(NativeBuffer& buffer, bool write) : nativeBuffer(buffer)
        {
            nativeBufferData = nativeBuffer.lock(write);
        }
        
        Halide::Runtime::Buffer<uint8_t> getHalideBuffer() {
            return Halide::Runtime::Buffer<uint8_t>(nativeBufferData, (int) nativeBuffer.len());
        }
        
        ~NativeBufferContext() {
            nativeBuffer.unlock();
        }
        
    private:
        NativeBuffer& nativeBuffer;
        uint8_t* nativeBufferData;
    };

    ImageProgressHelper::ImageProgressHelper(const ImageProcessorProgress& progressListener, int numImages, int start) :
        mStart(start), mProgressListener(progressListener), mNumImages(numImages), mCurImage(0)
    {
        // Per fused image increment is numImages over a 75% progress amount.
        mPerImageIncrement = 75.0 / numImages;
    }
    
    void ImageProgressHelper::postProcessCompleted() {
        mProgressListener.onProgressUpdate(mStart + 95);
    }
    
    void ImageProgressHelper::denoiseCompleted() {
        // Starting point is mStart, denoising takes 50%, progress should now be mStart + 50%
        mProgressListener.onProgressUpdate(mStart + 75);
    }

    void ImageProgressHelper::nextFusedImage() {
        ++mCurImage;
        mProgressListener.onProgressUpdate(static_cast<int>(mStart + (mPerImageIncrement * mCurImage)));
    }

    void ImageProgressHelper::imageSaved() {
        mProgressListener.onProgressUpdate(100);
        mProgressListener.onCompleted();
    }

    double ImageProcessor::calcEv(const RawCameraMetadata& cameraMetadata, const RawImageMetadata& metadata) {
        double a = 1.8;
        if(!cameraMetadata.apertures.empty())
            a = cameraMetadata.apertures[0];

        double s = a*a;
        return std::log2(s / (metadata.exposureTime / (1.0e9))) - std::log2(metadata.iso / 100.0);
    }

    double ImageProcessor::getMinEv(RawContainer& container) {
        double minEv = 1e5;
        
        for(const auto& name : container.getFrames()) {
            auto frame = container.getFrame(name);
            auto ev = calcEv(container.getCameraMetadata(), frame->metadata);
            
            if(ev < minEv)
                minEv = ev;
        }
        
        return minEv;
    }

//    void ImageProcessor::getNormalisedShadingMap(const RawImageMetadata& metadata,
//                                                 const float shadingMapCorrection,
//                                                 std::vector<Halide::Runtime::Buffer<float>>& outShadingMapBuffer,
//                                                 std::vector<float>& outShadingMapScale,
//                                                 float& outShadingMapMaxScale) {
//
//        outShadingMapBuffer.clear();
//        outShadingMapScale.clear();
//
//        const auto& shadingMap = metadata.shadingMap();
//        std::vector<float> scale;
//
//        for(int i = 0; i < 4; i++) {
//            cv::Mat m = shadingMap[i].clone();
//
//            // Normalize shading map
//            double minVal, maxVal;
//
//            cv::minMaxLoc(m, &minVal, &maxVal);
//
//            m /= maxVal;
//
//            scale.push_back(maxVal);
//            outShadingMapBuffer.push_back(ToHalideBuffer<float>(m).copy());
//        }
//
//        // R G B, assuming both G channels are identical here.
//        outShadingMapScale.resize(3);
//
//        outShadingMapScale[0] = scale[0];
//        outShadingMapScale[1] = 0.5f*(scale[1] + scale[2]);
//        outShadingMapScale[2] = scale[3];
//
//        // Get offsets
//        outShadingMapMaxScale = *(std::max_element(scale.begin(), scale.end()));
//
//        for(size_t i = 0; i < outShadingMapScale.size(); i++) {
//            outShadingMapScale[i] /= outShadingMapMaxScale;
//            outShadingMapScale[i] *= shadingMapCorrection;
//        }
//    }

    cv::Mat ImageProcessor::postProcess(std::vector<Halide::Runtime::Buffer<uint16_t>>& inputBuffers,
                                        const shared_ptr<HdrMetadata>& hdrMetadata,
                                        int offsetX,
                                        int offsetY,
                                        const float noiseEstimate,
                                        const RawImageMetadata& metadata,
                                        const RawCameraMetadata& cameraMetadata,
                                        const PostProcessSettings& settings)
    {
        Measure measure("postProcess");
        
        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;
        
        if(settings.temperature > 0 || settings.tint > 0) {
            Temperature t(settings.temperature, settings.tint);

            createSrgbMatrix(cameraMetadata, metadata, t, cameraWhite, cameraToPcs, pcsToSrgb);
        }
        else {
            createSrgbMatrix(cameraMetadata, metadata, metadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        }

        // Get blue noise buffer
        auto noise = cv::imdecode(BLUE_NOISE_PNG, cv::IMREAD_UNCHANGED);
        
        Halide::Runtime::Buffer<uint8_t> noiseBuffer =
            Halide::Runtime::Buffer<uint8_t>::make_interleaved((uint8_t*) noise.data, noise.cols, noise.rows, 4);
        
        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        
        Halide::Runtime::Buffer<float> cameraToSrgbBuffer = ToHalideBuffer<float>(cameraToSrgb);
        
        cv::Mat output((inputBuffers[0].height() - offsetY)*2, (inputBuffers[0].width() - offsetX)*2, CV_8UC3);
        
        Halide::Runtime::Buffer<uint8_t> outputBuffer(
            Halide::Runtime::Buffer<uint8_t>::make_interleaved(output.data, output.cols, output.rows, 3));

        // Edges are garbage, don't process them
        outputBuffer.translate(0, offsetX);
        outputBuffer.translate(1, offsetY);
        
        // Get shading map
        std::vector<Halide::Runtime::Buffer<float>> shadingMapBuffer =
            BuildShadingMapBuffers(metadata.shadingMap());

        float shadows = settings.shadows;
        float tonemapVariance = TONEMAP_VARIANCE;
        bool useHdr = false;
        float hdrInputGain = 1.0f;
        float hdrScale = 1.0f;

        Halide::Runtime::Buffer<uint16_t> hdrInput;
        Halide::Runtime::Buffer<uint8_t> hdrMask;

        if(hdrMetadata) {
            hdrInput = hdrMetadata->hdrInput;
            hdrMask = hdrMetadata->hdrMask;
            hdrInputGain = hdrMetadata->gain;
            hdrScale = 1.0f / hdrMetadata->exposureScale;
            useHdr = true;
        }
        else {
            // Don't apply underexposed image when error is too high
            logger::log("Not using HDR image");
            
            hdrInput = Halide::Runtime::Buffer<uint16_t>(32, 32, 3);
            hdrMask = Halide::Runtime::Buffer<uint8_t>(32, 32);
            
            useHdr = false;
        }
                
        postprocess(inputBuffers[0],
                    inputBuffers[1],
                    inputBuffers[2],
                    inputBuffers[3],
                    noiseBuffer,
                    hdrInput,
                    hdrMask,
                    useHdr,
                    metadata.asShot[0],
                    metadata.asShot[1],
                    metadata.asShot[2],
                    cameraToSrgbBuffer,
                    shadingMapBuffer[0],
                    shadingMapBuffer[1],
                    shadingMapBuffer[2],
                    shadingMapBuffer[3],
                    EXPANDED_RANGE,
                    static_cast<int>(cameraMetadata.sensorArrangment),
                    shadows,
                    hdrInputGain,
                    hdrScale,
                    tonemapVariance,
                    settings.blacks,
                    settings.exposure,
                    settings.whitePoint,
                    settings.contrast,
                    settings.brightness,
                    settings.blues,
                    settings.greens,
                    settings.saturation,
                    settings.sharpen0,
                    settings.sharpen1,
                    settings.pop,
                    128.0f,
                    7.0f,
                    (std::min)(0.015f, (std::max)(0.005f, noiseEstimate / 2.0f)),
                    outputBuffer);
        
        return output;
    }

    void ImageProcessor::estimateBlackWhitePoint(const RawImageBuffer& rawBuffer,
                                                 const RawCameraMetadata& cameraMetadata,
                                                 const PostProcessSettings& postProcessSettings,
                                                 float& outBlackPoint,
                                                 float& outWhitePoint)
    {
        PostProcessSettings settings = postProcessSettings;
            
        settings.blacks     = 0.0f;
        settings.whitePoint = 1.0f;
        
        Halide::Runtime::Buffer<uint8_t> previewBuffer;
        
        previewBuffer = createPreview(rawBuffer, 2, cameraMetadata, settings);

        cv::Mat preview(previewBuffer.height(), previewBuffer.width(), CV_8UC4, previewBuffer.data());
        cv::Mat histogram;
                
        cv::cvtColor(preview, preview, cv::COLOR_RGBA2GRAY);
        
        vector<cv::Mat> inputImages     = { preview };
        const vector<int> channels      = { 0 };
        const vector<int> histBins      = { 256 };
        const vector<float> histRange   = { 0, 255 };

        cv::calcHist(inputImages, channels, cv::Mat(), histogram, histBins, histRange);
        
        histogram = histogram / (preview.rows * preview.cols);
                
        // Cumulative histogram
        for(int i = 1; i < histogram.rows; i++) {
            histogram.at<float>(i) += histogram.at<float>(i - 1);
        }
                
        // Estimate black point
        const int maxBlackPointBin = 0.07f * histBins[0] + 0.5f;

        int endBin = 1;
        
        for(; endBin < maxBlackPointBin; endBin++) {
            float p0 = histogram.at<float>(endBin);
            float p1 = histogram.at<float>(endBin + 1);
                        
            if(p1 - p0 > 0.001f)
                break;
        }
                
        outBlackPoint = (endBin - 1) / (float) (histogram.rows - 1);
        
        // Estimate white point
        const int maxWhitePointBin = 0.75f * histBins[0] + 0.5f;
        const float whitePoint = 0.997f;
        
        for(endBin = histogram.rows - 2; endBin >= maxWhitePointBin; endBin--) {
            float p = histogram.at<float>(endBin);

            if(p < whitePoint)
                break;
        }
        
        outWhitePoint = static_cast<float>(endBin + 1) / ((float) histogram.rows);
    }

    float ImageProcessor::estimateShadows(const cv::Mat& histogram, float keyValue) {
        float avgLuminance = 0.0f;
        float totalPixels = 0;
        
        float ignorePixels = 0.005f;

        int lowerBound = (int) (0.5f + histogram.cols * ignorePixels);
        int upperBound = histogram.cols - lowerBound;
        
        for(int i = lowerBound; i < upperBound; i++) {
            avgLuminance += histogram.at<float>(i) * log(1e-5 + i / (float)histogram.cols);
            totalPixels += histogram.at<float>(i);
        }

        avgLuminance = exp(avgLuminance / (totalPixels + 1e-5f));

        float shadows = pow(2.0f, keyValue / avgLuminance);
                
        return (std::max)(1.0f, (std::min)(shadows, 32.0f));
    }

    float ImageProcessor::estimateExposureCompensation(const cv::Mat& histogram, float threshold) {
        int bin = 0;
        float total = 0.0f;
        
        // Exposure compensation
        for(int i = histogram.cols - 1; i >= 0; i--) {
            float p = total + histogram.at<float>(i);
                
            if(p >= threshold) {
                bin = i;
                break;
            }
            
            total = p;
        }
        
        double m = histogram.cols / static_cast<double>(bin + 1);
        return std::log2(m);
    }

    const std::vector<float>& ImageProcessor::estimateDenoiseWeights(const float signalLevel) {
        const float SIGNAL_MAP[] = {
            0.0001f,
            0.0025f,
            0.005f,
            0.01f,
            0.03f,
            0.05f,
        };
                
        float minDiff = 1e5f;
        int w = (int) WEIGHTS.size()-1;
        
        for(int i = 0; i < WEIGHTS.size(); i++) {
            float diff = abs(signalLevel  - SIGNAL_MAP[i]);
            
            if(diff < minDiff) {
                minDiff = diff;
                w = i;
            }
        }
        
        return WEIGHTS[w];
    }

    float ImageProcessor::getShadowKeyValue(float ev, bool nightMode) {
        const float minKv = 1.03f;
        
//        if(nightMode)
//            minKv = 1.07f;
        
        return minKv - SHADOW_BIAS / (SHADOW_BIAS + std::log10(std::pow(10.0f, ev) + 1));
    }

    void ImageProcessor::estimateSettings(const RawImageBuffer& rawBuffer,
                                          const RawCameraMetadata& cameraMetadata,
                                          PostProcessSettings& outSettings)
    {
        //Measure measure("estimateSettings()");
        
        float ev = calcEv(cameraMetadata, rawBuffer.metadata);
        float keyValue = getShadowKeyValue(ev, false);

        // Start with basic initial values
        CameraProfile cameraProfile(cameraMetadata, rawBuffer.metadata);
        Temperature temperature;

        cameraProfile.temperatureFromVector(rawBuffer.metadata.asShot, temperature);

        cv::Mat histogram = calcHistogram(cameraMetadata, rawBuffer, false, 8);

        outSettings.temperature    = static_cast<float>(temperature.temperature());
        outSettings.tint           = static_cast<float>(temperature.tint());
        outSettings.shadows        = estimateShadows(histogram, keyValue);
        outSettings.exposure       = estimateExposureCompensation(histogram, 0.0005f);

        outSettings.clippedLows = histogram.at<float>(0);
        outSettings.clippedHighs = histogram.at<float>(histogram.cols - 1);
    }

    void ImageProcessor::createSrgbMatrix(const RawCameraMetadata& cameraMetadata,
                                          const RawImageMetadata& rawImageMetadata,
                                          const Temperature& temperature,
                                          cv::Vec3f& cameraWhite,
                                          cv::Mat& outCameraToPcs,
                                          cv::Mat& outPcsToSrgb)
    {
        cv::Mat pcsToCamera, cameraToPcs;
        cv::Mat pcsToSrgb, srgbToPcs;
        
        CameraProfile cameraProfile(cameraMetadata, rawImageMetadata);

        cameraProfile.cameraToPcs(temperature, pcsToCamera, cameraToPcs, cameraWhite);
        motioncam::CameraProfile::pcsToSrgb(pcsToSrgb, srgbToPcs);

        cameraToPcs.copyTo(outCameraToPcs);
        pcsToSrgb.copyTo(outPcsToSrgb);
    }

    void ImageProcessor::createSrgbMatrix(const RawCameraMetadata& cameraMetadata,
                                          const RawImageMetadata& rawImageMetadata,
                                          const cv::Vec3f& asShot,
                                          cv::Vec3f& cameraWhite,
                                          cv::Mat& outCameraToPcs,
                                          cv::Mat& outPcsToSrgb)
    {
        cv::Mat pcsToCamera, cameraToPcs;
        cv::Mat pcsToSrgb, srgbToPcs;
        
        CameraProfile cameraProfile(cameraMetadata, rawImageMetadata);
        Temperature temperature;

        cv::Vec3f asShotVector = asShot;
        float max = (math::max)(asShotVector);
        
        if(max > 0) {
            asShotVector[0] = asShotVector[0] * (1.0f / max);
            asShotVector[1] = asShotVector[1] * (1.0f / max);
            asShotVector[2] = asShotVector[2] * (1.0f / max);
        }
        else {
            throw InvalidState("Camera white balance vector is zero");
        }

        cameraProfile.temperatureFromVector(asShotVector, temperature);

        cameraProfile.cameraToPcs(temperature, pcsToCamera, cameraToPcs, cameraWhite);
        motioncam::CameraProfile::pcsToSrgb(pcsToSrgb, srgbToPcs);

        cameraToPcs.copyTo(outCameraToPcs);
        pcsToSrgb.copyTo(outPcsToSrgb);
    }

    void ImageProcessor::generateStats(const RawImageBuffer& rawBuffer,
                                       const int sx,
                                       const int sy,
                                       const RawCameraMetadata& cameraMetadata,
                                       Halide::Runtime::Buffer<uint8_t>& whiteLevelClipping,
                                       Halide::Runtime::Buffer<uint8_t>& blackLevelClipping)
    {
        //Measure measure("generateStats()");
        
        NativeBufferContext inputBufferContext(*rawBuffer.data, false);

        int width = rawBuffer.width / 2 / sx; // Divide by 2 because we are not demosaicing the RAW data
        int height = rawBuffer.height / 2 / sy;
        
        Halide::Runtime::Buffer<uint8_t> outputWhiteLevelClipping(height, width);
        Halide::Runtime::Buffer<uint8_t> outputBlackLevelClipping(height, width);
        
        auto whiteLevel = cameraMetadata.getWhiteLevel(rawBuffer.metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(rawBuffer.metadata);
        
        generate_stats(
            inputBufferContext.getHalideBuffer(),
            rawBuffer.rowStride,
            static_cast<int>(rawBuffer.pixelFormat),
            static_cast<int>(cameraMetadata.sensorArrangment),
            rawBuffer.width,
            rawBuffer.height,
            sx,
            sy,
            blackLevel[0],
            blackLevel[1],
            blackLevel[2],
            blackLevel[3],
            whiteLevel,
            16.0f,
            outputWhiteLevelClipping,
            outputBlackLevelClipping);

        whiteLevelClipping = outputWhiteLevelClipping;
        blackLevelClipping = outputBlackLevelClipping;
    }

    Halide::Runtime::Buffer<uint8_t> ImageProcessor::createFastPreview(const RawImageBuffer& rawBuffer,
                                                                       const int sx,
                                                                       const int sy,
                                                                       const RawCameraMetadata& cameraMetadata)
    {
        //Measure measure("fastPreview()");
        
        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;
        
        createSrgbMatrix(cameraMetadata, rawBuffer.metadata, rawBuffer.metadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);

        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        
        Halide::Runtime::Buffer<float> cameraToSrgbBuffer = ToHalideBuffer<float>(cameraToSrgb);
        NativeBufferContext inputBufferContext(*rawBuffer.data, false);

        // Set up rotation based on orientation of image
        int width = rawBuffer.width / 2 / sx; // Divide by 2 because we are not demosaicing the RAW data
        int height = rawBuffer.height / 2 / sy;
        
        Halide::Runtime::Buffer<uint8_t> outputBuffer =
            Halide::Runtime::Buffer<uint8_t>::make_interleaved(width, height, 4);
        
        auto whiteLevel = cameraMetadata.getWhiteLevel(rawBuffer.metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(rawBuffer.metadata);

        // Unified CPU fast preview for RAW10, RAW12, and RAW16:
        // Avoids prebuilt Halide fast_preview assumptions while matching FastPreviewGenerator math:
        // cameraToSrgb (= pcsToSrgb * cameraToPcs) ALREADY applies white balance, so sensor RGB is
        // only clamped to normalized [0 .. asShot] before multiplying by cameraToSrgb (never 1/asShot twice!).
        if (rawBuffer.pixelFormat == PixelFormat::RAW10 ||
            rawBuffer.pixelFormat == PixelFormat::RAW12 ||
            rawBuffer.pixelFormat == PixelFormat::RAW16) {
            const auto& inBuf = inputBufferContext.getHalideBuffer();
            const uint8_t* rawBytes = inBuf.data();
            const size_t totalBytes = static_cast<size_t>(inBuf.dim(0).extent());
            const int defaultStride = (rawBuffer.pixelFormat == PixelFormat::RAW10)
                ? ((rawBuffer.width / 4) * 5)
                : (rawBuffer.pixelFormat == PixelFormat::RAW12 ? ((rawBuffer.width / 2) * 3) : (rawBuffer.width * 2));
            const int stride = rawBuffer.rowStride > 0 ? rawBuffer.rowStride : defaultStride;
            const float bl0 = blackLevel.size() > 0 ? blackLevel[0] : 0.0f;
            const float bl1 = blackLevel.size() > 1 ? blackLevel[1] : bl0;
            const float bl2 = blackLevel.size() > 2 ? blackLevel[2] : bl0;
            const float bl3 = blackLevel.size() > 3 ? blackLevel[3] : bl0;
            const float denom0 = std::max(1.0f, static_cast<float>(whiteLevel) - bl0);
            const float denom1 = std::max(1.0f, static_cast<float>(whiteLevel) - bl1);
            const float denom2 = std::max(1.0f, static_cast<float>(whiteLevel) - bl2);
            const float denom3 = std::max(1.0f, static_cast<float>(whiteLevel) - bl3);

            const float rawAs0 = rawBuffer.metadata.asShot[0] > 0.0f ? rawBuffer.metadata.asShot[0] : 1.0f;
            const float rawAs1 = rawBuffer.metadata.asShot[1] > 0.0f ? rawBuffer.metadata.asShot[1] : 1.0f;
            const float rawAs2 = rawBuffer.metadata.asShot[2] > 0.0f ? rawBuffer.metadata.asShot[2] : 1.0f;
            const float maxAs = std::max(rawAs0, std::max(rawAs1, rawAs2));
            const float cap0 = rawAs0 / maxAs;
            const float cap1 = rawAs1 / maxAs;
            const float cap2 = rawAs2 / maxAs;

            const int cfa = static_cast<int>(cameraMetadata.sensorArrangment);
            const float m00 = cameraToSrgb.at<float>(0, 0), m01 = cameraToSrgb.at<float>(0, 1), m02 = cameraToSrgb.at<float>(0, 2);
            const float m10 = cameraToSrgb.at<float>(1, 0), m11 = cameraToSrgb.at<float>(1, 1), m12 = cameraToSrgb.at<float>(1, 2);
            const float m20 = cameraToSrgb.at<float>(2, 0), m21 = cameraToSrgb.at<float>(2, 1), m22 = cameraToSrgb.at<float>(2, 2);

            auto readSample = [&](int px, int py) -> uint16_t {
                if (rawBuffer.pixelFormat == PixelFormat::RAW10) {
                    const int group = (px >> 2);
                    const int lane = (px & 3);
                    const size_t off = static_cast<size_t>(py) * static_cast<size_t>(stride) + static_cast<size_t>(group) * 5u;
                    if (off + 4 >= totalBytes) return 0;
                    const uint16_t hi = static_cast<uint16_t>(rawBytes[off + static_cast<size_t>(lane)]);
                    const uint16_t lo = static_cast<uint16_t>(rawBytes[off + 4u]);
                    return static_cast<uint16_t>((hi << 2) | ((lo >> (lane * 2)) & 0x03u));
                } else if (rawBuffer.pixelFormat == PixelFormat::RAW12) {
                    const int pair = (px >> 1);
                    const int lane = (px & 1);
                    const size_t off = static_cast<size_t>(py) * static_cast<size_t>(stride) + static_cast<size_t>(pair) * 3u;
                    if (off + 2 >= totalBytes) return 0;
                    const uint16_t hi = static_cast<uint16_t>(rawBytes[off + static_cast<size_t>(lane)]);
                    const uint16_t lo = static_cast<uint16_t>(rawBytes[off + 2u]);
                    return static_cast<uint16_t>((hi << 4) | ((lo >> (lane * 4)) & 0x0Fu));
                }
                const size_t off = static_cast<size_t>(py) * static_cast<size_t>(stride) + static_cast<size_t>(px) * 2u;
                if (off + 1 >= totalBytes) return 0;
                return static_cast<uint16_t>(rawBytes[off]) | (static_cast<uint16_t>(rawBytes[off + 1]) << 8);
            };
            auto encodeSrgb = [](float v) -> uint8_t {
                float c = std::max(0.0f, std::min(1.0f, v));
                float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
                return static_cast<uint8_t>(std::max(0.0f, std::min(255.0f, s * 255.0f + 0.5f)));
            };

            for (int y = 0; y < height; ++y) {
                int srcY = std::min(std::max(0, rawBuffer.height - 2), (y * sy) * 2) & ~1;
                for (int x = 0; x < width; ++x) {
                    int srcX = std::min(std::max(0, rawBuffer.width - 2), (x * sx) * 2) & ~1;
                    float p00 = (static_cast<float>(readSample(srcX,     srcY    )) - bl0) / denom0;
                    float p10 = (static_cast<float>(readSample(srcX + 1, srcY    )) - bl1) / denom1;
                    float p01 = (static_cast<float>(readSample(srcX,     srcY + 1)) - bl2) / denom2;
                    float p11 = (static_cast<float>(readSample(srcX + 1, srcY + 1)) - bl3) / denom3;
                    float r = 0.0f, g = 0.0f, b = 0.0f;
                    if (cfa == 0) { r = p00; g = 0.5f * (p10 + p01); b = p11; }
                    else if (cfa == 1) { r = p10; g = 0.5f * (p00 + p11); b = p01; }
                    else if (cfa == 2) { r = p01; g = 0.5f * (p00 + p11); b = p10; }
                    else if (cfa == 3) { r = p11; g = 0.5f * (p10 + p01); b = p00; }
                    else { float m = 0.25f * (p00 + p10 + p01 + p11); r = m; g = m; b = m; }

                    r = std::max(0.0f, std::min(r, cap0));
                    g = std::max(0.0f, std::min(g, cap1));
                    b = std::max(0.0f, std::min(b, cap2));
                    outputBuffer(x, y, 0) = encodeSrgb(m00 * r + m01 * g + m02 * b);
                    outputBuffer(x, y, 1) = encodeSrgb(m10 * r + m11 * g + m12 * b);
                    outputBuffer(x, y, 2) = encodeSrgb(m20 * r + m21 * g + m22 * b);
                    outputBuffer(x, y, 3) = 255;
                }
            }
            return outputBuffer;
        }

        fast_preview(
            inputBufferContext.getHalideBuffer(),
            rawBuffer.rowStride,
            static_cast<int>(rawBuffer.pixelFormat),
            static_cast<int>(cameraMetadata.sensorArrangment),
            rawBuffer.width,
            rawBuffer.height,
            sx,
            sy,
            whiteLevel,
            blackLevel[0],
            blackLevel[1],
            blackLevel[2],
            blackLevel[3],
            rawBuffer.metadata.asShot[0],
            rawBuffer.metadata.asShot[1],
            rawBuffer.metadata.asShot[2],
            cameraToSrgbBuffer,
            outputBuffer);
        
        return outputBuffer;
    }

    Halide::Runtime::Buffer<uint8_t> ImageProcessor::createFastPreview(std::vector<Halide::Runtime::Buffer<uint16_t>>& inputBuffers,
                                                                       const int sx,
                                                                       const int sy,
                                                                       const RawImageMetadata& metadata,
                                                                       const RawCameraMetadata& cameraMetadata,
                                                                       const int offsetX,
                                                                       const int offsetY) {
        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;
        
        createSrgbMatrix(cameraMetadata, metadata, metadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);

        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        
        Halide::Runtime::Buffer<float> cameraToSrgbBuffer = ToHalideBuffer<float>(cameraToSrgb);
        std::vector<Halide::Runtime::Buffer<float>> shadingMapBuffer =
            BuildShadingMapBuffers(metadata.shadingMap());

        const int width  = inputBuffers[0].width() / sx;
        const int height = inputBuffers[0].height() / sy;

        Halide::Runtime::Buffer<uint8_t> outputBuffer =
            Halide::Runtime::Buffer<uint8_t>::make_interleaved((width - offsetX)*2 - offsetX, (height - offsetY)*2, 4);

        outputBuffer.translate(0, offsetX);
        outputBuffer.translate(1, offsetY);
        
        fast_preview2(
            inputBuffers[0],
            inputBuffers[1],
            inputBuffers[2],
            inputBuffers[3],
            static_cast<int>(cameraMetadata.sensorArrangment),
            shadingMapBuffer[0],
            shadingMapBuffer[1],
            shadingMapBuffer[2],
            shadingMapBuffer[3],
            sx,
            sy,
            EXPANDED_RANGE,
            metadata.asShot[0],
            metadata.asShot[1],
            metadata.asShot[2],
            cameraToSrgbBuffer,
            outputBuffer);
        
        return outputBuffer;
    }

    Halide::Runtime::Buffer<uint8_t> ImageProcessor::createPreview(const RawImageBuffer& rawBuffer,
                                                                   const int downscaleFactor,
                                                                   const RawCameraMetadata& cameraMetadata,
                                                                   const PostProcessSettings& settings)
    {
        //Measure measure("createPreview()");
        
        if(downscaleFactor != 2 && downscaleFactor != 4 && downscaleFactor != 8) {
            throw InvalidState("Invalid downscale factor");
        }
        
        auto whiteLevel = cameraMetadata.getWhiteLevel(rawBuffer.metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(rawBuffer.metadata);

        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;
        
        if(settings.temperature > 0 || settings.tint > 0) {
            Temperature t(settings.temperature, settings.tint);

            createSrgbMatrix(cameraMetadata, rawBuffer.metadata, t, cameraWhite, cameraToPcs, pcsToSrgb);
        }
        else {
            createSrgbMatrix(cameraMetadata, rawBuffer.metadata, rawBuffer.metadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        }

        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        
        Halide::Runtime::Buffer<float> cameraToSrgbBuffer = ToHalideBuffer<float>(cameraToSrgb);
        std::vector<Halide::Runtime::Buffer<float>> shadingMapBuffer =
            BuildShadingMapBuffers(rawBuffer.metadata.shadingMap());

        NativeBufferContext inputBufferContext(*rawBuffer.data, false);

        int width = rawBuffer.width / 2 / downscaleFactor; // Divide by 2 because we are not demosaicing the RAW data
        int height = rawBuffer.height / 2 / downscaleFactor;
        
        auto method = &preview_landscape2;
        
        switch(rawBuffer.metadata.screenOrientation) {
            case ScreenOrientation::REVERSE_PORTRAIT:
                if(downscaleFactor == 2)
                    method = &preview_reverse_portrait2;
                else if(downscaleFactor == 4)
                    method = &preview_reverse_portrait4;
                else
                    method = &preview_reverse_portrait8;

                std::swap(width, height);
                break;

            case ScreenOrientation::REVERSE_LANDSCAPE:
                if(downscaleFactor == 2)
                    method = &preview_reverse_landscape2;
                else if(downscaleFactor == 4)
                    method = &preview_reverse_landscape4;
                else
                    method = &preview_reverse_landscape8;

                break;

            case ScreenOrientation::PORTRAIT:
                if(downscaleFactor == 2)
                    method = &preview_portrait2;
                else if(downscaleFactor == 4)
                    method = &preview_portrait4;
                else
                    method = &preview_portrait8;

                std::swap(width, height);
                break;

            default:
            case ScreenOrientation::LANDSCAPE:
                if(downscaleFactor == 2)
                    method = &preview_landscape2;
                else if(downscaleFactor == 4)
                    method = &preview_landscape4;
                else
                    method = &preview_landscape8;
                break;
        }

        Halide::Runtime::Buffer<uint8_t> outputBuffer =
            Halide::Runtime::Buffer<uint8_t>::make_interleaved(width, height, 4);
        
        method(
            inputBufferContext.getHalideBuffer(),
            shadingMapBuffer[0],
            shadingMapBuffer[1],
            shadingMapBuffer[2],
            shadingMapBuffer[3],
            rawBuffer.metadata.asShot[0],
            rawBuffer.metadata.asShot[1],
            rawBuffer.metadata.asShot[2],
            cameraToSrgbBuffer,
            rawBuffer.width,
            rawBuffer.height,
            rawBuffer.rowStride,
            static_cast<int>(rawBuffer.pixelFormat),
            static_cast<int>(cameraMetadata.sensorArrangment),
            blackLevel[0],
            blackLevel[1],
            blackLevel[2],
            blackLevel[3],
            whiteLevel,
            settings.shadows,
            settings.whitePoint,
            TONEMAP_VARIANCE,
            settings.blacks,
            settings.exposure,
            settings.contrast,
            settings.brightness,
            settings.blues,
            settings.greens,
            settings.saturation,
            settings.sharpen0,
            settings.sharpen1,
            settings.pop,
            settings.flipped,
            outputBuffer);

        outputBuffer.device_sync();
        outputBuffer.copy_to_host();

        return outputBuffer;
    }
    
    std::shared_ptr<RawData> ImageProcessor::loadRawImage(const RawImageBuffer& rawBuffer,
                                                          const RawCameraMetadata& cameraMetadata,
                                                          const bool extendEdges,
                                                          const float scalePreview)
    {
        auto whiteLevel = cameraMetadata.getWhiteLevel(rawBuffer.metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(rawBuffer.metadata);

        // Extend the image so it can be downscaled by 'LEVELS' for the denoising step
        int extendX = 0;
        int extendY = 0;

        int halfWidth  = rawBuffer.width / 2;
        int halfHeight = rawBuffer.height / 2;

        if(extendEdges) {
            const int T = pow(2, EXTEND_EDGE_AMOUNT);

            extendX = static_cast<int>(T * ceil(halfWidth / (double) T) - halfWidth);
            extendY = static_cast<int>(T * ceil(halfHeight / (double) T) - halfHeight);
        }
        
        auto rawData = std::make_shared<RawData>();

        NativeBufferContext inputBufferContext(*rawBuffer.data, false);
        
        rawData->previewBuffer  = Halide::Runtime::Buffer<uint8_t>(halfWidth + extendX, halfHeight + extendY);
        rawData->rawBuffer      = Halide::Runtime::Buffer<uint16_t>(halfWidth + extendX, halfHeight + extendY, 4);
        rawData->metadata       = rawBuffer.metadata;
        
        deinterleave_raw(inputBufferContext.getHalideBuffer(),
                         rawBuffer.rowStride,
                         static_cast<int>(rawBuffer.pixelFormat),
                         static_cast<int>(cameraMetadata.sensorArrangment),
                         rawBuffer.width,
                         rawBuffer.height,
                         extendX / 2,
                         extendY / 2,
                         whiteLevel,
                         blackLevel[0],
                         blackLevel[1],
                         blackLevel[2],
                         blackLevel[3],
                         scalePreview,
                         rawData->rawBuffer,
                         rawData->previewBuffer);
                        
        return rawData;
    }

    void ImageProcessor::measureNoise(const RawCameraMetadata& cameraMetadata,
                                      const RawImageBuffer& rawBuffer,
                                      std::vector<float>& outNoise,
                                      std::vector<float>& outSignal,
                                      const int patchSize)
    {
        NativeBufferContext context(*rawBuffer.data, false);

        Halide::Runtime::Buffer<float> noiseBuffer(rawBuffer.width / 2 / patchSize, rawBuffer.height / 2 / patchSize, 4);
        Halide::Runtime::Buffer<float> signalBuffer(rawBuffer.width / 2 / patchSize, rawBuffer.height / 2 / patchSize, 4);
        
        measure_noise(context.getHalideBuffer(),
                      rawBuffer.width,
                      rawBuffer.height,
                      rawBuffer.rowStride,
                      static_cast<int>(rawBuffer.pixelFormat),
                      static_cast<int>(cameraMetadata.sensorArrangment),
                      patchSize,
                      noiseBuffer,
                      signalBuffer);
                
        for(int c = 0; c < 4; c++) {
            cv::Mat noiseImage(noiseBuffer.height(), noiseBuffer.width(), CV_32F, noiseBuffer.data() + c*noiseBuffer.stride(2));
            cv::Mat signalImage(signalBuffer.height(), signalBuffer.width(), CV_32F, signalBuffer.data() + c*signalBuffer.stride(2));
            
            float noise = findMedian(noiseImage);
            float signal = findMedian(signalImage) / (rawBuffer.metadata.iso / 100.0f);
            
            outNoise.push_back(noise);
            outSignal.push_back(signal);
        }
    }

    cv::Mat ImageProcessor::registerImage2(
        const Halide::Runtime::Buffer<uint8_t>& referenceBuffer, const Halide::Runtime::Buffer<uint8_t>& toAlignBuffer)
    {
        Measure measure("registerImage2()");

        static const cv::TermCriteria termCriteria = cv::TermCriteria(cv::TermCriteria::COUNT + cv::TermCriteria::EPS, 50, 0.001f);

        static const float scaleWarpMatrix[] = {
           1,   1,   2,
           1,   1,   2,
           0.5, 0.5, 1 };

        static const cv::Mat s(3, 3, CV_32F, (void*) &scaleWarpMatrix);

        cv::Mat referenceImage(referenceBuffer.height(), referenceBuffer.width(), CV_8U, (void*) referenceBuffer.data());
        cv::Mat toAlignImage(toAlignBuffer.height(), toAlignBuffer.width(), CV_8U, (void*) toAlignBuffer.data());

        const int ALIGN_PYRAMID_LEVELS = 5;
    
        // Create pyramid from reference
        vector<cv::Mat> refPyramid;
        vector<cv::Mat> curPyramid;

        cv::buildPyramid(referenceImage, refPyramid, ALIGN_PYRAMID_LEVELS);
        cv::buildPyramid(toAlignImage, curPyramid, ALIGN_PYRAMID_LEVELS);

        cv::Mat warpMatrix = cv::Mat::eye(3, 3, CV_32F);

        //
        // Align image using the pyramid to speed things up. Skip the original size image and use estimate from
        // second largest image.
        //

        for(int i = (int) curPyramid.size() - 1; i > 0; i--) {
            try {
                cv::findTransformECC(curPyramid[i], refPyramid[i], warpMatrix, cv::MOTION_HOMOGRAPHY, termCriteria);
            }
            catch(cv::Exception& e) {
                return cv::Mat();
            }
            
            if(i > 0)
                warpMatrix = warpMatrix.mul(s);
        }
        
        return warpMatrix;
    }

    cv::Mat ImageProcessor::registerImage(
        const Halide::Runtime::Buffer<uint8_t>& referenceBuffer, const Halide::Runtime::Buffer<uint8_t>& toAlignBuffer)
    {
        //Measure measure("registerImage()");

//        cv::Mat referenceImage(referenceBuffer.height(), referenceBuffer.width(), CV_8U, (void*) referenceBuffer.data());
//        cv::Mat toAlignImage(toAlignBuffer.height(), toAlignBuffer.width(), CV_8U, (void*) toAlignBuffer.data());
//
//        auto detector = cv::ORB::create();
//
//        std::vector<cv::KeyPoint> keypoints1, keypoints2;
//        cv::Mat descriptors1, descriptors2;
//        auto extractor = cv::xfeatures2d::BriefDescriptorExtractor::create();
//
//        detector->detect(referenceImage, keypoints1);
//        detector->detect(toAlignImage, keypoints2);
//
//        extractor->compute(referenceImage, keypoints1, descriptors1);
//        extractor->compute(toAlignImage, keypoints2, descriptors2);
//
//        auto matcher = cv::BFMatcher::create(cv::NORM_HAMMING, false);
//        std::vector< std::vector<cv::DMatch> > knn_matches;
//
//        matcher->knnMatch( descriptors1, descriptors2, knn_matches, 2 );
//
//        // Filter matches using the Lowe's ratio test
//        const float ratioThresh = 0.75f;
//        std::vector<cv::DMatch> goodMatches;
//
//        for (auto& m : knn_matches)
//        {
//            if (m[0].distance < ratioThresh * m[1].distance)
//                goodMatches.push_back(m[0]);
//        }
//
//        std::vector<cv::Point2f> obj;
//        std::vector<cv::Point2f> scene;
//
//        for(auto& m : goodMatches)
//        {
//            obj.push_back( keypoints1[ m.queryIdx ].pt );
//            scene.push_back( keypoints2[ m.trainIdx ].pt );
//        }
//
//        if(obj.size() < 4 || scene.size() < 4) {
//            return cv::Mat();
//        }
//
//        return findHomography( scene, obj, cv::RANSAC );
        
        return cv::Mat();
    }

    cv::Mat ImageProcessor::calcHistogram(const RawCameraMetadata& cameraMetadata,
                                          const RawImageBuffer& buffer,
                                          const bool cumulative,
                                          const int downscale)
    {
        //Measure measure("calcHistogram()");
        const int SCALE = downscale;
        
        const int width = buffer.width/2/SCALE;
        const int height = buffer.height/2/SCALE;

        std::vector<Halide::Runtime::Buffer<float>> shadingMapBuffer =
            BuildShadingMapBuffers(buffer.metadata.shadingMap());

        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;
        
        ImageProcessor::createSrgbMatrix(cameraMetadata,
                                         buffer.metadata,
                                         buffer.metadata.asShot,
                                         cameraWhite,
                                         cameraToPcs,
                                         pcsToSrgb);

        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        Halide::Runtime::Buffer<float> cameraToSrgbBuffer =
            Halide::Runtime::Buffer<float>((float*)cameraToSrgb.data, cameraToSrgb.rows, cameraToSrgb.cols);

        NativeBufferContext inputBufferContext(*buffer.data, false);
        Halide::Runtime::Buffer<uint32_t> histogramBuffer(2u << 7u);
                
        measure_image(inputBufferContext.getHalideBuffer(),
                      buffer.rowStride,
                      (int)buffer.pixelFormat,
                      (int)cameraMetadata.sensorArrangment,
                      shadingMapBuffer[0],
                      shadingMapBuffer[1],
                      shadingMapBuffer[2],
                      shadingMapBuffer[3],
                      SCALE,
                      SCALE,
                      buffer.width,
                      buffer.height,
                      cameraMetadata.getBlackLevel()[0],
                      cameraMetadata.getBlackLevel()[1],
                      cameraMetadata.getBlackLevel()[2],
                      cameraMetadata.getBlackLevel()[3],
                      cameraMetadata.getWhiteLevel(),
                      buffer.metadata.asShot[0],
                      buffer.metadata.asShot[1],
                      buffer.metadata.asShot[2],
                      cameraToSrgbBuffer,
                      histogramBuffer);
        
        //

        cv::Mat histogram(histogramBuffer.height(), histogramBuffer.width(), CV_32S, histogramBuffer.data());
        
        histogram.convertTo(histogram, CV_32F);
        
        if(cumulative) {
            for(int i = 1; i < histogram.cols; i++) {
                histogram.at<float>(i) += histogram.at<float>(i - 1);
            }
            
            histogram /= histogram.at<float>(histogram.cols - 1);
        }
        else {
            for(int i = 0; i < histogram.cols; i++) {
                histogram.at<float>(i) /= (width*height);
            }
        }
                    
        return histogram;
    }

    void ImageProcessor::process(RawContainer& rawContainer, const std::string& outputPath, const ImageProcessorProgress& progressListener)
    {
        cv::ocl::setUseOpenCL(false);
        
        
        // If this is a HDR capture then find the underexposed images.
        std::vector<std::shared_ptr<RawImageBuffer>> underexposedImages;
        
        // Started
        progressListener.onProgressUpdate(0);

        // Remove all underexposed images
        if(rawContainer.isHdr()) {
            auto refEv = getMinEv(rawContainer);
            
            for(const auto& frameName : rawContainer.getFrames()) {
                auto frame = rawContainer.getFrame(frameName);
                auto ev = calcEv(rawContainer.getCameraMetadata(), frame->metadata);
                        
                if(ev - refEv > 1.0f) {
                    // Load the frame since we intend to remove it from the container
                    auto raw = rawContainer.loadFrame(frameName);
                    if(!raw) {
                        logger::log("Invalid frame " + frameName);
                        continue;
                    }

                    underexposedImages.push_back(raw);
                    
                    rawContainer.removeFrame(frameName);
                }
            }
        }
        
        // Load reference image.
        if(rawContainer.getFrames().empty()) {
            progressListener.onError("No frames found");
            progressListener.onCompleted();
            return;
        }

        // Use oldest frame as reference (TODO: Pick sharpest)
        auto referenceFrame = rawContainer.getFrames()[0];
        auto referenceRawBuffer = rawContainer.loadFrame(referenceFrame);

        if(!referenceRawBuffer) {
            progressListener.onError("Invalid reference frames");
            progressListener.onCompleted();
            return;
        }

        // Remove the reference
        rawContainer.removeFrame(referenceFrame);

        auto referenceBayer = loadRawImage(*referenceRawBuffer, rawContainer.getCameraMetadata());
        PostProcessSettings settings = rawContainer.getPostProcessSettings();
        
        // Estimate shadows if not set
        if(settings.shadows < 0) {
            float ev = calcEv(rawContainer.getCameraMetadata(), referenceRawBuffer->metadata);
            float keyValue = getShadowKeyValue(ev, settings.captureMode == "NIGHT");
            
            cv::Mat histogram = calcHistogram(rawContainer.getCameraMetadata(), *referenceRawBuffer, false, 4);
                        
            settings.shadows = estimateShadows(histogram, keyValue);
        }
        
        if(settings.blacks < 0 || settings.whitePoint < 0) {
            estimateBlackWhitePoint(*referenceRawBuffer, rawContainer.getCameraMetadata(), settings, settings.blacks, settings.whitePoint);
        }
                
        //
        // Save preview
        //
        
        Halide::Runtime::Buffer<uint8_t> preview;
        PostProcessSettings previewSettings = settings;
        
        preview = createPreview(*referenceRawBuffer, 2, rawContainer.getCameraMetadata(), previewSettings);
        
        std::string basePath, filename;

        cv::Mat previewImage(preview.height(), preview.width(), CV_8UC4, preview.data());
                
        util::GetBasePath(outputPath, basePath, filename);
        std::string previewPath = basePath + "/PREVIEW_" + filename;
        
        cv::cvtColor(previewImage, previewImage, cv::COLOR_RGBA2BGR);
        cv::imwrite(previewPath, previewImage);
        
        // Parse the returned metadata
        std::string metadataJson = progressListener.onPreviewSaved(previewPath);
        previewImage.release();

        //
        // HDR
        //
        
        shared_ptr<HdrMetadata> hdrMetadata;
  
        if(!underexposedImages.empty()){
            hdrMetadata = prepareHdr(rawContainer.getCameraMetadata(),
                       settings,
                       *referenceRawBuffer,
                       *underexposedImages[0]);
        }
        
        underexposedImages.clear();
        
        //
        // Denoise
        //
        
        ImageProgressHelper progressHelper(progressListener, static_cast<int>(rawContainer.getFrames().size()), 0);
        
        std::vector<Halide::Runtime::Buffer<uint16_t>> denoiseOutput;
        float noise = 0.0f;
        
        denoiseOutput = denoise(*referenceRawBuffer, *referenceBayer, rawContainer, &noise, progressHelper);
        
        // Release RAW data
        referenceRawBuffer->data.reset();
        referenceBayer = nullptr;

        progressHelper.denoiseCompleted();
                
        //
        // Post process
        //
        
        const int rawWidth  = referenceRawBuffer->width / 2;
        const int rawHeight = referenceRawBuffer->height / 2;

        const int T = pow(2, EXTEND_EDGE_AMOUNT);
        
        const int offsetX = static_cast<int>(T * ceil(rawWidth / (double) T) - rawWidth);
        const int offsetY = static_cast<int>(T * ceil(rawHeight / (double) T) - rawHeight);

        // Check if we should write a DNG file
        if(rawContainer.getPostProcessSettings().dng) {
            std::vector<cv::Mat> rawChannels;
            rawChannels.reserve(4);

            for(int i = 0; i < 4; i++) {
                rawChannels.emplace_back(denoiseOutput[i].height(), denoiseOutput[i].width(), CV_16U, denoiseOutput[i].data());
            }

            cv::Mat rawImage = util::BuildRawImage(rawChannels, offsetX, offsetY);
            
            size_t extensionStartIdx = outputPath.find_last_of('.');
            std::string rawOutputPath;
            
            if(extensionStartIdx != std::string::npos) {
                rawOutputPath = outputPath.substr(0, extensionStartIdx);
            }
            else {
                rawOutputPath = outputPath;
            }
            
            // Update the black/white levels before writing DNG
            auto metadata = rawContainer.getCameraMetadata();
            auto frameMetadata = referenceRawBuffer->metadata;
            
            metadata.updateBayerOffsets( { 0, 0, 0, 0 }, EXPANDED_RANGE);
            
            frameMetadata.dynamicWhiteLevel = metadata.getWhiteLevel();
            frameMetadata.dynamicBlackLevel = metadata.getBlackLevel();
                        
            std::string dngFile = rawOutputPath + ".dng";
            
            try {
                util::WriteDng(rawImage, metadata, frameMetadata, frameMetadata.screenOrientation, true, true, dngFile);
            }
            catch(std::runtime_error& e) {
            }
        }
        
        cv::Mat outputImage = postProcess(
            denoiseOutput,
            hdrMetadata,
            offsetX,
            offsetY,
            noise,
            referenceRawBuffer->metadata,
            rawContainer.getCameraMetadata(),
            settings);
        
        progressHelper.postProcessCompleted();
         
        // Write image
        std::vector<int> writeParams = { cv::IMWRITE_JPEG_QUALITY, rawContainer.getPostProcessSettings().jpegQuality };
        cv::imwrite(outputPath, outputImage, writeParams);

        // Create thumbnail
        cv::Mat thumbnail;

        int width = 320;
        int height = (int) std::lround((outputImage.rows / (double) outputImage.cols) * width);

        cv::resize(outputImage, thumbnail, cv::Size(width, height));

        // Add exif data to the output image
        auto exifMetadata = referenceRawBuffer->metadata;

        addExifMetadata(exifMetadata,
                        thumbnail,
                        rawContainer.getCameraMetadata(),
                        rawContainer.getPostProcessSettings(),
                        outputPath);
        
        progressHelper.imageSaved();
    }

    void ImageProcessor::process(const std::string& inputPath,
                                 const std::string& outputPath,
                                 const ImageProcessorProgress& progressListener)
    {
        Measure measure("process()");

        // Open RAW container
        auto container = RawContainer::Open(inputPath);

        if(container->getFrames().empty()) {
            progressListener.onError("No frames found");
            return;
        }
        
        process(*container, outputPath, progressListener);
    }

    float ImageProcessor::adjustShadowsForFaces(cv::Mat input, PreviewMetadata& metadata) {
        return 1.0f;
                
//        if(metadata.faces.empty())
//            return 1.0f;
//
//        cv::Mat gray;
//        cv::cvtColor(input, gray, cv::COLOR_BGR2GRAY);
//
//        float L = 0;
//        float n = 0;
//
//        for(auto f : metadata.faces) {
//            float p = f.area() / (input.cols*input.rows);
//            // Ignore faces which are too small
//            if(p >= 0.00083f) {
//                auto m = cv::mean(gray(f & cv::Rect(0, 0, input.cols, input.rows)));
//
//                L += m[0];
//                n += 1;
//            }
//        }
//
//        if(n <= 0)
//            return 1;
//
//        L = L / n;
//        return std::min(4.0f, std::max(1.0f, 128.0f / L));
    }
    
    void ImageProcessor::addExifMetadata(const RawImageMetadata& metadata,
                                         const cv::Mat& thumbnail,
                                         const RawCameraMetadata& cameraMetadata,
                                         const PostProcessSettings& settings,
                                         const std::string& inputOutput)
    {
        auto image = Exiv2::ImageFactory::open(inputOutput);
        if(image.get() == nullptr)
            return;
        
        image->readMetadata();
        
        Exiv2::ExifData& exifData = image->exifData();
        
        // sRGB color space
        exifData["Exif.Photo.ColorSpace"]       = uint16_t(1);
        
        // Capture settings
        exifData["Exif.Photo.ISOSpeedRatings"]  = uint16_t(metadata.iso);
        exifData["Exif.Photo.ExposureTime"]     = Exiv2::floatToRationalCast(metadata.exposureTime / ((float) 1e9));
        
        switch(metadata.screenOrientation)
        {
            default:
            case ScreenOrientation::LANDSCAPE:
                exifData["Exif.Image.Orientation"] = settings.flipped ? uint16_t(2) : uint16_t(1);
                break;
                
            case ScreenOrientation::PORTRAIT:
                exifData["Exif.Image.Orientation"] = settings.flipped ? uint16_t(5) : uint16_t(6);
                break;
                                
            case ScreenOrientation::REVERSE_LANDSCAPE:
                exifData["Exif.Image.Orientation"] = settings.flipped ? uint16_t(4) : uint16_t(3);
                break;
                
            case ScreenOrientation::REVERSE_PORTRAIT:
                exifData["Exif.Image.Orientation"] = settings.flipped ? uint16_t(7) : uint16_t(8);
                break;
        }
                
        if(!cameraMetadata.apertures.empty())
            exifData["Exif.Photo.ApertureValue"] = Exiv2::floatToRationalCast(cameraMetadata.apertures[0]);

        if(!cameraMetadata.focalLengths.empty())
            exifData["Exif.Photo.FocalLength"] = Exiv2::floatToRationalCast(cameraMetadata.focalLengths[0]);
        
        // Misc bits
        exifData["Exif.Photo.LensModel"]   = "Erebus RAW";
        exifData["Exif.Photo.LensMake"]    = "Erebus RAW";
        
        exifData["Exif.Photo.SceneType"]    = uint8_t(1);
        exifData["Exif.Image.XResolution"]  = Exiv2::Rational(72, 1);
        exifData["Exif.Image.YResolution"]  = Exiv2::Rational(72, 1);
        exifData["Exif.Photo.WhiteBalance"] = uint8_t(0);
        
        // Store GPS coords
        if(!settings.gpsTime.empty()) {
            exifData["Exif.GPSInfo.GPSProcessingMethod"]    = "65 83 67 73 73 0 0 0 72 89 66 82 73 68 45 70 73 88"; // ASCII HYBRID-FIX
            exifData["Exif.GPSInfo.GPSVersionID"]           = "2 2 0 0";
            exifData["Exif.GPSInfo.GPSMapDatum"]            = "WGS-84";
            
            exifData["Exif.GPSInfo.GPSLatitude"]            = toExifString(settings.gpsLatitude, true, true);
            exifData["Exif.GPSInfo.GPSLatitudeRef"]         = settings.gpsLatitude > 0 ? "N" : "S";

            exifData["Exif.GPSInfo.GPSLongitude"]           = toExifString(settings.gpsLongitude, true, false);
            exifData["Exif.GPSInfo.GPSLongitudeRef"]        = settings.gpsLongitude > 0 ? "E" : "W";
            
            exifData["Exif.GPSInfo.GPSAltitude"]            = toExifString(settings.gpsAltitude);
            exifData["Exif.GPSInfo.GPSAltitudeRef"]         = settings.gpsAltitude < 0.0 ? "1" : "0";
            
            exifData["Exif.Image.GPSTag"]                   = 4908;
        }
        
        // Set thumbnail
        if(!thumbnail.empty()) {
            Exiv2::ExifThumb exifThumb(exifData);
            std::vector<uint8_t> thumbnailBuffer;
            
            cv::imencode(".jpg", thumbnail, thumbnailBuffer);
            
            exifThumb.setJpegThumbnail(thumbnailBuffer.data(), thumbnailBuffer.size());
        }
        
        image->writeMetadata();
    }

    double ImageProcessor::measureSharpness(const RawCameraMetadata& cameraMetadata, const RawImageBuffer& rawBuffer) {
        //Measure measure("measureSharpness()");
        
        int halfWidth  = rawBuffer.width / 2;
        int halfHeight = rawBuffer.height / 2;

        NativeBufferContext inputBufferContext(*rawBuffer.data, false);
        Halide::Runtime::Buffer<uint16_t> outputBuffer(halfWidth, halfHeight);
                
        generate_edges(inputBufferContext.getHalideBuffer(),
                       rawBuffer.rowStride,
                       static_cast<int>(rawBuffer.pixelFormat),
                       static_cast<int>(cameraMetadata.sensorArrangment),
                       rawBuffer.width,
                       rawBuffer.height,
                       outputBuffer);
        
        outputBuffer.device_sync();
        outputBuffer.copy_to_host();
        
        cv::Mat output(outputBuffer.height(), outputBuffer.width(), CV_16U, outputBuffer.data());
        
        cv::Scalar m, stddev;
        cv::meanStdDev(output, m, stddev);
        
        return m[0];
    }

    std::vector<Halide::Runtime::Buffer<uint16_t>> ImageProcessor::denoise(
        std::shared_ptr<RawImageBuffer> referenceRawBuffer,
        std::vector<std::shared_ptr<RawImageBuffer>> buffers,
        const std::vector<float>& denoiseWeights,
        const RawCameraMetadata& cameraMetadata)
    {
        const int patchSize = 16;
        std::vector<float> noise, signal;

        // Measure noise in reference
        measureNoise(cameraMetadata, *referenceRawBuffer, noise, signal, patchSize);

        auto reference = loadRawImage(*referenceRawBuffer, cameraMetadata, true);
                
        cv::Mat referenceFlowImage(reference->previewBuffer.height(), reference->previewBuffer.width(), CV_8U, reference->previewBuffer.data());
        
        Halide::Runtime::Buffer<float> fuseOutput(reference->rawBuffer.width(), reference->rawBuffer.height(), 4);
        Halide::Runtime::Buffer<float> thresholdBuffer(&noise[0], 4);
        
        fuseOutput.fill(0);
        
        float w = 1.0f / (2.0f*sqrt(2.0f));

        for(int i = 0; i < buffers.size(); i++) {
            auto current = loadRawImage(*buffers[i], cameraMetadata, true);
            
            cv::Mat flow;
            cv::Mat currentFlowImage(current->previewBuffer.height(),
                                     current->previewBuffer.width(),
                                     CV_8U,
                                     current->previewBuffer.data());
            
            cv::Ptr<cv::DISOpticalFlow> opticalFlow =
                cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_ULTRAFAST);
                                
            opticalFlow->setPatchSize(patchSize);
            opticalFlow->setPatchStride(patchSize/2);
            opticalFlow->setGradientDescentIterations(16);
            opticalFlow->setUseMeanNormalization(true);
            opticalFlow->setUseSpatialPropagation(true);
            
            opticalFlow->calc(referenceFlowImage, currentFlowImage, flow);
            
            Halide::Runtime::Buffer<float> flowBuffer =
                Halide::Runtime::Buffer<float>::make_interleaved((float*) flow.data, flow.cols, flow.rows, 2);
            
            auto flowMean = cv::mean(flow);
            
            fuse_denoise_7x7(
                reference->rawBuffer,
                current->rawBuffer,
                fuseOutput,
                flowBuffer,
                thresholdBuffer,
                reference->rawBuffer.width(),
                reference->rawBuffer.height(),
                w,
                4.0f,
                flowMean[0],
                flowMean[1],
                fuseOutput);
        }
        
        const int width = reference->rawBuffer.width();
        const int height = reference->rawBuffer.height();

        Halide::Runtime::Buffer<uint16_t> denoiseInput(width, height, 4);
        
        auto whiteLevel = cameraMetadata.getWhiteLevel(reference->metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(reference->metadata);

        if(buffers.empty())
            denoiseInput.for_each_element([&](int x, int y, int c) {
                float p = reference->rawBuffer(x, y, c) - blackLevel[c];
                float s = EXPANDED_RANGE / (float) (whiteLevel-blackLevel[c]);
                
                denoiseInput(x, y, c) = static_cast<uint16_t>( (std::max)(0.0f, (std::min)(p * s + 0.5f, (float) EXPANDED_RANGE) )) ;
            });
        else {
            const float n = static_cast<float>(buffers.size());

            denoiseInput.for_each_element([&](int x, int y, int c) {
                float p = fuseOutput(x, y, c) / n - blackLevel[c];
                float s = EXPANDED_RANGE / (float) (whiteLevel-blackLevel[c]);
                
                denoiseInput(x, y, c) = static_cast<uint16_t>( (std::max)(0.0f, (std::min)(p * s + 0.5f, (float) EXPANDED_RANGE) ) ) ;
            });
        }
        
        // Don't need this anymore
        reference->rawBuffer = Halide::Runtime::Buffer<uint16_t>();

        //
        // Spatial denoising
        //

        std::vector<Halide::Runtime::Buffer<uint16_t>> denoiseOutput;
        std::vector<float> weights = denoiseWeights;
        
        auto wavelet = createWaveletBuffers(denoiseInput.width(), denoiseInput.height());
        auto weightsBuffer = Halide::Runtime::Buffer<float>(&weights[0], WAVELET_LEVELS);

        for(int c = 0; c < 4; c++) {
            forward_transform(denoiseInput,
                              denoiseInput.width(),
                              denoiseInput.height(),
                              c,
                              wavelet[0],
                              wavelet[1],
                              wavelet[2],
                              wavelet[3]);

            int offset = wavelet[0].stride(2);

            cv::Mat hh(wavelet[0].height(), wavelet[0].width(), CV_32F, wavelet[0].data() + offset*7);
            
            float noiseSigma = estimateNoise(hh);
            
            Halide::Runtime::Buffer<uint16_t> outputBuffer(width, height);

            inverse_transform(wavelet[0],
                              wavelet[1],
                              wavelet[2],
                              wavelet[3],
                              noiseSigma,
                              false,
                              weightsBuffer,
                              outputBuffer);

            denoiseOutput.push_back(outputBuffer);
        }
        
        return denoiseOutput;
    }

    Halide::Runtime::Buffer<float> ImageProcessor::denoise(
        std::shared_ptr<RawImageBuffer> referenceRawBuffer,
        std::vector<std::shared_ptr<RawImageBuffer>> buffers,
        const RawCameraMetadata& cameraMetadata)
    {
        const int patchSize = 16;
        std::vector<float> noise, signal;

        // Measure noise in reference
        measureNoise(cameraMetadata, *referenceRawBuffer, noise, signal, patchSize);

        auto reference = loadRawImage(*referenceRawBuffer, cameraMetadata, true);
                
        cv::Mat referenceFlowImage(reference->previewBuffer.height(), reference->previewBuffer.width(), CV_8U, reference->previewBuffer.data());
        
        Halide::Runtime::Buffer<float> fuseOutput(reference->rawBuffer.width(), reference->rawBuffer.height(), 4);
        Halide::Runtime::Buffer<float> thresholdBuffer(&noise[0], 4);
        
        fuseOutput.fill(0);
        
        float w = 1.0f / (2.0f*sqrt(2.0f));

        for(int i = 0; i < buffers.size(); i++) {
            auto current = loadRawImage(*buffers[i], cameraMetadata, true);
            
            cv::Mat flow;
            cv::Mat currentFlowImage(current->previewBuffer.height(),
                                     current->previewBuffer.width(),
                                     CV_8U,
                                     current->previewBuffer.data());
            
            cv::Ptr<cv::DISOpticalFlow> opticalFlow =
                cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_ULTRAFAST);
                                
            opticalFlow->setPatchSize(patchSize);
            opticalFlow->setPatchStride(patchSize/2);
            opticalFlow->setGradientDescentIterations(16);
            opticalFlow->setUseMeanNormalization(true);
            opticalFlow->setUseSpatialPropagation(true);
            
            opticalFlow->calc(referenceFlowImage, currentFlowImage, flow);
            
            Halide::Runtime::Buffer<float> flowBuffer =
                Halide::Runtime::Buffer<float>::make_interleaved((float*) flow.data, flow.cols, flow.rows, 2);
            
            auto flowMean = cv::mean(flow);
            
            fuse_denoise_7x7(
                reference->rawBuffer,
                current->rawBuffer,
                fuseOutput,
                flowBuffer,
                thresholdBuffer,
                reference->rawBuffer.width(),
                reference->rawBuffer.height(),
                w,
                4.0f,
                flowMean[0],
                flowMean[1],
                fuseOutput);
        }
        
        return fuseOutput;
    }

    std::vector<Halide::Runtime::Buffer<uint16_t>> ImageProcessor::denoise(
        RawImageBuffer& referenceRawBuffer,
        RawData& reference,
        RawContainer& rawContainer,
        float* outNoise,
        ImageProgressHelper& progressHelper)
    {
        Measure measure("denoise()");
        
        auto whiteLevel = rawContainer.getCameraMetadata().getWhiteLevel(reference.metadata);
        const auto& blackLevel = rawContainer.getCameraMetadata().getBlackLevel(reference.metadata);

        //
        // Measure noise
        //
        
        int ev = (int) (0.5f + calcEv(rawContainer.getCameraMetadata(), referenceRawBuffer.metadata));
        int patchSize = ev < 8 ? 16 : 8;
        
        std::vector<float> noise, signal;
        
        measureNoise(rawContainer.getCameraMetadata(), referenceRawBuffer, noise, signal, patchSize);
        
        float signalAverage = std::accumulate(signal.begin(), signal.end(), 0.0f) / signal.size();
        signalAverage /= whiteLevel;
        
        Halide::Runtime::Buffer<float> thresholdBuffer(&noise[0], 4);

        //
        // Init
        //
                
        std::vector<Halide::Runtime::Buffer<uint16_t>> result;
        
        cv::Mat referenceFlowImage(reference.previewBuffer.height(), reference.previewBuffer.width(), CV_8U, reference.previewBuffer.data());
        Halide::Runtime::Buffer<float> fuseOutput(reference.rawBuffer.width(), reference.rawBuffer.height(), 4);
        
        fuseOutput.fill(0);
                
        auto processFrames = rawContainer.getFrames();
        auto it = processFrames.begin();

        float w = 1.0f/(2.0f*sqrt(2.0f));
        auto method = &fuse_denoise_3x3;
        
        if(signalAverage < 0.02f) {
            method = &fuse_denoise_7x7;
        }
        else if(signalAverage < 0.04f) {
            method = &fuse_denoise_5x5;
        }
        else {
            method = &fuse_denoise_3x3;
        }
        
        //
        // Fuse
        //
        
        while(it != processFrames.end()) {
            auto frame = rawContainer.loadFrame(*it);
            auto current = loadRawImage(*frame, rawContainer.getCameraMetadata());
            
            cv::Mat flow;
            cv::Mat currentFlowImage(current->previewBuffer.height(),
                                     current->previewBuffer.width(),
                                     CV_8U,
                                     current->previewBuffer.data());
            
            cv::Ptr<cv::DISOpticalFlow> opticalFlow =
                cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_ULTRAFAST);
                                
            opticalFlow->setPatchSize(patchSize);
            opticalFlow->setPatchStride(patchSize/2);
            opticalFlow->setGradientDescentIterations(16);
            opticalFlow->setUseMeanNormalization(true);
            opticalFlow->setUseSpatialPropagation(true);
            
            opticalFlow->calc(referenceFlowImage, currentFlowImage, flow);
            
            Halide::Runtime::Buffer<float> flowBuffer =
                Halide::Runtime::Buffer<float>::make_interleaved((float*) flow.data, flow.cols, flow.rows, 2);
            
            auto flowMean = cv::mean(flow);
            
            method(
                reference.rawBuffer,
                current->rawBuffer,
                fuseOutput,
                flowBuffer,
                thresholdBuffer,
                reference.rawBuffer.width(),
                reference.rawBuffer.height(),
                w,
                4.0f,
                flowMean[0],
                flowMean[1],
                fuseOutput);
            
            progressHelper.nextFusedImage();

            frame->data->release();
            
            ++it;
        }
                
        const int width = reference.rawBuffer.width();
        const int height = reference.rawBuffer.height();

        Halide::Runtime::Buffer<uint16_t> denoiseInput(width, height, 4);
        
        if(processFrames.size() <= 1)
            denoiseInput.for_each_element([&](int x, int y, int c) {
                float p = reference.rawBuffer(x, y, c) - blackLevel[c];
                float s = EXPANDED_RANGE / (float) (whiteLevel-blackLevel[c]);
                
                denoiseInput(x, y, c) = static_cast<uint16_t>( (std::max)(0.0f, (std::min)(p * s + 0.5f, (float) EXPANDED_RANGE) )) ;
            });
        else {
            const float n = (float) processFrames.size();

            denoiseInput.for_each_element([&](int x, int y, int c) {
                float p = fuseOutput(x, y, c) / n - blackLevel[c];
                float s = EXPANDED_RANGE / (float) (whiteLevel-blackLevel[c]);
                
                denoiseInput(x, y, c) = static_cast<uint16_t>( (std::max)(0.0f, (std::min)(p * s + 0.5f, (float) EXPANDED_RANGE) ) ) ;
            });
        }

        //
        // Spatial denoising
        //

        std::vector<Halide::Runtime::Buffer<uint16_t>> denoiseOutput;
        
        auto wavelet = createWaveletBuffers(denoiseInput.width(), denoiseInput.height());

        std::vector<float> normalisedNoise;
        std::vector<float> weights;
        
        // Auto
        if(rawContainer.getPostProcessSettings().spatialDenoiseLevel < 0) {
            weights = estimateDenoiseWeights(signalAverage);
        }
        // Off
        else if(rawContainer.getPostProcessSettings().spatialDenoiseLevel == 0) {
            weights = { 0, 0, 0, 0 };
        }
        // Chosen value
        else {
            int i = rawContainer.getPostProcessSettings().spatialDenoiseLevel;
            
            i = (std::min)(i, (int) (WEIGHTS.size() - 1));
            i = (std::max)(i, 0);
            
            // Weights are in reverse order
            weights = WEIGHTS[WEIGHTS.size() - i];
        }
        
        auto weightsBuffer = Halide::Runtime::Buffer<float>(&weights[0], WAVELET_LEVELS);

        for(int c = 0; c < 4; c++) {
            forward_transform(denoiseInput,
                              denoiseInput.width(),
                              denoiseInput.height(),
                              c,
                              wavelet[0],
                              wavelet[1],
                              wavelet[2],
                              wavelet[3]);

            int offset = wavelet[0].stride(2);

            cv::Mat ll(wavelet[0].height(), wavelet[0].width(), CV_32F, wavelet[0].data() + 4);
            cv::Mat hh(wavelet[0].height(), wavelet[0].width(), CV_32F, wavelet[0].data() + offset*7);
            
            float noiseSigma = estimateNoise(hh);
            float n = noiseSigma / (1e-5f + cv::mean(ll)[0]);
        
            normalisedNoise.push_back(n);
            
            Halide::Runtime::Buffer<uint16_t> outputBuffer(width, height);

            inverse_transform(wavelet[0],
                              wavelet[1],
                              wavelet[2],
                              wavelet[3],
                              noiseSigma,
                              false,
                              weightsBuffer,
                              outputBuffer);

            denoiseOutput.push_back(outputBuffer);
        }
                
        *outNoise = *std::max_element(normalisedNoise.begin(), normalisedNoise.end());
        
        return denoiseOutput;
    }

    float ImageProcessor::testAlignment(std::shared_ptr<RawData> refImage,
                                        std::shared_ptr<RawData> underexposedImage,
                                        const RawCameraMetadata& cameraMetadata,
                                        cv::Mat warpMatrix,
                                        float exposureScale) {
        Measure measure("testAlignment()");

        return 0;
    }

    std::shared_ptr<HdrMetadata> ImageProcessor::prepareHdr(const RawCameraMetadata& cameraMetadata,
                                                            const PostProcessSettings& settings,
                                                            const RawImageBuffer& reference,
                                                            const RawImageBuffer& underexposed)
    {
        Measure measure("prepareHdr()");
        
        // Match exposures
        float exposureScale;
                        
        auto a = calcEv(cameraMetadata, reference.metadata);
        auto b = calcEv(cameraMetadata, underexposed.metadata);

        exposureScale = std::pow(2.0f, std::abs(b - a));
        
        auto whiteLevel = cameraMetadata.getWhiteLevel(underexposed.metadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(underexposed.metadata);

        //
        // Register images
        //
        
        const bool extendEdges = true;

        auto refImage = loadRawImage(reference, cameraMetadata, extendEdges, 1.0);
        auto underexposedImage = loadRawImage(underexposed, cameraMetadata, extendEdges, exposureScale);

        // Try to register the image two different ways
        auto warpMatrix = registerImage2(refImage->previewBuffer, underexposedImage->previewBuffer);
        
        if(warpMatrix.empty())
            return nullptr;

        warpMatrix = warpMatrix.inv();
        warpMatrix.convertTo(warpMatrix, CV_32F);

        //
        // Test aligment
        //
        
        Halide::Runtime::Buffer<uint8_t> ghostMapBuffer(refImage->rawBuffer.width(), refImage->rawBuffer.height());
        Halide::Runtime::Buffer<uint8_t> maskBuffer(refImage->rawBuffer.width(), refImage->rawBuffer.height());
        
        Halide::Runtime::Buffer<float> warpBuffer = ToHalideBuffer<float>(warpMatrix);

        hdr_mask(refImage->rawBuffer,
                 underexposedImage->rawBuffer,
                 warpBuffer,
                 blackLevel[0],
                 blackLevel[1],
                 blackLevel[2],
                 blackLevel[3],
                 whiteLevel,
                 1.0f,
                 exposureScale,
                 16.0f,
                 ghostMapBuffer,
                 maskBuffer);

        // Calculate error
        cv::Mat ghostMap(ghostMapBuffer.height(), ghostMapBuffer.width(), CV_8U, ghostMapBuffer.data());
        cv::Mat mask(maskBuffer.height(), maskBuffer.width(), CV_8U, maskBuffer.data());
        
        auto trimmedGhostMap = ghostMap(cv::Rect(32, 32, ghostMap.cols - 64, ghostMap.rows - 64));
        
        float error = cv::mean(trimmedGhostMap)[0];
        logger::log("HDR error: " + std::to_string(error));
        
        if(error > MAX_HDR_ERROR)
            return nullptr;

        // Scale mask to match output
        cv::resize(mask, mask, cv::Size(underexposedImage->rawBuffer.width()*2, underexposedImage->rawBuffer.height()*2));

        //
        // Create the underexposed image
        //
        
        cv::Mat cameraToPcs;
        cv::Mat pcsToSrgb;
        cv::Vec3f cameraWhite;

        if(settings.temperature > 0 || settings.tint > 0) {
            Temperature t(settings.temperature, settings.tint);

            createSrgbMatrix(cameraMetadata, underexposed.metadata, t, cameraWhite, cameraToPcs, pcsToSrgb);
        }
        else {
            createSrgbMatrix(cameraMetadata, underexposed.metadata, underexposed.metadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        }
        
        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;

        // Get shading map
        std::vector<Halide::Runtime::Buffer<float>> shadingMapBuffer =
            BuildShadingMapBuffers(underexposed.metadata.shadingMap());

        Halide::Runtime::Buffer<float> colorTransformBuffer = ToHalideBuffer<float>(cameraToSrgb);
        Halide::Runtime::Buffer<uint16_t> outputBuffer(underexposedImage->rawBuffer.width()*2, underexposedImage->rawBuffer.height()*2, 3);
        
        linear_image(underexposedImage->rawBuffer,
                     warpBuffer,
                     shadingMapBuffer[0],
                     shadingMapBuffer[1],
                     shadingMapBuffer[2],
                     shadingMapBuffer[3],
                     cameraWhite[0],
                     cameraWhite[1],
                     cameraWhite[2],
                     colorTransformBuffer,
                     underexposedImage->rawBuffer.width(),
                     underexposedImage->rawBuffer.height(),
                     static_cast<int>(cameraMetadata.sensorArrangment),
                     blackLevel[0],
                     blackLevel[1],
                     blackLevel[2],
                     blackLevel[3],
                     whiteLevel,
                     EXPANDED_RANGE,
                     outputBuffer);
        
        //
        // Shift image to the right if we've underexposed too much
        //

//        cv::Mat RGB[3];
//
//        RGB[0] = cv::Mat(outputBuffer.height(), outputBuffer.width(), CV_16U, outputBuffer.data() + 0*outputBuffer.stride(2));
//        RGB[1] = cv::Mat(outputBuffer.height(), outputBuffer.width(), CV_16U, outputBuffer.data() + 1*outputBuffer.stride(2));
//        RGB[2] = cv::Mat(outputBuffer.height(), outputBuffer.width(), CV_16U, outputBuffer.data() + 2*outputBuffer.stride(2));
//
//        const vector<int> histBins      = { 1024 };
//        const vector<float> histRange   = { 0, 65536 };
//        const vector<int> channels      = { 0 };
//
//        int p[3] = { 0, 0, 0 };
//
//        for(int c = 0; c < 3; c++) {
//            const vector<cv::Mat> inputImages = { RGB[c] };
//            cv::Mat histogram;
//
//            cv::calcHist(inputImages, channels, cv::Mat(), histogram, histBins, histRange);
//
//            histogram /= (outputBuffer.width()*outputBuffer.height());
//
//            float sum = 0;
//
//            for(int x = histogram.rows - 1; x >= 0; x--) {
//                if( sum > 1e-5f )
//                    break;
//
//                p[c] = x + 1;
//                sum += histogram.at<float>(x);
//            }
//        }
        
        //
        // Return HDR metadata
        //
        
        auto hdrMetadata = std::make_shared<HdrMetadata>();
        
        hdrMetadata->exposureScale  = exposureScale;
        hdrMetadata->hdrInput       = outputBuffer;
        hdrMetadata->hdrMask        = ToHalideBuffer<uint8_t>(mask).copy();
        hdrMetadata->error          = 0;
        hdrMetadata->gain           = 1;//1024.0f / (std::max)(p[2], (std::max)(p[0], p[1]));
        
        return hdrMetadata;
    }

    std::vector<cv::Rect2f> ImageProcessor::detectFaces(const RawImageBuffer& buffer, const RawCameraMetadata& cameraMetadata) {
        Measure measure("detectFaces()");
        
        std::vector<cv::Rect2f> result;
        
//        NativeBufferContext inputBufferContext(*buffer.data, false);
//        Halide::Runtime::Buffer<uint8_t> output;
//
//        int scale = 4;
//
//        if(buffer.metadata.screenOrientation == ScreenOrientation::LANDSCAPE ||
//           buffer.metadata.screenOrientation == ScreenOrientation::REVERSE_LANDSCAPE)
//        {
//            output = Halide::Runtime::Buffer<uint8_t>(buffer.width/scale, buffer.height/scale);
//        }
//        else {
//            output = Halide::Runtime::Buffer<uint8_t>(buffer.height/scale, buffer.width/scale);
//        }
//
//        int rotation = 0;
//        switch(buffer.metadata.screenOrientation) {
//            case ScreenOrientation::PORTRAIT:
//                rotation = -90;
//                break;
//            case ScreenOrientation::REVERSE_PORTRAIT:
//                rotation = 90;
//                break;
//            case ScreenOrientation::REVERSE_LANDSCAPE:
//                rotation = 180;
//                break;
//
//            default:
//            case ScreenOrientation::LANDSCAPE:
//                rotation = 0;
//        }
//
//        fast_preview(inputBufferContext.getHalideBuffer(),
//                     buffer.rowStride,
//                     static_cast<int>(buffer.pixelFormat),
//                     static_cast<int>(cameraMetadata.sensorArrangment),
//                     buffer.width/scale,
//                     buffer.height/scale,
//                     rotation,
//                     scale/2,
//                     scale/2,
//                     cameraMetadata.whiteLevel,
//                     cameraMetadata.blackLevel[0],
//                     cameraMetadata.blackLevel[1],
//                     cameraMetadata.blackLevel[2],
//                     cameraMetadata.blackLevel[3],
//                     output);
//
//        auto previewImage = cv::Mat(output.height(), output.width(), CV_8U, output.data());
//        cv::equalizeHist(previewImage, previewImage);
//
//        static cv::CascadeClassifier c;
//
//        if(c.empty()) {
//            cv::FileStorage fs;
//            auto classifier = cv::String(&lbpcascade_frontalface_improved_xml[0]);
//
//            fs.open(classifier, cv::FileStorage::READ | cv::FileStorage::MEMORY);
//
//            c.read(fs.getFirstTopLevelNode());
//        }
//
//        std::vector<cv::Rect> dets;
//        std::vector<cv::Rect2f> result;
//
//        c.detectMultiScale(previewImage, dets, 1.5);
//
//        for(int i = 0; i < dets.size(); i++) {
//            float x = dets[i].tl().x / (float) output.width();
//            float y = dets[i].tl().y / (float) output.height();
//            float width = dets[i].width / (float) output.width();
//            float height = dets[i].height / (float) output.height();
//
//            result.push_back(cv::Rect2f(x, y, width, height));
//        }

//        static dlib::frontal_face_detector detector = dlib::get_frontal_face_detector();
//
//        std::vector<dlib::rectangle> dets;
//        std::vector<cv::Rect2f> result;
//
//        dlib::array2d<dlib::uint8> dlibFrame;
//        dlib::assign_image(dlibFrame, dlib::cv_image<dlib::uint8>(previewImage));
//
//        dets = detector(dlibFrame);
//
//        for(int i = 0; i < dets.size(); i++) {
//            float left = dets[i].left() / (float) output.width();
//            float right = dets[i].right() / (float) output.width();
//            float top = dets[i].top() / (float) output.height();
//            float bottom = dets[i].bottom() / (float) output.height();
//
//            result.push_back(cv::Rect2f(left, top, right - left, bottom - top));
//        }

        return result;
    }

    static cv::Mat renderFilteredCoreFromBayer16(
        const cv::Mat& bayerU16,
        const RawCameraMetadata& cameraMetadata,
        const RawImageMetadata& imageMetadata,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const bool outputLinearRgb16,
        const float colorChroma = 1.0f,
        const float colorShadow = 0.0f)
    {
        if (bayerU16.empty() || bayerU16.type() != CV_16U || bayerU16.cols < 16 || bayerU16.rows < 16) {
            return cv::Mat();
        }

        const int fullW = bayerU16.cols;
        const int fullH = bayerU16.rows;
        int cropL = 0, cropT = 0, cropW = fullW & ~1, cropH = fullH & ~1;
        if (imageMetadata.exportBurnCrop && imageMetadata.exportCropWidth >= 16 && imageMetadata.exportCropHeight >= 16) {
            cropL = std::max(0, std::min(fullW - 16, imageMetadata.exportCropLeft)) & ~1;
            cropT = std::max(0, std::min(fullH - 16, imageMetadata.exportCropTop)) & ~1;
            cropW = std::max(16, std::min(fullW - cropL, imageMetadata.exportCropWidth)) & ~1;
            cropH = std::max(16, std::min(fullH - cropT, imageMetadata.exportCropHeight)) & ~1;
        }

        cv::Mat cameraToPcs, pcsToSrgb;
        cv::Vec3f cameraWhite;
        ImageProcessor::createSrgbMatrix(cameraMetadata, imageMetadata, imageMetadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;

        const float m00 = cameraToSrgb.at<float>(0, 0), m01 = cameraToSrgb.at<float>(0, 1), m02 = cameraToSrgb.at<float>(0, 2);
        const float m10 = cameraToSrgb.at<float>(1, 0), m11 = cameraToSrgb.at<float>(1, 1), m12 = cameraToSrgb.at<float>(1, 2);
        const float m20 = cameraToSrgb.at<float>(2, 0), m21 = cameraToSrgb.at<float>(2, 1), m22 = cameraToSrgb.at<float>(2, 2);

        const int whiteLevel = cameraMetadata.getWhiteLevel(imageMetadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(imageMetadata);
        const float bl[4] = {
            blackLevel.size() > 0 ? blackLevel[0] : 0.0f,
            blackLevel.size() > 1 ? blackLevel[1] : (blackLevel.size() > 0 ? blackLevel[0] : 0.0f),
            blackLevel.size() > 2 ? blackLevel[2] : (blackLevel.size() > 0 ? blackLevel[0] : 0.0f),
            blackLevel.size() > 3 ? blackLevel[3] : (blackLevel.size() > 0 ? blackLevel[0] : 0.0f)
        };
        const float invDenom[4] = {
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[0]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[1]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[2]),
            1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - bl[3])
        };

        const float rawAs0 = imageMetadata.asShot[0] > 0.0f ? imageMetadata.asShot[0] : 1.0f;
        const float rawAs1 = imageMetadata.asShot[1] > 0.0f ? imageMetadata.asShot[1] : 1.0f;
        const float rawAs2 = imageMetadata.asShot[2] > 0.0f ? imageMetadata.asShot[2] : 1.0f;
        const float maxAs = std::max(rawAs0, std::max(rawAs1, rawAs2));
        const float cap0 = rawAs0 / maxAs;
        const float cap1 = rawAs1 / maxAs;
        const float cap2 = rawAs2 / maxAs;

        const int cfa = static_cast<int>(cameraMetadata.sensorArrangment);
        auto colorAt = [cfa](int x, int y) -> int {
            const int oddX = x & 1;
            const int oddY = y & 1;
            if (cfa == 0) return oddY == 0 ? (oddX == 0 ? 0 : 1) : (oddX == 0 ? 1 : 2);
            if (cfa == 1) return oddY == 0 ? (oddX == 0 ? 1 : 0) : (oddX == 0 ? 2 : 1);
            if (cfa == 2) return oddY == 0 ? (oddX == 0 ? 1 : 2) : (oddX == 0 ? 0 : 1);
            return oddY == 0 ? (oddX == 0 ? 2 : 1) : (oddX == 0 ? 1 : 0);
        };

        const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
        const int numWorkers = (cropH >= 128) ? std::max(1, std::min(8, hwThreads > 0 ? hwThreads : 4)) : 1;

        std::vector<float> norm(static_cast<size_t>(cropW) * static_cast<size_t>(cropH));
        {
            auto normBand = [&](int yStart, int yEnd) {
                for (int y = yStart; y < yEnd; ++y) {
                    const uint16_t* srcRow = bayerU16.ptr<uint16_t>(cropT + y) + cropL;
                    float* dstRow = norm.data() + static_cast<size_t>(y) * static_cast<size_t>(cropW);
                    const int phaseBase = (y & 1) * 2;
                    for (int x = 0; x < cropW; ++x) {
                        const int pIdx = phaseBase + (x & 1);
                        const float v = (static_cast<float>(srcRow[x]) - bl[pIdx]) * invDenom[pIdx];
                        dstRow[x] = std::max(0.0f, std::min(1.0f, v));
                    }
                }
            };
            if (numWorkers == 1) {
                normBand(0, cropH);
            } else {
                std::vector<std::thread> threads;
                threads.reserve(static_cast<size_t>(numWorkers));
                for (int t = 0; t < numWorkers; ++t) {
                    const int ys = (cropH * t) / numWorkers;
                    const int ye = (cropH * (t + 1)) / numWorkers;
                    threads.emplace_back(normBand, ys, ye);
                }
                for (auto& th : threads) th.join();
            }
        }

        static const float kIdent[9] = { 1,0,0, 0,1,0, 0,0,1 };
        const float* tMat = rec709ToTarget3x3 ? rec709ToTarget3x3 : kIdent;
        const float* invMat = targetToRec7093x3 ? targetToRec7093x3 : kIdent;
        const float dMinDef[3] = { 0.0f, 0.0f, 0.0f };
        const float dMaxDef[3] = { 1.0f, 1.0f, 1.0f };
        const float* dMin = domainMin3 ? domainMin3 : dMinDef;
        const float* dMax = domainMax3 ? domainMax3 : dMaxDef;
        const bool useLut = (lutSize >= 2 && lutRgbData != nullptr);

        cv::Mat outMat(cropH, cropW, outputLinearRgb16 ? CV_16UC3 : CV_8UC3);
        auto processBand = [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const int ym1 = std::max(0, y - 1);
                const int yp1 = std::min(cropH - 1, y + 1);
                const float* rowM = norm.data() + static_cast<size_t>(ym1) * static_cast<size_t>(cropW);
                const float* rowC = norm.data() + static_cast<size_t>(y) * static_cast<size_t>(cropW);
                const float* rowP = norm.data() + static_cast<size_t>(yp1) * static_cast<size_t>(cropW);
                uint8_t* outBgr = outputLinearRgb16 ? nullptr : outMat.ptr<uint8_t>(y);
                uint16_t* outRgb16 = outputLinearRgb16 ? outMat.ptr<uint16_t>(y) : nullptr;

                const int c0 = colorAt(0, y);
                const int c1 = colorAt(1, y);
                const bool redOnEvenRow = (c0 == 0 || c1 == 0);

                for (int x = 0; x < cropW; ++x) {
                    const int xm1 = std::max(0, x - 1);
                    const int xp1 = std::min(cropW - 1, x + 1);
                    const int col = (x & 1) == 0 ? c0 : c1;

                    float r = 0.0f, g = 0.0f, b = 0.0f;
                    if (col == 0) {
                        r = rowC[x];
                        g = 0.25f * (rowC[xm1] + rowC[xp1] + rowM[x] + rowP[x]);
                        b = 0.25f * (rowM[xm1] + rowM[xp1] + rowP[xm1] + rowP[xp1]);
                    } else if (col == 2) {
                        b = rowC[x];
                        g = 0.25f * (rowC[xm1] + rowC[xp1] + rowM[x] + rowP[x]);
                        r = 0.25f * (rowM[xm1] + rowM[xp1] + rowP[xm1] + rowP[xp1]);
                    } else {
                        g = rowC[x];
                        const float h = 0.5f * (rowC[xm1] + rowC[xp1]);
                        const float v = 0.5f * (rowM[x] + rowP[x]);
                        if (redOnEvenRow) { r = h; b = v; } else { r = v; b = h; }
                    }

                    r = std::min(r, cap0);
                    g = std::min(g, cap1);
                    b = std::min(b, cap2);

                    float linR = std::max(0.0f, m00 * r + m01 * g + m02 * b);
                    float linG = std::max(0.0f, m10 * r + m11 * g + m12 * b);
                    float linB = std::max(0.0f, m20 * r + m21 * g + m22 * b);
                    float gr = 0.0f, gg = 0.0f, gb = 0.0f;
                    if (std::abs(colorShadow) > 1e-4f) {
                        const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                        const float shadowMask = std::exp(-lum * 8.0f);
                        const float lift = colorShadow * 0.08f * shadowMask;
                        linR = std::max(0.0f, linR + lift);
                        linG = std::max(0.0f, linG + lift);
                        linB = std::max(0.0f, linB + lift);
                    }
                    if (std::abs(colorChroma - 1.0f) > 1e-4f) {
                        const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                        linR = std::max(0.0f, lum + (linR - lum) * colorChroma);
                        linG = std::max(0.0f, lum + (linG - lum) * colorChroma);
                        linB = std::max(0.0f, lum + (linB - lum) * colorChroma);
                    }

                    const float tR = (curveMode == 9) ? (tMat[0]*linR + tMat[1]*linG + tMat[2]*linB)
                                                      : std::max(0.0f, tMat[0]*linR + tMat[1]*linG + tMat[2]*linB);
                    const float tG = (curveMode == 9) ? (tMat[3]*linR + tMat[4]*linG + tMat[5]*linB)
                                                      : std::max(0.0f, tMat[3]*linR + tMat[4]*linG + tMat[5]*linB);
                    const float tB = (curveMode == 9) ? (tMat[6]*linR + tMat[7]*linG + tMat[8]*linB)
                                                      : std::max(0.0f, tMat[6]*linR + tMat[7]*linG + tMat[8]*linB);

                    gr = encodeCurveCpp(tR, curveMode);
                    gg = encodeCurveCpp(tG, curveMode);
                    gb = encodeCurveCpp(tB, curveMode);

                    if (useLut) {
                        sampleLut3DTrilinear(gr, gg, gb, lutSize, lutRgbData, dMin, dMax, gr, gg, gb);
                    }
                    if (monitorAsRec709 && curveMode != 0) {
                        const float dr = decodeCurveCpp(gr, curveMode);
                        const float dg = decodeCurveCpp(gg, curveMode);
                        const float db = decodeCurveCpp(gb, curveMode);
                        const float rr = std::max(0.0f, invMat[0]*dr + invMat[1]*dg + invMat[2]*db);
                        const float rg = std::max(0.0f, invMat[3]*dr + invMat[4]*dg + invMat[5]*db);
                        const float rb = std::max(0.0f, invMat[6]*dr + invMat[7]*dg + invMat[8]*db);
                        gr = encodeCurveCpp(rr, 0);
                        gg = encodeCurveCpp(rg, 0);
                        gb = encodeCurveCpp(rb, 0);
                    }

                    const int idx = x * 3;
                    if (outputLinearRgb16) {
                        const float outLr = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gr, 0)));
                        const float outLg = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gg, 0)));
                        const float outLb = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gb, 0)));
                        outRgb16[idx + 0] = static_cast<uint16_t>(outLr * 65535.0f + 0.5f);
                        outRgb16[idx + 1] = static_cast<uint16_t>(outLg * 65535.0f + 0.5f);
                        outRgb16[idx + 2] = static_cast<uint16_t>(outLb * 65535.0f + 0.5f);
                    } else {
                        outBgr[idx + 0] = static_cast<uint8_t>(std::max(0.0f, std::min(255.0f, gb * 255.0f + 0.5f)));
                        outBgr[idx + 1] = static_cast<uint8_t>(std::max(0.0f, std::min(255.0f, gg * 255.0f + 0.5f)));
                        outBgr[idx + 2] = static_cast<uint8_t>(std::max(0.0f, std::min(255.0f, gr * 255.0f + 0.5f)));
                    }
                }
            }
        };

        if (numWorkers == 1) {
            processBand(0, cropH);
        } else {
            std::vector<std::thread> threads;
            threads.reserve(static_cast<size_t>(numWorkers));
            for (int t = 0; t < numWorkers; ++t) {
                const int ys = (cropH * t) / numWorkers;
                const int ye = (cropH * (t + 1)) / numWorkers;
                threads.emplace_back(processBand, ys, ye);
            }
            for (auto& th : threads) th.join();
        }
        return outMat;
    }

    void ImageProcessor::applyLookChainLinearRec709(
        float& r,
        float& g,
        float& b,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const float colorChroma,
        const float colorShadow)
    {
        static const float kIdent[9] = { 1,0,0, 0,1,0, 0,0,1 };
        const float* tMat = rec709ToTarget3x3 ? rec709ToTarget3x3 : kIdent;
        const float* invMat = targetToRec7093x3 ? targetToRec7093x3 : kIdent;
        const float dMinDef[3] = { 0.0f, 0.0f, 0.0f };
        const float dMaxDef[3] = { 1.0f, 1.0f, 1.0f };
        const float* dMin = domainMin3 ? domainMin3 : dMinDef;
        const float* dMax = domainMax3 ? domainMax3 : dMaxDef;
        const bool useLut = (lutSize >= 2 && lutRgbData != nullptr);

        float linR = std::max(0.0f, r);
        float linG = std::max(0.0f, g);
        float linB = std::max(0.0f, b);
        if (std::abs(colorShadow) > 1e-4f) {
            const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
            const float shadowMask = std::exp(-lum * 8.0f);
            const float lift = colorShadow * 0.08f * shadowMask;
            linR = std::max(0.0f, linR + lift);
            linG = std::max(0.0f, linG + lift);
            linB = std::max(0.0f, linB + lift);
        }
        if (std::abs(colorChroma - 1.0f) > 1e-4f) {
            const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
            linR = std::max(0.0f, lum + (linR - lum) * colorChroma);
            linG = std::max(0.0f, lum + (linG - lum) * colorChroma);
            linB = std::max(0.0f, lum + (linB - lum) * colorChroma);
        }

        const float tR = (curveMode == 9) ? (tMat[0]*linR + tMat[1]*linG + tMat[2]*linB)
                                          : std::max(0.0f, tMat[0]*linR + tMat[1]*linG + tMat[2]*linB);
        const float tG = (curveMode == 9) ? (tMat[3]*linR + tMat[4]*linG + tMat[5]*linB)
                                          : std::max(0.0f, tMat[3]*linR + tMat[4]*linG + tMat[5]*linB);
        const float tB = (curveMode == 9) ? (tMat[6]*linR + tMat[7]*linG + tMat[8]*linB)
                                          : std::max(0.0f, tMat[6]*linR + tMat[7]*linG + tMat[8]*linB);

        float gr = encodeCurveCpp(tR, curveMode);
        float gg = encodeCurveCpp(tG, curveMode);
        float gb = encodeCurveCpp(tB, curveMode);
        if (useLut) {
            sampleLut3DTrilinear(gr, gg, gb, lutSize, lutRgbData, dMin, dMax, gr, gg, gb);
        }
        if (monitorAsRec709 && curveMode != 0) {
            const float dr = decodeCurveCpp(gr, curveMode);
            const float dg = decodeCurveCpp(gg, curveMode);
            const float db = decodeCurveCpp(gb, curveMode);
            const float rr = std::max(0.0f, invMat[0]*dr + invMat[1]*dg + invMat[2]*db);
            const float rg = std::max(0.0f, invMat[3]*dr + invMat[4]*dg + invMat[5]*db);
            const float rb = std::max(0.0f, invMat[6]*dr + invMat[7]*dg + invMat[8]*db);
            gr = encodeCurveCpp(rr, 0);
            gg = encodeCurveCpp(rg, 0);
            gb = encodeCurveCpp(rb, 0);
        }
        r = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gr, 0)));
        g = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gg, 0)));
        b = std::max(0.0f, std::min(1.0f, decodeCurveCpp(gb, 0)));
    }

    cv::Mat ImageProcessor::renderFilteredBgrFromBayer16(
        const cv::Mat& bayerU16,
        const RawCameraMetadata& cameraMetadata,
        const RawImageMetadata& imageMetadata,
        const ScreenOrientation orientation,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const float colorChroma,
        const float colorShadow)
    {
        cv::Mat bgr = renderFilteredCoreFromBayer16(
            bayerU16, cameraMetadata, imageMetadata, curveMode, monitorAsRec709,
            rec709ToTarget3x3, targetToRec7093x3, lutSize, lutRgbData, domainMin3, domainMax3, false,
            colorChroma, colorShadow);
        if (bgr.empty()) return bgr;

        cv::Mat rotated;
        switch (orientation) {
            case ScreenOrientation::PORTRAIT:
                cv::rotate(bgr, rotated, cv::ROTATE_90_CLOCKWISE);
                return rotated;
            case ScreenOrientation::REVERSE_PORTRAIT:
                cv::rotate(bgr, rotated, cv::ROTATE_90_COUNTERCLOCKWISE);
                return rotated;
            case ScreenOrientation::REVERSE_LANDSCAPE:
                cv::rotate(bgr, rotated, cv::ROTATE_180);
                return rotated;
            case ScreenOrientation::LANDSCAPE:
            default:
                return bgr;
        }
    }

    namespace {
        inline float clamp01(float v) { return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v); }
        inline float smoothstepCpp(float e0, float e1, float x) {
            const float t = clamp01((x - e0) / std::max(1e-6f, e1 - e0));
            return t * t * (3.0f - 2.0f * t);
        }
        inline float hueWeightCpp(float h, float center, float halfWidth) {
            float d = std::fmod(std::abs(h - center), 360.0f);
            d = std::min(d, 360.0f - d);
            const float t = clamp01(d / halfWidth);
            return 0.5f + 0.5f * std::cos(3.14159265f * t);
        }

        // 4096-entry filmic base tone LUT (linear [0..1] -> display sRGB [0..1]).
        // Matches Quick Share "Standard" AgX-style mid-contrast and smooth highlight roll-off.
        const std::vector<float>& getFilmicBaseToneLut() {
            static const std::vector<float> lut = []() {
                constexpr int N = 4096;
                std::vector<float> t(N);
                for (int i = 0; i < N; ++i) {
                    const float x = static_cast<float>(i) / static_cast<float>(N - 1);
                    // Exposure lift + gentle S-curve shoulder (highlights roll off cleanly instead of clipping hard)
                    const float lifted = x * 1.15f;
                    const float filmic = (lifted * (2.51f * lifted + 0.03f)) /
                                         (lifted * (2.43f * lifted + 0.59f) + 0.14f);
                    // Gentle contrast blend against plain sRGB so blacks stay rich without crushing skin shadows
                    const float base = clamp01(filmic);
                    const float srgb = (base <= 0.0031308f)
                        ? (12.92f * base)
                        : (1.055f * std::pow(base, 1.0f / 2.4f) - 0.055f);
                    // Subtle toe-to-shoulder S-curve in display space
                    const float sc = srgb * srgb * (3.0f - 2.0f * srgb);
                    t[i] = clamp01(srgb * 0.72f + sc * 0.28f);
                }
                t[0] = 0.0f;
                return t;
            }();
            return lut;
        }
    }

    float ImageProcessor::evalFilmicBaseToneSrgb(const float linearIn) {
        const auto& lut = getFilmicBaseToneLut();
        const float idxF = clamp01(linearIn) * static_cast<float>(lut.size() - 1);
        const int i0 = static_cast<int>(idxF);
        const int i1 = std::min(static_cast<int>(lut.size() - 1), i0 + 1);
        const float f = idxF - static_cast<float>(i0);
        return lut[i0] * (1.0f - f) + lut[i1] * f;
    }

    void ImageProcessor::applyMemoryColorSculptingBgr8(cv::Mat& bgr8, const float strength, const float satLift) {
        if (bgr8.empty() || bgr8.type() != CV_8UC3 || strength <= 0.001f) return;
        const float s = clamp01(strength);
        const int rows = bgr8.rows;
        const int cols = bgr8.cols;
        const float inv255 = 1.0f / 255.0f;
        auto sculptBand = [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                uint8_t* p = bgr8.ptr<uint8_t>(y);
                for (int x = 0; x < cols; ++x) {
                    const float b = p[x * 3 + 0] * inv255;
                    const float g = p[x * 3 + 1] * inv255;
                    const float r = p[x * 3 + 2] * inv255;
                    const float maxC = std::max(r, std::max(g, b));
                    const float minC = std::min(r, std::min(g, b));
                    const float d = maxC - minC;
                    const float S = (maxC > 1e-6f) ? (d / maxC) : 0.0f;
                    const float V = maxC;
                    float H = 0.0f;
                    if (d > 1e-6f) {
                        if (maxC == r) H = 60.0f * std::fmod((g - b) / d + 6.0f, 6.0f);
                        else if (maxC == g) H = 60.0f * (((b - r) / d) + 2.0f);
                        else H = 60.0f * (((r - g) / d) + 4.0f);
                    }
                    const float chromaGate = smoothstepCpp(0.05f, 0.18f, S) *
                                             smoothstepCpp(0.06f, 0.18f, V) *
                                             (1.0f - smoothstepCpp(0.88f, 0.98f, V)) * s;
                    const float wSkin = hueWeightCpp(H, 26.0f, 18.0f);
                    const float wFol  = hueWeightCpp(H, 95.0f, 35.0f);
                    const float wSky  = hueWeightCpp(H, 212.0f, 32.0f);
                    const float dH = wSkin * 1.5f + wFol * 9.0f + wSky * (-2.0f);
                    const float dS = wSkin * (-0.04f * S) + wFol * (-0.12f * S) + wSky * (0.08f * S * (1.0f - S));
                    const float dV = wSkin * (0.02f * (1.0f - V)) + wFol * (-0.05f * V) +
                                     wSky * (-0.08f * V * smoothstepCpp(0.40f, 0.85f, V));
                    float hOut = std::fmod(H + chromaGate * dH + 360.0f, 360.0f);
                    // Small global saturation lift with skin-tone protection
                    const float protLift = 1.0f + (satLift - 1.0f) * s * (1.0f - 0.70f * wSkin);
                    float sOut = clamp01((S + chromaGate * dS) * protLift);
                    float vOut = clamp01(V + chromaGate * dV);
                    const float c = vOut * sOut;
                    const float xh = c * (1.0f - std::abs(std::fmod(hOut / 60.0f, 2.0f) - 1.0f));
                    const float m = vOut - c;
                    float r1 = 0.0f, g1 = 0.0f, b1 = 0.0f;
                    if (hOut < 60.0f)       { r1 = c;  g1 = xh; b1 = 0.0f; }
                    else if (hOut < 120.0f) { r1 = xh; g1 = c;  b1 = 0.0f; }
                    else if (hOut < 180.0f) { r1 = 0.0f; g1 = c;  b1 = xh; }
                    else if (hOut < 240.0f) { r1 = 0.0f; g1 = xh; b1 = c;  }
                    else if (hOut < 300.0f) { r1 = xh; g1 = 0.0f; b1 = c;  }
                    else                    { r1 = c;  g1 = 0.0f; b1 = xh; }
                    p[x * 3 + 0] = static_cast<uint8_t>(clamp01(b1 + m) * 255.0f + 0.5f);
                    p[x * 3 + 1] = static_cast<uint8_t>(clamp01(g1 + m) * 255.0f + 0.5f);
                    p[x * 3 + 2] = static_cast<uint8_t>(clamp01(r1 + m) * 255.0f + 0.5f);
                }
            }
        };
        const int hw = static_cast<int>(std::thread::hardware_concurrency());
        const int numWorkers = (rows >= 128) ? std::max(1, std::min(8, hw > 0 ? hw : 4)) : 1;
        if (numWorkers == 1) {
            sculptBand(0, rows);
        } else {
            std::vector<std::thread> threads;
            threads.reserve(static_cast<size_t>(numWorkers));
            for (int t = 0; t < numWorkers; ++t) {
                threads.emplace_back(sculptBand, (rows * t) / numWorkers, (rows * (t + 1)) / numWorkers);
            }
            for (auto& th : threads) th.join();
        }
    }

    void ImageProcessor::applyChromaDenoiseBgr8(cv::Mat& bgr8, const int iso) {
        if (bgr8.empty() || bgr8.type() != CV_8UC3 || iso < 800) return;
        cv::Mat ycrcb;
        cv::cvtColor(bgr8, ycrcb, cv::COLOR_BGR2YCrCb);
        std::vector<cv::Mat> ch;
        cv::split(ycrcb, ch);
        const int ksize = (iso >= 3200) ? 5 : 3;
        const double sigma = (iso >= 3200) ? 1.4 : 0.9;
        cv::Mat crBlur, cbBlur;
        cv::GaussianBlur(ch[1], crBlur, cv::Size(ksize, ksize), sigma);
        cv::GaussianBlur(ch[2], cbBlur, cv::Size(ksize, ksize), sigma);
        const float blend = (iso >= 3200) ? 0.65f : 0.40f;
        cv::addWeighted(crBlur, blend, ch[1], 1.0 - blend, 0.0, ch[1]);
        cv::addWeighted(cbBlur, blend, ch[2], 1.0 - blend, 0.0, ch[2]);
        cv::merge(ch, ycrcb);
        cv::cvtColor(ycrcb, bgr8, cv::COLOR_YCrCb2BGR);
    }

    void ImageProcessor::applyLumaUnsharpMaskBgr8(cv::Mat& bgr8, const int iso, const float baseAmount) {
        if (bgr8.empty() || bgr8.type() != CV_8UC3 || baseAmount <= 0.001f) return;
        // Scale radius to image width (~1.0-1.4 px at 12 MP 4000px wide)
        const double sigma = std::max(0.85, std::min(1.5, static_cast<double>(bgr8.cols) / 3200.0));
        // Reduce sharpening smoothly at high ISO so grain is not amplified
        float isoFactor = 1.0f;
        if (iso >= 1600) isoFactor = 0.70f;
        if (iso >= 3200) isoFactor = 0.45f;
        const float amount = baseAmount * isoFactor;
        constexpr float threshold = 2.0f;        // ~2/255 dead-zone
        constexpr float maxOvershoot = 7.0f;     // < 2.8% of 255 on a step edge

        cv::Mat ycrcb;
        cv::cvtColor(bgr8, ycrcb, cv::COLOR_BGR2YCrCb);
        std::vector<cv::Mat> ch;
        cv::split(ycrcb, ch);
        cv::Mat blurY;
        cv::GaussianBlur(ch[0], blurY, cv::Size(0, 0), sigma);

        auto sharpenBand = [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                uint8_t* yRow = ch[0].ptr<uint8_t>(y);
                const uint8_t* bRow = blurY.ptr<uint8_t>(y);
                for (int x = 0; x < ch[0].cols; ++x) {
                    const float orig = static_cast<float>(yRow[x]);
                    const float diff = orig - static_cast<float>(bRow[x]);
                    if (std::abs(diff) <= threshold) continue;
                    // Attenuate sharpening to zero near clipped highlights to avoid white halos
                    const float hiGate = 1.0f - smoothstepCpp(215.0f, 245.0f, orig);
                    float delta = diff * amount * hiGate;
                    if (delta > maxOvershoot) delta = maxOvershoot;
                    else if (delta < -maxOvershoot) delta = -maxOvershoot;
                    const float v = std::max(0.0f, std::min(255.0f, orig + delta));
                    yRow[x] = static_cast<uint8_t>(v + 0.5f);
                }
            }
        };
        const int hw = static_cast<int>(std::thread::hardware_concurrency());
        const int numWorkers = (ch[0].rows >= 128) ? std::max(1, std::min(8, hw > 0 ? hw : 4)) : 1;
        if (numWorkers == 1) {
            sharpenBand(0, ch[0].rows);
        } else {
            std::vector<std::thread> threads;
            threads.reserve(static_cast<size_t>(numWorkers));
            for (int t = 0; t < numWorkers; ++t) {
                threads.emplace_back(sharpenBand, (ch[0].rows * t) / numWorkers, (ch[0].rows * (t + 1)) / numWorkers);
            }
            for (auto& th : threads) th.join();
        }
        cv::merge(ch, ycrcb);
        cv::cvtColor(ycrcb, bgr8, cv::COLOR_YCrCb2BGR);
    }

    static bool isNonIdentity3x3(const float* m) {
        if (!m) return false;
        return std::abs(m[0] - 1.0f) > 1e-4f || std::abs(m[1]) > 1e-4f || std::abs(m[2]) > 1e-4f ||
               std::abs(m[3]) > 1e-4f || std::abs(m[4] - 1.0f) > 1e-4f || std::abs(m[5]) > 1e-4f ||
               std::abs(m[6]) > 1e-4f || std::abs(m[7]) > 1e-4f || std::abs(m[8] - 1.0f) > 1e-4f;
    }

    void ImageProcessor::finishMergedJpegBgr8(
        cv::Mat& bgr8,
        const int iso,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3)
    {
        if (bgr8.empty() || bgr8.type() != CV_8UC3) return;
        const bool hasLut = (lutSize >= 2 && lutRgbData != nullptr);
        const bool isLogOrGamutLut = hasLut && (curveMode != 0 || monitorAsRec709 || isNonIdentity3x3(rec709ToTarget3x3));
        // Merged/HDR JPEG already has tone mapping — do NOT double tone-map!
        if (isLogOrGamutLut) {
            // Log-input / gamut-mapped LUT (e.g. F-Log2C Velvia, DWG film LUTs):
            // decode display sRGB back to linear Rec.709 and run the exact look chain so the LUT sees its expected curve/gamut.
            const float inv255 = 1.0f / 255.0f;
            const int rows = bgr8.rows;
            const int cols = bgr8.cols;
            auto lutBand = [&](int yStart, int yEnd) {
                for (int y = yStart; y < yEnd; ++y) {
                    uint8_t* p = bgr8.ptr<uint8_t>(y);
                    for (int x = 0; x < cols; ++x) {
                        float r = decodeCurveCpp(p[x * 3 + 2] * inv255, 0);
                        float g = decodeCurveCpp(p[x * 3 + 1] * inv255, 0);
                        float b = decodeCurveCpp(p[x * 3 + 0] * inv255, 0);
                        ImageProcessor::applyLookChainLinearRec709(
                            r, g, b, curveMode, monitorAsRec709,
                            rec709ToTarget3x3, targetToRec7093x3,
                            lutSize, lutRgbData, domainMin3, domainMax3,
                            1.0f, 0.0f);
                        p[x * 3 + 0] = static_cast<uint8_t>(clamp01(encodeCurveCpp(b, 0)) * 255.0f + 0.5f);
                        p[x * 3 + 1] = static_cast<uint8_t>(clamp01(encodeCurveCpp(g, 0)) * 255.0f + 0.5f);
                        p[x * 3 + 2] = static_cast<uint8_t>(clamp01(encodeCurveCpp(r, 0)) * 255.0f + 0.5f);
                    }
                }
            };
            const int hw = static_cast<int>(std::thread::hardware_concurrency());
            const int numWorkers = (rows >= 128) ? std::max(1, std::min(8, hw > 0 ? hw : 4)) : 1;
            if (numWorkers == 1) {
                lutBand(0, rows);
            } else {
                std::vector<std::thread> threads;
                threads.reserve(static_cast<size_t>(numWorkers));
                for (int t = 0; t < numWorkers; ++t) {
                    threads.emplace_back(lutBand, (rows * t) / numWorkers, (rows * (t + 1)) / numWorkers);
                }
                for (auto& th : threads) th.join();
            }
        } else {
            applyMemoryColorSculptingBgr8(bgr8, 0.55f, 1.03f);
            if (hasLut) {
                const float dMinDef[3] = { 0.0f, 0.0f, 0.0f };
                const float dMaxDef[3] = { 1.0f, 1.0f, 1.0f };
                const float* dMin = domainMin3 ? domainMin3 : dMinDef;
                const float* dMax = domainMax3 ? domainMax3 : dMaxDef;
                const float inv255 = 1.0f / 255.0f;
                for (int y = 0; y < bgr8.rows; ++y) {
                    uint8_t* p = bgr8.ptr<uint8_t>(y);
                    for (int x = 0; x < bgr8.cols; ++x) {
                        float r = p[x * 3 + 2] * inv255;
                        float g = p[x * 3 + 1] * inv255;
                        float b = p[x * 3 + 0] * inv255;
                        sampleLut3DTrilinear(r, g, b, lutSize, lutRgbData, dMin, dMax, r, g, b);
                        p[x * 3 + 0] = static_cast<uint8_t>(clamp01(b) * 255.0f + 0.5f);
                        p[x * 3 + 1] = static_cast<uint8_t>(clamp01(g) * 255.0f + 0.5f);
                        p[x * 3 + 2] = static_cast<uint8_t>(clamp01(r) * 255.0f + 0.5f);
                    }
                }
            }
        }
        applyLumaUnsharpMaskBgr8(bgr8, iso, 0.45f);
    }

    cv::Mat ImageProcessor::renderReadyToShareJpegBgr16(
        const cv::Mat& bayerU16,
        const RawCameraMetadata& cameraMetadata,
        const RawImageMetadata& imageMetadata,
        const ScreenOrientation orientation,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const float colorChroma,
        const float colorShadow)
    {
        if (bayerU16.empty() || bayerU16.type() != CV_16U || bayerU16.cols < 16 || bayerU16.rows < 16) {
            return cv::Mat();
        }
        const int fullW = bayerU16.cols;
        const int fullH = bayerU16.rows;
        int cropL = 0, cropT = 0, cropW = fullW & ~1, cropH = fullH & ~1;
        if (imageMetadata.exportBurnCrop && imageMetadata.exportCropWidth >= 16 && imageMetadata.exportCropHeight >= 16) {
            cropL = std::max(0, std::min(fullW - 16, imageMetadata.exportCropLeft)) & ~1;
            cropT = std::max(0, std::min(fullH - 16, imageMetadata.exportCropTop)) & ~1;
            cropW = std::max(16, std::min(fullW - cropL, imageMetadata.exportCropWidth)) & ~1;
            cropH = std::max(16, std::min(fullH - cropT, imageMetadata.exportCropHeight)) & ~1;
        }
        cv::Mat cropView = bayerU16(cv::Rect(cropL, cropT, cropW, cropH)).clone();

        // Step (a): Edge-aware Bayer demosaic (falls back to bilinear on error)
        const int cfa = static_cast<int>(cameraMetadata.sensorArrangment);
        int eaCode = cv::COLOR_BayerBG2BGR_EA;
        if (cfa == 0) eaCode = cv::COLOR_BayerBG2BGR_EA;      // RGGB in OpenCV naming
        else if (cfa == 1) eaCode = cv::COLOR_BayerGB2BGR_EA; // GRBG
        else if (cfa == 2) eaCode = cv::COLOR_BayerGR2BGR_EA; // GBRG
        else eaCode = cv::COLOR_BayerRG2BGR_EA;               // BGGR

        cv::Mat demosaiced16;
        try {
            cv::demosaicing(cropView, demosaiced16, eaCode, 3);
        } catch (...) {
            // Fall back cleanly to existing bilinear path if edge-aware demosaic fails
            cv::Mat fb = renderFilteredBgrFromBayer16(
                bayerU16, cameraMetadata, imageMetadata, orientation,
                curveMode, monitorAsRec709, rec709ToTarget3x3, targetToRec7093x3,
                lutSize, lutRgbData, domainMin3, domainMax3, colorChroma, colorShadow);
            return fb;
        }

        cv::Mat cameraToPcs, pcsToSrgb;
        cv::Vec3f cameraWhite;
        ImageProcessor::createSrgbMatrix(cameraMetadata, imageMetadata, imageMetadata.asShot, cameraWhite, cameraToPcs, pcsToSrgb);
        cv::Mat cameraToSrgb = pcsToSrgb * cameraToPcs;
        const float m00 = cameraToSrgb.at<float>(0, 0), m01 = cameraToSrgb.at<float>(0, 1), m02 = cameraToSrgb.at<float>(0, 2);
        const float m10 = cameraToSrgb.at<float>(1, 0), m11 = cameraToSrgb.at<float>(1, 1), m12 = cameraToSrgb.at<float>(1, 2);
        const float m20 = cameraToSrgb.at<float>(2, 0), m21 = cameraToSrgb.at<float>(2, 1), m22 = cameraToSrgb.at<float>(2, 2);

        const int whiteLevel = cameraMetadata.getWhiteLevel(imageMetadata);
        const auto& blackLevel = cameraMetadata.getBlackLevel(imageMetadata);
        const float blAvg = blackLevel.empty() ? 0.0f : blackLevel[0];
        const float invDenom = 1.0f / std::max(1.0f, static_cast<float>(whiteLevel) - blAvg);
        const float rawAs0 = imageMetadata.asShot[0] > 0.0f ? imageMetadata.asShot[0] : 1.0f;
        const float rawAs1 = imageMetadata.asShot[1] > 0.0f ? imageMetadata.asShot[1] : 1.0f;
        const float rawAs2 = imageMetadata.asShot[2] > 0.0f ? imageMetadata.asShot[2] : 1.0f;
        const float maxAs = std::max(rawAs0, std::max(rawAs1, rawAs2));
        const float cap0 = rawAs0 / maxAs, cap1 = rawAs1 / maxAs, cap2 = rawAs2 / maxAs;

        // Step (b): WB + colour matrix + tone curve
        const bool hasLut = (lutSize >= 2 && lutRgbData != nullptr);
        const bool isLogOrGamutLut = hasLut && (curveMode != 0 || monitorAsRec709 || isNonIdentity3x3(rec709ToTarget3x3));
        const float dMinDef[3] = { 0.0f, 0.0f, 0.0f };
        const float dMaxDef[3] = { 1.0f, 1.0f, 1.0f };
        const float* dMin = domainMin3 ? domainMin3 : dMinDef;
        const float* dMax = domainMax3 ? domainMax3 : dMaxDef;

        cv::Mat bgr8(cropH, cropW, CV_8UC3);
        const int hwThreads = static_cast<int>(std::thread::hardware_concurrency());
        const int numWorkers = (cropH >= 128) ? std::max(1, std::min(8, hwThreads > 0 ? hwThreads : 4)) : 1;
        auto toneBand = [&](int yStart, int yEnd) {
            for (int y = yStart; y < yEnd; ++y) {
                const uint16_t* src = demosaiced16.ptr<uint16_t>(y);
                uint8_t* dst = bgr8.ptr<uint8_t>(y);
                for (int x = 0; x < cropW; ++x) {
                    const float b = std::min(cap2, clamp01((static_cast<float>(src[x * 3 + 0]) - blAvg) * invDenom));
                    const float g = std::min(cap1, clamp01((static_cast<float>(src[x * 3 + 1]) - blAvg) * invDenom));
                    const float r = std::min(cap0, clamp01((static_cast<float>(src[x * 3 + 2]) - blAvg) * invDenom));
                    float linR = std::max(0.0f, m00 * r + m01 * g + m02 * b);
                    float linG = std::max(0.0f, m10 * r + m11 * g + m12 * b);
                    float linB = std::max(0.0f, m20 * r + m21 * g + m22 * b);
                    if (isLogOrGamutLut) {
                        // Log-input / gamut-mapped LUT (e.g. F-Log2C Velvia, DWG film LUTs):
                        // MUST receive flat linear -> target gamut -> log curve, NOT filmic sRGB.
                        ImageProcessor::applyLookChainLinearRec709(
                            linR, linG, linB, curveMode, monitorAsRec709,
                            rec709ToTarget3x3, targetToRec7093x3,
                            lutSize, lutRgbData, dMin, dMax,
                            colorChroma, colorShadow);
                        const float sr = clamp01(encodeCurveCpp(linR, 0));
                        const float sg = clamp01(encodeCurveCpp(linG, 0));
                        const float sb = clamp01(encodeCurveCpp(linB, 0));
                        dst[x * 3 + 0] = static_cast<uint8_t>(sb * 255.0f + 0.5f);
                        dst[x * 3 + 1] = static_cast<uint8_t>(sg * 255.0f + 0.5f);
                        dst[x * 3 + 2] = static_cast<uint8_t>(sr * 255.0f + 0.5f);
                        continue;
                    }
                    if (std::abs(colorShadow) > 1e-4f) {
                        const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                        const float lift = colorShadow * 0.08f * std::exp(-lum * 8.0f);
                        linR = std::max(0.0f, linR + lift);
                        linG = std::max(0.0f, linG + lift);
                        linB = std::max(0.0f, linB + lift);
                    }
                    if (std::abs(colorChroma - 1.0f) > 1e-4f) {
                        const float lum = 0.2126f * linR + 0.7152f * linG + 0.0722f * linB;
                        linR = std::max(0.0f, lum + (linR - lum) * colorChroma);
                        linG = std::max(0.0f, lum + (linG - lum) * colorChroma);
                        linB = std::max(0.0f, lum + (linB - lum) * colorChroma);
                    }
                    const float sr = evalFilmicBaseToneSrgb(linR);
                    const float sg = evalFilmicBaseToneSrgb(linG);
                    const float sb = evalFilmicBaseToneSrgb(linB);
                    dst[x * 3 + 0] = static_cast<uint8_t>(sb * 255.0f + 0.5f);
                    dst[x * 3 + 1] = static_cast<uint8_t>(sg * 255.0f + 0.5f);
                    dst[x * 3 + 2] = static_cast<uint8_t>(sr * 255.0f + 0.5f);
                }
            }
        };
        if (numWorkers == 1) {
            toneBand(0, cropH);
        } else {
            std::vector<std::thread> threads;
            threads.reserve(static_cast<size_t>(numWorkers));
            for (int t = 0; t < numWorkers; ++t) {
                threads.emplace_back(toneBand, (cropH * t) / numWorkers, (cropH * (t + 1)) / numWorkers);
            }
            for (auto& th : threads) th.join();
        }

        // Exact finishing order:
        // (1) Light chroma-only denoise at high ISO
        applyChromaDenoiseBgr8(bgr8, imageMetadata.iso);
        if (!isLogOrGamutLut) {
            // (2) Base colour (memory-colour sculpting + subtle sat lift with skin protection)
            applyMemoryColorSculptingBgr8(bgr8, 1.0f, 1.06f);
            // (3) Optional sRGB-in/sRGB-out filter LUT (applied AFTER base tone + colour, BEFORE sharpen)
            if (hasLut) {
                const float inv255 = 1.0f / 255.0f;
                for (int y = 0; y < cropH; ++y) {
                    uint8_t* p = bgr8.ptr<uint8_t>(y);
                    for (int x = 0; x < cropW; ++x) {
                        float r = p[x * 3 + 2] * inv255;
                        float g = p[x * 3 + 1] * inv255;
                        float b = p[x * 3 + 0] * inv255;
                        sampleLut3DTrilinear(r, g, b, lutSize, lutRgbData, dMin, dMax, r, g, b);
                        p[x * 3 + 0] = static_cast<uint8_t>(clamp01(b) * 255.0f + 0.5f);
                        p[x * 3 + 1] = static_cast<uint8_t>(clamp01(g) * 255.0f + 0.5f);
                        p[x * 3 + 2] = static_cast<uint8_t>(clamp01(r) * 255.0f + 0.5f);
                    }
                }
            }
        }
        // (4) Luma-only unsharp mask LAST (halo-limited, ISO-scaled)
        applyLumaUnsharpMaskBgr8(bgr8, imageMetadata.iso, 0.50f);

        cv::Mat rotated;
        switch (orientation) {
            case ScreenOrientation::PORTRAIT:
                cv::rotate(bgr8, rotated, cv::ROTATE_90_CLOCKWISE);
                return rotated;
            case ScreenOrientation::REVERSE_PORTRAIT:
                cv::rotate(bgr8, rotated, cv::ROTATE_90_COUNTERCLOCKWISE);
                return rotated;
            case ScreenOrientation::REVERSE_LANDSCAPE:
                cv::rotate(bgr8, rotated, cv::ROTATE_180);
                return rotated;
            case ScreenOrientation::LANDSCAPE:
            default:
                return bgr8;
        }
    }

    cv::Mat ImageProcessor::renderFilteredPreviewBgrFromBayer16(
        const cv::Mat& bayerU16,
        const RawCameraMetadata& cameraMetadata,
        const RawImageMetadata& imageMetadata,
        const int maxLongEdgePx,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const float colorChroma,
        const float colorShadow)
    {
        if (bayerU16.empty() || bayerU16.type() != CV_16U || bayerU16.cols < 16 || bayerU16.rows < 16) {
            return cv::Mat();
        }
        const int longSide = std::max(bayerU16.cols, bayerU16.rows);
        const int blockStep = std::max(1, longSide / std::max(64, maxLongEdgePx));
        if (blockStep <= 1) {
            return renderFilteredCoreFromBayer16(
                bayerU16, cameraMetadata, imageMetadata, curveMode, monitorAsRec709,
                rec709ToTarget3x3, targetToRec7093x3, lutSize, lutRgbData, domainMin3, domainMax3, false,
                colorChroma, colorShadow);
        }
        // Bayer-preserving 2x2 block subsample: keeps exact CFA phase while reducing preview work by (blockStep^2)x
        const int subW = std::max(16, ((bayerU16.cols / (2 * blockStep)) * 2));
        const int subH = std::max(16, ((bayerU16.rows / (2 * blockStep)) * 2));
        cv::Mat subBayer(subH, subW, CV_16U);
        const int pxStride = blockStep * 2;
        for (int by = 0; by < subH; by += 2) {
            const int sy = (by / 2) * pxStride;
            const uint16_t* s0 = bayerU16.ptr<uint16_t>(sy);
            const uint16_t* s1 = bayerU16.ptr<uint16_t>(sy + 1);
            uint16_t* d0 = subBayer.ptr<uint16_t>(by);
            uint16_t* d1 = subBayer.ptr<uint16_t>(by + 1);
            for (int bx = 0; bx < subW; bx += 2) {
                const int sx = (bx / 2) * pxStride;
                d0[bx]     = s0[sx];
                d0[bx + 1] = s0[sx + 1];
                d1[bx]     = s1[sx];
                d1[bx + 1] = s1[sx + 1];
            }
        }
        RawImageMetadata previewMeta = imageMetadata;
        if (previewMeta.exportBurnCrop && previewMeta.exportCropWidth >= 16 && previewMeta.exportCropHeight >= 16) {
            const double scaleX = static_cast<double>(subW) / static_cast<double>(bayerU16.cols);
            const double scaleY = static_cast<double>(subH) / static_cast<double>(bayerU16.rows);
            previewMeta.exportCropLeft = static_cast<int>(std::floor(previewMeta.exportCropLeft * scaleX)) & ~1;
            previewMeta.exportCropTop = static_cast<int>(std::floor(previewMeta.exportCropTop * scaleY)) & ~1;
            previewMeta.exportCropWidth = std::max(16, static_cast<int>(std::round(previewMeta.exportCropWidth * scaleX)) & ~1);
            previewMeta.exportCropHeight = std::max(16, static_cast<int>(std::round(previewMeta.exportCropHeight * scaleY)) & ~1);
        }
        return renderFilteredCoreFromBayer16(
            subBayer, cameraMetadata, previewMeta, curveMode, monitorAsRec709,
            rec709ToTarget3x3, targetToRec7093x3, lutSize, lutRgbData, domainMin3, domainMax3, false,
            colorChroma, colorShadow);
    }

    cv::Mat ImageProcessor::renderFilteredLinearRgb16FromBayer16(
        const cv::Mat& bayerU16,
        const RawCameraMetadata& cameraMetadata,
        const RawImageMetadata& imageMetadata,
        const int curveMode,
        const bool monitorAsRec709,
        const float* rec709ToTarget3x3,
        const float* targetToRec7093x3,
        const int lutSize,
        const float* lutRgbData,
        const float* domainMin3,
        const float* domainMax3,
        const float colorChroma,
        const float colorShadow)
    {
        return renderFilteredCoreFromBayer16(
            bayerU16, cameraMetadata, imageMetadata, curveMode, monitorAsRec709,
            rec709ToTarget3x3, targetToRec7093x3, lutSize, lutRgbData, domainMin3, domainMax3, true,
            colorChroma, colorShadow);
    }
}
