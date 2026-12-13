# Preserve Brave AdBlock Rust JNI Bridge and WebView JS Cosmetic Bridge under R8 minification
-keep class com.swift.browser.adblockrustengine.nativebridge.BraveAdBlockNativeBridge {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.swift.browser.adblockrustengine.BraveAdBlockEngine {
    *;
}
-keep class com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook$SwiftAdBlockJsBridge {
    *;
}
-keep class com.swift.browser.adblockrustengine.model.** {
    *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
