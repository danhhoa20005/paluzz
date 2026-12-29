package com.edusing.chamcongtvbox.service.web

import android.content.Context
import com.edusing.chamcongtvbox.BuildConfig
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.usecase.DeleteDeviceUsersUseCase
import com.edusing.chamcongtvbox.domain.usecase.LoginUseCase
import com.edusing.chamcongtvbox.domain.usecase.ReadDeviceUsersUseCase
import com.edusing.chamcongtvbox.service.AppUpdateCoordinator
import com.edusing.chamcongtvbox.service.AttendanceEngine
import com.edusing.chamcongtvbox.service.central.PaluzzCentralClient
import org.json.JSONArray
import org.json.JSONObject

internal data class WebHttpResponse(
    val statusCode: Int,
    val contentType: String,
    val body: String,
    val binaryBody: ByteArray? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
)

/** Bộ xử lý REST API JSON/Binary đầy đủ cho Web quản trị LAN (`http://<host>.local:8080`). */
internal class WebConsoleApiHandler(
    private val context: Context,
    private val configRepository: ConfigRepository,
    private val attendanceEngine: AttendanceEngine,
    private val loginUseCase: LoginUseCase,
    private val readDeviceUsersUseCase: ReadDeviceUsersUseCase,
    private val deleteDeviceUsersUseCase: DeleteDeviceUsersUseCase,
    private val appUpdateCoordinator: AppUpdateCoordinator,
    private val hikHandler: WebConsoleHikvisionHandler? = null,
    private val backupAlertHelper: WebConsoleBackupAlertHelper? = null,
    private val startupMembersHelper: WebConsoleStartupAndMembersHelper? = null,
    private val screenHandler: WebConsoleScreenHandler? = null,
    private val fullFeatureHelper: WebConsoleFullFeatureHelper? = null,
    private val centralClient: PaluzzCentralClient? = null,
    private val activePortProvider: () -> Int = { 8080 },
    private val onLocalHostChanged: () -> Unit = {},
    private val auth: WebConsoleAuth = WebConsoleAuth(persistentSalt = WebConsoleAuth.loadOrCreateDeviceSalt(context)),
    private val startedAtMs: Long = System.currentTimeMillis(),
) {
    /** Phục vụ đường hầm Reverse-Proxy từ Server Trung Tâm (Admin đã xác thực trên Server Trung Tâm). */
    suspend fun handleTrustedCentralRequest(
        method: String,
        path: String,
        query: String = "",
        rawBody: String = "",
    ): WebHttpResponse {
        val authCfg = configRepository.getConfig()
        if (path == "/api/auth-check" && method == "GET") {
            val stSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context.applicationContext)
            val a11yNow = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context.applicationContext)
            val homeNow = com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(context.applicationContext)
            val itemsArr = org.json.JSONArray().apply {
                stSnap.mandatoryItems.forEach { it ->
                    put(
                        JSONObject()
                            .put("type", it.type.name)
                            .put("title", it.title)
                            .put("granted", it.granted)
                            .put("required", it.required)
                    )
                }
            }
            val body = JSONObject()
                .put("authenticated", true)
                .put("needsInitialSetup", !authCfg.isLoggedIn && authCfg.password.isBlank())
                .put("orgName", authCfg.orgName.ifBlank { authCfg.username })
                .put("mode", authCfg.mode.shortLabel)
                .put("accessibilityEnabled", a11yNow)
                .put("isDefaultHomeLauncher", homeNow)
                .put("systemHomeOsEnabled", homeNow)
                .put("allMandatoryGranted", stSnap.allMandatoryGranted)
                .put("grantedMandatoryCount", stSnap.grantedMandatoryCount)
                .put("totalMandatoryCount", stSnap.totalMandatoryCount)
                .put("items", itemsArr)
                .toString()
            return jsonOk(body)
        }
        if (path == "/api/console-login" && method == "POST") {
            return jsonOk(JSONObject().put("ok", true).put("token", auth.issuePersistentToken(authCfg.password, authCfg.isLoggedIn)).toString())
        }
        return dispatchAuthed(method, path, query, rawBody)
    }

    fun isWebSocketAuthorized(token: String?, query: String = ""): Boolean {
        val effectiveToken = token?.takeIf { it.isNotBlank() } ?: WebConsoleHikvisionHandler.parseQuery(query)["token"]
        if (effectiveToken == "central_proxy_trusted") return false // chỉ chấp nhận qua handleTrustedCentralRequest
        val authCfg = configRepository.getConfig()
        return auth.isTokenValid(effectiveToken, authCfg.password, authCfg.isLoggedIn)
    }

    fun buildLiveStatusJson(): JSONObject =
        WebConsoleStatusSerializer.buildStatusJson(
            context,
            configRepository.getConfig(),
            attendanceEngine.state.value,
            appUpdateCoordinator.state.value,
            attendanceEngine.currentServerTimeMillis(),
            startedAtMs,
            centralClient?.state?.value,
        )

    suspend fun handleAuthedWsRpc(method: String, path: String, query: String = "", rawBody: String = ""): WebHttpResponse =
        dispatchAuthed(method, path, query, rawBody)

    fun buildLanIdentityJson(): JSONObject {
        val cfg = configRepository.getConfig()
        val snap = attendanceEngine.state.value
        val centralSnap = centralClient?.state?.value
        val lanIp = LocalWebConsoleServer.detectLanIpv4()
        val resolvedPort = activePortProvider().takeIf { it in 1..65535 }
            ?: runCatching { java.net.URI(snap.webConsoleUrl).port.takeIf { it in 1..65535 } }.getOrNull()
            ?: 8080
        val devId = centralSnap?.deviceId?.takeIf { it.isNotBlank() }
            ?: "paluzz-${cfg.safeLocalHostName}"
        val devName = centralSnap?.boxName?.takeIf { it.isNotBlank() }
            ?: cfg.orgName.ifBlank { cfg.username }.ifBlank { "TV Box Chấm Công" }
        val groupName = centralSnap?.groupName.orEmpty()
        val hwIdentity = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getFast(context.applicationContext)
        val assignedSid = centralSnap?.shortId?.takeIf { it.isNotBlank() }
            ?: com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getAssignedShortId(context.applicationContext)
        val identityHosts = BoxLocalhostIdentity.buildIdentityHosts(
            shortId = assignedSid,
            boxName = centralSnap?.boxName.orEmpty(),
            orgOrGroup = groupName.ifBlank { cfg.orgName.ifBlank { cfg.username } },
            hwBoxId = hwIdentity.hwBoxId,
            configuredHost = cfg.safeLocalHostName,
        )
        val primaryUniqueHost = identityHosts.firstOrNull().orEmpty().ifBlank { "${cfg.safeLocalHostName}.local" }
        return JSONObject()
            .put("ok", true)
            .put("app", "Paluzz")
            .put("appType", "PALUZZ")
            .put("softwareKey", "PALUZZ_${cfg.mode.code}")
            .put("softwareLabel", "Paluzz Chấm Công • ${cfg.mode.shortLabel}")
            .put("protocol", 2)
            .put("deviceId", devId)
            .put("shortId", assignedSid)
            .put("hwBoxId", hwIdentity.hwBoxId)
            .put("deviceName", devName)
            .put("schoolGroup", groupName)
            .put("ip", lanIp)
            .put("port", resolvedPort)
            .put("uniqueHostname", primaryUniqueHost)
            .put("transport", if (snap.hasLanOrWifi) "LAN" else "NONE")
            .put("internetConnected", snap.internetStatus.name == "ONLINE")
            .put("currentScreen", if (snap.isRunning) "ATTENDANCE_24_7" else "ATTENDANCE_STOPPED")
            .put("loginState", if (cfg.isLoggedIn) "LOGGED_IN" else "IDLE")
            .put("loggedInUser", cfg.username)
            .put("targetUrl", "https://${cfg.apiDomain}")
            .put("mode", cfg.mode.code)
            .put("modeLabel", cfg.mode.shortLabel)
            .put("attendanceRunning", snap.isRunning)
            .put("terminalsConnected", snap.connectedCount)
            .put("terminalsTotal", snap.totalDeviceCount)
            .put("totalCheckInsToday", snap.totalCheckInsToday)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("uptimeSeconds", ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L))
            .put("osUptimeSeconds", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.readOsUptimeSeconds())
            .put("bootId", com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.readKernelBootId())
    }

    suspend fun handle(
        method: String,
        path: String,
        query: String = "",
        token: String?,
        rawBody: String,
        remoteIp: String = "",
    ): WebHttpResponse {
        if (path == "/api/lan/identity" && method == "GET") {
            return jsonOk(buildLanIdentityJson().toString())
        }
        val effectiveToken = token?.takeIf { it.isNotBlank() } ?: WebConsoleHikvisionHandler.parseQuery(query)["token"]
        if (path == "/api/console-login" && method == "POST") return handleConsoleLogin(rawBody, remoteIp)
        val authCfg = configRepository.getConfig()
        val isAuthed = auth.isTokenValid(effectiveToken, authCfg.password, authCfg.isLoggedIn)
        if (path == "/api/auth-check" && method == "GET") {
            val stSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context.applicationContext)
            val a11yNow = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context.applicationContext)
            val homeNow = com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(context.applicationContext)
            val itemsArr = org.json.JSONArray().apply {
                stSnap.mandatoryItems.forEach { it ->
                    put(
                        JSONObject()
                            .put("type", it.type.name)
                            .put("title", it.title)
                            .put("granted", it.granted)
                            .put("required", it.required)
                    )
                }
            }
            val body = JSONObject()
                .put("authenticated", isAuthed && stSnap.allMandatoryGranted)
                .put("needsInitialSetup", !authCfg.isLoggedIn && authCfg.password.isBlank())
                .put("orgName", authCfg.orgName.ifBlank { authCfg.username })
                .put("mode", authCfg.mode.shortLabel)
                .put("accessibilityEnabled", a11yNow)
                .put("isDefaultHomeLauncher", homeNow)
                .put("systemHomeOsEnabled", homeNow)
                .put("allMandatoryGranted", stSnap.allMandatoryGranted)
                .put("grantedMandatoryCount", stSnap.grantedMandatoryCount)
                .put("totalMandatoryCount", stSnap.totalMandatoryCount)
                .put("items", itemsArr)
                .toString()
            return jsonOk(body)
        }
        if (!isAuthed) return WebHttpResponse(401, JSON_TYPE, """{"ok":false,"error":"Chưa đăng nhập quản trị"}""")
        return dispatchAuthed(method, path, query, rawBody)
    }

    private suspend fun dispatchAuthed(method: String, path: String, query: String, rawBody: String): WebHttpResponse {
        return try {
            if (path == "/api/auth/login-saved" && method == "POST") {
                val permSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context.applicationContext)
                if (!permSnap.allMandatoryGranted) {
                    return jsonBad("Chưa bật hết ${permSnap.grantedMandatoryCount}/${permSnap.totalMandatoryCount} yêu cầu hệ thống trên TV Box — phải bật hết mới cho phép đăng nhập!")
                }
            }
            if (path.startsWith("/api/screen/") && screenHandler != null) return screenHandler.handle(method, path, query, rawBody)
            fullFeatureHelper?.handle(method, path, query, rawBody)?.let { return it }
            startupMembersHelper?.handle(method, path, rawBody)?.let { return it }
            backupAlertHelper?.handle(method, path, query, rawBody)?.let { return it }
            if (path.startsWith("/api/hikvision/") && hikHandler != null) return hikHandler.handle(method, path, query, rawBody)
            when {
                path == "/api/status" && method == "GET" -> jsonOk(
                    WebConsoleStatusSerializer.buildStatusJson(
                        context, configRepository.getConfig(), attendanceEngine.state.value,
                        appUpdateCoordinator.state.value, attendanceEngine.currentServerTimeMillis(), startedAtMs,
                        centralClient?.state?.value,
                    ).toString()
                )
                path == "/api/central/config" && method == "POST" -> handleUpdateCentralConfig(rawBody)
                path == "/api/attendance/start" && method == "POST" -> {
                    val ok = attendanceEngine.startAttendance()
                    jsonOk(JSONObject().put("ok", ok).put("message", if (ok) "Đã bật chờ quét 24/7" else "Chưa kết nối được máy chấm công").toString())
                }
                path == "/api/attendance/stop" && method == "POST" -> {
                    attendanceEngine.stopAttendance()
                    jsonOk("""{"ok":true,"message":"Đã tạm dừng chấm công"}""")
                }
                path == "/api/devices/discover" && method == "POST" -> {
                    val stopReq = runCatching { JSONObject(rawBody).optBoolean("stop", false) }.getOrDefault(false)
                    if (stopReq || attendanceEngine.state.value.isDiscovering) {
                        attendanceEngine.stopDiscovery()
                        jsonOk("""{"ok":true,"message":"Đã dừng quét máy chấm công trong mạng LAN"}""")
                    } else {
                        attendanceEngine.discoverDevicesInLan(autoResumeIfConfigured = true)
                        jsonOk("""{"ok":true,"message":"Đã hoàn tất quét máy chấm công trong mạng LAN"}""")
                    }
                }
                path == "/api/devices/stop-discover" && method == "POST" -> {
                    attendanceEngine.stopDiscovery()
                    jsonOk("""{"ok":true,"message":"Đã dừng quét máy chấm công ngay lập tức"}""")
                }
                path == "/api/devices/connect-all" && method == "POST" -> {
                    attendanceEngine.connectAllDevices(autoResumeIfConfigured = true)
                    jsonOk("""{"ok":true,"message":"Đã chạy kết nối lại toàn bộ máy"}""")
                }
                path == "/api/devices/add" && method == "POST" -> handleAddDevice(rawBody)
                path == "/api/devices/reconnect" && method == "POST" -> {
                    val key = JSONObject(rawBody).optString("key", "")
                    if (key.isBlank()) return jsonBad("Thiếu mã máy")
                    attendanceEngine.reconnectDevice(key)
                    jsonOk("""{"ok":true,"message":"Đã gửi lệnh nối lại máy"}""")
                }
                path == "/api/devices/remove" && method == "POST" -> {
                    val key = JSONObject(rawBody).optString("key", "")
                    if (key.isBlank()) return jsonBad("Thiếu mã máy")
                    attendanceEngine.removeDevice(key)
                    jsonOk("""{"ok":true,"message":"Đã xoá máy khỏi danh sách"}""")
                }
                path == "/api/autopush/run" && method == "POST" -> {
                    val ok = attendanceEngine.triggerAutoPushNow()
                    jsonOk(JSONObject().put("ok", ok).put("message", if (ok) "Đã đồng bộ nhân sự thành công" else "Chưa đẩy được — kiểm tra máy & mạng").toString())
                }
                path == "/api/autopush/schedule" && method == "POST" -> handleUpdateSchedule(rawBody)
                path == "/api/settings/tech" && method == "POST" -> handleUpdateTechSettings(rawBody)
                path == "/api/diagnostics/test-server" && method == "POST" -> {
                    val msg = loginUseCase.testServerConnection()
                    jsonOk(JSONObject().put("ok", msg.startsWith("Kết nối OK")).put("message", msg).toString())
                }
                path == "/api/device-users/list" && method == "POST" -> handleReadDeviceUsers(rawBody)
                path == "/api/device-users/delete" && method == "POST" -> handleDeleteDeviceUser(rawBody)
                path == "/api/update/check" && method == "POST" -> {
                    val s = appUpdateCoordinator.checkNow()
                    jsonOk(JSONObject().put("ok", s.errorMessage == null).put("message", s.errorMessage ?: s.statusMessage.ifBlank { "Đã kiểm tra xong." }).toString())
                }
                path == "/api/update/install" && method == "POST" -> {
                    val (ok, msg) = appUpdateCoordinator.downloadAndInstallNow(allowInteractiveFallback = true)
                    jsonOk(JSONObject().put("ok", ok).put("message", msg).toString())
                }
                path == "/api/mode" && method == "POST" -> handleSwitchMode(rawBody)
                path == "/api/auth/login" && method == "POST" -> handleRemoteAccountLogin(rawBody)
                else -> WebHttpResponse(404, JSON_TYPE, """{"ok":false,"error":"Không tìm thấy API"}""")
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            jsonBad(t.message ?: "Dữ liệu không hợp lệ")
        }
    }

    private fun handleConsoleLogin(rawBody: String, remoteIp: String = ""): WebHttpResponse {
        val permSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context.applicationContext)
        if (!permSnap.allMandatoryGranted) {
            return WebHttpResponse(
                403,
                JSON_TYPE,
                JSONObject()
                    .put("ok", false)
                    .put("error", "Chưa bật hết ${permSnap.grantedMandatoryCount}/${permSnap.totalMandatoryCount} yêu cầu hệ thống trên màn hình TV Box — phải bật hết mới cho phép đăng nhập!")
                    .toString()
            )
        }
        val remainSec = auth.checkIpLockoutRemainingSec(remoteIp)
        if (remainSec > 0L) {
            val mins = ((remainSec + 59L) / 60L).coerceAtLeast(1L)
            return WebHttpResponse(429, JSON_TYPE, JSONObject().put("ok", false).put("error", "Nhập sai mật khẩu quá 8 lần — tạm khóa IP $mins phút.").toString())
        }
        val json = runCatching { JSONObject(rawBody) }.getOrElse { return jsonBad("Thiếu mật khẩu") }
        val cfg = configRepository.getConfig()
        val inputPw = json.optString("password", "")
        if (!auth.verifyPassword(inputPw, cfg.password, cfg.isLoggedIn)) {
            if (inputPw.isNotBlank()) auth.recordLoginAttempt(remoteIp, false)
            return WebHttpResponse(401, JSON_TYPE, """{"ok":false,"error":"Sai mật khẩu quản trị"}""")
        }
        auth.recordLoginAttempt(remoteIp, true)
        return jsonOk(JSONObject().put("ok", true).put("token", auth.issuePersistentToken(cfg.password, cfg.isLoggedIn)).toString())
    }

    private suspend fun handleAddDevice(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody); val rawIp = j.optString("ip", "").trim()
        val ip = rawIp.substringAfter("://", rawIp).substringBefore('/').substringBefore('#').substringBefore('?').substringBefore(':').trim()
        if (ip.isBlank()) return jsonBad("Vui lòng nhập địa chỉ IP máy chấm công")
        val cfg = configRepository.getConfig()
        val proto = DeviceProtocol.fromCode(j.optString("protocol", "FK"))
        val portNum = j.optInt("port", if (proto == DeviceProtocol.HIKVISION_ISAPI) DeviceConfig.DEFAULT_HIK_PORT else cfg.defaultPort).coerceIn(1, 65535)
        val useHttps = j.optBoolean("useHttps", false) || portNum == DeviceConfig.DEFAULT_HIK_HTTPS_PORT || rawIp.startsWith("https://", true)
        val accessPass = j.optString("accessPassword", "").ifBlank { if (proto == DeviceProtocol.HIKVISION_ISAPI) cfg.resolvedHikPassword else "" }
        if (proto == DeviceProtocol.HIKVISION_ISAPI && accessPass.isBlank()) return jsonBad("Thiếu mật khẩu thiết bị Hikvision")
        val dev = DeviceConfig(
            ip = ip, port = portNum, machineNo = j.optInt("machineNo", cfg.defaultMachineNo).coerceAtLeast(1),
            name = j.optString("name", "").trim(), password = cfg.defaultPassword, license = cfg.defaultLicense,
            useUdp = cfg.udpMode, protocol = proto, useHttps = useHttps, accessPassword = accessPass,
            username = j.optString("username", "").trim().ifBlank { cfg.resolvedHikUsername },
        )
        val added = attendanceEngine.addAndConnectDevice(dev)
        val msg = if (added) "Đã thêm và kết nối ${proto.shortLabel} $ip:${dev.port}" else "Máy $ip:${dev.port} đã tồn tại"
        return jsonOk(JSONObject().put("ok", added).put("message", msg).toString())
    }

    private suspend fun handleUpdateSchedule(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody); val cur = configRepository.getConfig()
        configRepository.saveConfig(
            cur.copy(
                autoPushEnabled = j.optBoolean("enabled", cur.autoPushEnabled),
                autoPushCustomEnabled = j.optBoolean("customEnabled", cur.autoPushCustomEnabled),
                autoPushCustomHour = j.optInt("customHour", cur.autoPushCustomHour).coerceIn(0, 23),
                autoPushCustomMinute = j.optInt("customMinute", cur.autoPushCustomMinute).coerceIn(0, 59),
            )
        )
        attendanceEngine.notifyAutoPushScheduleChanged()
        return jsonOk("""{"ok":true,"message":"Đã lưu lịch tự động đẩy nhân sự"}""")
    }

    private suspend fun handleUpdateTechSettings(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody); val cur = configRepository.getConfig()
        val newHost = AppConfig.sanitizeLocalHost(j.optString("localHostName", cur.safeLocalHostName))
        val rawRepoIn = j.optString("updateRepoSlug", "").trim()
        val newRepo = if (rawRepoIn.isNotEmpty()) AppConfig.sanitizeRepoSlug(rawRepoIn) else cur.safeUpdateRepoSlug
        val newDomain = j.optString("apiDomain", cur.apiDomain).trim().ifBlank { cur.apiDomain }
        configRepository.saveConfig(
            cur.copy(
                apiDomain = newDomain,
                localHostName = newHost,
                pollIntervalMs = j.optLong("pollIntervalSec", cur.pollIntervalMs / 1000L).coerceIn(3L, 60L) * 1000L,
                dedupSeconds = j.optLong("dedupSeconds", cur.dedupSeconds).coerceIn(0L, 3600L),
                udpMode = j.optBoolean("udpMode", cur.udpMode),
                defaultPort = j.optInt("defaultPort", cur.defaultPort).coerceIn(1, 65535),
                defaultMachineNo = j.optInt("defaultMachineNo", cur.defaultMachineNo).coerceIn(1, 255),
                defaultPassword = j.optInt("defaultPassword", cur.defaultPassword).coerceAtLeast(0),
                defaultLicense = j.optInt("defaultLicense", cur.defaultLicense).coerceAtLeast(0),
                heartbeatIntervalMs = j.optLong("heartbeatIntervalSec", cur.heartbeatIntervalMs / 1000L).coerceIn(10L, 600L) * 1000L,
                connectTimeoutMs = j.optInt("connectTimeoutMs", cur.connectTimeoutMs).coerceIn(1500, 30_000),
                maxDeviceNameBytes = j.optInt("maxDeviceNameBytes", cur.maxDeviceNameBytes).coerceIn(8, 32),
                autoStartOnBoot = j.optBoolean("autoStartOnBoot", cur.autoStartOnBoot),
                autoStartRunning = j.optBoolean("autoStartRunning", cur.autoStartRunning),
                voiceGreetingEnabled = j.optBoolean("voiceGreetingEnabled", cur.voiceGreetingEnabled),
                autoUpdateEnabled = j.optBoolean("autoUpdateEnabled", cur.autoUpdateEnabled),
                updateRepoSlug = newRepo,
            )
        )
        if (newHost != cur.safeLocalHostName) onLocalHostChanged()
        return jsonOk(JSONObject().put("ok", true).put("message", "Đã lưu cấu hình • http://$newHost.local:8080").toString())
    }

    private suspend fun handleReadDeviceUsers(rawBody: String): WebHttpResponse {
        val key = JSONObject(rawBody).optString("key", "")
        val target = attendanceEngine.getConnectedHandles().firstOrNull { it.device.key == key } ?: return jsonBad("Máy chấm công chưa kết nối")
        val users = attendanceEngine.withDeviceIoLock { readDeviceUsersUseCase(target.handle, target.device) }
            .getOrElse { return jsonBad(it.message ?: "Không đọc được danh sách người dùng") }
        val arr = JSONArray().apply {
            users.forEach { u ->
                put(JSONObject().put("enrollNumber", u.enrollNumber).put("employeeNo", u.displayCardId)
                    .put("deviceName", u.deviceName).put("fullName", u.serverFullName.orEmpty())
                    .put("className", u.className.orEmpty()).put("faceCount", u.faceCount).put("cardCount", u.cardCount))
            }
        }
        return jsonOk(JSONObject().put("ok", true).put("isHikvision", target.device.isHikvision).put("users", arr).toString())
    }

    private suspend fun handleDeleteDeviceUser(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody); val key = j.optString("key", "")
        val empNo = j.optString("employeeNo", "").trim()
        val enrollNo = j.optInt("enrollNumber", -1)
        if (key.isBlank() || (empNo.isBlank() && enrollNo < 0)) return jsonBad("Thiếu mã máy hoặc mã thẻ")
        val target = attendanceEngine.getConnectedHandles().firstOrNull { it.device.key == key } ?: return jsonBad("Máy chấm công chưa kết nối")
        val res = attendanceEngine.withDeviceIoLock {
            if (target.device.isHikvision && empNo.isNotBlank()) deleteDeviceUsersUseCase.deleteEmployeeNos(target.device, listOf(empNo))
            else deleteDeviceUsersUseCase(target.handle, listOf(enrollNo))
        }
        val deleted = res.getOrElse { return jsonBad(it.message ?: "Xoá người dùng thất bại") }
        val label = empNo.ifBlank { enrollNo.toString() }
        return jsonOk(JSONObject().put("ok", deleted > 0).put("message", if (deleted > 0) "Đã xoá mã $label khỏi máy" else "Không tìm thấy mã $label").toString())
    }

    private suspend fun handleSwitchMode(rawBody: String): WebHttpResponse {
        val target = AppMode.fromCode(JSONObject(rawBody).optString("mode", ""))
        val next = attendanceEngine.switchAppMode(target)
        if (next.isLoggedIn) attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
        return jsonOk(JSONObject().put("ok", true).put("message", "Đã chuyển chế độ ${target.shortLabel}").toString())
    }

    private suspend fun handleRemoteAccountLogin(rawBody: String): WebHttpResponse {
        val permSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context.applicationContext)
        if (!permSnap.allMandatoryGranted) {
            return jsonBad("Chưa bật hết ${permSnap.grantedMandatoryCount}/${permSnap.totalMandatoryCount} yêu cầu hệ thống trên TV Box — phải bật hết mới cho phép đăng nhập!")
        }
        val j = JSONObject(rawBody)
        val user = j.optString("username", "").trim(); val pass = j.optString("password", "")
        val domain = j.optString("apiDomain", "").trim().ifBlank { null }
        val res = loginUseCase(user, pass, rememberAccount = true, customApiDomain = domain)
        if (!res.success) return jsonBad(res.error ?: "Đăng nhập thất bại")
        attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
        return jsonOk(JSONObject().put("ok", true).put("message", "Đã đăng nhập ${res.orgName.ifBlank { user }} & tự kết nối máy").toString())
    }

    private fun handleUpdateCentralConfig(rawBody: String): WebHttpResponse {
        val client = centralClient ?: return jsonBad("Mô-đun Server Trung Tâm chưa khởi chạy")
        val j = runCatching { JSONObject(rawBody) }.getOrDefault(JSONObject())
        val saved = client.updateCentralSettings(
            serverUrl = j.optString("serverUrl", ""),
            boxName = if (j.has("boxName")) j.optString("boxName", "") else null,
            groupName = if (j.has("groupName")) j.optString("groupName", "") else null,
            enrollmentKey = if (j.has("enrollmentKey")) j.optString("enrollmentKey", "") else null,
        )
        val label = if (saved.serverUrl.isNotBlank()) "Đã lưu Server Trung Tâm (${saved.serverUrl})" else "Đã lưu chế độ tự dò Server Trung Tâm trong LAN"
        return jsonOk(JSONObject().put("ok", true).put("message", label).put("serverUrl", saved.serverUrl).toString())
    }

    private fun jsonOk(body: String) = WebHttpResponse(200, JSON_TYPE, body)
    private fun jsonBad(msg: String) = WebHttpResponse(400, JSON_TYPE, JSONObject().put("ok", false).put("error", msg).toString())

    companion object { private const val JSON_TYPE = "application/json; charset=utf-8" }
}
