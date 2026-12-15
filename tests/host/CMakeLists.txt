cmake_minimum_required(VERSION 3.20)
project(erebus_host_tests)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_compile_definitions(
    _LIBCPP_ENABLE_CXX17_REMOVED_AUTO_PTR
    DNG_SUPPORT=1
    qDNGThreadSafe=1
    qDNGUseXMP=0
    qDNGXMPFiles=0
)

set(ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../..")
set(THIRDPARTY_DIR "${ROOT_DIR}/libErebus/thirdparty")
set(LIBMC_DIR "${ROOT_DIR}/libErebus/libMotionCam")
set(HOST_DEPS "${ROOT_DIR}/tmp/host-deps")

set(DNG_SOURCES
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_1d_function.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_1d_table.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_abort_sniffer.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_area_task.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_bad_pixels.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_bottlenecks.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_camera_profile.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_color_space.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_color_spec.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_date_time.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_exceptions.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_exif.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_file_stream.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_filter_task.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_fingerprint.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_gain_map.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_globals.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_host.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_hue_sat_map.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_ifd.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_image.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_image_writer.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_info.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_iptc.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_jpeg_image.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_jpeg_memory_source.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_lens_correction.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_linearization_info.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_lossless_jpeg.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_matrix.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_memory.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_memory_stream.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_misc_opcodes.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_mosaic_info.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_mutex.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_negative.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_opcode_list.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_opcodes.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_orientation.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_parse_utils.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_pixel_buffer.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_point.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_preview.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_pthread.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_rational.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_read_image.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_rect.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_ref_counted_block.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_reference.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_render.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_resample.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_safe_arithmetic.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_shared.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_simple_image.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_spline.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_stream.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_string.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_string_list.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_tag_types.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_temperature.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_tile_iterator.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_tone_curve.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_utils.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_xmp.cpp
    ${THIRDPARTY_DIR}/dng_sdk/dng/dng_xy_coord.cpp
)

add_library(dng_sdk_host STATIC ${DNG_SOURCES})
target_include_directories(dng_sdk_host PUBLIC ${THIRDPARTY_DIR}/dng_sdk)

set(LIBMC_SOURCES
    ${THIRDPARTY_DIR}/json11/json11/json11.cpp
    ${THIRDPARTY_DIR}/miniz/miniz.c
    ${THIRDPARTY_DIR}/miniz/miniz_zip.c
    ${THIRDPARTY_DIR}/miniz/miniz_tinfl.c
    ${THIRDPARTY_DIR}/miniz/miniz_tdef.c
    ${THIRDPARTY_DIR}/tinywav/tinywav.c
    ${LIBMC_DIR}/source/CameraProfile.cpp
    ${LIBMC_DIR}/source/Color.cpp
    ${LIBMC_DIR}/source/FakeCameraSource.cpp
    ${LIBMC_DIR}/source/ImageOps.cpp
    ${LIBMC_DIR}/source/ImageProcessor.cpp
    ${LIBMC_DIR}/source/Logger.cpp
    ${LIBMC_DIR}/source/Measure.cpp
    ${LIBMC_DIR}/source/RawBufferManager.cpp
    ${LIBMC_DIR}/source/RawBufferStreamer.cpp
    ${LIBMC_DIR}/source/SuperResEngine.cpp
    ${LIBMC_DIR}/source/RawImageBuffer.cpp
    ${LIBMC_DIR}/source/RawCameraMetadata.cpp
    ${LIBMC_DIR}/source/MotionCam.cpp
    ${LIBMC_DIR}/source/MlvExporter.cpp
    ${LIBMC_DIR}/source/RawContainer.cpp
    ${LIBMC_DIR}/source/RawContainerImpl.cpp
    ${LIBMC_DIR}/source/RawContainerImpl_Legacy.cpp
    ${LIBMC_DIR}/source/Temperature.cpp
    ${LIBMC_DIR}/source/Settings.cpp
    ${LIBMC_DIR}/source/Util.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/RawEncoderHost.cpp
)

add_library(motion_cam_host STATIC ${LIBMC_SOURCES})
target_include_directories(motion_cam_host PUBLIC
    ${LIBMC_DIR}/include
    ${LIBMC_DIR}/halide/host
    ${THIRDPARTY_DIR}/json11
    ${THIRDPARTY_DIR}/dlib/include
    ${THIRDPARTY_DIR}/miniz
    ${THIRDPARTY_DIR}/tinywav
    ${THIRDPARTY_DIR}/halide/include
    ${THIRDPARTY_DIR}/queue
    ${THIRDPARTY_DIR}/atomic_queue
    ${THIRDPARTY_DIR}/dng_sdk
    ${THIRDPARTY_DIR}/pfor/host/include
    ${HOST_DEPS}/include
    ${HOST_DEPS}/include/opencv4
)

file(GLOB HALIDE_HOST_LIBS "${LIBMC_DIR}/halide/host/*.a")
file(GLOB OPENCV_3P_LIBS "${HOST_DEPS}/lib/opencv4/3rdparty/*.a")

add_executable(erebus_host_tests
    ${CMAKE_CURRENT_SOURCE_DIR}/HostValidationTests.cpp
)

target_link_libraries(erebus_host_tests PRIVATE
    motion_cam_host
    dng_sdk_host
    ${HALIDE_HOST_LIBS}
    ${THIRDPARTY_DIR}/pfor/host/lib/libic.a
    ${HOST_DEPS}/lib/libzstd.a
    ${HOST_DEPS}/lib/libexiv2.a
    ${HOST_DEPS}/lib/libexiv2-xmp.a
    ${HOST_DEPS}/lib/libexpat.a
    ${HOST_DEPS}/lib/libopencv_xfeatures2d.a
    ${HOST_DEPS}/lib/libopencv_features2d.a
    ${HOST_DEPS}/lib/libopencv_flann.a
    ${HOST_DEPS}/lib/libopencv_calib3d.a
    ${HOST_DEPS}/lib/libopencv_ximgproc.a
    ${HOST_DEPS}/lib/libopencv_photo.a
    ${HOST_DEPS}/lib/libopencv_video.a
    ${HOST_DEPS}/lib/libopencv_objdetect.a
    ${HOST_DEPS}/lib/libopencv_imgcodecs.a
    ${HOST_DEPS}/lib/libopencv_imgproc.a
    ${HOST_DEPS}/lib/libopencv_core.a
    ${OPENCV_3P_LIBS}
    z
    pthread
    iconv
)

if(APPLE)
    find_library(CORE_FOUNDATION CoreFoundation)
    find_library(CORE_SERVICES CoreServices)
    find_library(ACCELERATE Accelerate)
    target_link_libraries(erebus_host_tests PRIVATE ${CORE_FOUNDATION} ${CORE_SERVICES} ${ACCELERATE})
endif()
