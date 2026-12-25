package com.edusing.chamcongtvbox.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.edusing.chamcongtvbox.presentation.theme.AppColors
import com.edusing.chamcongtvbox.presentation.theme.LiquidGlassTier
import com.edusing.chamcongtvbox.presentation.theme.TammiRadii
import com.edusing.chamcongtvbox.presentation.theme.TammiSpacing
import com.edusing.chamcongtvbox.presentation.theme.TammiType
import com.edusing.chamcongtvbox.presentation.theme.liquidGlassLayer
import com.edusing.chamcongtvbox.presentation.theme.stainedLiquidGlass
import com.edusing.chamcongtvbox.presentation.theme.tvFocusRing

/**
 * Nút chính phẳng siêu nhẹ (0 animation lò xo, 0 scale/shadow) tối ưu cho TV Box D-Pad 24/7.
 */
@Composable
fun TvActionButton(
    text: String,
    containerColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    contentColor: Color = Color.White,
    onDarkSurface: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }

    val surfaceMod = when {
        !enabled -> Modifier.clip(TammiRadii.buttonShape).background(AppColors.SurfaceMuted)
        containerColor == Color.White -> Modifier.liquidGlassLayer(
            shape = TammiRadii.buttonShape,
            tier = LiquidGlassTier.CHROME,
            tintOverride = Color.White,
        )
        else -> Modifier.stainedLiquidGlass(
            shape = TammiRadii.buttonShape,
            baseColor = containerColor,
        )
    }

    Box(
        modifier = modifier
            .widthIn(min = if (compact) 112.dp else 128.dp)
            .height(if (compact) 40.dp else TammiSpacing.touchMin)
            .alpha(if (enabled) 1f else 0.56f)
            .then(surfaceMod)
            .onFocusChanged { focused = it.isFocused }
            .tvFocusRing(focused, cornerRadiusDp = 8, onDark = onDarkSurface || containerColor != Color.White)
            .semantics { role = Role.Button }
            .clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = if (compact) TammiSpacing.md else TammiSpacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) contentColor else AppColors.Muted,
            fontWeight = FontWeight.Bold,
            fontSize = TammiType.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Nút phụ phẳng siêu nhẹ (0 animation, tương phản AAA). */
@Composable
fun TammiOutlinedButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
    contentColor: Color = AppColors.Primary,
    borderColor: Color? = null,
    onDarkSurface: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }

    val effectiveTextColor = when {
        !enabled -> AppColors.Muted
        onDarkSurface -> Color.White
        else -> AppColors.readableAccent(contentColor)
    }
    val glassMod = when {
        !enabled -> Modifier.clip(TammiRadii.buttonShape).background(AppColors.SurfaceMuted)
        onDarkSurface -> Modifier.liquidGlassLayer(
            shape = TammiRadii.buttonShape,
            tier = LiquidGlassTier.CHROME,
            tintOverride = Color.White.copy(alpha = 0.18f),
            borderOverride = Color.White.copy(alpha = 0.42f),
        )
        else -> Modifier.liquidGlassLayer(
            shape = TammiRadii.buttonShape,
            tier = LiquidGlassTier.CHROME,
            tintOverride = Color.White,
            borderOverride = borderColor ?: AppColors.Border,
        )
    }

    Box(
        modifier = modifier
            .widthIn(min = if (compact) 112.dp else 128.dp)
            .height(if (compact) 40.dp else TammiSpacing.touchMin)
            .alpha(if (enabled) 1f else 0.56f)
            .then(glassMod)
            .onFocusChanged { focused = it.isFocused }
            .tvFocusRing(focused, cornerRadiusDp = 8, onDark = onDarkSurface)
            .semantics { role = Role.Button }
            .clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = if (compact) TammiSpacing.md else TammiSpacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = effectiveTextColor,
            fontWeight = FontWeight.Bold,
            fontSize = TammiType.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Chip lọc viên thuốc phẳng siêu nhẹ (0 animation). */
@Composable
fun LiquidGlassChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selectedColor: Color = AppColors.Primary,
    unselectedLabelColor: Color = AppColors.Text,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }

    val surfaceMod = if (selected) {
        Modifier.stainedLiquidGlass(shape = TammiRadii.buttonShape, baseColor = selectedColor)
    } else {
        Modifier.liquidGlassLayer(
            shape = TammiRadii.buttonShape,
            tier = LiquidGlassTier.CHROME,
            tintOverride = Color.White,
            borderOverride = AppColors.Border,
        )
    }

    Box(
        modifier = modifier
            .widthIn(min = 96.dp)
            .height(36.dp)
            .alpha(if (enabled) 1f else 0.55f)
            .then(surfaceMod)
            .onFocusChanged { focused = it.isFocused }
            .tvFocusRing(focused, cornerRadiusDp = 8, onDark = selected)
            .semantics { role = Role.Tab; this.selected = selected }
            .clickable(interactionSource = interactionSource, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = TammiSpacing.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else AppColors.readableAccent(unselectedLabelColor),
            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
            fontSize = TammiType.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
