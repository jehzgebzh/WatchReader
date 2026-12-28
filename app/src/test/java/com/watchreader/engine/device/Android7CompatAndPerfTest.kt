package com.watchreader.engine.device

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.repo.ChapterRescueBus
import com.watchreader.data.repo.RescuedChapterEvent
import com.watchreader.ui.navigation.WatchBackStackEntry
import com.watchreader.ui.reader.ReaderUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownPageAction
import com.watchreader.engine.crown.CrownRawEvent
import com.watchreader.engine.crown.CrownTurnAccumulator
import com.watchreader.engine.crown.CrownTurnConfig
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SearchProgressEvent
import com.watchreader.engine.source.SourceType
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.update.ApkInstallerHelper.InstallStrategy
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Android7CompatAndPerfTest {

    private var server: MockBenchServer? = null

    private class MockBenchServer : NanoHTTPD("127.0.0.1", 0) {
        var handler: (IHTTPSession) -> Response = {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
        override fun serve(session: IHTTPSession): Response = handler(session)
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        WatchPerfProfile.resetForTest()
    }

    @Test
    fun resolveProfile_android7Nougat_activatesLowSpecSmoothMode() {
        val api24 = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = false, totalMemMb = 2048L)
        val api25 = WatchPerfProfile.resolveProfile(sdkInt = 25, isLowRamDevice = false, totalMemMb = 2048L)

        for (spec in listOf(api24, api25)) {
            assertTrue(spec.isLowSpecSmoothMode)
            assertTrue(spec.simplifyCardGradients)
            assertTrue(spec.disablePageTurnAnimation)
            assertEquals(4, spec.chapterMemoryLruSize)
            assertEquals(2, spec.searchConcurrentThreads)
            assertEquals(12, spec.searchFanOutLimit)
            assertEquals(350L, spec.coldStartDeferMs)
            assertTrue(spec.tierLabel.contains("Android 7"))
        }
    }

    @Test
    fun resolveProfile_modernWatchDistinguishesLowRamVsStandard() {
        val lowRamApi30 = WatchPerfProfile.resolveProfile(sdkInt = 30, isLowRamDevice = true, totalMemMb = 768L)
        assertTrue(lowRamApi30.isLowSpecSmoothMode)
        assertTrue(lowRamApi30.simplifyCardGradients)
        assertEquals(4, lowRamApi30.chapterMemoryLruSize)
        assertEquals(12, lowRamApi30.searchFanOutLimit)

        val standardApi30 = WatchPerfProfile.resolveProfile(sdkInt = 30, isLowRamDevice = false, totalMemMb = 2048L)
        assertFalse(standardApi30.isLowSpecSmoothMode)
        assertFalse(standardApi30.simplifyCardGradients)
        assertFalse(standardApi30.disablePageTurnAnimation)
        assertEquals(8, standardApi30.chapterMemoryLruSize)
        assertEquals(4, standardApi30.searchConcurrentThreads)
        assertEquals(24, standardApi30.searchFanOutLimit)
        assertEquals(0L, standardApi30.coldStartDeferMs)
    }

    @Test
    fun apkInstaller_android7SelectsIntentFirstChainSafely() {
        val genericApi24 = ApkInstallerHelper.selectTierOrder(
            isHuaweiOrHonor = false,
            sdkInt = 24,
            strategy = InstallStrategy.AUTO
        )
        val huaweiApi25 = ApkInstallerHelper.selectTierOrder(
            isHuaweiOrHonor = true,
            sdkInt = 25,
            strategy = InstallStrategy.AUTO
        )
        assertEquals(listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"), genericApi24)
        assertEquals(listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION"), huaweiApi25)
    }

    @Test
    fun benchmark_android7LowSpec_crownPageTurnAndFrameCoalescing() {
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)
        assertTrue(WatchPerfProfile.current.disablePageTurnAnimation)

        // Simulate 10,000 high-frequency 120Hz optical crown events (2ms spacing = 8 ticks per 16ms vsync frame)
        val eventCount = 10_000
        val events = ArrayList<CrownRawEvent>(eventCount)
        var rawTotalDelta = 0f
        for (i in 0 until eventCount) {
            val d = 1.25f
            rawTotalDelta += d
            events.add(
                CrownRawEvent(
                    deltaPixels = d,
                    rawAxisValue = -1.25f,
                    uptimeMillis = 1_000L + i * 2L,
                    sourceLabel = "MouseVWheel"
                )
            )
        }

        // 1. Benchmark PAGE_TURN CrownTurnAccumulator throughput & cooldown precision
        val accumulator = CrownTurnAccumulator(
            CrownTurnConfig(thresholdPixels = 18f, cooldownMs = 180L)
        )
        var pageTurns = 0
        var lastTurnMs = -1_000L
        val t0 = System.nanoTime()
        for (ev in events) {
            val res = accumulator.onRotaryDelta(ev.deltaPixels, ev.uptimeMillis)
            if (res.action == CrownPageAction.NEXT_PAGE) {
                assertTrue(
                    "Cooldown must prevent double-fire jank (dt=${ev.uptimeMillis - lastTurnMs}ms)",
                    ev.uptimeMillis - lastTurnMs >= 180L
                )
                lastTurnMs = ev.uptimeMillis
                pageTurns++
            }
        }
        val pageTurnElapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("Expected realistic steady page turns across 20s burst, got $pageTurns", pageTurns in 60..115)
        assertTrue(
            "10,000 crown ticks should process in <100ms on JVM (took ${"%.2f".format(pageTurnElapsedMs)}ms)",
            pageTurnElapsedMs < 100.0
        )

        // 2. Benchmark SCROLL frame-window coalescing (16ms vsync)
        val t1 = System.nanoTime()
        val coalesced = CrownEventBus.coalesceDeltasByFrameWindow(events, frameWindowMs = 16L)
        val coalesceElapsedMs = (System.nanoTime() - t1) / 1_000_000.0
        val coalescedSum = coalesced.sum()
        val reductionPct = (1.0 - coalesced.size.toDouble() / eventCount.toDouble()) * 100.0

        assertEquals("Coalesced scroll distance must equal 100% of raw crown distance", rawTotalDelta, coalescedSum, 0.05f)
        assertTrue(
            "120Hz crown coalescing must eliminate >=80% redundant layout dispatches (actual=${"%.1f".format(reductionPct)}%)",
            reductionPct >= 80.0
        )
        println(
            "[BENCHMARK][Android7-Crown] events=$eventCount pageTurns=$pageTurns " +
                "turnMs=${"%.2f".format(pageTurnElapsedMs)}ms coalescedFrames=${coalesced.size} " +
                "layoutReduction=${"%.1f".format(reductionPct)}% coalesceMs=${"%.2f".format(coalesceElapsedMs)}ms"
        )
    }

    @Test
    fun benchmark_android7LowSpec_searchThrottlingCapsFanOutAndReducesUiRebuilds() = runBlocking {
        // Force Android 7.0 512MB low-RAM runtime tier (2 concurrent threads, max 12 fan-out sources)
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)
        assertEquals(12, WatchPerfProfile.current.searchFanOutLimit)
        assertEquals(2, WatchPerfProfile.current.searchConcurrentThreads)

        val srv = MockBenchServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"
        srv.handler = { session ->
            val srcTag = session.uri.removePrefix("/s").substringBefore('?')
            val html = """
                <html><body>
                  <div class="item">
                    <a class="t" href="/book/$srcTag">三体全集-$srcTag</a>
                    <span class="a">刘慈欣</span>
                  </div>
                </body></html>
            """.trimIndent()
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
        }

        // Feed 20 enabled Legado sources -> Android 7 low-spec profile must cap fan-out to 12
        val twentySources = (1..20).map { idx ->
            BookSourceEntity(
                id = 1200L + idx,
                name = "低配测试源$idx",
                type = SourceType.LEGADO.name,
                baseUrl = base,
                configJson = """
                    {
                      "bookSourceName": "低配测试源$idx",
                      "bookSourceUrl": "$base",
                      "searchUrl": "$base/s$idx?q={{key}}",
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

        val engine = OnlineSearchEngine()
        val emissions = mutableListOf<SearchProgressEvent>()
        val t0 = System.nanoTime()
        engine.searchStreaming(twentySources, "三体", SearchFilterMode.TITLE).collect { ev ->
            emissions.add(ev)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        val finalEvent = emissions.last()
        assertTrue("Final search event must be finished", finalEvent.finished)
        assertEquals("Android 7 low-RAM profile must cap 20 sources to 12 total tasks", 12, finalEvent.totalSources)
        assertEquals("All 12 queried sources must return their distinct book cleanly", 12, finalEvent.results.size)
        assertTrue(
            "180ms throttling should coalesce 12 rapid source callbacks into <= 6 UI emissions (actual=${emissions.size})",
            emissions.size <= 6
        )
        assertTrue(
            "Warning should clearly explain low-spec fan-out cap",
            finalEvent.warningMessage.orEmpty().contains("12")
        )
        println(
            "[BENCHMARK][Android7-Search] inputSources=20 cappedTo=${finalEvent.totalSources} " +
                "results=${finalEvent.results.size} uiEmissions=${emissions.size} " +
                "recomposeReduction=${"%.1f".format((1.0 - (emissions.size - 1).coerceAtLeast(1) / 12.0) * 100.0)}% " +
                "elapsedMs=${"%.1f".format(elapsedMs)}ms"
        )
    }

    @Test
    fun webViewChapterRescue_busPublishesImmediateAutoRefreshEvent() = runBlocking {
        val received = CompletableDeferred<RescuedChapterEvent>()
        val collector = launch {
            ChapterRescueBus.events.collect { ev ->
                if (ev.bookId == 42L && ev.chapterIndex == 7 && !received.isCompleted) {
                    received.complete(ev)
                }
            }
        }
        // Give collector coroutine a scheduling turn before publishing
        kotlinx.coroutines.yield()

        val rescuedBody = "这是通过内置浏览器 JS 实时渲染后抓回阅读器的完整正文段落。"
        ChapterRescueBus.publish(bookId = 42L, chapterIndex = 7, content = rescuedBody)

        val event = withTimeout(1_000L) { received.await() }
        collector.cancel()

        assertEquals(42L, event.bookId)
        assertEquals(7, event.chapterIndex)
        assertEquals(rescuedBody, event.content)
        assertTrue("Rescued content must be non-empty", abs(event.content.length) > 10)
    }

    /**
     * Scoped ViewModel using the exact same Closeable-on-clear coroutine cancellation lifecycle as
     * `ReaderViewModel`'s `viewModelScope` (with Dispatchers.Default for pure JVM execution).
     */
    class RescueSubscribingReaderVm : ViewModel() {
        private val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receivedCount = AtomicInteger(0)
        @Volatile
        var cleared: Boolean = false

        init {
            vmScope.launch {
                ChapterRescueBus.events.collect {
                    receivedCount.incrementAndGet()
                }
            }
        }

        override fun onCleared() {
            cleared = true
            vmScope.cancel()
        }
    }

    @Test
    fun android7LowSpec_chapterRescueBusSubscriptionNeverLeaksAfterReaderPop() = runBlocking {
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)
        assertEquals(0, ChapterRescueBus.activeSubscriberCount)

        // Repeat 20 open-Reader -> push-WebBrowser -> capture-rescue -> pop-Reader cycles
        for (cycle in 1..20) {
            val readerEntry = WatchBackStackEntry(id = cycle.toLong(), route = "reader/$cycle")
            val vm = ViewModelProvider(readerEntry)[RescueSubscribingReaderVm::class.java]

            // Wait briefly for collector coroutine to attach
            withTimeout(1_000L) {
                while (ChapterRescueBus.activeSubscriberCount < 1) delay(2L)
            }
            assertEquals(1, ChapterRescueBus.activeSubscriberCount)

            // Simulate pushing WebBrowser on top (Reader stays on back stack and receives rescued text!)
            val browserEntry = WatchBackStackEntry(id = 1000L + cycle, route = "browser/$cycle")
            ChapterRescueBus.publish(bookId = cycle.toLong(), chapterIndex = 0, content = "正文-$cycle")
            withTimeout(1_000L) {
                while (vm.receivedCount.get() < 1) delay(2L)
            }
            assertEquals(1, vm.receivedCount.get())

            // Pop browser, then pop Reader -> dispose() clears ViewModelStore and cancels subscription!
            browserEntry.dispose()
            readerEntry.dispose()
            assertTrue("Reader ViewModel must be cleared on pop", vm.cleared)

            withTimeout(1_000L) {
                while (ChapterRescueBus.activeSubscriberCount > 0) delay(2L)
            }
            assertEquals(
                "Zero ChapterRescueBus subscribers may remain after Reader pop (cycle=$cycle)",
                0,
                ChapterRescueBus.activeSubscriberCount
            )

            // Publishing after pop must NOT wake or increment the disposed ViewModel
            ChapterRescueBus.publish(bookId = cycle.toLong(), chapterIndex = 0, content = "after-pop-$cycle")
            delay(10L)
            assertEquals(1, vm.receivedCount.get())
        }
        assertEquals(0, ChapterRescueBus.activeSubscriberCount)
    }

    @Test
    fun android7LowSpec_browserCaptureFailureNeverLeavesStuckLoadingState() {
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)

        // 1. Blank/whitespace capture failures MUST be rejected by ChapterRescueBus without emitting
        assertFalse(ChapterRescueBus.publish(bookId = 77L, chapterIndex = 2, content = ""))
        assertFalse(ChapterRescueBus.publish(bookId = 77L, chapterIndex = 2, content = "   \n\t  "))

        // 2. If Reader was showing an empty-body error or force-loading spinner when browser capture fails,
        //    transitioning with failure or blank content must ALWAYS clear isLoading & isForceLoading!
        val stuckLoadingState = ReaderUiState(
            currentChapterIndex = 2,
            currentChapterTitle = "第3章 暗夜突围",
            chapterText = "",
            isLoading = true,
            isForceLoading = true,
            errorMessage = null
        )
        val afterBlankRescue = stuckLoadingState.withRescuedContent("   ", "已更新")
        assertFalse("isLoading must be cleared on blank capture", afterBlankRescue.isLoading)
        assertFalse("isForceLoading must be cleared on blank capture", afterBlankRescue.isForceLoading)
        assertTrue("Actionable error message must remain visible", !afterBlankRescue.errorMessage.isNullOrBlank())

        val afterNetworkFail = stuckLoadingState.withRescueFailure("当前页面未检测到可读正文（需登录）")
        assertFalse("isLoading must never linger after browser capture failure", afterNetworkFail.isLoading)
        assertFalse("isForceLoading must never linger after browser capture failure", afterNetworkFail.isForceLoading)
        assertEquals("当前页面未检测到可读正文（需登录）", afterNetworkFail.errorMessage)

        // 3. If Reader already had readable text and user tried browser re-capture that failed,
        //    existing chapter text stays intact AND loading flags stay false!
        val existingReadable = ReaderUiState(
            currentChapterIndex = 2,
            currentChapterTitle = "第3章 暗夜突围",
            chapterText = "原有章节正文内容",
            isLoading = false,
            isForceLoading = true,
            errorMessage = null
        )
        val preserved = existingReadable.withRescueFailure("网络超时")
        assertFalse(preserved.isLoading)
        assertFalse(preserved.isForceLoading)
        assertEquals("原有章节正文内容", preserved.chapterText)
        assertEquals(null, preserved.errorMessage)

        // 4. Subsequent valid capture succeeds cleanly: clears error, increments token, zero loading flags
        val recovered = afterNetworkFail.withRescuedContent("浏览器抓回的完整正文。", "已从网页抓取并自动刷新本章正文")
        assertFalse(recovered.isLoading)
        assertFalse(recovered.isForceLoading)
        assertEquals(null, recovered.errorMessage)
        assertEquals("浏览器抓回的完整正文。", recovered.chapterText)
        assertEquals(afterNetworkFail.chapterChangeToken + 1, recovered.chapterChangeToken)
    }

    @Test
    fun android7LowSpec_captureTimeoutRecoversAndAllowsCleanRetry() = runBlocking {
        val android7LowRam = WatchPerfProfile.resolveProfile(sdkInt = 24, isLowRamDevice = true, totalMemMb = 512L)
        WatchPerfProfile.overrideForTest(android7LowRam)

        var isExtracting = false
        var readerState = ReaderUiState(
            currentChapterIndex = 4,
            currentChapterTitle = "第5章 破局",
            chapterText = "",
            isLoading = false,
            isForceLoading = false,
            errorMessage = "本章正文为空"
        )

        // Attempt 1: WebView JS hangs indefinitely -> timeout guard triggers -> finally resets isExtracting
        isExtracting = true
        val t0 = System.nanoTime()
        try {
            val renderedHtml = withTimeoutOrNull(120L) {
                delay(10_000L) // simulated frozen Android 7 WebView JS thread
                "<html>never</html>"
            }.orEmpty()
            assertEquals("Frozen WebView must time out cleanly to empty string", "", renderedHtml)
            readerState = readerState.withRescueFailure("抓取超时，请重试或换源")
        } finally {
            isExtracting = false
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertFalse("isExtracting must be released immediately after timeout", isExtracting)
        assertTrue("Timeout guard must abort promptly without hanging (took ${elapsedMs}ms)", elapsedMs < 1_000L)
        assertFalse("Reader isLoading must be false after timeout", readerState.isLoading)
        assertFalse("Reader isForceLoading must be false after timeout", readerState.isForceLoading)
        assertEquals("抓取超时，请重试或换源", readerState.errorMessage)

        // Attempt 2 (Immediate Retry): succeeds and updates ReaderUiState cleanly via ChapterRescueBus
        val received = CompletableDeferred<RescuedChapterEvent>()
        val collector = launch {
            ChapterRescueBus.events.collect { ev ->
                if (ev.bookId == 88L && ev.chapterIndex == 4 && !received.isCompleted) {
                    received.complete(ev)
                }
            }
        }
        kotlinx.coroutines.yield()

        isExtracting = true
        try {
            val retryHtml = withTimeoutOrNull(120L) {
                "<html><body><div id='BookText'><p>超时重试后成功抓回完整正文。</p></div></body></html>"
            }.orEmpty()
            val rescued = com.watchreader.engine.web.WebBookExtractor.extractDeepChapterContent(
                retryHtml,
                "https://novel.test/c5",
                aggressive = true
            )
            assertTrue(ChapterRescueBus.publish(bookId = 88L, chapterIndex = 4, content = rescued))
            val ev = withTimeout(1_000L) { received.await() }
            readerState = readerState.withRescuedContent(ev.content, "已从网页抓取并自动刷新本章正文")
        } finally {
            isExtracting = false
            collector.cancel()
        }

        assertFalse(isExtracting)
        assertFalse(readerState.isLoading)
        assertFalse(readerState.isForceLoading)
        assertEquals(null, readerState.errorMessage)
        assertTrue(readerState.chapterText.contains("超时重试后成功抓回完整正文"))
        assertEquals(1, readerState.chapterChangeToken)
    }
}
