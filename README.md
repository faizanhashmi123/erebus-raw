# Erebus – RAW Cinema Camera (`com.erebus.raw`)

**Created by Mohammed Faizan Hashmi**

Erebus RAW is an open-source Android RAW cinema and still camera application (GPL-3.0). It supports **RAW PHOTO** (16-bit Bayer DNGs, multi-shot burst, `12 MP+` low-noise merge, `48 MP+` 2× Super-Resolution Linear DNG, and `HDR Bracket` `-2 EV / 0 EV / +2 EV` Linear DNG merge to `Pictures/Erebus`), **RAW VIDEO** (`High` uncompressed, `Medium` lossless, and `Low` 2×2 binned `RAW10`/`RAW12`/`RAW16` with lock-free synced 48 kHz Oboe WAV audio and nanosecond Gyroflow `.gcsv` IMU logs), and **LOG VIDEO** (GPU-graded HEVC 10-bit / 8-bit / H.264 MP4 using 12 whitepaper Log curves & gamut matrices, up to `1080p 60 fps` where supported), plus Resolve-style non-destructive/burned crops, on-device CinemaDNG sequence export, and Magic Lantern **MLV v2.0** export.

- **Latest Release APK (`v2.0.0`, `arm64-v8a`):** [Download `erebus-raw-v2.0.0-arm64.apk`](https://github.com/faizanhashmi123/erebus-raw/releases/tag/v2.0.0)
- **Application ID:** `com.erebus.raw`
- **Target Device:** Designed around Qualcomm / Snapdragon phones (verified on OnePlus 9R `LE2101`, Android 14, `arm64-v8a` only), with runtime capability probing (`CameraCapabilityProbe` and `LogVideoEncoderProbe`) and defensive Camera2 fallbacks across stock and custom Android ROMs.
- **Privacy & Scope:** Zero root required, zero ads, zero analytics, zero Play Services, and zero `INTERNET` / location permissions.
- **License:** GNU General Public License v3.0 (`LICENSE`); see `NOTICE` for open-source attributions.

See also:
- [`FEATURES.md`](FEATURES.md) — implementation status, computer-side verification with `FakeCameraSource`, and pending device items.
- [`TESTING.md`](TESTING.md) — step-by-step OnePlus 9R real-device verification checklist.

---

## Build Requirements & Native Setup

Verified toolchain on macOS (Apple Silicon / Intel):
- **JDK**: OpenJDK 17 (`/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`)
- **Gradle / AGP**: Gradle `8.9`, Android Gradle Plugin `8.7.2`, Kotlin `1.9.24`
- **Android SDK / NDK**: `compileSdk 34`, `targetSdk 34`, `minSdk 24`, NDK `27.3.13750724`, CMake `3.22.1`
- **Host Validation Tools (for computer testing)**: CMake, Apple Clang / C++17, Python 3 + `rawpy` + `numpy`, `exiftool`, and Adobe `dng_validate`

### One-Time Third-Party Native Setup
Prebuilt static dependencies (Halide `22.x` generated headers/libs for `host` & `arm64-v8a`, OpenCV, Exiv2, Expat, Zstd, TurboPFor `libic.a`) are built via:
```bash
./setupenv.sh
./libErebus/libMotionCam/generators/generate.sh
```

---

## Build Commands

### Build Signed-Debug APK (`arm64-v8a`)
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
  ./Erebus-Android/gradlew -p Erebus-Android assembleDebug
```
Output APK (signed with standard Android debug key in `signingConfigs.debug`):
```text
Erebus-Android/Erebus/build/outputs/apk/debug/erebus-raw-debug.apk
```

### Run Unit Tests, Lint & Instrumented Test Compile
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
  ./Erebus-Android/gradlew -p Erebus-Android \
  testDebugUnitTest lintDebug compileDebugAndroidTestSources
```

### Verify APK Signature
```bash
~/Library/Android/sdk/build-tools/34.0.0/apksigner verify --print-certs \
  Erebus-Android/Erebus/build/outputs/apk/debug/erebus-raw-debug.apk
```

### Run Host C++ & Media Output Validation Suite (FakeCameraSource)
Exercises `FakeCameraSource` (`RAW10`/`RAW12`/`RAW16`) -> `RawBufferStreamer` -> `RawContainer` checkpoint/recovery -> CinemaDNG export (`FrameRate` + SMPTE `TimeCodes`) -> `WAV` -> `.gcsv` -> Adobe `dng_validate` -> `exiftool` -> `rawpy`:
```bash
cmake -S tests/host -B tmp/host-tests-build -DCMAKE_BUILD_TYPE=Release
cmake --build tmp/host-tests-build -j8
python3 tests/host/validate_outputs.py \
  ./tmp/host-tests-build/erebus_host_tests \
  ./tmp_host_test_out \
  ./tmp/dng_validate_build/dng_validate
```

---

## Assumptions Made About the Target Device

1. **CPU ABI**: Built strictly for `arm64-v8a` (`abiFilters 'arm64-v8a'`); 32-bit ARM and x86 devices/emulators are intentionally not packaged.
2. **Camera2 RAW API**: Target phones expose Camera2 RAW output (`REQUEST_AVAILABLE_CAPABILITIES_RAW`, formats `RAW_SENSOR`, `RAW10`, `RAW12`, or `RAW16`) via the NDK `ACameraManager` API without requiring root or Magisk modules. When no hardware RAW sensor is present, the app falls back to `FakeCameraSource` with a persistent `NO RAW CAMERA – SIMULATED` banner (`SIM · REC` badge in debug builds, and simulated recording refused in non-debug builds).
3. **Qualcomm / Stock & LineageOS Camera2 Session Output**: Hardware capture sessions iterate through all enumerated RAW-capable rear/front camera candidates before falling back to `FakeCameraSource`, guard against missing/empty `COLOR_TRANSFORM1/2` matrices on stock/secondary HALs, fall back to relaxed YUV preview surfaces when needed, and pass an offscreen `640x480` `SurfaceTexture` into `setupPreviewCaptureOutput(..., setupForRawPreview = true)` so HALs requiring a non-RAW surface in `ACameraDevice_createCaptureSession` succeed while `repeatCaptureRequest` targets **only** the RAW `AImageReader`; all visible preview frames are rendered from RAW on the GPU.
4. **All-4-Rotation Support & Orientation Metadata**: UI adapts dynamically across all 4 device orientations (`fullSensor`) with an optional `Lock orientation` menu toggle. Hardware capture rotation applies `(sensorOrientation - displayRotationDeg + 360) % 360`, storing exact EXIF `Orientation` (`1/3/6/8`) in RAW PHOTO DNGs, container metadata, exported CinemaDNG sequences, and MLV `ELVL`/`INFO` headers (`FakeCameraSource` renders unrotated `0°`).
5. **Clock Domain Synchronization**: Camera2 `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME`, Android `SensorEvent.timestamp` (gyro/accelerometer), and `AudioRecorder` (`CLOCK_BOOTTIME`) are assumed to use `CLOCK_BOOTTIME`. If a sensor reports `UNKNOWN` timestamp source, Erebus explicitly warns in the UI and writes `WARNING_timestamp_source_NOT_REALTIME` inside `.gcsv`.
6. **OpenGL ES 3.0 GPU Features**: GPU monitoring requires OpenGL ES 3.0 (`GL_R8UI` integer Bayer texture upload via `texelFetch`, `GL_TEXTURE_3D` trilinear LUT lookup, and `GL_RGBA8` FBO `glReadPixels` scopes).
7. **Audio & IMU Sensors**: Synced audio capture uses Oboe (`48 kHz`, 16-bit PCM stereo) requiring `RECORD_AUDIO`; IMU recording uses `Sensor.TYPE_GYROSCOPE` + `Sensor.TYPE_ACCELEROMETER` via `SensorManager`. Missing hardware/permissions gracefully disable only the gated feature with an explanation.
8. **Scoped Storage & MediaStore**: Targets Android 14 (`targetSdk 34`, `minSdk 24`). `RAW VIDEO` and `LOG VIDEO` write to `getExternalFilesDir("clips")` or a user-chosen Storage Access Framework folder via detached `rw` file descriptors (`ParcelFileDescriptor`), while `RAW PHOTO` saves standalone DNG files directly into `Pictures/Erebus` via `MediaStore`; SAF free space is checked via `Os.fstatvfs`.
9. **Thermal Status API**: Thermal pressure callbacks use `PowerManager.OnThermalStatusChangedListener` on Android 10+ (API 29+), paired with `BatteryManager` temperature/level polling on all API 24+ devices.
10. **Host & Real-Device Verification**: Host C++ suite (`erebus_host_tests`, `dng_validate`, `exiftool`, `mlv_dump`), JVM unit tests (`testDebugUnitTest`), `lintDebug`, release keystore signing (`erebus-release.jks`), and baseline OnePlus 9R (`LE2101`, Android 14) verification passed for 10-bit `HEVC Main10` `LOG VIDEO` (`2992x4000` 24p and `1072x1920` 60p via `ffprobe` / `ffmpeg signalstats`), 3-shot Burst DNGs (`dng_validate` 0 errors, `rawpy` `RGBG`), `48 MP+` Super-Resolution (`8000x6000`), `48 MP+ HDR Bracket` (`8000x6000` 16-bit Linear DNG), and latest APK cold launch (`c765373b`). Real-device tests for full-storage auto-stop, SAF SD/USB free space, `RAW+JPEG`/`JPEG` photo output, `Clips` smooth RAW playback/`PhotoView` zoom/`MP4` export, and adaptive monochrome icon rendering remain listed in [`FEATURES.md`](FEATURES.md) & [`TESTING.md`](TESTING.md).
