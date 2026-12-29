package com.edusing.chamcongtvbox.domain.usecase

import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.HikvisionSadpDevice
import com.edusing.chamcongtvbox.domain.model.SubnetInfo
import com.edusing.chamcongtvbox.domain.protocol.FkDeviceGateway
import com.edusing.chamcongtvbox.domain.protocol.HikvisionControlGateway
import com.edusing.chamcongtvbox.domain.repository.LanDiscoveryRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/** Tiến độ phát hiện máy chấm công trong mạng LAN. */
data class DiscoveryProgress(
    val stageText: String,
    val current: Int = 0,
    val total: Int = 0,
)

/** Báo cáo chi tiết sau một lượt dò tìm máy chấm công để hiển thị chẩn đoán rõ ràng. */
data class DiscoveryReport(
    val foundIps: List<String>,
    val localSubnets: List<SubnetInfo>,
    val scannedPrefixes: List<String>,
    val pingAliveCount: Int,
    val directHandshakeUsed: Boolean,
    val relocatedDevices: List<DeviceConfig> = emptyList(),
    val autoDiscoveredHikDevices: List<DeviceConfig> = emptyList(),
    val unpairedHikDevices: List<HikvisionSadpDevice> = emptyList(),
)

/**
 * Tự động dò tìm máy chấm công FK cổng `5005` trong mạng LAN theo đúng thuật toán chuẩn `v2.11.0` / `v1.6.0`:
 * 1. Nối thẳng các máy FK đã lưu (`tries = 3`, `timeoutMs = 2_000`, kèm fallback `useUdp = true` nếu TCP từ chối).
 * 2. Tắt hoàn toàn các bước quét ngầm Hikvision (SADP / TCP 80-443) để 100% băng thông phục vụ máy chấm công FK cổng `5005`.
 * 3. Quét Ping ICMP an toàn + xác nhận bắt tay `FKViaDev` song song (`timeoutMs = 2_000`) trên các dải LAN vật lý và LAN thông tuyến.
 * 4. Dự phòng khi mạng chặn ICMP: dò bắt tay `FKViaDev` thật trực tiếp (`timeoutMs = 1_400`, `concurrency = 24`, kèm fallback `useUdp = true` khi TCP bị từ chối).
 */
class DiscoverDevicesUseCase(
    private val lanDiscoveryRepository: LanDiscoveryRepository,
    private val deviceGateway: FkDeviceGateway,
    @Suppress("unused")
    private val hikControl: HikvisionControlGateway? = null,
) {
    private data class SubnetTarget(val prefix: String, val localIp: String?, val label: String)

    suspend operator fun invoke(
        knownDevices: List<DeviceConfig>,
        port: Int,
        machineNo: Int,
        password: Int,
        license: Int,
        useUdp: Boolean,
        @Suppress("UNUSED_PARAMETER") hikUsername: String = "",
        @Suppress("UNUSED_PARAMETER") hikPassword: String = "",
        skipIps: Set<String> = emptySet(),
        onProgress: (DiscoveryProgress) -> Unit = {},
    ): DiscoveryReport {
        val fkPort = if (port == DeviceConfig.DEFAULT_HIK_PORT || port == DeviceConfig.DEFAULT_HIK_HTTPS_PORT) {
            DeviceConfig.DEFAULT_PORT
        } else port
        val foundIps = LinkedHashSet<String>()
        val checkedIps = LinkedHashSet<String>().apply {
            skipIps.map { it.trim() }.filter { it.isNotEmpty() }.forEach(::add)
        }
        val scannedPrefixes = LinkedHashSet<String>()
        val targets = mutableListOf<SubnetTarget>()
        val fkKnownDevices = knownDevices.filterNot { it.isHikvision }
        val knownIps = fkKnownDevices.map { it.ip.trim() }.filter { it.isNotEmpty() }.toSet()
        var totalPingAlive = 0
        var usedDirectFallback = false

        // 1. Thử nối thẳng các máy chấm công FK đã lưu trước theo đúng thông số vàng v2.11.0 (tries = 3, timeoutMs = 2_000)
        for (known in fkKnownDevices) {
            coroutineContext.ensureActive()
            val ip = known.ip.trim()
            if (ip.isEmpty() || !checkedIps.add(ip)) continue
            onProgress(DiscoveryProgress("Đang kiểm tra máy đã lưu $ip..."))
            val targetPort = if (known.port == DeviceConfig.DEFAULT_HIK_PORT || known.port == DeviceConfig.DEFAULT_HIK_HTTPS_PORT) {
                DeviceConfig.DEFAULT_PORT
            } else known.port
            val ok = verifyFkTerminal(
                ip = ip,
                port = targetPort,
                machineNo = known.machineNo,
                password = known.password,
                license = known.license,
                useUdp = known.useUdp,
                tries = SAVED_DEVICE_VERIFY_TRIES,
                timeoutMs = SAVED_DEVICE_VERIFY_TIMEOUT_MS,
                allowUdpFallback = true,
                alwaysTryUdpFallback = true,
            )
            if (ok) foundIps.add(ip)
        }

        // 2. Quét Ping ICMP an toàn + xác nhận bắt tay FK thật trên toàn bộ dải LAN vật lý (0 quét ngầm Hikvision)
        val localSubnets = lanDiscoveryRepository.detectActiveSubnets(knownIps)
        var foundInLocalSubnets = 0
        for (subnet in localSubnets) {
            coroutineContext.ensureActive()
            val t = SubnetTarget(subnet.prefix, subnet.localIp, "${subnet.prefix}.x (${subnet.interfaceName})")
            targets.add(t)
            scannedPrefixes.add(t.prefix)
            val (found, alive) = pingAndVerifySubnet(t, knownIps, checkedIps, fkPort, machineNo, password, license, useUdp, onProgress)
            foundIps.addAll(found)
            foundInLocalSubnets += found.size
            totalPingAlive += alive
        }

        // 3. Nếu các dải nội bộ chưa thấy máy nào -> quét Ping ngay sang dải LAN chính thông tuyến (vd 192.168.1.x)
        var foundInExtraSubnets = 0
        if (foundInLocalSubnets == 0) {
            val extraPrefixes = lanDiscoveryRepository.detectRoutableExtraPrefixes(localSubnets, knownIps)
            for (prefix in extraPrefixes) {
                coroutineContext.ensureActive()
                if (!scannedPrefixes.add(prefix)) continue
                val t = SubnetTarget(prefix, null, "$prefix.x (LAN thông tuyến)")
                targets.add(t)
                val (found, alive) = pingAndVerifySubnet(t, knownIps, checkedIps, fkPort, machineNo, password, license, useUdp, onProgress)
                foundIps.addAll(found)
                foundInExtraSubnets += found.size
                totalPingAlive += alive
                if (found.isNotEmpty()) break
            }
        }

        // 4. Dự phòng chuẩn v2.11.0 khi mạng/máy chặn ICMP: bắt tay FKViaDev thật trực tiếp (timeoutMs = 1_400, concurrency = 24 + fallback UDP)
        if (foundInLocalSubnets == 0 && foundInExtraSubnets == 0 && (foundIps.isEmpty() || totalPingAlive == 0)) {
            val orderedTargets = targets.sortedBy { if (it.prefix.startsWith("10.0.2")) 1 else 0 }
            for (t in orderedTargets) {
                coroutineContext.ensureActive()
                val remaining = (1..254).map { "${t.prefix}.$it" }.filter { it != t.localIp && it !in checkedIps }
                if (remaining.isEmpty()) continue
                usedDirectFallback = true
                val direct = verifyBatchParallel(
                    ips = remaining,
                    concurrency = DIRECT_FALLBACK_CONCURRENCY,
                    port = fkPort,
                    machineNo = machineNo,
                    password = password,
                    license = license,
                    useUdp = useUdp,
                    timeoutMs = DIRECT_FALLBACK_TIMEOUT_MS,
                    stagePrefix = "Dò trực tiếp cổng $fkPort trên ${t.label}",
                    allowUdpFallback = !useUdp,
                    alwaysTryUdpFallback = false,
                    onProgress = onProgress,
                )
                checkedIps.addAll(remaining)
                foundIps.addAll(direct)
                if (direct.isNotEmpty()) break
            }
        }

        return DiscoveryReport(
            foundIps = foundIps.toList(),
            localSubnets = localSubnets,
            scannedPrefixes = scannedPrefixes.toList(),
            pingAliveCount = totalPingAlive,
            directHandshakeUsed = usedDirectFallback,
        )
    }

    private suspend fun pingAndVerifySubnet(
        target: SubnetTarget,
        knownIps: Set<String>,
        checkedIps: MutableSet<String>,
        port: Int,
        machineNo: Int,
        password: Int,
        license: Int,
        useUdp: Boolean,
        onProgress: (DiscoveryProgress) -> Unit,
    ): Pair<List<String>, Int> {
        onProgress(DiscoveryProgress("Đang quét Ping dải ${target.label}..."))
        val aliveHosts = lanDiscoveryRepository.scanSubnetByPing(
            prefix = target.prefix,
            localIp = target.localIp,
            configuredIps = knownIps,
            port = port,
            onProgress = { done, total -> onProgress(DiscoveryProgress("Quét Ping ${target.label} ($done/$total)...", done, total)) },
        ).map { it.ip }.filter { it !in checkedIps }

        val found = verifyBatchParallel(
            ips = aliveHosts,
            concurrency = PING_VERIFY_CONCURRENCY,
            port = port,
            machineNo = machineNo,
            password = password,
            license = license,
            useUdp = useUdp,
            timeoutMs = SAVED_DEVICE_VERIFY_TIMEOUT_MS,
            stagePrefix = "Xác nhận máy chấm ${target.label}",
            allowUdpFallback = !useUdp,
            alwaysTryUdpFallback = true,
            onProgress = onProgress,
        )
        checkedIps.addAll(aliveHosts)
        return found to aliveHosts.size
    }

    private suspend fun verifyBatchParallel(
        ips: List<String>,
        concurrency: Int,
        port: Int,
        machineNo: Int,
        password: Int,
        license: Int,
        useUdp: Boolean,
        timeoutMs: Int,
        stagePrefix: String,
        allowUdpFallback: Boolean,
        alwaysTryUdpFallback: Boolean,
        onProgress: (DiscoveryProgress) -> Unit,
    ): List<String> = coroutineScope {
        if (ips.isEmpty()) return@coroutineScope emptyList()
        val semaphore = Semaphore(concurrency)
        val doneCount = AtomicInteger(0)
        val total = ips.size

        ips.map { ip ->
            async {
                val ok = semaphore.withPermit {
                    verifyFkTerminal(
                        ip = ip,
                        port = port,
                        machineNo = machineNo,
                        password = password,
                        license = license,
                        useUdp = useUdp,
                        tries = 1,
                        timeoutMs = timeoutMs,
                        allowUdpFallback = allowUdpFallback,
                        alwaysTryUdpFallback = alwaysTryUdpFallback,
                    )
                }
                val done = doneCount.incrementAndGet()
                if (ok || done % 8 == 0 || done == total) {
                    onProgress(DiscoveryProgress("$stagePrefix ($done/$total)...", done, total))
                }
                if (ok) ip else null
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun verifyFkTerminal(
        ip: String,
        port: Int,
        machineNo: Int,
        password: Int,
        license: Int,
        useUdp: Boolean,
        tries: Int,
        timeoutMs: Int,
        allowUdpFallback: Boolean = false,
        alwaysTryUdpFallback: Boolean = false,
    ): Boolean {
        var fastTcpRefused = false
        for (attempt in 1..tries) {
            val startedNs = System.nanoTime()
            val res = deviceGateway.connect(machineNo, ip, port, timeoutMs, password, license, useUdp)
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            if (res.isSuccess && res.data != null) {
                deviceGateway.disconnect(res.data.handle)
                return true
            }
            if (elapsedMs < (timeoutMs - 200).coerceAtLeast(150)) {
                fastTcpRefused = true
            }
            if (attempt < tries) delay(800L)
        }
        if (allowUdpFallback && !useUdp && (alwaysTryUdpFallback || fastTcpRefused)) {
            val udpRes = deviceGateway.connect(machineNo, ip, port, DIRECT_FALLBACK_TIMEOUT_MS, password, license, true)
            if (udpRes.isSuccess && udpRes.data != null) {
                deviceGateway.disconnect(udpRes.data.handle)
                return true
            }
        }
        return false
    }

    companion object {
        const val SAVED_DEVICE_VERIFY_TRIES = 3
        const val SAVED_DEVICE_VERIFY_TIMEOUT_MS = 2_000
        const val PING_VERIFY_CONCURRENCY = 12
        const val DIRECT_FALLBACK_CONCURRENCY = 24
        const val DIRECT_FALLBACK_TIMEOUT_MS = 1_400
    }
}
