#ifndef RawImageMetadata_hpp
#define RawImageMetadata_hpp

#include "motioncam/Color.h"
#include "motioncam/Settings.h"
#include "motioncam/Types.h"

#include <string>
#include <vector>

#include <opencv2/opencv.hpp>

namespace motioncam {
    struct RawImageMetadata
    {
        RawImageMetadata() :
            dynamicWhiteLevel(0),
            exposureTime(0),
            iso(0),
            exposureCompensation(0),
            timestampNs(0),
            recvdTimestampMs(0),
            screenOrientation(ScreenOrientation::PORTRAIT),
            rawType(RawType::ZSL),
            shutterAngleDeg(0.0f),
            wbKelvin(0),
            wbTint(0.0f),
            focusDistanceDiopters(-1.0f),
            aeLocked(false),
            afLocked(false),
            exportFrameRateNum(24),
            exportFrameRateDen(1),
            exportFrameIndex(0),
            exportStartTimecodeFrames(0),
            exportCropLeft(0),
            exportCropTop(0),
            exportCropWidth(0),
            exportCropHeight(0),
            exportBurnCrop(false),
            baselineExposureEv(0.0f)
        {
        }

        RawImageMetadata(const RawImageMetadata& other) :
            dynamicBlackLevel(other.dynamicBlackLevel),
            dynamicWhiteLevel(other.dynamicWhiteLevel),
            asShot(other.asShot),
            colorMatrix1(other.colorMatrix1.clone()),
            colorMatrix2(other.colorMatrix2.clone()),
            calibrationMatrix1(other.calibrationMatrix1.clone()),
            calibrationMatrix2(other.calibrationMatrix2.clone()),
            forwardMatrix1(other.forwardMatrix1.clone()),
            forwardMatrix2(other.forwardMatrix2.clone()),
            exposureTime(other.exposureTime),
            iso(other.iso),
            exposureCompensation(other.exposureCompensation),
            timestampNs(other.timestampNs),
            recvdTimestampMs(other.recvdTimestampMs),
            screenOrientation(other.screenOrientation),
            rawType(other.rawType),
            noiseProfile(other.noiseProfile),
            shutterAngleDeg(other.shutterAngleDeg),
            wbKelvin(other.wbKelvin),
            wbTint(other.wbTint),
            focusDistanceDiopters(other.focusDistanceDiopters),
            aeLocked(other.aeLocked),
            afLocked(other.afLocked),
            exportFrameRateNum(other.exportFrameRateNum),
            exportFrameRateDen(other.exportFrameRateDen),
            exportFrameIndex(other.exportFrameIndex),
            exportStartTimecodeFrames(other.exportStartTimecodeFrames),
            exportCropLeft(other.exportCropLeft),
            exportCropTop(other.exportCropTop),
            exportCropWidth(other.exportCropWidth),
            exportCropHeight(other.exportCropHeight),
            exportBurnCrop(other.exportBurnCrop),
            baselineExposureEv(other.baselineExposureEv),
            faceRectsNorm(other.faceRectsNorm),
            lensShadingMap(other.lensShadingMap)
        {
        }

        RawImageMetadata(RawImageMetadata&& other) noexcept :
            dynamicBlackLevel(std::move(other.dynamicBlackLevel)),
            dynamicWhiteLevel(other.dynamicWhiteLevel),
            asShot(std::move(other.asShot)),
            colorMatrix1(std::move(other.colorMatrix1)),
            colorMatrix2(std::move(other.colorMatrix2)),
            calibrationMatrix1(std::move(other.calibrationMatrix1)),
            calibrationMatrix2(std::move(other.calibrationMatrix2)),
            forwardMatrix1(std::move(other.forwardMatrix1)),
            forwardMatrix2(std::move(other.forwardMatrix2)),
            exposureTime(other.exposureTime),
            iso(other.iso),
            exposureCompensation(other.exposureCompensation),
            timestampNs(other.timestampNs),
            recvdTimestampMs(other.recvdTimestampMs),
            screenOrientation(other.screenOrientation),
            rawType(other.rawType),
            noiseProfile(std::move(other.noiseProfile)),
            shutterAngleDeg(other.shutterAngleDeg),
            wbKelvin(other.wbKelvin),
            wbTint(other.wbTint),
            focusDistanceDiopters(other.focusDistanceDiopters),
            aeLocked(other.aeLocked),
            afLocked(other.afLocked),
            exportFrameRateNum(other.exportFrameRateNum),
            exportFrameRateDen(other.exportFrameRateDen),
            exportFrameIndex(other.exportFrameIndex),
            exportStartTimecodeFrames(other.exportStartTimecodeFrames),
            exportCropLeft(other.exportCropLeft),
            exportCropTop(other.exportCropTop),
            exportCropWidth(other.exportCropWidth),
            exportCropHeight(other.exportCropHeight),
            exportBurnCrop(other.exportBurnCrop),
            baselineExposureEv(other.baselineExposureEv),
            faceRectsNorm(std::move(other.faceRectsNorm)),
            lensShadingMap(std::move(other.lensShadingMap))
        {
        }

        RawImageMetadata& operator=(const RawImageMetadata &obj) {
            if (this == &obj)
                return *this;

            dynamicBlackLevel = obj.dynamicBlackLevel;
            dynamicWhiteLevel = obj.dynamicWhiteLevel;
            asShot = obj.asShot;
            colorMatrix1 = obj.colorMatrix1.clone();
            colorMatrix2 = obj.colorMatrix2.clone();
            calibrationMatrix1 = obj.calibrationMatrix1.clone();
            calibrationMatrix2 = obj.calibrationMatrix2.clone();
            forwardMatrix1 = obj.forwardMatrix1.clone();
            forwardMatrix2 = obj.forwardMatrix2.clone();
            exposureTime = obj.exposureTime;
            iso = obj.iso;
            exposureCompensation = obj.exposureCompensation;
            timestampNs = obj.timestampNs;
            recvdTimestampMs = obj.recvdTimestampMs;
            screenOrientation = obj.screenOrientation;
            rawType = obj.rawType;
            noiseProfile = obj.noiseProfile;
            shutterAngleDeg = obj.shutterAngleDeg;
            wbKelvin = obj.wbKelvin;
            wbTint = obj.wbTint;
            focusDistanceDiopters = obj.focusDistanceDiopters;
            aeLocked = obj.aeLocked;
            afLocked = obj.afLocked;
            exportFrameRateNum = obj.exportFrameRateNum;
            exportFrameRateDen = obj.exportFrameRateDen;
            exportFrameIndex = obj.exportFrameIndex;
            exportStartTimecodeFrames = obj.exportStartTimecodeFrames;
            exportCropLeft = obj.exportCropLeft;
            exportCropTop = obj.exportCropTop;
            exportCropWidth = obj.exportCropWidth;
            exportCropHeight = obj.exportCropHeight;
            exportBurnCrop = obj.exportBurnCrop;
            baselineExposureEv = obj.baselineExposureEv;
            faceRectsNorm = obj.faceRectsNorm;
            lensShadingMap = obj.lensShadingMap;

            return *this;
        }

        std::vector<float> dynamicBlackLevel;
        float dynamicWhiteLevel;

        cv::Vec3f asShot;

        cv::Mat colorMatrix1;
        cv::Mat colorMatrix2;

        cv::Mat calibrationMatrix1;
        cv::Mat calibrationMatrix2;

        cv::Mat forwardMatrix1;
        cv::Mat forwardMatrix2;

        int64_t exposureTime;
        int32_t iso;
        int32_t exposureCompensation;
        int64_t timestampNs;
        int64_t recvdTimestampMs;
        ScreenOrientation screenOrientation;
        RawType rawType;
        std::vector<double> noiseProfile;
        float shutterAngleDeg;
        int32_t wbKelvin;
        float wbTint;
        float focusDistanceDiopters;
        bool aeLocked;
        bool afLocked;
        int32_t exportFrameRateNum;
        int32_t exportFrameRateDen;
        int64_t exportFrameIndex;
        int64_t exportStartTimecodeFrames;
        int32_t exportCropLeft;
        int32_t exportCropTop;
        int32_t exportCropWidth;
        int32_t exportCropHeight;
        bool exportBurnCrop;
        float baselineExposureEv;
        std::vector<cv::Vec4f> faceRectsNorm; // normalized [left, top, right, bottom] in active sensor coords [0..1]
        
        void updateShadingMap(const std::vector<cv::Mat>& shadingMap) {
            this->lensShadingMap = shadingMap;
        }
        
        const std::vector<cv::Mat>& shadingMap() const {
            return lensShadingMap;
        }
        
    private:
        std::vector<cv::Mat> lensShadingMap;
    };

} // namespace motioncam

#endif /* RawImageMetadata_hpp */
