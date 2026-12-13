# Proguard rules for extension-engine module
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.swift.browser.extensionengine.RuntimeBridge { *; }
-keep class com.swift.browser.extensionengine.ChromeWebStoreBridge { *; }
-keep class com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge { *; }
-keep class com.swift.browser.extensionengine.ExtensionDatabase { *; }
-keep class com.swift.browser.extensionengine.ExtensionDatabase_Impl { *; }
-keep class com.swift.browser.extensionengine.ExtensionDao { *; }
-keep class com.swift.browser.extensionengine.ExtensionDao_Impl { *; }
-keep class com.swift.browser.extensionengine.StorageDao { *; }
-keep class com.swift.browser.extensionengine.StorageDao_Impl { *; }
-keep class com.swift.browser.extensionengine.ExtensionEntity { *; }
-keep class com.swift.browser.extensionengine.StorageEntity { *; }

