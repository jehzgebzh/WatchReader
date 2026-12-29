package com.watchreader.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.device.DetectedWatchDevice
import com.watchreader.engine.device.RoundMarginMode
import com.watchreader.engine.device.RoundSizeTier
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import kotlin.math.sqrt

/**
 * Adaptive screen safe-area specification powered by WatchDeviceDetector + exact circular chord math.
 * Specifically tuned for mainstream 466x466 round AMOLED smartwatches (233x233dp @ 320dpi, 219dp @ 340dpi, etc.)
 * so that top/bottom bars never clip against the curved bezel while maximizing center reading width.
 */
@Immutable
data class ScreenShapeSpec(
    val isRound: Boolean,
    val screenWidthDp: Int,
    val screenHeightDp: Int,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val isRound466Class: Boolean = false,
    val roundSizeTier: RoundSizeTier = if (isRound) RoundSizeTier.STANDARD_466 else RoundSizeTier.NONE,
    val roundMarginMode: RoundMarginMode = RoundMarginMode.BALANCED,
    val readerHorizontalBaseDp: Dp,
    val readerTopDp: Dp,
    val readerBottomDp: Dp,
    /** Additional horizontal inset applied ONLY to top/bottom reader status bars on round dials */
    val readerHeaderInsetDp: Dp = 0.dp,
    val listHorizontalDp: Dp,
    val listVerticalEdgeDp: Dp,
    /** Additional horizontal inset applied to top/bottom list header bars on round dials */
    val listHeaderInsetDp: Dp = 0.dp,
    /** Safe horizontal padding for centered modal dialogs on round dials */
    val modalHorizontalDp: Dp = listHorizontalDp + 4.dp,
    /** Safe vertical padding for centered modal dialogs on round dials */
    val modalVerticalDp: Dp = listVerticalEdgeDp,
    /** Exact safe area for the 5-page horizontal Home Hub (strictly inside circular chord on round dials) */
    val homeHeaderTopDp: Dp = readerTopDp,
    val homeHeaderHorizontalInsetDp: Dp = listHorizontalDp + listHeaderInsetDp,
    val homeContentHorizontalDp: Dp = modalHorizontalDp,
    val homeContentBottomDp: Dp = if (isRound) 32.dp else 22.dp,
    /** Left-edge swipe-to-exit guard zone (slightly wider on round curved glass edges) */
    val leftSwipeEdgeGuardDp: Dp = if (isRound) 30.dp else 26.dp,
    val activePreset: WatchBrandPreset = WatchBrandPreset.AUTO,
    val detectedDevice: DetectedWatchDevice? = null
) {
    val badgeText: String
        get() = when {
            !isRound -> "方屏适配"
            isRound466Class -> "466圆屏"
            roundSizeTier == RoundSizeTier.LARGE_ROUND -> "大圆屏"
            else -> "圆屏适配"
        }
}

/**
 * Pure circular geometry helper (100% unit-testable on JVM) for round watch safe-area layout.
 */
object RoundScreenGeometry {

    /**
     * Computes the exact minimum single-side horizontal inset required so that a horizontal row
     * located [verticalOffsetDp] inward from the top or bottom pole of a circular display of
     * diameter [diameterDp] stays completely inside the circle (plus [safetyMarginDp]).
     *
     * Formula: inset = R - sqrt(2*R*v - v^2) + safetyMarginDp, where R = diameter / 2.
     */
    fun chordHorizontalInsetDp(
        diameterDp: Float,
        verticalOffsetDp: Float,
        safetyMarginDp: Float = 2f
    ): Float {
        if (diameterDp <= 0f) return 0f
        val r = diameterDp / 2f
        val v = verticalOffsetDp.coerceIn(0f, r)
        val halfChord = sqrt((2f * r * v - v * v).coerceAtLeast(0f))
        return (r - halfChord + safetyMarginDp).coerceIn(0f, r * 0.65f)
    }

    /**
     * Checks whether all 4 corners of a centered rectangle inset by (horizontalInsetDp, topInsetDp/bottomInsetDp)
     * lie strictly inside the circle of diameter [diameterDp].
     */
    fun isRectInsideCircle(
        diameterDp: Float,
        horizontalInsetDp: Float,
        topInsetDp: Float,
        bottomInsetDp: Float = topInsetDp
    ): Boolean {
        val r = diameterDp / 2f
        val halfW = (r - horizontalInsetDp).coerceAtLeast(0f)
        val topY = (r - topInsetDp).coerceAtLeast(0f)
        val bottomY = (r - bottomInsetDp).coerceAtLeast(0f)
        val rSq = r * r + 0.5f // small tolerance for float rounding
        return (halfW * halfW + topY * topY <= rSq) && (halfW * halfW + bottomY * bottomY <= rSq)
    }

    /**
     * Geometry verification result for the curved bottom bezel page indicator on round watches.
     */
    data class BezelIndicatorBounds(
        val outerRadialClearanceDp: Float,
        val highestPointFromBottomDp: Float,
        val minCanvasTopYDp: Float,
        val maxHorizontalOffsetFromCenterDp: Float,
        val fitsInsideCircle: Boolean,
        val fitsInsideCanvasStrip: Boolean
    )

    /**
     * Exact trigonometric bounds of [com.watchreader.ui.home.HomeHubScreen]'s curved bottom
     * circular-bezel indicator (`HorizontalPageDotIndicator`) across all swipe offsets.
     */
    fun evaluateBottomBezelIndicatorBounds(
        diameterDp: Float,
        pageCount: Int = 5,
        stripHeightDp: Float = 40f,
        bezelInsetDp: Float = 9f,
        stepDeg: Float = 8.2f,
        maxActiveSweepDeg: Float = 13.5f,
        strokeWidthDp: Float = 3.8f,
        maxDotRadiusDp: Float = 2.2f * 1.45f
    ): BezelIndicatorBounds {
        val fullRadius = diameterDp / 2f
        val arcRadius = (diameterDp - bezelInsetDp * 2f).coerceAtLeast(30f) / 2f
        val halfVisualThickness = maxOf(strokeWidthDp / 2f, maxDotRadiusDp)
        val outerRadialClearance = fullRadius - (arcRadius + halfVisualThickness)

        val maxAngleFromBottomPoleDeg = stepDeg * (pageCount - 1) / 2f + maxActiveSweepDeg / 2f
        val maxRad = maxAngleFromBottomPoleDeg * (Math.PI / 180.0)
        val lowestYFromCenter = (arcRadius * kotlin.math.cos(maxRad)).toFloat()
        val highestFromBottom = (fullRadius - lowestYFromCenter) + halfVisualThickness
        val minCanvasTopY = stripHeightDp - highestFromBottom
        val maxHorizontalFromCenter = (arcRadius * kotlin.math.sin(maxRad)).toFloat() + halfVisualThickness

        val cornerDistSq = (maxHorizontalFromCenter * maxHorizontalFromCenter) +
            ((lowestYFromCenter - halfVisualThickness) * (lowestYFromCenter - halfVisualThickness))
        val fitsCircle = outerRadialClearance >= 2f && cornerDistSq <= fullRadius * fullRadius
        return BezelIndicatorBounds(
            outerRadialClearanceDp = outerRadialClearance,
            highestPointFromBottomDp = highestFromBottom,
            minCanvasTopYDp = minCanvasTopY,
            maxHorizontalOffsetFromCenterDp = maxHorizontalFromCenter,
            fitsInsideCircle = fitsCircle,
            fitsInsideCanvasStrip = minCanvasTopY >= 1f
        )
    }

    fun buildSpec(
        detected: DetectedWatchDevice,
        presetId: String,
        shapeOverrideId: String,
        roundMarginModeId: String = RoundMarginMode.BALANCED.id
    ): ScreenShapeSpec {
        val chosenPreset = WatchBrandPreset.fromId(presetId)
        val effectivePreset = if (chosenPreset == WatchBrandPreset.AUTO) {
            detected.matchedPreset
        } else {
            chosenPreset
        }
        val shapeOverride = ScreenShapeOverride.fromId(shapeOverrideId)
        val marginMode = RoundMarginMode.fromId(roundMarginModeId)
        val isRound = when (shapeOverride) {
            ScreenShapeOverride.ROUND -> true
            ScreenShapeOverride.SQUARE -> false
            ScreenShapeOverride.AUTO -> effectivePreset.defaultIsRound ?: detected.detectedIsRound
        }

        if (!isRound) {
            val listH = effectivePreset.listHInsetDp.coerceAtMost(12f)
            val listV = effectivePreset.listVEdgeDp.coerceAtMost(12f)
            return ScreenShapeSpec(
                isRound = false,
                screenWidthDp = detected.widthDp,
                screenHeightDp = detected.heightDp,
                screenWidthPx = detected.widthPx,
                screenHeightPx = detected.heightPx,
                isRound466Class = false,
                roundSizeTier = RoundSizeTier.NONE,
                roundMarginMode = marginMode,
                readerHorizontalBaseDp = effectivePreset.readerHInsetDp.coerceAtMost(12f).dp,
                readerTopDp = effectivePreset.readerVInsetDp.coerceAtMost(10f).dp,
                readerBottomDp = effectivePreset.readerVInsetDp.coerceAtMost(10f).dp,
                readerHeaderInsetDp = 0.dp,
                listHorizontalDp = listH.dp,
                listVerticalEdgeDp = listV.dp,
                listHeaderInsetDp = 0.dp,
                modalHorizontalDp = (listH + 2f).dp,
                modalVerticalDp = (listV + 2f).dp,
                homeHeaderTopDp = 8.dp,
                homeHeaderHorizontalInsetDp = listH.dp,
                homeContentHorizontalDp = listH.dp,
                homeContentBottomDp = 22.dp,
                leftSwipeEdgeGuardDp = 26.dp,
                activePreset = effectivePreset,
                detectedDevice = detected
            )
        }

        val minDim = minOf(detected.widthDp, detected.heightDp).coerceAtLeast(160).toFloat()
        val is466 = effectivePreset == WatchBrandPreset.ROUND_466 ||
            detected.isRound466Class ||
            (detected.widthPx in 436..484 && detected.heightPx in 436..484)
        val resolvedTier = when {
            is466 -> RoundSizeTier.STANDARD_466
            detected.roundSizeTier != RoundSizeTier.NONE -> detected.roundSizeTier
            minDim >= 220f -> RoundSizeTier.STANDARD_466
            else -> RoundSizeTier.COMPACT_ROUND
        }

        // Top & bottom reader status bar sit ~16-18.5dp from bezel pole on 466x466 dials,
        // giving ~133dp usable horizontal chord width for chapter title + clock + page/mode badge.
        val statusBarPoleOffset = (minDim * 0.078f).coerceIn(14f, 19f)
        // Reader text body sits beneath the ~16dp top status bar -> vertical pole offset ~32-34.5dp,
        // matching the maximum-area inscribed rectangle of a 466x466 circle (~165dp reading width).
        val bodyVerticalAnchor = statusBarPoleOffset + 16f
        val exactBodyHInset = chordHorizontalInsetDp(
            diameterDp = minDim,
            verticalOffsetDp = bodyVerticalAnchor,
            safetyMarginDp = 1.5f
        )
        val readerBodyH = (exactBodyHInset + marginMode.readerHDeltaDp).coerceIn(20f, minDim * 0.21f)

        // Top/bottom status bar sits closer to pole, so contract horizontally strictly inside its chord
        val exactStatusBarTotalH = chordHorizontalInsetDp(
            diameterDp = minDim,
            verticalOffsetDp = statusBarPoleOffset + 3f,
            safetyMarginDp = 2f
        )
        val extraHeaderInset = (exactStatusBarTotalH - readerBodyH).coerceIn(8f, minDim * 0.25f)

        // List screens (vertical stacked cards):
        // Cards scroll vertically through the middle widest area; edges need enough clearance so
        // top/bottom cards can scroll into full visibility inside the circular bezel.
        val baseListH = if (is466) {
            (minDim * 0.108f).coerceIn(22f, 28f)
        } else {
            (minDim * 0.112f).coerceIn(20f, 27f)
        }
        val listH = (baseListH + marginMode.listHDeltaDp).coerceIn(18f, 34f)

        val baseListV = if (is466) {
            (minDim * 0.172f).coerceIn(36f, 44f)
        } else {
            (minDim * 0.168f).coerceIn(32f, 42f)
        }
        val listV = (baseListV + marginMode.listVDeltaDp).coerceIn(30f, 50f)

        // Extra horizontal contraction for top screen headers (title + Back pill) so neither corner clips
        val listHeaderExtra = if (is466) 8f else 6f
        // Centered modals use exact maximum-area inscribed square inset: D * (1 - 1/sqrt(2)) / 2 + safety
        val inscribedSquareInset = (minDim * 0.14645f + 1.5f).coerceIn(24f, minDim * 0.20f)
        val modalH = maxOf(inscribedSquareInset, listH + 2f)
        val modalV = maxOf(inscribedSquareInset, listV - 6f)

        // 5-page horizontal Home Hub circular-chord safe area:
        // - Header sits at statusBarPoleOffset from top bezel, contracted strictly inside its chord.
        // - Content area starts below the ~18dp header+gap and stops above the curved bottom dot arc.
        // - Every corner of the content viewport satisfies isRectInsideCircle == true for 360px..480px dials!
        val homeHeaderTop = statusBarPoleOffset
        val homeHeaderH = chordHorizontalInsetDp(
            diameterDp = minDim,
            verticalOffsetDp = homeHeaderTop + 3f,
            safetyMarginDp = 3f
        )
        val homeContentTopAnchor = homeHeaderTop + 18f
        val homeContentBottom = (minDim * 0.145f + marginMode.listVDeltaDp * 0.4f).coerceIn(25f, 36f)
        val homeSafePoleOffset = minOf(homeContentTopAnchor, homeContentBottom)
        val homeContentH = (
            chordHorizontalInsetDp(
                diameterDp = minDim,
                verticalOffsetDp = homeSafePoleOffset,
                safetyMarginDp = 2.5f
            ) + marginMode.listHDeltaDp * 0.5f
        ).coerceIn(24f, minDim * 0.23f)

        return ScreenShapeSpec(
            isRound = true,
            screenWidthDp = detected.widthDp,
            screenHeightDp = detected.heightDp,
            screenWidthPx = detected.widthPx,
            screenHeightPx = detected.heightPx,
            isRound466Class = is466,
            roundSizeTier = resolvedTier,
            roundMarginMode = marginMode,
            readerHorizontalBaseDp = readerBodyH.dp,
            readerTopDp = statusBarPoleOffset.dp,
            readerBottomDp = statusBarPoleOffset.dp,
            readerHeaderInsetDp = extraHeaderInset.dp,
            listHorizontalDp = listH.dp,
            listVerticalEdgeDp = listV.dp,
            listHeaderInsetDp = listHeaderExtra.dp,
            modalHorizontalDp = modalH.dp,
            modalVerticalDp = modalV.dp,
            homeHeaderTopDp = homeHeaderTop.dp,
            homeHeaderHorizontalInsetDp = homeHeaderH.dp,
            homeContentHorizontalDp = homeContentH.dp,
            homeContentBottomDp = homeContentBottom.dp,
            leftSwipeEdgeGuardDp = if (is466) 32.dp else 30.dp,
            activePreset = effectivePreset,
            detectedDevice = detected
        )
    }
}

@Composable
fun rememberScreenShapeSpec(settings: ReaderSettings? = null): ScreenShapeSpec {
    val config = LocalConfiguration.current
    val displayMetrics = LocalContext.current.resources.displayMetrics
    val detected = remember(
        config.isScreenRound,
        config.screenWidthDp,
        config.screenHeightDp,
        config.densityDpi,
        displayMetrics.widthPixels,
        displayMetrics.heightPixels
    ) {
        WatchDeviceDetector.detect(config, displayMetrics)
    }

    val presetId = settings?.devicePresetId ?: WatchBrandPreset.AUTO.id
    val shapeOverrideId = settings?.screenShapeOverride ?: ScreenShapeOverride.AUTO.id
    val roundMarginModeId = settings?.roundMarginMode ?: RoundMarginMode.BALANCED.id

    return remember(detected, presetId, shapeOverrideId, roundMarginModeId) {
        RoundScreenGeometry.buildSpec(
            detected = detected,
            presetId = presetId,
            shapeOverrideId = shapeOverrideId,
            roundMarginModeId = roundMarginModeId
        )
    }
}
