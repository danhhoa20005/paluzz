package com.edusing.chamcongtvbox.presentation.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edusing.chamcongtvbox.presentation.components.EditDeviceDialog
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.components.TvSafeConfirmDialog
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.LocalFloatingNavBottomInset
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.rememberDeviceUiSpec

/**
 * Màn hình Trạm Trực **Liquid Glass 3D** gọn sạch, 1 ánh nhìn nắm trọn:
 * - **TV Box / Tablet (`isTwoPane`)**: Hero lệnh nhanh + 2 cột cân xứng 16:9.
 * - **Điện thoại**: Hero (Bắt đầu + Kiosk) → Máy chấm công (kèm Dò LAN & + Thêm gọn) → Nhật ký trực tiếp.
 */
@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onOpenAddDevice: () -> Unit,
    onOpenPushMembers: () -> Unit,
    onOpenDeviceUsers: () -> Unit,
    onOpenKiosk: () -> Unit,
    onLoggedOut: () -> Unit,
    onOpenHikControl: ((com.edusing.chamcongtvbox.domain.model.DeviceConfig) -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val ui = rememberDeviceUiSpec()

    LaunchedEffect(Unit) { viewModel.onEnterMainScreen() }

    Column(modifier = Modifier.fillMaxSize()) {
        if (ui.isTwoPane) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
                verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
            ) {
                GatewayHeroPanel(state, ui, onStartStop = viewModel::onStartOrStopClicked, onOpenKiosk = onOpenKiosk)
                if (!state.isRunning) {
                    OperationalStepStrip(
                        connectedCount = state.connectedCount,
                        isDiscovering = state.isDiscovering,
                        isTwoPane = true,
                        onStep1Discover = viewModel::onDiscoverDevicesClicked,
                        onStep2Sync = onOpenPushMembers,
                        onStep3Start = viewModel::onStartOrStopClicked,
                    )
                }
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ui.cardSpacing),
                ) {
                    if (state.isRunning) {
                        TvLiveStatusPane(
                            state = state,
                            modifier = Modifier.weight(0.68f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        )
                    } else {
                        Column(
                            modifier = Modifier.weight(0.95f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
                        ) {
                            UnpairedHikvisionCard(state.unpairedHikvisionDevices, state.isPairingHikvision, state.pairHikvisionError, viewModel::pairDiscoveredHikvision)
                            DevicesPane(
                                devices = state.devices, isRunning = false, isBusy = state.isBusy, isDiscovering = state.isDiscovering,
                                showQuickToolbar = true, isTv = ui.isTvDevice,
                                onDiscover = viewModel::onDiscoverDevicesClicked, onAddDevice = onOpenAddDevice,
                                onReconnectAll = viewModel::onConnectAllClicked, onRename = viewModel::requestRenameDevice,
                                onReconnect = { viewModel.onReconnectDevice(it.key) }, onDelete = viewModel::requestDeleteDevice,
                                onOpenDoor = viewModel::onOpenHikvisionDoor, onBackfillToday = viewModel::onBackfillHikvisionToday,
                                onOpenHikControl = onOpenHikControl,
                            )
                        }
                    }
                    LiveActivityPane(
                        events = state.events,
                        lastPollTime = state.lastPollTimeText,
                        totalToday = state.totalCheckInsToday,
                        scrollable = true,
                        isTv = ui.isTvDevice,
                        onClearLogs = viewModel::onClearLogsClicked,
                        modifier = Modifier.weight(if (state.isRunning) 1.32f else 1.05f).fillMaxHeight(),
                    )
                }
            }
        } else if (state.isRunning) {
            val bottomInset = LocalFloatingNavBottomInset.current
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = ui.horizontalPadding, end = ui.horizontalPadding, top = ui.verticalPadding, bottom = ui.verticalPadding + bottomInset),
                verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
            ) {
                GatewayHeroPanel(state, ui, onStartStop = viewModel::onStartOrStopClicked, onOpenKiosk = onOpenKiosk)
                LiveActivityPane(
                    events = state.events,
                    lastPollTime = state.lastPollTimeText,
                    totalToday = state.totalCheckInsToday,
                    scrollable = true,
                    isTv = false,
                    onClearLogs = viewModel::onClearLogsClicked,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        } else {
            val bottomInset = LocalFloatingNavBottomInset.current
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = ui.horizontalPadding, vertical = ui.verticalPadding),
                verticalArrangement = Arrangement.spacedBy(ui.cardSpacing),
            ) {
                GatewayHeroPanel(state, ui, onStartStop = viewModel::onStartOrStopClicked, onOpenKiosk = onOpenKiosk)
                OperationalStepStrip(
                    connectedCount = state.connectedCount,
                    isDiscovering = state.isDiscovering,
                    isTwoPane = false,
                    onStep1Discover = viewModel::onDiscoverDevicesClicked,
                    onStep2Sync = onOpenPushMembers,
                    onStep3Start = viewModel::onStartOrStopClicked,
                )
                UnpairedHikvisionCard(state.unpairedHikvisionDevices, state.isPairingHikvision, state.pairHikvisionError, viewModel::pairDiscoveredHikvision)
                DevicesPane(
                    devices = state.devices,
                    isRunning = false,
                    isBusy = state.isBusy,
                    isDiscovering = state.isDiscovering,
                    showQuickToolbar = true,
                    onDiscover = viewModel::onDiscoverDevicesClicked,
                    onAddDevice = onOpenAddDevice,
                    onReconnectAll = viewModel::onConnectAllClicked,
                    onRename = viewModel::requestRenameDevice,
                    onReconnect = { viewModel.onReconnectDevice(it.key) },
                    onDelete = viewModel::requestDeleteDevice,
                    onOpenDoor = viewModel::onOpenHikvisionDoor,
                    onBackfillToday = viewModel::onBackfillHikvisionToday,
                    onOpenHikControl = onOpenHikControl,
                    modifier = Modifier.fillMaxWidth(),
                )
                LiveActivityPane(
                    events = state.events,
                    lastPollTime = state.lastPollTimeText,
                    totalToday = state.totalCheckInsToday,
                    scrollable = false,
                    isTv = false,
                    onClearLogs = viewModel::onClearLogsClicked,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (bottomInset.value > 0f) Spacer(Modifier.height(bottomInset))
            }
        }
    }

    if (state.showStopConfirmDialog) {
        TvSafeConfirmDialog(
            title = "Dừng chấm công?",
            message = "Đang chấm bình thường không cần dừng. Bạn vẫn muốn tạm dừng?",
            confirmText = "Dừng ngay",
            cancelText = "Tiếp tục chạy",
            confirmColor = AppColors.Red,
            onConfirm = viewModel::confirmStopAttendance,
            onDismiss = viewModel::dismissStopDialog,
        )
    }

    if (state.showLogoutConfirmDialog) {
        TvSafeConfirmDialog(
            title = "Đổi tài khoản?",
            message = "Ngắt kết nối máy chấm công và quay về màn hình đăng nhập?",
            confirmText = "Đăng xuất",
            cancelText = "Huỷ",
            confirmColor = AppColors.Red,
            onConfirm = { viewModel.confirmLogout(onLoggedOut) },
            onDismiss = viewModel::dismissLogoutDialog,
        )
    }

    state.renameTarget?.let { target ->
        EditDeviceDialog(target, viewModel::confirmEditDevice, viewModel::dismissRenameDialog)
    }

    state.deleteTarget?.let { target ->
        TvSafeConfirmDialog(
            title = "Xoá máy khỏi danh sách?",
            message = "Xoá \"${target.displayName}\" (${target.ip}:${target.port})?\nDữ liệu trên máy chấm công vẫn được giữ nguyên.",
            confirmText = "Xoá",
            cancelText = "Huỷ an toàn",
            confirmColor = AppColors.Red,
            onConfirm = viewModel::confirmDeleteDevice,
            onDismiss = viewModel::dismissDeleteDialog,
        )
    }
}

/** Thanh chỉ dẫn 3 bước vận hành cực kỳ trực quan ngay trên Trạm trực khi chưa bấm chạy. */
@Composable
private fun OperationalStepStrip(
    connectedCount: Int,
    isDiscovering: Boolean,
    isTwoPane: Boolean,
    onStep1Discover: () -> Unit,
    onStep2Sync: () -> Unit,
    onStep3Start: () -> Unit,
) {
    val step1Done = connectedCount > 0
    TammiGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        padding = PaddingValues(horizontal = TammiSpacing.md, vertical = TammiSpacing.sm),
        borderColor = AppColors.Primary.copy(alpha = 0.30f),
    ) {
        if (isTwoPane) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepMiniCell(
                    num = "1",
                    done = step1Done,
                    highlighted = !step1Done,
                    title = "Bước 1: Nối máy quét",
                    sub = if (step1Done) "Đã nối $connectedCount máy" else "Bấm Dò LAN để tìm máy",
                    actionText = if (!step1Done && !isDiscovering) "Dò LAN" else null,
                    onAction = onStep1Discover,
                    modifier = Modifier.weight(1f),
                )
                StepMiniCell(
                    num = "2",
                    done = false,
                    highlighted = false,
                    title = "Bước 2: Đồng bộ danh sách",
                    sub = "Nạp người xuống máy quét",
                    actionText = if (step1Done) "Mở" else null,
                    isOutline = true,
                    onAction = onStep2Sync,
                    modifier = Modifier.weight(1f),
                )
                StepMiniCell(
                    num = "3",
                    done = false,
                    highlighted = step1Done,
                    title = "Bước 3: Chạy trực 24/7",
                    sub = "Tự thu nhận & gửi dữ liệu",
                    actionText = if (step1Done) "Bắt đầu" else null,
                    onAction = onStep3Start,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Làm theo 3 bước để vận hành:", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = AppColors.PrimaryText)
                StepMiniCell(
                    num = "1",
                    done = step1Done,
                    highlighted = !step1Done,
                    title = "Bước 1: Kết nối máy chấm công",
                    sub = if (step1Done) "Đã kết nối $connectedCount máy" else "Bấm Dò LAN để tự tìm máy",
                    actionText = if (!step1Done && !isDiscovering) "Dò LAN" else null,
                    onAction = onStep1Discover,
                )
                if (step1Done) {
                    StepMiniCell(
                        num = "2",
                        done = false,
                        highlighted = false,
                        title = "Bước 2: Đồng bộ danh sách (khi thêm người mới)",
                        sub = "Đẩy danh sách xuống máy chấm công",
                        actionText = "Mở",
                        isOutline = true,
                        onAction = onStep2Sync,
                    )
                    StepMiniCell(
                        num = "3",
                        done = false,
                        highlighted = true,
                        title = "Bước 3: Bấm Bắt đầu trực 24/7",
                        sub = "Tự động thu nhận lượt quét liên tục",
                        actionText = "Bắt đầu",
                        onAction = onStep3Start,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepMiniCell(
    num: String,
    done: Boolean,
    highlighted: Boolean,
    title: String,
    sub: String,
    actionText: String? = null,
    isOutline: Boolean = false,
    onAction: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val bg = if (highlighted) AppColors.PrimarySoft else AppColors.SurfaceSubtle
    val border = if (highlighted) AppColors.Primary else AppColors.Border
    val circleBg = if (done) AppColors.GreenBright else AppColors.Primary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(if (highlighted) 1.5.dp else 1.dp, border, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(20.dp).clip(CircleShape).background(circleBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(num, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Black)
        }
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.ExtraBold, color = AppColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, fontSize = 11.sp, color = AppColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (actionText != null) {
            Spacer(Modifier.width(6.dp))
            if (isOutline) {
                TammiOutlinedButton(actionText, onAction, compact = true, contentColor = AppColors.Primary)
            } else {
                TvActionButton(actionText, AppColors.Primary, onAction, compact = true)
            }
        }
    }
}
