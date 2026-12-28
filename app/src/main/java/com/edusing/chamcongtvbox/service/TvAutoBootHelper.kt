package com.edusing.chamcongtvbox.service

import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import com.edusing.chamcongtvbox.presentation.MainActivity
import com.edusing.chamcongtvbox.service.remote.InAppWindowBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bộ hỗ trợ đặt ứng dụng thay thế **Giao diện Hệ thống (Hệ điều hành / Màn hình chính mặc định)** trên Android TV Box:
 * - Trụ cột bắt buộc 2/2 (v3.3.0): Khi mở lại máy / mất điện có lại / bấm nút Home trên Remote,
 *   Android khởi động **0 giây vào thẳng ứng dụng Chấm công & Điểm danh** mà không qua Launcher TV gốc.
 * - Chuỗi kích hoạt đa tầng: Device Owner (`addPersistentPreferredActivity`) -> Root (`cmd package set-home-activity`)
 *   -> Local ADB `5555` -> Android 10+ `RoleManager.ROLE_HOME` (bảng hỏi 1 chạm ngay trên TV) -> `ACTION_HOME_SETTINGS` -> `CATEGORY_HOME` chooser.
 */
object TvAutoBootHelper {

    private const val TV_HOME_ALIAS_CLASS = "com.edusing.chamcongtvbox.TvHomeLauncherAlias"
    private const val HOME_OS_PREFS = "paluzz_home_os_prefs_v330"
    private const val KEY_ADMIN_DISABLED_HOME_OS = "admin_explicitly_disabled_home_os"

    private val foregroundFlag = AtomicBoolean(false)

    fun setAppInForeground(inForeground: Boolean) {
        foregroundFlag.set(inForeground)
    }

    fun isAppInForeground(): Boolean = foregroundFlag.get()

    private fun protectedContext(context: Context): Context {
        val appCtx = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { appCtx.createDeviceProtectedStorageContext() }.getOrNull() ?: appCtx
        } else {
            appCtx
        }
    }

    fun isAdminExplicitlyDisabledHomeOs(context: Context): Boolean = runCatching {
        protectedContext(context)
            .getSharedPreferences(HOME_OS_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ADMIN_DISABLED_HOME_OS, false)
    }.getOrDefault(false)

    fun setAdminExplicitlyDisabledHomeOs(context: Context, disabled: Boolean) {
        runCatching {
            protectedContext(context)
                .getSharedPreferences(HOME_OS_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ADMIN_DISABLED_HOME_OS, disabled)
                .apply()
        }
    }

    /** Tự bật sẵn `TvHomeLauncherAlias` ngay khi mở ứng dụng để `RoleManager.ROLE_HOME` luôn nhận diện 100%. */
    fun ensureHomeAliasEnabledForRoleIfAllowed(context: Context) {
        val appCtx = context.applicationContext
        if (isAdminExplicitlyDisabledHomeOs(appCtx)) return
        if (!isTvHomeAliasEnabled(appCtx)) {
            setTvHomeAliasEnabled(appCtx, enabled = true)
        }
    }

    /** Kiểm tra kho lưu trữ người dùng đã mở khoá (tránh đọc prefs lỗi lúc Direct Boot sớm). */
    fun isUserUnlocked(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            um?.isUserUnlocked != false
        } else {
            true
        }
    }.getOrDefault(true)

    /** Android 7–9 tự mở trực tiếp; Android 10–15 tự mở 100% khi có Trợ năng, Hiển thị trên app khác hoặc làm Màn hình chính TV. */
    fun canAutoLaunchUiOnBoot(context: Context): Boolean = canAutoLaunchUiOnBootForSdk(
        sdkInt = Build.VERSION.SDK_INT,
        hasOverlayPermission = hasOverlayPermission(context),
        isDefaultHomeLauncher = isDefaultHomeLauncher(context),
        a11yGranted = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isEnabled(context),
    )

    internal fun canAutoLaunchUiOnBootForSdk(
        sdkInt: Int,
        hasOverlayPermission: Boolean,
        isDefaultHomeLauncher: Boolean,
        a11yGranted: Boolean = false,
    ): Boolean = isDefaultHomeLauncher || a11yGranted || sdkInt < Build.VERSION_CODES.Q || hasOverlayPermission

    fun hasOverlayPermission(context: Context): Boolean = runCatching {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }.getOrDefault(false)

    fun isTvHomeAliasEnabled(context: Context): Boolean = runCatching {
        val comp = ComponentName(context.packageName, TV_HOME_ALIAS_CLASS)
        val state = context.packageManager.getComponentEnabledSetting(comp)
        state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    }.getOrDefault(true)

    private const val SIBLING_CMIS_HOME_PACKAGE = "com.example.cardreader"

    internal fun isTrustedCmisHomePackage(ownPackage: String, resolvedHomePackage: String?): Boolean {
        val pkg = resolvedHomePackage?.trim().orEmpty()
        return pkg.isNotEmpty() && (pkg == ownPackage || pkg == SIBLING_CMIS_HOME_PACKAGE)
    }

    @Suppress("DEPRECATION")
    fun isOwnPackageDefaultHomeLauncher(context: Context): Boolean {
        val appCtx = context.applicationContext
        val isDo = runCatching {
            val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            dpm?.isDeviceOwnerApp(appCtx.packageName) == true
        }.getOrDefault(false)
        if (isDo) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val heldViaRole = runCatching {
                val rm = appCtx.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleHeld(RoleManager.ROLE_HOME)
            }.getOrDefault(false)
            if (heldViaRole) return true
        }

        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = appCtx.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved?.activityInfo?.packageName == appCtx.packageName
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun isDefaultHomeLauncher(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (isOwnPackageDefaultHomeLauncher(appCtx)) return true
        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = appCtx.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            isTrustedCmisHomePackage(appCtx.packageName, resolved?.activityInfo?.packageName)
        }.getOrDefault(false)
    }

    /** Bật alias Màn hình chính TV Box và kích hoạt hộp thoại `RoleManager.ROLE_HOME` hoặc bảng chọn Home mặc định (1 chạm). */
    fun enableTvHomeLauncherAndPrompt(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        setAdminExplicitlyDisabledHomeOs(appCtx, disabled = false)
        setTvHomeAliasEnabled(appCtx, enabled = true)

        if (isOwnPackageDefaultHomeLauncher(appCtx)) {
            return true to "Ứng dụng đã là Giao diện Hệ thống (Màn hình chính mặc định) của TV Box!"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleAvailable = runCatching {
                val rm = appCtx.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)
            }.getOrDefault(false)
            if (roleAvailable) {
                InAppWindowBridge.requestHomeRolePrompt()
                if (InAppWindowBridge.activeActivity() == null || !isAppInForeground()) {
                    launchMainActivitySafe(appCtx)
                }
                return true to "Đã mở bảng chọn Giao diện Hệ thống trên TV — hãy chọn 'Chấm công & Điểm danh' rồi bấm 'Đặt làm mặc định / Luôn chọn'!"
            }
        }

        return launchHomeSettingsOrChooserFallback(context)
    }

    /** Chuỗi dự phòng khi ROM TV Box ẩn `RoleManager` hoặc tự hủy nhanh `RequestRoleActivity` (loại bỏ mọi Activity `Stub` giả). */
    fun launchHomeSettingsOrChooserFallback(context: Context): Pair<Boolean, String> {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val launchCtx: Context = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val pm = launchCtx.packageManager
        val startCandidate: (Intent) -> Boolean = { raw ->
            com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isRealResolvableActivity(pm, raw) &&
                runCatching {
                    val i = Intent(raw).apply {
                        if (launchCtx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    launchCtx.startActivity(i)
                    true
                }.getOrDefault(false)
        }

        if (startCandidate(Intent(Settings.ACTION_HOME_SETTINGS))) {
            return true to "Đã mở cài đặt Ứng dụng Màn hình chính trên TV — hãy chọn 'Chấm công & Điểm danh' để thay thế Giao diện Hệ thống!"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            startCandidate(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        ) {
            return true to "Đã mở trang Ứng dụng mặc định — hãy chọn mục 'Ứng dụng Màn hình chính' › Chọn 'Chấm công & Điểm danh'!"
        }

        val homeActivities = runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .count { info ->
                    val actName = info.activityInfo?.name
                    info.activityInfo?.enabled == true &&
                        !com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName(actName)
                }
        }.getOrDefault(0)
        if (homeActivities >= 2) {
            val homeChooser = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                if (launchCtx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { launchCtx.startActivity(homeChooser); true }.getOrDefault(false)) {
                return true to "Đã kích hoạt bảng chọn Màn hình chính — hãy chọn 'Chấm công & Điểm danh' và bấm 'Luôn chọn (Always)'!"
            }
        }

        if (openOverlayPermissionSettings(launchCtx)) {
            return true to "ROM TV Box khóa đổi Launcher mặc định — hãy gạt BẬT 'Hiển thị trên ứng dụng khác' (hoặc Trợ năng) để tự mở thẳng vào App khi bật máy."
        }
        return false to "ROM TV Box khóa đổi Launcher mặc định — chỉ cần bật Trợ năng TV Box là tự mở thẳng vào App 100% khi bật máy!"
    }

    /** Tắt alias Màn hình chính TV Box để Android tự khôi phục ngay giao diện Home gốc của Box. */
    fun disableTvHomeLauncher(context: Context) {
        setAdminExplicitlyDisabledHomeOs(context, disabled = true)
        setTvHomeAliasEnabled(context, enabled = false)
    }

    /** Mở màn hình cấp quyền "Hiển thị trên ứng dụng khác" (dự phòng trên ROM khóa cứng đổi Launcher, giữ nguyên Activity context). */
    fun openOverlayPermissionSettings(context: Context): Boolean {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val launchCtx: Context = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val pm = launchCtx.packageManager
        val pkgUri = Uri.parse("package:${launchCtx.packageName}")
        val candidates = ArrayList<Intent>(4).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri))
                add(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        }
        for (candidate in candidates) {
            if (!com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isRealResolvableActivity(pm, candidate)) continue
            val toStart = Intent(candidate).apply {
                if (launchCtx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { launchCtx.startActivity(toStart); true }.getOrDefault(false)) {
                return true
            }
        }
        return openSystemSettings(launchCtx)
    }

    /** Mở Cài đặt hệ thống của TV Box đa tầng (`ACTION_SETTINGS` -> `com.android.tv.settings/.MainSettings` -> `getLaunchIntentForPackage`). */
    fun openSystemSettings(context: Context): Boolean {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val launchCtx: Context = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.unwrapHostActivity(context) ?: context
        val pm = launchCtx.packageManager
        val candidates = ArrayList<Intent>(5).apply {
            add(Intent(Settings.ACTION_SETTINGS))
            add(Intent().setComponent(ComponentName("com.android.tv.settings", "com.android.tv.settings.MainSettings")))
            runCatching { pm.getLaunchIntentForPackage("com.android.tv.settings") }.getOrNull()?.let(::add)
            runCatching { pm.getLaunchIntentForPackage("com.android.settings") }.getOrNull()?.let(::add)
        }
        for (candidate in candidates) {
            if (!com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isRealResolvableActivity(pm, candidate)) continue
            val toStart = Intent(candidate).apply {
                if (launchCtx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { launchCtx.startActivity(toStart); true }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    /** Mở thẳng [MainActivity] lên tiền cảnh an toàn sau khi TV Box vừa có điện lại hoặc Reset (ưu tiên cửa sổ Trợ năng vượt BAL Android 10–15). */
    fun launchMainActivitySafe(context: Context): Boolean = runCatching {
        val appCtx = context.applicationContext
        val launch = Intent(appCtx, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(EXTRA_FROM_BOOT, true)
        }
        val a11y = (context as? com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService)
            ?: com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.instance
        if (a11y != null && a11y.launchActivityFromAccessibility(launch)) {
            return@runCatching true
        }
        val activeAct = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.unwrapHostActivity(context)
        if (activeAct != null && runCatching { activeAct.startActivity(launch); true }.getOrDefault(false)) {
            return@runCatching true
        }
        val balOpts = SystemRebootAndBootBridge.buildCreatorBalActivityOptionsBundle()
        if (balOpts != null) appCtx.startActivity(launch, balOpts) else appCtx.startActivity(launch)
        true
    }.getOrDefault(false)

    internal fun setTvHomeAliasEnabled(context: Context, enabled: Boolean) {
        runCatching {
            val comp = ComponentName(context.packageName, TV_HOME_ALIAS_CLASS)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(comp, newState, PackageManager.DONT_KILL_APP)
        }
    }

    const val EXTRA_FROM_BOOT = "extra_from_boot"
}
