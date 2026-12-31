cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_android CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Map the Gradle ABI to the Rust target triple used by scripts/build-native.sh.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(RUST_TARGET aarch64-linux-android)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(RUST_TARGET armv7-linux-androideabi)
elseif(ANDROID_ABI STREQUAL "x86")
    set(RUST_TARGET i686-linux-android)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(RUST_TARGET x86_64-linux-android)
else()
    message(FATAL_ERROR "Unsupported ANDROID_ABI: ${ANDROID_ABI}")
endif()

# Repo layout: app/src/main/cpp -> repo root is four levels up.
set(TINYASR_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../native/tinyasr")
set(TINYASR_LIB "${TINYASR_ROOT}/target/${RUST_TARGET}/release/libtinyasr.a")

if(NOT EXISTS "${TINYASR_LIB}")
    message(FATAL_ERROR
        "libtinyasr.a not found at ${TINYASR_LIB}. "
        "Run scripts/build-native.sh first (it builds the pinned TinyASR commit for Android).")
endif()

add_library(tinyasr_jni SHARED tinyasr_jni.cpp)

target_include_directories(tinyasr_jni PRIVATE "${TINYASR_ROOT}/include")
target_link_libraries(tinyasr_jni ${TINYASR_LIB} log)

# Keep symbols hidden except the JNI exports.
set_target_properties(tinyasr_jni PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)
