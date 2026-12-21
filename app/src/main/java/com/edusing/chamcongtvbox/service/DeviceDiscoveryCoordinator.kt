package com.edusing.chamcongtvbox.service

import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.repository.InternetProbe
import com.edusing.chamcongtvbox.domain.usecase.DiscoverDevicesUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bộ điều phối tự động dò máy chấm công / quét mặt trong mạng LAN và phục hồi không chạm sau khi mất Wi-Fi/Internet:
 * - Chờ IPv4 DHCP trên Wi-Fi/LAN ổn định trước khi nối máy hoặc quét LAN (tránh lỗi `onAvailable` sớm trước DHCP).
 * - Chu trình chuẩn: Có Wi-Fi & Internet → Kiểm tra/nối máy đã lưu → Nếu thiếu/đổi IP thì tự quét LAN →
 *   Kết nối máy quét mặt → Tự đưa vào trạng thái sẵn sàng chờ nhân viên/học sinh quét 24/7.
 */
internal class DeviceDiscoveryCoordinator(
    private val configRepository: ConfigRepository,
    private val discoverDevicesUseCase: DiscoverDevicesUseCase,
    private val internetProbe: InternetProbe,
    private val connManager: DeviceConnectionManager,
    private val stateStore: EngineStateStore,
    private val onTriggerHeartbeat: () -> Unit,
    private val onPausePollingForRecovery: () -> Unit,
    private val onConnectAll: suspend (Boolean) -> Unit,
    private val onStartAttendance: suspend () -> Boolean,
    private val dhcpSettleDelayMs: Long = DEFAULT_DHCP_SETTLE_MS,
) {
    private val recoveryMutex = Mutex()
    private val discoveryGeneration = AtomicInteger(0)
    private val suppressAutoDiscoverUntilManual = AtomicBoolean(false)

    /** Dừng ngay lập tức tiến trình quét mạng LAN (0ms mở khoá giao diện, vô hiệu hoá kết quả trễ của lượt quét cũ). */
    fun cancelActiveDiscovery() {
        discoveryGeneration.incrementAndGet()
        suppressAutoDiscoverUntilManual.set(true)
        val wasDiscovering = stateStore.current.isDiscovering
        stateStore.update { it.copy(isDiscovering = false, isBusy = false, statusHint = "") }
        if (wasDiscovering) {
            stateStore.appendSystemEvent("Mạng LAN", "-", "Đã dừng quét máy chấm công theo yêu cầu.", EventSeverity.INFO)
        }
    }

    fun isAutoDiscoverSuppressed(): Boolean = suppressAutoDiscoverUntilManual.get()
    fun clearAutoDiscoverSuppression() { suppressAutoDiscoverUntilManual.set(false) }

    suspend fun autoDiscoverConnectAndReady(fromInternetRecovery: Boolean = false) {
        recoveryMutex.withLock {
            val cfg = configRepository.getConfig()
            if (!cfg.isLoggedIn) return@withLock
            stateStore.syncConfiguredDevices(cfg.devices)

            if (fromInternetRecovery) {
                waitForLanIpv4Ready()
            }

            if (fromInternetRecovery && stateStore.current.connectedCount > 0) {
                connManager.clearLogsOrReconnectAll(cfg.devices)
            }
            // Kiểm tra nhanh 1 lần với IP đã lưu để không bị chậm nếu router vừa đổi IP máy chấm công
            if (cfg.devices.isNotEmpty() && stateStore.current.connectedCount < cfg.devices.size) {
                connManager.connectAll(maxAttempts = 1) { onTriggerHeartbeat() }
            }

            val latestDevices = configRepository.getConfig().devices
            val needLanScan = !suppressAutoDiscoverUntilManual.get() && (
                latestDevices.isEmpty() ||
                    stateStore.current.connectedCount == 0 ||
                    (fromInternetRecovery && stateStore.current.connectedCount < latestDevices.size)
                )

            if (needLanScan) {
                if (stateStore.current.isRunning) onPausePollingForRecovery()
                discoverDevicesInLan(autoResumeIfConfigured = false)
            } else {
                onTriggerHeartbeat()
            }

            val latestCfg = configRepository.getConfig()
            if (latestCfg.autoStartRunning && stateStore.current.connectedCount > 0 && !stateStore.current.isRunning) {
                onStartAttendance()
            }
        }
    }

    /** Đợi Wi-Fi/LAN cấp xong IPv4 DHCP và định tuyến ổn định (tối đa 7s) trước khi nối hoặc quét LAN. */
    private suspend fun waitForLanIpv4Ready() {
        var waited = 0L
        while (waited < MAX_DHCP_WAIT_MS && !internetProbe.hasLanOrWifiIpv4()) {
            stateStore.update { it.copy(statusHint = "Đang chờ Wi-Fi/LAN cấp địa chỉ IP...") }
            delay(DHCP_POLL_STEP_MS)
            waited += DHCP_POLL_STEP_MS
        }
        if (dhcpSettleDelayMs > 0L) delay(dhcpSettleDelayMs)
    }

    /** Dò máy chấm công trong mạng LAN có trần thời gian cứng 10 giây + hỗ trợ bấm Dừng quét tức thì 0ms. */
    suspend fun discoverDevicesInLan(autoResumeIfConfigured: Boolean = false) {
        if (stateStore.current.isRunning || stateStore.current.isDiscovering) return
        if (autoResumeIfConfigured) suppressAutoDiscoverUntilManual.set(false)
        val myGen = discoveryGeneration.incrementAndGet()
        val cfg = configRepository.getConfig()
        stateStore.update { it.copy(isDiscovering = true, isBusy = true, statusHint = "Đang dò nhanh máy chấm công trong LAN...") }
        stateStore.appendSystemEvent("Mạng LAN", "-", "Bắt đầu quét nhanh máy chấm công trong mạng nội bộ...", EventSeverity.INFO)
        try {
            connManager.disconnectAll()
            delay(250L)
            if (myGen != discoveryGeneration.get()) return
            val report = withTimeoutOrNull(MAX_DISCOVERY_DURATION_MS) {
                discoverDevicesUseCase(
                    knownDevices = cfg.devices,
                    port = cfg.defaultPort,
                    machineNo = cfg.defaultMachineNo,
                    password = cfg.defaultPassword,
                    license = cfg.defaultLicense,
                    useUdp = cfg.udpMode,
                    hikUsername = cfg.resolvedHikUsername,
                    hikPassword = cfg.resolvedHikPassword,
                    onProgress = { prog ->
                        if (myGen == discoveryGeneration.get()) {
                            stateStore.update { it.copy(statusHint = prog.stageText) }
                        }
                    },
                )
            }
            if (myGen != discoveryGeneration.get()) return
            if (report == null) {
                stateStore.appendSystemEvent(
                    "Mạng LAN",
                    "-",
                    "Đã kết thúc lượt quét nhanh (chưa thấy máy phản hồi trong mạng LAN — kiểm tra nguồn/dây mạng máy chấm công hoặc bấm + Thêm nhập IP).",
                    EventSeverity.WARNING,
                )
                return
            }
            val existing = configRepository.getConfig().devices
            val relocatedBySerial = report.relocatedDevices.associateBy { it.serialNumber }
            val updatedExisting = existing.map { dev ->
                val moved = dev.serialNumber.takeIf { it.isNotBlank() }?.let { relocatedBySerial[it] }
                if (moved != null && moved.ip != dev.ip) {
                    stateStore.appendSystemEvent(dev.displayName, "-", "Tự tìm lại Hikvision sau khi đổi IP DHCP: ${dev.ip} → ${moved.ip}", EventSeverity.SUCCESS)
                    dev.copy(ip = moved.ip, port = moved.port)
                } else dev
            }
            val existingIps = updatedExisting.map { it.ip }.toMutableSet()
            val existingSerials = updatedExisting.mapNotNull { it.serialNumber.takeIf { sn -> sn.isNotBlank() }?.uppercase() }.toSet()
            val newlyAddedHik = report.autoDiscoveredHikDevices.filter { h ->
                h.ip !in existingIps && (h.serialNumber.isBlank() || h.serialNumber.uppercase() !in existingSerials)
            }
            newlyAddedHik.forEach { h ->
                existingIps.add(h.ip)
                stateStore.appendSystemEvent(h.displayName, "-", "Tự động nối máy Hikvision mới ${h.ip}:${h.port} bằng tài khoản đã lưu", EventSeverity.SUCCESS)
            }
            val newlyAddedFk = report.foundIps.filterNot { it in existingIps }.map { ip ->
                DeviceConfig(ip, cfg.defaultPort, cfg.defaultMachineNo, "", cfg.defaultPassword, cfg.defaultLicense, cfg.udpMode)
            }
            val newlyAdded = newlyAddedHik + newlyAddedFk
            if (newlyAdded.isNotEmpty() || relocatedBySerial.isNotEmpty()) {
                // Đưa máy mới tìm thấy lên đầu danh sách để kết nối tức thì, đồng thời lưu IP mới của máy Hikvision vừa định vị lại
                val mergedDevices = newlyAdded + updatedExisting
                configRepository.updateDevices(mergedDevices)
                stateStore.syncConfiguredDevices(mergedDevices)
            }
            val finalIps = configRepository.getConfig().devices.map { it.ip }.toSet()
            val unpaired = report.unpairedHikDevices.filterNot { it.ip in finalIps }
            stateStore.update { it.copy(unpairedHikvisionDevices = unpaired) }

            val scanned = report.scannedPrefixes.joinToString(", ") { "$it.x" }.ifBlank { "chưa có mạng LAN/Wi-Fi" }
            val (msg, sev) = when {
                report.foundIps.isNotEmpty() ->
                    "Dò xong ($scanned): tìm thấy ${report.foundIps.size} máy chấm công (${newlyAdded.size} máy mới)." to EventSeverity.SUCCESS
                unpaired.isNotEmpty() ->
                    "Tìm thấy ${unpaired.size} máy Hikvision (${unpaired.joinToString { it.ip }}) — nhập mật khẩu thiết bị 1 lần trên Trạm trực để tự nối!" to EventSeverity.SUCCESS
                else ->
                    "Chưa thấy máy chấm công ở [$scanned]. Bạn có thể bấm + Thêm để nhập IP hoặc kiểm tra nguồn máy rồi bấm Dò LAN." to EventSeverity.WARNING
            }
            stateStore.appendSystemEvent("Mạng LAN", "-", msg, sev)
        } catch (_: CancellationException) {
            // Đã bấm Dừng quét -> thoát êm, mở khoá UI ngay ở finally
            return
        } catch (t: Throwable) {
            stateStore.appendSystemEvent("Mạng LAN", "-", "Lỗi khi dò máy: ${t.message ?: t.javaClass.simpleName}", EventSeverity.ERROR)
        } finally {
            if (myGen == discoveryGeneration.get()) {
                stateStore.update { it.copy(isDiscovering = false, isBusy = false, statusHint = "") }
            }
        }
        if (myGen != discoveryGeneration.get()) return
        val currentDevices = configRepository.getConfig().devices
        if (currentDevices.isNotEmpty()) {
            stateStore.syncConfiguredDevices(currentDevices)
            connManager.connectAll(maxAttempts = 1) { onTriggerHeartbeat() }
            val shouldStart = autoResumeIfConfigured || configRepository.getConfig().autoStartRunning
            if (shouldStart && stateStore.current.connectedCount > 0 && !stateStore.current.isRunning) {
                onStartAttendance()
            }
        }
    }

    companion object {
        private const val MAX_DHCP_WAIT_MS = 4_000L
        private const val DHCP_POLL_STEP_MS = 400L
        private const val MAX_DISCOVERY_DURATION_MS = 10_000L
        const val DEFAULT_DHCP_SETTLE_MS = 900L
    }
}
