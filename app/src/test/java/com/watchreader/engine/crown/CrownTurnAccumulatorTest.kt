package com.watchreader.engine.crown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrownTurnAccumulatorTest {

    @Test
    fun `small accidental bumps do not trigger page turn`() {
        val acc = CrownTurnAccumulator(CrownTurnConfig(thresholdPixels = 140f))
        val r1 = acc.onRotaryDelta(40f, 1000L)
        val r2 = acc.onRotaryDelta(50f, 1100L)
        assertEquals(CrownPageAction.NONE, r1.action)
        assertEquals(CrownPageAction.NONE, r2.action)
        assertTrue(r2.progressRatio in 0.6f..0.7f)
    }

    @Test
    fun `continuous rotation past threshold triggers next page then absorbs inertia cooldown`() {
        val acc = CrownTurnAccumulator(
            CrownTurnConfig(thresholdPixels = 120f, cooldownMs = 300L, idleResetMs = 600L)
        )
        assertEquals(CrownPageAction.NONE, acc.onRotaryDelta(70f, 1000L).action)
        assertEquals(CrownPageAction.NEXT_PAGE, acc.onRotaryDelta(60f, 1050L).action)

        // Inertia tail within cooldown (1050 + 100 < 1350) must be ignored
        assertEquals(CrownPageAction.NONE, acc.onRotaryDelta(150f, 1150L).action)

        // After cooldown expires, new deliberate turn triggers normally
        assertEquals(CrownPageAction.NEXT_PAGE, acc.onRotaryDelta(130f, 1400L).action)
    }

    @Test
    fun `idle pause resets partial rotation so unrelated touches never accumulate`() {
        val acc = CrownTurnAccumulator(
            CrownTurnConfig(thresholdPixels = 100f, idleResetMs = 500L)
        )
        assertEquals(CrownPageAction.NONE, acc.onRotaryDelta(80f, 1000L).action)
        // Pause 700ms (> 500ms), then small bump should NOT combine with old 80f
        val afterPause = acc.onRotaryDelta(30f, 1700L)
        assertEquals(CrownPageAction.NONE, afterPause.action)
        assertEquals(30f, afterPause.accumulatedPixels, 0.01f)
    }

    @Test
    fun `reversing crown direction clears previous progress and flips prev page`() {
        val acc = CrownTurnAccumulator(CrownTurnConfig(thresholdPixels = 100f))
        assertEquals(CrownPageAction.NONE, acc.onRotaryDelta(70f, 1000L).action)
        // Reverse strongly
        assertEquals(CrownPageAction.NONE, acc.onRotaryDelta(-60f, 1080L).action)
        assertEquals(CrownPageAction.PREV_PAGE, acc.onRotaryDelta(-50f, 1150L).action)
    }
}
