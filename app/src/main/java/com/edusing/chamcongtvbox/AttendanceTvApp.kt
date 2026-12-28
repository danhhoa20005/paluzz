package com.edusing.chamcongtvbox

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity
import com.edusing.chamcongtvbox.di.AppContainer
import com.edusing.chamcongtvbox.service.AttendanceForegroundService
import com.edusing.chamcongtvbox.service.BootReceiver
import com.edusing.chamcongtvbox.service.CrashRecoveryHandler
import com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge
import com.edusing.chamcongtvbox.service.TvAutoBootHelper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lớp Application khởi tạo gốc phụ thuộc Clean Architecture ([AppContainer]) và bộ tự hồi sinh sau crash / reset:
 * - Tương thích 100% Direct Boot (`LOCKED_BOOT_COMPLETED`) + tự đăng ký lắng nghe động `ACTION_USER_UNLOCKED` (vì Android 7+ không phát manifest broadcast này).
 * - Đa sóng `AlarmManager` bền vững đảm bảo 100% tự bật lại App sau khi Reset / Mất điện có lại, kể cả khi Launcher gốc của TV Box khởi động chậm đè lên.
 */
class AttendanceTvApp : Application() {

    @Volatile
    private var _container: AppContainer? = null
    private val containerLock = Any()
    private val postUnlockDone = AtomicBoolean(false)

    val container: AppContainer
        get() {
            _container?.let { return it }
            return synchronized(containerLock) {
                _container ?: AppContainer(this).also { _container = it }
            }
        }

    fun containerOrNullIfUnlocked(): AppContainer? {
        if (!TvAutoBootHelper.isUserUnlocked(this)) return null
        return runCatching { container }.getOrNull()
    }

    override fun onCreate() {
        super.onCreate()
        CrashRecoveryHandler.install(this)
        if (!TvAutoBootHelper.isUserUnlocked(this)) {
            registerDynamicUserUnlockedReceiver()
            scheduleBootWakeupAlarms(this, longArrayOf(3_000L, 8_000L, 18_000L))
            return
        }
        ensureInitializedAfterUnlock(fromDynamicUnlock = false)
    }

    private fun registerDynamicUserUnlockedReceiver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED &&
                        TvAutoBootHelper.isUserUnlocked(this@AttendanceTvApp)
                    ) {
                        runCatching { unregisterReceiver(this) }
                        ensureInitializedAfterUnlock(fromDynamicUnlock = true)
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
            }
        }
    }

    fun ensureInitializedAfterUnlock(fromDynamicUnlock: Boolean = false) {
        if (!TvAutoBootHelper.isUserUnlocked(this)) return
        val firstInit = postUnlockDone.compareAndSet(false, true)
        runCatching {
            if (firstInit) {
                HardwareBoxIdentity.warmUpAsync(this)
                // Lùi tự dò quyền Root/ADB ngầm sau 25 giây để lúc TV Box vừa bật nguồn mở thẳng vào App 0 độ trễ
                Handler(Looper.getMainLooper()).postDelayed({
                    AndroidApkInstaller.autoProvisionZeroTouchPermissionsAsync(this)
                }, 25_000L)
            }
            container
            if (fromDynamicUnlock) {
                SystemRebootAndBootBridge.armPostResetForegroundGuard(90_000L)
                AttendanceForegroundService.start(this, fromBoot = true)
                SystemRebootAndBootBridge.fireBootFullScreenWakeupNotification(this)
                TvAutoBootHelper.launchMainActivitySafe(this)
            }
        }
    }

    companion object {
        fun scheduleBootWakeupAlarms(
            context: Context,
            delaysMs: LongArray = longArrayOf(2_500L, 7_500L, 16_000L, 28_000L),
        ) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val baseElapsed = SystemClock.elapsedRealtime()
            delaysMs.forEachIndexed { idx, rawDelay ->
                runCatching {
                    val wakeIntent = Intent(appCtx, BootReceiver::class.java).apply {
                        setPackage(appCtx.packageName)
                        action = SystemRebootAndBootBridge.ACTION_FORCE_BOOT_INTO_APP
                        putExtra("wave_index", idx)
                    }
                    val pi = PendingIntent.getBroadcast(
                        appCtx,
                        9081 + idx,
                        wakeIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    val triggerAt = baseElapsed + rawDelay.coerceAtLeast(800L)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    } else {
                        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    }
                }
            }
        }
    }
}
