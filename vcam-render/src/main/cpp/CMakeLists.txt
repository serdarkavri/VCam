cmake_minimum_required(VERSION 3.22.1)
project(vcamrender LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED VCAM_RENDER_RUST_LIB)
    message(FATAL_ERROR "VCAM_RENDER_RUST_LIB must point to libvcam_render.a")
endif()

add_library(vcam_render_rust STATIC IMPORTED)
set_target_properties(vcam_render_rust PROPERTIES
    IMPORTED_LOCATION "${VCAM_RENDER_RUST_LIB}"
)

add_library(vcamrender SHARED jni.cpp)

target_link_libraries(vcamrender
    PRIVATE
        vcam_render_rust
        log
        m
)
