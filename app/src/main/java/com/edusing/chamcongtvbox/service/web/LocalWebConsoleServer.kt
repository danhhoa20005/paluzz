package com.edusing.chamcongtvbox.service.web

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * Máy chủ HTTP nội bộ siêu nhẹ (thuần Java `ServerSocket`, không cần thư viện ngoài) chạy trên cổng `8080`:
 * - Phục vụ trang quản trị di động/PC từ `assets/web_console.html` giúp điều khiển TV Box không màn hình.
 * - Giới hạn kích thước gói tin (32 KB) và timeout 8 giây để chống treo socket trên mạng LAN.
 */
internal class LocalWebConsoleServer(
    private val context: Context,
    private val apiHandler: WebConsoleApiHandler,
    private val hostProvider: () -> String = { MdnsHostnameResponder.DEFAULT_HOSTNAME },
    private val onHikvisionWebhook: (remoteIp: String, body: String) -> Boolean = { _, _ -> false },
    private val onPortBound: (Int) -> Unit = {},
    private val onListeningUrlChanged: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mdnsResponder = MdnsHostnameResponder(context, hostProvider = hostProvider)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    @Volatile
    var boundPort: Int = 0
        private set

    private val dashboardHtml: String by lazy {
        runCatching {
            context.assets.open("web_console.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("<html><body><h3>Chấm công TV Box</h3></body></html>")
    }

    fun start() {
        if (acceptJob?.isActive == true) return
        acceptJob = scope.launch {
            val socket = bindFirstAvailablePort() ?: return@launch
            serverSocket = socket
            boundPort = socket.localPort
            onPortBound(boundPort)
            mdnsResponder.start(boundPort)
            refreshPublishedUrl()

            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    if (!isActive || socket.isClosed) break
                    continue
                }
                scope.launch { handleClient(client) }
            }
        }
    }

    fun refreshPublishedUrl() {
        val port = boundPort
        if (port <= 0) return
        val ip = detectLanIpv4()
        val host = hostProvider().trim().ifBlank { MdnsHostnameResponder.DEFAULT_HOSTNAME }
        val url = if (ip.isNotBlank()) "http://$host:$port" else ""
        onListeningUrlChanged(url)
        if (ip.isNotBlank()) mdnsResponder.refreshNetwork()
    }

    fun stop() {
        mdnsResponder.stop()
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
        onListeningUrlChanged("")
        scope.cancel()
    }

    private fun bindFirstAvailablePort(): ServerSocket? {
        for (port in CANDIDATE_PORTS) {
            val bound = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(port), 64)
                }
            }.getOrNull()
            if (bound != null) return bound
        }
        Log.w(TAG, "Không mở được cổng Web quản trị LAN")
        return null
    }

    private suspend fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = CLIENT_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val req = HttpRequestBodyReader.parseRequest(input, client.getOutputStream()) ?: return
            val response = when {
                req.path == "/" || req.path == "/index.html" -> WebHttpResponse(200, HTML_TYPE, dashboardHtml)
                req.path.trimEnd('/') == "/hikvision/event" && req.method == "POST" -> {
                    val remoteIp = client.inetAddress?.hostAddress.orEmpty()
                    onHikvisionWebhook(remoteIp, req.body)
                    WebHttpResponse(200, "application/json; charset=utf-8", """{"status":"ok"}""")
                }
                req.path.startsWith("/api/") -> apiHandler.handle(req.method, req.path, req.query, req.token, req.body)
                else -> WebHttpResponse(404, "text/plain; charset=utf-8", "Not Found")
            }
            writeResponse(client, response)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Đóng kết nối nhẹ nhàng khi trình duyệt ngắt sớm
        } finally {
            runCatching { client.close() }
        }
    }

    private fun writeResponse(client: Socket, res: WebHttpResponse) {
        val bodyBytes = res.binaryBody ?: res.body.toByteArray(Charsets.UTF_8)
        val statusText = when (res.statusCode) {
            200 -> "OK"
            204 -> "No Content"
            304 -> "Not Modified"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ${res.statusCode} $statusText\r\n")
            append("Content-Type: ${res.contentType}\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            res.extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        val out = client.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        private const val TAG = "LocalWebConsole"
        private const val CLIENT_TIMEOUT_MS = 12_000
        private const val HTML_TYPE = "text/html; charset=utf-8"
        private val CANDIDATE_PORTS = listOf(8080, 8081, 8082, 8088)

        internal data class LanEndpoint(
            val iface: NetworkInterface,
            val address: Inet4Address,
            val prefixLength: Int,
        )

        fun listLanEndpoints(): List<LanEndpoint> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .filterNot { n ->
                    val name = n.name.lowercase()
                    name.startsWith("tun") || name.startsWith("wg") || name.startsWith("tailscale") ||
                        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("p2p") ||
                        name.startsWith("clat") || name.startsWith("v4-") || name.startsWith("dummy")
                }
                .sortedBy { n ->
                    val name = n.name.lowercase()
                    when {
                        name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en") -> 0
                        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("rndis") -> 2
                        else -> 1
                    }
                }
                .flatMap { iface ->
                    iface.interfaceAddresses.mapNotNull { ia ->
                        val v4 = ia.address as? Inet4Address ?: return@mapNotNull null
                        if (v4.isLoopbackAddress || v4.isLinkLocalAddress) null
                        else LanEndpoint(iface, v4, ia.networkPrefixLength.toInt().coerceIn(1, 32))
                    }
                }
        }.getOrDefault(emptyList())

        fun detectLanIpv4(): String = listLanEndpoints().firstOrNull()?.address?.hostAddress.orEmpty()

        internal fun isSameIpv4Subnet(ipA: ByteArray, ipB: ByteArray, prefixLength: Int): Boolean {
            if (ipA.size != 4 || ipB.size != 4) return false
            val bits = prefixLength.coerceIn(1, 32)
            val mask = if (bits == 32) -1 else (-1 shl (32 - bits))
            return (ipv4ToInt(ipA) and mask) == (ipv4ToInt(ipB) and mask)
        }

        internal fun selectIpv4ForPeer(candidates: List<Pair<ByteArray, Int>>, peerIpv4: ByteArray?): ByteArray? {
            if (candidates.isEmpty()) return null
            if (peerIpv4 != null && peerIpv4.size == 4) {
                candidates.firstOrNull { (ip, prefix) -> isSameIpv4Subnet(ip, peerIpv4, prefix) }?.let { return it.first }
            }
            return candidates.first().first
        }

        private fun ipv4ToInt(b: ByteArray): Int =
            ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
    }
}
