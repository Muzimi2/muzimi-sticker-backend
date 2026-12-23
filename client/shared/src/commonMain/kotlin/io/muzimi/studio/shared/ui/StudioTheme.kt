package io.muzimi.studio.shared.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
data class StudioPalette(
    val name: String,
    val backgroundTop: Color,
    val backgroundBottom: Color,
    val glowPrimary: Color,
    val glowSecondary: Color,
    val surface: Color,
    val surfaceSoft: Color,
    val primary: Color,
    val onPrimary: Color,
    val secondary: Color,
    val accent: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val outline: Color,
    val offlineFill: Color,
    val offlineContent: Color,
    val heroHighlight: Color,
    val cardShadow: Color,
    val successFill: Color,
    val successContent: Color,
    val warningFill: Color,
    val warningContent: Color,
    val dangerFill: Color,
    val dangerContent: Color,
    val editFill: Color,
    val editContent: Color,
    val returnFill: Color,
    val returnContent: Color,
    val previewCell: Color,
)

val LightBlueVioletPalette = StudioPalette(
    name = "浅蓝紫",
    backgroundTop = Color(0xFFF8F9FF),
    backgroundBottom = Color(0xFFECEEFF),
    glowPrimary = Color(0x335A67FF),
    glowSecondary = Color(0x33B49CFF),
    surface = Color(0xFFFFFFFF),
    surfaceSoft = Color(0xFFF1F3FF),
    primary = Color(0xFF5A67FF),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF8B7DFF),
    accent = Color(0xFFB39DFF),
    textPrimary = Color(0xFF1D2342),
    textSecondary = Color(0xFF5D6688),
    textMuted = Color(0xFF8A92B0),
    outline = Color(0xFFE1E5FA),
    offlineFill = Color(0xFFEEF1FB),
    offlineContent = Color(0xFF59627F),
    heroHighlight = Color(0xFF7C8BFF),
    cardShadow = Color(0x1A3944A8),
    successFill = Color(0xFFE4F7F1),
    successContent = Color(0xFF187A64),
    warningFill = Color(0xFFFFF2DB),
    warningContent = Color(0xFF9A5D00),
    dangerFill = Color(0xFFFFE7EC),
    dangerContent = Color(0xFFB13A55),
    editFill = Color(0xFFE9ECFF),
    editContent = Color(0xFF4451D8),
    returnFill = Color(0xFFFFE9ED),
    returnContent = Color(0xFFB13A55),
    previewCell = Color(0xFFF3F5FF),
)

val DarkGrayMintPalette = StudioPalette(
    name = "深灰薄荷绿",
    backgroundTop = Color(0xFF161D1E),
    backgroundBottom = Color(0xFF101617),
    glowPrimary = Color(0x3378E0C2),
    glowSecondary = Color(0x224CAE93),
    surface = Color(0xFF1C2526),
    surfaceSoft = Color(0xFF253233),
    primary = Color(0xFF7BE0C2),
    onPrimary = Color(0xFF0C2A21),
    secondary = Color(0xFF59C5A7),
    accent = Color(0xFFA7F0DA),
    textPrimary = Color(0xFFEAF6F2),
    textSecondary = Color(0xFFA5BCB5),
    textMuted = Color(0xFF758E87),
    outline = Color(0xFF304142),
    offlineFill = Color(0xFF263435),
    offlineContent = Color(0xFFB4D0C7),
    heroHighlight = Color(0xFF8CE9CE),
    cardShadow = Color(0x66000000),
    successFill = Color(0xFF1F3A35),
    successContent = Color(0xFF8CE9CE),
    warningFill = Color(0xFF3B3323),
    warningContent = Color(0xFFF2C77D),
    dangerFill = Color(0xFF3A2A2F),
    dangerContent = Color(0xFFF3A3B5),
    editFill = Color(0xFF24343A),
    editContent = Color(0xFFA7F0DA),
    returnFill = Color(0xFF3A2A2F),
    returnContent = Color(0xFFF3A3B5),
    previewCell = Color(0xFF202B2D),
)

val LocalStudioPalette = staticCompositionLocalOf { LightBlueVioletPalette }

/** Glass is restricted to transient overlays and always has an opaque low-cost fallback. */
val LocalStudioGlassEnabled = staticCompositionLocalOf { true }
val LocalStudioReduceMotion = staticCompositionLocalOf { false }

@Composable
@ReadOnlyComposable
fun studioPalette(): StudioPalette = LocalStudioPalette.current

@Composable
fun StudioTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    glassEnabled: Boolean = true,
    reduceMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkGrayMintPalette else LightBlueVioletPalette
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            secondary = palette.secondary,
            background = palette.backgroundBottom,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            outline = palette.outline,
        )
    } else {
        lightColorScheme(
            primary = palette.primary,
            onPrimary = palette.onPrimary,
            secondary = palette.secondary,
            background = palette.backgroundBottom,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            outline = palette.outline,
        )
    }
    val typography = Typography(
        displaySmall = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Bold,
            fontSize = 34.sp,
            lineHeight = 43.sp,
            letterSpacing = (-0.6).sp,
        ),
        headlineSmall = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Bold,
            fontSize = 24.sp,
            lineHeight = 32.sp,
        ),
        titleMedium = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            lineHeight = 24.sp,
        ),
        titleSmall = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        ),
        bodyLarge = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = 25.sp,
        ),
        bodyMedium = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Normal,
            fontSize = 13.sp,
            lineHeight = 20.sp,
        ),
        labelLarge = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            letterSpacing = 0.2.sp,
        ),
        labelMedium = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            letterSpacing = 0.3.sp,
        ),
        labelSmall = TextStyle(
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            letterSpacing = 0.6.sp,
        ),
    )

    CompositionLocalProvider(
        LocalStudioPalette provides palette,
        LocalStudioGlassEnabled provides glassEnabled,
        LocalStudioReduceMotion provides reduceMotion,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            content = content,
        )
    }
}
