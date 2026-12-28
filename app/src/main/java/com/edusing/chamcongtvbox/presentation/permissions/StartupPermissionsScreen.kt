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
    onOpenAppDetails: () -> Unit = {},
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
                    modifier = Modifier.weight(0.95f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm),
                ) {
                    PermissionsHeaderBanner(
                        snapshot = snapshot,
                        unlockBusy = unlockBusy,
                        unlockBanner = unlockBanner,
                        nextPending = nextPending,
                        webConsoleUrl = webConsoleUrl,
                        shortId = shortId,
                        pairingCode = pairingCode,
                        rootShortLabel = rootShortLabel,
                        showDefaultPinHint = showDefaultPinHint,
                        primaryFocusRequester = primaryFocusRequester,
                        onRequestNext = { nextPending?.let { onRequestPermission(it.type) } },
                        onOpenAppDetails = onOpenAppDetails,
                        onRecheckNow = onRecheckNow,
                    )
                }

                Column(
                    modifier = Modifier.weight(1.05f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm),
                ) {
                    snapshot.mandatoryItems.forEachIndexed { idx, item ->
                        PermissionRequirementCard(
                            stepNumber = idx + 1,
                            totalCount = totalCount,
                            item = item,
                            isNextPending = nextPending?.type == item.type,
                            compactWhenGranted = true,
                            onOpenAppDetails = if (item.type == StartupPermissionType.REMOTE_ACCESSIBILITY) onOpenAppDetails else null,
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
                verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm),
            ) {
                PermissionsHeaderBanner(
                    snapshot = snapshot,
                    unlockBusy = unlockBusy,
                    unlockBanner = unlockBanner,
                    nextPending = nextPending,
                    webConsoleUrl = webConsoleUrl,
                    shortId = shortId,
                    pairingCode = pairingCode,
                    rootShortLabel = rootShortLabel,
                    showDefaultPinHint = showDefaultPinHint,
                    primaryFocusRequester = primaryFocusRequester,
                    onRequestNext = { nextPending?.let { onRequestPermission(it.type) } },
                    onOpenAppDetails = onOpenAppDetails,
                    onRecheckNow = onRecheckNow,
                )

                snapshot.mandatoryItems.forEachIndexed { idx, item ->
                    PermissionRequirementCard(
                        stepNumber = idx + 1,
                        totalCount = totalCount,
                        item = item,
                        isNextPending = nextPending?.type == item.type,
                        compactWhenGranted = true,
                        onOpenAppDetails = if (item.type == StartupPermissionType.REMOTE_ACCESSIBILITY) onOpenAppDetails else null,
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
    }
}

@Composable
private fun PermissionsHeaderBanner(
    snapshot: StartupPermissionsSnapshot,
    unlockBusy: Boolean,
    unlockBanner: String,
    nextPending: StartupPermissionItem?,
    webConsoleUrl: String,
    shortId: String,
    pairingCode: String,
    rootShortLabel: String,
    showDefaultPinHint: Boolean,
    primaryFocusRequester: FocusRequester,
    onRequestNext: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onRecheckNow: () -> Unit,
) {
    val total = snapshot.totalMandatoryCount.coerceAtLeast(1)
    val done = snapshot.grantedMandatoryCount.coerceAtMost(total)
    val progress = done.toFloat() / total.toFloat()
    val a11yGranted = snapshot.isAccessibilityGranted
    val homeOsGranted = snapshot.isSystemHomeOsGranted
    val anyMissing = !a11yGranted || !homeOsGranted || done < total

    val headerTitle = if (anyMissing) "Cần bật đủ quyền hệ thống ($done/$total)" else "Đã sẵn sàng ($done/$total)"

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
                    label = if (anyMissing) "Đạt $done/$total" else "Đủ $done/$total",
                    tone = if (done >= total) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }
            Text(
                text = if (a11yGranted && anyMissing) {
                    "Trợ năng đã BẬT — có thể hoàn tất nốt từ xa trên cmis.io.vn hoặc bấm OK trên TV."
                } else {
                    "Chỉ bật Trợ năng trên TV — phần còn lại có thể làm từ xa qua cmis.io.vn."
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (a11yGranted && anyMissing) AppColors.Green else AppColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
                    text = "Bấm OK (${done + 1}/$total): ${nextPending.actionLabel}",
                    containerColor = AppColors.Red,
                    enabled = !unlockBusy,
                    onClick = onRequestNext,
                    modifier = Modifier.fillMaxWidth().focusRequester(primaryFocusRequester),
                )
            }
            if (!a11yGranted) {
                Text(
                    text = "Nếu dòng Trợ năng bị mờ trên Android 15: bấm Mở Thông tin App -> chọn Cho phép cài đặt bị hạn chế -> quay lại Bật Trợ năng",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.PrimaryText,
                    lineHeight = 16.sp,
                )
                TammiOutlinedButton(
                    text = "Mở Thông tin App (Gỡ hạn chế Android 15)",
                    onClick = onOpenAppDetails,
                    enabled = !unlockBusy,
                    contentColor = AppColors.Primary,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TammiOutlinedButton(
                text = "Kiểm tra lại",
                onClick = onRecheckNow,
                enabled = !unlockBusy,
                contentColor = AppColors.Primary,
                compact = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val idText = if (shortId.isNotBlank()) "ID $shortId" else "ID ---"
            val pairText = if (pairingCode.isNotBlank()) " • Ghép: $pairingCode" else ""
            val rootText = if (rootShortLabel.isNotBlank()) " • $rootShortLabel" else ""
            val lanText = if (webConsoleUrl.isNotBlank()) " • LAN ${webConsoleUrl.removePrefix("http://")}" else ""
            val pinText = if (showDefaultPinHint && webConsoleUrl.isNotBlank()) " (PIN: 1234)" else ""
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
}

@Composable
private fun PermissionRequirementCard(
    stepNumber: Int,
    totalCount: Int,
    item: StartupPermissionItem,
    isNextPending: Boolean = false,
    compactWhenGranted: Boolean = true,
    onOpenAppDetails: (() -> Unit)? = null,
    onRequest: () -> Unit,
) {
    val isMissingRequired = !item.granted && item.required
    val border = when {
        item.granted -> AppColors.Green.copy(alpha = 0.38f)
        isNextPending -> AppColors.Red.copy(alpha = 0.78f)
        isMissingRequired -> AppColors.Red.copy(alpha = 0.32f)
        else -> AppColors.Border
    }
    val isExpandedCard = !item.granted && (isNextPending || !compactWhenGranted)
    val cardPadding = if (!isExpandedCard) {
        PaddingValues(horizontal = TammiSpacing.md, vertical = 9.dp)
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
                label = when {
                    item.granted -> "Đã xong"
                    isNextPending -> "CẦN BẬT"
                    else -> "Chờ bật"
                },
                tone = if (item.granted) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
            )
        }
        if (isExpandedCard) {
            Spacer(Modifier.height(4.dp))
            Text(item.description, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AppColors.TextSecondary, lineHeight = 16.sp)
            Spacer(Modifier.height(TammiSpacing.sm))
            TvActionButton(
                text = item.actionLabel,
                containerColor = AppColors.Red,
                onClick = onRequest,
                modifier = Modifier.fillMaxWidth(),
                compact = true,
            )
            if (onOpenAppDetails != null) {
                Spacer(Modifier.height(6.dp))
                TammiOutlinedButton(
                    text = "Mở Thông tin App (Gỡ hạn chế Android 15)",
                    onClick = onOpenAppDetails,
                    contentColor = AppColors.Primary,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
