package org.nullbadge.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object NullPalette {
    val PitchBlack = Color(0xFF000000)
    val PureWhite = Color(0xFFFFFFFF)
    val Surface1 = Color(0xFF0C0C0C)
    val Surface2 = Color(0xFF151515)
    val Surface3 = Color(0xFF1F1F1F)
    val Surface4 = Color(0xFF2B2B2B)
    val MutedWhite = Color(0xFFB8B8B8)
    val Hairline = Color(0xFF2A2A2A)
    val Destructive = Color(0xFFFF6B6B)
}

private val MonochromeDarkScheme = darkColorScheme(
    primary = NullPalette.PureWhite,
    onPrimary = NullPalette.PitchBlack,
    primaryContainer = Color(0xFFEAEAEA),
    onPrimaryContainer = NullPalette.PitchBlack,
    secondary = Color(0xFFD4D4D4),
    onSecondary = NullPalette.PitchBlack,
    secondaryContainer = NullPalette.Surface3,
    onSecondaryContainer = NullPalette.PureWhite,
    tertiary = NullPalette.MutedWhite,
    onTertiary = NullPalette.PitchBlack,
    tertiaryContainer = NullPalette.Surface4,
    onTertiaryContainer = NullPalette.PureWhite,
    background = NullPalette.PitchBlack,
    onBackground = NullPalette.PureWhite,
    surface = NullPalette.PitchBlack,
    onSurface = NullPalette.PureWhite,
    surfaceVariant = NullPalette.Surface2,
    onSurfaceVariant = NullPalette.MutedWhite,
    surfaceContainerLowest = NullPalette.PitchBlack,
    surfaceContainerLow = NullPalette.Surface1,
    surfaceContainer = NullPalette.Surface2,
    surfaceContainerHigh = NullPalette.Surface3,
    surfaceContainerHighest = NullPalette.Surface4,
    outline = Color(0xFF474747),
    outlineVariant = NullPalette.Hairline,
    error = NullPalette.Destructive,
    onError = NullPalette.PitchBlack,
    errorContainer = Color(0xFF331111),
    onErrorContainer = Color(0xFFFFB4AB)
)

private val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp)
)

private val NullTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 34.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.8).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum"
    )
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NullBadgeTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = MonochromeDarkScheme,
        motionScheme = MotionScheme.expressive(),
        shapes = ExpressiveShapes,
        typography = NullTypography,
        content = content
    )
}
