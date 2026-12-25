package com.edusing.chamcongtvbox.service.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(true)
        if (com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.consumePendingReturnOnAccessibilityConnected()) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching {
                    com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(applicationContext)
                }
            }, 350L)
            return
        }
        // Kích hoạt sớm ngay khi SystemUI vừa khởi chạy sau khi bật nguồn TV Box (nhanh hơn BOOT_COMPLETED 15–25s)
        if (android.os.SystemClock.elapsedRealtime() < 180_000L ||
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext)
        ) {
            runCatching {
                val cfg = (application as? com.edusing.chamcongtvbox.AttendanceTvApp)?.container?.configRepository?.getConfig()
                val shouldOpen = cfg?.autoStartOnBoot != false ||
                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.hasPendingBootStraightIntoApp(applicationContext)
                com.edusing.chamcongtvbox.service.AttendanceForegroundService.start(applicationContext, fromBoot = shouldOpen)
                if (shouldOpen) {
                    com.edusing.chamcongtvbox.service.TvAutoBootHelper.launchMainActivitySafe(applicationContext)
                }
            }
        }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) lastActivePackage = pkg
        SelfOtaAutoConfirmer.tryAutoConfirmIfArmed(this, pkg)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.tryAutoClickPowerMenuRebootIfArmed(this)
    }
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        if (instance === this) instance = null
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(false)
        runCatching { screenshotExecutor.shutdownNow() }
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
            RemoteKeyAction.HOME -> return performGlobalAction(GLOBAL_ACTION_HOME)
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

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            return runCatching {
                val expected = ComponentName(context.packageName, TvRemoteAccessibilityService::class.java.name).flattenToString()
                val shortExpected = "${context.packageName}/${TvRemoteAccessibilityService::class.java.name}"
                val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                raw.split(':').any { it.equals(expected, true) || it.equals(shortExpected, true) }
            }.getOrDefault(false)
        }

        fun openSettings(context: Context): Boolean = runCatching {
            val comp = ComponentName(context.packageName, TvRemoteAccessibilityService::class.java.name).flattenToString()
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(":settings:fragment_args_key", comp)
                val b = android.os.Bundle().apply { putString(":settings:fragment_args_key", comp) }
                putExtra(":settings:show_fragment_args", b)
            }
            context.startActivity(intent)
            true
        }.recoverCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }
}
