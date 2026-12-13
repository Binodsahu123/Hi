package com.swift.browser.networkcore

import android.util.Log
import okhttp3.Headers
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local loopback HTTP / CONNECT proxy (`127.0.0.1`) for WebView-as-Renderer
 * hybrid network isolation, header mutation, and upstream proxy forwarding across Android 7–15+.
 */
object LoopbackProxyServer {
    private const val TAG = "LoopbackProxyServer"

    sealed class PolicyDecision {
        object Allow : PolicyDecision()
        object Block : PolicyDecision()
        data class Redirect(val targetUrl: String) : PolicyDecision()
        data class MutateHeaders(
            val setRequestHeaders: Map<String, String> = emptyMap(),
            val removeRequestHeaders: Set<String> = emptySet(),
            val setResponseHeaders: Map<String, String> = emptyMap(),
            val removeResponseHeaders: Set<String> = emptySet()
        ) : PolicyDecision()
    }

    fun interface ProxyPolicyEvaluator {
        fun evaluate(method: String, url: String, headers: Map<String, String>): PolicyDecision
    }

    @Volatile
    var policyEvaluator: ProxyPolicyEvaluator? = null

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    var port: Int = 0
        private set

    private val acceptorPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "swift-loopback-proxy-acceptor").apply { isDaemon = true }
    }
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "swift-loopback-proxy-worker").apply { isDaemon = true }
    }

    @Synchronized
    fun ensureStarted(): Int {
        if (running.get() && port > 0 && serverSocket?.isClosed == false) {
            return port
        }
        return try {
            val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            acceptorPool.execute { acceptLoop(socket) }
            Log.i(TAG, "LoopbackProxyServer listening on 127.0.0.1:$port")
            port
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start LoopbackProxyServer", t)
            running.set(false)
            port = 0
            0
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Throwable) {
                break
            }
            workerPool.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            runCatching {
                sock.soTimeout = 15_000
                val input = sock.getInputStream()
                val output = sock.getOutputStream()
                val reader = BufferedReader(InputStreamReader(input, Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return@runCatching
                val parts = requestLine.trim().split(" ")
                if (parts.size < 2) return@runCatching
                val method = parts[0].uppercase()
                val rawTarget = parts[1]

                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val name = line.substring(0, colon).trim()
                        val value = line.substring(colon + 1).trim()
                        headers[name] = value
                    }
                }

                if (method == "CONNECT") {
                    handleConnectTunnel(rawTarget, headers, input, output)
                } else {
                    handleHttpForward(method, rawTarget, headers, output)
                }
            }
        }
    }

    private fun handleConnectTunnel(
        authority: String,
        headers: Map<String, String>,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val hostPort = authority.split(":")
        val host = hostPort[0].trim()
        val targetPort = hostPort.getOrNull(1)?.toIntOrNull() ?: 443
        val syntheticUrl = "https://$host${if (targetPort != 443) ":$targetPort" else ""}/"

        when (policyEvaluator?.evaluate("CONNECT", syntheticUrl, headers)) {
            is PolicyDecision.Block -> {
                clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                return
            }
            else -> Unit
        }

        Socket().use { upstream ->
            upstream.connect(InetSocketAddress(host, targetPort), 10_000)
            upstream.soTimeout = 30_000
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            val upstreamIn = upstream.getInputStream()
            val upstreamOut = upstream.getOutputStream()
            val future = workerPool.submit {
                runCatching { clientIn.copyTo(upstreamOut, 16 * 1024); upstreamOut.flush() }
            }
            runCatching { upstreamIn.copyTo(clientOut, 16 * 1024); clientOut.flush() }
            runCatching { future.cancel(true) }
        }
    }

    private fun handleHttpForward(
        method: String,
        rawTarget: String,
        headers: Map<String, String>,
        clientOut: OutputStream
    ) {
        val fullUrl = if (rawTarget.startsWith("http://", true) || rawTarget.startsWith("https://", true)) {
            rawTarget
        } else {
            val host = headers["Host"] ?: headers["host"] ?: return
            "http://$host${if (rawTarget.startsWith("/")) rawTarget else "/$rawTarget"}"
        }

        val decision = policyEvaluator?.evaluate(method, fullUrl, headers) ?: PolicyDecision.Allow
        when (decision) {
            is PolicyDecision.Block -> {
                clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                return
            }
            is PolicyDecision.Redirect -> {
                val loc = decision.targetUrl.replace("\r", "").replace("\n", "")
                clientOut.write("HTTP/1.1 307 Temporary Redirect\r\nLocation: $loc\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
                return
            }
            else -> Unit
        }

        val mutated = decision as? PolicyDecision.MutateHeaders
        val reqHeadersBuilder = Headers.Builder()
        for ((k, v) in headers) {
            if (k.equals("Proxy-Connection", true) || k.equals("Connection", true) || k.equals("Keep-Alive", true)) continue
            if (mutated?.removeRequestHeaders?.any { it.equals(k, true) } == true) continue
            reqHeadersBuilder.add(k, v)
        }
        mutated?.setRequestHeaders?.forEach { (k, v) ->
            reqHeadersBuilder.removeAll(k)
            reqHeadersBuilder.add(k, v)
        }

        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .headers(reqHeadersBuilder.build())
            .method(method, null)

        NetworkCore.okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
            val sb = StringBuilder(statusLine)
            for (name in resp.headers.names()) {
                if (name.equals("Transfer-Encoding", true) || name.equals("Connection", true)) continue
                if (mutated?.removeResponseHeaders?.any { it.equals(name, true) } == true) continue
                for (v in resp.headers.values(name)) {
                    sb.append(name).append(": ").append(v).append("\r\n")
                }
            }
            mutated?.setResponseHeaders?.forEach { (k, v) ->
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            val bodyBytes = resp.body?.bytes() ?: ByteArray(0)
            sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            clientOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (bodyBytes.isNotEmpty()) {
                clientOut.write(bodyBytes)
            }
            clientOut.flush()
        }
    }
}
