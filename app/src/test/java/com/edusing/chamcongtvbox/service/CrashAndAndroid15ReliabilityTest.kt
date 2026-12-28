package com.edusing.chamcongtvbox.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashAndAndroid15ReliabilityTest {

    @Test
    fun monotonicBootRestart_resetsCounterAcrossHardwareRebootBootIdChange() {
        // Giả lập phiên boot trước đã chạm ngưỡng 5 lần crash liên tiếp
        val exhaustedPrevBoot = listOf(10_000L, 20_000L, 30_000L, 40_000L, 50_000L)
        val sameBoot = CrashRecoveryHandler.evaluateMonotonicBootRestart(
            recentElapsedTimestampsMs = exhaustedPrevBoot,
            nowElapsedMs = 55_000L,
            savedBootId = "boot-uuid-1",
            currentBootId = "boot-uuid-1",
        )
        assertFalse("Cùng boot_id quá 5 lần trong 120s phải tạm dừng tự hồi sinh", sameBoot.allowRestart)

        // Khi rút điện cắm lại (boot_id mới), bộ đếm phải tự mở khóa ngay
        val freshBoot = CrashRecoveryHandler.evaluateMonotonicBootRestart(
            recentElapsedTimestampsMs = exhaustedPrevBoot,
            nowElapsedMs = 8_000L,
            savedBootId = "boot-uuid-1",
            currentBootId = "boot-uuid-2",
        )
        assertTrue("Khởi động lại nguồn phần cứng (boot_id mới) phải cho phép hồi sinh lại", freshBoot.allowRestart)
        assertEquals(listOf(8_000L), freshBoot.updatedTimestamps)
    }

    @Test
    fun monotonicBootRestart_resetsWhenElapsedRealtimeRewindsEvenWithoutBootId() {
        val prevHistory = listOf(80_000L, 85_000L, 90_000L, 95_000L, 100_000L)
        val decision = CrashRecoveryHandler.evaluateMonotonicBootRestart(
            recentElapsedTimestampsMs = prevHistory,
            nowElapsedMs = 4_500L,
            savedBootId = "",
            currentBootId = "",
        )
        assertTrue(decision.allowRestart)
        assertEquals(listOf(4_500L), decision.updatedTimestamps)
    }

    @Test
    fun rebootThreePillarsGuard_blocksRebootUntilAccessibilityHomeAndBatteryAreAllEnabled() {
        val missingAll = SystemRebootAndBootBridge.evaluateThreePillarsForRebootState(
            a11yEnabled = false,
            isHomeLauncher = false,
            batteryOptimizationIgnored = false,
            isDeviceOwner = false,
        )
        assertFalse(missingAll.ready)
        assertEquals(3, missingAll.missingLabels.size)
        assertTrue(missingAll.denialMessage.contains("Bật Trợ năng TV Box"))
        assertTrue(missingAll.denialMessage.contains("Cài làm Màn hình chính"))
        assertTrue(missingAll.denialMessage.contains("Tắt tối ưu hóa Pin"))

        val missingBatteryOnly = SystemRebootAndBootBridge.evaluateThreePillarsForRebootState(
            a11yEnabled = true,
            isHomeLauncher = true,
            batteryOptimizationIgnored = false,
            isDeviceOwner = false,
        )
        assertFalse(missingBatteryOnly.ready)
        assertEquals(listOf("Tắt tối ưu hóa Pin"), missingBatteryOnly.missingLabels)

        val missingHomeOnly = SystemRebootAndBootBridge.evaluateThreePillarsForRebootState(
            a11yEnabled = true,
            isHomeLauncher = false,
            batteryOptimizationIgnored = true,
            isDeviceOwner = false,
        )
        assertFalse(missingHomeOnly.ready)
        assertEquals(listOf("Cài làm Màn hình chính"), missingHomeOnly.missingLabels)

        val allThreeReady = SystemRebootAndBootBridge.evaluateThreePillarsForRebootState(
            a11yEnabled = true,
            isHomeLauncher = true,
            batteryOptimizationIgnored = true,
            isDeviceOwner = false,
        )
        assertTrue(allThreeReady.ready)
        assertTrue(allThreeReady.missingLabels.isEmpty())
        assertEquals("", allThreeReady.denialMessage)

        val deviceOwnerBypass = SystemRebootAndBootBridge.evaluateThreePillarsForRebootState(
            a11yEnabled = false,
            isHomeLauncher = false,
            batteryOptimizationIgnored = false,
            isDeviceOwner = true,
        )
        assertTrue(deviceOwnerBypass.ready)
    }
}
