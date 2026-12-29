package com.edusing.chamcongtvbox.service.central

import com.edusing.chamcongtvbox.data.local.CentralClientConfig
import com.edusing.chamcongtvbox.data.local.CentralConfigStore
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.domain.model.AttendanceLog
import com.edusing.chamcongtvbox.domain.model.BrandingConfig
import com.edusing.chamcongtvbox.domain.model.ClassGroup
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceHeartbeatItem
import com.edusing.chamcongtvbox.domain.model.IpSuggestion
import com.edusing.chamcongtvbox.domain.model.LanHostInfo
import com.edusing.chamcongtvbox.domain.model.LoginResult
import com.edusing.chamcongtvbox.domain.model.Member
import com.edusing.chamcongtvbox.domain.model.SavedAccount
import com.edusing.chamcongtvbox.domain.model.ServerCheckInResult
import com.edusing.chamcongtvbox.domain.model.SubnetInfo
import com.edusing.chamcongtvbox.domain.model.UpdateInstallMode
import com.edusing.chamcongtvbox.domain.model.UpdateReleaseInfo
import com.edusing.chamcongtvbox.domain.protocol.FkConnectionInfo
import com.edusing.chamcongtvbox.domain.protocol.FkDeviceGateway
import com.edusing.chamcongtvbox.domain.protocol.FkErrorCode
import com.edusing.chamcongtvbox.domain.protocol.FkFirmwareProfile
import com.edusing.chamcongtvbox.domain.protocol.FkResult
import com.edusing.chamcongtvbox.domain.protocol.FkUserCredential
import com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome
import com.edusing.chamcongtvbox.domain.repository.AppUpdateRepository
import com.edusing.chamcongtvbox.domain.repository.AttendanceRepository
import com.edusing.chamcongtvbox.domain.repository.AuthRepository
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.repository.InternetCheckResult
import com.edusing.chamcongtvbox.domain.repository.InternetProbe
import com.edusing.chamcongtvbox.domain.repository.LanDiscoveryRepository
import com.edusing.chamcongtvbox.domain.repository.MemberRepository
import com.edusing.chamcongtvbox.domain.usecase.ClearDeviceLogsUseCase
import com.edusing.chamcongtvbox.domain.usecase.ConnectDeviceUseCase
import com.edusing.chamcongtvbox.domain.usecase.DeleteDeviceUsersUseCase
import com.edusing.chamcongtvbox.domain.usecase.DiscoverDevicesUseCase
import com.edusing.chamcongtvbox.domain.usecase.LoginUseCase
import com.edusing.chamcongtvbox.domain.usecase.PollAttendanceUseCase
import com.edusing.chamcongtvbox.domain.usecase.ReadDeviceUsersUseCase
import com.edusing.chamcongtvbox.domain.usecase.SendHeartbeatUseCase
import com.edusing.chamcongtvbox.domain.usecase.ValidateCredentialsUseCase
import com.edusing.chamcongtvbox.service.AppUpdateCoordinator
import com.edusing.chamcongtvbox.service.AttendanceEngine
import com.edusing.chamcongtvbox.service.remote.CapturedScreenFrame
import com.edusing.chamcongtvbox.service.remote.InteractiveScreenNode
import com.edusing.chamcongtvbox.service.remote.RemoteKeyAction
import com.edusing.chamcongtvbox.service.remote.ScreenCaptureSource
import com.edusing.chamcongtvbox.service.web.RemoteScreenGateway
import com.edusing.chamcongtvbox.service.web.WebHttpResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PaluzzCentralClientTest {

    @Test
    fun urlNormalizationAndBase64Codec_handlesMultiUrlAndBinaryRoundTrip() {
        assertEquals(
            "http://192.168.1.50:9090, https://chamcong.tenmien.com",
            CentralConfigStore.normalizeServerUrlList("192.168.1.50:9090; wss://chamcong.tenmien.com/ "),
        )
        assertEquals("https://cmis.io.vn", CentralConfigStore.normalizeSingleServerUrl("cmis.io.vn"))
        assertEquals("https://cmis.io.vn", CentralConfigStore.normalizeSingleServerUrl("wss://cmis.io.vn/ws/device?x=1"))
        assertEquals("http://cmis.local:9090", CentralConfigStore.normalizeSingleServerUrl("cmis.local"))
        assertEquals("http://192.168.1.28:9090", CentralConfigStore.normalizeSingleServerUrl("192.168.1.28"))
        assertEquals("482-915", CentralConfigStore.sanitizePairingCode("482915"))
        assertEquals("https://cmis.io.vn", CentralConfigStore.DEFAULT_ECOSYSTEM_CENTRAL_URL)
        assertTrue(CentralConfigStore.isExplicitLanOnlyServerSetting("local"))
        assertTrue(CentralConfigStore.isExplicitLanOnlyServerSetting("LAN"))
        org.junit.Assert.assertFalse(CentralConfigStore.isExplicitLanOnlyServerSetting(""))
        assertTrue(CentralConfigStore.splitCandidateUrls("local").isEmpty())

        val binary = ByteArray(257) { idx -> (idx * 37 and 0xFF).toByte() }
        val encoded = PaluzzCentralClient.encodeBase64(binary)
        val decoded = PaluzzCentralClient.decodeBase64(encoded)
        assertArrayEquals(binary, decoded)

        // Kiểm chứng Composite SSL Factory (System CA + ISRG Root X1) trên cả CentralClient lẫn HttpClientFactory (paluzz.com / diemdanhhs.com / dontrahs.com)
        val sslFactory = PaluzzCentralClient.getCompositeSslSocketFactory()
        org.junit.Assert.assertNotNull(sslFactory)
        val tlsBundle = com.edusing.chamcongtvbox.data.remote.HttpClientFactory.compositeTlsBundle
        org.junit.Assert.assertNotNull("HttpClientFactory phải có sẵn ISRG Root X1 cho Android 6-7.1 TV Box", tlsBundle)
        val isrgIssuerFound = tlsBundle!!.second.acceptedIssuers.any {
            it.subjectX500Principal.name.contains("ISRG Root X1", ignoreCase = true)
        }
        assertTrue("HttpClientFactory TrustManager phải tin cậy chứng chỉ gốc Let's Encrypt ISRG Root X1", isrgIssuerFound)
        val isrgRoot = tlsBundle.second.acceptedIssuers.first {
            it.subjectX500Principal.name.contains("ISRG Root X1", ignoreCase = true)
        }
        // Kiểm chứng thẩm định PKIX tại mốc giờ mạng chuẩn khi đồng hồ CMOS TV Box bị reset về 1970 sau mất điện
        com.edusing.chamcongtvbox.data.remote.HttpClientFactory.validateChainWithPkixAtDate(
            chain = arrayOf(isrgRoot),
            acceptedRoots = listOf(isrgRoot),
            validationDate = java.util.Date(1_766_000_000_000L),
        )
        assertTrue(com.edusing.chamcongtvbox.service.BootReceiver.isBootAction(android.content.Intent.ACTION_USER_UNLOCKED))
        val mac = PaluzzCentralClient.detectHardwareMacAddress("paluzz_test_01")
        assertTrue(mac.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")))
    }

    @Test
    fun fullEndToEndWithCentralServer_registersAsPaluzzBox_tunnelsConsole_andSurvivesServerCrash() = runBlocking {
        val serverScript = listOf(
            File("../Server_TrungTam/cardreader-central-server.js"),
            File("../../Server_TrungTam/cardreader-central-server.js"),
        ).firstOrNull { it.exists() }?.canonicalFile
            ?: error("Không tìm thấy file Server_TrungTam/cardreader-central-server.js")

        val freePort = ServerSocket(0).use { it.localPort }
        val tempDataDir = Files.createTempDirectory("paluzz_central_e2e_").toFile()

        fun spawnCentralServer(): Process {
            val pb = ProcessBuilder("node", serverScript.absolutePath)
            pb.environment()["PORT"] = freePort.toString()
            pb.environment()["HOST"] = "127.0.0.1"
            pb.environment()["CARDREADER_DATA_DIR"] = tempDataDir.absolutePath
            pb.environment()["MONGODB_ENABLED"] = "0"
            pb.environment()["CR_NO_SUPERVISOR"] = "1"
            pb.environment()["CR_SKIP_AUTOSTART_TUNNEL"] = "1"
            pb.environment()["CR_DISABLE_UDP_BEACON"] = "1"
            pb.environment()["CR_DISABLE_MDNS"] = "1"
            pb.redirectErrorStream(true)
            return pb.start()
        }

        var serverProc: Process? = null
        var client: PaluzzCentralClient? = null
        var engine: AttendanceEngine? = null

        try {
            serverProc = spawnCentralServer()
            waitUntil(timeoutMs = 15_000L) {
                runCatching { httpGet("http://127.0.0.1:$freePort/api/health").first == 200 }.getOrDefault(false)
            }

            // Thiết lập bộ mô phỏng sạch cho Paluzz TV Box
            val cfgRepo = InMemoryConfigRepo(
                AppConfig(
                    mode = AppMode.PALUZZ,
                    apiDomain = "https://api.paluzz.com",
                    devices = listOf(DeviceConfig(ip = "192.168.1.201", port = 5005, name = "Cong Chinh")),
                )
            )
            val gateway = SimpleFakeGateway()
            val authRepo = object : AuthRepository {
                override suspend fun login(apiDomain: String, username: String, password: String): LoginResult =
                    LoginResult(success = true, accountId = "8899", orgName = "Trường TH Đông Hưng", token = "tok_test")
                override suspend fun testServerConnection(apiDomain: String): String = "Kết nối OK"
            }
            val attRepo = object : AttendanceRepository {
                override suspend fun submitCheckInOut(apiDomain: String, accountId: String, studentCardId: String, device: DeviceConfig) =
                    ServerCheckInResult(true, "08:00:00", 1L, "OK")
                override suspend fun sendHeartbeat(apiDomain: String, accountId: String, primaryMachineNo: Int, running: Boolean, devices: List<DeviceHeartbeatItem>) = Unit
                override fun lastKnownServerTimeMillis(): Long? = null
            }
            val lanRepo = object : LanDiscoveryRepository {
                override suspend fun detectActiveSubnets(preferredIps: Set<String>) = emptyList<SubnetInfo>()
                override suspend fun detectActiveSubnet(): SubnetInfo? = null
                override suspend fun detectRoutableExtraPrefixes(localSubnets: List<SubnetInfo>, knownIps: Set<String>) = emptyList<String>()
                override suspend fun scanSubnetByPing(prefix: String, localIp: String?, configuredIps: Set<String>, port: Int, onProgress: (Int, Int) -> Unit) = emptyList<LanHostInfo>()
                override suspend fun scanLanHosts(configuredIps: Set<String>, port: Int, customPrefix: String?, onProgress: (Int, Int) -> Unit) = emptyList<LanHostInfo>()
                override suspend fun suggestFreeIp(port: Int, excludeIps: Set<String>): IpSuggestion? = null
            }
            val memberRepo = object : MemberRepository {
                override suspend fun getClasses(apiDomain: String, bearerToken: String) = Result.success(emptyList<ClassGroup>())
                override suspend fun getStudents(apiDomain: String, bearerToken: String) = Result.success(emptyList<Member>())
            }
            val updRepo = object : AppUpdateRepository {
                override fun currentVersionCode(): Int = 30601
                override fun currentVersionName(): String = "3.6.1"
                override fun detectInstallMode(): UpdateInstallMode = UpdateInstallMode.PROMPT_USER
                override suspend fun fetchLatestRelease(repoSlug: String) = Result.success<UpdateReleaseInfo?>(null)
                override suspend fun downloadAndVerifyApk(release: UpdateReleaseInfo) = Result.failure<String>(UnsupportedOperationException())
                override suspend fun installApk(apkPath: String, allowInteractiveFallback: Boolean) = ApkInstallOutcome(false, "Test", silentStarted = false)
            }

            val clearUc = ClearDeviceLogsUseCase(gateway)
            val connectUc = ConnectDeviceUseCase(gateway, clearUc)
            val loginUc = LoginUseCase(authRepo, cfgRepo)
            val validateUc = ValidateCredentialsUseCase(authRepo, cfgRepo)
            engine = AttendanceEngine(
                configRepository = cfgRepo,
                attendanceRepository = attRepo,
                deviceGateway = gateway,
                connectDeviceUseCase = connectUc,
                clearDeviceLogsUseCase = clearUc,
                pollAttendanceUseCase = PollAttendanceUseCase(gateway, attRepo),
                discoverDevicesUseCase = DiscoverDevicesUseCase(lanRepo, gateway),
                sendHeartbeatUseCase = SendHeartbeatUseCase(attRepo),
                validateCredentialsUseCase = validateUc,
                internetProbe = object : InternetProbe {
                    override suspend fun checkInternet(apiDomain: String) = InternetCheckResult(true, 5L, "OK")
                },
            )
            val updCoord = AppUpdateCoordinator(cfgRepo, updRepo, isInternetOnline = { true })

            val lastTappedCoord = AtomicReference<Pair<Float, Float>?>(null)
            val fakeScreen = object : RemoteScreenGateway {
                override suspend fun captureLiveFrame(maxWidth: Int, jpegQuality: Int) = CapturedScreenFrame(
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    source = ScreenCaptureSource.APP_WINDOW,
                    screenWidth = 1280,
                    screenHeight = 720,
                    imageWidth = 960,
                    imageHeight = 540,
                    activePackage = "com.edusing.chamcongtvbox",
                    capturedAtMs = System.currentTimeMillis(),
                    frameSeq = 1L,
                )
                override suspend fun listInteractiveNodes() = emptyList<InteractiveScreenNode>()
                override fun buildCapabilitiesJson() = JSONObject().put("accessibilityConnected", true)
                override suspend fun tap(normX: Float, normY: Float, longPress: Boolean): Pair<Boolean, String> {
                    lastTappedCoord.set(normX to normY)
                    return true to "Tapped ($normX, $normY)"
                }
                override suspend fun swipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, durationMs: Long) = true to "Swiped"
                override suspend fun scrollAt(normX: Float, normY: Float, deltaX: Float, deltaY: Float) = true to "Scrolled"
                override suspend fun selectNode(nodeId: Int, normX: Float, normY: Float, action: String) = true to "Selected"
                override suspend fun sendKey(action: RemoteKeyAction) = true to "Key ${action.code}"
                override suspend fun sendText(text: String, replace: Boolean, submitEnter: Boolean) = true to "Text"
                override fun handleSystemAction(action: String) = true to "Sys $action"
            }

            val centralCfgRef = AtomicReference(
                CentralClientConfig(
                    serverUrl = "http://127.0.0.1:$freePort",
                    deviceId = "paluzz_e2etest01",
                    deviceToken = "0123456789abcdef0123456789abcdef0123456789abcdef",
                    pairingCode = "686-246",
                    boxName = "TV Box Chấm Công Test",
                    groupName = "Cơ sở 1",
                )
            )

            client = PaluzzCentralClient(
                centralConfigProvider = centralCfgRef::get,
                centralConfigUpdater = { fn -> centralCfgRef.updateAndGet(fn) },
                configRepository = cfgRepo,
                attendanceEngine = engine,
                loginUseCase = loginUc,
                readDeviceUsersUseCase = ReadDeviceUsersUseCase(gateway, memberRepo, cfgRepo),
                deleteDeviceUsersUseCase = DeleteDeviceUsersUseCase(gateway),
                appUpdateCoordinator = updCoord,
                screenGatewayProvider = { fakeScreen },
                webConsoleProxyHandler = { _, path, _, _ ->
                    if (path == "/api/status") {
                        WebHttpResponse(200, "application/json; charset=utf-8", """{"ok":true,"tunneled":true,"mode":"${cfgRepo.getConfig().mode.code}"}""")
                    } else {
                        WebHttpResponse(200, "application/json; charset=utf-8", """{"ok":true}""")
                    }
                },
                dashboardHtmlProvider = { "<!doctype html><html><head><title>Paluzz Console</title></head><body>OK</body></html>" },
                lanIpProvider = { "192.168.1.88" },
                appVersionProvider = { "3.6.1" },
                deviceModelProvider = { "Android TV Box X96" },
                enableUdpLanBeaconDiscovery = false,
                allowLoopbackForTest = true,
            )
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setAccessibilityEnabledState(true)
            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setDefaultHomeLauncherState(true)
            client.start()

            waitUntil(timeoutMs = 8_000L) { client.state.value.connected }
            assertEquals("WEBSOCKET", client.state.value.transportMode)
            assertTrue("Client phải nhận nhịp Heartbeat thích ứng từ Server (12s..48s)", client.getRecommendedHeartbeatMs() in 12_000L..48_000L)
            val fullHelloObj = client.buildSyncPayloadJson("hello", forceFullLogs = true)
            assertTrue("Gói hello phải đính kèm mảng logs", fullHelloObj.getJSONObject("status").has("logs"))
            val deltaSyncObj = client.buildSyncPayloadJson("sync", forceFullLogs = false)
            org.junit.Assert.assertFalse("Gói sync kế tiếp khi chưa có log mới phải lược mảng logs", deltaSyncObj.getJSONObject("status").has("logs"))

            // Đăng nhập Admin vào Server Trung Tâm
            val loginResp = JSONObject(
                httpPostJson("http://127.0.0.1:$freePort/api/auth/login", """{"username":"admin","password":"admin123"}""").second
            )
            assertTrue(loginResp.optBoolean("ok"))
            val adminToken = loginResp.getString("token")

            // 1. Kiểm tra phân loại PALUZZ_BOX trên Server Trung Tâm
            val overview = JSONObject(httpGet("http://127.0.0.1:$freePort/api/admin/overview", adminToken).second)
            assertEquals(1, overview.getJSONObject("summary").getInt("paluzzBoxTotal"))
            assertEquals(1, overview.getJSONObject("summary").getInt("paluzzBoxOnline"))
            assertEquals(0, overview.getJSONObject("summary").getInt("tvBoxTotal"))
            val devJson = overview.getJSONArray("devices").getJSONObject(0)
            assertEquals("PALUZZ_BOX", devJson.getString("deviceCategory"))
            assertEquals("686-246", devJson.getString("pairingCode"))

            // 2. Đẩy Desired-State từ xa: đổi chế độ sang DIEMDANH + đăng nhập tài khoản trường
            val cfgPush = JSONObject(
                httpPostJson(
                    "http://127.0.0.1:$freePort/api/admin/devices/paluzz_e2etest01/config",
                    JSONObject()
                        .put("schoolGroup", "Trường TH Đông Hưng")
                        .put("deviceName", "Box Cổng Chính Đông Hưng")
                        .put("appMode", "DIEMDANH")
                        .put("username", "donghung_admin")
                        .put("password", "secret123")
                        .put("connectNow", true)
                        .toString(),
                    adminToken,
                ).second
            )
            assertTrue(cfgPush.optBoolean("ok"))
            waitUntil(timeoutMs = 6_000L) {
                cfgRepo.getConfig().mode == AppMode.DIEM_DANH &&
                    cfgRepo.getConfig().isLoggedIn &&
                    centralCfgRef.get().appliedRevision == 1
            }
            assertEquals("Trường TH Đông Hưng", cfgRepo.getConfig().orgName)

            // 3. Gửi lệnh chạm màn hình TV từ xa & thêm máy Hikvision từ xa
            val tapCmd = JSONObject(
                httpPostJson(
                    "http://127.0.0.1:$freePort/api/admin/devices/paluzz_e2etest01/command",
                    """{"commandType":"chamcong","payload":{"action":"tap","payload":{"nx":0.25,"ny":0.75}}}""",
                    adminToken,
                ).second
            )
            assertTrue(tapCmd.optBoolean("ok"))
            assertEquals(0.25f, lastTappedCoord.get()?.first ?: -1f, 0.01f)

            val addHikCmd = JSONObject(
                httpPostJson(
                    "http://127.0.0.1:$freePort/api/admin/devices/paluzz_e2etest01/command",
                    """{"commandType":"chamcong","payload":{"action":"add_terminal","payload":{"protocol":"HIKVISION","ip":"192.168.1.64","port":80,"name":"Cổng Khuôn Mặt","accessPassword":"hikpass"}}}""",
                    adminToken,
                ).second
            )
            assertTrue(addHikCmd.optBoolean("ok"))
            assertTrue(cfgRepo.getConfig().devices.any { it.ip == "192.168.1.64" && it.isHikvision })

            // 3b. Kiểm chứng bộ lệnh thống nhất CMIS (/api/devices/:key/commands): tap, relogin, home, check_update, reboot_device, reset_peripherals
            for (cmisAct in listOf(
                """{"action":"tap","x":0.6,"y":0.4}""",
                """{"action":"relogin"}""",
                """{"action":"home"}""",
                """{"action":"check_update"}""",
                """{"action":"reboot_device"}""",
            )) {
                val cmisRes = JSONObject(
                    httpPostJson(
                        "http://127.0.0.1:$freePort/api/devices/paluzz_e2etest01/commands",
                        cmisAct,
                        adminToken,
                    ).second
                )
                assertTrue("CMIS command $cmisAct phải trả ok=true", cmisRes.optBoolean("ok"))
                assertEquals("done", cmisRes.getJSONObject("command").getString("status"))
            }
            assertEquals(0.6f, lastTappedCoord.get()?.first ?: -1f, 0.01f)

            // Kiểm chứng lệnh reset_peripherals và helper buildFactoryResetPreservingCentralConfig
            val periphCmd = JSONObject(
                httpPostJson(
                    "http://127.0.0.1:$freePort/api/admin/devices/paluzz_e2etest01/command",
                    """{"commandType":"reset_peripherals","payload":{}}""",
                    adminToken,
                ).second
            )
            assertTrue(periphCmd.optBoolean("ok"))
            val resetSnap = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.buildFactoryResetPreservingCentralConfig(cfgRepo.getConfig())
            assertTrue(!resetSnap.isLoggedIn && resetSnap.devices.isEmpty() && resetSnap.autoStartOnBoot && resetSnap.autoStartRunning)

            // 4. Kiểm tra đường hầm WebSocket Reverse-Proxy (/remote-console/paluzz_e2etest01/)
            val (htmlCode, tunneledHtml) = httpGet("http://127.0.0.1:$freePort/remote-console/paluzz_e2etest01/", adminToken)
            assertEquals(200, htmlCode)
            assertTrue(tunneledHtml.contains("Paluzz Console"))
            assertTrue("Phải tiêm bridge rewrite /remote-console/", tunneledHtml.contains("/remote-console/paluzz_e2etest01"))

            val (apiCode, tunneledStatus) = httpGet("http://127.0.0.1:$freePort/remote-console/paluzz_e2etest01/api/status", adminToken)
            assertEquals(200, apiCode)
            val tunneledJson = JSONObject(tunneledStatus)
            assertTrue(tunneledJson.getBoolean("tunneled"))
            assertEquals("DIEMDANH", tunneledJson.getString("mode"))

            // 5. Đánh sập đột ngột Server Trung Tâm -> Box vẫn hoạt động độc lập, bật lại Server tự nối lại!
            serverProc.destroyForcibly()
            serverProc.waitFor(5, TimeUnit.SECONDS)
            waitUntil(timeoutMs = 5_000L) { !client.state.value.connected }

            // Khởi động lại Server trên cùng cổng và thư mục dữ liệu
            serverProc = spawnCentralServer()
            waitUntil(timeoutMs = 10_000L) { client.state.value.connected }
            assertTrue("Box phải tự động kết nối lại ngay khi Server sống lại", client.state.value.connected)
        } finally {
            runCatching { client?.stop() }
            runCatching { engine?.disconnectAllAndStop() }
            runCatching {
                serverProc?.destroy()
                if (serverProc?.waitFor(3, TimeUnit.SECONDS) == false) {
                    serverProc.destroyForcibly()
                    serverProc.waitFor(2, TimeUnit.SECONDS)
                }
            }
            runCatching { tempDataDir.deleteRecursively() }
        }
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(80L)
        }
        assertTrue("Hết thời gian chờ điều kiện (${timeoutMs}ms)", predicate())
    }

    private fun httpGet(urlStr: String, bearerToken: String? = null): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 4_000
            readTimeout = 8_000
            if (!bearerToken.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(urlStr: String, jsonBody: String, bearerToken: String? = null): Pair<Int, String> {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4_000
            readTimeout = 8_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!bearerToken.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
            setFixedLengthStreamingMode(bytes.size)
        }
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private class InMemoryConfigRepo(initial: AppConfig) : ConfigRepository {
        private val byMode = mutableMapOf(initial.mode to initial)
        private val flow = MutableStateFlow(initial)
        override val configFlow: StateFlow<AppConfig> = flow
        override fun getConfig(): AppConfig = flow.value
        override fun getBranding(): BrandingConfig = BrandingConfig.forMode(flow.value.mode)
        override suspend fun saveConfig(config: AppConfig) {
            byMode[config.mode] = config
            flow.value = config
        }
        override suspend fun switchMode(targetMode: AppMode): AppConfig {
            val prevDevs = flow.value.devices
            val base = byMode[targetMode] ?: AppConfig(mode = targetMode, apiDomain = BrandingConfig.forMode(targetMode).defaultApiDomain)
            val next = if (base.devices.isEmpty() && prevDevs.isNotEmpty()) base.copy(devices = prevDevs) else base
            byMode[targetMode] = next
            flow.value = next
            return next
        }
        override suspend fun upsertSavedAccount(account: SavedAccount) {
            val cur = flow.value
            saveConfig(cur.copy(savedAccounts = listOf(account) + cur.savedAccounts.filterNot { it.username == account.username }))
        }
        override suspend fun removeSavedAccount(username: String) = Unit
        override suspend fun updateDevices(devices: List<DeviceConfig>) = saveConfig(flow.value.copy(devices = devices))
        override suspend fun setAutoStartRunning(running: Boolean) = saveConfig(flow.value.copy(autoStartRunning = running))
        override suspend fun clearActiveCredentials() = Unit
    }

    private class SimpleFakeGateway : FkDeviceGateway {
        override suspend fun connect(machineNo: Int, ip: String, port: Int, timeoutMs: Int, netPassword: Int, license: Int, useUdp: Boolean) =
            FkResult.ok(FkConnectionInfo(1, ip, port, machineNo, FkFirmwareProfile.CIF11_1, "TCP", 1024))
        override suspend fun disconnect(handle: Int) = Unit
        override suspend fun disconnectAll() = Unit
        override suspend fun enableDevice(handle: Int, enable: Boolean) = FkResult.ok(Unit)
        override suspend fun loadGeneralLogData(handle: Int, readMark: Boolean) = FkResult.fail<List<AttendanceLog>>(FkErrorCode.ERR_LOG_END)
        override suspend fun emptyGeneralLogData(handle: Int) = FkResult.ok(Unit)
        override suspend fun readAllUserIds(handle: Int) = FkResult.ok(emptyList<FkUserCredential>())
        override suspend fun putCardEnrollData(handle: Int, enrollNumber: Int, cardNumber: Int, privilege: Int) = FkResult.ok(Unit)
        override suspend fun saveEnrollData(handle: Int) = FkResult.ok(Unit)
        override suspend fun deleteEnrollData(handle: Int, enrollNumber: Int, backupNumber: Int) = FkResult.ok(Unit)
        override suspend fun getUserName(handle: Int, enrollNumber: Int) = FkResult.ok("")
        override suspend fun setUserName(handle: Int, enrollNumber: Int, name: String) = FkResult.ok(Unit)
        override fun getConnectionInfo(handle: Int) = FkConnectionInfo(handle, "192.168.1.201", 5005, 1, FkFirmwareProfile.CIF11_1, "TCP", 1024)
    }
}
