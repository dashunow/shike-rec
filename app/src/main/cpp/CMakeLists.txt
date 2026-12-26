cmake_minimum_required(VERSION 3.22.1)

project("shike_audio" LANGUAGES C CXX)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(SHIKE_VISIBILITY_AND_GC_FLAGS
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

# Xiph RNNoise v0.1.1 (pure C, built-in model only)
add_library(rnnoise STATIC
    third_party/rnnoise/src/denoise.c
    third_party/rnnoise/src/rnn.c
    third_party/rnnoise/src/rnn_data.c
    third_party/rnnoise/src/pitch.c
    third_party/rnnoise/src/kiss_fft.c
    third_party/rnnoise/src/celt_lpc.c
)

target_include_directories(rnnoise
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise/include
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/rnnoise/src
)

target_compile_options(rnnoise PRIVATE
    ${SHIKE_VISIBILITY_AND_GC_FLAGS}
    -Wno-sign-compare
    -Wno-null-dereference
)

# WebRTC NS + AGC (pure C standalone)
add_library(webrtc_apm STATIC
    third_party/webrtc/noise_suppression.c
    third_party/webrtc/agc.c
)

target_include_directories(webrtc_apm
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/webrtc
)

target_compile_options(webrtc_apm PRIVATE
    ${SHIKE_VISIBILITY_AND_GC_FLAGS}
    "SHELL:-include math.h"
    -Wno-unused-function
    -Wno-unused-variable
    -Wno-sign-compare
)

# ShiKe Native Audio JNI Engine
add_library(shike_audio SHARED
    shike_audio_jni.cpp
    shike_audio_engine.cpp
    shike_audio_stages.cpp
    shike_scene_estimator.cpp
)

target_compile_options(shike_audio PRIVATE
    ${SHIKE_VISIBILITY_AND_GC_FLAGS}
    -fvisibility-inlines-hidden
    -Wall
    -Wextra
)

target_link_options(shike_audio PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
    -Wl,-z,separate-loadable-segments
)

target_link_libraries(shike_audio
    PRIVATE
        rnnoise
        webrtc_apm
        log
        m
)
