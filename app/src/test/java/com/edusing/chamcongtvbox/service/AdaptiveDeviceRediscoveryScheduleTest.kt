package com.edusing.chamcongtvbox.service

import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.AttendanceLog
import com.edusing.chamcongtvbox.domain.model.BrandingConfig
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceHeartbeatItem
import com.edusing.chamcongtvbox.domain.model.LoginResult
import com.edusing.chamcongtvbox.domain.model.SavedAccount
import com.edusing.chamcongtvbox.domain.model.ServerCheckInResult
import com.edusing.chamcongtvbox.domain.protocol.FkConnectionInfo
import com.edusing.chamcongtvbox.domain.protocol.FkDeviceGateway
import com.edusing.chamcongtvbox.domain.protocol.FkErrorCode
import com.edusing.chamcongtvbox.domain.protocol.FkResult
import com.edusing.chamcongtvbox.domain.protocol.FkUserCredential
import com.edusing.chamcongtvbox.domain.repository.AttendanceRepository
import com.edusing.chamcongtvbox.domain.repository.AuthRepository
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.repository.InternetStatus
import com.edusing.chamcongtvbox.domain.usecase.ClearDeviceLogsUseCase
import com.edusing.chamcongtvbox.domain.usecase.PendingCheckInQueue
import com.edusing.chamcongtvbox.domain.usecase.PollAttendanceUseCase
import com.edusing.chamcongtvbox.domain.usecase.SendHeartbeatUseCase
import com.edusing.chamcongtvbox.domain.usecase.ValidateCredentialsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveDeviceRediscoveryScheduleTest {

    @Test
    fun singleDisconnect_progressesSmoothlyFrom1MinUpTo30MinCap_andNeverStops() {
        var now = 1_000_000L
        val schedule = AdaptiveDeviceRediscoverySchedule { now }

        val first = schedule.ensureScheduledOnDisconnect(now)
        assertTrue(first.active)
        assertEquals(1, first.intervalMinutes)
        assertEquals(60L, first.nextProbeInSeconds)
        assertFalse(schedule.isProbeDue(now + 59_000L))
        assertTrue(schedule.isProbeDue(now + 60_000L))

        val expectedLadder = listOf(2, 3, 5, 10, 15, 20, 30, 30, 30)
        for (expectedMin in expectedLadder) {
            now += schedule.snapshot(now).intervalMinutes * 60_000L
            assertTrue(schedule.isProbeDue(now))
            val next = schedule.onProbeCompleted(recoveredAll = false, nowMs = now)
            assertTrue(next.active)
            assertEquals(expectedMin, next.intervalMinutes)
        }
    }

    @Test
    fun highFrequencyFlappingDisconnects_escalateInitialInterval_andClearAfter10MinStableUptime() {
        var now = 5_000_000L
        val schedule = AdaptiveDeviceRediscoverySchedule { now }

        // Lần rớt 1 -> 1 phút
        assertEquals(1, schedule.ensureScheduledOnDisconnect(now).intervalMinutes)
        now += 20_000L
        schedule.onAllConnectedTick(now)

        // Lần rớt 2 trong 30 phút -> bắt đầu từ 2 phút
        now += 25_000L
        assertEquals(2, schedule.ensureScheduledOnDisconnect(now).intervalMinutes)
        now += 20_000L
        schedule.onAllConnectedTick(now)

        // Lần rớt 3 -> bắt đầu từ 3 phút
        now += 25_000L
        assertEquals(3, schedule.ensureScheduledOnDisconnect(now).intervalMinutes)
        now += 20_000L
        schedule.onAllConnectedTick(now)

        // Lần rớt 4 -> bắt đầu từ 5 phút
        now += 25_000L
        assertEquals(5, schedule.ensureScheduledOnDisconnect(now).intervalMinutes)
        now += 20_000L
        schedule.onAllConnectedTick(now)

        // Lần rớt 5 (tần suất cao >= 5 lần / 30p) -> bắt đầu thẳng từ 10 phút
        now += 25_000L
        val flap5 = schedule.ensureScheduledOnDisconnect(now)
        assertEquals(10, flap5.intervalMinutes)
        assertEquals(5, flap5.disconnectFrequency30m)

        // Khi kết nối lại và duy trì ổn định liên tục >= 10 phút -> xóa phạt tần suất, rớt mới quay về 1 phút
        now += 10_000L
        schedule.onProbeCompleted(recoveredAll = true, nowMs = now)
        now += 10 * 60_000L + 1_000L
        schedule.onAllConnectedTick(now)

        now += 30_000L
        val afterStable = schedule.ensureScheduledOnDisconnect(now)
        assertEquals(1, afterStable.intervalMinutes)
        assertEquals(1, afterStable.disconnectFrequency30m)
    }

    @Test
    fun loopRunner_honors1To30MinRediscoverySchedule_withoutSpammingBetweenIntervals() = runBlocking {
        var now = 10_000_000L
        val dev = DeviceConfig(ip = "192.168.1.201", port = 5005, name = "Máy Cổng Chính")
        var handleAvailable: Int? = null
        var discoverFindsMachine = false
        var partialRediscoverCalls = 0

        val cfgRepo = object : ConfigRepository {
            private val flow = MutableStateFlow(
                AppConfig(
                    apiDomain = "https://api.paluzz.com",
                    accountId = "100",
                    username = "admin",
                    password = "123",
                    token = "tok",
                    devices = listOf(dev),
                    autoStartRunning = true,
                )
            )
            override val configFlow: StateFlow<AppConfig> = flow
            override fun getConfig(): AppConfig = flow.value
            override fun getBranding(): BrandingConfig = BrandingConfig.forMode(flow.value.mode)
            override suspend fun saveConfig(config: AppConfig) { flow.value = config }
            override suspend fun updateDevices(devices: List<DeviceConfig>) { flow.value = flow.value.copy(devices = devices) }
            override suspend fun setAutoStartRunning(enabled: Boolean) { flow.value = flow.value.copy(autoStartRunning = enabled) }
            override suspend fun switchMode(mode: com.edusing.chamcongtvbox.domain.model.AppMode) = flow.value
            override suspend fun upsertSavedAccount(account: SavedAccount) {}
            override suspend fun removeSavedAccount(username: String) {}
            override suspend fun clearActiveCredentials() {}
        }
        val attRepo = object : AttendanceRepository {
            override suspend fun submitCheckInOut(apiDomain: String, accountId: String, studentCardId: String, device: DeviceConfig) =
                ServerCheckInResult(true, "08:00:00", 1L, "OK")
            override suspend fun sendHeartbeat(apiDomain: String, accountId: String, primaryMachineNo: Int, running: Boolean, devices: List<DeviceHeartbeatItem>) {}
            override fun lastKnownServerTimeMillis(): Long? = null
        }
        val authRepo = object : AuthRepository {
            override suspend fun login(apiDomain: String, username: String, password: String) = LoginResult(true, accountId = "100")
            override suspend fun testServerConnection(apiDomain: String) = "OK"
        }
        val stubGw = object : FkDeviceGateway {
            override suspend fun connect(machineNo: Int, ip: String, port: Int, timeoutMs: Int, netPassword: Int, license: Int, useUdp: Boolean) = FkResult.fail<FkConnectionInfo>(FkErrorCode.ERR_COMM)
            override suspend fun disconnect(handle: Int) {}
            override suspend fun disconnectAll() {}
            override suspend fun enableDevice(handle: Int, enable: Boolean) = FkResult.ok(Unit)
            override suspend fun loadGeneralLogData(handle: Int, readMark: Boolean) = FkResult.fail<List<AttendanceLog>>(FkErrorCode.ERR_LOG_END)
            override suspend fun emptyGeneralLogData(handle: Int) = FkResult.ok(Unit)
            override suspend fun readAllUserIds(handle: Int) = FkResult.ok(emptyList<FkUserCredential>())
            override suspend fun putCardEnrollData(handle: Int, enrollNumber: Int, cardNumber: Int, privilege: Int) = FkResult.ok(Unit)
            override suspend fun setUserName(handle: Int, enrollNumber: Int, name: String) = FkResult.ok(Unit)
            override suspend fun saveEnrollData(handle: Int) = FkResult.ok(Unit)
            override suspend fun deleteEnrollData(handle: Int, enrollNumber: Int, backupNumber: Int) = FkResult.ok(Unit)
            override suspend fun getUserName(handle: Int, enrollNumber: Int) = FkResult.ok("")
            override fun getConnectionInfo(handle: Int): FkConnectionInfo? = null
        }
        val store = EngineStateStore(attRepo).apply {
            syncConfiguredDevices(listOf(dev))
            update { it.copy(hasLanOrWifi = true, internetStatus = InternetStatus.ONLINE) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val runner = AttendanceLoopRunner(
            scope = scope,
            configRepository = cfgRepo,
            attendanceRepository = attRepo,
            stateStore = store,
            clearDeviceLogsUseCase = ClearDeviceLogsUseCase(stubGw),
            pollAttendanceUseCase = PollAttendanceUseCase(stubGw, attRepo),
            sendHeartbeatUseCase = SendHeartbeatUseCase(attRepo),
            validateCredentialsUseCase = ValidateCredentialsUseCase(authRepo, cfgRepo),
            deviceIoMutex = Mutex(),
            getHandle = { handleAvailable },
            reconnectOfflineDevice = { _, _, _ -> handleAvailable != null },
            reconnectAfterCommError = { false },
            onAutoResumeNeeded = {},
            onAutoDiscoverNeeded = {},
            onPollFreezeDetected = {},
            onAuthInvalid = {},
            onPartialRediscoverNeeded = {
                partialRediscoverCalls++
                if (discoverFindsMachine) handleAvailable = 7
                handleAvailable != null
            },
            monotonicClockMs = { now },
        )

        // Lần kiểm tra đầu tiên khi mất kết nối: lên lịch 1 phút, chưa quét LAN ngay
        runner.evaluateAndRunAdaptiveRediscovery(listOf(dev), autoResume = true)
        assertEquals(0, partialRediscoverCalls)
        assertTrue(store.current.autoRediscover.active)
        assertEquals(1, store.current.autoRediscover.intervalMinutes)

        // Sau 30 giây (< 1 phút): vẫn KHÔNG được quét LAN dồn dập
        now += 30_000L
        runner.evaluateAndRunAdaptiveRediscovery(listOf(dev), autoResume = true)
        assertEquals(0, partialRediscoverCalls)

        // Đủ 1 phút (60 giây): tự động kích hoạt lượt dò 1 -> chưa thấy máy -> nâng lên 2 phút
        now += 30_000L
        runner.evaluateAndRunAdaptiveRediscovery(listOf(dev), autoResume = true)
        assertEquals(1, partialRediscoverCalls)
        assertEquals(2, store.current.autoRediscover.intervalMinutes)

        // Sau thêm 1 phút (mới được 1/2 chu kỳ 2 phút): chưa dò
        now += 60_000L
        runner.evaluateAndRunAdaptiveRediscovery(listOf(dev), autoResume = true)
        assertEquals(1, partialRediscoverCalls)

        // Đủ 2 phút & máy chấm công bật nguồn lại (đổi IP mới): tự động dò thấy -> tắt lịch dò
        now += 60_000L
        discoverFindsMachine = true
        runner.evaluateAndRunAdaptiveRediscovery(listOf(dev), autoResume = true)
        assertEquals(2, partialRediscoverCalls)
        assertFalse(store.current.autoRediscover.active)

        scope.cancel()
    }
}
