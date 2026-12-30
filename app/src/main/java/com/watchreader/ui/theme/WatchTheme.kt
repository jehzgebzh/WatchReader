package com.watchreader.ui.theme

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * WatchReader OLED dark-glass palette (Android 7.0+ / API 24+ pure Compose Foundation).
 * Provides both rich beveled gradients for modern watches and flat low-overdraw colors for
 * Android 7 / low-RAM smartwatches.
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

    // Crisp system accents
    val AccentBlue = Color(0xFF3898FF)
    val AccentBlueDark = Color(0xFF1D6CE0)
    val AccentGreen = Color(0xFF30D158)
    val AuthorGreen = Color(0xFF34D399)
    val AccentAmber = Color(0xFFFFD60A)
    val AccentPurple = Color(0xFFBF5AF2)
    val DangerRed = Color(0xFFFF453A)
    val DangerRedDark = Color(0xFFC72B22)
    val Divider = Color(0xFF28303E)

    // Flat zero-shader surfaces for Android 7 / low-RAM smooth mode
    val CardSurfaceFlat = Color(0xFF181C25)
    val AccentPillFlat = Color(0xFF257CEB)
    val NeutralPillFlat = Color(0xFF212734)
    val DangerPillFlat = Color(0xFFE03A30)
    val BevelBorderFlat = Color(0x28FFFFFF)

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

val LocalWatchContentColor = compositionLocalOf { WatchPalette.TextPrimary }
val LocalWatchHapticsEnabled = compositionLocalOf { true }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WatchReaderTheme(content: @Composable () -> Unit) {
    // Disabling Android 12+ StretchOverscroll / legacy GlowOverscroll globally prevents
    // full-screen RenderEffect / EdgeEffect shader stalls at pager and list edges on watch GPUs.
    CompositionLocalProvider(
        LocalWatchContentColor provides WatchPalette.TextPrimary,
        LocalOverscrollConfiguration provides null,
        content = content
    )
}
