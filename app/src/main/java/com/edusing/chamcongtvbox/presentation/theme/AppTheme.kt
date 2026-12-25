package com.edusing.chamcongtvbox.presentation.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Khoảng trống đáy tự động để nội dung cuộn trôi mượt phía sau thanh viên thuốc Liquid Glass nổi. */
val LocalFloatingNavBottomInset = staticCompositionLocalOf { 0.dp }

/** Thang khoảng cách bội số 4/8dp đồng nhất tuyệt đối cho Điện thoại, Tablet và TV Box. */
object TammiSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val xxxl = 32.dp
    val touchMin = 48.dp
}

/** Thang cỡ chữ chuẩn Google Material Design 3 sắp xếp nghiêm ngặt từ Nhỏ -> To (11 -> 12 -> 14 -> 16 -> 22 -> 28sp). */
object TammiType {
    val labelSmall = 11.sp
    val labelMedium = 12.sp
    val bodyMedium = 14.sp
    val labelLarge = 14.sp
    val titleMedium = 16.sp
    val titleLarge = 22.sp
    val headlineMedium = 28.sp
}

private fun tammiM3Typography(): Typography = Typography(
    headlineMedium = TextStyle(fontSize = TammiType.headlineMedium, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = TammiType.titleLarge, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = TammiType.titleMedium, lineHeight = 24.sp, fontWeight = FontWeight.Bold),
    bodyLarge = TextStyle(fontSize = TammiType.titleMedium, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = TammiType.bodyMedium, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = TammiType.labelMedium, lineHeight = 16.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = TammiType.labelLarge, lineHeight = 20.sp, fontWeight = FontWeight.Bold),
    labelMedium = TextStyle(fontSize = TammiType.labelMedium, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = TammiType.labelSmall, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
)

/** Thang bo góc chuẩn Google Material Design 3 (Extra Small 6dp, Small 8dp, Medium Card 12dp, Large 16dp). */
object TammiRadii {
    val sm = 6.dp
    val md = 8.dp
    val lg = 12.dp
    val xl = 12.dp
    val xxl = 16.dp
    val pill = 999.dp

    val cardShape = RoundedCornerShape(12.dp)
    val panelShape = RoundedCornerShape(12.dp)
    val inputShape = RoundedCornerShape(8.dp)
    val buttonShape = RoundedCornerShape(8.dp)
    val badgeShape = RoundedCornerShape(6.dp)
}

/**
 * Cổng đọc màu ngữ nghĩa **Liquid Glass 3D** động (tự chuyển mượt giữa Daylight Crystal & Midnight Obsidian):
 * đảm bảo **WCAG 2.2 AAA** cả ngày lẫn đêm mà không cần viết lại từng màn hình.
 */
object AppColors {
    private val p: LiquidPalette
        @Composable @ReadOnlyComposable get() = LocalLiquidPalette.current

    val isDark: Boolean @Composable @ReadOnlyComposable get() = p.isDark
    val Canvas: Color @Composable @ReadOnlyComposable get() = p.canvas
    val CanvasBrush: Brush @Composable @ReadOnlyComposable get() = p.canvasBrush
    val AuraCobalt: Color @Composable @ReadOnlyComposable get() = p.auraCobalt
    val AuraTeal: Color @Composable @ReadOnlyComposable get() = p.auraTeal
    val AuraViolet: Color @Composable @ReadOnlyComposable get() = p.auraViolet
    val AuraSky: Color @Composable @ReadOnlyComposable get() = p.auraSky
    val Bg: Color @Composable @ReadOnlyComposable get() = p.canvas

    val ChromeGlassBrush: Brush @Composable @ReadOnlyComposable get() = p.chromeGlassBrush
    val ChromeRimBrush: Brush @Composable @ReadOnlyComposable get() = p.chromeRimBrush
    val Card: Color @Composable @ReadOnlyComposable get() = p.card
    val GlassSurfaceBrush: Brush @Composable @ReadOnlyComposable get() = p.glassSurfaceBrush
    val GlassRimBrush: Brush @Composable @ReadOnlyComposable get() = p.glassRimBrush
    val ScrollEdgeFade: Color @Composable @ReadOnlyComposable get() = p.scrollEdgeFade
    val SegThumbTint: Color @Composable @ReadOnlyComposable get() = p.segThumbTint
    val InputFocusedBg: Color @Composable @ReadOnlyComposable get() = p.inputFocusedBg

    val SurfaceSubtle: Color @Composable @ReadOnlyComposable get() = p.surfaceSubtle
    val SurfaceMuted: Color @Composable @ReadOnlyComposable get() = p.surfaceMuted
    val Border: Color @Composable @ReadOnlyComposable get() = p.border
    val Line: Color @Composable @ReadOnlyComposable get() = p.border
    val ShadowTint: Color @Composable @ReadOnlyComposable get() = p.shadowTint

    val Text: Color @Composable @ReadOnlyComposable get() = p.text
    val TextSecondary: Color @Composable @ReadOnlyComposable get() = p.textSecondary
    val Muted: Color @Composable @ReadOnlyComposable get() = p.muted
    val Gray: Color @Composable @ReadOnlyComposable get() = p.muted

    val Primary: Color @Composable @ReadOnlyComposable get() = p.primary
    val PrimaryDark: Color @Composable @ReadOnlyComposable get() = p.primaryDark
    val PrimaryText: Color @Composable @ReadOnlyComposable get() = p.primaryText
    val PrimarySoft: Color @Composable @ReadOnlyComposable get() = p.primarySoft

    val HeroIdleColor: Color @Composable @ReadOnlyComposable get() = p.heroIdleColor
    val HeroRunningColor: Color @Composable @ReadOnlyComposable get() = p.heroRunningColor
    val HeroSubtitle: Color @Composable @ReadOnlyComposable get() = p.heroSubtitle

    val Green: Color @Composable @ReadOnlyComposable get() = p.green
    val GreenBright: Color @Composable @ReadOnlyComposable get() = p.greenBright
    val GreenSoft: Color @Composable @ReadOnlyComposable get() = p.greenSoft
    val GreenText: Color @Composable @ReadOnlyComposable get() = p.greenText

    val Red: Color @Composable @ReadOnlyComposable get() = p.red
    val RedText: Color @Composable @ReadOnlyComposable get() = p.redText
    val RedSoft: Color @Composable @ReadOnlyComposable get() = p.redSoft

    val Amber: Color @Composable @ReadOnlyComposable get() = p.amber
    val AmberBright: Color @Composable @ReadOnlyComposable get() = p.amberBright
    val AmberSoft: Color @Composable @ReadOnlyComposable get() = p.amberSoft
    val AmberText: Color @Composable @ReadOnlyComposable get() = p.amberText

    val Info: Color @Composable @ReadOnlyComposable get() = p.info
    val InfoText: Color @Composable @ReadOnlyComposable get() = p.infoText
    val InfoSoft: Color @Composable @ReadOnlyComposable get() = p.infoSoft

    val OrbCobalt: Color @Composable @ReadOnlyComposable get() = p.orbCobalt
    val OrbTeal: Color @Composable @ReadOnlyComposable get() = p.orbTeal
    val OrbAmber: Color @Composable @ReadOnlyComposable get() = p.orbAmber
    val OrbViolet: Color @Composable @ReadOnlyComposable get() = p.orbViolet
    val OrbRose: Color @Composable @ReadOnlyComposable get() = p.orbRose

    // Kiosk 24/7 luôn giữ nền đêm sâu chống lưu ảnh OLED/TV (AAA >= 9.69:1)
    val KioskBg = Color(0xFF040812)
    val KioskCard = Color(0xD60C162B)
    val KioskBorder = Color(0xFF314970)
    val KioskSuccess = Color(0xFF56EA9E)
    val KioskTextSecondary = Color(0xFFD0DDF0)
    val KioskTextMuted = Color(0xFFAABDD8)
    val FocusRing = Color(0xFFFACC15)

    /** Chuyển màu nhấn sang tông chữ AAA trên bề mặt kính (đặc biệt khi ở Dark Mode). */
    @Composable @ReadOnlyComposable
    fun readableAccent(color: Color): Color = if (!p.isDark) color else when (color) {
        p.primary, p.primaryDark, p.orbCobalt -> p.primaryText
        p.green, p.orbTeal -> p.greenText
        p.red, p.orbRose -> p.redText
        p.amber, p.orbAmber -> p.amberText
        p.info -> p.infoText
        else -> color
    }
}

/** Chế độ 0-Animation siêu nhẹ cho TV Box vận hành xuyên suốt 24/7: luôn tắt mọi hiệu ứng chuyển động. */
@Composable
fun rememberReducedMotion(): Boolean = true

/**
 * Nền phẳng đơn sắc siêu nhẹ (0 shader, 0 vòng lặp vô tận 60fps, 0% tải GPU khi treo máy 24/7).
 */
@Composable
fun LiquidGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = LocalLiquidPalette.current
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.canvas),
        content = content,
    )
}

@Composable
fun AppTvTheme(
    content: @Composable () -> Unit,
) {
    val palette = DaylightLiquidPalette
    val colorScheme = lightColorScheme(
        primary = palette.primary, onPrimary = Color.White, primaryContainer = palette.primarySoft, onPrimaryContainer = palette.text,
        secondary = palette.info, onSecondary = Color.White, tertiary = palette.green,
        error = palette.red, background = palette.canvas, onBackground = palette.text,
        surface = palette.card, onSurface = palette.text, surfaceVariant = palette.surfaceMuted, onSurfaceVariant = palette.textSecondary, outline = palette.border,
    )
    CompositionLocalProvider(LocalLiquidPalette provides palette) {
        MaterialTheme(colorScheme = colorScheme, typography = tammiM3Typography(), content = content)
    }
}

/** Viền focus tương phản chuẩn AAA cho D-Pad TV Box (tự thích ứng nền sáng/tối). */
@Composable
fun Modifier.tvFocusRing(
    focused: Boolean,
    cornerRadiusDp: Int = 8,
    onDark: Boolean = false,
): Modifier = if (focused) {
    border(BorderStroke(3.dp, if (onDark) AppColors.FocusRing else AppColors.PrimaryDark), RoundedCornerShape(cornerRadiusDp.dp))
} else this
