package com.edusing.chamcongtvbox.service.remote

import android.view.KeyEvent
import kotlin.math.roundToInt

/** Nguồn chụp màn hình trực tiếp đang hoạt động trên Android TV Box. */
enum class ScreenCaptureSource(val code: String, val label: String) {
    MEDIA_PROJECTION("MEDIA_PROJECTION", "Chiếu toàn màn hình HD"),
    ACCESSIBILITY("ACCESSIBILITY", "Toàn hệ thống 24/7 (Trợ năng)"),
    APP_WINDOW("APP_WINDOW", "Trực tiếp trong App"),
    ACCESSIBILITY_WIREFRAME("ACCESSIBILITY_WIREFRAME", "Khung giao diện hệ thống"),
    PLACEHOLDER("PLACEHOLDER", "Chờ mở màn hình"),
}

/** Khung hình JPEG đã nén kèm thông số toạ độ thực của màn hình TV Box. */
data class CapturedScreenFrame(
    val jpegBytes: ByteArray,
    val source: ScreenCaptureSource,
    val screenWidth: Int,
    val screenHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val activePackage: String,
    val capturedAtMs: Long,
    val frameSeq: Long,
)

/** Phần tử giao diện có thể chạm/chọn/nhập chữ trên màn hình TV Box (toạ độ chuẩn hoá `0f..1f`). */
data class InteractiveScreenNode(
    val id: Int,
    val label: String,
    val role: String,
    val packageName: String,
    val normX: Float,
    val normY: Float,
    val normW: Float,
    val normH: Float,
    val centerX: Int,
    val centerY: Int,
    val clickable: Boolean,
    val checkable: Boolean,
    val checked: Boolean?,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val selected: Boolean,
)

/** Danh mục phím điều khiển từ xa (D-Pad, Hệ thống, Soạn thảo & Âm lượng) cho TV Box. */
enum class RemoteKeyAction(val code: String, val androidKeyCode: Int, val label: String) {
    DPAD_UP("DPAD_UP", KeyEvent.KEYCODE_DPAD_UP, "Lên"),
    DPAD_DOWN("DPAD_DOWN", KeyEvent.KEYCODE_DPAD_DOWN, "Xuống"),
    DPAD_LEFT("DPAD_LEFT", KeyEvent.KEYCODE_DPAD_LEFT, "Trái"),
    DPAD_RIGHT("DPAD_RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT, "Phải"),
    DPAD_CENTER("DPAD_CENTER", KeyEvent.KEYCODE_DPAD_CENTER, "OK / Chọn"),
    BACK("BACK", KeyEvent.KEYCODE_BACK, "Quay lại"),
    HOME("HOME", KeyEvent.KEYCODE_HOME, "Màn hình chính"),
    RECENTS("RECENTS", KeyEvent.KEYCODE_APP_SWITCH, "Đa nhiệm"),
    NOTIFICATIONS("NOTIFICATIONS", KeyEvent.KEYCODE_NOTIFICATION, "Thông báo"),
    MENU("MENU", KeyEvent.KEYCODE_MENU, "Menu"),
    ENTER("ENTER", KeyEvent.KEYCODE_ENTER, "Enter"),
    TAB("TAB", KeyEvent.KEYCODE_TAB, "Chuyển ô (Tab)"),
    DEL("DEL", KeyEvent.KEYCODE_DEL, "Xoá lùi"),
    FORWARD_DEL("FORWARD_DEL", KeyEvent.KEYCODE_FORWARD_DEL, "Xoá tiến"),
    PAGE_UP("PAGE_UP", KeyEvent.KEYCODE_PAGE_UP, "Cuộn lên"),
    PAGE_DOWN("PAGE_DOWN", KeyEvent.KEYCODE_PAGE_DOWN, "Cuộn xuống"),
    MOVE_HOME("MOVE_HOME", KeyEvent.KEYCODE_MOVE_HOME, "Đầu dòng"),
    MOVE_END("MOVE_END", KeyEvent.KEYCODE_MOVE_END, "Cuối dòng"),
    VOLUME_UP("VOLUME_UP", KeyEvent.KEYCODE_VOLUME_UP, "Tăng âm"),
    VOLUME_DOWN("VOLUME_DOWN", KeyEvent.KEYCODE_VOLUME_DOWN, "Giảm âm"),
    VOLUME_MUTE("VOLUME_MUTE", KeyEvent.KEYCODE_VOLUME_MUTE, "Tắt tiếng");

    companion object {
        fun fromCode(raw: String): RemoteKeyAction? {
            val norm = raw.trim().uppercase()
            return entries.firstOrNull { it.code == norm } ?: when (norm) {
                "UP", "ARROWUP" -> DPAD_UP
                "DOWN", "ARROWDOWN" -> DPAD_DOWN
                "LEFT", "ARROWLEFT" -> DPAD_LEFT
                "RIGHT", "ARROWRIGHT" -> DPAD_RIGHT
                "OK", "SELECT", "SPACE" -> DPAD_CENTER
                "ESC", "ESCAPE" -> BACK
                "BACKSPACE" -> DEL
                else -> null
            }
        }
    }
}

/** Hàm toán học chuẩn hoá toạ độ màn hình đảm bảo bấm chính xác trên mọi tỷ lệ khung hình TV Box. */
object ScreenCoordMath {
    fun clampNorm(value: Double): Float {
        if (value.isNaN() || value.isInfinite()) return 0.5f
        return value.toFloat().coerceIn(0f, 1f)
    }

    fun normToPixel(norm: Float, spanPx: Int): Int {
        if (spanPx <= 1) return 0
        return (norm.coerceIn(0f, 1f) * (spanPx - 1)).roundToInt().coerceIn(0, spanPx - 1)
    }

    fun computeScaledSize(srcWidth: Int, srcHeight: Int, maxWidth: Int): Pair<Int, Int> {
        val safeW = srcWidth.coerceAtLeast(16)
        val safeH = srcHeight.coerceAtLeast(16)
        val capW = maxWidth.coerceIn(320, 1920)
        val longest = maxOf(safeW, safeH)
        if (longest <= capW) return safeW to safeH
        val scale = capW.toFloat() / longest.toFloat()
        val outW = (safeW * scale).roundToInt().coerceAtLeast(16)
        val outH = (safeH * scale).roundToInt().coerceAtLeast(16)
        return outW to outH
    }
}
