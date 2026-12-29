package com.edusing.chamcongtvbox.service.remote

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import com.edusing.chamcongtvbox.service.TvAutoBootHelper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Bộ điều phối thống nhất cho tính năng **Xem màn hình trực tiếp & Điều khiển chọn hoàn chỉnh TV Box** trên Web LAN:
 * tự động chọn nguồn chụp tối ưu (`MediaProjection HD` -> `Accessibility 24/7` -> `In-App Zero-Permission` -> `Wireframe`)
 * và định tuyến thao tác chạm, nhấn giữ, vuốt cuộn, chọn phần tử, D-Pad và gõ chữ tiếng Việt.
 */
class TvScreenController(private val appContext: Context) {

    private val placeholderSeq = AtomicLong(0L)

    suspend fun captureLiveFrame(maxWidth: Int = 960, jpegQuality: Int = 74): CapturedScreenFrame {
        val clampedW = maxWidth.coerceIn(480, 1440)
        val clampedQ = jpegQuality.coerceIn(45, 90)
        val a11y = TvRemoteAccessibilityService.instance
        val inAppForeground = TvAutoBootHelper.isAppInForeground() && InAppWindowBridge.activeActivity() != null
        val activePkg = when {
            a11y?.lastActivePackage?.isNotBlank() == true -> a11y.lastActivePackage
            inAppForeground -> appContext.packageName
            else -> ""
        }

        TvScreenMirrorService.instance?.captureFrame(clampedW, clampedQ, activePkg)?.let { return it }
        a11y?.captureSystemFrame(clampedW, clampedQ)?.let { return it }
        if (inAppForeground) {
            InAppWindowBridge.captureFrame(clampedW, clampedQ)?.let { return it }
        }
        if (a11y != null) {
            return a11y.captureWireframeFallback(clampedW, clampedQ)
        }
        InAppWindowBridge.captureFrame(clampedW, clampedQ)?.let { return it }
        return renderStandbyGuideFrame(clampedW, clampedQ)
    }

    private fun canUseInAppBridge(): Boolean =
        InAppWindowBridge.activeActivity() != null && (TvAutoBootHelper.isAppInForeground() || TvRemoteAccessibilityService.instance == null)

    suspend fun listInteractiveNodes(): List<InteractiveScreenNode> {
        val a11y = TvRemoteAccessibilityService.instance
        if (a11y != null) {
            val (w, h) = a11y.readDisplaySize()
            val sysNodes = AccessibilityNodeTreeHelper.listInteractiveNodes(a11y, w, h)
            if (sysNodes.isNotEmpty()) return sysNodes
        }
        if (canUseInAppBridge()) return ComposeSemanticsBridge.listInAppNodes()
        return emptyList()
    }

    suspend fun tap(normX: Float, normY: Float, longPress: Boolean = false): Pair<Boolean, String> {
        val a11y = TvRemoteAccessibilityService.instance
        if (a11y != null && a11y.dispatchTap(normX, normY, longPress)) {
            InAppWindowBridge.recordInteractionPoint(normX, normY)
            return true to (if (longPress) "Đã nhấn giữ trên màn hình TV Box" else "Đã chạm trên màn hình TV Box")
        }
        if (InAppWindowBridge.dispatchTap(normX, normY, longPress) ||
            ComposeSemanticsBridge.performInAppNodeAction(-1, normX, normY, if (longPress) "long_click" else "click")
        ) {
            return true to (if (longPress) "Đã nhấn giữ trong ứng dụng" else "Đã chọn trên màn hình ứng dụng")
        }
        return false to "Màn hình đang ở ngoài ứng dụng — hãy bật 'Trợ năng toàn hệ thống' hoặc bấm 'Về App'"
    }

    suspend fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long = 240L): Pair<Boolean, String> {
        val a11y = TvRemoteAccessibilityService.instance
        if (a11y != null && a11y.dispatchSwipe(nx1, ny1, nx2, ny2, durationMs)) {
            return true to "Đã vuốt màn hình TV Box"
        }
        if (InAppWindowBridge.dispatchSwipe(nx1, ny1, nx2, ny2, durationMs)) {
            return true to "Đã cuộn màn hình ứng dụng"
        }
        return false to "Chưa vuốt được ngoài ứng dụng — hãy bật Trợ năng toàn hệ thống"
    }

    suspend fun scrollAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float): Pair<Boolean, String> {
        if (TvRemoteAccessibilityService.instance == null && canUseInAppBridge() &&
            ComposeSemanticsBridge.scrollInAppAt(normX, normY, deltaX, deltaY)
        ) {
            return true to "Đã cuộn danh sách ứng dụng"
        }
        val endX = (normX - (deltaX / 900f).coerceIn(-0.42f, 0.42f)).coerceIn(0.05f, 0.95f)
        val endY = (normY - (deltaY / 700f).coerceIn(-0.48f, 0.48f)).coerceIn(0.06f, 0.94f)
        if (kotlin.math.abs(endX - normX) < 0.02f && kotlin.math.abs(endY - normY) < 0.02f) return true to "Đã cuộn nhẹ"
        return swipe(normX, normY, endX, endY, durationMs = 200L)
    }

    suspend fun selectNode(nodeId: Int, normX: Float, normY: Float, action: String): Pair<Boolean, String> {
        val a11y = TvRemoteAccessibilityService.instance
        if (a11y != null) {
            val (w, h) = a11y.readDisplaySize()
            if (AccessibilityNodeTreeHelper.performNodeAction(a11y, w, h, nodeId, normX, normY, action)) {
                InAppWindowBridge.recordInteractionPoint(normX, normY)
                return true to "Đã chọn phần tử trên màn hình TV Box"
            }
        }
        if (canUseInAppBridge() && ComposeSemanticsBridge.performInAppNodeAction(nodeId, normX, normY, action)) {
            return true to "Đã chọn trực tiếp mục trên màn hình ứng dụng"
        }
        return tap(normX, normY, longPress = action == "long_click")
    }

    suspend fun sendKey(action: RemoteKeyAction): Pair<Boolean, String> {
        if (action in listOf(RemoteKeyAction.VOLUME_UP, RemoteKeyAction.VOLUME_DOWN, RemoteKeyAction.VOLUME_MUTE)) {
            return adjustVolume(action) to "Đã điều chỉnh âm lượng: ${action.label}"
        }
        val a11y = TvRemoteAccessibilityService.instance
        val inApp = TvAutoBootHelper.isAppInForeground() && InAppWindowBridge.activeActivity() != null
        if (action in listOf(RemoteKeyAction.HOME, RemoteKeyAction.RECENTS, RemoteKeyAction.NOTIFICATIONS)) {
            if (a11y?.performKey(action) == true) return true to "Đã gửi phím ${action.label}"
            if (action == RemoteKeyAction.HOME) {
                val ok = runCatching {
                    appContext.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
                if (ok) return true to "Đã mở Màn hình chính"
            }
            return false to "Cần bật Trợ năng toàn hệ thống để dùng phím ${action.label}"
        }
        if (canUseInAppBridge() && InAppWindowBridge.dispatchKey(action)) {
            return true to "Đã nhấn phím ${action.label}"
        }
        if (a11y?.performKey(action) == true) {
            return true to "Đã nhấn phím ${action.label}"
        }
        return false to "Không gửi được phím ${action.label} — hãy bật Trợ năng hoặc đưa App lên màn hình"
    }

    suspend fun sendText(text: String, replace: Boolean, submitEnter: Boolean): Pair<Boolean, String> {
        if (text.isEmpty() && !replace) return false to "Chưa có nội dung chữ để gửi"
        val a11y = TvRemoteAccessibilityService.instance
        val ok = (a11y != null && AccessibilityNodeTreeHelper.injectText(a11y, text, replace)) ||
            (canUseInAppBridge() && ComposeSemanticsBridge.injectTextIntoComposeField(text, replace)) ||
            InAppWindowBridge.dispatchText(text, replace)
        if (!ok) return false to "Hãy chạm chọn vào ô nhập chữ trên màn hình TV Box trước khi gửi"
        if (submitEnter) sendKey(RemoteKeyAction.ENTER)
        return true to "Đã nhập nội dung vào ô đang chọn"
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(): Boolean = runCatching {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        val wl = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "AppTVBox::RemoteScreenWake",
        )
        wl.acquire(5_000L)
        true
    }.getOrDefault(false)

    fun buildCapabilitiesJson(): JSONObject {
        val a11yActive = TvRemoteAccessibilityService.instance != null
        val a11ySettingOn = TvRemoteAccessibilityService.isEnabled(appContext)
        val mirrorActive = TvScreenMirrorService.isActive
        val inApp = TvAutoBootHelper.isAppInForeground() && InAppWindowBridge.activeActivity() != null
        val (w, h) = TvRemoteAccessibilityService.instance?.readDisplaySize()
            ?: InAppWindowBridge.currentWindowSize()
            ?: (1280 to 720)
        val activeSource = when {
            mirrorActive -> ScreenCaptureSource.MEDIA_PROJECTION
            a11yActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> ScreenCaptureSource.ACCESSIBILITY
            inApp -> ScreenCaptureSource.APP_WINDOW
            a11yActive -> ScreenCaptureSource.ACCESSIBILITY_WIREFRAME
            else -> ScreenCaptureSource.PLACEHOLDER
        }
        return JSONObject()
            .put("ok", true)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("screenWidth", w)
            .put("screenHeight", h)
            .put("source", activeSource.code)
            .put("sourceLabel", activeSource.label)
            .put("accessibilityConnected", a11yActive)
            .put("accessibilitySettingEnabled", a11ySettingOn)
            .put("canTakeA11yScreenshot", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            .put("mediaProjectionActive", mirrorActive)
            .put("appInForeground", inApp)
            .put("activePackage", TvRemoteAccessibilityService.instance?.lastActivePackage?.ifBlank { if (inApp) appContext.packageName else "" }.orEmpty())
    }

    private fun adjustVolume(action: RemoteKeyAction): Boolean = runCatching {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val dir = when (action) {
            RemoteKeyAction.VOLUME_UP -> AudioManager.ADJUST_RAISE
            RemoteKeyAction.VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            else -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        am.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
        true
    }.getOrDefault(false)

    private fun renderStandbyGuideFrame(maxWidth: Int, quality: Int): CapturedScreenFrame {
        val w = maxWidth.coerceIn(640, 1280)
        val h = (w * 9) / 16
        var bmp: Bitmap? = null
        return try {
            val allocated = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp = allocated
            val c = Canvas(allocated)
            c.drawColor(Color.rgb(11, 21, 38))
            val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = h * 0.052f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }
            val subP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(186, 206, 235); textSize = h * 0.034f; textAlign = Paint.Align.CENTER }
            c.drawText("Ứng dụng Chấm công đang chạy ngầm 24/7", w / 2f, h * 0.42f, titleP)
            c.drawText("Bấm \"Về App Chấm Công\" để hiển thị & điều khiển ngay (không cần thêm quyền)", w / 2f, h * 0.52f, subP)
            c.drawText("Hoặc bật \"Trợ năng toàn hệ thống\" để xem & chọn cả Cài đặt Android TV Box", w / 2f, h * 0.60f, subP)
            val out = ByteArrayOutputStream(24_000)
            allocated.compress(Bitmap.CompressFormat.JPEG, quality, out)
            CapturedScreenFrame(out.toByteArray(), ScreenCaptureSource.PLACEHOLDER, w, h, w, h, "", System.currentTimeMillis(), placeholderSeq.incrementAndGet())
        } catch (_: Throwable) {
            CapturedScreenFrame(ByteArray(0), ScreenCaptureSource.PLACEHOLDER, w, h, w, h, "", System.currentTimeMillis(), placeholderSeq.incrementAndGet())
        } finally {
            runCatching { bmp?.recycle() }
        }
    }
}
