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
}
