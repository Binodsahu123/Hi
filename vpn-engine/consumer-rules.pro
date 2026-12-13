# Preserve public entry point and service components for R8 / minification
-keep class com.swift.browser.vpnengine.api.** { *; }
-keep class com.swift.browser.vpnengine.VpnEngineActivity { *; }
-keep class com.swift.browser.vpnengine.service.SwiftVpnService { *; }
-keep class com.swift.browser.vpnengine.domain.VpnRefreshWorker { *; }

# Keep Room entities & DAOs
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class com.swift.browser.vpnengine.data.local.** { *; }
-keep @androidx.room.Dao interface com.swift.browser.vpnengine.data.local.** { *; }
-keep class com.swift.browser.vpnengine.data.model.** { *; }

# Keep OpenVPN management / JNI bridge signatures when native core is bundled
-keepclassmembers class com.swift.browser.vpnengine.service.OpenVpnManagementBridge { *; }
-dontwarn de.blinkt.openvpn.**

# Keep WireGuard JNI & Config classes
-keep class com.wireguard.android.backend.** { *; }
-keep class com.wireguard.android.util.** { *; }
-keep class com.wireguard.config.** { *; }
-keep class com.wireguard.crypto.** { *; }
