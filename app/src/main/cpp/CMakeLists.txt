cmake_minimum_required(VERSION 3.22.1)
project(transcribe_jni VERSION 1.52.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_SHARED ON CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_OPENMP OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_SYSTEM_BLAS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_METAL OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_VULKAN OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_CUDA OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_HIP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
if (ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
endif()

add_subdirectory(
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/transcribe.cpp"
    "${CMAKE_CURRENT_BINARY_DIR}/transcribe_cpp"
)

target_include_directories(transcribe PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/transcribe.cpp/include"
)

# --- eSpeak NG (text-to-IPA only, static, zero audio/MBROLA deps) ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(HAVE_MKSTEMP 1)
set(USE_ASYNC OFF CACHE BOOL "" FORCE)
set(USE_MBROLA OFF CACHE BOOL "" FORCE)
set(USE_LIBSONIC OFF CACHE BOOL "" FORCE)
set(USE_LIBPCAUDIO OFF CACHE BOOL "" FORCE)
set(USE_KLATT OFF CACHE BOOL "" FORCE)
set(USE_SPEECHPLAYER OFF CACHE BOOL "" FORCE)

set(ESPEAK_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/espeak-ng")

add_library(espeak-include INTERFACE)
target_include_directories(espeak-include INTERFACE
    "${ESPEAK_ROOT}/src/include"
)

add_subdirectory(
    "${ESPEAK_ROOT}/src/ucd-tools"
    "${CMAKE_CURRENT_BINARY_DIR}/espeak_ucd"
)
add_subdirectory(
    "${ESPEAK_ROOT}/src/libespeak-ng"
    "${CMAKE_CURRENT_BINARY_DIR}/espeak_lib"
)
target_include_directories(espeak-ng BEFORE PRIVATE
    "${ESPEAK_ROOT}/src/include/compat"
)

add_library(transcribe_jni SHARED
    transcribe_jni.cpp
    espeak_jni.cpp
)

target_include_directories(transcribe_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/transcribe.cpp/include"
    "${ESPEAK_ROOT}/src/include"
)

target_link_libraries(transcribe_jni PRIVATE
    transcribe
    espeak-ng
    log
)
