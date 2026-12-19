cmake_minimum_required(VERSION 3.22.1)
project(audiodrop_opus CXX C)

set(CMAKE_CXX_STANDARD 17)

# Optional native rebuild recipe for libaudiodrop_opus.so (OpusCodec JNI bridge).
#
# The shipped APK does NOT invoke this from Gradle: the prebuilt libraries for arm64-v8a and
# armeabi-v7a already live in app/src/main/jniLibs/<abi>/libaudiodrop_opus.so (built from
# Opus 1.6.1 + opus_jni.cpp with NDK r26d, 16 KB-page aligned). Gradle packages jniLibs as-is,
# and a custom build without the .so still works by falling back to PCM v2 via capability
# negotiation.
#
# To rebuild manually, build libopus 1.6.1 for the target Android ABI first (static, Release),
# then link this bridge against that libopus.a:
#   $NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android24-clang++ \
#     -shared -fPIC -O2 -std=c++17 -static-libstdc++ -I<opus>/include opus_jni.cpp \
#     <opus-build>/libopus.a -llog -lm -Wl,-z,max-page-size=16384 \
#     -o libaudiodrop_opus.so
# (use armv7a-linux-androideabi24-clang++ for armeabi-v7a), then strip with llvm-strip
# --strip-unneeded. The CMake target below is that same recipe for toolchains that provide
# an imported `opus` static target plus its include directory.
add_library(audiodrop_opus SHARED opus_jni.cpp)
target_link_libraries(audiodrop_opus PRIVATE opus log)
target_link_options(audiodrop_opus PRIVATE "-Wl,-z,max-page-size=16384")
set_target_properties(audiodrop_opus PROPERTIES OUTPUT_NAME "audiodrop_opus")
