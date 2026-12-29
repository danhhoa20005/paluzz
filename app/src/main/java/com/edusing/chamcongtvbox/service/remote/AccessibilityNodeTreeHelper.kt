package com.edusing.chamcongtvbox.service.remote

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream

/**
 * Bộ trích xuất cây giao diện tương tác, chọn trực tiếp phần tử, điều hướng D-Pad thông minh
 * và dựng khung màn hình dự phòng cho các dòng Android TV Box 7.0–15 (`API 24+`).
 */
internal object AccessibilityNodeTreeHelper {

    private const val MAX_NODES = 110

    private data class RawEntry(val node: AccessibilityNodeInfo, val rect: Rect, val info: InteractiveScreenNode)

    fun listInteractiveNodes(service: AccessibilityService, screenW: Int, screenH: Int): List<InteractiveScreenNode> =
        collectEntries(service, screenW, screenH).map { it.info }

    fun performNodeAction(service: AccessibilityService, screenW: Int, screenH: Int, nodeId: Int, normX: Float, normY: Float, action: String): Boolean {
        val entries = collectEntries(service, screenW, screenH)
        if (entries.isEmpty()) return false
        val px = ScreenCoordMath.normToPixel(normX, screenW)
        val py = ScreenCoordMath.normToPixel(normY, screenH)
        val target = entries.firstOrNull { it.info.id == nodeId }
            ?: entries.filter { it.rect.contains(px, py) }
                .minByOrNull { it.rect.width().toLong() * it.rect.height().toLong() }
            ?: return false

        return when (action.lowercase()) {
            "focus" -> target.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                target.node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            "long_click" -> performOnSelfOrAncestor(target.node, AccessibilityNodeInfo.ACTION_LONG_CLICK) { it.isLongClickable }
            "scroll_next" -> performOnSelfOrAncestor(target.node, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) { it.isScrollable }
            "scroll_prev" -> performOnSelfOrAncestor(target.node, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) { it.isScrollable }
            else -> {
                target.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                performOnSelfOrAncestor(target.node, AccessibilityNodeInfo.ACTION_CLICK) { it.isClickable || it.isCheckable }
            }
        }
    }

    fun navigateDirectionalFocus(service: AccessibilityService, screenW: Int, screenH: Int, key: RemoteKeyAction): Boolean {
        val entries = collectEntries(service, screenW, screenH).filter { it.info.clickable || it.info.editable || it.info.checkable }
        if (entries.isEmpty()) return scrollFirstContainer(service, forward = key == RemoteKeyAction.DPAD_DOWN || key == RemoteKeyAction.DPAD_RIGHT)
        val cur = entries.firstOrNull { it.info.focused } ?: entries.first()
        if (key == RemoteKeyAction.DPAD_CENTER) {
            return performOnSelfOrAncestor(cur.node, AccessibilityNodeInfo.ACTION_CLICK) { it.isClickable || it.isCheckable }
        }
        val cx = cur.info.centerX; val cy = cur.info.centerY
        val next = entries.filter { it !== cur && isInDirection(cx, cy, it.info.centerX, it.info.centerY, key) }
            .minByOrNull { directionalScore(cx, cy, it.info.centerX, it.info.centerY, key) }
        if (next != null) {
            next.node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            return next.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) || true
        }
        return scrollFirstContainer(service, forward = key == RemoteKeyAction.DPAD_DOWN || key == RemoteKeyAction.DPAD_RIGHT)
    }

    fun injectText(service: AccessibilityService, text: String, replace: Boolean): Boolean {
        val roots = activeRootNodes(service)
        val editable = roots.firstNotNullOfOrNull { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf(AccessibilityNodeInfo::isEditable) }
            ?: roots.firstNotNullOfOrNull { findFirstEditable(it) }
            ?: return false
        val current = if (!replace && !editable.isPassword) editable.text?.toString().orEmpty() else ""
        val nextText = if (replace) text else current + text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
        }
        editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun renderWireframeFrame(service: AccessibilityService, screenW: Int, screenH: Int, maxWidth: Int, jpegQuality: Int, seq: Long, activePkg: String): CapturedScreenFrame {
        val (outW, outH) = ScreenCoordMath.computeScaledSize(screenW, screenH, maxWidth)
        var bmp: Bitmap? = null
        return try {
            val allocated = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            bmp = allocated
            val canvas = Canvas(allocated)
            canvas.drawColor(Color.rgb(15, 23, 42))
            val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (outH * 0.026f).coerceIn(13f, 22f) }
            val entries = collectEntries(service, screenW, screenH)
            for (e in entries) {
                val r = RectF(e.info.normX * outW, e.info.normY * outH, (e.info.normX + e.info.normW) * outW, (e.info.normY + e.info.normH) * outH)
                fill.color = if (e.info.focused) Color.argb(85, 14, 116, 244) else Color.argb(48, 255, 255, 255)
                stroke.color = when {
                    e.info.focused -> Color.rgb(250, 204, 21)
                    e.info.checked == true -> Color.rgb(34, 197, 94)
                    e.info.editable -> Color.rgb(96, 165, 250)
                    else -> Color.argb(145, 148, 163, 184)
                }
                canvas.drawRoundRect(r, 10f, 10f, fill)
                canvas.drawRoundRect(r, 10f, 10f, stroke)
                if (e.info.label.isNotBlank() && r.height() >= 16f) {
                    val tag = when (e.info.checked) { true -> " [BẬT]"; false -> " [TẮT]"; null -> "" }
                    val clipped = (e.info.label + tag).take(42)
                    canvas.save(); canvas.clipRect(r)
                    canvas.drawText(clipped, r.left + 8f, (r.centerY() + textPaint.textSize * 0.35f), textPaint)
                    canvas.restore()
                }
            }
            val out = ByteArrayOutputStream(32_000)
            allocated.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(50, 90), out)
            CapturedScreenFrame(
                out.toByteArray(), ScreenCaptureSource.ACCESSIBILITY_WIREFRAME,
                screenW, screenH, outW, outH, activePkg, System.currentTimeMillis(), seq,
            )
        } catch (_: Throwable) {
            CapturedScreenFrame(
                ByteArray(0), ScreenCaptureSource.ACCESSIBILITY_WIREFRAME,
                screenW, screenH, outW, outH, activePkg, System.currentTimeMillis(), seq,
            )
        } finally {
            runCatching { bmp?.recycle() }
        }
    }

    private fun collectEntries(service: AccessibilityService, screenW: Int, screenH: Int): List<RawEntry> {
        val safeW = screenW.coerceAtLeast(1); val safeH = screenH.coerceAtLeast(1)
        val out = ArrayList<RawEntry>(48)
        for (root in activeRootNodes(service)) {
            traverse(root, safeW, safeH, out, depth = 0)
            if (out.size >= MAX_NODES) break
        }
        return out
    }

    private fun activeRootNodes(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val fromWindows = runCatching { service.windows?.mapNotNull { it.root } }.getOrNull().orEmpty()
        if (fromWindows.isNotEmpty()) return fromWindows
        return listOfNotNull(service.rootInActiveWindow)
    }

    private fun traverse(node: AccessibilityNodeInfo?, screenW: Int, screenH: Int, out: MutableList<RawEntry>, depth: Int) {
        if (node == null || out.size >= MAX_NODES || depth > 22 || !node.isVisibleToUser) return
        val rect = Rect().also { node.getBoundsInScreen(it) }
        val validBounds = rect.width() >= 12 && rect.height() >= 12 && rect.right > 0 && rect.bottom > 0 && rect.left < screenW && rect.top < screenH
        val isInteractive = node.isClickable || node.isCheckable || node.isEditable || node.isFocusable
        if (validBounds && isInteractive) {
            val clamped = Rect(rect.left.coerceIn(0, screenW), rect.top.coerceIn(0, screenH), rect.right.coerceIn(0, screenW), rect.bottom.coerceIn(0, screenH))
            if (clamped.width() >= 10 && clamped.height() >= 10) {
                val (label, childChecked) = summarizeNodeLabelAndCheck(node)
                val checkable = node.isCheckable || childChecked != null
                val checkedVal = if (node.isCheckable) node.isChecked else childChecked
                val role = when {
                    node.isEditable -> "input"
                    checkable -> "switch"
                    node.isClickable -> "button"
                    node.isScrollable -> "scroll"
                    else -> "item"
                }
                val id = out.size + 1
                out += RawEntry(
                    node = node,
                    rect = clamped,
                    info = InteractiveScreenNode(
                        id = id, label = label.ifBlank { "$role #$id" }, role = role,
                        packageName = node.packageName?.toString().orEmpty(),
                        normX = clamped.left.toFloat() / screenW.toFloat(), normY = clamped.top.toFloat() / screenH.toFloat(),
                        normW = clamped.width().toFloat() / screenW.toFloat(), normH = clamped.height().toFloat() / screenH.toFloat(),
                        centerX = clamped.centerX(), centerY = clamped.centerY(),
                        clickable = node.isClickable || checkable, checkable = checkable, checked = checkedVal,
                        editable = node.isEditable, scrollable = node.isScrollable,
                        focused = node.isFocused || node.isAccessibilityFocused, selected = node.isSelected,
                    ),
                )
            }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_NODES) break
            traverse(node.getChild(i), screenW, screenH, out, depth + 1)
        }
    }

    private fun summarizeNodeLabelAndCheck(node: AccessibilityNodeInfo): Pair<String, Boolean?> {
        val parts = ArrayList<String>(3)
        var foundCheck: Boolean? = null
        fun collect(cur: AccessibilityNodeInfo?, d: Int) {
            if (cur == null || d > 3) return
            if (d > 0 && cur.isCheckable && foundCheck == null) foundCheck = cur.isChecked
            val t = (cur.text?.toString()?.trim().takeUnless { it.isNullOrBlank() }
                ?: cur.contentDescription?.toString()?.trim().takeUnless { it.isNullOrBlank() })
            if (!t.isNullOrBlank() && parts.size < 3 && t !in parts) parts += t
            for (i in 0 until cur.childCount) collect(cur.getChild(i), d + 1)
        }
        collect(node, 0)
        return parts.joinToString(" • ").take(90) to foundCheck
    }

    private fun performOnSelfOrAncestor(start: AccessibilityNodeInfo?, action: Int, predicate: (AccessibilityNodeInfo) -> Boolean): Boolean {
        var cur = start; var hops = 0
        while (cur != null && hops < 6) {
            if (predicate(cur) && cur.performAction(action)) return true
            cur = cur.parent; hops++
        }
        return start?.performAction(action) == true
    }

    private fun findFirstEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null || !root.isVisibleToUser) return null
        if (root.isEditable) return root
        for (i in 0 until root.childCount) findFirstEditable(root.getChild(i))?.let { return it }
        return null
    }

    private fun scrollFirstContainer(service: AccessibilityService, forward: Boolean): Boolean {
        fun findScrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null || !n.isVisibleToUser) return null
            if (n.isScrollable) return n
            for (i in 0 until n.childCount) findScrollable(n.getChild(i))?.let { return it }
            return null
        }
        val target = activeRootNodes(service).firstNotNullOfOrNull(::findScrollable) ?: return false
        return target.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    private fun isInDirection(x1: Int, y1: Int, x2: Int, y2: Int, key: RemoteKeyAction): Boolean = when (key) {
        RemoteKeyAction.DPAD_UP -> y2 < y1 - 6
        RemoteKeyAction.DPAD_DOWN -> y2 > y1 + 6
        RemoteKeyAction.DPAD_LEFT -> x2 < x1 - 6
        RemoteKeyAction.DPAD_RIGHT -> x2 > x1 + 6
        else -> false
    }

    private fun directionalScore(x1: Int, y1: Int, x2: Int, y2: Int, key: RemoteKeyAction): Long {
        val dx = (x2 - x1).toLong(); val dy = (y2 - y1).toLong()
        return when (key) {
            RemoteKeyAction.DPAD_UP, RemoteKeyAction.DPAD_DOWN -> kotlin.math.abs(dy) * 10L + kotlin.math.abs(dx) * 28L
            else -> kotlin.math.abs(dx) * 10L + kotlin.math.abs(dy) * 28L
        }
    }
}
