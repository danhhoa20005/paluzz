package com.edusing.chamcongtvbox.data.local

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.edusing.chamcongtvbox.domain.model.UpdateInstallMode
import com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome
import com.edusing.chamcongtvbox.service.BootReceiver
import com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge
import com.edusing.chamcongtvbox.service.remote.SelfOtaAutoConfirmer
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Bộ cài đặt APK & Cầu nối Root đa giao thức cho mọi dòng Android TV Box (Allwinner HL2.0 Z3, Rockchip, Amlogic, Magisk, SuperSU, KernelSU, APatch):
 * 1. **Device Owner (`PackageInstaller` API chuẩn Google)**: tự cài đè 100% âm thầm.
 * 2. **Root đa tầng (`su -c`, `su 0 /system/bin/sh` qua `stdin` không cờ `-c`, mở rộng `PATH`, bỏ qua lỗi SELinux `File.exists()` + `setenforce 0`)**:
 *    tự cài đè 100% âm thầm không hiện hộp thoại "Cập nhật / Hủy".
 * 3. **Android 12+ Self-Updater / Trợ năng tự xác nhận (`SelfOtaAutoConfirmer`)**.
 */
class AndroidApkInstaller(
    context: Context,
) {
    private val appContext = context.applicationContext

    fun detectInstallMode(): UpdateInstallMode = when {
        isDeviceOwner() -> UpdateInstallMode.SILENT_DEVICE_OWNER
        hasRootSuBinary() || com.edusing.chamcongtvbox.service.LocalAdbRebootHelper.isPortOpen(timeoutMs = 100) -> UpdateInstallMode.SILENT_ROOT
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

        // Tầng 2: Tự cài âm thầm qua Root `su` / Vendor Root hoặc Cầu nối ADB nội bộ `5555`
        if (installViaRootSu(apkFile)) {
            return@withContext ApkInstallOutcome(true, "Đã cài đè âm thầm thành công (Root) — ứng dụng sẽ tự mở lại.", silentStarted = true)
        }
        if (installViaLocalAdb(apkFile)) {
            return@withContext ApkInstallOutcome(true, "Đã cài đè âm thầm thành công (ADB nội bộ) — ứng dụng sẽ tự mở lại.", silentStarted = true)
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
                "Đã tải sẵn bản mới — bấm 'Mở khóa toàn quyền TV Box (1 chạm)' trên màn hình để tự cập nhật ngầm vĩnh viễn.",
            )
        }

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
            append("setenforce 0 >/dev/null 2>&1; echo 0 > /sys/fs/selinux/enforce 2>/dev/null; ")
            append("cp '$safePath' /data/local/tmp/chamcong_ota.apk && ")
            append("chmod 644 /data/local/tmp/chamcong_ota.apk && ")
            append("(nohup /system/bin/sh -c \"sleep 4; monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || am start -n $pkg/.presentation.MainActivity >/dev/null 2>&1\" >/dev/null 2>&1 &) && ")
            append("(pm install -r -g -d /data/local/tmp/chamcong_ota.apk || pm install -r -g /data/local/tmp/chamcong_ota.apk || cmd package install -r -g /data/local/tmp/chamcong_ota.apk) && ")
            append("rm -f /data/local/tmp/chamcong_ota.apk")
        }
        val ok = runRootShellCommand(cmd, timeoutSec = 90L)
        if (ok) {
            cachedRootSuConfirmed = true
            true
        } else {
            SystemRebootAndBootBridge.tryVendorRootShell(cmd)
        }
    }.getOrDefault(false)

    private fun installViaLocalAdb(apkFile: File): Boolean = runCatching {
        if (!com.edusing.chamcongtvbox.service.LocalAdbRebootHelper.isPortOpen(timeoutMs = 120)) return@runCatching false
        val pkg = appContext.packageName
        val safePath = apkFile.absolutePath.replace("'", "'\\''")
        val cmd = buildString {
            append("cp '$safePath' /data/local/tmp/chamcong_ota.apk && ")
            append("chmod 644 /data/local/tmp/chamcong_ota.apk && ")
            append("(nohup /system/bin/sh -c \"sleep 4; monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || am start -n $pkg/.presentation.MainActivity >/dev/null 2>&1\" >/dev/null 2>&1 &) && ")
            append("(pm install -r -g -d /data/local/tmp/chamcong_ota.apk || pm install -r -g /data/local/tmp/chamcong_ota.apk || cmd package install -r -g /data/local/tmp/chamcong_ota.apk) && ")
            append("rm -f /data/local/tmp/chamcong_ota.apk")
        }
        val (adbOk, _) = com.edusing.chamcongtvbox.service.LocalAdbRebootHelper.tryRunShellCommand(
            context = appContext,
            shellCommand = cmd,
            allowInteractivePrompt = false,
        )
        adbOk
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

    private fun hasRootSuBinary(): Boolean = probeRootSuAvailable(allowInteractiveGrant = false)

    companion object {
        const val ACTION_PACKAGE_INSTALL_STATUS = "com.edusing.chamcongtvbox.ACTION_PACKAGE_INSTALL_STATUS"
        private const val ENRICHED_ROOT_PATH =
            "/sbin:/debug_ramdisk:/su/bin:/su/xbin:/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:/data/adb:/magisk/.core/bin:/system/xbin:/system/bin:/vendor/xbin:/vendor/bin:/product/bin:/product/xbin:/system_ext/bin:/system_ext/xbin:/odm/bin"

        /**
         * Danh sách đầy đủ mọi đường dẫn `su` / `rootshell` trên Android TV Box (Allwinner HL2.0 Z3, Rockchip, Amlogic, Magisk SAR `/debug_ramdisk/su`, KernelSU, APatch, SuperSU).
         * Lưu ý: KHÔNG lọc trước bằng `File(path).exists()` vì SELinux trên Android 10–14 chặn `stat/getattr` của `untrusted_app` dù vẫn cho phép `execve()`!
         */
        internal val SU_CANDIDATES = listOf(
            "su",
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/su/bin/su",
            "/su/xbin/su",
            "/vendor/bin/su",
            "/vendor/xbin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/data/adb/magisk/su",
            "/data/adb/su",
            "/magisk/.core/bin/su",
            "/product/bin/su",
            "/product/xbin/su",
            "/system_ext/bin/su",
            "/system_ext/xbin/su",
            "/odm/bin/su",
            "/oem/bin/su",
            "/dev/su",
            "/system/xbin/su0",
            "/system/bin/su0",
            "/vendor/xbin/su0",
            "/system/xbin/rootshell",
            "/system/bin/rootshell",
            "/vendor/bin/rootshell",
            "/system/xbin/daemonsu",
            "/system/bin/.ext/.su",
            "/system/xbin/bstk/su",
            "/system/xbin/ku.sud",
        )

        @Volatile
        internal var cachedRootSuConfirmed: Boolean = false

        private data class WorkingRootMethod(val suBin: String, val style: Int)

        private val cachedMethodRef = AtomicReference<WorkingRootMethod?>(null)

        private fun shSingleQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

        private fun buildInvocationForStyle(suBin: String, style: Int, script: String): Pair<Array<String>, String?> = when (style) {
            // Style 0: Magisk / SuperSU / KernelSU / APatch chuẩn nhất (`su -c "<script>"` — đặt ĐẦU TIÊN để không bị lỗi getopt như `su 0 sh -c`)
            0 -> arrayOf(suBin, "-c", script) to null
            // Style 1: AOSP `su.c` / `su.cpp` & Allwinner `HL2.0 Z3` (`su 0 /system/bin/sh` truyền lệnh qua `stdin` — KHÔNG CÓ bất kỳ cờ `-c` nào trong argv!)
            1 -> arrayOf(suBin, "0", "/system/bin/sh") to "export PATH=$ENRICHED_ROOT_PATH:\$PATH\n$script\nexit \$?\n"
            // Style 2: Toybox / Busybox `su` (`su root /system/bin/sh` qua `stdin` — tránh lỗi `getpwnam("0")`)
            2 -> arrayOf(suBin, "root", "/system/bin/sh") to "export PATH=$ENRICHED_ROOT_PATH:\$PATH\n$script\nexit \$?\n"
            // Style 3: Qua `/system/bin/sh` mở rộng PATH (vượt qua lỗi Java `ProcessImpl` chặn `stat()` trên `/sbin` / `/debug_ramdisk`)
            3 -> arrayOf(
                "/system/bin/sh",
                "-c",
                "export PATH=$ENRICHED_ROOT_PATH:\$PATH; ${if (suBin == "su") "su" else shSingleQuote(suBin)} -c ${shSingleQuote(script)}",
            ) to null
            // Style 4: Interactive `su` thuần không tham số nhận lệnh qua `stdin`
            4 -> arrayOf(suBin) to "export PATH=$ENRICHED_ROOT_PATH:\$PATH\n$script\nexit \$?\n"
            // Style 5: AOSP cổ điển `su 0 /system/bin/sh -c`
            else -> arrayOf(suBin, "0", "/system/bin/sh", "-c", script) to null
        }

        private fun execSingleAttempt(
            cmdArr: Array<String>,
            stdinPayload: String?,
            timeoutMs: Long,
            requireOutputToken: String?,
        ): Pair<Boolean, Boolean> {
            // Pair<succeeded, timedOutWhileAlive>
            var proc: Process? = null
            try {
                proc = ProcessBuilder(*cmdArr).redirectErrorStream(true).start()
                if (stdinPayload != null) {
                    runCatching {
                        proc.outputStream.use { out ->
                            out.write(stdinPayload.toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    }
                } else {
                    runCatching { proc.outputStream.close() }
                }

                val outBuf = StringBuilder()
                val readerThread = Thread({
                    runCatching {
                        proc.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                            val ch = CharArray(512)
                            while (true) {
                                val n = r.read(ch)
                                if (n <= 0) break
                                if (outBuf.length < 16_384) {
                                    outBuf.append(ch, 0, n)
                                }
                            }
                        }
                    }
                }, "Root-Stdout-Drain").apply {
                    isDaemon = true
                    start()
                }

                val finished = waitForProcessCompat(proc, timeoutMs)
                if (!finished) {
                    destroyProcessCompat(proc)
                    return false to true
                }
                runCatching { readerThread.join(350L) }
                val code = proc.exitValue()
                val text = outBuf.toString()
                if (requireOutputToken != null) {
                    return text.contains(requireOutputToken) to false
                }
                return (code == 0) to false
            } catch (_: Throwable) {
                destroyProcessCompat(proc)
                return false to false
            } finally {
                runCatching { proc?.destroy() }
            }
        }

        internal fun waitForProcessCompat(proc: Process, timeoutMs: Long): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            }
            val deadlineMs = (System.nanoTime() / 1_000_000L) + timeoutMs.coerceAtLeast(1L)
            while (true) {
                try {
                    proc.exitValue()
                    return true
                } catch (_: IllegalThreadStateException) {
                    if ((System.nanoTime() / 1_000_000L) >= deadlineMs) return false
                    runCatching { Thread.sleep(25L) }
                }
            }
        }

        internal fun destroyProcessCompat(proc: Process?) {
            if (proc == null) return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.destroyForcibly()
                } else {
                    proc.destroy()
                }
            }
        }

        internal fun runRootShellCommand(
            script: String,
            timeoutSec: Long = 10L,
            requireOutputToken: String? = null,
        ): Boolean {
            val timeoutMs = (timeoutSec.coerceAtLeast(1L)) * 1_000L

            // 1. Ưu tiên phương thức Root đã xác nhận thành công trước đó (< 20ms)
            val cached = cachedMethodRef.get()
            if (cached != null) {
                val (cmdArr, stdin) = buildInvocationForStyle(cached.suBin, cached.style, script)
                if (execSingleAttempt(cmdArr, stdin, timeoutMs, requireOutputToken).first) {
                    cachedRootSuConfirmed = true
                    return true
                }
            }

            // 2. Quét toàn diện các đường dẫn `su` và 6 kiểu gọi
            val stylesToTry = intArrayOf(0, 1, 2, 3, 4, 5)
            var hangCount = 0
            for (suBin in SU_CANDIDATES) {
                for (style in stylesToTry) {
                    if (style == 3 && suBin != "su") continue
                    val (cmdArr, stdin) = buildInvocationForStyle(suBin, style, script)
                    val perAttemptMs = if (suBin == "su" || suBin == "/system/xbin/su" || suBin == "/system/bin/su" || suBin == "/sbin/su" || suBin == "/debug_ramdisk/su") {
                        timeoutMs
                    } else {
                        timeoutMs.coerceAtMost(2_500L)
                    }
                    val (ok, timedOut) = execSingleAttempt(cmdArr, stdin, perAttemptMs, requireOutputToken)
                    if (ok) {
                        cachedMethodRef.set(WorkingRootMethod(suBin, style))
                        cachedRootSuConfirmed = true
                        return true
                    }
                    if (timedOut) {
                        hangCount++
                        // Nếu tiến trình su đang chờ hộp thoại Grant trên TV mà hết giờ, không lặp treo 30 lần liên tiếp ở chế độ chạy nền
                        if (timeoutSec <= 5L && hangCount >= 2) return false
                        break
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
            val timeoutMs = (timeoutSec.coerceAtLeast(1L)) * 1_000L
            val cached = cachedMethodRef.get()
            val orderedBins = if (cached != null) {
                listOf(cached.suBin) + SU_CANDIDATES.filter { it != cached.suBin }
            } else {
                SU_CANDIDATES
            }
            val cmdLine = directArgs.joinToString(" ") { shSingleQuote(it) }
            for (suBin in orderedBins) {
                val attempts = listOf(
                    arrayOf(suBin, "-c", cmdLine),
                    arrayOf(suBin, "0") + directArgs,
                    arrayOf(suBin, "root") + directArgs,
                    arrayOf(suBin) + directArgs,
                )
                for (arr in attempts) {
                    val (ok, timedOut) = execSingleAttempt(arr, null, timeoutMs.coerceAtMost(2_500L), null)
                    if (ok) {
                        cachedRootSuConfirmed = true
                        return true
                    }
                    if (timedOut) break
                }
            }
            return false
        }

        internal fun describeActiveRootSource(): String {
            val m = cachedMethodRef.get()
            if (m != null) return m.suBin
            if (SystemRebootAndBootBridge.hasVendorRootService()) return "SystemMix"
            return "su"
        }

        internal fun probeRootSuAvailable(allowInteractiveGrant: Boolean = false): Boolean {
            if (cachedRootSuConfirmed) return true
            val waitSec = if (allowInteractiveGrant) 18L else 4L
            val ok = runRootShellCommand("/system/bin/id || id", timeoutSec = waitSec, requireOutputToken = "uid=0")
            if (ok) {
                cachedRootSuConfirmed = true
                return true
            }
            if (SystemRebootAndBootBridge.hasVendorRootService()) {
                cachedRootSuConfirmed = true
                return true
            }
            return false
        }

        /**
         * Tự động mở khóa toàn bộ quyền hệ thống ngay khi mở App trên TV Box đã Root / mở ADB nội bộ.
         */
        fun autoProvisionZeroTouchPermissionsAsync(context: Context) {
            val appCtx = context.applicationContext
            Thread({
                runCatching {
                    SystemRebootAndBootBridge.unlockAllTvBoxPermissionsOneClick(
                        context = appCtx,
                        interactiveOnTv = false,
                    )
                }
            }, "Paluzz-ZeroTouchProvision").apply { isDaemon = true }.start()
        }
    }
}
