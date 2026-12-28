package com.edusing.chamcongtvbox.presentation

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.graphics.Color as AndroidColor
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.edusing.chamcongtvbox.AttendanceTvApp
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.di.AppContainer
import com.edusing.chamcongtvbox.di.AppViewModelFactory
import com.edusing.chamcongtvbox.domain.model.StartupPermissionType
import com.edusing.chamcongtvbox.domain.model.StartupPermissionsSnapshot
import com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceScreen
import com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceViewModel
import com.edusing.chamcongtvbox.presentation.components.AutoUpdateCountdownDialog
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.login.LoginScreen
import com.edusing.chamcongtvbox.presentation.login.LoginViewModel
import com.edusing.chamcongtvbox.presentation.main.AppShellScaffold
import com.edusing.chamcongtvbox.presentation.permissions.StartupPermissionsScreen
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.AppTvTheme
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassBackdrop
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice
import com.edusing.chamcongtvbox.service.AttendanceForegroundService
import com.edusing.chamcongtvbox.service.StartupPermissionsHelper
import com.edusing.chamcongtvbox.service.TvAutoBootHelper
import com.edusing.chamcongtvbox.service.remote.InAppWindowBridge
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import com.edusing.chamcongtvbox.service.remote.TvScreenMirrorService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Các màn hình cấp gốc của ứng dụng sau khi đã cấp đủ quyền bắt buộc lúc khởi động. */
private sealed interface AppScreen { data class Login(val notice: String? = null) : AppScreen; data object Shell : AppScreen; data class AddDevice(val session: Int) : AppScreen }

/**
 * Activity gốc:
 * - Chặn tại cổng **Cấp quyền bắt buộc** ngay khi vừa mở app (Tự động bật app, Bỏ giới hạn pin, Thông báo, OTA)
 *   trước khi vào màn hình Đăng nhập / Trạm trực.
 * - Khởi chạy dịch vụ nền 24/7 (`AttendanceForegroundService`) và giữ màn hình sáng khi đang trực.
 */
class MainActivity : ComponentActivity() {

    private val permissionsState = MutableStateFlow<StartupPermissionsSnapshot?>(null)
    private var notificationRequestedOnce = false
    private var roleHomeRequestStartedElapsedMs = 0L

    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshStartupPermissions()
        val snap = permissionsState.value
        if (snap?.allMandatoryGranted == true) {
            triggerCompanionPermissionsAutoRequest()
        }
    }
    private val roleHomeLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val elapsedMs = SystemClock.elapsedRealtime() - roleHomeRequestStartedElapsedMs
        refreshStartupPermissions()
        val nowHome = TvAutoBootHelper.isDefaultHomeLauncher(this)
        // Trên ROM Android TV khóa đổi Default Home Launcher (Allwinner HL2.0 Z3), ROLE_HOME tự hủy ngầm trong <= 2500ms -> chuyển thẳng sang mở quyền SYSTEM_ALERT_WINDOW (ACTION_MANAGE_OVERLAY_PERMISSION)!
        if (!nowHome && res.resultCode != Activity.RESULT_OK && elapsedMs in 0L..ROLE_HOME_AUTO_CANCEL_THRESHOLD_MS) {
            val openedOverlay = TvAutoBootHelper.openOverlayPermissionSettings(this)
            val msg = if (openedOverlay) {
                "ROM TV Box khóa đổi Launcher mặc định — hãy gạt BẬT 'Hiển thị trên ứng dụng khác' (hoặc Trợ năng) để tự mở thẳng vào App khi bật máy!"
            } else {
                "ROM TV Box khóa đổi Launcher mặc định — chỉ cần Bật Trợ năng là tự mở thẳng vào App 100% khi bật máy!"
            }
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private val mediaProjectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) TvScreenMirrorService.start(this, res.resultCode, res.data!!)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        InAppWindowBridge.attachActivity(this)
        observeMediaProjectionRequests()
        observeHomeRoleRequests()
        observeNextPermissionRequests()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        refreshStartupPermissions()
        AttendanceForegroundService.start(applicationContext, fromBoot = false)

        val container = (application as AttendanceTvApp).container
        val isTv = detectIsTvDevice(this, resources.configuration)
        val freshBootOrForced = android.os.SystemClock.elapsedRealtime() < 180_000L ||
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext)
        if (isTv || freshBootOrForced) {
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.applyWakeAndDismissKeyguard(this)
        }
        configureTvAlwaysAwake(isTv)
        observeKeepScreenOn(container, isTv)

        setContent {
            val perms by permissionsState.collectAsStateWithLifecycle()
            val eng by container.attendanceEngine.state.collectAsStateWithLifecycle()
            val central by container.centralClient.state.collectAsStateWithLifecycle()
            val rootSnap by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.collectAsStateWithLifecycle()
            val unlockBusy by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.unlockBusyFlow.collectAsStateWithLifecycle()
            val unlockBanner by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.unlockBannerFlow.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) {
                while (true) {
                    kotlinx.coroutines.delay(1_000L)
                    refreshStartupPermissions()
                }
            }
            AppTvTheme {
                LiquidGlassBackdrop {
                    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().displayCutoutPadding()) {
                        val snap = perms ?: StartupPermissionsHelper.evaluate(this@MainActivity)
                        val cfgNow = container.configRepository.getConfig()
                        if (!snap.allMandatoryGranted) {
                            StartupPermissionsScreen(
                                snapshot = snap,
                                webConsoleUrl = eng.webConsoleUrl,
                                shortId = central.shortId,
                                pairingCode = central.pairingCode,
                                rootShortLabel = rootSnap.shortLabel,
                                unlockBusy = unlockBusy,
                                unlockBanner = unlockBanner,
                                showDefaultPinHint = !cfgNow.isLoggedIn,
                                onRequestPermission = ::requestMandatoryPermission,
                                onEnableTvHomeLauncher = {
                                    val (_, msg) = TvAutoBootHelper.enableTvHomeLauncherAndPrompt(this@MainActivity)
                                    android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_LONG).show()
                                    refreshStartupPermissions()
                                },
                                onOpenAppDetails = {
                                    val (_, msg) = StartupPermissionsHelper.openAppDetailsSettings(this@MainActivity)
                                    android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_LONG).show()
                                    refreshStartupPermissions()
                                },
                                onRecheckNow = ::refreshStartupPermissions,
                            )
                        } else {
                            AttendanceTvRoot(container, isTvDevice = isTv) {
                                if (!TvAutoBootHelper.isDefaultHomeLauncher(this@MainActivity)) moveTaskToBack(true)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        InAppWindowBridge.attachActivity(this)
        TvAutoBootHelper.setAppInForeground(true)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.cancelBootFullScreenWakeupNotification(this)
        refreshStartupPermissions()
        launchMediaProjectionIfRequested()
        launchHomeRoleIfRequested()
        launchNextPermissionIfRequested()
        val c = (application as AttendanceTvApp).container
        c.attendanceEngine.onAppResumed()
        c.appUpdateCoordinator.triggerBackgroundCheckIfDue()
        TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(this)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.trySilentEnableAccessibilityFast(this)
        if (permissionsState.value?.allMandatoryGranted == true) {
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(0L)
        }
    }

    override fun onDestroy() {
        InAppWindowBridge.detachActivity(this)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) refreshStartupPermissions() }
    override fun onPause() { TvAutoBootHelper.setAppInForeground(false); super.onPause() }
    private fun refreshStartupPermissions() {
        val prevBlocked = permissionsState.value?.allMandatoryGranted == false
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.trySilentEnableAccessibilityFast(this)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(this)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(this)
        val next = StartupPermissionsHelper.evaluate(this)
        permissionsState.value = next
        if (prevBlocked && next.allMandatoryGranted) {
            triggerCompanionPermissionsAutoRequest()
        }
    }

    private fun triggerCompanionPermissionsAutoRequest() {
        StartupPermissionsHelper.autoRequestCompanionPermissionsOnce(this) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationRequestedOnce = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun requestMandatoryPermission(type: StartupPermissionType) {
        when (type) {
            StartupPermissionType.AUTO_LAUNCH_ON_BOOT -> {
                val (_, msg) = StartupPermissionsHelper.openAutoLaunchSettings(this)
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                refreshStartupPermissions()
            }
            StartupPermissionType.BATTERY_UNRESTRICTED -> StartupPermissionsHelper.openBatteryOptimizationSettings(this)
            StartupPermissionType.INSTALL_UPDATES -> StartupPermissionsHelper.openInstallUnknownAppsSettings(this)
            StartupPermissionType.REMOTE_ACCESSIBILITY -> {
                val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openOrEnableAccessibilityOneStep(this)
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                refreshStartupPermissions()
            }
            StartupPermissionType.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (StartupPermissionsHelper.shouldOpenNotificationSettingsDirectly(this, notificationRequestedOnce)) {
                        StartupPermissionsHelper.openNotificationSettings(this)
                    } else {
                        notificationRequestedOnce = true
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun configureTvAlwaysAwake(isTv: Boolean) {
        if (!isTv) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(true); setShowWhenLocked(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
    }

    private fun observeKeepScreenOn(container: AppContainer, isTv: Boolean) {
        if (isTv) return
        lifecycleScope.launch {
            container.attendanceEngine.state.map { it.isRunning }.distinctUntilChanged().collect { running ->
                if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun observeMediaProjectionRequests() {
        lifecycleScope.launch {
            InAppWindowBridge.projectionPromptTick.collect { if (it > 0L) launchMediaProjectionIfRequested() }
        }
    }

    private fun launchMediaProjectionIfRequested() {
        if (!TvAutoBootHelper.isAppInForeground() || !InAppWindowBridge.consumePendingProjectionPrompt()) return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        runCatching { mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent()) }
    }

    private fun observeHomeRoleRequests() {
        lifecycleScope.launch {
            InAppWindowBridge.homeRolePromptTick.collect { if (it > 0L) launchHomeRoleIfRequested() }
        }
    }

    private fun observeNextPermissionRequests() {
        lifecycleScope.launch {
            InAppWindowBridge.nextPermPromptTick.collect { if (it > 0L) launchNextPermissionIfRequested() }
        }
    }

    private fun launchNextPermissionIfRequested() {
        if (!TvAutoBootHelper.isAppInForeground() || !InAppWindowBridge.consumePendingNextPermissionPrompt()) return
        refreshStartupPermissions()
        val snap = permissionsState.value ?: StartupPermissionsHelper.evaluate(this)
        val next = snap.nextPending ?: return
        if (next.type == StartupPermissionType.AUTO_LAUNCH_ON_BOOT && snap.canSetHomeLauncher) {
            val (_, msg) = TvAutoBootHelper.enableTvHomeLauncherAndPrompt(this)
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
            refreshStartupPermissions()
        } else {
            requestMandatoryPermission(next.type)
        }
    }

    private fun launchHomeRoleIfRequested() {
        if (!TvAutoBootHelper.isAppInForeground() || !InAppWindowBridge.consumePendingHomeRolePrompt()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val launched = runCatching {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                    roleHomeRequestStartedElapsedMs = SystemClock.elapsedRealtime()
                    roleHomeLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_HOME))
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (!launched && !TvAutoBootHelper.isDefaultHomeLauncher(this)) {
                val (_, fbMsg) = TvAutoBootHelper.launchHomeSettingsOrChooserFallback(this)
                android.widget.Toast.makeText(this, fbMsg, android.widget.Toast.LENGTH_LONG).show()
            }
        } else {
            val (_, fbMsg) = TvAutoBootHelper.launchHomeSettingsOrChooserFallback(this)
            android.widget.Toast.makeText(this, fbMsg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        internal const val ROLE_HOME_AUTO_CANCEL_THRESHOLD_MS = 2_500L
    }
}

@Composable
private fun AttendanceTvRoot(container: AppContainer, isTvDevice: Boolean = false, onMoveToBackground: () -> Unit) {
    val factory = remember(container) { AppViewModelFactory(container) }
    val uiScope = rememberCoroutineScope()
    val engineSnap by container.attendanceEngine.state.collectAsStateWithLifecycle()
    val updateSnap by container.appUpdateCoordinator.state.collectAsStateWithLifecycle()
    val centralSnap by container.centralClient.state.collectAsStateWithLifecycle()
    var screen by remember { mutableStateOf<AppScreen>(if (container.configRepository.getConfig().isLoggedIn) AppScreen.Shell else AppScreen.Login()) }
    var suppressAutoLogin by remember { mutableStateOf(false) }
    var subScreenCounter by remember { mutableIntStateOf(1) }

    LaunchedEffect(container) {
        container.attendanceEngine.forceRelogin.collect { reason -> suppressAutoLogin = true; screen = AppScreen.Login(notice = reason) }
    }
    LaunchedEffect(container) {
        container.configRepository.configFlow.map { it.isLoggedIn }.distinctUntilChanged().collect { loggedIn ->
            if (loggedIn && screen is AppScreen.Login) { suppressAutoLogin = false; screen = AppScreen.Shell }
        }
    }

    BackHandler(enabled = screen is AppScreen.AddDevice) { screen = AppScreen.Shell }
    BackHandler(enabled = screen is AppScreen.Shell && engineSnap.isRunning) { onMoveToBackground() }

    when (val dest = screen) {
        is AppScreen.Login -> {
            val vm: LoginViewModel = viewModel(key = "login", factory = factory)
            LaunchedEffect(dest.notice) { dest.notice?.let(vm::setNoticeBanner) }
            LaunchedEffect(suppressAutoLogin) { if (!suppressAutoLogin) vm.startAutoLoginIfSaved() }
            LaunchedEffect(vm) {
                vm.loginSuccessEvent.collect { suppressAutoLogin = false; screen = AppScreen.Shell }
            }
            LoginScreen(
                viewModel = vm,
                webConsoleUrl = engineSnap.webConsoleUrl,
                centralPairingCode = centralSnap.pairingCode,
                centralShortId = centralSnap.shortId,
                centralConnected = centralSnap.connected,
                centralServerLabel = centralSnap.activeServerUrl.ifBlank { "cmis.io.vn" },
            )
        }

        AppScreen.Shell -> {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            LaunchedEffect(Unit) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val forcedAfterBoot = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.consumePendingBootStraightIntoApp(ctx.applicationContext)
                    val cfg = container.configRepository.getConfig()
                    if (cfg.isLoggedIn && (forcedAfterBoot || cfg.autoStartRunning || cfg.autoStartOnBoot) && !container.attendanceEngine.state.value.isRunning) {
                        if (!cfg.autoStartRunning) container.configRepository.setAutoStartRunning(true)
                        container.attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
                    }
                }
            }
            AppShellScaffold(
                container = container,
                factory = factory,
                onOpenAddDevice = {
                    container.attendanceEngine.stopDiscovery()
                    screen = AppScreen.AddDevice(++subScreenCounter)
                },
                onLoggedOut = { suppressAutoLogin = true; screen = AppScreen.Login() },
            )
        }
        is AppScreen.AddDevice -> {
            val vm: AddDeviceViewModel = viewModel(key = "add_device_${dest.session}", factory = factory)
            AddDeviceScreen(viewModel = vm, onBack = { screen = AppScreen.Shell })
        }
    }

    if (updateSnap.shouldAutoPromptNow) {
        val verCode = updateSnap.availableRelease?.versionCode ?: 0
        if (isTvDevice || updateSnap.installMode.isSilentCapable) {
            // Trên Android TV Box: bỏ qua hoàn toàn hộp thoại hỏi "Cài ngay / Để sau", tự động kích hoạt cài đặt ngay lập tức!
            LaunchedEffect(verCode) {
                container.appUpdateCoordinator.markAutoPrompted(verCode)
                container.appUpdateCoordinator.downloadAndInstallNow(allowInteractiveFallback = true)
            }
        } else {
            AutoUpdateCountdownDialog(
                updateState = updateSnap,
                onInstallNow = {
                    container.appUpdateCoordinator.markAutoPrompted(verCode)
                    uiScope.launch { container.appUpdateCoordinator.downloadAndInstallNow(allowInteractiveFallback = true) }
                },
                onSnooze = { container.appUpdateCoordinator.dismissUpdateBanner(verCode) },
            )
        }
    }
}
