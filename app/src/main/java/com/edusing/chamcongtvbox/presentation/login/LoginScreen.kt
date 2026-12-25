package com.edusing.chamcongtvbox.presentation.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edusing.chamcongtvbox.presentation.components.TammiModeSwitcherCard
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.rememberDeviceUiSpec

/**
 * Màn hình Cài đặt lần đầu & Đăng nhập TV Box tối giản:
 * - **TV Box / Tablet (`isTwoPane`)**: 2 cột rõ việc (Trái: Chọn hệ thống + Hướng dẫn 4 bước cài đặt | Phải: Form 4 thông tin bắt buộc).
 * - **Điện thoại**: Chọn hệ thống → Hướng dẫn 4 bước → Form 4 thông tin bắt buộc → Tài khoản đã lưu (nếu có).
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (ui.isTwoPane) {
            Row(
                modifier = Modifier.widthIn(max = 1060.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TammiSpacing.xl),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(0.95f).verticalScroll(rememberScrollState()),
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
                    modifier = Modifier.weight(1.05f).verticalScroll(rememberScrollState()),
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
