package com.edusing.chamcongtvbox.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.edusing.chamcongtvbox.AttendanceTvApp
import com.edusing.chamcongtvbox.R
import com.edusing.chamcongtvbox.domain.repository.InternetStatus
import com.edusing.chamcongtvbox.presentation.MainActivity
import com.edusing.chamcongtvbox.service.web.LocalWebConsoleServer
import com.edusing.chamcongtvbox.service.web.WebConsoleStatusSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Dịch vụ nền 24/7 (`ForegroundService`) tối ưu không chạm cho Android TV Box và điện thoại:
 * - Giữ CPU không ngủ sâu (`PARTIAL_WAKE_LOCK`) và giữ Wi-Fi hiệu năng cao (`WifiLock`).
 * - Gắn [NetworkStateObserver] kép để phát hiện ngay mọi biến động Wi-Fi/LAN/Internet và tự phục hồi toàn diện.
 */
class AttendanceForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkObserver: NetworkStateObserver? = null
    private var webConsole: LocalWebConsoleServer? = null

    @Volatile
    private var initializedAfterUnlock = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (!startForegroundSafe(buildNotification("Đang khởi động cầu nối chấm công..."))) {
            return
        }
        if (!TvAutoBootHelper.isUserUnlocked(applicationContext)) {
            AttendanceTvApp.scheduleBootWakeupAlarms(applicationContext, longArrayOf(3_000L, 8_000L, 18_000L))
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return
        }
        ensureDaemonInitializedOnce()
    }

    private fun ensureDaemonInitializedOnce() {
        if (initializedAfterUnlock) return
        initializedAfterUnlock = true

        val container = (application as AttendanceTvApp).container
        val engine = container.attendanceEngine
        // Lùi tự dò quyền Root/ADB ngầm sau 25 giây để lúc TV Box vừa bật nguồn mở thẳng vào App 0 độ trễ
        serviceScope.launch(Dispatchers.IO) {
            delay(25_000L)
            StartupPermissionsHelper.autoProvisionZeroTouchIfCapable(applicationContext)
        }
        engine.startBackgroundMonitors()
        container.appUpdateCoordinator.startBackgroundLoop()
        ServiceEnhancementsObserver.attach(serviceScope, container)
        acquireLocks()
        networkObserver = NetworkStateObserver(this, engine).also { it.register() }
        val apiHandler = WebConsoleStatusSerializer.createApiHandler(this, container) { webConsole?.refreshPublishedUrl() }
        container.activeApiHandler = apiHandler
        webConsole = LocalWebConsoleServer(
            context = this,
            apiHandler = apiHandler,
            hostsProvider = {
                val cfg = container.configRepository.getConfig()
                val centralSnap = container.centralClient.state.value
                val hw = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getFast(applicationContext)
                val sid = centralSnap.shortId.ifBlank {
                    com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getAssignedShortId(applicationContext)
                }
                com.edusing.chamcongtvbox.service.web.BoxLocalhostIdentity.buildIdentityHosts(
                    shortId = sid,
                    boxName = centralSnap.boxName,
                    orgOrGroup = centralSnap.groupName.ifBlank { cfg.orgName.ifBlank { cfg.username } },
                    hwBoxId = hw.hwBoxId,
                    configuredHost = cfg.safeLocalHostName,
                )
            },
            onHikvisionWebhook = container::handleHikvisionWebhook,
            onPortBound = { port -> container.activeWebConsolePort = port },
            onListeningUrlChanged = engine::updateWebConsoleUrl,
        ).also { it.start() }
        container.centralClient.start()

        // Vòng tự phục hồi phần cứng 24/7 mỗi 60 giây: giữ khóa thức CPU/Wi-Fi & tự khôi phục dịch vụ điều khiển từ xa nếu ROM thu hồi
        serviceScope.launch(Dispatchers.IO) {
            while (true) {
                delay(60_000L)
                runCatching {
                    if (wakeLock?.isHeld != true || wifiLock?.isHeld != true) {
                        acquireLocks()
                    }
                    container.centralClient.start()
                }
            }
        }

        serviceScope.launch {
            var prevHadLan = false
            var prevInternetOnline = false
            var prevCentralSignal = ""
            combine(engine.state, container.configRepository.configFlow) { snapshot, cfg ->
                if (snapshot.hasLanOrWifi && (!prevHadLan || snapshot.webConsoleUrl.isBlank())) {
                    webConsole?.refreshPublishedUrl()
                }
                prevHadLan = snapshot.hasLanOrWifi
                val isOnlineNow = snapshot.internetStatus == InternetStatus.ONLINE
                if (!prevInternetOnline && isOnlineNow) {
                    container.appUpdateCoordinator.triggerBackgroundCheckIfDue()
                }
                prevInternetOnline = isOnlineNow
                val topEv = snapshot.events.firstOrNull()
                val evKey = if (topEv != null) "${topEv.timeText}:${topEv.cardId}:${topEv.message}" else ""
                val signal = "${cfg.mode.code}|${cfg.username}|${snapshot.isRunning}|${snapshot.connectedCount}|${snapshot.totalCheckInsToday}|${snapshot.pendingCheckInCount}|${snapshot.internetStatus}|$evKey"
                if (signal != prevCentralSignal) {
                    prevCentralSignal = signal
                    webConsole?.scheduleLiveWsBroadcast()
                    container.centralClient.notifyConfigOrNetworkChanged()
                }
                val title = container.configRepository.getBranding().shortAppName
                val body = when {
                    snapshot.wifiHardwareDisabled -> "Wi-Fi đang tắt — hãy bật Wi-Fi để tự nối lại & chờ quét"
                    !snapshot.hasLanOrWifi -> "Mất kết nối Wi-Fi/LAN — đang tự nối lại..."
                    snapshot.internetStatus == InternetStatus.OFFLINE -> "Mất mạng Internet — đang kiểm tra & tự kết nối lại..."
                    snapshot.internetStatus == InternetStatus.RECOVERING || snapshot.isDiscovering -> "Đã có mạng — đang tự quét & kết nối máy quét mặt..."
                    snapshot.isRunning -> "Đang chờ quét 24/7 • ${snapshot.connectedCount}/${snapshot.totalDeviceCount} máy • ${snapshot.totalCheckInsToday} lượt"
                    else -> "Sẵn sàng • ${snapshot.connectedCount}/${snapshot.totalDeviceCount} máy kết nối"
                }
                title to body
            }
                .distinctUntilChanged()
                .collect { (title, text) -> updateNotification(title, text) }
        }
        serviceScope.launch {
            combine(container.appUpdateCoordinator.state, container.centralClient.state) { u, c -> u to c }
                .distinctUntilChanged()
                .collect { webConsole?.scheduleLiveWsBroadcast() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            startForegroundSafe(buildNotification("Đang dừng dịch vụ chấm công..."))
            if (TvAutoBootHelper.isUserUnlocked(applicationContext)) {
                val container = (application as AttendanceTvApp).container
                serviceScope.launch(Dispatchers.IO) {
                    runCatching { container.attendanceEngine.disconnectAllAndStop() }
                }
            }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundSafe(buildNotification("Đang duy trì cầu nối chấm công 24/7..."))) {
            return START_NOT_STICKY
        }
        if (!TvAutoBootHelper.isUserUnlocked(applicationContext)) {
            AttendanceTvApp.scheduleBootWakeupAlarms(applicationContext, longArrayOf(3_000L, 8_000L, 18_000L))
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        ensureDaemonInitializedOnce()

        val container = (application as AttendanceTvApp).container
        val engine = container.attendanceEngine
        serviceScope.launch(Dispatchers.IO) {
            when (intent?.action) {
                ACTION_BOOT_AUTOSTART -> {
                    engine.startBackgroundMonitors()
                    val forcedAfterReboot = SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext)
                    var cfg = container.configRepository.getConfig()
                    if ((cfg.autoStartOnBoot || forcedAfterReboot) && !cfg.isLoggedIn && cfg.rememberAccount && cfg.username.isNotBlank() && cfg.password.isNotBlank()) {
                        runCatching { container.validateCredentialsUseCase() }
                        cfg = container.configRepository.getConfig()
                    }
                    if (cfg.autoStartOnBoot || forcedAfterReboot) {
                        SystemRebootAndBootBridge.runPostBootForegroundBurst(applicationContext, serviceScope)
                        if (cfg.isLoggedIn) {
                            if (!cfg.autoStartRunning) container.configRepository.setAutoStartRunning(true)
                            engine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                        }
                    }
                }
                else -> engine.startBackgroundMonitors()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Bắn Broadcast về BootReceiver thay vì PendingIntent.getForegroundService để không bị chặn FGS trên Android 12–15
        runCatching {
            val app = application as? AttendanceTvApp
            val cfg = app?.containerOrNullIfUnlocked()?.configRepository?.getConfig()
            if (cfg == null || cfg.autoStartOnBoot) {
                AttendanceTvApp.scheduleBootWakeupAlarms(applicationContext, longArrayOf(2_000L, 6_000L))
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeoutSafe()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeoutSafe()
    }

    private fun handleForegroundTimeoutSafe() {
        runCatching {
            AttendanceTvApp.scheduleBootWakeupAlarms(applicationContext, longArrayOf(2_500L, 7_500L))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        val container = (application as? AttendanceTvApp)?.containerOrNullIfUnlocked()
        container?.activeApiHandler = null
        container?.centralClient?.stop()
        webConsole?.stop(); webConsole = null
        networkObserver?.unregister(); networkObserver = null
        releaseLocks(); serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafe(notification: Notification): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            return true
        } catch (_: Throwable) {
            val untypedOk = runCatching {
                startForeground(NOTIFICATION_ID, notification)
                true
            }.getOrDefault(false)
            if (untypedOk) return true
            runCatching {
                AttendanceTvApp.scheduleBootWakeupAlarms(applicationContext, longArrayOf(3_500L, 9_000L))
                stopSelf()
            }
            return false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(CHANNEL_ID, "Dịch vụ chấm công 24/7", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Giữ kết nối máy chấm công hoạt động liên tục trên TV Box"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String, title: String = getString(R.string.app_name)): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.brand_logo)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(title: String, contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText, title))
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AppTVBox::AttendanceWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "AppTVBox::AttendanceWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        private const val CHANNEL_ID = "chamcong_tvbox_service"
        private const val NOTIFICATION_ID = 1001
        private const val RESTART_REQUEST_CODE = 1002
        private const val BOOT_LAUNCHER_GUARD_DELAY_MS = 3_500L
        const val ACTION_START = "com.edusing.chamcongtvbox.ACTION_START"
        const val ACTION_BOOT_AUTOSTART = "com.edusing.chamcongtvbox.ACTION_BOOT_AUTOSTART"
        const val ACTION_STOP_SERVICE = "com.edusing.chamcongtvbox.ACTION_STOP_SERVICE"

        fun start(context: Context, fromBoot: Boolean = false) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, AttendanceForegroundService::class.java).apply {
                action = if (fromBoot) ACTION_BOOT_AUTOSTART else ACTION_START
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Throwable) {
                try {
                    appCtx.startService(intent)
                } catch (_: Throwable) {
                    if (fromBoot) {
                        SystemRebootAndBootBridge.fireBootFullScreenWakeupNotification(appCtx)
                        AttendanceTvApp.scheduleBootWakeupAlarms(appCtx, longArrayOf(2_000L, 6_000L))
                    }
                }
            }
        }
    }
}
