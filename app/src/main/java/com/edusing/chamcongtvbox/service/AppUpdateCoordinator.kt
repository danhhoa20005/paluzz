package com.edusing.chamcongtvbox.service

import com.edusing.chamcongtvbox.domain.model.AppVersionComparator
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.model.UpdateStateSnapshot
import com.edusing.chamcongtvbox.domain.repository.AppUpdateRepository
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bộ điều phối **Tự động cập nhật OTA không chạm** từ GitHub Releases (`danhhoa20005/paluzz`):
 * - Tự kiểm tra sau **6 giây** khi mở app, lặp nền mỗi **30 phút**, và kiểm tra lại mỗi khi quay lại app / có mạng lại.
 * - Tự tải sẵn APK & xác minh SHA-256 + tên gói an toàn.
 * - **Device Owner / Root**: tự cài đè 100% âm thầm rồi tự mở lại app.
 * - **Máy Android thường (OPPO / Box thường)**: tự tải sẵn và tự bật hộp thoại đếm ngược ngắn để cài đặt ngay mà không cần vào Cấu hình bấm tìm.
 */
class AppUpdateCoordinator(
    private val configRepository: ConfigRepository,
    private val updateRepository: AppUpdateRepository,
    private val isInternetOnline: () -> Boolean,
    private val onLogEvent: (title: String, message: String, severity: EventSeverity) -> Unit = { _, _, _ -> },
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private var bgJob: Job? = null
    @Volatile private var lastCheckAtMs: Long = 0L
    @Volatile private var waitingPermissionResume: Boolean = false

    private val _state = MutableStateFlow(buildInitialState())
    val state: StateFlow<UpdateStateSnapshot> = _state.asStateFlow()

    init {
        scope.launch {
            configRepository.configFlow.collect { cfg ->
                val lockedV2 = isCurrentV2Locked()
                _state.update {
                    it.copy(
                        repoSlug = cfg.safeUpdateRepoSlug,
                        autoUpdateEnabled = if (lockedV2) false else cfg.autoUpdateEnabled,
                        installMode = updateRepository.detectInstallMode(),
                        availableRelease = if (lockedV2) null else it.availableRelease,
                        statusMessage = if (lockedV2) v2LockedMessage() else it.statusMessage,
                    )
                }
            }
        }
    }

    private fun isCurrentV2Locked(): Boolean = AppVersionComparator.isLegacyV2UpdateLocked(
        versionName = updateRepository.currentVersionName(),
        versionCode = updateRepository.currentVersionCode(),
    )

    private fun v2LockedMessage(): String =
        "Phiên bản dòng v2.x (v${updateRepository.currentVersionName()}) đã tắt cập nhật bản mới."

    fun startBackgroundLoop() {
        if (isCurrentV2Locked()) return
        if (bgJob?.isActive == true) return
        bgJob = scope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            while (isActive) {
                try {
                    if (isCurrentV2Locked()) break
                    val cfg = configRepository.getConfig()
                    if (cfg.autoUpdateEnabled && isInternetOnline()) {
                        checkAndPrepareUpdate(triggerSilentInstall = true, isManual = false)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Không để lỗi kiểm tra cập nhật ảnh hưởng vòng chấm công 24/7
                }
                delay(checkIntervalMs)
            }
        }
    }

    /** Tự kiểm tra ngầm khi mở lại app hoặc khi có mạng trở lại (chống gọi lặp trong 10 phút). */
    fun triggerBackgroundCheckIfDue(force: Boolean = false) {
        if (isCurrentV2Locked()) return
        val cfg = configRepository.getConfig()
        if (!cfg.autoUpdateEnabled) return
        if (waitingPermissionResume && _state.value.isDownloadedReady) {
            waitingPermissionResume = false
            scope.launch { downloadAndInstallNow(allowInteractiveFallback = true) }
            return
        }
        if (!isInternetOnline()) return
        val now = clockMillis()
        if (!force && lastCheckAtMs > 0L && (now - lastCheckAtMs) < RESUME_DEBOUNCE_MS) return
        scope.launch {
            runCatching { checkAndPrepareUpdate(triggerSilentInstall = true, isManual = false) }
        }
    }

    fun markAutoPrompted(versionCode: Int) {
        _state.update { it.copy(autoPromptedVersionCode = versionCode) }
    }

    fun dismissUpdateBanner(versionCode: Int) {
        _state.update { it.copy(dismissedVersionCode = versionCode, autoPromptedVersionCode = versionCode) }
    }

    suspend fun checkNow(autoInstallIfAvailable: Boolean = false): UpdateStateSnapshot {
        checkAndPrepareUpdate(triggerSilentInstall = autoInstallIfAvailable, isManual = true)
        return _state.value
    }

    suspend fun downloadAndInstallNow(
        allowInteractiveFallback: Boolean = true,
        forceInstall: Boolean = false,
        refreshLatestFirst: Boolean = false,
    ): Pair<Boolean, String> = opMutex.withLock {
        if (isCurrentV2Locked()) {
            val msg = v2LockedMessage()
            _state.update {
                it.copy(
                    isChecking = false,
                    isDownloading = false,
                    isInstalling = false,
                    availableRelease = null,
                    downloadedApkPath = null,
                    autoUpdateEnabled = false,
                    errorMessage = null,
                    statusMessage = msg,
                )
            }
            return@withLock false to msg
        }
        val cfg = configRepository.getConfig()
        val mode = updateRepository.detectInstallMode()
        var release = _state.value.availableRelease

        if (release == null || refreshLatestFirst || forceInstall) {
            _state.update { it.copy(isChecking = true, errorMessage = null, statusMessage = "Đang kiểm tra bản mới từ GitHub...") }
            val fetched = updateRepository.fetchLatestRelease(cfg.safeUpdateRepoSlug).getOrElse { err ->
                val msg = "Không kiểm tra được GitHub: ${err.message ?: "lỗi mạng"}"
                _state.update { it.copy(isChecking = false, errorMessage = msg) }
                return@withLock false to msg
            }
            _state.update { it.copy(isChecking = false) }
            if (fetched == null || (!forceInstall && !isRemoteNewer(fetched.versionCode, fetched.versionName))) {
                val msg = "Đang dùng bản mới nhất (v${updateRepository.currentVersionName()})."
                _state.update { it.copy(availableRelease = null, statusMessage = msg, errorMessage = null) }
                return@withLock true to msg
            }
            if (release?.versionCode != fetched.versionCode) {
                _state.update { it.copy(downloadedApkPath = null) }
            }
            release = fetched
            _state.update { it.copy(availableRelease = fetched) }
        }

        var apkPath = _state.value.downloadedApkPath
        if (!updateRepository.isDownloadedApkReady(apkPath)) {
            _state.update { it.copy(isDownloading = true, errorMessage = null, downloadedApkPath = null, statusMessage = "Đang tải v${release.versionName}...") }
            val dl = updateRepository.downloadAndVerifyApk(release).getOrElse { err ->
                val msg = "Tải bản cập nhật lỗi: ${err.message ?: "lỗi mạng"}"
                _state.update { it.copy(isDownloading = false, errorMessage = msg) }
                return@withLock false to msg
            }
            apkPath = dl
            _state.update { it.copy(isDownloading = false, downloadedApkPath = dl) }
        }
        val verifiedApkPath = apkPath ?: return@withLock (false to "Không tìm thấy tệp APK đã tải.")

        _state.update { it.copy(isInstalling = true, installMode = mode, statusMessage = "Đang cài đặt v${release.versionName}...") }
        val outcome = updateRepository.installApk(verifiedApkPath, allowInteractiveFallback)
        if (!outcome.success && outcome.message.contains("Cho phép từ nguồn này", ignoreCase = true)) {
            waitingPermissionResume = true
        }
        _state.update {
            it.copy(
                isInstalling = false,
                statusMessage = if (outcome.success) outcome.message else it.statusMessage,
                errorMessage = if (outcome.success) null else outcome.message,
            )
        }
        if (outcome.success) onLogEvent("Cập nhật", "v${release.versionName}: ${outcome.message}", EventSeverity.SUCCESS)
        outcome.success to outcome.message
    }

    internal suspend fun checkAndPrepareUpdate(triggerSilentInstall: Boolean, isManual: Boolean) = opMutex.withLock {
        if (isCurrentV2Locked()) {
            _state.update {
                it.copy(
                    isChecking = false,
                    isDownloading = false,
                    isInstalling = false,
                    availableRelease = null,
                    downloadedApkPath = null,
                    autoUpdateEnabled = false,
                    errorMessage = null,
                    statusMessage = v2LockedMessage(),
                )
            }
            return@withLock
        }
        lastCheckAtMs = clockMillis()
        val cfg = configRepository.getConfig()
        val mode = updateRepository.detectInstallMode()
        _state.update {
            it.copy(
                isChecking = true, installMode = mode, repoSlug = cfg.safeUpdateRepoSlug,
                errorMessage = if (isManual) null else it.errorMessage,
                statusMessage = if (isManual) "Đang kiểm tra bản mới từ ${cfg.safeUpdateRepoSlug}..." else it.statusMessage,
            )
        }

        val fetched = updateRepository.fetchLatestRelease(cfg.safeUpdateRepoSlug).getOrElse { err ->
            _state.update { it.copy(isChecking = false, errorMessage = if (isManual) "Không kiểm tra được GitHub: ${err.message ?: "lỗi mạng"}" else null) }
            return@withLock
        }

        if (fetched == null || !isRemoteNewer(fetched.versionCode, fetched.versionName)) {
            _state.update {
                it.copy(
                    isChecking = false, availableRelease = null, downloadedApkPath = null, errorMessage = null,
                    statusMessage = "Đang dùng bản mới nhất (v${updateRepository.currentVersionName()}).",
                )
            }
            return@withLock
        }

        val alreadyDownloaded = _state.value.availableRelease?.versionCode == fetched.versionCode && updateRepository.isDownloadedApkReady(_state.value.downloadedApkPath)
        val apkPath = if (alreadyDownloaded) {
            _state.value.downloadedApkPath!!
        } else {
            _state.update {
                it.copy(isChecking = false, availableRelease = fetched, isDownloading = true, statusMessage = "Phát hiện bản mới v${fetched.versionName} — đang tự tải APK...")
            }
            updateRepository.downloadAndVerifyApk(fetched).getOrElse { err ->
                _state.update { it.copy(isDownloading = false, errorMessage = "Tải v${fetched.versionName} lỗi: ${err.message}") }
                return@withLock
            }
        }

        _state.update {
            it.copy(
                isChecking = false, isDownloading = false, availableRelease = fetched, downloadedApkPath = apkPath,
                errorMessage = null, statusMessage = "Đã tự tải sẵn bản mới v${fetched.versionName} (${fetched.source}).",
            )
        }
        if (!alreadyDownloaded) onLogEvent("Cập nhật", "Đã tự tải sẵn bản mới v${fetched.versionName} từ GitHub.", EventSeverity.INFO)

        if (triggerSilentInstall && mode.isSilentCapable) {
            _state.update { it.copy(isInstalling = true, statusMessage = "Đang tự cài âm thầm v${fetched.versionName}...") }
            val outcome = updateRepository.installApk(apkPath, allowInteractiveFallback = false)
            _state.update { it.copy(isInstalling = false, statusMessage = outcome.message, errorMessage = if (outcome.success) null else outcome.message) }
            onLogEvent("Cập nhật", outcome.message, if (outcome.success) EventSeverity.SUCCESS else EventSeverity.WARNING)
        }
    }

    private fun isRemoteNewer(remoteCode: Int, remoteName: String): Boolean = AppVersionComparator.isNewer(
        remoteVersionCode = remoteCode, remoteVersionName = remoteName,
        currentVersionCode = updateRepository.currentVersionCode(), currentVersionName = updateRepository.currentVersionName(),
    )

    private fun buildInitialState(): UpdateStateSnapshot {
        val cfg = configRepository.getConfig()
        val lockedV2 = AppVersionComparator.isLegacyV2UpdateLocked(
            versionName = updateRepository.currentVersionName(),
            versionCode = updateRepository.currentVersionCode(),
        )
        return UpdateStateSnapshot(
            currentVersionCode = updateRepository.currentVersionCode(),
            currentVersionName = updateRepository.currentVersionName(),
            repoSlug = cfg.safeUpdateRepoSlug,
            autoUpdateEnabled = if (lockedV2) false else cfg.autoUpdateEnabled,
            installMode = updateRepository.detectInstallMode(),
            statusMessage = if (lockedV2) "Phiên bản dòng v2.x (v${updateRepository.currentVersionName()}) đã tắt cập nhật bản mới." else "",
        )
    }

    companion object {
        private const val DEFAULT_INITIAL_DELAY_MS = 6_000L
        private const val DEFAULT_CHECK_INTERVAL_MS = 20L * 60_000L
        private const val RESUME_DEBOUNCE_MS = 10L * 60_000L
    }
}
