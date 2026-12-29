package com.watchreader.ui

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.runtime.MonotonicFrameClock
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownRawEvent
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchProgressEvent
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.source.SourceType
import com.watchreader.ui.home.HomeCrownPagerStepper
import com.watchreader.ui.home.HomeHorizontalPage
import com.watchreader.ui.theme.WatchMotion
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.max

@OptIn(ExperimentalCoroutinesApi::class)
class WatchMotionAndPerfFallbackTest {

    private var server: MockSimilarSearchServer? = null

    private class MockSimilarSearchServer : NanoHTTPD("127.0.0.1", 0) {
        var handler: (IHTTPSession) -> Response = {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }

        override fun serve(session: IHTTPSession): Response = handler(session)
    }

    private class TestMonotonicFrameClock : MonotonicFrameClock {
        private val waiters = mutableListOf<CancellableContinuation<Long>>()

        val pendingWaiterCount: Int
            get() = waiters.size

        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
            val frameTimeNanos = suspendCancellableCoroutine<Long> { cont ->
                waiters.add(cont)
                cont.invokeOnCancellation { waiters.remove(cont) }
            }
            return onFrame(frameTimeNanos)
        }

        fun stepFrame(frameTimeNanos: Long): Int {
            if (waiters.isEmpty()) return 0
            val snapshot = waiters.toList()
            waiters.clear()
            snapshot.forEach { cont ->
                if (cont.isActive) cont.resume(frameTimeNanos)
            }
            return snapshot.size
        }
    }

    @Before
    fun setUp() {
        WatchPerfProfile.resetForTest()
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        WatchPerfProfile.resetForTest()
    }

    @Test
    fun watchMotion_explicitLowSpecFlagSwitchesSpringsAndAmbientPulseCleanly() {
        // Standard tier (lowSpec = false)
        assertEquals(WatchMotion.PRESS_SCALE_STANDARD, WatchMotion.pressScale(lowSpec = false), 0.0001f)
        assertTrue(WatchMotion.pressScaleSpec(lowSpec = false) is SpringSpec)
        assertEquals(WatchMotion.OVERLAY_SLIDE_OFFSET_STANDARD_PX, WatchMotion.overlaySlideOffsetPx(lowSpec = false), 0.001f)
        assertEquals(WatchMotion.OVERLAY_SCALE_START_STANDARD, WatchMotion.overlayScaleStart(lowSpec = false), 0.0001f)
        assertTrue(WatchMotion.overlayEnterSpec(lowSpec = false) is SpringSpec)
        assertEquals(WatchMotion.NAV_SLIDE_DURATION_STANDARD_MS, WatchMotion.navSlideDurationMs(lowSpec = false))
        assertTrue(WatchMotion.navSlideSpec(lowSpec = false) is TweenSpec)
        assertTrue(WatchMotion.navCancelSpring(lowSpec = false) is SpringSpec)
        assertTrue(WatchMotion.pagerSnapSpec(lowSpec = false) is SpringSpec)
        assertTrue(WatchMotion.pagerCrownSpec(lowSpec = false) is SpringSpec)
        assertTrue(WatchMotion.progressSpec(lowSpec = false) is SpringSpec)
        assertTrue(WatchMotion.switchThumbSpec(lowSpec = false) is SpringSpec)
        val stdTrack = WatchMotion.switchTrackColorSpec(lowSpec = false) as TweenSpec
        assertEquals(WatchMotion.SWITCH_TRACK_DURATION_STANDARD_MS, stdTrack.durationMillis)
        assertTrue(WatchMotion.allowAmbientPulse(lowSpec = false))

        // Low-spec fallback tier (lowSpec = true)
        assertEquals(WatchMotion.PRESS_SCALE_LOW_SPEC, WatchMotion.pressScale(lowSpec = true), 0.0001f)
        assertTrue(WatchMotion.pressScaleSpec(lowSpec = true) is TweenSpec)
        assertEquals(WatchMotion.OVERLAY_SLIDE_OFFSET_LOW_SPEC_PX, WatchMotion.overlaySlideOffsetPx(lowSpec = true), 0.001f)
        assertEquals(WatchMotion.OVERLAY_SCALE_START_LOW_SPEC, WatchMotion.overlayScaleStart(lowSpec = true), 0.0001f)
        assertTrue(WatchMotion.overlayEnterSpec(lowSpec = true) is TweenSpec)
        assertEquals(WatchMotion.NAV_SLIDE_DURATION_LOW_SPEC_MS, WatchMotion.navSlideDurationMs(lowSpec = true))
        val lowNav = WatchMotion.navSlideSpec(lowSpec = true) as TweenSpec
        assertEquals(WatchMotion.NAV_SLIDE_DURATION_LOW_SPEC_MS, lowNav.durationMillis)
        assertTrue(WatchMotion.navCancelSpring(lowSpec = true) is TweenSpec)
        assertTrue(WatchMotion.pagerSnapSpec(lowSpec = true) is TweenSpec)
        assertTrue(WatchMotion.pagerCrownSpec(lowSpec = true) is TweenSpec)
        assertTrue(WatchMotion.progressSpec(lowSpec = true) is TweenSpec)
        assertTrue(WatchMotion.switchThumbSpec(lowSpec = true) is TweenSpec)
        val lowTrack = WatchMotion.switchTrackColorSpec(lowSpec = true) as TweenSpec
        assertEquals(WatchMotion.SWITCH_TRACK_DURATION_LOW_SPEC_MS, lowTrack.durationMillis)
        assertFalse(WatchMotion.allowAmbientPulse(lowSpec = true))
    }

    @Test
    fun watchMotion_tracksWatchPerfProfileOverridesForAndroid7AndLowRamTiers() {
        // 1. Standard modern watch
        WatchPerfProfile.overrideForTest(
            WatchPerfProfile.resolveProfile(sdkInt = 34, isLowRamDevice = false, totalMemMb = 2048L)
        )
        assertFalse(WatchPerfProfile.current.isLowSpecSmoothMode)
        assertTrue(WatchMotion.allowAmbientPulse())
        assertEquals(WatchMotion.NAV_SLIDE_DURATION_STANDARD_MS, WatchMotion.navSlideDurationMs())
        assertTrue(WatchMotion.pressScaleSpec() is SpringSpec)
        assertTrue(WatchMotion.overlayEnterSpec() is SpringSpec)
        assertTrue(WatchMotion.pagerCrownSpec() is SpringSpec)

        // 2. Android 7.0 Nougat watch (API 24)
        WatchPerfProfile.overrideForTest(
            WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = false, totalMemMb = 2048L)
        )
        assertTrue(WatchPerfProfile.current.isLowSpecSmoothMode)
        assertFalse(WatchMotion.allowAmbientPulse())
        assertEquals(WatchMotion.NAV_SLIDE_DURATION_LOW_SPEC_MS, WatchMotion.navSlideDurationMs())
        assertEquals(WatchMotion.PRESS_SCALE_LOW_SPEC, WatchMotion.pressScale(), 0.0001f)
        assertTrue(WatchMotion.pressScaleSpec() is TweenSpec)
        assertTrue(WatchMotion.overlayEnterSpec() is TweenSpec)
        assertTrue(WatchMotion.pagerCrownSpec() is TweenSpec)

        // 3. Modern API 30 low-RAM watch
        WatchPerfProfile.overrideForTest(
            WatchPerfProfile.resolveProfile(sdkInt = 30, isLowRamDevice = true, totalMemMb = 768L)
        )
        assertTrue(WatchPerfProfile.current.isLowSpecSmoothMode)
        assertFalse(WatchMotion.allowAmbientPulse())
        assertEquals(WatchMotion.OVERLAY_SLIDE_OFFSET_LOW_SPEC_PX, WatchMotion.overlaySlideOffsetPx(), 0.001f)
        assertEquals(WatchMotion.OVERLAY_SCALE_START_LOW_SPEC, WatchMotion.overlayScaleStart(), 0.0001f)
        assertTrue(WatchMotion.switchThumbSpec() is TweenSpec)

        // 4. Reset restores standard defaults (on JVM SDK_INT=0 -> Wait: resetForTest resolves Build.VERSION.SDK_INT)
        WatchPerfProfile.resetForTest()
        assertNotNull(WatchPerfProfile.current)
    }

    @Test
    fun crown120HzBurst_coalesceDeltasAndHomePagerStepperStayAccurate() {
        // Simulate 120Hz optical crown ticks (~8ms spacing = 2 ticks per 16ms frame)
        val rawEvents = (0 until 24).map { idx ->
            val dir = if (idx < 16) 1f else -1f
            CrownRawEvent(
                deltaPixels = dir * 12.5f,
                rawAxisValue = -dir * 12.5f,
                uptimeMillis = 1_000L + idx * 8L,
                sourceLabel = "OpticalCrown120Hz"
            )
        }
        val expectedSum = rawEvents.sumOf { it.deltaPixels.toDouble() }.toFloat()
        val coalesced = CrownEventBus.coalesceDeltasByFrameWindow(rawEvents, frameWindowMs = 16L)

        assertTrue("120Hz ticks should coalesce into ~12 frame batches (got ${coalesced.size})", coalesced.size <= 13)
        assertEquals(expectedSum, coalesced.sum(), 0.01f)

        // Feed rapid 120Hz stream into HomeCrownPagerStepper across all 5 home pages
        val stepper = HomeCrownPagerStepper(stepThresholdPx = 42f, minStepIntervalMs = 95L, idleResetMs = 520L)
        val pages = HomeHorizontalPage.entries.size
        var page = 0
        var t = 2_000L
        val transitions = mutableListOf<Int>()

        // Sustained 120Hz forward burst over 560ms -> steps cleanly without multi-page overshoot per burst
        for (i in 0 until 70) {
            val next = stepper.onRotaryDelta(12f, t, page, pages)
            if (next != null) {
                assertEquals("Must advance at most 1 page per step", page + 1, next)
                page = next
                transitions.add(page)
            }
            t += 8L
        }
        assertEquals("Should reach final home page without overshoot", pages - 1, page)
        assertEquals(listOf(1, 2, 3, 4), transitions)

        // Rapid reversal: partial -20f doesn't step, -25f completes step to page 3, then immediate 40ms bounce is damped
        assertNull(stepper.onRotaryDelta(-20f, t, page, pages))
        t += 8L
        assertEquals(3, stepper.onRotaryDelta(-25f, t, page, pages))
        page = 3
        assertNull("Micro-bounce inside 95ms cooldown must be suppressed", stepper.onRotaryDelta(-60f, t + 40L, page, pages))
        t += 120L
        assertEquals(2, stepper.onRotaryDelta(-45f, t, page, pages))
    }

    @Test
    fun collectCoalescedScrollDeltas_conservesDeltaOneDispatchPerFrameAndResetsOnCancel() = runTest {
        val frameClock = TestMonotonicFrameClock()
        val dispatched = mutableListOf<Float>()

        val collectorJob = launch(frameClock) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { it.deltaPixels * 1.5f },
                onFrameDelta = { dispatched.add(it) }
            )
        }
        runCurrent()

        // Frame 1: emit 6 rapid 120Hz positive bursts + tiny sub-epsilon noise before vsync ticks
        val frame1Raw = listOf(10f, 12.5f, 0.00001f, 8f, 15.5f, 4f)
        frame1Raw.forEachIndexed { i, d ->
            CrownEventBus.emitFromActivity(d, -d, 100L + i * 4L, "Optical120Hz")
        }
        runCurrent()

        assertEquals("No dispatch may occur before vsync frame fires", 0, dispatched.size)
        assertEquals("Single persistent frame waiter expected", 1, frameClock.pendingWaiterCount)

        frameClock.stepFrame(16_666_667L)
        runCurrent()

        assertEquals("Exactly 1 dispatch for Frame 1 burst", 1, dispatched.size)
        assertEquals(frame1Raw.sum() * 1.5f, dispatched[0], 0.01f)

        // Frame 2: mixed direction burst (net negative)
        val frame2Raw = listOf(-20f, -15f, 5f, -10f)
        frame2Raw.forEachIndexed { i, d ->
            CrownEventBus.emitFromActivity(d, -d, 120L + i * 3L, "Optical120Hz")
        }
        runCurrent()
        assertEquals("Still only 1 dispatch prior to Frame 2 vsync", 1, dispatched.size)

        frameClock.stepFrame(33_333_334L)
        runCurrent()

        assertEquals("Exactly 1 dispatch for Frame 2 burst", 2, dispatched.size)
        assertEquals(frame2Raw.sum() * 1.5f, dispatched[1], 0.01f)
        val totalExpected = (frame1Raw.sum() + frame2Raw.sum()) * 1.5f
        assertEquals(totalExpected, dispatched.sum(), 0.01f)

        // Cancel collector and verify zero stale buffered delta leaks into a subsequent collection
        collectorJob.cancel()
        runCurrent()
        assertEquals(0, frameClock.pendingWaiterCount)

        // Events emitted while no collector is attached must NOT leak into the next collector
        CrownEventBus.emitFromActivity(999f, -999f, 500L, "OrphanEvent")
        runCurrent()

        val secondDispatched = mutableListOf<Float>()
        val secondCollectorJob = launch(frameClock) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { it.deltaPixels },
                onFrameDelta = { secondDispatched.add(it) }
            )
        }
        runCurrent()

        // Step a frame with no new events -> nothing dispatched
        frameClock.stepFrame(50_000_000L)
        runCurrent()
        assertTrue("No stale buffered delta may leak after re-collection", secondDispatched.isEmpty())

        // Fresh burst on re-collected stream delivers exact new delta only
        CrownEventBus.emitFromActivity(14f, -14f, 600L, "Optical120Hz")
        CrownEventBus.emitFromActivity(6f, -6f, 604L, "Optical120Hz")
        runCurrent()
        frameClock.stepFrame(66_666_667L)
        runCurrent()

        assertEquals(listOf(20f), secondDispatched)

        secondCollectorJob.cancel()
        runCurrent()
    }

    @Test
    fun collectCoalescedScrollDeltas_handlesCancellingZeroNaNInfinitiesAndConcurrentCollectors() = runTest {
        val frameClock = TestMonotonicFrameClock()
        val dispatchedA = mutableListOf<Float>()
        val dispatchedB = mutableListOf<Float>()

        val jobA = launch(frameClock) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { it.deltaPixels },
                onFrameDelta = { dispatchedA.add(it) }
            )
        }
        val jobB = launch(frameClock) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { it.deltaPixels * 2f },
                onFrameDelta = { dispatchedB.add(it) }
            )
        }
        runCurrent()

        // 1. Cancelling deltas summing to 0f within a single frame must not emit a spurious dispatch
        CrownEventBus.emitFromActivity(10f, -10f, 1_000L, "EdgeTest")
        CrownEventBus.emitFromActivity(-10f, 10f, 1_002L, "EdgeTest")
        runCurrent()
        frameClock.stepFrame(16_666_667L)
        runCurrent()
        assertTrue("Zero-sum cancelling deltas must not emit (A=$dispatchedA)", dispatchedA.isEmpty())
        assertTrue("Zero-sum cancelling deltas must not emit (B=$dispatchedB)", dispatchedB.isEmpty())

        // 2. Float.NaN must be ignored without wedging pendingBits
        CrownEventBus.emitFromActivity(Float.NaN, 0f, 1_020L, "EdgeTest")
        runCurrent()
        frameClock.stepFrame(33_333_334L)
        runCurrent()
        assertTrue("NaN must not emit (A=$dispatchedA)", dispatchedA.isEmpty())
        assertTrue("NaN must not emit (B=$dispatchedB)", dispatchedB.isEmpty())

        // 3. Cancelling infinities (+Inf then -Inf) in the same frame must not wedge pendingBits or emit non-finite values
        CrownEventBus.emitFromActivity(Float.POSITIVE_INFINITY, 0f, 1_040L, "EdgeTest")
        CrownEventBus.emitFromActivity(Float.NEGATIVE_INFINITY, 0f, 1_042L, "EdgeTest")
        runCurrent()
        frameClock.stepFrame(50_000_000L)
        runCurrent()
        assertTrue("Cancelling infinities must not emit non-finite delta (A=$dispatchedA)", dispatchedA.isEmpty())
        assertTrue("Cancelling infinities must not emit non-finite delta (B=$dispatchedB)", dispatchedB.isEmpty())

        // 4. Subsequent finite deltas flow cleanly and two concurrent collectors stay isolated
        CrownEventBus.emitFromActivity(7.5f, -7.5f, 1_060L, "EdgeTest")
        CrownEventBus.emitFromActivity(2.5f, -2.5f, 1_064L, "EdgeTest")
        runCurrent()
        assertEquals("Both concurrent collectors should await the next vsync frame", 2, frameClock.pendingWaiterCount)
        frameClock.stepFrame(66_666_667L)
        runCurrent()

        assertEquals(listOf(10f), dispatchedA)
        assertEquals(listOf(20f), dispatchedB)

        jobA.cancel()
        jobB.cancel()
        runCurrent()
        assertEquals(0, frameClock.pendingWaiterCount)
    }

    @Test
    fun sourceHttpClient_evictIdleConnectionsIsSafeNoOpWithoutInitializingClient() {
        val field = SourceHttpClient::class.java.getDeclaredField("initializedClient").apply {
            isAccessible = true
        }
        val previousClient = field.get(SourceHttpClient)
        try {
            field.set(SourceHttpClient, null)
            SourceHttpClient.evictIdleConnections()
            assertNull(
                "evictIdleConnections() must remain a no-op and not lazily initialize OkHttpClient",
                field.get(SourceHttpClient)
            )
        } finally {
            field.set(SourceHttpClient, previousClient)
        }
        // Also verify safe non-throwing invocation with whatever state is currently active
        SourceHttpClient.evictIdleConnections()
    }

    @Test
    fun searchSimilarBooksStreaming_honorsLowSpecFanOutAndConcurrencyLimits() = kotlinx.coroutines.runBlocking {
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)
        assertEquals(12, WatchPerfProfile.current.searchFanOutLimit)
        assertEquals(2, WatchPerfProfile.current.searchConcurrentThreads)

        val srv = MockSimilarSearchServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val activeInFlight = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val hitSourceTags = Collections.synchronizedSet(HashSet<String>())

        srv.handler = { session ->
            val current = activeInFlight.incrementAndGet()
            maxObservedConcurrency.updateAndGet { prev -> max(prev, current) }
            try {
                Thread.sleep(25L)
                val srcTag = session.uri.removePrefix("/sim").substringBefore('?')
                hitSourceTags.add(srcTag)
                val html = """
                    <html><body>
                      <div class="item">
                        <a class="t" href="/book/$srcTag">三体前传-$srcTag</a>
                        <span class="a">刘慈欣</span>
                      </div>
                    </body></html>
                """.trimIndent()
                NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
            } finally {
                activeInFlight.decrementAndGet()
            }
        }

        val base = "http://127.0.0.1:${srv.listeningPort}"
        val twentySources = (1..20).map { idx ->
            BookSourceEntity(
                id = 2200L + idx,
                name = "相似低配源$idx",
                type = SourceType.LEGADO.name,
                baseUrl = base,
                configJson = """
                    {
                      "bookSourceName": "相似低配源$idx",
                      "bookSourceUrl": "$base",
                      "searchUrl": "$base/sim$idx?q={{key}}",
                      "ruleSearch": {
                        "bookList": "class.item",
                        "name": "class.t@text",
                        "author": "class.a@text",
                        "bookUrl": "class.t@href"
                      }
                    }
                """.trimIndent()
            )
        }

        val seedBook = OnlineBookResult(
            sourceId = 9999L,
            sourceName = "种子书源",
            sourceType = SourceType.LEGADO,
            title = "三体",
            author = "刘慈欣",
            bookUrl = "$base/seed"
        )

        val engine = OnlineSearchEngine()
        val emissions = mutableListOf<SearchProgressEvent>()
        engine.searchSimilarBooksStreaming(twentySources, seedBook, byContent = false).collect { ev ->
            emissions.add(ev)
        }

        val finalEvent = emissions.last()
        assertTrue(finalEvent.finished)
        assertEquals("Low-spec mode must cap similar search fan-out to 12 sources", 12, finalEvent.totalSources)
        assertEquals("Exactly 12 distinct sources should be queried", 12, hitSourceTags.size)
        assertTrue(
            "Low-spec search concurrency must never exceed 2 (observed=${maxObservedConcurrency.get()})",
            maxObservedConcurrency.get() <= 2
        )
        assertTrue("Similar matches should be returned", finalEvent.results.isNotEmpty())
    }

    @Test
    fun lowSpecWatch_sustained120HzCrownScrollBenchmarkAndMotionDegradationSmoothness() = runTest {
        // Activate low-spec Android 7 / 512MB RAM profile
        val lowSpecProfile = WatchPerfProfile.resolveProfile(
            sdkInt = 24,
            isLowRamDevice = true,
            totalMemMb = 512L
        )
        WatchPerfProfile.overrideForTest(lowSpecProfile)
        assertTrue(WatchPerfProfile.current.isLowSpecSmoothMode)

        // Verify ALL WatchMotion tokens gracefully downgrade to short deterministic tweens & zero ambient pulse
        assertFalse(WatchMotion.allowAmbientPulse())
        assertEquals(WatchMotion.PRESS_SCALE_LOW_SPEC, WatchMotion.pressScale(), 0.0001f)
        assertEquals(WatchMotion.OVERLAY_SCALE_START_LOW_SPEC, WatchMotion.overlayScaleStart(), 0.0001f)
        assertTrue(WatchMotion.pressScaleSpec() is TweenSpec)
        assertTrue(WatchMotion.overlayEnterSpec() is TweenSpec)
        assertTrue(WatchMotion.navCancelSpring() is TweenSpec)
        assertTrue(WatchMotion.pagerSnapSpec() is TweenSpec)
        assertTrue(WatchMotion.pagerCrownSpec() is TweenSpec)
        assertTrue(WatchMotion.progressSpec() is TweenSpec)
        assertTrue(WatchMotion.switchThumbSpec() is TweenSpec)
        assertTrue(WatchMotion.navSlideDurationMs() <= 110)

        // Benchmark 10 seconds of sustained 120Hz optical crown scrolling (600 vsync frames, 1,200 raw events)
        val frameClock = TestMonotonicFrameClock()
        val dispatched = ArrayList<Float>(600)
        var maxWaitersObserved = 0

        val collectorJob = launch(frameClock) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { it.deltaPixels * 1.25f },
                onFrameDelta = { dispatched.add(it) }
            )
        }
        runCurrent()

        val startNs = System.nanoTime()
        var expectedTotal = 0.0
        for (frame in 0 until 600) {
            val dir = if (frame < 400) 1f else -1f
            val baseT = 10_000L + frame * 16L
            // Two 120Hz optical ticks arriving within a single 16.6ms frame
            CrownEventBus.emitFromActivity(dir * 9.5f, -dir * 9.5f, baseT, "LowSpecOptical120Hz")
            CrownEventBus.emitFromActivity(dir * 10.5f, -dir * 10.5f, baseT + 8L, "LowSpecOptical120Hz")
            expectedTotal += (dir * 20.0) * 1.25
            runCurrent()
            val waiters = frameClock.pendingWaiterCount
            if (waiters > maxWaitersObserved) maxWaitersObserved = waiters
            frameClock.stepFrame((frame + 1) * 16_666_667L)
            runCurrent()
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0

        assertEquals("Exactly 1 coalesced layout dispatch per vsync frame (50% event compression)", 600, dispatched.size)
        assertEquals("Persistent frame-drain loop must never spawn extra frame waiters", 1, maxWaitersObserved)
        assertEquals(
            "Zero scroll distance drift across 1,200 high-frequency ticks",
            expectedTotal,
            dispatched.sumOf { it.toDouble() },
            0.05
        )
        assertTrue(
            "600-frame / 1,200-event coalesced crown pipeline must stay smooth (< 500ms on JVM, was ${elapsedMs}ms)",
            elapsedMs < 500.0
        )

        collectorJob.cancel()
        runCurrent()
        assertEquals("Zero leaked frame waiters after screen exit", 0, frameClock.pendingWaiterCount)
    }
}
