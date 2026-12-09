package com.edusing.chamcongtvbox.service.web

import com.edusing.chamcongtvbox.service.remote.CapturedScreenFrame
import com.edusing.chamcongtvbox.service.remote.InteractiveScreenNode
import com.edusing.chamcongtvbox.service.remote.RemoteKeyAction
import com.edusing.chamcongtvbox.service.remote.ScreenCaptureSource
import com.edusing.chamcongtvbox.service.remote.ScreenCoordMath
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kiểm thử toàn diện toán học ánh xạ toạ độ màn hình TV Box & các endpoint REST `/api/screen/...` trên localhost. */
class WebConsoleScreenHandlerTest {

    private open class FakeRemoteScreenGateway : RemoteScreenGateway {
        var lastMaxW = 0
        var lastQuality = 0
        var lastTap: Triple<Float, Float, Boolean>? = null
        var lastSwipe: List<Float>? = null
        var lastScroll: List<Float>? = null
        var lastSelectedNode: Pair<Int, String>? = null
        var lastKey: RemoteKeyAction? = null
        var lastText: Triple<String, Boolean, Boolean>? = null
        var lastSysAction: String? = null

        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())

        override suspend fun captureLiveFrame(maxWidth: Int, jpegQuality: Int): CapturedScreenFrame {
            lastMaxW = maxWidth
            lastQuality = jpegQuality
            return CapturedScreenFrame(
                jpegBytes = fakeJpeg,
                source = ScreenCaptureSource.ACCESSIBILITY,
                screenWidth = 1920,
                screenHeight = 1080,
                imageWidth = 960,
                imageHeight = 540,
                activePackage = "com.edusing.chamcongtvbox",
                capturedAtMs = 123_456L,
                frameSeq = 7L,
            )
        }

        override suspend fun listInteractiveNodes(): List<InteractiveScreenNode> = listOf(
            InteractiveScreenNode(
                id = 1,
                label = "Bắt đầu trực 24/7",
                role = "button",
                packageName = "com.edusing.chamcongtvbox",
                normX = 0.12f,
                normY = 0.20f,
                normW = 0.25f,
                normH = 0.08f,
                centerX = 470,
                centerY = 259,
                clickable = true,
                checkable = false,
                checked = null,
                editable = false,
                scrollable = false,
                focused = true,
                selected = false,
            ),
            InteractiveScreenNode(
                id = 2,
                label = "Tự mở khi bật nguồn",
                role = "switch",
                packageName = "com.edusing.chamcongtvbox",
                normX = 0.52f,
                normY = 0.36f,
                normW = 0.40f,
                normH = 0.09f,
                centerX = 1382,
                centerY = 437,
                clickable = true,
                checkable = true,
                checked = true,
                editable = false,
                scrollable = false,
                focused = false,
                selected = true,
            ),
        )

        override fun buildCapabilitiesJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("screenWidth", 1920)
            .put("screenHeight", 1080)
            .put("source", ScreenCaptureSource.ACCESSIBILITY.code)
            .put("accessibilityConnected", true)
            .put("mediaProjectionActive", false)
            .put("appInForeground", true)

        override suspend fun tap(normX: Float, normY: Float, longPress: Boolean): Pair<Boolean, String> {
            lastTap = Triple(normX, normY, longPress)
            return true to "OK tap"
        }

        override suspend fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long): Pair<Boolean, String> {
            lastSwipe = listOf(nx1, ny1, nx2, ny2, durationMs.toFloat())
            return true to "OK swipe"
        }

        override suspend fun scrollAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float): Pair<Boolean, String> {
            lastScroll = listOf(normX, normY, deltaX, deltaY)
            return true to "OK scroll"
        }

        override suspend fun selectNode(nodeId: Int, normX: Float, normY: Float, action: String): Pair<Boolean, String> {
            lastSelectedNode = nodeId to action
            return true to "OK selectNode"
        }

        override suspend fun sendKey(action: RemoteKeyAction): Pair<Boolean, String> {
            lastKey = action
            return true to "OK key ${action.code}"
        }

        override suspend fun sendText(text: String, replace: Boolean, submitEnter: Boolean): Pair<Boolean, String> {
            lastText = Triple(text, replace, submitEnter)
            return true to "OK text"
        }

        override fun handleSystemAction(action: String): Pair<Boolean, String> {
            lastSysAction = action
            return (action == "open_accessibility") to "System: $action"
        }
    }

    @Test
    fun screenCoordMath_mapsNormalizedAndScaledDimensionsAccurately() {
        assertEquals(0f, ScreenCoordMath.clampNorm(-0.35), 0.0001f)
        assertEquals(1f, ScreenCoordMath.clampNorm(1.8), 0.0001f)
        assertEquals(0.5f, ScreenCoordMath.clampNorm(Double.NaN), 0.0001f)

        assertEquals(0, ScreenCoordMath.normToPixel(0f, 1920))
        assertEquals(1919, ScreenCoordMath.normToPixel(1f, 1920))
        assertEquals(960, ScreenCoordMath.normToPixel(0.50026f, 1920))

        assertEquals(960 to 540, ScreenCoordMath.computeScaledSize(1920, 1080, 960))
        assertEquals(540 to 960, ScreenCoordMath.computeScaledSize(1080, 1920, 960))
        assertEquals(800 to 450, ScreenCoordMath.computeScaledSize(800, 450, 960))
    }

    @Test
    fun remoteKeyAction_parsesCanonicalAndKeyboardAliases() {
        assertEquals(RemoteKeyAction.DPAD_UP, RemoteKeyAction.fromCode("ArrowUp"))
        assertEquals(RemoteKeyAction.DPAD_CENTER, RemoteKeyAction.fromCode("OK"))
        assertEquals(RemoteKeyAction.DPAD_CENTER, RemoteKeyAction.fromCode("space"))
        assertEquals(RemoteKeyAction.BACK, RemoteKeyAction.fromCode("Escape"))
        assertEquals(RemoteKeyAction.DEL, RemoteKeyAction.fromCode("Backspace"))
        assertEquals(RemoteKeyAction.HOME, RemoteKeyAction.fromCode("HOME"))
        assertNull(RemoteKeyAction.fromCode("UNKNOWN_BUTTON"))
    }

    @Test
    fun frameAndNodesEndpoints_returnBinaryJpegHeadersAndInteractiveTree() = runTest {
        val gw = FakeRemoteScreenGateway()
        val handler = WebConsoleScreenHandler(gw)

        val frameRes = handler.handle("GET", "/api/screen/frame", "maxW=1280&q=82", "")
        assertEquals(200, frameRes.statusCode)
        assertEquals("image/jpeg", frameRes.contentType)
        assertEquals(1280, gw.lastMaxW)
        assertEquals(82, gw.lastQuality)
        assertArrayEquals(gw.fakeJpeg, frameRes.binaryBody)
        assertEquals("ACCESSIBILITY", frameRes.extraHeaders["X-Screen-Source"])
        assertEquals("1920", frameRes.extraHeaders["X-Screen-Width"])
        assertEquals("1080", frameRes.extraHeaders["X-Screen-Height"])
        assertEquals("true", frameRes.extraHeaders["X-Screen-A11y"])
        assertEquals("7", frameRes.extraHeaders["X-Frame-Seq"])

        val nodesRes = handler.handle("GET", "/api/screen/nodes", "", "")
        assertEquals(200, nodesRes.statusCode)
        val json = JSONObject(nodesRes.body)
        assertTrue(json.getBoolean("ok"))
        assertEquals(2, json.getInt("count"))
        val arr = json.getJSONArray("nodes")
        assertEquals("Bắt đầu trực 24/7", arr.getJSONObject(0).getString("label"))
        assertTrue(arr.getJSONObject(0).getBoolean("focused"))
        assertTrue(arr.getJSONObject(1).getBoolean("checked"))
    }

    @Test
    fun inputAndPermissionEndpoints_dispatchTapSwipeNodeKeyAndVietnameseText() = runTest {
        val gw = FakeRemoteScreenGateway()
        val handler = WebConsoleScreenHandler(gw)

        // Tap & kẹp biên an toàn khi toạ độ vượt 0..1
        var tapCount = 0
        val countingGw = object : FakeRemoteScreenGateway() {
            override suspend fun tap(normX: Float, normY: Float, longPress: Boolean): Pair<Boolean, String> {
                tapCount++
                return super.tap(normX, normY, longPress)
            }
        }
        val handler2 = WebConsoleScreenHandler(countingGw)
        val dblRes = handler2.handle("POST", "/api/screen/input", "", """{"type":"double_tap","nx":0.4,"ny":0.6}""")
        assertEquals(200, dblRes.statusCode)
        assertEquals(2, tapCount)

        val tapRes = handler.handle("POST", "/api/screen/input", "", """{"type":"tap","nx":0.25,"ny":1.4}""")
        assertEquals(200, tapRes.statusCode)
        assertNotNull(gw.lastTap)
        assertEquals(0.25f, gw.lastTap!!.first, 0.001f)
        assertEquals(1.0f, gw.lastTap!!.second, 0.001f)
        assertFalse(gw.lastTap!!.third)

        // Long press
        handler.handle("POST", "/api/screen/input", "", """{"type":"long_press","nx":0.5,"ny":0.5}""")
        assertTrue(gw.lastTap!!.third)

        // Swipe
        handler.handle("POST", "/api/screen/input", "", """{"type":"swipe","nx1":0.5,"ny1":0.8,"nx2":0.5,"ny2":0.2,"durationMs":260}""")
        assertEquals(0.8f, gw.lastSwipe!![1], 0.001f)
        assertEquals(0.2f, gw.lastSwipe!![3], 0.001f)

        // Chọn trực tiếp phần tử trên màn hình
        val nodeRes = handler.handle("POST", "/api/screen/input", "", """{"type":"select_node","nodeId":2,"nx":0.6,"ny":0.4,"action":"click"}""")
        assertTrue(JSONObject(nodeRes.body).getBoolean("ok"))
        assertEquals(2 to "click", gw.lastSelectedNode)

        // Phím D-Pad & lỗi mã phím lạ
        handler.handle("POST", "/api/screen/input", "", """{"type":"key","key":"DPAD_CENTER"}""")
        assertEquals(RemoteKeyAction.DPAD_CENTER, gw.lastKey)
        val badKey = handler.handle("POST", "/api/screen/input", "", """{"type":"key","key":"INVALID_KEY"}""")
        assertEquals(400, badKey.statusCode)

        // Nhập tiếng Việt có dấu + Enter
        val txtRes = handler.handle(
            "POST",
            "/api/screen/input",
            "",
            """{"type":"text","text":"Nguyễn Thị Phương","replace":true,"submitEnter":true}""",
        )
        assertTrue(JSONObject(txtRes.body).getBoolean("ok"))
        assertEquals(Triple("Nguyễn Thị Phương", true, true), gw.lastText)

        // Mở trang cấp quyền Trợ năng
        val permRes = handler.handle("POST", "/api/screen/permission", "", """{"action":"open_accessibility"}""")
        assertTrue(JSONObject(permRes.body).getBoolean("ok"))
        assertEquals("open_accessibility", gw.lastSysAction)
    }
}
