package com.watchreader.engine.device

import com.watchreader.ui.theme.RoundScreenGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Round466AdaptationTest {

    @Test
    fun detectRaw_466x466GenericAndroidWatch_autoDetectedAsRound466EvenWhenSystemFlagFalse() {
        val detected = WatchDeviceDetector.detectRaw(
            manufacturer = "Generic",
            brand = "Watch",
            model = "SmartWatch Pro",
            device = "watch466",
            systemIsRound = false,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320,
            widthPx = 466,
            heightPx = 466
        )

        assertTrue("466x466 physical display must be inferred as round", detected.detectedIsRound)
        assertTrue("466x466 display must be flagged as isRound466Class", detected.isRound466Class)
        assertEquals(RoundSizeTier.STANDARD_466, detected.roundSizeTier)
        assertEquals(WatchBrandPreset.ROUND_466, detected.matchedPreset)
    }

    @Test
    fun detectRaw_huaweiAndXiaomiAndOppo466RoundWatches_preserveBrandPresetAnd466Tier() {
        val huawei = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "HUAWEI WATCH 4 Pro",
            device = "arc-al00",
            systemIsRound = false,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320,
            widthPx = 466,
            heightPx = 466
        )
        assertTrue(huawei.detectedIsRound)
        assertTrue(huawei.isRound466Class)
        assertEquals(WatchBrandPreset.HUAWEI_ANDROID, huawei.matchedPreset)

        val xiaomi = WatchDeviceDetector.detectRaw(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "Xiaomi Watch S4",
            device = "miwatch",
            systemIsRound = true,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320,
            widthPx = 466,
            heightPx = 466
        )
        assertTrue(xiaomi.detectedIsRound)
        assertTrue(xiaomi.isRound466Class)
        assertEquals(WatchBrandPreset.XIAOMI_WATCH, xiaomi.matchedPreset)

        val oppoRound = WatchDeviceDetector.detectRaw(
            manufacturer = "OPPO",
            brand = "OPPO",
            model = "OPPO Watch X",
            device = "opww231",
            systemIsRound = true,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320,
            widthPx = 466,
            heightPx = 466
        )
        assertTrue(oppoRound.detectedIsRound)
        assertTrue(oppoRound.isRound466Class)
        assertEquals(WatchBrandPreset.OPPO_ROUND, oppoRound.matchedPreset)
    }

    @Test
    fun round466Geometry_bodyAndStatusBarsStayStrictlyInsideCircleAcrossCommonDpis() {
        val densities = listOf(
            Triple(233, 320, "466px @ 320dpi"),
            Triple(219, 340, "466px @ 340dpi"),
            Triple(207, 360, "466px @ 360dpi")
        )
        for ((dp, dpi, label) in densities) {
            val detected = WatchDeviceDetector.detectRaw(
                manufacturer = "HUAWEI",
                brand = "HUAWEI",
                model = "HUAWEI WATCH 4",
                device = "arc-b19",
                systemIsRound = true,
                widthDp = dp,
                heightDp = dp,
                densityDpi = dpi,
                widthPx = 466,
                heightPx = 466
            )
            val spec = RoundScreenGeometry.buildSpec(
                detected = detected,
                presetId = WatchBrandPreset.AUTO.id,
                shapeOverrideId = ScreenShapeOverride.AUTO.id,
                roundMarginModeId = RoundMarginMode.BALANCED.id
            )

            assertTrue("$label should be round", spec.isRound)
            assertTrue("$label should be 466 class", spec.isRound466Class)
            assertEquals("466圆屏", spec.badgeText)

            // Verify body text rectangle corners lie strictly inside the circular display
            val bodyInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = dp.toFloat(),
                horizontalInsetDp = spec.readerHorizontalBaseDp.value,
                topInsetDp = spec.readerTopDp.value + 16f,
                bottomInsetDp = spec.readerBottomDp.value + 16f
            )
            assertTrue("$label reader body must not clip circular corners", bodyInside)

            // Verify contracted top/bottom status bars lie strictly inside the circular display
            val barTotalH = spec.readerHorizontalBaseDp.value + spec.readerHeaderInsetDp.value
            val barInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = dp.toFloat(),
                horizontalInsetDp = barTotalH,
                topInsetDp = spec.readerTopDp.value + 3f,
                bottomInsetDp = spec.readerBottomDp.value + 3f
            )
            assertTrue("$label top/bottom status bar must not clip circular bezel", barInside)

            // Verify centered modal safe box corners lie strictly inside the 466x466 circle
            val modalInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = dp.toFloat(),
                horizontalInsetDp = spec.modalHorizontalDp.value,
                topInsetDp = spec.modalVerticalDp.value,
                bottomInsetDp = spec.modalVerticalDp.value
            )
            assertTrue("$label centered modal must not clip circular bezel", modalInside)
            val usableModalW = dp - 2f * spec.modalHorizontalDp.value
            val usableModalH = dp - 2f * spec.modalVerticalDp.value
            assertTrue("$label modal usable width ($usableModalW dp) should stay readable", usableModalW >= 135f)
            assertTrue("$label modal usable height ($usableModalH dp) should stay readable", usableModalH >= 135f)

            // Also verify status bars & modals remain inside circle even in COMPACT margin mode
            val compactSpec = RoundScreenGeometry.buildSpec(
                detected = detected,
                presetId = WatchBrandPreset.AUTO.id,
                shapeOverrideId = ScreenShapeOverride.AUTO.id,
                roundMarginModeId = RoundMarginMode.COMPACT.id
            )
            val compactBarInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = dp.toFloat(),
                horizontalInsetDp = compactSpec.readerHorizontalBaseDp.value + compactSpec.readerHeaderInsetDp.value,
                topInsetDp = compactSpec.readerTopDp.value + 3f,
                bottomInsetDp = compactSpec.readerBottomDp.value + 3f
            )
            assertTrue("$label COMPACT status bar must still stay inside circular bezel", compactBarInside)
            val compactModalInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = dp.toFloat(),
                horizontalInsetDp = compactSpec.modalHorizontalDp.value,
                topInsetDp = compactSpec.modalVerticalDp.value,
                bottomInsetDp = compactSpec.modalVerticalDp.value
            )
            assertTrue("$label COMPACT modal must still stay inside circular bezel", compactModalInside)
        }
    }

    @Test
    fun roundMarginModes_scaleMonotonicallyAndSquareWatchRemainsUnchanged() {
        val round466 = WatchDeviceDetector.detectRaw(
            manufacturer = "Generic",
            brand = "Watch",
            model = "Round 466",
            device = "r466",
            systemIsRound = true,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320,
            widthPx = 466,
            heightPx = 466
        )
        val compact = RoundScreenGeometry.buildSpec(round466, "AUTO", "AUTO", RoundMarginMode.COMPACT.id)
        val balanced = RoundScreenGeometry.buildSpec(round466, "AUTO", "AUTO", RoundMarginMode.BALANCED.id)
        val comfort = RoundScreenGeometry.buildSpec(round466, "AUTO", "AUTO", RoundMarginMode.COMFORT.id)

        assertTrue(compact.readerHorizontalBaseDp.value < balanced.readerHorizontalBaseDp.value)
        assertTrue(balanced.readerHorizontalBaseDp.value < comfort.readerHorizontalBaseDp.value)
        assertTrue(compact.listHorizontalDp.value < balanced.listHorizontalDp.value)
        assertTrue(balanced.listHorizontalDp.value < comfort.listHorizontalDp.value)

        // Square watch (e.g. OPPO Watch 4 Pro 189x248dp) stays full-width with 0 header contraction
        val squareWatch = WatchDeviceDetector.detectRaw(
            manufacturer = "OPPO",
            brand = "OPPO",
            model = "OPPO Watch 4 Pro",
            device = "oww221",
            systemIsRound = false,
            widthDp = 189,
            heightDp = 248,
            densityDpi = 320,
            widthPx = 378,
            heightPx = 496
        )
        val squareSpec = RoundScreenGeometry.buildSpec(squareWatch, "AUTO", "AUTO", RoundMarginMode.BALANCED.id)
        assertFalse(squareSpec.isRound)
        assertFalse(squareSpec.isRound466Class)
        assertEquals(0f, squareSpec.readerHeaderInsetDp.value, 0.01f)
        assertEquals(0f, squareSpec.listHeaderInsetDp.value, 0.01f)
        assertEquals("方屏适配", squareSpec.badgeText)
    }
}
