cmake_minimum_required(VERSION 3.22.1)
project(vcamengine CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Built by the cargoBuild task of vcam-engine/build.gradle.kts before CMake runs
if(NOT VCAM_RUST_LIB_DIR)
    message(FATAL_ERROR "VCAM_RUST_LIB_DIR is not set")
endif()
set(VCAM_CORE_LIB "${VCAM_RUST_LIB_DIR}/${ANDROID_ABI}/libvcam_core.a")
if(NOT EXISTS "${VCAM_CORE_LIB}")
    message(FATAL_ERROR "Missing ${VCAM_CORE_LIB}: build the Rust core first")
endif()

add_library(vcam_core STATIC IMPORTED)
set_target_properties(vcam_core PROPERTIES IMPORTED_LOCATION "${VCAM_CORE_LIB}")

# VCam Engine+: the C++ engine. -ffast-math lets the compiler vectorise its float loops with
# NEON; finite math stays checked.
set(VCAM_PLUS_SOURCES plus/align.cpp plus/merge.cpp plus/finish.cpp plus/synthetic.cpp)
set_source_files_properties(${VCAM_PLUS_SOURCES} PROPERTIES
        COMPILE_OPTIONS "-O3;-ffast-math;-fno-finite-math-only")

add_library(vcamengine SHARED vcam_jni.cpp device_info.cpp ${VCAM_PLUS_SOURCES})
target_compile_options(vcamengine PRIVATE -Wall -Wextra -O2)
target_link_libraries(vcamengine PRIVATE vcam_core jnigraphics log dl m)
# Only the JNI entry points need to be visible
target_link_options(vcamengine PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
