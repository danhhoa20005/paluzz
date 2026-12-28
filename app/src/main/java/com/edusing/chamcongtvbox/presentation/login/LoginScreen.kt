package com.edusing.chamcongtvbox.presentation.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edusing.chamcongtvbox.presentation.components.SystemInstallStatusStrip
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiModeSwitcherCard
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.rememberDeviceUiSpec

/**
 * Màn hình Cài đặt lần đầu & Đăng nhập TV Box tối giản:
 * - **Mặc định trên TV Box**: Chế độ **Chờ cài từ xa qua Web Tổng (`cmis.io.vn`)** cực kỳ đơn giản (0 ô nhập chữ gây rối, chỉ hiển thị Mã ID + Mã 6 số + nút Nhận cấu hình ngay; bấm 1 nút nếu muốn tự nhập trên TV).
 * - **TV Box (khi bấm Tự nhập trên TV)**: 2 cột rõ việc.
 */
@Composable
fun LoginScreen(
    viewModel: LoginViewModel,
    webConsoleUrl: String = "",
    centralPairingCode: String = "",
    centralShortId: String = "",
    centralConnected: Boolean = false,
    centralServerLabel: String = "cmis.io.vn",
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val ui = rememberDeviceUiSpec()
    val context = androidx.compose.ui.platform.LocalContext.current
    val permSnap = com.edusing.chamcongtvbox.service.StartupPermissionsHelper.evaluate(context)
    if (!permSnap.allMandatoryGranted) {
        // Bật hết 100% yêu cầu hệ thống mới hiển thị trang đăng nhập (tuyệt đối không render form đăng nhập khi còn thiếu bất kỳ quyền nào)
        return
    }

    var showManualFormOnTv by rememberSaveable { mutableStateOf(false) }
    val syncBtnFocus = remember { FocusRequester() }
    val a11yOn by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
    }

    if (ui.isTvDevice && !showManualFormOnTv && state.errorMessage.isNullOrBlank()) {
        LaunchedEffect(Unit) { runCatching { syncBtnFocus.requestFocus() } }
        val idDisp = if (centralShortId.isNotBlank()) "ID $centralShortId" else "ID ---"
        val pairDisp = if (centralPairingCode.isNotBlank()) centralPairingCode else "------"
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
            contentAlignment = Alignment.Center,
        ) {
            TammiGlassPanel(modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TammiStatusPill(
                            label = "ỨNG DỤNG 2 · PM CHẤM CÔNG",
                            tone = TammiBadgeTone.INFO,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            TammiStatusPill(
                                label = if (a11yOn) "Trợ năng: ĐÃ BẬT" else "Trợ năng: Chưa bật",
                                tone = if (a11yOn) TammiBadgeTone.SUCCESS else TammiBadgeTone.WARNING,
                            )
                            TammiStatusPill(
                                label = if (centralConnected) "Đã nối $centralServerLabel" else "Đang nối $centralServerLabel",
                                tone = if (centralConnected) TammiBadgeTone.SUCCESS else TammiBadgeTone.WARNING,
                            )
                        }
                    }
                    Text(
                        text = if (state.isAutoLoggingIn || state.isLoading) {
                            state.noticeBanner ?: "Đang tự động đăng nhập & bật trực 24/7..."
                        } else {
                            "Sẵn sàng nhận cấu hình từ xa qua Web Tổng"
                        },
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Black,
                        color = AppColors.Text,
                    )
                    Text(
                        text = "$idDisp · Mã 6 số: $pairDisp",
                        fontSize = 28.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Black,
                        color = AppColors.PrimaryText,
                    )
                    Text(
                        text = "Mở Web Tổng cmis.io.vn trên máy tính / điện thoại → bấm + Setup PM Chấm công → nhập $idDisp (hoặc $pairDisp) để cài Trường, Tài khoản, tự dò máy Khuôn mặt/Vân tay LAN & trực 24/7 từ xa (0 cần gõ chữ trên TV)." +
                            (if (webConsoleUrl.isNotBlank()) "\nHoặc cài qua mạng LAN nội bộ: $webConsoleUrl" else ""),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.TextSecondary,
                        lineHeight = 20.sp,
                    )
                    if (!a11yOn) {
                        Text(
                            text = "Nếu dòng Trợ năng bị mờ trên Android 15: bấm Mở Thông tin App -> chọn Cho phép cài đặt bị hạn chế -> quay lại Bật Trợ năng",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AppColors.PrimaryText,
                            lineHeight = 17.sp,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TammiOutlinedButton(
                                text = "Bật Trợ năng TV Box",
                                onClick = {
                                    val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openOrEnableAccessibilityOneStep(context)
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(context)
                                },
                                contentColor = AppColors.Primary,
                                compact = true,
                                modifier = Modifier.weight(1f),
                            )
                            TammiOutlinedButton(
                                text = "Mở Thông tin App (Android 15)",
                                onClick = {
                                    val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openAppDetailsForRestrictedSettings(context)
                                    android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                                },
                                contentColor = AppColors.Primary,
                                compact = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    TvActionButton(
                        text = if (state.isAutoLoggingIn || state.isLoading) "Đang tự đăng nhập..." else "Nhận cấu hình từ xa ngay (cmis.io.vn)",
                        containerColor = AppColors.Primary,
                        enabled = !state.isLoading,
                        onClick = viewModel::triggerCentralSyncNow,
                        modifier = Modifier.fillMaxWidth().focusRequester(syncBtnFocus),
                    )
                    TammiOutlinedButton(
                        text = "Tự nhập trên TV (khi không dùng Web Tổng)",
                        onClick = { showManualFormOnTv = true },
                        contentColor = AppColors.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (ui.isTwoPane) {
            Row(
                modifier = Modifier.widthIn(max = 1120.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TammiSpacing.md),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
                ) {
                    if (ui.isTvDevice) {
                        TammiOutlinedButton(
                            text = "Thu gọn — Chờ cài từ xa qua Web Tổng (cmis.io.vn)",
                            onClick = { showManualFormOnTv = false },
                            contentColor = AppColors.Primary,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    TammiModeSwitcherCard(
                        activeMode = state.activeMode,
                        enabled = !state.isLoading,
                        onSelectMode = viewModel::switchMode,
                    )
                    LoginHeroPanel(
                        mode = state.activeMode,
                        missingFields = state.missingMandatoryFields,
                        shortId = centralShortId,
                        pairingCode = centralPairingCode,
                        centralConnected = centralConnected,
                        webConsoleUrl = webConsoleUrl,
                    )
                    if (state.savedAccounts.isNotEmpty()) {
                        SavedAccountsPane(
                            accounts = state.savedAccounts,
                            onSelect = viewModel::selectSavedAccount,
                            onDelete = viewModel::deleteSavedAccount,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                LoginFormCard(
                    state = state,
                    viewModel = viewModel,
                    isCompact = false,
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
            ) {
                TammiModeSwitcherCard(
                    activeMode = state.activeMode,
                    enabled = !state.isLoading,
                    onSelectMode = viewModel::switchMode,
                )
                LoginHeroPanel(
                    mode = state.activeMode,
                    missingFields = state.missingMandatoryFields,
                    shortId = centralShortId,
                    pairingCode = centralPairingCode,
                    centralConnected = centralConnected,
                    webConsoleUrl = webConsoleUrl,
                )
                LoginFormCard(
                    state = state,
                    viewModel = viewModel,
                    isCompact = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.savedAccounts.isNotEmpty()) {
                    SavedAccountsPane(
                        accounts = state.savedAccounts,
                        onSelect = viewModel::selectSavedAccount,
                        onDelete = viewModel::deleteSavedAccount,
                        compact = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
