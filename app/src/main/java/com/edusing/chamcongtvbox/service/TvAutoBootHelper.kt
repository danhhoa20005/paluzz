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

    /** Android 7–9 tự mở trực tiếp; Android 10+ cần quyền Hiển thị trên app khác hoặc làm Màn hình chính TV. */
    fun canAutoLaunchUiOnBoot(context: Context): Boolean = canAutoLaunchUiOnBootForSdk(
        sdkInt = Build.VERSION.SDK_INT,
        hasOverlayPermission = hasOverlayPermission(context),
        isDefaultHomeLauncher = isDefaultHomeLauncher(context),
    )

    internal fun canAutoLaunchUiOnBootForSdk(
        sdkInt: Int,
        hasOverlayPermission: Boolean,
        isDefaultHomeLauncher: Boolean,
    ): Boolean = isDefaultHomeLauncher || sdkInt < Build.VERSION_CODES.Q || hasOverlayPermission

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

    /** Chuỗi dự phòng khi ROM TV Box ẩn `RoleManager` hoặc tự hủy nhanh `RequestRoleActivity`. */
    fun launchHomeSettingsOrChooserFallback(context: Context): Pair<Boolean, String> {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val appCtx = context.applicationContext
        val homeSettings = Intent(Settings.ACTION_HOME_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (runCatching { homeSettings.resolveActivity(appCtx.packageManager) != null }.getOrDefault(false) &&
            runCatching { appCtx.startActivity(homeSettings); true }.getOrDefault(false)
        ) {
            return true to "Đã mở cài đặt Ứng dụng Màn hình chính trên TV — hãy chọn 'Chấm công & Điểm danh' để thay thế Giao diện Hệ thống!"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val defApps = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            if (runCatching { defApps.resolveActivity(appCtx.packageManager) != null }.getOrDefault(false) &&
                runCatching { appCtx.startActivity(defApps); true }.getOrDefault(false)
            ) {
                return true to "Đã mở trang Ứng dụng mặc định — hãy chọn mục 'Ứng dụng Màn hình chính' › Chọn 'Chấm công & Điểm danh'!"
            }
        }

        val homeChooser = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openedChooser = runCatching {
            appCtx.startActivity(homeChooser)
            true
        }.getOrDefault(false)
        return if (openedChooser) {
            true to "Đã kích hoạt bảng chọn Màn hình chính — hãy chọn 'Chấm công & Điểm danh' và bấm 'Luôn chọn (Always)'!"
        } else {
            false to "ROM TV Box này khóa bảng chọn Màn hình chính — hãy chạy file Cai_Dat_TVBox_1_Lan_Vinh_Vien để khóa Giao diện Hệ thống tự động."
        }
    }

    /** Tắt alias Màn hình chính TV Box để Android tự khôi phục ngay giao diện Home gốc của Box. */
    fun disableTvHomeLauncher(context: Context) {
        setAdminExplicitlyDisabledHomeOs(context, disabled = true)
        setTvHomeAliasEnabled(context, enabled = false)
    }

    /** Mở màn hình cấp quyền "Hiển thị trên ứng dụng khác" (dự phòng trên ROM khóa cứng đổi Launcher). */
    fun openOverlayPermissionSettings(context: Context) {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!opened) {
            runCatching {
                val fallback = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(fallback)
            }
        }
    }

    /** Mở Cài đặt hệ thống của TV Box (lối thoát nhanh khi đang làm Giao diện Hệ thống). */
    fun openSystemSettings(context: Context) {
        SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(240_000L)
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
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
        val activeAct = InAppWindowBridge.activeActivity()?.takeIf { !it.isFinishing }
        if (activeAct != null && runCatching { activeAct.startActivity(launch); true }.getOrDefault(false)) {
            return@runCatching true
        }
        appCtx.startActivity(launch)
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
