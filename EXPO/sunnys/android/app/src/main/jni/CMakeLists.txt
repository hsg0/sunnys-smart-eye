# FILE: CMakeLists.txt
# LOCATION: EXPO/sunnys/android/app/src/main/jni/CMakeLists.txt
# WHY: Android needs a C++ build script so the app can read live video frames from plugged-in USB cameras.
# WHAT: Builds React Native's app library together with our USB camera capture C++ file.
# HOW: Includes React Native's standard CMake setup, which compiles every .cpp file in this folder into libappmodules.so.
# WHEN: Runs during the Android native build when Gradle compiles C++ code.
# WHERE: Referenced by EXPO/sunnys/android/app/build.gradle and compiles OnLoad.cpp and uvcCameraCapture.cpp.

cmake_minimum_required(VERSION 3.13)

project(appmodules)

include(${REACT_ANDROID_DIR}/cmake-utils/ReactNative-application.cmake)
