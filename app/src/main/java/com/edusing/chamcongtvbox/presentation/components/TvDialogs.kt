package com.edusing.chamcongtvbox.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing

/**
 * Hộp thoại Popup Cảnh báo & Xác nhận an toàn **Chrome Liquid Glass 3D**:
 * - Mọi thao tác nguy hiểm (`confirmColor == AppColors.Red`) hiển thị rõ nhãn cảnh báo Đỏ, khung hậu quả Đỏ
 *   và bắt buộc người dùng tích chọn xác nhận đầy đủ mới mở khóa nút thực thi.
 * - Đặt focus D-Pad mặc định vào nút Huỷ an toàn để không bao giờ bấm nhầm trên Remote TV.
 */
@Composable
fun TvSafeConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    cancelText: String = "Huỷ an toàn",
    confirmColor: Color = AppColors.Red,
    requireExplicitCheck: Boolean = (confirmColor == AppColors.Red),
    explicitCheckLabel: String = "Tôi đã kiểm tra kỹ và xác nhận thực hiện thao tác nguy hiểm này",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isDanger = (confirmColor == AppColors.Red) || requireExplicitCheck
    var checked by remember(title, message) { mutableStateOf(false) }
    var checkFocused by remember { mutableStateOf(false) }
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TammiGlassPanel(
            modifier = Modifier.fillMaxWidth(0.90f),
            padding = PaddingValues(TammiSpacing.xl),
            borderColor = if (isDanger) AppColors.Red.copy(alpha = 0.52f) else confirmColor.copy(alpha = 0.36f),
            tier = LiquidGlassTier.CHROME,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.md)) {
                if (isDanger) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(AppColors.RedSoft)
                            .border(1.dp, AppColors.Red.copy(alpha = 0.45f), CircleShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "CẢNH BÁO THAO TÁC NGUY HIỂM",
                            color = AppColors.RedText,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 11.5.sp,
                        )
                    }
                }
                Text(text = title, fontWeight = FontWeight.Black, fontSize = 18.sp, color = if (isDanger) AppColors.RedText else AppColors.Text)
                if (isDanger) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(TammiRadii.inputShape)
                            .background(AppColors.RedSoft)
                            .border(1.dp, AppColors.Red.copy(alpha = 0.38f), TammiRadii.inputShape)
                            .padding(TammiSpacing.md),
                    ) {
                        Text(text = message, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.Text, lineHeight = 20.sp)
                    }
                } else {
                    Text(text = message, fontSize = 14.sp, color = AppColors.TextSecondary, lineHeight = 20.sp)
                }

                if (requireExplicitCheck) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(TammiRadii.inputShape)
                            .background(if (checked) AppColors.RedSoft else AppColors.SurfaceSubtle)
                            .border(
                                width = if (checked) 1.5.dp else 1.dp,
                                color = if (checked) AppColors.Red else AppColors.Border,
                                shape = TammiRadii.inputShape,
                            )
                            .onFocusChanged { checkFocused = it.isFocused }
                            .tvFocusRing(checkFocused, cornerRadiusDp = 14)
                            .clickable { checked = !checked }
                            .padding(horizontal = TammiSpacing.md, vertical = TammiSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { checked = it },
                            colors = CheckboxDefaults.colors(
                                checkedColor = AppColors.Red,
                                uncheckedColor = AppColors.TextSecondary,
                            ),
                        )
                        Spacer(Modifier.width(TammiSpacing.xs))
                        Text(
                            text = explicitCheckLabel,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = AppColors.Text,
                            lineHeight = 18.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.height(TammiSpacing.xs))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                    TammiOutlinedButton(
                        text = cancelText,
                        onClick = onDismiss,
                        compact = true,
                        contentColor = AppColors.Text,
                        modifier = Modifier.weight(1f).focusRequester(cancelFocus),
                    )
                    TvActionButton(
                        text = confirmText,
                        containerColor = confirmColor,
                        enabled = !requireExplicitCheck || checked,
                        onClick = onConfirm,
                        compact = true,
                        modifier = Modifier.weight(1.15f),
                    )
                }
            }
        }
    }
}

/** Hộp thoại đặt/sửa tên hiển thị cho máy chấm công dạng **Chrome Liquid Glass 3D**. */
@Composable
fun RenameDeviceDialog(
    currentName: String,
    deviceIp: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(currentName) { mutableStateOf(currentName) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TammiGlassPanel(
            modifier = Modifier.fillMaxWidth(0.90f),
            padding = PaddingValues(TammiSpacing.xl),
            tier = LiquidGlassTier.CHROME,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.md)) {
                Text("Đổi tên máy chấm công", fontWeight = FontWeight.Black, fontSize = 18.sp, color = AppColors.Text)
                Text("IP: $deviceIp", color = AppColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Tên hiển thị (VD: Cổng chính)") },
                    singleLine = true,
                    shape = TammiRadii.inputShape,
                    colors = tammiFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                    TammiOutlinedButton(text = "Huỷ", onClick = onDismiss, compact = true, contentColor = AppColors.Text, modifier = Modifier.weight(1f))
                    TvActionButton(text = "Lưu tên", containerColor = AppColors.Primary, onClick = { onConfirm(name) }, compact = true, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
