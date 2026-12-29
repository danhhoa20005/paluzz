package com.edusing.chamcongtvbox.service

import com.edusing.chamcongtvbox.data.remote.ServerTimeParser
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.repository.AttendanceRepository
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.repository.InternetStatus
import com.edusing.chamcongtvbox.domain.usecase.ClearDeviceLogsUseCase
import com.edusing.chamcongtvbox.domain.usecase.CredentialCheckStatus
import com.edusing.chamcongtvbox.domain.usecase.PollAttendanceUseCase
import com.edusing.chamcongtvbox.domain.usecase.SendHeartbeatUseCase
import com.edusing.chamcongtvbox.domain.usecase.ValidateCredentialsUseCase
import com.edusing.chamcongtvbox.service.web.LocalWebConsoleServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Quản lý các vòng lặp nền 24/7 tự phục hồi cho TV Box chạy không màn hình:
 * 1. Quét điểm danh định kỳ + tự xả hàng đợi ngoại tuyến (đồng bộ khoá `deviceIoMutex`).
 * 2. Tự nối máy offline (giãn nhịp backoff), phát hiện treo vòng quét > 3 phút & reset bộ đệm lúc 00:00.
 * 3. Nhịp báo sống Heartbeat đính kèm chẩn đoán (URL Web quản trị LAN, hàng đợi bù, lịch đẩy gần nhất).
 * 4. Dọn log tồn khi dừng + tự phát hiện socket chết (`-3`) & kiểm tra phiên đăng nhập mỗi 5 phút.
 */
internal class AttendanceLoopRunner(
    private val scope: CoroutineScope,
    private val configRepository: ConfigRepository,
    private val attendanceRepository: AttendanceRepository,
    private val stateStore: EngineStateStore,
    private val clearDeviceLogsUseCase: ClearDeviceLogsUseCase,
    private val pollAttendanceUseCase: PollAttendanceUseCase,
    private val sendHeartbeatUseCase: SendHeartbeatUseCase,
    private val validateCredentialsUseCase: ValidateCredentialsUseCase,
    private val deviceIoMutex: Mutex,
    private val getHandle: (String) -> Int?,
    private val reconnectOfflineDevice: suspend (DeviceConfig, Int, Boolean) -> Boolean,
    private val reconnectAfterCommError: suspend (DeviceConfig) -> Boolean,
    private val onAutoResumeNeeded: suspend () -> Unit,
    private val onAutoDiscoverNeeded: suspend () -> Unit,
    private val onPollFreezeDetected: suspend () -> Unit,
    private val onAuthInvalid: suspend (String) -> Unit,
    private val onNewDayTasks: suspend () -> Unit = {},
    private val onDeviceAuthLocked: suspend (DeviceConfig, String) -> Unit = { _, _ -> },
) {
    private var pollJob: Job? = null
    private var autoReconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var authMonitorJob: Job? = null
    private var zeroDeviceCycles = 0
    private var autoRediscoverCount = 0
    private var runningOfflineCycles = 0
    private val lastPollHeartbeatMs = AtomicLong(0L); private val offlineBackoffByKey = mutableMapOf<String, Int>()
    private val serverCooldownUntilMs = AtomicLong(0L)
    private val lastOfflineFlushTryMs = AtomicLong(0L)
    private val pollWakeChannel = Channel<Unit>(Channel.CONFLATED)

    fun resetOfflineBackoff() {
        synchronized(offlineBackoffByKey) { offlineBackoffByKey.clear() }
        serverCooldownUntilMs.set(0L)
        zeroDeviceCycles = 0
        autoRediscoverCount = 0
    }
    fun wakePollNow() { pollWakeChannel.trySend(Unit) }

    suspend fun flushPendingQueueNow(forceTryNetwork: Boolean = false) {
        val cfg = configRepository.getConfig()
        stateStore.update { it.copy(pendingCheckInCount = pollAttendanceUseCase.pendingCount) }
        if (!cfg.isLoggedIn || pollAttendanceUseCase.pendingCount == 0) return
        val snap = stateStore.current
        if (!forceTryNetwork && snap.internetStatus == InternetStatus.OFFLINE) return
        if (!forceTryNetwork && System.currentTimeMillis() < serverCooldownUntilMs.get()) return
        lastOfflineFlushTryMs.set(System.currentTimeMillis())
        val beforeCnt = pollAttendanceUseCase.pendingCount
        val domain = configRepository.getBranding().normalizeApiDomain(cfg.apiDomain)
        val outcome = pollAttendanceUseCase.flushPendingCheckIns(domain, cfg.accountId, cfg.dedupSeconds)
        val afterCnt = pollAttendanceUseCase.pendingCount
        stateStore.update { it.copy(pendingCheckInCount = afterCnt) }
        stateStore.appendPolledEvents(outcome.events)
        if (afterCnt < beforeCnt) {
            serverCooldownUntilMs.set(0L)
        } else if (afterCnt > 0 && !outcome.authError) {
            serverCooldownUntilMs.set(System.currentTimeMillis() + SERVER_OUTAGE_COOLDOWN_MS)
        }
        if (outcome.authError) handleApiAuthError()
    }

    fun ensureBackgroundMonitorsStarted() {
        if (heartbeatJob?.isActive != true) {
            heartbeatJob = launchPeriodic(false, { configRepository.getConfig().heartbeatIntervalMs.coerceAtLeast(3_000L) }) { sendHeartbeatNow() }
        }
        if (autoReconnectJob?.isActive != true) autoReconnectJob = launchPeriodic(true, { AUTO_RECONNECT_INTERVAL_MS }) { runAutoReconnectTick() }
        // Tuyệt đối KHÔNG chạy idleCleanJob xoá log khi tạm dừng để bảo toàn 100% dữ liệu lưu trong máy chấm công lúc Box mất mạng!
        if (authMonitorJob?.isActive != true) authMonitorJob = launchPeriodic(true, { AUTH_MONITOR_INTERVAL_MS }) { checkCredentialsNow() }
    }

    private suspend fun runAutoReconnectTick() {
        if (stateStore.ensureCurrentDay()) {
            pollAttendanceUseCase.clearNameCache(); runSafe { onNewDayTasks() }
            stateStore.appendSystemEvent("Hệ thống", "-", "Bước sang ngày mới — đã làm mới bộ đếm & đồng bộ giờ máy.", EventSeverity.INFO)
        }
        val snap = stateStore.current; val cfg = configRepository.getConfig()
        if (cfg.isLoggedIn && snap.isRunning && snap.connectedCount > 0 && !snap.isAutoPushing && !snap.isBusy) {
            val lastTick = lastPollHeartbeatMs.get()
            if (lastTick > 0L && (System.currentTimeMillis() - lastTick) > POLL_FREEZE_THRESHOLD_MS) {
                lastPollHeartbeatMs.set(System.currentTimeMillis())
                stateStore.appendSystemEvent("Hệ thống", "-", "Phát hiện vòng quét treo > 3 phút — tự nối lại máy chấm công...", EventSeverity.WARNING)
                onPollFreezeDetected(); return
            }
        }
        if (cfg.isLoggedIn && !snap.isRunning && !snap.isDiscovering && !snap.isBusy) recoverIdleDevicesOrDiscover(cfg.devices, cfg.autoStartRunning)
    }

    fun startPollLoop() {
        pollJob?.cancel(); lastPollHeartbeatMs.set(System.currentTimeMillis())
        pollJob = scope.launch {
            while (isActive && stateStore.current.isRunning) {
                lastPollHeartbeatMs.set(System.currentTimeMillis()); runSafe { runOnePollCycle() }
                lastPollHeartbeatMs.set(System.currentTimeMillis())
                withTimeoutOrNull(configRepository.getConfig().pollIntervalMs.coerceAtLeast(3_000L)) { pollWakeChannel.receive() }
            }
        }
    }

    fun stopPollLoop() { pollJob?.cancel(); pollJob = null; lastPollHeartbeatMs.set(0L) }
    fun triggerHeartbeatAsync() { scope.launch { runSafe { sendHeartbeatNow() } } }
    fun refreshCredentialsSilentlyAsync() { scope.launch { runSafe { checkCredentialsNow() } } }

    private suspend fun checkCredentialsNow() {
        if (configRepository.getConfig().isLoggedIn && stateStore.current.isInternetOnline &&
            validateCredentialsUseCase() == CredentialCheckStatus.INVALID_CREDENTIALS
        ) onAuthInvalid("Tài khoản hoặc mật khẩu đã thay đổi trên hệ thống. Vui lòng đăng nhập lại.")
    }

    /** Thử tự đăng nhập lại âm thầm bằng tài khoản đã lưu 1 lần khi gặp 401/403; chỉ đá ra Login nếu đổi mật khẩu thật sự. */
    private suspend fun handleApiAuthError(): Boolean = when (validateCredentialsUseCase()) {
        CredentialCheckStatus.VALID -> { stateStore.appendSystemEvent("Tài khoản", "-", "Phiên cũ hết hạn — đã tự làm mới đăng nhập thành công.", EventSeverity.SUCCESS); true }
        CredentialCheckStatus.NETWORK_ERROR -> false
        CredentialCheckStatus.INVALID_CREDENTIALS, CredentialCheckStatus.SKIPPED -> { onAuthInvalid("Phiên đăng nhập hết hiệu lực (401/403). Vui lòng đăng nhập lại."); false }
    }

    private fun launchPeriodic(delayFirst: Boolean, intervalMs: () -> Long, action: suspend () -> Unit): Job = scope.launch {
        while (isActive) { if (delayFirst) delay(intervalMs()); runSafe { action() }; if (!delayFirst) delay(intervalMs()) }
    }

    private suspend fun sendHeartbeatNow() {
        val cfg = configRepository.getConfig(); val snap = stateStore.current
        if (!cfg.isLoggedIn || !snap.isInternetOnline) return
        val parts = buildList {
            if (snap.webConsoleUrl.isNotBlank()) {
                val lanIp = LocalWebConsoleServer.detectLanIpv4(); val host = snap.webConsoleUrl.removePrefix("http://")
                add(if (lanIp.isNotBlank()) "Web:$host ($lanIp)" else "Web:$host")
            }
            if (pollAttendanceUseCase.pendingCount > 0) add("Chờ bù:${pollAttendanceUseCase.pendingCount}")
            if (snap.lastAutoPushText.isNotBlank()) add("Đẩy:${snap.lastAutoPushText}")
        }
        sendHeartbeatUseCase(configRepository.getBranding().normalizeApiDomain(cfg.apiDomain), cfg.accountId, snap.isRunning, snap.devices, parts.joinToString(" | "))
    }

    private suspend fun recoverIdleDevicesOrDiscover(devices: List<DeviceConfig>, autoResume: Boolean) {
        if (devices.isNotEmpty()) {
            var anyReconnected = false
            for (device in devices) {
                val snap = stateStore.current
                if (snap.isRunning || snap.isDiscovering || snap.isBusy) return
                if (getHandle(device.key) != null) continue
                if (reconnectOfflineDevice(device, 1, true)) anyReconnected = true
            }
            if (anyReconnected) {
                zeroDeviceCycles = 0; autoRediscoverCount = 0; sendHeartbeatNow()
                if (autoResume && !stateStore.current.isRunning && stateStore.current.connectedCount > 0) onAutoResumeNeeded()
                return
            }
        }
        // Không tự quét lặp toàn mạng LAN khi chưa thêm máy nào (tránh khoá màn hình & lặp vô tận khi chưa cắm máy quét);
        // khi đã có máy lưu sẵn nhưng mất kết nối kéo dài (đổi IP DHCP), vẫn cho phép dò LAN nội bộ kể cả khi đang đứt Internet WAN!
        val snap = stateStore.current
        if (devices.isNotEmpty() && autoResume && snap.hasLanOrWifi &&
            snap.connectedCount == 0 && autoRediscoverCount < MAX_BG_AUTO_REDISCOVER
        ) {
            if (++zeroDeviceCycles >= BG_REDISCOVER_CYCLES) {
                zeroDeviceCycles = 0
                autoRediscoverCount++
                onAutoDiscoverNeeded()
            }
        } else {
            zeroDeviceCycles = 0
        }
    }

    private suspend fun runOnePollCycle() {
        val cfg = configRepository.getConfig()
        if (!cfg.isLoggedIn) return
        val domain = configRepository.getBranding().normalizeApiDomain(cfg.apiDomain)

        if (pollAttendanceUseCase.pendingCount > 0) {
            val nowTry = System.currentTimeMillis()
            val shouldProbeRecovery = stateStore.current.hasLanOrWifi && (nowTry - lastOfflineFlushTryMs.get()) >= OFFLINE_FLUSH_RETRY_INTERVAL_MS
            if (stateStore.current.internetStatus != InternetStatus.OFFLINE || shouldProbeRecovery) {
                flushPendingQueueNow(forceTryNetwork = shouldProbeRecovery)
            }
        }

        for (device in cfg.devices) {
            if (!stateStore.current.isRunning) break
            val handle = getHandle(device.key)
            if (handle == null) { tryReconnectOfflineWithBackoff(device); continue }
            synchronized(offlineBackoffByKey) { offlineBackoffByKey.remove(device.key) }
            val canPushLiveNow = (stateStore.current.internetStatus != InternetStatus.OFFLINE) &&
                (System.currentTimeMillis() >= serverCooldownUntilMs.get())
            val outcome = deviceIoMutex.withLock {
                pollAttendanceUseCase(handle, device, domain, cfg.accountId, cfg.dedupSeconds, isInternetOnline = canPushLiveNow)
            }
            if (outcome.hadNetworkFailure) {
                serverCooldownUntilMs.set(System.currentTimeMillis() + SERVER_OUTAGE_COOLDOWN_MS)
            }
            stateStore.update { it.copy(pendingCheckInCount = pollAttendanceUseCase.pendingCount) }
            if (outcome.deviceAuthLocked) {
                onDeviceAuthLocked(device, outcome.error ?: "Sai mật khẩu Hikvision (401)"); sendHeartbeatNow(); continue
            }
            if (outcome.needsReconnect) {
                stateStore.appendSystemEvent(device.displayName, "-", "Mất tín hiệu (-3), đang nối lại...", EventSeverity.WARNING)
                reconnectAfterCommError(device); sendHeartbeatNow(); continue
            }
            if (!outcome.error.isNullOrBlank() && outcome.events.isEmpty()) {
                stateStore.appendSystemEvent(device.displayName, "-", "Tải log lỗi: ${outcome.error}", EventSeverity.WARNING)
            }
            stateStore.appendPolledEvents(outcome.events)
            val nowMs = attendanceRepository.lastKnownServerTimeMillis() ?: System.currentTimeMillis()
            stateStore.updateDevice(device.key) { it.copy(lastPollAtMs = nowMs) }
            stateStore.update { it.copy(lastPollTimeText = ServerTimeParser.formatVietnamTime(nowMs)) }
            if (outcome.authError && handleApiAuthError()) {
                flushPendingQueueNow(forceTryNetwork = true)
            } else if (outcome.authError) {
                return
            }
        }

        val snap = stateStore.current
        if (snap.isRunning && snap.connectedCount == 0 && snap.hasLanOrWifi) {
            if (++runningOfflineCycles >= 2) { runningOfflineCycles = 0; onAutoDiscoverNeeded() }
        } else {
            runningOfflineCycles = 0
        }
    }

    private suspend fun tryReconnectOfflineWithBackoff(device: DeviceConfig) {
        val skipLeft = synchronized(offlineBackoffByKey) { offlineBackoffByKey[device.key] ?: 0 }
        if (skipLeft > 0 && stateStore.current.connectedCount > 0) {
            synchronized(offlineBackoffByKey) { offlineBackoffByKey[device.key] = skipLeft - 1 }; return
        }
        if (reconnectOfflineDevice(device, 1, true)) {
            synchronized(offlineBackoffByKey) { offlineBackoffByKey.remove(device.key) }; sendHeartbeatNow()
        } else {
            synchronized(offlineBackoffByKey) { offlineBackoffByKey[device.key] = OFFLINE_BACKOFF_CYCLES }
        }
    }

    private suspend inline fun runSafe(block: () -> Unit) {
        try { block() } catch (ce: CancellationException) { throw ce } catch (t: Throwable) {
            stateStore.appendSystemEvent("Hệ thống", "-", "Lỗi vòng nền: ${t.message ?: t.javaClass.simpleName}", EventSeverity.ERROR)
        }
    }
    companion object {
        private const val AUTO_RECONNECT_INTERVAL_MS = 8_000L; private const val AUTH_MONITOR_INTERVAL_MS = 5 * 60_000L
        private const val POLL_FREEZE_THRESHOLD_MS = 180_000L; private const val OFFLINE_BACKOFF_CYCLES = 4
        private const val BG_REDISCOVER_CYCLES = 15 // ~2 phút mới dò lại DHCP 1 lần
        private const val MAX_BG_AUTO_REDISCOVER = 2
        private const val SERVER_OUTAGE_COOLDOWN_MS = 15_000L
        private const val OFFLINE_FLUSH_RETRY_INTERVAL_MS = 15_000L
    }
}
