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
 * Tự động dò tìm máy chấm công FK & định vị lại máy Hikvision (khi router đổi IP DHCP) trong mạng LAN.
 */
class DiscoverDevicesUseCase(
    private val lanDiscoveryRepository: LanDiscoveryRepository,
    private val deviceGateway: FkDeviceGateway,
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
        hikUsername: String = "",
        hikPassword: String = "",
        onProgress: (DiscoveryProgress) -> Unit = {},
    ): DiscoveryReport {
        val foundIps = LinkedHashSet<String>()
        val checkedIps = LinkedHashSet<String>()
        val scannedPrefixes = LinkedHashSet<String>()
        val targets = mutableListOf<SubnetTarget>()
        val relocatedDevices = mutableListOf<DeviceConfig>()
        val autoDiscoveredHik = mutableListOf<DeviceConfig>()
        val unpairedHik = mutableListOf<HikvisionSadpDevice>()
        val missingHikDevices = mutableListOf<DeviceConfig>()
        val knownIps = knownDevices.map { it.ip.trim() }.filter { it.isNotEmpty() }.toSet()
        var totalPingAlive = 0
        var usedDirectFallback = false

        // 1. Thử nối nhanh 1 lần các máy đã lưu trước (timeout ngắn 900–1200ms để không treo khi máy đang tắt điện)
        for (known in knownDevices) {
            coroutineContext.ensureActive()
            val ip = known.ip.trim()
            if (ip.isEmpty() || !checkedIps.add(ip)) continue
            onProgress(DiscoveryProgress("Đang kiểm tra máy đã lưu $ip..."))
            val ok = if (known.isHikvision) {
                verifySavedDevice(known, tries = 1, timeoutMs = 1_200)
            } else {
                verifyFkTerminal(ip, known.port, known.machineNo, known.password, known.license, known.useUdp, tries = 1, timeoutMs = 900)
            }
            if (ok) foundIps.add(ip) else if (known.isHikvision && known.serialNumber.isNotBlank()) missingHikDevices.add(known)
        }

        // 1b. Quét 3 lớp tìm mọi máy Hikvision (SADP Multicast + Broadcast + TCP 80/443 ISAPI) — tự nối nếu đã nhớ MK hoặc báo ngay lên Trạm trực
        val localSubnets = lanDiscoveryRepository.detectActiveSubnets(knownIps)
        HikvisionSadpDiscoveryHelper.discoverAndMatch(
            deviceGateway, knownDevices, localSubnets, missingHikDevices, checkedIps, foundIps,
            relocatedDevices, autoDiscoveredHik, unpairedHik, hikUsername, hikPassword, onProgress,
        )

        // 2. Quét Ping + xác nhận FK (và dự phòng định vị Hikvision qua HTTP nếu khác subnet)
        var foundInLocalSubnets = 0
        for (subnet in localSubnets) {
            val t = SubnetTarget(subnet.prefix, subnet.localIp, "${subnet.prefix}.x (${subnet.interfaceName})")
            targets.add(t)
            scannedPrefixes.add(t.prefix)
            val (found, alive) = pingAndVerifySubnet(t, knownIps, checkedIps, missingHikDevices, relocatedDevices, port, machineNo, password, license, useUdp, onProgress)
            foundIps.addAll(found)
            foundInLocalSubnets += found.size
            totalPingAlive += alive
        }

        // 3. Nếu các dải nội bộ chưa thấy máy nào -> quét Ping ngay sang dải LAN chính thông tuyến (vd 192.168.1.x)
        var foundInExtraSubnets = 0
        if (foundInLocalSubnets == 0) {
            val extraPrefixes = lanDiscoveryRepository.detectRoutableExtraPrefixes(localSubnets, knownIps)
            for (prefix in extraPrefixes) {
                if (!scannedPrefixes.add(prefix)) continue
                val t = SubnetTarget(prefix, null, "$prefix.x (LAN thông tuyến)")
                targets.add(t)
                val (found, alive) = pingAndVerifySubnet(t, knownIps, checkedIps, missingHikDevices, relocatedDevices, port, machineNo, password, license, useUdp, onProgress)
                foundIps.addAll(found)
                foundInExtraSubnets += found.size
                totalPingAlive += alive
                if (found.isNotEmpty()) break
            }
        }

        // 4. Dự phòng nhanh trên dải LAN chính nếu máy chặn Ping (timeout ngắn 260ms, hoàn tất trong ~2.2 giây không gây treo)
        if (foundInLocalSubnets == 0 && foundInExtraSubnets == 0 && (foundIps.isEmpty() || totalPingAlive == 0)) {
            val primaryTargets = targets.filter { it.localIp != null }.ifEmpty { targets }.take(1)
            for (t in primaryTargets) {
                coroutineContext.ensureActive()
                val remaining = (1..254).map { "${t.prefix}.$it" }.filter { it != t.localIp && it !in checkedIps }
                if (remaining.isEmpty()) continue
                usedDirectFallback = true
                val direct = verifyBatchParallel(
                    ips = remaining, concurrency = 24, port = port, machineNo = machineNo,
                    password = password, license = license, useUdp = useUdp, timeoutMs = 260,
                    stagePrefix = "Dò nhanh cổng $port trên ${t.label}", onProgress = onProgress,
                )
                checkedIps.addAll(remaining)
                foundIps.addAll(direct)
                if (direct.isNotEmpty()) break
            }
        }

        return DiscoveryReport(
            foundIps.toList(), localSubnets, scannedPrefixes.toList(), totalPingAlive,
            usedDirectFallback, relocatedDevices.toList(), autoDiscoveredHik.toList(), unpairedHik.toList(),
        )
    }

    private suspend fun pingAndVerifySubnet(
        target: SubnetTarget, knownIps: Set<String>, checkedIps: MutableSet<String>,
        missingHikDevices: MutableList<DeviceConfig>, relocatedOut: MutableList<DeviceConfig>,
        port: Int, machineNo: Int, password: Int, license: Int, useUdp: Boolean,
        onProgress: (DiscoveryProgress) -> Unit,
    ): Pair<List<String>, Int> {
        onProgress(DiscoveryProgress("Đang quét Ping dải ${target.label}..."))
        val aliveHosts = lanDiscoveryRepository.scanSubnetByPing(
            prefix = target.prefix, localIp = target.localIp, configuredIps = knownIps, port = port,
            onProgress = { done, total -> onProgress(DiscoveryProgress("Quét Ping ${target.label} ($done/$total)...", done, total)) },
        ).map { it.ip }.filter { it !in checkedIps }

        val relocatedIps = if (missingHikDevices.isNotEmpty() && hikControl != null) {
            relocateMissingHikvision(aliveHosts, missingHikDevices, relocatedOut, onProgress)
        } else emptyList()

        val found = verifyBatchParallel(
            ips = aliveHosts.filterNot { it in relocatedIps }, concurrency = 12, port = port, machineNo = machineNo,
            password = password, license = license, useUdp = useUdp, timeoutMs = 2_000,
            stagePrefix = "Xác nhận máy chấm ${target.label}", onProgress = onProgress,
        )
        checkedIps.addAll(aliveHosts)
        return (relocatedIps + found) to aliveHosts.size
    }

    private suspend fun relocateMissingHikvision(
        aliveIps: List<String>,
        missing: MutableList<DeviceConfig>,
        relocatedOut: MutableList<DeviceConfig>,
        onProgress: (DiscoveryProgress) -> Unit,
    ): List<String> {
        val ctrl = hikControl ?: return emptyList()
        val foundIps = mutableListOf<String>()
        for (ip in aliveIps) {
            if (missing.isEmpty()) break
            val probe = deviceGateway.probeHikvisionHost(ip, DeviceConfig.DEFAULT_HIK_PORT) ?: continue
            if (probe.isBlank()) continue
            val iter = missing.iterator()
            while (iter.hasNext()) {
                val dev = iter.next()
                val candidate = dev.copy(ip = ip)
                val sn = ctrl.fetchSerialNumber(candidate, timeoutMs = 2_000)
                if (!sn.isNullOrBlank() && sn.equals(dev.serialNumber, ignoreCase = true)) {
                    onProgress(DiscoveryProgress("Tìm lại được Hikvision ${dev.displayName} tại IP mới $ip!"))
                    relocatedOut.add(candidate)
                    foundIps.add(ip)
                    iter.remove()
                    break
                }
            }
        }
        return foundIps
    }

    private suspend fun verifyBatchParallel(
        ips: List<String>, concurrency: Int, port: Int, machineNo: Int, password: Int,
        license: Int, useUdp: Boolean, timeoutMs: Int, stagePrefix: String,
        onProgress: (DiscoveryProgress) -> Unit,
    ): List<String> = coroutineScope {
        if (ips.isEmpty()) return@coroutineScope emptyList()
        val semaphore = Semaphore(concurrency)
        val doneCount = AtomicInteger(0)
        val total = ips.size

        ips.map { ip ->
            async {
                val ok = semaphore.withPermit {
                    verifyFkTerminal(ip, port, machineNo, password, license, useUdp, tries = 1, timeoutMs = timeoutMs)
                }
                val done = doneCount.incrementAndGet()
                if (ok || done % 8 == 0 || done == total) {
                    onProgress(DiscoveryProgress("$stagePrefix ($done/$total)...", done, total))
                }
                if (ok) ip else null
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun verifySavedDevice(device: DeviceConfig, tries: Int, timeoutMs: Int): Boolean {
        for (attempt in 1..tries) {
            val res = deviceGateway.connect(device, timeoutMs)
            if (res.isSuccess && res.data != null) {
                deviceGateway.disconnect(res.data.handle)
                return true
            }
            if (attempt < tries) delay(800L)
        }
        return false
    }

    private suspend fun verifyFkTerminal(
        ip: String, port: Int, machineNo: Int, password: Int, license: Int,
        useUdp: Boolean, tries: Int, timeoutMs: Int,
    ): Boolean {
        for (attempt in 1..tries) {
            val res = deviceGateway.connect(machineNo, ip, port, timeoutMs, password, license, useUdp)
            if (res.isSuccess && res.data != null) {
                deviceGateway.disconnect(res.data.handle)
                return true
            }
            if (attempt < tries) delay(800L)
        }
        return false
    }
}
