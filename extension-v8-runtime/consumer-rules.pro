# JNI entry points are resolved by native code at runtime. Keep class and method names stable.
-keep class com.swift.browser.extensionv8.V8NativeBridge { *; }
-keep class com.swift.browser.extensionv8.V8RuntimeBridge { *; }
-keep class com.swift.browser.extensionv8.V8WorkerManager { *; }
-keep class com.swift.browser.extensionv8.V8WorkerProcessService { *; }
-keep class com.swift.browser.extensionv8.RemoteV8WorkerClient { *; }
-keep class com.swift.browser.extensionv8.IV8WorkerService** { *; }
-keep class com.swift.browser.extensionv8.IV8WorkerHostCallback** { *; }
-keep class com.tns.** { *; }
-dontwarn com.tns.**
