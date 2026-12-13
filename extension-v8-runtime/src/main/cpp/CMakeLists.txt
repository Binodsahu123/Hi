cmake_minimum_required(VERSION 3.22.1)
project("orion_extension_v8" LANGUAGES C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(ORION_REQUIRE_NATIVE_V8 "Fail when NativeScript runtime artifact is missing" ON)
option(ORION_ALLOW_V8_STUB "Allow a development-only build without native V8" OFF)

if(NOT ANDROID)
    message(FATAL_ERROR "Orion Native V8 is Android-only")
endif()

include_directories(${CMAKE_CURRENT_SOURCE_DIR}/include)

find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)
find_library(m-lib m)

if(DEFINED ORION_V8_JNILIBS_DIR AND EXISTS "${ORION_V8_JNILIBS_DIR}/${ANDROID_ABI}/libNativeScript.so")
    set(NATIVE_SCRIPT_SO "${ORION_V8_JNILIBS_DIR}/${ANDROID_ABI}/libNativeScript.so")
elseif(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/v8JniLibs/${ANDROID_ABI}/libNativeScript.so")
    set(NATIVE_SCRIPT_SO "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/v8JniLibs/${ANDROID_ABI}/libNativeScript.so")
else()
    set(NATIVE_SCRIPT_SO "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libNativeScript.so")
endif()

if(EXISTS "${NATIVE_SCRIPT_SO}")
    add_library(NativeScript SHARED IMPORTED)
    set_target_properties(NativeScript PROPERTIES IMPORTED_LOCATION "${NATIVE_SCRIPT_SO}")
    set(V8_LIB_TARGET NativeScript)
    # Match precompiled libNativeScript.so V8 build configuration per ABI:
    # - 64-bit (arm64-v8a, x86_64): compressed pointers + 31-bit Smis, no sandbox, no debug checks (config=0b01011)
    # - 32-bit (armeabi-v7a, x86): uncompressed pointers, no sandbox, no debug checks (config=0b01010)
    # Note: Do NOT manually define V8_TARGET_OS_ANDROID without V8_HAVE_TARGET_OS; v8config.h
    # auto-defines V8_TARGET_OS_ANDROID from __ANDROID__ (and errors if set without V8_HAVE_TARGET_OS).
    if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
        add_compile_definitions(
            ORION_HAS_V8=1
            V8_COMPRESS_POINTERS=1
            V8_31BIT_SMIS_ON_64BIT_ARCH=1
        )
    else()
        add_compile_definitions(
            ORION_HAS_V8=1
        )
    endif()
    message(STATUS "[CMake] Using NativeScript precompiled V8 runtime for ${ANDROID_ABI}: ${NATIVE_SCRIPT_SO}")
else()
    if(ORION_REQUIRE_NATIVE_V8 OR NOT ORION_ALLOW_V8_STUB)
        message(FATAL_ERROR "Required NativeScript runtime library is missing for ${ANDROID_ABI}: ${NATIVE_SCRIPT_SO}")
    endif()
    message(WARNING "[CMake] NativeScript runtime absent for ${ANDROID_ABI}; building graceful WebView-fallback stub (ORION_HAS_V8=0)")
    set(V8_LIB_TARGET "")
    add_compile_definitions(ORION_HAS_V8=0)
endif()

add_library(orion_extension_v8 SHARED
    kiwi_os_signal_guard.c
    kiwi_extension_registry.cpp
    kiwi_url_loader_factory.cpp
    kiwi_service_worker_task_queue.cpp
    kiwi_message_router.cpp
    kiwi_extension_api_dispatcher.cpp
    kiwi_process_manager.cpp
    v8_runtime.cpp
    v8_isolate_manager.cpp
    v8_context.cpp
    v8_value_converter.cpp
    v8_host_api.cpp
    v8_jni.cpp
)

target_link_libraries(orion_extension_v8 ${log-lib} ${android-lib} ${dl-lib} ${m-lib} ${V8_LIB_TARGET})

