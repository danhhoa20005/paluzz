package com.edusing.chamcongtvbox.domain.model

import java.util.Calendar
import java.util.TimeZone

/**
 * Một bản ghi lượt chấm công đọc từ bộ nhớ máy chấm công.
 */
data class AttendanceLog(
    val enrollNumber: Int,
    val verifyMode: Int,
    val inOutMode: Int,
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val rawCardId: String = "",
) {
    val cardIdString: String get() = rawCardId.ifBlank { enrollNumber.toString() }

    /** Định dạng thời gian theo đồng hồ máy chấm công (`HH:mm:ss dd/MM/yyyy`). */
    fun formattedDeviceTime(): String =
        "%02d:%02d:%02d %02d/%02d/%04d".format(hour, minute, second, day, month, year)

    /** Chuỗi ISO-8601 theo múi giờ Việt Nam (`+07:00`) để đính kèm khi đẩy bù dữ liệu lưu từ máy chấm công. */
    fun isoVietnamTime(): String =
        if (year in 2023..2100 && month in 1..12 && day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..59) {
            "%04d-%02d-%02dT%02d:%02d:%02d+07:00".format(year, month, day, hour, minute, second)
        } else {
            ""
        }

    /** Đổi mốc thời gian gốc trên máy chấm công sang Epoch Millis (múi giờ `Asia/Ho_Chi_Minh`). */
    fun toVietnamEpochMillis(): Long? {
        if (year !in 2023..2100 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        return runCatching {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Ho_Chi_Minh")).apply {
                isLenient = false
                set(Calendar.YEAR, year)
                set(Calendar.MONTH, month - 1)
                set(Calendar.DAY_OF_MONTH, day)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, second)
                set(Calendar.MILLISECOND, 0)
            }
            cal.timeInMillis
        }.getOrNull()
    }
}

/**
 * Kết quả gửi một lượt chấm công lên máy chủ.
 */
data class ServerCheckInResult(
    val success: Boolean,
    val serverTimeFormatted: String,
    val serverTimeMillis: Long,
    val message: String,
    val isAuthError: Boolean = false,
    val isRetryableNetworkError: Boolean = false,
)

/** Mức độ hiển thị màu cho từng dòng nhật ký trực tiếp. */
enum class EventSeverity {
    INFO,
    SUCCESS,
    WARNING,
    ERROR,
}

/**
 * Một dòng hiển thị trong khung Nhật ký điểm danh trực tiếp trên màn hình chính.
 */
data class LiveEventEntry(
    val id: Long,
    val timeText: String,
    val deviceName: String,
    val cardId: String,
    val userName: String = "",
    val message: String,
    val severity: EventSeverity,
)
