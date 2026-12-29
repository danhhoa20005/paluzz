package com.edusing.chamcongtvbox.service.web

import android.content.Context
import android.os.Build
import com.edusing.chamcongtvbox.BuildConfig
import com.edusing.chamcongtvbox.di.AppContainer
import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.UpdateStateSnapshot
import com.edusing.chamcongtvbox.service.CrashRecoveryHandler
import com.edusing.chamcongtvbox.service.EngineSnapshot
import com.edusing.chamcongtvbox.service.central.CentralConnectionSnapshot
import com.edusing.chamcongtvbox.service.remote.TvScreenController
import org.json.JSONArray
import org.json.JSONObject

/** Bộ đóng gói JSON trạng thái thời gian thực cho Web quản trị LAN (`http://<host>.local:8080`). */
internal object WebConsoleStatusSerializer {

    fun buildStatusJson(
        context: Context,
        cfg: AppConfig,
        snap: EngineSnapshot,
        updateSnap: UpdateStateSnapshot,
        nowMs: Long,
        startedAtMs: Long,
        centralSnap: CentralConnectionSnapshot? = null,
    ): JSONObject {
        val devicesArr = JSONArray().apply {
            snap.devices.forEach { d ->
                put(
                    JSONObject()
                        .put("key", d.config.key)
                        .put("name", d.config.displayName)
                        .put("rawName", d.config.name)
                        .put("ip", d.config.ip)
                        .put("port", d.config.port)
                        .put("protocol", d.config.protocol.code)
                        .put("username", d.config.username)
                        .put("useHttps", d.config.useHttps)
                        .put("machineNo", d.config.machineNo)
                        .put("commPassword", d.config.password)
                        .put("useUdp", d.config.useUdp)
                        .put("connected", d.isConnected)
                        .put("statusText", d.statusText)
                )
            }
        }
        val savedAccountsArr = JSONArray().apply {
            cfg.savedAccounts.forEach { a ->
                put(JSONObject().put("username", a.username).put("orgName", a.orgName))
            }
        }
        val eventsArr = JSONArray().apply {
            snap.events.take(50).forEach { e ->
                put(
                    JSONObject()
                        .put("time", e.timeText)
                        .put("device", e.deviceName)
                        .put("cardId", e.cardId)
                        .put("user", e.userName)
                        .put("message", e.message)
                        .put("severity", e.severity.name)
                )
            }
        }
        val hwIdentity = com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getFast(context.applicationContext)
        val assignedSid = centralSnap?.shortId?.takeIf { it.isNotBlank() }
            ?: com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.getAssignedShortId(context.applicationContext)
        val identityHosts = BoxLocalhostIdentity.buildIdentityHosts(
            shortId = assignedSid,
            boxName = centralSnap?.boxName.orEmpty(),
            orgOrGroup = centralSnap?.groupName?.takeIf { it.isNotBlank() } ?: cfg.orgName.ifBlank { cfg.username },
            hwBoxId = hwIdentity.hwBoxId,
            configuredHost = cfg.safeLocalHostName,
        )
        val primaryUniqueHost = identityHosts.firstOrNull().orEmpty().ifBlank { "${cfg.safeLocalHostName}.local" }
        val resolvedPort = runCatching { java.net.URI(snap.webConsoleUrl).port.takeIf { it in 1..65535 } }.getOrNull() ?: 8080
        val aliasesArr = JSONArray().apply { identityHosts.forEach { put(it) } }
        val startupJson = WebConsoleStartupAndMembersHelper.buildStartupJson(context, cfg)
        val rootSnap = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.value
        val isDevOwner = startupJson.optBoolean("isDeviceOwner", false)
        val a11yEnabled = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
        val permSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context)
        val homeOsActual = com.edusing.chamcongtvbox.service.TvAutoBootHelper.isDefaultHomeLauncher(context) || isDevOwner
        val batteryIgnoredNow = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isBatteryOptimizationIgnored(context)
        val homeAliasEnabled = com.edusing.chamcongtvbox.service.TvAutoBootHelper.isTvHomeAliasEnabled(context)
        return JSONObject()
            .put("ok", true)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("isRooted", rootSnap.isRooted)
            .put("rootChecked", rootSnap.checked)
            .put("isDeviceOwner", isDevOwner)
            .put("rootStatusLabel", rootSnap.shortLabel)
            .put("accessibilityEnabled", a11yEnabled)
            .put("isDefaultHomeLauncher", homeOsActual)
            .put("systemHomeOsEnabled", homeOsActual)
            .put("batteryOptimizationIgnored", batteryIgnoredNow)
            .put("tvHomeAliasEnabled", homeAliasEnabled)
            .put("allMandatoryPermissionsGranted", permSnap.allMandatoryGranted)
            .put("grantedMandatoryPermissions", permSnap.grantedMandatoryCount)
            .put("totalMandatoryPermissions", permSnap.totalMandatoryCount)
            .put("shortId", assignedSid)
            .put("hwBoxId", hwIdentity.hwBoxId)
            .put("hwSource", hwIdentity.hwSource)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("lanIp", LocalWebConsoleServer.detectLanIpv4())
            .put("lanPort", resolvedPort)
            .put("localHostName", cfg.safeLocalHostName)
            .put("uniqueLocalHost", primaryUniqueHost)
            .put("uniqueLocalUrl", "http://$primaryUniqueHost:$resolvedPort")
            .put("localHostAliases", aliasesArr)
            .put("boxDisplayName", centralSnap?.boxName?.takeIf { it.isNotBlank() } ?: cfg.orgName.ifBlank { "TV Box Chấm Công" })
            .put("assignedSchoolGroup", centralSnap?.groupName.orEmpty())
            .put("mode", cfg.mode.code)
            .put("modeLabel", cfg.mode.shortLabel)
            .put("isLoggedIn", cfg.isLoggedIn)
            .put("orgName", cfg.orgName.ifBlank { cfg.username })
            .put("username", cfg.username)
            .put("apiDomain", cfg.apiDomain)
            .put("isRunning", snap.isRunning)
            .put("isBusy", snap.isBusy || snap.isDiscovering || snap.isAutoPushing)
            .put("statusHint", snap.statusHint)
            .put("internetStatus", snap.internetStatus.name)
            .put("internetDetail", snap.internetDetail)
            .put("hasLanOrWifi", snap.hasLanOrWifi)
            .put("connectedCount", snap.connectedCount)
            .put("totalDeviceCount", snap.totalDeviceCount)
            .put("totalCheckInsToday", snap.totalCheckInsToday)
            .put("pendingCheckInCount", snap.pendingCheckInCount)
            .put("lastPollTimeText", snap.lastPollTimeText)
            .put("lastAutoPushText", snap.lastAutoPushText)
            .put("nextAutoPushText", cfg.autoPushSchedule.nextSlotText(nowMs))
            .put("webConsoleUrl", snap.webConsoleUrl)
            .put("lastCrashSummary", CrashRecoveryHandler.readLastCrashSummary(context))
            .put("uptimeSec", ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L))
            .put("autoPushEnabled", cfg.autoPushEnabled)
            .put("autoPushCustomEnabled", cfg.autoPushCustomEnabled)
            .put("autoPushCustomHour", cfg.autoPushCustomHour)
            .put("autoPushCustomMinute", cfg.autoPushCustomMinute)
            .put("pollIntervalSec", (cfg.pollIntervalMs / 1000L).coerceIn(3L, 60L))
            .put("dedupSeconds", cfg.dedupSeconds)
            .put("udpMode", cfg.udpMode)
            .put("defaultPort", cfg.defaultPort)
            .put("defaultMachineNo", cfg.defaultMachineNo)
            .put("defaultPassword", cfg.defaultPassword)
            .put("defaultLicense", cfg.defaultLicense)
            .put("heartbeatIntervalSec", (cfg.heartbeatIntervalMs / 1000L).coerceIn(10L, 600L))
            .put("connectTimeoutMs", cfg.connectTimeoutMs)
            .put("maxDeviceNameBytes", cfg.maxDeviceNameBytes)
            .put("autoStartOnBoot", cfg.autoStartOnBoot)
            .put("autoStartRunning", cfg.autoStartRunning)
            .put("voiceGreetingEnabled", cfg.voiceGreetingEnabled)
            .put("autoUpdateEnabled", cfg.autoUpdateEnabled)
            .put("updateRepoSlug", "")
            .put("updateInstallMode", updateSnap.installMode.label)
            .put("updateAvailableVersion", updateSnap.availableRelease?.versionName.orEmpty())
            .put("updateStatus", updateSnap.statusMessage)
            .put("updateError", updateSnap.errorMessage.orEmpty())
            .put("autoRediscoverActive", snap.autoRediscover.active)
            .put("autoRediscoverIntervalMin", snap.autoRediscover.intervalMinutes)
            .put("autoRediscoverNextSec", snap.autoRediscover.nextProbeInSeconds)
            .put("autoRediscoverAttempts", snap.autoRediscover.consecutiveAttempts)
            .put("disconnectFreq30m", snap.autoRediscover.disconnectFrequency30m)
            .put("autoRediscoverSummary", snap.autoRediscover.summaryText)
            .put("hasSavedHikAuth", cfg.resolvedHikPassword.isNotBlank())
            .put("savedHikUser", cfg.resolvedHikUsername)
            .put("savedAccounts", savedAccountsArr)
            .put("startup", startupJson)
            .put("remoteScreen", runCatching { TvScreenController(context.applicationContext).buildCapabilitiesJson() }.getOrDefault(JSONObject()))
            .put(
                "centralServer",
                JSONObject()
                    .put("connected", centralSnap?.connected ?: false)
                    .put("approved", centralSnap?.approved ?: true)
                    .put("transportMode", centralSnap?.transportMode.orEmpty())
                    .put("serverUrl", centralSnap?.configuredUrl.orEmpty())
                    .put("discoveredLanUrl", centralSnap?.discoveredLanUrl.orEmpty())
                    .put("activeServerUrl", centralSnap?.activeServerUrl.orEmpty())
                    .put("deviceId", centralSnap?.deviceId.orEmpty())
                    .put("shortId", assignedSid)
                    .put("hwBoxId", hwIdentity.hwBoxId)
                    .put("pairingCode", centralSnap?.pairingCode.orEmpty())
                    .put("boxName", centralSnap?.boxName.orEmpty())
                    .put("groupName", centralSnap?.groupName.orEmpty())
                    .put("message", centralSnap?.message.orEmpty())
            )
            .put("devices", devicesArr)
            .put("events", eventsArr)
    }

    /** Khởi tạo trọn bộ [WebConsoleApiHandler] với đầy đủ module Hikvision, Sao lưu, Khởi động & Nhân sự. */
    fun createApiHandler(context: Context, container: AppContainer, onLocalHostChanged: () -> Unit): WebConsoleApiHandler =
        WebConsoleApiHandler(
            context = context,
            configRepository = container.configRepository,
            attendanceEngine = container.attendanceEngine,
            loginUseCase = container.loginUseCase,
            readDeviceUsersUseCase = container.readDeviceUsersUseCase,
            deleteDeviceUsersUseCase = container.deleteDeviceUsersUseCase,
            appUpdateCoordinator = container.appUpdateCoordinator,
            hikHandler = WebConsoleHikvisionHandler(
                container.configRepository, container.attendanceEngine, container.deviceGateway, container.hikvisionControlGateway,
                container.backfillHikvisionEventsUseCase, { container.activeWebConsolePort }, container::hikvisionWebhookStats, container.syncHikvisionFacesUseCase,
            ),
            backupAlertHelper = WebConsoleBackupAlertHelper(container.configStore, container.configRepository, container.attendanceEngine, container.alertNotifier),
            startupMembersHelper = WebConsoleStartupAndMembersHelper(
                context, container.configRepository, container.attendanceEngine,
                container.loadMembersTreeUseCase, container.pushMembersToDevicesUseCase, container.logoutUseCase,
            ),
            screenHandler = WebConsoleScreenHandler(AndroidRemoteScreenGateway(context.applicationContext)),
            fullFeatureHelper = WebConsoleFullFeatureHelper(
                container.configRepository, container.attendanceEngine, container.scanLanDevicesUseCase,
                container.suggestFreeIpUseCase, container.clearDeviceLogsUseCase, container.deleteDeviceUsersUseCase,
                container.loadMembersTreeUseCase, container.exportMemberListDocUseCase, container.abbreviateNamesUseCase,
                container.loginUseCase,
            ),
            centralClient = container.centralClient,
            activePortProvider = { container.activeWebConsolePort.takeIf { it in 1..65535 } ?: 8080 },
            onLocalHostChanged = onLocalHostChanged,
        )
}
