package com.edusing.chamcongtvbox.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.edusing.chamcongtvbox.AttendanceTvApp
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.service.remote.SelfOtaAutoConfirmer

/**
 * Tự động khởi chạy dịch vụ nền 24/7 và mở thẳng giao diện chấm công trên TV Box sau khi mất điện có lại:
 * - Hỗ trợ đầy đủ tín hiệu boot chuẩn (`BOOT_COMPLETED`), khởi động nhanh (`QUICKBOOT_POWERON`),
 *   box Trung Quốc (`com.intent.action.BOOT`), `LOCKED_BOOT_COMPLETED`, `REBOOT` và cập nhật gói.
 * - Mở thẳng `MainActivity` kể cả khi phiên vừa hết nhưng vẫn còn lưu tài khoản/mật khẩu để tự chờ mạng & đăng nhập.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == AndroidApkInstaller.ACTION_PACKAGE_INSTALL_STATUS) {
            handlePackageInstallStatus(context.applicationContext, intent)
            return
        }
        if (!isBootAction(action)) return

        val appCtx = context.applicationContext
        val pendingResult = runCatching { goAsync() }.getOrNull()
        val isAlarmWave = action == SystemRebootAndBootBridge.ACTION_FORCE_BOOT_INTO_APP &&
            intent.hasExtra("wave_index")

        if (!TvAutoBootHelper.isUserUnlocked(appCtx)) {
            AttendanceTvApp.scheduleBootWakeupAlarms(appCtx, longArrayOf(3_000L, 8_000L, 18_000L))
            runCatching { pendingResult?.finish() }
            return
        }

        val app = appCtx as? AttendanceTvApp ?: run {
            runCatching { pendingResult?.finish() }
            return
        }
        app.ensureInitializedAfterUnlock(fromDynamicUnlock = false)

        if (!isAlarmWave) {
            AttendanceTvApp.scheduleBootWakeupAlarms(appCtx, longArrayOf(2_500L, 7_500L, 16_000L, 28_000L))
        } else if (TvAutoBootHelper.isAppInForeground()) {
            AttendanceForegroundService.start(appCtx, fromBoot = false)
            runCatching { pendingResult?.finish() }
            return
        }

        TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(appCtx)
        SystemRebootAndBootBridge.trySilentEnableAccessibilityFast(appCtx)
        SystemRebootAndBootBridge.armPostResetForegroundGuard(90_000L)

        val isPackageReplaced = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (isPackageReplaced) {
            SelfOtaAutoConfirmer.disarm()
        }
        // Luôn khởi chạy dịch vụ nền 24/7 và mở thẳng vào App sau khi Reset / Mất điện có lại / Cập nhật OTA (0 gọi su nghẽn lúc boot!)
        AttendanceForegroundService.start(appCtx, fromBoot = true)
        SystemRebootAndBootBridge.fireBootFullScreenWakeupNotification(appCtx)
        TvAutoBootHelper.launchMainActivitySafe(appCtx)
        com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.instance?.scheduleForegroundLaunchWaves()
        Thread({
            runCatching { Thread.sleep(450L) }
            runCatching { pendingResult?.finish() }
        }, "Paluzz-BootReceiver-Finish").apply { isDaemon = true }.start()
    }

    private fun handlePackageInstallStatus(appCtx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                } ?: return
                SelfOtaAutoConfirmer.arm(appCtx, durationMs = 90_000L)
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { appCtx.startActivity(confirmIntent) }
            }
            PackageInstaller.STATUS_SUCCESS -> SelfOtaAutoConfirmer.disarm()
            else -> SelfOtaAutoConfirmer.disarm()
        }
    }

    companion object {
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_REBOOT,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.intent.action.BOOT",
            SystemRebootAndBootBridge.ACTION_FORCE_BOOT_INTO_APP,
        )

        internal fun isBootAction(action: String): Boolean = action in BOOT_ACTIONS
    }
}
