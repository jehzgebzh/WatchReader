package com.watchreader.ui.home

import kotlin.math.abs

/**
 * Pure rotary-crown page stepper for the standalone full-screen Home Feature Pager
 * (100% JVM unit-testable).
 *
 * Designed so:
 * - One gentle crown turn smoothly advances or retreats exactly 1 standalone feature page.
 * - Rapid continuous spinning steps cleanly without overshooting wildly or dropping ticks.
 * - Reversing rotation direction immediately clears opposite-direction residual accumulator.
 * - Idle pauses clear stale partial accumulator so a later touch never triggers an accidental jump.
 */
class HomeCrownPagerStepper(
    private var stepThresholdPx: Float = DEFAULT_STEP_THRESHOLD_PX,
    private var minStepIntervalMs: Long = DEFAULT_MIN_STEP_INTERVAL_MS,
    private val idleResetMs: Long = DEFAULT_IDLE_RESET_MS
) {
    companion object {
        const val MIN_STEP_THRESHOLD_PX = 24f
        const val MAX_STEP_THRESHOLD_PX = 88f
        const val DEFAULT_STEP_THRESHOLD_PX = 42f
        const val DEFAULT_MIN_STEP_INTERVAL_MS = 95L
        const val DEFAULT_IDLE_RESET_MS = 520L

        /**
         * Derives a crisp home-pager detent threshold from the user's calibrated reader
         * page-turn threshold so home navigation stays responsive even if the reader uses a
         * very large angle threshold.
         */
        fun resolveStepThreshold(readerCrownPageThreshold: Float): Float {
            return (readerCrownPageThreshold * 0.7f).coerceIn(
                MIN_STEP_THRESHOLD_PX,
                MAX_STEP_THRESHOLD_PX
            )
        }
    }

    private var accumulatedPx: Float = 0f
    private var lastEventTimeMs: Long = 0L
    private var lastStepTimeMs: Long = 0L

    fun updateFromReaderThreshold(readerCrownPageThreshold: Float) {
        stepThresholdPx = resolveStepThreshold(readerCrownPageThreshold)
    }

    fun reset() {
        accumulatedPx = 0f
        lastEventTimeMs = 0L
    }

    /**
     * Feeds a directed crown delta (`> 0` next page, `< 0` previous page).
     * Returns the new clamped target page index if a page step triggered, or `null` otherwise.
     */
    fun onRotaryDelta(
        directedDeltaPx: Float,
        uptimeMillis: Long,
        currentTargetPage: Int,
        pageCount: Int
    ): Int? {
        if (pageCount <= 1 || abs(directedDeltaPx) < 0.001f) return null

        if (lastEventTimeMs > 0L && (uptimeMillis - lastEventTimeMs) > idleResetMs) {
            accumulatedPx = 0f
        }
        lastEventTimeMs = uptimeMillis

        // Clear opposite-direction inertia immediately on reversal
        if ((accumulatedPx > 0f && directedDeltaPx < 0f) ||
            (accumulatedPx < 0f && directedDeltaPx > 0f)
        ) {
            accumulatedPx = 0f
        }

        // Ignore micro-bounce inside brief step cooldown window
        if (lastStepTimeMs > 0L && (uptimeMillis - lastStepTimeMs) < minStepIntervalMs) {
            return null
        }

        accumulatedPx += directedDeltaPx
        val threshold = stepThresholdPx.coerceIn(MIN_STEP_THRESHOLD_PX, MAX_STEP_THRESHOLD_PX)

        return when {
            accumulatedPx >= threshold -> {
                accumulatedPx = 0f
                val next = (currentTargetPage + 1).coerceIn(0, pageCount - 1)
                if (next != currentTargetPage) {
                    lastStepTimeMs = uptimeMillis
                    next
                } else {
                    null
                }
            }

            accumulatedPx <= -threshold -> {
                accumulatedPx = 0f
                val prev = (currentTargetPage - 1).coerceIn(0, pageCount - 1)
                if (prev != currentTargetPage) {
                    lastStepTimeMs = uptimeMillis
                    prev
                } else {
                    null
                }
            }

            else -> null
        }
    }
}
