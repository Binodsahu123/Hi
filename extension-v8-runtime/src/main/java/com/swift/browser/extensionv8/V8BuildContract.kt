package com.swift.browser.extensionv8

/** V8 Build Configuration Contract. */
internal object V8BuildContract {
    const val RUNTIME_PROVIDER = "NativeScript Android Runtime"
    const val NATIVESCRIPT_PACKAGE = "@nativescript/android"
    const val NATIVESCRIPT_VERSION = "9.1.1"
    const val TARGET_ABI = "arm64-v8a"
    val SUPPORTED_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    const val TARGET_OS = "android"
    const val TARGET_CPU = "arm64"
    const val ANDROID_NDK_VERSION = "28.2.13676358"
    const val V8_VERSION = "14.9.207.39"
}
