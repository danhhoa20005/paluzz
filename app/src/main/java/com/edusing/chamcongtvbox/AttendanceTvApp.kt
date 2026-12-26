package com.edusing.chamcongtvbox

import android.app.Application
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity
import com.edusing.chamcongtvbox.di.AppContainer
import com.edusing.chamcongtvbox.service.CrashRecoveryHandler
import com.edusing.chamcongtvbox.service.TvAutoBootHelper

/**
 * Lớp Application khởi tạo gốc phụ thuộc Clean Architecture ([AppContainer]) và bộ tự hồi sinh sau crash:
 * - Tương thích 100% Direct Boot (`LOCKED_BOOT_COMPLETED` / bind `TvRemoteAccessibilityService` sớm trước `USER_UNLOCKED`)
 *   để không bao giờ phát sinh `IllegalStateException` làm văng tiến trình hoặc tụt quyền Trợ năng khi khởi động lại TV Box.
 */
class AttendanceTvApp : Application() {

    @Volatile
    private var _container: AppContainer? = null
    private val containerLock = Any()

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
            return
        }
        ensureInitializedAfterUnlock()
    }

    fun ensureInitializedAfterUnlock() {
        if (!TvAutoBootHelper.isUserUnlocked(this)) return
        runCatching {
            HardwareBoxIdentity.warmUpAsync(this)
            AndroidApkInstaller.autoProvisionZeroTouchPermissionsAsync(this)
            container
        }
    }
}
