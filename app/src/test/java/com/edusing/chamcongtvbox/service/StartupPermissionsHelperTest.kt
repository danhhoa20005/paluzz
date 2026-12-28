package com.edusing.chamcongtvbox.service

import android.os.Build
import com.edusing.chamcongtvbox.domain.model.StartupPermissionType
import com.edusing.chamcongtvbox.service.central.PaluzzCentralClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kiểm thử v3.5.0: Bỏ hoàn toàn khóa bắt buộc phải bật quyền (allMandatoryGranted luôn = true) & trích xuất IP Switch/Gateway. */
class StartupPermissionsHelperTest {

    @Test
    fun android15TvBox_missingAllPermissions_neverBlocksLoginOrRemoteSetup() {
        val snap = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = false,
            isDefaultHomeLauncher = false,
            canResolveOverlay = true,
            canResolveHome = true,
            ignoringBattery = false,
            canResolveBattery = true,
            notifGranted = false,
            installGranted = false,
            canResolveInstall = true,
            a11yGranted = false,
            canResolveA11y = true,
        )
        assertTrue(snap.allMandatoryGranted)
        assertEquals(0, snap.totalMandatoryCount)
        assertEquals(5, snap.companionItems.size)
        assertFalse(snap.isAccessibilityGranted)
        assertFalse(snap.isSystemHomeOsGranted)
        assertEquals(StartupPermissionType.REMOTE_ACCESSIBILITY, snap.nextPending?.type)
    }

    @Test
    fun android15TvBox_allOptionalPermissionsGranted_reportsCleanReadyState() {
        val fullSnap = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = true,
            isDefaultHomeLauncher = true,
            canResolveOverlay = true,
            canResolveHome = true,
            ignoringBattery = true,
            canResolveBattery = true,
            notifGranted = true,
            installGranted = true,
            canResolveInstall = true,
            a11yGranted = true,
            canResolveA11y = true,
        )
        assertTrue(fullSnap.allMandatoryGranted)
        assertNull(fullSnap.nextPending)
        assertEquals(0, fullSnap.totalMandatoryCount)
        assertEquals(5, fullSnap.companionItems.size)
        assertTrue(fullSnap.isAccessibilityGranted)
        assertTrue(fullSnap.isSystemHomeOsGranted)
    }

    @Test
    fun strippedTvRomWithoutAnySettingsActivities_neverSoftLocksDevice() {
        val snap = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = Build.VERSION_CODES.R,
            isTvDevice = true,
            canAutoBoot = false,
            isDefaultHomeLauncher = false,
            canResolveOverlay = false,
            canResolveHome = false,
            ignoringBattery = false,
            canResolveBattery = false,
            notifGranted = true,
            installGranted = false,
            canResolveInstall = false,
            a11yGranted = false,
            canResolveA11y = false,
        )
        assertTrue(snap.allMandatoryGranted)
        assertEquals(0, snap.totalMandatoryCount)
    }

    @Test
    fun procNetRouteAndArpParsers_extractDefaultSwitchGatewayIpAndMacCleanly() {
        val procRoutes = listOf(
            "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
            "eth0\t00000000\tFE01A8C0\t0003\t0\t0\t100\t00000000\t0\t0\t0"
        )
        assertEquals("192.168.1.254", PaluzzCentralClient.parseProcNetRouteDefaultGateway(procRoutes))

        val procArp = listOf(
            "IP address       HW type     Flags       HW address            Mask     Device",
            "192.168.1.254    0x1         0x2         1c:2b:3a:4d:5e:6f     *        eth0"
        )
        assertEquals("1C:2B:3A:4D:5E:6F", PaluzzCentralClient.parseProcNetArpMacForIp(procArp, "192.168.1.254"))
        assertEquals("172.16.5.1", PaluzzCentralClient.inferSubnetGatewayIp("172.16.5.88"))
    }

    @Test
    fun rattleFormalContracts_arpFlagsMulticastGatewayAndOtaCacheRecoveryInvariantsHold() {
        val arpLines = listOf(
            "IP address       HW type     Flags       HW address            Mask     Device",
            "192.168.50.1     0x1         0x0         aa:bb:cc:dd:ee:01     *        eth0",
            "192.168.50.2     0x1         0x2         01:00:5e:00:00:fb     *        eth0",
            "192.168.50.3     0x1         0x2         ff:ff:ff:ff:ff:ff     *        eth0",
            "192.168.50.254   0x1         0x6         02:c5:11:22:33:44     *        eth0",
        )
        assertEquals("", PaluzzCentralClient.parseProcNetArpMacForIp(arpLines, "192.168.50.1"))
        assertEquals("", PaluzzCentralClient.parseProcNetArpMacForIp(arpLines, "192.168.50.2"))
        assertEquals("", PaluzzCentralClient.parseProcNetArpMacForIp(arpLines, "192.168.50.3"))
        assertEquals("02:C5:11:22:33:44", PaluzzCentralClient.parseProcNetArpMacForIp(arpLines, "192.168.50.254"))

        assertEquals("192.168.50.254", PaluzzCentralClient.inferSubnetGatewayIp("192.168.50.1"))
        assertEquals("10.10.5.1", PaluzzCentralClient.inferSubnetGatewayIp("10.10.5.99"))
        assertEquals("", PaluzzCentralClient.inferSubnetGatewayIp("169.254.1.5"))
        assertEquals("", PaluzzCentralClient.inferSubnetGatewayIp("999.168.1.5"))

        // Rattle OTA Cache Eviction Recovery Contract: if OS deletes cached APK file, downloadAndInstallNow must re-download
        val tmpDir = java.nio.file.Files.createTempDirectory("paluzz-rattle-ota-").toFile()
        try {
            var downloadCalls = 0
            var installedFileExists = false
            val fakeConfigRepo = object : com.edusing.chamcongtvbox.domain.repository.ConfigRepository {
                private val cfg = com.edusing.chamcongtvbox.domain.model.AppConfig(apiDomain = "https://api.paluzz.com")
                override val configFlow = kotlinx.coroutines.flow.MutableStateFlow(cfg)
                override fun getConfig() = cfg
                override fun getBranding() = com.edusing.chamcongtvbox.domain.model.BrandingConfig.forMode(com.edusing.chamcongtvbox.domain.model.AppMode.PALUZZ)
                override suspend fun switchMode(targetMode: com.edusing.chamcongtvbox.domain.model.AppMode) = cfg
                override suspend fun saveConfig(config: com.edusing.chamcongtvbox.domain.model.AppConfig) {}
                override suspend fun upsertSavedAccount(account: com.edusing.chamcongtvbox.domain.model.SavedAccount) {}
                override suspend fun removeSavedAccount(username: String) {}
                override suspend fun updateDevices(devices: List<com.edusing.chamcongtvbox.domain.model.DeviceConfig>) {}
                override suspend fun setAutoStartRunning(running: Boolean) {}
                override suspend fun clearActiveCredentials() {}
            }
            val apkTarget = java.io.File(tmpDir, "chamcong_v3.5.2.apk")
            val fakeUpdateRepo = object : com.edusing.chamcongtvbox.domain.repository.AppUpdateRepository {
                override fun currentVersionCode(): Int = 30501
                override fun currentVersionName(): String = "3.5.1"
                override fun detectInstallMode() = com.edusing.chamcongtvbox.domain.model.UpdateInstallMode.SILENT_DEVICE_OWNER
                override fun isDownloadedApkReady(apkPath: String?): Boolean =
                    !apkPath.isNullOrBlank() && java.io.File(apkPath).let { it.isFile && it.length() > 100_000L }
                override suspend fun fetchLatestRelease(repoSlug: String) = Result.success(
                    com.edusing.chamcongtvbox.domain.model.UpdateReleaseInfo(
                        versionCode = 30502,
                        versionName = "3.5.2",
                        apkUrl = "https://example.com/chamcong_v3.5.2.apk",
                        sha256 = "",
                        notes = "Rattle test",
                        source = "github",
                    )
                )
                override suspend fun downloadAndVerifyApk(release: com.edusing.chamcongtvbox.domain.model.UpdateReleaseInfo): Result<String> {
                    downloadCalls++
                    apkTarget.writeBytes(ByteArray(120_000) { 0x50 })
                    return Result.success(apkTarget.absolutePath)
                }
                override suspend fun installApk(apkPath: String, allowInteractiveFallback: Boolean): com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome {
                    val f = java.io.File(apkPath)
                    installedFileExists = f.isFile && f.length() > 100_000L
                    return com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome(installedFileExists, "OK", silentStarted = true)
                }
            }

            kotlinx.coroutines.runBlocking {
                val coord = AppUpdateCoordinator(
                    configRepository = fakeConfigRepo,
                    updateRepository = fakeUpdateRepo,
                    isInternetOnline = { true },
                )
                coord.checkNow(autoInstallIfAvailable = false)
                assertEquals(1, downloadCalls)
                assertTrue(apkTarget.delete())
                val (ok, _) = coord.downloadAndInstallNow(allowInteractiveFallback = true, forceInstall = false, refreshLatestFirst = true)
                assertTrue("Must recover & re-download when cached APK was evicted by OS", ok)
                assertEquals(2, downloadCalls)
                assertTrue(installedFileExists)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun android15TvBoxManualInstall_tvSettingsNoFragmentArgsStubFilterAutoBootAndManifestContractsHold() {
        // 1. Stub Activity filter must reject fake Stub activities on com.android.tv.settings
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName("com.android.tv.settings.StubSettingsActivity"))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName("com.android.tv.settings.Settings\$EmptyStub"))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName(""))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName(null))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName("com.android.tv.settings.accessibility.AccessibilityActivity"))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isStubSettingsActivityName("com.android.tv.settings.MainSettings"))

        // 2. On Android TV (isTvDevice = true), openSettings fallback chain MUST NOT attach :settings:fragment_args_key (which causes 0ms finish() on HL2.0 Z3)
        val tvChain = com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.buildAccessibilitySettingsTargetSpecs(
            packageName = "com.edusing.chamcongtvbox",
            serviceClassName = "com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService",
            isTvDevice = true,
        )
        assertTrue(tvChain.size >= 4)
        assertTrue(tvChain.all { it.fragmentArgComponent == null })
        assertEquals(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, tvChain[0].action)
        assertEquals("com.android.tv.settings.accessibility.AccessibilityActivity", tvChain[1].targetClass)
        assertEquals("com.android.tv.settings.MainSettings", tvChain.last().targetClass)

        // 3. Manual TV Box install on locked Home ROM (isDefaultHomeLauncher = false, canResolveHome = true):
        // AUTO_LAUNCH_ON_BOOT must pass 100% when EITHER a11yGranted == true OR hasOverlayPermission (canAutoBoot) == true!
        val withA11yOnly = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = false,
            isDefaultHomeLauncher = false,
            canResolveOverlay = true,
            canResolveHome = true,
            ignoringBattery = false,
            canResolveBattery = false,
            notifGranted = false,
            installGranted = false,
            canResolveInstall = false,
            a11yGranted = true,
            canResolveA11y = true,
        )
        assertTrue(withA11yOnly.isAccessibilityGranted)
        assertTrue("a11yGranted=true must satisfy AUTO_LAUNCH_ON_BOOT on locked TV ROM", withA11yOnly.isSystemHomeOsGranted)

        val withOverlayOnly = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(35, hasOverlayPermission = true, isDefaultHomeLauncher = false, a11yGranted = false),
            isDefaultHomeLauncher = false,
            canResolveOverlay = true,
            canResolveHome = true,
            ignoringBattery = false,
            canResolveBattery = false,
            notifGranted = false,
            installGranted = false,
            canResolveInstall = false,
            a11yGranted = false,
            canResolveA11y = true,
        )
        assertTrue("hasOverlayPermission=true must satisfy AUTO_LAUNCH_ON_BOOT on locked TV ROM", withOverlayOnly.isSystemHomeOsGranted)

        // 4. ROLE_HOME self-cancel threshold increased to 2500ms
        assertEquals(2_500L, com.edusing.chamcongtvbox.presentation.MainActivity.ROLE_HOME_AUTO_CANCEL_THRESHOLD_MS)

        // 5. AndroidManifest.xml must declare WRITE_SECURE_SETTINGS and com.android.tv.settings in <queries>
        val manifestFile = sequenceOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }
        val manifestXml = manifestFile.readText()
        assertTrue(manifestXml.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(manifestXml.contains("com.android.tv.settings"))
    }
}
