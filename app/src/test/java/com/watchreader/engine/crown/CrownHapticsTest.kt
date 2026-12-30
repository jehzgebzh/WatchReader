package com.watchreader.engine.crown

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CrownHapticsTest {

    @Before
    fun setUp() {
        CrownHaptics.resetForTest()
    }

    @After
    fun tearDown() {
        CrownHaptics.resetForTest()
    }

    @Test
    fun disabledMasterSwitch_blocksAllNormalVibrationsButAllowsForcedHardwareTest() {
        CrownHaptics.setGlobalEnabled(false)
        assertFalse("Master switch OFF must block normal tap/page/scroll ticks", CrownHaptics.shouldDispatch(force = false))
        assertTrue("Forced calibration hardware test must still be allowed", CrownHaptics.shouldDispatch(force = true))

        CrownHaptics.setGlobalEnabled(true)
        assertTrue("Master switch ON must restore normal dispatches immediately", CrownHaptics.shouldDispatch(force = false))
    }

    @Test
    fun cooldownDedup_preventsDoubleBuzzWithinIntervalAndAllowsAfterWindow() {
        assertTrue("First tick at t=1000ms should acquire slot", CrownHaptics.tryAcquireCooldownAt(1000L, 40L))
        assertFalse("Duplicate tick 1ms later must be suppressed", CrownHaptics.tryAcquireCooldownAt(1001L, 40L))
        assertFalse("Duplicate tick 39ms later must be suppressed", CrownHaptics.tryAcquireCooldownAt(1039L, 40L))
        assertTrue("Subsequent tick 40ms later must succeed", CrownHaptics.tryAcquireCooldownAt(1040L, 40L))
    }

    @Test
    fun android7_usesLegacyDirectWithErmSpinUpDuration() {
        val pageTurn = CrownHaptics.resolveDispatchPlan(
            sdkInt = 24,
            kind = HapticKind.PAGE_TURN,
            hasAmplitudeControl = false,
            systemTouchHapticsEnabled = false,
            isSilentOrDnd = true,
            manufacturer = "HUAWEI"
        )
        assertEquals(HapticDispatchChannel.API24_LEGACY_DIRECT, pageTurn.channel)
        assertTrue("Android 7 ERM motor needs >= 35ms for page turn", pageTurn.durationMs >= 35L)

        val tap = CrownHaptics.resolveDispatchPlan(
            sdkInt = 25,
            kind = HapticKind.TAP,
            hasAmplitudeControl = false,
            systemTouchHapticsEnabled = true,
            isSilentOrDnd = false,
            manufacturer = "Mobvoi"
        )
        assertEquals(HapticDispatchChannel.API24_LEGACY_DIRECT, tap.channel)
        assertTrue("Android 7 ERM motor needs >= 30ms for tap", tap.durationMs >= 30L)
    }

    @Test
    fun huaweiHarmonyOs4_bypassesTouchSuppressionAndUsesDefaultAmplitude() {
        val plan = CrownHaptics.resolveDispatchPlan(
            sdkInt = 29,
            kind = HapticKind.PAGE_TURN,
            hasAmplitudeControl = true,
            systemTouchHapticsEnabled = true,
            isSilentOrDnd = false,
            manufacturer = "HUAWEI"
        )
        assertEquals(HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA, plan.channel)
        assertEquals(-1, plan.amplitude)
    }

    @Test
    fun oppoWatchColorOs_keepsTouchChannelWhenEnabledAndFallsBackToMediaWhenSuppressed() {
        val normal = CrownHaptics.resolveDispatchPlan(
            sdkInt = 30,
            kind = HapticKind.PAGE_TURN,
            hasAmplitudeControl = true,
            systemTouchHapticsEnabled = true,
            isSilentOrDnd = false,
            manufacturer = "OPPO"
        )
        assertEquals(HapticDispatchChannel.API26_AUDIO_ATTRS_TOUCH, normal.channel)
        assertEquals(HapticKind.PAGE_TURN.amplitude, normal.amplitude)

        val systemHapticsOff = CrownHaptics.resolveDispatchPlan(
            sdkInt = 30,
            kind = HapticKind.TAP,
            hasAmplitudeControl = true,
            systemTouchHapticsEnabled = false,
            isSilentOrDnd = false,
            manufacturer = "OPPO"
        )
        assertEquals(HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA, systemHapticsOff.channel)
    }

    @Test
    fun android13Plus_usesVibrationAttributesAndSwitchesToMediaInSilentMode() {
        val normal = CrownHaptics.resolveDispatchPlan(
            sdkInt = 34,
            kind = HapticKind.TAP,
            hasAmplitudeControl = true,
            systemTouchHapticsEnabled = true,
            isSilentOrDnd = false,
            manufacturer = "Google"
        )
        assertEquals(HapticDispatchChannel.API33_VIBRATION_ATTRS_TOUCH, normal.channel)
        assertEquals(HapticKind.TAP.amplitude, normal.amplitude)

        val silent = CrownHaptics.resolveDispatchPlan(
            sdkInt = 33,
            kind = HapticKind.PAGE_TURN,
            hasAmplitudeControl = false,
            systemTouchHapticsEnabled = true,
            isSilentOrDnd = true,
            manufacturer = "Samsung"
        )
        assertEquals(HapticDispatchChannel.API33_VIBRATION_ATTRS_MEDIA, silent.channel)
        assertEquals(-1, silent.amplitude)
    }
}
