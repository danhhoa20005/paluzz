package com.edusing.chamcongtvbox.domain.usecase

import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.EventSeverity
import com.edusing.chamcongtvbox.domain.repository.AttendanceRepository
import com.edusing.chamcongtvbox.domain.repository.PendingCheckInStorage
import com.edusing.chamcongtvbox.domain.repository.StoredPendingCheckIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Kết quả xả hàng đợi đẩy bù điểm danh sau khi Internet phục hồi. */
data class FlushPendingOutcome(
    val events: List<PolledEventItem> = emptyList(),
    val authError: Boolean = false,
)

/**
 * Hàng đợi lưu đệm ngoại tuyến (100% pure Kotlin + bền vững qua mất điện nhờ [PendingCheckInStorage]):
 * - Giữ an toàn tối đa 500 lượt chấm công khi rớt Internet tạm thời (chống trùng theo `cardId`).
 * - Miễn nhiễm với lỗi nhảy đồng hồ RTC (`1970-01-01` -> `2026+`) trên các Android TV Box không có pin CMOS:
 *   tự nâng cấp mốc giờ các lượt quẹt trước khi có NTP thay vì xóa nhầm vì tưởng quá hạn 24h, và chống hiệu số âm chặn nhầm lượt quẹt hợp lệ.
 * - Khi gặp lỗi hết hạn phiên (`401`/`403` `isAuthError`), giữ nguyên toàn bộ bản ghi trong hàng đợi và dừng vòng đẩy bù
 *   để hệ thống tự đăng nhập lại rồi đẩy bù đủ 100% (tuyệt đối không xóa mất dữ liệu điểm danh).
 */
internal class PendingCheckInQueue(
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val storage: PendingCheckInStorage = PendingCheckInStorage.NoOp,
) {
    private val items = ArrayDeque<StoredPendingCheckIn>().apply {
        val loaded = runCatching { storage.loadAll() }.getOrDefault(emptyList())
        val now = clockMillis()
        loaded.takeLast(MAX_QUEUE_SIZE).forEach(::addLast)
        if (isWallClockSane(now)) {
            upgradePreNtpTimestampsInDeque(this, now)
            while (isNotEmpty() && isWallClockSane(first().queuedAtMs) && (now - first().queuedAtMs) > MAX_AGE_MS) {
                removeFirst()
            }
        }
    }
    private val flushMutex = Mutex()

    val size: Int get() = synchronized(items) { items.size }

    fun clear() {
        synchronized(items) {
            items.clear()
            persistLocked()
        }
    }

    fun enqueue(
        cardId: String,
        device: DeviceConfig,
        userName: String,
        dedupWindowMs: Long,
        deviceTimeText: String = "",
        deviceEpochMs: Long = 0L,
    ): Boolean {
        val now = clockMillis()
        synchronized(items) {
            val upgraded = upgradePreNtpTimestampsLocked(now)
            val beforePrune = items.size
            pruneExpiredLocked(now)
            val hasSaneDeviceEpoch = isWallClockSane(deviceEpochMs)
            val dup = items.any { rec ->
                if (rec.cardId != cardId) return@any false
                if (hasSaneDeviceEpoch && isWallClockSane(rec.deviceEpochMs)) {
                    kotlin.math.abs(deviceEpochMs - rec.deviceEpochMs) < dedupWindowMs
                } else {
                    if (isWallClockSane(now) != isWallClockSane(rec.queuedAtMs)) return@any false
                    val delta = now - rec.queuedAtMs
                    delta in 0L until dedupWindowMs
                }
            }
            if (dup) {
                if (upgraded || items.size != beforePrune) persistLocked()
                return false
            }
            if (items.size >= MAX_QUEUE_SIZE) items.removeFirst()
            items.addLast(
                StoredPendingCheckIn(
                    cardId = cardId,
                    device = device,
                    userName = userName,
                    queuedAtMs = now,
                    deviceTimeText = deviceTimeText,
                    deviceEpochMs = deviceEpochMs,
                )
            )
            persistLocked()
            return true
        }
    }

    suspend fun flush(
        apiDomain: String,
        accountId: String,
        attendanceRepository: AttendanceRepository,
        onAccepted: (cardId: String) -> Unit,
    ): FlushPendingOutcome = flushMutex.withLock {
        val snapshot = synchronized(items) {
            val now = clockMillis()
            val upgraded = upgradePreNtpTimestampsLocked(now)
            val before = items.size
            pruneExpiredLocked(now)
            if (upgraded || items.size != before) persistLocked()
            items.toList()
        }
        if (snapshot.isEmpty()) return@withLock FlushPendingOutcome()

        val events = mutableListOf<PolledEventItem>()
        var authError = false

        for (rec in snapshot) {
            val res = attendanceRepository.submitCheckInOut(
                apiDomain = apiDomain,
                accountId = accountId,
                studentCardId = rec.cardId,
                device = rec.device,
                recordedTimeText = rec.deviceTimeText,
                recordedEpochMs = rec.deviceEpochMs,
            )
            if (res.success) {
                synchronized(items) {
                    items.remove(rec)
                    persistLocked()
                }
                onAccepted(rec.cardId)
                val originNote = if (rec.deviceTimeText.isNotBlank()) " (chấm lúc ${rec.deviceTimeText})" else ""
                events.add(
                    PolledEventItem(
                        timeText = rec.deviceTimeText.ifBlank { res.serverTimeFormatted },
                        deviceName = rec.device.displayName,
                        cardId = rec.cardId,
                        userName = rec.userName,
                        message = "Đẩy bù thành công$originNote: ${res.message.ifBlank { "Điểm danh OK" }}",
                        severity = EventSeverity.SUCCESS,
                    )
                )
            } else if (res.isRetryableNetworkError) {
                break
            } else if (res.isAuthError) {
                // Giữ nguyên 100% lượt chấm trong hàng đợi để sau khi tự đăng nhập lại sẽ đẩy bù đầy đủ
                authError = true
                break
            } else {
                synchronized(items) {
                    items.remove(rec)
                    persistLocked()
                }
                events.add(
                    PolledEventItem(
                        timeText = res.serverTimeFormatted,
                        deviceName = rec.device.displayName,
                        cardId = rec.cardId,
                        userName = rec.userName,
                        message = res.message.ifBlank { "Đẩy bù thất bại" },
                        severity = EventSeverity.ERROR,
                    )
                )
            }
        }
        FlushPendingOutcome(events = events, authError = authError)
    }

    private fun upgradePreNtpTimestampsLocked(nowMs: Long): Boolean {
        return upgradePreNtpTimestampsInDeque(items, nowMs)
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        if (!isWallClockSane(nowMs)) return
        while (items.isNotEmpty() && isWallClockSane(items.first().queuedAtMs) && (nowMs - items.first().queuedAtMs) > MAX_AGE_MS) {
            items.removeFirst()
        }
    }

    private fun persistLocked() {
        runCatching { storage.saveAll(items.toList()) }
    }

    companion object {
        private const val MAX_QUEUE_SIZE = 5_000
        private const val MAX_AGE_MS = 7L * 24 * 60 * 60_000L
        // Mốc đồng hồ hợp lệ tối thiểu (2023-01-01 00:00:00 UTC) chống lỗi RTC 1970 khi TV Box mất điện
        internal const val MIN_SANE_WALL_CLOCK_MS = 1_672_531_200_000L

        internal fun isWallClockSane(epochMs: Long): Boolean = epochMs >= MIN_SANE_WALL_CLOCK_MS

        private fun upgradePreNtpTimestampsInDeque(deque: ArrayDeque<StoredPendingCheckIn>, nowMs: Long): Boolean {
            if (!isWallClockSane(nowMs)) return false
            val hasPreNtp = deque.any { !isWallClockSane(it.queuedAtMs) }
            if (!hasPreNtp) return false
            val maxPreNtp = deque.filter { !isWallClockSane(it.queuedAtMs) }.maxOfOrNull { it.queuedAtMs } ?: 0L
            val upgradedList = deque.map { item ->
                if (isWallClockSane(item.queuedAtMs)) {
                    item
                } else {
                    val relativeAgeMs = (maxPreNtp - item.queuedAtMs).coerceIn(0L, 12L * 3600_000L)
                    item.copy(queuedAtMs = (nowMs - relativeAgeMs).coerceAtLeast(MIN_SANE_WALL_CLOCK_MS))
                }
            }
            deque.clear()
            upgradedList.forEach(deque::addLast)
            return true
        }
    }
}
