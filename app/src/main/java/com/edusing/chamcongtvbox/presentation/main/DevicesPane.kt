package com.edusing.chamcongtvbox.presentation.main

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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.domain.model.DeviceConfig
import com.edusing.chamcongtvbox.domain.model.DeviceConnectionState
import com.edusing.chamcongtvbox.domain.model.DeviceRuntimeStatus
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiEmptyStateView
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.components.TvActionButton
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing

/** Khu vực Máy chấm công **Liquid Glass 3D** cân xứng, không trùng lặp thao tác, tối ưu cả TV Box & Điện thoại. */
@Composable
internal fun DevicesPane(
    devices: List<DeviceRuntimeStatus>,
    isRunning: Boolean,
    isBusy: Boolean,
    isDiscovering: Boolean,
    onDiscover: () -> Unit,
    onReconnectAll: () -> Unit,
    onRename: (DeviceConfig) -> Unit,
    onReconnect: (DeviceConfig) -> Unit,
    onDelete: (DeviceConfig) -> Unit,
    modifier: Modifier = Modifier,
    showQuickToolbar: Boolean = false,
    isTv: Boolean = false,
    onAddDevice: (() -> Unit)? = null,
    onOpenDoor: ((DeviceConfig) -> Unit)? = null,
    onBackfillToday: ((DeviceConfig) -> Unit)? = null,
    onOpenHikControl: ((DeviceConfig) -> Unit)? = null,
) {
    var showTechDetails by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = TammiSpacing.xs),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (!isRunning) "Bước 1 · Máy chấm công (${devices.size})" else "Máy chấm công (${devices.size})",
                fontWeight = FontWeight.Bold,
                fontSize = if (isTv) 17.sp else 15.sp,
                color = AppColors.Text,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TammiSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                if (devices.isNotEmpty()) {
                    TammiOutlinedButton(
                        text = if (showTechDetails) "Ẩn chi tiết" else "Xem chi tiết",
                        enabled = true,
                        compact = true,
                        contentColor = AppColors.TextSecondary,
                        onClick = { showTechDetails = !showTechDetails },
                    )
                }
                if (showQuickToolbar && !isRunning) {
                    if (isDiscovering) {
                        TvActionButton(
                            text = "Dừng quét",
                            containerColor = AppColors.Red,
                            enabled = true,
                            compact = true,
                            onClick = onDiscover,
                        )
                    } else {
                        TammiOutlinedButton(
                            text = "Dò LAN",
                            enabled = !isBusy,
                            compact = true,
                            contentColor = AppColors.Primary,
                            onClick = onDiscover,
                        )
                    }
                    if (onAddDevice != null) {
                        TvActionButton(
                            text = "+ Thêm",
                            containerColor = AppColors.Primary,
                            enabled = !isBusy || isDiscovering,
                            compact = true,
                            onClick = onAddDevice,
                        )
                    }
                    if (isTv && devices.size > 1 && !isDiscovering) {
                        TammiOutlinedButton(text = "Nối hết", enabled = !isBusy, compact = true, onClick = onReconnectAll)
                    }
                } else if (devices.size > 1 && !isRunning && !isDiscovering) {
                    TammiOutlinedButton(text = "Nối lại hết", enabled = !isBusy, compact = true, onClick = onReconnectAll)
                }
            }
        }

        if (devices.isEmpty()) {
            TammiGlassPanel(modifier = Modifier.fillMaxWidth()) {
                TammiEmptyStateView(
                    accentColor = AppColors.OrbTeal,
                    title = if (isDiscovering) "Đang dò máy trong LAN..." else "Chưa có máy chấm công",
                    subtitle = if (isDiscovering) {
                        "Đợi vài giây hoặc bấm + Thêm để nhập IP máy."
                    } else {
                        "Tự dò máy Khuôn mặt & Vân tay trong mạng LAN."
                    },
                    actionLabel = if (isDiscovering) "Dừng dò" else "Dò máy",
                    onAction = if (isDiscovering) onDiscover else (onAddDevice ?: onDiscover),
                )
            }
        } else {
            val boxShortId by com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.assignedShortIdFlow.collectAsState()
            devices.forEachIndexed { idx, item ->
                val isHikOnline = item.config.isHikvision && item.isConnected
                val subCode = if (boxShortId.isNotBlank()) "$boxShortId-${idx + 1}" else "#${idx + 1}"
                TerminalCard(
                    item = item, subCode = subCode, showTechDetails = showTechDetails, isRunning = isRunning, isBusy = isBusy, isTv = isTv,
                    onRename = { onRename(item.config) }, onReconnect = { onReconnect(item.config) }, onDelete = { onDelete(item.config) },
                    onOpenDoor = if (isHikOnline && onOpenDoor != null) ({ onOpenDoor(item.config) }) else null,
                    onBackfillToday = if (isHikOnline && onBackfillToday != null) ({ onBackfillToday(item.config) }) else null,
                    onOpenHikControl = if (isHikOnline && onOpenHikControl != null) ({ onOpenHikControl(item.config) }) else null,
                )
            }
        }
    }
}

@Composable
private fun TerminalCard(
    item: DeviceRuntimeStatus,
    subCode: String,
    showTechDetails: Boolean,
    isRunning: Boolean,
    isBusy: Boolean,
    isTv: Boolean,
    onRename: () -> Unit,
    onReconnect: () -> Unit,
    onDelete: () -> Unit,
    onOpenDoor: (() -> Unit)? = null,
    onBackfillToday: (() -> Unit)? = null,
    onOpenHikControl: (() -> Unit)? = null,
) {
    val (accentColor, pillLabel, pillTone) = when (item.state) {
        DeviceConnectionState.CONNECTED -> Triple(AppColors.GreenBright, "Online", TammiBadgeTone.SUCCESS)
        DeviceConnectionState.CONNECTING -> Triple(AppColors.Amber, "Đang nối", TammiBadgeTone.WARNING)
        DeviceConnectionState.ERROR -> Triple(AppColors.Red, "Offline", TammiBadgeTone.DANGER)
        DeviceConnectionState.DISCONNECTED -> Triple(AppColors.Gray, "Chưa nối", TammiBadgeTone.NEUTRAL)
    }

    val cardBorder = when (item.state) {
        DeviceConnectionState.CONNECTED -> AppColors.Green.copy(alpha = 0.34f)
        DeviceConnectionState.ERROR -> AppColors.Red.copy(alpha = 0.34f)
        else -> AppColors.Border
    }

    TammiGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        padding = PaddingValues(if (isTv) TammiSpacing.lg else TammiSpacing.md),
        borderColor = cardBorder,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(9.dp).clip(CircleShape).background(accentColor))
            Spacer(Modifier.width(TammiSpacing.md))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TammiSpacing.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(Color(0xFF0F172A))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = subCode,
                            fontFamily = FontFamily.Monospace,
                            fontSize = if (isTv) 11.5.sp else 10.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFF8FAFC),
                            maxLines = 1,
                        )
                    }
                    Text(item.config.displayName, fontSize = if (isTv) 16.sp else 15.sp, fontWeight = FontWeight.Bold, color = AppColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val hwKind = if (item.config.isHikvision) "Khuôn mặt" else "Vân tay"
                val subText = if (showTechDetails) "$hwKind • ${item.config.ip}:${item.config.port}" else hwKind
                Text(subText, fontFamily = FontFamily.Monospace, fontSize = if (isTv) 13.sp else 12.sp, color = AppColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(TammiSpacing.sm))
            TammiStatusPill(label = pillLabel, tone = pillTone)
        }

        if (!item.lastError.isNullOrBlank()) {
            Spacer(Modifier.height(TammiSpacing.sm))
            Text(item.lastError, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = AppColors.RedText, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        Spacer(Modifier.height(TammiSpacing.md))

        // Đúng 1 hàng nút gọn gàng, 1 hành động chính rõ ràng (mọi công cụ sâu của Hikvision gói gọn trong Quản trị)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                onOpenHikControl != null -> TvActionButton("Quản trị", AppColors.Primary, onOpenHikControl, Modifier.weight(1.15f), !isBusy, compact = true)
                !item.isConnected -> TvActionButton("Nối lại", AppColors.Primary, onReconnect, Modifier.weight(1.15f), !isBusy, compact = true)
                else -> TammiOutlinedButton("Nối lại", onReconnect, Modifier.weight(1f), !isBusy, compact = true)
            }
            if (!isRunning) {
                TammiOutlinedButton("Sửa", onRename, Modifier.weight(0.95f), !isBusy, compact = true, contentColor = AppColors.Text)
                TammiOutlinedButton("Xoá", onDelete, Modifier.weight(0.8f), !isBusy, compact = true, contentColor = AppColors.Red, borderColor = AppColors.Red.copy(alpha = 0.28f))
            } else if (onOpenDoor != null) {
                TvActionButton("Mở cửa", AppColors.Primary, onOpenDoor, Modifier.weight(1f), !isBusy, compact = true)
            }
        }
    }
}

/** Bảng thông số trực 24/7 tầm nhìn xa 3m dành riêng cho TV Box (không lồng khung trong khung). */
@Composable
internal fun TvLiveStatusPane(state: MainUiState, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(TammiSpacing.md)) {
        TammiGlassPanel(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(TammiSpacing.lg), borderColor = AppColors.Primary.copy(alpha = 0.34f)) {
            Text("Hôm nay", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.TextSecondary)
            Spacer(Modifier.height(TammiSpacing.xs))
            Text("${state.totalCheckInsToday}", fontSize = 44.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, letterSpacing = (-1).sp, color = AppColors.PrimaryText)
            val pollShort = state.lastPollTimeText.substringBefore(" ")
            Text(if (pollShort.isNotBlank()) "Gần nhất: $pollShort" else "Đang trực...", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = AppColors.TextSecondary)
        }
        TammiGlassPanel(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(TammiSpacing.lg)) {
            Text("Máy quét (${state.connectedCount}/${state.totalDeviceCount})", fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = AppColors.Text)
            Spacer(Modifier.height(TammiSpacing.md))
            state.devices.forEachIndexed { idx, dev ->
                if (idx > 0) HorizontalDivider(color = AppColors.Border.copy(alpha = 0.42f))
                val dot = if (dev.isConnected) AppColors.GreenBright else AppColors.Red
                val hwKind = if (dev.config.isHikvision) "Khuôn mặt" else "Vân tay"
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = TammiSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(TammiSpacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dev.config.displayName, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(hwKind, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = AppColors.TextSecondary)
                    }
                    Text(if (dev.isConnected) "Online" else "Offline", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = if (dev.isConnected) AppColors.GreenText else AppColors.RedText)
                }
            }
        }
    }
}
