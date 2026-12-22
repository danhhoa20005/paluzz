package com.edusing.chamcongtvbox.service.web

import com.edusing.chamcongtvbox.BuildConfig
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.usecase.AbbreviateNamesUseCase
import com.edusing.chamcongtvbox.domain.usecase.ClearDeviceLogsUseCase
import com.edusing.chamcongtvbox.domain.usecase.DeleteDeviceUsersUseCase
import com.edusing.chamcongtvbox.domain.usecase.ExportMemberListDocUseCase
import com.edusing.chamcongtvbox.domain.usecase.LoadMembersTreeUseCase
import com.edusing.chamcongtvbox.domain.usecase.LoginUseCase
import com.edusing.chamcongtvbox.domain.usecase.ScanLanDevicesUseCase
import com.edusing.chamcongtvbox.domain.usecase.SuggestFreeIpUseCase
import com.edusing.chamcongtvbox.service.AttendanceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Bộ mở rộng 100% tính năng gốc của ứng dụng Android TV Box lên giao diện Web LAN:
 * - Quét toàn diện mạng LAN (cả máy FK cổng 5005 + Hikvision SADP/ISAPI + đổi dải IP) & gợi ý IP tĩnh trống.
 * - Lưu máy chấm công nâng cao (`verifyFirst = true/false`, thông số FK `machineNo`/`password`/`useUdp`) & xoá bộ nhớ log máy.
 * - Xoá hàng loạt người dùng trên máy chấm công, xem trước tên rút gọn 6 byte & xuất tệp Word (`.doc`) chia theo Lớp/Phòng ban.
 * - Quản lý danh sách Tài khoản đã lưu (đăng nhập nhanh 1 chạm & xoá tài khoản lưu).
 */
internal class WebConsoleFullFeatureHelper(
    private val configRepository: ConfigRepository,
    private val attendanceEngine: AttendanceEngine,
    private val scanLanDevicesUseCase: ScanLanDevicesUseCase,
    private val suggestFreeIpUseCase: SuggestFreeIpUseCase,
    private val clearDeviceLogsUseCase: ClearDeviceLogsUseCase,
    private val deleteDeviceUsersUseCase: DeleteDeviceUsersUseCase,
    private val loadMembersTreeUseCase: LoadMembersTreeUseCase,
    private val exportMemberListDocUseCase: ExportMemberListDocUseCase,
    private val abbreviateNamesUseCase: AbbreviateNamesUseCase,
    private val loginUseCase: LoginUseCase,
) {
    @Volatile
    private var cachedLanBoxPeers: List<JSONObject> = emptyList()

    @Volatile
    private var lastLanBoxScanAtMs: Long = 0L

    suspend fun handle(method: String, path: String, query: String, rawBody: String): WebHttpResponse? = when {
        path == "/api/lan/peers" && method == "GET" -> handleLanBoxPeers(forceScan = false)
        path == "/api/lan/peers/scan" && method == "POST" -> handleLanBoxPeers(forceScan = true)
        path == "/api/lan/scan" && method == "POST" -> handleFullLanScan(rawBody)
        path == "/api/lan/suggest-ip" && method == "POST" -> handleSuggestFreeIp()
        path == "/api/devices/save" && method == "POST" -> handleSaveDeviceAdvanced(rawBody)
        path == "/api/devices/clear-logs" && method == "POST" -> handleClearDeviceLogs(rawBody)
        path == "/api/device-users/delete-batch" && method == "POST" -> handleBatchDeleteUsers(rawBody)
        path == "/api/members/export-word" && method == "GET" -> handleExportWord(WebConsoleHikvisionHandler.parseQuery(query)["targetKey"].orEmpty())
        path == "/api/members/tree" && method == "POST" -> handleMembersTreeWithPreview(rawBody)
        path == "/api/auth/saved-accounts" && method == "GET" -> handleGetSavedAccounts()
        path == "/api/auth/login-saved" && method == "POST" -> handleLoginSavedAccount(rawBody)
        path == "/api/auth/remove-saved" && method == "POST" -> handleRemoveSavedAccount(rawBody)
        else -> null
    }

    private suspend fun handleFullLanScan(rawBody: String): WebHttpResponse {
        val j = runCatching { JSONObject(rawBody) }.getOrDefault(JSONObject())
        val customPrefix = j.optString("prefix", "").trim().trimEnd('.').takeIf { it.count { c -> c == '.' } == 2 }
        val cfg = configRepository.getConfig()
        val configuredIps = cfg.devices.map { it.ip }.toSet()
        val subnet = scanLanDevicesUseCase.detectSubnet()
        val hosts = attendanceEngine.withDeviceIoLock {
            scanLanDevicesUseCase(configuredIps, cfg.defaultPort, customPrefix, cfg.defaultMachineNo, cfg.defaultPassword, cfg.defaultLicense, cfg.udpMode)
        }
        val terminalsArr = JSONArray()
        val othersArr = JSONArray()
        hosts.forEach { h ->
            val obj = JSONObject()
                .put("ip", h.ip).put("port", h.port)
                .put("protocol", h.detectedProtocol?.code ?: if (h.isHikvisionTerminal) "HIKVISION" else "FK")
                .put("model", h.modelHint.ifBlank { if (h.isFkTerminal) "Máy FK" else "Thiết bị mạng" })
                .put("serial", h.serialHint).put("note", h.note)
                .put("alreadyAdded", h.alreadyConfigured)
                .put("isHikvision", h.isHikvisionTerminal).put("isFk", h.isFkTerminal)
            if (h.isDetectedTerminal) terminalsArr.put(obj) else othersArr.put(obj)
        }
        return jsonOk(
            JSONObject().put("ok", true).put("subnetPrefix", customPrefix ?: subnet?.prefix.orEmpty()).put("localIp", subnet?.localIp.orEmpty())
                .put("terminalCount", terminalsArr.length()).put("otherCount", othersArr.length())
                .put("terminals", terminalsArr).put("otherHosts", othersArr)
                .put("message", "Quét xong: thấy ${terminalsArr.length()} máy chấm công & ${othersArr.length()} thiết bị mạng").toString()
        )
    }

    private suspend fun handleSuggestFreeIp(): WebHttpResponse {
        val cfg = configRepository.getConfig()
        val sug = suggestFreeIpUseCase(port = cfg.defaultPort, excludeIps = cfg.devices.map { it.ip }.toSet())
            ?: return jsonBad("Chưa dò được địa chỉ IP trống trong dải mạng hiện tại")
        return jsonOk(
            JSONObject().put("ok", true)
                .put("suggestedIp", sug.suggestedIp)
                .put("subnetMask", sug.subnetMask)
                .put("gateway", sug.gateway)
                .put("message", "Gợi ý IP tĩnh trống: ${sug.suggestedIp} (Mask ${sug.subnetMask} • GW ${sug.gateway})")
                .toString()
        )
    }

    private suspend fun handleSaveDeviceAdvanced(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody)
        val rawIp = j.optString("ip", "").trim()
        val ip = rawIp.substringAfter("://", rawIp).substringBefore('/').substringBefore('#').substringBefore('?').substringBefore(':').trim()
        if (ip.isBlank()) return jsonBad("Vui lòng nhập địa chỉ IP máy chấm công")
        val cfg = configRepository.getConfig()
        val proto = DeviceProtocol.fromCode(j.optString("protocol", "HIKVISION"))
        val portNum = j.optInt("port", if (proto == DeviceProtocol.HIKVISION_ISAPI) DeviceConfig.DEFAULT_HIK_PORT else cfg.defaultPort).coerceIn(1, 65535)
        val useHttps = j.optBoolean("useHttps", false) || portNum == DeviceConfig.DEFAULT_HIK_HTTPS_PORT || rawIp.startsWith("https://", true)
        val verifyFirst = j.optBoolean("verifyFirst", true)
        val accessPass = j.optString("accessPassword", "").ifBlank { if (proto == DeviceProtocol.HIKVISION_ISAPI) cfg.resolvedHikPassword else "" }
        if (proto == DeviceProtocol.HIKVISION_ISAPI && accessPass.isBlank() && verifyFirst) {
            return jsonBad("Vui lòng nhập mật khẩu thiết bị Hikvision")
        }
        val dev = DeviceConfig(
            ip = ip, port = portNum,
            machineNo = j.optInt("machineNo", cfg.defaultMachineNo).coerceIn(1, 255),
            name = j.optString("name", "").trim(),
            password = j.optInt("commPassword", cfg.defaultPassword).coerceAtLeast(0),
            license = j.optInt("license", cfg.defaultLicense).coerceAtLeast(0),
            useUdp = j.optBoolean("useUdp", cfg.udpMode),
            protocol = proto, useHttps = useHttps, accessPassword = accessPass,
            username = j.optString("username", "").trim().ifBlank { cfg.resolvedHikUsername },
        )
        return if (verifyFirst) {
            val (ok, msg) = attendanceEngine.verifyAndConnectDevice(dev)
            if (!ok) return jsonBad("Chưa nối được $ip:$portNum ($msg)")
            jsonOk(JSONObject().put("ok", true).put("message", "Đã kết nối ${dev.displayName} ($ip:$portNum) & bắt đầu chấm công").toString())
        } else {
            attendanceEngine.addAndConnectDevice(dev)
            val running = attendanceEngine.state.value.isRunning
            val suffix = if (running) " & bắt đầu chấm công" else ""
            jsonOk(JSONObject().put("ok", true).put("message", "Đã lưu cấu hình máy ${dev.displayName} ($ip:$portNum)$suffix").toString())
        }
    }

    private suspend fun handleClearDeviceLogs(rawBody: String): WebHttpResponse {
        val key = JSONObject(rawBody).optString("key", "")
        val target = attendanceEngine.getConnectedHandles().firstOrNull { it.device.key == key }
            ?: return jsonBad("Máy chấm công chưa kết nối online")
        val res = attendanceEngine.withDeviceIoLock { clearDeviceLogsUseCase(target.handle) }
        val ok = res.isSuccess
        if (ok) attendanceEngine.appendLog(target.device.displayName, "-", "Đã xoá sạch bộ nhớ log trên máy chấm công", EventSeverity.WARNING)
        return jsonOk(JSONObject().put("ok", ok).put("message", if (ok) "Đã xoá sạch bộ nhớ log trên ${target.device.displayName}" else "Máy không hỗ trợ hoặc xoá log thất bại").toString())
    }

    private suspend fun handleBatchDeleteUsers(rawBody: String): WebHttpResponse {
        val j = JSONObject(rawBody)
        val key = j.optString("key", "")
        val target = attendanceEngine.getConnectedHandles().firstOrNull { it.device.key == key }
            ?: return jsonBad("Máy chấm công chưa kết nối")
        val empArr = j.optJSONArray("employeeNos")
        val enrArr = j.optJSONArray("enrollNumbers")
        val empNos = buildList { if (empArr != null) for (i in 0 until empArr.length()) empArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add) }
        val enrNos = buildList { if (enrArr != null) for (i in 0 until enrArr.length()) enrArr.optInt(i, -1).takeIf { it >= 0 }?.let(::add) }
        if (empNos.isEmpty() && enrNos.isEmpty()) return jsonBad("Chưa chọn người dùng nào để xoá")
        val res = attendanceEngine.withDeviceIoLock {
            if (target.device.isHikvision && empNos.isNotEmpty()) deleteDeviceUsersUseCase.deleteEmployeeNos(target.device, empNos)
            else deleteDeviceUsersUseCase(target.handle, enrNos)
        }
        val deleted = res.getOrElse { return jsonBad(it.message ?: "Xoá hàng loạt thất bại") }
        attendanceEngine.appendLog(target.device.displayName, "-", "Đã xoá $deleted người dùng khỏi máy từ Web LAN", EventSeverity.WARNING)
        return jsonOk(JSONObject().put("ok", deleted > 0).put("deleted", deleted).put("message", "Đã xoá $deleted người dùng khỏi ${target.device.displayName}").toString())
    }

    private suspend fun handleMembersTreeWithPreview(rawBody: String): WebHttpResponse {
        val j = runCatching { JSONObject(rawBody) }.getOrDefault(JSONObject())
        val targetKey = j.optString("targetKey", "ALL").ifBlank { "ALL" }
        val connected = attendanceEngine.getConnectedHandles()
        val targets = if (targetKey == "ALL") connected else connected.filter { it.device.key == targetKey }
        val tree = attendanceEngine.withDeviceIoLock { loadMembersTreeUseCase.loadForTargets(targets) }
            .getOrElse { return jsonBad(it.message ?: "Không tải được danh sách từ máy chủ") }
        val cfg = configRepository.getConfig()
        val branding = configRepository.getBranding()
        val useHikRules = targets.isNotEmpty() && targets.all { it.device.isHikvision }
        val shortNames = abbreviateNamesUseCase.abbreviateBatch(tree.members.map { it.name }, tree.existingNamesOnTarget, cfg.maxDeviceNameBytes)
        val classMap = tree.classes.associate { it.id to it.name }
        val classesArr = JSONArray().apply { tree.classes.forEach { c -> put(JSONObject().put("id", c.id).put("name", c.name)) } }
        val notOnArr = JSONArray(); val onArr = JSONArray()
        tree.members.forEachIndexed { idx, m ->
            val key = m.pushKeyFor(useHikRules)
            val onDev = if (useHikRules) key in tree.existingEmployeeNosOnTarget else (m.cardIdInt != null && m.cardIdInt in tree.existingCardIdsOnTarget)
            val obj = JSONObject().put("pushKey", key).put("rawCard", m.rawCard).put("name", m.name)
                .put("shortName", shortNames.getOrElse(idx) { "" }).put("classId", m.classId)
                .put("groupName", classMap[m.classId].orEmpty()).put("pushable", m.isPushableFor(useHikRules))
                .put("hasPhoto", m.avatarUrl.isNotBlank())
            if (onDev) onArr.put(obj) else notOnArr.put(obj)
        }
        return jsonOk(
            JSONObject().put("ok", true).put("personLabel", branding.person).put("groupLabel", branding.group)
                .put("orgName", cfg.orgName.ifBlank { cfg.username })
                .put("username", cfg.username)
                .put("apiDomain", cfg.apiDomain)
                .put("isHikvisionTarget", useHikRules).put("totalServer", tree.members.size)
                .put("notOnDeviceCount", notOnArr.length()).put("onDeviceCount", onArr.length())
                .put("classes", classesArr).put("notOnDevice", notOnArr).put("onDevice", onArr).toString()
        )
    }

    private suspend fun handleExportWord(targetKeyRaw: String): WebHttpResponse {
        val targetKey = targetKeyRaw.ifBlank { "ALL" }
        val connected = attendanceEngine.getConnectedHandles()
        val targets = if (targetKey == "ALL") connected else connected.filter { it.device.key == targetKey }
        val tree = attendanceEngine.withDeviceIoLock { loadMembersTreeUseCase.loadForTargets(targets) }
            .getOrElse { return jsonBad(it.message ?: "Không tải được danh sách để xuất Word") }
        val cfg = configRepository.getConfig()
        val path = exportMemberListDocUseCase(cfg.orgName.ifBlank { cfg.username }, tree.classes, tree.members, tree.existingNamesOnTarget, cfg.maxDeviceNameBytes)
            .getOrElse { return jsonBad(it.message ?: "Xuất tệp Word thất bại") }
        val file = File(path)
        if (!file.exists()) return jsonBad("Không đọc được tệp Word vừa tạo")
        val bytes = file.readBytes()
        val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh") }.format(Date())
        return WebHttpResponse(
            statusCode = 200,
            contentType = "application/msword; charset=utf-8",
            body = "",
            binaryBody = bytes,
            extraHeaders = mapOf("Content-Disposition" to """attachment; filename="danh_sach_${stamp}.doc""""),
        )
    }

    private fun handleGetSavedAccounts(): WebHttpResponse {
        val arr = JSONArray().apply {
            configRepository.getConfig().savedAccounts.forEach { a ->
                put(JSONObject().put("username", a.username).put("orgName", a.orgName))
            }
        }
        return jsonOk(JSONObject().put("ok", true).put("accounts", arr).toString())
    }

    private suspend fun handleLoginSavedAccount(rawBody: String): WebHttpResponse {
        val user = JSONObject(rawBody).optString("username", "").trim()
        val saved = configRepository.getConfig().savedAccounts.firstOrNull { it.username.equals(user, true) }
            ?: return jsonBad("Không tìm thấy tài khoản đã lưu")
        val res = loginUseCase(saved.username, saved.password, rememberAccount = true)
        if (!res.success) return jsonBad(res.error ?: "Đăng nhập thất bại")
        attendanceEngine.autoDiscoverConnectAndReady(fromInternetRecovery = false)
        return jsonOk(JSONObject().put("ok", true).put("message", "Đã chuyển sang tài khoản ${res.orgName.ifBlank { saved.username }}").toString())
    }

    private suspend fun handleRemoveSavedAccount(rawBody: String): WebHttpResponse {
        val user = JSONObject(rawBody).optString("username", "").trim()
        if (user.isBlank()) return jsonBad("Thiếu tên đăng nhập")
        configRepository.removeSavedAccount(user)
        return jsonOk(JSONObject().put("ok", true).put("message", "Đã xoá tài khoản $user khỏi danh sách nhớ").toString())
    }

    private suspend fun handleLanBoxPeers(forceScan: Boolean): WebHttpResponse = withContext(Dispatchers.IO) {
        val localIp = LocalWebConsoleServer.detectLanIpv4()
        val cfg = configRepository.getConfig()
        val snap = attendanceEngine.state.value
        val activePort = runCatching { java.net.URI(snap.webConsoleUrl).port.takeIf { it in 1..65535 } }.getOrNull() ?: 8080
        val prefix = localIp.split('.').takeIf { it.size == 4 }?.take(3)?.joinToString(".").orEmpty()
        val now = System.currentTimeMillis()

        if (prefix.isNotEmpty() && (forceScan || cachedLanBoxPeers.isEmpty() || (now - lastLanBoxScanAtMs) > 45_000L)) {
            val sem = Semaphore(48)
            val candidateEndpoints = ArrayList<Pair<String, Int>>(512)
            for (hostOctet in 1..254) {
                val ip = "$prefix.$hostOctet"
                for (p in intArrayOf(8080, 8686)) {
                    if (ip == localIp && p == activePort) continue
                    candidateEndpoints.add(ip to p)
                }
            }
            val discovered = coroutineScope {
                candidateEndpoints.map { (ip, port) ->
                    async {
                        sem.withPermit {
                            probePeerSoftwareEndpoint(ip, port)
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            cachedLanBoxPeers = discovered
            lastLanBoxScanAtMs = System.currentTimeMillis()
        }

        val selfItem = JSONObject()
            .put("isSelf", true)
            .put("ip", localIp.ifBlank { "127.0.0.1" })
            .put("port", activePort)
            .put("appType", "PALUZZ")
            .put("softwareLabel", "Paluzz Chấm Công • ${cfg.mode.shortLabel}")
            .put("deviceName", cfg.orgName.ifBlank { cfg.username }.ifBlank { "TV Box Chấm Công (Máy này)" })
            .put("schoolGroup", cfg.orgName)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("attendanceRunning", snap.isRunning)
            .put("terminalsConnected", snap.connectedCount)
            .put("terminalsTotal", snap.totalDeviceCount)
            .put("url", if (localIp.isNotBlank()) "http://$localIp:$activePort" else "")

        val allItems = listOf(selfItem) + cachedLanBoxPeers
        val hostSet = allItems.map { it.optString("ip") }.filter { it.isNotBlank() }.toSet()
        val arr = JSONArray().apply { allItems.forEach { put(it) } }
        jsonOk(
            JSONObject()
                .put("ok", true)
                .put("localIp", localIp)
                .put("subnet", if (prefix.isNotEmpty()) "$prefix.0/24" else "LAN nội bộ")
                .put("hostCount", hostSet.size.coerceAtLeast(1))
                .put("softwareCount", allItems.size)
                .put("peers", arr)
                .toString()
        )
    }

    private fun probePeerSoftwareEndpoint(ip: String, port: Int): JSONObject? {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), 260)
            }
        } catch (_: Throwable) {
            return null
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$ip:$port/api/lan/identity").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 500
                readTimeout = 750
            }
            if (conn.responseCode !in 200..299) return null
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val j = JSONObject(raw)
            if (!j.optBoolean("ok", false) && j.optString("app", "").isBlank()) return null
            val appStr = j.optString("appType", j.optString("app", "")).uppercase(Locale.ROOT)
            val isPz = appStr == "PALUZZ" || port == 8080 && !appStr.contains("CARDREADER")
            JSONObject()
                .put("isSelf", false)
                .put("ip", ip)
                .put("port", port)
                .put("appType", if (isPz) "PALUZZ" else "CARDREADER")
                .put("softwareLabel", j.optString("softwareLabel", if (isPz) "Paluzz Chấm Công" else "CardReader Quẹt Thẻ"))
                .put("deviceName", j.optString("deviceName", "TV Box ($ip)"))
                .put("schoolGroup", j.optString("schoolGroup", ""))
                .put("versionName", j.optString("versionName", ""))
                .put("loggedInUser", j.optString("loggedInUser", ""))
                .put("attendanceRunning", j.optBoolean("attendanceRunning", false))
                .put("terminalsConnected", j.optInt("terminalsConnected", 0))
                .put("terminalsTotal", j.optInt("terminalsTotal", 0))
                .put("url", "http://$ip:$port")
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun jsonOk(body: String) = WebHttpResponse(200, JSON_TYPE, body)
    private fun jsonBad(msg: String) = WebHttpResponse(400, JSON_TYPE, JSONObject().put("ok", false).put("error", msg).toString())

    companion object { private const val JSON_TYPE = "application/json; charset=utf-8" }
}
