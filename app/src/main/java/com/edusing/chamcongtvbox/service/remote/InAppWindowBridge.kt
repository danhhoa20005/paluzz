package com.edusing.chamcongtvbox.service.remote

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import android.widget.EditText
import androidx.activity.ComponentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Cầu nối chụp màn hình GPU & điều khiển trực tiếp cửa sổ ứng dụng (bao gồm mọi hộp thoại Compose `Dialog`/`Popup`
 * và cả chế độ TV Box không cắm dây HDMI) mà **không cần quyền hệ thống phụ**.
 */
object InAppWindowBridge {

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var activityRef: WeakReference<ComponentActivity>? = null
    private val seqCounter = AtomicLong(0L)
    private val pendingProjectionPrompt = AtomicBoolean(false)
    private val _projectionPromptTick = MutableStateFlow(0L)
    val projectionPromptTick: StateFlow<Long> = _projectionPromptTick
    private val pendingHomeRolePrompt = AtomicBoolean(false)
    private val _homeRolePromptTick = MutableStateFlow(0L)
    val homeRolePromptTick: StateFlow<Long> = _homeRolePromptTick
    private val pendingNextPermPrompt = AtomicBoolean(false)
    private val _nextPermPromptTick = MutableStateFlow(0L)
    val nextPermPromptTick: StateFlow<Long> = _nextPermPromptTick
    private val _kioskModeRequestFlow = MutableStateFlow<Boolean?>(null)
    val kioskModeRequestFlow: StateFlow<Boolean?> = _kioskModeRequestFlow
    @Volatile
    var lastInteractedNormPoint: Pair<Float, Float>? = null
        private set

    fun attachActivity(activity: ComponentActivity) { activityRef = WeakReference(activity) }
    fun detachActivity(activity: ComponentActivity) { if (activityRef?.get() === activity) activityRef = null }
    fun requestMediaProjectionPrompt() { pendingProjectionPrompt.set(true); _projectionPromptTick.value = SystemClock.uptimeMillis() }
    fun consumePendingProjectionPrompt(): Boolean = pendingProjectionPrompt.getAndSet(false)
    fun requestHomeRolePrompt() { pendingHomeRolePrompt.set(true); _homeRolePromptTick.value = SystemClock.uptimeMillis() }
    fun consumePendingHomeRolePrompt(): Boolean = pendingHomeRolePrompt.getAndSet(false)
    fun requestNextPermissionPrompt() { pendingNextPermPrompt.set(true); _nextPermPromptTick.value = SystemClock.uptimeMillis() }
    fun consumePendingNextPermissionPrompt(): Boolean = pendingNextPermPrompt.getAndSet(false)
    fun requestKioskOverlayMode(enabled: Boolean) { _kioskModeRequestFlow.value = enabled }
    fun consumeKioskOverlayModeRequest(): Boolean? = _kioskModeRequestFlow.value.also { _kioskModeRequestFlow.value = null }
    fun activeActivity(): ComponentActivity? = activityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    fun recordInteractionPoint(nx: Float, ny: Float) { lastInteractedNormPoint = nx to ny }

    fun currentWindowSize(): Pair<Int, Int>? {
        val decor = activeActivity()?.window?.peekDecorView() ?: return null
        return if (decor.width > 0 && decor.height > 0) decor.width to decor.height else null
    }

    suspend fun captureFrame(maxWidth: Int, jpegQuality: Int): CapturedScreenFrame? = withContext(Dispatchers.Main) {
        val act = activeActivity() ?: return@withContext null
        val baseDecor = act.window?.peekDecorView()?.takeIf { it.width > 0 && it.height > 0 } ?: return@withContext null
        val srcW = baseDecor.width; val srcH = baseDecor.height
        val baseLoc = IntArray(2).also { baseDecor.getLocationOnScreen(it) }
        val windows = collectProcessWindows(baseDecor)
        val (outW, outH) = ScreenCoordMath.computeScaledSize(srcW, srcH, maxWidth)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (windows.size > 1 || !baseDecor.isShown)) {
            HardwareOffscreenRenderer.renderWindows(windows, baseLoc, srcW, srcH, outW, outH)?.let { bmp ->
                return@withContext compressAndWrap(bmp, srcW, srcH, act.packageName, jpegQuality)
            }
        }

        var rawBitmap: Bitmap? = null
        try {
            val bmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
            rawBitmap = bmp
            var ok = if (baseDecor.isShown) copyBaseWindowPixels(act, bmp) && !isBlankBuffer(bmp) else false
            if (!ok && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                HardwareOffscreenRenderer.renderWindows(windows, baseLoc, srcW, srcH, outW, outH)?.let { hwBmp ->
                    return@withContext compressAndWrap(hwBmp, srcW, srcH, act.packageName, jpegQuality)
                }
            }
            if (!ok) {
                val c = Canvas(bmp).apply { drawColor(Color.rgb(242, 247, 255)) }
                ok = runCatching { baseDecor.draw(c); true }.getOrDefault(false)
            }
            if (!ok) return@withContext null
            val finalBmp = if (outW != srcW || outH != srcH) Bitmap.createScaledBitmap(bmp, outW, outH, true) else bmp
            val keepRaw = finalBmp === bmp
            return@withContext compressAndWrap(finalBmp, srcW, srcH, act.packageName, jpegQuality, recycleInput = !keepRaw)
        } catch (_: Throwable) {
            return@withContext null
        } finally {
            runCatching { rawBitmap?.recycle() }
        }
    }

    private fun compressAndWrap(bmp: Bitmap, srcW: Int, srcH: Int, pkg: String, quality: Int, recycleInput: Boolean = true): CapturedScreenFrame {
        return try {
            val out = ByteArrayOutputStream(48_000)
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 92), out)
            CapturedScreenFrame(out.toByteArray(), ScreenCaptureSource.APP_WINDOW, srcW, srcH, bmp.width, bmp.height, pkg, System.currentTimeMillis(), seqCounter.incrementAndGet())
        } finally {
            if (recycleInput) runCatching { bmp.recycle() }
        }
    }

    private suspend fun copyBaseWindowPixels(activity: ComponentActivity, dest: Bitmap): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val win = activity.window ?: return false
        return withTimeoutOrNull(420L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    PixelCopy.request(win, dest, { code -> if (cont.isActive) cont.resume(code == PixelCopy.SUCCESS) }, mainHandler)
                }.onFailure { if (cont.isActive) cont.resume(false) }
            }
        } ?: false
    }

    suspend fun dispatchTap(normX: Float, normY: Float, longPress: Boolean = false): Boolean = withContext(Dispatchers.Main) {
        lastInteractedNormPoint = normX to normY
        val (target, lx, ly) = resolveTargetWindowAndLocalPoint(normX, normY) ?: return@withContext false
        val downAt = SystemClock.uptimeMillis()
        val downHandled = sendMotion(target, downAt, downAt, MotionEvent.ACTION_DOWN, lx, ly)
        delay(if (longPress) 620L else 38L)
        val upHandled = sendMotion(target, downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, lx, ly)
        downHandled || upHandled
    }

    suspend fun dispatchSwipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long): Boolean = withContext(Dispatchers.Main) {
        val baseDecor = activeActivity()?.window?.peekDecorView()?.takeIf { it.width > 0 && it.height > 0 } ?: return@withContext false
        val baseLoc = IntArray(2).also { baseDecor.getLocationOnScreen(it) }
        val sx1 = baseLoc[0] + ScreenCoordMath.normToPixel(nx1, baseDecor.width)
        val sy1 = baseLoc[1] + ScreenCoordMath.normToPixel(ny1, baseDecor.height)
        val sx2 = baseLoc[0] + ScreenCoordMath.normToPixel(nx2, baseDecor.width)
        val sy2 = baseLoc[1] + ScreenCoordMath.normToPixel(ny2, baseDecor.height)
        val target = findTopWindowAt(baseDecor, sx1, sy1)
        val tLoc = IntArray(2).also { target.getLocationOnScreen(it) }
        val lx1 = (sx1 - tLoc[0]).toFloat(); val ly1 = (sy1 - tLoc[1]).toFloat()
        val lx2 = (sx2 - tLoc[0]).toFloat(); val ly2 = (sy2 - tLoc[1]).toFloat()
        val steps = 10; val stepDelay = (durationMs.coerceIn(120L, 600L) / steps).coerceAtLeast(10L)
        val downAt = SystemClock.uptimeMillis()
        sendMotion(target, downAt, downAt, MotionEvent.ACTION_DOWN, lx1, ly1)
        for (i in 1..steps) {
            delay(stepDelay)
            val t = i.toFloat() / steps.toFloat()
            sendMotion(target, downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, lx1 + (lx2 - lx1) * t, ly1 + (ly2 - ly1) * t)
        }
        sendMotion(target, downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, lx2, ly2)
    }

    suspend fun dispatchKey(action: RemoteKeyAction): Boolean = withContext(Dispatchers.Main) {
        val act = activeActivity() ?: return@withContext false
        val baseDecor = act.window?.peekDecorView() ?: return@withContext false
        val windows = collectProcessWindows(baseDecor)
        val topView = windows.lastOrNull { it.hasWindowFocus() } ?: windows.lastOrNull() ?: baseDecor
        if (action == RemoteKeyAction.BACK && windows.size <= 1) { act.onBackPressedDispatcher.onBackPressed(); return@withContext true }
        val now = SystemClock.uptimeMillis()
        val src = InputDevice.SOURCE_DPAD or InputDevice.SOURCE_KEYBOARD
        val down = topView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, action.androidKeyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, src))
        val up = topView.dispatchKeyEvent(KeyEvent(now, now + 20L, KeyEvent.ACTION_UP, action.androidKeyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, src))
        if (!down && !up && action == RemoteKeyAction.BACK) { act.onBackPressedDispatcher.onBackPressed(); return@withContext true }
        down || up
    }

    suspend fun dispatchText(text: String, replace: Boolean): Boolean = withContext(Dispatchers.Main) {
        val baseDecor = activeActivity()?.window?.peekDecorView() ?: return@withContext false
        val windows = collectProcessWindows(baseDecor)
        val topView = windows.lastOrNull { it.hasWindowFocus() } ?: windows.lastOrNull() ?: baseDecor
        val focused = findFocusedLeaf(topView) ?: topView
        if (focused is EditText) {
            if (replace) focused.setText(text) else focused.editableText?.append(text)
            focused.setSelection(focused.text?.length ?: 0)
            return@withContext true
        }
        val ic = runCatching { focused.onCreateInputConnection(EditorInfo()) }.getOrNull()
        if (ic != null) {
            if (replace) ic.performContextMenuAction(android.R.id.selectAll)
            ic.commitText(text, 1)
            return@withContext true
        }
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray()) ?: return@withContext false
        events.forEach { topView.dispatchKeyEvent(it) }; true
    }

    private fun resolveTargetWindowAndLocalPoint(normX: Float, normY: Float): Triple<View, Float, Float>? {
        val baseDecor = activeActivity()?.window?.peekDecorView()?.takeIf { it.width > 0 && it.height > 0 } ?: return null
        val baseLoc = IntArray(2).also { baseDecor.getLocationOnScreen(it) }
        val sx = baseLoc[0] + ScreenCoordMath.normToPixel(normX, baseDecor.width)
        val sy = baseLoc[1] + ScreenCoordMath.normToPixel(normY, baseDecor.height)
        val target = findTopWindowAt(baseDecor, sx, sy)
        val tLoc = IntArray(2).also { target.getLocationOnScreen(it) }
        return Triple(target, (sx - tLoc[0]).toFloat(), (sy - tLoc[1]).toFloat())
    }

    internal fun collectProcessWindows(baseDecor: View): List<View> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val all = runCatching { WindowInspector.getGlobalWindowViews() }.getOrNull()?.filter { it.width > 0 && it.height > 0 && it.visibility == View.VISIBLE }
            if (!all.isNullOrEmpty()) return all
        }
        return listOf(baseDecor)
    }

    private fun findTopWindowAt(baseDecor: View, screenX: Int, screenY: Int): View {
        val windows = collectProcessWindows(baseDecor)
        val loc = IntArray(2)
        for (i in windows.indices.reversed()) {
            val w = windows[i]; w.getLocationOnScreen(loc)
            if (screenX in loc[0] until (loc[0] + w.width) && screenY in loc[1] until (loc[1] + w.height)) return w
        }
        return windows.last()
    }

    private fun findFocusedLeaf(root: View): View? {
        root.findFocus()?.let { return it }
        if (root is ViewGroup) for (i in 0 until root.childCount) findFocusedLeaf(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun isBlankBuffer(bmp: Bitmap): Boolean {
        val pts = arrayOf(bmp.width / 2 to bmp.height / 2, bmp.width / 4 to bmp.height / 4, (bmp.width * 3) / 4 to (bmp.height * 3) / 4)
        return pts.all { (x, y) -> val p = bmp.getPixel(x.coerceAtLeast(0), y.coerceAtLeast(0)); (p and 0x00FFFFFF) == 0 }
    }

    private fun sendMotion(target: View, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): Boolean {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        val ev = MotionEvent.obtain(downTime, eventTime, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        return try { target.dispatchTouchEvent(ev) } finally { ev.recycle() }
    }
}
