package com.swift.browser.vpnengine.service

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import com.swift.browser.vpnengine.data.parser.OvpnConfigSanitizer
import com.swift.browser.vpnengine.domain.NativeEngineStatus
import com.swift.browser.vpnengine.domain.NativeRuntimeDiagnostics
import com.swift.browser.vpnengine.domain.VpnSettings
import com.swift.browser.vpnengine.domain.VpnStateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.ZipFile

sealed class OpenVpnStartOutcome {
    data class Running(val session: OpenVpnManagementSession) : OpenVpnStartOutcome()
    data class BinaryMissing(
        val checkedPaths: List<String>,
        val status: NativeEngineStatus = NativeEngineStatus.NATIVE_ENGINE_MISSING
    ) : OpenVpnStartOutcome()
    data class ConfigInvalid(val errors: List<String>) : OpenVpnStartOutcome()
    data class LaunchError(
        val message: String,
        val status: NativeEngineStatus = NativeEngineStatus.MANAGEMENT_INTERFACE_FAILED
    ) : OpenVpnStartOutcome()
}

interface OpenVpnEventListener {
    fun onStateChanged(stateName: String, localIp: String?)
    fun onByteCount(inBytes: Long, outBytes: Long)
    fun onProtectFd(fd: FileDescriptor): Boolean
    fun onTunRequested(
        localAddress: String,
        prefixLength: Int,
        mtu: Int,
        routes: List<Pair<String, Int>>,
        pushedDns: List<String>,
        localIpv6: String? = null,
        prefixLength6: Int = 64,
        routes6: List<Pair<String, Int>> = emptyList()
    ): ParcelFileDescriptor?
    fun onLog(message: String, level: String = "INFO")
    fun onProcessExited(exitCode: Int)
}

/**
 * Prepares sanitized OpenVPN 2.6 configs, verifies native ABI binaries (libovpnexec.so + libopenvpn.so),
 * and implements the Android OpenVPN management UNIX socket protocol
 * (NEED-OK PROTECTFD / OPENTUN / IFCONFIG / ROUTE / DNSSERVER + SCM_RIGHTS FD transfer).
 */
object OpenVpnManagementBridge {
    private const val TAG = "OpenVpnBridge"
    val SUPPORTED_PROJECT_ABIS = listOf("arm64-v8a")

    fun findNativeBinary(context: Context): Pair<File?, List<String>> {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val runtimeDir = File(context.filesDir, "vpn_runtime")
        val candidates = listOf(
            File(nativeDir, "libovpnexec.so"),
            File(nativeDir, "libopenvpn.so"),
            File(runtimeDir, "libovpnexec.so"),
            File(runtimeDir, "openvpn")
        )
        val foundInNativeDir = listOf(
            File(nativeDir, "libovpnexec.so"),
            File(nativeDir, "libopenvpn.so")
        ).firstOrNull { file ->
            isValidElfFile(file)
        }
        val found = foundInNativeDir
            ?: extractFromInstalledApkIfNeeded(context, runtimeDir)
            ?: listOf(
                File(runtimeDir, "libovpnexec.so"),
                File(runtimeDir, "openvpn")
            ).firstOrNull { file ->
                isValidElfFile(file)
            }

        return found to candidates.map { it.absolutePath }
    }

    /**
     * Inspects actual packaged native binaries for both OpenVPN and WireGuard across ABIs
     * and returns truthful [NativeRuntimeDiagnostics].
     */
    fun inspectNativeRuntime(context: Context): NativeRuntimeDiagnostics {
        val deviceAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val primaryAbi = deviceAbis.firstOrNull() ?: "unknown"
        val matchingAbi = deviceAbis.firstOrNull { it in SUPPORTED_PROJECT_ABIS }

        val verifiedAbis = detectBundledAbis(context)
        if (matchingAbi == null) {
            return NativeRuntimeDiagnostics(
                openVpnStatus = NativeEngineStatus.UNSUPPORTED_ABI,
                wireGuardStatus = NativeEngineStatus.UNSUPPORTED_ABI,
                devicePrimaryAbi = primaryAbi,
                verifiedAbis = verifiedAbis,
                detailMessage = "Device ABI ($primaryAbi) is not in supported ABIs (${SUPPORTED_PROJECT_ABIS.joinToString()})"
            )
        }

        val (ovpnBin, checkedPaths) = findNativeBinary(context)
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val runtimeDir = File(context.filesDir, "vpn_runtime")
        val hasLibOpenVpn = isValidElfFile(File(nativeDir, "libopenvpn.so")) ||
            isValidElfFile(File(runtimeDir, "libopenvpn.so"))

        val ovpnStatus = when {
            ovpnBin == null -> NativeEngineStatus.NATIVE_ENGINE_MISSING
            !hasLibOpenVpn -> NativeEngineStatus.NATIVE_LIBRARY_LOAD_FAILED
            else -> NativeEngineStatus.NATIVE_ENGINE_INSTALLED
        }

        val (wgStatus, wgVersion) = WireGuardTunnelBackend.inspectWireGuardNativeStatus(context)

        val detail = buildString {
            append("ABI: $matchingAbi")
            append(" • OpenVPN: ${ovpnStatus.displayLabel}")
            append(" • WireGuard: ${wgStatus.displayLabel}")
            if (!wgVersion.isNullOrBlank()) append(" ($wgVersion)")
            if (ovpnBin == null) append(" • Checked: ${checkedPaths.firstOrNull()}")
        }

        return NativeRuntimeDiagnostics(
            openVpnStatus = ovpnStatus,
            wireGuardStatus = wgStatus,
            devicePrimaryAbi = primaryAbi,
            verifiedAbis = verifiedAbis,
            openVpnBinaryPath = ovpnBin?.absolutePath,
            wireGuardVersion = wgVersion,
            detailMessage = detail
        )
    }

    private fun getInstalledApkFiles(context: Context): List<File> {
        val appInfo = context.applicationInfo
        val paths = buildList {
            appInfo.sourceDir?.let { add(it) }
            appInfo.splitSourceDirs?.let { addAll(it) }
        }
        return paths.map { File(it) }.filter { it.exists() && it.isFile }
    }

    private fun detectBundledAbis(context: Context): List<String> {
        val result = linkedSetOf<String>()
        val nativeDir = context.applicationInfo.nativeLibraryDir?.let { File(it) }
        if (nativeDir != null &&
            isValidElfFile(File(nativeDir, "libovpnexec.so")) &&
            isValidElfFile(File(nativeDir, "libopenvpn.so"))
        ) {
            val primary = (Build.SUPPORTED_ABIS ?: emptyArray()).firstOrNull { it in SUPPORTED_PROJECT_ABIS } ?: "arm64-v8a"
            result.add(primary)
        }
        for (apkFile in getInstalledApkFiles(context)) {
            runCatching {
                ZipFile(apkFile).use { zip ->
                    for (abi in SUPPORTED_PROJECT_ABIS) {
                        val hasOvpnExec = zip.getEntry("lib/$abi/libovpnexec.so") != null
                        val hasOvpnLib = zip.getEntry("lib/$abi/libopenvpn.so") != null
                        val hasWgGo = zip.getEntry("lib/$abi/libwg-go.so") != null
                        if (hasOvpnExec && hasOvpnLib && hasWgGo) {
                            result.add(abi)
                        }
                    }
                }
            }
        }
        return result.toList()
    }

    private fun isValidElfFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 512L) return false
        val hasElfMagic = runCatching {
            file.inputStream().use { ins ->
                val header = ByteArray(4)
                val read = ins.read(header)
                read == 4 &&
                    header[0] == 0x7F.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
        if (!hasElfMagic) return false
        if (!file.canExecute()) {
            runCatching { file.setExecutable(true, false) }
            runCatching { file.setExecutable(true, true) }
        }
        return true
    }

    /**
     * If the OS installer did not unpack jniLibs to nativeLibraryDir, extracts the signed
     * APK's own bundled lib/<abi>/libovpnexec.so and lib/<abi>/libopenvpn.so into filesDir/vpn_runtime.
     * Never downloads any external binary from the network.
     */
    private fun extractFromInstalledApkIfNeeded(context: Context, runtimeDir: File): File? {
        val apkFiles = getInstalledApkFiles(context)
        if (apkFiles.isEmpty()) return null
        val targetAbi = (Build.SUPPORTED_ABIS ?: emptyArray()).firstOrNull { it in SUPPORTED_PROJECT_ABIS } ?: return null

        return runCatching {
            runtimeDir.mkdirs()
            for (libName in listOf("libopenvpn.so", "libovpnexec.so")) {
                val outFile = File(runtimeDir, libName)
                if (isValidElfFile(outFile)) continue
                for (apkFile in apkFiles) {
                    ZipFile(apkFile).use { zip ->
                        val entry = zip.getEntry("lib/$targetAbi/$libName")
                        if (entry != null) {
                            zip.getInputStream(entry).use { input ->
                                outFile.outputStream().use { output ->
                                    input.copyTo(output)
                                }
                            }
                            outFile.setReadable(true, false)
                            outFile.setExecutable(true, false)
                            outFile.setExecutable(true, true)
                        }
                    }
                    if (isValidElfFile(outFile)) break
                }
            }
            val execFile = File(runtimeDir, "libovpnexec.so")
            if (isValidElfFile(execFile)) execFile else null
        }.getOrNull()
    }

    fun prepareSanitizedRuntimeConfig(
        context: Context,
        rawOvpnConfig: String,
        dnsAddresses: List<String>,
        preferTcp443: Boolean,
        socketPath: String,
        tmpDirPath: String
    ): Result<File> {
        val sanitized = OvpnConfigSanitizer.sanitize(rawOvpnConfig, requireInlineCa = false)
        if (!sanitized.isValid) {
            return Result.failure(IllegalArgumentException(sanitized.errors.joinToString("; ")))
        }

        val runtimeDir = File(context.filesDir, "vpn_runtime").apply { mkdirs() }
        val configFile = File(runtimeDir, "active_client.ovpn")

        val cleanConfig = sanitized.sanitizedConfig.trimEnd()
        val legacyCipher = Regex("""(?m)^\s*cipher\s+([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(cleanConfig)
            ?.groupValues
            ?.getOrNull(1)
            ?.uppercase()

        val sb = StringBuilder(cleanConfig)
        sb.appendLine()
        sb.appendLine("# Swift Browser Managed Runtime Directives")
        sb.appendLine("management $socketPath unix")
        sb.appendLine("management-client")
        sb.appendLine("management-hold")
        sb.appendLine("management-query-passwords")
        sb.appendLine("management-signal")
        sb.appendLine("tmp-dir $tmpDirPath")
        sb.appendLine("connect-retry 1 3")
        sb.appendLine("connect-retry-max 2")
        sb.appendLine("resolv-retry 5")
        sb.appendLine("hand-window 12")
        sb.appendLine("persist-key")
        sb.appendLine("persist-tun")

        // OpenVPN 2.6 compatibility for VPN Gate & custom relays using AES-128-CBC / AES-256-CBC
        if (!cleanConfig.contains("data-ciphers", ignoreCase = true)) {
            val defaultCiphers = mutableListOf(
                "AES-256-GCM",
                "AES-128-GCM",
                "CHACHA20-POLY1305",
                "AES-128-CBC",
                "AES-256-CBC"
            )
            if (!legacyCipher.isNullOrBlank() && legacyCipher !in defaultCiphers) {
                defaultCiphers.add(legacyCipher)
            }
            sb.appendLine("data-ciphers ${defaultCiphers.joinToString(":")}")
        }
        if (!cleanConfig.contains("data-ciphers-fallback", ignoreCase = true)) {
            sb.appendLine("data-ciphers-fallback ${legacyCipher ?: "AES-128-CBC"}")
        }
        // VPN Gate volunteer relays frequently use 1024-bit RSA/MD5-SHA1 certificates which OpenSSL 3 rejects at SECLEVEL>=1.
        // tls-cert-profile insecure invokes SSL_CTX_set_security_level(ctx, 0) BEFORE loading inline <ca> and <cert>.
        if (!cleanConfig.contains("tls-cert-profile", ignoreCase = true)) {
            sb.appendLine("tls-cert-profile insecure")
        }
        if (!cleanConfig.contains("tls-cipher", ignoreCase = true)) {
            sb.appendLine("tls-cipher DEFAULT:@SECLEVEL=0")
        }
        // SoftEther VPN Gate servers frequently push comp-lzo options in PUSH_REPLY; allow-compression asym avoids OpenVPN 2.6 OPTIONS ERROR
        if (!cleanConfig.contains("allow-compression", ignoreCase = true)) {
            sb.appendLine("allow-compression asym")
        }

        for (dns in dnsAddresses) {
            if (dns.isNotBlank()) {
                sb.appendLine("dhcp-option DNS $dns")
            }
        }
        if (preferTcp443 && !cleanConfig.contains("proto tcp", ignoreCase = true)) {
            sb.appendLine("# TCP 443 preference active in candidate ranker")
        }

        configFile.writeText(sb.toString())
        return Result.success(configFile)
    }

    fun configureVpnBuilder(
        vpnService: VpnService,
        sessionName: String,
        localAddress: String,
        prefixLength: Int,
        mtu: Int,
        routes: List<Pair<String, Int>>,
        dnsServers: List<String>,
        settings: VpnSettings,
        appPackageName: String,
        localIpv6: String? = null,
        prefixLength6: Int = 64,
        routes6: List<Pair<String, Int>> = emptyList()
    ): ParcelFileDescriptor? {
        val builder = vpnService.Builder()
            .setSession(sessionName)
            .setMtu(mtu.coerceIn(1280, 1500))
            .addAddress(localAddress, prefixLength.coerceIn(1, 32))

        if (routes.isEmpty()) {
            builder.addRoute("0.0.0.0", 0)
        } else {
            for ((network, mask) in routes) {
                runCatching { builder.addRoute(network, mask.coerceIn(0, 32)) }
            }
        }

        // Only attach IPv6 address/routes if the relay genuinely negotiated IPv6.
        if (!localIpv6.isNullOrBlank()) {
            runCatching { builder.addAddress(localIpv6, prefixLength6.coerceIn(1, 128)) }
            if (routes6.isEmpty()) {
                runCatching { builder.addRoute("::", 0) }
            } else {
                for ((net6, p6) in routes6) {
                    runCatching { builder.addRoute(net6, p6.coerceIn(0, 128)) }
                }
            }
        }

        val effectiveDns = dnsServers.filter { it.isNotBlank() }.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        for (dns in effectiveDns) {
            runCatching { builder.addDnsServer(dns) }
        }

        if (settings.splitTunneling && settings.browserOnlyMode) {
            runCatching {
                builder.addAllowedApplication(appPackageName)
            }.onFailure {
                Log.w(TAG, "Unable to scope tunnel to $appPackageName: ${it.message}")
            }
        }

        if (!settings.killSwitch) {
            runCatching { builder.allowBypass() }
        }

        return builder.establish()
    }

    fun startManagedProcess(
        context: Context,
        scope: CoroutineScope,
        rawOvpnConfig: String,
        dnsAddresses: List<String>,
        preferTcp443: Boolean,
        listener: OpenVpnEventListener
    ): OpenVpnStartOutcome {
        val diagnostics = inspectNativeRuntime(context)
        val (binary, checkedPaths) = findNativeBinary(context)
        if (binary == null || diagnostics.openVpnStatus != NativeEngineStatus.NATIVE_ENGINE_INSTALLED) {
            return OpenVpnStartOutcome.BinaryMissing(
                checkedPaths = checkedPaths,
                status = diagnostics.openVpnStatus
            )
        }

        val runtimeDir = File(context.filesDir, "vpn_runtime").apply { mkdirs() }
        val socketFile = File(runtimeDir, "mgmt_${UUID.randomUUID().toString().take(8)}.sock")
        if (socketFile.exists()) socketFile.delete()

        val configResult = prepareSanitizedRuntimeConfig(
            context = context,
            rawOvpnConfig = rawOvpnConfig,
            dnsAddresses = dnsAddresses,
            preferTcp443 = preferTcp443,
            socketPath = socketFile.absolutePath,
            tmpDirPath = runtimeDir.absolutePath
        )

        val configFile = configResult.getOrElse { err ->
            return OpenVpnStartOutcome.ConfigInvalid(listOf(err.message ?: "Invalid OpenVPN config"))
        }

        var backingSocket: LocalSocket? = null
        return try {
            // CRITICAL: LocalServerSocket(String) binds to LocalSocketAddress.Namespace.ABSTRACT by default,
            // whereas libopenvpn.so (--management <path> unix) connects to a FILESYSTEM AF_UNIX socket.
            // We must bind a LocalSocket in Namespace.FILESYSTEM and wrap its FD in LocalServerSocket.
            val boundLocalSocket = LocalSocket()
            boundLocalSocket.bind(
                LocalSocketAddress(
                    socketFile.absolutePath,
                    LocalSocketAddress.Namespace.FILESYSTEM
                )
            )
            backingSocket = boundLocalSocket
            val serverSocket = LocalServerSocket(boundLocalSocket.fileDescriptor)

            val nativeDir = context.applicationInfo.nativeLibraryDir
            val ldPaths = listOfNotNull(
                nativeDir?.takeIf { it.isNotBlank() },
                runtimeDir.absolutePath,
                System.getenv("LD_LIBRARY_PATH")?.takeIf { it.isNotBlank() }
            ).distinct().joinToString(":")

            val process = try {
                ProcessBuilder(
                    binary.absolutePath,
                    "--config",
                    configFile.absolutePath
                )
                    .directory(runtimeDir)
                    .redirectErrorStream(true)
                    .apply { environment()["LD_LIBRARY_PATH"] = ldPaths }
                    .start()
            } catch (directErr: Exception) {
                val linker64 = File("/system/bin/linker64").takeIf { it.exists() }
                    ?: File("/system/bin/linker").takeIf { it.exists() }
                if (linker64 != null) {
                    ProcessBuilder(
                        linker64.absolutePath,
                        binary.absolutePath,
                        "--config",
                        configFile.absolutePath
                    )
                        .directory(runtimeDir)
                        .redirectErrorStream(true)
                        .apply { environment()["LD_LIBRARY_PATH"] = ldPaths }
                        .start()
                } else {
                    throw directErr
                }
            }

            val session = OpenVpnManagementSession(
                process = process,
                serverSocket = serverSocket,
                socketFile = socketFile,
                scope = scope,
                listener = listener,
                backingSocket = boundLocalSocket
            )
            session.start()
            OpenVpnStartOutcome.Running(session)
        } catch (e: Exception) {
            runCatching { backingSocket?.close() }
            runCatching { if (socketFile.exists()) socketFile.delete() }
            Log.e(TAG, "Failed launching OpenVPN management process", e)
            OpenVpnStartOutcome.LaunchError(
                message = e.message ?: "Process launch failure",
                status = NativeEngineStatus.MANAGEMENT_INTERFACE_FAILED
            )
        }
    }
}

class OpenVpnManagementSession(
    private val process: Process,
    private val serverSocket: LocalServerSocket,
    private val socketFile: File,
    private val scope: CoroutineScope,
    private val listener: OpenVpnEventListener,
    private val backingSocket: LocalSocket? = null
) {
    private var readerJob: Job? = null
    private var logJob: Job? = null
    @Volatile
    private var writer: BufferedWriter? = null
    @Volatile
    private var clientSocket: LocalSocket? = null
    @Volatile
    private var closed = false

    private val pendingAncillaryFds = ConcurrentLinkedQueue<FileDescriptor>()

    internal var negotiatedIp: String = "10.8.0.2"
    internal var negotiatedPrefix: Int = 24
    internal var negotiatedMtu: Int = 1420
    internal val negotiatedRoutes = mutableListOf<Pair<String, Int>>()
    internal val negotiatedDns = mutableListOf<String>()
    internal var negotiatedIp6: String? = null
    internal var negotiatedPrefix6: Int = 64
    internal val negotiatedRoutes6 = mutableListOf<Pair<String, Int>>()

    val hasNegotiatedIpv6: Boolean
        get() = !negotiatedIp6.isNullOrBlank()

    val activeDnsServers: List<String>
        get() = negotiatedDns.toList()

    fun start() {
        logJob = scope.launch(Dispatchers.IO) {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { br ->
                    while (isActive && !closed) {
                        val line = br.readLine() ?: break
                        listener.onLog("ovpn: ${VpnStateManager.redactSensitiveLog(line)}", "INFO")
                    }
                }
            } catch (_: Exception) {
            } finally {
                val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
                if (!closed) {
                    listener.onProcessExited(exitCode)
                }
            }
        }

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val accepted = serverSocket.accept()
                clientSocket = accepted
                writer = BufferedWriter(OutputStreamWriter(accepted.outputStream))
                sendCommand("state on")
                sendCommand("bytecount 1")
                sendCommand("hold off")
                sendCommand("hold release")

                // Read raw bytes and immediately capture ancillary FileDescriptors after every read()
                // so PROTECTFD SCM_RIGHTS descriptors are never cleared by BufferedReader readahead.
                val input = accepted.inputStream
                val buffer = ByteArray(2048)
                val lineBuffer = StringBuilder()

                while (isActive && !closed) {
                    val bytesRead = input.read(buffer)
                    if (bytesRead < 0) break

                    val attachedFds = runCatching { accepted.ancillaryFileDescriptors }.getOrNull()
                    if (!attachedFds.isNullOrEmpty()) {
                        for (fd in attachedFds) {
                            if (fd != null && fd.valid()) {
                                pendingAncillaryFds.add(fd)
                            }
                        }
                    }

                    if (bytesRead > 0) {
                        lineBuffer.append(String(buffer, 0, bytesRead, Charsets.UTF_8))
                        while (true) {
                            val nlIndex = lineBuffer.indexOf('\n')
                            if (nlIndex < 0) break
                            val line = lineBuffer.substring(0, nlIndex).trimEnd('\r')
                            lineBuffer.delete(0, nlIndex + 1)
                            if (line.isNotEmpty()) {
                                handleManagementLine(line, accepted)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed) {
                    listener.onLog("Management socket error: ${e.message}", "WARN")
                }
            }
        }
    }

    private fun handleManagementLine(line: String, socket: LocalSocket) {
        when {
            line.startsWith(">INFO:") -> {
                sendCommand("state on")
                sendCommand("bytecount 1")
            }

            line.startsWith(">HOLD:") -> {
                sendCommand("state on")
                sendCommand("bytecount 1")
                sendCommand("hold off")
                sendCommand("hold release")
            }

            line.startsWith(">BYTECOUNT:") -> {
                val counts = line.removePrefix(">BYTECOUNT:").split(",")
                val inBytes = counts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
                val outBytes = counts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
                listener.onByteCount(inBytes, outBytes)
            }

            line.startsWith(">STATE:") -> {
                val parts = line.removePrefix(">STATE:").split(",")
                val stateName = parts.getOrNull(1)?.trim().orEmpty()
                val localIp = parts.getOrNull(3)?.trim()?.takeIf { it.isNotBlank() }
                if (localIp != null) negotiatedIp = localIp
                listener.onStateChanged(stateName, localIp)
            }

            line.startsWith(">PASSWORD:Need") -> {
                val typeMatch = Regex("'([^']+)'").find(line)?.groupValues?.getOrNull(1) ?: "Auth"
                sendCommand("username '$typeMatch' vpn")
                sendCommand("password '$typeMatch' vpn")
            }

            line.startsWith(">INFOMSG:") -> {
                val msg = line.removePrefix(">INFOMSG:").trim()
                parseTunParameterHint(msg)
            }

            line.startsWith(">NEED-OK:") || line.startsWith(">NEED-STR:") -> {
                val isNeedStr = line.startsWith(">NEED-STR:") || line.contains("NEED_STR", ignoreCase = true)
                val rawToken = Regex("NEED_(?:OK|STR)\\s+'([^']+)'").find(line)?.groupValues?.getOrNull(1)
                    ?: Regex("'([^']+)'").find(line.substringAfter(":"))?.groupValues?.getOrNull(1)
                    ?: line.substringAfter(":").substringBefore(" ").trim()
                val messagePart = when {
                    line.contains("MSG:") -> line.substringAfter("MSG:").trim()
                    line.contains("MSG '") -> Regex("MSG '([^']*)'").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    else -> ""
                }

                when (rawToken.uppercase()) {
                    "PROTECTFD" -> {
                        val fdsToProtect = mutableListOf<FileDescriptor>()
                        while (true) {
                            val queued = pendingAncillaryFds.poll() ?: break
                            if (queued.valid()) fdsToProtect.add(queued)
                        }
                        if (fdsToProtect.isEmpty()) {
                            val directFds = runCatching { socket.ancillaryFileDescriptors }.getOrNull()
                            if (!directFds.isNullOrEmpty()) {
                                directFds.filterNotNull().filter { it.valid() }.forEach { fdsToProtect.add(it) }
                            }
                        }

                        var protectedAll = fdsToProtect.isNotEmpty()
                        for (fd in fdsToProtect) {
                            try {
                                if (!listener.onProtectFd(fd)) protectedAll = false
                            } finally {
                                runCatching { Os.close(fd) }
                            }
                        }
                        sendCommand(if (protectedAll) "needok '$rawToken' ok" else "needok '$rawToken' cancel")
                    }

                    "OPENTUN", "OPEN_TUN" -> {
                        val routesToUse = if (negotiatedRoutes.isEmpty()) listOf("0.0.0.0" to 0) else negotiatedRoutes.toList()
                        val tunPfd = listener.onTunRequested(
                            localAddress = negotiatedIp,
                            prefixLength = negotiatedPrefix,
                            mtu = negotiatedMtu,
                            routes = routesToUse,
                            pushedDns = negotiatedDns.toList(),
                            localIpv6 = negotiatedIp6,
                            prefixLength6 = negotiatedPrefix6,
                            routes6 = negotiatedRoutes6.toList()
                        )
                        if (tunPfd != null) {
                            runCatching {
                                socket.setFileDescriptorsForSend(arrayOf(tunPfd.fileDescriptor))
                                val okPayload = "needok '$rawToken' ok\n".toByteArray(Charsets.US_ASCII)
                                socket.outputStream.write(okPayload)
                                socket.outputStream.flush()
                                socket.setFileDescriptorsForSend(null)
                            }.onFailure { err ->
                                runCatching { socket.setFileDescriptorsForSend(null) }
                                listener.onLog("Failed transferring TUN FD: ${err.message}", "ERROR")
                                sendCommand("needok '$rawToken' cancel")
                            }
                        } else {
                            sendCommand("needok '$rawToken' cancel")
                        }
                    }

                    "PERSIST_TUN_ACTION" -> {
                        if (isNeedStr) {
                            sendCommand("needstr '$rawToken' 'OPEN_BEFORE_CLOSE'")
                        } else {
                            sendCommand("needok '$rawToken' ok")
                        }
                    }

                    "PROXY", "HTTPPROXY" -> {
                        if (isNeedStr) {
                            sendCommand("needstr '$rawToken' 'NONE'")
                        } else {
                            sendCommand("needok '$rawToken' ok")
                        }
                    }

                    else -> {
                        parseTunParameterHint(rawToken.uppercase(), messagePart)
                        if (isNeedStr) {
                            sendCommand("needstr '$rawToken' 'ok'")
                        } else {
                            sendCommand("needok '$rawToken' ok")
                        }
                    }
                }
            }

            line.startsWith(">LOG:") -> {
                listener.onLog(VpnStateManager.redactSensitiveLog(line.removePrefix(">LOG:")), "INFO")
            }
        }
    }

    internal fun parseTunParameterHint(msg: String) {
        if (msg.isBlank()) return
        val tokens = msg.trim().split(Regex("[,\\s]+")).filter { it.isNotBlank() }
        val head = tokens.firstOrNull()?.uppercase().orEmpty()
        parseTunParameterHint(head, tokens.drop(1).joinToString(" "))
    }

    internal fun parseTunParameterHint(commandType: String, payload: String) {
        val rawTokens = payload.trim().split(Regex("[,\\s]+")).filter { it.isNotBlank() }
        val tokens = if (rawTokens.firstOrNull()?.equals(commandType, ignoreCase = true) == true) {
            rawTokens.drop(1)
        } else {
            rawTokens
        }
        when (commandType.uppercase()) {
            "IFCONFIG" -> {
                val ip = tokens.getOrNull(0)?.takeIf { isIpv4(it) }
                if (ip != null) negotiatedIp = ip
                val maskOrPeer = tokens.getOrNull(1)
                if (maskOrPeer != null) {
                    if (isIpv4(maskOrPeer)) {
                        negotiatedPrefix = if (isValidContiguousNetmask(maskOrPeer)) {
                            netmaskToPrefix(maskOrPeer)
                        } else {
                            32
                        }
                    } else {
                        maskOrPeer.toIntOrNull()?.let { negotiatedPrefix = it.coerceIn(1, 32) }
                    }
                }
                tokens.getOrNull(2)?.toIntOrNull()?.let { mtu ->
                    if (mtu in 1280..1500) negotiatedMtu = mtu
                }
            }
            "IFCONFIG6" -> {
                val raw6 = tokens.getOrNull(0).orEmpty()
                val ip6 = raw6.substringBefore("/").trim()
                val p6 = raw6.substringAfter("/", "").toIntOrNull()
                    ?: tokens.getOrNull(1)?.toIntOrNull()
                    ?: 64
                if (ip6.contains(":")) {
                    negotiatedIp6 = ip6
                    negotiatedPrefix6 = p6.coerceIn(1, 128)
                }
            }
            "ROUTE" -> {
                val net = tokens.getOrNull(0)?.takeIf { isIpv4(it) }
                val mask = tokens.getOrNull(1)
                val gateway = tokens.getOrNull(2).orEmpty().trim()
                if (gateway.equals("net_gateway", ignoreCase = true) ||
                    gateway.equals("remote_host", ignoreCase = true)
                ) {
                    return
                }
                if (net != null) {
                    val prefix = when {
                        mask != null && isIpv4(mask) && isValidContiguousNetmask(mask) -> netmaskToPrefix(mask)
                        mask != null -> mask.toIntOrNull()?.coerceIn(0, 32) ?: 32
                        else -> 32
                    }
                    val entry = net to prefix
                    if (!negotiatedRoutes.contains(entry)) negotiatedRoutes.add(entry)
                }
            }
            "ROUTE6" -> {
                val raw6 = tokens.getOrNull(0).orEmpty()
                val gateway6 = tokens.getOrNull(1).orEmpty().trim()
                if (gateway6.equals("net_gateway", ignoreCase = true)) return
                val net6 = raw6.substringBefore("/").trim()
                val p6 = raw6.substringAfter("/", "").toIntOrNull()?.coerceIn(0, 128) ?: 64
                if (net6.contains(":")) {
                    val entry6 = net6 to p6
                    if (!negotiatedRoutes6.contains(entry6)) negotiatedRoutes6.add(entry6)
                }
            }
            "DNSSERVER", "DNSADDR" -> {
                val dns = tokens.getOrNull(0)?.takeIf { isIpv4(it) }
                if (dns != null && !negotiatedDns.contains(dns)) {
                    negotiatedDns.add(dns)
                }
            }
        }
    }

    private fun isIpv4(s: String): Boolean {
        val parts = s.split(".")
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun isValidContiguousNetmask(mask: String): Boolean {
        val parts = mask.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        val value = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        if (value == 0) return true
        val inverted = value.inv()
        return (inverted and (inverted + 1)) == 0
    }

    private fun netmaskToPrefix(mask: String): Int {
        val parts = mask.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return 24
        var bits = 0
        for (octet in parts) {
            bits += Integer.bitCount(octet and 0xFF)
        }
        return bits.coerceIn(0, 32)
    }

    private fun sendCommand(cmd: String) {
        runCatching {
            writer?.apply {
                write(cmd)
                newLine()
                flush()
            }
        }
    }

    fun stop() {
        if (closed) return
        closed = true
        sendCommand("signal SIGTERM")
        readerJob?.cancel()
        logJob?.cancel()
        while (true) {
            val fd = pendingAncillaryFds.poll() ?: break
            runCatching { if (fd.valid()) Os.close(fd) }
        }
        runCatching { writer?.close() }
        runCatching { clientSocket?.close() }
        runCatching { serverSocket.close() }
        runCatching { backingSocket?.close() }
        runCatching { process.destroy() }
        runCatching { if (socketFile.exists()) socketFile.delete() }
    }
}
