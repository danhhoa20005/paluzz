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
    private val onPartialRediscoverNeeded: (suspend () -> Boolean)? = null,
    private val isDeviceAuthLocked: (String) -> Boolean = { false },
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var pollJob: Job? = null
    private var autoReconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var authMonitorJob: Job? = null
    private val lastPollHeartbeatMs = AtomicLong(0L)
    private val quickRetryGrantedKeys = mutableSetOf<String>()
    private val rediscoverySchedule = AdaptiveDeviceRediscoverySchedule(monotonicClockMs)
    private val serverCooldownUntilMs = AtomicLong(0L)
    private val lastOfflineFlushTryMs = AtomicLong(0L)
    private val pollWakeChannel = Channel<Unit>(Channel.CONFLATED)

    fun resetOfflineBackoff(clearFrequencyHistory: Boolean = true) {
        synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.clear() }
        serverCooldownUntilMs.set(0L)
        val snap = rediscoverySchedule.reset(clearFrequencyHistory = clearFrequencyHistory)
        stateStore.update { it.copy(autoRediscover = snap) }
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
        if (cfg.isLoggedIn && !snap.isRunning && !snap.isDiscovering && !snap.isBusy) {
            evaluateAndRunAdaptiveRediscovery(cfg.devices, cfg.autoStartRunning)
        }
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
            if (snap.autoRediscover.active) add("Tự dò:${snap.autoRediscover.intervalMinutes}p")
            if (snap.lastAutoPushText.isNotBlank()) add("Đẩy:${snap.lastAutoPushText}")
        }
        sendHeartbeatUseCase(configRepository.getBranding().normalizeApiDomain(cfg.apiDomain), cfg.accountId, snap.isRunning, snap.devices, parts.joinToString(" | "))
    }

    /**
     * Điều phối tự động dò lại thiết bị bị ngắt kết nối với chu kỳ thích ứng tăng dần từ **1 phút -> 30 phút** tùy tần suất:
     * - Ngay lần đầu phát hiện thiết bị đứt: cho phép thử nối nhanh 1 lần vào IP đã lưu (0 quét toàn mạng LAN).
     * - Nếu vẫn chưa nối được: lên lịch tự động dò lại (nối IP lưu + quét LAN tìm IP DHCP mới) tăng dần `1p -> 2p -> 3p -> 5p -> 10p -> 15p -> 20p -> 30p`,
     *   tự nhảy bậc cao hơn nếu thiết bị chập chờn rớt nhiều lần trong 30 phút, và không bao giờ dừng hẳn.
     */
    internal suspend fun evaluateAndRunAdaptiveRediscovery(devices: List<DeviceConfig>, autoResume: Boolean) {
        val eligibleDevices = devices.filterNot { isDeviceAuthLocked(it.key) }
        val nowMs = monotonicClockMs()
        if (eligibleDevices.isEmpty()) {
            val clean = rediscoverySchedule.onAllConnectedTick(nowMs)
            if (stateStore.current.autoRediscover != clean) {
                stateStore.update { it.copy(autoRediscover = clean) }
            }
            return
        }

        val offlineDevices = eligibleDevices.filter { getHandle(it.key) == null }
        if (offlineDevices.isEmpty()) {
            synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.clear() }
            val clean = rediscoverySchedule.onAllConnectedTick(nowMs)
            if (stateStore.current.autoRediscover != clean) {
                stateStore.update { it.copy(autoRediscover = clean) }
            }
            return
        }

        // Cho phép thử nối nhẹ 1 lần tức thì vào IP cũ ngay khi vừa phát hiện rớt (trước khi bước vào chu kỳ 1p..30p)
        var fastRecoveredAny = false
        for (dev in offlineDevices) {
            val allowFastOnce = synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.add(dev.key) }
            if (allowFastOnce && reconnectOfflineDevice(dev, 1, true)) {
                fastRecoveredAny = true
            }
        }
        if (fastRecoveredAny) {
            sendHeartbeatNow()
            if (autoResume && !stateStore.current.isRunning && stateStore.current.connectedCount > 0) {
                onAutoResumeNeeded()
            }
            if (eligibleDevices.all { getHandle(it.key) != null }) {
                synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.clear() }
                val clean = rediscoverySchedule.onAllConnectedTick(monotonicClockMs())
                stateStore.update { it.copy(autoRediscover = clean) }
                return
            }
        }

        val scheduledSnap = rediscoverySchedule.ensureScheduledOnDisconnect(nowMs)
        publishRediscoveryHintOnOfflineDevices(offlineDevices, scheduledSnap)

        if (!rediscoverySchedule.isProbeDue(nowMs)) return
        if (stateStore.current.isDiscovering || stateStore.current.isBusy) return

        stateStore.appendSystemEvent(
            "Tự dò thiết bị",
            "-",
            "Đang tự động dò lại thiết bị mất kết nối (chu kỳ ${scheduledSnap.intervalMinutes} phút — lần ${scheduledSnap.consecutiveAttempts + 1})...",
            EventSeverity.INFO,
        )

        var anyReconnected = false
        for (dev in eligibleDevices) {
            if (getHandle(dev.key) != null) continue
            if (reconnectOfflineDevice(dev, 1, true)) anyReconnected = true
        }

        var allRecovered = eligibleDevices.all { getHandle(it.key) != null }
        if (!allRecovered && stateStore.current.hasLanOrWifi) {
            if (onPartialRediscoverNeeded != null) {
                allRecovered = onPartialRediscoverNeeded.invoke()
            } else if (stateStore.current.connectedCount == 0) {
                onAutoDiscoverNeeded()
                allRecovered = eligibleDevices.all { getHandle(it.key) != null }
            }
        }

        val afterNowMs = monotonicClockMs()
        val afterSnap = rediscoverySchedule.onProbeCompleted(recoveredAll = allRecovered, nowMs = afterNowMs)
        if (allRecovered) {
            synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.clear() }
            stateStore.update { it.copy(autoRediscover = afterSnap) }
            stateStore.appendSystemEvent("Tự dò thiết bị", "-", "Đã tự động dò thấy và kết nối lại đủ máy chấm công.", EventSeverity.SUCCESS)
            sendHeartbeatNow()
            if (autoResume && !stateStore.current.isRunning && stateStore.current.connectedCount > 0) {
                onAutoResumeNeeded()
            }
        } else {
            val remainingOffline = eligibleDevices.filter { getHandle(it.key) == null }
            publishRediscoveryHintOnOfflineDevices(remainingOffline, afterSnap)
            stateStore.appendSystemEvent(
                "Tự dò thiết bị",
                "-",
                "Thiết bị vẫn chưa phản hồi — hẹn tự động dò lại sau ${afterSnap.intervalMinutes} phút (tối đa 30 phút).",
                EventSeverity.WARNING,
            )
            if (anyReconnected || stateStore.current.connectedCount > 0) {
                sendHeartbeatNow()
                if (autoResume && !stateStore.current.isRunning) onAutoResumeNeeded()
            }
        }
    }

    private fun publishRediscoveryHintOnOfflineDevices(offlineDevices: List<DeviceConfig>, snap: AutoRediscoverSnapshot) {
        stateStore.update { cur ->
            val offlineKeys = offlineDevices.map { it.key }.toSet()
            val updatedDevs = cur.devices.map { d ->
                if (!d.isConnected && d.config.key in offlineKeys && snap.active && snap.summaryText.isNotBlank()) {
                    d.copy(statusText = "Mất kết nối · ${snap.summaryText}")
                } else d
            }
            cur.copy(devices = updatedDevs, autoRediscover = snap)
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
            if (handle == null) continue
            synchronized(quickRetryGrantedKeys) { quickRetryGrantedKeys.remove(device.key) }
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

        if (stateStore.current.isRunning) {
            evaluateAndRunAdaptiveRediscovery(cfg.devices, autoResume = true)
        }
    }

    private suspend inline fun runSafe(block: () -> Unit) {
        try { block() } catch (ce: CancellationException) { throw ce } catch (t: Throwable) {
            stateStore.appendSystemEvent("Hệ thống", "-", "Lỗi vòng nền: ${t.message ?: t.javaClass.simpleName}", EventSeverity.ERROR)
        }
    }
    companion object {
        private const val AUTO_RECONNECT_INTERVAL_MS = 8_000L
        private const val AUTH_MONITOR_INTERVAL_MS = 5 * 60_000L
        private const val POLL_FREEZE_THRESHOLD_MS = 180_000L
        private const val SERVER_OUTAGE_COOLDOWN_MS = 15_000L
        private const val OFFLINE_FLUSH_RETRY_INTERVAL_MS = 15_000L
    }
}
