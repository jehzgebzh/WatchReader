package com.watchreader.engine.crown

import kotlin.math.abs
import kotlin.math.sign

/**
 * Stateful accumulator implementing angle-threshold rotary page turning.
 *
 * Guarantees:
 * - Slight accidental crown bumps will not flip pages.
 * - Pausing longer than [CrownTurnConfig.idleResetMs] clears partial rotation so unrelated
 *   accidental touches never accumulate over time.
 * - Reversing rotation clears previous accumulation immediately.
 * - Triggering a page flip enters a short [CrownTurnConfig.cooldownMs] debounce window to absorb
 *   physical crown inertia and prevent accidental double page flips.
 */
class CrownTurnAccumulator(
    private var config: CrownTurnConfig = CrownTurnConfig()
) {
    private var accumulatedPixels: Float = 0f
    private var lastEventTimeMs: Long = -1L
    private var lastTriggerTimeMs: Long = -1L
    private var lastTriggerDirection: Float = 0f

    fun updateConfig(newConfig: CrownTurnConfig) {
        config = newConfig
    }

    fun reset() {
        accumulatedPixels = 0f
        lastEventTimeMs = -1L
    }

    fun onRotaryDelta(deltaPixels: Float, timestampMs: Long): CrownTurnResult {
        if (abs(deltaPixels) < 0.01f) {
            return CrownTurnResult(
                action = CrownPageAction.NONE,
                progressRatio = progressRatio(),
                accumulatedPixels = accumulatedPixels
            )
        }

        // Ignore same-direction inertia tail right after triggering a page flip
        if (lastTriggerTimeMs >= 0L && (timestampMs - lastTriggerTimeMs) < config.cooldownMs) {
            val sameDirAsTrigger = sign(deltaPixels) == lastTriggerDirection
            if (sameDirAsTrigger) {
                return CrownTurnResult(
                    action = CrownPageAction.NONE,
                    progressRatio = 0f,
                    accumulatedPixels = 0f
                )
            }
        }

        // Reset stale partial rotation after an idle pause
        if (lastEventTimeMs >= 0L && (timestampMs - lastEventTimeMs) > config.idleResetMs) {
            accumulatedPixels = 0f
        }
        lastEventTimeMs = timestampMs

        // Clear accumulation when user deliberately reverses rotation direction
        if (accumulatedPixels != 0f &&
            sign(deltaPixels) != sign(accumulatedPixels) &&
            abs(deltaPixels) >= config.reverseDeadzonePx
        ) {
            accumulatedPixels = 0f
        }

        accumulatedPixels += deltaPixels
        val threshold = config.thresholdPixels.coerceAtLeast(10f)

        return when {
            accumulatedPixels >= threshold -> {
                accumulatedPixels = 0f
                lastTriggerTimeMs = timestampMs
                lastTriggerDirection = 1f
                CrownTurnResult(
                    action = CrownPageAction.NEXT_PAGE,
                    progressRatio = 0f,
                    accumulatedPixels = 0f
                )
            }
            accumulatedPixels <= -threshold -> {
                accumulatedPixels = 0f
                lastTriggerTimeMs = timestampMs
                lastTriggerDirection = -1f
                CrownTurnResult(
                    action = CrownPageAction.PREV_PAGE,
                    progressRatio = 0f,
                    accumulatedPixels = 0f
                )
            }
            else -> {
                CrownTurnResult(
                    action = CrownPageAction.NONE,
                    progressRatio = progressRatio(),
                    accumulatedPixels = accumulatedPixels
                )
            }
        }
    }

    private fun progressRatio(): Float {
        val threshold = config.thresholdPixels.coerceAtLeast(10f)
        return (accumulatedPixels / threshold).coerceIn(-1f, 1f)
    }
}
