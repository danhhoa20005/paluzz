package com.edusing.chamcongtvbox.service.remote

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.edusing.chamcongtvbox.R
import java.util.Locale

/**
 * Bộ tự động xác nhận hộp thoại cài đặt bản cập nhật OTA chính chủ trên các dòng Android TV Box không có Root / Device Owner:
 * - **Chỉ hoạt động trong cửa sổ 90 giây** ngay sau khi chính ứng dụng đã tải & xác minh đúng SHA-256 + `packageName` của gói APK mới.
 * - Chỉ thao tác trên cửa sổ trình cài đặt gói hệ thống (`packageinstaller` / `apkinstaller`) khớp tên ứng dụng hiện tại.
 * - Tuyệt đối không đụng vào bất kỳ hộp thoại cài đặt ứng dụng lạ nào bên ngoài cửa sổ tự cập nhật.
 */
object SelfOtaAutoConfirmer {

    @Volatile
    private var armedUntilElapsedMs: Long = 0L

    @Volatile
    private var expectedAppLabel: String = ""

    @Volatile
    private var expectedPackageName: String = ""

    @Volatile
    private var lastClickElapsedMs: Long = 0L

    private val INSTALLER_PKG_HINTS = listOf(
        "packageinstaller",
        "apkinstaller",
    )

    private val CONFIRM_BUTTON_IDS = listOf(
        "com.android.packageinstaller:id/ok_button",
        "com.google.android.packageinstaller:id/ok_button",
        "android:id/button1",
        "com.miui.packageinstaller:id/install_btn",
    )

    private val POSITIVE_LABELS = setOf(
        "cài đặt",
        "cập nhật",
        "install",
        "update",
        "tiếp tục",
        "continue",
        "cài đặt ngay",
        "install anyway",
    )

    private val NEGATIVE_LABELS = setOf(
        "huỷ",
        "hủy",
        "cancel",
        "gỡ cài đặt",
        "uninstall",
        "dừng",
        "từ chối",
        "deny",
    )

    fun arm(context: Context, durationMs: Long = 90_000L) {
        expectedPackageName = context.packageName
        expectedAppLabel = runCatching { context.getString(R.string.app_name).trim() }.getOrDefault("Chấm công")
        armedUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs.coerceIn(15_000L, 180_000L)
    }

    fun disarm() {
        armedUntilElapsedMs = 0L
    }

    fun isArmedNow(): Boolean = SystemClock.elapsedRealtime() < armedUntilElapsedMs

    fun tryAutoConfirmIfArmed(service: AccessibilityService, activePackage: String) {
        val now = SystemClock.elapsedRealtime()
        if (now >= armedUntilElapsedMs) return
        if (now - lastClickElapsedMs < 1_100L) return

        val root = service.rootInActiveWindow ?: return
        val pkg = (root.packageName?.toString()?.ifBlank { activePackage } ?: activePackage).lowercase(Locale.ROOT)
        if (INSTALLER_PKG_HINTS.none { pkg.contains(it) }) return

        // Xác minh hộp thoại thực sự là bản cập nhật của chính ứng dụng này
        val labelHint = expectedAppLabel.lowercase(Locale.ROOT)
        val pkgHint = expectedPackageName.lowercase(Locale.ROOT)
        if (!windowMentionsTargetApp(root, labelHint, pkgHint)) return

        val targetButton = findConfirmButton(root) ?: return
        if (clickNodeOrClickableParent(targetButton)) {
            lastClickElapsedMs = now
        }
    }

    private fun windowMentionsTargetApp(root: AccessibilityNodeInfo, labelLower: String, pkgLower: String): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val node = queue.removeFirst()
            visited++
            val txt = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if ((labelLower.isNotBlank() && (txt.contains(labelLower) || desc.contains(labelLower))) ||
                (pkgLower.isNotBlank() && (txt.contains(pkgLower) || desc.contains(pkgLower))) ||
                txt.contains("chấm công") || txt.contains("điểm danh") || txt.contains("paluzz")
            ) {
                return true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    private fun findConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (id in CONFIRM_BUTTON_IDS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
            for (node in matches) {
                val label = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (node.isEnabled && label !in NEGATIVE_LABELS && (label.isEmpty() || POSITIVE_LABELS.any { label == it || label.startsWith(it) })) {
                    return node
                }
            }
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 140) {
            val node = queue.removeFirst()
            visited++
            val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val label = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty().trim().lowercase(Locale.ROOT)
            val looksLikeButton = cls.contains("button") || node.isClickable
            if (node.isEnabled && looksLikeButton && label.isNotEmpty() && label !in NEGATIVE_LABELS) {
                if (POSITIVE_LABELS.any { label == it }) {
                    return node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return null
    }

    private fun clickNodeOrClickableParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }
}
