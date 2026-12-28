package com.watchreader.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

/**
 * WatchReader v2.0.0 iOS-inspired tactile OLED dark-glass palette.
 * Pure black canvas for AMOLED battery savings paired with subtle top-lit beveled surfaces.
 */
object WatchPalette {
    val PureBlack = Color(0xFF000000)
    val SurfaceDark = Color(0xFF161920)
    val SurfaceTopHighlight = Color(0xFF232936)
    val SurfaceElevated = Color(0xFF1F2430)
    val GlassBorderLight = Color(0x33FFFFFF)
    val GlassBorderSubtle = Color(0x1FFFFFFF)

    val TextPrimary = Color(0xFFF2F5FA)
    val TextReader = Color(0xFFD6DCE6)
    val TextSecondary = Color(0xFF8E97A8)

    // Crisp iOS-inspired system accents
    val AccentBlue = Color(0xFF3898FF)
    val AccentBlueDark = Color(0xFF1D6CE0)
    val AccentGreen = Color(0xFF30D158)
    val AuthorGreen = Color(0xFF34D399)
    val AccentAmber = Color(0xFFFFD60A)
    val AccentPurple = Color(0xFFBF5AF2)
    val DangerRed = Color(0xFFFF453A)
    val DangerRedDark = Color(0xFFC72B22)
    val Divider = Color(0xFF28303E)

    // Smart Stack OLED tokens
    val StackCardSurface = Color(0xFF1C1E26)
    val StackCardBorder = Color(0x2EFFFFFF)
    val StackBadgeBg = Color(0xFF1D4673)
    val StackBadgeText = Color(0xFF54A8FF)
    val StackProgressTrack = Color(0xFF282E3B)
    val StackProgressFill = Color(0xFF3898FF)
    val StackPillSurface = Color(0xFF1C1E26)

    val CardSurfaceBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF1E232E), Color(0xFF13171F))
    )
    val AccentPillBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF42A1FF), Color(0xFF1B6FE8))
    )
    val NeutralPillBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF282F3D), Color(0xFF1A1F2A))
    )
    val DangerPillBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFFFF5A50), Color(0xFFD62E24))
    )
    val BevelBorderBrush = Brush.verticalGradient(
        colors = listOf(Color(0x3DFFFFFF), Color(0x0DFFFFFF))
    )
}

private val WatchColors = Colors(
    primary = WatchPalette.AccentBlue,
    primaryVariant = WatchPalette.AccentBlueDark,
    secondary = WatchPalette.AccentGreen,
    secondaryVariant = Color(0xFF24A847),
    background = WatchPalette.PureBlack,
    surface = WatchPalette.SurfaceDark,
    error = WatchPalette.DangerRed,
    onPrimary = Color(0xFFFFFFFF),
    onSecondary = Color(0xFF042012),
    onBackground = WatchPalette.TextPrimary,
    onSurface = WatchPalette.TextPrimary,
    onSurfaceVariant = WatchPalette.TextSecondary,
    onError = Color(0xFFFFFFFF)
)

@Composable
fun WatchReaderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = WatchColors,
        content = content
    )
}
