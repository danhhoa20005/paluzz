package com.edusing.chamcongtvbox.presentation.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.domain.model.SavedAccount
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.domain.repository.InternetProbe
import com.edusing.chamcongtvbox.domain.usecase.LoginUseCase
import com.edusing.chamcongtvbox.service.AttendanceEngine
import com.edusing.chamcongtvbox.service.central.PaluzzCentralClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Trạng thái UI màn hình Cài đặt lần đầu & Đăng nhập TV Box (bắt buộc nhập đủ thông tin định danh + tài khoản). */
data class LoginUiState(
    val activeMode: AppMode = AppMode.PALUZZ,
    val title: String = "",
    val orgLabel: String = "Đơn vị",
    val schoolOrOrgName: String = "",
    val boxLocationName: String = "",
    val username: String = "",
    val password: String = "",
    val apiDomain: String = "",
    val rememberAccount: Boolean = true,
    val showAdvancedServer: Boolean = false,
    val savedAccounts: List<SavedAccount> = emptyList(),
    val isLoading: Boolean = false,
    val isAutoLoggingIn: Boolean = false,
    val isTestingServer: Boolean = false,
    val serverTestResult: String? = null,
    val errorMessage: String? = null,
    val noticeBanner: String? = null,
) {
    val missingMandatoryFields: List<String>
        get() = buildList {
            if (schoolOrOrgName.trim().isEmpty()) add("Tên $orgLabel")
            val cleanBox = boxLocationName.trim()
            if (cleanBox.isEmpty() || cleanBox.equals("TV Box Chấm Công", ignoreCase = true)) {
                add("Tên vị trí TV Box")
            }
            if (username.trim().isEmpty()) add("Tài khoản")
            if (password.isEmpty()) add("Mật khẩu")
        }

    val hasAllMandatoryInfo: Boolean
        get() = missingMandatoryFields.isEmpty()
}

/** ViewModel xử lý cài đặt định danh Box + đăng nhập, lưu tài khoản/mật khẩu 1 lần và tự chờ mạng → đăng nhập khi mở app / TV Box boot. */
class LoginViewModel internal constructor(
    private val configRepository: ConfigRepository,
    private val attendanceEngine: AttendanceEngine,
    private val loginUseCase: LoginUseCase,
    private val internetProbe: InternetProbe,
    private val centralClient: PaluzzCentralClient? = null,
    private val areAllMandatoryPermissionsGranted: () -> Boolean = { true },
) : ViewModel() {

    private val _uiState = MutableStateFlow(buildStateFromCurrentConfig())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private val _loginSuccessEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val loginSuccessEvent: SharedFlow<Unit> = _loginSuccessEvent.asSharedFlow()

    private var autoLoginJob: Job? = null

    init {
        viewModelScope.launch {
            configRepository.configFlow.collect { cfg ->
                val branding = configRepository.getBranding()
                val centralSnap = centralClient?.state?.value
                _uiState.update { s ->
                    val modeChanged = s.activeMode != cfg.mode
                    val fallbackSaved = cfg.savedAccounts.firstOrNull()
                    val defaultUser = cfg.username.ifBlank { fallbackSaved?.username.orEmpty() }
                    val defaultPass = cfg.password.ifBlank { fallbackSaved?.password.orEmpty() }
                    val defaultOrg = centralSnap?.groupName.orEmpty().ifBlank { cfg.orgName.ifBlank { fallbackSaved?.orgName.orEmpty() } }
                    val defaultBox = centralSnap?.boxName.orEmpty()
                    s.copy(
                        activeMode = cfg.mode,
                        title = branding.loginTitle,
                        orgLabel = branding.org,
                        schoolOrOrgName = if (s.schoolOrOrgName.isBlank() && defaultOrg.isNotBlank()) defaultOrg else s.schoolOrOrgName,
                        boxLocationName = if (s.boxLocationName.isBlank() && defaultBox.isNotBlank()) defaultBox else s.boxLocationName,
                        apiDomain = if (modeChanged) branding.normalizeApiDomain(cfg.apiDomain) else s.apiDomain,
                        savedAccounts = cfg.savedAccounts,
                        username = if (modeChanged || (s.username.isBlank() && defaultUser.isNotBlank())) defaultUser else s.username,
                        password = if (modeChanged || (s.password.isBlank() && defaultPass.isNotBlank())) defaultPass else s.password,
                        rememberAccount = true,
                        errorMessage = if (modeChanged) null else s.errorMessage,
                        serverTestResult = if (modeChanged) null else s.serverTestResult,
                    )
                }
                val fbSaved = cfg.savedAccounts.firstOrNull()
                val effUser = cfg.username.ifBlank { fbSaved?.username.orEmpty() }
                val effPass = cfg.password.ifBlank { fbSaved?.password.orEmpty() }
                if (!cfg.isLoggedIn && effUser.isNotBlank() && effPass.isNotBlank() && areAllMandatoryPermissionsGranted()) {
                    startAutoLoginIfSaved()
                }
            }
        }
        if (centralClient != null) {
            viewModelScope.launch {
                centralClient.state.collect { cSnap ->
                    _uiState.update { s ->
                        s.copy(
                            schoolOrOrgName = if (s.schoolOrOrgName.isBlank() && cSnap.groupName.isNotBlank()) cSnap.groupName else s.schoolOrOrgName,
                            boxLocationName = if (s.boxLocationName.isBlank() && cSnap.boxName.isNotBlank()) cSnap.boxName else s.boxLocationName,
                        )
                    }
                }
            }
        }
    }

    /**
     * Tự động đăng nhập bằng tài khoản + mật khẩu đã lưu 1 lần (khi mở app hoặc khi TV Box vừa có điện lại):
     * Chờ kết nối Internet → Đếm ngược 2 giây → Tự đăng nhập (tự thử lại nếu router đang khởi động).
     */
    fun startAutoLoginIfSaved() {
        if (!areAllMandatoryPermissionsGranted()) {
            cancelAutoLogin()
            return
        }
        val cfg = configRepository.getConfig()
        val saved = cfg.savedAccounts.firstOrNull()
        val user = cfg.username.ifBlank { saved?.username.orEmpty() }.trim()
        val pass = cfg.password.ifBlank { saved?.password.orEmpty() }
        if (!cfg.rememberAccount || user.isBlank() || pass.isBlank()) return
        if (autoLoginJob?.isActive == true || _uiState.value.isLoading) return

        _uiState.update { it.copy(username = user, password = pass, rememberAccount = true, isAutoLoggingIn = true, errorMessage = null) }
        autoLoginJob = viewModelScope.launch {
            val domain = configRepository.getBranding().normalizeApiDomain(_uiState.value.apiDomain)
            while (isActive) {
                if (!internetProbe.checkInternet(domain).online) {
                    _uiState.update { it.copy(noticeBanner = "Đang chờ kết nối Internet để tự đăng nhập ($user)...") }
                    runCatching { internetProbe.requestReconnectNetwork() }
                    delay(2_000L)
                    continue
                }
                val fastBoot = android.os.SystemClock.elapsedRealtime() < 300_000L
                if (!fastBoot) {
                    _uiState.update { it.copy(noticeBanner = "Đã có mạng — đang tự đăng nhập thẳng vào App ($user)...") }
                    delay(500L)
                } else {
                    _uiState.update { it.copy(noticeBanner = "Đã bật nguồn — đang tự đăng nhập thẳng vào App ($user)...") }
                }
                if (!isActive) return@launch
                val res = submitLoginInternal(clearAutoFlag = false, enforceCompleteSetup = false)
                if (res?.success == true) {
                    _uiState.update { it.copy(isAutoLoggingIn = false) }
                    return@launch
                }
                if (res?.isInvalidCredentials == true) {
                    _uiState.update { it.copy(isAutoLoggingIn = false, noticeBanner = null) }
                    return@launch
                }
                _uiState.update { it.copy(noticeBanner = "Chưa nối được máy chủ — tự thử đăng nhập lại sau 3s...") }
                delay(3_000L)
            }
        }
    }

    fun cancelAutoLogin() {
        autoLoginJob?.cancel()
        autoLoginJob = null
        if (_uiState.value.isAutoLoggingIn) {
            _uiState.update { it.copy(isAutoLoggingIn = false, noticeBanner = null) }
        }
    }

    private fun buildStateFromCurrentConfig(): LoginUiState {
        val cfg = configRepository.getConfig()
        val branding = configRepository.getBranding()
        val saved = cfg.savedAccounts.firstOrNull()
        val centralSnap = centralClient?.state?.value
        return LoginUiState(
            activeMode = cfg.mode,
            title = branding.loginTitle,
            orgLabel = branding.org,
            schoolOrOrgName = centralSnap?.groupName.orEmpty().ifBlank { cfg.orgName.ifBlank { saved?.orgName.orEmpty() } },
            boxLocationName = centralSnap?.boxName.orEmpty(),
            username = cfg.username.ifBlank { saved?.username.orEmpty() },
            password = cfg.password.ifBlank { saved?.password.orEmpty() },
            apiDomain = branding.normalizeApiDomain(cfg.apiDomain),
            rememberAccount = true,
            savedAccounts = cfg.savedAccounts,
        )
    }

    fun switchMode(targetMode: AppMode) {
        cancelAutoLogin()
        if (_uiState.value.isLoading || _uiState.value.activeMode == targetMode) return
        viewModelScope.launch {
            val prevBox = _uiState.value.boxLocationName
            val prevOrg = _uiState.value.schoolOrOrgName
            attendanceEngine.switchAppMode(targetMode)
            val rebuilt = buildStateFromCurrentConfig()
            _uiState.value = rebuilt.copy(
                boxLocationName = rebuilt.boxLocationName.ifBlank { prevBox },
                schoolOrOrgName = rebuilt.schoolOrOrgName.ifBlank { prevOrg },
            )
        }
    }

    fun setNoticeBanner(message: String?) = _uiState.update { it.copy(noticeBanner = message) }
    fun onSchoolOrOrgNameChange(value: String) { cancelAutoLogin(); _uiState.update { it.copy(schoolOrOrgName = value, errorMessage = null) } }
    fun onBoxLocationNameChange(value: String) { cancelAutoLogin(); _uiState.update { it.copy(boxLocationName = value, errorMessage = null) } }
    fun onUsernameChange(value: String) { cancelAutoLogin(); _uiState.update { it.copy(username = value, errorMessage = null) } }
    fun onPasswordChange(value: String) { cancelAutoLogin(); _uiState.update { it.copy(password = value, errorMessage = null) } }
    fun onApiDomainChange(value: String) { cancelAutoLogin(); _uiState.update { it.copy(apiDomain = value, errorMessage = null, serverTestResult = null) } }
    fun onRememberChange(checked: Boolean) = _uiState.update { it.copy(rememberAccount = checked) }
    fun toggleAdvancedServer() = _uiState.update { it.copy(showAdvancedServer = !it.showAdvancedServer) }

    fun selectSavedAccount(account: SavedAccount) {
        cancelAutoLogin()
        _uiState.update {
            it.copy(
                schoolOrOrgName = it.schoolOrOrgName.ifBlank { account.orgName },
                username = account.username,
                password = account.password,
                rememberAccount = true,
                errorMessage = null,
            )
        }
    }

    fun deleteSavedAccount(username: String) {
        viewModelScope.launch { configRepository.removeSavedAccount(username) }
    }

    fun triggerCentralSyncNow() {
        centralClient?.notifyConfigOrNetworkChanged()
        startAutoLoginIfSaved()
    }

    fun testServerConnection() {
        val state = _uiState.value
        if (state.isTestingServer || state.isLoading) return
        viewModelScope.launch {
            _uiState.update { it.copy(isTestingServer = true, serverTestResult = "Đang kiểm tra kết nối máy chủ...") }
            val msg = loginUseCase.testServerConnection(state.apiDomain)
            _uiState.update { it.copy(isTestingServer = false, serverTestResult = msg) }
        }
    }

    fun submitLogin() {
        cancelAutoLogin()
        if (!areAllMandatoryPermissionsGranted()) {
            _uiState.update {
                it.copy(
                    errorMessage = "Bắt buộc bật hết toàn bộ quyền hệ thống & Hệ điều hành TV trên TV Box mới cho phép đăng nhập!",
                )
            }
            return
        }
        val missing = _uiState.value.missingMandatoryFields
        if (missing.isNotEmpty()) {
            _uiState.update {
                it.copy(
                    errorMessage = "Vui lòng nhập đầy đủ thông tin bắt buộc: ${missing.joinToString(", ")} trước khi bắt đầu.",
                )
            }
            return
        }
        viewModelScope.launch { submitLoginInternal(clearAutoFlag = true, enforceCompleteSetup = true) }
    }

    private suspend fun submitLoginInternal(clearAutoFlag: Boolean, enforceCompleteSetup: Boolean) = run {
        if (!areAllMandatoryPermissionsGranted()) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isAutoLoggingIn = false,
                    errorMessage = "Bắt buộc bật hết toàn bộ quyền hệ thống & Hệ điều hành TV trên TV Box mới cho phép đăng nhập!",
                )
            }
            return@run null
        }
        val state = _uiState.value
        if (state.isLoading) return@run null
        if (enforceCompleteSetup) {
            val missing = state.missingMandatoryFields
            if (missing.isNotEmpty()) {
                _uiState.update {
                    it.copy(errorMessage = "Vui lòng nhập đầy đủ thông tin bắt buộc: ${missing.joinToString(", ")} trước khi bắt đầu.")
                }
                return@run null
            }
        }
        val cleanBox = state.boxLocationName.trim()
        val cleanOrg = state.schoolOrOrgName.trim()
        if (centralClient != null && (cleanBox.isNotEmpty() || cleanOrg.isNotEmpty())) {
            val cSnap = centralClient.state.value
            centralClient.updateCentralSettings(
                serverUrl = cSnap.configuredUrl,
                boxName = cleanBox.ifEmpty { null },
                groupName = cleanOrg.ifEmpty { null },
            )
        }
        _uiState.update { it.copy(isLoading = true, errorMessage = null, noticeBanner = if (clearAutoFlag) null else it.noticeBanner) }
        val result = loginUseCase(state.username.trim(), state.password, true, state.apiDomain)
        if (result.success) {
            if (centralClient != null) {
                val cSnap = centralClient.state.value
                val finalOrg = cleanOrg.ifBlank { cSnap.groupName.ifBlank { result.orgName } }
                if (cleanBox.isNotEmpty() || finalOrg.isNotBlank()) {
                    centralClient.updateCentralSettings(
                        serverUrl = cSnap.configuredUrl,
                        boxName = cleanBox.ifEmpty { cSnap.boxName.ifEmpty { null } },
                        groupName = finalOrg.ifEmpty { null },
                    )
                }
            }
            _uiState.update { it.copy(isLoading = false, isAutoLoggingIn = false, noticeBanner = null) }
            _loginSuccessEvent.tryEmit(Unit)
        } else {
            _uiState.update { it.copy(isLoading = false, errorMessage = result.error ?: "Đăng nhập thất bại.") }
        }
        result
    }
}
