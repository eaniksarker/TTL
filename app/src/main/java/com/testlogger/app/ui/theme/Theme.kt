package com.testlogger.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.testlogger.app.R

val DisplayFontFamily = FontFamily(Font(R.font.outfit))
val BodyFontFamily = FontFamily(Font(R.font.plus_jakarta_sans))
val MonoFontFamily = FontFamily(Font(R.font.jetbrains_mono))

@Immutable
data class LiquidGlassColors(
    val isDark: Boolean,
    val backdropTop: Color,
    val backdropBottom: Color,
    val orbPrimary: Color,
    val orbSecondary: Color,
    val orbTertiary: Color,
    val glassFillTop: Color,
    val glassFillBottom: Color,
    val glassElevatedFill: Color,
    val glassBorderTop: Color,
    val glassBorderBottom: Color,
    val glassSheen: Color,
    val inputFill: Color,
    val inputBorder: Color,
    val chipFill: Color,
    val chipSelectedFill: Color,
    val switchUncheckedTrack: Color,
    val switchUncheckedThumb: Color,
    val dividerColor: Color,
    val navBarFill: Color,
    val navPillFill: Color,
    val positive: Color,
    val warning: Color,
    val danger: Color,
    val chartBlue: Color,
    val chartGreen: Color,
    val chartOrange: Color,
    val chartRed: Color,
    val subtleText: Color
)

private val LightGlassColors = LiquidGlassColors(
    isDark = false,
    backdropTop = Color(0xFFEAF2FF),
    backdropBottom = Color(0xFFF3F7FD),
    orbPrimary = Color(0xFF8AB8FF).copy(alpha = 0.42f),
    orbSecondary = Color(0xFF7BE2F0).copy(alpha = 0.34f),
    orbTertiary = Color(0xFFA7B5FF).copy(alpha = 0.28f),
    glassFillTop = Color.White.copy(alpha = 0.80f),
    glassFillBottom = Color.White.copy(alpha = 0.58f),
    glassElevatedFill = Color(0xFFF8FBFF).copy(alpha = 0.96f),
    glassBorderTop = Color.White.copy(alpha = 0.96f),
    glassBorderBottom = Color(0xFF93B4E8).copy(alpha = 0.38f),
    glassSheen = Color.White.copy(alpha = 0.50f),
    inputFill = Color.White.copy(alpha = 0.65f),
    inputBorder = Color(0xFF8EAAD6).copy(alpha = 0.58f),
    chipFill = Color.White.copy(alpha = 0.62f),
    chipSelectedFill = Color(0xFF0B57D0).copy(alpha = 0.14f),
    switchUncheckedTrack = Color(0xFFD5E1F2),
    switchUncheckedThumb = Color(0xFF526685),
    dividerColor = Color(0xFF0F172A).copy(alpha = 0.08f),
    navBarFill = Color.White.copy(alpha = 0.86f),
    navPillFill = Color(0xFF0B57D0).copy(alpha = 0.14f),
    positive = Color(0xFF15803D),
    warning = Color(0xFFB45309),
    danger = Color(0xFFDC2626),
    chartBlue = Color(0xFF0B57D0),
    chartGreen = Color(0xFF16A34A),
    chartOrange = Color(0xFFEA580C),
    chartRed = Color(0xFFDC2626),
    subtleText = Color(0xFF475569)
)

private val DarkGlassColors = LiquidGlassColors(
    isDark = true,
    backdropTop = Color(0xFF050A14),
    backdropBottom = Color(0xFF0B1426),
    orbPrimary = Color(0xFF1D6FE2).copy(alpha = 0.34f),
    orbSecondary = Color(0xFF06B6D4).copy(alpha = 0.22f),
    orbTertiary = Color(0xFF4F46E5).copy(alpha = 0.22f),
    glassFillTop = Color(0xFF1E2E4C).copy(alpha = 0.78f),
    glassFillBottom = Color(0xFF111B2E).copy(alpha = 0.68f),
    glassElevatedFill = Color(0xFF16233A).copy(alpha = 0.96f),
    glassBorderTop = Color.White.copy(alpha = 0.28f),
    glassBorderBottom = Color(0xFF7DD3FC).copy(alpha = 0.16f),
    glassSheen = Color.White.copy(alpha = 0.11f),
    inputFill = Color(0xFF0B1324).copy(alpha = 0.72f),
    inputBorder = Color(0xFF8FB5E8).copy(alpha = 0.38f),
    chipFill = Color(0xFF1C2C47).copy(alpha = 0.72f),
    chipSelectedFill = Color(0xFF7CB8FF).copy(alpha = 0.24f),
    switchUncheckedTrack = Color(0xFF283A5A),
    switchUncheckedThumb = Color(0xFFD6E2F5),
    dividerColor = Color.White.copy(alpha = 0.12f),
    navBarFill = Color(0xFF152238).copy(alpha = 0.88f),
    navPillFill = Color(0xFF7CB8FF).copy(alpha = 0.22f),
    positive = Color(0xFF4ADE80),
    warning = Color(0xFFFCD34D),
    danger = Color(0xFFFF8A8A),
    chartBlue = Color(0xFF7CB8FF),
    chartGreen = Color(0xFF4ADE80),
    chartOrange = Color(0xFFFDBA74),
    chartRed = Color(0xFFFF8A8A),
    subtleText = Color(0xFFB8C7DE)
)

val LocalGlassColors = staticCompositionLocalOf { LightGlassColors }

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0B57D0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E4FF),
    onPrimaryContainer = Color(0xFF041E49),
    secondary = Color(0xFF006A78),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC2F0F7),
    onSecondaryContainer = Color(0xFF002025),
    tertiary = Color(0xFF4338CA),
    onTertiary = Color.White,
    background = Color(0xFFEEF4FC),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFF7FAFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE0E9F6),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFF7B93B4),
    outlineVariant = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color.White
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF7CB8FF),
    onPrimary = Color(0xFF041D45),
    primaryContainer = Color(0xFF103F8A),
    onPrimaryContainer = Color(0xFFE2EEFF),
    secondary = Color(0xFF67E8F9),
    onSecondary = Color(0xFF00323B),
    secondaryContainer = Color(0xFF004F58),
    onSecondaryContainer = Color(0xFFCCF7FE),
    tertiary = Color(0xFFA5B4FC),
    onTertiary = Color(0xFF1E1B4B),
    background = Color(0xFF060C18),
    onBackground = Color(0xFFF3F6FC),
    surface = Color(0xFF121D31),
    onSurface = Color(0xFFF3F6FC),
    surfaceVariant = Color(0xFF1E2C46),
    onSurfaceVariant = Color(0xFFB8C7DE),
    outline = Color(0xFF6E88AE),
    outlineVariant = Color(0xFF334766),
    error = Color(0xFFFF8A8A),
    onError = Color(0xFF450A0A)
)

val AppTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.5).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.3).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp
    ),
    titleMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp
    ),
    labelMedium = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp
    ),
    labelSmall = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.3.sp
    )
)

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(30.dp)
)

@Composable
fun TestLoggerTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val glassColors = if (darkTheme) DarkGlassColors else LightGlassColors

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        shapes = AppShapes
    ) {
        CompositionLocalProvider(
            LocalGlassColors provides glassColors,
            LocalContentColor provides colorScheme.onBackground,
            content = content
        )
    }
}
