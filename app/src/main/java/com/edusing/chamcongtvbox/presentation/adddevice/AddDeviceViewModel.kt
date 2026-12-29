package com.edusing.chamcongtvbox.presentation.adddevice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.model.IpSuggestion
import com.edusing.chamcongtvbox.domain.model.LanHostInfo
import com.edusing.chamcongtvbox.domain.model.SubnetInfo
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.usecase.ScanLanDevicesUseCase
import com.edusing.chamcongtvbox.domain.usecase.SuggestFreeIpUseCase
import com.edusing.chamcongtvbox.service.AttendanceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ViewModel màn hình Thêm & Nhận máy:
 * - Tự động quét SADP + LAN ngay khi mở để hiện các máy chấm công trong ~1.5 giây.
 * - Cho phép **Nhận máy 1 chạm** ngay trên thẻ tìm thấy (tự dùng mật khẩu Hikvision đã nhớ hoặc mở hộp nhập nhanh 1 ô).
 */
class AddDeviceViewModel(
    private val configRepository: ConfigRepository,
    private val scanLanDevicesUseCase: ScanLanDevicesUseCase,
    private val suggestFreeIpUseCase: SuggestFreeIpUseCase,
    private val attendanceEngine: AttendanceEngine? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<AddDeviceUiState> = _uiState.asStateFlow()

    private val _savedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val savedEvent: SharedFlow<Unit> = _savedEvent.asSharedFlow()

    private val suggestedHistory = LinkedHashSet<String>()
    private var scanJob: Job? = null
    private var saveJob: Job? = null

    init {
        prepareSubnetsAndAutoScan()
    }

    private fun buildInitialState(): AddDeviceUiState {
        val cfg = configRepository.getConfig()
        return AddDeviceUiState(
            protocol = DeviceProtocol.FK,
            port = cfg.defaultPort.toString(),
            machineNo = cfg.defaultMachineNo.toString(),
            commPassword = cfg.defaultPassword.toString(),
            useUdp = cfg.udpMode,
            hikUsername = cfg.resolvedHikUsername,
            hikPassword = cfg.resolvedHikPassword,
            hasSavedHikPassword = false,
        )
    }

    private fun prepareSubnetsAndAutoScan() {
        viewModelScope.launch(Dispatchers.IO) {
            val configured = configRepository.getConfig().devices.map { it.ip }.toSet()
            val localSubnets = scanLanDevicesUseCase.detectSubnets(configured)
            val subnet = localSubnets.firstOrNull()
            val extraPrefixes = scanLanDevicesUseCase.detectRoutableExtraPrefixes(localSubnets, configured)
            val allPrefixes = (localSubnets.map { it.prefix } + extraPrefixes).distinct()
            _uiState.update {
                it.copy(
                    subnetInfo = subnet,
                    scanPrefix = it.scanPrefix.ifBlank { subnet?.prefix ?: allPrefixes.firstOrNull().orEmpty() },
                    quickPrefixes = allPrefixes,
                )
            }
            startLanScan()
        }
    }

    fun suggestNextFreeIp() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoadingSuggestion = true) }
            val configured = configRepository.getConfig().devices.map { it.ip }.toSet()
            val port = _uiState.value.port.toIntOrNull()?.takeIf { it in 1..65535 } ?: DeviceConfig.DEFAULT_PORT
            val suggestion = suggestFreeIpUseCase(port, excludeIps = configured + suggestedHistory)
            if (suggestion != null) suggestedHistory.add(suggestion.suggestedIp)
            _uiState.update { it.copy(ipSuggestion = suggestion, isLoadingSuggestion = false, ip = it.ip.ifBlank { suggestion?.suggestedIp.orEmpty() }) }
        }
    }

    fun toggleAdvanced() = _uiState.update { it.copy(showAdvanced = !it.showAdvanced) }
    fun toggleOtherHosts() = _uiState.update { it.copy(showOtherHosts = !it.showOtherHosts) }

    fun onProtocolChange(@Suppress("UNUSED_PARAMETER") protocol: DeviceProtocol) {
        val defaultPort = configRepository.getConfig().defaultPort
        _uiState.update { it.copy(protocol = DeviceProtocol.FK, port = defaultPort.toString(), errorMessage = null, infoMessage = null) }
    }

    fun onNameChange(value: String) = _uiState.update { it.copy(name = value, errorMessage = null) }
    fun onIpChange(value: String) {
        val parsed = AddDeviceFormValidator.parsePastedUrl(value)
        if (parsed != null) {
            val hasExplicitPort = value.substringAfter("://", value).substringBefore('/').contains(':')
            _uiState.update {
                it.copy(
                    protocol = DeviceProtocol.FK,
                    ip = parsed.host,
                    port = if (hasExplicitPort && parsed.port !in setOf("80", "443")) parsed.port else it.port,
                    useHttps = false,
                    errorMessage = null,
                )
            }
        } else {
            val raw = value.trim()
            if (raw.count { it == ':' } == 1 && !raw.contains('/')) {
                val h = raw.substringBefore(':').trim()
                val p = raw.substringAfter(':').filter(Char::isDigit)
                _uiState.update {
                    it.copy(protocol = DeviceProtocol.FK, ip = h, port = p.ifBlank { it.port }, errorMessage = null)
                }
            } else {
                _uiState.update { it.copy(protocol = DeviceProtocol.FK, ip = raw, errorMessage = null) }
            }
        }
    }
    fun onPortChange(value: String) = _uiState.update { it.copy(port = value.filter(Char::isDigit), errorMessage = null) }
    fun onMachineNoChange(value: String) = _uiState.update { it.copy(machineNo = value.filter(Char::isDigit), errorMessage = null) }
    fun onCommPasswordChange(value: String) = _uiState.update { it.copy(commPassword = value.filter(Char::isDigit), errorMessage = null) }
    fun onUseUdpChange(useUdp: Boolean) = _uiState.update { it.copy(useUdp = useUdp) }
    fun onHikUsernameChange(value: String) = _uiState.update { it.copy(hikUsername = value.trim(), errorMessage = null) }
    fun onHikPasswordChange(value: String) = _uiState.update { it.copy(hikPassword = value, errorMessage = null) }
    fun onUseHttpsChange(useHttps: Boolean) = _uiState.update {
        it.copy(useHttps = useHttps, port = (if (useHttps) DeviceConfig.DEFAULT_HIK_HTTPS_PORT else DeviceConfig.DEFAULT_HIK_PORT).toString(), errorMessage = null)
    }
    fun onScanPrefixChange(value: String) = _uiState.update { it.copy(scanPrefix = value.trim(), errorMessage = null) }

    /** Đưa thiết bị tìm thấy sang biểu mẫu nhập tay để đổi tên/cổng trước khi lưu (cố định chuẩn FK cổng 5005). */
    fun selectDiscoveredHost(host: LanHostInfo) {
        val defaultFkPort = configRepository.getConfig().defaultPort
        val nextPort = host.port.takeIf { it in 1..65535 && it != DeviceConfig.DEFAULT_HIK_PORT && it != DeviceConfig.DEFAULT_HIK_HTTPS_PORT } ?: defaultFkPort
        _uiState.update {
            it.copy(
                protocol = DeviceProtocol.FK,
                name = host.modelHint.ifBlank { it.name },
                ip = host.ip,
                port = nextPort.toString(),
                useHttps = false,
                errorMessage = null,
                infoMessage = if (host.alreadyConfigured) "IP ${host.ip} đã có trong danh sách." else "Đã điền ${host.ip}:$nextPort — bấm Kết nối & Nhận máy.",
            )
        }
    }

    /** Nhận máy FK 1 chạm ngay trên thẻ tìm thấy. */
    fun onQuickAcceptClicked(host: LanHostInfo) {
        val s = _uiState.value
        if (s.isSaving || s.savingHostIp != null || host.alreadyConfigured) return
        val cfg = configRepository.getConfig()
        val fkHost = host.copy(
            port = host.port.takeIf { it in 1..65535 && it != DeviceConfig.DEFAULT_HIK_PORT && it != DeviceConfig.DEFAULT_HIK_HTTPS_PORT } ?: cfg.defaultPort,
            isHikvisionTerminal = false,
            isFkTerminal = true,
            detectedProtocol = DeviceProtocol.FK,
        )
        val device = AddDeviceFormValidator.buildFromHost(fkHost, cfg, "", "")
        connectAndAcceptHost(fkHost, device, fromDialog = false)
    }

    fun onQuickAcceptUsernameChange(v: String) = _uiState.update { it.copy(quickAcceptUsername = v.trim(), quickAcceptError = null) }
    fun onQuickAcceptPasswordChange(v: String) = _uiState.update { it.copy(quickAcceptPassword = v, quickAcceptError = null) }
    fun dismissQuickAcceptDialog() = _uiState.update { it.copy(quickAcceptHost = null, quickAcceptError = null) }

    fun confirmQuickAcceptDialog() {
        val s = _uiState.value
        val host = s.quickAcceptHost ?: return
        if (s.quickAcceptPassword.isBlank()) {
            _uiState.update { it.copy(quickAcceptError = "Vui lòng nhập mật khẩu thiết bị Hikvision.") }
            return
        }
        val device = AddDeviceFormValidator.buildFromHost(host, configRepository.getConfig(), s.quickAcceptUsername, s.quickAcceptPassword)
        connectAndAcceptHost(host, device, fromDialog = true)
    }

    private fun connectAndAcceptHost(host: LanHostInfo, device: DeviceConfig, fromDialog: Boolean) {
        stopLanScan()
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            _uiState.update { it.copy(savingHostIp = host.ip, isSaving = true, errorMessage = null, quickAcceptError = null) }
            try {
                val eng = attendanceEngine ?: run {
                    _uiState.update { it.copy(savingHostIp = null, isSaving = false) }
                    return@launch
                }
                val (ok, msg) = eng.verifyAndConnectDevice(device)
                if (!ok) {
                    _uiState.update {
                        if (host.isHikvisionTerminal) {
                            it.copy(
                                savingHostIp = null, isSaving = false, quickAcceptHost = host, quickAcceptUsername = device.username,
                                quickAcceptPassword = if (fromDialog) it.quickAcceptPassword else "",
                                quickAcceptError = "Không nối được ($msg). Kiểm tra lại mật khẩu thiết bị.",
                            )
                        } else it.copy(savingHostIp = null, isSaving = false, errorMessage = "Chưa nối được ${host.ip} ($msg).")
                    }
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        savingHostIp = null, isSaving = false, quickAcceptHost = null,
                        hikPassword = if (device.isHikvision) device.accessPassword else it.hikPassword,
                        hasSavedHikPassword = it.hasSavedHikPassword || (device.isHikvision && device.accessPassword.isNotBlank()),
                        errorMessage = null,
                    )
                }
                _savedEvent.tryEmit(Unit)
            } finally {
                _uiState.update { if (it.isSaving) it.copy(savingHostIp = null, isSaving = false) else it }
            }
        }
    }

    /** Dừng quét mạng LAN ngay lập tức (0ms mở khoá nút bấm & thanh tiến trình). */
    fun stopLanScan() {
        scanJob?.cancel()
        scanJob = null
        _uiState.update { it.copy(isScanning = false) }
    }

    /** Huỷ mọi tác vụ quét/lưu đang chạy để người dùng luôn bấm Quay lại được ngay lập tức. */
    fun cancelAllAndPrepareExit() {
        stopLanScan()
        saveJob?.cancel()
        saveJob = null
        _uiState.update { it.copy(isScanning = false, isSaving = false, savingHostIp = null) }
    }

    fun startLanScan(overridePrefix: String? = null) {
        if (_uiState.value.isScanning && overridePrefix == null) {
            stopLanScan()
            return
        }
        scanJob?.cancel()
        val myJob = viewModelScope.launch(Dispatchers.IO) {
            val cfg = configRepository.getConfig()
            val configuredIps = cfg.devices.map { it.ip }.toSet()
            val targetPrefix = (overridePrefix ?: _uiState.value.scanPrefix).trim().ifBlank { null }
            if (overridePrefix != null) _uiState.update { it.copy(scanPrefix = overridePrefix.trim()) }
            _uiState.update { it.copy(isScanning = true, scanCompleted = 0, scanTotal = 254, errorMessage = null) }
            try {
                val hosts = withTimeoutOrNull(MAX_ADD_DEVICE_SCAN_TIMEOUT_MS) {
                    scanLanDevicesUseCase(
                        configuredIps = configuredIps, port = cfg.defaultPort, customPrefix = targetPrefix,
                        machineNo = cfg.defaultMachineNo, password = cfg.defaultPassword, license = cfg.defaultLicense,
                        useUdp = cfg.udpMode, hikvisionPort = DeviceConfig.DEFAULT_HIK_PORT,
                        onQuickResults = { quick ->
                            _uiState.update { cur ->
                                val merged = LinkedHashMap<String, LanHostInfo>()
                                cur.discoveredHosts.forEach { merged[it.ip] = it }
                                quick.forEach { q -> if (!merged.containsKey(q.ip) || q.serialHint.isNotBlank()) merged[q.ip] = q }
                                cur.copy(discoveredHosts = merged.values.toList())
                            }
                        },
                        onProgress = { done, total -> _uiState.update { it.copy(scanCompleted = done, scanTotal = total) } },
                    )
                }
                if (hosts != null) {
                    _uiState.update { cur ->
                        val localSuggestion = deriveQuickFreeIp(cur.subnetInfo, hosts, configuredIps, cur.port)
                        cur.copy(
                            discoveredHosts = hosts,
                            ipSuggestion = cur.ipSuggestion ?: localSuggestion,
                            ip = cur.ip.ifBlank { localSuggestion?.suggestedIp.orEmpty() },
                        )
                    }
                }
            } catch (_: CancellationException) {
                // Đã bấm Dừng quét
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorMessage = "Quét mạng LAN gặp lỗi: ${t.message ?: "hãy nhập IP thủ công"}") }
            } finally {
                _uiState.update { it.copy(isScanning = false) }
            }
        }
        scanJob = myJob
    }

    private fun deriveQuickFreeIp(
        subnet: SubnetInfo?,
        hosts: List<LanHostInfo>,
        configuredIps: Set<String>,
        portText: String,
    ): IpSuggestion? {
        val sub = subnet ?: return null
        val used = hosts.map { it.ip }.toSet() + configuredIps + sub.localIp + sub.gatewayGuess
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: DeviceConfig.DEFAULT_PORT
        val freeIp = (240 downTo 201).map { "${sub.prefix}.$it" }.firstOrNull { it !in used } ?: "${sub.prefix}.201"
        return IpSuggestion(freeIp, sub.subnetMask, sub.gatewayGuess, sub.localIp, port)
    }

    fun saveDevice(verifyFirst: Boolean) {
        val s = _uiState.value
        if (s.isSaving) return
        val (device, err) = AddDeviceFormValidator.validateForm(s, configRepository.getConfig())
        if (device == null) { _uiState.update { it.copy(errorMessage = err) }; return }
        stopLanScan()
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, errorMessage = null, infoMessage = "Đang kết nối tới ${device.ip}:${device.port}...") }
            try {
                val eng = attendanceEngine ?: run {
                    _uiState.update { it.copy(isSaving = false, infoMessage = null) }
                    return@launch
                }
                if (verifyFirst) {
                    val (ok, msg) = eng.verifyAndConnectDevice(device)
                    if (!ok) {
                        _uiState.update { it.copy(isSaving = false, errorMessage = "Chưa nối được ($msg). Kiểm tra IP, mật khẩu hoặc bấm \"Lưu luôn\".", infoMessage = null) }
                        return@launch
                    }
                    _uiState.update { it.copy(isSaving = false, errorMessage = null, infoMessage = null) }
                    _savedEvent.tryEmit(Unit)
                    return@launch
                }
                val added = eng.addAndConnectDevice(device)
                _uiState.update { it.copy(isSaving = false, errorMessage = if (!added) "Máy ${device.ip}:${device.port} đã tồn tại." else null) }
                if (added) _savedEvent.tryEmit(Unit)
            } finally {
                _uiState.update { if (it.isSaving) it.copy(isSaving = false, infoMessage = null) else it }
            }
        }
    }

    override fun onCleared() { scanJob?.cancel(); saveJob?.cancel(); super.onCleared() }

    companion object {
        internal const val MAX_ADD_DEVICE_SCAN_TIMEOUT_MS = 45_000L
    }
}
