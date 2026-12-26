package com.edusing.chamcongtvbox.service

import android.content.Intent
import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kiểm thử logic tự bật màn hình TV Box khi có điện lại theo từng đời Android (7–15) và sự kiện boot. */
class TvAutoBootHelperTest {

    @Test
    fun android7To9_canAutoLaunchWithoutExtraPermissions() {
        assertTrue(
            TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(
                sdkInt = Build.VERSION_CODES.P,
                hasOverlayPermission = false,
                isDefaultHomeLauncher = false,
            )
        )
    }

    @Test
    fun android10Plus_requiresOverlayOrDefaultHomeLauncher() {
        assertFalse(
            TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(
                sdkInt = Build.VERSION_CODES.Q,
                hasOverlayPermission = false,
                isDefaultHomeLauncher = false,
            )
        )
        assertTrue(
            TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(
                sdkInt = Build.VERSION_CODES.R,
                hasOverlayPermission = true,
                isDefaultHomeLauncher = false,
            )
        )
        assertTrue(
            TvAutoBootHelper.canAutoLaunchUiOnBootForSdk(
                sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                hasOverlayPermission = false,
                isDefaultHomeLauncher = true,
            )
        )
    }

    @Test
    fun bootReceiver_acceptsAllTvBoxBootActionsAndRejectsUnrelated() {
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_USER_UNLOCKED))
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_REBOOT))
        assertTrue(BootReceiver.isBootAction("android.intent.action.QUICKBOOT_POWERON"))
        assertTrue(BootReceiver.isBootAction("com.htc.intent.action.QUICKBOOT_POWERON"))
        assertTrue(BootReceiver.isBootAction("com.intent.action.BOOT"))
        assertTrue(BootReceiver.isBootAction(SystemRebootAndBootBridge.ACTION_FORCE_BOOT_INTO_APP))
        assertFalse(BootReceiver.isBootAction(Intent.ACTION_AIRPLANE_MODE_CHANGED))
    }

    @Test
    fun accessibilityPersistenceAndExternalLauncherIntercept_detectsLaunchersAndNeverBlocksSettings() {
        val pkg = "com.edusing.chamcongtvbox"
        val svcCls = "com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService"
        assertTrue(
            com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.matchesAccessibilityComponentList(
                packageName = pkg,
                serviceClassName = svcCls,
                enabledServicesRaw = "com.other/com.other.Svc:$pkg/.service.remote.TvRemoteAccessibilityService",
                accessibilityEnabledInt = 1,
            )
        )
        assertTrue(
            com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.matchesAccessibilityComponentList(
                packageName = pkg,
                serviceClassName = svcCls,
                enabledServicesRaw = "$pkg/$svcCls",
                accessibilityEnabledInt = 1,
            )
        )
        assertFalse(
            com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.matchesAccessibilityComponentList(
                packageName = pkg,
                serviceClassName = svcCls,
                enabledServicesRaw = "$pkg/$svcCls",
                accessibilityEnabledInt = 0,
            )
        )

        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.google.android.tvlauncher"))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.google.android.apps.tv.launcherx"))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.droidlogic.mboxlauncher"))
        assertTrue(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.softwinner.TvdLauncher"))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.android.tv.settings"))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.google.android.permissioncontroller"))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.android.packageinstaller"))
        assertFalse(com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService.isLikelyExternalHomeLauncherPackage("com.example.cardreader"))
    }

    @Test
    fun systemRebootPowerMenuMatcher_matchesRebootAndBlocksShutdownOrFactoryReset() {
        assertTrue(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Khởi động lại"))
        assertTrue(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Restart"))
        assertTrue(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Reboot"))
        assertFalse(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Tắt nguồn"))
        assertFalse(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Power off"))
        assertFalse(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Khôi phục cài đặt gốc"))
        assertFalse(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Factory reset"))
        assertFalse(SystemRebootAndBootBridge.isRebootMenuPositiveLabel("Huỷ"))
        assertTrue(SystemRebootAndBootBridge.isRebootConfirmDialogLabel("OK", windowHasRebootContext = true))
        assertFalse(SystemRebootAndBootBridge.isRebootConfirmDialogLabel("OK", windowHasRebootContext = false))

        // Tiêu đề hộp thoại không bấm được (isActionableControl=false hoặc isTitleViewId=true) không được che nút xác nhận OK
        org.junit.Assert.assertEquals(
            0,
            SystemRebootAndBootBridge.scoreRebootCandidateLabel("Khởi động lại", isActionableControl = false, isTitleViewId = false, windowHasRebootContext = true)
        )
        org.junit.Assert.assertEquals(
            0,
            SystemRebootAndBootBridge.scoreRebootCandidateLabel("Khởi động lại", isActionableControl = true, isTitleViewId = true, windowHasRebootContext = true)
        )
        assertTrue(
            SystemRebootAndBootBridge.scoreRebootCandidateLabel("OK", isActionableControl = true, isTitleViewId = false, windowHasRebootContext = true) >
                SystemRebootAndBootBridge.scoreRebootCandidateLabel("Khởi động lại", isActionableControl = true, isTitleViewId = false, windowHasRebootContext = true)
        )
        org.junit.Assert.assertEquals(
            0,
            SystemRebootAndBootBridge.scoreRebootCandidateLabel("Tắt nguồn", isActionableControl = true, isTitleViewId = false, windowHasRebootContext = true)
        )
    }

    @Test
    fun localAdbRebootHelper_framesAndVerifiesAospPacketsAndRsaTokenSignature() {
        val raw = LocalAdbRebootHelper.buildAdbMessage(0x4e45504f, 1, 0, "reboot:\u0000".toByteArray(Charsets.US_ASCII))
        val parsed = LocalAdbRebootHelper.readAdbPacket(java.io.ByteArrayInputStream(raw))
        org.junit.Assert.assertNotNull(parsed)
        org.junit.Assert.assertEquals(0x4e45504f, parsed!!.command)
        org.junit.Assert.assertEquals("reboot:\u0000", String(parsed.payload, Charsets.US_ASCII))

        val kp = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val msgBytes = "cmis-tvbox-adb-reboot".toByteArray(Charsets.UTF_8)
        val sha1Token = java.security.MessageDigest.getInstance("SHA-1").digest(msgBytes)
        val sigBytes = LocalAdbRebootHelper.signAdbAuthToken(kp.private, sha1Token)
        val verifier = java.security.Signature.getInstance("SHA1withRSA").apply {
            initVerify(kp.public)
            update(msgBytes)
        }
        assertTrue(verifier.verify(sigBytes))

        // Kiểm chứng v3.1.0: Mã hóa khóa RSA công khai chuẩn 524-byte libcrypto_utils AOSP cho ADB_AUTH_RSAPUBLICKEY & adb_keys
        val rsaPub = kp.public as java.security.interfaces.RSAPublicKey
        val pubBytes = LocalAdbRebootHelper.encodeAndroidRsaPublicKeyBytes(rsaPub)
        org.junit.Assert.assertEquals(524, pubBytes.size)
        val leBuf = java.nio.ByteBuffer.wrap(pubBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        org.junit.Assert.assertEquals(64, leBuf.getInt(0))
        org.junit.Assert.assertEquals(rsaPub.publicExponent.toInt(), leBuf.getInt(520))
        val pubLine = LocalAdbRebootHelper.encodeAndroidRsaPublicKeyLine(rsaPub, "chamcong@tvbox")
        assertTrue(pubLine.endsWith(" chamcong@tvbox"))
        org.junit.Assert.assertEquals(524, java.util.Base64.getDecoder().decode(pubLine.substringBefore(' ')).size)
    }

    @Test
    fun oneClickUnlockScript_andRootCandidates_coverAllThreeTvBoxPermissionGroups() {
        val suPaths = com.edusing.chamcongtvbox.data.local.AndroidApkInstaller.SU_CANDIDATES
        assertTrue(suPaths.contains("/debug_ramdisk/su"))
        assertTrue(suPaths.contains("/sbin/su"))
        assertTrue(suPaths.contains("/system/xbin/su"))
        assertTrue(suPaths.contains("/data/adb/ksu/bin/su"))
        assertTrue(suPaths.contains("/data/adb/ap/bin/su"))
        assertTrue(suPaths.contains("/system/xbin/rootshell"))

        val script = SystemRebootAndBootBridge.composeTvBoxUnlockShellScript(
            pkg = "com.edusing.chamcongtvbox",
            ownA11y = "com.edusing.chamcongtvbox/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService",
            deviceAdminClass = ".service.TvDeviceAdminReceiver",
            homeAliasClass = "com.edusing.chamcongtvbox.TvHomeLauncherAlias",
            siblingPkg = "com.example.cardreader",
            siblingA11y = "com.example.cardreader/com.example.cardreader.CardReaderAccessibilityService",
            currentServices = "com.other/com.other.A11y",
            adbPubLine = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo= chamcong@tvbox",
            sdkInt = Build.VERSION_CODES.TIRAMISU,
        )
        // Nhóm 1: Quyền nguồn & khởi động lại phần cứng từ xa (SELinux + Device Owner + ADB 5555 + Trợ năng)
        assertTrue(script.contains("setenforce 0"))
        assertTrue(script.contains("/data/misc/adb/adb_keys"))
        assertTrue(script.contains("persist.adb.tcp.port 5555"))
        assertTrue(script.contains("dpm set-device-owner com.edusing.chamcongtvbox/.service.TvDeviceAdminReceiver"))
        assertTrue(script.contains("WRITE_SECURE_SETTINGS"))
        assertTrue(script.contains("enabled_accessibility_services 'com.other/com.other.A11y:com.edusing.chamcongtvbox/com.edusing.chamcongtvbox.service.remote.TvRemoteAccessibilityService:com.example.cardreader/com.example.cardreader.CardReaderAccessibilityService'"))
        // Nhóm 2: Tự cập nhật phiên bản mới ngầm 100%
        assertTrue(script.contains("REQUEST_INSTALL_PACKAGES allow"))
        assertTrue(script.contains("SYSTEM_ALERT_WINDOW allow"))
        assertTrue(script.contains("deviceidle whitelist +com.edusing.chamcongtvbox"))
        // Nhóm 3: Tắt ngủ Wi-Fi/HDMI & ép vào thẳng màn hình Chấm công khi bật điện
        assertTrue(script.contains("set-home-activity com.edusing.chamcongtvbox/com.edusing.chamcongtvbox.TvHomeLauncherAlias"))
        assertTrue(script.contains("stay_on_while_plugged_in 7"))
        assertTrue(script.contains("wifi_sleep_policy 2"))
        assertTrue(script.contains("hdmi_control_auto_device_off_enabled 0"))
        assertTrue(script.contains("screensaver_enabled 0"))

        val rootedSnap = SystemRebootAndBootBridge.buildRootStatusSnapshot(isRooted = true, isDevOwner = false, isTestKeysRom = true, rootSource = "/system/xbin/su")
        assertTrue(rootedSnap.checked && rootedSnap.isRooted)
        org.junit.Assert.assertEquals("Đã Root", rootedSnap.shortLabel)
        assertTrue(rootedSnap.detailLabel.contains("/system/xbin/su"))

        val fakeTestKeysSnap = SystemRebootAndBootBridge.buildRootStatusSnapshot(isRooted = false, isDevOwner = false, isTestKeysRom = true, rootSource = "su")
        assertTrue(fakeTestKeysSnap.checked && !fakeTestKeysSnap.isRooted)
        org.junit.Assert.assertEquals("Chưa Root", fakeTestKeysSnap.shortLabel)
        assertTrue(fakeTestKeysSnap.detailLabel.contains("test-keys"))
    }

    @Test
    fun siblingCmisHomePackage_preventsDualAppRoleHomeDeadlockAndBlocksStockLaunchers() {
        val ownPkg = "com.edusing.chamcongtvbox"
        assertTrue(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, "com.edusing.chamcongtvbox"))
        assertTrue(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, "com.example.cardreader"))
        assertFalse(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, "com.google.android.tvlauncher"))
        assertFalse(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, "com.droidlogic.mboxlauncher"))
        assertFalse(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, null))
        assertFalse(TvAutoBootHelper.isTrustedCmisHomePackage(ownPkg, ""))
    }
}
