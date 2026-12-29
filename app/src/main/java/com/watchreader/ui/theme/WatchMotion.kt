package com.watchreader.ui.theme

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import com.watchreader.engine.device.WatchPerfProfile

/**
 * Unified, deterministic motion tokens for WatchReader (API 24+ / Compose Foundation).
 * All helpers accept [lowSpec] (defaulting to [WatchPerfProfile.current.isLowSpecSmoothMode])
 * with zero Android View/Context dependencies so transitions can be tested directly on JVM.
 */
object WatchMotion {

    const val PRESS_SCALE_STANDARD = 0.955f
    const val PRESS_SCALE_LOW_SPEC = 0.975f
    const val PRESS_TWEEN_LOW_SPEC_MS = 70

    const val OVERLAY_SLIDE_OFFSET_STANDARD_PX = 28f
    const val OVERLAY_SLIDE_OFFSET_LOW_SPEC_PX = 12f
    const val OVERLAY_SCALE_START_STANDARD = 0.96f
    const val OVERLAY_SCALE_START_LOW_SPEC = 1f
    const val OVERLAY_TWEEN_LOW_SPEC_MS = 100

    const val NAV_SLIDE_DURATION_STANDARD_MS = 210
    const val NAV_SLIDE_DURATION_LOW_SPEC_MS = 110

    const val PAGER_SNAP_DURATION_LOW_SPEC_MS = 155
    const val PAGER_CROWN_DURATION_LOW_SPEC_MS = 165

    const val PROGRESS_DURATION_LOW_SPEC_MS = 90
    const val SWITCH_THUMB_DURATION_LOW_SPEC_MS = 100
    const val SWITCH_TRACK_DURATION_STANDARD_MS = 160
    const val SWITCH_TRACK_DURATION_LOW_SPEC_MS = 90

    const val AMBIENT_PULSE_MIN_ALPHA = 0.45f
    const val AMBIENT_PULSE_MAX_ALPHA = 0.95f
    const val AMBIENT_PULSE_DURATION_MS = 1400

    fun pressScale(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): Float = if (lowSpec) PRESS_SCALE_LOW_SPEC else PRESS_SCALE_STANDARD

    fun pressScaleSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = PRESS_TWEEN_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMedium)
    }

    fun overlaySlideOffsetPx(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): Float = if (lowSpec) OVERLAY_SLIDE_OFFSET_LOW_SPEC_PX else OVERLAY_SLIDE_OFFSET_STANDARD_PX

    fun overlayScaleStart(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): Float = if (lowSpec) OVERLAY_SCALE_START_LOW_SPEC else OVERLAY_SCALE_START_STANDARD

    fun overlayEnterSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = OVERLAY_TWEEN_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
    }

    fun navSlideDurationMs(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): Int = if (lowSpec) NAV_SLIDE_DURATION_LOW_SPEC_MS else NAV_SLIDE_DURATION_STANDARD_MS

    fun navSlideSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): FiniteAnimationSpec<IntOffset> = tween(
        durationMillis = navSlideDurationMs(lowSpec),
        easing = FastOutSlowInEasing
    )

    fun navCancelSpring(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = NAV_SLIDE_DURATION_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium)
    }

    fun pagerSnapSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = PAGER_SNAP_DURATION_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
    }

    fun pagerCrownSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = PAGER_CROWN_DURATION_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
    }

    fun progressSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = PROGRESS_DURATION_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
    }

    fun switchThumbSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Float> = if (lowSpec) {
        tween(durationMillis = SWITCH_THUMB_DURATION_LOW_SPEC_MS, easing = FastOutSlowInEasing)
    } else {
        spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium)
    }

    fun switchTrackColorSpec(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): AnimationSpec<Color> = tween(
        durationMillis = if (lowSpec) SWITCH_TRACK_DURATION_LOW_SPEC_MS else SWITCH_TRACK_DURATION_STANDARD_MS,
        easing = FastOutSlowInEasing
    )

    fun allowAmbientPulse(
        lowSpec: Boolean = WatchPerfProfile.current.isLowSpecSmoothMode
    ): Boolean = !lowSpec
}
