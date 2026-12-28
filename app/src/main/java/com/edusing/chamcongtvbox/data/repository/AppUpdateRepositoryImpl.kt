package com.edusing.chamcongtvbox.data.repository

import android.content.Context
import com.edusing.chamcongtvbox.BuildConfig
import com.edusing.chamcongtvbox.data.local.AndroidApkInstaller
import com.edusing.chamcongtvbox.data.remote.GitHubUpdateClient
import com.edusing.chamcongtvbox.domain.model.UpdateInstallMode
import com.edusing.chamcongtvbox.domain.model.UpdateReleaseInfo
import com.edusing.chamcongtvbox.domain.repository.ApkInstallOutcome
import com.edusing.chamcongtvbox.domain.repository.AppUpdateRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Cài đặt kho tự động cập nhật OTA từ GitHub Releases + cài APK 3 tầng (Device Owner / Root / Chuẩn) — khóa đơn luồng chống ghi đè file song song. */
class AppUpdateRepositoryImpl(
    context: Context,
    private val githubClient: GitHubUpdateClient = GitHubUpdateClient(),
    private val installer: AndroidApkInstaller = AndroidApkInstaller(context),
) : AppUpdateRepository {

    private val updatesDir = File(context.applicationContext.cacheDir, "updates")
    private val downloadMutex = Mutex()

    override fun currentVersionCode(): Int = BuildConfig.VERSION_CODE
    override fun currentVersionName(): String = BuildConfig.VERSION_NAME
    override fun detectInstallMode(): UpdateInstallMode = installer.detectInstallMode()

    override fun isDownloadedApkReady(apkPath: String?): Boolean {
        val p = apkPath?.trim().orEmpty()
        if (p.isEmpty()) return false
        return runCatching {
            val f = File(p)
            f.isFile && f.length() > 100_000L
        }.getOrDefault(false)
    }

    override suspend fun fetchLatestRelease(repoSlug: String): Result<UpdateReleaseInfo?> =
        githubClient.fetchLatestRelease(repoSlug)

    override suspend fun downloadAndVerifyApk(release: UpdateReleaseInfo): Result<String> = downloadMutex.withLock {
        val safeVer = release.versionName.filter { it.isLetterOrDigit() || it == '.' || it == '-' }.ifBlank { "latest" }
        val target = File(updatesDir, "chamcong_v$safeVer.apk")
        githubClient.downloadApk(release, target).map { it.absolutePath }
    }

    override suspend fun installApk(apkPath: String, allowInteractiveFallback: Boolean): ApkInstallOutcome =
        installer.installVerifiedApk(File(apkPath), allowInteractiveFallback)
}
