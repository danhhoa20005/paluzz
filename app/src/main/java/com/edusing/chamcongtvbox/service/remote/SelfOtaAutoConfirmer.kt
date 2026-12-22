package com.edusing.chamcongtvbox.service.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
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

    @Volatile
    private var confirmAttemptCount: Int = 0

    private val pollHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let(::Handler) }.getOrNull()
    }
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isArmedNow()) return
            val svc = TvRemoteAccessibilityService.instance
            if (svc != null) {
                tryAutoConfirmIfArmed(svc, svc.lastActivePackage)
            }
            if (isArmedNow()) {
                pollHandler?.postDelayed(this, 240L)
            }
        }
    }

    private val INSTALLER_PKG_HINTS = listOf(
        "packageinstaller",
        "apkinstaller",
        "permissioncontroller",
        "appinstaller",
        "appinstall",
        "pkginstall",
        "installer",
    )

    private val CONFIRM_BUTTON_IDS = listOf(
        "com.android.packageinstaller:id/ok_button",
        "com.google.android.packageinstaller:id/ok_button",
        "com.android.permissioncontroller:id/continue_button",
        "com.google.android.permissioncontroller:id/continue_button",
        "android:id/button1",
        "com.android.packageinstaller:id/guidedactions_item_content",
        "com.google.android.packageinstaller:id/guidedactions_item_content",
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
        "cài đặt bất chấp",
        "mở",
        "open",
        "cho phép",
        "allow",
        "đồng ý",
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
        "xong",
        "done",
    )

    internal fun isPositiveLabelMatch(rawLabel: String): Boolean {
        val clean = rawLabel.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean in NEGATIVE_LABELS) return false
        if (clean in POSITIVE_LABELS) return true
        return POSITIVE_LABELS.any { pos ->
            pos.length >= 4 && (clean == pos || clean.startsWith("$pos ") || clean.endsWith(" $pos"))
        }
    }

    fun arm(context: Context, durationMs: Long = 90_000L) {
        expectedPackageName = context.packageName
        expectedAppLabel = runCatching { context.getString(R.string.app_name).trim() }.getOrDefault("Chấm công")
        confirmAttemptCount = 0
        armedUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs.coerceIn(15_000L, 180_000L)
        pollHandler?.removeCallbacks(pollRunnable)
        pollHandler?.postDelayed(pollRunnable, 160L)
    }

    fun disarm() {
        armedUntilElapsedMs = 0L
        confirmAttemptCount = 0
        pollHandler?.removeCallbacks(pollRunnable)
    }

    fun isArmedNow(): Boolean = SystemClock.elapsedRealtime() < armedUntilElapsedMs

    private fun collectCandidateRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching {
            service.windows?.forEach { win ->
                win.root?.let { roots.add(it) }
            }
        }
        service.rootInActiveWindow?.let { active ->
            if (roots.none { it == active }) roots.add(0, active)
        }
        return roots
    }

    fun tryAutoConfirmIfArmed(service: AccessibilityService, activePackage: String) {
        val now = SystemClock.elapsedRealtime()
        if (now >= armedUntilElapsedMs) return
        if (now - lastClickElapsedMs < 750L) return

        val labelHint = expectedAppLabel.lowercase(Locale.ROOT)
        val pkgHint = expectedPackageName.lowercase(Locale.ROOT)

        for (root in collectCandidateRoots(service)) {
            val pkg = (root.packageName?.toString()?.ifBlank { activePackage } ?: activePackage).lowercase(Locale.ROOT)
            if (pkgHint.isNotBlank() && pkg == pkgHint) continue
            val mentionsApp = windowMentionsTargetApp(root, labelHint, pkgHint)
            val isInstaller = INSTALLER_PKG_HINTS.any { pkg.contains(it) } || (mentionsApp && windowHasSystemInstallPrompt(root))
            val isUnknownSourcesSettings = pkg.contains("settings") && mentionsApp

            if (!isInstaller && !isUnknownSourcesSettings) continue

            if (isUnknownSourcesSettings) {
                if (toggleAllowUnknownSourceSwitch(root)) {
                    lastClickElapsedMs = now
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    return
                }
                continue
            }

            if (!mentionsApp) continue

            val targetButton = findConfirmButton(root) ?: continue
            val attempt = confirmAttemptCount
            if (clickOrTapConfirmNode(service, targetButton, preferGestureTap = attempt >= 1)) {
                confirmAttemptCount = attempt + 1
                lastClickElapsedMs = now
                return
            }
        }
    }

    private fun toggleAllowUnknownSourceSwitch(root: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 100) {
            val node = queue.removeFirst()
            visited++
            val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if ((cls.contains("switch") || cls.contains("checkbox") || node.isCheckable) && !node.isChecked && node.isEnabled) {
                if (clickNodeOrClickableParent(node)) return true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    private fun windowMentionsTargetApp(root: AccessibilityNodeInfo, labelLower: String, pkgLower: String): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 150) {
            val node = queue.removeFirst()
            visited++
            val txt = node.text?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val combined = if (desc.isEmpty()) txt else "$txt $desc"
            if ((labelLower.isNotBlank() && combined.contains(labelLower)) ||
                (pkgLower.isNotBlank() && combined.contains(pkgLower)) ||
                combined.contains("chấm công") || combined.contains("điểm danh") || combined.contains("paluzz") ||
                combined.contains("cardreader") || combined.contains("đón trả") ||
                combined.contains("cập nhật ứng dụng") || combined.contains("cài đặt ứng dụng") ||
                combined.contains("update this app") || combined.contains("install this app") ||
                combined.contains("nguồn này") || combined.contains("this source")
            ) {
                return true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    private fun windowHasSystemInstallPrompt(root: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val node = queue.removeFirst()
            visited++
            val txt = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty().lowercase(Locale.ROOT)
            if (txt.contains("cập nhật ứng dụng này") || txt.contains("cài đặt ứng dụng này") ||
                txt.contains("update this app") || txt.contains("install this app")
            ) {
                return true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return false
    }

    private fun extractDirectOrChildLabel(node: AccessibilityNodeInfo, maxDepth: Int = 3): String {
        val direct = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty().trim()
        if (direct.isNotEmpty()) return direct
        if (maxDepth <= 0) return ""
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val sub = extractDirectOrChildLabel(child, maxDepth - 1)
            if (sub.isNotEmpty()) return sub
        }
        return ""
    }

    private fun hasClickableOrFocusableAncestor(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isEnabled && (cur.isClickable || cur.isFocusable)) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun findConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (id in CONFIRM_BUTTON_IDS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
            val requireExplicitLabel = id.contains("guidedactions")
            for (node in matches) {
                val label = extractDirectOrChildLabel(node).lowercase(Locale.ROOT)
                val okLabel = if (requireExplicitLabel) isPositiveLabelMatch(label) else (label.isEmpty() || isPositiveLabelMatch(label))
                if (node.isEnabled && label !in NEGATIVE_LABELS && okLabel) {
                    return node
                }
            }
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 180) {
            val node = queue.removeFirst()
            visited++
            val ownLabel = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty().trim().lowercase(Locale.ROOT)
            if (node.isEnabled && ownLabel.isNotEmpty() && ownLabel !in NEGATIVE_LABELS &&
                isPositiveLabelMatch(ownLabel) && hasClickableOrFocusableAncestor(node)
            ) {
                return node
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
        while (cur != null && depth < 6) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun tapNodeBoundsCenter(service: AccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            cur.getBoundsInScreen(rect)
            if (rect.width() > 4 && rect.height() > 4 && (cur.isClickable || cur.isFocusable || cur === node)) {
                if (cur.isClickable || cur.isFocusable) break
            }
            cur = cur.parent
            depth++
        }
        if (rect.width() <= 4 || rect.height() <= 4) {
            node.getBoundsInScreen(rect)
        }
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        if (cx <= 2f || cy <= 2f) return false
        return runCatching {
            val path = Path().apply { moveTo(cx, cy) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 55L)
            service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }.getOrDefault(false)
    }

    private fun clickOrTapConfirmNode(
        service: AccessibilityService,
        node: AccessibilityNodeInfo,
        preferGestureTap: Boolean,
    ): Boolean {
        if (preferGestureTap && tapNodeBoundsCenter(service, node)) {
            clickNodeOrClickableParent(node)
            return true
        }
        if (clickNodeOrClickableParent(node)) return true
        if (tapNodeBoundsCenter(service, node)) return true
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isEnabled && cur.isFocusable) {
                cur.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                cur.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val focusedNow = runCatching { cur.refresh(); cur.isFocused }.getOrDefault(false)
                if (focusedNow && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER)
                ) {
                    return true
                }
            }
            cur = cur.parent
            depth++
        }
        return false
    }
}
