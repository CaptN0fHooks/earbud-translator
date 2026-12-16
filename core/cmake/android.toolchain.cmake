# Wrapper around the NDK's CMake toolchain so whisper.cpp builds for arm64 Android.
# The file name must stay "android.toolchain.cmake": the Rust `cmake` crate uses
# that name to recognize an Android NDK build.
set(ANDROID_ABI arm64-v8a)
set(ANDROID_PLATFORM android-26)
set(ANDROID_STL c++_shared)
include("$ENV{ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake")
