package com.edusing.chamcongtvbox.domain.usecase

import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.model.IpSuggestion
import com.edusing.chamcongtvbox.domain.model.LanHostInfo
import com.edusing.chamcongtvbox.domain.model.SubnetInfo
import com.edusing.chamcongtvbox.domain.protocol.FkDeviceGateway
import com.edusing.chamcongtvbox.domain.repository.LanDiscoveryRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Quét máy chấm công FK cổng `5005` trong mạng LAN theo thuật toán chuẩn `v2.11.0` / `v1.6.0`:
 * 1. Tắt hoàn toàn quét ngầm Hikvision (`discoverHikvisionSadp`, `sweepHikvisionSubnet` cổng 80/443, `probeHikvisionHost`).
 * 2. Quét Ping ICMP an toàn + bắt tay `FKViaDev` thật (`timeoutMs = 2_000`, kèm fallback `useUdp = true` nếu TCP từ chối).
 * 3. Nếu mạng chặn Ping (0 máy FK từ Ping): tự động dò trực tiếp `FKViaDev` cổng `5005` (`timeoutMs = 1_400`, `concurrency = 24`, kèm fallback UDP).
 */
class ScanLanDevicesUseCase(
    private val lanDiscoveryRepository: LanDiscoveryRepository,
    private val deviceGateway: FkDeviceGateway? = null,
) {
    suspend fun detectSubnet(): SubnetInfo? = lanDiscoveryRepository.detectActiveSubnet()

    suspend fun detectSubnets(preferredIps: Set<String> = emptySet()): List<SubnetInfo> =
        lanDiscoveryRepository.detectActiveSubnets(preferredIps)

    suspend fun detectRoutableExtraPrefixes(
        localSubnets: List<SubnetInfo>,
        knownIps: Set<String> = emptySet(),
    ): List<String> = lanDiscoveryRepository.detectRoutableExtraPrefixes(localSubnets, knownIps)

    suspend operator fun invoke(
        configuredIps: Set<String>,
        port: Int = DeviceConfig.DEFAULT_PORT,
        customPrefix: String? = null,
        machineNo: Int = DeviceConfig.DEFAULT_MACHINE_NO,
        password: Int = DeviceConfig.DEFAULT_PASSWORD,
        license: Int = DeviceConfig.DEFAULT_LICENSE,
        useUdp: Boolean = false,
        hikvisionPort: Int = DeviceConfig.DEFAULT_HIK_PORT,
        onQuickResults: (List<LanHostInfo>) -> Unit = {},
        onProgress: (scanned: Int, total: Int) -> Unit = { _, _ -> },
    ): List<LanHostInfo> = coroutineScope {
        val gateway = deviceGateway
        val fkPort = if (port == hikvisionPort || port == DeviceConfig.DEFAULT_HIK_HTTPS_PORT) {
            DeviceConfig.DEFAULT_PORT
        } else port
        val activeSubnets = lanDiscoveryRepository.detectActiveSubnets(configuredIps)
        val cleanCustom = customPrefix?.trim()?.trimEnd('.')?.takeIf { it.isNotBlank() }
        val sweepPrefixes = if (cleanCustom != null) {
            listOf(cleanCustom to activeSubnets.firstOrNull { it.prefix == cleanCustom }?.localIp)
        } else {
            activeSubnets.map { it.prefix to it.localIp }
        }

        val pingHosts = lanDiscoveryRepository.scanLanHosts(configuredIps, fkPort, cleanCustom, onProgress)
        if (gateway == null) {
            return@coroutineScope sortHosts(pingHosts)
        }

        val mergedByIp = LinkedHashMap<String, LanHostInfo>()
        val quickFound = java.util.Collections.synchronizedList(mutableListOf<LanHostInfo>())
        val pingSemaphore = Semaphore(DiscoverDevicesUseCase.PING_VERIFY_CONCURRENCY)

        val verifiedFromPing = pingHosts.map { host ->
            async {
                pingSemaphore.withPermit {
                    val matched = tryConnectFkWithUdpFallback(
                        gateway = gateway,
                        ip = host.ip,
                        fkPort = fkPort,
                        machineNo = machineNo,
                        password = password,
                        license = license,
                        useUdp = useUdp,
                        timeoutMs = DiscoverDevicesUseCase.SAVED_DEVICE_VERIFY_TIMEOUT_MS,
                        alwaysTryUdpFallback = true,
                    )
                    if (matched != null) {
                        val (profile, viaUdp) = matched
                        val udpNote = if (viaUdp && !useUdp) " • UDP" else ""
                        val foundHost = host.copy(
                            port = fkPort,
                            isFkTerminal = true,
                            detectedProtocol = DeviceProtocol.FK,
                            modelHint = "Máy chấm công ($profile)",
                            note = if (host.alreadyConfigured) "Máy chấm công ($profile$udpNote) • Đã lưu" else "Máy chấm công ($profile$udpNote)",
                        )
                        quickFound.add(foundHost)
                        onQuickResults(sortHosts(quickFound.toList()))
                        foundHost
                    } else host
                }
            }
        }.awaitAll()

        verifiedFromPing.forEach { mergedByIp[it.ip] = it }

        // Dự phòng chuẩn v2.11.0 khi mạng chặn ICMP: dò bắt tay FKViaDev thật trực tiếp (timeoutMs = 1_400, concurrency = 24)
        val hasAnyFkTerminal = mergedByIp.values.any { it.isFkTerminal }
        if (!hasAnyFkTerminal && sweepPrefixes.isNotEmpty()) {
            val directSemaphore = Semaphore(DiscoverDevicesUseCase.DIRECT_FALLBACK_CONCURRENCY)
            val checkedPingIps = mergedByIp.keys.toSet()
            for ((prefix, localIp) in sweepPrefixes) {
                val candidates = (1..254).map { "$prefix.$it" }.filter { it != localIp && it !in checkedPingIps }
                if (candidates.isEmpty()) continue
                val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
                val total = candidates.size
                val directFound = candidates.map { ip ->
                    async {
                        val foundHost = directSemaphore.withPermit {
                            val matched = tryConnectFkWithUdpFallback(
                                gateway = gateway,
                                ip = ip,
                                fkPort = fkPort,
                                machineNo = machineNo,
                                password = password,
                                license = license,
                                useUdp = useUdp,
                                timeoutMs = DiscoverDevicesUseCase.DIRECT_FALLBACK_TIMEOUT_MS,
                                alwaysTryUdpFallback = false,
                            )
                            if (matched != null) {
                                val (profile, viaUdp) = matched
                                val already = ip in configuredIps
                                val udpNote = if (viaUdp && !useUdp) " • UDP" else ""
                                val h = LanHostInfo(
                                    ip = ip,
                                    port = fkPort,
                                    reachableByPing = false,
                                    alreadyConfigured = already,
                                    isFkTerminal = true,
                                    detectedProtocol = DeviceProtocol.FK,
                                    modelHint = "Máy chấm công ($profile)",
                                    note = if (already) "Máy chấm công ($profile$udpNote) • Đã lưu" else "Máy chấm công ($profile$udpNote)",
                                )
                                quickFound.add(h)
                                onQuickResults(sortHosts(quickFound.toList()))
                                h
                            } else null
                        }
                        val done = doneCount.incrementAndGet()
                        if (foundHost != null || done % 16 == 0 || done == total) {
                            onProgress(done, total)
                        }
                        foundHost
                    }
                }.awaitAll().filterNotNull()

                directFound.forEach { mergedByIp[it.ip] = it }
                if (directFound.isNotEmpty()) break
            }
        }

        sortHosts(mergedByIp.values)
    }

    private suspend fun tryConnectFkWithUdpFallback(
        gateway: FkDeviceGateway,
        ip: String,
        fkPort: Int,
        machineNo: Int,
        password: Int,
        license: Int,
        useUdp: Boolean,
        timeoutMs: Int,
        alwaysTryUdpFallback: Boolean,
    ): Pair<String, Boolean>? {
        val startedNs = System.nanoTime()
        val res = gateway.connect(machineNo, ip, fkPort, timeoutMs = timeoutMs, netPassword = password, license = license, useUdp = useUdp)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (res.isSuccess && res.data != null) {
            val profile = res.data.profile.displayName
            gateway.disconnect(res.data.handle)
            return profile to useUdp
        }
        val fastRefused = elapsedMs < (timeoutMs - 200).coerceAtLeast(150)
        if (!useUdp && (alwaysTryUdpFallback || fastRefused)) {
            val udpRes = gateway.connect(
                machineNo, ip, fkPort,
                timeoutMs = DiscoverDevicesUseCase.DIRECT_FALLBACK_TIMEOUT_MS,
                netPassword = password, license = license, useUdp = true,
            )
            if (udpRes.isSuccess && udpRes.data != null) {
                val profile = udpRes.data.profile.displayName
                gateway.disconnect(udpRes.data.handle)
                return profile to true
            }
        }
        return null
    }

    private fun sortHosts(hosts: Collection<LanHostInfo>): List<LanHostInfo> = hosts.sortedWith(
        compareByDescending<LanHostInfo> { it.isDetectedTerminal }
            .thenByDescending { it.alreadyConfigured }
            .thenBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 999 }
    )
}

/** Gợi ý một địa chỉ IP tĩnh trống (dải .240..200) chưa dùng trong mạng LAN. */
class SuggestFreeIpUseCase(
    private val lanDiscoveryRepository: LanDiscoveryRepository,
) {
    suspend operator fun invoke(
        port: Int = 5005,
        excludeIps: Set<String> = emptySet(),
    ): IpSuggestion? = lanDiscoveryRepository.suggestFreeIp(port, excludeIps)
}
