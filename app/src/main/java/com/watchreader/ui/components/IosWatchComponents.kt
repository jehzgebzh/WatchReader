package com.watchreader.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.theme.LocalWatchHapticsEnabled
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette

private val DefaultCardShape = RoundedCornerShape(15.dp)
private val FeatureTileShape = RoundedCornerShape(14.dp)
private val FeatureBadgeShape = RoundedCornerShape(8.dp)
private val ToastBannerShape = RoundedCornerShape(12.dp)

/**
 * Applies GPU-only tactile press scaling driven by [interactionSource].
 * Reads animated scale strictly inside [graphicsLayer] to avoid recomposition or layout passes.
 */
fun Modifier.watchTactileScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (enabled && isPressed) WatchMotion.pressScale(lowSpec) else 1f,
        animationSpec = WatchMotion.pressScaleSpec(lowSpec),
        label = "watch_tactile_scale"
    )
    this.graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}

/**
 * Attaches tactile GPU press scaling, optional haptic tick, and click handling without unclipped overlays.
 */
fun Modifier.watchTactilePress(
    enabled: Boolean = true,
    lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode,
    hapticFeedback: Boolean = true,
    onClick: () -> Unit
): Modifier = composed {
    val interactionSource = remember { MutableInteractionSource() }
    val hapticsEnabled = LocalWatchHapticsEnabled.current
    val context = LocalContext.current
    val view = LocalView.current
    this
        .watchTactileScale(
            interactionSource = interactionSource,
            enabled = enabled,
            lowSpec = lowSpec
        )
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = {
                if (hapticFeedback && hapticsEnabled) {
                    CrownHaptics.tickTap(context, view)
                }
                onClick()
            }
        )
}

/**
 * Clean iOS-inspired skeuomorphic card with subtle top-lit glass bevel and tactile spring press.
 */
@Composable
fun IosTactileCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 15.dp,
    accentGlow: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = remember(cornerRadius) {
        when (cornerRadius) {
            15.dp -> DefaultCardShape
            14.dp -> FeatureTileShape
            else -> RoundedCornerShape(cornerRadius)
        }
    }
    // Zero-shader OLED dark-glass surface across ALL watch tiers: eliminates per-card
    // LinearGradient shader passes during fast LazyColumn & crown scrolling for locked 60fps.
    val flatBg = remember(accentGlow) {
        if (accentGlow != null) accentGlow.copy(alpha = 0.16f) else WatchPalette.CardSurfaceFlat
    }
    val flatBorder = remember(accentGlow) {
        if (accentGlow != null) accentGlow.copy(alpha = 0.55f) else WatchPalette.BevelBorderFlat
    }
    val pressModifier = if (onClick != null) {
        Modifier.watchTactilePress(onClick = onClick)
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .then(pressModifier)
            .clip(shape)
            .background(flatBg)
            .border(0.8.dp, flatBorder, shape)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        content = content
    )
}

/**
 * Clean iOS-style feature tile used in Home Hub grids.
 */
@Composable
fun IosFeatureTile(
    badge: String,
    title: String,
    subtitle: String = "",
    badgeColor: Color = WatchPalette.AccentBlue,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val badgeModifier = Modifier
        .size(26.dp)
        .clip(FeatureBadgeShape)
        .background(badgeColor)
        .border(0.5.dp, Color(0x44FFFFFF), FeatureBadgeShape)
    IosTactileCard(
        modifier = modifier,
        cornerRadius = 14.dp,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = badgeModifier,
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badge,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = WatchPalette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = "›",
                color = WatchPalette.TextSecondary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 6.dp)
            )
        }
    }
}

@Composable
fun IosSectionHeader(
    title: String,
    trailing: String = "",
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = WatchPalette.TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
        if (trailing.isNotBlank()) {
            Text(
                text = trailing,
                color = WatchPalette.AccentBlue,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
fun IosCapsuleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
) {
    val trackColorState = animateColorAsState(
        targetValue = if (checked) WatchPalette.AccentGreen else Color(0xFF333B4A),
        animationSpec = WatchMotion.switchTrackColorSpec(lowSpec),
        label = "ios_switch_track"
    )
    val thumbFractionState = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = WatchMotion.switchThumbSpec(lowSpec),
        label = "ios_switch_thumb"
    )
    val density = LocalDensity.current
    val hapticsEnabled = LocalWatchHapticsEnabled.current
    val context = LocalContext.current
    val view = LocalView.current
    val startPx = remember(density) { with(density) { 2.dp.toPx() } }
    val endPx = remember(density) { with(density) { 18.dp.toPx() } }

    Box(
        modifier = modifier
            .width(36.dp)
            .height(20.dp)
            .clip(CircleShape)
            .drawBehind {
                drawRoundRect(
                    color = trackColorState.value,
                    cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                )
            }
            .border(0.6.dp, Color(0x33FFFFFF), CircleShape)
            .clickable {
                if (hapticsEnabled) {
                    CrownHaptics.tickTap(context, view)
                }
                onCheckedChange(!checked)
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val f = thumbFractionState.value
                    val clamped = f.coerceIn(0f, 1f)
                    translationX = startPx + (endPx - startPx) * f
                    if (!lowSpec) {
                        val stretch = 4f * clamped * (1f - clamped)
                        scaleX = 1f + 0.14f * stretch
                        scaleY = 1f - 0.05f * stretch
                    }
                }
                .size(16.dp)
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}

@Composable
fun IosProgressBar(
    progress: Float,
    color: Color = WatchPalette.AccentBlue,
    modifier: Modifier = Modifier,
    trackColor: Color = Color(0xFF242B38)
) {
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val clamped = progress.coerceIn(0f, 1f)
    val animatedProgressState = animateFloatAsState(
        targetValue = clamped,
        animationSpec = WatchMotion.progressSpec(lowSpec),
        label = "ios_progress"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .drawBehind {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                drawRoundRect(
                    color = trackColor,
                    cornerRadius = radius
                )
                val p = animatedProgressState.value.coerceIn(0f, 1f)
                val fillWidth = size.width * p
                if (fillWidth > 0.5f) {
                    drawRoundRect(
                        color = color,
                        size = Size(fillWidth, size.height),
                        cornerRadius = radius
                    )
                }
            }
    )
}

/**
 * Enter-only GPU 2D entrance wrapper for overlays and modal dialogs.
 * Uses pure GPU [translationY] + optional [scaleX]/[scaleY] while keeping alpha = 1f so complex
 * subtrees never trigger offscreen FBO saveLayers. Callers should mount conditionally so closing
 * disposes immediately.
 */
@Composable
fun WatchOverlayEntrance(
    modifier: Modifier = Modifier,
    entranceKey: Any? = Unit,
    applyScale: Boolean = true,
    slideFromTop: Boolean = false,
    lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode,
    content: @Composable BoxScope.() -> Unit
) {
    val progress = remember(entranceKey) { Animatable(0f) }
    LaunchedEffect(entranceKey) {
        progress.snapTo(0f)
        progress.animateTo(1f, WatchMotion.overlayEnterSpec(lowSpec))
    }
    Box(
        modifier = modifier.graphicsLayer {
            val p = progress.value
            val offset = WatchMotion.overlaySlideOffsetPx(lowSpec)
            translationY = (if (slideFromTop) -offset else offset) * (1f - p)
            if (applyScale) {
                val startScale = WatchMotion.overlayScaleStart(lowSpec)
                val s = startScale + (1f - startScale) * p
                scaleX = s
                scaleY = s
            }
        },
        content = content
    )
}

/**
 * Enter-only GPU 2D toast banner for transient notices.
 * Set [applyScale] = false when overlaid above an active AndroidView(WebView).
 */
@Composable
fun WatchToastBanner(
    text: String,
    modifier: Modifier = Modifier,
    isDanger: Boolean = false,
    isAccent: Boolean = false,
    applyScale: Boolean = true,
    slideFromTop: Boolean = true,
    lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
) {
    val bgColor = when {
        isDanger -> WatchPalette.DangerRedDark.copy(alpha = 0.94f)
        isAccent -> WatchPalette.AccentGreen.copy(alpha = 0.94f)
        else -> WatchPalette.SurfaceElevated.copy(alpha = 0.94f)
    }
    val textColor = if (isAccent && !isDanger) WatchPalette.PureBlack else Color.White
    WatchOverlayEntrance(
        modifier = modifier,
        entranceKey = text to isDanger,
        applyScale = applyScale,
        slideFromTop = slideFromTop,
        lowSpec = lowSpec
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(ToastBannerShape)
                .background(bgColor)
                .border(0.8.dp, WatchPalette.BevelBorderFlat, ToastBannerShape)
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text(
                text = text,
                color = textColor,
                fontSize = 11.sp,
                fontWeight = if (isAccent) FontWeight.Bold else FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
