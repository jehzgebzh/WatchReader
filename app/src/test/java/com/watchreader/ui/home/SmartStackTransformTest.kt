package com.watchreader.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartStackTransformTest {

    @Test
    fun `top-level tunable constants stay within spec bounds`() {
        assertEquals(1.0f, STACK_CENTER_SCALE, 1e-5f)
        assertTrue(STACK_EDGE_SCALE in 0.70f..0.75f)
        assertTrue(STACK_CARD_WIDTH_FRACTION in 0.80f..0.85f)
        assertEquals(1.0f, STACK_CENTER_ALPHA, 1e-5f)
        assertEquals(0.35f, STACK_EDGE_ALPHA, 1e-5f)
        assertTrue(STACK_MAX_ROTATE_X_DEG > 0f)
        assertTrue(STACK_SPACING_COMPRESSION_FACTOR in 0.01f..0.49f)
        assertTrue(STACK_CAMERA_DISTANCE > 0f)
        assertTrue(STACK_MAX_Z_INDEX > 0f)
        assertTrue(STACK_SNAP_DAMPING_RATIO in 0.5f..1.0f)
        assertTrue(STACK_SNAP_STIFFNESS > 0f)
    }

    @Test
    fun `calculateMaxOffsetPx computes half remaining height and clamps small inputs`() {
        val watchHeightsPx = listOf(390f, 466f, 496f)
        val cardHeightPx = 140f
        for (viewportHeight in watchHeightsPx) {
            val expected = (viewportHeight - cardHeightPx) / 2f
            assertEquals(expected, calculateMaxOffsetPx(viewportHeight, cardHeightPx), 1e-4f)
        }

        assertEquals(1f, calculateMaxOffsetPx(140f, 140f), 1e-5f)
        assertEquals(1f, calculateMaxOffsetPx(100f, 140f), 1e-5f)
        assertEquals(1f, calculateMaxOffsetPx(0f, 0f), 1e-5f)
        assertEquals(1f, calculateMaxOffsetPx(-50f, 100f), 1e-5f)
    }

    @Test
    fun `center item resolves to full scale full opacity zero tilt zero translation and max zIndex`() {
        val viewportCenterY = 233f
        val maxOffsetPx = 163f
        val center = calculateSmartStackTransform(
            itemCenterY = viewportCenterY,
            viewportCenterY = viewportCenterY,
            maxOffsetPx = maxOffsetPx
        )

        assertEquals(1.0f, center.scale, 1e-5f)
        assertEquals(1.0f, center.alpha, 1e-5f)
        assertEquals(0f, center.rotationX, 1e-5f)
        assertEquals(0f, center.translationY, 1e-5f)
        assertEquals(STACK_MAX_Z_INDEX, center.zIndex, 1e-5f)
        assertEquals(0f, center.normalizedOffset, 1e-5f)
        assertEquals(1.0f, center.spacingCompressionRatio, 1e-5f)
    }

    @Test
    fun `top and bottom edge items taper scale alpha tilt spacing and pull toward center`() {
        val viewportCenterY = 233f
        val maxOffsetPx = 163f
        val center = calculateSmartStackTransform(viewportCenterY, viewportCenterY, maxOffsetPx)
        val topEdge = calculateSmartStackTransform(viewportCenterY - maxOffsetPx, viewportCenterY, maxOffsetPx)
        val bottomEdge = calculateSmartStackTransform(viewportCenterY + maxOffsetPx, viewportCenterY, maxOffsetPx)

        for (edge in listOf(topEdge, bottomEdge)) {
            assertTrue(edge.scale in 0.70f..0.75f)
            assertEquals(STACK_EDGE_SCALE, edge.scale, 1e-5f)
            assertEquals(0.35f, edge.alpha, 1e-5f)
            assertTrue(edge.spacingCompressionRatio < 1.0f)
            assertTrue(edge.zIndex < center.zIndex)
            assertTrue(edge.zIndex > 0f)
        }

        // Opposite-sign rotationX: above center positive, below center negative
        assertTrue(topEdge.rotationX > 0f)
        assertTrue(bottomEdge.rotationX < 0f)
        assertEquals(-topEdge.rotationX, bottomEdge.rotationX, 1e-4f)

        // translationY pulls off-center cards inward toward viewport center
        assertTrue(topEdge.translationY > 0f)
        assertTrue(bottomEdge.translationY < 0f)
        assertEquals(-topEdge.translationY, bottomEdge.translationY, 1e-4f)
    }

    @Test
    fun `effective Y stays strictly monotonic across dense sweep from -2x to +2x maxOffset`() {
        val viewportCenterY = 240f
        val maxOffsetPx = 160f
        val steps = 80
        var prevEffectiveY = Float.NEGATIVE_INFINITY

        for (i in 0..steps) {
            val offset = -2f * maxOffsetPx + (4f * maxOffsetPx * i / steps.toFloat())
            val itemCenterY = viewportCenterY + offset
            val transform = calculateSmartStackTransform(itemCenterY, viewportCenterY, maxOffsetPx)
            val effectiveY = itemCenterY + transform.translationY
            assertTrue(
                "Expected strictly increasing effectiveY at step $i ($effectiveY > $prevEffectiveY)",
                effectiveY > prevEffectiveY
            )
            prevEffectiveY = effectiveY
        }
    }

    @Test
    fun `unclamped zIndex strictly decreases as distance grows even beyond maxOffsetPx`() {
        val viewportCenterY = 200f
        val maxOffsetPx = 120f
        val distances = listOf(0f, 30f, 60f, 120f, 160f, 240f, 480f)

        var prevZ = Float.POSITIVE_INFINITY
        for (d in distances) {
            val above = calculateSmartStackTransform(viewportCenterY - d, viewportCenterY, maxOffsetPx)
            val below = calculateSmartStackTransform(viewportCenterY + d, viewportCenterY, maxOffsetPx)
            assertEquals(above.zIndex, below.zIndex, 1e-5f)
            assertTrue("Expected zIndex > 0 at distance $d", above.zIndex > 0f)
            assertTrue("Expected strictly decreasing zIndex at distance $d", above.zIndex < prevZ)
            prevZ = above.zIndex
        }
    }

    @Test
    fun `zero and negative maxOffsetPx do not produce NaN or division by zero`() {
        val viewportCenterY = 200f
        for (badMax in listOf(0f, -1f, -100f)) {
            for (itemY in listOf(100f, 200f, 300f)) {
                val t = calculateSmartStackTransform(itemY, viewportCenterY, badMax)
                assertFalse(t.scale.isNaN())
                assertFalse(t.alpha.isNaN())
                assertFalse(t.rotationX.isNaN())
                assertFalse(t.translationY.isNaN())
                assertFalse(t.zIndex.isNaN())
                assertFalse(t.normalizedOffset.isNaN())
                assertFalse(t.spacingCompressionRatio.isNaN())
                assertTrue(t.zIndex.isFinite() && t.zIndex > 0f)
            }
        }
    }

    @Test
    fun `calculateVerticalPaddingForCentering preserves header safe area and centers cards`() {
        val cardHeightDp = 70f
        val toolBarHeightDp = 30f
        val itemSpacingDp = 6f
        val headerSafeHeightDp = 30f

        for (viewportHeightDp in listOf(195f, 233f, 248f)) {
            val (topPaddingDp, bottomPaddingDp) = calculateVerticalPaddingForCentering(
                viewportHeightDp = viewportHeightDp,
                cardHeightDp = cardHeightDp,
                toolBarHeightDp = toolBarHeightDp,
                itemSpacingDp = itemSpacingDp,
                headerSafeHeightDp = headerSafeHeightDp
            )

            assertTrue(
                "topPaddingDp ($topPaddingDp) must be >= headerSafeHeightDp ($headerSafeHeightDp) on ${viewportHeightDp}dp",
                topPaddingDp >= headerSafeHeightDp
            )
            assertTrue(
                "bottomPaddingDp ($bottomPaddingDp) must allow centering last card on ${viewportHeightDp}dp",
                bottomPaddingDp >= (viewportHeightDp / 2f - cardHeightDp / 2f)
            )

            if (viewportHeightDp >= 233f) {
                val book0CenterDp = topPaddingDp + toolBarHeightDp + itemSpacingDp + cardHeightDp / 2f
                assertEquals(viewportHeightDp / 2f, book0CenterDp, 1e-4f)
            }
        }
    }

    @Test
    fun `findNearestCenterBookIndex handles empty list and positive or negative offsets`() {
        assertNull(findNearestCenterBookIndex(emptyList(), viewportCenterY = 233f))

        assertEquals(
            1,
            findNearestCenterBookIndex(listOf(1 to 210f), viewportCenterY = 233f)
        )

        val offsets = listOf(
            1 to 80f,    // -153f from center
            2 to 228f,   // -5f from center (nearest)
            3 to 245f,   // +12f from center
            4 to 410f    // +177f from center
        )
        assertEquals(2, findNearestCenterBookIndex(offsets, viewportCenterY = 233f))

        val negativeSpaceOffsets = listOf(
            1 to -50f,
            2 to -12f,
            3 to 30f
        )
        assertEquals(2, findNearestCenterBookIndex(negativeSpaceOffsets, viewportCenterY = -10f))
    }

    @Test
    fun `computeCurvedIndicatorDots maps book counts and clamps out of bounds indices`() {
        assertEquals(CurvedIndicatorState(dotCount = 1, activeDotIndex = 0), computeCurvedIndicatorDots(0, 0))
        assertEquals(CurvedIndicatorState(dotCount = 1, activeDotIndex = 0), computeCurvedIndicatorDots(1, 0))

        // 5 books -> exact 1:1 dots
        assertEquals(CurvedIndicatorState(5, 0), computeCurvedIndicatorDots(5, 0))
        assertEquals(CurvedIndicatorState(5, 2), computeCurvedIndicatorDots(5, 2))
        assertEquals(CurvedIndicatorState(5, 4), computeCurvedIndicatorDots(5, 4))

        // 9 books -> exact 1:1 dots up to default maxDots = 9
        assertEquals(CurvedIndicatorState(9, 0), computeCurvedIndicatorDots(9, 0))
        assertEquals(CurvedIndicatorState(9, 4), computeCurvedIndicatorDots(9, 4))
        assertEquals(CurvedIndicatorState(9, 8), computeCurvedIndicatorDots(9, 8))

        // 20 books -> proportionally compressed into 9 dots
        val start20 = computeCurvedIndicatorDots(20, 0)
        val mid20 = computeCurvedIndicatorDots(20, 10)
        val end20 = computeCurvedIndicatorDots(20, 19)
        assertEquals(CurvedIndicatorState(9, 0), start20)
        assertTrue(mid20.dotCount == 9 && mid20.activeDotIndex in 3..5)
        assertEquals(CurvedIndicatorState(9, 8), end20)

        // Out-of-bounds safety
        assertEquals(CurvedIndicatorState(5, 0), computeCurvedIndicatorDots(5, -3))
        assertEquals(CurvedIndicatorState(5, 4), computeCurvedIndicatorDots(5, 999))
        assertEquals(CurvedIndicatorState(9, 0), computeCurvedIndicatorDots(20, -1))
        assertEquals(CurvedIndicatorState(9, 8), computeCurvedIndicatorDots(20, 50))
        assertEquals(CurvedIndicatorState(1, 0), computeCurvedIndicatorDots(5, 2, maxDots = 1))
        assertEquals(CurvedIndicatorState(1, 0), computeCurvedIndicatorDots(-4, 0))
    }

    @Test
    fun `beyond maxOffsetPx clamps visual style while preserving symmetry and positive zero at center`() {
        val viewportCenterY = 248f
        val maxOffsetPx = 178f
        val center = calculateSmartStackTransform(viewportCenterY, viewportCenterY, maxOffsetPx)
        assertEquals(0, java.lang.Float.floatToRawIntBits(center.rotationX))
        assertEquals(0, java.lang.Float.floatToRawIntBits(center.translationY))

        val farAbove = calculateSmartStackTransform(viewportCenterY - 2f * maxOffsetPx, viewportCenterY, maxOffsetPx)
        val farBelow = calculateSmartStackTransform(viewportCenterY + 2f * maxOffsetPx, viewportCenterY, maxOffsetPx)

        assertEquals(STACK_EDGE_SCALE, farAbove.scale, 1e-5f)
        assertEquals(STACK_EDGE_SCALE, farBelow.scale, 1e-5f)
        assertEquals(STACK_EDGE_ALPHA, farAbove.alpha, 1e-5f)
        assertEquals(STACK_EDGE_ALPHA, farBelow.alpha, 1e-5f)
        assertEquals(STACK_MAX_ROTATE_X_DEG, farAbove.rotationX, 1e-5f)
        assertEquals(-STACK_MAX_ROTATE_X_DEG, farBelow.rotationX, 1e-5f)
        assertEquals(1f - STACK_SPACING_COMPRESSION_FACTOR, farAbove.spacingCompressionRatio, 1e-5f)
        assertEquals(farAbove.zIndex, farBelow.zIndex, 1e-5f)
        assertEquals(2f * maxOffsetPx * STACK_SPACING_COMPRESSION_FACTOR, farAbove.translationY, 1e-4f)
        assertEquals(-farAbove.translationY, farBelow.translationY, 1e-4f)
    }

    @Test
    fun `vertical padding clamps top to header safe height on compact watches and bottom to 64dp floor`() {
        val (top195, bottom195) = calculateVerticalPaddingForCentering(
            viewportHeightDp = 195f,
            cardHeightDp = 70f,
            toolBarHeightDp = 30f,
            itemSpacingDp = 6f,
            headerSafeHeightDp = 30f
        )
        assertEquals(30f, top195, 1e-5f)
        assertEquals(64f, bottom195, 1e-5f)
        val book0Top195 = top195 + 30f + 6f
        assertTrue(book0Top195 >= 66f)

        val (top120, bottom120) = calculateVerticalPaddingForCentering(
            viewportHeightDp = 120f,
            cardHeightDp = 70f,
            toolBarHeightDp = 30f,
            itemSpacingDp = 6f,
            headerSafeHeightDp = 30f
        )
        assertEquals(30f, top120, 1e-5f)
        assertEquals(64f, bottom120, 1e-5f)
    }

    @Test
    fun `nearest center tie-breaking and large-list indicator progression stay deterministic and monotonic`() {
        assertEquals(1, findNearestCenterBookIndex(listOf(1 to 180f, 2 to 220f), viewportCenterY = 200f))

        var prevDot = -1
        for (i in 0 until 20) {
            val state = computeCurvedIndicatorDots(totalBooks = 20, activeBookIndex = i, maxDots = 9)
            assertEquals(9, state.dotCount)
            assertTrue(state.activeDotIndex in 0..8)
            assertTrue("Indicator dot regressed at index $i", state.activeDotIndex >= prevDot)
            prevDot = state.activeDotIndex
        }
        assertEquals(CurvedIndicatorState(2, 0), computeCurvedIndicatorDots(10, 0, maxDots = 2))
        assertEquals(CurvedIndicatorState(2, 1), computeCurvedIndicatorDots(10, 9, maxDots = 2))
    }
}
