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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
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
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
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
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Trạng thái kết nối thời gian thực của TV Box `paluzz` với Server Trung Tâm. */
data class CentralConnectionSnapshot(
    val connected: Boolean = false,
    val approved: Boolean = true,
    val transportMode: String = "IDLE",
    val configuredUrl: String = "",
    val discoveredLanUrl: String = "",
    val activeServerUrl: String = "",
    val deviceId: String = "",
    val shortId: String = "",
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
    private val appContext: android.content.Context? = null,
    private val screenGatewayProvider: () -> RemoteScreenGateway? = { null },
    private val webConsoleProxyHandler: (suspend (method: String, path: String, query: String, rawBody: String) -> WebHttpResponse)? = null,
    private val dashboardHtmlProvider: () -> String = { "<html><body><h3>TV Box Cham Cong</h3></body></html>" },
    private val activeWebPortProvider: () -> Int = { 8080 },
    private val lanIpProvider: () -> String = { LocalWebConsoleServer.detectLanIpv4() },
    private val appVersionProvider: () -> String = { BuildConfig.VERSION_NAME },
    private val deviceModelProvider: () -> String = { "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android TV Box" } },
    private val enableUdpLanBeaconDiscovery: Boolean = true,
    private val allowLoopbackForTest: Boolean = false,
    private val enableDefaultCloudFallback: Boolean = !allowLoopbackForTest,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val running = AtomicBoolean(false)
    private val applyingServerConfig = AtomicBoolean(false)
    private val livePushScheduled = AtomicBoolean(false)
    private val pendingHttpAcks = ConcurrentLinkedQueue<JSONObject>()
    private val secureRandom = SecureRandom()
    private val wakeLockObj = Object()
    private val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startedAtMs = clockMs()
    private val triedSiblingSync = AtomicBoolean(false)

    @Volatile
    private var liveStateWatchJob: Job? = null

    @Volatile
    private var lastCriticalLiveSig: String = ""

    @Volatile
    private var lastHighFreqLiveSig: String = ""

    @Volatile
    private var serverRecommendedHeartbeatMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS

    @Volatile
    private var lastAnySyncSentAtMs: Long = 0L

    @Volatile
    private var lastSentLogsSig: String = ""

    @Volatile
    private var lastFullLogsSentAtMs: Long = 0L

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
            shortId = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getAssignedShortId(),
            pairingCode = c.pairingCode,
            boxName = c.boxName,
            groupName = c.groupName,
            appliedRevision = c.appliedRevision,
            message = if (c.serverUrl.isNotBlank()) {
                "Đang kết nối Server Trung Tâm (${c.serverUrl})..."
            } else {
                "Mã Box: ${c.pairingCode} • Tự động kết nối hệ sinh thái CMIS (LAN cmis.local / cmis.io.vn)"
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
                    "Mã Box: ${c.pairingCode} • Tự động kết nối hệ sinh thái CMIS (LAN cmis.local / cmis.io.vn)"
                },
            )
        }

        val exec = Executors.newScheduledThreadPool(2) { r ->
            Thread(r, "Paluzz-CentralClient-Timer").apply { isDaemon = true }
        }
        scheduler = exec

        if (enableUdpLanBeaconDiscovery) {
            startUdpBeaconListener(exec)
            exec.execute { syncFromLocalCardReaderSiblingIfUnconfigured() }
        }

        val worker = Thread({ runPersistentConnectionLoop() }, "Paluzz-CentralClient-WS").apply {
            isDaemon = true
            start()
        }
        wsWorkerThread = worker

        liveStateWatchJob?.cancel()
        liveStateWatchJob = asyncScope.launch {
            combine(
                attendanceEngine.state,
                appUpdateCoordinator.state,
                configRepository.configFlow,
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow,
            ) { snap, upd, cfg, a11yOn ->
                val topEv = snap.events.firstOrNull()
                val evSig = if (topEv != null) "${topEv.timeText}:${topEv.cardId}:${topEv.message.hashCode()}" else ""
                val updCode = resolveNormalizedUpdateStatus(upd)
                val permGrantedSig = appContext?.let { ctx ->
                    runCatching {
                        val ps = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(ctx)
                        "${ps.grantedMandatoryCount}/${ps.totalMandatoryCount}:${ps.isDefaultHomeLauncher}"
                    }.getOrDefault("-1")
                } ?: "-1"
                val criticalSig = "${snap.isRunning}|${snap.connectedCount}|${snap.totalDeviceCount}|${snap.isInternetOnline}|${snap.isDiscovering}|${cfg.mode.code}|${cfg.isLoggedIn}|${cfg.orgName}|$updCode|$a11yOn|$permGrantedSig"
                val highFreqSig = "${snap.totalCheckInsToday}|${snap.pendingCheckInCount}|$evSig"
                criticalSig to highFreqSig
            }.collect { (criticalSig, highFreqSig) ->
                if (!running.get() || applyingServerConfig.get()) return@collect
                val criticalChanged = criticalSig != lastCriticalLiveSig
                val highFreqChanged = highFreqSig != lastHighFreqLiveSig
                if (!criticalChanged && !highFreqChanged) return@collect
                lastCriticalLiveSig = criticalSig
                lastHighFreqLiveSig = highFreqSig
                val ws = activeWs ?: return@collect
                if (ws.isClosed()) return@collect
                if (livePushScheduled.compareAndSet(false, true)) {
                    val delayMs = if (criticalChanged) {
                        250L
                    } else {
                        // Gộp bão sự kiện chấm công giờ cao điểm (07:30 sáng): sự kiện đầu tiên lúc rảnh đẩy sau 320ms, loạt dồn dập gộp tối đa 1 gói / 2.8s
                        val elapsed = (clockMs() - lastAnySyncSentAtMs).coerceAtLeast(0L)
                        (RUSH_HOUR_COALESCE_WINDOW_MS - elapsed).coerceIn(320L, RUSH_HOUR_COALESCE_WINDOW_MS)
                    }
                    runCatching {
                        exec.schedule({
                            livePushScheduled.set(false)
                            pushImmediateStatusIfConnected()
                        }, delayMs, TimeUnit.MILLISECONDS)
                    }.onFailure { livePushScheduled.set(false) }
                }
            }
        }

        exec.scheduleWithFixedDelay({ periodicSyncTick() }, HEARTBEAT_CHECK_TICK_MS, HEARTBEAT_CHECK_TICK_MS, TimeUnit.MILLISECONDS)
        exec.scheduleWithFixedDelay({ streamScreenshotTickIfWatched() }, 1_800L, SCREENSHOT_STREAM_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { liveStateWatchJob?.cancel() }
        liveStateWatchJob = null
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

    internal fun resolveCandidateServerUrls(c: CentralClientConfig = centralConfigProvider()): List<String> {
        val set = LinkedHashSet<String>()
        val explicitUrls = CentralConfigStore.splitCandidateUrls(c.serverUrl)
        val lan = CentralConfigStore.normalizeSingleServerUrl(discoveredLanServerUrl)
        if (explicitUrls.isNotEmpty()) {
            set.addAll(explicitUrls)
            if (lan.isNotEmpty()) set.add(lan)
        } else {
            // Chế độ Zero-Touch (0 cần cài đặt): ưu tiên Server LAN (0ms) -> tự động kết nối hệ sinh thái https://cmis.io.vn
            if (lan.isNotEmpty()) set.add(lan)
            if (enableDefaultCloudFallback && !CentralConfigStore.isExplicitLanOnlyServerSetting(c.serverUrl)) {
                set.add(CentralConfigStore.DEFAULT_ECOSYSTEM_CENTRAL_URL)
            }
        }
        return set.toList()
    }

    /**
     * Đồng bộ hệ sinh thái trên cùng TV Box: nếu máy cũng đang cài ứng dụng Quẹt Thẻ `cardreader` (:8686)
     * và đã cấu hình Tên trường / Nhóm hoặc Server riêng, tự động thừa hưởng để kỹ thuật không phải nhập 2 lần.
     */
    private fun syncFromLocalCardReaderSiblingIfUnconfigured() {
        if (!triedSiblingSync.compareAndSet(false, true)) return
        val cur = centralConfigProvider()
        if (cur.serverUrl.isNotBlank() && cur.groupName.isNotBlank()) return
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://127.0.0.1:8686/api/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 450
                readTimeout = 600
            }
            if (conn.responseCode != 200) return
            val json = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val cfgObj = json.optJSONObject("config")
            val siblingUrl = CentralConfigStore.normalizeServerUrlList(cfgObj?.optString("centralServerUrl", "").orEmpty())
            val siblingGroup = cfgObj?.optString("schoolGroup", "")?.trim().orEmpty()
            val nextUrl = cur.serverUrl.ifBlank { siblingUrl }
            val nextGroup = cur.groupName.ifBlank { siblingGroup }
            if (nextUrl != cur.serverUrl || nextGroup != cur.groupName) {
                val saved = centralConfigUpdater { it.copy(serverUrl = nextUrl, groupName = nextGroup) }
                _state.update { it.copy(configuredUrl = saved.serverUrl, groupName = saved.groupName) }
                wakeWorkerNow()
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { conn?.disconnect() }
        }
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
        // Kênh dò dự phòng thứ 2 qua mDNS chuẩn (224.0.0.251:5353 hỏi cmis.local & webtong.local) xuyên Switch chặn cổng 53541
        runCatching {
            val mdnsQuery = buildMdnsCentralServerQueryPacket()
            val mdnsGroup = InetAddress.getByName(MDNS_MULTICAST_GROUP)
            sock.send(DatagramPacket(mdnsQuery, mdnsQuery.size, mdnsGroup, MDNS_UDP_PORT))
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
        val firstByte = packet.data[packet.offset].toInt() and 0xFF
        if (firstByte != '{'.code) {
            val mdnsIp = parseMdnsCentralServerIpv4(packet.data, packet.offset, packet.length) ?: return
            if (!isAllowedLanPeerIpv4(mdnsIp)) return
            val mdnsLanUrl = CentralConfigStore.normalizeSingleServerUrl("http://$mdnsIp:$DEFAULT_CENTRAL_LAN_PORT")
            if (mdnsLanUrl.isNotEmpty() && mdnsLanUrl != discoveredLanServerUrl) {
                discoveredLanServerUrl = mdnsLanUrl
                _state.update { it.copy(discoveredLanUrl = mdnsLanUrl) }
                if (activeWs?.isClosed() != false) wakeWorkerNow()
            }
            return
        }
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

    internal fun getRecommendedHeartbeatMs(): Long = serverRecommendedHeartbeatMs

    internal fun computeJitteredReconnectDelayMs(baseMs: Long, wasActiveSessionDrop: Boolean): Long {
        if (allowLoopbackForTest) return baseMs
        if (wasActiveSessionDrop) {
            return baseMs + 600L + secureRandom.nextInt(3_701).toLong()
        }
        val factorPermille = 700L + secureRandom.nextInt(601).toLong()
        return ((baseMs * factorPermille) / 1_000L).coerceAtLeast(1_200L)
    }

    private fun runPersistentConnectionLoop() {
        // Nhường 1.6s..3.2s đầu tiên lúc mới mở máy cho sóng UDP/mDNS LAN tìm Server nội bộ trước khi tự nối Cloud cmis.io.vn
        if (enableDefaultCloudFallback && enableUdpLanBeaconDiscovery && centralConfigProvider().serverUrl.isBlank()) {
            val startupWaitMs = if (allowLoopbackForTest) 1_600L else (1_600L + secureRandom.nextInt(1_601).toLong())
            waitInterruptibly(startupWaitMs)
        }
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
                    lastSentLogsSig = ""
                    failStreak = 0
                    connectedOnce = true
                    markCentralConnected(serverUrl, "WEBSOCKET")

                    lastAnySyncSentAtMs = clockMs()
                    ws.sendJson(buildSyncPayloadJson("hello", forceFullLogs = true))
                    ws.runReadLoop { incomingJson ->
                        handleServerWsMessage(serverUrl, ws, incomingJson)
                    }

                    if (activeWs === ws) activeWs = null
                    lastSentLogsSig = ""
                    ws.closeQuietly()
                    break
                } else if (attempt.tcpReachableButUpgradeRejected) {
                    if (performHttpSyncFallback(serverUrl)) {
                        failStreak = 0
                        connectedOnce = true
                        waitInterruptibly(computeJitteredReconnectDelayMs(5_000L, wasActiveSessionDrop = false))
                        break
                    }
                }
            }

            if (!running.get()) break
            if (!connectedOnce) {
                failStreak = (failStreak + 1).coerceAtMost(32)
                val firstTarget = candidates.firstOrNull().orEmpty()
                val c = centralConfigProvider()
                val baseBackoffMs = when {
                    failStreak == 1 -> 3_000L
                    failStreak == 2 -> 10_000L
                    failStreak == 3 -> 30_000L
                    failStreak == 4 -> 60_000L      // 1 phút
                    failStreak == 5 -> 120_000L     // 2 phút
                    failStreak == 6 -> 180_000L     // 3 phút
                    failStreak == 7 -> 300_000L     // 5 phút
                    failStreak == 8 -> 600_000L     // 10 phút
                    failStreak == 9 -> 900_000L     // 15 phút
                    failStreak == 10 -> 1_200_000L  // 20 phút
                    else -> 1_800_000L              // Tối đa 30 phút
                }
                val retryHint = if (baseBackoffMs >= 60_000L) "${baseBackoffMs / 60_000L} phút" else "${baseBackoffMs / 1_000L} giây"
                _state.update {
                    it.copy(
                        connected = false,
                        transportMode = "STANDBY_RETRY",
                        pairingCode = c.pairingCode,
                        message = "Server Trung Tâm tạm ngắt ($firstTarget) — TV Box vẫn trực chấm công độc lập 24/7, tự dò lại sau ~$retryHint.",
                    )
                }
                if (baseBackoffMs >= 60_000L) {
                    runCatching { sendUdpDiscoverCentralServer() }
                }
                waitInterruptibly(computeJitteredReconnectDelayMs(baseBackoffMs, wasActiveSessionDrop = false))
            } else {
                waitInterruptibly(computeJitteredReconnectDelayMs(1_500L, wasActiveSessionDrop = true))
            }
        }
    }

    private fun periodicSyncTick() {
        if (!running.get()) return
        val ws = activeWs
        if (ws != null && !ws.isClosed()) {
            val now = clockMs()
            if (pendingHttpAcks.isEmpty() && (now - lastAnySyncSentAtMs) < serverRecommendedHeartbeatMs) {
                return
            }
            lastAnySyncSentAtMs = now
            if (!ws.sendJson(buildSyncPayloadJson("sync", forceFullLogs = false))) {
                ws.closeQuietly()
                wakeWorkerNow()
            }
        }
    }

    private fun pushImmediateStatusIfConnected(forceFullLogs: Boolean = false) {
        if (!running.get()) return
        val ws = activeWs
        if (ws != null && !ws.isClosed()) {
            lastAnySyncSentAtMs = clockMs()
            ws.sendJson(buildSyncPayloadJson("sync", forceFullLogs = forceFullLogs))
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

    internal fun buildSyncPayloadJson(messageType: String, forceFullLogs: Boolean = false): JSONObject {
        val wallNow = clockMs()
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

        val recentEvents = snap.events.take(40)
        val topEv = recentEvents.firstOrNull()
        val currentLogsSig = if (topEv != null) "${recentEvents.size}:${topEv.timeText}:${topEv.cardId}:${topEv.message.hashCode()}" else "0"
        val shouldIncludeLogs =
            messageType == "hello" ||
                forceFullLogs ||
                wallNow < watchScreenUntilMs ||
                currentLogsSig != lastSentLogsSig ||
                (wallNow - lastFullLogsSentAtMs) >= FULL_LOGS_REFRESH_INTERVAL_MS

        val logsArr: JSONArray? = if (shouldIncludeLogs) {
            lastSentLogsSig = currentLogsSig
            lastFullLogsSentAtMs = wallNow
            JSONArray().apply {
                recentEvents.forEach { e ->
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
        } else {
            null
        }

        val acksArray = JSONArray()
        while (true) {
            val ack = pendingHttpAcks.poll() ?: break
            acksArray.put(ack)
        }

        val hwIdentity = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getCachedOrDefault(central.deviceId)
        val hwMac = hwIdentity.realMac.ifEmpty { detectHardwareMacAddress(central.deviceId) }
        val hwManufacturer = runCatching { Build.MANUFACTURER?.trim().orEmpty() }.getOrDefault("")
        val hwModel = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("")
        val hwAndroidVer = runCatching { Build.VERSION.RELEASE?.trim().orEmpty() }.getOrDefault("")
        val normalizedUpdateStatus = resolveNormalizedUpdateStatus(upd)
        val permSnap = appContext?.let { ctx ->
            runCatching { com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(ctx) }.getOrNull()
        }
        val isDeviceOwnerNow = appContext?.let { ctx ->
            runCatching {
                val dpm = ctx.getSystemService(android.content.Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                dpm?.isDeviceOwnerApp(ctx.packageName) == true
            }.getOrDefault(false)
        } ?: false
        val a11yNow = appContext?.let { com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(it) }
            ?: com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow.value
        val homeOsNow = appContext?.let {
            com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(it) ||
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasSiblingCmisHomeLauncher(it) ||
                isDeviceOwnerNow
        } ?: (permSnap?.isActualDefaultHomeLauncher
            ?: (com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.defaultHomeLauncherFlow.value || isDeviceOwnerNow))
        val batteryIgnoredNow = appContext?.let { com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isBatteryOptimizationIgnored(it) }
            ?: (permSnap?.isBatteryOptimizationIgnored ?: isDeviceOwnerNow)
        val homeAliasNow = appContext?.let { com.edusing.chamcongtvbox.service.TvAutoBootHelper.isTvHomeAliasEnabled(it) } ?: false
        val allPermsNow = permSnap?.allMandatoryGranted ?: (a11yNow && homeOsNow)
        val grantedPermsNow = permSnap?.grantedMandatoryCount ?: 0
        val totalPermsNow = permSnap?.totalMandatoryCount ?: 0

        val (gatewayIp, switchMac) = detectGatewayAndSwitchInfo(appContext, lanIp)
        val statusObj = JSONObject()
            .put("deviceCategory", CATEGORY_PALUZZ_BOX)
            .put("appPackage", "com.edusing.chamcongtvbox")
            .put("appBrand", "PALUZZ TV BOX")
            .put("appEditionLabel", "${cfg.mode.shortLabel} (${cfg.apiDomain.removePrefix("https://").removePrefix("http://")})")
            .put("mode", cfg.mode.code)
            .put("modeLabel", cfg.mode.shortLabel)
            .put("apiDomain", cfg.apiDomain)
            .put("mac", hwMac)
            .put("hwBoxId", hwIdentity.hwBoxId)
            .put("hwFingerprint", hwIdentity.hwFingerprint)
            .put("hwSource", hwIdentity.hwSource)
            .put("deviceModel", modelLabel)
            .put("deviceName", effectiveBoxName)
            .put("schoolGroup", effectiveGroup)
            .put("schoolId", cfg.accountId)
            .put("schoolName", cfg.orgName)
            .put("orgName", cfg.orgName)
            .put("username", cfg.username)
            .put("hasPassword", cfg.password.isNotBlank())
            .put("lanIp", lanIp)
            .put("gatewayIp", gatewayIp)
            .put("switchIp", gatewayIp)
            .put("switchMac", switchMac)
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
            .put("osUptimeSeconds", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.readOsUptimeSeconds())
            .put("deviceEpochMs", clockMs())
            .apply {
                val freeMb = runCatching {
                    val p = android.os.Environment.getDataDirectory()?.path
                    if (p.isNullOrBlank()) -1L else (android.os.StatFs(p).availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
                }.getOrDefault(-1L)
                if (freeMb >= 0L) put("freeStorageMb", freeMb)
            }
            .put("bootId", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.readKernelBootId())
            .put(
                "rebootCapability",
                appContext?.let { com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.detectRebootCapabilityMode(it) } ?: "JVM",
            )
            .put("isDeviceOwner", isDeviceOwnerNow)
            .put("accessibilityEnabled", a11yNow)
            .put("isDefaultHomeLauncher", homeOsNow)
            .put("systemHomeOsEnabled", homeOsNow)
            .put("batteryOptimizationIgnored", batteryIgnoredNow)
            .put("tvHomeAliasEnabled", homeAliasNow)
            .put("allMandatoryPermissionsGranted", allPermsNow)
            .put("grantedMandatoryPermissions", grantedPermsNow)
            .put("totalMandatoryPermissions", totalPermsNow)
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
            .put("updateStatus", normalizedUpdateStatus)
            .put("updateProgress", if (upd.isDownloadedReady) 100 else if (upd.isDownloading) 50 else 0)
            .put("updateMessage", upd.errorMessage ?: upd.statusMessage)
            .put("supportsWebConsoleTunnel", webConsoleProxyHandler != null)
            .put("fkTerminalsTotal", snap.totalDeviceCount)
            .put("fkTerminalsConnected", snap.connectedCount)
            .put("fkTerminals", terminalsArr)
            .put("autoRediscoverActive", snap.autoRediscover.active)
            .put("autoRediscoverIntervalMin", snap.autoRediscover.intervalMinutes)
            .put("autoRediscoverNextSec", snap.autoRediscover.nextProbeInSeconds)
            .put("autoRediscoverAttempts", snap.autoRediscover.consecutiveAttempts)
            .put("disconnectFreq30m", snap.autoRediscover.disconnectFrequency30m)
            .put("autoRediscoverSummary", snap.autoRediscover.summaryText)

        if (logsArr != null) {
            statusObj.put("logs", logsArr)
        }

        cachedDeviceUsersReport?.let { statusObj.put("cachedDeviceUsers", it) }

        return JSONObject().apply {
            put("type", messageType)
            put("deviceId", central.deviceId)
            put("deviceToken", central.deviceToken)
            put("pairingCode", central.pairingCode)
            put("enrollmentKey", central.enrollmentKey)
            put("mac", hwMac)
            put("hwBoxId", hwIdentity.hwBoxId)
            put("hwFingerprint", hwIdentity.hwFingerprint)
            put("hwSource", hwIdentity.hwSource)
            put("deviceModel", modelLabel)
            put(
                "hardware",
                JSONObject()
                    .put("manufacturer", hwManufacturer.ifEmpty { "Android" })
                    .put("model", hwModel.ifEmpty { modelLabel })
                    .put("androidVersion", hwAndroidVer.ifEmpty { "Android" })
                    .put("hwBoxId", hwIdentity.hwBoxId)
                    .put("hwFingerprint", hwIdentity.hwFingerprint)
                    .put("hwSource", hwIdentity.hwSource)
                    .put("rooted", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.value.isRooted)
                    .put("isDeviceOwner", isDeviceOwnerNow)
                    .put("rootChecked", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.value.checked)
                    .put("rootStatusText", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.value.shortLabel)
                    .put("accessibilityEnabled", a11yNow)
                    .put("isDefaultHomeLauncher", homeOsNow)
                    .put("systemHomeOsEnabled", homeOsNow)
                    .put("batteryOptimizationIgnored", batteryIgnoredNow)
                    .put("tvHomeAliasEnabled", homeAliasNow)
                    .put("allMandatoryPermissionsGranted", allPermsNow)
                    .put("grantedMandatoryPermissions", grantedPermsNow)
                    .put("totalMandatoryPermissions", totalPermsNow)
            )
            put("deviceCategory", CATEGORY_PALUZZ_BOX)
            put("schoolGroup", effectiveGroup)
            put("deviceName", effectiveBoxName)
            put("appliedRevision", central.appliedRevision)
            put(
                "network",
                JSONObject()
                    .put("lanIps", JSONArray().apply { if (lanIp.isNotBlank()) put(lanIp) })
                    .put("gatewayIp", gatewayIp)
                    .put("switchIp", gatewayIp)
                    .put("switchMac", switchMac)
                    .put("transport", if (snap.hasLanOrWifi) "LAN_TVBOX" else "OFFLINE")
            )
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
                val isSingleShot = msg.optBoolean("singleShot", false) || msg.optLong("watchDurationMs", 14_000L) <= 0L
                if (!isSingleShot) {
                    val dur = msg.optLong("watchDurationMs", 14_000L).coerceIn(3_000L, 60_000L)
                    watchScreenUntilMs = clockMs() + dur
                }
                runCatching { scheduler?.execute { captureAndPushScreenshotNow() } }
            }

            "stop_watch_screen" -> {
                watchScreenUntilMs = 0L
            }

            "server_endpoint_update" -> {
                val pub = CentralConfigStore.normalizeSingleServerUrl(msg.optString("publicServerUrl", ""))
                if (pub.isNotEmpty()) adoptServerPublicUrlIfAppropriate(pub)
            }

            "rotate_device_id" -> {
                val suggested = msg.optString("newDeviceId", "").trim()
                rotateClonedDeviceIdentityAndReconnect(suggested, ws)
            }

            "ping" -> {
                ws.sendJson(JSONObject().put("type", "pong").put("ts", clockMs()))
            }

            "auth_error" -> {
                val errCode = msg.optString("error", "AUTH_ERROR").trim()
                val errMsg = msg.optString("message", "Máy chủ từ chối khóa xác thực thiết bị.").trim()
                _state.update {
                    it.copy(
                        connected = false,
                        transportMode = "AUTH_ERROR",
                        message = "Server Trung Tâm từ chối kết nối ($errCode): $errMsg",
                    )
                }
                attendanceEngine.appendLog("Server Trung Tâm", "-", "Từ chối xác thực [$errCode]: $errMsg", EventSeverity.WARNING)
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

        val returnedShortId = resp.optString("shortId", "").trim()
        if (returnedShortId.isNotEmpty()) {
            com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.onServerAssignedShortId(returnedShortId)
            val cleanSid = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getAssignedShortId()
            if (cleanSid.isNotEmpty()) {
                _state.update { it.copy(shortId = cleanSid) }
            }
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

        val serverHbSec = resp.optInt("heartbeatSeconds", 0)
        if (serverHbSec in 10..120) {
            serverRecommendedHeartbeatMs = (serverHbSec * 1_000L).coerceIn(MIN_ADAPTIVE_HEARTBEAT_MS, MAX_ADAPTIVE_HEARTBEAT_MS)
        }

        val approved = resp.optBoolean("approved", true)
        if (resp.optBoolean("watchScreen", false)) {
            watchScreenUntilMs = clockMs() + 13_000L
            runCatching { scheduler?.execute { captureAndPushScreenshotNow() } }
        } else {
            watchScreenUntilMs = 0L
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
            val v2LockedHere = com.edusing.chamcongtvbox.domain.model.AppVersionComparator.isLegacyV2UpdateLocked(
                com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME,
                com.edusing.chamcongtvbox.BuildConfig.VERSION_CODE,
            )
            val nextAutoUpd = if (v2LockedHere) {
                false
            } else if (desired.has("autoInstallUpdate")) {
                desired.optBoolean("autoInstallUpdate", curCfg.autoUpdateEnabled)
            } else {
                curCfg.autoUpdateEnabled
            }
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

            if (nextUser.isNotEmpty() && effectivePass.isNotEmpty()) {
                val curBeforeSave = configRepository.getConfig()
                val stagedCfg = curBeforeSave.copy(
                    username = nextUser,
                    password = effectivePass,
                    rememberAccount = true,
                    autoStartOnBoot = true,
                    autoStartRunning = true,
                    apiDomain = customApiDomain ?: curBeforeSave.apiDomain,
                )
                if (stagedCfg != curBeforeSave) {
                    configRepository.saveConfig(stagedCfg)
                    curCfg = stagedCfg
                }
            }

            val permsReadyNow = appContext?.let {
                com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(it).allMandatoryGranted
            } ?: true

            if (!permsReadyNow && needLogin && effectivePass.isNotEmpty()) {
                attendanceEngine.appendLog(
                    "Server Trung Tâm",
                    "-",
                    "Đã lưu sẵn tài khoản $nextUser từ Web Tổng — tự đăng nhập & trực 24/7 ngay khi bật đủ quyền trên TV (bản #$rev)",
                    EventSeverity.INFO,
                )
            } else if (needLogin && effectivePass.isNotEmpty()) {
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
            } else if (permsReadyNow && connectNow && configRepository.getConfig().isLoggedIn && !attendanceEngine.state.value.isRunning) {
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
                    if (com.edusing.chamcongtvbox.domain.model.AppVersionComparator.isLegacyV2UpdateLocked(
                            com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME,
                            com.edusing.chamcongtvbox.BuildConfig.VERSION_CODE,
                        )
                    ) {
                        false to "Phiên bản v${com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME} (dòng 2.x) đã tắt cập nhật bản mới."
                    } else {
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
                }

                "update_install" -> {
                    if (com.edusing.chamcongtvbox.domain.model.AppVersionComparator.isLegacyV2UpdateLocked(
                            com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME,
                            com.edusing.chamcongtvbox.BuildConfig.VERSION_CODE,
                        )
                    ) {
                        false to "Phiên bản v${com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME} (dòng 2.x) đã tắt cập nhật bản mới."
                    } else {
                        val forceInstall = payload.optBoolean("forceInstall", false)
                        appUpdateCoordinator.downloadAndInstallNow(
                            allowInteractiveFallback = true,
                            forceInstall = forceInstall,
                            refreshLatestFirst = true,
                        )
                    }
                }

                "chamcong", "paluzz", "action", "key", "touch", "tap", "text", "ping", "refresh_info", "restart_app", "reset_app", "reboot_device", "set_system_home", "open_accessibility", "open_battery_settings", "open_app_info", "open_next_permission", "enter_kiosk", "exit_kiosk", "unlock_system_permissions", "reset_peripherals", "factory_reset_app" -> {
                    val actionName = when (cmdType) {
                        "key" -> "key"
                        "touch", "tap" -> "tap"
                        "text" -> "text"
                        "ping", "refresh_info", "restart_app", "reset_app", "reboot_device", "set_system_home", "open_accessibility", "open_battery_settings", "open_app_info", "open_next_permission", "enter_kiosk", "exit_kiosk", "unlock_system_permissions", "reset_peripherals", "factory_reset_app" -> cmdType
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

            "push_pending", "sync_offline_now", "pull_and_sync_offline" -> {
                asyncScope.launch {
                    runCatching { attendanceEngine.pullDeviceLogsAndFlushPendingNow() }
                    pushImmediateStatusIfConnected()
                }
                true to "Đang kéo dữ liệu lưu trong Máy chấm công về Box & đẩy bù toàn bộ dữ liệu Offline lên Server..."
            }

            "reconnect_all", "reload", "hard_reload" -> {
                asyncScope.launch {
                    attendanceEngine.connectAllDevices(autoResumeIfConfigured = true)
                    pushImmediateStatusIfConnected()
                }
                true to "Đang kết nối lại toàn bộ máy chấm công & đồng bộ dữ liệu..."
            }

            "relogin" -> {
                val cfg = configRepository.getConfig()
                val savedPass = cfg.password.ifBlank {
                    cfg.savedAccounts.firstOrNull { it.username.equals(cfg.username, ignoreCase = true) }?.password.orEmpty()
                }
                if (cfg.username.isBlank() || savedPass.isBlank()) {
                    false to "TV Box chưa lưu tài khoản/mật khẩu đơn vị. Hãy nạp tài khoản ở mục Cấu hình trước."
                } else {
                    val res = loginUseCase(cfg.username, savedPass, rememberAccount = true, customApiDomain = cfg.apiDomain)
                    if (res.success) {
                        asyncScope.launch {
                            attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                            pushImmediateStatusIfConnected()
                        }
                        true to "Đã đăng nhập lại tài khoản ${res.orgName.ifBlank { cfg.username }} và bật trực 24/7."
                    } else {
                        false to "Đăng nhập lại thất bại: ${res.error ?: "Sai thông tin tài khoản"}"
                    }
                }
            }

            "ping", "refresh_info" -> {
                pushImmediateStatusIfConnected()
                true to "TV Box Chấm Công đang trực tuyến thông suốt và đã đồng bộ trạng thái mới nhất."
            }

            "home" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val res = gateway.sendKey(RemoteKeyAction.HOME)
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "back" -> {
                val gateway = screenGatewayProvider() ?: return false to "Cổng điều khiển màn hình TV chưa sẵn sàng."
                val res = gateway.sendKey(RemoteKeyAction.BACK)
                scheduleImmediateScreenshotAfterInput()
                res
            }

            "restart_app", "reset_app" -> {
                val cur = configRepository.getConfig()
                if (!cur.autoStartOnBoot || !cur.autoStartRunning) {
                    configRepository.saveConfig(cur.copy(autoStartOnBoot = true, autoStartRunning = true))
                }
                attendanceEngine.appendLog("Server Trung Tâm", "-", "Nhận lệnh Reset nhanh tiến trình App & mở thẳng lại giao diện", EventSeverity.WARNING)
                val gateway = runCatching { screenGatewayProvider() }.getOrNull()
                when {
                    gateway != null -> gateway.handleSystemAction("restart_app")
                    appContext != null -> com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.requestColdAppRestart(appContext)
                    else -> true to "Đã nhận lệnh Reset nhanh ứng dụng trên TV Box Chấm Công."
                }
            }

            "reboot_device" -> {
                val lockHome = inner.optBoolean("lockSystemHome", true)
                val cur = configRepository.getConfig()
                if (!cur.autoStartOnBoot || !cur.autoStartRunning) {
                    configRepository.saveConfig(cur.copy(autoStartOnBoot = true, autoStartRunning = true))
                }
                attendanceEngine.appendLog("Server Trung Tâm", "-", "Nhận lệnh khởi động lại hệ thống TV Box & vào thẳng App", EventSeverity.WARNING)
                val gateway = runCatching { screenGatewayProvider() }.getOrNull()
                val sysAct = if (lockHome) "reboot_device" else "reboot_device_keep_home"
                when {
                    gateway != null -> gateway.handleSystemAction(sysAct)
                    appContext != null -> com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.requestRemoteSystemReboot(appContext, lockSystemHome = lockHome)
                    else -> true to "Đã nhận lệnh khởi động lại hệ thống TV Box Chấm Công & tự vào thẳng App."
                }
            }

            "set_system_home" -> {
                val enable = inner.optBoolean("enabled", true)
                val interactive = inner.optBoolean("interactive", true)
                val gateway = runCatching { screenGatewayProvider() }.getOrNull()
                val res = when {
                    appContext != null -> com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setSystemHomeKioskMode(
                        appContext,
                        enabled = enable,
                        allowInteractivePrompt = interactive,
                    )
                    gateway != null -> gateway.handleSystemAction(if (enable) "set_system_home_on" else "set_system_home_off")
                    else -> true to (if (enable) "Đã khóa App làm Giao diện Hệ thống TV Box." else "Đã mở khóa Giao diện Hệ thống TV Box.")
                }
                pushImmediateStatusIfConnected()
                res
            }

            "reset_peripherals" -> {
                attendanceEngine.stopDiscovery()
                attendanceEngine.stopAttendance()
                val cfg = configRepository.getConfig()
                val savedPass = cfg.password.ifBlank {
                    cfg.savedAccounts.firstOrNull { it.username.equals(cfg.username, ignoreCase = true) }?.password.orEmpty()
                }
                if (!cfg.isLoggedIn && cfg.username.isNotBlank() && savedPass.isNotBlank()) {
                    runCatching { loginUseCase(cfg.username, savedPass, rememberAccount = true, customApiDomain = cfg.apiDomain) }
                }
                attendanceEngine.appendLog("Server Trung Tâm", "-", "Reset kết nối toàn bộ máy chấm công Hikvision/FK & khởi động lại phiên trực 24/7", EventSeverity.INFO)
                asyncScope.launch {
                    if (configRepository.getConfig().isLoggedIn) {
                        attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                    }
                    pushImmediateStatusIfConnected()
                }
                if (configRepository.getConfig().isLoggedIn) {
                    true to "Đang khởi tạo lại toàn bộ kết nối máy chấm công Khuôn mặt/Vân tay và bật lại trực 24/7..."
                } else {
                    true to "Đã làm mới bộ quét LAN máy chấm công (TV Box chưa nạp tài khoản đơn vị)."
                }
            }

            "factory_reset_app" -> {
                attendanceEngine.stopDiscovery()
                attendanceEngine.disconnectAllAndStop()
                val cur = configRepository.getConfig()
                val resetCfg = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.buildFactoryResetPreservingCentralConfig(cur)
                configRepository.saveConfig(resetCfg)
                cachedDeviceUsersReport = null
                attendanceEngine.appendLog("Server Trung Tâm", "-", "Đã khôi phục gốc cấu hình đơn vị & máy chấm trên Box (giữ nguyên kết nối Web Tổng)", EventSeverity.WARNING)
                appContext?.let { com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.requestColdAppRestart(it, delayMs = 200L) }
                pushImmediateStatusIfConnected()
                true to "Đã xóa sạch tài khoản đơn vị & danh sách máy chấm cũ trên TV Box (vẫn giữ nguyên kết nối Web Tổng & Trợ năng)."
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

            "clear_logs", "clear_ram_soft" -> {
                attendanceEngine.clearLiveLogView()
                true to "Đã xóa nhật ký trực tiếp & làm mới bộ đệm mềm trên TV Box."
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

            "open_next_permission" -> {
                val ctx = appContext ?: return false to "Ngữ cảnh ứng dụng chưa sẵn sàng."
                val snap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(ctx)
                val next = snap.nextPending
                if (next == null) {
                    true to "TV Box đã bật đủ 100% quyền hệ thống — sẵn sàng cài từ xa!"
                } else {
                    screenGatewayProvider()?.handleSystemAction("open_app")
                    com.edusing.chamcongtvbox.service.remote.InAppWindowBridge.requestNextPermissionPrompt()
                    scheduleImmediateScreenshotAfterInput(550L)
                    true to "Đã mở bước quyền tiếp theo trên TV Box (${next.title}) — hãy bấm OK trên Điều khiển từ xa."
                }
            }

            "enter_kiosk" -> {
                com.edusing.chamcongtvbox.service.remote.InAppWindowBridge.requestKioskOverlayMode(true)
                scheduleImmediateScreenshotAfterInput(400L)
                true to "Đã chuyển màn hình TV sang chế độ Trực Kiosk 24/7 tối giản."
            }

            "exit_kiosk" -> {
                com.edusing.chamcongtvbox.service.remote.InAppWindowBridge.requestKioskOverlayMode(false)
                scheduleImmediateScreenshotAfterInput(400L)
                true to "Đã mở bảng chi tiết trên màn hình TV Box."
            }

            "open_battery_settings" -> {
                val gateway = runCatching { screenGatewayProvider() }.getOrNull()
                val res = when {
                    gateway != null -> gateway.handleSystemAction("open_battery_settings")
                    appContext != null -> com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openBatteryOptimizationSettings(appContext)
                    else -> true to "Đã gửi yêu cầu mở bảng Tắt tối ưu hóa Pin trên TV Box."
                }
                scheduleImmediateScreenshotAfterInput(500L)
                pushImmediateStatusIfConnected()
                res
            }

            "bring_to_front", "open_app", "open_settings", "open_wifi", "open_network", "open_accessibility", "open_app_info", "unlock_system_permissions", "wake_screen", "request_projection", "stop_projection" -> {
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
        val proto = DeviceProtocol.fromCode(inner.optString("protocol", "FK"))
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

    private fun resolveRedirectBaseUrl(currentBaseUrl: String, locationHeader: String?): String {
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty()) return ""
        val resolvedRaw = runCatching {
            if (loc.startsWith("http://", true) || loc.startsWith("https://", true) ||
                loc.startsWith("ws://", true) || loc.startsWith("wss://", true)
            ) loc else URI(currentBaseUrl).resolve(loc).toString()
        }.getOrDefault(loc)
        return CentralConfigStore.normalizeSingleServerUrl(resolvedRaw)
    }

    private fun performHttpSyncFallback(serverUrl: String, redirectDepth: Int = 0): Boolean {
        val endpoint = "${serverUrl.trimEnd('/')}/api/device/sync"
        var conn: HttpURLConnection? = null
        return try {
            val bodyBytes = buildSyncPayloadJson("sync").toString().toByteArray(Charsets.UTF_8)
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                configureHttpsConnection(this)
                instanceFollowRedirects = false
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
            val code = conn.responseCode
            if (code in listOf(301, 302, 307, 308) && redirectDepth < 2) {
                val nextBase = resolveRedirectBaseUrl(serverUrl, conn.getHeaderField("Location"))
                if (nextBase.isNotEmpty() && nextBase != serverUrl) {
                    runCatching { conn.disconnect() }
                    conn = null
                    return performHttpSyncFallback(nextBase, redirectDepth + 1)
                }
            }
            if (code == 200) {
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

    private fun postBinaryScreenshotHttp(
        serverUrl: String,
        deviceId: String,
        deviceToken: String,
        jpegBytes: ByteArray,
        redirectDepth: Int = 0,
    ) {
        val endpoint = "${serverUrl.trimEnd('/')}/api/device/screenshot"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                configureHttpsConnection(this)
                instanceFollowRedirects = false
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
            val code = conn.responseCode
            if (code in listOf(301, 302, 307, 308) && redirectDepth < 2) {
                val nextBase = resolveRedirectBaseUrl(serverUrl, conn.getHeaderField("Location"))
                if (nextBase.isNotEmpty() && nextBase != serverUrl) {
                    runCatching { conn.disconnect() }
                    conn = null
                    postBinaryScreenshotHttp(nextBase, deviceId, deviceToken, jpegBytes, redirectDepth + 1)
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun tryConnectWebSocket(
        baseServerUrl: String,
        redirectDepth: Int = 0,
        logicalBaseUrl: String = baseServerUrl,
    ): WsConnectAttempt {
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
            val statusLine = lines.firstOrNull().orEmpty()
            if (redirectDepth < 2 &&
                (statusLine.contains(" 301 ") || statusLine.contains(" 302 ") ||
                    statusLine.contains(" 307 ") || statusLine.contains(" 308 "))
            ) {
                val locHeader = lines.firstOrNull { it.startsWith("Location:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                runCatching { socket.close() }
                val nextBase = resolveRedirectBaseUrl(baseServerUrl, locHeader)
                if (nextBase.isNotEmpty() && nextBase != baseServerUrl) {
                    return tryConnectWebSocket(nextBase, redirectDepth + 1, logicalBaseUrl)
                }
                return WsConnectAttempt(null, true)
            }
            if (!statusLine.contains(" 101 ")) {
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

            WsConnectAttempt(CentralWsConnection(logicalBaseUrl, socket, input, output, secureRandom), false)
        } catch (_: Throwable) {
            runCatching { finalSocket?.close() }
            runCatching { rawSocket?.close() }
            WsConnectAttempt(null, tcpConnected)
        }
    }

    private fun resolveAddressesWithCmisFallback(host: String): List<InetAddress> {
        val clean = host.trim()
        if (clean.isEmpty()) return emptyList()
        val resolved = runCatching {
            InetAddress.getAllByName(clean).sortedBy { if (it is Inet4Address) 0 else 1 }
        }.getOrDefault(emptyList())
        if (resolved.isNotEmpty()) return resolved
        if (clean.equals("cmis.io.vn", ignoreCase = true) || clean.equals("www.cmis.io.vn", ignoreCase = true)) {
            return listOf(
                byteArrayOf(104.toByte(), 21.toByte(), 44.toByte(), 99.toByte()),
                byteArrayOf(172.toByte(), 67.toByte(), 198.toByte(), 135.toByte())
            ).mapNotNull { octets ->
                runCatching { InetAddress.getByAddress(clean, octets) }.getOrNull()
            }
        }
        return emptyList()
    }

    private fun connectIpv4FirstTcpSocket(host: String, port: Int, connectTimeoutMs: Int): Socket {
        val addrs = resolveAddressesWithCmisFallback(host)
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
        val sslFactory = getCompositeSslSocketFactory()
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
            val headerLen = when {
                len < 126 -> 2
                len < 65536 -> 4
                else -> 10
            }
            val frame = ByteArray(headerLen + 4 + len)
            frame[0] = (0x80 or (opcode and 0x0F)).toByte()
            when {
                len < 126 -> frame[1] = (0x80 or len).toByte()
                len < 65536 -> {
                    frame[1] = (0x80 or 126).toByte()
                    frame[2] = ((len ushr 8) and 0xFF).toByte()
                    frame[3] = (len and 0xFF).toByte()
                }
                else -> {
                    frame[1] = (0x80 or 127).toByte()
                    val bigLen = len.toLong()
                    var p = 2
                    for (shift in 56 downTo 0 step 8) {
                        frame[p++] = ((bigLen ushr shift) and 0xFFL).toByte()
                    }
                }
            }
            System.arraycopy(maskKey, 0, frame, headerLen, 4)
            val dataOffset = headerLen + 4
            val m0 = maskKey[0].toInt()
            val m1 = maskKey[1].toInt()
            val m2 = maskKey[2].toInt()
            val m3 = maskKey[3].toInt()
            var i = 0
            val fastLimit = len - 3
            while (i < fastLimit) {
                frame[dataOffset + i] = (payload[i].toInt() xor m0).toByte()
                frame[dataOffset + i + 1] = (payload[i + 1].toInt() xor m1).toByte()
                frame[dataOffset + i + 2] = (payload[i + 2].toInt() xor m2).toByte()
                frame[dataOffset + i + 3] = (payload[i + 3].toInt() xor m3).toByte()
                i += 4
            }
            while (i < len) {
                frame[dataOffset + i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                i++
            }
            synchronized(writeLock) {
                return try {
                    output.write(frame)
                    output.flush()
                    true
                } catch (_: Throwable) {
                    closeQuietly()
                    false
                }
            }
        }

        fun runReadLoop(onTextJson: (JSONObject) -> Unit) {
            var fragOpcode = 0
            val fragBuffer = ByteArrayOutputStream()
            try {
                while (!isClosed()) {
                    val b0 = input.read()
                    if (b0 == -1) break
                    val b1 = input.read()
                    if (b1 == -1) break

                    val isFin = (b0 and 0x80) != 0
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
                    if (payloadLen < 0L || payloadLen > MAX_WS_MESSAGE_BYTES) break

                    val maskKey = if (isMasked) readExact(input, 4) else null
                    val payload = readExact(input, payloadLen.toInt())
                    if (isMasked && maskKey != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                        }
                    }

                    when (opcode) {
                        0x08 -> {
                            sendMaskedFrame(0x08, ByteArray(0))
                            break
                        }
                        0x09 -> sendMaskedFrame(0x0A, payload)
                        0x0A -> Unit
                        0x01, 0x02 -> {
                            if (isFin) {
                                fragOpcode = 0
                                fragBuffer.reset()
                                if (opcode == 0x01) {
                                    runCatching { onTextJson(JSONObject(String(payload, Charsets.UTF_8))) }
                                }
                            } else {
                                fragOpcode = opcode
                                fragBuffer.reset()
                                fragBuffer.write(payload)
                            }
                        }
                        0x00 -> {
                            if (fragOpcode != 0) {
                                if (fragBuffer.size().toLong() + payload.size.toLong() > MAX_WS_MESSAGE_BYTES) break
                                fragBuffer.write(payload)
                                if (isFin) {
                                    val completedOpcode = fragOpcode
                                    val fullBytes = fragBuffer.toByteArray()
                                    fragOpcode = 0
                                    fragBuffer.reset()
                                    if (completedOpcode == 0x01) {
                                        runCatching { onTextJson(JSONObject(String(fullBytes, Charsets.UTF_8))) }
                                    }
                                }
                            }
                        }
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
        private const val HEARTBEAT_CHECK_TICK_MS = 4_000L
        private const val DEFAULT_HEARTBEAT_INTERVAL_MS = 18_000L
        private const val MIN_ADAPTIVE_HEARTBEAT_MS = 12_000L
        private const val MAX_ADAPTIVE_HEARTBEAT_MS = 48_000L
        private const val RUSH_HOUR_COALESCE_WINDOW_MS = 2_800L
        private const val FULL_LOGS_REFRESH_INTERVAL_MS = 120_000L
        private const val SCREENSHOT_STREAM_INTERVAL_MS = 2_000L
        private const val UDP_DISCOVER_INTERVAL_MS = 15_000L
        private const val TCP_CONNECT_TIMEOUT_MS = 3_800
        private const val WS_READ_IDLE_TIMEOUT_MS = 78_000
        private const val HTTP_TIMEOUT_MS = 5_500
        private const val MAX_WS_MESSAGE_BYTES = 8 * 1024 * 1024L
        private const val MDNS_MULTICAST_GROUP = "224.0.0.251"
        private const val MDNS_UDP_PORT = 5353
        private const val DEFAULT_CENTRAL_LAN_PORT = 9090
        private val ACCEPTED_CENTRAL_MDNS_HOSTS = setOf("cmis.local", "webtong.local", "serverchamcong.local")
        private val VALID_MODE_CODES = setOf("PALUZZ", "DIEMDANH", "DONTRA")

        private const val ISRG_ROOT_X1_PEM =
            "-----BEGIN CERTIFICATE-----\n" +
                "MIIFazCCA1OgAwIBAgIRAIIQz7DSQONZRGPgu2OCiwAwDQYJKoZIhvcNAQELBQAw\n" +
                "TzELMAkGA1UEBhMCVVMxKTAnBgNVBAoTIEludGVybmV0IFNlY3VyaXR5IFJlc2Vh\n" +
                "cmNoIEdyb3VwMRUwEwYDVQQDEwxJU1JHIFJvb3QgWDEwHhcNMTUwNjA0MTEwNDM4\n" +
                "WhcNMzUwNjA0MTEwNDM4WjBPMQswCQYDVQQGEwJVUzEpMCcGA1UEChMgSW50ZXJu\n" +
                "ZXQgU2VjdXJpdHkgUmVzZWFyY2ggR3JvdXAxFTATBgNVBAMTDElTUkcgUm9vdCBY\n" +
                "MTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAK3oJHP0FDfzm54rVygc\n" +
                "h77ct984kIxuPOZXoHj3dcKi/vVqbvYATyjb3miGbESTtrFj/RQSa78f0uoxmyF+\n" +
                "0TM8ukj13Xnfs7j/EvEhmkvBioZxaUpmZmyPfjxwv60pIgbz5MDmgK7iS4+3mX6U\n" +
                "A5/TR5d8mUgjU+g4rk8Kb4Mu0UlXjIB0ttov0DiNewNwIRt18jA8+o+u3dpjq+sW\n" +
                "T8KOEUt+zwvo/7V3LvSye0rgTBIlDHCNAymg4VMk7BPZ7hm/ELNKjD+Jo2FR3qyH\n" +
                "B5T0Y3HsLuJvW5iB4YlcNHlsdu87kGJ55tukmi8mxdAQ4Q7e2RCOFvu396j3x+UC\n" +
                "B5iPNgiV5+I3lg02dZ77DnKxHZu8A/lJBdiB3QW0KtZB6awBdpUKD9jf1b0SHzUv\n" +
                "KBds0pjBqAlkd25HN7rOrFleaJ1/ctaJxQZBKT5ZPt0m9STJEadao0xAH0ahmbWn\n" +
                "OlFuhjuefXKnEgV4We0+UXgVCwOPjdAvBbI+e0ocS3MFEvzG6uBQE3xDk3SzynTn\n" +
                "jh8BCNAw1FtxNrQHusEwMFxIt4I7mKZ9YIqioymCzLq9gwQbooMDQaHWBfEbwrbw\n" +
                "qHyGO0aoSCqI3Haadr8faqU9GY/rOPNk3sgrDQoo//fb4hVC1CLQJ13hef4Y53CI\n" +
                "rU7m2Ys6xt0nUW7/vGT1M0NPAgMBAAGjQjBAMA4GA1UdDwEB/wQEAwIBBjAPBgNV\n" +
                "HRMBAf8EBTADAQH/MB0GA1UdDgQWBBR5tFnme7bl5AFzgAiIyBpY9umbbjANBgkq\n" +
                "hkiG9w0BAQsFAAOCAgEAVR9YqbyyqFDQDLHYGmkgJykIrGF1XIpu+ILlaS/V9lZL\n" +
                "ubhzEFnTIZd+50xx+7LSYK05qAvqFyFWhfFQDlnrzuBZ6brJFe+GnY+EgPbk6ZGQ\n" +
                "3BebYhtF8GaV0nxvwuo77x/Py9auJ/GpsMiu/X1+mvoiBOv/2X/qkSsisRcOj/KK\n" +
                "NFtY2PwByVS5uCbMiogziUwthDyC3+6WVwW6LLv3xLfHTjuCvjHIInNzktHCgKQ5\n" +
                "ORAzI4JMPJ+GslWYHb4phowim57iaztXOoJwTdwJx4nLCgdNbOhdjsnvzqvHu7Ur\n" +
                "TkXWStAmzOVyyghqpZXjFaH3pO3JLF+l+/+sKAIuvtd7u+Nxe5AW0wdeRlN8NwdC\n" +
                "jNPElpzVmbUq4JUagEiuTDkHzsxHpFKVK7q4+63SM1N95R1NbdWhscdCb+ZAJzVc\n" +
                "oyi3B43njTOQ5yOf+1CceWxG1bQVs5ZufpsMljq4Ui0/1lvh+wjChP4kqKOJ2qxq\n" +
                "4RgqsahDYVvTH9w7jXbyLeiNdd8XM2w9U/t7y0Ff/9yi0GE44Za4rF2LN9d11TPA\n" +
                "mRGunUHBcnWEvgJBQl9nJEiU0Zsnvgc/ubhPgXRR4Xq37Z0j4r7g1SgEEzwxA57d\n" +
                "emyPxgcYxn/eR44/KJ4EBs+lVDR3veyJm+kXQ99b21/+jh5Xos1AnX5iItreGCc=\n" +
                "-----END CERTIFICATE-----"

        private val compositeSslSocketFactory: SSLSocketFactory?
            get() = com.edusing.chamcongtvbox.data.remote.HttpClientFactory.compositeTlsBundle?.first

        internal fun getCompositeSslSocketFactory(): SSLSocketFactory =
            compositeSslSocketFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)

        internal fun configureHttpsConnection(conn: HttpURLConnection) {
            if (conn is HttpsURLConnection) {
                compositeSslSocketFactory?.let { conn.sslSocketFactory = it }
            }
        }

        internal fun resolveNormalizedUpdateStatus(upd: com.edusing.chamcongtvbox.domain.model.UpdateStateSnapshot): String = when {
            upd.errorMessage != null -> "ERROR"
            upd.isInstalling -> "INSTALLING"
            upd.isDownloading -> "DOWNLOADING"
            upd.isChecking -> "CHECKING"
            upd.isDownloadedReady -> "READY_TO_INSTALL"
            upd.availableRelease != null -> "UPDATE_AVAILABLE"
            upd.statusMessage.isNotBlank() -> "UP_TO_DATE"
            else -> "IDLE"
        }

        internal fun detectHardwareMacAddress(fallbackId: String = ""): String {
            for (path in listOf("/sys/class/net/eth0/address", "/sys/class/net/wlan0/address")) {
                val mac = runCatching {
                    val f = File(path)
                    if (f.isFile && f.canRead()) normalizeValidMac(f.readText()) else ""
                }.getOrDefault("")
                if (mac.isNotEmpty()) return mac
            }
            val nifMac = runCatching {
                val list = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = mutableListOf<Pair<Int, String>>()
                for (nif in list) {
                    val name = nif.name.orEmpty().lowercase(Locale.ROOT)
                    if (name.startsWith("lo") || name.startsWith("tun") || name.startsWith("dummy")) continue
                    val hw = runCatching { nif.hardwareAddress }.getOrNull() ?: continue
                    if (hw.size != 6) continue
                    val valid = normalizeValidMac(hw.joinToString(":") { "%02X".format(it) })
                    if (valid.isNotEmpty()) {
                        val rank = when {
                            name.startsWith("eth") || name.startsWith("en") -> 0
                            name.startsWith("wlan") -> 1
                            else -> 2
                        }
                        candidates.add(rank to valid)
                    }
                }
                candidates.minByOrNull { it.first }?.second.orEmpty()
            }.getOrDefault("")
            if (nifMac.isNotEmpty()) return nifMac

            val seed = fallbackId.trim().ifEmpty { "paluzz-box" }
            return runCatching {
                val d = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
                "02:FA:%02X:%02X:%02X:%02X".format(d[0].toInt() and 0xFF, d[1].toInt() and 0xFF, d[2].toInt() and 0xFF, d[3].toInt() and 0xFF)
            }.getOrDefault("02:FA:00:00:00:01")
        }

        private fun normalizeValidMac(raw: String): String {
            val clean = raw.trim().uppercase(Locale.ROOT).replace('-', ':')
            if (!clean.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$"))) return ""
            if (clean == "02:00:00:00:00:00" || clean == "00:00:00:00:00:00" || clean == "FF:FF:FF:FF:FF:FF") return ""
            return clean
        }

        internal fun buildMdnsCentralServerQueryPacket(txId: Int = 0x505A): ByteArray {
            val out = ByteArrayOutputStream(64)
            fun writeU16(v: Int) {
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
            fun writeQName(fqdn: String) {
                for (label in fqdn.split('.')) {
                    if (label.isEmpty()) continue
                    val b = label.toByteArray(Charsets.UTF_8)
                    out.write(b.size and 0x3F)
                    out.write(b)
                }
                out.write(0)
            }
            writeU16(txId and 0xFFFF)
            writeU16(0x0000)
            writeU16(2)
            writeU16(0)
            writeU16(0)
            writeU16(0)
            for (host in listOf("cmis.local", "webtong.local")) {
                writeQName(host)
                writeU16(1)
                writeU16(0x8001)
            }
            return out.toByteArray()
        }

        internal fun parseMdnsCentralServerIpv4(data: ByteArray, offset: Int, length: Int): String? {
            if (length < 24 || offset < 0 || offset + length > data.size) return null
            val end = offset + length
            fun u16(pos: Int): Int = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)

            val flags = u16(offset + 2)
            if ((flags and 0x8000) == 0 || (flags and 0x000F) != 0) return null
            val qdCount = u16(offset + 4)
            val anCount = u16(offset + 6)
            if (anCount !in 1..24 || qdCount !in 0..24) return null

            fun readName(startPos: Int): Pair<String, Int>? {
                val labels = mutableListOf<String>()
                var p = startPos
                var nextPos = -1
                var jumps = 0
                while (p < end && jumps < 12) {
                    val len = data[p].toInt() and 0xFF
                    if (len == 0) {
                        if (nextPos < 0) nextPos = p + 1
                        return labels.joinToString(".").lowercase(Locale.ROOT) to nextPos
                    }
                    if ((len and 0xC0) == 0xC0) {
                        if (p + 1 >= end) return null
                        if (nextPos < 0) nextPos = p + 2
                        val ptr = offset + (((len and 0x3F) shl 8) or (data[p + 1].toInt() and 0xFF))
                        if (ptr < offset || ptr >= end) return null
                        p = ptr
                        jumps++
                        continue
                    }
                    if ((len and 0xC0) != 0 || p + 1 + len > end) return null
                    labels.add(String(data, p + 1, len, Charsets.UTF_8))
                    p += 1 + len
                }
                return null
            }

            var pos = offset + 12
            for (q in 0 until qdCount) {
                val (_, afterName) = readName(pos) ?: return null
                if (afterName + 4 > end) return null
                pos = afterName + 4
            }
            for (a in 0 until anCount) {
                val (rrName, afterName) = readName(pos) ?: return null
                if (afterName + 10 > end) return null
                val rrType = u16(afterName)
                val rdLen = u16(afterName + 8)
                val rdataPos = afterName + 10
                if (rdataPos + rdLen > end) return null
                if (rrType == 1 && rdLen == 4 && rrName in ACCEPTED_CENTRAL_MDNS_HOSTS) {
                    val b0 = data[rdataPos].toInt() and 0xFF
                    val b1 = data[rdataPos + 1].toInt() and 0xFF
                    val b2 = data[rdataPos + 2].toInt() and 0xFF
                    val b3 = data[rdataPos + 3].toInt() and 0xFF
                    return "$b0.$b1.$b2.$b3"
                }
                pos = rdataPos + rdLen
            }
            return null
        }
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

        internal fun isPrivateLanIpv4(ip: String): Boolean {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return false
            val b0 = parts[0].toIntOrNull() ?: return false
            val b1 = parts[1].toIntOrNull() ?: return false
            val b2 = parts[2].toIntOrNull() ?: return false
            val b3 = parts[3].toIntOrNull() ?: return false
            if (b0 !in 1..223 || b1 !in 0..255 || b2 !in 0..255 || b3 !in 0..255) return false
            return b0 == 10 || (b0 == 192 && b1 == 168) || (b0 == 172 && b1 in 16..31)
        }

        internal fun parseProcNetRouteDefaultGateway(lines: Iterable<String>): String {
            for (raw in lines) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("Iface", ignoreCase = true)) continue
                val cols = trimmed.split(Regex("\\s+"))
                if (cols.size < 3) continue
                val destHex = cols[1]
                val gwHex = cols[2]
                if (destHex == "00000000" && gwHex.length == 8 && gwHex != "00000000") {
                    val gwLong = gwHex.toLongOrNull(16) ?: continue
                    val b0 = (gwLong and 0xFFL)
                    val b1 = ((gwLong ushr 8) and 0xFFL)
                    val b2 = ((gwLong ushr 16) and 0xFFL)
                    val b3 = ((gwLong ushr 24) and 0xFFL)
                    val ip = "$b0.$b1.$b2.$b3"
                    if (isPrivateLanIpv4(ip)) return ip
                }
            }
            return ""
        }

        internal fun parseProcNetArpMacForIp(lines: Iterable<String>, targetIp: String): String {
            val cleanTarget = targetIp.trim()
            if (cleanTarget.isEmpty()) return ""
            for (raw in lines) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("IP", ignoreCase = true)) continue
                val cols = trimmed.split(Regex("\\s+"))
                if (cols.size >= 4 && cols[0] == cleanTarget) {
                    val flagsHex = cols[2].trim().lowercase(Locale.ROOT)
                    if (flagsHex == "0x0" || flagsHex == "0") continue
                    val clean = cols[3].trim().uppercase(Locale.ROOT).replace('-', ':')
                    if (clean.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")) &&
                        clean != "00:00:00:00:00:00" && clean != "02:00:00:00:00:00" && clean != "FF:FF:FF:FF:FF:FF"
                    ) {
                        val firstOctet = clean.substring(0, 2).toIntOrNull(16) ?: continue
                        if ((firstOctet and 0x01) == 0) {
                            return clean
                        }
                    }
                }
            }
            return ""
        }

        internal fun inferSubnetGatewayIp(lanIp: String): String {
            val trimmed = lanIp.trim()
            if (!isPrivateLanIpv4(trimmed)) return ""
            val parts = trimmed.split('.').map { it.toIntOrNull() ?: return "" }
            val cand = if (parts[3] == 1) "${parts[0]}.${parts[1]}.${parts[2]}.254" else "${parts[0]}.${parts[1]}.${parts[2]}.1"
            return if (cand != "${parts[0]}.${parts[1]}.${parts[2]}.${parts[3]}") cand else ""
        }

        internal fun detectGatewayAndSwitchInfo(context: android.content.Context?, primaryLanIp: String): Pair<String, String> {
            var gw = ""
            if (context != null) {
                runCatching {
                    val cm = context.applicationContext.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                    val active = cm?.activeNetwork
                    val lp = if (active != null) cm.getLinkProperties(active) else null
                    if (lp != null) {
                        for (route in lp.routes) {
                            val gwAddr = route.gateway
                            if (route.isDefaultRoute && gwAddr is Inet4Address) {
                                val host = gwAddr.hostAddress.orEmpty()
                                if (isPrivateLanIpv4(host)) {
                                    gw = host
                                    break
                                }
                            }
                        }
                    }
                }
            }
            if (gw.isEmpty()) {
                runCatching {
                    val routeFile = File("/proc/net/route")
                    if (routeFile.isFile && routeFile.canRead()) {
                        gw = parseProcNetRouteDefaultGateway(routeFile.readLines())
                    }
                }
            }
            if (gw.isEmpty() && primaryLanIp.isNotEmpty()) {
                gw = inferSubnetGatewayIp(primaryLanIp)
            }
            var swMac = ""
            if (gw.isNotEmpty()) {
                runCatching {
                    val arpFile = File("/proc/net/arp")
                    if (arpFile.isFile && arpFile.canRead()) {
                        swMac = parseProcNetArpMacForIp(arpFile.readLines(), gw)
                    }
                }
            }
            return gw to swMac
        }
    }
}
