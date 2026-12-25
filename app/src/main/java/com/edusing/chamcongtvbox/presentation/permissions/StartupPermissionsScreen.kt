package com.edusing.chamcongtvbox.presentation.permissions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.domain.model.StartupPermissionItem
import com.edusing.chamcongtvbox.domain.model.StartupPermissionType
import com.edusing.chamcongtvbox.domain.model.StartupPermissionsSnapshot
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.liquidGlassLayer
import com.edusing.chamcongtvbox.presentation.theme.rememberDeviceUiSpec

/**
 * Cổng **2 YÊU CẦU BẮT BUỘC ĐỂ CÀI HOÀN THÀNH HỆ THỐNG TV BOX (v3.3.0)**:
 * 1. **Trụ cột 1:** Bật Trợ năng TV Box (Điều khiển từ xa, Nguồn cứng & Tự cập nhật OTA).
 * 2. **Trụ cột 2:** Đặt App thay thế Giao diện Hệ thống (Màn hình chính mặc định) để khi mở lại máy vào thẳng App (0 giây).
 * - Các quyền nền 24/7 (Pin / OTA / Thông báo) không chặn cổng và tự động xin gọn kèm theo sau khi đủ 2 trụ cột.
 */
@Composable
fun StartupPermissionsScreen(
    snapshot: StartupPermissionsSnapshot,
    webConsoleUrl: String = "",
    shortId: String = "",
    pairingCode: String = "",
    rootShortLabel: String = "",
    unlockBusy: Boolean = false,
    unlockBanner: String = "",
    showDefaultPinHint: Boolean = false,
    onRequestPermission: (StartupPermissionType) -> Unit,
    onEnableTvHomeLauncher: () -> Unit,
    onRecheckNow: () -> Unit,
) {
    BackHandler(enabled = !snapshot.allMandatoryGranted) { onRecheckNow() }

    val ui = rememberDeviceUiSpec()
    val primaryFocusRequester = remember { FocusRequester() }
    val nextPending = snapshot.nextPending

    LaunchedEffect(ui.isTvDevice, nextPending?.type) {
        runCatching { primaryFocusRequester.requestFocus() }
    }

    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(800L)
            onRecheckNow()
        }
    }

    val totalCount = snapshot.mandatoryItems.size.coerceAtLeast(1)

    Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (ui.isTwoPane) {
            Row(
                modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TammiSpacing.md),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(TammiSpacing.md),
                ) {
                    PermissionsHeaderBanner(
                        snapshot = snapshot,
                        isTv = ui.isTvDevice,
                        unlockBusy = unlockBusy,
                        unlockBanner = unlockBanner,
                        nextPending = nextPending,
                        primaryFocusRequester = primaryFocusRequester,
                        onRequestNext = { nextPending?.let { onRequestPermission(it.type) } },
                        onRecheckNow = onRecheckNow,
                    )
                    CompanionAndIdentitySummarySection(
                        snapshot = snapshot,
                        webConsoleUrl = webConsoleUrl,
                        shortId = shortId,
                        pairingCode = pairingCode,
                        rootShortLabel = rootShortLabel,
                        showDefaultPinHint = showDefaultPinHint,
                        compact = true,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(TammiSpacing.md),
                ) {
                    snapshot.mandatoryItems.forEachIndexed { idx, item ->
                        PermissionRequirementCard(
                            stepNumber = idx + 1,
                            totalCount = totalCount,
                            item = item,
                            compactWhenGranted = true,
                            onRequest = {
                                if (item.type == StartupPermissionType.AUTO_LAUNCH_ON_BOOT && snapshot.canSetHomeLauncher) {
                                    onEnableTvHomeLauncher()
                                } else {
                                    onRequestPermission(item.type)
                                }
                            },
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .widthIn(max = 540.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TammiSpacing.md),
            ) {
                PermissionsHeaderBanner(
                    snapshot = snapshot,
                    isTv = ui.isTvDevice,
                    unlockBusy = unlockBusy,
                    unlockBanner = unlockBanner,
                    nextPending = nextPending,
                    primaryFocusRequester = primaryFocusRequester,
                    onRequestNext = { nextPending?.let { onRequestPermission(it.type) } },
                    onRecheckNow = onRecheckNow,
                )

                snapshot.mandatoryItems.forEachIndexed { idx, item ->
                    PermissionRequirementCard(
                        stepNumber = idx + 1,
                        totalCount = totalCount,
                        item = item,
                        compactWhenGranted = true,
                        onRequest = {
                            if (item.type == StartupPermissionType.AUTO_LAUNCH_ON_BOOT && snapshot.canSetHomeLauncher) {
                                onEnableTvHomeLauncher()
                            } else {
                                onRequestPermission(item.type)
                            }
                        },
                    )
                }

                CompanionAndIdentitySummarySection(
                    snapshot = snapshot,
                    webConsoleUrl = webConsoleUrl,
                    shortId = shortId,
                    pairingCode = pairingCode,
                    rootShortLabel = rootShortLabel,
                    showDefaultPinHint = showDefaultPinHint,
                    compact = false,
                )
            }
        }
    }
}

@Composable
private fun CompanionAndIdentitySummarySection(
    snapshot: StartupPermissionsSnapshot,
    webConsoleUrl: String,
    shortId: String,
    pairingCode: String,
    rootShortLabel: String,
    showDefaultPinHint: Boolean,
    compact: Boolean,
) {
    if (snapshot.companionItems.isNotEmpty()) {
        val doneCompanion = snapshot.companionItems.count { it.granted }
        TammiGlassPanel(Modifier.fillMaxWidth(), PaddingValues(TammiSpacing.md), tier = LiquidGlassTier.CHROME) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Quyền nền 24/7 tự xin kèm theo (Pin / OTA / Thông báo)",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = AppColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TammiStatusPill(
                    label = "Đã cấp $doneCompanion/${snapshot.companionItems.size}",
                    tone = if (doneCompanion == snapshot.companionItems.size) TammiBadgeTone.SUCCESS else TammiBadgeTone.NEUTRAL,
                )
            }
            if (!compact) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Các quyền nền này sẽ được hệ thống tự động hỏi gọn sau khi hoàn thành 2 trụ cột bắt buộc ở trên (không chặn màn hình cài đặt).",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.TextSecondary,
                    lineHeight = 16.sp,
                )
            }
        }
    }

    TammiGlassPanel(Modifier.fillMaxWidth(), PaddingValues(TammiSpacing.md), tier = LiquidGlassTier.CHROME) {
        Text(
            text = "Hai yêu cầu bắt buộc để cài hoàn thành hệ thống TV Box:",
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            color = AppColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "1. Bật Trợ năng TV Box (Bắt buộc 1/2 — Báo Đỏ nếu thiếu): Chọn \"Chấm công & Điểm danh\" › Gạt BẬT (ON) › Bấm OK.\n" +
                "2. Đặt App thay thế Giao diện Hệ thống (Bắt buộc 2/2 — Báo Đỏ nếu thiếu): Chọn \"Chấm công & Điểm danh\" làm Màn hình chính mặc định để mở lại máy vào thẳng App.",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = AppColors.TextSecondary,
            lineHeight = 16.sp,
        )
        val idText = if (shortId.isNotBlank()) "ID $shortId" else "ID ---"
        val pairText = if (pairingCode.isNotBlank()) " • Ghép: $pairingCode" else ""
        val rootText = if (rootShortLabel.isNotBlank()) " • $rootShortLabel" else ""
        val lanText = if (webConsoleUrl.isNotBlank()) " • LAN: ${webConsoleUrl.removePrefix("http://")}" else ""
        val pinText = if (showDefaultPinHint && webConsoleUrl.isNotBlank()) " (Mã PIN: 1234)" else ""
        Spacer(Modifier.height(TammiSpacing.xs))
        Text(
            text = "$idText$pairText$rootText$lanText$pinText",
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = AppColors.PrimaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PermissionsHeaderBanner(
    snapshot: StartupPermissionsSnapshot,
    isTv: Boolean,
    unlockBusy: Boolean,
    unlockBanner: String,
    nextPending: StartupPermissionItem?,
    primaryFocusRequester: FocusRequester,
    onRequestNext: () -> Unit,
    onRecheckNow: () -> Unit,
) {
    val total = snapshot.totalMandatoryCount.coerceAtLeast(1)
    val done = snapshot.grantedMandatoryCount.coerceAtMost(total)
    val progress = done.toFloat() / total.toFloat()
    val a11yGranted = snapshot.isAccessibilityGranted
    val homeOsGranted = snapshot.isSystemHomeOsGranted
    val anyMissing = !a11yGranted || !homeOsGranted || done < total

    val headerTitle = when {
        anyMissing -> "KHÓA ĐĂNG NHẬP · CHƯA BẬT HẾT YÊU CẦU HỆ THỐNG ($done/$total)"
        else -> "ĐÃ BẬT HẾT $done/$total YÊU CẦU HỆ THỐNG · MỞ TRANG ĐĂNG NHẬP"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlassLayer(
                shape = TammiRadii.panelShape,
                tier = LiquidGlassTier.CHROME,
                borderOverride = if (anyMissing) AppColors.Red.copy(alpha = 0.78f) else AppColors.Green.copy(alpha = 0.55f),
                shadowElevation = 14.dp,
            ),
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(5.dp).background(if (anyMissing) AppColors.Red else AppColors.Green))
        Column(modifier = Modifier.padding(TammiSpacing.lg), verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = headerTitle,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Black,
                    color = if (anyMissing) AppColors.Red else AppColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TammiStatusPill(
                    label = if (anyMissing) "BẮT BUỘC BẬT HẾT $done/$total" else "ĐÃ BẬT HẾT $done/$total",
                    tone = if (done >= total) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }
            Text(
                text = "Máy TV Box chưa Root — dùng Remote/Chuột bật trực tiếp đủ $total/$total mục bên cạnh ngay trên TV Box (Trợ năng, Hệ điều hành TV vào thẳng App, Pin 24/7, Thông báo & OTA) để mở khóa trang Đăng nhập.",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.TextSecondary,
                lineHeight = 16.sp,
            )
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                color = if (done >= total) AppColors.Green else AppColors.Red,
                trackColor = AppColors.SurfaceMuted,
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
            )
            if (unlockBanner.isNotBlank()) {
                Text(
                    text = unlockBanner,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.PrimaryText,
                    lineHeight = 16.sp,
                )
            }
            if (nextPending != null) {
                TvActionButton(
                    text = "Bấm OK mở cài trên máy (${done + 1}/$total): ${nextPending.actionLabel}",
                    containerColor = AppColors.Red,
                    enabled = !unlockBusy,
                    onClick = onRequestNext,
                    modifier = Modifier.fillMaxWidth().focusRequester(primaryFocusRequester),
                )
            }
            TammiOutlinedButton(
                text = "Đã bật trên máy → Kiểm tra lại",
                onClick = onRecheckNow,
                enabled = !unlockBusy,
                contentColor = AppColors.Primary,
                compact = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PermissionRequirementCard(
    stepNumber: Int,
    totalCount: Int,
    item: StartupPermissionItem,
    compactWhenGranted: Boolean = true,
    onRequest: () -> Unit,
) {
    val isMissingRequired = !item.granted && item.required
    val border = when {
        item.granted -> AppColors.Green.copy(alpha = 0.38f)
        isMissingRequired -> AppColors.Red.copy(alpha = 0.72f)
        else -> AppColors.Border
    }
    val cardPadding = if (item.granted && compactWhenGranted) {
        PaddingValues(horizontal = TammiSpacing.md, vertical = 10.dp)
    } else {
        PaddingValues(TammiSpacing.md)
    }
    TammiGlassPanel(Modifier.fillMaxWidth(), cardPadding, borderColor = border) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (item.granted) AppColors.GreenBright else AppColors.Red))
            Text(
                text = "Yêu cầu $stepNumber/$totalCount · ${item.title}",
                fontSize = 14.sp,
                fontWeight = FontWeight.ExtraBold,
                color = if (isMissingRequired) AppColors.Red else AppColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TammiStatusPill(
                label = if (item.granted) "Đã bật" else "CHƯA BẬT · BÁO ĐỎ",
                tone = if (item.granted) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
            )
        }
        if (!item.granted || !compactWhenGranted) {
            Spacer(Modifier.height(4.dp))
            Text(item.description, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AppColors.TextSecondary, lineHeight = 17.sp)
        }
        if (!item.granted) {
            Spacer(Modifier.height(TammiSpacing.sm))
            TvActionButton(
                text = item.actionLabel,
                containerColor = AppColors.Red,
                onClick = onRequest,
                modifier = Modifier.fillMaxWidth(),
                compact = true,
            )
        }
    }
}
