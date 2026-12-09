cmake_minimum_required(VERSION 3.22.1)
project(voicekb_jni C CXX)

include(FetchContent)

# ---- whisper.cpp (speech recognition engine) ----
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)  # ggml's own thread pool; avoids libomp on Android
# ARMv8.2 + dot-product + fp16 covers almost every phone made since ~2018 and is
# 2-3x faster than plain ARMv8. If the app crashes with SIGILL on a very old phone,
# change this to "armv8-a".
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)

FetchContent_Declare(
    whisper
    GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
    GIT_TAG        v1.8.7
    GIT_SHALLOW    TRUE
)
FetchContent_MakeAvailable(whisper)

add_library(voicekb SHARED whisper_jni.cpp)
target_link_libraries(voicekb PRIVATE whisper android log)
