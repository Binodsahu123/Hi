package com.swift.browser.vpnengine.data.provider

import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.coroutines.coroutineContext

data class ProbeResult(
    val serverId: String,
    val reachable: Boolean,
    val measuredPingMs: Int?,
    val probedAtMs: Long,
    val protocolUsed: String,
    val healthState: ServerHealthState = if (reachable) {
        if (protocolUsed.equals("TCP", ignoreCase = true)) {
            ServerHealthState.PORT_REACHABLE
        } else {
            ServerHealthState.PROTOCOL_RESPONDED
        }
    } else {
        ServerHealthState.OFFLINE
    },
    val errorCategory: ProbeErrorCategory = if (reachable) {
        ProbeErrorCategory.NONE
    } else {
        ProbeErrorCategory.TEMPORARILY_UNREACHABLE
    },
    val attemptsMade: Int = 1
)

/**
 * Layered, bounded parallel prober for VPN candidate servers.
 *
 * - TCP Check: A successful 3-way TCP handshake proves the remote port is open
 *   and transitions the server to [ServerHealthState.PORT_REACHABLE] ("PORT REACHABLE").
 *   It never claims the VPN tunnel itself is connected.
 * - UDP Check: Sends an OpenVPN P_CONTROL_HARD_RESET_CLIENT_V2 control packet (opcode 7)
 *   and strictly requires a valid OpenVPN control response (opcode 8 P_CONTROL_HARD_RESET_SERVER_V2
 *   or opcode 5 P_CONTROL_SOFT_RESET_V1 with valid control packet framing >= 14 bytes).
 *   Arbitrary UDP packets of >= 9 bytes are rejected.
 * - Retry & Dead Classification: Performs bounded retry on transient timeout before
 *   recording a probe failure and categorizes errors into [ProbeErrorCategory].
 */
class VpnGateProber(
    private val maxConcurrency: Int = 12,
    private val timeoutMs: Int = 1200,
    private val maxProbeAttempts: Int = 2,
    private val retryDelayMs: Long = 150L
) {
    private val random = SecureRandom()

    suspend fun probeTopCandidates(
        candidates: List<VpnServer>,
        limit: Int = 24
    ): Map<String, ProbeResult> {
        val slice = candidates
            .filter { it.remoteIp.isNotBlank() && it.remotePort in 1..65535 }
            .take(limit)
        return probeBatch(slice)
    }

    suspend fun probeProgressiveAll(
        servers: List<VpnServer>,
        batchSize: Int = 25,
        onBatchCompleted: suspend (Map<String, ProbeResult>) -> Unit
    ) {
        val valid = servers.filter { it.remoteIp.isNotBlank() && it.remotePort in 1..65535 }
        val step = batchSize.coerceAtLeast(1)
        for (chunk in valid.chunked(step)) {
            coroutineContext.ensureActive()
            val batchResults = probeBatch(chunk)
            onBatchCompleted(batchResults)
        }
    }

    private suspend fun probeBatch(targets: List<VpnServer>): Map<String, ProbeResult> = coroutineScope {
        if (targets.isEmpty()) return@coroutineScope emptyMap()
        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        val deferred = targets.map { server ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    coroutineContext.ensureActive()
                    probeSingle(server)
                }
            }
        }
        deferred.awaitAll().associateBy { it.serverId }
    }

    suspend fun probeSingle(server: VpnServer): ProbeResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (server.remoteIp.isBlank() || server.remotePort !in 1..65535) {
            return@withContext ProbeResult(
                serverId = server.id,
                reachable = false,
                measuredPingMs = null,
                probedAtMs = now,
                protocolUsed = server.transportProto,
                healthState = ServerHealthState.ERROR,
                errorCategory = ProbeErrorCategory.PORT_CLOSED,
                attemptsMade = 1
            )
        }

        val isTcp = server.transportProto.equals("TCP", ignoreCase = true)
        val totalAttempts = maxProbeAttempts.coerceAtLeast(1)
        var lastError = ProbeErrorCategory.TEMPORARILY_UNREACHABLE

        for (attempt in 1..totalAttempts) {
            coroutineContext.ensureActive()
            val outcome = if (isTcp) {
                probeTcpSocketDetailed(server.remoteIp, server.remotePort)
            } else {
                probeOpenVpnUdpHandshakeDetailed(server.remoteIp, server.remotePort)
            }

            if (outcome.rttMs != null) {
                return@withContext ProbeResult(
                    serverId = server.id,
                    reachable = true,
                    measuredPingMs = outcome.rttMs,
                    probedAtMs = System.currentTimeMillis(),
                    protocolUsed = server.transportProto,
                    healthState = if (isTcp) {
                        ServerHealthState.PORT_REACHABLE
                    } else {
                        ServerHealthState.PROTOCOL_RESPONDED
                    },
                    errorCategory = ProbeErrorCategory.NONE,
                    attemptsMade = attempt
                )
            }

            lastError = outcome.errorCategory
            // If port is actively refused (RST / ICMP Port Unreachable), skip retry
            if (lastError == ProbeErrorCategory.PORT_CLOSED) {
                return@withContext ProbeResult(
                    serverId = server.id,
                    reachable = false,
                    measuredPingMs = null,
                    probedAtMs = System.currentTimeMillis(),
                    protocolUsed = server.transportProto,
                    healthState = ServerHealthState.OFFLINE,
                    errorCategory = ProbeErrorCategory.PORT_CLOSED,
                    attemptsMade = attempt
                )
            }

            if (attempt < totalAttempts && retryDelayMs > 0L) {
                delay(retryDelayMs)
            }
        }

        ProbeResult(
            serverId = server.id,
            reachable = false,
            measuredPingMs = null,
            probedAtMs = System.currentTimeMillis(),
            protocolUsed = server.transportProto,
            healthState = ServerHealthState.OFFLINE,
            errorCategory = lastError,
            attemptsMade = totalAttempts
        )
    }

    private data class SocketProbeOutcome(
        val rttMs: Int?,
        val errorCategory: ProbeErrorCategory
    )

    private fun probeTcpSocketDetailed(host: String, port: Int): SocketProbeOutcome {
        val socket = Socket()
        return try {
            val startNs = System.nanoTime()
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            SocketProbeOutcome(rttMs = rtt, errorCategory = ProbeErrorCategory.NONE)
        } catch (e: ConnectException) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.PORT_CLOSED)
        } catch (e: SocketTimeoutException) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.TEMPORARILY_UNREACHABLE)
        } catch (_: Exception) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.TEMPORARILY_UNREACHABLE)
        } finally {
            runCatching { socket.close() }
        }
    }

    /**
     * Validates a real OpenVPN UDP control channel response.
     *
     * Sends P_CONTROL_HARD_RESET_CLIENT_V2 (opcode = 7, key_id = 0):
     * - Byte 0: (7 << 3) | 0 = 0x38
     * - Bytes 1..8: 8-byte client session ID
     * - Byte 9: packet-id-array length = 0
     * - Bytes 10..13: packet-id = 0
     *
     * Accepts ONLY a genuine OpenVPN control response:
     * - Minimum 14 bytes (1 byte opcode/key_id + 8 bytes server session_id + 1 byte ack len + 4 bytes packet_id)
     * - Opcode in upper 5 bits must be 8 (P_CONTROL_HARD_RESET_SERVER_V2) or 5 (P_CONTROL_SOFT_RESET_V1)
     * - Key ID in lower 3 bits must be 0
     * - If ACK array length > 0 and full ACK block is present, the echoed remote session ID must match our client session ID.
     */
    private fun probeOpenVpnUdpHandshakeDetailed(host: String, port: Int): SocketProbeOutcome {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs

            val payload = ByteArray(14)
            payload[0] = (7 shl 3).toByte() // opcode 7 (P_CONTROL_HARD_RESET_CLIENT_V2), key_id 0
            val clientSessionId = ByteArray(8)
            random.nextBytes(clientSessionId)
            System.arraycopy(clientSessionId, 0, payload, 1, 8)

            val address = InetAddress.getByName(host)
            val outPacket = DatagramPacket(payload, payload.size, address, port)
            val buffer = ByteArray(512)
            val inPacket = DatagramPacket(buffer, buffer.size)

            val startNs = System.nanoTime()
            socket.send(outPacket)
            socket.receive(inPacket)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)

            if (isValidOpenVpnControlResponse(buffer, inPacket.length, clientSessionId)) {
                SocketProbeOutcome(rttMs = elapsedMs, errorCategory = ProbeErrorCategory.NONE)
            } else {
                SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.PROTOCOL_NOT_RESPONDING)
            }
        } catch (_: PortUnreachableException) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.PORT_CLOSED)
        } catch (_: SocketTimeoutException) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.PROTOCOL_NOT_RESPONDING)
        } catch (_: Exception) {
            SocketProbeOutcome(rttMs = null, errorCategory = ProbeErrorCategory.TEMPORARILY_UNREACHABLE)
        } finally {
            runCatching { socket?.close() }
        }
    }

    internal fun isValidOpenVpnControlResponse(
        buffer: ByteArray,
        length: Int,
        expectedClientSessionId: ByteArray
    ): Boolean {
        if (length < 14) return false
        val firstByte = buffer[0].toInt() and 0xFF
        val opcode = firstByte ushr 3
        val keyId = firstByte and 0x07
        // Strictly require P_CONTROL_HARD_RESET_SERVER_V2 (8) or P_CONTROL_SOFT_RESET_V1 (5) on initial key_id 0
        if ((opcode != 8 && opcode != 5) || keyId != 0) return false

        // Byte 9 in an un-authenticated OpenVPN P_CONTROL_HARD_RESET_SERVER_V2 is the ACK array length
        val ackLen = buffer[9].toInt() and 0xFF
        if (ackLen > 8) return false

        // When ackLen >= 1 and non-tls-auth packet includes echoed client session ID after ACK array:
        // offset = 1 (opcode) + 8 (server session) + 1 (ackLen) + (ackLen * 4)
        val remoteSessionOffset = 10 + (ackLen * 4)
        if (ackLen >= 1 && length >= remoteSessionOffset + 8 + 4) {
            for (i in 0 until 8) {
                if (buffer[remoteSessionOffset + i] != expectedClientSessionId[i]) {
                    return false
                }
            }
        }
        return true
    }
}
