package com.edusing.chamcongtvbox.service

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.presentation.MainActivity
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Cầu nối can thiệp hệ thống Android TV Box toàn diện (tích hợp sẵn trọn bộ "Cách 2: Mở khóa vĩnh viễn 1 chạm" ngay trong App):
 * 1. **Mở khóa toàn quyền TV Box 1 chạm (`unlockAllTvBoxPermissionsOneClick`)** ngay trên TV không cần máy tính:
 *    - Xin & kích hoạt Root đa giao thức (`su -c`, `su 0 sh` stdin, mở rộng PATH, `setenforce 0`) + Allwinner `SystemMix` + Cầu nối ADB nội bộ `5555` (`ADB_AUTH_RSAPUBLICKEY`).
 *    - Tự cấp `WRITE_SECURE_SETTINGS`, tự bật `AccessibilityService`, tự nâng quyền `Device Owner`, tự ghi khóa RSA vào `/data/misc/adb/adb_keys`,
 *      mở khóa tự cập nhật APK ngầm 100%, tắt chế độ ngủ Wi-Fi/HDMI và ép tự vào thẳng App khi bật nguồn.
 * 2. **Khởi động lại nguồn phần cứng TV Box 7 tầng không thể chặn (`executeRebootTierChainNow`)**:
 *    - Tầng 1: `DevicePolicyManager.reboot`
 *    - Tầng 2: Root đa nhân (`setenforce 0` + `sys.powerctl` + `svc power reboot` + `toybox reboot -f` syscall trực tiếp + Kernel Magic SysRq `/proc/sysrq-trigger` `s->u->b`)
 *    - Tầng 3: Allwinner `SystemMix` (`HL2.0 Z3`) / Amlogic `SystemControl` / `SystemProperties` / `IPowerManager` Binder
 *    - Tầng 4: Loopback/LAN ADB `127.0.0.1:5555` (`reboot:` + `shell:toybox reboot -f`)
 *    - Tầng 5: `PowerManager.reboot`
 *    - Tầng 6: `AccessibilityService` Menu nguồn Android TV
 *    - Tầng 7: Dự phòng cuối sau 13.5s nếu máy hoàn toàn chưa mở quyền hệ thống: đóng sạch tiến trình và mở lại thẳng vào App để không bao giờ treo máy.
 */
object SystemRebootAndBootBridge {

    const val ACTION_FORCE_BOOT_INTO_APP = "com.edusing.chamcongtvbox.ACTION_FORCE_BOOT_INTO_APP"
    private const val DIRECT_BOOT_PREFS = "chamcong_direct_boot_guard"
    private const val KEY_FORCE_DIRECT_OPEN = "force_direct_open_after_boot"
    private const val KEY_LOCK_SYSTEM_HOME = "lock_system_home_after_boot"
    private const val KEY_REQUESTED_AT_MS = "requested_at_epoch_ms"
    private const val KEY_FIRST_INSTALL_A11Y_OPENED = "first_install_a11y_opened_once"
    private const val TV_HOME_ALIAS_CLASS = "com.edusing.chamcongtvbox.TvHomeLauncherAlias"
    private const val MAIN_ACTIVITY_CLASS = "com.edusing.chamcongtvbox.presentation.MainActivity"

    private val unlockMutex = Any()

    @Volatile
    private var foregroundAutoUnlockDone: Boolean = false

    data class RootStatusSnapshot(
        val checked: Boolean = false,
        val isRooted: Boolean = false,
        val shortLabel: String = "Root: Đang dò...",
        val detailLabel: String = "Đang kiểm tra quyền Root phần cứng (uid=0)...",
    )

    private val _fullUnlockedFlow = MutableStateFlow(false)
    val fullUnlockedFlow: StateFlow<Boolean> = _fullUnlockedFlow.asStateFlow()

    private val _accessibilityEnabledFlow = MutableStateFlow(false)
    val accessibilityEnabledFlow: StateFlow<Boolean> = _accessibilityEnabledFlow.asStateFlow()

    private val _defaultHomeLauncherFlow = MutableStateFlow(false)
    val defaultHomeLauncherFlow: StateFlow<Boolean> = _defaultHomeLauncherFlow.asStateFlow()

    private val _rootStatusFlow = MutableStateFlow(RootStatusSnapshot())
    val rootStatusFlow: StateFlow<RootStatusSnapshot> = _rootStatusFlow.asStateFlow()

    @Volatile
    private var pendingAutoReturnAfterA11yEnableUntilMs: Long = 0L

    @Volatile
    private var postResetGuardUntilElapsedMs: Long = 0L

    @Volatile
    var systemFlowPauseUntilElapsedMs: Long = 0L
        private set

    fun armPostResetForegroundGuard(durationMs: Long = 60_000L) {
        val nextUntil = SystemClock.elapsedRealtime() + durationMs.coerceIn(5_000L, 180_000L)
        if (nextUntil > postResetGuardUntilElapsedMs) {
            postResetGuardUntilElapsedMs = nextUntil
        }
    }

    fun isInPostResetGuardWindow(): Boolean =
        SystemClock.elapsedRealtime() < postResetGuardUntilElapsedMs

    fun pauseKioskWatchdogForSystemFlow(durationMs: Long = 240_000L) {
        systemFlowPauseUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs.coerceIn(5_000L, 600_000L)
    }

    fun isSystemFlowPaused(): Boolean =
        SystemClock.elapsedRealtime() < systemFlowPauseUntilElapsedMs

    fun consumePendingReturnOnAccessibilityConnected(): Boolean {
        val until = pendingAutoReturnAfterA11yEnableUntilMs
        pendingAutoReturnAfterA11yEnableUntilMs = 0L
        return until > 0L && SystemClock.elapsedRealtime() <= until
    }

    fun setAccessibilityEnabledState(enabled: Boolean) {
        _accessibilityEnabledFlow.value = enabled
    }

    fun setDefaultHomeLauncherState(enabled: Boolean) {
        _defaultHomeLauncherFlow.value = enabled
    }

    fun refreshAccessibilityState(context: Context): Boolean {
        val enabled = TvRemoteAccessibilityService.isEnabled(context.applicationContext)
        _accessibilityEnabledFlow.value = enabled
        return enabled
    }

    fun refreshDefaultHomeLauncherState(context: Context): Boolean {
        val isHome = TvAutoBootHelper.isDefaultHomeLauncher(context.applicationContext)
        _defaultHomeLauncherFlow.value = isHome
        return isHome
    }

    fun canResolveAccessibilitySettings(context: Context): Boolean =
        TvRemoteAccessibilityService.canResolveAccessibilityOrTvSettings(context)

    /**
     * Tự gạt BẬT Trợ năng ngay lập tức (< 2ms, 0 gọi su/Root) nếu TV Box đã có quyền WRITE_SECURE_SETTINGS / Device Owner.
     */
    fun trySilentEnableAccessibilityFast(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (TvRemoteAccessibilityService.isEnabled(appCtx)) {
            _accessibilityEnabledFlow.value = true
            return true
        }
        if (tryEnableSelfAccessibilityViaSecureSettings(appCtx) && TvRemoteAccessibilityService.isEnabled(appCtx)) {
            _accessibilityEnabledFlow.value = true
            _fullUnlockedFlow.value = isFullRemotePowerAndOtaUnlocked(appCtx)
            return true
        }
        _accessibilityEnabledFlow.value = false
        return false
    }

    @Volatile
    private var powerMenuRebootArmedUntilElapsedMs: Long = 0L

    @Volatile
    private var lastPowerMenuClickElapsedMs: Long = 0L

    @Volatile
    private var powerMenuClicksPerformed: Int = 0

    @Volatile
    private var cachedKernelBootId: String = ""

    private val _unlockBannerFlow = MutableStateFlow("")
    val unlockBannerFlow: StateFlow<String> = _unlockBannerFlow.asStateFlow()

    private val _unlockBusyFlow = MutableStateFlow(false)
    val unlockBusyFlow: StateFlow<Boolean> = _unlockBusyFlow.asStateFlow()

    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let(::Handler) }.getOrNull()
    }

    private val powerMenuPollRunnable = object : Runnable {
        override fun run() {
            if (!isPowerMenuRebootArmed()) return
            val svc = TvRemoteAccessibilityService.instance
            if (svc != null) {
                tryAutoClickPowerMenuRebootIfArmed(svc)
            }
            if (isPowerMenuRebootArmed()) {
                mainHandler?.postDelayed(this, 240L)
            }
        }
    }

    private val REBOOT_POSITIVE_LABELS = listOf(
        "khởi động lại ngay",
        "khoi dong lai ngay",
        "khởi động lại",
        "khoi dong lai",
        "system reboot",
        "restart now",
        "reboot now",
        "restart",
        "reboot",
        "reset",
    )

    private val REBOOT_CONFIRM_LABELS = setOf(
        "ok",
        "đồng ý",
        "dong y",
        "xác nhận",
        "xac nhan",
        "có",
        "yes",
    )

    private val REBOOT_FORBIDDEN_LABELS = listOf(
        "tắt nguồn",
        "tat nguon",
        "power off",
        "shut down",
        "shutdown",
        "khôi phục cài đặt gốc",
        "factory",
        "xóa dữ liệu",
        "wipe",
        "chế độ an toàn",
        "safe mode",
        "huỷ",
        "hủy",
        "cancel",
        "không",
    )

    internal fun isRebootMenuPositiveLabel(rawText: String): Boolean {
        val clean = rawText.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean.length > 56) return false
        if (REBOOT_FORBIDDEN_LABELS.any { clean.contains(it) }) return false
        return REBOOT_POSITIVE_LABELS.any { kw ->
            clean == kw || clean.startsWith("$kw ") || clean.endsWith(" $kw") || clean.contains(kw)
        }
    }

    internal fun isRebootConfirmDialogLabel(rawText: String, windowHasRebootContext: Boolean): Boolean {
        if (!windowHasRebootContext) return false
        val clean = rawText.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || REBOOT_FORBIDDEN_LABELS.any { clean.contains(it) }) return false
        return clean in REBOOT_CONFIRM_LABELS || isRebootMenuPositiveLabel(clean)
    }

    internal fun scoreRebootCandidateLabel(
        rawText: String,
        isActionableControl: Boolean,
        isTitleViewId: Boolean,
        windowHasRebootContext: Boolean,
    ): Int {
        if (!isActionableControl || isTitleViewId) return 0
        val clean = rawText.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean.length > 64) return 0
        if (REBOOT_FORBIDDEN_LABELS.any { clean.contains(it) }) return 0
        if (windowHasRebootContext && clean in REBOOT_CONFIRM_LABELS) return 100
        if (isRebootMenuPositiveLabel(clean)) return 90
        return 0
    }

    fun readOsUptimeSeconds(): Long = runCatching {
        (SystemClock.elapsedRealtime() / 1000L).coerceAtLeast(1L)
    }.getOrDefault(0L)

    fun readKernelBootId(): String {
        if (cachedKernelBootId.isNotEmpty()) return cachedKernelBootId
        val id = runCatching {
            File("/proc/sys/kernel/random/boot_id").takeIf { it.canRead() }?.readText(Charsets.UTF_8)?.trim().orEmpty()
        }.getOrDefault("")
        if (id.isNotEmpty()) cachedKernelBootId = id
        return id
    }

    private fun protectedContext(context: Context): Context {
        val appCtx = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { appCtx.createDeviceProtectedStorageContext() }.getOrNull() ?: appCtx
        } else {
            appCtx
        }
    }

    fun markPendingBootStraightIntoApp(context: Context, lockSystemHome: Boolean) {
        runCatching {
            protectedContext(context)
                .getSharedPreferences(DIRECT_BOOT_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FORCE_DIRECT_OPEN, true)
                .putBoolean(KEY_LOCK_SYSTEM_HOME, lockSystemHome)
                .putLong(KEY_REQUESTED_AT_MS, System.currentTimeMillis())
                .commit()
        }
    }

    fun hasPendingBootStraightIntoApp(context: Context): Boolean = runCatching {
        val prefs = protectedContext(context).getSharedPreferences(DIRECT_BOOT_PREFS, Context.MODE_PRIVATE)
        prefs.getBoolean(KEY_FORCE_DIRECT_OPEN, false)
    }.getOrDefault(false)

    fun consumePendingBootStraightIntoApp(context: Context): Boolean = runCatching {
        val prefs = protectedContext(context).getSharedPreferences(DIRECT_BOOT_PREFS, Context.MODE_PRIVATE)
        val wasSet = prefs.getBoolean(KEY_FORCE_DIRECT_OPEN, false)
        if (wasSet) {
            prefs.edit().putBoolean(KEY_FORCE_DIRECT_OPEN, false).apply()
        }
        wasSet
    }.getOrDefault(false)

    private fun hasWriteSecureSettingsPermission(context: Context): Boolean = runCatching {
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Tự động bật `AccessibilityService` trực tiếp từ Kotlin nếu App đã được cấp `WRITE_SECURE_SETTINGS`
     * (qua Root, ADB nội bộ, hoặc lần cấp trước đó) — không cần mở Cài đặt Android!
     */
    fun tryEnableSelfAccessibilityViaSecureSettings(context: Context): Boolean = runCatching {
        val appCtx = context.applicationContext
        if (TvRemoteAccessibilityService.isEnabled(appCtx)) return true
        if (!hasWriteSecureSettingsPermission(appCtx)) return false
        val ownSvc = "${appCtx.packageName}/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService"
        val cur = Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val parts = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (parts.none { it.equals(ownSvc, ignoreCase = true) }) {
            parts.add(ownSvc)
        }
        val wroteList = Settings.Secure.putString(
            appCtx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            parts.joinToString(":"),
        )
        val wroteOn = Settings.Secure.putInt(appCtx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        wroteList || wroteOn || TvRemoteAccessibilityService.isEnabled(appCtx)
    }.getOrDefault(false)

    /**
     * Kiểm tra dịch vụ Root tích hợp sẵn của chip Allwinner (`com.softwinner.SystemMix` / Binder `"systemmix"`, phổ biến trên `HL2.0 Z3` H313/H616).
     */
    internal fun hasVendorRootService(): Boolean = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val getSvc = smClass.getMethod("getService", String::class.java)
        val mixBinder = getSvc.invoke(null, "systemmix")
        if (mixBinder != null) return true
        Class.forName("com.softwinner.SystemMix")
        true
    }.getOrDefault(false)

    internal fun tryVendorRootShell(command: String): Boolean {
        // 1. Allwinner SystemMix static hoặc instance runShell
        val viaClass = runCatching {
            val cls = Class.forName("com.softwinner.SystemMix")
            val m = cls.methods.firstOrNull {
                (it.name.equals("runShell", ignoreCase = true) || it.name.equals("execCommand", ignoreCase = true)) &&
                    it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
            }
            if (m != null) {
                val target = if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else runCatching { cls.getDeclaredConstructor().newInstance() }.getOrNull()
                m.invoke(target, command)
                return@runCatching true
            }
            false
        }.getOrDefault(false)
        if (viaClass) return true

        // 2. Allwinner Binder service `"systemmix"` -> `com.softwinner.ISystemMixService$Stub.asInterface(binder)`
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val binder = smClass.getMethod("getService", String::class.java).invoke(null, "systemmix") as? IBinder ?: return false
            val stubCls = Class.forName("com.softwinner.ISystemMixService\$Stub")
            val iface = stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return false
            val m = iface.javaClass.methods.firstOrNull {
                (it.name.equals("runShell", ignoreCase = true) || it.name.equals("execCommand", ignoreCase = true)) &&
                    it.parameterTypes.size >= 1 && it.parameterTypes[0] == String::class.java
            } ?: return false
            if (m.parameterTypes.size == 1) {
                m.invoke(iface, command)
            } else if (m.parameterTypes.size == 2 && m.parameterTypes[1] == Boolean::class.javaPrimitiveType) {
                m.invoke(iface, command, true)
            } else {
                return false
            }
            true
        }.getOrDefault(false)
    }

    private fun tryVendorHardwareReboot(appCtx: Context): Boolean {
        var triggered = false
        val rebootShell = "/system/bin/sync; setenforce 0; setprop sys.powerctl reboot; /system/bin/toybox reboot -f; reboot; echo b > /proc/sysrq-trigger"

        if (tryVendorRootShell(rebootShell)) {
            triggered = true
        }

        // Allwinner SystemMix.setProperty("sys.powerctl", "reboot")
        runCatching {
            val cls = Class.forName("com.softwinner.SystemMix")
            val m = cls.methods.firstOrNull { it.name == "setProperty" && it.parameterTypes.size == 2 }
            if (m != null) {
                val target = if (java.lang.reflect.Modifier.isStatic(m.modifiers)) null else runCatching { cls.getDeclaredConstructor().newInstance() }.getOrNull()
                m.invoke(target, "sys.powerctl", "reboot")
                triggered = true
            }
        }

        // Allwinner Binder ISystemMixService.setProperty / reboot
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val binder = smClass.getMethod("getService", String::class.java).invoke(null, "systemmix") as? IBinder
            if (binder != null) {
                val stubCls = Class.forName("com.softwinner.ISystemMixService\$Stub")
                val iface = stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                if (iface != null) {
                    runCatching {
                        iface.javaClass.getMethod("setProperty", String::class.java, String::class.java)
                            .invoke(iface, "sys.powerctl", "reboot")
                        triggered = true
                    }
                    runCatching {
                        iface.javaClass.methods.firstOrNull { it.name.equals("reboot", ignoreCase = true) && it.parameterTypes.isEmpty() }
                            ?.invoke(iface)
                        triggered = true
                    }
                }
            }
        }

        // Amlogic SystemControlManager.setProperty("sys.powerctl", "reboot")
        runCatching {
            val cls = Class.forName("com.droidlogic.app.SystemControlManager")
            val inst = cls.methods.firstOrNull { it.name == "getInstance" && it.parameterTypes.isEmpty() }?.invoke(null)
            if (inst != null) {
                cls.getMethod("setProperty", String::class.java, String::class.java).invoke(inst, "sys.powerctl", "reboot")
                triggered = true
            }
        }

        // android.os.SystemProperties.set("sys.powerctl", "reboot")
        runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("set", String::class.java, String::class.java).invoke(null, "sys.powerctl", "reboot")
        }

        // IPowerManager Binder trực tiếp
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val pBinder = smClass.getMethod("getService", String::class.java).invoke(null, Context.POWER_SERVICE) as? IBinder
            if (pBinder != null) {
                val stub = Class.forName("android.os.IPowerManager\$Stub")
                val ipm = stub.getMethod("asInterface", IBinder::class.java).invoke(null, pBinder)
                ipm?.javaClass?.getMethod(
                    "reboot",
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                )?.invoke(ipm, false, null, false)
                triggered = true
            }
        }
        return triggered
    }

    fun isFullRemotePowerAndOtaUnlocked(context: Context): Boolean {
        val appCtx = context.applicationContext
        val unlocked = when {
            isDeviceOwner(appCtx) -> true
            AndroidApkInstaller.cachedRootSuConfirmed -> true
            TvRemoteAccessibilityService.isEnabled(appCtx) -> true
            hasWriteSecureSettingsPermission(appCtx) && tryEnableSelfAccessibilityViaSecureSettings(appCtx) -> true
            LocalAdbRebootHelper.isPortOpen(timeoutMs = 120) -> true
            else -> false
        }
        _fullUnlockedFlow.value = unlocked
        return unlocked
    }

    fun detectRebootCapabilityMode(context: Context): String {
        val appCtx = context.applicationContext
        tryEnableSelfAccessibilityViaSecureSettings(appCtx)
        if (isDeviceOwner(appCtx)) return "DEVICE_OWNER_OS_REBOOT"
        if (hasRootSu(allowInteractiveGrant = false)) return "ROOT_OS_REBOOT"
        if (LocalAdbRebootHelper.isPortOpen()) return "LOCAL_ADB_OS_REBOOT"
        if (TvRemoteAccessibilityService.isEnabled(appCtx)) return "ACCESSIBILITY_POWER_REBOOT"
        return "UNPRIVILEGED"
    }

    fun describeCurrentPowerCapabilityLabel(context: Context): String = when (detectRebootCapabilityMode(context)) {
        "DEVICE_OWNER_OS_REBOOT" -> "Đã mở khóa toàn quyền (Device Owner)"
        "ROOT_OS_REBOOT" -> "Đã mở khóa toàn quyền (Root Hệ thống)"
        "LOCAL_ADB_OS_REBOOT" -> "Đã mở khóa toàn quyền (Cầu nối ADB 5555)"
        "ACCESSIBILITY_POWER_REBOOT" -> "Đã mở khóa (Trợ năng điều khiển nguồn & OTA)"
        else -> "Chưa mở khóa nguồn (Bấm 1 chạm bên dưới để bật)"
    }

    internal fun buildRootStatusSnapshot(
        isRooted: Boolean,
        isDevOwner: Boolean,
        isTestKeysRom: Boolean,
        rootSource: String,
    ): RootStatusSnapshot {
        return if (isRooted) {
            val src = rootSource.ifBlank { "su" }
            RootStatusSnapshot(
                checked = true,
                isRooted = true,
                shortLabel = "Đã Root",
                detailLabel = "Đã Root thật (uid=0 · $src)",
            )
        } else {
            RootStatusSnapshot(
                checked = true,
                isRooted = false,
                shortLabel = if (isDevOwner) "Chưa Root · Device Owner" else "Chưa Root",
                detailLabel = when {
                    isDevOwner -> "Chưa Root (Đã mở quyền Device Owner tương đương Root)"
                    isTestKeysRom -> "Chưa Root (ROM test-keys, không có quyền su uid=0)"
                    else -> "Chưa Root (Không có quyền su uid=0)"
                },
            )
        }
    }

    private fun updateRootStatusFromKnownProbe(context: Context): RootStatusSnapshot {
        val appCtx = context.applicationContext
        val rooted = AndroidApkInstaller.cachedRootSuConfirmed || hasVendorRootService()
        val snap = buildRootStatusSnapshot(
            isRooted = rooted,
            isDevOwner = isDeviceOwner(appCtx),
            isTestKeysRom = Build.TAGS?.contains("test-keys", ignoreCase = true) == true,
            rootSource = AndroidApkInstaller.describeActiveRootSource(),
        )
        _rootStatusFlow.value = snap
        return snap
    }

    fun refreshRootStatusNow(
        context: Context,
        allowInteractiveGrant: Boolean = false,
    ): RootStatusSnapshot {
        val appCtx = context.applicationContext
        val rooted = hasRootSu(allowInteractiveGrant = allowInteractiveGrant)
        val snap = buildRootStatusSnapshot(
            isRooted = rooted,
            isDevOwner = isDeviceOwner(appCtx),
            isTestKeysRom = Build.TAGS?.contains("test-keys", ignoreCase = true) == true,
            rootSource = AndroidApkInstaller.describeActiveRootSource(),
        )
        _rootStatusFlow.value = snap
        isFullRemotePowerAndOtaUnlocked(appCtx)
        return snap
    }

    private fun isDeviceOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(context.packageName) == true
    }.getOrDefault(false)

    private fun hasRootSu(allowInteractiveGrant: Boolean = false): Boolean = runCatching {
        AndroidApkInstaller.probeRootSuAvailable(allowInteractiveGrant = allowInteractiveGrant)
    }.getOrDefault(false)

    /**
     * Tạo kịch bản mở khóa trọn gói tương đương 100% file `Cai_Dat_TVBox_1_Lan_Vinh_Vien.bat` để chạy ngay bên trong TV Box!
     */
    internal fun buildFullTvBoxUnlockShellScript(context: Context): String {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        val ownA11y = "$pkg/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService"
        val siblingPkg = "com.example.cardreader"
        val siblingInstalled = runCatching { appCtx.packageManager.getPackageInfo(siblingPkg, 0) != null }.getOrDefault(false)
        val siblingA11y = "$siblingPkg/com.example.cardreader.CardReaderAccessibilityService"
        val curServices = runCatching {
            Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        }.getOrDefault("")
        val adbPubLine = LocalAdbRebootHelper.getAndroidAdbPublicKeyLine(appCtx)
        return composeTvBoxUnlockShellScript(
            pkg = pkg,
            ownA11y = ownA11y,
            deviceAdminClass = ".service.TvDeviceAdminReceiver",
            homeAliasClass = TV_HOME_ALIAS_CLASS,
            siblingPkg = if (siblingInstalled) siblingPkg else null,
            siblingA11y = if (siblingInstalled) siblingA11y else null,
            currentServices = curServices,
            adbPubLine = adbPubLine,
            sdkInt = Build.VERSION.SDK_INT,
        )
    }

    internal fun composeTvBoxUnlockShellScript(
        pkg: String,
        ownA11y: String,
        deviceAdminClass: String,
        homeAliasClass: String,
        siblingPkg: String?,
        siblingA11y: String?,
        currentServices: String,
        adbPubLine: String?,
        sdkInt: Int,
    ): String {
        val parts = currentServices.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (parts.none { it.equals(ownA11y, ignoreCase = true) }) parts.add(ownA11y)
        if (!siblingPkg.isNullOrBlank() && !siblingA11y.isNullOrBlank() && parts.none { it.equals(siblingA11y, ignoreCase = true) }) {
            parts.add(siblingA11y)
        }
        val nextServices = parts.joinToString(":")
        val safeAdbPubLine = adbPubLine?.replace("'", "")

        return buildString {
            append("setenforce 0 >/dev/null 2>&1; echo 0 > /sys/fs/selinux/enforce 2>/dev/null; ")
            if (!safeAdbPubLine.isNullOrBlank()) {
                val keyToken = safeAdbPubLine.take(64)
                append("mkdir -p /data/misc/adb >/dev/null 2>&1; touch /data/misc/adb/adb_keys >/dev/null 2>&1; ")
                append("(grep -q '$keyToken' /data/misc/adb/adb_keys 2>/dev/null || echo '$safeAdbPubLine' >> /data/misc/adb/adb_keys) >/dev/null 2>&1; ")
                append("chmod 700 /data/misc/adb >/dev/null 2>&1; chmod 640 /data/misc/adb/adb_keys >/dev/null 2>&1; chown 1000:2000 /data/misc/adb/adb_keys >/dev/null 2>&1; ")
            }
            append("setprop persist.adb.tcp.port 5555 >/dev/null 2>&1; setprop service.adb.tcp.port 5555 >/dev/null 2>&1; ")
            append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1; ")
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                append("pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1; ")
            }
            append("dpm set-device-owner $pkg/$deviceAdminClass >/dev/null 2>&1; ")
            append("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; ")
            append("appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
            append("appops set $pkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
            append("appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
            if (!siblingPkg.isNullOrBlank()) {
                append("pm grant $siblingPkg android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1; ")
                append("dumpsys deviceidle whitelist +$siblingPkg >/dev/null 2>&1; ")
                append("appops set $siblingPkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
                append("appops set $siblingPkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
                append("appops set $siblingPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
            }
            append("settings put secure enabled_accessibility_services '$nextServices' >/dev/null 2>&1; ")
            append("settings put secure accessibility_enabled 1 >/dev/null 2>&1; ")
            append("pm enable $pkg/$homeAliasClass >/dev/null 2>&1; ")
            append("(cmd package set-home-activity $pkg/$homeAliasClass || pm set-home-activity $pkg/$homeAliasClass) >/dev/null 2>&1; ")
            append("svc power stayon true >/dev/null 2>&1; ")
            append("settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1; ")
            append("settings put secure screensaver_enabled 0 >/dev/null 2>&1; ")
            append("settings put global hdmi_control_auto_device_off_enabled 0 >/dev/null 2>&1; ")
            append("settings put global wifi_sleep_policy 2 >/dev/null 2>&1; ")
            append("settings put global auto_time 1 >/dev/null 2>&1; ")
            append("settings put global auto_time_zone 1 >/dev/null 2>&1; ")
            append("settings put global window_animation_scale 0 >/dev/null 2>&1; ")
            append("settings put global transition_animation_scale 0 >/dev/null 2>&1; ")
            append("settings put global animator_duration_scale 0 >/dev/null 2>&1; ")
            append("locksettings set-disabled true >/dev/null 2>&1; wm dismiss-keyguard >/dev/null 2>&1; ")
            append("/system/bin/sync >/dev/null 2>&1")
        }
    }

    /**
     * Tự động kích hoạt mở khóa toàn quyền 100% ngay khi vừa cài đặt / cập nhật OTA / mở màn hình App:
     * - Không cần bấm bất kỳ nút nào trên màn hình TV.
     * - Chạy sau khi Activity đã lên Foreground để nếu Box dùng Magisk/SuperSU hoặc ADB có hộp thoại xin quyền lần đầu,
     *   hệ thống Android cho phép hiển thị bảng xác nhận ngay lập tức (chờ 18s).
     * - Chỉ tự mở trang Trợ năng đúng 1 lần duy nhất lúc mới cài đặt lần đầu (chưa đăng nhập) trên máy hoàn toàn chưa Root & tắt ADB.
     */
    fun autoUnlockOnInstallOrForeground(
        context: Context,
        isFirstInstallUnconfigured: Boolean,
    ) {
        val appCtx = context.applicationContext
        if (isFullRemotePowerAndOtaUnlocked(appCtx)) return
        if (foregroundAutoUnlockDone) return
        foregroundAutoUnlockDone = true

        val prefs = protectedContext(appCtx).getSharedPreferences(DIRECT_BOOT_PREFS, Context.MODE_PRIVATE)
        val alreadyOpenedA11yOnce = prefs.getBoolean(KEY_FIRST_INSTALL_A11Y_OPENED, false)
        val shouldOpenA11yIfNoRootOrAdb = isFirstInstallUnconfigured && !alreadyOpenedA11yOnce

        val (ok, _) = unlockAllTvBoxPermissionsOneClick(
            context = appCtx,
            interactiveOnTv = true,
            openAccessibilityOnFail = shouldOpenA11yIfNoRootOrAdb,
            showProgressBanner = false,
        )
        if (!ok && shouldOpenA11yIfNoRootOrAdb) {
            prefs.edit().putBoolean(KEY_FIRST_INSTALL_A11Y_OPENED, true).apply()
        }
    }

    /**
     * Thực thi trọn bộ lệnh của `Cai_Dat_TVBox_1_Lan_Vinh_Vien` ngay trên chính TV Box qua Root / SystemMix / ADB 5555 / SecureSettings.
     */
    fun unlockAllTvBoxPermissionsOneClick(
        context: Context,
        interactiveOnTv: Boolean = true,
        openAccessibilityOnFail: Boolean = interactiveOnTv,
        showProgressBanner: Boolean = interactiveOnTv,
    ): Pair<Boolean, String> = synchronized(unlockMutex) {
        val appCtx = context.applicationContext
        _unlockBusyFlow.value = true
        if (showProgressBanner) {
            _unlockBannerFlow.value = "Đang tự mở khóa quyền Nguồn, Tự cập nhật & 24/7 (nếu TV hiện bảng hỏi quyền Root / ADB hãy bấm Cho phép)..."
        }
        try {
            val script = buildFullTvBoxUnlockShellScript(appCtx)

            // Bước 1: Thử qua Root đa tầng (chờ tới 18s ở Foreground để kịp bấm Cho phép hộp thoại Magisk/SuperSU nếu có!)
            val waitRootSec = if (interactiveOnTv) 18L else 5L
            val rootOk = AndroidApkInstaller.runRootShellCommand(script, timeoutSec = waitRootSec) ||
                hasRootSu(allowInteractiveGrant = interactiveOnTv).also { if (it) AndroidApkInstaller.runRootShellCommand(script, timeoutSec = 8L) } ||
                tryVendorRootShell(script)

            tryEnableSelfAccessibilityViaSecureSettings(appCtx)

            if (rootOk || isDeviceOwner(appCtx)) {
                _fullUnlockedFlow.value = true
                val modeName = if (isDeviceOwner(appCtx)) "Device Owner + Root" else "Root Hệ thống"
                val msg = "Đã tự động mở khóa vĩnh viễn toàn quyền TV Box ($modeName): Khởi động lại nguồn từ xa + Tự cập nhật ngầm 100% + Vào thẳng App 24/7!"
                if (showProgressBanner) _unlockBannerFlow.value = msg
                return@synchronized true to msg
            }

            // Bước 2: Thử qua Cầu nối ADB nội bộ cổng 5555/5556 (hỗ trợ hộp thoại Allow USB Debugging trên TV!)
            val (adbOk, _) = LocalAdbRebootHelper.tryRunShellCommand(
                context = appCtx,
                shellCommand = script,
                allowInteractivePrompt = interactiveOnTv,
            )
            tryEnableSelfAccessibilityViaSecureSettings(appCtx)

            if (adbOk || LocalAdbRebootHelper.isPortOpen()) {
                _fullUnlockedFlow.value = true
                val msg = "Đã tự động mở khóa toàn quyền TV Box qua Cầu nối ADB nội bộ: Khởi động lại nguồn từ xa + Tự cập nhật ngầm + 24/7!"
                if (showProgressBanner) _unlockBannerFlow.value = msg
                return@synchronized true to msg
            }

            // Bước 3: Kiểm tra lại nếu Trợ năng đã được bật thành công qua WRITE_SECURE_SETTINGS
            if (TvRemoteAccessibilityService.isEnabled(appCtx)) {
                _fullUnlockedFlow.value = true
                val msg = "Đã bật quyền Trợ năng điều khiển nguồn & Tự cập nhật không chạm!"
                if (showProgressBanner) _unlockBannerFlow.value = msg
                return@synchronized true to msg
            }

            // Bước 4: Dự phòng cho máy chưa Root & tắt ADB — mở thẳng trang Trợ năng trên TV để gạt ON 1 lần (giữ nguyên Activity context!)
            if (openAccessibilityOnFail) {
                val launchCtx: Context = TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
                TvRemoteAccessibilityService.openSettings(launchCtx)
                val msg = "Không phát hiện Root/ADB — đã mở thẳng trang Trợ năng: hãy chọn 'Chấm công & Điểm danh' rồi gạt Bật (ON)!"
                if (showProgressBanner) _unlockBannerFlow.value = msg
                return@synchronized false to msg
            }

            return@synchronized false to "Chưa mở được quyền hệ thống tự động trên Box này."
        } finally {
            _unlockBusyFlow.value = false
            updateRootStatusFromKnownProbe(appCtx)
            isFullRemotePowerAndOtaUnlocked(appCtx)
        }
    }

    /**
     * Bật hoặc mở thẳng mục Trợ năng trong 1 bước duy nhất (0 gọi su/Root, 0 chờ 18s):
     * - Nếu đã có quyền WRITE_SECURE_SETTINGS / Device Owner -> tự BẬT Trợ năng ngay.
     * - Nếu là máy thường -> giữ nguyên Activity đang hiển thị để mở Cài đặt Trợ năng trên ROM Android TV 11–15 (Allwinner HL2.0 Z3).
     */
    fun openOrEnableAccessibilityOneStep(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        if (trySilentEnableAccessibilityFast(appCtx)) {
            return true to "Trợ năng TV Box đã BẬT sẵn sàng!"
        }
        pauseKioskWatchdogForSystemFlow(240_000L)
        pendingAutoReturnAfterA11yEnableUntilMs = SystemClock.elapsedRealtime() + 300_000L
        val launchCtx: Context = TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val opened = TvRemoteAccessibilityService.openSettings(launchCtx)
        return if (opened) {
            true to "Đã mở mục Trợ năng trên TV — chọn 'Chấm Công TV Box' rồi gạt BẬT (ON)! (Nếu dòng bị mờ trên Android 15: bấm Mở Thông tin App -> Cho phép cài đặt bị hạn chế)"
        } else {
            pendingAutoReturnAfterA11yEnableUntilMs = 0L
            false to "Không mở được trang Trợ năng tự động — hãy bấm 'Mở Thông tin App' hoặc vào Cài đặt TV › Hỗ trợ tiếp cận › Dịch vụ đã tải xuống."
        }
    }

    /**
     * Mở thẳng màn hình Thông tin ứng dụng (`ACTION_APPLICATION_DETAILS_SETTINGS`) để gỡ khóa
     * "Cài đặt bị hạn chế (Restricted Settings)" trên Android 13–15 khi cài APK bằng USB.
     */
    fun openAppDetailsForRestrictedSettings(context: Context): Pair<Boolean, String> {
        pauseKioskWatchdogForSystemFlow(240_000L)
        pendingAutoReturnAfterA11yEnableUntilMs = SystemClock.elapsedRealtime() + 300_000L
        val launchCtx: Context = TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val pm = launchCtx.packageManager
        val pkgUri = android.net.Uri.parse("package:${launchCtx.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_SETTINGS),
        )
        for (candidate in candidates) {
            if (!TvRemoteAccessibilityService.isRealResolvableActivity(pm, candidate)) continue
            val toStart = Intent(candidate).apply {
                if (launchCtx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { launchCtx.startActivity(toStart); true }.getOrDefault(false)) {
                return true to "Đã mở Thông tin ứng dụng — chọn 'Cho phép cài đặt bị hạn chế' (hoặc dấu 3 chấm góc trên) rồi bấm Back quay lại Bật Trợ năng."
            }
        }
        val openedSys = TvAutoBootHelper.openSystemSettings(launchCtx)
        return if (openedSys) {
            true to "Đã mở Cài đặt TV — vào Ứng dụng › Chấm công & Điểm danh › Cho phép cài đặt bị hạn chế."
        } else {
            false to "Không mở được trang Thông tin ứng dụng trên ROM TV Box này."
        }
    }

    data class RebootThreePillarsReadiness(
        val ready: Boolean,
        val a11yOk: Boolean,
        val homeOk: Boolean,
        val batteryOk: Boolean,
        val missingLabels: List<String>,
        val denialMessage: String,
    )

    internal fun evaluateThreePillarsForRebootState(
        a11yEnabled: Boolean,
        isHomeLauncher: Boolean,
        @Suppress("UNUSED_PARAMETER")
        batteryOptimizationIgnored: Boolean = true,
        isDeviceOwner: Boolean = false,
    ): RebootThreePillarsReadiness {
        val a11yOk = a11yEnabled || isDeviceOwner
        val homeOk = isHomeLauncher || isDeviceOwner
        // TV Box (Allwinner HL2.0 Z3 Android 15) dùng nguồn điện trực tiếp 24/7 và không có màn hình Tối ưu hóa Pin trên Android TV
        val batteryOk = true
        val missing = buildList {
            if (!a11yOk) add("Bật Trợ năng TV Box")
            if (!homeOk) add("Cài làm Màn hình chính")
        }
        val ready = missing.isEmpty()
        val msg = if (ready) {
            ""
        } else {
            "Chưa cho phép khởi động lại TV Box — cần bật đủ 2 điều kiện trước: ${missing.joinToString(", ")}."
        }
        return RebootThreePillarsReadiness(
            ready = ready,
            a11yOk = a11yOk,
            homeOk = homeOk,
            batteryOk = batteryOk,
            missingLabels = missing,
            denialMessage = msg,
        )
    }

    fun hasSiblingCmisHomeLauncher(context: Context): Boolean {
        val pm = context.packageManager
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolvedPkg = runCatching {
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName.orEmpty()
        }.getOrDefault("")
        return resolvedPkg == "com.example.cardreader"
    }

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val appCtx = context.applicationContext
        if (isDeviceOwner(appCtx) || com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice(appCtx, appCtx.resources.configuration)) {
            return true
        }
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return runCatching { pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true }.getOrDefault(false)
    }

    fun evaluateThreePillarsForReboot(context: Context): RebootThreePillarsReadiness {
        val appCtx = context.applicationContext
        val isDo = isDeviceOwner(appCtx)
        val a11y = trySilentEnableAccessibilityFast(appCtx)
        val home = TvAutoBootHelper.isDefaultHomeLauncher(appCtx) || hasSiblingCmisHomeLauncher(appCtx) || isDo
        val batt = isBatteryOptimizationIgnored(appCtx)
        return evaluateThreePillarsForRebootState(
            a11yEnabled = a11y,
            isHomeLauncher = home,
            batteryOptimizationIgnored = batt,
            isDeviceOwner = isDo,
        )
    }

    @android.annotation.SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        if (isBatteryOptimizationIgnored(appCtx)) {
            return true to "TV Box đã tắt tối ưu hóa Pin (Không hạn chế chạy nền 24/7)!"
        }
        pauseKioskWatchdogForSystemFlow(240_000L)
        pendingAutoReturnAfterA11yEnableUntilMs = SystemClock.elapsedRealtime() + 300_000L
        val launchCtx: Context = TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val pm = launchCtx.packageManager
        val pkgUri = android.net.Uri.parse("package:${launchCtx.packageName}")
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri))
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        }
        for (candidate in candidates) {
            if (!TvRemoteAccessibilityService.isRealResolvableActivity(pm, candidate)) continue
            val toStart = Intent(candidate).apply {
                if (launchCtx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { launchCtx.startActivity(toStart); true }.getOrDefault(false)) {
                return true to "Đã mở bảng Tắt tối ưu hóa Pin trên TV — hãy chọn 'Cho phép / Không hạn chế' cho ứng dụng Chấm công & Điểm danh!"
            }
        }
        return openAppDetailsForRestrictedSettings(launchCtx)
    }

    @Suppress("DEPRECATION")
    internal fun buildCreatorBalActivityOptionsBundle(): android.os.Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return runCatching {
            android.app.ActivityOptions.makeBasic()
                .setPendingIntentCreatorBackgroundActivityStartMode(
                    android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    internal fun buildSenderBalActivityOptionsBundle(): android.os.Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return runCatching {
            android.app.ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        }.getOrNull()
    }

    fun applyWakeAndDismissKeyguard(activity: Activity) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                activity.setShowWhenLocked(true)
                activity.setTurnScreenOn(true)
            } else {
                @Suppress("DEPRECATION")
                activity.window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                )
            }
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                km?.requestDismissKeyguard(activity, null)
            }
        }
    }

    fun setSystemHomeKioskMode(context: Context, enabled: Boolean, allowInteractivePrompt: Boolean = false): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        val homeComp = ComponentName(pkg, TV_HOME_ALIAS_CLASS)
        val adminComp = ComponentName(pkg, TvDeviceAdminReceiver::class.java.name)

        TvAutoBootHelper.setAdminExplicitlyDisabledHomeOs(appCtx, disabled = !enabled)

        runCatching {
            val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            appCtx.packageManager.setComponentEnabledSetting(homeComp, state, PackageManager.DONT_KILL_APP)
        }

        if (isDeviceOwner(appCtx)) {
            runCatching {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                if (dpm != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        dpm.setKeyguardDisabled(adminComp, true)
                    }
                    dpm.clearPackagePersistentPreferredActivities(adminComp, pkg)
                    if (enabled) {
                        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            addCategory(Intent.CATEGORY_DEFAULT)
                        }
                        dpm.addPersistentPreferredActivity(adminComp, filter, homeComp)
                        dpm.setGlobalSetting(adminComp, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "7")
                    }
                }
            }
            refreshDefaultHomeLauncherState(appCtx)
            return true to (if (enabled) "Đã khóa ứng dụng làm Giao diện Hệ thống TV Box (Device Owner) — mở lại máy sẽ vào thẳng App." else "Đã trả lại Màn hình chính mặc định Android TV.")
        }

        if (hasRootSu(allowInteractiveGrant = false)) {
            val script = if (enabled) {
                buildFullTvBoxUnlockShellScript(appCtx)
            } else {
                "setenforce 0 >/dev/null 2>&1; pm disable $pkg/$TV_HOME_ALIAS_CLASS >/dev/null 2>&1"
            }
            AndroidApkInstaller.runRootShellCommand(script, timeoutSec = 6L)
            tryEnableSelfAccessibilityViaSecureSettings(appCtx)
            refreshDefaultHomeLauncherState(appCtx)
            return true to (if (enabled) "Đã đặt App thay thế Giao diện Hệ thống TV Box (Root) — mở lại máy sẽ vào thẳng App." else "Đã trả lại Màn hình chính gốc của TV Box.")
        }

        if (LocalAdbRebootHelper.isPortOpen(timeoutMs = 120)) {
            val adbCmd = if (enabled) {
                "pm enable $pkg/$TV_HOME_ALIAS_CLASS >/dev/null 2>&1; (cmd package set-home-activity $pkg/$TV_HOME_ALIAS_CLASS || pm set-home-activity $pkg/$TV_HOME_ALIAS_CLASS) >/dev/null 2>&1"
            } else {
                "pm disable $pkg/$TV_HOME_ALIAS_CLASS >/dev/null 2>&1"
            }
            val (adbOk, _) = LocalAdbRebootHelper.tryRunShellCommand(
                context = appCtx,
                shellCommand = adbCmd,
                allowInteractivePrompt = false,
            )
            if (adbOk && (!enabled || TvAutoBootHelper.isDefaultHomeLauncher(appCtx))) {
                refreshDefaultHomeLauncherState(appCtx)
                return true to (if (enabled) "Đã đặt App thay thế Giao diện Hệ thống TV Box qua Cầu nối ADB — mở lại máy sẽ vào thẳng App." else "Đã trả lại Màn hình chính gốc của TV Box.")
            }
        }

        if (enabled && TvAutoBootHelper.isDefaultHomeLauncher(appCtx)) {
            refreshDefaultHomeLauncherState(appCtx)
            return true to "Ứng dụng đã là Giao diện Hệ thống (Màn hình chính mặc định) của TV Box!"
        }

        if (enabled && allowInteractivePrompt) {
            val launchCtx: Context = TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
            val res = TvAutoBootHelper.enableTvHomeLauncherAndPrompt(launchCtx)
            refreshDefaultHomeLauncherState(appCtx)
            return res
        }
        refreshDefaultHomeLauncherState(appCtx)
        return true to (if (enabled) "Đã bật cờ ưu tiên Giao diện Hệ thống tự mở thẳng App ngay khi TV Box lên nguồn." else "Đã tắt chế độ Giao diện Hệ thống TV Box.")
    }

    fun prepareSystemBootStraightIntoApp(context: Context, lockSystemHome: Boolean = true) {
        val appCtx = context.applicationContext
        markPendingBootStraightIntoApp(appCtx, lockSystemHome)
        if (lockSystemHome) {
            setSystemHomeKioskMode(appCtx, enabled = true, allowInteractivePrompt = false)
        }
    }

    /**
     * Thực thi lệnh Khởi động lại nguồn phần cứng TV Box từ xa đa tầng (làm MỌI THỨ CÓ THỂ trên máy đã Root / Allwinner / ADB / Trợ năng)
     * và tự vào thẳng App ngay khi máy vừa bật lên.
     */
    fun requestRemoteSystemReboot(
        context: Context,
        lockSystemHome: Boolean = true,
        delayMs: Long = 650L,
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val readiness = evaluateThreePillarsForReboot(appCtx)
        if (!readiness.ready) {
            return false to readiness.denialMessage
        }
        prepareSystemBootStraightIntoApp(appCtx, lockSystemHome = lockSystemHome)
        var tier = detectRebootCapabilityMode(appCtx)
        if (tier == "UNPRIVILEGED" && hasVendorRootService()) {
            tier = "ROOT_OS_REBOOT"
        }

        // Luôn kích hoạt chuỗi khởi động lại 7 tầng (không bao giờ bỏ cuộc sớm trước khi thử thật Root/Kernel/SystemMix/ADB!)
        Thread {
            runCatching { Thread.sleep(delayMs.coerceIn(250L, 3_000L)) }
            executeRebootTierChainNow(appCtx)
        }.apply {
            name = "Paluzz-System-Reboot"
            isDaemon = true
            start()
        }

        return when (tier) {
            "DEVICE_OWNER_OS_REBOOT" -> true to "Đang tắt nguồn & khởi động lại TV Box (Device Owner) — khi bật lại sẽ vào thẳng App..."
            "ROOT_OS_REBOOT" -> true to "Đang tắt nguồn & khởi động lại TV Box (Root Hệ thống / Kernel) — khi bật lại sẽ vào thẳng App..."
            "LOCAL_ADB_OS_REBOOT" -> true to "Đang tắt nguồn & khởi động lại TV Box (Cầu nối phần cứng ADB) — khi bật lại sẽ vào thẳng App..."
            "ACCESSIBILITY_POWER_REBOOT" -> true to "Đang kích hoạt tắt nguồn & khởi động lại TV Box qua Menu nguồn hệ thống — khi bật lại sẽ vào thẳng App..."
            else -> true to "Đang cưỡng bức khởi động lại nguồn TV Box đa tầng (Root / Kernel / SystemMix / ADB) — nếu trên TV hiện hỏi quyền Root lần đầu hãy bấm Cho phép..."
        }
    }

    internal fun buildFactoryResetPreservingCentralConfig(current: AppConfig): AppConfig = current.copy(
        accountId = "",
        orgName = "",
        username = "",
        password = "",
        token = "",
        devices = emptyList(),
        savedAccounts = emptyList(),
        autoStartOnBoot = true,
        autoStartRunning = true,
        autoUpdateEnabled = true,
    )

    private fun executeRebootTierChainNow(appCtx: Context) {
        // Tiền xử lý nhanh: nếu có Root thì tự nạp sẵn toàn quyền (Trợ năng + Home + ADB keys) trước khi hạ nguồn!
        runCatching {
            val unlockScript = buildFullTvBoxUnlockShellScript(appCtx)
            if (AndroidApkInstaller.runRootShellCommand(unlockScript, timeoutSec = 12L) || tryVendorRootShell(unlockScript)) {
                tryEnableSelfAccessibilityViaSecureSettings(appCtx)
            }
        }

        // Tầng 1: Device Owner chuẩn Android Enterprise (API 24+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isDeviceOwner(appCtx)) {
            runCatching {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                val adminComp = ComponentName(appCtx, TvDeviceAdminReceiver::class.java)
                dpm?.reboot(adminComp)
            }
            runCatching { Thread.sleep(2_200L) }
        }

        // Tầng 2: Root đa nhân toàn diện (SELinux Permissive + sys.powerctl + svc power + Direct Kernel Syscall `toybox reboot -f` + Magic SysRq `/proc/sysrq-trigger`)
        runCatching {
            val kernelRootRebootScript = buildString {
                append("/system/bin/sync; ")
                append("setenforce 0 >/dev/null 2>&1; echo 0 > /sys/fs/selinux/enforce 2>/dev/null; ")
                append("/system/bin/setprop sys.powerctl reboot >/dev/null 2>&1; ")
                append("(/system/bin/svc power reboot >/dev/null 2>&1 &); ")
                append("(/system/bin/am broadcast -a android.intent.action.REBOOT --ez nowait true >/dev/null 2>&1 &); ")
                append("/system/bin/reboot >/dev/null 2>&1; reboot >/dev/null 2>&1; ")
                append("sleep 1; ")
                append("/system/bin/toybox reboot -f >/dev/null 2>&1; toybox reboot -f >/dev/null 2>&1; ")
                append("/system/xbin/busybox reboot -f >/dev/null 2>&1; busybox reboot -f >/dev/null 2>&1; ")
                append("sleep 1; ")
                append("echo 1 > /proc/sys/kernel/sysrq 2>/dev/null; ")
                append("echo s > /proc/sysrq-trigger 2>/dev/null; ")
                append("echo u > /proc/sysrq-trigger 2>/dev/null; ")
                append("echo b > /proc/sysrq-trigger 2>/dev/null")
            }
            AndroidApkInstaller.runRootShellCommand(kernelRootRebootScript, timeoutSec = 10L)
            AndroidApkInstaller.runDirectRootExec(arrayOf("/system/bin/setenforce", "0"), timeoutSec = 2L)
            AndroidApkInstaller.runDirectRootExec(arrayOf("/system/bin/setprop", "sys.powerctl", "reboot"), timeoutSec = 2L)
            AndroidApkInstaller.runDirectRootExec(arrayOf("/system/bin/toybox", "reboot", "-f"), timeoutSec = 2L)
            AndroidApkInstaller.runDirectRootExec(arrayOf("/system/bin/reboot"), timeoutSec = 2L)
            AndroidApkInstaller.runDirectRootExec(arrayOf("/system/bin/svc", "power", "reboot"), timeoutSec = 3L)
        }
        runCatching { Thread.sleep(1_600L) }

        // Tầng 3: Dịch vụ phần cứng nhà sản xuất chip (Allwinner HL2.0 Z3 `SystemMix` / Amlogic `SystemControl` / `IPowerManager`)
        if (tryVendorHardwareReboot(appCtx)) {
            runCatching { Thread.sleep(2_000L) }
        }

        // Tầng 4: Giao thức ADB phần cứng cục bộ `127.0.0.1:5555` / LAN IP (kèm bắt tay 3 bước `ADB_AUTH_RSAPUBLICKEY`)
        if (LocalAdbRebootHelper.tryHardwareReboot(appCtx, allowInteractivePrompt = true)) {
            runCatching { Thread.sleep(2_600L) }
        }

        // Tầng 5: PowerManager.reboot (trên ROM OEM cài trong /system/priv-app có cấp sẵn quyền hệ thống)
        runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.javaClass?.getMethod("reboot", String::class.java)?.invoke(pm, null)
        }
        runCatching { Thread.sleep(1_000L) }

        // Tầng 6: Mở Menu nguồn hệ thống & chọn "Khởi động lại" qua AccessibilityService
        tryEnableSelfAccessibilityViaSecureSettings(appCtx)
        val a11ySvc = TvRemoteAccessibilityService.instance
        if (a11ySvc != null) {
            if (armAndTriggerAccessibilityPowerReboot(a11ySvc, appCtx)) {
                // Đợi tối đa 14 giây cho bảng nguồn Android TV (gồm cả hộp thoại xác nhận bước 2) hạ nguồn phần cứng
                runCatching { Thread.sleep(14_000L) }
            }
        }

        // Tầng 7: Dự phòng cuối cùng nếu sau tất cả các tầng phần cứng máy vẫn chưa sập nguồn — làm mới sạch và mở thẳng vào màn hình App (tuyệt đối không exitProcess làm văng về Home hay rớt Trợ năng)!
        performCleanResetStraightToForegroundNow(appCtx)
    }

    /**
     * Làm mới sạch tiến trình phần mềm và đưa thẳng màn hình ứng dụng lên tiền cảnh (giữ nguyên kết nối Trợ năng & Hệ điều hành TV).
     */
    fun requestColdAppRestart(context: Context, delayMs: Long = 350L): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        markPendingBootStraightIntoApp(appCtx, lockSystemHome = true)
        armPostResetForegroundGuard(60_000L)
        TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(appCtx)
        trySilentEnableAccessibilityFast(appCtx)
        Thread {
            runCatching { Thread.sleep(delayMs.coerceIn(120L, 2_000L)) }
            performCleanResetStraightToForegroundNow(appCtx)
        }.apply {
            name = "Paluzz-Clean-Reset"
            isDaemon = true
            start()
        }
        return true to "Đang làm mới & mở thẳng lại màn hình Chấm công (giữ nguyên Trợ năng & Hệ điều hành TV)..."
    }

    private const val BOOT_FULLSCREEN_CHANNEL_ID = "paluzz_boot_wakeup_fsi"
    private const val BOOT_FULLSCREEN_NOTIF_ID = 9099

    fun fireBootFullScreenWakeupNotification(context: Context) {
        runCatching {
            val appCtx = context.applicationContext
            if (TvAutoBootHelper.isAppInForeground()) return
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = android.app.NotificationChannel(
                    BOOT_FULLSCREEN_CHANNEL_ID,
                    "Tự mở ứng dụng Chấm công sau khi khởi động lại",
                    android.app.NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra(TvAutoBootHelper.EXTRA_FROM_BOOT, true)
            }
            val creatorBalOpts = buildCreatorBalActivityOptionsBundle()
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && creatorBalOpts != null) {
                PendingIntent.getActivity(
                    appCtx,
                    BOOT_FULLSCREEN_NOTIF_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    creatorBalOpts,
                )
            } else {
                PendingIntent.getActivity(
                    appCtx,
                    BOOT_FULLSCREEN_NOTIF_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val notif = androidx.core.app.NotificationCompat.Builder(appCtx, BOOT_FULLSCREEN_CHANNEL_ID)
                .setSmallIcon(com.edusing.chamcongtvbox.R.drawable.brand_logo)
                .setContentTitle("Chấm công & Điểm danh 24/7")
                .setContentText("Đang mở thẳng vào màn hình trực 24/7...")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setSilent(true)
                .setAutoCancel(true)
                .setTimeoutAfter(12_000L)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .build()
            nm.notify(BOOT_FULLSCREEN_NOTIF_ID, notif)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (TvAutoBootHelper.hasOverlayPermission(appCtx) || TvAutoBootHelper.isDefaultHomeLauncher(appCtx) || isDeviceOwner(appCtx))
            ) {
                val senderBalOpts = buildSenderBalActivityOptionsBundle()
                runCatching { pi.send(appCtx, 0, null, null, null, null, senderBalOpts) }
            }
        }
    }

    fun cancelBootFullScreenWakeupNotification(context: Context) {
        runCatching {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.cancel(BOOT_FULLSCREEN_NOTIF_ID)
        }
    }

    internal fun performCleanResetStraightToForegroundNow(appCtx: Context) {
        armPostResetForegroundGuard(60_000L)
        systemFlowPauseUntilElapsedMs = 0L
        TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(appCtx)
        trySilentEnableAccessibilityFast(appCtx)
        (appCtx as? com.edusing.chamcongtvbox.AttendanceTvApp)?.ensureInitializedAfterUnlock()
        com.edusing.chamcongtvbox.AttendanceTvApp.scheduleBootWakeupAlarms(appCtx, longArrayOf(1_800L, 5_000L, 11_000L))
        AttendanceForegroundService.start(appCtx, fromBoot = true)
        fireBootFullScreenWakeupNotification(appCtx)
        mainHandler?.post {
            runCatching {
                TvAutoBootHelper.launchMainActivitySafe(appCtx)
            }
        }
        TvRemoteAccessibilityService.instance
            ?.scheduleForegroundLaunchWaves(longArrayOf(350L, 1_100L, 2_400L, 4_500L, 7_500L))
            ?: run {
                val fallbackOffsets = longArrayOf(400L, 1_300L, 2_800L, 5_500L)
                for (offset in fallbackOffsets) {
                    mainHandler?.postDelayed({
                        runCatching {
                            if (!isSystemFlowPaused() && !TvAutoBootHelper.isAppInForeground()) {
                                fireBootFullScreenWakeupNotification(appCtx)
                                TvAutoBootHelper.launchMainActivitySafe(appCtx)
                            }
                        }
                    }, offset)
                }
            }
    }

    fun runPostBootForegroundBurst(context: Context, scope: CoroutineScope) {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        armPostResetForegroundGuard(75_000L)
        scope.launch(Dispatchers.IO) {
            // Khoảng nghỉ giữa từng đợt kiểm chứng — tuyệt đối KHÔNG gọi hasRootSu() đồng bộ lúc t=0s tránh nghẽn CPU lúc boot!
            val stepDelaysMs = longArrayOf(0L, 900L, 1_300L, 2_000L, 2_800L, 4_000L, 6_000L, 9_000L)
            var probedRootLate = false
            for ((idx, waitMs) in stepDelaysMs.withIndex()) {
                if (waitMs > 0L) delay(waitMs)
                if (isSystemFlowPaused()) continue
                TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(appCtx)
                trySilentEnableAccessibilityFast(appCtx)
                if (!TvAutoBootHelper.isAppInForeground()) {
                    fireBootFullScreenWakeupNotification(appCtx)
                    TvAutoBootHelper.launchMainActivitySafe(appCtx)
                    if (!probedRootLate && idx >= 4) {
                        probedRootLate = true
                        hasRootSu(allowInteractiveGrant = false)
                    }
                    if (AndroidApkInstaller.cachedRootSuConfirmed) {
                        AndroidApkInstaller.runRootShellCommand(
                            "setenforce 0 >/dev/null 2>&1; wm dismiss-keyguard >/dev/null 2>&1; am start -W -n $pkg/$MAIN_ACTIVITY_CLASS >/dev/null 2>&1",
                            timeoutSec = 3L,
                        )
                    }
                }
            }
            consumePendingBootStraightIntoApp(appCtx)
        }
    }

    private fun isPowerMenuRebootArmed(): Boolean =
        SystemClock.elapsedRealtime() < powerMenuRebootArmedUntilElapsedMs

    private fun armAndTriggerAccessibilityPowerReboot(service: AccessibilityService, appCtx: Context): Boolean {
        powerMenuRebootArmedUntilElapsedMs = SystemClock.elapsedRealtime() + 13_500L
        lastPowerMenuClickElapsedMs = 0L
        powerMenuClicksPerformed = 0
        mainHandler?.removeCallbacks(powerMenuPollRunnable)
        val opened = runCatching {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
        }.getOrDefault(false)
        if (opened) {
            mainHandler?.postDelayed(powerMenuPollRunnable, 220L)
            Thread {
                runCatching { Thread.sleep(13_600L) }
                val clicks = powerMenuClicksPerformed
                powerMenuRebootArmedUntilElapsedMs = 0L
                mainHandler?.removeCallbacks(powerMenuPollRunnable)
                if (clicks == 0 || !TvAutoBootHelper.isAppInForeground()) {
                    runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
                    runCatching { Thread.sleep(250L) }
                    TvAutoBootHelper.launchMainActivitySafe(appCtx)
                }
            }.apply {
                name = "Paluzz-PowerDialog-Guard"
                isDaemon = true
                start()
            }
        } else {
            powerMenuRebootArmedUntilElapsedMs = 0L
        }
        return opened
    }

    fun tryAutoClickPowerMenuRebootIfArmed(service: AccessibilityService) {
        val now = SystemClock.elapsedRealtime()
        if (now >= powerMenuRebootArmedUntilElapsedMs) return
        if (now - lastPowerMenuClickElapsedMs < 600L) return

        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching { service.windows?.forEach { w -> w.root?.let(roots::add) } }
        service.rootInActiveWindow?.let { r -> if (roots.none { it == r }) roots.add(0, r) }

        for (root in roots) {
            val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (pkg == service.packageName.lowercase(Locale.ROOT)) continue
            val allNodes = ArrayList<AccessibilityNodeInfo>(64)
            collectTreeNodes(root, allNodes, 0)
            val windowHasRebootWord = allNodes.any { n ->
                val t = (n.text?.toString().orEmpty() + " " + n.contentDescription?.toString().orEmpty())
                isRebootMenuPositiveLabel(t)
            }

            var bestTarget: AccessibilityNodeInfo? = null
            var bestScore = 0
            for (n in allNodes) {
                val actionable = findActionableSelfOrParent(n) ?: continue
                val viewId = (n.viewIdResourceName.orEmpty() + " " + actionable.viewIdResourceName.orEmpty()).lowercase(Locale.ROOT)
                val isTitle = viewId.contains("alerttitle") || viewId.endsWith(":id/title_template")
                val label = extractNodeOrDirectChildrenLabel(n)
                val score = scoreRebootCandidateLabel(
                    rawText = label,
                    isActionableControl = true,
                    isTitleViewId = isTitle,
                    windowHasRebootContext = windowHasRebootWord,
                )
                if (score > bestScore) {
                    bestScore = score
                    bestTarget = actionable
                }
            }

            if (bestTarget != null && triggerPowerDialogActionNode(service, bestTarget)) {
                lastPowerMenuClickElapsedMs = now
                powerMenuClicksPerformed += 1
                return
            }
        }
    }

    private fun extractNodeOrDirectChildrenLabel(node: AccessibilityNodeInfo): String {
        val own = node.text?.toString()?.trim().orEmpty()
            .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
        if (own.isNotEmpty()) return own
        val sb = StringBuilder()
        for (i in 0 until node.childCount.coerceAtMost(4)) {
            val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val ct = c.text?.toString()?.trim().orEmpty()
                .ifEmpty { c.contentDescription?.toString()?.trim().orEmpty() }
            if (ct.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(ct)
            }
        }
        return sb.toString()
    }

    private fun findActionableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 5) {
            val cls = cur.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val isBtnClass = cls.contains("button")
            if (cur.isEnabled && (cur.isClickable || cur.isFocusable || isBtnClass)) {
                return cur
            }
            cur = runCatching { cur.parent }.getOrNull()
            hops++
        }
        return null
    }

    private fun triggerPowerDialogActionNode(service: AccessibilityService, target: AccessibilityNodeInfo): Boolean {
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SELECT) }
        if (target.isClickable && runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && target.isFocused) {
            if (runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER) }.getOrDefault(false)) {
                return true
            }
        }
        val tvSvc = service as? TvRemoteAccessibilityService
        if (tvSvc != null) {
            val rect = Rect()
            runCatching { target.getBoundsInScreen(rect) }
            if (rect.width() > 4 && rect.height() > 4) {
                if (tvSvc.dispatchTapPixelAsync(rect.exactCenterX(), rect.exactCenterY())) {
                    return true
                }
            }
        }
        return false
    }

    private fun collectTreeNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 14 || out.size >= 180) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectTreeNodes(runCatching { node.getChild(i) }.getOrNull(), out, depth + 1)
        }
    }
}
