package com.swift.browser.vpnengine.domain

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import com.swift.browser.vpnengine.data.local.VpnDao
import com.swift.browser.vpnengine.data.local.VpnProfileEntity
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Truthful capability descriptor for each registered VPN provider or tunnel backend.
 */
data class VpnProviderDescriptor(
    val providerId: String,
    val providerName: String,
    val integrationType: VpnIntegrationType,
    val supportedProtocols: List<VpnProtocol>,
    val description: String = "",
    val externalPackageName: String? = null,
    val officialWebsiteUrl: String? = null,
    val supportsFullDeviceTunnel: Boolean = integrationType == VpnIntegrationType.BUILT_IN_VPN,
    val supportsSplitTunnel: Boolean = integrationType != VpnIntegrationType.EXTERNAL_VPN_APP,
    val isInstalledOnDevice: Boolean = externalPackageName == null
) {
    val id: String
        get() = providerId

    val name: String
        get() = providerName

    val protocol: VpnProtocol
        get() = supportedProtocols.firstOrNull() ?: VpnProtocol.CUSTOM

    val isAvailable: Boolean
        get() = isInstalledOnDevice

    val statusSummary: String
        get() = description
}

interface VpnCatalogProvider {
    val descriptor: VpnProviderDescriptor
    suspend fun discoverServers(cachedEtag: String? = null): List<VpnServer>
}

interface VpnProfileImporter {
    suspend fun importProfileFromText(
        name: String,
        rawContent: String,
        sourcePath: String = ""
    ): VpnProfile?
}

interface VpnProfileExporter {
    fun exportProfileToFile(profile: VpnProfile, targetDir: File): File?
}

interface VpnProviderAdapter {
    val providerId: String
    val providerName: String
    val supportedProtocols: List<VpnProtocol>

    val descriptor: VpnProviderDescriptor
        get() = VpnProviderDescriptor(
            providerId = providerId,
            providerName = providerName,
            integrationType = VpnIntegrationType.BUILT_IN_VPN,
            supportedProtocols = supportedProtocols
        )

    suspend fun getServers(): List<VpnServer>
    suspend fun parseConfig(file: File): VpnProfile?
    suspend fun connect(profile: VpnProfile): Boolean
    suspend fun disconnect(): Boolean
}

class ProviderManager(private val vpnDao: VpnDao? = null) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val providers = mutableMapOf<String, VpnProviderAdapter>()

    private val _profiles = MutableStateFlow<List<VpnProfile>>(emptyList())
    val profiles: StateFlow<List<VpnProfile>> = _profiles.asStateFlow()

    private val _providerDescriptors = MutableStateFlow<List<VpnProviderDescriptor>>(emptyList())
    val providerDescriptors: StateFlow<List<VpnProviderDescriptor>> = _providerDescriptors.asStateFlow()

    suspend fun hydrateProfiles() {
        val persisted = vpnDao?.getProfiles()?.map { it.toDomain() }.orEmpty()
        if (persisted.isNotEmpty()) {
            _profiles.value = persisted
        }
    }

    fun registerProvider(adapter: VpnProviderAdapter) {
        providers[adapter.providerId] = adapter
        refreshDescriptors(null)
    }

    fun getProvider(id: String): VpnProviderAdapter? = providers[id]

    fun getAllProviders(): List<VpnProviderAdapter> = providers.values.toList()

    fun refreshDescriptors(context: Context?) {
        val pm = context?.packageManager
        _providerDescriptors.value = providers.values.map { adapter ->
            val base = adapter.descriptor
            val pkg = base.externalPackageName
            val installed = if (pkg.isNullOrBlank()) {
                true
            } else if (pm != null) {
                isPackageInstalled(pm, pkg)
            } else {
                false
            }
            base.copy(isInstalledOnDevice = installed)
        }
    }

    fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return runCatching {
            pm.getPackageInfo(packageName, 0)
            true
        }.getOrDefault(false)
    }

    /**
     * Checks whether the Android OS currently reports an active system-wide VPN transport
     * (e.g., when returning from an External VPN App like Proton VPN, Windscribe, or RiseupVPN).
     * Never marks Swift's built-in service as CONNECTED when an external app owns the tunnel.
     */
    fun isSystemVpnTransportActive(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.getOrDefault(false)
    }

    /**
     * Launches an installed External VPN App or opens its official Play Store / website page
     * if the user chooses to install it. Never fabricates a built-in connection.
     */
    fun launchExternalProviderApp(context: Context, providerId: String): Result<String> {
        val descriptor = _providerDescriptors.value.find { it.providerId == providerId }
            ?: providers[providerId]?.descriptor
            ?: return Result.failure(IllegalArgumentException("Unknown VPN provider: $providerId"))

        val pkg = descriptor.externalPackageName
            ?: return Result.failure(IllegalStateException("${descriptor.providerName} is a built-in provider"))

        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(launchIntent)
                "Launched ${descriptor.providerName} (External VPN App)"
            }
        }

        val fallbackUrl = descriptor.officialWebsiteUrl ?: "https://play.google.com/store/apps/details?id=$pkg"
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(viewIntent)
            "${descriptor.providerName} is not installed; opened official page"
        }
    }

    fun exportProfile(profileId: String, targetDir: File): File? {
        val profile = getProfileById(profileId) ?: return null
        val exporter = providers.values
            .filterIsInstance<VpnProfileExporter>()
            .firstOrNull { adapter ->
                (adapter as? VpnProviderAdapter)?.supportedProtocols?.contains(profile.protocol) == true
            }
        if (exporter != null) {
            return exporter.exportProfileToFile(profile, targetDir)
        }
        if (!targetDir.exists()) targetDir.mkdirs()
        val ext = if (profile.protocol == VpnProtocol.WIREGUARD) "conf" else "ovpn"
        val safeName = profile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "exported_profile" }
        val file = File(targetDir, "$safeName.$ext")
        file.writeText(profile.configData)
        return file
    }

    fun getProfileById(profileId: String): VpnProfile? = _profiles.value.find { it.id == profileId }

    fun addProfile(profile: VpnProfile) {
        val current = _profiles.value.toMutableList()
        current.removeAll { it.id == profile.id }
        current.add(0, profile)
        _profiles.value = current
        scope.launch {
            vpnDao?.upsertProfile(VpnProfileEntity.fromDomain(profile))
        }
    }

    fun removeProfile(profileId: String) {
        val current = _profiles.value.toMutableList()
        current.removeAll { it.id == profileId }
        _profiles.value = current
        scope.launch {
            vpnDao?.deleteProfile(profileId)
        }
    }

    fun updateProfile(profile: VpnProfile) {
        val current = _profiles.value.toMutableList()
        val index = current.indexOfFirst { it.id == profile.id }
        if (index != -1) {
            current[index] = profile
            _profiles.value = current
            scope.launch {
                vpnDao?.upsertProfile(VpnProfileEntity.fromDomain(profile))
            }
        }
    }
}
