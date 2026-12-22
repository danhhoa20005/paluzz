package com.edusing.chamcongtvbox.service.web

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.edusing.chamcongtvbox.service.TvAutoBootHelper
import com.edusing.chamcongtvbox.service.remote.CapturedScreenFrame
import com.edusing.chamcongtvbox.service.remote.InAppWindowBridge
import com.edusing.chamcongtvbox.service.remote.InteractiveScreenNode
import com.edusing.chamcongtvbox.service.remote.RemoteKeyAction
import com.edusing.chamcongtvbox.service.remote.ScreenCoordMath
import com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService
import com.edusing.chamcongtvbox.service.remote.TvScreenController
import com.edusing.chamcongtvbox.service.remote.TvScreenMirrorService
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Hợp đồng cổng điều khiển màn hình TV Box (tách interface giúp kiểm thử đơn vị độc lập 100% trên JVM). */
internal interface RemoteScreenGateway {
    suspend fun captureLiveFrame(maxWidth: Int, jpegQuality: Int): CapturedScreenFrame
    suspend fun listInteractiveNodes(): List<InteractiveScreenNode>
    fun buildCapabilitiesJson(): JSONObject
    suspend fun tap(normX: Float, normY: Float, longPress: Boolean): Pair<Boolean, String>
    suspend fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long): Pair<Boolean, String>
    suspend fun scrollAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float): Pair<Boolean, String>
    suspend fun selectNode(nodeId: Int, normX: Float, normY: Float, action: String): Pair<Boolean, String>
    suspend fun sendKey(action: RemoteKeyAction): Pair<Boolean, String>
    suspend fun sendText(text: String, replace: Boolean, submitEnter: Boolean): Pair<Boolean, String>
    fun handleSystemAction(action: String): Pair<Boolean, String>
}

/** Cài đặt thực tế kết nối [TvScreenController] với các dịch vụ hệ thống Android trên TV Box. */
internal class AndroidRemoteScreenGateway(
    private val context: Context,
    private val controller: TvScreenController = TvScreenController(context.applicationContext),
) : RemoteScreenGateway {
    override suspend fun captureLiveFrame(maxWidth: Int, jpegQuality: Int) = controller.captureLiveFrame(maxWidth, jpegQuality)
    override suspend fun listInteractiveNodes() = controller.listInteractiveNodes()
    override fun buildCapabilitiesJson() = controller.buildCapabilitiesJson()
    override suspend fun tap(normX: Float, normY: Float, longPress: Boolean) = controller.tap(normX, normY, longPress)
    override suspend fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long) = controller.swipe(nx1, ny1, nx2, ny2, durationMs)
    override suspend fun scrollAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float) = controller.scrollAt(normX, normY, deltaX, deltaY)
    override suspend fun selectNode(nodeId: Int, normX: Float, normY: Float, action: String) = controller.selectNode(nodeId, normX, normY, action)
    override suspend fun sendKey(action: RemoteKeyAction) = controller.sendKey(action)
    override suspend fun sendText(text: String, replace: Boolean, submitEnter: Boolean) = controller.sendText(text, replace, submitEnter)

    override fun handleSystemAction(action: String): Pair<Boolean, String> = when (action.lowercase()) {
        "open_accessibility" -> {
            controller.wakeScreen()
            val ok = TvRemoteAccessibilityService.openSettings(context)
            ok to (if (ok) "Đã mở Cài đặt Trợ năng trên TV Box — hãy bật 'Điều khiển màn hình TV Box từ xa (LAN)'" else "Không mở được trang Trợ năng trên ROM này")
        }
        "request_projection" -> {
            controller.wakeScreen()
            InAppWindowBridge.requestMediaProjectionPrompt()
            val ok = TvAutoBootHelper.launchMainActivitySafe(context)
            ok to "Đã gửi yêu cầu cấp quyền Chiếu toàn màn hình HD trên TV Box"
        }
        "stop_projection" -> {
            TvScreenMirrorService.stop(context)
            true to "Đã tắt chế độ chiếu màn hình HD"
        }
        "open_app" -> {
            controller.wakeScreen()
            val ok = TvAutoBootHelper.launchMainActivitySafe(context)
            ok to (if (ok) "Đã đưa ứng dụng Chấm công lên màn hình TV Box" else "Không gọi được ứng dụng lên màn hình")
        }
        "open_settings" -> {
            controller.wakeScreen()
            TvAutoBootHelper.openSystemSettings(context)
            true to "Đã mở Cài đặt hệ thống Android trên TV Box"
        }
        "open_wifi" -> openSystemIntent(Settings.ACTION_WIFI_SETTINGS, "Đã mở Cài đặt Wi-Fi trên TV Box")
        "open_network" -> openSystemIntent(Settings.ACTION_WIRELESS_SETTINGS, "Đã mở Cài đặt Mạng LAN/Không dây trên TV Box")
        "open_date" -> openSystemIntent(Settings.ACTION_DATE_SETTINGS, "Đã mở Cài đặt Ngày & Giờ trên TV Box")
        "open_app_info" -> {
            controller.wakeScreen()
            val ok = runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            ok to (if (ok) "Đã mở Thông tin ứng dụng trên TV Box" else "Không mở được Thông tin ứng dụng")
        }
        "wake_screen" -> {
            val ok = controller.wakeScreen()
            ok to (if (ok) "Đã đánh thức màn hình TV Box" else "Không đánh thức được màn hình")
        }
        "restart_app" -> {
            controller.wakeScreen()
            val ok = TvAutoBootHelper.launchMainActivitySafe(context)
            ok to (if (ok) "Đã khởi động làm mới màn hình ứng dụng Chấm công trên TV Box" else "Không mở lại được giao diện TV Box")
        }
        "reboot_device" -> {
            val dpmRebooted = runCatching {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
                if (dpm?.isDeviceOwnerApp(context.packageName) == true) {
                    dpm.reboot(android.content.ComponentName(context, com.edusing.chamcongtvbox.service.TvDeviceAdminReceiver::class.java))
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (dpmRebooted) {
                true to "Đang khởi động lại TV Box (Device Owner)..."
            } else {
                val rootRebooted = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su").any { p ->
                    runCatching { java.io.File(p).let { it.exists() && it.canExecute() } }.getOrDefault(false)
                } && runCatching {
                    Runtime.getRuntime().exec(arrayOf("su", "-c", "svc power reboot || reboot"))
                    true
                }.getOrDefault(false)
                if (rootRebooted) {
                    true to "Đang khởi động lại TV Box (Root)..."
                } else {
                    controller.wakeScreen()
                    TvAutoBootHelper.launchMainActivitySafe(context)
                    false to "TV Box chưa có quyền Root/Device Owner để Reboot phần cứng — đã tự làm mới ứng dụng"
                }
            }
        }
        else -> false to "Lệnh hệ thống không hợp lệ"
    }

    private fun openSystemIntent(intentAction: String, successMsg: String): Pair<Boolean, String> {
        controller.wakeScreen()
        val ok = runCatching {
            context.startActivity(Intent(intentAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrElse {
            TvAutoBootHelper.openSystemSettings(context)
            true
        }
        return ok to successMsg
    }
}

/** Bộ xử lý REST API `/api/screen/...` cho màn hình trực tiếp & điều khiển chọn phần tử trên Web LAN. */
internal class WebConsoleScreenHandler(
    private val gateway: RemoteScreenGateway,
) {
    suspend fun handle(method: String, path: String, query: String, rawBody: String): WebHttpResponse {
        val params = WebConsoleHikvisionHandler.parseQuery(query)
        return when {
            path == "/api/screen/frame" && method == "GET" -> handleCaptureFrame(params)
            path == "/api/screen/capabilities" && method == "GET" -> jsonOk(gateway.buildCapabilitiesJson().toString())
            path == "/api/screen/nodes" && method == "GET" -> handleListNodes()
            path == "/api/screen/input" && method == "POST" -> handleInput(rawBody)
            path == "/api/screen/permission" && method == "POST" -> handlePermissionAction(rawBody)
            else -> WebHttpResponse(404, JSON_TYPE, """{"ok":false,"error":"Không tìm thấy API màn hình"}""")
        }
    }

    private suspend fun handleCaptureFrame(params: Map<String, String>): WebHttpResponse {
        val maxW = (params["maxW"]?.toIntOrNull() ?: 960).coerceIn(480, 1440)
        val quality = (params["q"]?.toIntOrNull() ?: 74).coerceIn(45, 90)
        val frame = gateway.captureLiveFrame(maxW, quality)
        val caps = gateway.buildCapabilitiesJson()
        val asciiPkg = frame.activePackage.filter { it.code in 32..126 }
        val headers = mapOf(
            "X-Screen-Source" to frame.source.code,
            "X-Screen-Width" to frame.screenWidth.toString(),
            "X-Screen-Height" to frame.screenHeight.toString(),
            "X-Image-Width" to frame.imageWidth.toString(),
            "X-Image-Height" to frame.imageHeight.toString(),
            "X-Screen-Package" to asciiPkg,
            "X-Screen-A11y" to caps.optBoolean("accessibilityConnected", false).toString(),
            "X-Screen-Projection" to caps.optBoolean("mediaProjectionActive", false).toString(),
            "X-Screen-InApp" to caps.optBoolean("appInForeground", false).toString(),
            "X-Frame-Seq" to frame.frameSeq.toString(),
        )
        return WebHttpResponse(200, "image/jpeg", "", binaryBody = frame.jpegBytes, extraHeaders = headers)
    }

    private suspend fun handleListNodes(): WebHttpResponse {
        val caps = gateway.buildCapabilitiesJson()
        val nodes = gateway.listInteractiveNodes()
        val arr = JSONArray().apply {
            nodes.forEach { n ->
                put(
                    JSONObject()
                        .put("id", n.id)
                        .put("label", n.label)
                        .put("role", n.role)
                        .put("x", round4(n.normX))
                        .put("y", round4(n.normY))
                        .put("w", round4(n.normW))
                        .put("h", round4(n.normH))
                        .put("clickable", n.clickable)
                        .put("checkable", n.checkable)
                        .put("checked", n.checked ?: JSONObject.NULL)
                        .put("editable", n.editable)
                        .put("scrollable", n.scrollable)
                        .put("focused", n.focused)
                        .put("selected", n.selected)
                )
            }
        }
        return jsonOk(
            JSONObject()
                .put("ok", true)
                .put("accessibilityConnected", caps.optBoolean("accessibilityConnected", false))
                .put("source", caps.optString("source", ""))
                .put("count", nodes.size)
                .put("nodes", arr)
                .toString()
        )
    }

    private suspend fun handleInput(rawBody: String): WebHttpResponse {
        val j = runCatching { JSONObject(rawBody) }.getOrElse { return jsonBad("Dữ liệu điều khiển không hợp lệ") }
        val type = j.optString("type", "").trim().lowercase()
        val (ok, msg) = when (type) {
            "tap", "click" -> gateway.tap(
                normX = ScreenCoordMath.clampNorm(j.optDouble("nx", 0.5)),
                normY = ScreenCoordMath.clampNorm(j.optDouble("ny", 0.5)),
                longPress = false,
            )
            "double_tap", "doubletap" -> {
                val nx = ScreenCoordMath.clampNorm(j.optDouble("nx", 0.5))
                val ny = ScreenCoordMath.clampNorm(j.optDouble("ny", 0.5))
                gateway.tap(nx, ny, longPress = false)
                delay(65L)
                val (ok2, _) = gateway.tap(nx, ny, longPress = false)
                ok2 to "Đã nhấn đúp trên màn hình TV Box"
            }
            "long_press", "longpress" -> gateway.tap(
                normX = ScreenCoordMath.clampNorm(j.optDouble("nx", 0.5)),
                normY = ScreenCoordMath.clampNorm(j.optDouble("ny", 0.5)),
                longPress = true,
            )
            "swipe", "drag" -> gateway.swipe(
                nx1 = ScreenCoordMath.clampNorm(j.optDouble("nx1", 0.5)),
                ny1 = ScreenCoordMath.clampNorm(j.optDouble("ny1", 0.7)),
                nx2 = ScreenCoordMath.clampNorm(j.optDouble("nx2", 0.5)),
                ny2 = ScreenCoordMath.clampNorm(j.optDouble("ny2", 0.3)),
                durationMs = j.optLong("durationMs", 240L).coerceIn(100L, 900L),
            )
            "scroll", "wheel" -> gateway.scrollAt(
                normX = ScreenCoordMath.clampNorm(j.optDouble("nx", 0.5)),
                normY = ScreenCoordMath.clampNorm(j.optDouble("ny", 0.5)),
                deltaX = j.optDouble("deltaX", 0.0).toFloat(),
                deltaY = j.optDouble("deltaY", 180.0).toFloat(),
            )
            "key" -> {
                val key = RemoteKeyAction.fromCode(j.optString("key", ""))
                    ?: return jsonBad("Mã phím điều khiển không hợp lệ")
                gateway.sendKey(key)
            }
            "text" -> gateway.sendText(
                text = j.optString("text", ""),
                replace = j.optBoolean("replace", false),
                submitEnter = j.optBoolean("submitEnter", false),
            )
            "select_node" -> gateway.selectNode(
                nodeId = j.optInt("nodeId", -1),
                normX = ScreenCoordMath.clampNorm(j.optDouble("nx", 0.5)),
                normY = ScreenCoordMath.clampNorm(j.optDouble("ny", 0.5)),
                action = j.optString("action", "click"),
            )
            else -> return jsonBad("Loại thao tác màn hình không được hỗ trợ: $type")
        }
        return jsonOk(JSONObject().put("ok", ok).put("message", msg).toString())
    }

    private fun handlePermissionAction(rawBody: String): WebHttpResponse {
        val j = runCatching { JSONObject(rawBody) }.getOrElse { return jsonBad("Thiếu tham số lệnh") }
        val (ok, msg) = gateway.handleSystemAction(j.optString("action", ""))
        return jsonOk(JSONObject().put("ok", ok).put("message", msg).toString())
    }

    private fun round4(v: Float): Double = kotlin.math.round(v * 10_000.0) / 10_000.0
    private fun jsonOk(body: String) = WebHttpResponse(200, JSON_TYPE, body)
    private fun jsonBad(msg: String) = WebHttpResponse(400, JSON_TYPE, JSONObject().put("ok", false).put("error", msg).toString())

    companion object {
        private const val JSON_TYPE = "application/json; charset=utf-8"
    }
}
