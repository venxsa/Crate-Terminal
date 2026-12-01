cmake_minimum_required(VERSION 3.22)
project(crate_jni C)

if(NOT DEFINED CRATE_INCLUDE_DIR)
    message(FATAL_ERROR "CRATE_INCLUDE_DIR is required")
endif()

add_library(crate_jni SHARED crate_jni.c)
target_include_directories(crate_jni PRIVATE ${CRATE_INCLUDE_DIR})
target_compile_options(crate_jni PRIVATE -Wall -Wextra -O2)
target_link_libraries(crate_jni PRIVATE jnigraphics log dl)
target_link_options(crate_jni PRIVATE -Wl,-z,max-page-size=16384)
