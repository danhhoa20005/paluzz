package com.edusing.chamcongtvbox.service.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import java.util.Locale
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Dịch vụ Trợ năng (`AccessibilityService`) chính thức cho Android TV Box:
 * - Chụp trực tiếp toàn bộ màn hình hệ thống 24/7 trên Android 11+ (`takeScreenshot`, không cần hỏi lại sau khi mất điện).
 * - Thực thi chạm, nhấn giữ, vuốt cuộn, chọn trực tiếp phần tử, điều hướng D-Pad và gõ tiếng Việt trên toàn hệ thống (`API 24+`).
 */
class TvRemoteAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val screenshotMutex = Mutex()
    private val frameSeq = AtomicLong(0L)
    @Volatile
    private var cachedFrame: CapturedScreenFrame? = null
    @Volatile
    var lastActivePackage: String = ""
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var unlockReceiverRegistered = false
    private var lastLauncherInterceptElapsedMs = 0L
    private val postBootWaveOffsetsMs = longArrayOf(0L, 800L, 2_200L, 4_500L, 8_000L, 14_000L, 22_000L, 35_000L, 50_000L)

    private val userUnlockWaitRunnable = object : Runnable {
        override fun run() {
            runCatching {
                if (com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) {
                    unregisterUnlockReceiverSafely()
                    triggerPostUnlockBootSequence()
                } else {
                    mainHandler.postDelayed(this, 900L)
                }
            }
        }
    }

    private val accessibilityKeepAliveRunnable = object : Runnable {
        override fun run() {
            try {
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(true)
                if (com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) {
                    (application as? com.edusing.chamcongtvbox.AttendanceTvApp)?.ensureInitializedAfterUnlock()
                    com.edusing.chamcongtvbox.service.TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(applicationContext)
                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.trySilentEnableAccessibilityFast(applicationContext)
                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(applicationContext)
                    com.edusing.chamcongtvbox.service.AttendanceForegroundService.start(applicationContext, fromBoot = false)
                }
            } catch (_: Throwable) {
            } finally {
                mainHandler.postDelayed(this, 25_000L)
            }
        }
    }

    private val userUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching {
                if (com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) {
                    mainHandler.removeCallbacks(userUnlockWaitRunnable)
                    unregisterUnlockReceiverSafely()
                    triggerPostUnlockBootSequence()
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            instance = this
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(true)
            mainHandler.removeCallbacks(accessibilityKeepAliveRunnable)
            mainHandler.postDelayed(accessibilityKeepAliveRunnable, 25_000L)

            if (com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.consumePendingReturnOnAccessibilityConnected()) {
                mainHandler.postDelayed({
                    runCatching {
                        com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(this@TvRemoteAccessibilityService)
                    }
                }, 300L)
                return
            }

            val earlyBootOrPending = SystemClock.elapsedRealtime() < 240_000L ||
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext) ||
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isInPostResetGuardWindow()

            if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) {
                registerUnlockReceiverSafely()
                mainHandler.removeCallbacks(userUnlockWaitRunnable)
                mainHandler.postDelayed(userUnlockWaitRunnable, 600L)
                return
            }

            (application as? com.edusing.chamcongtvbox.AttendanceTvApp)?.ensureInitializedAfterUnlock()
            com.edusing.chamcongtvbox.service.TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(applicationContext)
            if (earlyBootOrPending) {
                triggerPostUnlockBootSequence()
            } else {
                com.edusing.chamcongtvbox.service.AttendanceForegroundService.start(applicationContext, fromBoot = false)
            }
        }
    }

    private fun registerUnlockReceiverSafely() {
        if (unlockReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(Intent.ACTION_BOOT_COMPLETED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(userUnlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(userUnlockReceiver, filter)
            }
            unlockReceiverRegistered = true
        }
    }

    private fun unregisterUnlockReceiverSafely() {
        if (!unlockReceiverRegistered) return
        unlockReceiverRegistered = false
        runCatching { unregisterReceiver(userUnlockReceiver) }
    }

    private fun triggerPostUnlockBootSequence() {
        runCatching {
            if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) return
            val app = application as? com.edusing.chamcongtvbox.AttendanceTvApp
            app?.ensureInitializedAfterUnlock()
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.armPostResetForegroundGuard(90_000L)
            com.edusing.chamcongtvbox.service.TvAutoBootHelper.ensureHomeAliasEnabledForRoleIfAllowed(applicationContext)
            val cfg = app?.containerOrNullIfUnlocked()?.configRepository?.getConfig()
            val shouldOpen = cfg?.autoStartOnBoot != false ||
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext) ||
                com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(applicationContext)
            com.edusing.chamcongtvbox.service.AttendanceForegroundService.start(applicationContext, fromBoot = shouldOpen)
            if (shouldOpen) {
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.fireBootFullScreenWakeupNotification(applicationContext)
                com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(this@TvRemoteAccessibilityService)
                scheduleForegroundLaunchWaves()
            }
        }
    }

    internal fun scheduleForegroundLaunchWaves(customOffsetsMs: LongArray = postBootWaveOffsetsMs) {
        for (offsetMs in customOffsetsMs) {
            mainHandler.postDelayed({
                runCatching {
                    if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) return@runCatching
                    if (com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isSystemFlowPaused()) return@runCatching
                    if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isAppInForeground()) {
                        com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(this@TvRemoteAccessibilityService)
                    }
                }
            }, offsetMs)
        }
    }

    /**
     * Mở Activity lên tiền cảnh từ ngữ cảnh `AccessibilityService` kèm cửa sổ trong suốt 1x1 `TYPE_ACCESSIBILITY_OVERLAY` (450ms).
     * Đảm bảo Android 10–15 (`API 29–35`) mở thẳng vào App sau khi Reset / Khởi động lại mà không bao giờ bị chặn BAL hay rơi về Home.
     */
    fun launchActivityFromAccessibility(targetIntent: Intent): Boolean {
        val safeIntent = Intent(targetIntent).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val balOpts = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.buildCreatorBalActivityOptionsBundle()
        val launchTask: () -> Boolean = {
            var wm: WindowManager? = null
            var anchorView: View? = null
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                    if (wm != null) {
                        val lp = WindowManager.LayoutParams(
                            1,
                            1,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT,
                        ).apply {
                            gravity = Gravity.TOP or Gravity.START
                        }
                        val v = View(this)
                        runCatching {
                            wm.addView(v, lp)
                            anchorView = v
                            v.post {
                                if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isAppInForeground()) {
                                    runCatching {
                                        if (balOpts != null) startActivity(safeIntent, balOpts) else startActivity(safeIntent)
                                    }
                                }
                            }
                        }
                    }
                }
                if (balOpts != null) startActivity(safeIntent, balOpts) else startActivity(safeIntent)
                true
            } catch (_: Throwable) {
                runCatching {
                    if (balOpts != null) applicationContext.startActivity(safeIntent, balOpts) else applicationContext.startActivity(safeIntent)
                    true
                }.getOrDefault(false)
            } finally {
                val added = anchorView
                val manager = wm
                if (added != null && manager != null) {
                    mainHandler.postDelayed({
                        runCatching { manager.removeViewImmediate(added) }
                    }, 450L)
                }
            }
        }

        return if (Looper.myLooper() == Looper.getMainLooper()) {
            launchTask()
        } else {
            mainHandler.post { launchTask() }
            true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            val pkg = event?.packageName?.toString().orEmpty()
            if (pkg.isNotBlank()) lastActivePackage = pkg
            SelfOtaAutoConfirmer.tryAutoConfirmIfArmed(this, pkg)
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.tryAutoClickPowerMenuRebootIfArmed(this)
            if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.isNotBlank()) {
                tryInterceptExternalHomeLauncherIfNeeded(pkg)
            }
        }
    }

    private fun tryInterceptExternalHomeLauncherIfNeeded(activePkgRaw: String) {
        val pkg = activePkgRaw.trim().lowercase(Locale.ROOT)
        if (pkg.isEmpty() || pkg == packageName.lowercase(Locale.ROOT)) return
        if (!isLikelyExternalHomeLauncherPackage(pkg)) return
        if (!com.edusing.chamcongtvbox.service.TvAutoBootHelper.isUserUnlocked(applicationContext)) return
        if (com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isSystemFlowPaused()) return

        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastLauncherInterceptElapsedMs < 900L) return

        val inBootOrResetGuard = nowElapsed < 150_000L ||
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext) ||
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isInPostResetGuardWindow()
        val app = application as? com.edusing.chamcongtvbox.AttendanceTvApp
        val cfg = app?.containerOrNullIfUnlocked()?.configRepository?.getConfig()
        val isTv = com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice(applicationContext, resources.configuration)
        val watchdogActive = isTv && cfg?.autoStartOnBoot != false &&
            (com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(applicationContext) || cfg?.isLoggedIn == true)

        if (inBootOrResetGuard || watchdogActive) {
            lastLauncherInterceptElapsedMs = nowElapsed
            mainHandler.postDelayed({
                runCatching {
                    if (!com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isSystemFlowPaused()) {
                        com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(this@TvRemoteAccessibilityService)
                    }
                }
            }, 120L)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        runCatching {
            unregisterUnlockReceiverSafely()
            mainHandler.removeCallbacksAndMessages(null)
            if (instance === this) instance = null
            // Chỉ báo tắt nếu người dùng thực sự gạt TẮT trong Settings.Secure (chống báo mất Trợ năng giả khi Android bind lại)
            val stillEnabledInOs = isEnabledInSecureSettings(applicationContext)
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(stillEnabledInOs)
            runCatching { screenshotExecutor.shutdownNow() }
        }
        super.onDestroy()
    }

    fun readDisplaySize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val b = wm.maximumWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
        }
        val dm = resources.displayMetrics
        @Suppress("DEPRECATION")
        val real = android.util.DisplayMetrics().also { wm?.defaultDisplay?.getRealMetrics(it) }
        val w = if (real.widthPixels > 0) real.widthPixels else dm.widthPixels.coerceAtLeast(1280)
        val h = if (real.heightPixels > 0) real.heightPixels else dm.heightPixels.coerceAtLeast(720)
        return w to h
    }

    suspend fun captureSystemFrame(maxWidth: Int, jpegQuality: Int): CapturedScreenFrame? {
        val (screenW, screenH) = readDisplaySize()
        val pkg = rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: lastActivePackage
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            captureApi30Screenshot(screenW, screenH, maxWidth, jpegQuality, pkg)?.let { return it }
            cachedFrame?.takeIf { System.currentTimeMillis() - it.capturedAtMs <= 2_500L }?.let { return it }
        }
        return null
    }

    fun captureWireframeFallback(maxWidth: Int, jpegQuality: Int): CapturedScreenFrame {
        val (screenW, screenH) = readDisplaySize()
        val pkg = rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: lastActivePackage
        return AccessibilityNodeTreeHelper.renderWireframeFrame(
            this, screenW, screenH, maxWidth, jpegQuality, frameSeq.incrementAndGet(), pkg,
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureApi30Screenshot(
        screenW: Int,
        screenH: Int,
        maxWidth: Int,
        jpegQuality: Int,
        activePkg: String,
    ): CapturedScreenFrame? = screenshotMutex.withLock {
        val recent = cachedFrame
        if (recent != null && System.currentTimeMillis() - recent.capturedAtMs < MIN_SCREENSHOT_INTERVAL_MS) {
            return@withLock recent
        }
        withTimeoutOrNull(1_400L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        screenshotExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                val frame = encodeHardwareScreenshot(screenshot, screenW, screenH, maxWidth, jpegQuality, activePkg)
                                if (frame != null) cachedFrame = frame
                                if (cont.isActive) cont.resume(frame)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(cachedFrame)
                            }
                        },
                    )
                }.onFailure { if (cont.isActive) cont.resume(cachedFrame) }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun encodeHardwareScreenshot(
        screenshot: ScreenshotResult,
        fallbackW: Int,
        fallbackH: Int,
        maxWidth: Int,
        jpegQuality: Int,
        activePkg: String,
    ): CapturedScreenFrame? {
        val buffer = screenshot.hardwareBuffer
        var hwBmp: Bitmap? = null
        var swBmp: Bitmap? = null
        var scaledBmp: Bitmap? = null
        return try {
            hwBmp = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace) ?: return null
            val srcW = hwBmp.width.takeIf { it > 0 } ?: fallbackW
            val srcH = hwBmp.height.takeIf { it > 0 } ?: fallbackH
            swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            val (outW, outH) = ScreenCoordMath.computeScaledSize(srcW, srcH, maxWidth)
            val target = if (outW != srcW || outH != srcH) {
                Bitmap.createScaledBitmap(swBmp, outW, outH, true).also { scaledBmp = it }
            } else swBmp
            val out = ByteArrayOutputStream(56_000)
            target.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 92), out)
            CapturedScreenFrame(
                out.toByteArray(), ScreenCaptureSource.ACCESSIBILITY, srcW, srcH, outW, outH,
                activePkg, System.currentTimeMillis(), frameSeq.incrementAndGet(),
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { scaledBmp?.recycle() }
            runCatching { swBmp?.recycle() }
            runCatching { hwBmp?.recycle() }
            runCatching { buffer.close() }
        }
    }

    fun dispatchTapPixelAsync(px: Float, py: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (w, h) = readDisplaySize()
        val safeX = px.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val safeY = py.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val path = Path().apply { moveTo(safeX, safeY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 55L))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    suspend fun dispatchTap(normX: Float, normY: Float, longPress: Boolean = false): Boolean {
        val (w, h) = readDisplaySize()
        val x = ScreenCoordMath.normToPixel(normX, w).toFloat()
        val y = ScreenCoordMath.normToPixel(normY, h).toFloat()
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, if (longPress) 650L else 48L)
        val ok = runGesture(GestureDescription.Builder().addStroke(stroke).build())
        if (ok) return true
        return AccessibilityNodeTreeHelper.performNodeAction(this, w, h, -1, normX, normY, if (longPress) "long_click" else "click")
    }

    suspend fun dispatchSwipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long): Boolean {
        val (w, h) = readDisplaySize()
        val x1 = ScreenCoordMath.normToPixel(nx1, w).toFloat()
        val y1 = ScreenCoordMath.normToPixel(ny1, h).toFloat()
        val x2 = ScreenCoordMath.normToPixel(nx2, w).toFloat()
        val y2 = ScreenCoordMath.normToPixel(ny2, h).toFloat()
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(120L, 800L))
        return runGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun performKey(action: RemoteKeyAction): Boolean {
        when (action) {
            RemoteKeyAction.BACK -> return performGlobalAction(GLOBAL_ACTION_BACK)
            RemoteKeyAction.HOME -> {
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.pauseKioskWatchdogForSystemFlow(180_000L)
                return performGlobalAction(GLOBAL_ACTION_HOME)
            }
            RemoteKeyAction.RECENTS -> return performGlobalAction(GLOBAL_ACTION_RECENTS)
            RemoteKeyAction.NOTIFICATIONS -> return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            else -> Unit
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val globalDpad = when (action) {
                RemoteKeyAction.DPAD_UP -> GLOBAL_ACTION_DPAD_UP
                RemoteKeyAction.DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
                RemoteKeyAction.DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
                RemoteKeyAction.DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
                RemoteKeyAction.DPAD_CENTER, RemoteKeyAction.ENTER -> GLOBAL_ACTION_DPAD_CENTER
                else -> -1
            }
            if (globalDpad != -1 && performGlobalAction(globalDpad)) return true
        }
        if (action in listOf(RemoteKeyAction.DPAD_UP, RemoteKeyAction.DPAD_DOWN, RemoteKeyAction.DPAD_LEFT, RemoteKeyAction.DPAD_RIGHT, RemoteKeyAction.DPAD_CENTER, RemoteKeyAction.ENTER)) {
            val (w, h) = readDisplaySize()
            val mapped = if (action == RemoteKeyAction.ENTER) RemoteKeyAction.DPAD_CENTER else action
            return AccessibilityNodeTreeHelper.navigateDirectionalFocus(this, w, h, mapped)
        }
        return false
    }

    private suspend fun runGesture(gesture: GestureDescription): Boolean = withTimeoutOrNull(1_200L) {
        suspendCancellableCoroutine { cont ->
            val accepted = runCatching {
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
            }.getOrDefault(false)
            if (!accepted && cont.isActive) cont.resume(false)
        }
    } ?: false

    companion object {
        private const val MIN_SCREENSHOT_INTERVAL_MS = 340L

        @Volatile
        var instance: TvRemoteAccessibilityService? = null
            private set

        private val SYSTEM_SAFE_NON_LAUNCHER_HINTS = listOf(
            "settings",
            "permissioncontroller",
            "packageinstaller",
            "apkinstaller",
            "appinstaller",
            "systemui",
            "inputmethod",
            "keyboard",
            "latinime",
            "gboard",
            "webview",
            "com.example.cardreader",
        )

        private val EXTERNAL_HOME_LAUNCHER_HINTS = listOf(
            "tvlauncher",
            "leanbacklauncher",
            "launcherx",
            "mboxlauncher",
            "tvdlauncher",
            "atvlauncher",
            "homelauncher",
            "launcher2",
            "launcher3",
            "trebuchet",
            "quickstep",
            "miui.home",
            "oppo.launcher",
            "coloros.launcher",
            "rockchips.mediacenter",
            "droidlogic",
            ".launcher",
            "launcher.",
        )

        internal fun isLikelyExternalHomeLauncherPackage(rawPkg: String): Boolean {
            val clean = rawPkg.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return false
            if (SYSTEM_SAFE_NON_LAUNCHER_HINTS.any { clean.contains(it) }) return false
            return EXTERNAL_HOME_LAUNCHER_HINTS.any { clean.contains(it) } || clean.endsWith("launcher")
        }

        internal fun matchesAccessibilityComponentList(
            packageName: String,
            serviceClassName: String,
            enabledServicesRaw: String,
            accessibilityEnabledInt: Int = 1,
        ): Boolean {
            if (accessibilityEnabledInt == 0) return false
            if (enabledServicesRaw.isBlank()) return false
            val full = "$packageName/$serviceClassName"
            val shortRel = if (serviceClassName.startsWith("$packageName.")) {
                "$packageName/${serviceClassName.removePrefix(packageName)}"
            } else {
                full
            }
            return enabledServicesRaw.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { token ->
                    token.equals(full, ignoreCase = true) ||
                        token.equals(shortRel, ignoreCase = true) ||
                        (token.startsWith("$packageName/", ignoreCase = true) &&
                            token.endsWith(serviceClassName.substringAfterLast('.'), ignoreCase = true))
                }
        }

        fun isEnabledInSecureSettings(context: Context): Boolean = runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val masterOn = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }.getOrDefault(1)
            matchesAccessibilityComponentList(
                packageName = context.packageName,
                serviceClassName = TvRemoteAccessibilityService::class.java.name,
                enabledServicesRaw = raw,
                accessibilityEnabledInt = masterOn,
            )
        }.getOrDefault(false)

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            return isEnabledInSecureSettings(context)
        }

        internal fun isStubSettingsActivityName(className: String?): Boolean {
            val clean = className?.trim().orEmpty()
            return clean.isEmpty() || clean.contains("Stub", ignoreCase = true)
        }

        internal fun isRealResolvableActivity(pm: android.content.pm.PackageManager, intent: Intent): Boolean = runCatching {
            val resolved = pm.resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?: pm.resolveActivity(intent, 0)
                ?: return@runCatching false
            val info = resolved.activityInfo ?: return@runCatching false
            info.enabled && !isStubSettingsActivityName(info.name)
        }.getOrDefault(false)

        internal fun unwrapHostActivity(context: Context?): android.app.Activity? {
            var cur = context
            var hops = 0
            while (cur != null && hops < 12) {
                if (cur is android.app.Activity) {
                    return cur.takeIf { !it.isFinishing && !it.isDestroyed }
                }
                cur = (cur as? android.content.ContextWrapper)?.baseContext
                hops++
            }
            return InAppWindowBridge.activeActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
        }

        internal data class SettingsTargetSpec(
            val action: String? = null,
            val targetPackage: String? = null,
            val targetClass: String? = null,
            val fragmentArgComponent: String? = null,
        )

        internal fun buildAccessibilitySettingsTargetSpecs(
            packageName: String,
            serviceClassName: String,
            isTvDevice: Boolean,
        ): List<SettingsTargetSpec> {
            val specs = ArrayList<SettingsTargetSpec>(5)
            if (!isTvDevice) {
                specs += SettingsTargetSpec(
                    action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                    fragmentArgComponent = "$packageName/$serviceClassName",
                )
            }
            // Trên TV Box (FEATURE_LEANBACK / Allwinner HL2.0 Z3 Android 15): TUYỆT ĐỐI KHÔNG đính kèm :settings:fragment_args_key
            // ở lần gọi đầu vì com.android.tv.settings tự finish() đóng ngay trong 0ms mà không ném Exception!
            specs += SettingsTargetSpec(action = Settings.ACTION_ACCESSIBILITY_SETTINGS)
            specs += SettingsTargetSpec(
                targetPackage = "com.android.tv.settings",
                targetClass = "com.android.tv.settings.accessibility.AccessibilityActivity",
            )
            specs += SettingsTargetSpec(
                action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                targetPackage = "com.android.tv.settings",
            )
            specs += SettingsTargetSpec(
                targetPackage = "com.android.tv.settings",
                targetClass = "com.android.tv.settings.MainSettings",
            )
            return specs
        }

        internal fun buildAccessibilitySettingsFallbackIntents(
            packageName: String,
            serviceClassName: String,
            isTvDevice: Boolean,
        ): List<Intent> = buildAccessibilitySettingsTargetSpecs(packageName, serviceClassName, isTvDevice).map { spec ->
            val intent = if (spec.action != null) Intent(spec.action) else Intent()
            if (spec.targetPackage != null && spec.targetClass != null) {
                intent.component = ComponentName(spec.targetPackage, spec.targetClass)
            } else if (spec.targetPackage != null) {
                intent.setPackage(spec.targetPackage)
            }
            if (spec.fragmentArgComponent != null) {
                intent.putExtra(":settings:fragment_args_key", spec.fragmentArgComponent)
                val b = android.os.Bundle().apply { putString(":settings:fragment_args_key", spec.fragmentArgComponent) }
                intent.putExtra(":settings:show_fragment_args", b)
            }
            intent
        }

        fun canResolveAccessibilityOrTvSettings(context: Context): Boolean {
            val pm = context.packageManager
            val isTv = com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice(context, context.resources.configuration)
            val candidates = buildAccessibilitySettingsFallbackIntents(
                packageName = context.packageName,
                serviceClassName = TvRemoteAccessibilityService::class.java.name,
                isTvDevice = isTv,
            )
            if (candidates.any { isRealResolvableActivity(pm, it) }) return true
            val tvLaunch = runCatching { pm.getLaunchIntentForPackage("com.android.tv.settings") }.getOrNull()
            if (tvLaunch != null && isRealResolvableActivity(pm, tvLaunch)) return true
            val aospLaunch = runCatching { pm.getLaunchIntentForPackage("com.android.settings") }.getOrNull()
            return aospLaunch != null && isRealResolvableActivity(pm, aospLaunch)
        }

        fun openSettings(context: Context): Boolean {
            val pm = context.packageManager
            val hostAct = unwrapHostActivity(context)
            val launchCtx: Context = hostAct ?: context
            val isTv = com.edusing.chamcongtvbox.presentation.theme.detectIsTvDevice(launchCtx, launchCtx.resources.configuration)
            val candidates = ArrayList<Intent>(8).apply {
                addAll(
                    buildAccessibilitySettingsFallbackIntents(
                        packageName = launchCtx.packageName,
                        serviceClassName = TvRemoteAccessibilityService::class.java.name,
                        isTvDevice = isTv,
                    )
                )
                runCatching { pm.getLaunchIntentForPackage("com.android.tv.settings") }.getOrNull()?.let(::add)
                runCatching { pm.getLaunchIntentForPackage("com.android.settings") }.getOrNull()?.let(::add)
                add(Intent(Settings.ACTION_SETTINGS))
            }
            for (candidate in candidates) {
                if (!isRealResolvableActivity(pm, candidate)) continue
                val toStart = Intent(candidate).apply {
                    if (launchCtx !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                if (runCatching { launchCtx.startActivity(toStart); true }.getOrDefault(false)) {
                    return true
                }
            }
            return false
        }
    }
}
