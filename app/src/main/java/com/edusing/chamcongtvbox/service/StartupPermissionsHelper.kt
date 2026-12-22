package com.edusing.chamcongtvbox.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import java.util.Locale

/**
 * Bộ kiểm tra & mở trực tiếp từng trang cấp quyền bắt buộc ngay lúc mới vào ứng dụng:
 * 1. Tự động bật ứng dụng khi có điện / khởi động máy (`SYSTEM_ALERT_WINDOW` trên Android 10+ hoặc Màn hình chính TV Box).
 * 2. Bỏ giới hạn pin để dịch vụ chấm công chạy nền 24/7 (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).
 * 3. Quyền thông báo chạy nền (`POST_NOTIFICATIONS`, Android 13+ — tự mở Cài đặt nếu đã từng từ chối vĩnh viễn).
 * 4. Quyền cài đặt bản cập nhật tự động OTA (`REQUEST_INSTALL_PACKAGES`, Android 8+).
 */
object StartupPermissionsHelper {

    fun evaluate(context: Context): StartupPermissionsSnapshot {
        val sdk = Build.VERSION.SDK_INT
        val isTv = detectIsTvDevice(context, context.resources.configuration)
        val isHome = TvAutoBootHelper.isDefaultHomeLauncher(context)
        val hasOverlay = TvAutoBootHelper.hasOverlayPermission(context)
        val canAutoBoot = TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(sdk, hasOverlay, isHome)
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = if (sdk >= Build.VERSION_CODES.M) {
            runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
        } else true
        val notifGranted = if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val installGranted = if (sdk >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else true
        val a11yGranted = TvRemoteAccessibilityService.isEnabled(context)
        val canResolveA11y = canResolve(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

        return evaluateForCapabilities(
            sdkInt = sdk,
            isTvDevice = isTv,
            canAutoBoot = canAutoBoot,
            isDefaultHomeLauncher = isHome,
            canResolveOverlay = sdk >= Build.VERSION_CODES.M && canResolveOverlaySettings(context),
            canResolveHome = canResolveHomeSettings(context),
            ignoringBattery = ignoringBattery,
            canResolveBattery = sdk >= Build.VERSION_CODES.M && canResolveBatterySettings(context),
            notifGranted = notifGranted,
            installGranted = installGranted,
            canResolveInstall = sdk >= Build.VERSION_CODES.O && canResolveInstallSources(context),
            a11yGranted = a11yGranted,
            canResolveA11y = canResolveA11y,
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
    ): StartupPermissionsSnapshot {
        val items = mutableListOf<StartupPermissionItem>()
        // 1. Quyền tự động bật app khi mất điện có lại / mở máy (luôn đặt trên cùng)
        val autoLaunchRequired = (sdkInt >= Build.VERSION_CODES.Q) && (canResolveOverlay || canResolveHome)
        items += StartupPermissionItem(
            type = StartupPermissionType.AUTO_LAUNCH_ON_BOOT,
            title = "Tự động bật app khi mở máy",
            description = if (sdkInt >= Build.VERSION_CODES.Q) {
                "Bật \"Hiển thị trên ứng dụng khác\" (hoặc chọn làm Màn hình chính TV) để mất điện có lại tự mở thẳng app."
            } else {
                "Thiết bị Android ${sdkInt} hỗ trợ tự khởi chạy sẵn; có thể đặt thêm làm Màn hình chính TV Box bên dưới."
            },
            actionLabel = if (canResolveOverlay) "Cấp quyền tự bật" else "Đặt Màn hình chính",
            granted = canAutoBoot,
            required = autoLaunchRequired,
        )

        // 2. Bỏ giới hạn pin để không bị tắt ngầm sau vài phút
        if (sdkInt >= Build.VERSION_CODES.M) {
            items += StartupPermissionItem(
                type = StartupPermissionType.BATTERY_UNRESTRICTED,
                title = "Chạy nền 24/7 (Bỏ giới hạn pin)",
                description = "Ngăn Android tự tắt dịch vụ chấm công khi tắt màn hình hoặc chạy liên tục cả ngày.",
                actionLabel = "Bỏ giới hạn pin",
                granted = ignoringBattery,
                required = canResolveBattery,
            )
        }

        // 3. Thông báo trạng thái 24/7 trên Android 13+
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            items += StartupPermissionItem(
                type = StartupPermissionType.NOTIFICATIONS,
                title = "Thông báo trạng thái 24/7",
                description = "Hiển thị thanh trạng thái dịch vụ đang trực và cảnh báo ngay khi mất mạng / mất máy.",
                actionLabel = "Cho phép thông báo",
                granted = notifGranted,
                required = true,
            )
        }

        // 4. Cho phép cài bản cập nhật tự động OTA trên Android 8+
        if (sdkInt >= Build.VERSION_CODES.O) {
            items += StartupPermissionItem(
                type = StartupPermissionType.INSTALL_UPDATES,
                title = "Cho phép tự cập nhật (OTA)",
                description = "Cho phép cài đặt ngay bản nâng cấp mới từ hệ thống mà không phải tìm bật lại sau này.",
                actionLabel = "Cho phép cài đặt",
                granted = installGranted,
                required = canResolveInstall,
            )
        }

        // 5. Trợ năng điều khiển màn hình từ xa & tự xác nhận cập nhật OTA không chạm (khuyên bật 1 lần trên TV Box)
        if (canResolveA11y || a11yGranted) {
            items += StartupPermissionItem(
                type = StartupPermissionType.REMOTE_ACCESSIBILITY,
                title = "Trợ năng Điều khiển & Tự cài OTA từ xa",
                description = "Bật 1 lần để điều khiển toàn bộ màn hình TV Box từ xa qua Web Tổng và tự bấm xác nhận cập nhật OTA không cần Remote.",
                actionLabel = "Bật Trợ năng TV Box",
                granted = a11yGranted,
                required = false,
            )
        }

        return StartupPermissionsSnapshot(
            isTvDevice = isTvDevice,
            isDefaultHomeLauncher = isDefaultHomeLauncher,
            canSetHomeLauncher = canResolveHome,
            items = items,
        )
    }

    private const val SETUP_PREFS = "chamcong_startup_gate"
    private const val KEY_BYPASSED = "rom_missing_perm_bypassed"

    fun isSetupBypassed(context: Context): Boolean = runCatching {
        context.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BYPASSED, false)
    }.getOrDefault(false)

    fun markSetupBypassed(context: Context) {
        runCatching {
            context.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BYPASSED, true).apply()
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
        val hasSu = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su").any { p ->
            runCatching { java.io.File(p).let { it.exists() && it.canExecute() } }.getOrDefault(false)
        }
        if (!hasSu) return
        runCatching {
            val a11yComp = "$pkg/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService"
            val curServices = runCatching {
                Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            }.getOrDefault("")
            val nextServices = when {
                curServices.contains(a11yComp) -> curServices
                curServices.isBlank() -> a11yComp
                else -> "$curServices:$a11yComp"
            }
            val cmds = buildString {
                append("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; ")
                append("appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
                append("appops set $pkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
                append("appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    append("pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1; ")
                }
                append("settings put secure enabled_accessibility_services '$nextServices' >/dev/null 2>&1; ")
                append("settings put secure accessibility_enabled 1 >/dev/null 2>&1; ")
                append("settings put secure screensaver_enabled 0 >/dev/null 2>&1; ")
                append("settings put global hdmi_control_auto_device_off_enabled 0 >/dev/null 2>&1; ")
                append("settings put global wifi_sleep_policy 2 >/dev/null 2>&1; ")
                append("settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1; ")
                append("settings put global auto_time 1 >/dev/null 2>&1; ")
                append("settings put global auto_time_zone 1 >/dev/null 2>&1; ")
                append("settings put global window_animation_scale 0 >/dev/null 2>&1; ")
                append("settings put global transition_animation_scale 0 >/dev/null 2>&1; ")
                append("settings put global animator_duration_scale 0 >/dev/null 2>&1")
            }
            Runtime.getRuntime().exec(arrayOf("su", "-c", cmds)).waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** Mở màn hình bỏ giới hạn pin (hỗ trợ Oppo/Realme/OnePlus và mọi máy Android 6–15). */
    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context) {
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

    /** Mở trực tiếp trang cấp quyền tự bật app (Overlay; tự fallback Màn hình chính nếu ROM không có Overlay). */
    fun openAutoLaunchSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && canResolveOverlaySettings(context)) {
            TvAutoBootHelper.openOverlayPermissionSettings(context)
        } else {
            TvAutoBootHelper.enableTvHomeLauncherAndPrompt(context)
        }
    }

    /** Mở trang Cài đặt thông báo ứng dụng (dùng khi hộp thoại hệ thống bị từ chối vĩnh viễn). */
    fun openNotificationSettings(context: Context) {
        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startSafe(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        } else false
        if (!opened) {
            startSafe(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        }
    }

    /** Mở trang cho phép cài đặt bản cập nhật APK (Nguồn không xác định, Android 8+). */
    fun openInstallUnknownAppsSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val direct = startSafe(context, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            if (direct) return
        }
        startSafe(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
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

    private fun canResolveHomeSettings(context: Context): Boolean =
        canResolve(context, Intent(Settings.ACTION_HOME_SETTINGS)) ||
            canResolve(context, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))

    @SuppressLint("BatteryLife")
    private fun canResolveBatterySettings(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && (
            canResolve(context, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) ||
                canResolve(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            )

    private fun canResolveInstallSources(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            canResolve(context, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))

    private fun canResolve(context: Context, intent: Intent): Boolean = runCatching {
        intent.resolveActivity(context.packageManager) != null
    }.getOrDefault(false)

    private fun startSafe(context: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
