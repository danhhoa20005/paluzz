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
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertTrue(BootReceiver.isBootAction(Intent.ACTION_REBOOT))
        assertTrue(BootReceiver.isBootAction("android.intent.action.QUICKBOOT_POWERON"))
        assertTrue(BootReceiver.isBootAction("com.htc.intent.action.QUICKBOOT_POWERON"))
        assertTrue(BootReceiver.isBootAction("com.intent.action.BOOT"))
        assertTrue(BootReceiver.isBootAction(SystemRebootAndBootBridge.ACTION_FORCE_BOOT_INTO_APP))
        assertFalse(BootReceiver.isBootAction(Intent.ACTION_AIRPLANE_MODE_CHANGED))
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
    }
}
