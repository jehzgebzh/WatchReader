package com.watchreader.ui.reader

import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

enum class BookPageTurnDirection {
    NONE,
    NEXT,
    PREV
}

/**
 * Computed draw-phase parameters for a single frame of the book-like page turn animation.
 * All values are pure floats consumed strictly inside GPU `graphicsLayer` / `drawWithContent`
 * lambdas so turning a page causes ZERO Compose recompositions.
 */
@Immutable
data class BookPageTurnFrame(
    val topPageTranslationX: Float,
    val topPageRotationY: Float,
    val foldEdgeX: Float,
    val curlLipWidthPx: Float,
    val castShadowWidthPx: Float,
    val spineHighlightAlpha: Float,
    val underPageDimAlpha: Float,
    val underPageScale: Float
)

/**
 * Pure physics & geometry engine for the book-like page turn effect (100% JVM unit-testable).
 */
object BookPageTurnPhysics {

    const val COMMIT_PROGRESS_THRESHOLD = 0.22f
    const val FLING_VELOCITY_THRESHOLD_PX_PER_SEC = 420f
    const val FLING_MIN_PROGRESS = 0.04f

    const val TURN_DURATION_STANDARD_MS = 240
    const val TURN_DURATION_LOW_SPEC_MS = 165
    const val CANCEL_DURATION_STANDARD_MS = 180
    const val CANCEL_DURATION_LOW_SPEC_MS = 125

    fun resolveTurnDurationMs(lowSpec: Boolean): Int =
        if (lowSpec) TURN_DURATION_LOW_SPEC_MS else TURN_DURATION_STANDARD_MS

    fun resolveCancelDurationMs(lowSpec: Boolean): Int =
        if (lowSpec) CANCEL_DURATION_LOW_SPEC_MS else CANCEL_DURATION_STANDARD_MS

    /**
     * Converts raw horizontal drag distance into normalized turn progress [0f..1f].
     * - NEXT requires dragging left (`totalDragX < 0`).
     * - PREV requires dragging right (`totalDragX > 0`).
     */
    fun computeDragProgress(
        totalDragX: Float,
        widthPx: Float,
        direction: BookPageTurnDirection
    ): Float {
        if (widthPx <= 1f || direction == BookPageTurnDirection.NONE) return 0f
        val signedDistance = when (direction) {
            BookPageTurnDirection.NEXT -> -totalDragX
            BookPageTurnDirection.PREV -> totalDragX
            BookPageTurnDirection.NONE -> 0f
        }
        return (signedDistance / widthPx).coerceIn(0f, 1f)
    }

    /**
     * Determines whether releasing an interactive book-page drag should complete the flip
     * or spring back to the original page.
     */
    fun shouldCommitTurn(
        progress: Float,
        velocityPxPerSec: Float,
        direction: BookPageTurnDirection
    ): Boolean {
        if (direction == BookPageTurnDirection.NONE) return false
        val clamped = progress.coerceIn(0f, 1f)
        if (clamped >= COMMIT_PROGRESS_THRESHOLD) return true
        val directedVelocity = when (direction) {
            BookPageTurnDirection.NEXT -> -velocityPxPerSec
            BookPageTurnDirection.PREV -> velocityPxPerSec
            BookPageTurnDirection.NONE -> 0f
        }
        return clamped >= FLING_MIN_PROGRESS && directedVelocity >= FLING_VELOCITY_THRESHOLD_PX_PER_SEC
    }

    /**
     * Evaluates the exact page sheet translation, 3D paper-lift angle, folded back-lip width,
     * cast shadow width, and underneath-page depth dimming for a single frame.
     */
    fun evaluateFrame(
        progress: Float,
        widthPx: Float,
        direction: BookPageTurnDirection,
        lowSpec: Boolean
    ): BookPageTurnFrame {
        val w = widthPx.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        if (direction == BookPageTurnDirection.NONE) {
            return BookPageTurnFrame(
                topPageTranslationX = 0f,
                topPageRotationY = 0f,
                foldEdgeX = w,
                curlLipWidthPx = 0f,
                castShadowWidthPx = 0f,
                spineHighlightAlpha = 0f,
                underPageDimAlpha = 0f,
                underPageScale = 1f
            )
        }

        val arch = sin(p * PI).toFloat().coerceIn(0f, 1f)
        // Curved back-lip of the lifted paper leaf peaks at mid-turn and tucks cleanly at 0 & 1
        val curlLipWidth = (arch * w * if (lowSpec) 0.055f else 0.088f).coerceIn(0f, w * 0.12f)
        val spineHighlightAlpha = (arch * 0.58f).coerceIn(0f, 0.58f)

        return when (direction) {
            BookPageTurnDirection.NEXT -> {
                val tx = -p * w
                val foldX = (1f - p) * w
                val shadowW = (arch * w * 0.16f + (1f - p) * w * 0.035f).coerceIn(0f, w * 0.22f)
                BookPageTurnFrame(
                    topPageTranslationX = tx,
                    topPageRotationY = if (lowSpec) 0f else -arch * 7.5f,
                    foldEdgeX = foldX,
                    curlLipWidthPx = curlLipWidth,
                    castShadowWidthPx = shadowW,
                    spineHighlightAlpha = spineHighlightAlpha,
                    underPageDimAlpha = ((1f - p) * 0.40f).coerceIn(0f, 0.40f),
                    underPageScale = if (lowSpec) 1f else 0.982f + 0.018f * p
                )
            }

            BookPageTurnDirection.PREV -> {
                val tx = -(1f - p) * w
                val foldX = p * w
                val shadowW = (arch * w * 0.16f + p * w * 0.035f).coerceIn(0f, w * 0.22f)
                BookPageTurnFrame(
                    topPageTranslationX = tx,
                    topPageRotationY = if (lowSpec) 0f else -arch * 7.5f,
                    foldEdgeX = foldX,
                    curlLipWidthPx = curlLipWidth,
                    castShadowWidthPx = shadowW,
                    spineHighlightAlpha = spineHighlightAlpha,
                    underPageDimAlpha = (p * 0.40f).coerceIn(0f, 0.40f),
                    underPageScale = if (lowSpec) 1f else 1f - 0.018f * p
                )
            }

            BookPageTurnDirection.NONE -> BookPageTurnFrame(
                topPageTranslationX = 0f,
                topPageRotationY = 0f,
                foldEdgeX = w,
                curlLipWidthPx = 0f,
                castShadowWidthPx = 0f,
                spineHighlightAlpha = 0f,
                underPageDimAlpha = 0f,
                underPageScale = 1f
            )
        }
    }

    /**
     * Zero-allocation primitive draw-phase helpers used on every 60fps animation/drag frame
     * so book-page turning allocates 0 heap objects per frame.
     */
    fun computeTopTranslationX(
        progress: Float,
        widthPx: Float,
        direction: BookPageTurnDirection
    ): Float {
        val w = widthPx.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        return when (direction) {
            BookPageTurnDirection.NEXT -> -p * w
            BookPageTurnDirection.PREV -> -(1f - p) * w
            BookPageTurnDirection.NONE -> 0f
        }
    }

    fun computeFoldEdgeX(
        progress: Float,
        widthPx: Float,
        direction: BookPageTurnDirection
    ): Float {
        val w = widthPx.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        return when (direction) {
            BookPageTurnDirection.NEXT -> (1f - p) * w
            BookPageTurnDirection.PREV -> p * w
            BookPageTurnDirection.NONE -> w
        }
    }

    fun computeCurlLipWidthPx(
        progress: Float,
        widthPx: Float,
        lowSpec: Boolean
    ): Float {
        val w = widthPx.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        val arch = sin(p * PI).toFloat().coerceIn(0f, 1f)
        return (arch * w * if (lowSpec) 0.055f else 0.088f).coerceIn(0f, w * 0.12f)
    }

    fun computeCastShadowWidthPx(
        progress: Float,
        widthPx: Float,
        direction: BookPageTurnDirection
    ): Float {
        val w = widthPx.coerceAtLeast(1f)
        val p = progress.coerceIn(0f, 1f)
        val arch = sin(p * PI).toFloat().coerceIn(0f, 1f)
        return when (direction) {
            BookPageTurnDirection.NEXT -> (arch * w * 0.16f + (1f - p) * w * 0.035f).coerceIn(0f, w * 0.22f)
            BookPageTurnDirection.PREV -> (arch * w * 0.16f + p * w * 0.035f).coerceIn(0f, w * 0.22f)
            BookPageTurnDirection.NONE -> 0f
        }
    }

    fun computeSpineHighlightAlpha(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return (sin(p * PI).toFloat().coerceIn(0f, 1f) * 0.58f).coerceIn(0f, 0.58f)
    }

    fun computeUnderPageDimAlpha(
        progress: Float,
        direction: BookPageTurnDirection
    ): Float {
        val p = progress.coerceIn(0f, 1f)
        return when (direction) {
            BookPageTurnDirection.NEXT -> ((1f - p) * 0.40f).coerceIn(0f, 0.40f)
            BookPageTurnDirection.PREV -> (p * 0.40f).coerceIn(0f, 0.40f)
            BookPageTurnDirection.NONE -> 0f
        }
    }

    fun computeUnderPageScale(
        progress: Float,
        direction: BookPageTurnDirection,
        lowSpec: Boolean
    ): Float {
        if (lowSpec || direction == BookPageTurnDirection.NONE) return 1f
        val p = progress.coerceIn(0f, 1f)
        return when (direction) {
            BookPageTurnDirection.NEXT -> 0.982f + 0.018f * p
            BookPageTurnDirection.PREV -> 1f - 0.018f * p
            BookPageTurnDirection.NONE -> 1f
        }
    }

    /**
     * Scales the remaining animation duration proportionally to remaining distance so fast drags
     * finish crisply without feeling sluggish.
     */
    fun remainingDurationMs(
        currentProgress: Float,
        targetProgress: Float,
        baseDurationMs: Int
    ): Int {
        val distance = abs(targetProgress - currentProgress).coerceIn(0.08f, 1f)
        return (baseDurationMs * distance).toInt().coerceIn(55, baseDurationMs)
    }
}
