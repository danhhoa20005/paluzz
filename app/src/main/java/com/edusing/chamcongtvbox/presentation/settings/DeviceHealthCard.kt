package com.edusing.chamcongtvbox.presentation.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.components.TvSafeConfirmDialog
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.readDeviceHealthInfo
import com.edusing.chamcongtvbox.service.StartupPermissionsHelper
import com.edusing.chamcongtvbox.service.TvAutoBootHelper

/**
 * Thẻ **Vận hành 24/7 & Web quản trị LAN** tinh gọn:
 * chỉ hiện nút hành động khi thiếu quyền quan trọng; mọi thiết lập TV Launcher chuyên sâu tách sang mục Nâng cao.
 */
@Composable
internal fun DeviceHealthCard(
    webConsoleUrl: String = "",
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cardScope = rememberCoroutineScope()
    var health by remember { mutableStateOf(readDeviceHealthInfo(context)) }
    var fullUnlocked by remember {
        mutableStateOf(com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isFullRemotePowerAndOtaUnlocked(context))
    }
    var powerLabel by remember {
        mutableStateOf(com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context))
    }
    val liveFullUnlocked by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.fullUnlockedFlow.collectAsStateWithLifecycle()
    val liveAccEnabled by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow.collectAsStateWithLifecycle()
    val rootSnap by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.rootStatusFlow.collectAsStateWithLifecycle()
    var checkingRootNow by remember { mutableStateOf(false) }
    val unlockBusy by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.unlockBusyFlow.collectAsStateWithLifecycle()
    val unlockBanner by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.unlockBannerFlow.collectAsStateWithLifecycle()

    androidx.compose.runtime.LaunchedEffect(liveFullUnlocked) {
        if (liveFullUnlocked) {
            fullUnlocked = true
            health = readDeviceHealthInfo(context)
            powerLabel = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
                health = readDeviceHealthInfo(context)
                fullUnlocked = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isFullRemotePowerAndOtaUnlocked(context)
                powerLabel = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permSnap = remember(health, liveAccEnabled, fullUnlocked) { StartupPermissionsHelper.evaluate(context) }
    val homeOsActive = permSnap.isDefaultHomeLauncher || health.isDefaultHomeLauncher
    val allReady = permSnap.allMandatoryGranted && liveAccEnabled && homeOsActive
    var showSystemDetails by remember { mutableStateOf(false) }
    var confirmHardwareReboot by remember { mutableStateOf(false) }

    TammiGlassPanel(
        modifier = modifier.fillMaxWidth(),
        padding = PaddingValues(TammiSpacing.lg),
        borderColor = if (!liveAccEnabled || !homeOsActive) AppColors.Red.copy(alpha = 0.72f) else null,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("2 Trụ cột Hệ thống (Trợ năng & Giao diện Hệ thống)", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AppColors.Text)
                    Text(
                        text = "Đã đạt ${permSnap.grantedMandatoryCount}/${permSnap.totalMandatoryCount} yêu cầu bắt buộc • ${health.networkLabel} • ${health.localIp}" + if (webConsoleUrl.isNotBlank()) " • LAN ${webConsoleUrl.removePrefix("http://")}" else "",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AppColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TammiStatusPill(
                    label = if (allReady) "Đủ 2/2 trụ cột" else "Thiếu yêu cầu",
                    tone = if (allReady) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }

            HorizontalDivider(color = AppColors.Border.copy(alpha = 0.42f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Trợ năng TV Box (Bắt buộc)", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = AppColors.Text)
                    Text(
                        text = if (liveAccEnabled) {
                            "Đã bật — Tự cập nhật ngầm & điều khiển từ xa 24/7"
                        } else {
                            "CHƯA BẬT — Bắt buộc bật 1 bước (không cần Root)"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (liveAccEnabled) AppColors.GreenText else AppColors.Red,
                    )
                }
                TammiStatusPill(
                    label = if (liveAccEnabled) "Đã bật" else "CHƯA BẬT",
                    tone = if (liveAccEnabled) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }
            if (!liveAccEnabled) {
                Text(
                    text = "Hướng dẫn bật trực tiếp trên Box: Bấm nút Đỏ bên dưới (hoặc mở Cài đặt TV › Tùy chọn thiết bị › Hỗ trợ tiếp cận / Trợ năng › Dịch vụ đã tải xuống) › Chọn \"Chấm công & Điểm danh\" › Gạt BẬT (ON) › Bấm Cho phép / OK.",
                    fontSize = 11.8.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.Red,
                    lineHeight = 17.sp,
                )
                TvActionButton(
                    text = "CẢNH BÁO ĐỎ · Bật Trợ năng TV Box ngay (1 bước)",
                    containerColor = AppColors.Red,
                    compact = true,
                    enabled = !unlockBusy,
                    onClick = {
                        val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openOrEnableAccessibilityOneStep(context)
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
                        health = readDeviceHealthInfo(context)
                        fullUnlocked = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isFullRemotePowerAndOtaUnlocked(context)
                        powerLabel = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HorizontalDivider(color = AppColors.Border.copy(alpha = 0.42f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("2. Giao diện Hệ thống TV Box (Bắt buộc 2/2)", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = AppColors.Text)
                    Text(
                        text = if (homeOsActive) {
                            "Đang làm Hệ điều hành giao diện — Mở lại máy vào thẳng App (0s)"
                        } else {
                            "CHƯA ĐẶT — Bắt buộc đặt làm Màn hình chính mặc định để mở lại máy vào thẳng App"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (homeOsActive) AppColors.GreenText else AppColors.Red,
                    )
                }
                TammiStatusPill(
                    label = if (homeOsActive) "Đã đặt" else "CHƯA ĐẶT",
                    tone = if (homeOsActive) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }
            if (!homeOsActive) {
                TvActionButton(
                    text = "CẢNH BÁO ĐỎ · Đặt làm Giao diện Hệ thống TV ngay (1 bước)",
                    containerColor = AppColors.Red,
                    compact = true,
                    enabled = !unlockBusy,
                    onClick = {
                        val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setSystemHomeKioskMode(
                            context = context,
                            enabled = true,
                            allowInteractivePrompt = true,
                        )
                        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                        health = readDeviceHealthInfo(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                TammiOutlinedButton(
                    text = "Mở Cài đặt Hệ thống Android (Wi-Fi / Mạng)",
                    contentColor = AppColors.Primary,
                    compact = true,
                    onClick = { TvAutoBootHelper.openSystemSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!health.ignoringBatteryOptimizations) {
                TammiOutlinedButton(
                    text = "Quyền nền 24/7: Bỏ giới hạn pin",
                    contentColor = AppColors.Primary,
                    compact = true,
                    onClick = { StartupPermissionsHelper.openBatteryOptimizationSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            TammiOutlinedButton(
                text = "Khởi động lại cứng & Vào thẳng App",
                contentColor = AppColors.Red,
                borderColor = AppColors.Red.copy(alpha = 0.45f),
                compact = true,
                enabled = !unlockBusy,
                onClick = { confirmHardwareReboot = true },
                modifier = Modifier.fillMaxWidth(),
            )

            TammiOutlinedButton(
                text = if (showSystemDetails) "Ẩn chi tiết Root & Nguồn" else "Xem chi tiết (${rootSnap.shortLabel})",
                contentColor = AppColors.TextSecondary,
                compact = true,
                onClick = { showSystemDetails = !showSystemDetails },
                modifier = Modifier.fillMaxWidth(),
            )

            if (showSystemDetails) {
                HorizontalDivider(color = AppColors.Border.copy(alpha = 0.42f))
                Text(
                    text = "Root: ${rootSnap.detailLabel}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (rootSnap.isRooted) AppColors.GreenText else AppColors.TextSecondary,
                )
                Text(
                    text = powerLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (fullUnlocked) AppColors.GreenText else AppColors.Amber,
                )
                if (unlockBanner.isNotBlank()) {
                    Text(
                        text = unlockBanner,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.TextSecondary,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TammiOutlinedButton(
                        text = if (checkingRootNow) "Đang dò..." else "Kiểm tra Root",
                        contentColor = AppColors.Primary,
                        compact = true,
                        enabled = !checkingRootNow && !unlockBusy,
                        onClick = {
                            cardScope.launch {
                                checkingRootNow = true
                                try {
                                    withContext(Dispatchers.IO) {
                                        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshRootStatusNow(
                                            context = context,
                                            allowInteractiveGrant = true,
                                        )
                                    }
                                    health = readDeviceHealthInfo(context)
                                    fullUnlocked = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isFullRemotePowerAndOtaUnlocked(context)
                                    powerLabel = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context)
                                } finally {
                                    checkingRootNow = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TammiOutlinedButton(
                        text = if (unlockBusy) "Đang nạp..." else "Nạp quyền Nguồn/OTA",
                        contentColor = AppColors.Primary,
                        compact = true,
                        enabled = !unlockBusy,
                        onClick = {
                            cardScope.launch {
                                withContext(Dispatchers.IO) {
                                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.unlockAllTvBoxPermissionsOneClick(
                                        context = context,
                                        interactiveOnTv = true,
                                    )
                                }
                                health = readDeviceHealthInfo(context)
                                fullUnlocked = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.isFullRemotePowerAndOtaUnlocked(context)
                                powerLabel = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.describeCurrentPowerCapabilityLabel(context)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (confirmHardwareReboot) {
        TvSafeConfirmDialog(
            title = "Khởi động lại cứng TV Box & Vào thẳng App?",
            message = "TV Box sẽ tắt nguồn phần cứng và tự bật lại (mất khoảng 45–60 giây). Ngay khi có điện và lên hình, máy sẽ tự mở khóa màn hình và vào thẳng màn hình Chấm công trực 24/7.",
            confirmText = "Khởi động lại & Vào thẳng App",
            cancelText = "Huỷ an toàn",
            confirmColor = AppColors.Red,
            explicitCheckLabel = "Tôi xác nhận khởi động lại nguồn phần cứng TV Box này và tự mở thẳng vào App",
            onConfirm = {
                confirmHardwareReboot = false
                val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.requestRemoteSystemReboot(
                    context = context,
                    lockSystemHome = true,
                )
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
            },
            onDismiss = { confirmHardwareReboot = false },
        )
    }
}

/** Khối cấu hình Màn hình chính TV Box (đặt gọn trong mục Nâng cao để người dùng phổ thông không bị rối). */
@Composable
internal fun TvHomeLauncherAdvancedSection() {
    val context = LocalContext.current
    var health by remember { mutableStateOf(readDeviceHealthInfo(context)) }
    var confirmDisableHome by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = AppColors.Border.copy(alpha = 0.5f))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Màn hình chính TV Box", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = AppColors.Text)
                Text("Mất điện có lại tự mở thẳng ứng dụng", fontSize = 12.sp, color = AppColors.TextSecondary)
            }
            TammiStatusPill(
                label = if (health.isDefaultHomeLauncher) "Đang bật" else "Chưa bật",
                tone = if (health.isDefaultHomeLauncher) TammiBadgeTone.SUCCESS else TammiBadgeTone.NEUTRAL,
            )
        }
        if (!health.isDefaultHomeLauncher) {
            TammiOutlinedButton(
                text = if (health.isTvHomeLauncherEnabled) "Chọn làm Màn hình chính mặc định" else "Bật chế độ Màn hình chính TV Box",
                contentColor = AppColors.Primary,
                compact = true,
                onClick = {
                    TvAutoBootHelper.enableTvHomeLauncherAndPrompt(context)
                    health = readDeviceHealthInfo(context)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (health.isTvHomeLauncherEnabled) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TammiOutlinedButton(
                    text = "Cài đặt Android",
                    onClick = { TvAutoBootHelper.openSystemSettings(context) },
                    compact = true,
                    contentColor = AppColors.Primary,
                    modifier = Modifier.weight(1f),
                )
                TammiOutlinedButton(
                    text = "Tắt màn hình chính",
                    onClick = { confirmDisableHome = true },
                    compact = true,
                    contentColor = AppColors.Red,
                    borderColor = AppColors.Red.copy(alpha = 0.42f),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (confirmDisableHome) {
        TvSafeConfirmDialog(
            title = "Tắt chế độ Màn hình chính TV Box?",
            message = "Nếu tắt chế độ này, khi mất điện có lại hoặc bấm nút Home trên điều khiển, TV Box sẽ thoát ra giao diện Android mặc định thay vì tự mở thẳng vào màn hình Chấm công 24/7.",
            confirmText = "Tắt màn hình chính",
            cancelText = "Giữ nguyên an toàn",
            confirmColor = AppColors.Red,
            explicitCheckLabel = "Tôi hiểu hậu quả và xác nhận tắt chế độ Màn hình chính TV Box",
            onConfirm = {
                confirmDisableHome = false
                TvAutoBootHelper.disableTvHomeLauncher(context)
                health = readDeviceHealthInfo(context)
            },
            onDismiss = { confirmDisableHome = false },
        )
    }
}
