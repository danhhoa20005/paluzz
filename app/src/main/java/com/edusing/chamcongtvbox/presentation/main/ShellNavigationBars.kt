package com.edusing.chamcongtvbox.presentation.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.domain.repository.InternetStatus
import com.edusing.chamcongtvbox.presentation.components.TammiBadgeTone
import com.edusing.chamcongtvbox.presentation.components.TammiGlassPanel
import com.edusing.chamcongtvbox.presentation.components.TammiModeBadgeButton
import com.edusing.chamcongtvbox.presentation.components.TammiOutlinedButton
import com.edusing.chamcongtvbox.presentation.components.TammiStatusPill
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.DeviceUiSpec
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.liquidGlassLayer
import com.edusing.chamcongtvbox.presentation.theme.rememberReducedMotion
import com.edusing.chamcongtvbox.presentation.theme.stainedLiquidGlass
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing

/** Thanh điều hướng đáy nổi **Light Liquid Glass AAAAA**: nền kính trắng sáng + viên tab đang chọn Xanh Apple sắc nét. */
@Composable
internal fun PhoneBottomNavigationBar(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return
    val reducedMotion = rememberReducedMotion()
    val safeIndex = selectedIndex.coerceIn(0, tabs.lastIndex)

    Box(modifier = modifier.fillMaxWidth().padding(horizontal = TammiSpacing.lg, vertical = TammiSpacing.md)) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlassLayer(shape = CircleShape, tier = LiquidGlassTier.CHROME, borderOverride = AppColors.Border, shadowElevation = 16.dp)
                .padding(TammiSpacing.xs),
        ) {
            val tabWidth = maxWidth / tabs.size
            val lensOffset = tabWidth * safeIndex
            Box(
                modifier = Modifier
                    .offset(x = lensOffset)
                    .width(tabWidth)
                    .height(44.dp)
                    .stainedLiquidGlass(shape = CircleShape, baseColor = AppColors.Primary, shadowElevation = 8.dp),
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                tabs.forEachIndexed { idx, label ->
                    val isSel = idx == safeIndex
                    val interaction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(CircleShape)
                            .semantics { role = Role.Tab; selected = isSel }
                            .clickable(interactionSource = interaction, indication = null) { onSelect(idx) }
                            .padding(horizontal = TammiSpacing.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = if (isSel) Color.White else AppColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** Thanh điều hướng nổi bên trái **Light Liquid Glass AAAAA** cho **Android TV Box & Tablet** (D-Pad sắc nét từ xa 3m). */
@Composable
internal fun TvSideNavigationRail(
    state: MainUiState,
    tabs: List<String>,
    selectedIndex: Int,
    ui: DeviceUiSpec,
    onSelect: (Int) -> Unit,
    onModeClick: () -> Unit,
    onLogoutClick: () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val safeIndex = selectedIndex.coerceIn(0, (tabs.size - 1).coerceAtLeast(0))
    val itemHeight = if (ui.isTvDevice) 48.dp else 44.dp
    val itemGap = TammiSpacing.sm
    val itemShape = RoundedCornerShape(8.dp)

    Box(
        modifier = Modifier
            .width(ui.sidebarWidth)
            .fillMaxHeight()
            .padding(start = ui.horizontalPadding, top = ui.verticalPadding, bottom = ui.verticalPadding),
    ) {
        TammiGlassPanel(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(),
            padding = PaddingValues(TammiSpacing.lg),
            tier = LiquidGlassTier.CHROME,
        ) {
            val shortId by com.edusing.chamcongtvbox.data.local.HardwareBoxIdentity.assignedShortIdFlow.collectAsState()
            val idBadgeText = if (shortId.isNotBlank()) "ID $shortId" else "ID ---"
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(24.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF0F172A))
                        .border(BorderStroke(1.dp, Color(0xFF334155)), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp),
                ) {
                    Text(
                        text = idBadgeText,
                        color = Color(0xFFF8FAFC),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(24.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFDBEAFE))
                        .border(BorderStroke(1.dp, Color(0xFF93C5FD)), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp),
                ) {
                    Text(
                        text = "PM CHẤM CÔNG",
                        color = Color(0xFF1E3A8A),
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Phiên bản v${com.edusing.chamcongtvbox.BuildConfig.VERSION_NAME}",
                color = AppColors.Muted,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = state.orgName.uppercase().ifBlank { state.activeMode.shortLabel.uppercase() },
                color = AppColors.Text,
                fontWeight = FontWeight.Black,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(TammiSpacing.sm))
            TammiModeBadgeButton(activeMode = state.activeMode, onClick = onModeClick)
            Spacer(Modifier.height(TammiSpacing.md))
            HorizontalDivider(color = AppColors.Border.copy(alpha = 0.75f))
            Spacer(Modifier.height(TammiSpacing.md))

            val lensOffsetY = (itemHeight + itemGap) * safeIndex
            Box(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .offset(y = lensOffsetY)
                        .fillMaxWidth()
                        .height(itemHeight)
                        .stainedLiquidGlass(shape = itemShape, baseColor = AppColors.Primary, shadowElevation = 0.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(itemGap), modifier = Modifier.fillMaxWidth()) {
                    tabs.forEachIndexed { idx, label ->
                        val isSel = idx == safeIndex
                        var focused by remember { mutableStateOf(false) }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(itemHeight)
                                .clip(itemShape)
                                .then(if (!isSel) Modifier.background(AppColors.SurfaceSubtle) else Modifier)
                                .onFocusChanged { focused = it.isFocused }
                                .tvFocusRing(focused, cornerRadiusDp = 8, onDark = isSel)
                                .semantics { role = Role.Tab; selected = isSel }
                                .clickable { onSelect(idx) }
                                .padding(horizontal = TammiSpacing.md),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = label,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (isSel) Color.White else AppColors.Text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            Column(verticalArrangement = Arrangement.spacedBy(TammiSpacing.sm), modifier = Modifier.fillMaxWidth()) {
                val navContext = androidx.compose.ui.platform.LocalContext.current
                val a11yOn by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.accessibilityEnabledFlow.collectAsState()
                val homeOsOn by com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.defaultHomeLauncherFlow.collectAsState()
                val autoLaunchReady = homeOsOn || a11yOn || com.edusing.chamcongtvbox.service.TvAutoBootHelper.hasOverlayPermission(navContext)
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(navContext)
                    com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(navContext)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.openOrEnableAccessibilityOneStep(navContext)
                            android.widget.Toast.makeText(navContext, msg, android.widget.Toast.LENGTH_LONG).show()
                            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshAccessibilityState(navContext)
                        },
                ) {
                    TammiStatusPill(
                        label = if (a11yOn) "Trợ năng: ĐÃ CÀI" else "Trợ năng: CHƯA CÀI",
                        modifier = Modifier.fillMaxWidth(),
                        tone = if (a11yOn) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            val (_, msg) = com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.setSystemHomeKioskMode(
                                context = navContext,
                                enabled = true,
                                allowInteractivePrompt = true,
                            )
                            android.widget.Toast.makeText(navContext, msg, android.widget.Toast.LENGTH_LONG).show()
                            com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(navContext)
                        },
                ) {
                    TammiStatusPill(
                        label = if (autoLaunchReady) "Tự mở App: ĐÃ CÀI" else "Tự mở App: CHƯA CÀI",
                        modifier = Modifier.fillMaxWidth(),
                        tone = if (autoLaunchReady) TammiBadgeTone.SUCCESS else TammiBadgeTone.DANGER,
                    )
                }
                val (netLabel, netTone) = when (state.internetStatus) {
                    InternetStatus.ONLINE -> "Mạng OK" to TammiBadgeTone.SUCCESS
                    InternetStatus.OFFLINE -> "Mất mạng" to TammiBadgeTone.DANGER
                    InternetStatus.RECOVERING -> "Đang nối..." to TammiBadgeTone.WARNING
                    InternetStatus.CHECKING -> "Kiểm tra" to TammiBadgeTone.INFO
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TammiStatusPill(netLabel, Modifier.weight(1f), netTone)
                    TammiStatusPill(
                        "${state.connectedCount}/${state.totalDeviceCount} máy",
                        Modifier.weight(1f),
                        if (state.connectedCount > 0) TammiBadgeTone.SUCCESS else TammiBadgeTone.NEUTRAL,
                    )
                }
                if (!state.isRunning) {
                    TammiOutlinedButton(
                        text = "Đổi TK",
                        onClick = onLogoutClick,
                        modifier = Modifier.fillMaxWidth(),
                        compact = true,
                        contentColor = AppColors.Red,
                        borderColor = AppColors.Red.copy(alpha = 0.38f),
                    )
                }
            }
        }
    }
}
