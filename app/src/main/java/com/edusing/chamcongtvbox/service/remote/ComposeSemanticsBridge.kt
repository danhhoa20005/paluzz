package com.edusing.chamcongtvbox.service.remote

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Cầu nối đọc trực tiếp cây ngữ nghĩa Jetpack Compose (`SemanticsOwner`) ngay trong tiến trình ứng dụng:
 * dùng `boundsInRoot` cộng độ lệch thực trên màn hình giúp khớp toạ độ 100% cả trên hộp thoại nổi,
 * hỗ trợ chọn phần tử, cuộn danh sách `ScrollBy` và gõ tiếng Việt vào đúng ô vừa chạm.
 */
internal object ComposeSemanticsBridge {

    private const val MAX_NODES = 110

    private data class Entry(val semanticsNode: SemanticsNode, val info: InteractiveScreenNode)

    suspend fun listInAppNodes(): List<InteractiveScreenNode> = withContext(Dispatchers.Main) {
        collectEntries().map { it.info }
    }

    suspend fun performInAppNodeAction(nodeId: Int, normX: Float, normY: Float, action: String): Boolean = withContext(Dispatchers.Main) {
        InAppWindowBridge.recordInteractionPoint(normX, normY)
        val entries = collectEntries()
        if (entries.isEmpty()) return@withContext false
        val target = entries.firstOrNull { nodeId > 0 && it.info.id == nodeId }
            ?: findSmallestContaining(entries, normX, normY)
            ?: return@withContext false

        val cfg = target.semanticsNode.config
        when (action.lowercase()) {
            "focus" -> cfg.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true
            "long_click" -> cfg.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke() == true
            else -> {
                cfg.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
                cfg.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
            }
        }
    }

    suspend fun scrollInAppAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float): Boolean = withContext(Dispatchers.Main) {
        val act = InAppWindowBridge.activeActivity() ?: return@withContext false
        val baseDecor = act.window?.peekDecorView()?.takeIf { it.width > 0 && it.height > 0 } ?: return@withContext false
        val scrollables = collectScrollNodes(baseDecor)
        val target = scrollables.firstOrNull { (r, _) -> normX in r.first..r.third && normY in r.second..r.fourth }
            ?: scrollables.firstOrNull() ?: return@withContext false
        target.second.invoke(deltaX, deltaY)
    }

    suspend fun injectTextIntoComposeField(text: String, replace: Boolean): Boolean = withContext(Dispatchers.Main) {
        val entries = collectEntries().filter { it.info.editable }
        if (entries.isEmpty()) return@withContext false
        val lastPt = InAppWindowBridge.lastInteractedNormPoint
        val target = entries.firstOrNull { it.info.focused }
            ?: lastPt?.let { (nx, ny) -> findSmallestContaining(entries, nx, ny) }
            ?: entries.firstOrNull()
            ?: return@withContext false
        val cfg = target.semanticsNode.config
        cfg.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
        val isPassword = cfg.contains(SemanticsProperties.Password)
        if (!replace && !isPassword) {
            val insertFn = cfg.getOrNull(SemanticsActions.InsertTextAtCursor)?.action
            if (insertFn != null && insertFn(AnnotatedString(text))) return@withContext true
        }
        val setFn = cfg.getOrNull(SemanticsActions.SetText)?.action ?: return@withContext false
        val existing = if (!replace && !isPassword) cfg.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() else ""
        setFn(AnnotatedString(existing + text))
    }

    private fun findSmallestContaining(entries: List<Entry>, nx: Float, ny: Float): Entry? =
        entries.filter { e -> nx in e.info.normX..(e.info.normX + e.info.normW) && ny in e.info.normY..(e.info.normY + e.info.normH) }
            .minByOrNull { it.info.normW * it.info.normH }

    private fun collectEntries(): List<Entry> {
        val act = InAppWindowBridge.activeActivity() ?: return emptyList()
        val baseDecor = act.window?.peekDecorView()?.takeIf { it.width > 0 && it.height > 0 } ?: return emptyList()
        val screenW = baseDecor.width.coerceAtLeast(1); val screenH = baseDecor.height.coerceAtLeast(1)
        val baseLoc = IntArray(2).also { baseDecor.getLocationOnScreen(it) }
        val windows = InAppWindowBridge.collectProcessWindows(baseDecor)
        val orderedWindows = if (windows.size > 1) listOf(windows.last()) + windows.dropLast(1) else windows
        val roots = ArrayList<Pair<RootForTest, IntArray>>(4)
        for (win in orderedWindows) findComposeRoots(win, roots)

        val out = ArrayList<Entry>(48)
        for ((composeRoot, rootLoc) in roots) {
            val rootNode = runCatching { composeRoot.semanticsOwner.rootSemanticsNode }.getOrNull() ?: continue
            val dx = (rootLoc[0] - baseLoc[0]).toFloat()
            val dy = (rootLoc[1] - baseLoc[1]).toFloat()
            traverseSemantics(rootNode, dx, dy, screenW, screenH, act.packageName, out, depth = 0)
            if (out.size >= MAX_NODES) break
        }
        return out
    }

    private data class Quad(val first: Float, val second: Float, val third: Float, val fourth: Float)

    private fun collectScrollNodes(baseDecor: View): List<Pair<Quad, (Float, Float) -> Boolean>> {
        val screenW = baseDecor.width.coerceAtLeast(1).toFloat(); val screenH = baseDecor.height.coerceAtLeast(1).toFloat()
        val baseLoc = IntArray(2).also { baseDecor.getLocationOnScreen(it) }
        val windows = InAppWindowBridge.collectProcessWindows(baseDecor)
        val ordered = if (windows.size > 1) listOf(windows.last()) + windows.dropLast(1) else windows
        val roots = ArrayList<Pair<RootForTest, IntArray>>(4)
        for (w in ordered) findComposeRoots(w, roots)
        val res = ArrayList<Pair<Quad, (Float, Float) -> Boolean>>(6)
        fun walk(n: SemanticsNode, dx: Float, dy: Float) {
            val fn = n.config.getOrNull(SemanticsActions.ScrollBy)?.action
            if (fn != null) {
                val b = n.boundsInRoot
                res += Quad((b.left + dx) / screenW, (b.top + dy) / screenH, (b.right + dx) / screenW, (b.bottom + dy) / screenH) to fn
            }
            n.children.forEach { walk(it, dx, dy) }
        }
        for ((r, loc) in roots) {
            val rn = runCatching { r.semanticsOwner.rootSemanticsNode }.getOrNull() ?: continue
            walk(rn, (loc[0] - baseLoc[0]).toFloat(), (loc[1] - baseLoc[1]).toFloat())
        }
        return res
    }

    private fun findComposeRoots(view: View, out: MutableList<Pair<RootForTest, IntArray>>) {
        if (view.visibility != View.VISIBLE) return
        if (view is RootForTest) out += view to IntArray(2).also { view.getLocationOnScreen(it) }
        if (view is ViewGroup) for (i in 0 until view.childCount) findComposeRoots(view.getChildAt(i), out)
    }

    private fun traverseSemantics(node: SemanticsNode, offsetX: Float, offsetY: Float, screenW: Int, screenH: Int, pkg: String, out: MutableList<Entry>, depth: Int) {
        if (out.size >= MAX_NODES || depth > 24) return
        val cfg = node.config
        if (!cfg.contains(SemanticsProperties.HideFromAccessibility)) {
            val b = node.boundsInRoot
            val left = (b.left + offsetX).coerceIn(0f, screenW.toFloat())
            val top = (b.top + offsetY).coerceIn(0f, screenH.toFloat())
            val right = (b.right + offsetX).coerceIn(0f, screenW.toFloat())
            val bottom = (b.bottom + offsetY).coerceIn(0f, screenH.toFloat())
            val w = right - left; val h = bottom - top
            val hasClick = cfg.contains(SemanticsActions.OnClick)
            val editable = cfg.contains(SemanticsActions.SetText) || cfg.contains(SemanticsProperties.EditableText)
            val toggle = cfg.getOrNull(SemanticsProperties.ToggleableState)
            val selected = cfg.getOrNull(SemanticsProperties.Selected)
            if (!cfg.contains(SemanticsProperties.Disabled) && w >= 12f && h >= 12f && (hasClick || editable || toggle != null || selected != null)) {
                val label = extractLabel(cfg)
                val roleObj = cfg.getOrNull(SemanticsProperties.Role)
                val checkable = toggle != null || roleObj == Role.Switch || roleObj == Role.Checkbox
                val checked = when (toggle) { ToggleableState.On -> true; ToggleableState.Off -> false; else -> selected }
                val role = when { editable -> "input"; checkable -> "switch"; roleObj == Role.Tab -> "tab"; else -> "button" }
                val id = out.size + 1
                out += Entry(
                    semanticsNode = node,
                    info = InteractiveScreenNode(
                        id = id, label = label.ifBlank { "$role #$id" }, role = role, packageName = pkg,
                        normX = left / screenW.toFloat(), normY = top / screenH.toFloat(),
                        normW = w / screenW.toFloat(), normH = h / screenH.toFloat(),
                        centerX = ((left + right) * 0.5f).roundToInt(), centerY = ((top + bottom) * 0.5f).roundToInt(),
                        clickable = hasClick || checkable, checkable = checkable, checked = checked,
                        editable = editable, scrollable = cfg.contains(SemanticsActions.ScrollBy),
                        focused = cfg.getOrNull(SemanticsProperties.Focused) == true, selected = selected == true,
                    ),
                )
            }
        }
        for (child in node.children) {
            if (out.size >= MAX_NODES) break
            traverseSemantics(child, offsetX, offsetY, screenW, screenH, pkg, out, depth + 1)
        }
    }

    private fun extractLabel(cfg: SemanticsConfiguration): String {
        val parts = ArrayList<String>(3)
        cfg.getOrNull(SemanticsProperties.EditableText)?.text?.trim()?.takeIf { it.isNotEmpty() && !cfg.contains(SemanticsProperties.Password) }?.let(parts::add)
        cfg.getOrNull(SemanticsProperties.Text)?.map { it.text.trim() }?.filter { it.isNotEmpty() }?.forEach { if (it !in parts && parts.size < 3) parts += it }
        cfg.getOrNull(SemanticsProperties.ContentDescription)?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach { if (it !in parts && parts.size < 3) parts += it }
        return parts.joinToString(" • ").take(90)
    }
}
