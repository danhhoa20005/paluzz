package com.edusing.chamcongtvbox.presentation.login

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing

/**
 * Bảng hướng dẫn cài đặt TV Box mới (4 bước chuẩn, tự đánh dấu tiến độ trực tiếp):
 * thay thế hoàn toàn nội dung giới thiệu cũ bằng quy trình thực tế rõ ràng, tối giản.
 */
@Composable
internal fun LoginHeroPanel(
    mode: AppMode,
    missingFields: List<String>,
    shortId: String = "",
    pairingCode: String = "",
    centralConnected: Boolean = false,
    webConsoleUrl: String = "",
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val a11yOn by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow.collectAsStateWithLifecycle()
    val homeOsOn by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.defaultHomeLauncherFlow.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(context)
    }
    val twoPillarsInstalled = a11yOn && homeOsOn
    val installedCount = (if (a11yOn) 1 else 0) + (if (homeOsOn) 1 else 0)
    val localShortId by com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.assignedShortIdFlow.collectAsStateWithLifecycle()
    val effShortId = shortId.ifBlank { localShortId }
    val allInfoComplete = missingFields.isEmpty()

    TammiGlassPanel(
        modifier = modifier.fillMaxWidth(),
        padding = PaddingValues(TammiSpacing.lg),
        tier = LiquidGlassTier.CHROME,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(AppColors.Primary))
                Text(
                    text = "Trình tự cài đặt lần đầu (Làm lần lượt 1 → 4)",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Black,
                    color = AppColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            SetupStepRow(
                stepNumber = "1",
                done = twoPillarsInstalled,
                urgent = !twoPillarsInstalled,
                title = if (twoPillarsInstalled) {
                    "Bước 1: ĐÃ CÀI ĐỦ 2/2 (Trợ năng & Hệ điều hành TV)"
                } else {
                    "Bước 1: CHƯA CÀI ĐỦ ($installedCount/2 yêu cầu hệ thống bắt buộc)"
                },
                subtitle = "Trợ năng: ${if (a11yOn) "Đã cài" else "CHƯA CÀI"} • Hệ điều hành TV: ${if (homeOsOn) "Đã cài" else "CHƯA CÀI"}",
            )

            SetupStepRow(
                stepNumber = "2",
                done = true,
                urgent = false,
                title = "Bước 2: Chọn Hệ thống (${mode.shortLabel})",
                subtitle = "Đổi ở thanh chọn Hệ thống phía trên nếu cần",
            )

            SetupStepRow(
                stepNumber = "3",
                done = allInfoComplete,
                urgent = false,
                title = if (allInfoComplete) "Bước 3: Đã điền đủ 4 mục bắt buộc" else "Bước 3: Điền đủ 4 ô thông tin (*)",
                subtitle = if (allInfoComplete) {
                    "Đã đủ Tên đơn vị, Vị trí Box, Tài khoản & Mật khẩu"
                } else {
                    "Còn thiếu: ${missingFields.joinToString(", ")}"
                },
            )

            SetupStepRow(
                stepNumber = "4",
                done = twoPillarsInstalled && allInfoComplete,
                urgent = false,
                title = "Bước 4: Bấm Hoàn tất để bắt đầu",
                subtitle = "Ứng dụng sẽ tự dò máy quét trong mạng LAN & trực 24/7",
            )

            HorizontalDivider(color = AppColors.Border.copy(alpha = 0.5f))

            val idPart = if (effShortId.isNotBlank()) "ID $effShortId" else "ID ---"
            val pairPart = if (pairingCode.isNotBlank()) " • Ghép: $pairingCode" else ""
            val cmisPart = if (centralConnected) " • Web Tổng OK" else " • Tự nối Web Tổng"
            val lanPart = if (webConsoleUrl.isNotBlank()) " • LAN ${webConsoleUrl.removePrefix("http://")}" else ""
            Text(
                text = "$idPart$pairPart$cmisPart$lanPart",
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
private fun SetupStepRow(
    stepNumber: String,
    done: Boolean,
    urgent: Boolean,
    title: String,
    subtitle: String,
) {
    val badgeBg = when {
        done -> AppColors.Green
        urgent -> AppColors.Red
        else -> AppColors.Primary.copy(alpha = 0.14f)
    }
    val badgeFg = when {
        done || urgent -> Color.White
        else -> AppColors.PrimaryText
    }
    val rowBg = when {
        done -> AppColors.GreenSoft
        urgent -> Color(0xFFFEE2E2)
        else -> AppColors.SurfaceSubtle
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(rowBg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(badgeBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stepNumber,
                fontSize = 11.sp,
                fontWeight = FontWeight.Black,
                color = badgeFg,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.ExtraBold,
                color = if (urgent) AppColors.RedText else AppColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = AppColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
