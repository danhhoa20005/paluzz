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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.presentation.components.SystemInstallStatusStrip
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiErrorStateCard
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOfflineBanner
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.components.tammiFieldColors
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing

/**
 * Thẻ cài đặt & đăng nhập TV Box tối giản:
 * Bắt buộc nhập đầy đủ 4 thông tin (Tên Trường/Đơn vị, Tên vị trí Box, Tài khoản, Mật khẩu) và tự lưu vĩnh viễn 24/7.
 */
@Composable
internal fun LoginFormCard(
    state: LoginUiState,
    viewModel: LoginViewModel,
    isCompact: Boolean,
    modifier: Modifier = Modifier,
) {
    var showPassword by remember { mutableStateOf(false) }
    val fieldColors = tammiFieldColors()
    val accent = AppColors.Primary

    TammiGlassPanel(
        modifier = modifier,
        padding = PaddingValues(TammiSpacing.lg),
    ) {
        SystemInstallStatusStrip(
            showSummary = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(TammiSpacing.sm))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(accent))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Bước 3: Điền 4 thông tin bắt buộc (*)",
                    fontSize = if (isCompact) 16.sp else 22.sp,
                    fontWeight = FontWeight.Black,
                    color = AppColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Chỉ cài 1 lần duy nhất — TV Box tự nhớ vĩnh viễn kể cả khi mất điện",
                    fontSize = 12.sp,
                    color = AppColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(TammiSpacing.sm))

        Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
            if (!state.noticeBanner.isNullOrBlank()) {
                TammiOfflineBanner(message = state.noticeBanner.orEmpty())
                if (state.isAutoLoggingIn) {
                    TammiOutlinedButton(
                        text = "Huỷ tự đăng nhập",
                        compact = true,
                        onClick = viewModel::cancelAutoLogin,
                        contentColor = AppColors.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (!state.errorMessage.isNullOrBlank()) {
                TammiErrorStateCard(message = state.errorMessage.orEmpty(), onRetry = viewModel::submitLogin)
            }
            if (!state.serverTestResult.isNullOrBlank()) {
                val ok = state.serverTestResult.startsWith("Kết nối OK")
                TammiStatusPill(
                    label = state.serverTestResult,
                    tone = if (ok) TammiBadgeTone.SUCCESS else TammiBadgeTone.WARNING,
                )
            }

            if (!isCompact) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(TammiSpacing.md),
                ) {
                    OutlinedTextField(
                        value = state.schoolOrOrgName,
                        onValueChange = viewModel::onSchoolOrOrgNameChange,
                        label = { Text("1. Tên ${state.orgLabel} *", maxLines = 1) },
                        placeholder = { Text("VD: Trường TH Kim Đồng", maxLines = 1) },
                        singleLine = true,
                        shape = TammiRadii.inputShape,
                        colors = fieldColors,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = state.boxLocationName,
                        onValueChange = viewModel::onBoxLocationNameChange,
                        label = { Text("2. Tên vị trí TV Box *", maxLines = 1) },
                        placeholder = { Text("VD: Cổng Chính", maxLines = 1) },
                        singleLine = true,
                        shape = TammiRadii.inputShape,
                        colors = fieldColors,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                OutlinedTextField(
                    value = state.schoolOrOrgName,
                    onValueChange = viewModel::onSchoolOrOrgNameChange,
                    label = { Text("1. Tên ${state.orgLabel} *", maxLines = 1) },
                    placeholder = { Text("VD: Trường TH Kim Đồng", maxLines = 1) },
                    singleLine = true,
                    shape = TammiRadii.inputShape,
                    colors = fieldColors,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = state.boxLocationName,
                    onValueChange = viewModel::onBoxLocationNameChange,
                    label = { Text("2. Tên vị trí TV Box *", maxLines = 1) },
                    placeholder = { Text("VD: Cổng Chính", maxLines = 1) },
                    singleLine = true,
                    shape = TammiRadii.inputShape,
                    colors = fieldColors,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            OutlinedTextField(
                value = state.username,
                onValueChange = viewModel::onUsernameChange,
                label = { Text("3. Tài khoản đăng nhập *") },
                singleLine = true,
                shape = TammiRadii.inputShape,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = state.password,
                onValueChange = viewModel::onPasswordChange,
                label = { Text("4. Mật khẩu *") },
                singleLine = true,
                shape = TammiRadii.inputShape,
                colors = fieldColors,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    var pwToggleFocused by remember { mutableStateOf(false) }
                    TextButton(
                        onClick = { showPassword = !showPassword },
                        modifier = Modifier.onFocusChanged { pwToggleFocused = it.isFocused }.tvFocusRing(pwToggleFocused, 12),
                    ) {
                        Text(
                            text = if (showPassword) "Ẩn" else "Hiện",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = AppColors.PrimaryText,
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { viewModel.submitLogin() }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (state.showAdvancedServer || !state.errorMessage.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.xs)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        var serverFocused by remember { mutableStateOf(false) }
                        TextButton(
                            onClick = viewModel::toggleAdvancedServer,
                            modifier = Modifier.onFocusChanged { serverFocused = it.isFocused }.tvFocusRing(serverFocused, 10),
                        ) {
                            Text(
                                text = if (state.showAdvancedServer) "Ẩn địa chỉ máy chủ" else "Đổi địa chỉ máy chủ API",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = AppColors.TextSecondary,
                            )
                        }
                    }
                    if (state.showAdvancedServer) {
                        OutlinedTextField(
                            value = state.apiDomain,
                            onValueChange = viewModel::onApiDomainChange,
                            label = { Text("Địa chỉ API") },
                            singleLine = true,
                            shape = TammiRadii.inputShape,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TammiOutlinedButton(
                            text = if (state.isTestingServer) "Đang kiểm tra..." else "Kiểm tra kết nối máy chủ",
                            enabled = !state.isTestingServer && !state.isLoading,
                            compact = true,
                            onClick = viewModel::testServerConnection,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (state.isLoading) {
                val loadAccent = AppColors.readableAccent(accent)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = TammiSpacing.sm),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(progress = { 0.72f }, modifier = Modifier.size(22.dp), strokeWidth = 2.8.dp, color = loadAccent)
                    Spacer(Modifier.width(TammiSpacing.md))
                    Text("Đang lưu cấu hình & đăng nhập...", fontWeight = FontWeight.Bold, color = loadAccent)
                }
            } else {
                TvActionButton(
                    text = "Bước 4: Hoàn tất & Bắt đầu vận hành →",
                    containerColor = accent,
                    onClick = viewModel::submitLogin,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
