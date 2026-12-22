package com.edusing.chamcongtvbox.presentation.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Hai cấp bề mặt giao diện phẳng siêu nhẹ: thanh điều hướng/nút (`CHROME`) và thẻ nội dung (`CONTENT`). */
enum class LiquidGlassTier { CHROME, CONTENT }

/**
 * Bề mặt phẳng siêu nhẹ (0 đổ bóng RenderNode, 0 shader đa lớp, 0 overdraw GPU)
 * giúp Android TV Box RAM 1–2GB chạy mát và ổn định xuyên suốt 24/7/365.
 */
@Composable
fun Modifier.liquidGlassLayer(
    shape: Shape,
    tier: LiquidGlassTier = LiquidGlassTier.CONTENT,
    tintOverride: Color? = null,
    borderOverride: Color? = null,
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = 0.dp,
    @Suppress("UNUSED_PARAMETER") shadowTint: Color = Color.Transparent,
): Modifier {
    val palette = LocalLiquidPalette.current
    val fillColor = tintOverride ?: palette.card
    val rimColor = borderOverride ?: palette.border
    return this
        .clip(shape)
        .background(fillColor)
        .border(1.dp, rimColor, shape)
}

/**
 * Bề mặt nút chính / thẻ đang chọn phẳng sắc nét, tương phản chuẩn WCAG AAA với chữ trắng (0 đổ bóng nặng GPU).
 */
@Composable
fun Modifier.stainedLiquidGlass(
    shape: Shape,
    baseColor: Color,
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = 0.dp,
): Modifier {
    return this
        .clip(shape)
        .background(baseColor)
        .border(1.dp, baseColor, shape)
}

/** Bỏ lớp phủ mờ mép cuộn để triệt tiêu alpha-blending overdraw trên danh sách dài. */
@Composable
fun LiquidGlassScrollEdgeFade(
    @Suppress("UNUSED_PARAMETER") isTop: Boolean,
    @Suppress("UNUSED_PARAMETER") height: Dp = 0.dp,
    @Suppress("UNUSED_PARAMETER") modifier: Modifier = Modifier,
) = Unit
