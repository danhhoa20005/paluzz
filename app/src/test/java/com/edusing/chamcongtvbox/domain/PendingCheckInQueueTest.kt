package com.edusing.chamcongtvbox.domain

import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceHeartbeatItem
import com.edusing.chamcongtvbox.domain.model.ServerCheckInResult
import com.edusing.chamcongtvbox.domain.repository.AttendanceRepository
import com.edusing.chamcongtvbox.domain.repository.PendingCheckInStorage
import com.edusing.chamcongtvbox.domain.repository.StoredPendingCheckIn
import com.edusing.chamcongtvbox.domain.usecase.PendingCheckInQueue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kiểm thử chống mất dữ liệu điểm danh ngoại tuyến trong vận hành thực tế 24/7:
 * 1. Mất điện làm đồng hồ TV Box reset về năm 1970 trước khi đồng bộ NTP 2026+ -> tuyệt đối không xóa nhầm vì tưởng quá hạn 24h.
 * 2. Hiệu số thời gian âm khi mất điện chập chờn -> tuyệt đối không chặn nhầm lượt quẹt mới.
 * 3. Hết hạn phiên JWT (HTTP 401/403 isAuthError) hoặc quá tải giờ cao điểm (HTTP 429/408 isRetryableNetworkError) -> giữ nguyên 100% hàng đợi.
 */
class PendingCheckInQueueTest {

    private val gateDevice = DeviceConfig(ip = "192.168.1.201", name = "Cổng chính")

    private class InMemoryPendingStorage : PendingCheckInStorage {
        var records: List<StoredPendingCheckIn> = emptyList()
        override fun loadAll(): List<StoredPendingCheckIn> = records
        override fun saveAll(items: List<StoredPendingCheckIn>) {
            records = items
        }
    }

    private class StubAttendanceRepo(
        private val handler: (String) -> ServerCheckInResult,
    ) : AttendanceRepository {
        override suspend fun submitCheckInOut(
            apiDomain: String,
            accountId: String,
            studentCardId: String,
            device: DeviceConfig,
        ): ServerCheckInResult = handler(studentCardId)

        override suspend fun sendHeartbeat(
            apiDomain: String,
            accountId: String,
            primaryMachineNo: Int,
            running: Boolean,
            devices: List<DeviceHeartbeatItem>,
        ) = Unit

        override fun lastKnownServerTimeMillis(): Long? = null
    }

    @Test
    fun preNtp1970CheckIns_surviveClockJumpTo2026_andFlush100Percent() = runTest {
        val storage = InMemoryPendingStorage()
        // TV Box vừa lên điện chưa có mạng NTP: đồng hồ đang ở năm 1970 (45 giây sau boot)
        var clockMs = 45_000L
        val queue = PendingCheckInQueue(clockMillis = { clockMs }, storage = storage)

        assertTrue(queue.enqueue("HS_001", gateDevice, "Nguyễn Văn A", dedupWindowMs = 60_000L))
        clockMs = 52_000L
        assertTrue(queue.enqueue("HS_002", gateDevice, "Trần Thị B", dedupWindowMs = 60_000L))
        assertEquals(2, queue.size)

        // 3 phút sau trường có Internet & NTP nhảy vọt lên năm 2026 (> 56 năm chênh lệch!)
        clockMs = 1_798_275_000_000L
        val flushedCards = mutableListOf<String>()
        val repo = StubAttendanceRepo { cardId ->
            flushedCards.add(cardId)
            ServerCheckInResult(
                success = true,
                serverTimeFormatted = "07:05:00 26/12/2026",
                serverTimeMillis = clockMs,
                message = "Điểm danh thành công",
            )
        }

        val accepted = mutableListOf<String>()
        val outcome = queue.flush("https://api.diemdanhhs.com", "acc_school", repo) { accepted.add(it) }

        assertFalse(outcome.authError)
        assertEquals(listOf("HS_001", "HS_002"), flushedCards)
        assertEquals(listOf("HS_001", "HS_002"), accepted)
        assertEquals(0, queue.size)
        assertTrue(storage.records.isEmpty())
    }

    @Test
    fun negativeClockRollbackTo1970_doesNotSuppressValidCheckInAsDuplicate() {
        val storage = InMemoryPendingStorage()
        var clockMs = 1_798_275_000_000L
        val queue = PendingCheckInQueue(clockMillis = { clockMs }, storage = storage)

        assertTrue(queue.enqueue("HS_777", gateDevice, "Lê Văn C", dedupWindowMs = 60_000L))
        // Giả lập sập nguồn khởi động lại từ đĩa nhưng đồng hồ bị lùi về 1970 (30_000 ms)
        clockMs = 30_000L
        val rebootedQueue = PendingCheckInQueue(clockMillis = { clockMs }, storage = storage)
        assertTrue(
            "Đồng hồ bị lùi về 1970 không được sinh delta âm chặn nhầm lượt quẹt mới",
            rebootedQueue.enqueue("HS_777", gateDevice, "Lê Văn C", dedupWindowMs = 60_000L)
        )
        assertEquals(2, rebootedQueue.size)
    }

    @Test
    fun auth401AndRateLimit429_retainAllQueuedRecordsWithoutDataLoss() = runTest {
        val storage = InMemoryPendingStorage()
        var clockMs = 1_798_275_100_000L
        val queue = PendingCheckInQueue(clockMillis = { clockMs }, storage = storage)

        assertTrue(queue.enqueue("HS_101", gateDevice, "Học sinh 1", dedupWindowMs = 30_000L))
        assertTrue(queue.enqueue("HS_102", gateDevice, "Học sinh 2", dedupWindowMs = 30_000L))
        assertEquals(2, queue.size)

        // Lần 1: Token hết hạn (HTTP 401 -> isAuthError = true) => PHẢI giữ nguyên cả 2 bản ghi!
        val authFailRepo = StubAttendanceRepo {
            ServerCheckInResult(
                success = false,
                serverTimeFormatted = "",
                serverTimeMillis = clockMs,
                message = "HTTP 401 Unauthorized",
                isAuthError = true,
            )
        }
        val out401 = queue.flush("https://api.diemdanhhs.com", "acc_school", authFailRepo) {}
        assertTrue(out401.authError)
        assertEquals("Gặp lỗi 401 tuyệt đối không được xóa mất lượt chấm công trong hàng đợi", 2, queue.size)
        assertEquals(2, storage.records.size)

        // Lần 2: Quá tải giờ cao điểm (HTTP 429 -> isRetryableNetworkError = true) => vẫn giữ nguyên cả 2 bản ghi!
        val rateLimitRepo = StubAttendanceRepo {
            ServerCheckInResult(
                success = false,
                serverTimeFormatted = "",
                serverTimeMillis = clockMs,
                message = "HTTP 429 Too Many Requests",
                isRetryableNetworkError = true,
            )
        }
        val out429 = queue.flush("https://api.diemdanhhs.com", "acc_school", rateLimitRepo) {}
        assertFalse(out429.authError)
        assertEquals(2, queue.size)

        // Lần 3: Sau khi tự đăng nhập lại thành công => đẩy bù đủ 100% cả 2 học sinh!
        val okRepo = StubAttendanceRepo {
            ServerCheckInResult(
                success = true,
                serverTimeFormatted = "07:10:00 26/12/2026",
                serverTimeMillis = clockMs,
                message = "OK",
            )
        }
        val accepted = mutableListOf<String>()
        val outOk = queue.flush("https://api.diemdanhhs.com", "acc_school", okRepo) { accepted.add(it) }
        assertFalse(outOk.authError)
        assertEquals(listOf("HS_101", "HS_102"), accepted)
        assertEquals(0, queue.size)
    }
}
