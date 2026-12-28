cmake_minimum_required(VERSION 3.22)

project(quickjs_jni C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS ON)

set(QUICKJS_DIR ${CMAKE_CURRENT_SOURCE_DIR}/vendor/quickjs-ng)

add_library(quickjs_jni SHARED
    quickjs_jni.c
    ${QUICKJS_DIR}/quickjs.c
    ${QUICKJS_DIR}/libregexp.c
    ${QUICKJS_DIR}/libunicode.c
    ${QUICKJS_DIR}/dtoa.c
)

target_include_directories(quickjs_jni PRIVATE
    ${QUICKJS_DIR}
)

target_compile_definitions(quickjs_jni PRIVATE
    _GNU_SOURCE
    QUICKJS_NG_BUILD
)

target_compile_options(quickjs_jni PRIVATE -fvisibility=hidden -O2)

target_link_libraries(quickjs_jni log m)
