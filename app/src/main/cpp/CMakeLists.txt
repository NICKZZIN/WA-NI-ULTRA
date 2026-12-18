cmake_minimum_required(VERSION 3.22.1)
project(waenhancer C CXX)

# Ogg
set(BUILD_SHARED_LIBS OFF CACHE BOOL "Build shared libs" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "Build testing" FORCE)
set(INSTALL_DOCS OFF CACHE BOOL "Install docs" FORCE)
set(INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "Install pkgconfig" FORCE)
set(INSTALL_CMAKE_PACKAGE_MODULE OFF CACHE BOOL "Install cmake pkg" FORCE)
add_subdirectory(ogg)

# Opus
set(OPUS_BUILD_TESTS OFF CACHE BOOL "Build tests" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "Build programs" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "Install pkgconfig" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "Install cmake pkg" FORCE)
add_subdirectory(opus)

# libopusenc
set(OPUSENC_SRC
    libopusenc/src/opusenc.c
    libopusenc/src/picture.c
    libopusenc/src/ogg_packer.c
    libopusenc/src/opus_header.c
    libopusenc/src/resample.c
    libopusenc/src/random.c
    libopusenc/src/unicode_support.c
)

add_library(opusenc STATIC ${OPUSENC_SRC})
target_include_directories(opusenc PUBLIC libopusenc/include)
target_include_directories(opusenc PRIVATE libopusenc/src)
target_compile_definitions(opusenc PRIVATE RANDOM_PREFIX=libopusenc OUTSIDE_SPEEX PACKAGE_NAME="\\"libopusenc\\"" PACKAGE_VERSION="\\"0.2.1\\"")
target_link_libraries(opusenc PUBLIC opus ogg)

# libwebp 1.5.0 + libwebpmux (WebPAnimEncoder + NEON SIMD)
file(GLOB WEBP_ALL_SRCS
    "libwebp/sharpyuv/*.c"
    "libwebp/src/dec/*.c"
    "libwebp/src/demux/*.c"
    "libwebp/src/dsp/*.c"
    "libwebp/src/enc/*.c"
    "libwebp/src/mux/*.c"
    "libwebp/src/utils/*.c"
)

add_library(webp_mux_static STATIC ${WEBP_ALL_SRCS})
target_include_directories(webp_mux_static PUBLIC libwebp/src)
target_include_directories(webp_mux_static PRIVATE libwebp)
target_compile_definitions(webp_mux_static PRIVATE
    ANDROID
    HAVE_MALLOC_H
    HAVE_PTHREAD
    WEBP_USE_THREAD
)
target_compile_options(webp_mux_static PRIVATE -O3 -ffast-math -fvisibility=hidden)
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(webp_mux_static PRIVATE -mfpu=neon)
endif()

# Force 16 KB ELF segment alignment for Android 15/16 compatibility
add_link_options("-Wl,-z,max-page-size=16384")

# Unified Native Audio (libopusenc) + Animated/Static WebP (libwebp) Library
add_library(
    audio_opus_converter
    SHARED
    AudioOpusConverter.cpp
    WebpNativeBridge.cpp
)

target_compile_options(audio_opus_converter PRIVATE -O3 -fvisibility=hidden)
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(audio_opus_converter PRIVATE -mfpu=neon)
endif()

target_link_libraries(
    audio_opus_converter
    opusenc
    webp_mux_static
    log
)

# JNI Bridge for On-Demand Embedded Baileys Engine (:soundbot process)
add_library(
    node_bridge
    SHARED
    NodeBridge.cpp
)

target_link_libraries(
    node_bridge
    dl
    log
)
