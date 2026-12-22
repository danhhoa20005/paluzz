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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.presentation.MainActivity
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Cầu nối can thiệp hệ thống Android TV Box để:
 * 1. **Reset / Khởi động lại từ xa đa tầng** (Device Owner `dpm.reboot` -> Root `su` -> `PowerManager` -> Trợ năng Power Menu -> Cold Alarm Restart).
 * 2. **Vào thẳng App ngay khi vừa lên nguồn** (Direct-Boot Protected Flag + Khóa App làm Màn hình chính hệ thống `TvHomeLauncherAlias` +
 *    Tắt màn hình khóa Keyguard + 5 đợt gọi tiền cảnh liên hoàn 0s..20s chống Launcher TV đè lên).
 */
object SystemRebootAndBootBridge {

    const val ACTION_FORCE_BOOT_INTO_APP = "com.edusing.chamcongtvbox.ACTION_FORCE_BOOT_INTO_APP"
    private const val DIRECT_BOOT_PREFS = "chamcong_direct_boot_guard"
    private const val KEY_FORCE_DIRECT_OPEN = "force_direct_open_after_boot"
    private const val KEY_LOCK_SYSTEM_HOME = "lock_system_home_after_boot"
    private const val KEY_REQUESTED_AT_MS = "requested_at_epoch_ms"
    private const val TV_HOME_ALIAS_CLASS = "com.edusing.chamcongtvbox.TvHomeLauncherAlias"
    private const val MAIN_ACTIVITY_CLASS = "com.edusing.chamcongtvbox.presentation.MainActivity"

    @Volatile
    private var powerMenuRebootArmedUntilElapsedMs: Long = 0L

    @Volatile
    private var lastPowerMenuClickElapsedMs: Long = 0L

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
                mainHandler?.postDelayed(this, 220L)
            }
        }
    }

    private val REBOOT_POSITIVE_LABELS = listOf(
        "khởi động lại",
        "khoi dong lai",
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
    )

    internal fun isRebootMenuPositiveLabel(rawText: String): Boolean {
        val clean = rawText.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean.length > 48) return false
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

    fun detectRebootCapabilityMode(context: Context): String {
        val appCtx = context.applicationContext
        if (isDeviceOwner(appCtx)) return "DEVICE_OWNER_OS_REBOOT"
        if (hasRootSu()) return "ROOT_OS_REBOOT"
        if (TvRemoteAccessibilityService.isEnabled(appCtx)) return "ACCESSIBILITY_POWER_REBOOT"
        return "APP_COLD_RESTART"
    }

    private fun isDeviceOwner(context: Context): Boolean = runCatching {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(context.packageName) == true
    }.getOrDefault(false)

    private fun hasRootSu(): Boolean = runCatching {
        AndroidApkInstaller.runRootShellCommand("id", timeoutSec = 2L, requireOutputToken = "uid=0")
    }.getOrDefault(false)

    /**
     * Đánh thức màn hình TV Box và bỏ qua màn hình khóa (Swipe / Keyguard) để vào thẳng giao diện Trạm trực.
     */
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

    /**
     * Can thiệp mức hệ thống để khóa (hoặc gỡ khóa) ứng dụng làm Màn hình chính mặc định của TV Box
     * và tắt màn hình khóa Keyguard trước khi khởi động lại.
     */
    fun setSystemHomeKioskMode(context: Context, enabled: Boolean, allowInteractivePrompt: Boolean = false): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        val homeComp = ComponentName(pkg, TV_HOME_ALIAS_CLASS)
        val adminComp = ComponentName(pkg, TvDeviceAdminReceiver::class.java.name)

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
            return true to (if (enabled) "Đã khóa ứng dụng làm Màn hình chính hệ thống (Device Owner) — khởi động máy sẽ vào thẳng App." else "Đã mở khóa Màn hình chính hệ thống về mặc định Android TV.")
        }

        if (hasRootSu()) {
            val script = if (enabled) {
                buildString {
                    append("pm enable $pkg/$TV_HOME_ALIAS_CLASS >/dev/null 2>&1; ")
                    append("(cmd package set-home-activity $pkg/$TV_HOME_ALIAS_CLASS || pm set-home-activity $pkg/$TV_HOME_ALIAS_CLASS) >/dev/null 2>&1; ")
                    append("locksettings set-disabled true >/dev/null 2>&1; wm dismiss-keyguard >/dev/null 2>&1; ")
                    append("appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
                    append("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; ")
                    append("svc power stayon true >/dev/null 2>&1; settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1")
                }
            } else {
                "pm disable $pkg/$TV_HOME_ALIAS_CLASS >/dev/null 2>&1"
            }
            AndroidApkInstaller.runRootShellCommand(script, timeoutSec = 6L)
            return true to (if (enabled) "Đã can thiệp hệ thống (Root) đặt App làm Màn hình chính TV Box & tắt khóa màn hình — khởi động lại sẽ vào thẳng App." else "Đã gỡ chế độ Màn hình chính hệ thống, trả lại Launcher gốc của TV Box.")
        }

        if (enabled && allowInteractivePrompt) {
            TvAutoBootHelper.enableTvHomeLauncherAndPrompt(appCtx)
            return true to "Đã bật Màn hình chính TV Box và mở bảng chọn trên TV."
        }
        return true to (if (enabled) "Đã bật cờ Màn hình chính TV Box để ưu tiên tự mở thẳng App sau khi khởi động." else "Đã tắt chế độ Màn hình chính TV Box.")
    }

    /**
     * Chuẩn bị toàn diện cờ khởi động trực tiếp vào App trước khi Reboot OS.
     */
    fun prepareSystemBootStraightIntoApp(context: Context, lockSystemHome: Boolean = true) {
        val appCtx = context.applicationContext
        markPendingBootStraightIntoApp(appCtx, lockSystemHome)
        if (lockSystemHome) {
            setSystemHomeKioskMode(appCtx, enabled = true, allowInteractivePrompt = false)
        }
    }

    /**
     * Thực thi lệnh Reset / Khởi động lại hệ thống TV Box từ xa và ép vào thẳng App ngay khi máy vừa bật lên.
     */
    fun requestRemoteSystemReboot(
        context: Context,
        lockSystemHome: Boolean = true,
        delayMs: Long = 850L,
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        prepareSystemBootStraightIntoApp(appCtx, lockSystemHome = lockSystemHome)
        val tier = detectRebootCapabilityMode(appCtx)

        Thread {
            runCatching { Thread.sleep(delayMs.coerceIn(250L, 4_000L)) }
            executeRebootTierChainNow(appCtx)
        }.apply {
            name = "Paluzz-System-Reboot"
            isDaemon = true
            start()
        }

        val homeNote = if (lockSystemHome) " & khóa vào thẳng App" else " & tự mở thẳng App"
        return when (tier) {
            "DEVICE_OWNER_OS_REBOOT" -> true to "Đang khởi động lại cứng hệ điều hành TV Box (Device Owner)$homeNote..."
            "ROOT_OS_REBOOT" -> true to "Đang khởi động lại cứng hệ điều hành TV Box (Root Hệ thống)$homeNote..."
            "ACCESSIBILITY_POWER_REBOOT" -> true to "Đang kích hoạt khởi động lại hệ thống TV Box qua Trợ năng$homeNote..."
            else -> true to "TV Box không có Root/Device Owner — đang thực hiện Cold-Reset toàn bộ tiến trình & mở thẳng lại App..."
        }
    }

    /**
     * Tạo cấu hình khôi phục gốc trên TV Box Chấm Công (xóa tài khoản đơn vị & danh sách máy chấm cũ để chuyển điểm mới)
     * nhưng BẢO TOÀN 100% cấu hình khởi động 24/7, tên miền Localhost mDNS và kết nối Web Tổng (`CentralConfigStore`).
     */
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
        // Tầng 1: Device Owner chuẩn Android Enterprise (API 24+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isDeviceOwner(appCtx)) {
            val ok = runCatching {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                val adminComp = ComponentName(appCtx, TvDeviceAdminReceiver::class.java)
                dpm?.reboot(adminComp)
                true
            }.getOrDefault(false)
            if (ok) return
        }

        // Tầng 2: Root `su` (Amlogic / Rockchip / Allwinner Android TV Box)
        if (
            AndroidApkInstaller.runRootShellCommand(
                "sync; svc power reboot || setprop sys.powerctl reboot || /system/bin/reboot || reboot || am broadcast -a android.intent.action.REBOOT",
                timeoutSec = 5L,
            )
        ) {
            return
        }

        // Tầng 3: PowerManager.reboot (nếu ROM cấp quyền hệ thống)
        val pmRebooted = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.reboot(null)
            true
        }.getOrDefault(false)
        if (pmRebooted) return

        // Tầng 4: Tự động mở Menu nguồn hệ thống & bấm "Khởi động lại" qua AccessibilityService (kèm watchdog 6.5s chống kẹt bảng nguồn)
        val a11ySvc = TvRemoteAccessibilityService.instance
        if (a11ySvc != null && armAndTriggerAccessibilityPowerReboot(a11ySvc, appCtx)) {
            return
        }

        // Tầng 5: Cold-Reset toàn bộ tiến trình + AlarmManager kép gọi dậy thẳng vào App sau ~1s
        scheduleExactColdRestartNow(appCtx, waitBeforeKillMs = 350L)
    }

    /**
     * Reset nhanh toàn bộ tiến trình ứng dụng, dịch vụ ngầm và mở thẳng lại màn hình Trạm trực chỉ trong ~2 giây.
     */
    fun requestColdAppRestart(context: Context, delayMs: Long = 650L): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        markPendingBootStraightIntoApp(appCtx, lockSystemHome = false)
        Thread {
            runCatching { Thread.sleep(delayMs.coerceIn(200L, 3_000L)) }
            scheduleExactColdRestartNow(appCtx, waitBeforeKillMs = 250L)
        }.apply {
            name = "Paluzz-Cold-Restart"
            isDaemon = true
            start()
        }
        return true to "Đang Reset sạch tiến trình ứng dụng & mở thẳng lại màn hình Chấm công (sau 2 giây)..."
    }

    private fun scheduleExactColdRestartNow(appCtx: Context, waitBeforeKillMs: Long) {
        runCatching {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

            // Kênh 1: Broadcast tới BootReceiver để khởi động AttendanceForegroundService + giao diện
            val wakeIntent = Intent(appCtx, BootReceiver::class.java).apply {
                setPackage(appCtx.packageName)
                action = ACTION_FORCE_BOOT_INTO_APP
            }
            val broadcastPi = PendingIntent.getBroadcast(appCtx, 30901, wakeIntent, flags)
            val triggerBroadcastAt = SystemClock.elapsedRealtime() + 850L

            // Kênh 2: PendingIntent.getActivity qua AlarmManager được Android 10–14 cấp đặc quyền mở thẳng lên tiền cảnh
            val actIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val activityPi = PendingIntent.getActivity(appCtx, 30902, actIntent, flags)
            val triggerActivityAt = SystemClock.elapsedRealtime() + 1_150L

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am?.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerBroadcastAt, broadcastPi)
                am?.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerActivityAt, activityPi)
            } else {
                am?.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerBroadcastAt, broadcastPi)
                am?.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerActivityAt, activityPi)
            }
        }
        TvAutoBootHelper.launchMainActivitySafe(appCtx)
        runCatching { Thread.sleep(waitBeforeKillMs) }
        exitProcess(0)
    }

    /**
     * Chạy 5 đợt kiểm tra liên hoàn (0s, 2.5s, 6s, 12s, 20s) ngay sau khi TV Box vừa khởi động xong:
     * đảm bảo dù Launcher gốc của TV Box khởi tạo chậm vẫn bị App chiếm lại toàn màn hình 100%.
     */
    fun runPostBootForegroundBurst(context: Context, scope: CoroutineScope) {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        scope.launch(Dispatchers.IO) {
            val checkpointsMs = longArrayOf(0L, 2_500L, 3_500L, 6_000L, 8_000L)
            val hasRoot = hasRootSu()
            for (waitMs in checkpointsMs) {
                if (waitMs > 0L) delay(waitMs)
                if (!TvAutoBootHelper.isAppInForeground()) {
                    TvAutoBootHelper.launchMainActivitySafe(appCtx)
                    if (hasRoot) {
                        AndroidApkInstaller.runRootShellCommand(
                            "wm dismiss-keyguard >/dev/null 2>&1; am start -W -n $pkg/$MAIN_ACTIVITY_CLASS >/dev/null 2>&1",
                            timeoutSec = 4L,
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
        powerMenuRebootArmedUntilElapsedMs = SystemClock.elapsedRealtime() + 6_500L
        lastPowerMenuClickElapsedMs = 0L
        mainHandler?.removeCallbacks(powerMenuPollRunnable)
        val opened = runCatching {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
        }.getOrDefault(false)
        if (opened) {
            mainHandler?.postDelayed(powerMenuPollRunnable, 220L)
            // Watchdog bảo hiểm 6.5s: nếu ROM TV Box không có nút "Khởi động lại" trên bảng nguồn,
            // tự đóng bảng nguồn (BACK) để không bị treo che màn hình TV và chuyển sang Cold-Reset sạch tiến trình!
            Thread {
                runCatching { Thread.sleep(6_500L) }
                powerMenuRebootArmedUntilElapsedMs = 0L
                mainHandler?.removeCallbacks(powerMenuPollRunnable)
                runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
                runCatching { Thread.sleep(250L) }
                scheduleExactColdRestartNow(appCtx, waitBeforeKillMs = 300L)
            }.apply {
                name = "Paluzz-PowerDialog-Watchdog"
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
        if (now - lastPowerMenuClickElapsedMs < 550L) return

        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching { service.windows?.forEach { w -> w.root?.let(roots::add) } }
        service.rootInActiveWindow?.let { r -> if (roots.none { it == r }) roots.add(0, r) }

        for (root in roots) {
            val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (pkg == service.packageName.lowercase(Locale.ROOT)) continue
            val allNodes = ArrayList<AccessibilityNodeInfo>(48)
            collectTreeNodes(root, allNodes, 0)
            val windowHasRebootWord = allNodes.any { n ->
                val t = (n.text?.toString().orEmpty() + " " + n.contentDescription?.toString().orEmpty())
                isRebootMenuPositiveLabel(t)
            }
            val directHit = allNodes.firstOrNull { n ->
                val txt = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
                isRebootMenuPositiveLabel(txt)
            } ?: allNodes.firstOrNull { n ->
                val txt = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
                n.isClickable && isRebootConfirmDialogLabel(txt, windowHasRebootWord)
            }
            if (directHit != null && clickNodeOrParent(directHit)) {
                lastPowerMenuClickElapsedMs = now
                return
            }
        }
    }

    private fun collectTreeNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 14 || out.size >= 160) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectTreeNodes(runCatching { node.getChild(i) }.getOrNull(), out, depth + 1)
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable && cur.isEnabled) {
                if (runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            cur = runCatching { cur.parent }.getOrNull()
            hops++
        }
        return false
    }
}
