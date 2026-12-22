package com.edusing.chamcongtvbox.presentation.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.presentation.components.LiquidGlassChip
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.components.tammiFieldColors
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.rememberDeviceUiSpec
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing
import com.edusing.chamcongtvbox.service.central.CentralConnectionSnapshot

/**
 * Thẻ cấu hình kết nối **Server Trung Tâm** trên màn hình Cài đặt TV Box:
 * - Cùng mạng LAN với máy tính chạy Server Trung Tâm: tự bắt sóng UDP `53541`, `0` cần nhập IP.
 * - Khác mạng / Điều khiển từ nhà: nhập link cố định `https://...` (nếu Server tắt, Box vẫn trực quét độc lập 24/7).
 */
@Composable
internal fun CentralServerCard(
    centralSnapshot: CentralConnectionSnapshot,
    serverUrlInput: String,
    boxNameInput: String,
    groupNameInput: String,
    onServerUrlChange: (String) -> Unit,
    onBoxNameChange: (String) -> Unit,
    onGroupNameChange: (String) -> Unit,
    onSaveClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pillLabel = when {
        centralSnapshot.connected && centralSnapshot.approved -> "Đã kết nối"
        centralSnapshot.connected && !centralSnapshot.approved -> "Chờ duyệt ${centralSnapshot.pairingCode}"
        serverUrlInput.isNotBlank() || centralSnapshot.discoveredLanUrl.isNotBlank() -> "Tự nối lại"
        else -> "Tự dò LAN"
    }
    val pillTone = when {
        centralSnapshot.connected && centralSnapshot.approved -> TammiBadgeTone.SUCCESS
        centralSnapshot.connected -> TammiBadgeTone.WARNING
        else -> TammiBadgeTone.NEUTRAL
    }

    TammiGlassPanel(modifier = modifier.fillMaxWidth(), padding = PaddingValues(TammiSpacing.lg)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Server Trung Tâm (Từ xa)", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AppColors.Text)
                    Text(
                        text = if (centralSnapshot.pairingCode.isNotBlank()) {
                            "Mã Box: ${centralSnapshot.pairingCode} • Server tắt Box vẫn chấm 24/7"
                        } else {
                            "Server tắt Box vẫn trực chấm công độc lập 24/7"
                        },
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AppColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TammiStatusPill(label = pillLabel, tone = pillTone)
            }

            if (centralSnapshot.message.isNotBlank()) {
                Text(
                    text = centralSnapshot.message,
                    fontSize = 12.sp,
                    color = if (centralSnapshot.connected) AppColors.PrimaryText else AppColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            var urlFocused by remember { mutableStateOf(false) }
            var nameFocused by remember { mutableStateOf(false) }
            var groupFocused by remember { mutableStateOf(false) }
            val ui = rememberDeviceUiSpec()

            OutlinedTextField(
                value = serverUrlInput,
                onValueChange = onServerUrlChange,
                label = { Text("Địa chỉ Server CMIS (trống = tự dò LAN)", maxLines = 1) },
                placeholder = { Text("VD: https://cmis.io.vn hoặc cmis.local:9090", maxLines = 1) },
                singleLine = true,
                shape = TammiRadii.inputShape,
                colors = tammiFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { urlFocused = it.isFocused }
                    .tvFocusRing(urlFocused, 14),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LiquidGlassChip(
                    label = "cmis.io.vn",
                    selected = serverUrlInput.trim().equals("https://cmis.io.vn", ignoreCase = true),
                    onClick = { onServerUrlChange("https://cmis.io.vn") },
                )
                LiquidGlassChip(
                    label = "cmis.local:9090",
                    selected = serverUrlInput.trim().equals("http://cmis.local:9090", ignoreCase = true),
                    onClick = { onServerUrlChange("http://cmis.local:9090") },
                )
                LiquidGlassChip(
                    label = "Tự dò LAN",
                    selected = serverUrlInput.isBlank(),
                    onClick = { onServerUrlChange("") },
                )
            }

            if (ui.isTwoPane) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = boxNameInput,
                        onValueChange = onBoxNameChange,
                        label = { Text("Tên riêng TV Box", maxLines = 1) },
                        placeholder = { Text("VD: Máy Khuôn Mặt Cổng 1", maxLines = 1) },
                        singleLine = true,
                        shape = TammiRadii.inputShape,
                        colors = tammiFieldColors(),
                        modifier = Modifier
                            .weight(1f)
                            .onFocusChanged { nameFocused = it.isFocused }
                            .tvFocusRing(nameFocused, 14),
                    )
                    OutlinedTextField(
                        value = groupNameInput,
                        onValueChange = onGroupNameChange,
                        label = { Text("Nhóm phân loại / Trường", maxLines = 1) },
                        placeholder = { Text("VD: Trường TH Đông Hưng", maxLines = 1) },
                        singleLine = true,
                        shape = TammiRadii.inputShape,
                        colors = tammiFieldColors(),
                        modifier = Modifier
                            .weight(1f)
                            .onFocusChanged { groupFocused = it.isFocused }
                            .tvFocusRing(groupFocused, 14),
                    )
                }
            } else {
                OutlinedTextField(
                    value = boxNameInput,
                    onValueChange = onBoxNameChange,
                    label = { Text("Tên hiển thị TV Box (chọn theo tên)", maxLines = 1) },
                    placeholder = { Text("VD: Máy Vân Tay Khu A", maxLines = 1) },
                    singleLine = true,
                    shape = TammiRadii.inputShape,
                    colors = tammiFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { nameFocused = it.isFocused }
                        .tvFocusRing(nameFocused, 14),
                )

                OutlinedTextField(
                    value = groupNameInput,
                    onValueChange = onGroupNameChange,
                    label = { Text("Nhóm phân loại / Trường / Khu vực", maxLines = 1) },
                    placeholder = { Text("VD: Trường MN Thần Khê - Cơ sở 1", maxLines = 1) },
                    singleLine = true,
                    shape = TammiRadii.inputShape,
                    colors = tammiFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { groupFocused = it.isFocused }
                        .tvFocusRing(groupFocused, 14),
                )
            }

            TvActionButton(
                text = "Lưu Định Danh & Kết nối Web Tổng",
                containerColor = AppColors.Primary,
                compact = true,
                onClick = onSaveClick,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
