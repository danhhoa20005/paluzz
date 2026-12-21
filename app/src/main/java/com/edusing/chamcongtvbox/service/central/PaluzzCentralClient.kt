package com.edusing.chamcongtvbox.service.central

import android.os.Build
import com.edusing.chamcongtvbox.BuildConfig
import com.edusing.chamcongtvbox.data.local.CentralClientConfig
import com.edusing.chamcongtvbox.data.local.CentralConfigStore
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.usecase.DeleteDeviceUsersUseCase
import com.edusing.chamcongtvbox.domain.usecase.LoginUseCase
import com.edusing.chamcongtvbox.domain.usecase.ReadDeviceUsersUseCase
import com.edusing.chamcongtvbox.service.AppUpdateCoordinator
import com.edusing.chamcongtvbox.service.AttendanceEngine
import com.edusing.chamcongtvbox.service.remote.RemoteKeyAction
import com.edusing.chamcongtvbox.service.remote.ScreenCoordMath
import com.edusing.chamcongtvbox.service.web.LocalWebConsoleServer
import com.edusing.chamcongtvbox.service.web.RemoteScreenGateway
import com.edusing.chamcongtvbox.service.web.WebHttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Trạng thái kết nối thời gian thực của TV Box `paluzz` với Server Trung Tâm. */
data class CentralConnectionSnapshot(
    val connected: Boolean = false,
    val approved: Boolean = true,
    val transportMode: String = "IDLE",
    val configuredUrl: String = "",
    val discoveredLanUrl: String = "",
    val activeServerUrl: String = "",
    val deviceId: String = "",
    val pairingCode: String = "",
    val boxName: String = "",
    val groupName: String = "",
    val appliedRevision: Int = 0,
    val lastSyncTimeText: String = "",
    val message: String = "Đang tự dò Server Trung Tâm trong mạng LAN...",
)

/**
 * Bộ kết nối 2 chiều chống sập cho ứng dụng Android TV Box Chấm Công (`paluzz` — `com.edusing.chamcongtvbox`):
 * - Phân loại trên Server Trung Tâm: `PALUZZ_BOX` (tách biệt rõ với `TV_BOX` của `cardreader`).
 * - Tự động dò máy tính chạy Server Trung Tâm trong cùng mạng LAN qua UDP `53541` (`0` cấu hình).
 * - Kết nối xuyên Internet qua WebSocket RFC 6455 (`ws://` / `wss://`) kèm dự phòng HTTP `/api/device/sync`.
 * - Nếu Server Trung Tâm bị sập/mất điện: [AttendanceEngine] vẫn quét máy chấm công FK & Hikvision và gửi dữ liệu
 *   độc lập 24/7 không gián đoạn; ngay khi Server bật lại, Box tự động nối lại sau vài giây.
 * - Hỗ trợ cả điều khiển nhanh trên Server Trung Tâm lẫn đường hầm Reverse-Proxy (`/remote-console/:deviceId/`)
 *   mở trọn vẹn giao diện 5 phân khu `web_console.html` từ xa qua Internet.
 */
internal class PaluzzCentralClient(
    private val centralConfigProvider: () -> CentralClientConfig,
    private val centralConfigUpdater: ((CentralClientConfig) -> CentralClientConfig) -> CentralClientConfig,
    private val configRepository: ConfigRepository,
    private val attendanceEngine: AttendanceEngine,
    private val loginUseCase: LoginUseCase,
    private val readDeviceUsersUseCase: ReadDeviceUsersUseCase,
    private val deleteDeviceUsersUseCase: DeleteDeviceUsersUseCase,
    private val appUpdateCoordinator: AppUpdateCoordinator,
    private val screenGatewayProvider: () -> RemoteScreenGateway? = { null },
    private val webConsoleProxyHandler: (suspend (method: String, path: String, query: String, rawBody: String) -> WebHttpResponse)? = null,
    private val dashboardHtmlProvider: () -> String = { "<html><body><h3>TV Box Cham Cong</h3></body></html>" },
    private val activeWebPortProvider: () -> Int = { 8080 },
    private val lanIpProvider: () -> String = { LocalWebConsoleServer.detectLanIpv4() },
    private val appVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val deviceModelProvider: () -> String = { "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android TV Box" } },
    private val enableUdpLanBeaconDiscovery: Boolean = true,
    private val allowLoopbackForTest: Boolean = false,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val running = AtomicBoolean(false)
    private val applyingServerConfig = AtomicBoolean(false)
    private val pendingHttpAcks = ConcurrentLinkedQueue<JSONObject>()
    private val secureRandom = SecureRandom()
    private val wakeLockObj = Object()
    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startedAtMs = clockMs()

    @Volatile
    private var discoveredLanServerUrl: String = ""

    @Volatile
    private var activeWs: CentralWsConnection? = null

    @Volatile
    private var watchScreenUntilMs: Long = 0L

    @Volatile
    private var lastScreenshotSentAtMs: Long = 0L

    @Volatile
    private var cachedDeviceUsersReport: JSONObject? = null

    @Volatile
    private var lastRemotePushSummary: String = ""

    @Volatile
    private var wsWorkerThread: Thread? = null

    @Volatile
    private var udpBeaconSocket: MulticastSocket? = null

    @Volatile
    private var udpReceiverThread: Thread? = null

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    private val _state: MutableStateFlow<CentralConnectionSnapshot> = MutableStateFlow(buildInitialSnapshot())
    val state: StateFlow<CentralConnectionSnapshot> = _state.asStateFlow()

    private fun buildInitialSnapshot(): CentralConnectionSnapshot {
        val c = centralConfigProvider()
        return CentralConnectionSnapshot(
            configuredUrl = c.serverUrl,
            deviceId = c.deviceId,
            pairingCode = c.pairingCode,
            boxName = c.boxName,
            groupName = c.groupName,
            appliedRevision = c.appliedRevision,
            message = if (c.serverUrl.isNotBlank()) {
                "Đang kết nối Server Trung Tâm (${c.serverUrl})..."
            } else {
                "Mã Box: ${c.pairingCode} • Đang tự dò Server Trung Tâm trong mạng LAN..."
            },
        )
    }

    @Synchronized
    fun start() {
        if (running.getAndSet(true)) return
        val c = centralConfigProvider()
        _state.update {
            it.copy(
                configuredUrl = c.serverUrl,
                deviceId = c.deviceId,
                pairingCode = c.pairingCode,
                boxName = c.boxName,
                groupName = c.groupName,
                appliedRevision = c.appliedRevision,
                message = if (c.serverUrl.isNotBlank()) {
                    "Đang kết nối tới Server Trung Tâm (${c.serverUrl})..."
                } else {
                    "Mã Box: ${c.pairingCode} • Đang tự dò máy tính Server trong mạng LAN..."
                },
            )
        }

        val exec = Executors.newScheduledThreadPool(2) { r ->
            Thread(r, "Paluzz-CentralClient-Timer").apply { isDaemon = true }
        }
        scheduler = exec

        if (enableUdpLanBeaconDiscovery) {
            startUdpBeaconListener(exec)
        }

        val worker = Thread({ runPersistentConnectionLoop() }, "Paluzz-CentralClient-WS").apply {
            isDaemon = true
            start()
        }
        wsWorkerThread = worker

        exec.scheduleWithFixedDelay({ periodicSyncTick() }, 4_000L, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
        exec.scheduleWithFixedDelay({ streamScreenshotTickIfWatched() }, 1_800L, SCREENSHOT_STREAM_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        synchronized(wakeLockObj) { wakeLockObj.notifyAll() }
        runCatching { activeWs?.closeQuietly() }
        activeWs = null
        runCatching { udpBeaconSocket?.close() }
        udpBeaconSocket = null
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
        runCatching { wsWorkerThread?.interrupt() }
        wsWorkerThread = null
        runCatching { udpReceiverThread?.interrupt() }
        udpReceiverThread = null
    }

    fun isRunning(): Boolean = running.get()

    /** Gọi khi người dùng đổi cấu hình Server Trung Tâm hoặc mạng Internet/LAN vừa khôi phục. */
    fun notifyConfigOrNetworkChanged() {
        val c = centralConfigProvider()
        _state.update {
            it.copy(
                configuredUrl = c.serverUrl,
                deviceId = c.deviceId,
                pairingCode = c.pairingCode,
                boxName = c.boxName,
                groupName = c.groupName,
                appliedRevision = c.appliedRevision,
            )
        }
        if (!running.get()) return
        val ws = activeWs
        val targets = resolveCandidateServerUrls(c)
        if (ws != null && !ws.isClosed() && ws.baseServerUrl in targets) {
            runCatching { scheduler?.schedule({ pushImmediateStatusIfConnected() }, 250L, TimeUnit.MILLISECONDS) }
        } else {
            ws?.closeQuietly()
            wakeWorkerNow()
        }
    }

    fun updateCentralSettings(
        serverUrl: String,
        boxName: String? = null,
        groupName: String? = null,
        enrollmentKey: String? = null,
    ): CentralClientConfig {
        val updated = centralConfigUpdater { cur ->
            cur.copy(
                serverUrl = serverUrl,
                boxName = boxName ?: cur.boxName,
                groupName = groupName ?: cur.groupName,
                enrollmentKey = enrollmentKey ?: cur.enrollmentKey,
            )
        }
        notifyConfigOrNetworkChanged()
        return updated
    }

    private fun wakeWorkerNow() {
        synchronized(wakeLockObj) { wakeLockObj.notifyAll() }
    }

    private fun waitInterruptibly(ms: Long) {
        if (!running.get() || ms <= 0L) return
        synchronized(wakeLockObj) {
            try {
                wakeLockObj.wait(ms)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun resolveCandidateServerUrls(c: CentralClientConfig = centralConfigProvider()): List<String> {
        val set = LinkedHashSet<String>()
        CentralConfigStore.splitCandidateUrls(c.serverUrl).forEach { set.add(it) }
        val lan = CentralConfigStore.normalizeSingleServerUrl(discoveredLanServerUrl)
        if (lan.isNotEmpty()) set.add(lan)
        return set.toList()
    }

    // =========================================================================
    // 1. Tự động dò máy tính chạy Server Trung Tâm trong cùng mạng LAN (UDP 53541)
    // =========================================================================

    private fun startUdpBeaconListener(exec: ScheduledExecutorService) {
        val socket = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(CENTRAL_BEACON_UDP_PORT))
            }
        }.getOrElse {
            runCatching {
                MulticastSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(0))
                }
            }.getOrNull()
        } ?: return

        udpBeaconSocket = socket
        runCatching {
            val group = InetAddress.getByName(DISCOVERY_MULTICAST_GROUP)
            val groupSock = InetSocketAddress(group, CENTRAL_BEACON_UDP_PORT)
            val endpoints = LocalWebConsoleServer.listLanEndpoints()
            if (endpoints.isNotEmpty()) {
                endpoints.map { it.iface }.distinct().forEach { nif ->
                    runCatching { socket.joinGroup(groupSock, nif) }
                }
            } else {
                @Suppress("DEPRECATION")
                socket.joinGroup(group)
            }
        }

        val receiver = Thread({
            val buf = ByteArray(4096)
            while (running.get() && !socket.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(pkt)
                    handleIncomingBeaconPacket(pkt)
                } catch (_: Throwable) {
                    if (!running.get() || socket.isClosed) break
                }
            }
        }, "Paluzz-CentralBeacon-Listener").apply {
            isDaemon = true
            start()
        }
        udpReceiverThread = receiver

        exec.execute { sendUdpDiscoverCentralServer() }
        exec.scheduleWithFixedDelay(
            { if (activeWs?.isClosed() != false) sendUdpDiscoverCentralServer() },
            UDP_DISCOVER_INTERVAL_MS,
            UDP_DISCOVER_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun sendUdpDiscoverCentralServer() {
        val sock = udpBeaconSocket ?: return
        if (sock.isClosed) return
        val payload = """{"type":"DISCOVER_CENTRAL_SERVER","category":"PALUZZ_BOX"}""".toByteArray(Charsets.UTF_8)
        runCatching {
            val group = InetAddress.getByName(DISCOVERY_MULTICAST_GROUP)
            sock.send(DatagramPacket(payload, payload.size, group, CENTRAL_BEACON_UDP_PORT))
        }
        getSubnetBroadcastAddresses().forEach { bcast ->
            runCatching { sock.send(DatagramPacket(payload, payload.size, bcast, CENTRAL_BEACON_UDP_PORT)) }
        }
    }

    private fun getSubnetBroadcastAddresses(): List<InetAddress> = runCatching {
        val out = LinkedHashSet<InetAddress>()
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .forEach { iface ->
                iface.interfaceAddresses.forEach { ia ->
                    if (ia.address is Inet4Address && ia.broadcast != null) {
                        out.add(ia.broadcast)
                    }
                }
            }
        out.add(InetAddress.getByName("255.255.255.255"))
        out.toList()
    }.getOrDefault(emptyList())

    private fun isAllowedLanPeerIpv4(ip: String): Boolean {
        if (ip.isBlank()) return false
        if (allowLoopbackForTest && (ip == "127.0.0.1" || ip == "::1")) return true
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        return o0 == 10 || (o0 == 192 && o1 == 168) || (o0 == 172 && o1 in 16..31)
    }

    private fun handleIncomingBeaconPacket(packet: DatagramPacket) {
        if (packet.length <= 2 || packet.length > 4096) return
        val senderIp = packet.address?.hostAddress?.trim().orEmpty()
        if (!isAllowedLanPeerIpv4(senderIp)) return
        val json = runCatching { JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8)) }.getOrNull() ?: return
        if (json.optString("type", "") != "CARDREADER_CENTRAL_SERVER_BEACON") return

        val port = json.optInt("port", 9090).takeIf { it in 1..65535 } ?: 9090
        val rawLanUrl = json.optString("lanServerUrl", "").trim().ifEmpty { "http://$senderIp:$port" }
        val normalizedLanUrl = CentralConfigStore.normalizeSingleServerUrl(rawLanUrl)
        val publicUrl = CentralConfigStore.normalizeSingleServerUrl(json.optString("publicServerUrl", ""))
        val enrollKey = json.optString("enrollmentKey", "").trim()

        var shouldWake = false
        if (normalizedLanUrl.isNotEmpty() && normalizedLanUrl != discoveredLanServerUrl) {
            discoveredLanServerUrl = normalizedLanUrl
            shouldWake = true
            _state.update { it.copy(discoveredLanUrl = normalizedLanUrl) }
        }

        val cur = centralConfigProvider()
        val isEphemeralQuickTunnel = publicUrl.lowercase(Locale.ROOT).contains(".trycloudflare.com")
        val nextUrl = if (publicUrl.isNotEmpty() && !isEphemeralQuickTunnel && cur.serverUrl.isEmpty()) publicUrl else cur.serverUrl
        val nextEnroll = if (enrollKey.isNotEmpty() && cur.enrollmentKey.isEmpty()) enrollKey else cur.enrollmentKey
        if (nextUrl != cur.serverUrl || nextEnroll != cur.enrollmentKey) {
            val saved = centralConfigUpdater { it.copy(serverUrl = nextUrl, enrollmentKey = nextEnroll) }
            _state.update { it.copy(configuredUrl = saved.serverUrl) }
            shouldWake = true
        }
        if (activeWs?.isClosed() != false && (shouldWake || normalizedLanUrl.isNotEmpty())) {
            wakeWorkerNow()
        }
    }

    // =========================================================================
    // 2. Vòng lặp duy trì WebSocket 2 chiều + HTTP Sync dự phòng chống sập
    // =========================================================================

    private data class WsConnectAttempt(
        val connection: CentralWsConnection?,
        val tcpReachableButUpgradeRejected: Boolean,
    )

    private fun runPersistentConnectionLoop() {
        var failStreak = 0
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val candidates = resolveCandidateServerUrls()
            if (candidates.isEmpty()) {
                waitInterruptibly(5_000L)
                continue
            }

            var connectedOnce = false
            for (serverUrl in candidates) {
                if (!running.get()) break
                val attempt = tryConnectWebSocket(serverUrl)
                val ws = attempt.connection
                if (ws != null) {
                    activeWs = ws
                    failStreak = 0
                    connectedOnce = true
                    markCentralConnected(serverUrl, "WEBSOCKET")

                    ws.sendJson(buildSyncPayloadJson("hello"))
                    ws.runReadLoop { incomingJson ->
                        handleServerWsMessage(serverUrl, ws, incomingJson)
                    }

                    if (activeWs === ws) activeWs = null
                    ws.closeQuietly()
                    break
                } else if (attempt.tcpReachableButUpgradeRejected) {
                    if (performHttpSyncFallback(serverUrl)) {
                        failStreak = 0
                        connectedOnce = true
                        waitInterruptibly(4_500L)
                        break
                    }
                }
            }

            if (!running.get()) break
            if (!connectedOnce) {
                failStreak = (failStreak + 1).coerceAtMost(8)
                val firstTarget = candidates.firstOrNull().orEmpty()
                val c = centralConfigProvider()
                _state.update {
                    it.copy(
                        connected = false,
                        transportMode = "STANDBY_RETRY",
                        pairingCode = c.pairingCode,
                        message = "Server Trung Tâm tạm ngắt ($firstTarget) — TV Box vẫn trực chấm công độc lập 24/7, tự nối lại khi Server bật.",
                    )
                }
                val backoffMs = when (failStreak) {
                    1 -> 2_000L
                    2 -> 4_000L
                    3 -> 6_000L
                    4 -> 9_000L
                    else -> 12_000L
                }
                waitInterruptibly(backoffMs)
            } else {
                waitInterruptibly(1_500L)
            }
        }
    }

    private fun periodicSyncTick() {
        if (!running.get()) return
        val ws = activeWs
        if (ws != null && !ws.isClosed()) {
            if (!ws.sendJson(buildSyncPayloadJson("sync"))) {
                ws.closeQuietly()
                wakeWorkerNow()
            }
        }
    }

    private fun pushImmediateStatusIfConnected() {
        if (!running.get()) return
        val ws = activeWs
        if (ws != null && !ws.isClosed()) {
            ws.sendJson(buildSyncPayloadJson("sync"))
        }
    }

    private fun streamScreenshotTickIfWatched() {
        if (!running.get()) return
        val now = clockMs()
        if (now >= watchScreenUntilMs) return
        if (now - lastScreenshotSentAtMs < 1_450L) return
        captureAndPushScreenshotNow()
    }

    private fun captureAndPushScreenshotNow() {
        if (!running.get()) return
        val gateway = screenGatewayProvider() ?: return
        val jpeg = runCatching {
            runBlocking { gateway.captureLiveFrame(maxWidth = 960, jpegQuality = 70).jpegBytes }
        }.getOrNull() ?: return
        if (jpeg.isEmpty()) return
        lastScreenshotSentAtMs = clockMs()

        val ws = activeWs
        if (ws != null && !ws.isClosed()) {
            val msg = JSONObject()
                .put("type", "screenshot")
                .put("jpegBase64", encodeBase64(jpeg))
            if (ws.sendJson(msg)) return
        }

        val serverUrl = resolveCandidateServerUrls().firstOrNull() ?: return
        val c = centralConfigProvider()
        postBinaryScreenshotHttp(serverUrl, c.deviceId, c.deviceToken, jpeg)
    }

    private fun scheduleImmediateScreenshotAfterInput(delayMs: Long = 320L) {
        if (clockMs() >= watchScreenUntilMs) {
            watchScreenUntilMs = clockMs() + 10_000L
        }
        runCatching {
            scheduler?.schedule({ captureAndPushScreenshotNow() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    // =========================================================================
    // 3. Đóng gói dữ liệu trạng thái PALUZZ_BOX, Desired Config & Lệnh điều khiển
    // =========================================================================

    private fun buildSyncPayloadJson(messageType: String): JSONObject {
        val central = centralConfigProvider()
        val cfg = configRepository.getConfig()
        val snap = attendanceEngine.state.value
        val upd = appUpdateCoordinator.state.value
        val nowMs = attendanceEngine.currentServerTimeMillis()
        val lanIp = lanIpProvider()
        val webPort = activeWebPortProvider()
        val modelLabel = deviceModelProvider()

        val effectiveBoxName = central.boxName.ifBlank {
            cfg.orgName.ifBlank { "TV Box Chấm Công (${cfg.mode.shortLabel})" }
        }
        val effectiveGroup = central.groupName.ifBlank {
            cfg.orgName.ifBlank { cfg.mode.shortLabel }
        }

        val terminalsArr = JSONArray().apply {
            snap.devices.forEach { d ->
                put(
                    JSONObject()
                        .put("key", d.config.key)
                        .put("protocol", d.config.protocol.code)
                        .put("ip", d.config.ip)
                        .put("port", d.config.port)
                        .put("name", d.config.displayName)
                        .put("rawName", d.config.name)
                        .put("machineNo", d.config.machineNo)
                        .put("username", d.config.username)
                        .put("useHttps", d.config.useHttps)
                        .put("connected", d.isConnected)
                        .put("status", d.statusText)
                )
            }
        }

        val logsArr = JSONArray().apply {
            snap.events.take(40).forEach { e ->
                val isCheckIn = e.cardId.isNotBlank() && e.cardId != "-"
                val level = when (e.severity) {
                    EventSeverity.SUCCESS -> "SUCCESS"
                    EventSeverity.WARNING -> "WARN"
                    EventSeverity.ERROR -> "ERROR"
                    EventSeverity.INFO -> "INFO"
                }
                val formattedMsg = buildString {
                    if (isCheckIn) append("[CHẤM CÔNG] ")
                    if (e.deviceName.isNotBlank()) append("[${e.deviceName}] ")
                    if (e.userName.isNotBlank()) append("${e.userName} ")
                    if (isCheckIn) append("(${e.cardId}) ")
                    append(e.message)
                }
                put(
                    JSONObject()
                        .put("time", e.timeText)
                        .put("level", level)
                        .put("message", formattedMsg)
                        .put("isAttendance", isCheckIn)
                        .put("personName", e.userName)
                        .put("cardCode", e.cardId)
                        .put("machineName", e.deviceName)
                        .put("ok", e.severity != EventSeverity.ERROR)
                )
            }
        }

        val acksArray = JSONArray()
        while (true) {
            val ack = pendingHttpAcks.poll() ?: break
            acksArray.put(ack)
        }

        val statusObj = JSONObject()
            .put("deviceCategory", CATEGORY_PALUZZ_BOX)
            .put("appPackage", "com.edusing.chamcongtvbox")
            .put("appBrand", "PALUZZ TV BOX")
            .put("appEditionLabel", "${cfg.mode.shortLabel} (${cfg.apiDomain.removePrefix("https://").removePrefix("http://")})")
            .put("mode", cfg.mode.code)
            .put("modeLabel", cfg.mode.shortLabel)
            .put("apiDomain", cfg.apiDomain)
            .put("deviceModel", modelLabel)
            .put("deviceName", effectiveBoxName)
            .put("schoolGroup", effectiveGroup)
            .put("schoolId", cfg.accountId)
            .put("schoolName", cfg.orgName)
            .put("orgName", cfg.orgName)
            .put("username", cfg.username)
            .put("hasPassword", cfg.password.isNotBlank())
            .put("lanIp", lanIp)
            .put("lanPort", webPort)
            .put("webConsoleUrl", snap.webConsoleUrl.ifBlank { if (lanIp.isNotBlank()) "http://$lanIp:$webPort" else "" })
            .put("transport", if (snap.hasLanOrWifi) "LAN_TVBOX" else "OFFLINE")
            .put("internetConnected", snap.isInternetOnline)
            .put("versionName", appVersionProvider())
            .put("currentScreen", if (snap.isRunning) "ATTENDANCE_RUNNING" else "ATTENDANCE_STOPPED")
            .put("loginState", if (cfg.isLoggedIn) "LOGGED_IN" else "LOGGED_OUT")
            .put("loggedInUser", cfg.orgName.ifBlank { cfg.username })
            .put("currentUrl", cfg.apiDomain)
            .put("attendanceRunning", snap.isRunning)
            .put("busyScanningOrConnecting", snap.isBusy || snap.isDiscovering || snap.isAutoPushing)
            .put("statusHint", snap.statusHint)
            .put("totalCheckInsToday", snap.totalCheckInsToday)
            .put("pendingCheckInCount", snap.pendingCheckInCount)
            .put("offlinePendingCards", snap.pendingCheckInCount)
            .put("uptimeSeconds", ((clockMs() - startedAtMs) / 1000L).coerceAtLeast(0L))
            .put("lastPollTimeText", snap.lastPollTimeText)
            .put("lastAutoPushText", snap.lastAutoPushText)
            .put("nextAutoPushText", cfg.autoPushSchedule.nextSlotText(nowMs))
            .put("lastPushSummary", lastRemotePushSummary.ifBlank { snap.lastAutoPushText })
            .put("githubRepo", cfg.safeUpdateRepoSlug)
            .put("autoInstallUpdate", cfg.autoUpdateEnabled)
            .put("autoStartOnBoot", cfg.autoStartOnBoot)
            .put("voiceGreetingEnabled", cfg.voiceGreetingEnabled)
            .put("hasSavedHikAuth", cfg.resolvedHikPassword.isNotBlank())
            .put("savedHikUser", cfg.resolvedHikUsername)
            .put("updateAvailable", upd.availableRelease != null)
            .put("updateLatestVersion", upd.availableRelease?.versionName.orEmpty())
            .put("updateStatus", upd.statusMessage)
            .put("updateMessage", upd.errorMessage ?: upd.statusMessage)
            .put("supportsWebConsoleTunnel", webConsoleProxyHandler != null)
            .put("fkTerminalsTotal", snap.totalDeviceCount)
            .put("fkTerminalsConnected", snap.connectedCount)
            .put("fkTerminals", terminalsArr)
            .put("logs", logsArr)

        cachedDeviceUsersReport?.let { statusObj.put("cachedDeviceUsers", it) }

        return JSONObject().apply {
            put("type", messageType)
            put("deviceId", central.deviceId)
            put("deviceToken", central.deviceToken)
            put("pairingCode", central.pairingCode)
            put("enrollmentKey", central.enrollmentKey)
            put("deviceCategory", CATEGORY_PALUZZ_BOX)
            put("schoolGroup", effectiveGroup)
            put("deviceName", effectiveBoxName)
            put("appliedRevision", central.appliedRevision)
            if (acksArray.length() > 0) {
                put("commandAcks", acksArray)
            }
            put("status", statusObj)
        }
    }

    private fun handleServerWsMessage(serverUrl: String, ws: CentralWsConnection, msg: JSONObject) {
        when (msg.optString("type", "")) {
            "sync_reply" -> handleSyncResponseJson(serverUrl, "WEBSOCKET", msg)

            "desired_config" -> {
                val desired = msg.optJSONObject("desiredConfig") ?: return
                asyncScope.launch {
                    applyDesiredConfigFromServer(desired)
                    ws.sendJson(buildSyncPayloadJson("sync"))
                }
            }

            "command" -> {
                val cmd = msg.optJSONObject("command") ?: return
                asyncScope.launch {
                    val ack = executeSingleRemoteCommand(cmd)
                    ws.sendJson(
                        JSONObject()
                            .put("type", "ack")
                            .put("cmdId", ack.optString("cmdId"))
                            .put("ok", ack.optBoolean("ok", true))
                            .put("message", ack.optString("message"))
                    )
                    runCatching { scheduler?.schedule({ pushImmediateStatusIfConnected() }, 400L, TimeUnit.MILLISECONDS) }
                }
            }

            "web_proxy_req" -> {
                asyncScope.launch {
                    val resMsg = handleWebProxyTunnelRequest(msg)
                    ws.sendJson(resMsg)
                }
            }

            "capture_screenshot_now" -> {
                val dur = msg.optLong("watchDurationMs", 14_000L).coerceIn(3_000L, 60_000L)
                watchScreenUntilMs = clockMs() + dur
                runCatching { scheduler?.execute { captureAndPushScreenshotNow() } }
            }

            "server_endpoint_update" -> {
                val pub = CentralConfigStore.normalizeSingleServerUrl(msg.optString("publicServerUrl", ""))
                if (pub.isNotEmpty()) adoptServerPublicUrlIfAppropriate(pub)
            }

            "rotate_device_id" -> {
                val suggested = msg.optString("newDeviceId", "").trim()
                rotateClonedDeviceIdentityAndReconnect(suggested, ws)
            }
        }
    }

    private fun rotateClonedDeviceIdentityAndReconnect(suggestedId: String, ws: CentralWsConnection?) {
        val cur = centralConfigProvider()
        val oldId = cur.deviceId
        val cleanSuggested = suggestedId.replace(Regex("[^a-zA-Z0-9_-]"), "").take(36)
        val newId = if (cleanSuggested.length >= 6 && cleanSuggested != oldId) {
            if (cleanSuggested.startsWith("paluzz_")) cleanSuggested else "paluzz_$cleanSuggested"
        } else {
            val rnd = ByteArray(6).also { secureRandom.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            "paluzz_$rnd"
        }
        val newTok = ByteArray(24).also { secureRandom.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val newPair = "${100 + secureRandom.nextInt(900)}-${100 + secureRandom.nextInt(900)}"
        val saved = centralConfigUpdater {
            it.copy(
                deviceId = newId,
                deviceToken = newTok,
                pairingCode = newPair,
                appliedRevision = 0,
            )
        }
        _state.update {
            it.copy(
                deviceId = saved.deviceId,
                pairingCode = saved.pairingCode,
                appliedRevision = 0,
                message = "Phát hiện TV Box nhân bản trùng mã '$oldId' -> đã tự tách sang mã độc lập '${saved.deviceId}' (Mã Box: ${saved.pairingCode}).",
            )
        }
        attendanceEngine.appendLog(
            "Server Trung Tâm",
            "-",
            "Phát hiện TV Box khác trùng mã '$oldId' (nhân bản ROM/dữ liệu) -> tự tách sang mã mới '${saved.deviceId}' (${saved.pairingCode})",
            EventSeverity.WARNING,
        )
        ws?.closeQuietly()
        wakeWorkerNow()
    }

    private suspend fun handleWebProxyTunnelRequest(msg: JSONObject): JSONObject {
        val reqId = msg.optString("reqId", "")
        val method = msg.optString("method", "GET").uppercase(Locale.ROOT)
        val path = msg.optString("path", "/").ifBlank { "/" }
        val query = msg.optString("query", "")
        val bodyBase64 = msg.optString("bodyBase64", "")
        val rawBody = if (bodyBase64.isNotBlank()) {
            String(decodeBase64(bodyBase64), Charsets.UTF_8)
        } else {
            msg.optString("body", "")
        }

        val response = runCatching {
            when {
                path == "/" || path == "/index.html" -> WebHttpResponse(200, "text/html; charset=utf-8", dashboardHtmlProvider())
                webConsoleProxyHandler != null -> webConsoleProxyHandler.invoke(method, path, query, rawBody)
                else -> WebHttpResponse(503, "application/json; charset=utf-8", """{"ok":false,"error":"Web Console chưa sẵn sàng"}""")
            }
        }.getOrElse { err ->
            WebHttpResponse(
                500,
                "application/json; charset=utf-8",
                JSONObject().put("ok", false).put("error", err.message ?: "Lỗi xử lý trên TV Box").toString(),
            )
        }

        val bodyBytes = response.binaryBody ?: response.body.toByteArray(Charsets.UTF_8)
        val headersObj = JSONObject().apply {
            response.extraHeaders.forEach { (k, v) -> put(k, v) }
        }
        return JSONObject()
            .put("type", "web_proxy_res")
            .put("reqId", reqId)
            .put("statusCode", response.statusCode)
            .put("contentType", response.contentType)
            .put("headers", headersObj)
            .put("bodyBase64", encodeBase64(bodyBytes))
    }

    private fun handleSyncResponseJson(serverUrl: String, transport: String, resp: JSONObject) {
        if (!resp.optBoolean("ok", false)) return
        val reassignedId = resp.optString("reassignedDeviceId", "").trim()
        if (reassignedId.length >= 6) {
            rotateClonedDeviceIdentityAndReconnect(reassignedId, activeWs)
            return
        }

        val returnedToken = resp.optString("deviceToken", "").trim()
        val returnedCode = CentralConfigStore.sanitizePairingCode(resp.optString("pairingCode", ""))
        if (returnedToken.length >= 16 || returnedCode.isNotEmpty()) {
            centralConfigUpdater { cur ->
                cur.copy(
                    deviceToken = if (returnedToken.length >= 16) returnedToken else cur.deviceToken,
                    pairingCode = returnedCode.ifEmpty { cur.pairingCode },
                )
            }
        }
        val publicUrl = CentralConfigStore.normalizeSingleServerUrl(resp.optString("publicServerUrl", ""))
        if (publicUrl.isNotEmpty()) adoptServerPublicUrlIfAppropriate(publicUrl)

        val approved = resp.optBoolean("approved", true)
        if (resp.optBoolean("watchScreen", false)) {
            watchScreenUntilMs = clockMs() + 13_000L
            runCatching { scheduler?.execute { captureAndPushScreenshotNow() } }
        }

        markCentralConnected(serverUrl, transport, approved)

        val desired = resp.optJSONObject("desiredConfig")
        val commands = resp.optJSONArray("commands")
        if (!approved || (desired == null && (commands == null || commands.length() == 0))) return

        asyncScope.launch {
            var configApplied = false
            if (desired != null) {
                configApplied = applyDesiredConfigFromServer(desired)
            }
            if (commands != null && commands.length() > 0) {
                for (i in 0 until commands.length()) {
                    val cmdObj = commands.optJSONObject(i) ?: continue
                    val ack = executeSingleRemoteCommand(cmdObj)
                    val ws = activeWs
                    if (ws != null && !ws.isClosed()) {
                        ws.sendJson(
                            JSONObject()
                                .put("type", "ack")
                                .put("cmdId", ack.optString("cmdId"))
                                .put("ok", ack.optBoolean("ok", true))
                                .put("message", ack.optString("message"))
                        )
                    } else {
                        pendingHttpAcks.add(ack)
                    }
                }
            }
            if (configApplied) {
                pushImmediateStatusIfConnected()
            }
        }
    }

    private fun adoptServerPublicUrlIfAppropriate(publicUrl: String) {
        if (publicUrl.lowercase(Locale.ROOT).contains(".trycloudflare.com")) return
        val cur = centralConfigProvider()
        if (cur.serverUrl != publicUrl && (cur.serverUrl.isEmpty() || cur.serverUrl == discoveredLanServerUrl)) {
            val saved = centralConfigUpdater { it.copy(serverUrl = publicUrl) }
            _state.update { it.copy(configuredUrl = saved.serverUrl) }
            attendanceEngine.appendLog("Server Trung Tâm", "-", "Đã tự lưu địa chỉ kết nối từ xa ($publicUrl)", EventSeverity.INFO)
        }
    }

    private suspend fun applyDesiredConfigFromServer(desired: JSONObject): Boolean {
        val rev = desired.optInt("revision", 0)
        if (rev <= 0) return false

        applyingServerConfig.set(true)
        return try {
            val curCentral = centralConfigProvider()
            val nextBoxName = desired.optString("deviceName", "").trim().ifEmpty { curCentral.boxName }
            val nextGroup = if (desired.has("schoolGroup") && !desired.isNull("schoolGroup")) {
                desired.optString("schoolGroup", "").trim()
            } else {
                curCentral.groupName
            }
            val incomingCentralUrl = CentralConfigStore.normalizeSingleServerUrl(desired.optString("centralServerUrl", ""))
            val isEphemeral = incomingCentralUrl.lowercase(Locale.ROOT).contains(".trycloudflare.com")
            val nextCentralUrl = if (incomingCentralUrl.isNotEmpty() && !isEphemeral &&
                (curCentral.serverUrl.isEmpty() || curCentral.serverUrl == discoveredLanServerUrl)
            ) incomingCentralUrl else curCentral.serverUrl

            // 1. Chuyển chế độ phần mềm (PALUZZ / DIEMDANH / DONTRA) nếu có yêu cầu từ Server Trung Tâm
            val explicitMode = desired.optString("appMode", "").trim().uppercase(Locale.ROOT)
            val inferredModeFromUrl = desired.optString("targetUrl", "").lowercase(Locale.ROOT).let { u ->
                when {
                    u.contains("paluzz.com") -> AppMode.PALUZZ.code
                    u.contains("diemdanhhs.com") -> AppMode.DIEM_DANH.code
                    u.contains("dontrahs.com") -> AppMode.DON_TRA.code
                    else -> ""
                }
            }
            val targetModeCode = explicitMode.takeIf { it in VALID_MODE_CODES } ?: inferredModeFromUrl
            if (targetModeCode.isNotEmpty()) {
                val targetMode = AppMode.fromCode(targetModeCode)
                if (configRepository.getConfig().mode != targetMode) {
                    attendanceEngine.switchAppMode(targetMode)
                }
            }

            // 2. Đồng bộ các tùy chọn OTA & Tự khởi động
            var curCfg = configRepository.getConfig()
            val rawRepo = desired.optString("githubRepo", "").trim()
            val nextRepo = if (rawRepo.isNotEmpty() && !rawRepo.contains("cardreader", ignoreCase = true)) {
                AppConfig.sanitizeRepoSlug(rawRepo)
            } else {
                curCfg.safeUpdateRepoSlug
            }
            val nextAutoUpd = if (desired.has("autoInstallUpdate")) desired.optBoolean("autoInstallUpdate", curCfg.autoUpdateEnabled) else curCfg.autoUpdateEnabled
            val nextAutoBoot = when {
                desired.has("autoStartOnBoot") -> desired.optBoolean("autoStartOnBoot", curCfg.autoStartOnBoot)
                desired.has("kioskWatchdogEnabled") -> desired.optBoolean("kioskWatchdogEnabled", curCfg.autoStartOnBoot)
                else -> curCfg.autoStartOnBoot
            }
            val nextVoice = if (desired.has("voiceGreetingEnabled")) desired.optBoolean("voiceGreetingEnabled", curCfg.voiceGreetingEnabled) else curCfg.voiceGreetingEnabled
            if (nextRepo != curCfg.updateRepoSlug || nextAutoUpd != curCfg.autoUpdateEnabled || nextAutoBoot != curCfg.autoStartOnBoot || nextVoice != curCfg.voiceGreetingEnabled) {
                curCfg = curCfg.copy(
                    updateRepoSlug = nextRepo,
                    autoUpdateEnabled = nextAutoUpd,
                    autoStartOnBoot = nextAutoBoot,
                    voiceGreetingEnabled = nextVoice,
                )
                configRepository.saveConfig(curCfg)
            }

            // 3. Đăng nhập tài khoản đơn vị từ xa nếu thay đổi
            val nextUser = if (desired.has("username") && !desired.isNull("username")) {
                desired.optString("username", "").trim()
            } else {
                ""
            }
            val keepExistingPass = desired.optBoolean("keepExistingPassword", true)
            val incomingPass = if (desired.has("password") && !desired.isNull("password")) {
                desired.optString("password", "")
            } else {
                ""
            }
            val effectivePass = when {
                incomingPass.isNotEmpty() -> incomingPass
                keepExistingPass -> {
                    if (curCfg.username.equals(nextUser, ignoreCase = true) && curCfg.password.isNotBlank()) {
                        curCfg.password
                    } else {
                        curCfg.savedAccounts.firstOrNull { it.username.equals(nextUser, ignoreCase = true) }?.password.orEmpty()
                    }
                }
                else -> ""
            }
            val customApiDomain = desired.optString("apiDomain", "").trim().ifBlank { null }
            val connectNow = desired.optBoolean("connectNow", true)
            val needLogin = nextUser.isNotEmpty() && (
                !nextUser.equals(curCfg.username, ignoreCase = true) ||
                    (incomingPass.isNotEmpty() && incomingPass != curCfg.password) ||
                    !curCfg.isLoggedIn
                )

            if (needLogin && effectivePass.isNotEmpty()) {
                val res = loginUseCase(nextUser, effectivePass, rememberAccount = true, customApiDomain = customApiDomain)
                if (res.success) {
                    attendanceEngine.appendLog(
                        "Server Trung Tâm",
                        "-",
                        "Đã đăng nhập tài khoản ${res.orgName.ifBlank { nextUser }} từ xa (bản #$rev)",
                        EventSeverity.SUCCESS,
                    )
                    if (connectNow) {
                        asyncScope.launch { attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false) }
                    }
                } else {
                    attendanceEngine.appendLog(
                        "Server Trung Tâm",
                        "-",
                        "Đăng nhập tài khoản $nextUser từ xa thất bại: ${res.error ?: "Sai thông tin"}",
                        EventSeverity.ERROR,
                    )
                }
            } else if (connectNow && configRepository.getConfig().isLoggedIn && !attendanceEngine.state.value.isRunning) {
                asyncScope.launch {
                    if (attendanceEngine.state.value.connectedCount > 0) {
                        attendanceEngine.startAttendance()
                    } else {
                        attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                    }
                }
            }

            val savedCentral = centralConfigUpdater {
                it.copy(
                    serverUrl = nextCentralUrl,
                    boxName = nextBoxName,
                    groupName = nextGroup,
                    appliedRevision = rev,
                )
            }
            _state.update {
                it.copy(
                    configuredUrl = savedCentral.serverUrl,
                    boxName = savedCentral.boxName,
                    groupName = savedCentral.groupName,
                    appliedRevision = rev,
                )
            }
            true
        } catch (e: Throwable) {
            attendanceEngine.appendLog("Server Trung Tâm", "-", "Lỗi đồng bộ cấu hình từ xa: ${e.message}", EventSeverity.WARNING)
            false
        } finally {
            applyingServerConfig.set(false)
        }
    }

    private suspend fun executeSingleRemoteCommand(cmdObj: JSONObject): JSONObject {
        val cmdId = cmdObj.optString("cmdId", "")
        val cmdType = cmdObj.optString("commandType", "action").trim().lowercase(Locale.ROOT)
        val payload = cmdObj.optJSONObject("payload") ?: JSONObject()

        val (ok, message) = try {
            when (cmdType) {
                "update_check" -> {
                    val repoOverride = payload.optString("repoOverride", "").trim().ifEmpty { payload.optString("githubRepo", "").trim() }
                    if (repoOverride.isNotEmpty() && !repoOverride.contains("cardreader", ignoreCase = true)) {
                        val cur = configRepository.getConfig()
                        val sanitized = AppConfig.sanitizeRepoSlug(repoOverride)
                        if (sanitized != cur.updateRepoSlug) configRepository.saveConfig(cur.copy(updateRepoSlug = sanitized))
                    }
                    val autoInstall = payload.optBoolean("autoInstall", configRepository.getConfig().autoUpdateEnabled)
                    val s = appUpdateCoordinator.checkNow(autoInstallIfAvailable = autoInstall)
                    (s.errorMessage == null) to (s.errorMessage ?: s.statusMessage.ifBlank { "Đã kiểm tra cập nhật OTA." })
                }

                "update_install" -> {
                    appUpdateCoordinator.downloadAndInstallNow(allowInteractiveFallback = true)
                }

                "chamcong", "paluzz", "action", "key", "touch", "text" -> {
                    val actionName = when (cmdType) {
                        "key" -> "key"
                        "touch" -> "touch"
                        "text" -> "text"
                        else -> payload.optString("action", "").trim().lowercase(Locale.ROOT)
                    }
                    val inner = payload.optJSONObject("payload") ?: payload
                    executePaluzzAction(actionName, inner)
                }

                else -> false to "Loại lệnh từ xa chưa hỗ trợ trên Box Chấm Công: $cmdType"
            }
        } catch (e: Throwable) {
            false to "Lỗi thực thi lệnh trên TV Box: ${e.message ?: e.javaClass.simpleName}"
        }

        return JSONObject()
            .put("cmdId", cmdId)
            .put("ok", ok)
            .put("message", message)
    }

    private suspend fun executePaluzzAction(action: String, inner: JSONObject): Pair<Boolean, String> {
        return when (action) {
            "start_attendance", "connect_now" -> {
                if (!configRepository.getConfig().isLoggedIn) {
                    false to "TV Box chưa đăng nhập tài khoản đơn vị. Hãy nạp tài khoản ở mục Cấu hình trước."
                } else if (attendanceEngine.state.value.connectedCount > 0) {
                    val ok = attendanceEngine.startAttendance()
                    ok to (if (ok) "Đã bật trực chấm công 24/7 trên TV Box." else "Chưa kết nối được máy chấm công.")
                } else {
                    asyncScope.launch { attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false) }
                    true to "Đang tự dò LAN, kết nối máy chấm công và bật trực 24/7..."
                }
            }

            "stop_attendance" -> {
                attendanceEngine.stopAttendance()
                true to "Đã tạm dừng trực chấm công trên TV Box."
            }

            "scan_lan", "discover_lan" -> {
                if (attendanceEngine.state.value.isDiscovering) {
                    attendanceEngine.stopDiscovery()
                    pushImmediateStatusIfConnected()
                    true to "Đã dừng quét mạng LAN trên TV Box."
                } else {
                    asyncScope.launch {
                        attendanceEngine.discoverDevicesInLan(autoResumeIfConfigured = true)
                        pushImmediateStatusIfConnected()
                    }
                    true to "Đang quét nhanh mạng LAN tìm máy Hikvision & FK..."
                }
            }

            "stop_scan_lan", "stop_discover" -> {
                attendanceEngine.stopDiscovery()
                pushImmediateStatusIfConnected()
                true to "Đã dừng quét mạng LAN ngay lập tức."
            }

            "reconnect_all", "reload" -> {
                asyncScope.launch {
                    attendanceEngine.connectAllDevices(autoResumeIfConfigured = true)
                    pushImmediateStatusIfConnected()
                }
                true to "Đang kết nối lại toàn bộ máy chấm công..."
            }

            "switch_mode" -> {
                val target = AppMode.fromCode(inner.optString("mode", "PALUZZ"))
                val next = attendanceEngine.switchAppMode(target)
                if (next.isLoggedIn) {
                    asyncScope.launch {
                        attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                        pushImmediateStatusIfConnected()
                    }
                }
                true to "Đã chuyển TV Box sang chế độ ${target.shortLabel}."
            }

            "push_members", "autopush_now" -> {
                if (!configRepository.getConfig().isLoggedIn) {
                    return false to "TV Box chưa đăng nhập tài khoản đơn vị."
                }
                if (attendanceEngine.state.value.connectedCount == 0) {
                    return false to "Chưa có máy chấm công nào đang Online để đồng bộ nhân sự."
                }
                asyncScope.launch {
                    val ok = attendanceEngine.triggerAutoPushNow()
                    val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clockMs()))
                    lastRemotePushSummary = if (ok) "$stamp — Đồng bộ nhân sự thành công" else "$stamp — Chưa đẩy được nhân sự"
                    pushImmediateStatusIfConnected()
                }
                true to "Đang đồng bộ danh sách nhân sự/học sinh xuống máy chấm công..."
            }

            "add_terminal" -> handleRemoteAddTerminal(inner)

            "reconnect_terminal" -> {
                val dev = findConfiguredDevice(inner) ?: return false to "Không tìm thấy máy chấm công cần nối lại."
                asyncScope.launch {
                    attendanceEngine.reconnectDevice(dev.key)
                    pushImmediateStatusIfConnected()
                }
                true to "Đang kết nối lại máy ${dev.displayName} (${dev.ip}:${dev.port})..."
            }

            "rename_terminal" -> {
                val dev = findConfiguredDevice(inner) ?: return false to "Không tìm thấy máy chấm công cần đổi tên."
                val newName = inner.optString("name", "").trim()
                attendanceEngine.renameDevice(dev.key, newName)
                true to "Đã đổi tên máy ${dev.ip} thành \"${newName.ifBlank { dev.ip }}\"."
            }

            "remove_terminal" -> {
                val dev = findConfiguredDevice(inner) ?: return false to "Không tìm thấy máy chấm công cần xóa."
                attendanceEngine.removeDevice(dev.key)
                true to "Đã xóa máy ${dev.displayName} (${dev.ip}:${dev.port}) khỏi danh sách."
            }

            "hik_door" -> {
                val proxy = webConsoleProxyHandler ?: return false to "Mô-đun Hikvision chưa sẵn sàng."
                val res = proxy("POST", "/api/hikvision/door", "", inner.toString())
                val j = runCatching { JSONObject(res.body) }.getOrDefault(JSONObject())
                val ok = res.statusCode == 200 && j.optBoolean("ok", true)
                ok to j.optString("message", j.optString("error", "Đã gửi lệnh cửa Hikvision."))
            }

            "hik_backfill" -> {
                val proxy = webConsoleProxyHandler ?: return false to "Mô-đun Hikvision chưa sẵn sàng."
                val res = proxy("POST", "/api/hikvision/backfill", "", inner.toString())
                val j = runCatching { JSONObject(res.body) }.getOrDefault(JSONObject())
                val ok = res.statusCode == 200 && j.optBoolean("ok", true)
                ok to j.optString("message", j.optString("error", "Đã chạy đồng bộ bù Hikvision."))
            }

            "read_terminal_users" -> handleRemoteReadUsers(inner)

            "delete_terminal_user" -> handleRemoteDeleteUser(inner)

            "clear_logs" -> {
                attendanceEngine.clearLiveLogView()
                true to "Đã xóa nhật ký trực tiếp trên TV Box."
            }

            "touch", "tap", "click", "long_press" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val nx = ScreenCoordMath.clampNorm(inner.optDouble("nx", inner.optDouble("x", 0.5)))
                val ny = ScreenCoordMath.clampNorm(inner.optDouble("ny", inner.optDouble("y", 0.5)))
                val res = gateway.tap(nx, ny, longPress = action == "long_press" || inner.optBoolean("longPress", false))
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "swipe" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val nx1 = ScreenCoordMath.clampNorm(inner.optDouble("nx1", inner.optDouble("x1", 0.5)))
                val ny1 = ScreenCoordMath.clampNorm(inner.optDouble("ny1", inner.optDouble("y1", 0.7)))
                val nx2 = ScreenCoordMath.clampNorm(inner.optDouble("nx2", inner.optDouble("x2", 0.5)))
                val ny2 = ScreenCoordMath.clampNorm(inner.optDouble("ny2", inner.optDouble("y2", 0.3)))
                val dur = inner.optLong("durationMs", 240L).coerceIn(100L, 900L)
                val res = gateway.swipe(nx1, ny1, nx2, ny2, dur)
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "key" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val rawKey = inner.optString("key", inner.optString("keyCode", "")).trim()
                val keyAction = RemoteKeyAction.fromCode(rawKey)
                    ?: return false to "Phím điều khiển không hợp lệ: $rawKey"
                val res = gateway.sendKey(keyAction)
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "text" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val txt = inner.optString("text", "")
                val res = gateway.sendText(
                    text = txt,
                    replace = inner.optBoolean("replace", false),
                    submitEnter = inner.optBoolean("submitEnter", inner.optBoolean("submit", false)),
                )
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "bring_to_front", "open_app", "open_settings", "open_wifi", "open_network", "open_accessibility", "wake_screen", "request_projection", "stop_projection" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng hệ thống TV chưa sẵn sàng."
                val mapped = if (action == "bring_to_front") "open_app" else action
                val res = gateway.handleSystemAction(mapped)
                scheduleImmediateScreenshotAfterInput(450L)
                res
            }

            else -> false to "Lệnh chưa hỗ trợ trên TV Box Chấm Công: $action"
        }
    }

    private suspend fun handleRemoteAddTerminal(inner: JSONObject): Pair<Boolean, String> {
        val rawIp = inner.optString("ip", "").trim()
        val ip = rawIp.substringAfter("://", rawIp).substringBefore('/').substringBefore('#').substringBefore('?').substringBefore(':').trim()
        if (ip.isBlank()) return false to "Vui lòng nhập địa chỉ IP máy chấm công."

        val cfg = configRepository.getConfig()
        val proto = DeviceProtocol.fromCode(inner.optString("protocol", if (inner.optInt("port", 5005) in listOf(80, 443)) "HIKVISION" else "FK"))
        val defaultPort = if (proto == DeviceProtocol.HIKVISION_ISAPI) DeviceConfig.DEFAULT_HIK_PORT else cfg.defaultPort
        val portNum = inner.optInt("port", defaultPort).coerceIn(1, 65535)
        val useHttps = inner.optBoolean("useHttps", false) || portNum == DeviceConfig.DEFAULT_HIK_HTTPS_PORT || rawIp.startsWith("https://", true)
        val verifyFirst = inner.optBoolean("verifyFirst", false)
        val accessPass = inner.optString("accessPassword", "").ifBlank {
            if (proto == DeviceProtocol.HIKVISION_ISAPI) cfg.resolvedHikPassword else ""
        }
        if (proto == DeviceProtocol.HIKVISION_ISAPI && accessPass.isBlank() && verifyFirst) {
            return false to "Vui lòng nhập mật khẩu máy Hikvision."
        }
        val dev = DeviceConfig(
            ip = ip,
            port = portNum,
            machineNo = inner.optInt("machineNo", cfg.defaultMachineNo).coerceIn(1, 255),
            name = inner.optString("name", "").trim(),
            password = inner.optInt("commPassword", cfg.defaultPassword).coerceAtLeast(0),
            license = inner.optInt("license", cfg.defaultLicense).coerceAtLeast(0),
            useUdp = inner.optBoolean("useUdp", cfg.udpMode),
            protocol = proto,
            useHttps = useHttps,
            username = inner.optString("username", "").trim().ifBlank { cfg.resolvedHikUsername },
            accessPassword = accessPass,
        )
        if (verifyFirst) {
            val (ok, msg) = attendanceEngine.verifyAndConnectDevice(dev)
            pushImmediateStatusIfConnected()
            return if (ok) {
                true to "Đã kết nối máy ${proto.shortLabel} ${dev.ip}:${dev.port} & bắt đầu chấm công."
            } else {
                false to "Không kết nối được ${dev.ip}:${dev.port}: $msg"
            }
        }
        asyncScope.launch {
            attendanceEngine.addAndConnectDevice(dev)
            pushImmediateStatusIfConnected()
        }
        return true to "Đã lưu máy ${proto.shortLabel} ${dev.ip}:${dev.port}, đang kết nối & tự bật chấm công..."
    }

    private fun findConfiguredDevice(inner: JSONObject): DeviceConfig? {
        val key = inner.optString("key", "").trim()
        val ip = inner.optString("ip", "").trim()
        val list = configRepository.getConfig().devices
        return when {
            key.isNotEmpty() -> list.firstOrNull { it.key == key }
            ip.isNotEmpty() -> list.firstOrNull { it.ip.equals(ip, ignoreCase = true) }
            else -> null
        }
    }

    private suspend fun handleRemoteReadUsers(inner: JSONObject): Pair<Boolean, String> {
        val targetKey = inner.optString("targetKey", "").trim()
        val targetIp = inner.optString("targetIp", "").trim()
        val connected = attendanceEngine.getConnectedHandles()
        val targets = when {
            targetKey.isNotEmpty() && !targetKey.equals("ALL", ignoreCase = true) -> connected.filter { it.device.key == targetKey }
            targetIp.isNotEmpty() && !targetIp.equals("ALL", ignoreCase = true) -> connected.filter { it.device.ip.equals(targetIp, ignoreCase = true) }
            else -> connected
        }
        if (targets.isEmpty()) {
            return false to "Chưa có máy chấm công nào đang Online để đọc danh sách người dùng."
        }

        val machinesArr = JSONArray()
        var grandTotal = 0
        for (target in targets) {
            val users = attendanceEngine.withDeviceIoLock {
                readDeviceUsersUseCase(target.handle, target.device)
            }.getOrElse { emptyList() }
            grandTotal += users.size
            val uArr = JSONArray().apply {
                users.forEach { u ->
                    put(
                        JSONObject()
                            .put("cardId", u.displayCardId.ifBlank { u.enrollNumber.toString() })
                            .put("employeeNo", u.displayCardId)
                            .put("enrollNumber", u.enrollNumber)
                            .put("nameOnDevice", u.deviceName)
                            .put("systemName", u.serverFullName.orEmpty())
                            .put("className", u.className.orEmpty())
                            .put("faceCount", u.faceCount)
                            .put("cardCount", u.cardCount)
                    )
                }
            }
            machinesArr.put(
                JSONObject()
                    .put("key", target.device.key)
                    .put("protocol", target.device.protocol.code)
                    .put("ip", target.device.ip)
                    .put("port", target.device.port)
                    .put("name", target.device.displayName)
                    .put("count", users.size)
                    .put("users", uArr)
            )
        }
        val stamp = SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.US).format(Date(clockMs()))
        cachedDeviceUsersReport = JSONObject()
            .put("fetchedAt", stamp)
            .put("totalUsers", grandTotal)
            .put("machines", machinesArr)
        pushImmediateStatusIfConnected()
        return true to "Đã đọc xong $grandTotal người từ ${targets.size} máy chấm công."
    }

    private suspend fun handleRemoteDeleteUser(inner: JSONObject): Pair<Boolean, String> {
        val key = inner.optString("key", "").trim()
        val ip = inner.optString("ip", "").trim()
        val empNo = inner.optString("employeeNo", inner.optString("cardId", "")).trim()
        val enrollNo = inner.optInt("enrollNumber", inner.optInt("cardId", -1))
        val target = attendanceEngine.getConnectedHandles().firstOrNull {
            (key.isNotEmpty() && it.device.key == key) || (ip.isNotEmpty() && it.device.ip.equals(ip, ignoreCase = true))
        } ?: return false to "Máy chấm công chưa kết nối Online."

        if (empNo.isBlank() && enrollNo < 0) {
            return false to "Thiếu mã người dùng cần xóa."
        }
        val res = attendanceEngine.withDeviceIoLock {
            if (target.device.isHikvision && empNo.isNotBlank()) {
                deleteDeviceUsersUseCase.deleteEmployeeNos(target.device, listOf(empNo))
            } else {
                val idToDel = if (enrollNo >= 0) enrollNo else (empNo.toIntOrNull() ?: return@withDeviceIoLock Result.failure(IllegalArgumentException("Mã FK phải là số")))
                deleteDeviceUsersUseCase(target.handle, listOf(idToDel))
            }
        }
        val deleted = res.getOrElse { return false to (it.message ?: "Xóa người dùng thất bại.") }
        val label = empNo.ifBlank { enrollNo.toString() }
        if (deleted > 0) {
            cachedDeviceUsersReport?.optJSONArray("machines")?.let { mArr ->
                for (i in 0 until mArr.length()) {
                    val mObj = mArr.optJSONObject(i) ?: continue
                    if (mObj.optString("key") == target.device.key || mObj.optString("ip") == target.device.ip) {
                        val uArr = mObj.optJSONArray("users") ?: continue
                        val filtered = JSONArray()
                        for (j in 0 until uArr.length()) {
                            val u = uArr.optJSONObject(j) ?: continue
                            val matchEmp = empNo.isNotBlank() && (u.optString("employeeNo") == empNo || u.optString("cardId") == empNo)
                            val matchEnr = enrollNo >= 0 && u.optInt("enrollNumber", -2) == enrollNo
                            if (!matchEmp && !matchEnr) filtered.put(u)
                        }
                        mObj.put("users", filtered)
                        mObj.put("count", filtered.length())
                    }
                }
            }
            attendanceEngine.appendLog(target.device.displayName, "-", "Đã xóa mã $label khỏi máy từ Server Trung Tâm", EventSeverity.WARNING)
            pushImmediateStatusIfConnected()
            return true to "Đã xóa mã $label khỏi máy ${target.device.displayName}."
        }
        return false to "Không tìm thấy mã $label trên máy ${target.device.displayName}."
    }

    private fun markCentralConnected(serverUrl: String, mode: String, approved: Boolean = true) {
        val nowFormatted = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(clockMs()))
        val c = centralConfigProvider()
        _state.update {
            it.copy(
                connected = true,
                approved = approved,
                transportMode = mode,
                configuredUrl = c.serverUrl,
                discoveredLanUrl = discoveredLanServerUrl,
                activeServerUrl = serverUrl,
                deviceId = c.deviceId,
                pairingCode = c.pairingCode,
                boxName = c.boxName,
                groupName = c.groupName,
                appliedRevision = c.appliedRevision,
                lastSyncTimeText = nowFormatted,
                message = if (approved) {
                    "Đã kết nối Server Trung Tâm ($serverUrl) • Mã Box: ${c.pairingCode}"
                } else {
                    "Chờ duyệt Mã ghép nối ${c.pairingCode} trên Server Trung Tâm ($serverUrl)"
                },
            )
        }
    }

    // =========================================================================
    // 4. HTTP Sync Dự Phòng & RFC 6455 WebSocket Client (Hỗ trợ khung lớn 64-bit)
    // =========================================================================

    private fun performHttpSyncFallback(serverUrl: String): Boolean {
        val endpoint = "${serverUrl.trimEnd('/')}/api/device/sync"
        var conn: HttpURLConnection? = null
        return try {
            val bodyBytes = buildSyncPayloadJson("sync").toString().toByteArray(Charsets.UTF_8)
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }
            if (conn.responseCode == 200) {
                val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                handleSyncResponseJson(serverUrl, "HTTP", JSONObject(respText))
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun postBinaryScreenshotHttp(serverUrl: String, deviceId: String, deviceToken: String, jpegBytes: ByteArray) {
        val endpoint = "${serverUrl.trimEnd('/')}/api/device/screenshot"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                connectTimeout = 5_000
                readTimeout = 6_000
                setRequestProperty("Content-Type", "image/jpeg")
                setRequestProperty("X-Device-Id", deviceId)
                setRequestProperty("X-Device-Token", deviceToken)
                setFixedLengthStreamingMode(jpegBytes.size)
            }
            conn.outputStream.use { out ->
                out.write(jpegBytes)
                out.flush()
            }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun tryConnectWebSocket(baseServerUrl: String): WsConnectAttempt {
        var rawSocket: Socket? = null
        var finalSocket: Socket? = null
        var tcpConnected = false
        return try {
            val uri = URI(baseServerUrl.trim().trimEnd('/'))
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "http"
            val isTls = scheme == "https" || scheme == "wss"
            val host = uri.host ?: return WsConnectAttempt(null, false)
            val port = if (uri.port > 0) uri.port else if (isTls) 443 else 80
            val basePath = uri.rawPath?.trimEnd('/').orEmpty()
            val wsPath = "$basePath/ws/device"

            val sock = connectIpv4FirstTcpSocket(host, port, TCP_CONNECT_TIMEOUT_MS)
            rawSocket = sock
            tcpConnected = true

            val socket: Socket = if (isTls) {
                upgradeToVerifiedTlsSocket(sock, host, port, WS_READ_IDLE_TIMEOUT_MS)
            } else {
                sock.apply { soTimeout = WS_READ_IDLE_TIMEOUT_MS }
            }
            finalSocket = socket

            val input = BufferedInputStream(socket.getInputStream(), 32_768)
            val output = BufferedOutputStream(socket.getOutputStream(), 32_768)

            val keyBytes = ByteArray(16)
            secureRandom.nextBytes(keyBytes)
            val secKey = encodeBase64(keyBytes)
            val hostHeader = if ((isTls && port == 443) || (!isTls && port == 80)) host else "$host:$port"

            val handshakeReq = buildString {
                append("GET $wsPath HTTP/1.1\r\n")
                append("Host: $hostHeader\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $secKey\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            output.write(handshakeReq.toByteArray(Charsets.US_ASCII))
            output.flush()

            val headerBytes = ByteArrayOutputStream(512)
            while (true) {
                val b = input.read()
                if (b == -1 || headerBytes.size() > 8192) {
                    runCatching { socket.close() }
                    return WsConnectAttempt(null, tcpConnected)
                }
                headerBytes.write(b)
                val arr = headerBytes.toByteArray()
                val n = arr.size
                if (n >= 4 &&
                    arr[n - 4] == '\r'.code.toByte() &&
                    arr[n - 3] == '\n'.code.toByte() &&
                    arr[n - 2] == '\r'.code.toByte() &&
                    arr[n - 1] == '\n'.code.toByte()
                ) break
            }

            val lines = headerBytes.toString(Charsets.ISO_8859_1.name()).split("\r\n")
            if (!lines.firstOrNull().orEmpty().contains(" 101 ")) {
                runCatching { socket.close() }
                return WsConnectAttempt(null, true)
            }
            val expectedAccept = encodeBase64(
                MessageDigest.getInstance("SHA-1").digest((secKey + WS_GUID).toByteArray(Charsets.US_ASCII))
            )
            val actualAccept = lines.firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
                ?.substringAfter(':')?.trim().orEmpty()
            if (actualAccept != expectedAccept) {
                runCatching { socket.close() }
                return WsConnectAttempt(null, true)
            }

            WsConnectAttempt(CentralWsConnection(baseServerUrl, socket, input, output, secureRandom), false)
        } catch (_: Throwable) {
            runCatching { finalSocket?.close() }
            runCatching { rawSocket?.close() }
            WsConnectAttempt(null, tcpConnected)
        }
    }

    private fun connectIpv4FirstTcpSocket(host: String, port: Int, connectTimeoutMs: Int): Socket {
        val addrs = runCatching {
            InetAddress.getAllByName(host.trim()).sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrDefault(emptyList())
        if (addrs.isEmpty()) {
            return Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                connect(InetSocketAddress(host, port), connectTimeoutMs)
            }
        }
        val perTimeout = if (addrs.size > 1) (connectTimeoutMs / 2).coerceAtLeast(1_600) else connectTimeoutMs
        var lastErr: Throwable? = null
        for (addr in addrs) {
            val candidate = Socket()
            try {
                candidate.tcpNoDelay = true
                candidate.keepAlive = true
                candidate.connect(InetSocketAddress(addr, port), perTimeout)
                return candidate
            } catch (e: Throwable) {
                lastErr = e
                runCatching { candidate.close() }
            }
        }
        throw (lastErr ?: java.io.IOException("Không thể mở TCP tới $host:$port"))
    }

    private fun upgradeToVerifiedTlsSocket(rawSocket: Socket, host: String, port: Int, readTimeoutMs: Int): SSLSocket {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val isDomain = host.isNotBlank() && !host.matches(Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")) && !host.contains(':')
        val sslSocket = (sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
            soTimeout = readTimeoutMs
            val modern = (supportedProtocols ?: emptyArray()).filter { it == "TLSv1.3" || it == "TLSv1.2" }
            if (modern.isNotEmpty()) enabledProtocols = modern.toTypedArray()
            if (isDomain) {
                runCatching {
                    val params = sslParameters
                    params.serverNames = listOf(SNIHostName(host))
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    sslParameters = params
                }
                runCatching {
                    javaClass.getMethod("setHostname", String::class.java).invoke(this, host)
                }
            }
            startHandshake()
        }
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sslSocket.session)) {
            runCatching { sslSocket.close() }
            throw SSLPeerUnverifiedException("Chứng chỉ TLS không khớp tên miền máy chủ: $host")
        }
        return sslSocket
    }

    private class CentralWsConnection(
        val baseServerUrl: String,
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: BufferedOutputStream,
        private val rng: SecureRandom,
    ) {
        private val closed = AtomicBoolean(false)
        private val writeLock = Any()

        fun isClosed(): Boolean = closed.get() || socket.isClosed

        fun sendJson(obj: JSONObject): Boolean {
            if (isClosed()) return false
            return sendMaskedFrame(0x01, obj.toString().toByteArray(Charsets.UTF_8))
        }

        private fun sendMaskedFrame(opcode: Int, payload: ByteArray): Boolean {
            if (isClosed()) return false
            val maskKey = ByteArray(4)
            rng.nextBytes(maskKey)
            val len = payload.size
            synchronized(writeLock) {
                return try {
                    output.write(0x80 or (opcode and 0x0F))
                    when {
                        len < 126 -> output.write(0x80 or len)
                        len < 65536 -> {
                            output.write(0x80 or 126)
                            output.write((len ushr 8) and 0xFF)
                            output.write(len and 0xFF)
                        }
                        else -> {
                            output.write(0x80 or 127)
                            val bigLen = len.toLong()
                            for (shift in 56 downTo 0 step 8) {
                                output.write(((bigLen ushr shift) and 0xFFL).toInt())
                            }
                        }
                    }
                    output.write(maskKey)
                    val masked = ByteArray(len)
                    for (i in 0 until len) {
                        masked[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                    if (len > 0) output.write(masked)
                    output.flush()
                    true
                } catch (_: Throwable) {
                    closeQuietly()
                    false
                }
            }
        }

        fun runReadLoop(onTextJson: (JSONObject) -> Unit) {
            try {
                while (!isClosed()) {
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) break

                    val opcode = b0 and 0x0F
                    val isMasked = (b1 and 0x80) != 0
                    var payloadLen = (b1 and 0x7F).toLong()
                    if (payloadLen == 126L) {
                        val lenBytes = readExact(input, 2)
                        payloadLen = (((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)).toLong()
                    } else if (payloadLen == 127L) {
                        val lenBytes = readExact(input, 8)
                        var v = 0L
                        for (i in 0 until 8) v = (v shl 8) or (lenBytes[i].toLong() and 0xFFL)
                        payloadLen = v
                    }
                    if (payloadLen < 0L || payloadLen > 8 * 1024 * 1024L) break

                    val maskKey = if (isMasked) readExact(input, 4) else null
                    val payload = readExact(input, payloadLen.toInt())
                    if (isMasked && maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                        }
                    }

                    when (opcode) {
                        0x08 -> break
                        0x09 -> sendMaskedFrame(0x0A, payload)
                        0x01 -> runCatching { onTextJson(JSONObject(String(payload, Charsets.UTF_8))) }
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
            var offset = 0
            while (offset < count) {
                val r = stream.read(buf, offset, count - offset)
                if (r == -1) throw EOFException()
                offset += r
            }
            return buf
        }

        fun closeQuietly() {
            if (closed.getAndSet(true)) return
            runCatching { socket.close() }
        }
    }

    companion object {
        const val CATEGORY_PALUZZ_BOX = "PALUZZ_BOX"
        const val CENTRAL_BEACON_UDP_PORT = 53541
        const val DISCOVERY_MULTICAST_GROUP = "239.255.80.80"

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        private const val HEARTBEAT_INTERVAL_MS = 12_000L
        private const val SCREENSHOT_STREAM_INTERVAL_MS = 2_000L
        private const val UDP_DISCOVER_INTERVAL_MS = 15_000L
        private const val TCP_CONNECT_TIMEOUT_MS = 3_800
        private const val WS_READ_IDLE_TIMEOUT_MS = 28_000
        private const val HTTP_TIMEOUT_MS = 5_500
        private val VALID_MODE_CODES = setOf("PALUZZ", "DIEMDANH", "DONTRA")
        private val BASE64_LOOKUP = IntArray(256) { -1 }.apply {
            for (i in BASE64_CHARS.indices) this[BASE64_CHARS[i].code] = i
        }

        fun encodeBase64(data: ByteArray): String {
            if (data.isEmpty()) return ""
            val out = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                out.append(BASE64_CHARS[(triple ushr 18) and 0x3F])
                out.append(BASE64_CHARS[(triple ushr 12) and 0x3F])
                out.append(if (i + 1 < data.size) BASE64_CHARS[(triple ushr 6) and 0x3F] else '=')
                out.append(if (i + 2 < data.size) BASE64_CHARS[triple and 0x3F] else '=')
                i += 3
            }
            return out.toString()
        }

        fun decodeBase64(input: String): ByteArray {
            if (input.isBlank()) return ByteArray(0)
            val out = ByteArrayOutputStream((input.length * 3) / 4)
            var acc = 0
            var bits = 0
            for (ch in input) {
                if (ch == '=') break
                val code = ch.code
                if (code >= 256) continue
                val v = BASE64_LOOKUP[code]
                if (v < 0) continue
                acc = (acc shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((acc ushr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }
    }
}
