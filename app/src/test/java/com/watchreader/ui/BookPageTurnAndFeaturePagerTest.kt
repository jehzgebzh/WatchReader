package com.watchreader.ui

import com.watchreader.engine.device.RoundMarginMode
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.ui.home.HomeCrownPagerStepper
import com.watchreader.ui.home.HomeHorizontalPage
import com.watchreader.ui.reader.BookPageTurnDirection
import com.watchreader.ui.reader.BookPageTurnPhysics
import com.watchreader.ui.theme.RoundScreenGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookPageTurnAndFeaturePagerTest {

    @Test
    fun bookPageTurnPhysics_nextPageFrameCurvesAndShadowsProperly() {
        val width = 466f

        val start = BookPageTurnPhysics.evaluateFrame(0f, width, BookPageTurnDirection.NEXT, lowSpec = false)
        assertEquals(0f, start.topPageTranslationX, 0.01f)
        assertEquals(0f, start.curlLipWidthPx, 0.01f)
        assertTrue(start.underPageDimAlpha > 0.35f)

        val midStd = BookPageTurnPhysics.evaluateFrame(0.5f, width, BookPageTurnDirection.NEXT, lowSpec = false)
        assertEquals(-width / 2f, midStd.topPageTranslationX, 0.01f)
        assertEquals(width / 2f, midStd.foldEdgeX, 0.01f)
        assertTrue("Standard tier lifts sheet in 3D", midStd.topPageRotationY < -5f)
        assertTrue("Curved paper lip visible mid-turn", midStd.curlLipWidthPx > 25f)
        assertTrue("Cast drop shadow visible mid-turn", midStd.castShadowWidthPx > 50f)
        assertTrue("Spine gleam peaks mid-turn", midStd.spineHighlightAlpha > 0.5f)
        assertTrue("Underneath page subtly scales up as it rises", midStd.underPageScale in 0.985f..0.999f)

        val midLowSpec = BookPageTurnPhysics.evaluateFrame(0.5f, width, BookPageTurnDirection.NEXT, lowSpec = true)
        assertEquals("Android 7 low-spec skips 3D rotation matrix", 0f, midLowSpec.topPageRotationY, 0.001f)
        assertEquals("Android 7 low-spec skips scale transform", 1f, midLowSpec.underPageScale, 0.001f)
        assertTrue("Android 7 low-spec still renders lightweight paper curl & shadow", midLowSpec.curlLipWidthPx > 10f && midLowSpec.castShadowWidthPx > 30f)

        val end = BookPageTurnPhysics.evaluateFrame(1f, width, BookPageTurnDirection.NEXT, lowSpec = false)
        assertEquals(-width, end.topPageTranslationX, 0.01f)
        assertEquals(0f, end.underPageDimAlpha, 0.001f)
        assertEquals(1f, end.underPageScale, 0.001f)
    }

    @Test
    fun bookPageTurnPhysics_prevPageSweepsFromLeftWithReverseShadow() {
        val width = 400f
        val start = BookPageTurnPhysics.evaluateFrame(0f, width, BookPageTurnDirection.PREV, lowSpec = false)
        assertEquals(-width, start.topPageTranslationX, 0.01f)
        assertEquals(0f, start.foldEdgeX, 0.01f)
        assertEquals(0f, start.underPageDimAlpha, 0.001f)

        val mid = BookPageTurnPhysics.evaluateFrame(0.5f, width, BookPageTurnDirection.PREV, lowSpec = false)
        assertEquals(-width / 2f, mid.topPageTranslationX, 0.01f)
        assertEquals(width / 2f, mid.foldEdgeX, 0.01f)
        assertTrue(mid.curlLipWidthPx > 20f)
        assertTrue(mid.castShadowWidthPx > 40f)
        assertTrue(mid.underPageDimAlpha > 0.15f)

        val end = BookPageTurnPhysics.evaluateFrame(1f, width, BookPageTurnDirection.PREV, lowSpec = false)
        assertEquals(0f, end.topPageTranslationX, 0.01f)
        assertEquals(width, end.foldEdgeX, 0.01f)
    }

    @Test
    fun bookPageTurnPhysics_dragCommitAndCancelThresholds() {
        val width = 300f

        // Wrong-direction drags clamp cleanly to 0f
        assertEquals(0f, BookPageTurnPhysics.computeDragProgress(45f, width, BookPageTurnDirection.NEXT), 0.001f)
        assertEquals(0f, BookPageTurnPhysics.computeDragProgress(-45f, width, BookPageTurnDirection.PREV), 0.001f)
        assertEquals(0.5f, BookPageTurnPhysics.computeDragProgress(-150f, width, BookPageTurnDirection.NEXT), 0.001f)
        assertEquals(0.5f, BookPageTurnPhysics.computeDragProgress(150f, width, BookPageTurnDirection.PREV), 0.001f)

        // Small slow drag cancels back to original page
        assertFalse(BookPageTurnPhysics.shouldCommitTurn(0.12f, -120f, BookPageTurnDirection.NEXT))
        assertFalse(BookPageTurnPhysics.shouldCommitTurn(0.12f, 120f, BookPageTurnDirection.PREV))

        // Dragging past 22% commits even with zero velocity
        assertTrue(BookPageTurnPhysics.shouldCommitTurn(0.24f, 0f, BookPageTurnDirection.NEXT))
        assertTrue(BookPageTurnPhysics.shouldCommitTurn(0.24f, 0f, BookPageTurnDirection.PREV))

        // Quick flick commits even at small distance
        assertTrue(BookPageTurnPhysics.shouldCommitTurn(0.08f, -650f, BookPageTurnDirection.NEXT))
        assertTrue(BookPageTurnPhysics.shouldCommitTurn(0.08f, 650f, BookPageTurnDirection.PREV))

        // Remaining duration scales proportionally and stays bounded
        val halfDur = BookPageTurnPhysics.remainingDurationMs(0.5f, 1f, 240)
        assertEquals(120, halfDur)
        val tinyDur = BookPageTurnPhysics.remainingDurationMs(0.98f, 1f, 240)
        assertTrue(tinyDur >= 55)
    }

    @Test
    fun homeCrownPagerStepper_stepsCleanlyAcrossHorizontalReadingHomeAnd4FunctionPages() {
        val pages = HomeHorizontalPage.entries
        assertEquals("Home must have 1 standalone reading page + 4 functional pages = 5 total", 5, pages.size)
        assertEquals(HomeHorizontalPage.READING_HOME, pages.first())
        assertTrue("Page 0 must be standalone reading home", pages.first().isReadingHome)
        assertEquals("Exactly 4 functional pages after reading home", 4, pages.count { !it.isReadingHome })
        assertEquals(HomeHorizontalPage.SYSTEM_UPDATE, pages.last())

        val stepper = HomeCrownPagerStepper(stepThresholdPx = 40f, minStepIntervalMs = 95L)
        var current = 0
        var t = 1_000L

        // Step horizontally across all 5 pages (0 -> 1 -> 2 -> 3 -> 4)
        for (expected in 1..pages.lastIndex) {
            // Partial tick below threshold does not jump early
            assertNull(stepper.onRotaryDelta(22f, t, current, pages.size))
            t += 20L
            // Second tick crosses 40f -> flips horizontally by exactly 1 page
            val next = stepper.onRotaryDelta(22f, t, current, pages.size)
            assertNotNull("Expected horizontal step to page $expected", next)
            assertEquals(expected, next)
            current = next!!
            t += 120L
        }

        // Clamped at last page (page 4)
        assertNull(stepper.onRotaryDelta(60f, t, current, pages.size))
        t += 150L

        // Micro-bounce inside 95ms cooldown after stepping back is ignored
        val steppedBack = stepper.onRotaryDelta(-45f, t, current, pages.size)
        assertEquals(3, steppedBack)
        current = steppedBack!!
        assertNull("Bounce inside cooldown must be suppressed", stepper.onRotaryDelta(-50f, t + 40L, current, pages.size))

        // Direction reversal clears opposite-direction residual accumulator immediately
        t += 150L
        assertNull(stepper.onRotaryDelta(30f, t, current, pages.size))
        // Immediately reverse: needs full -40f, so -25f alone does not step
        assertNull(stepper.onRotaryDelta(-25f, t + 20L, current, pages.size))
        assertEquals(2, stepper.onRotaryDelta(-20f, t + 40L, current, pages.size))
    }

    @Test
    fun homeCrownPagerStepper_idlePauseClearsResidualAndThresholdClampsSafely() {
        val stepper = HomeCrownPagerStepper(stepThresholdPx = 40f, minStepIntervalMs = 95L, idleResetMs = 520L)
        assertNull(stepper.onRotaryDelta(32f, 1_000L, 2, 16))
        // After 700ms pause, previous 32f residual is cleared, so 15f does NOT accidentally flip
        assertNull(stepper.onRotaryDelta(15f, 1_700L, 2, 16))

        // Extreme reader thresholds clamp smoothly to responsive home detent bounds
        assertEquals(HomeCrownPagerStepper.MIN_STEP_THRESHOLD_PX, HomeCrownPagerStepper.resolveStepThreshold(10f), 0.01f)
        assertEquals(HomeCrownPagerStepper.MAX_STEP_THRESHOLD_PX, HomeCrownPagerStepper.resolveStepThreshold(3000f), 0.01f)
        assertEquals(42f, HomeCrownPagerStepper.resolveStepThreshold(60f), 0.01f)
    }

    @Test
    fun roundWatchHomeHorizontalSafeArea_fitsStrictlyInsideAllMainstreamRoundDials() {
        val roundDials = listOf(
            360 to 180,   // Huawei Watch 2 / TicWatch E (Android 7)
            390 to 195,   // Classic compact round
            416 to 208,   // Mid-size round
            454 to 227,   // Huawei Watch 3/4 / OPPO Watch X
            466 to 233,   // Huawei/Xiaomi/Samsung/Pixel 466x466
            480 to 240    // Large Ultra round
        )

        for ((px, dp) in roundDials) {
            val detected = WatchDeviceDetector.detectRaw(
                manufacturer = "HUAWEI",
                brand = "HUAWEI",
                model = "WATCH-$px",
                device = "watch_$px",
                systemIsRound = true,
                widthDp = dp,
                heightDp = dp,
                densityDpi = 320,
                widthPx = px,
                heightPx = px
            )
            for (marginMode in RoundMarginMode.entries) {
                val spec = RoundScreenGeometry.buildSpec(
                    detected = detected,
                    presetId = WatchBrandPreset.AUTO.id,
                    shapeOverrideId = ScreenShapeOverride.AUTO.id,
                    roundMarginModeId = marginMode.id
                )
                assertTrue("Expected isRound=true for $px", spec.isRound)
                // Top header bar sits strictly inside the top circular chord
                val headerInside = RoundScreenGeometry.isRectInsideCircle(
                    diameterDp = dp.toFloat(),
                    horizontalInsetDp = spec.homeHeaderHorizontalInsetDp.value,
                    topInsetDp = spec.homeHeaderTopDp.value + 3f,
                    bottomInsetDp = spec.homeHeaderTopDp.value + 3f
                )
                assertTrue("Home header must not clip on ${px}px (${marginMode.id})", headerInside)

                // Content viewport (reading card + 4 function rows) sits strictly inside the watch circle
                val contentTop = spec.homeHeaderTopDp.value + 18f
                val contentInside = RoundScreenGeometry.isRectInsideCircle(
                    diameterDp = dp.toFloat(),
                    horizontalInsetDp = spec.homeContentHorizontalDp.value,
                    topInsetDp = contentTop,
                    bottomInsetDp = spec.homeContentBottomDp.value
                )
                assertTrue(
                    "Home content box (${spec.homeContentHorizontalDp}, top=$contentTop, bottom=${spec.homeContentBottomDp}) must not clip on ${px}px (${marginMode.id})",
                    contentInside
                )
                // Ensure usable center card width stays generous (>= 116dp even on 360px small watches)
                val usableWidth = dp - spec.homeContentHorizontalDp.value * 2f
                assertTrue("Usable width $usableWidth too narrow on ${px}px", usableWidth >= 116f)
            }
        }
    }

    @Test
    fun bookPageTurnPhysics_computeUnderPageScaleMatchesEvaluateFrameAcrossAllDirectionsAndTiers() {
        val width = 466f
        val progressSamples = listOf(-0.25f, 0f, 0.25f, 0.5f, 0.75f, 1f, 1.35f)
        val directions = listOf(
            BookPageTurnDirection.NEXT,
            BookPageTurnDirection.PREV,
            BookPageTurnDirection.NONE
        )

        for (lowSpec in listOf(false, true)) {
            for (dir in directions) {
                for (rawProgress in progressSamples) {
                    val expected = BookPageTurnPhysics.evaluateFrame(
                        progress = rawProgress,
                        widthPx = width,
                        direction = dir,
                        lowSpec = lowSpec
                    ).underPageScale
                    val actual = BookPageTurnPhysics.computeUnderPageScale(
                        progress = rawProgress,
                        direction = dir,
                        lowSpec = lowSpec
                    )
                    assertEquals(
                        "computeUnderPageScale parity mismatch (dir=$dir, p=$rawProgress, lowSpec=$lowSpec)",
                        expected,
                        actual,
                        0.0001f
                    )
                    if (lowSpec || dir == BookPageTurnDirection.NONE) {
                        assertEquals(1f, actual, 0.0001f)
                    } else {
                        assertTrue("Scale must stay in [0.982f, 1f] (was $actual)", actual in 0.982f..1f)
                    }
                }
            }
        }
    }

    @Test
    fun bookPageTurnPhysics_zeroAllocPrimitivesMatchEvaluateFrameAndStaySubMillisecond() {
        val width = 466f
        val steps = 10_000
        val startNs = System.nanoTime()
        var checksum = 0f
        for (i in 0..steps) {
            val p = i.toFloat() / steps.toFloat()
            val dir = if (i % 2 == 0) BookPageTurnDirection.NEXT else BookPageTurnDirection.PREV
            val tx = BookPageTurnPhysics.computeTopTranslationX(p, width, dir)
            val foldX = BookPageTurnPhysics.computeFoldEdgeX(p, width, dir)
            val lip = BookPageTurnPhysics.computeCurlLipWidthPx(p, width, lowSpec = false)
            val shadow = BookPageTurnPhysics.computeCastShadowWidthPx(p, width, dir)
            val spine = BookPageTurnPhysics.computeSpineHighlightAlpha(p)
            val dim = BookPageTurnPhysics.computeUnderPageDimAlpha(p, dir)
            val scale = BookPageTurnPhysics.computeUnderPageScale(p, dir, lowSpec = false)
            checksum += tx + foldX + lip + shadow + spine + dim + scale
            if (i % 1000 == 0) {
                val frame = BookPageTurnPhysics.evaluateFrame(p, width, dir, lowSpec = false)
                assertEquals(frame.topPageTranslationX, tx, 0.01f)
                assertEquals(frame.foldEdgeX, foldX, 0.01f)
                assertEquals(frame.curlLipWidthPx, lip, 0.01f)
                assertEquals(frame.castShadowWidthPx, shadow, 0.01f)
                assertEquals(frame.spineHighlightAlpha, spine, 0.001f)
                assertEquals(frame.underPageDimAlpha, dim, 0.001f)
                assertEquals(frame.underPageScale, scale, 0.0001f)
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertTrue("Checksum finite: $checksum", checksum.isFinite())
        assertTrue("10,000 zero-alloc book-turn frame evaluations must stay ultra-fast (<50ms), was ${elapsedMs}ms", elapsedMs < 50.0)
    }

    @Test
    fun roundWatch360To480_bezelIndicatorToastOverlaysAndCrownBarNeverClip() {
        val roundDials = listOf(
            360 to 180,
            390 to 195,
            416 to 208,
            454 to 227,
            466 to 233,
            480 to 240
        )

        for ((px, dp) in roundDials) {
            val diameter = dp.toFloat()
            val detected = WatchDeviceDetector.detectRaw(
                manufacturer = "HUAWEI",
                brand = "HUAWEI",
                model = "WATCH-$px",
                device = "watch_$px",
                systemIsRound = true,
                widthDp = dp,
                heightDp = dp,
                densityDpi = 320,
                widthPx = px,
                heightPx = px
            )

            // 1. Curved bottom bezel dot/arc indicator bounds under maximum swipe stretch (13.5 deg)
            val indicator = RoundScreenGeometry.evaluateBottomBezelIndicatorBounds(
                diameterDp = diameter,
                pageCount = HomeHorizontalPage.entries.size
            )
            assertTrue(
                "Bezel indicator must stay strictly inside ${px}px circle (clearance=${indicator.outerRadialClearanceDp}dp)",
                indicator.fitsInsideCircle && indicator.outerRadialClearanceDp >= 5.0f
            )
            assertTrue(
                "Stretched active arc must stay inside 40dp Canvas strip on ${px}px (minTopY=${indicator.minCanvasTopYDp}dp)",
                indicator.fitsInsideCanvasStrip && indicator.minCanvasTopYDp >= 10.0f
            )

            for (marginMode in RoundMarginMode.entries) {
                val spec = RoundScreenGeometry.buildSpec(
                    detected = detected,
                    presetId = WatchBrandPreset.AUTO.id,
                    shapeOverrideId = ScreenShapeOverride.AUTO.id,
                    roundMarginModeId = marginMode.id
                )

                // 2. Non-overlap between Home Hub content bottom and curved bezel indicator peak
                val gapToContent = spec.homeContentBottomDp.value - indicator.highestPointFromBottomDp
                assertTrue(
                    "Home content bottom (${spec.homeContentBottomDp}) must clear bezel indicator peak (${indicator.highestPointFromBottomDp}dp) on ${px}px (${marginMode.id}), gap=${gapToContent}dp",
                    gapToContent >= 5.0f
                )

                // 3. Settled WatchToastBanner (top = listVerticalEdgeDp, horizontal = modalHorizontalDp) fits inside circle
                val toastInside = RoundScreenGeometry.isRectInsideCircle(
                    diameterDp = diameter,
                    horizontalInsetDp = spec.modalHorizontalDp.value,
                    topInsetDp = spec.listVerticalEdgeDp.value,
                    bottomInsetDp = spec.listVerticalEdgeDp.value
                )
                assertTrue(
                    "Settled WatchToastBanner must not clip on ${px}px (${marginMode.id})",
                    toastInside
                )

                // 4. Settled WatchOverlayEntrance modal card fits inside circle
                val modalInside = RoundScreenGeometry.isRectInsideCircle(
                    diameterDp = diameter,
                    horizontalInsetDp = spec.modalHorizontalDp.value,
                    topInsetDp = spec.modalVerticalDp.value,
                    bottomInsetDp = spec.modalVerticalDp.value
                )
                assertTrue(
                    "Settled WatchOverlayEntrance modal must not clip on ${px}px (${marginMode.id})",
                    modalInside
                )

                // 5. Reader CrownAngleProgressBar (just above bottom status bar, contracted by 0.6x readerHeaderInsetDp)
                val crownBarHInset = spec.readerHorizontalBaseDp.value + spec.readerHeaderInsetDp.value * 0.6f
                val crownBarBottomOffset = spec.readerBottomDp.value + 16f
                val crownBarInside = RoundScreenGeometry.isRectInsideCircle(
                    diameterDp = diameter,
                    horizontalInsetDp = crownBarHInset,
                    topInsetDp = crownBarBottomOffset,
                    bottomInsetDp = crownBarBottomOffset
                )
                assertTrue(
                    "CrownAngleProgressBar (hInset=${crownBarHInset}dp, bottom=${crownBarBottomOffset}dp) must not clip on ${px}px (${marginMode.id})",
                    crownBarInside
                )
            }
        }
    }

    @Test
    fun roundWatch360_sourceManagerHeaderAndPinnedSearchBarNeverClip() {
        val px = 360
        val dp = 180
        val diameter = dp.toFloat()
        val detected = WatchDeviceDetector.detectRaw(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            model = "WATCH-360",
            device = "watch_360",
            systemIsRound = true,
            widthDp = dp,
            heightDp = dp,
            densityDpi = 320,
            widthPx = px,
            heightPx = px
        )

        for (marginMode in RoundMarginMode.entries) {
            val spec = RoundScreenGeometry.buildSpec(
                detected = detected,
                presetId = WatchBrandPreset.AUTO.id,
                shapeOverrideId = ScreenShapeOverride.AUTO.id,
                roundMarginModeId = marginMode.id
            )
            // 1. Header row (padded by listHorizontalDp + listHeaderInsetDp) sits strictly inside 360px top chord
            val headerHInset = spec.listHorizontalDp.value + spec.listHeaderInsetDp.value
            val headerInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = diameter,
                horizontalInsetDp = headerHInset,
                topInsetDp = spec.listVerticalEdgeDp.value,
                bottomInsetDp = spec.listVerticalEdgeDp.value
            )
            assertTrue(
                "SourceManager header (hInset=${headerHInset}dp, top=${spec.listVerticalEdgeDp}) must not clip on 360px (${marginMode.id})",
                headerInside
            )

            // 2. Pinned search bar directly below header (top = listVerticalEdgeDp + 26dp header + 8dp spacing)
            val searchTopOffset = spec.listVerticalEdgeDp.value + 34f
            val searchInside = RoundScreenGeometry.isRectInsideCircle(
                diameterDp = diameter,
                horizontalInsetDp = spec.listHorizontalDp.value,
                topInsetDp = searchTopOffset,
                bottomInsetDp = searchTopOffset
            )
            assertTrue(
                "SourceManager pinned search bar (hInset=${spec.listHorizontalDp}, top=${searchTopOffset}dp) must not clip on 360px (${marginMode.id})",
                searchInside
            )

            // 3. Usable search box width stays roomy (>= 130dp on 360px) for full-width stacked actions & compact labels
            val usableSearchWidthDp = diameter - spec.listHorizontalDp.value * 2f
            assertTrue(
                "Usable pinned search width ${usableSearchWidthDp}dp too narrow on 360px (${marginMode.id})",
                usableSearchWidthDp >= 130f
            )
        }
    }
}
