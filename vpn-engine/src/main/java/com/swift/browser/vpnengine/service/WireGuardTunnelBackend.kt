package com.swift.browser.vpnengine.service

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.swift.browser.vpnengine.data.provider.WireGuardAdapter
import com.swift.browser.vpnengine.domain.NativeEngineStatus
import com.swift.browser.vpnengine.domain.VpnSettings
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.util.SharedLibraryLoader
import com.wireguard.config.Config
import java.lang.reflect.Method
import java.net.Inet6Address

sealed class WireGuardStartOutcome {
    data class Running(val session: WireGuardTunnelSession) : WireGuardStartOutcome()
    data class NativeError(val status: NativeEngineStatus, val message: String) : WireGuardStartOutcome()
    data class ConfigInvalid(val message: String) : WireGuardStartOutcome()
}

data class WireGuardTransferStats(
    val rxBytes: Long,
    val txBytes: Long,
    val lastHandshakeEpochSec: Long
)

/**
 * Integrates the official WireGuard Android Tunnel Library (`com.wireguard.android:tunnel`,
 * `libwg-go.so`) directly into the single central [SwiftVpnService] without starting
 * a competing `GoBackend$VpnService`.
 */
object WireGuardTunnelBackend {
    private const val TAG = "WireGuardBackend"

    @Volatile
    private var libraryLoaded = false

    private val wgTurnOnMethod: Method by lazy {
        GoBackend::class.java.getDeclaredMethod(
            "wgTurnOn",
            String::class.java,
            Int::class.javaPrimitiveType,
            String::class.java
        ).apply { isAccessible = true }
    }

    private val wgTurnOffMethod: Method by lazy {
        GoBackend::class.java.getDeclaredMethod(
            "wgTurnOff",
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
    }

    private val wgGetSocketV4Method: Method by lazy {
        GoBackend::class.java.getDeclaredMethod(
            "wgGetSocketV4",
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
    }

    private val wgGetSocketV6Method: Method by lazy {
        GoBackend::class.java.getDeclaredMethod(
            "wgGetSocketV6",
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
    }

    private val wgGetConfigMethod: Method by lazy {
        GoBackend::class.java.getDeclaredMethod(
            "wgGetConfig",
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
    }

    private val wgVersionMethod: Method by lazy {
        GoBackend::class.java.getDeclaredMethod("wgVersion").apply { isAccessible = true }
    }

    fun inspectWireGuardNativeStatus(context: Context): Pair<NativeEngineStatus, String?> {
        val supportedAbi = Build.SUPPORTED_ABIS.firstOrNull {
            it in OpenVpnManagementBridge.SUPPORTED_PROJECT_ABIS
        } ?: return NativeEngineStatus.UNSUPPORTED_ABI to null

        return try {
            ensureLibraryLoaded(context)
            val version = (wgVersionMethod.invoke(null) as? String)?.trim()
            if (!version.isNullOrBlank()) {
                NativeEngineStatus.NATIVE_ENGINE_INSTALLED to version
            } else {
                NativeEngineStatus.NATIVE_LIBRARY_LOAD_FAILED to null
            }
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "WireGuard native library load failed on $supportedAbi: ${e.message}")
            NativeEngineStatus.NATIVE_LIBRARY_LOAD_FAILED to null
        } catch (e: Throwable) {
            Log.w(TAG, "WireGuard inspection error: ${e.message}")
            NativeEngineStatus.NATIVE_ENGINE_MISSING to null
        }
    }

    @Synchronized
    private fun ensureLibraryLoaded(context: Context) {
        if (libraryLoaded) return
        SharedLibraryLoader.loadSharedLibrary(context, "wg-go")
        libraryLoaded = true
    }

    fun startTunnel(
        vpnService: VpnService,
        rawWireGuardConfig: String,
        fallbackDns: List<String>,
        settings: VpnSettings,
        sessionName: String
    ): WireGuardStartOutcome {
        val meta = WireGuardAdapter.parseWireGuardMetadata(rawWireGuardConfig)
            ?: return WireGuardStartOutcome.ConfigInvalid("Invalid WireGuard .conf configuration")

        val (wgStatus, _) = inspectWireGuardNativeStatus(vpnService)
        if (wgStatus != NativeEngineStatus.NATIVE_ENGINE_INSTALLED) {
            return WireGuardStartOutcome.NativeError(
                status = wgStatus,
                message = "WireGuard native engine (${wgStatus.displayLabel}) is not ready on this ABI."
            )
        }

        val config = meta.config
        val tunPfd = buildWireGuardVpnInterface(
            vpnService = vpnService,
            config = config,
            fallbackDns = fallbackDns,
            settings = settings,
            sessionName = sessionName
        ) ?: return WireGuardStartOutcome.NativeError(
            status = NativeEngineStatus.TUNNEL_CONNECTION_FAILED,
            message = "Failed to establish Android TUN interface for WireGuard"
        )

        return try {
            val detachedFd = tunPfd.detachFd()
            val userspaceConfig = config.toWgUserspaceString()
            val handle = (wgTurnOnMethod.invoke(null, "swift_wg0", detachedFd, userspaceConfig) as? Int) ?: -1
            runCatching { tunPfd.close() }

            if (handle < 0) {
                return WireGuardStartOutcome.NativeError(
                    status = NativeEngineStatus.TUNNEL_CONNECTION_FAILED,
                    message = "WireGuard GoBackend wgTurnOn failed with code $handle"
                )
            }

            val sock4 = (wgGetSocketV4Method.invoke(null, handle) as? Int) ?: -1
            val sock6 = (wgGetSocketV6Method.invoke(null, handle) as? Int) ?: -1
            if (sock4 >= 0) vpnService.protect(sock4)
            if (sock6 >= 0) vpnService.protect(sock6)

            val hasIpv6 = config.`interface`.addresses.any { it.address is Inet6Address }
            val hasCustomDns = config.`interface`.dnsServers.isNotEmpty() || fallbackDns.isNotEmpty()

            WireGuardStartOutcome.Running(
                WireGuardTunnelSession(
                    handle = handle,
                    hasIpv6 = hasIpv6,
                    hasProtectedDns = hasCustomDns
                )
            )
        } catch (e: Throwable) {
            runCatching { tunPfd.close() }
            WireGuardStartOutcome.NativeError(
                status = NativeEngineStatus.TUNNEL_CONNECTION_FAILED,
                message = "WireGuard activation error: ${e.cause?.message ?: e.message}"
            )
        }
    }

    private fun buildWireGuardVpnInterface(
        vpnService: VpnService,
        config: Config,
        fallbackDns: List<String>,
        settings: VpnSettings,
        sessionName: String
    ): ParcelFileDescriptor? {
        val iface = config.`interface`
        val builder = vpnService.Builder()
            .setSession(sessionName)
            .setMtu(iface.mtu.orElse(1280).coerceIn(1280, 1500))

        for (addr in iface.addresses) {
            runCatching { builder.addAddress(addr.address, addr.mask) }
        }

        val dnsAddresses = iface.dnsServers.mapNotNull { it.hostAddress }
            .ifEmpty { fallbackDns.filter { it.isNotBlank() } }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        for (dns in dnsAddresses) {
            runCatching { builder.addDnsServer(dns) }
        }

        var addedRoutes = 0
        for (peer in config.peers) {
            for (allowed in peer.allowedIps) {
                runCatching {
                    builder.addRoute(allowed.address, allowed.mask)
                    addedRoutes++
                }
            }
        }
        if (addedRoutes == 0) {
            builder.addRoute("0.0.0.0", 0)
        }

        if (settings.splitTunneling && settings.browserOnlyMode) {
            runCatching { builder.addAllowedApplication(vpnService.packageName) }
        } else {
            for (excluded in iface.excludedApplications) {
                runCatching { builder.addDisallowedApplication(excluded) }
            }
            for (included in iface.includedApplications) {
                runCatching { builder.addAllowedApplication(included) }
            }
        }

        if (!settings.killSwitch) {
            runCatching { builder.allowBypass() }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        return builder.establish()
    }

    internal fun queryTransferStats(handle: Int): WireGuardTransferStats {
        if (handle < 0) return WireGuardTransferStats(0L, 0L, 0L)
        val raw = runCatching { wgGetConfigMethod.invoke(null, handle) as? String }.getOrNull().orEmpty()
        if (raw.isBlank()) return WireGuardTransferStats(0L, 0L, 0L)

        var rx = 0L
        var tx = 0L
        var lastHandshake = 0L
        for (line in raw.lineSequence()) {
            when {
                line.startsWith("rx_bytes=") -> rx += line.removePrefix("rx_bytes=").trim().toLongOrNull() ?: 0L
                line.startsWith("tx_bytes=") -> tx += line.removePrefix("tx_bytes=").trim().toLongOrNull() ?: 0L
                line.startsWith("last_handshake_time_sec=") -> {
                    val hs = line.removePrefix("last_handshake_time_sec=").trim().toLongOrNull() ?: 0L
                    if (hs > lastHandshake) lastHandshake = hs
                }
            }
        }
        return WireGuardTransferStats(rxBytes = rx, txBytes = tx, lastHandshakeEpochSec = lastHandshake)
    }

    internal fun stopTunnelHandle(handle: Int) {
        if (handle < 0) return
        runCatching { wgTurnOffMethod.invoke(null, handle) }
    }
}

class WireGuardTunnelSession(
    private val handle: Int,
    val hasIpv6: Boolean,
    val hasProtectedDns: Boolean
) {
    @Volatile
    private var stopped = false

    fun pollStats(): WireGuardTransferStats {
        if (stopped) return WireGuardTransferStats(0L, 0L, 0L)
        return WireGuardTunnelBackend.queryTransferStats(handle)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        WireGuardTunnelBackend.stopTunnelHandle(handle)
    }
}
