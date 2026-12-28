package com.watchreader.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.theme.WatchPalette

private val DefaultCardShape = RoundedCornerShape(15.dp)
private val FeatureTileShape = RoundedCornerShape(14.dp)
private val FeatureBadgeShape = RoundedCornerShape(8.dp)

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
    val lowSpec = WatchPerfProfile.current.simplifyCardGradients

    val surfaceModifier = if (lowSpec) {
        val flatBg = remember(accentGlow) {
            if (accentGlow != null) accentGlow.copy(alpha = 0.16f) else WatchPalette.CardSurfaceFlat
        }
        val flatBorder = remember(accentGlow) {
            if (accentGlow != null) accentGlow.copy(alpha = 0.55f) else WatchPalette.BevelBorderFlat
        }
        Modifier
            .clip(shape)
            .background(flatBg)
            .border(0.8.dp, flatBorder, shape)
    } else {
        val bgBrush = remember(accentGlow) {
            if (accentGlow != null) {
                Brush.verticalGradient(
                    colors = listOf(
                        accentGlow.copy(alpha = 0.24f),
                        Color(0xFF141820)
                    )
                )
            } else {
                WatchPalette.CardSurfaceBrush
            }
        }
        val borderBrush = remember(accentGlow) {
            if (accentGlow != null) {
                Brush.verticalGradient(
                    colors = listOf(accentGlow.copy(alpha = 0.65f), accentGlow.copy(alpha = 0.16f))
                )
            } else {
                WatchPalette.BevelBorderBrush
            }
        }
        Modifier
            .clip(shape)
            .background(bgBrush)
            .border(0.9.dp, borderBrush, shape)
    }

    val baseModifier = surfaceModifier
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)

    Column(
        modifier = modifier
            .then(baseModifier)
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
    val lowSpec = WatchPerfProfile.current.simplifyCardGradients
    val badgeModifier = if (lowSpec) {
        Modifier
            .size(26.dp)
            .clip(FeatureBadgeShape)
            .background(badgeColor)
    } else {
        val badgeBrush = remember(badgeColor) {
            Brush.verticalGradient(
                listOf(badgeColor.copy(alpha = 0.95f), badgeColor.copy(alpha = 0.65f))
            )
        }
        Modifier
            .size(26.dp)
            .clip(FeatureBadgeShape)
            .background(badgeBrush)
            .border(0.6.dp, Color(0x55FFFFFF), FeatureBadgeShape)
    }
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
    modifier: Modifier = Modifier
) {
    val trackColor by animateColorAsState(
        targetValue = if (checked) WatchPalette.AccentGreen else Color(0xFF333B4A),
        animationSpec = tween(160),
        label = "ios_switch_track"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 16.dp else 2.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "ios_switch_thumb"
    )
    Box(
        modifier = modifier
            .width(36.dp)
            .height(20.dp)
            .clip(CircleShape)
            .background(trackColor)
            .border(0.6.dp, Color(0x33FFFFFF), CircleShape)
            .clickable { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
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
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(CircleShape)
            .background(trackColor)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped)
                .height(4.dp)
                .clip(CircleShape)
                .background(color)
        )
    }
}
