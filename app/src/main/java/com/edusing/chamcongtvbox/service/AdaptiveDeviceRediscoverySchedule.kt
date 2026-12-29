package com.edusing.chamcongtvbox.service

import kotlin.math.ceil

/**
 * Ảnh chụp trạng thái bộ tự động dò lại thiết bị khi mất kết nối (hiển thị trên TV Box, Web LAN :8080 & Web Tổng CMIS).
 */
data class AutoRediscoverSnapshot(
    val active: Boolean = false,
    val intervalMinutes: Int = 1,
    val nextProbeInSeconds: Long = 0L,
    val consecutiveAttempts: Int = 0,
    val disconnectFrequency30m: Int = 0,
    val summaryText: String = "",
)

/**
 * Bộ lập lịch tự động dò lại thiết bị ngoại vi / máy chấm công khi bị ngắt kết nối với chu kỳ thích ứng
 * tăng dần từ **1 phút lên tối đa 30 phút** (`1p -> 2p -> 3p -> 5p -> 10p -> 15p -> 20p -> 30p`) tùy theo tần suất ngắt:
 *
 * 1. **Khi thiết bị đang chạy ổn định rồi mới bị ngắt kết nối (tần suất thấp 0–1 lần / 30 phút):**
 *    - Khởi điểm dò lại ngay từ mốc **1 phút**, nếu thiết bị vẫn tắt nguồn / đứt cáp thì tăng dần
 *      `1p -> 2p -> 3p -> 5p -> 10p -> 15p -> 20p -> 30p`.
 *    - Không bao giờ bỏ cuộc vĩnh viễn: ở mức trần **30 phút/lần**, Box vẫn duy trì tự dò 24/7 để ngay sáng hôm sau
 *      khi trường bật điện máy chấm công (kể cả bị router đổi IP DHCP mới) là Box tự dò thấy và trực lại.
 *
 * 2. **Khi thiết bị bị chập chờn rớt đi rớt lại liên tục (tần suất cao trong cửa sổ 30 phút):**
 *    - Tự động cộng bậc giãn nhịp khởi điểm theo tần suất rớt (`frequencyPenaltySteps`):
 *      * 2 lần rớt / 30p -> bắt đầu từ **2 phút**
 *      * 3 lần rớt / 30p -> bắt đầu từ **3 phút**
 *      * 4 lần rớt / 30p -> bắt đầu từ **5 phút**
 *      * >= 5 lần rớt / 30p -> bắt đầu từ **10 phút -> 15p -> 20p -> 30p**
 *    - Giúp bảo vệ chip mạng MCU cổng `5005` của máy chấm công và không gây bão quét LAN khi cáp mạng lỏng.
 *
 * 3. **Tự hồi phục về mức nhạy nhất (1 phút):**
 *    - Khi toàn bộ thiết bị kết nối ổn định liên tục `>= 10 phút`, hoặc khi mạng LAN của Box vừa cắm lại /
 *      người dùng bấm Dò thủ công -> xóa lịch sử phạt tần suất và đưa chu kỳ khởi điểm về **1 phút**.
 */
class AdaptiveDeviceRediscoverySchedule(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val disconnectTimestampsMs = ArrayDeque<Long>()
    private var active: Boolean = false
    private var consecutiveFailedProbes: Int = 0
    private var currentIntervalMinutes: Int = MIN_INTERVAL_MINUTES
    private var nextProbeAtMs: Long = 0L
    private var allConnectedSinceMs: Long = 0L
    private var lastRecordedDisconnectAtMs: Long = 0L

    /** Ghi nhận trạng thái đang thiếu/mất kết nối ít nhất 1 thiết bị; nếu chưa lên lịch thì hẹn nhịp dò đầu tiên (1p..10p tùy tần suất). */
    fun ensureScheduledOnDisconnect(nowMs: Long = clockMs()): AutoRediscoverSnapshot = synchronized(lock) {
        allConnectedSinceMs = 0L
        pruneOldDisconnectsLocked(nowMs)
        if (!active) {
            if (lastRecordedDisconnectAtMs == 0L || (nowMs - lastRecordedDisconnectAtMs) >= DISCONNECT_DEBOUNCE_MS) {
                disconnectTimestampsMs.addLast(nowMs)
                lastRecordedDisconnectAtMs = nowMs
                while (disconnectTimestampsMs.size > MAX_TRACKED_DISCONNECTS) {
                    disconnectTimestampsMs.removeFirst()
                }
            }
            active = true
            consecutiveFailedProbes = 0
            val stepIdx = computeEffectiveStepIndexLocked()
            currentIntervalMinutes = INTERVAL_STEPS_MINUTES[stepIdx]
            nextProbeAtMs = nowMs + currentIntervalMinutes * 60_000L
        }
        buildSnapshotLocked(nowMs)
    }

    /** Kiểm tra đã tới thời điểm thực hiện lượt tự động dò lại thiết bị chưa. */
    fun isProbeDue(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        active && nowMs >= nextProbeAtMs
    }

    /** Cập nhật kết quả sau 1 lượt tự động dò lại (`recoveredAll = true` nếu toàn bộ máy đã kết nối đủ). */
    fun onProbeCompleted(recoveredAll: Boolean, nowMs: Long = clockMs()): AutoRediscoverSnapshot = synchronized(lock) {
        pruneOldDisconnectsLocked(nowMs)
        if (recoveredAll) {
            active = false
            consecutiveFailedProbes = 0
            currentIntervalMinutes = MIN_INTERVAL_MINUTES
            nextProbeAtMs = 0L
            if (allConnectedSinceMs == 0L) allConnectedSinceMs = nowMs
        } else {
            active = true
            consecutiveFailedProbes = (consecutiveFailedProbes + 1).coerceAtMost(1_000)
            val stepIdx = computeEffectiveStepIndexLocked()
            currentIntervalMinutes = INTERVAL_STEPS_MINUTES[stepIdx]
            nextProbeAtMs = nowMs + currentIntervalMinutes * 60_000L
        }
        buildSnapshotLocked(nowMs)
    }

    /** Gọi định kỳ khi toàn bộ thiết bị đang kết nối đủ; giữ ổn định >= 10 phút sẽ xóa hoàn toàn lịch sử chập chờn. */
    fun onAllConnectedTick(nowMs: Long = clockMs()): AutoRediscoverSnapshot = synchronized(lock) {
        if (active) {
            active = false
            consecutiveFailedProbes = 0
            currentIntervalMinutes = MIN_INTERVAL_MINUTES
            nextProbeAtMs = 0L
        }
        if (allConnectedSinceMs == 0L) {
            allConnectedSinceMs = nowMs
        } else if ((nowMs - allConnectedSinceMs) >= STABLE_UPTIME_CLEAR_MS) {
            disconnectTimestampsMs.clear()
            lastRecordedDisconnectAtMs = 0L
        }
        pruneOldDisconnectsLocked(nowMs)
        buildSnapshotLocked(nowMs)
    }

    /** Đặt lại bộ đếm khi người dùng chủ động bấm Dò / Kết nối lại hoặc mạng LAN của TV Box vừa có lại. */
    fun reset(clearFrequencyHistory: Boolean = true, nowMs: Long = clockMs()): AutoRediscoverSnapshot = synchronized(lock) {
        active = false
        consecutiveFailedProbes = 0
        currentIntervalMinutes = MIN_INTERVAL_MINUTES
        nextProbeAtMs = 0L
        allConnectedSinceMs = 0L
        if (clearFrequencyHistory) {
            disconnectTimestampsMs.clear()
            lastRecordedDisconnectAtMs = 0L
        } else {
            pruneOldDisconnectsLocked(nowMs)
        }
        buildSnapshotLocked(nowMs)
    }

    fun snapshot(nowMs: Long = clockMs()): AutoRediscoverSnapshot = synchronized(lock) {
        pruneOldDisconnectsLocked(nowMs)
        buildSnapshotLocked(nowMs)
    }

    private fun pruneOldDisconnectsLocked(nowMs: Long) {
        while (disconnectTimestampsMs.isNotEmpty() && (nowMs - disconnectTimestampsMs.first()) > FREQUENCY_WINDOW_MS) {
            disconnectTimestampsMs.removeFirst()
        }
    }

    private fun computeEffectiveStepIndexLocked(): Int {
        val penalty = frequencyPenaltySteps(disconnectTimestampsMs.size)
        return (consecutiveFailedProbes + penalty).coerceIn(0, INTERVAL_STEPS_MINUTES.lastIndex)
    }

    private fun buildSnapshotLocked(nowMs: Long): AutoRediscoverSnapshot {
        if (!active) {
            return AutoRediscoverSnapshot(
                active = false,
                intervalMinutes = MIN_INTERVAL_MINUTES,
                nextProbeInSeconds = 0L,
                consecutiveAttempts = 0,
                disconnectFrequency30m = disconnectTimestampsMs.size,
                summaryText = "",
            )
        }
        val remainMs = (nextProbeAtMs - nowMs).coerceAtLeast(0L)
        val remainSec = ceil(remainMs / 1_000.0).toLong()
        val remainLabel = if (remainSec >= 60L) {
            val mins = ceil(remainSec / 60.0).toLong()
            "${mins}p"
        } else {
            "${remainSec}s"
        }
        val freq = disconnectTimestampsMs.size
        val freqHint = if (freq >= 2) " · ngắt ${freq} lần/30p" else ""
        return AutoRediscoverSnapshot(
            active = true,
            intervalMinutes = currentIntervalMinutes,
            nextProbeInSeconds = remainSec,
            consecutiveAttempts = consecutiveFailedProbes,
            disconnectFrequency30m = freq,
            summaryText = "Tự dò lại sau $remainLabel (chu kỳ ${currentIntervalMinutes}p$freqHint)",
        )
    }

    companion object {
        const val MIN_INTERVAL_MINUTES = 1
        const val MAX_INTERVAL_MINUTES = 30
        internal val INTERVAL_STEPS_MINUTES = intArrayOf(1, 2, 3, 5, 10, 15, 20, 30)
        internal const val FREQUENCY_WINDOW_MS = 30 * 60_000L
        internal const val STABLE_UPTIME_CLEAR_MS = 10 * 60_000L
        internal const val DISCONNECT_DEBOUNCE_MS = 15_000L
        private const val MAX_TRACKED_DISCONNECTS = 32

        internal fun frequencyPenaltySteps(disconnectsIn30m: Int): Int = when {
            disconnectsIn30m <= 1 -> 0 // Ổn định mới rớt -> bắt đầu từ 1 phút
            disconnectsIn30m == 2 -> 1 // Bắt đầu từ 2 phút
            disconnectsIn30m == 3 -> 2 // Bắt đầu từ 3 phút
            disconnectsIn30m == 4 -> 3 // Bắt đầu từ 5 phút
            else -> 4                  // Chập chờn nặng (>=5 lần/30p) -> bắt đầu từ 10 phút -> 15p -> 20p -> 30p
        }
    }
}
