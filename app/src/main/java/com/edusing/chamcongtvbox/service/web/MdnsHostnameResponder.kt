package com.edusing.chamcongtvbox.service.web

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.StandardSocketOptions

/**
 * Bộ phản hồi mDNS (`224.0.0.251:5353`) đa giao diện giúp mọi thiết bị cùng mạng Wi-Fi/LAN truy cập cố định
 * **`http://chamcong.local:8080`** bất kể Router cấp dải IP nào (`192.168.1.x`, `192.168.3.x`, `10.x.x.x`...):
 * - Bật đồng thời `SO_REUSEADDR` + `SO_REUSEPORT` mức kernel để chia sẻ cổng UDP `5353` không xung đột với `mdnsd` của Android 12–15.
 * - Tự khớp đúng IP cùng dải subnet với máy đang truy vấn (hỗ trợ TV Box cắm song song cả dây LAN lẫn Wi-Fi khác dải).
 * - Phát gói `Cache-Flush` định kỳ trên từng card mạng để tự xoá cache IP cũ ngay khi đổi Router.
 */
internal class MdnsHostnameResponder(
    private val context: Context,
    private val hostsProvider: () -> List<String> = { listOf(DEFAULT_HOSTNAME) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile
    private var socket: MulticastSocket? = null
    private var listenJob: Job? = null
    private var announceLoopJob: Job? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val mdnsGroup: InetAddress by lazy { InetAddress.getByName(MDNS_GROUP_IP) }
    private val currentHostnames: List<String>
        get() = hostsProvider().map { it.trim() }.filter { it.isNotEmpty() }.distinct().ifEmpty { listOf(DEFAULT_HOSTNAME) }

    fun start(httpPort: Int) {
        if (listenJob?.isActive == true) return
        acquireMulticastLock()
        listenJob = scope.launch {
            var ms: MulticastSocket? = null
            while (isActive && ms == null) {
                ms = openAndJoinSocket()
                if (ms == null) delay(2_000L)
            }
            if (ms == null) return@launch
            socket = ms
            registerNsdService(httpPort)
            announceNow(ms)
            startPeriodicAnnounce(ms)

            val buf = ByteArray(2_048)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && !ms.isClosed) {
                try {
                    pkt.length = buf.size
                    ms.receive(pkt)
                    handleIncomingPacket(ms, pkt)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    if (!isActive || ms.isClosed) break
                }
            }
        }
    }

    /** Gọi lại ngay khi Wi-Fi/LAN vừa đổi dải IP để tham gia lại multicast và ép trình duyệt xoá cache IP cũ. */
    fun refreshNetwork() {
        scope.launch {
            val ms = socket ?: return@launch
            if (ms.isClosed) return@launch
            joinActiveLanInterfaces(ms)
            announceNow(ms)
        }
    }

    fun stop() {
        announceLoopJob?.cancel(); announceLoopJob = null
        listenJob?.cancel(); listenJob = null
        runCatching { socket?.close() }; socket = null
        unregisterNsdService()
        releaseMulticastLock()
        scope.cancel()
    }

    private fun startPeriodicAnnounce(ms: MulticastSocket) {
        announceLoopJob?.cancel()
        announceLoopJob = scope.launch {
            var lastSig = endpointSignature()
            var ticks = 0
            while (isActive && !ms.isClosed) {
                delay(WATCH_INTERVAL_MS)
                ticks++
                val curSig = endpointSignature()
                if (curSig != lastSig || ticks >= ANNOUNCE_EVERY_TICKS) {
                    lastSig = curSig; ticks = 0
                    if (curSig.isNotEmpty()) { joinActiveLanInterfaces(ms); announceNow(ms) }
                }
            }
        }
    }

    private fun endpointSignature(): String =
        LocalWebConsoleServer.listLanEndpoints().joinToString(",") { "${it.iface.name}:${it.address.hostAddress}/${it.prefixLength}" }

    private fun handleIncomingPacket(ms: MulticastSocket, pkt: DatagramPacket) {
        val hosts = currentHostnames
        val query = MdnsPacketCodec.parseMatchingQuery(pkt.data, pkt.length, hosts) ?: return
        val endpoints = LocalWebConsoleServer.listLanEndpoints()
        if (endpoints.isEmpty()) return

        val peerIpv4 = (pkt.address as? Inet4Address)?.address
        val matchedEndpoint = if (peerIpv4 != null) {
            endpoints.firstOrNull { LocalWebConsoleServer.isSameIpv4Subnet(it.address.address, peerIpv4, it.prefixLength) }
        } else null
        val chosen = matchedEndpoint ?: endpoints.first()
        val ipBytes = chosen.address.address

        val isLegacyUnicast = pkt.port != MDNS_PORT
        val reply = MdnsPacketCodec.buildARecordResponse(
            host = query.matchedHost, ipv4Bytes = ipBytes,
            txId = if (isLegacyUnicast) query.txId else 0,
            cacheFlush = !isLegacyUnicast, ttlSeconds = RECORD_TTL_SEC,
        )
        // Luôn gửi thêm bản unicast thẳng về máy vừa hỏi để vượt qua bộ lọc Multicast của một số Router Wi-Fi
        runCatching { ms.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port)) }
        if (!isLegacyUnicast) {
            synchronized(ms) {
                runCatching { ms.networkInterface = chosen.iface }
                runCatching { ms.send(DatagramPacket(reply, reply.size, mdnsGroup, MDNS_PORT)) }
            }
        }
    }

    private suspend fun announceNow(ms: MulticastSocket) {
        val endpoints = LocalWebConsoleServer.listLanEndpoints()
        if (endpoints.isEmpty()) return
        val hosts = currentHostnames
        repeat(2) { round ->
            for (ep in endpoints) {
                for (host in hosts) {
                    val packet = MdnsPacketCodec.buildARecordResponse(
                        host = host, ipv4Bytes = ep.address.address,
                        txId = 0, cacheFlush = true, ttlSeconds = RECORD_TTL_SEC,
                    )
                    synchronized(ms) {
                        runCatching { ms.networkInterface = ep.iface }
                        runCatching { ms.send(DatagramPacket(packet, packet.size, mdnsGroup, MDNS_PORT)) }
                    }
                }
            }
            if (round == 0) delay(750L)
        }
    }

    private fun openAndJoinSocket(): MulticastSocket? {
        val viaReusePort = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true; enableKernelReusePort(this)
                bind(InetSocketAddress(MDNS_PORT))
                timeToLive = 255; joinActiveLanInterfaces(this)
            }
        }.getOrNull()
        if (viaReusePort != null) return viaReusePort
        return runCatching {
            MulticastSocket(MDNS_PORT).apply { reuseAddress = true; timeToLive = 255; joinActiveLanInterfaces(this) }
        }.getOrNull()
    }

    private fun enableKernelReusePort(ms: MulticastSocket) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { ms.setOption(StandardSocketOptions.SO_REUSEPORT, true) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                ParcelFileDescriptor.fromDatagramSocket(ms)?.use { pfd ->
                    Os.setsockoptInt(pfd.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1)
                    Os.setsockoptInt(pfd.fileDescriptor, OsConstants.SOL_SOCKET, LINUX_SO_REUSEPORT, 1)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun joinActiveLanInterfaces(ms: MulticastSocket) {
        val groupSock = InetSocketAddress(mdnsGroup, MDNS_PORT)
        var joinedAny = false
        val endpoints = LocalWebConsoleServer.listLanEndpoints()
        for (iface in endpoints.map { it.iface }.distinctBy { it.name }) {
            if (!isEligibleMulticastInterface(iface)) continue
            if (runCatching { ms.joinGroup(groupSock, iface); true }.getOrDefault(false)) joinedAny = true
        }
        if (!joinedAny) runCatching { ms.joinGroup(mdnsGroup) }
    }

    private fun isEligibleMulticastInterface(iface: NetworkInterface): Boolean =
        runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual && iface.supportsMulticast() }.getOrDefault(false)

    private fun registerNsdService(port: Int) = runCatching {
        if (nsdListener != null) return@runCatching
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return@runCatching
        val info = NsdServiceInfo().apply { serviceName = "ChamCong-TVBox"; serviceType = "_http._tcp."; setPort(port) }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        nsdListener = listener
    }

    private fun unregisterNsdService() = runCatching {
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        nsdListener?.let { nsd?.unregisterService(it) }; nsdListener = null
    }

    private fun acquireMulticastLock() = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wm?.createMulticastLock("AppTVBox::MdnsLock")?.apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseMulticastLock() = runCatching {
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    companion object {
        const val DEFAULT_HOSTNAME = "chamcong.local"
        private const val MDNS_GROUP_IP = "224.0.0.251"
        private const val MDNS_PORT = 5353
        private const val LINUX_SO_REUSEPORT = 15
        private const val RECORD_TTL_SEC = 45
        private const val WATCH_INTERVAL_MS = 5_000L
        private const val ANNOUNCE_EVERY_TICKS = 6
    }
}
