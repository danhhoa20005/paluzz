package com.edusing.chamcongtvbox.presentation.adddevice

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.presentation.components.LiquidGlassChip
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.tammiFieldColors
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing

/** Bộ chọn giao thức đã ẩn Hikvision theo chuẩn vận hành máy chấm công FK cổng 5005. */
@Composable
internal fun ProtocolPickerCards(
    @Suppress("UNUSED_PARAMETER") selected: DeviceProtocol,
    @Suppress("UNUSED_PARAMETER") onSelect: (DeviceProtocol) -> Unit,
) {
    // Ẩn hoàn toàn bộ chọn giao thức Hikvision — mặc định 100% FK cổng 5005.
}

/** Khu vực tuỳ chọn kỹ thuật nâng cao của máy chấm công FK cổng 5005. */
@Composable
internal fun AddDeviceAdvancedSection(
    state: AddDeviceUiState,
    viewModel: AddDeviceViewModel,
) {
    val fieldColors = tammiFieldColors()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TammiRadii.inputShape)
            .background(AppColors.SurfaceSubtle)
            .border(1.dp, AppColors.Border, TammiRadii.inputShape)
            .padding(TammiSpacing.md),
        verticalArrangement = Arrangement.spacedBy(TammiSpacing.md),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            OutlinedTextField(
                value = state.port, onValueChange = viewModel::onPortChange, label = { Text("Cổng") },
                singleLine = true, shape = TammiRadii.inputShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = state.machineNo, onValueChange = viewModel::onMachineNoChange, label = { Text("Số máy") },
                singleLine = true, shape = TammiRadii.inputShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(0.9f),
            )
            OutlinedTextField(
                value = state.commPassword, onValueChange = viewModel::onCommPasswordChange, label = { Text("MK (0)") },
                singleLine = true, shape = TammiRadii.inputShape, colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(0.9f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            Text("Truyền:", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = AppColors.Text)
            LiquidGlassChip("TCP (Chuẩn)", selected = !state.useUdp, onClick = { viewModel.onUseUdpChange(false) })
            LiquidGlassChip("UDP", selected = state.useUdp, onClick = { viewModel.onUseUdpChange(true) })
        }

        state.ipSuggestion?.let { sug ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TammiRadii.inputShape)
                    .background(AppColors.GreenSoft)
                    .border(1.dp, AppColors.Green.copy(alpha = 0.28f), TammiRadii.inputShape)
                    .padding(horizontal = TammiSpacing.md, vertical = TammiSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("IP tĩnh trống gợi ý: ${sug.suggestedIp}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = AppColors.GreenText)
                    Text("Mask ${sug.subnetMask} • GW ${sug.gateway}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = AppColors.GreenText)
                }
                TammiOutlinedButton(
                    text = "Đổi", compact = true, enabled = !state.isLoadingSuggestion,
                    contentColor = AppColors.GreenText, onClick = viewModel::suggestNextFreeIp,
                )
            }
        }
    }
}
