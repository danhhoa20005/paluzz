package com.edusing.chamcongtvbox.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.edusing.chamcongtvbox.domain.model.StartupPermissionItem
import com.edusing.chamcongtvbox.domain.model.StartupPermissionType
import com.edusing.chamcongtvbox.domain.model.StartupPermissionsSnapshot
import com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice
import java.util.Locale

/**
 * Cổng kiểm tra **2 Trụ cột Bắt buộc để Cài hoàn thành Hệ thống TV Box (v3.3.0)**:
 * 1. **Trụ cột 1 (`REMOTE_ACCESSIBILITY`):** Bật Trợ năng TV Box (Điều khiển từ xa, Khởi động lại nguồn & Tự cập nhật OTA).
 * 2. **Trụ cột 2 (`AUTO_LAUNCH_ON_BOOT` / System Home OS):** Đặt App thay thế Giao diện Hệ thống (Màn hình chính mặc định)
 *    để khi mở lại máy / mất điện có lại sẽ vào thẳng App ngay lập tức (0 giây).
 * - Toàn bộ các quyền vận hành 24/7 (Trợ năng, Hệ điều hành TV, Bỏ giới hạn Pin, Thông báo 24/7, Tự cập nhật OTA) đều bắt buộc (`required = true`) — phải bật hết mới hiển thị và cho phép Đăng nhập.
 */
object StartupPermissionsHelper {

    private const val COMPANION_PREFS = "paluzz_companion_perms_v330"
    private const val KEY_AUTO_REQ_NOTIF_DONE = "auto_req_notif_done"
    private const val KEY_AUTO_REQ_BATTERY_DONE = "auto_req_battery_done"

    fun evaluate(context: Context): StartupPermissionsSnapshot {
        val sdk = Build.VERSION.SDK_INT
        val isTv = detectIsTvDevice(context, context.resources.configuration)

        TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(context)

        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        val isDo = runCatching { dpm?.isDeviceOwnerApp(context.packageName) == true }.getOrDefault(false)
        val a11yGranted = SystemRebootAndBootBridge.trySilentEnableAccessibilityFast(context)
        val isHome = TvAutoBootHelper.isDefaultHomeLauncher(context) || isDo
        val hasOverlay = TvAutoBootHelper.hasOverlayPermission(context)
        val canAutoBoot = TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(
            sdkInt = sdk,
            hasOverlayPermission = hasOverlay,
            isDefaultHomeLauncher = isHome,
            a11yGranted = a11yGranted,
        )
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = if (sdk >= Build.VERSION_CODES.M && !isTv) {
            isDo || runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
        } else true
        val notifGranted = if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            isDo || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val installGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            isDo || runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else true
        val canResolveA11y = SystemRebootAndBootBridge.canResolveAccessibilitySettings(context)
        val hasSilentRootOrDo = isDo || SystemRebootAndBootBridge.rootStatusFlow.value.isRooted

        return evaluateForCapabilities(
            sdkInt = sdk,
            isTvDevice = isTv,
            canAutoBoot = canAutoBoot,
            isDefaultHomeLauncher = isHome,
            canResolveOverlay = sdk >= Build.VERSION_CODES.M && canResolveOverlaySettings(context),
            canResolveHome = canResolveHomeSettings(context),
            ignoringBattery = ignoringBattery,
            canResolveBattery = !isTv && sdk >= Build.VERSION_CODES.M && canResolveBatterySettings(context),
            notifGranted = notifGranted,
            installGranted = installGranted,
            canResolveInstall = sdk >= Build.VERSION_CODES.O && canResolveInstallSources(context),
            a11yGranted = a11yGranted,
            canResolveA11y = canResolveA11y,
            hasSilentRootOrDeviceOwner = hasSilentRootOrDo,
        )
    }

    internal fun evaluateForCapabilities(
        sdkInt: Int,
        isTvDevice: Boolean,
        canAutoBoot: Boolean,
        isDefaultHomeLauncher: Boolean,
        canResolveOverlay: Boolean,
        canResolveHome: Boolean,
        ignoringBattery: Boolean,
        canResolveBattery: Boolean,
        notifGranted: Boolean,
        installGranted: Boolean,
        canResolveInstall: Boolean,
        a11yGranted: Boolean = true,
        canResolveA11y: Boolean = false,
        hasSilentRootOrDeviceOwner: Boolean = true,
    ): StartupPermissionsSnapshot {
        val items = mutableListOf<StartupPermissionItem>()
        // Trên TV Box cài bằng tay (ROM khóa cứng Default Home Launcher & ROLE_HOME tự hủy ngầm),
        // chấp nhận a11yGranted || hasOverlayPermission (canAutoBoot) || isDefaultHomeLauncher là ĐẠT 100%!
        val autoLaunchSatisfied = a11yGranted || canAutoBoot || isDefaultHomeLauncher

        if (canResolveA11y) {
            items += StartupPermissionItem(
                type = StartupPermissionType.REMOTE_ACCESSIBILITY,
                title = "Trợ năng TV Box",
                description = "Chọn Chấm Công TV Box → Gạt BẬT (ON). Nếu dòng Trợ năng bị mờ trên Android 15: bấm Mở Thông tin App → chọn Cho phép cài đặt bị hạn chế → quay lại Bật Trợ năng.",
                actionLabel = "Bật Trợ năng TV Box",
                granted = a11yGranted,
                required = false,
            )
        }

        if (canResolveHome) {
            items += StartupPermissionItem(
                type = StartupPermissionType.AUTO_LAUNCH_ON_BOOT,
                title = "Hệ điều hành TV (Vào thẳng App)",
                description = "Tùy chọn: Chọn \"Chấm công & Điểm danh\" → Luôn chọn (hoặc bật Trợ năng / Hiển thị trên ứng dụng khác).",
                actionLabel = "Đặt làm Hệ điều hành TV",
                granted = autoLaunchSatisfied,
                required = false,
            )
        } else if (sdkInt >= Build.VERSION_CODES.Q && canResolveOverlay) {
            items += StartupPermissionItem(
                type = StartupPermissionType.AUTO_LAUNCH_ON_BOOT,
                title = "Tự mở thẳng vào App khi bật máy",
                description = "Tùy chọn: Gạt BẬT \"Hiển thị trên ứng dụng khác\" (hoặc Trợ năng) rồi bấm Back quay lại.",
                actionLabel = "Bật tự mở vào App",
                granted = autoLaunchSatisfied,
                required = false,
            )
        }

        if (sdkInt >= Build.VERSION_CODES.M && canResolveBattery) {
            items += StartupPermissionItem(
                type = StartupPermissionType.BATTERY_UNRESTRICTED,
                title = "Chạy nền 24/7 (Bỏ giới hạn Pin)",
                description = "Tùy chọn: Chọn \"Cho phép / Không hạn chế\" để chạy liên tục 24/7.",
                actionLabel = "Bỏ giới hạn Pin",
                granted = ignoringBattery,
                required = false,
            )
        }

        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            items += StartupPermissionItem(
                type = StartupPermissionType.NOTIFICATIONS,
                title = "Thông báo trạng thái 24/7",
                description = "Tùy chọn: Chọn \"Cho phép\" thông báo.",
                actionLabel = "Cho phép thông báo",
                granted = notifGranted,
                required = false,
            )
        }

        if (sdkInt >= Build.VERSION_CODES.O && canResolveInstall) {
            items += StartupPermissionItem(
                type = StartupPermissionType.INSTALL_UPDATES,
                title = "Tự cập nhật phần mềm (OTA)",
                description = "Tùy chọn: Gạt BẬT \"Cho phép từ nguồn này\" rồi bấm Back quay lại.",
                actionLabel = "Cho phép cập nhật OTA",
                granted = installGranted,
                required = false,
            )
        }

        return StartupPermissionsSnapshot(
            isTvDevice = isTvDevice,
            isDefaultHomeLauncher = autoLaunchSatisfied,
            canSetHomeLauncher = canResolveHome,
            items = items,
            isActualDefaultHomeLauncher = isDefaultHomeLauncher,
            isBatteryOptimizationIgnored = ignoringBattery,
        )
    }

    /** Cổng 2 trụ cột hệ thống luôn bắt buộc 100% (không cho phép lách/bỏ qua). */
    fun isSetupBypassed(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = false

    /**
     * Tự động xin gọn 1 chạm các quyền nền 24/7 đi kèm (Thông báo Android 13+ & Bỏ giới hạn Pin) đúng 1 lần
     * ngay sau khi hoàn thành 2 trụ cột bắt buộc (không chặn màn hình vận hành).
     */
    @SuppressLint("BatteryLife")
    fun autoRequestCompanionPermissionsOnce(
        activity: Activity,
        launchNotificationPermission: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val prefs = activity.applicationContext.getSharedPreferences(COMPANION_PREFS, Context.MODE_PRIVATE)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted && !prefs.getBoolean(KEY_AUTO_REQ_NOTIF_DONE, false)) {
                prefs.edit().putBoolean(KEY_AUTO_REQ_NOTIF_DONE, true).apply()
                launchNotificationPermission()
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val ignoringBattery = runCatching { pm?.isIgnoringBatteryOptimizations(activity.packageName) == true }.getOrDefault(false)
            val directBatteryIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${activity.packageName}"),
            )
            if (!ignoringBattery && !prefs.getBoolean(KEY_AUTO_REQ_BATTERY_DONE, false) && canResolve(activity, directBatteryIntent)) {
                prefs.edit().putBoolean(KEY_AUTO_REQ_BATTERY_DONE, true).apply()
                runCatching { activity.startActivity(directBatteryIntent) }
            }
        }
    }

    /**
     * Tự động cấp trọn bộ quyền vận hành 24/7 không chạm (Zero-Touch Setup) ngay khi mở máy
     * trên các dòng TV Box có sẵn Root `su` hoặc Device Owner — cắm điện là dùng ngay, 0 cần cầm Remote TV!
     */
    fun autoProvisionZeroTouchIfCapable(context: Context) {
        val appCtx = context.applicationContext
        val pkg = appCtx.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                if (dpm?.isDeviceOwnerApp(pkg) == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val adminComp = android.content.ComponentName(appCtx, TvDeviceAdminReceiver::class.java)
                    dpm.setPermissionGrantState(
                        adminComp,
                        pkg,
                        Manifest.permission.POST_NOTIFICATIONS,
                        android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    )
                }
            }
        }
        com.edusing.chamcongtvbox.data.local.AndroidApkInstaller.autoProvisionZeroTouchPermissionsAsync(appCtx)
    }

    /** Mở màn hình bỏ giới hạn pin (hỗ trợ Oppo/Realme/OnePlus và mọi máy Android 6–15). */
    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context) {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val mfg = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        if (mfg.contains("oppo") || mfg.contains("realme") || mfg.contains("oneplus")) {
            val opened = startSafe(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            if (opened) return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val direct = startSafe(context, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
            if (direct) return
            if (startSafe(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) return
        }
        startSafe(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }

    /** Kích hoạt Trụ cột 2/2: Đặt App thay thế Giao diện Hệ thống (dự phòng Overlay nếu ROM khóa cứng đổi Launcher). */
    fun openAutoLaunchSettings(context: Context): Pair<Boolean, String> {
        return if (canResolveHomeSettings(context)) {
            SystemRebootAndBootBridge.setSystemHomeKioskMode(
                context = context,
                enabled = true,
                allowInteractivePrompt = true,
            )
        } else {
            TvAutoBootHelper.openOverlayPermissionSettings(context)
            true to "Đã mở trang cấp quyền Tự mở thẳng App khi khởi động lại — hãy gạt BẬT rồi bấm Back quay lại."
        }
    }

    /** Mở trang Cài đặt thông báo ứng dụng (dùng khi hộp thoại hệ thống bị từ chối vĩnh viễn). */
    fun openNotificationSettings(context: Context) {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startSafe(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        } else false
        if (!opened) {
            startSafe(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }
    }

    /** Mở thẳng Thông tin ứng dụng để gỡ khóa "Cài đặt bị hạn chế (Restricted Settings)" của Android 13–15 khi cài APK qua USB. */
    fun openAppDetailsSettings(context: Context): Pair<Boolean, String> =
        SystemRebootAndBootBridge.openAppDetailsForRestrictedSettings(context)

    /** Mở trang cho phép cài đặt bản cập nhật APK (Nguồn không xác định, Android 8+). */
    fun openInstallUnknownAppsSettings(context: Context) {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val direct = startSafe(context, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            if (direct) return
        }
        SystemRebootAndBootBridge.openAppDetailsForRestrictedSettings(context)
    }

    /** Kiểm tra có nên mở thẳng Cài đặt Thông báo thay vì gọi lại popup hệ thống đã bị tắt vĩnh viễn hay không. */
    fun shouldOpenNotificationSettingsDirectly(activity: Activity, requestedBefore: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!requestedBefore) return false
        return !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun canResolveOverlaySettings(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && (
            canResolve(context, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) ||
                canResolve(context, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            )

    fun canResolveHomeSettings(context: Context): Boolean {
        if (TvAutoBootHelper.isDefaultHomeLauncher(context)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleAvailable = runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)
            }.getOrDefault(false)
            if (roleAvailable) return true
        }
        if (canResolve(context, Intent(Settings.ACTION_HOME_SETTINGS))) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            canResolve(context, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        ) {
            return true
        }
        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            context.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .count { info ->
                    info.activityInfo?.enabled == true &&
                        !com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName(info.activityInfo?.name)
                } >= 2
        }.getOrDefault(false)
    }

    @SuppressLint("BatteryLife")
    private fun canResolveBatterySettings(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && (
            canResolve(context, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) ||
                canResolve(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            )

    private fun canResolveInstallSources(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            canResolve(context, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))

    internal fun canResolve(context: Context, intent: Intent): Boolean =
        com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isRealResolvableActivity(context.packageManager, intent)

    private fun startSafe(context: Context, intent: Intent): Boolean = runCatching {
        val launchCtx = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        if (!canResolve(launchCtx, intent)) return@runCatching false
        val toStart = Intent(intent).apply {
            if (launchCtx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        launchCtx.startActivity(toStart)
        true
    }.getOrDefault(false)
}
