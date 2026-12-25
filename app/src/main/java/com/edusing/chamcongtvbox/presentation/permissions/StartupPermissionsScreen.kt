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
 * Cổng **BẮT BUỘC bật Toàn quyền & Trợ năng TV Box 24/7** ngay khi mở ứng dụng:
 * - Chặn tuyệt đối (không có nút Bỏ qua, chặn phím Back) cho tới khi 100% quyền bắt buộc và Trợ năng đều ĐÃ BẬT.
 * - Hỗ trợ song song: Nút bấm OK cấp từng quyền 1 bước trên Remote TV + Nút Mở khóa Toàn quyền Tự động 1 chạm (Root / ADB / Hệ thống).
 * - Ngay khi đủ 100% quyền → tự động mở khóa và vào thẳng ứng dụng.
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
    onAutoUnlockAllOneClick: () -> Unit = {},
    onRecheckNow: () -> Unit,
) {
    // Bắt buộc cấp đủ 100% Toàn quyền & Trợ năng trước khi vào App — chặn phím Back thoát hoặc bỏ qua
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

    Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = if (ui.isTwoPane) 840.dp else 540.dp)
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
                onAutoUnlockAllOneClick = onAutoUnlockAllOneClick,
                onRecheckNow = onRecheckNow,
            )

            snapshot.items.forEachIndexed { idx, item ->
                PermissionRequirementCard(
                    stepNumber = idx + 1,
                    item = item,
                    isDefaultHome = snapshot.isDefaultHomeLauncher,
                    showHomeShortcut = item.type == StartupPermissionType.AUTO_LAUNCH_ON_BOOT && snapshot.canSetHomeLauncher,
                    onRequest = { onRequestPermission(item.type) },
                    onEnableTvHome = onEnableTvHomeLauncher,
                )
            }

            TammiGlassPanel(Modifier.fillMaxWidth(), PaddingValues(TammiSpacing.md), tier = LiquidGlassTier.CHROME) {
                Text(
                    text = "Hướng dẫn bật trực tiếp trên TV Box & Checklist 5 bước cài đặt không bỏ sót:",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = AppColors.Text,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "1. Bật Trợ năng (Bắt buộc — Báo Đỏ nếu thiếu): Bấm nút Đỏ ở trên (hoặc vào Cài đặt TV › Tùy chọn thiết bị › Hỗ trợ tiếp cận / Trợ năng › Dịch vụ đã tải xuống) › Chọn \"Chấm công & Điểm danh\" › Gạt BẬT (ON) › Bấm Cho phép / OK.\n" +
                        "2. Cấp đủ quyền trực 24/7: Bỏ giới hạn Pin (Không hạn chế) + Hiển thị trên ứng dụng khác / Đặt Màn hình chính TV + Cho phép cài cập nhật APK.\n" +
                        "3. Đăng nhập Tài khoản đơn vị (PALUZZ / Điểm Danh / Đón Trả) để máy tự lưu phiên 24/7.\n" +
                        "4. Cắm chung mạng LAN với máy Khuôn mặt Hikvision / Vân tay FKAttend để tự dò & thu nhận.\n" +
                        "5. Ngay khi bật đủ mục cuối cùng, ứng dụng tự mở thẳng vào màn hình làm việc.",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.TextSecondary,
                    lineHeight = 18.sp,
                )
                val idText = if (shortId.isNotBlank()) "ID $shortId" else "ID ---"
                val pairText = if (pairingCode.isNotBlank()) " • Ghép: $pairingCode" else ""
                val rootText = if (rootShortLabel.isNotBlank()) " • $rootShortLabel" else ""
                val lanText = if (webConsoleUrl.isNotBlank()) " • LAN: ${webConsoleUrl.removePrefix("http://")}" else ""
                val pinText = if (showDefaultPinHint && webConsoleUrl.isNotBlank()) " (Mã PIN: 1234)" else ""
                Spacer(Modifier.height(TammiSpacing.xs))
                Text(
                    text = "$idText$pairText$rootText$lanText$pinText",
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.PrimaryText,
                )
            }
        }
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
    onAutoUnlockAllOneClick: () -> Unit,
    onRecheckNow: () -> Unit,
) {
    val total = snapshot.totalMandatoryCount.coerceAtLeast(1)
    val done = snapshot.grantedMandatoryCount.coerceAtMost(total)
    val progress = done.toFloat() / total.toFloat()
    val a11yGranted = snapshot.items.firstOrNull { it.type == StartupPermissionType.REMOTE_ACCESSIBILITY }?.granted != false

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlassLayer(
                shape = TammiRadii.panelShape,
                tier = LiquidGlassTier.CHROME,
                borderOverride = if (!a11yGranted) AppColors.Red.copy(alpha = 0.78f) else AppColors.Red.copy(alpha = 0.45f),
                shadowElevation = 14.dp,
            ),
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(5.dp).background(if (!a11yGranted) AppColors.Red else AppColors.Primary))
        Column(modifier = Modifier.padding(TammiSpacing.lg), verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (!a11yGranted) "CẢNH BÁO ĐỎ: CHƯA BẬT TRỢ NĂNG TV BOX" else "Bắt buộc bật đủ Toàn quyền TV Box 24/7",
                    fontSize = if (isTv) 20.sp else 18.sp,
                    fontWeight = FontWeight.Black,
                    color = if (!a11yGranted) AppColors.Red else AppColors.Text,
                    modifier = Modifier.weight(1f),
                )
                TammiStatusPill(
                    label = if (!a11yGranted) "CHƯA BẬT TRỢ NĂNG ($done/$total)" else "Đã bật $done/$total (Bắt buộc)",
                    tone = if (done >= total) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                )
            }
            Text(
                text = "Bấm nút xanh bên dưới trên Remote TV để bật lần lượt từng quyền còn thiếu (hoặc bấm Mở khóa tự động 1 chạm nếu TV Box đã Root / bật ADB). Khi đủ $total/$total quyền, máy sẽ khởi động lại từ xa ổn định và luôn vào thẳng App 24/7.",
                fontSize = if (isTv) 13.5.sp else 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.TextSecondary,
                lineHeight = 19.sp,
            )
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                color = if (done >= total) AppColors.Green else if (!a11yGranted) AppColors.Red else AppColors.Primary,
                trackColor = AppColors.SurfaceMuted,
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
            )
            if (unlockBanner.isNotBlank()) {
                Text(
                    text = unlockBanner,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.PrimaryText,
                    lineHeight = 18.sp,
                )
            }
            if (nextPending != null) {
                val isA11yNext = nextPending.type == StartupPermissionType.REMOTE_ACCESSIBILITY
                TvActionButton(
                    text = "Bấm OK bật ngay (${done + 1}/$total): ${nextPending.actionLabel}",
                    containerColor = if (isA11yNext) AppColors.Red else AppColors.Primary,
                    enabled = !unlockBusy,
                    onClick = onRequestNext,
                    modifier = Modifier.fillMaxWidth().focusRequester(primaryFocusRequester),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                TammiOutlinedButton(
                    text = if (unlockBusy) "Đang tự nạp toàn quyền..." else "Mở khóa Toàn quyền 1 chạm (Root / ADB)",
                    onClick = onAutoUnlockAllOneClick,
                    enabled = !unlockBusy,
                    contentColor = AppColors.Primary,
                    compact = true,
                    modifier = Modifier.weight(1f),
                )
                TammiOutlinedButton(
                    text = "Kiểm tra lại",
                    onClick = onRecheckNow,
                    enabled = !unlockBusy,
                    contentColor = AppColors.Primary,
                    compact = true,
                )
            }
        }
    }
}

@Composable
private fun PermissionRequirementCard(
    stepNumber: Int,
    item: StartupPermissionItem,
    isDefaultHome: Boolean,
    showHomeShortcut: Boolean,
    onRequest: () -> Unit,
    onEnableTvHome: () -> Unit,
) {
    val isA11yMissing = !item.granted && item.type == StartupPermissionType.REMOTE_ACCESSIBILITY
    val border = when {
        item.granted -> AppColors.Green.copy(alpha = 0.38f)
        isA11yMissing -> AppColors.Red.copy(alpha = 0.72f)
        item.required -> AppColors.Red.copy(alpha = 0.38f)
        else -> AppColors.Border
    }
    TammiGlassPanel(Modifier.fillMaxWidth(), PaddingValues(TammiSpacing.lg), borderColor = border) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (item.granted) AppColors.GreenBright else AppColors.Red))
            Text(
                text = "$stepNumber. ${item.title}",
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                color = if (isA11yMissing) AppColors.Red else AppColors.Text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TammiStatusPill(
                label = if (item.granted) "Đã bật" else if (isA11yMissing) "CHƯA BẬT · BÁO ĐỎ" else if (item.required) "CHƯA BẬT · Bắt buộc" else "Tuỳ chọn",
                tone = if (item.granted) TammiBadgeTone.SUCCESS else if (item.required) TammiBadgeTone.DANGER else TammiBadgeTone.NEUTRAL,
            )
        }
        Spacer(Modifier.height(TammiSpacing.xs))
        Text(item.description, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = AppColors.TextSecondary, lineHeight = 18.sp)
        if (!item.granted || (showHomeShortcut && !isDefaultHome)) {
            Spacer(Modifier.height(TammiSpacing.md))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                if (!item.granted) {
                    TvActionButton(
                        item.actionLabel,
                        if (isA11yMissing) AppColors.Red else AppColors.Primary,
                        onRequest,
                        Modifier.weight(1f),
                        compact = true,
                    )
                }
                if (showHomeShortcut && !isDefaultHome) {
                    TammiOutlinedButton(
                        text = "Đặt Màn hình chính TV",
                        onClick = onEnableTvHome,
                        modifier = Modifier.weight(1f),
                        compact = true,
                        contentColor = AppColors.Primary,
                        borderColor = AppColors.Primary.copy(alpha = 0.42f),
                    )
                }
            }
        }
    }
}
