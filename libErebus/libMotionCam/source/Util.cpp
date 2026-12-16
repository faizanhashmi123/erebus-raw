#include "motioncam/Util.h"
#include "motioncam/Exceptions.h"
#include "motioncam/ImageProcessor.h"
#include "motioncam/RawImageMetadata.h"
#include "motioncam/RawImageBuffer.h"
#include "motioncam/RawCameraMetadata.h"
#include "motioncam/RawContainer.h"
#include "motioncam/Measure.h"

#include <cmath>
#include <fstream>
#include <zstd.h>

#if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
    #include <unistd.h>
#endif

#include <dng/dng_host.h>
#include <dng/dng_negative.h>
#include <dng/dng_camera_profile.h>
#include <dng/dng_color_space.h>
#include <dng/dng_hue_sat_map.h>
#include <dng/dng_tone_curve.h>
#include <dng/dng_tag_values.h>
#include <dng/dng_utils.h>
#include <dng/dng_file_stream.h>
#include <dng/dng_memory_stream.h>
#include <dng/dng_image_writer.h>
#include <dng/dng_render.h>
#include <dng/dng_gain_map.h>
#include <dng/dng_exif.h>
#include <dng/dng_preview.h>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

using std::string;
using std::vector;
using std::ios;
using std::set;

#if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)

class dng_fd_stream : public dng_stream {
public:
    dng_fd_stream(const int fd, bool output) :
        dng_stream ((dng_abort_sniffer *) nullptr, kDefaultBufferSize, 0),
    fFd(fd)
    {
        if(fd < 0)
            ThrowFileIsDamaged();
    }
    
    ~dng_fd_stream () override {
        if (fFd < 0)
            return;

        fsync(fFd);
        close(fFd);
    }

    uint64 DoGetLength () override {
        if (lseek (fFd, 0, SEEK_END) < 0) {
            ThrowReadFile ();
        }
        
        return (uint64) lseek(fFd, 0, SEEK_CUR);
    }
            
    void DoRead(void *data, uint32 count, uint64 offset) override {
        if (lseek (fFd, (long) offset, SEEK_SET) < 0) {
            ThrowReadFile ();
        }
        
        auto bytesRead = (uint32) read (fFd, data, count);
        
        if (bytesRead != count) {
            ThrowReadFile ();
        }
    }
    
    void DoWrite(const void *data, uint32 count, uint64 offset) override {
        if (lseek (fFd, (uint32) offset, SEEK_SET) < 0) {
            ThrowWriteFile ();
        }
                
        auto bytesWritten = (uint32) write (fFd, data, count);

        if (bytesWritten != count) {
            ThrowWriteFile ();
        }
    }
    
private:
    int fFd;
};

#endif

namespace motioncam {
    namespace util {
        CloseableFd::CloseableFd(const int fd) : mFd(fd) {
        }
    
        CloseableFd::~CloseableFd() {
            #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                if(mFd >= 0)
                    close(mFd);
            #endif
        }
    
        //
        // Very basic zip writer
        //
    
        ZipWriter::ZipWriter(const int fd, bool append) : mFile(nullptr), mZip{ 0 }, mCommited(false) {
            if(append) {
                mFile = fdopen(fd, "w");

                int result = mz_zip_reader_init_cfile(&mZip, mFile, 0, 0);
                
                if(!result) {
                    throw IOException("Failed to init reader err: " + std::string(mz_zip_get_error_string(mz_zip_get_last_error(&mZip))));
                }
                
                result = mz_zip_writer_init_from_reader(&mZip, nullptr);
                if(!result) {
                    throw IOException("Failed to convert to writer err: " + std::string(mz_zip_get_error_string(mz_zip_get_last_error(&mZip))));
                }
            }
            else {
                mFile = fdopen(fd, "w");
                
                int result = mz_zip_writer_init_cfile(&mZip, mFile, 0);
                
                if(!result) {
                    throw IOException("Can't create err: " + std::string(mz_zip_get_error_string(mz_zip_get_last_error(&mZip))));
                }
            }
        }
    
        ZipWriter::ZipWriter(const string& filename, bool append) : mZip{ 0 }, mFile(nullptr), mCommited(false) {
            if(append) {
                if(!mz_zip_reader_init_file(&mZip, filename.c_str(), 0)) {
                    throw IOException("Can't read " + filename);
                }

                if(!mz_zip_writer_init_from_reader(&mZip, filename.c_str())) {
                    throw IOException("Can't append to " + filename);
                }
            }
            else {
                if(!mz_zip_writer_init_file(&mZip, filename.c_str(), 0)) {
                    throw IOException("Can't create " + filename);
                }
            }
        }
    
        void ZipWriter::addFile(const std::string& filename, const std::string& data) {
            addFile(filename, vector<uint8_t>(data.begin(), data.end()), data.size());
        }

        void ZipWriter::addFile(const std::string& filename, const std::vector<uint8_t>& data, const size_t numBytes) {
            addFile(filename, data.data(), numBytes);
        }
    
        void ZipWriter::addFile(const std::string& filename, const void* data, const size_t numBytes) {
            if(mCommited) {
                throw IOException("Can't add " + filename + " because archive has been commited");
            }
            
            if(!mz_zip_writer_add_mem(&mZip, filename.c_str(), data, numBytes, MZ_NO_COMPRESSION)) {
                throw IOException("Can't add " + filename);
            }
        }
    
        void ZipWriter::commit() {
            if(!mz_zip_writer_finalize_archive(&mZip)) {
                throw IOException("Failed to finalize archive!");
            }
        
            if(!mz_zip_writer_end(&mZip)) {
                throw IOException("Failed to complete archive!");
            }
            
            mCommited = true;
            
            if(mFile) {
                fflush(mFile);
            }
        }
        
        ZipWriter::~ZipWriter() {
            if(!mCommited) {
                mz_zip_writer_finalize_archive(&mZip);
                mz_zip_writer_end(&mZip);
            }
            
            if(mFile) {
                fclose(mFile);
            }
        }
    
        //
        // Very basic zip reader
        //

        ZipReader::ZipReader(FILE* file) : mZip{ 0 }, mFile(file)
        {
            if(!mz_zip_reader_init_cfile(&mZip, mFile, 0, 0)) {
                throw IOException("Can't read from file");
            }
            
            auto numFiles = mz_zip_reader_get_num_files(&mZip);
            char entry[512];

            for(auto i = 0; i < numFiles; i++) {
                auto len = mz_zip_reader_get_filename(&mZip, i, entry, 512);
                if(len == 0) {
                    throw IOException("Failed to parse entry");
                }
                
                mFiles.emplace_back(entry, len - 1);
            }
        }

        ZipReader::ZipReader(const string& filename) : mFile(nullptr), mZip{ 0 } {
            if(!mz_zip_reader_init_file(&mZip, filename.c_str(), 0)) {
                throw IOException("Can't read " + filename);
            }
            
            auto numFiles = mz_zip_reader_get_num_files(&mZip);
            char entry[512];

            for(auto i = 0; i < numFiles; i++) {
                auto len = mz_zip_reader_get_filename(&mZip, i, entry, 512);
                if(len == 0) {
                    throw IOException("Failed to parse " + filename);
                }
                
                mFiles.emplace_back(entry, len - 1);
            }
        }
    
        ZipReader::~ZipReader() {
            mz_zip_reader_end(&mZip);
            
            if(mFile) {
                fclose(mFile);
            }
        }
    
        void ZipReader::read(const std::string& filename, std::string& output) {
            vector<uint8_t> tmp;
            
            read(filename, tmp);
            
            output = std::string(tmp.begin(), tmp.end());
        }
    
        void ZipReader::read(const string& filename, vector<uint8_t>& output) {
            auto it = std::find(mFiles.begin(), mFiles.end(), filename);
            if(it == mFiles.end()) {
                throw IOException("Unable to find " + filename);
            }
            
            size_t index = it - mFiles.begin();
            mz_zip_archive_file_stat stat;
            
            if (!mz_zip_reader_file_stat(&mZip, static_cast<mz_uint>(index), &stat))
                throw IOException("Failed to stat " + filename);

            // Resize output
            output.resize(stat.m_uncomp_size);
            
            if(!mz_zip_reader_extract_to_mem(&mZip, static_cast<mz_uint>(index), &output[0], output.size(), 0)) {
                throw IOException("Failed to load " + filename);
            }
        }
    
        const std::vector<std::string>& ZipReader::getFiles() const {
            return mFiles;
        }
    
        //

        void ReadCompressedFile(const string& inputPath, vector<uint8_t>& output) {
            std::ifstream file(inputPath, std::ios::binary);
            
            if (file.eof() || file.fail())
                throw IOException("Can't read file " + inputPath);

            const size_t buffInSize = ZSTD_DStreamInSize();
            const size_t buffOutSize = ZSTD_DStreamOutSize();

            vector<uint8_t> buffIn(buffInSize);
            vector<uint8_t> buffOut(buffOutSize);

            std::shared_ptr<ZSTD_DCtx> ctx(ZSTD_createDCtx(), ZSTD_freeDCtx);

            size_t err = 0;
            
            while(!file.eof() || !file.fail()) {
                file.read(reinterpret_cast<char*>(buffIn.data()), buffInSize);
                size_t readBytes = file.gcount();
                
                ZSTD_inBuffer inputBuffer = { buffIn.data(), readBytes, 0 };
                
                while (inputBuffer.pos < inputBuffer.size) {
                    ZSTD_outBuffer outputBuffer = { buffOut.data(), buffOut.size(), 0 };

                    err = ZSTD_decompressStream(ctx.get(), &outputBuffer, &inputBuffer);
                    if(ZSTD_isError(err)) {
                        throw IOException("Failed to decompress file " + inputPath + " error: " + ZSTD_getErrorName(err));
                    }
                    
                    output.insert(output.end(), buffOut.begin(), buffOut.end());
                }
            }

            if (err != 0) {
                throw IOException("Failed to decompress file " + inputPath + " input is truncated." + ZSTD_getErrorName(err));
            }
        }
    
        void WriteCompressedFile(const vector<uint8_t>& data, const string& outputPath) {
            std::ofstream file(outputPath, std::ios::binary);
            
            // If we have a problem
            if(!file.is_open() || file.fail()) {
                throw IOException("Cannot write to " + outputPath);
            }

            // Create compression context
            std::shared_ptr<ZSTD_CCtx> ctx(ZSTD_createCCtx(), ZSTD_freeCCtx);
            
            const size_t buffInSize = ZSTD_CStreamInSize();
            const size_t buffOutSize = ZSTD_CStreamOutSize();

            vector<uint8_t> buffOut(buffOutSize);
            
            ZSTD_CCtx_setParameter(ctx.get(), ZSTD_c_compressionLevel, 1);
            ZSTD_CCtx_setParameter(ctx.get(), ZSTD_c_checksumFlag, 1);
            
            size_t pos = 0;
            bool lastChunk = false;
            
            while (!lastChunk) {
                size_t read = buffInSize;
                
                if(pos + buffInSize >= data.size()) {
                    read = data.size() - pos;
                    lastChunk = true;
                }

                const ZSTD_EndDirective mode = lastChunk ? ZSTD_e_end : ZSTD_e_continue;
                const char* buffIn = reinterpret_cast<const char*>(data.data() + pos);
                
                ZSTD_inBuffer input = { buffIn, read, 0 };
                
                int finished;
                
                do {
                   ZSTD_outBuffer output = { buffOut.data(), buffOutSize, 0 };
                   const size_t remaining = ZSTD_compressStream2(ctx.get(), &output, &input, mode);
                   
                    file.write(reinterpret_cast<char*>(buffOut.data()), output.pos);
                    
                    if(file.fail()) {
                        throw IOException("Cannot write to " + outputPath);
                    }
                    
                   finished = lastChunk ? (remaining == 0) : (input.pos == input.size);
                } while (!finished);
                
                pos += read;
            }
        }

        void ReadFile(const string& inputPath, vector<uint8_t>& output) {
            std::ifstream file(inputPath, std::ios::binary);
            
            if (file.eof() || file.fail())
                throw IOException("Can't read file " + inputPath);
            
            file.seekg(0, ios::end);
            
            std::streampos fileSize = file.tellg();
            
            output.resize(fileSize);
            
            file.seekg(0, ios::beg);
            
            file.read(reinterpret_cast<char*>(&output[0]), fileSize);
            
            file.close();
        }

        void WriteFile(const uint8_t* data, size_t size, const std::string& outputPath) {
            std::ofstream file(outputPath, std::ios::binary);
            
            // If we have a problem
            if(!file.is_open() || file.fail()) {
                throw IOException("Cannot write to " + outputPath);
            }
            
            file.write( (char*) data, size );
            
            // Error writing this file?
            if(file.fail()) {
                file.close();

                throw IOException("Cannot write " + outputPath);
            }
            
            file.close();
        }

        json11::Json ReadJsonFromFile(const string& path) {
            // Read file to string
            std::ifstream file(path);
            string str, err;
            
            if(file.eof() || file.fail()) {
                throw IOException("Cannot open JSON file: " + path);
            }
            
            file.seekg(0, ios::end);
            
            str.reserve(file.tellg());
            
            file.seekg(0, ios::beg);
            
            str.assign((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
            
            // Parse the metadata
            json11::Json metadata = json11::Json::parse(str, err);
            
            if(!err.empty()) {
                throw IOException("Cannot parse JSON file: " + path);
            }
            
            return metadata;
        }

        void GetBasePath(const std::string& path, std::string& basePath, std::string& filename) {
            size_t index = path.find_last_of('/');
            if(index == std::string::npos) {
                basePath = "";
                filename = path;
                return;
            }
            
            basePath = path.substr(0, index);
            filename = path.substr(index + 1, path.size());
        }
    
        cv::Mat BuildRawImage(std::vector<cv::Mat> channels, int cropX, int cropY) {
            const uint32_t height = channels[0].rows * 2;
            const uint32_t width  = channels[1].cols * 2;
            
            cv::Mat outputImage(height, width, CV_16U);
            
            for (int y = 0; y < height; y+=2) {
                auto* outRow1 = outputImage.ptr<uint16_t>(y);
                auto* outRow2 = outputImage.ptr<uint16_t>(y + 1);
                
                int ry = y / 2;
                
                const uint16_t* inC0 = channels[0].ptr<uint16_t>(ry);
                const uint16_t* inC1 = channels[1].ptr<uint16_t>(ry);
                const uint16_t* inC2 = channels[2].ptr<uint16_t>(ry);
                const uint16_t* inC3 = channels[3].ptr<uint16_t>(ry);
                
                for(int x = 0; x < width; x+=2) {
                    int rx = x / 2;
                    
                    outRow1[x]      = inC0[rx];
                    outRow1[x + 1]  = inC1[rx];
                    outRow2[x]      = inC2[rx];
                    outRow2[x + 1]  = inC3[rx];
                }
            }
            
            return outputImage(cv::Rect(cropX, cropY, width - cropX*2, height - cropY*2)).clone();
        }

        namespace {
            void PopulateCommonDngTagsAndExif(
                    dng_negative& negative,
                    const RawCameraMetadata& cameraMetadata,
                    const RawImageMetadata& imageMetadata,
                    const ScreenOrientation orientation,
                    const int width,
                    const int height,
                    const int cropL,
                    const int cropT,
                    const int cropW,
                    const int cropH,
                    const bool burnCrop)
            {
                negative.SetModelName("Erebus RAW");
                negative.SetLocalName("Erebus RAW");
                negative.SetColorKeys(colorKeyRed, colorKeyGreen, colorKeyBlue);
                negative.SetColorChannels(3);

                negative.SetDefaultScale(dng_urational(1,1), dng_urational(1,1));
                negative.SetActiveArea(dng_rect(0, 0, height, width));
                if (burnCrop) {
                    negative.SetDefaultCropOrigin(0, 0);
                    negative.SetDefaultCropSize(width, height);
                } else {
                    negative.SetDefaultCropOrigin(cropL, cropT);
                    negative.SetDefaultCropSize(cropW, cropH);
                }

                auto exif = negative.Metadata().GetExif();
                exif->SetExposureTime(imageMetadata.exposureTime / 1.0e9, false);
                exif->fISOSpeedRatings[0] = imageMetadata.iso;
                exif->fISOSpeedRatings[1] = imageMetadata.iso;
                exif->fISOSpeedRatings[2] = imageMetadata.iso;
                if (!cameraMetadata.apertures.empty()) {
                    exif->SetApertureValue(cameraMetadata.apertures[0]);
                }

                const int32_t fpsNum = imageMetadata.exportFrameRateNum > 0 ? imageMetadata.exportFrameRateNum : 24;
                const int32_t fpsDen = imageMetadata.exportFrameRateDen > 0 ? imageMetadata.exportFrameRateDen : 1;
                const double exactFps = static_cast<double>(fpsNum) / static_cast<double>(fpsDen);
                const int nominalBase = std::max(1, static_cast<int>(std::llround(exactFps)));
                const int64_t dayFrames = 24LL * 3600LL * static_cast<int64_t>(nominalBase);
                const int64_t startTc = std::max<int64_t>(0, imageMetadata.exportStartTimecodeFrames);
                const int64_t frameOffset = std::max<int64_t>(0, imageMetadata.exportFrameIndex);
                const int64_t safeIdx = (startTc + frameOffset) % dayFrames;
                const int ff = static_cast<int>(safeIdx % nominalBase);
                const int64_t totalSec = safeIdx / nominalBase;
                const int ss = static_cast<int>(totalSec % 60);
                const int mm = static_cast<int>((totalSec / 60) % 60);
                const int hh = static_cast<int>((totalSec / 3600) % 24);
                auto toBcd = [](int val) -> uint8 {
                    return static_cast<uint8>(((val / 10) << 4) | (val % 10));
                };
                exif->fHasCinemaTimeCode = true;
                exif->fCinemaTimeCode[0] = toBcd(ff);
                exif->fCinemaTimeCode[1] = toBcd(ss);
                exif->fCinemaTimeCode[2] = toBcd(mm);
                exif->fCinemaTimeCode[3] = toBcd(hh);
                exif->fCinemaTimeCode[4] = 0;
                exif->fCinemaTimeCode[5] = 0;
                exif->fCinemaTimeCode[6] = 0;
                exif->fCinemaTimeCode[7] = 0;
                exif->fCinemaFrameRate = dng_srational(fpsNum, fpsDen);

                dng_orientation dngOrientation;
                switch(orientation)
                {
                    default:
                    case ScreenOrientation::PORTRAIT:
                        dngOrientation = dng_orientation::Rotate90CW();
                        break;
                    case ScreenOrientation::REVERSE_PORTRAIT:
                        dngOrientation = dng_orientation::Rotate90CCW();
                        break;
                    case ScreenOrientation::LANDSCAPE:
                        dngOrientation = dng_orientation::Normal();
                        break;
                    case ScreenOrientation::REVERSE_LANDSCAPE:
                        dngOrientation = dng_orientation::Rotate180();
                        break;
                }
                negative.SetBaseOrientation(dngOrientation);
            }
        }

        static bool appendJpegPreviewFromBgr8(
                dng_host& host,
                dng_preview_list& previewList,
                const cv::Mat& bgr8,
                const int maxLongSide,
                const bool isPrimary,
                const char* settingsName = nullptr)
        {
            if (bgr8.empty() || bgr8.type() != CV_8UC3) return false;
            const int w = bgr8.cols;
            const int h = bgr8.rows;
            int outW = w;
            int outH = h;
            if (w >= h && w > maxLongSide) {
                outW = maxLongSide;
                outH = std::max(16, (h * maxLongSide) / w);
            } else if (h > w && h > maxLongSide) {
                outH = maxLongSide;
                outW = std::max(16, (w * maxLongSide) / h);
            }
            cv::Mat resized = (outW == w && outH == h) ? bgr8 : cv::Mat();
            if (resized.empty()) {
                cv::resize(bgr8, resized, cv::Size(outW, outH), 0.0, 0.0, cv::INTER_AREA);
            }
            std::vector<uint8_t> jpgBytes;
            std::vector<int> jpgParams{ cv::IMWRITE_JPEG_QUALITY, isPrimary ? 88 : 82 };
            if (!cv::imencode(".jpg", resized, jpgBytes, jpgParams) || jpgBytes.empty()) {
                return false;
            }
            AutoPtr<dng_jpeg_preview> jpegPreview(new dng_jpeg_preview());
            jpegPreview->fInfo.fIsPrimary = isPrimary;
            jpegPreview->fInfo.fApplicationName.Set("Erebus RAW");
            if (settingsName != nullptr && settingsName[0] != '\0') {
                jpegPreview->fInfo.fSettingsName.Set(settingsName);
            }
            jpegPreview->fInfo.fColorSpace = previewColorSpace_sRGB;
            jpegPreview->fPreviewSize = dng_point(outH, outW);
            jpegPreview->fPhotometricInterpretation = piYCbCr;
            jpegPreview->fYCbCrSubSampling = dng_point(2, 2);
            jpegPreview->fYCbCrPositioning = 2;
            jpegPreview->fCompressedData.Reset(host.Allocate(static_cast<uint32>(jpgBytes.size())));
            std::memcpy(jpegPreview->fCompressedData->Buffer(), jpgBytes.data(), jpgBytes.size());
            AutoPtr<dng_preview> basePreview(jpegPreview.Release());
            previewList.Append(basePreview);
            return true;
        }

        static inline float srgbEncodeScalar(float lin) {
            lin = std::max(0.0f, lin);
            return (lin <= 0.0031308f) ? (12.92f * lin) : (1.055f * std::pow(lin, 1.0f / 2.4f) - 0.055f);
        }

        static inline float srgbDecodeScalar(float enc) {
            enc = std::max(0.0f, enc);
            return (enc <= 0.04045f) ? (enc / 12.92f) : std::pow((enc + 0.055f) / 1.055f, 2.4f);
        }

        static void applyLutToDngCameraProfile(dng_camera_profile& profile, const DngLutProfileConfig& cfg) {
            const dng_matrix proToSrgb = dng_space_sRGB::Get().MatrixFromPCS() * dng_space_ProPhoto::Get().MatrixToPCS();
            const dng_matrix srgbToPro = dng_space_ProPhoto::Get().MatrixFromPCS() * dng_space_sRGB::Get().MatrixToPCS();

            auto evalLutInProPhoto = [&](float rp, float gp, float bp, float& outRp, float& outGp, float& outBp) {
                float r709 = static_cast<float>(proToSrgb[0][0] * rp + proToSrgb[0][1] * gp + proToSrgb[0][2] * bp);
                float g709 = static_cast<float>(proToSrgb[1][0] * rp + proToSrgb[1][1] * gp + proToSrgb[1][2] * bp);
                float b709 = static_cast<float>(proToSrgb[2][0] * rp + proToSrgb[2][1] * gp + proToSrgb[2][2] * bp);
                ImageProcessor::applyLookChainLinearRec709(
                    r709, g709, b709,
                    cfg.curveMode, cfg.monitorAsRec709,
                    cfg.rec709ToTarget3x3, cfg.targetToRec7093x3,
                    cfg.lutSize, cfg.lutRgbData, cfg.domainMin3, cfg.domainMax3,
                    cfg.colorChroma, cfg.colorShadow);
                outRp = std::max(0.0f, static_cast<float>(srgbToPro[0][0] * r709 + srgbToPro[0][1] * g709 + srgbToPro[0][2] * b709));
                outGp = std::max(0.0f, static_cast<float>(srgbToPro[1][0] * r709 + srgbToPro[1][1] * g709 + srgbToPro[1][2] * b709));
                outBp = std::max(0.0f, static_cast<float>(srgbToPro[2][0] * r709 + srgbToPro[2][1] * g709 + srgbToPro[2][2] * b709));
            };

            // 1. Neutral ProfileToneCurve (monotone in linear ProPhoto [0, 1])
            constexpr int kTonePts = 17;
            dng_tone_curve toneCurve;
            toneCurve.fCoord.resize(kTonePts);
            std::vector<double> toneH(kTonePts), toneV(kTonePts);
            for (int i = 0; i < kTonePts; ++i) {
                const double uSrgb = static_cast<double>(i) / static_cast<double>(kTonePts - 1);
                const double hLin = (i == 0) ? 0.0 : (i == kTonePts - 1) ? 1.0 : static_cast<double>(srgbDecodeScalar(static_cast<float>(uSrgb)));
                float rp = 0.0f, gp = 0.0f, bp = 0.0f;
                evalLutInProPhoto(static_cast<float>(hLin), static_cast<float>(hLin), static_cast<float>(hLin), rp, gp, bp);
                double vLin = std::max(0.0, std::min(1.0, 0.2880 * rp + 0.7119 * gp + 0.0001 * bp));
                if (i == kTonePts - 1) {
                    vLin = std::max(vLin, 0.995);
                }
                if (i > 0 && vLin < toneV[i - 1]) {
                    vLin = toneV[i - 1];
                }
                toneH[i] = hLin;
                toneV[i] = std::min(1.0, vLin);
                toneCurve.fCoord[i] = dng_point_real64(hLin, toneV[i]);
            }
            if (toneCurve.IsValid()) {
                profile.SetToneCurve(toneCurve);
            }

            // Helper: invert monotone toneCurve(x) = y so LookTable (pre-ToneCurve) + ToneCurve compose cleanly
            auto invertToneCurveLin = [&](float yTarget) -> float {
                const double y = std::max(0.0, std::min(1.0, static_cast<double>(yTarget)));
                if (y <= toneV.front()) return 0.0f;
                if (y >= toneV.back()) return 1.0f;
                for (int i = 1; i < kTonePts; ++i) {
                    if (y <= toneV[i] && toneV[i] > toneV[i - 1] + 1e-6) {
                        const double t = (y - toneV[i - 1]) / (toneV[i] - toneV[i - 1]);
                        return static_cast<float>(toneH[i - 1] + t * (toneH[i] - toneH[i - 1]));
                    }
                }
                return static_cast<float>(y);
            };

            // 2. 3D ProfileLookTable (encoding_sRGB for smooth V indexing)
            constexpr uint32 kHues = 30;
            constexpr uint32 kSats = 12;
            constexpr uint32 kVals = 8;
            dng_hue_sat_map lookTable;
            lookTable.SetDivisions(kHues, kSats, kVals);
            for (uint32 vIdx = 0; vIdx < kVals; ++vIdx) {
                const float vSrgb = std::max(0.03f, static_cast<float>(vIdx) / static_cast<float>(kVals - 1));
                const float vLin = srgbDecodeScalar(vSrgb);
                for (uint32 hIdx = 0; hIdx < kHues; ++hIdx) {
                    const float h06 = (static_cast<float>(hIdx) / static_cast<float>(kHues)) * 6.0f;
                    for (uint32 sIdx = 0; sIdx < kSats; ++sIdx) {
                        dng_hue_sat_map::HSBModify mod{ 0.0f, 1.0f, 1.0f };
                        if (sIdx > 0) {
                            const float sat = static_cast<float>(sIdx) / static_cast<float>(kSats - 1);
                            real32 rp = 0.0f, gp = 0.0f, bp = 0.0f;
                            DNG_HSVtoRGB(h06, sat, vLin, rp, gp, bp);
                            float outRp = 0.0f, outGp = 0.0f, outBp = 0.0f;
                            evalLutInProPhoto(rp, gp, bp, outRp, outGp, outBp);
                            real32 hOut = 0.0f, sOut = 0.0f, vOutLin = 0.0f;
                            DNG_RGBtoHSV(outRp, outGp, outBp, hOut, sOut, vOutLin);

                            float dHue = (hOut - h06) * 60.0f;
                            while (dHue > 180.0f) dHue -= 360.0f;
                            while (dHue < -180.0f) dHue += 360.0f;
                            mod.fHueShift = (sOut > 0.02f) ? std::max(-60.0f, std::min(60.0f, dHue)) : 0.0f;
                            mod.fSatScale = std::max(0.0f, std::min(3.0f, sOut / sat));
                            const float vPreLin = invertToneCurveLin(vOutLin);
                            const float vPreSrgb = srgbEncodeScalar(vPreLin);
                            mod.fValScale = std::max(0.25f, std::min(3.0f, vPreSrgb / vSrgb));
                        }
                        lookTable.SetDeltaKnownWriteable(hIdx, sIdx, vIdx, mod);
                    }
                }
            }
            profile.SetLookTableEncoding(encoding_sRGB);
            profile.SetLookTable(lookTable);
            if (!cfg.profileName.empty()) {
                profile.SetName(cfg.profileName.c_str());
            }
        }

        static void WriteDngInternal(
                cv::Mat rawImage,
                const RawCameraMetadata& cameraMetadata,
                const RawImageMetadata& imageMetadata,
                const ScreenOrientation orientation,
                const bool enableCompression,
                const bool saveShadingMap,
                const DngLutProfileConfig* lutCfg,
                dng_stream& dngStream)
        {
            const int fullW = rawImage.cols;
            const int fullH = rawImage.rows;

            int cropL = 0;
            int cropT = 0;
            int cropW = fullW;
            int cropH = fullH;
            if (imageMetadata.exportCropWidth > 0 && imageMetadata.exportCropHeight > 0 && fullW >= 16 && fullH >= 16) {
                cropL = (std::max(0, std::min(fullW - 16, imageMetadata.exportCropLeft))) & ~1;
                cropT = (std::max(0, std::min(fullH - 16, imageMetadata.exportCropTop))) & ~1;
                cropW = (std::max(16, std::min(fullW - cropL, imageMetadata.exportCropWidth))) & ~1;
                cropH = (std::max(16, std::min(fullH - cropT, imageMetadata.exportCropHeight))) & ~1;
            }

            const bool burnCrop = imageMetadata.exportBurnCrop &&
                    (cropL > 0 || cropT > 0 || cropW < fullW || cropH < fullH);
            if (burnCrop) {
                rawImage = rawImage(cv::Rect(cropL, cropT, cropW, cropH)).clone();
            }

            const int width  = rawImage.cols;
            const int height = rawImage.rows;
            
            dng_host host;

            host.SetSaveLinearDNG(false);
            host.SetSaveDNGVersion(dngVersion_SaveDefault);
            
            AutoPtr<dng_negative> negative(host.Make_dng_negative());
            
            auto whiteLevel = cameraMetadata.getWhiteLevel(imageMetadata);
            const auto& blackLevel = cameraMetadata.getBlackLevel(imageMetadata);
            
            // Create lens shading map for each channel
            if(saveShadingMap && imageMetadata.shadingMap().size() >= 4) {
                // Rearrange the shading map channels to match the sensor layout
                const auto& rggbShadingMap = imageMetadata.shadingMap();
                bool shadingValid = true;
                for (int c = 0; c < 4; ++c) {
                    if (rggbShadingMap[c].empty() || rggbShadingMap[c].rows < 2 || rggbShadingMap[c].cols < 2) {
                        shadingValid = false;
                        break;
                    }
                }
                for(int c = 0; shadingValid && c < 4; c++) {
                    const int mapRows = rggbShadingMap[c].rows;
                    const int mapCols = rggbShadingMap[c].cols;
                    dng_point channelGainMapPoints(mapRows, mapCols);

                    AutoPtr<dng_gain_map> gainMap(new dng_gain_map(host.Allocator(),
                                                                   channelGainMapPoints,
                                                                   dng_point_real64(1.0 / mapRows,
                                                                                    1.0 / mapCols),
                                                                   dng_point_real64(0, 0),
                                                                   1));

                    for(int y = 0; y < mapRows; y++) {
                        for(int x = 0; x < mapCols; x++) {
                            if (burnCrop && mapRows > 1 && mapCols > 1 && fullW > 0 && fullH > 0) {
                                const double normY = (cropT + (static_cast<double>(y) / (mapRows - 1)) * height) / fullH;
                                const double normX = (cropL + (static_cast<double>(x) / (mapCols - 1)) * width) / fullW;
                                const int sy = std::max(0, std::min(mapRows - 1, static_cast<int>(std::llround(normY * (mapRows - 1)))));
                                const int sx = std::max(0, std::min(mapCols - 1, static_cast<int>(std::llround(normX * (mapCols - 1)))));
                                gainMap->Entry(y, x, 0) = rggbShadingMap[c].at<float>(sy, sx);
                            } else {
                                gainMap->Entry(y, x, 0) = rggbShadingMap[c].at<float>(y, x);
                            }
                        }
                    }

                    int left = 0;
                    int top  = 0;

                    if(c == 0) {
                        left = 0;
                        top = 0;
                    }
                    else if(c == 1) {
                        left = 1;
                        top = 0;
                    }
                    else if(c == 2) {
                        left = 0;
                        top = 1;
                    }
                    else if(c == 3) {
                        left = 1;
                        top = 1;
                    }

                    dng_rect gainMapArea(top, left, height, width);
                    AutoPtr<dng_opcode> gainMapOpCode(new dng_opcode_GainMap(dng_area_spec(gainMapArea, 0, 1, 2, 2), gainMap));

                    negative->OpcodeList2().Append(gainMapOpCode);
                }
            }
            
            negative->SetColorKeys(colorKeyRed, colorKeyGreen, colorKeyBlue);
            uint32_t phase;
            switch(cameraMetadata.sensorArrangment) {
                case ColorFilterArrangment::GRBG: phase = 0; break;
                default:
                case ColorFilterArrangment::RGGB: phase = 1; break;
                case ColorFilterArrangment::BGGR: phase = 2; break;
                case ColorFilterArrangment::GBRG: phase = 3; break;
            }
            negative->SetBayerMosaic(phase);
            negative->SetQuadBlacks(blackLevel[0],
                                    blackLevel[1],
                                    blackLevel[2],
                                    blackLevel[3]);
            negative->SetWhiteLevel(whiteLevel);
            negative->SetCameraNeutral(dng_vector_3(imageMetadata.asShot[0], imageMetadata.asShot[1], imageMetadata.asShot[2]));

            PopulateCommonDngTagsAndExif(*negative, cameraMetadata, imageMetadata, orientation,
                                         width, height, cropL, cropT, cropW, cropH, burnCrop);

            // Set up camera profile
            AutoPtr<dng_camera_profile> cameraProfile(new dng_camera_profile());
            
            // Color matrices
            cv::Mat color1 = cameraMetadata.colorMatrix1;
            cv::Mat color2 = cameraMetadata.colorMatrix2;
            
            dng_matrix_3by3 dngColor1 = dng_matrix_3by3(color1.at<float>(0, 0), color1.at<float>(0, 1), color1.at<float>(0, 2),
                                                        color1.at<float>(1, 0), color1.at<float>(1, 1), color1.at<float>(1, 2),
                                                        color1.at<float>(2, 0), color1.at<float>(2, 1), color1.at<float>(2, 2));
            
            dng_matrix_3by3 dngColor2 = dng_matrix_3by3(color2.at<float>(0, 0), color2.at<float>(0, 1), color2.at<float>(0, 2),
                                                        color2.at<float>(1, 0), color2.at<float>(1, 1), color2.at<float>(1, 2),
                                                        color2.at<float>(2, 0), color2.at<float>(2, 1), color2.at<float>(2, 2));
            
            cameraProfile->SetColorMatrix1(dngColor1);
            cameraProfile->SetColorMatrix2(dngColor2);
            
            // Forward matrices
            cv::Mat forward1 = cameraMetadata.forwardMatrix1;
            cv::Mat forward2 = cameraMetadata.forwardMatrix2;
            
            if(!forward1.empty() && !forward2.empty()) {
                dng_matrix_3by3 dngForward1 = dng_matrix_3by3( forward1.at<float>(0, 0), forward1.at<float>(0, 1), forward1.at<float>(0, 2),
                                                               forward1.at<float>(1, 0), forward1.at<float>(1, 1), forward1.at<float>(1, 2),
                                                               forward1.at<float>(2, 0), forward1.at<float>(2, 1), forward1.at<float>(2, 2) );
                
                dng_matrix_3by3 dngForward2 = dng_matrix_3by3( forward2.at<float>(0, 0), forward2.at<float>(0, 1), forward2.at<float>(0, 2),
                                                               forward2.at<float>(1, 0), forward2.at<float>(1, 1), forward2.at<float>(1, 2),
                                                               forward2.at<float>(2, 0), forward2.at<float>(2, 1), forward2.at<float>(2, 2) );
                
                cameraProfile->SetForwardMatrix1(dngForward1);
                cameraProfile->SetForwardMatrix2(dngForward2);
            }

            // Set camera calibration matrix
            cv::Mat calibration1 = cameraMetadata.calibrationMatrix1;
            cv::Mat calibration2 = cameraMetadata.calibrationMatrix2;

            if(!calibration1.empty() && !calibration2.empty()) {
                dng_matrix_3by3 dngCalibration1 = dng_matrix_3by3( calibration1.at<float>(0, 0), calibration1.at<float>(0, 1), calibration1.at<float>(0, 2),
                                                                   calibration1.at<float>(1, 0), calibration1.at<float>(1, 1), calibration1.at<float>(1, 2),
                                                                   calibration1.at<float>(2, 0), calibration1.at<float>(2, 1), calibration1.at<float>(2, 2) );
                
                dng_matrix_3by3 dngCalibration2 = dng_matrix_3by3( calibration2.at<float>(0, 0), calibration2.at<float>(0, 1), calibration2.at<float>(0, 2),
                                                                   calibration2.at<float>(1, 0), calibration2.at<float>(1, 1), calibration2.at<float>(1, 2),
                                                                   calibration2.at<float>(2, 0), calibration2.at<float>(2, 1), calibration2.at<float>(2, 2) );
                
                negative->SetCameraCalibration1(dngCalibration1);
                negative->SetCameraCalibration2(dngCalibration2);
            }
            
            uint32_t illuminant1 = 0;
            uint32_t illuminant2 = 0;
            
            // Convert to DNG format
            switch(cameraMetadata.colorIlluminant1) {
                case color::StandardA:
                    illuminant1 = lsStandardLightA;
                    break;
                case color::StandardB:
                    illuminant1 = lsStandardLightB;
                    break;
                case color::StandardC:
                    illuminant1 = lsStandardLightC;
                    break;
                case color::D50:
                    illuminant1 = lsD50;
                    break;
                case color::D55:
                    illuminant1 = lsD55;
                    break;
                case color::D65:
                    illuminant1 = lsD65;
                    break;
                case color::D75:
                    illuminant1 = lsD75;
                    break;
            }
            
            switch(cameraMetadata.colorIlluminant2) {
                case color::StandardA:
                    illuminant2 = lsStandardLightA;
                    break;
                case color::StandardB:
                    illuminant2 = lsStandardLightB;
                    break;
                case color::StandardC:
                    illuminant2 = lsStandardLightC;
                    break;
                case color::D50:
                    illuminant2 = lsD50;
                    break;
                case color::D55:
                    illuminant2 = lsD55;
                    break;
                case color::D65:
                    illuminant2 = lsD65;
                    break;
                case color::D75:
                    illuminant2 = lsD75;
                    break;
            }
            
            cameraProfile->SetCalibrationIlluminant1(illuminant1);
            cameraProfile->SetCalibrationIlluminant2(illuminant2);
            
            cameraProfile->SetName("Erebus RAW");
            cameraProfile->SetEmbedPolicy(pepAllowCopying);

            dng_preview_list previewList;
            if (lutCfg != nullptr) {
                applyLutToDngCameraProfile(*cameraProfile, *lutCfg);
                RawImageMetadata previewMeta = imageMetadata;
                previewMeta.exportBurnCrop = false;
                cv::Mat previewBgr8 = ImageProcessor::renderFilteredPreviewBgrFromBayer16(
                    rawImage,
                    cameraMetadata,
                    previewMeta,
                    1024,
                    lutCfg->curveMode,
                    lutCfg->monitorAsRec709,
                    lutCfg->rec709ToTarget3x3,
                    lutCfg->targetToRec7093x3,
                    lutCfg->lutSize,
                    lutCfg->lutRgbData,
                    lutCfg->domainMin3,
                    lutCfg->domainMax3,
                    lutCfg->colorChroma,
                    lutCfg->colorShadow);
                if (!previewBgr8.empty()) {
                    const char* pname = lutCfg->profileName.empty() ? "Erebus Look" : lutCfg->profileName.c_str();
                    appendJpegPreviewFromBgr8(host, previewList, previewBgr8, 256, false, pname);
                    appendJpegPreviewFromBgr8(host, previewList, previewBgr8, 1024, true, pname);
                }
            }

            // This ensures profile is saved
            cameraProfile->SetWasReadFromDNG();
            
            negative->AddProfile(cameraProfile);
            
            // Finally add the raw data to the negative
            dng_rect dngArea(height, width);
            dng_pixel_buffer dngBuffer;

            AutoPtr<dng_image> dngImage(host.Make_dng_image(dngArea, 1, ttShort));

            dngBuffer.fArea         = dngArea;
            dngBuffer.fPlane        = 0;
            dngBuffer.fPlanes       = 1;
            dngBuffer.fRowStep      = dngBuffer.fPlanes * width;
            dngBuffer.fColStep      = dngBuffer.fPlanes;
            dngBuffer.fPixelType    = ttShort;
            dngBuffer.fPixelSize    = TagTypeSize(ttShort);
            dngBuffer.fData         = rawImage.ptr();
            
            dngImage->Put(dngBuffer);
            
            // Build Stage 1 -> Stage 2 clone (Stage 3 demosaic unnecessary for raw Bayer DNG writes)
            negative->SetStage1Image(dngImage);
            negative->BuildStage2Image(host);
            negative->SynchronizeMetadata();

            // Write DNG file to disk
            AutoPtr<dng_image_writer> dngWriter(new dng_image_writer());

            dngWriter->WriteDNG(
                host,
                dngStream,
                *negative.Get(),
                previewList.Count() > 0 ? &previewList : nullptr,
                dngVersion_SaveDefault,
                !enableCompression);
        }

        void WriteDng(cv::Mat rawImage,
                      const RawCameraMetadata& cameraMetadata,
                      const RawImageMetadata& imageMetadata,
                      const ScreenOrientation orientation,
                      const bool enableCompression,
                      const bool saveShadingMap,
                      dng_stream& dngStream)
        {
            WriteDngInternal(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, nullptr, dngStream);
        }

        void WriteDngWithLut(cv::Mat rawImage,
                             const RawCameraMetadata& cameraMetadata,
                             const RawImageMetadata& imageMetadata,
                             const ScreenOrientation orientation,
                             const bool enableCompression,
                             const bool saveShadingMap,
                             const DngLutProfileConfig& lutConfig,
                             const std::string& outputPath)
        {
            dng_file_stream stream(outputPath.c_str(), true);
            WriteDngInternal(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, &lutConfig, stream);
            stream.Flush();
        }

        void WriteDngWithLut(cv::Mat rawImage,
                             const RawCameraMetadata& cameraMetadata,
                             const RawImageMetadata& imageMetadata,
                             const ScreenOrientation orientation,
                             const bool enableCompression,
                             const bool saveShadingMap,
                             const DngLutProfileConfig& lutConfig,
                             const int fd)
        {
            #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                dng_fd_stream stream(fd, true);
                WriteDngInternal(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, &lutConfig, stream);
                stream.Flush();
            #endif
        }

        void WriteDng(const cv::Mat& rawImage,
                      const RawCameraMetadata& cameraMetadata,
                      const RawImageMetadata& imageMetadata,
                      const ScreenOrientation orientation,
                      const bool enableCompression,
                      const bool saveShadingMap,
                      const std::string& outputPath)
        {
            dng_file_stream stream(outputPath.c_str(), true);
            
            WriteDng(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, stream);
            
            stream.Flush();
        }

        void WriteDng(const cv::Mat& rawImage,
                      const RawCameraMetadata& cameraMetadata,
                      const RawImageMetadata& imageMetadata,
                      const ScreenOrientation orientation,
                      const bool enableCompression,
                      const bool saveShadingMap,
                      const int fd)
        {
            #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                dng_fd_stream stream(fd, true);

                WriteDng(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, stream);

                stream.Flush();
            #endif
        }

        void WriteDng(const cv::Mat& rawImage,
                      const RawCameraMetadata& cameraMetadata,
                      const RawImageMetadata& imageMetadata,
                      const ScreenOrientation orientation,
                      const bool enableCompression,
                      const bool saveShadingMap,
                      ZipWriter& zipWriter,
                      const std::string& outputName)
        {
            dng_memory_stream stream(gDefaultDNGMemoryAllocator);
            
            WriteDng(rawImage, cameraMetadata, imageMetadata, orientation, enableCompression, saveShadingMap, stream);
            
            stream.Flush();
            
            auto memoryBlock = stream.AsMemoryBlock(gDefaultDNGMemoryAllocator);
            
            try {
                if(memoryBlock)
                    zipWriter.addFile(outputName, memoryBlock->Buffer_uint8(), memoryBlock->LogicalSize());
            }
            catch(std::runtime_error& e) {
            }
            
            delete memoryBlock;
        }

        static void WriteFilteredLinearDngInternal(
                cv::Mat linearRgb16,
                const bool releaseInputAfterPut,
                const RawCameraMetadata& cameraMetadata,
                const RawImageMetadata& imageMetadata,
                const ScreenOrientation orientation,
                const bool enableCompression,
                dng_stream& dngStream,
                const cv::Mat* customPreviewBgr8 = nullptr)
        {
            const int width = linearRgb16.cols;
            const int height = linearRgb16.rows;

            int cropL = 0, cropT = 0, cropW = width, cropH = height;
            if (!imageMetadata.exportBurnCrop &&
                imageMetadata.exportCropWidth > 0 && imageMetadata.exportCropHeight > 0 &&
                width >= 16 && height >= 16)
            {
                cropL = (std::max(0, std::min(width - 16, imageMetadata.exportCropLeft))) & ~1;
                cropT = (std::max(0, std::min(height - 16, imageMetadata.exportCropTop))) & ~1;
                cropW = (std::max(16, std::min(width - cropL, imageMetadata.exportCropWidth))) & ~1;
                cropH = (std::max(16, std::min(height - cropT, imageMetadata.exportCropHeight))) & ~1;
            }

            dng_host host;
            host.SetSaveLinearDNG(true);
            host.SetSaveDNGVersion(dngVersion_SaveDefault);

            AutoPtr<dng_negative> negative(host.Make_dng_negative());
            negative->SetBlackLevel(0.0);
            negative->SetWhiteLevel(65535);
            negative->SetCameraNeutral(dng_vector_3(1.0, 1.0, 1.0));

            PopulateCommonDngTagsAndExif(
                    *negative, cameraMetadata, imageMetadata, orientation,
                    width, height, cropL, cropT, cropW, cropH, imageMetadata.exportBurnCrop);
            if (std::abs(imageMetadata.baselineExposureEv) > 1e-4f) {
                negative->SetBaselineExposure(static_cast<real64>(imageMetadata.baselineExposureEv));
            }

            // Graded pixels are Linear Rec.709 / sRGB; embed D50 PCS <-> Linear sRGB matrices so DNG readers preserve LUT colors verbatim
            AutoPtr<dng_camera_profile> profile(new dng_camera_profile());
            const dng_matrix_3by3 xyzD50ToSrgb(
                    3.1338561, -1.6168667, -0.4906146,
                    -0.9787684, 1.9161415,  0.0334540,
                    0.0719453, -0.2289914,  1.4052427);
            const dng_matrix_3by3 srgbToXyzD50(
                    0.4360747, 0.3850649, 0.1430804,
                    0.2225045, 0.7168786, 0.0606169,
                    0.0139322, 0.0971045, 0.7141733);
            profile->SetColorMatrix1(xyzD50ToSrgb);
            profile->SetColorMatrix2(xyzD50ToSrgb);
            profile->SetForwardMatrix1(srgbToXyzD50);
            profile->SetForwardMatrix2(srgbToXyzD50);
            profile->SetCalibrationIlluminant1(lsD65);
            profile->SetCalibrationIlluminant2(lsD50);
            profile->SetName("Erebus Linear sRGB LUT");
            profile->SetEmbedPolicy(pepAllowCopying);
            profile->SetWasReadFromDNG();
            negative->AddProfile(profile);

            const dng_matrix_3by3 ident(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0);
            negative->SetCameraCalibration1(ident);
            negative->SetCameraCalibration2(ident);

            // Build a lightweight sRGB JPEG preview (max 1024px) before releasing linearRgb16 so
            // Android MediaStore / Gallery / BitmapFactory & quick-look open Linear DNG thumbnails cleanly.
            dng_preview_list previewList;
            if (width >= 64 && height >= 64) {
                if (customPreviewBgr8 != nullptr && !customPreviewBgr8->empty() &&
                    customPreviewBgr8->type() == CV_8UC3)
                {
                    appendJpegPreviewFromBgr8(host, previewList, *customPreviewBgr8, 1024, true, "Erebus HDR Preview");
                } else {
                    const int maxThumbSide = 1024;
                    int smallW = width;
                    int smallH = height;
                    if (width >= height && width > maxThumbSide) {
                        smallW = maxThumbSide;
                        smallH = std::max(16, (height * maxThumbSide) / width);
                    } else if (height > width && height > maxThumbSide) {
                        smallH = maxThumbSide;
                        smallW = std::max(16, (width * maxThumbSide) / height);
                    }
                    cv::Mat smallRgb16;
                    cv::resize(linearRgb16, smallRgb16, cv::Size(smallW, smallH), 0.0, 0.0, cv::INTER_AREA);
                    cv::Mat smallBgr8(smallH, smallW, CV_8UC3);
                    for (int y = 0; y < smallH; ++y) {
                        const uint16_t* sRow = smallRgb16.ptr<uint16_t>(y);
                        uint8_t* dRow = smallBgr8.ptr<uint8_t>(y);
                        for (int x = 0; x < smallW; ++x) {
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
                    std::vector<uint8_t> jpgBytes;
                    std::vector<int> jpgParams;
                    jpgParams.push_back(cv::IMWRITE_JPEG_QUALITY);
                    jpgParams.push_back(88);
                    if (cv::imencode(".jpg", smallBgr8, jpgBytes, jpgParams) && !jpgBytes.empty()) {
                        AutoPtr<dng_jpeg_preview> jpegPreview(new dng_jpeg_preview());
                        jpegPreview->fInfo.fIsPrimary = true;
                        jpegPreview->fInfo.fApplicationName.Set("Erebus RAW");
                        jpegPreview->fInfo.fColorSpace = previewColorSpace_sRGB;
                        jpegPreview->fPreviewSize = dng_point(smallH, smallW);
                        jpegPreview->fPhotometricInterpretation = piYCbCr;
                        jpegPreview->fYCbCrSubSampling = dng_point(2, 2);
                        jpegPreview->fYCbCrPositioning = 2;
                        jpegPreview->fCompressedData.Reset(host.Allocate(static_cast<uint32>(jpgBytes.size())));
                        std::memcpy(jpegPreview->fCompressedData->Buffer(), jpgBytes.data(), jpgBytes.size());
                        AutoPtr<dng_preview> basePreview(jpegPreview.Release());
                        previewList.Append(basePreview);
                    }
                }
            }

            dng_rect dngArea(height, width);
            dng_pixel_buffer dngBuffer;
            AutoPtr<dng_image> dngImage(host.Make_dng_image(dngArea, 3, ttShort));
            dngBuffer.fArea = dngArea;
            dngBuffer.fPlane = 0;
            dngBuffer.fPlanes = 3;
            dngBuffer.fRowStep = 3 * width;
            dngBuffer.fColStep = 3;
            dngBuffer.fPixelType = ttShort;
            dngBuffer.fPixelSize = TagTypeSize(ttShort);
            dngBuffer.fData = const_cast<uint8_t*>(linearRgb16.ptr());
            dngImage->Put(dngBuffer);
            if (releaseInputAfterPut) {
                linearRgb16.release();
            }

            negative->SetStage1Image(dngImage);
            negative->BuildStage2Image(host);
            negative->BuildStage3Image(host);
            negative->SynchronizeMetadata();

            AutoPtr<dng_image_writer> dngWriter(new dng_image_writer());
            dngWriter->WriteDNG(
                host,
                dngStream,
                *negative.Get(),
                previewList.Count() > 0 ? &previewList : nullptr,
                dngVersion_SaveDefault,
                !enableCompression);
        }

        void WriteFilteredLinearDng(
                const cv::Mat& linearRgb16,
                const RawCameraMetadata& cameraMetadata,
                const RawImageMetadata& imageMetadata,
                const ScreenOrientation orientation,
                const bool enableCompression,
                const int fd,
                const cv::Mat* customPreviewBgr8)
        {
            #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                dng_fd_stream stream(fd, true);
                WriteFilteredLinearDngInternal(linearRgb16, false, cameraMetadata, imageMetadata, orientation, enableCompression, stream, customPreviewBgr8);
                stream.Flush();
            #endif
        }

        void WriteFilteredLinearDng(
                const cv::Mat& linearRgb16,
                const RawCameraMetadata& cameraMetadata,
                const RawImageMetadata& imageMetadata,
                const ScreenOrientation orientation,
                const bool enableCompression,
                const std::string& outputPath,
                const cv::Mat* customPreviewBgr8)
        {
            dng_file_stream stream(outputPath.c_str(), true);
            WriteFilteredLinearDngInternal(linearRgb16, false, cameraMetadata, imageMetadata, orientation, enableCompression, stream, customPreviewBgr8);
            stream.Flush();
        }

        void WriteFilteredLinearDngOwned(
                cv::Mat& linearRgb16,
                const RawCameraMetadata& cameraMetadata,
                const RawImageMetadata& imageMetadata,
                const ScreenOrientation orientation,
                const bool enableCompression,
                const int fd,
                const cv::Mat* customPreviewBgr8)
        {
            #if defined(__APPLE__) || defined(__ANDROID__) || defined(__linux__)
                dng_fd_stream stream(fd, true);
                cv::Mat moved = linearRgb16;
                linearRgb16.release();
                WriteFilteredLinearDngInternal(moved, true, cameraMetadata, imageMetadata, orientation, enableCompression, stream, customPreviewBgr8);
                stream.Flush();
            #endif
        }
    
        bool EndsWith(const std::string& str, const std::string& ending) {
            if (str.length() >= ending.length()) {
                return str.compare(str.length() - ending.length(), ending.length(), ending) == 0;
            }
            else {
                return false;
            }
        }

        int GetOptionalSetting(const json11::Json& json, const string& key, const int defaultValue) {
            if(json.object_items().find(key) == json.object_items().end()) {
                return defaultValue;
            }

            if(!json[key].is_number())
                return defaultValue;

            return json[key].int_value();
        }

        double GetOptionalSetting(const json11::Json& json, const string& key, const double defaultValue) {
            if(json.object_items().find(key) == json.object_items().end()) {
                return defaultValue;
            }

            if(!json[key].is_number())
                return defaultValue;

            return json[key].number_value();
        }

        bool GetOptionalSetting(const json11::Json& json, const string& key, const bool defaultValue) {
            if(json.object_items().find(key) == json.object_items().end()) {
                return defaultValue;
            }

            if(!json[key].is_bool())
                return defaultValue;

            return json[key].bool_value();
        }

        string GetOptionalStringSetting(const json11::Json& json, const string& key, const string& defaultValue) {
            if(json.object_items().find(key) == json.object_items().end()) {
                return defaultValue;
            }

            if(!json[key].is_string())
                return defaultValue;

            return json[key].string_value();
        }

        int GetRequiredSettingAsInt(const json11::Json& json, const string& key) {
            if(json.object_items().find(key) == json.object_items().end() || !json[key].is_number()) {
                throw InvalidState("Invalid metadata. Missing " + key);
            }

            return json[key].int_value();
        }

        string GetRequiredSettingAsString(const json11::Json& json, const string& key) {
            if(json.object_items().find(key) == json.object_items().end() || !json[key].is_string()) {
                throw InvalidState("Invalid metadata. Missing " + key);
            }

            return json[key].string_value();
        }
    
        void GetNearestBuffers(
                const std::vector<std::unique_ptr<RawContainer>>& containers,
                const std::vector<ContainerFrame>& orderedFrames,
                const int startIdx,
                const int numBuffers,
                std::vector<std::shared_ptr<RawImageBuffer>>& outNearestBuffers)
        {
            int leftOffset = -1;
            int rightOffset = 1;

            // Get the nearest frames
            outNearestBuffers.clear();

            while(true) {
                if(outNearestBuffers.size() >= numBuffers)
                    break;

                if(startIdx + leftOffset >= 0) {
                    int leftIndex = startIdx + leftOffset;

                    auto& container = containers[orderedFrames[leftIndex].containerIndex];
                    auto left = container->loadFrame(orderedFrames[leftIndex].frameName);

                    if(!left) {
                        left = nullptr;
                    }

                    outNearestBuffers.push_back(left);

                    leftOffset--;
                }

                if(startIdx + rightOffset < orderedFrames.size()) {
                    int rightIndex = startIdx + rightOffset;

                    auto& container = containers[orderedFrames[rightIndex].containerIndex];
                    auto right = container->loadFrame(orderedFrames[rightIndex].frameName);

                    if(!right)
                        right = nullptr;

                    outNearestBuffers.push_back(right);

                    rightOffset++;
                }

                if(outNearestBuffers.size() >= numBuffers)
                    break;

                if(startIdx + leftOffset < 0 && startIdx + rightOffset >= orderedFrames.size())
                    break;
            }
        }

        void GetOrderedFrames(const std::vector<std::unique_ptr<RawContainer>>& containers,
                              std::vector<ContainerFrame>& outOrderedFrames)
        {
            // Get a list of all frames, ordered by timestamp
            for(size_t i = 0; i < containers.size(); i++) {
                auto& container = containers[i];
                
                for(auto& frameName : container->getFrames()) {
                    auto timestamp = container->getFrameTimestamp(frameName);
                    outOrderedFrames.push_back({ frameName, timestamp, i} );
                }
            }
            
            std::sort(outOrderedFrames.begin(), outOrderedFrames.end(), [](ContainerFrame& a, ContainerFrame& b) {
                return a.timestamp < b.timestamp;
            });
        }
    
        json11::Json::array toJsonArray(const cv::Mat& m) {
            if (m.empty()) {
                return json11::Json::array{
                    1.0f, 0.0f, 0.0f,
                    0.0f, 1.0f, 0.0f,
                    0.0f, 0.0f, 1.0f
                };
            }
            cv::Mat f32;
            if (m.type() != CV_32F) {
                m.convertTo(f32, CV_32F);
            } else {
                f32 = m;
            }

            json11::Json::array result;
            result.reserve(static_cast<size_t>(f32.rows) * static_cast<size_t>(f32.cols));

            for(int y = 0; y < f32.rows; y++) {
                for(int x = 0; x < f32.cols; x++) {
                    result.push_back(f32.at<float>(y, x));
                }
            }

            return result;
        }

        cv::Vec3f toVec3f(const vector<json11::Json>& array) {
            if(array.size() != 3) {
                throw InvalidState("Can't convert to vector. Invalid number of items.");
            }

            cv::Vec3f result;

            result[0] = array[0].number_value();
            result[1] = array[1].number_value();
            result[2] = array[2].number_value();

            return result;
        }

        cv::Mat toMat3x3(const vector<json11::Json>& array) {
            if(array.size() < 9)
                return cv::Mat();
            
            cv::Mat mat(3, 3, CV_32F);
            cv::setIdentity(mat);

            auto* data = mat.ptr<float>(0);

            data[0] = array[0].number_value();
            data[1] = array[1].number_value();
            data[2] = array[2].number_value();

            data[3] = array[3].number_value();
            data[4] = array[4].number_value();
            data[5] = array[5].number_value();

            data[6] = array[6].number_value();
            data[7] = array[7].number_value();
            data[8] = array[8].number_value();

            return mat;
        }

        string toString(const RawType& rawType) {
            switch (rawType) {
                case RawType::HDR:
                    return "HDR";

                default:
                case RawType::ZSL:
                    return "ZSL";
            }
        }

        string toString(const PixelFormat& format) {
            switch(format) {
                case PixelFormat::RAW12:
                    return "raw12";
                
                case PixelFormat::RAW16:
                    return "raw16";

                case PixelFormat::YUV_420_888:
                    return "yuv_420_888";

                default:
                case PixelFormat::RAW10:
                    return "raw10";
            }
        }

        string toString(const ColorFilterArrangment& sensorArrangment) {
            switch(sensorArrangment) {
                case ColorFilterArrangment::GRBG:
                    return "grbg";

                case ColorFilterArrangment::GBRG:
                    return "gbrg";

                case ColorFilterArrangment::BGGR:
                    return "bggr";

                case ColorFilterArrangment::RGB:
                    return "rgb";

                case ColorFilterArrangment::MONO:
                    return "mono";

                default:
                case ColorFilterArrangment::RGGB:
                    return "rggb";
            }
        }
    
        void CropShadingMap(std::vector<cv::Mat>& shadingMap,
                            int width,
                            int height,
                            int originalWidth,
                            int originalHeight,
                            bool isBinned)
        {
            if(originalWidth == width && originalHeight == height && !isBinned) {
                return;
            }
            
            if(isBinned) {
                originalWidth /= 2;
                originalHeight /= 2;
            }
            
            const int dstOriginalWidth = 80;
            const int dstOriginalHeight = (dstOriginalWidth * originalHeight) / originalWidth;
            
            const int dstWidth = width / (originalWidth / dstOriginalWidth);
            const int dstHeight = (dstWidth * height) / width;
            
            for(size_t i = 0; i < shadingMap.size(); i++) {
                cv::Mat tmp;
                
                cv::resize(shadingMap[i],
                           tmp,
                           cv::Size(dstOriginalWidth, dstOriginalHeight),
                           0, 0,
                           cv::INTER_LINEAR);

                int x = (dstOriginalWidth - dstWidth) / 2;
                int y = (dstOriginalHeight - dstHeight) / 2;

                tmp = tmp(cv::Rect(x, y, dstOriginalWidth - x*2, dstOriginalHeight - y*2));

                // Shrink the shading map back to a reasonable size
                int shadingMapWidth = 32;
                int shadingMapHeight = (shadingMapWidth * shadingMap[i].rows) / shadingMap[i].cols;

                cv::resize(tmp,
                           shadingMap[i],
                           cv::Size(shadingMapWidth, shadingMapHeight),
                           0, 0,
                           cv::INTER_LINEAR);
            }
        }

        void ResolveCinemaFpsRational(
            const std::vector<std::unique_ptr<RawContainer>>& containers,
            const std::vector<ContainerFrame>& orderedFrames,
            int32_t& outNum,
            int32_t& outDen)
        {
            double fps = 0.0;
            if (!containers.empty()) {
                const auto& extra = containers[0]->getExtraData();
                if (extra["cinemaMetadata"]["exactFps"].is_number()) {
                    fps = extra["cinemaMetadata"]["exactFps"].number_value();
                } else if (extra["cinemaMetadata"]["nominalFps"].is_number()) {
                    fps = extra["cinemaMetadata"]["nominalFps"].number_value();
                }
            }
            if (fps <= 0.0 && orderedFrames.size() >= 2) {
                double spanSec = static_cast<double>(orderedFrames.back().timestamp - orderedFrames.front().timestamp) / 1e9;
                if (spanSec > 0.0) {
                    fps = static_cast<double>(orderedFrames.size() - 1) / spanSec;
                }
            }
            if (fps <= 0.0) {
                outNum = 24;
                outDen = 1;
                return;
            }
            if (std::abs(fps - (24000.0 / 1001.0)) < 0.01) { outNum = 24000; outDen = 1001; return; }
            if (std::abs(fps - (30000.0 / 1001.0)) < 0.01) { outNum = 30000; outDen = 1001; return; }
            if (std::abs(fps - (60000.0 / 1001.0)) < 0.015) { outNum = 60000; outDen = 1001; return; }
            int rounded = static_cast<int>(std::llround(fps));
            if (rounded > 0 && std::abs(fps - static_cast<double>(rounded)) < 0.35) {
                outNum = rounded;
                outDen = 1;
            } else {
                outNum = std::max(1, static_cast<int>(std::llround(fps * 1000.0)));
                outDen = 1000;
            }
        }

        void ResolveCinemaCropSpec(
            const std::vector<std::unique_ptr<RawContainer>>& containers,
            int reqLeft, int reqTop, int reqWidth, int reqHeight, bool reqBurn,
            int& outLeft, int& outTop, int& outWidth, int& outHeight, bool& outBurn)
        {
            if (reqWidth > 0 && reqHeight > 0) {
                outLeft = reqLeft;
                outTop = reqTop;
                outWidth = reqWidth;
                outHeight = reqHeight;
                outBurn = reqBurn;
                return;
            }
            outLeft = 0; outTop = 0; outWidth = 0; outHeight = 0; outBurn = false;
            if (!containers.empty()) {
                const auto& meta = containers[0]->getExtraData()["cinemaMetadata"];
                if (meta["cropWidth"].is_number() && meta["cropHeight"].is_number()) {
                    outLeft = static_cast<int>(meta["cropOriginX"].number_value());
                    outTop = static_cast<int>(meta["cropOriginY"].number_value());
                    outWidth = static_cast<int>(meta["cropWidth"].number_value());
                    outHeight = static_cast<int>(meta["cropHeight"].number_value());
                    outBurn = meta["burnCropIntoExport"].bool_value();
                }
            }
        }

    } // namespace util
} // namespace motioncam
