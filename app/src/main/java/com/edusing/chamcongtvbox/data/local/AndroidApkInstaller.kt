package com.edusing.chamcongtvbox.data.local

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.edusing.chamcongtvbox.domain.model.UpdateInstallMode
import com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome
import com.edusing.chamcongtvbox.service.BootReceiver
import com.edusing.chamcongtvbox.service.remote.SelfOtaAutoConfirmer
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

/**
 * Bộ cài đặt APK thông minh 3 tầng cho mọi dòng Android TV Box (7–15) & Điện thoại:
 * 1. **Device Owner (`PackageInstaller` API chuẩn Google)**: tự cài đè 100% âm thầm, không cần màn hình hay Root.
 * 2. **Root (`su -c pm install -r`)**: tự cài đè 100% âm thầm trên các dòng TV Box Trung Quốc có sẵn quyền `su`.
 * 3. **Hộp thoại chuẩn (`FileProvider`)**: bật sẵn màn hình xác nhận 1 chạm trên máy cá nhân / Box chưa cấp Device Owner.
 */
class AndroidApkInstaller(
    context: Context,
) {
    private val appContext = context.applicationContext

    fun detectInstallMode(): UpdateInstallMode = when {
        isDeviceOwner() -> UpdateInstallMode.SILENT_DEVICE_OWNER
        hasRootSuBinary() -> UpdateInstallMode.SILENT_ROOT
        isAndroid12UnattendedSelfUpdater() -> UpdateInstallMode.SILENT_ANDROID12_SELF
        isAccessibilityAutoConfirmReady() -> UpdateInstallMode.SILENT_ACCESSIBILITY
        else -> UpdateInstallMode.PROMPT_USER
    }

    fun isDeviceOwner(): Boolean = runCatching {
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(appContext.packageName) == true
    }.getOrDefault(false)

    private fun isAndroid12UnattendedSelfUpdater(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !canInstallUnknownSources()) return false
        val installerPkg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                appContext.packageManager.getInstallSourceInfo(appContext.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getInstallerPackageName(appContext.packageName)
            }
        }.getOrNull()
        return installerPkg == appContext.packageName
    }

    private fun isAccessibilityAutoConfirmReady(): Boolean =
        canInstallUnknownSources() && TvRemoteAccessibilityService.isEnabled(appContext)

    suspend fun installVerifiedApk(apkFile: File, allowInteractiveFallback: Boolean): ApkInstallOutcome = withContext(Dispatchers.IO) {
        if (!apkFile.exists() || apkFile.length() < 100_000L) {
            return@withContext ApkInstallOutcome(false, "Tệp APK không tồn tại hoặc bị hỏng.")
        }
        val pkgError = validateArchiveMatchesSelf(apkFile)
        if (pkgError != null) return@withContext ApkInstallOutcome(false, pkgError)

        // Tầng 1: Tự cài âm thầm chuẩn Google qua Device Owner (PackageInstaller)
        if (isDeviceOwner()) {
            val ok = installViaPackageInstallerSession(apkFile)
            if (ok) return@withContext ApkInstallOutcome(true, "Đang tự cài bản cập nhật âm thầm (Device Owner)...", silentStarted = true)
        }

        // Tầng 2: Tự cài âm thầm qua Root `su` (TV Box AOSP)
        if (hasRootSuBinary()) {
            val rootOk = installViaRootSu(apkFile)
            if (rootOk) return@withContext ApkInstallOutcome(true, "Đã cài đè âm thầm thành công (Root) — ứng dụng sẽ tự mở lại.", silentStarted = true)
        }

        // Tầng 3: Android 12+ Unattended Self-Update hoặc Tầng 4: Tự xác nhận qua Trợ năng (AccessibilityService)
        if (canInstallUnknownSources() && (isAndroid12UnattendedSelfUpdater() || TvRemoteAccessibilityService.isEnabled(appContext))) {
            SelfOtaAutoConfirmer.arm(appContext, durationMs = 90_000L)
            val sessionOk = installViaPackageInstallerSession(apkFile)
            if (sessionOk) {
                return@withContext ApkInstallOutcome(
                    true,
                    "Đang tự động cài đặt bản cập nhật không chạm — ứng dụng sẽ tự mở lại sau ít giây.",
                    silentStarted = true,
                )
            }
        }

        if (!allowInteractiveFallback) {
            return@withContext ApkInstallOutcome(
                false,
                "Đã tải sẵn bản mới — cần bật Trợ năng điều khiển từ xa 1 lần hoặc bấm Cài đặt để tự cài không chạm.",
            )
        }

        // Tầng dự phòng: Mở trình cài đặt hệ thống (vẫn bật sẵn SelfOtaAutoConfirmer nếu Trợ năng vừa được kích hoạt)
        if (!canInstallUnknownSources()) {
            openUnknownSourcesSettings()
            return@withContext ApkInstallOutcome(
                false,
                "Hãy bật 'Cho phép từ nguồn này' 1 lần rồi quay lại — App sẽ tự cài bản mới ngay!",
            )
        }
        SelfOtaAutoConfirmer.arm(appContext, durationMs = 90_000L)
        val launched = installViaPackageInstallerSession(apkFile) || launchInteractiveInstallIntent(apkFile)
        if (launched) {
            ApkInstallOutcome(true, "Đã kích hoạt trình cài đặt bản mới.")
        } else {
            SelfOtaAutoConfirmer.disarm()
            ApkInstallOutcome(false, "Không mở được trình cài đặt APK (hãy cấp quyền cài ứng dụng từ nguồn này).")
        }
    }

    fun canInstallUnknownSources(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || runCatching { appContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    private fun openUnknownSourcesSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }
    }

    @Suppress("DEPRECATION")
    private fun validateArchiveMatchesSelf(apkFile: File): String? = runCatching {
        val pm = appContext.packageManager
        val info = pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            ?: return "Không đọc được thông tin gói APK (tệp có thể bị lỗi)."
        if (info.packageName != appContext.packageName) {
            return "Sai gói ứng dụng (${info.packageName}) — từ chối cài đặt."
        }
        null
    }.getOrElse { "Lỗi kiểm tra APK: ${it.message}" }

    private fun installViaPackageInstallerSession(apkFile: File): Boolean = runCatching {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            FileInputStream(apkFile).use { input ->
                session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val callbackIntent = Intent(appContext, BootReceiver::class.java).apply {
                setPackage(appContext.packageName)
                action = ACTION_PACKAGE_INSTALL_STATUS
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(appContext, sessionId, callbackIntent, flags)
            session.commit(pi.intentSender)
        }
        true
    }.getOrDefault(false)

    private fun installViaRootSu(apkFile: File): Boolean = runCatching {
        val pkg = appContext.packageName
        val safePath = apkFile.absolutePath.replace("'", "'\\''")
        val cmd = buildString {
            append("cp '$safePath' /data/local/tmp/chamcong_ota.apk && ")
            append("chmod 644 /data/local/tmp/chamcong_ota.apk && ")
            append("(nohup sh -c \"sleep 4; monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || am start -n $pkg/.presentation.MainActivity >/dev/null 2>&1\" >/dev/null 2>&1 &) && ")
            append("(pm install -r -g -d /data/local/tmp/chamcong_ota.apk || pm install -r -g /data/local/tmp/chamcong_ota.apk || cmd package install -r -g /data/local/tmp/chamcong_ota.apk) && ")
            append("rm -f /data/local/tmp/chamcong_ota.apk")
        }
        runRootShellCommand(cmd, timeoutSec = 90L)
    }.getOrDefault(false)

    private fun launchInteractiveInstallIntent(apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun hasRootSuBinary(): Boolean = probeRootSuAvailable()

    companion object {
        const val ACTION_PACKAGE_INSTALL_STATUS = "com.edusing.chamcongtvbox.ACTION_PACKAGE_INSTALL_STATUS"
        private val SU_CANDIDATES = listOf(
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/vendor/xbin/su",
            "/product/bin/su",
            "/system_ext/bin/su",
            "/system_ext/xbin/su",
            "/odm/bin/su",
            "/su/bin/su",
            "/system/su/bin/su",
            "/system/xbin/su0",
            "/system/xbin/daemonsu",
            "/system/bin/.ext/.su",
            "su",
        )

        @Volatile
        private var cachedRootSuConfirmed: Boolean = false

        internal fun runRootShellCommand(
            script: String,
            timeoutSec: Long = 10L,
            requireOutputToken: String? = null,
        ): Boolean {
            for (suBin in SU_CANDIDATES) {
                if (suBin.startsWith("/") && !runCatching { File(suBin).exists() }.getOrDefault(false)) continue
                val invocations = listOf<Pair<Array<String>, String?>>(
                    arrayOf(suBin, "0", "/system/bin/sh", "-c", script) to null,
                    arrayOf(suBin, "root", "/system/bin/sh", "-c", script) to null,
                    arrayOf(suBin, "-c", script) to null,
                    arrayOf(suBin, "0", "sh", "-c", script) to null,
                    arrayOf(suBin) to "$script\nexit\n",
                )
                for ((cmdArr, stdinPayload) in invocations) {
                    var proc: Process? = null
                    try {
                        proc = Runtime.getRuntime().exec(cmdArr)
                        if (stdinPayload != null) {
                            proc.outputStream.use { out ->
                                out.write(stdinPayload.toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        } else {
                            runCatching { proc.outputStream.close() }
                        }
                        val finished = proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
                        if (!finished) {
                            proc.destroyForcibly()
                            continue
                        }
                        if (proc.exitValue() == 0) {
                            if (requireOutputToken == null) return true
                            val stdout = runCatching { proc.inputStream.bufferedReader(Charsets.UTF_8).readText() }.getOrDefault("")
                            if (stdout.contains(requireOutputToken)) return true
                        }
                    } catch (_: Throwable) {
                        runCatching { proc?.destroyForcibly() }
                    }
                }
            }
            return false
        }

        internal fun runDirectRootExec(
            directArgs: Array<String>,
            timeoutSec: Long = 3L,
        ): Boolean {
            if (directArgs.isEmpty()) return false
            for (suBin in SU_CANDIDATES) {
                if (suBin.startsWith("/") && !runCatching { File(suBin).exists() }.getOrDefault(false)) continue
                for (prefix in listOf(arrayOf(suBin, "0"), arrayOf(suBin, "root"), arrayOf(suBin))) {
                    var proc: Process? = null
                    try {
                        proc = Runtime.getRuntime().exec(prefix + directArgs)
                        runCatching { proc.outputStream.close() }
                        val finished = proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
                        if (!finished) {
                            proc.destroyForcibly()
                            continue
                        }
                        if (proc.exitValue() == 0) return true
                    } catch (_: Throwable) {
                        runCatching { proc?.destroyForcibly() }
                    }
                }
            }
            return false
        }

        internal fun probeRootSuAvailable(): Boolean {
            if (cachedRootSuConfirmed) return true
            val hasCandidate = SU_CANDIDATES.any { it == "su" || runCatching { File(it).exists() }.getOrDefault(false) }
            if (!hasCandidate) return false
            val ok = runRootShellCommand("/system/bin/id || id", timeoutSec = 3L, requireOutputToken = "uid=0")
            if (ok) cachedRootSuConfirmed = true
            return ok
        }

        /**
         * Tự động cấp ngầm trọn bộ quyền cài đặt OTA & Trợ năng trên các dòng Android TV Box có Root (kể cả AOSP `su 0` Rockchip/Allwinner/Amlogic)
         * để cập nhật từ GitHub 100% không hiện bảng "Cập nhật / Hủy".
         */
        fun autoProvisionZeroTouchPermissionsAsync(context: Context) {
            val appCtx = context.applicationContext
            Thread({
                runCatching {
                    if (!probeRootSuAvailable()) return@Thread
                    val pkg = appCtx.packageName
                    val ownA11y = "$pkg/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService"
                    val siblingCardPkg = "com.example.cardreader"
                    val siblingCardInstalled = runCatching { appCtx.packageManager.getPackageInfo(siblingCardPkg, 0) != null }.getOrDefault(false)
                    val siblingA11y = "$siblingCardPkg/com.example.cardreader.CardReaderAccessibilityService"

                    val curServices = runCatching {
                        Settings.Secure.getString(appCtx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                    }.getOrDefault("")
                    val parts = curServices.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                    if (parts.none { it.equals(ownA11y, ignoreCase = true) }) parts.add(ownA11y)
                    if (siblingCardInstalled && parts.none { it.equals(siblingA11y, ignoreCase = true) }) parts.add(siblingA11y)
                    val nextServices = parts.joinToString(":")

                    val cmds = buildString {
                        append("dpm set-device-owner $pkg/.service.TvDeviceAdminReceiver >/dev/null 2>&1; ")
                        append("dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; ")
                        append("appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
                        append("appops set $pkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
                        append("appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                        if (siblingCardInstalled) {
                            append("dumpsys deviceidle whitelist +$siblingCardPkg >/dev/null 2>&1; ")
                            append("appops set $siblingCardPkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; ")
                            append("appops set $siblingCardPkg REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1; ")
                            append("appops set $siblingCardPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            append("pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1; ")
                        }
                        append("settings put secure enabled_accessibility_services '$nextServices' >/dev/null 2>&1; ")
                        append("settings put secure accessibility_enabled 1 >/dev/null 2>&1; ")
                        append("settings put secure screensaver_enabled 0 >/dev/null 2>&1; ")
                        append("settings put global hdmi_control_auto_device_off_enabled 0 >/dev/null 2>&1; ")
                        append("settings put global stay_on_while_plugged_in 7 >/dev/null 2>&1; ")
                        append("settings put global window_animation_scale 0 >/dev/null 2>&1; ")
                        append("settings put global transition_animation_scale 0 >/dev/null 2>&1; ")
                        append("settings put global animator_duration_scale 0 >/dev/null 2>&1")
                    }
                    runRootShellCommand(cmds, timeoutSec = 8L)
                }
            }, "Paluzz-ZeroTouchProvision").apply { isDaemon = true }.start()
        }
    }
}
