package com.edusing.chamcongtvbox.domain

import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.domain.model.AppVersionComparator
import com.edusing.chamcongtvbox.domain.model.BrandingConfig
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.SavedAccount
import com.edusing.chamcongtvbox.domain.model.UpdateInstallMode
import com.edusing.chamcongtvbox.domain.model.UpdateReleaseInfo
import com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome
import com.edusing.chamcongtvbox.domain.repository.AppUpdateRepository
import com.edusing.chamcongtvbox.domain.repository.ConfigRepository
import com.edusing.chamcongtvbox.service.AppUpdateCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyV2UpdateLockTest {

    @Test
    fun `isLegacyV2UpdateLocked blocks all 2_x versions and keeps 3_x active`() {
        assertFalse(AppVersionComparator.isLegacyV2UpdateLocked("1.6.0", 7))
        assertFalse(AppVersionComparator.isLegacyV2UpdateLocked("1.9.0", 12))

        assertTrue(AppVersionComparator.isLegacyV2UpdateLocked("2.0", 13))
        assertTrue(AppVersionComparator.isLegacyV2UpdateLocked("2.0.0", 13))
        assertTrue(AppVersionComparator.isLegacyV2UpdateLocked("v2.11.0", 26))
        assertTrue(AppVersionComparator.isLegacyV2UpdateLocked("2.14.0", 29))
        assertTrue(AppVersionComparator.isLegacyV2UpdateLocked("", 20500))

        assertFalse(AppVersionComparator.isLegacyV2UpdateLocked("3.0.0", 30000))
        assertFalse(AppVersionComparator.isLegacyV2UpdateLocked("3.5.9", 30509))
        assertFalse(AppVersionComparator.isLegacyV2UpdateLocked("3.6.1", 30601))
    }

    @Test
    fun `isNewer always returns false for 2_x devices even when remote is 3_6_1`() {
        assertFalse(
            AppVersionComparator.isNewer(
                remoteVersionCode = 30601,
                remoteVersionName = "3.6.1",
                currentVersionCode = 13,
                currentVersionName = "2.0.0",
            )
        )
        assertFalse(
            AppVersionComparator.isNewer(
                remoteVersionCode = 30601,
                remoteVersionName = "3.6.1",
                currentVersionCode = 29,
                currentVersionName = "2.14.0",
            )
        )
        assertFalse(
            AppVersionComparator.isNewer(
                remoteVersionCode = 13,
                remoteVersionName = "2.0.0",
                currentVersionCode = 13,
                currentVersionName = "2.0.0",
            )
        )
        assertFalse(
            AppVersionComparator.isNewer(
                remoteVersionCode = 13,
                remoteVersionName = "2.0.0",
                currentVersionCode = 26,
                currentVersionName = "2.11.0",
            )
        )
        assertTrue(
            AppVersionComparator.isNewer(
                remoteVersionCode = 30601,
                remoteVersionName = "3.6.1",
                currentVersionCode = 30600,
                currentVersionName = "3.6.0",
            )
        )
    }

    @Test
    fun `AppUpdateCoordinator refuses checkNow and forceInstall on 2_x build`() = runBlocking {
        var fetchCalled = 0
        val cfgFlow = MutableStateFlow(AppConfig(apiDomain = "https://api.paluzz.com", autoUpdateEnabled = true))
        val cfgRepo = object : ConfigRepository {
            override val configFlow: StateFlow<AppConfig> = cfgFlow
            override fun getConfig(): AppConfig = cfgFlow.value
            override fun getBranding(): BrandingConfig = BrandingConfig.forMode(cfgFlow.value.mode)
            override suspend fun switchMode(targetMode: AppMode): AppConfig = cfgFlow.value
            override suspend fun saveConfig(config: AppConfig) { cfgFlow.value = config }
            override suspend fun upsertSavedAccount(account: SavedAccount) = Unit
            override suspend fun removeSavedAccount(username: String) = Unit
            override suspend fun updateDevices(devices: List<DeviceConfig>) = Unit
            override suspend fun setAutoStartRunning(running: Boolean) = Unit
            override suspend fun clearActiveCredentials() = Unit
        }
        val updRepo = object : AppUpdateRepository {
            override fun currentVersionCode(): Int = 26
            override fun currentVersionName(): String = "2.11.0"
            override fun detectInstallMode(): UpdateInstallMode = UpdateInstallMode.SILENT_ROOT
            override fun isDownloadedApkReady(apkPath: String?): Boolean = false
            override suspend fun fetchLatestRelease(repoSlug: String): Result<UpdateReleaseInfo?> {
                fetchCalled++
                return Result.success(UpdateReleaseInfo(30601, "3.6.1", "https://example.com/app.apk"))
            }
            override suspend fun downloadAndVerifyApk(release: UpdateReleaseInfo): Result<String> =
                Result.failure(IllegalStateException("Must not download on v2.x"))
            override suspend fun installApk(apkPath: String, allowInteractiveFallback: Boolean): ApkInstallOutcome =
                ApkInstallOutcome(false, "Must not install on v2.x")
        }

        val coord = AppUpdateCoordinator(
            configRepository = cfgRepo,
            updateRepository = updRepo,
            isInternetOnline = { true },
            initialDelayMs = 0L,
        )
        val snap = coord.checkNow(autoInstallIfAvailable = true)
        assertNull(snap.availableRelease)
        assertFalse(snap.autoUpdateEnabled)
        assertEquals(0, fetchCalled)

        val (ok, msg) = coord.downloadAndInstallNow(forceInstall = true, refreshLatestFirst = true)
        assertFalse(ok)
        assertTrue(msg.contains("v2.x"))
        assertEquals(0, fetchCalled)
    }
}
