package com.edusing.chamcongtvbox.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.edusing.chamcongtvbox.AttendanceTvApp

/**
 * Cơ chế tự hồi sinh sau sự cố crash không lường trước dành cho TV Box chạy mù 24/7 (không màn hình):
 * - Bắt mọi `UncaughtException`, hẹn `AlarmManager` khởi chạy lại `AttendanceForegroundService` sau 3 giây.
 * - Có bộ đếm chống vòng lặp crash (tối đa 5 lần trong 2 phút) để tránh treo thiết bị nếu gặp lỗi phần cứng.
 */
object CrashRecoveryHandler {

    private const val TAG = "CrashRecoveryHandler"
    private const val PREFS_NAME = "chamcong_crash_guard_v1"
    private const val KEY_TIMESTAMPS = "crash_timestamps_csv"
    private const val KEY_ELAPSED_TIMESTAMPS = "crash_elapsed_timestamps_csv"
    private const val KEY_BOOT_ID = "crash_kernel_boot_id"
    private const val KEY_LAST_ERROR = "last_crash_summary"
    private const val RESTART_DELAY_MS = 3_000L
    internal const val MAX_RESTARTS_IN_WINDOW = 5
    internal const val WINDOW_MS = 120_000L

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appCtx = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                handleUncaught(appCtx, throwable)
            } catch (_: Throwable) {
                // Không để lỗi trong handler cản trở việc thoát tiến trình sạch
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun protectedPrefsContext(context: Context): Context {
        val appCtx = context.applicationContext
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { appCtx.createDeviceProtectedStorageContext() }.getOrNull() ?: appCtx
        } else {
            appCtx
        }
    }

    fun readLastCrashSummary(context: Context): String = runCatching {
        protectedPrefsContext(context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_ERROR, "")
            .orEmpty()
    }.getOrDefault("")

    private fun handleUncaught(appCtx: Context, throwable: Throwable) {
        val nowElapsed = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        val currentBootId = SystemRebootAndBootBridge.readKernelBootId()
        val summary = "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty().take(160)}"
        runCatching { Log.e(TAG, "Phát hiện crash bất ngờ — chuẩn bị tự hồi sinh: $summary", throwable) }

        val prefs = protectedPrefsContext(appCtx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedBootId = prefs.getString(KEY_BOOT_ID, "").orEmpty()
        val existingElapsed = prefs.getString(KEY_ELAPSED_TIMESTAMPS, "")
            .orEmpty()
            .split(',')
            .mapNotNull { it.trim().toLongOrNull() }
        val decision = evaluateMonotonicBootRestart(
            recentElapsedTimestampsMs = existingElapsed,
            nowElapsedMs = nowElapsed,
            savedBootId = savedBootId,
            currentBootId = currentBootId,
        )
        prefs.edit()
            .putString(KEY_BOOT_ID, currentBootId)
            .putString(KEY_ELAPSED_TIMESTAMPS, decision.updatedTimestamps.joinToString(","))
            .putString(KEY_TIMESTAMPS, decision.updatedTimestamps.joinToString(","))
            .putString(KEY_LAST_ERROR, summary)
            .commit()

        if (!decision.allowRestart) return

        val app = appCtx as? AttendanceTvApp
        val cfg = runCatching { app?.containerOrNullIfUnlocked()?.configRepository?.getConfig() }.getOrNull()
        if (cfg != null && !cfg.autoStartOnBoot) return

        scheduleServiceResurrection(appCtx)
    }

    private fun scheduleServiceResurrection(appCtx: Context) {
        runCatching {
            // Dùng PendingIntent.getBroadcast tới BootReceiver thay vì PendingIntent.getForegroundService
            // để tuyệt đối không ném ForegroundServiceStartNotAllowedException trên Android 12–15 (targetSdk = 35)!
            AttendanceTvApp.scheduleBootWakeupAlarms(
                appCtx,
                longArrayOf(RESTART_DELAY_MS, RESTART_DELAY_MS + 5_000L),
            )
        }
    }

    internal data class RestartDecision(
        val allowRestart: Boolean,
        val updatedTimestamps: List<Long>,
    )

    internal fun evaluateMonotonicBootRestart(
        recentElapsedTimestampsMs: List<Long>,
        nowElapsedMs: Long,
        savedBootId: String,
        currentBootId: String,
        maxRestarts: Int = MAX_RESTARTS_IN_WINDOW,
        windowMs: Long = WINDOW_MS,
    ): RestartDecision {
        val bootChanged = savedBootId.isNotEmpty() && currentBootId.isNotEmpty() && savedBootId != currentBootId
        val clockRebooted = recentElapsedTimestampsMs.lastOrNull()?.let { nowElapsedMs < it } == true
        val effectiveHistory = if (bootChanged || clockRebooted) emptyList() else recentElapsedTimestampsMs
        return evaluateRestart(
            recentTimestampsMs = effectiveHistory,
            nowMs = nowElapsedMs,
            maxRestarts = maxRestarts,
            windowMs = windowMs,
        )
    }

    internal fun evaluateRestart(
        recentTimestampsMs: List<Long>,
        nowMs: Long,
        maxRestarts: Int = MAX_RESTARTS_IN_WINDOW,
        windowMs: Long = WINDOW_MS,
    ): RestartDecision {
        val inWindow = recentTimestampsMs.filter { nowMs - it in 0L..windowMs }
        val allow = inWindow.size < maxRestarts
        val updated = (inWindow + nowMs).takeLast(maxRestarts)
        return RestartDecision(allowRestart = allow, updatedTimestamps = updated)
    }
}
