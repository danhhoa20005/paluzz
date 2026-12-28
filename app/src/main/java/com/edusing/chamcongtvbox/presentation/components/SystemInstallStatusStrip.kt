package com.edusing.chamcongtvbox.presentation.components

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edusing.chamcongtvbox.service.SystemRebootAndBootBridge

/**
 * Thanh hiển thị trực tiếp trạng thái **ĐÃ CÀI / CHƯA CÀI** của 2 trụ cột hệ thống bắt buộc:
 * 1. **Trợ năng TV Box**
 * 2. **Hệ điều hành TV (Thay thế Giao diện Hệ thống / Vào thẳng App)**
 * Dùng đồng nhất trên cả Giao diện Đăng nhập và Bên trong Giao diện làm việc.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SystemInstallStatusStrip(
    showSummary: Boolean = true,
    compactWhenAllGranted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val a11yOn by SystemRebootAndBootBridge.accessibilityEnabledFlow.collectAsStateWithLifecycle()
    val homeOsOn by SystemRebootAndBootBridge.defaultHomeLauncherFlow.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        SystemRebootAndBootBridge.refreshAccessibilityState(context)
        SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(context)
    }

    val autoLaunchReady = homeOsOn || a11yOn || com.edusing.chamcongtvbox.service.TvAutoBootHelper.hasOverlayPermission(context)
    val doneCount = (if (a11yOn) 1 else 0) + (if (autoLaunchReady) 1 else 0)
    val allInstalled = a11yOn && autoLaunchReady

    if (compactWhenAllGranted && allInstalled) {
        TammiStatusPill(
            label = "Hệ thống 2/2: ĐÃ CÀI",
            tone = TammiBadgeTone.SUCCESS,
            modifier = modifier,
        )
        return
    }

    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showSummary) {
            TammiStatusPill(
                label = if (allInstalled) "Tiện ích hệ thống: Đã bật 2/2" else "Tiện ích hệ thống: Tùy chọn ($doneCount/2)",
                tone = if (allInstalled) TammiBadgeTone.SUCCESS else TammiBadgeTone.INFO,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable {
                    val (_, msg) = SystemRebootAndBootBridge.openOrEnableAccessibilityOneStep(context)
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    SystemRebootAndBootBridge.refreshAccessibilityState(context)
                },
        ) {
            TammiStatusPill(
                label = if (a11yOn) "Trợ năng: ĐÃ BẬT" else "Trợ năng: Tùy chọn",
                tone = if (a11yOn) TammiBadgeTone.SUCCESS else TammiBadgeTone.INFO,
            )
        }
        if (!a11yOn) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable {
                        val (_, msg) = SystemRebootAndBootBridge.openAppDetailsForRestrictedSettings(context)
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    },
            ) {
                TammiStatusPill(
                    label = "Mở Thông tin App (Android 15)",
                    tone = TammiBadgeTone.WARNING,
                )
            }
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable {
                    val (_, msg) = SystemRebootAndBootBridge.setSystemHomeKioskMode(
                        context = context,
                        enabled = true,
                        allowInteractivePrompt = true,
                    )
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    SystemRebootAndBootBridge.refreshDefaultHomeLauncherState(context)
                },
        ) {
            TammiStatusPill(
                label = if (autoLaunchReady) "Tự mở App: ĐÃ BẬT" else "Tự mở App: Tùy chọn",
                tone = if (autoLaunchReady) TammiBadgeTone.SUCCESS else TammiBadgeTone.INFO,
            )
        }
    }
}
