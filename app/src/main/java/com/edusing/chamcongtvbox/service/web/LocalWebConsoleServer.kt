package com.edusing.chamcongtvbox.service.web

import android.content.Context
import android.util.Log
import com.edusing.chamcongtvbox.service.central.PaluzzCentralClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Máy chủ HTTP nội bộ siêu nhẹ (thuần Java `ServerSocket`, không cần thư viện ngoài) chạy trên cổng `8080`:
 * - Phục vụ trang quản trị di động/PC từ `assets/web_console.html` giúp điều khiển TV Box không màn hình.
 * - Giới hạn kích thước gói tin (32 KB) và timeout 8 giây để chống treo socket trên mạng LAN.
 */
internal class LocalWebConsoleServer(
    private val context: Context,
    private val apiHandler: WebConsoleApiHandler,
    private val hostsProvider: () -> List<String> = { listOf(MdnsHostnameResponder.DEFAULT_HOSTNAME) },
    private val onHikvisionWebhook: (remoteIp: String, body: String) -> Boolean = { _, _ -> false },
    private val onPortBound: (Int) -> Unit = {},
    private val onListeningUrlChanged: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mdnsResponder = MdnsHostnameResponder(context, hostsProvider = hostsProvider)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var pingJob: Job? = null
    private val wsClients: MutableSet<PaluzzWsSession> =
        Collections.newSetFromMap(ConcurrentHashMap<PaluzzWsSession, Boolean>())
    private val wsPushScheduled = AtomicBoolean(false)
    @Volatile
    private var lastWsStatusSig: String = ""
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
            startWsPingLoop()

            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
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
        val host = hostsProvider().firstOrNull { it.isNotBlank() }?.trim() ?: MdnsHostnameResponder.DEFAULT_HOSTNAME
        val url = if (ip.isNotBlank()) "http://$host:$port" else ""
        onListeningUrlChanged(url)
        if (ip.isNotBlank()) mdnsResponder.refreshNetwork()
    }

    fun stop() {
        mdnsResponder.stop()
        pingJob?.cancel()
        pingJob = null
        for (ws in wsClients) {
            ws.closeQuietly()
        }
        wsClients.clear()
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
        var upgradedToWs = false
        try {
            client.tcpNoDelay = true
            client.soTimeout = CLIENT_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val req = HttpRequestBodyReader.parseRequest(input, client.getOutputStream()) ?: return
            val remoteIp = client.inetAddress?.hostAddress.orEmpty()
            if (req.method == "GET" && (req.path == "/ws" || req.path == "/api/ws") && !req.wsKey.isNullOrBlank()) {
                if (isCrossOriginBlocked(req.origin, req.host)) {
                    writeResponse(client, WebHttpResponse(403, "application/json; charset=utf-8", """{"ok":false,"error":"Cross-origin WebSocket blocked"}"""))
                    return
                }
                if (!apiHandler.isWebSocketAuthorized(req.token, req.query)) {
                    writeResponse(client, WebHttpResponse(401, "application/json; charset=utf-8", """{"ok":false,"error":"Unauthorized"}"""))
                    return
                }
                upgradedToWs = true
                handleWebSocketSession(client, input, req.wsKey)
                return
            }
            val response = when {
                req.path == "/" || req.path == "/index.html" -> WebHttpResponse(200, HTML_TYPE, dashboardHtml)
                (req.path == "/favicon.svg" || req.path == "/favicon.ico") && (req.method == "GET" || req.method == "HEAD") ->
                    WebHttpResponse(200, "image/svg+xml; charset=utf-8", FAVICON_SVG)
                req.path.trimEnd('/') == "/hikvision/event" && req.method == "POST" -> {
                    onHikvisionWebhook(remoteIp, req.body)
                    scheduleLiveWsBroadcast()
                    WebHttpResponse(200, "application/json; charset=utf-8", """{"status":"ok"}""")
                }
                req.path.startsWith("/api/") -> {
                    if (req.method != "GET" && req.method != "HEAD" && isCrossOriginBlocked(req.origin, req.host)) {
                        WebHttpResponse(403, "application/json; charset=utf-8", """{"ok":false,"error":"Từ chối yêu cầu chéo trang không hợp lệ (CSRF Protection)"}""")
                    } else {
                        val res = apiHandler.handle(req.method, req.path, req.query, req.token, req.body, remoteIp)
                        if (req.method == "POST") scheduleLiveWsBroadcast()
                        res
                    }
                }
                else -> WebHttpResponse(404, "text/plain; charset=utf-8", "Not Found")
            }
            writeResponse(client, response)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Đóng kết nối nhẹ nhàng khi trình duyệt ngắt sớm
        } finally {
            if (!upgradedToWs) {
                runCatching { client.close() }
            }
        }
    }

    fun scheduleLiveWsBroadcast() {
        if (wsClients.isEmpty()) return
        if (!wsPushScheduled.compareAndSet(false, true)) return
        scope.launch {
            try {
                delay(140L)
                wsPushScheduled.set(false)
                broadcastLiveStatusNow()
            } catch (_: Throwable) {
                wsPushScheduled.set(false)
            }
        }
    }

    private fun broadcastLiveStatusNow() {
        if (wsClients.isEmpty()) return
        runCatching {
            val statusJson = apiHandler.buildLiveStatusJson()
            val sig = statusJson.toString()
            if (sig == lastWsStatusSig) return
            lastWsStatusSig = sig
            val msg = JSONObject().put("type", "status").put("data", statusJson)
            for (ws in wsClients) {
                if (!ws.sendJson(msg)) {
                    wsClients.remove(ws)
                    ws.closeQuietly()
                }
            }
        }
    }

    private fun startWsPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(18_000L)
                for (ws in wsClients) {
                    if (!ws.sendPing()) {
                        wsClients.remove(ws)
                        ws.closeQuietly()
                    }
                }
            }
        }
    }

    private suspend fun handleWebSocketSession(client: Socket, input: BufferedInputStream, secWsKey: String) {
        val output = BufferedOutputStream(client.getOutputStream(), 8192)
        val acceptHash = PaluzzCentralClient.encodeBase64(
            MessageDigest.getInstance("SHA-1").digest((secWsKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII))
        )
        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: $acceptHash\r\n\r\n")
        }
        output.write(handshake.toByteArray(Charsets.US_ASCII))
        output.flush()
        client.soTimeout = WS_IDLE_TIMEOUT_MS

        val session = PaluzzWsSession(client, output)
        wsClients.add(session)
        try {
            session.sendJson(JSONObject().put("type", "status").put("data", apiHandler.buildLiveStatusJson()))
            session.readLoop(input) { msg ->
                when (msg.optString("type", "")) {
                    "ping" -> {
                        session.sendJson(JSONObject().put("type", "pong").put("ts", System.currentTimeMillis()))
                    }
                    "refresh" -> {
                        session.sendJson(JSONObject().put("type", "status").put("data", apiHandler.buildLiveStatusJson()))
                    }
                    "api_req" -> {
                        val reqId = msg.optString("reqId", "")
                        val method = msg.optString("method", "POST").uppercase()
                        val apiPath = msg.optString("path", "")
                        val query = msg.optString("query", "")
                        val bodyStr = when (val b = msg.opt("body")) {
                            null, JSONObject.NULL -> ""
                            is JSONObject -> b.toString()
                            else -> b.toString()
                        }
                        scope.launch {
                            val res = apiHandler.handleAuthedWsRpc(method, apiPath, query, bodyStr)
                            val parsedJson = runCatching { JSONObject(res.body) }.getOrElse {
                                JSONObject().put("ok", res.statusCode in 200..299).put("raw", res.body)
                            }
                            session.sendJson(
                                JSONObject()
                                    .put("type", "api_res")
                                    .put("reqId", reqId)
                                    .put("statusCode", res.statusCode)
                                    .put("data", parsedJson)
                            )
                            if (method == "POST") scheduleLiveWsBroadcast()
                        }
                    }
                }
            }
        } finally {
            wsClients.remove(session)
            session.closeQuietly()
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
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 ${res.statusCode} $statusText\r\n")
            append("Content-Type: ${res.contentType}\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Content-Security-Policy: frame-ancestors 'none'; object-src 'none'; base-uri 'self'\r\n")
            append("Cross-Origin-Resource-Policy: same-origin\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            res.extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        val out = client.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }

    private fun isCrossOriginBlocked(origin: String?, host: String?): Boolean {
        val rawOrigin = origin?.trim().orEmpty()
        if (rawOrigin.isEmpty() || rawOrigin.equals("null", ignoreCase = true)) return false
        val originHost = runCatching { java.net.URI(rawOrigin).let { u -> if (u.port > 0) "${u.host}:${u.port}" else u.host } }
            .getOrNull()?.lowercase() ?: return true
        val reqHost = host?.trim()?.lowercase().orEmpty()
        if (reqHost.isNotEmpty() && (originHost == reqHost || originHost.substringBefore(':') == reqHost.substringBefore(':'))) {
            return false
        }
        return originHost != "cmis.io.vn" && !originHost.endsWith(".cmis.io.vn")
    }

    companion object {
        private const val TAG = "LocalWebConsole"
        private const val CLIENT_TIMEOUT_MS = 12_000
        private const val WS_IDLE_TIMEOUT_MS = 45_000
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HTML_TYPE = "text/html; charset=utf-8"
        private const val FAVICON_SVG =
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64" fill="none"><rect width="64" height="64" rx="15" fill="#059669"/><path d="M16 23V18C16 16.9 16.9 16 18 16H23" stroke="#FFFFFF" stroke-width="3" stroke-linecap="round"/><path d="M41 16H46C47.1 16 48 16.9 48 18V23" stroke="#FFFFFF" stroke-width="3" stroke-linecap="round"/><path d="M16 41V46C16 47.1 16.9 48 18 48H23" stroke="#FFFFFF" stroke-width="3" stroke-linecap="round"/><path d="M41 48H46C47.1 48 48 47.1 48 46V41" stroke="#FFFFFF" stroke-width="3" stroke-linecap="round"/><circle cx="32" cy="27" r="6" fill="#FFFFFF"/><path d="M21.5 43C22.8 37.8 26.8 35 32 35C37.2 35 41.2 37.8 42.5 43" stroke="#FFFFFF" stroke-width="3.2" stroke-linecap="round"/></svg>"""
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

    private class PaluzzWsSession(
        private val socket: Socket,
        private val output: BufferedOutputStream,
    ) {
        private val closed = AtomicBoolean(false)
        private val writeLock = Any()

        fun sendJson(json: JSONObject): Boolean =
            sendFrame(0x01, json.toString().toByteArray(Charsets.UTF_8))

        fun sendPing(): Boolean =
            sendFrame(0x09, ByteArray(0))

        private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
            if (closed.get()) return false
            return try {
                synchronized(writeLock) {
                    output.write(0x80 or (opcode and 0x0F))
                    val len = payload.size
                    when {
                        len <= 125 -> output.write(len)
                        len <= 65535 -> {
                            output.write(126)
                            output.write((len ushr 8) and 0xFF)
                            output.write(len and 0xFF)
                        }
                        else -> {
                            output.write(127)
                            val l = len.toLong()
                            for (shift in 56 downTo 0 step 8) {
                                output.write(((l ushr shift) and 0xFFL).toInt())
                            }
                        }
                    }
                    if (len > 0) output.write(payload)
                    output.flush()
                }
                true
            } catch (_: Throwable) {
                closeQuietly()
                false
            }
        }

        fun readLoop(input: BufferedInputStream, onJsonMessage: (JSONObject) -> Unit) {
            try {
                while (!closed.get() && !socket.isClosed) {
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) break
                    val opcode = b0 and 0x0F
                    val isMasked = (b1 and 0x80) != 0
                    var payloadLen = (b1 and 0x7F).toLong()
                    if (payloadLen == 126L) {
                        val ext = readExact(input, 2)
                        payloadLen = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                    } else if (payloadLen == 127L) {
                        val ext = readExact(input, 8)
                        var v = 0L
                        for (i in 0 until 8) v = (v shl 8) or (ext[i].toLong() and 0xFFL)
                        payloadLen = v
                    }
                    if (payloadLen < 0L || payloadLen > 1024 * 1024L) break
                    val maskKey = if (isMasked) readExact(input, 4) else null
                    val payload = readExact(input, payloadLen.toInt())
                    if (isMasked && maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                        }
                    }
                    when (opcode) {
                        0x08 -> break
                        0x09 -> sendFrame(0x0A, payload)
                        0x01 -> runCatching { onJsonMessage(JSONObject(String(payload, Charsets.UTF_8))) }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                closeQuietly()
            }
        }

        private fun readExact(stream: InputStream, count: Int): ByteArray {
            if (count == 0) return ByteArray(0)
            val buf = ByteArray(count)
            var off = 0
            while (off < count) {
                val r = stream.read(buf, off, count - off)
                if (r == -1) throw EOFException()
                off += r
            }
            return buf
        }

        fun closeQuietly() {
            if (closed.getAndSet(true)) return
            runCatching { socket.close() }
        }
    }
}
