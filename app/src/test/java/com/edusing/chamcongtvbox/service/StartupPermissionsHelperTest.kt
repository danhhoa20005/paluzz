package com.edusing.chamcongtvbox.service

import android.os.Build
import com.edusing.chamcongtvbox.domain.model.StartupPermissionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kiểm thử cổng 2 Trụ cột Hệ thống Bắt buộc v3.3.0: (1) Trợ năng TV Box + (2) Thay thế Giao diện Hệ thống (Home OS). */
class StartupPermissionsHelperTest {

    @Test
    fun android15TvBox_missingBothPillars_blocksAndPrioritizesAccessibilityFirst() {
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
        assertFalse(snap.allMandatoryGranted)
        assertEquals(5, snap.totalMandatoryCount)
        assertEquals(0, snap.companionItems.size)
        assertEquals(0, snap.grantedMandatoryCount)
        assertFalse(snap.isAccessibilityGranted)
        assertFalse(snap.isSystemHomeOsGranted)
        assertEquals(StartupPermissionType.REMOTE_ACCESSIBILITY, snap.nextPending?.type)
    }

    @Test
    fun android15TvBox_overlayGrantedButNotDefaultHomeOs_stillBlocksAtSystemHomePillar() {
        val snap = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = true, // Overlay đã cấp nhưng CHƯA đặt làm Giao diện Hệ thống (Màn hình chính mặc định)
            isDefaultHomeLauncher = false,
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
        assertFalse(snap.allMandatoryGranted)
        assertEquals(5, snap.totalMandatoryCount)
        assertEquals(4, snap.grantedMandatoryCount)
        assertTrue(snap.isAccessibilityGranted)
        assertFalse(snap.isSystemHomeOsGranted)
        assertEquals(StartupPermissionType.AUTO_LAUNCH_ON_BOOT, snap.nextPending?.type)
    }

    @Test
    fun android15TvBox_onlyTwoPillarsGranted_stillBlocksLoginUntilAllFivePermissionsEnabled() {
        val partialSnap = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = 35,
            isTvDevice = true,
            canAutoBoot = true,
            isDefaultHomeLauncher = true,
            canResolveOverlay = true,
            canResolveHome = true,
            ignoringBattery = false,
            canResolveBattery = true,
            notifGranted = false,
            installGranted = false,
            canResolveInstall = true,
            a11yGranted = true,
            canResolveA11y = true,
        )
        assertFalse(partialSnap.allMandatoryGranted)
        assertEquals(5, partialSnap.totalMandatoryCount)
        assertEquals(2, partialSnap.grantedMandatoryCount)
        assertEquals(StartupPermissionType.BATTERY_UNRESTRICTED, partialSnap.nextPending?.type)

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
        assertEquals(5, fullSnap.totalMandatoryCount)
        assertEquals(5, fullSnap.grantedMandatoryCount)
        assertTrue(fullSnap.isAccessibilityGranted)
        assertTrue(fullSnap.isSystemHomeOsGranted)
    }

    @Test
    fun lockedLauncherTvRomWithoutHomeSettings_fallsBackSafelyToAutoBootOverlay() {
        val blockedOverlay = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isTvDevice = true,
            canAutoBoot = false,
            isDefaultHomeLauncher = false,
            canResolveOverlay = true,
            canResolveHome = false,
            ignoringBattery = false,
            canResolveBattery = false,
            notifGranted = true,
            installGranted = false,
            canResolveInstall = false,
            a11yGranted = true,
            canResolveA11y = true,
        )
        assertFalse(blockedOverlay.allMandatoryGranted)
        assertEquals(3, blockedOverlay.totalMandatoryCount)
        assertEquals(2, blockedOverlay.grantedMandatoryCount)
        assertEquals(StartupPermissionType.AUTO_LAUNCH_ON_BOOT, blockedOverlay.nextPending?.type)

        val unlockedOverlay = StartupPermissionsHelper.evaluateForCapabilities(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isTvDevice = true,
            canAutoBoot = true,
            isDefaultHomeLauncher = false,
            canResolveOverlay = true,
            canResolveHome = false,
            ignoringBattery = false,
            canResolveBattery = false,
            notifGranted = true,
            installGranted = false,
            canResolveInstall = false,
            a11yGranted = true,
            canResolveA11y = true,
        )
        assertTrue(unlockedOverlay.allMandatoryGranted)
        assertNull(unlockedOverlay.nextPending)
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
}
