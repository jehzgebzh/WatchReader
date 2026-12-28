package com.watchreader.ui.home

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.roundToInt

const val STACK_CENTER_SCALE = 1.0f
const val STACK_EDGE_SCALE = 0.72f                 // Strictly within 0.70f..0.75f
const val STACK_CARD_WIDTH_FRACTION = 0.83f        // ~80%-85% of dial width
const val STACK_CENTER_ALPHA = 1.0f
const val STACK_EDGE_ALPHA = 0.35f
const val STACK_MAX_ROTATE_X_DEG = 16f             // Subtle barrel tilt (degrees)
const val STACK_SPACING_COMPRESSION_FACTOR = 0.36f // Strictly < 0.50f to preserve monotonic Y ordering
const val STACK_CAMERA_DISTANCE = 12f              // Compose GraphicsLayerScope.cameraDistance (already multiplied by density internally)
const val STACK_MAX_Z_INDEX = 100f                 // Highest zIndex at vertical center
const val STACK_SNAP_DAMPING_RATIO = 0.78f         // Gentle spring-damping rebound
const val STACK_SNAP_STIFFNESS = 320f              // Spring stiffness for center snap
const val STACK_CROWN_SETTLE_DELAY_MS = 140L       // Idle window after rotary crown tick before snap
const val STACK_CARD_CORNER_RADIUS_DP = 22f        // Enlarged corner radius echoing circular dial

@Immutable
data class SmartStackItemTransform(
    val scale: Float,
    val alpha: Float,
    val rotationX: Float,
    val translationY: Float,
    val zIndex: Float,
    val normalizedOffset: Float,
    val spacingCompressionRatio: Float
)

@Immutable
data class CurvedIndicatorState(
    val dotCount: Int,
    val activeDotIndex: Int
)

fun calculateMaxOffsetPx(viewportHeightPx: Float, cardHeightPx: Float): Float {
    return ((viewportHeightPx - cardHeightPx) / 2f).coerceAtLeast(1f)
}

fun calculateSmartStackTransform(
    itemCenterY: Float,
    viewportCenterY: Float,
    maxOffsetPx: Float
): SmartStackItemTransform {
    val safeMax = maxOffsetPx.coerceAtLeast(1f)
    val rawOffset = itemCenterY - viewportCenterY
    val normalizedOffset = (rawOffset / safeMax).coerceIn(-1f, 1f)
    val t = abs(normalizedOffset)

    val scale = STACK_CENTER_SCALE + (STACK_EDGE_SCALE - STACK_CENTER_SCALE) * t
    val alpha = STACK_CENTER_ALPHA + (STACK_EDGE_ALPHA - STACK_CENTER_ALPHA) * t
    val rotationX = if (normalizedOffset == 0f) 0f else -normalizedOffset * STACK_MAX_ROTATE_X_DEG
    val spacingCompressionRatio = 1f - STACK_SPACING_COMPRESSION_FACTOR * t
    val translationY = if (rawOffset == 0f) 0f else -rawOffset * STACK_SPACING_COMPRESSION_FACTOR * t
    val zIndex = STACK_MAX_Z_INDEX / (1f + abs(rawOffset) / safeMax)

    return SmartStackItemTransform(
        scale = scale,
        alpha = alpha,
        rotationX = rotationX,
        translationY = translationY,
        zIndex = zIndex,
        normalizedOffset = normalizedOffset,
        spacingCompressionRatio = spacingCompressionRatio
    )
}

fun calculateVerticalPaddingForCentering(
    viewportHeightDp: Float,
    cardHeightDp: Float,
    toolBarHeightDp: Float,
    itemSpacingDp: Float,
    headerSafeHeightDp: Float
): Pair<Float, Float> {
    val idealTop = (viewportHeightDp / 2f) - (cardHeightDp / 2f) - toolBarHeightDp - itemSpacingDp
    val topPaddingDp = maxOf(headerSafeHeightDp, idealTop)
    val bottomPaddingDp = ((viewportHeightDp / 2f) - (cardHeightDp / 2f)).coerceAtLeast(64f)
    return topPaddingDp to bottomPaddingDp
}

fun findNearestCenterBookIndex(
    bookItemOffsets: List<Pair<Int, Float>>,
    viewportCenterY: Float
): Int? {
    return bookItemOffsets.minByOrNull { (_, itemCenterY) ->
        abs(itemCenterY - viewportCenterY)
    }?.first
}

fun computeCurvedIndicatorDots(
    totalBooks: Int,
    activeBookIndex: Int,
    maxDots: Int = 9
): CurvedIndicatorState {
    if (totalBooks <= 0 || maxDots <= 1) {
        return CurvedIndicatorState(dotCount = 1, activeDotIndex = 0)
    }
    val clampedIndex = activeBookIndex.coerceIn(0, totalBooks - 1)
    if (totalBooks <= maxDots) {
        return CurvedIndicatorState(
            dotCount = totalBooks,
            activeDotIndex = clampedIndex
        )
    }
    val mapped = ((clampedIndex.toFloat() / (totalBooks - 1).toFloat()) * (maxDots - 1))
        .roundToInt()
        .coerceIn(0, maxDots - 1)
    return CurvedIndicatorState(
        dotCount = maxDots,
        activeDotIndex = mapped
    )
}
