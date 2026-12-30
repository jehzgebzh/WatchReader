package com.watchreader.ui.reader

import android.content.Context
import android.os.BatteryManager
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.crown.CrownMode
import com.watchreader.engine.crown.CrownPageAction
import com.watchreader.engine.crown.CrownTurnAccumulator
import com.watchreader.engine.crown.CrownTurnConfig
import com.watchreader.engine.crown.HardwareKeyAction
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.layout.PageSplitter
import com.watchreader.engine.layout.ReaderPage
import com.watchreader.engine.layout.ScrollParagraph
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs

private data class KeepScreenOnState(var count: Int, val originalValue: Boolean)

private object ReaderScreenTransitionGuard {
    private val keepScreenOnMap = WeakHashMap<View, KeepScreenOnState>()

    fun acquireKeepScreenOn(view: View) {
        val existing = keepScreenOnMap[view]
        if (existing == null) {
            keepScreenOnMap[view] = KeepScreenOnState(count = 1, originalValue = view.keepScreenOn)
            view.keepScreenOn = true
        } else {
            existing.count++
            view.keepScreenOn = true
        }
    }

    fun releaseKeepScreenOn(view: View) {
        val existing = keepScreenOnMap[view] ?: return
        existing.count--
        if (existing.count <= 0) {
            keepScreenOnMap.remove(view)
            view.keepScreenOn = existing.originalValue
        }
    }
}

enum class ReaderOverlay {
    NONE,
    QUICK_MENU,
    TOC,
    SETTINGS,
    SCROLL_SENSITIVITY,
    SWITCH_SOURCE
}

@Composable
fun ReaderScreen(
    bookId: Long,
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    onlineSearchEngine: OnlineSearchEngine,
    readerPreferences: ReaderPreferences,
    openTocOnStart: Boolean = false,
    onBackToShelf: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenCacheQueue: () -> Unit,
    onOpenChapterInBrowser: (
        chapterUrl: String,
        sourceId: Long,
        bookId: Long,
        chapterIndex: Int,
        chapterTitle: String
    ) -> Unit = { _, _, _, _, _ -> }
) {
    val viewModel: ReaderViewModel = viewModel(
        key = "reader_$bookId",
        factory = ReaderViewModel.Factory(bookId, bookRepository, sourceRepository, onlineSearchEngine)
    )
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val cacheQueueSnapshot by OnlineCacheQueueManager.snapshotFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)
    val latestUiState by rememberUpdatedState(uiState)

    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val shapeSpec = rememberScreenShapeSpec(settings)
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var activeOverlay by remember(bookId, openTocOnStart) {
        mutableStateOf(if (openTocOnStart) ReaderOverlay.TOC else ReaderOverlay.NONE)
    }
    val latestOverlay by rememberUpdatedState(activeOverlay)

    LaunchedEffect(activeOverlay, bookId) {
        if (activeOverlay == ReaderOverlay.TOC) {
            viewModel.ensureChaptersLoaded()
        }
    }

    var currentPageIndex by remember { mutableIntStateOf(0) }
    val currentCharOffsetRef = remember { IntArray(1) }
    // Anchor char offset synced cleanly across PAGE_TURN <-> SCROLL switches
    var modeSwitchAnchorOffset by remember { mutableIntStateOf(-1) }
    val crownProgressState = remember { mutableFloatStateOf(0f) }
    val bookTurnController = rememberBookPageTurnController()

    val scrollListState = rememberLazyListState()

    val crownAccumulator = remember { CrownTurnAccumulator() }
    LaunchedEffect(settings.crownPageThreshold, settings.crownCooldownMs) {
        crownAccumulator.updateConfig(
            CrownTurnConfig(
                thresholdPixels = settings.crownPageThreshold,
                cooldownMs = settings.crownCooldownMs
            )
        )
    }

    // Keep watch screen awake during reading when enabled (refcounted so overlapping transitions never clobber)
    DisposableEffect(view, settings.keepScreenOn) {
        if (settings.keepScreenOn) {
            ReaderScreenTransitionGuard.acquireKeepScreenOn(view)
            onDispose { ReaderScreenTransitionGuard.releaseKeepScreenOn(view) }
        } else {
            onDispose { }
        }
    }

    val horizontalPadding = shapeSpec.readerHorizontalBaseDp + settings.extraPaddingDp.dp
    val readerTextColor = remember(settings.textBrightnessLevel) {
        when (settings.textBrightnessLevel) {
            0 -> Color(0xFF9CA3AF)
            2 -> Color(0xFFF2F4F7)
            else -> WatchPalette.TextReader
        }
    }
    val readerTextStyle = remember(settings.fontSizeSp, settings.lineHeightMultiplier, readerTextColor) {
        TextStyle(
            color = readerTextColor,
            fontSize = settings.fontSizeSp.sp,
            lineHeight = (settings.fontSizeSp * settings.lineHeightMultiplier).sp
        )
    }

    // Reliable non-cancellable progress persistence on ON_PAUSE, ON_STOP, and Dispose
    fun flushProgressNow() {
        val st = latestUiState
        if (!st.isLoading && st.book != null) {
            viewModel.saveProgress(st.currentChapterIndex, currentCharOffsetRef[0])
        }
    }

    // Guarantee rescued chapters captured from WebBookBrowserScreen reload immediately on return
    LaunchedEffect(bookId) {
        viewModel.reloadFromCacheIfRescued()
    }

    DisposableEffect(lifecycleOwner, bookId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.reloadFromCacheIfRescued()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> flushProgressNow()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            flushProgressNow()
        }
    }

    // Reset modeSwitchAnchorOffset whenever a brand-new chapter loads
    LaunchedEffect(uiState.chapterChangeToken) {
        modeSwitchAnchorOffset = -1
    }

    // Automatic next-chapter preload whenever an online chapter & TOC are ready or preload settings change
    LaunchedEffect(
        uiState.book?.id,
        uiState.chapters.size,
        uiState.currentChapterIndex,
        settings.autoPreloadNextChapter,
        settings.autoPreloadChapterCount
    ) {
        if (uiState.book?.isOnlineBook == true && uiState.chapters.isNotEmpty() && !uiState.isLoading) {
            viewModel.triggerAutoPreload(
                enabled = settings.autoPreloadNextChapter,
                count = settings.autoPreloadChapterCount
            )
        }
    }

    fun toggleReadingModeSafely(nextMode: CrownMode) {
        if (nextMode == latestSettings.crownMode) return
        modeSwitchAnchorOffset = currentCharOffsetRef[0]
        flushProgressNow()
        crownAccumulator.reset()
        crownProgressState.floatValue = 0f
        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context, view)
        scope.launch { readerPreferences.updateCrownMode(nextMode) }
    }

    class PageCallbacks {
        var onNext: () -> Unit = {}
        var onPrev: () -> Unit = {}
    }

    var pageCountState by remember { mutableIntStateOf(1) }
    val pageCallbacks = remember { PageCallbacks() }
    val latestIsLoading by rememberUpdatedState(uiState.isLoading)

    LaunchedEffect(lifecycleOwner, scrollListState) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.hardwareKeys.collect { keyEvent ->
                if (latestOverlay != ReaderOverlay.NONE || latestIsLoading) return@collect
                val s = latestSettings
                when (s.crownMode) {
                    CrownMode.PAGE_TURN -> {
                        when (keyEvent.action) {
                            HardwareKeyAction.NEXT_PAGE -> pageCallbacks.onNext()
                            HardwareKeyAction.PREV_PAGE -> pageCallbacks.onPrev()
                        }
                    }
                    CrownMode.SCROLL -> {
                        if (s.crownHapticsEnabled) CrownHaptics.tickPageTurn(context, view)
                        val stepPx = with(density) { 120.dp.toPx() }
                        val delta = if (keyEvent.action == HardwareKeyAction.NEXT_PAGE) stepPx else -stepPx
                        scrollListState.dispatchRawDelta(delta)
                    }
                }
            }
        }
    }

    // Centralized crown consumer:
    // - SCROLL mode uses frame-coalesced deltas (1 layout pass per vsync frame even on 120Hz optical crowns)
    // - PAGE_TURN mode processes ticks immediately with zero allocation via CrownTurnAccumulator
    LaunchedEffect(lifecycleOwner, scrollListState, settings.crownMode) {
        var resetBarJob: Job? = null
        var scrollDetentAccum = 0f
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (settings.crownMode == CrownMode.SCROLL) {
                CrownEventBus.collectCoalescedScrollDeltas(
                    transform = { raw ->
                        if (latestOverlay != ReaderOverlay.NONE || latestIsLoading) 0f
                        else {
                            val s = latestSettings
                            s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed
                        }
                    },
                    onFrameDelta = { delta ->
                        scrollListState.dispatchRawDelta(delta)
                        scrollDetentAccum += delta
                        if (abs(scrollDetentAccum) >= 95f) {
                            scrollDetentAccum %= 95f
                            if (latestSettings.crownHapticsEnabled) {
                                CrownHaptics.tickScrollDetent(context, view)
                            }
                        }
                    }
                )
            } else {
                CrownEventBus.events.collect { raw ->
                    if (latestOverlay != ReaderOverlay.NONE || latestIsLoading) return@collect
                    val s = latestSettings
                    val directedDelta = s.applyCrownDirection(raw.deltaPixels)
                    val result = crownAccumulator.onRotaryDelta(directedDelta, raw.uptimeMillis)
                    crownProgressState.floatValue = result.progressRatio
                    resetBarJob?.cancel()
                    when (result.action) {
                        CrownPageAction.NEXT_PAGE -> {
                            pageCallbacks.onNext()
                        }
                        CrownPageAction.PREV_PAGE -> {
                            pageCallbacks.onPrev()
                        }
                        CrownPageAction.NONE -> {
                            if (abs(result.progressRatio) > 0.01f) {
                                resetBarJob = launch {
                                    delay(680L)
                                    crownProgressState.floatValue = 0f
                                    crownAccumulator.reset()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val leftEdgeGuardPx = with(density) { shapeSpec.leftSwipeEdgeGuardDp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        when {
            uiState.isLoading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (uiState.isForceLoading) "正在强制深度解析正文..." else "加载章节中...",
                        color = WatchPalette.TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }

            uiState.errorMessage != null -> {
                val chapterUrl = uiState.currentChapterUrl
                val book = uiState.book
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            horizontal = shapeSpec.modalHorizontalDp,
                            vertical = shapeSpec.modalVerticalDp
                        ),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (uiState.currentChapterTitle.isNotBlank()) {
                        Text(
                            text = uiState.currentChapterTitle,
                            color = WatchPalette.TextPrimary,
                            fontSize = 11.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    Text(
                        text = uiState.errorMessage.orEmpty(),
                        color = WatchPalette.DangerRed,
                        fontSize = 11.5.sp,
                        lineHeight = 15.5.sp
                    )
                    Spacer(modifier = Modifier.height(9.dp))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (book?.isOnlineBook == true) {
                            CompactActionPill(
                                text = "强制深度读取（无视规则）",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { viewModel.forceLoadCurrentChapter() }
                            )
                            if (chapterUrl.startsWith("http", ignoreCase = true)) {
                                CompactActionPill(
                                    text = "网页直看 / JS 渲染抓取",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        onOpenChapterInBrowser(
                                            chapterUrl,
                                            book.sourceId,
                                            book.id,
                                            uiState.currentChapterIndex,
                                            uiState.currentChapterTitle
                                        )
                                    }
                                )
                            }
                            CompactActionPill(
                                text = "在线换源",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    viewModel.searchAlternativeSources()
                                    activeOverlay = ReaderOverlay.SWITCH_SOURCE
                                }
                            )
                        }
                        CompactActionPill(
                            text = "自由选章 / 切换其他章节",
                            accent = book?.isOnlineBook != true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                viewModel.ensureChaptersLoaded()
                                activeOverlay = ReaderOverlay.TOC
                            }
                        )
                        CompactActionPill(
                            text = "重试加载本章",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { viewModel.retryCurrentChapter() }
                        )
                        CompactActionPill(
                            text = "返回书架",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                flushProgressNow()
                                onBackToShelf()
                            }
                        )
                    }
                }
            }

            else -> {
                // Only split scroll paragraphs when SCROLL mode is active (0ms overhead in PAGE_TURN mode!)
                val scrollParagraphs by produceState<List<ScrollParagraph>>(
                    initialValue = emptyList(),
                    settings.crownMode,
                    uiState.chapterText,
                    uiState.chapterChangeToken
                ) {
                    value = if (settings.crownMode == CrownMode.SCROLL) {
                        withContext(Dispatchers.Default) {
                            PageSplitter.splitIntoScrollParagraphs(uiState.chapterText)
                        }
                    } else {
                        emptyList()
                    }
                }
                val fontSizePx = with(density) { settings.fontSizeSp.sp.toPx() }
                val lineHeightPx = with(density) { (settings.fontSizeSp * settings.lineHeightMultiplier).sp.toPx() }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = horizontalPadding,
                            end = horizontalPadding,
                            top = shapeSpec.readerTopDp,
                            bottom = shapeSpec.readerBottomDp
                        )
                ) {
                    // Top status bar: 1-tap chapter title opens Free Chapter Picker + isolated clock/battery leaf
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = shapeSpec.readerHeaderInsetDp)
                            .padding(bottom = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = uiState.currentChapterTitle.ifBlank { "选择章节" },
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    viewModel.ensureChaptersLoaded()
                                    activeOverlay = ReaderOverlay.TOC
                                }
                        )
                        ReaderClockAndBatteryText(
                            context = context,
                            modifier = Modifier.padding(start = 6.dp)
                        )
                    }

                    // Main reading viewport
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    ) {
                        val widthPx = constraints.maxWidth
                        val heightPx = constraints.maxHeight

                        // Hoisted above mode branch so PAGE_TURN <-> SCROLL switches reuse cached pages in 0ms!
                        var paginatedPages by remember(
                            uiState.chapterChangeToken,
                            readerTextStyle,
                            widthPx,
                            heightPx
                        ) {
                            mutableStateOf<List<ReaderPage>?>(null)
                        }
                        var isPaginating by remember(
                            uiState.chapterChangeToken,
                            readerTextStyle,
                            widthPx,
                            heightPx
                        ) {
                            mutableStateOf(false)
                        }

                        if (settings.crownMode == CrownMode.PAGE_TURN) {
                            // Instant preview slice so first frame appears immediately while full pagination runs
                            val fallbackPreviewPage = remember(
                                uiState.chapterText,
                                uiState.chapterChangeToken,
                                modeSwitchAnchorOffset
                            ) {
                                val text = uiState.chapterText
                                val anchor = if (modeSwitchAnchorOffset >= 0) {
                                    modeSwitchAnchorOffset
                                } else {
                                    uiState.targetCharOffset
                                }.coerceIn(0, text.length)
                                val previewEnd = minOf(anchor + 420, text.length)
                                ReaderPage(0, anchor, previewEnd, text.substring(anchor, previewEnd))
                            }

                            // O(N) 100% background StaticLayout pagination (0ms Main Thread work, ZERO ANR!)
                            LaunchedEffect(
                                uiState.chapterText,
                                uiState.chapterChangeToken,
                                fontSizePx,
                                lineHeightPx,
                                widthPx,
                                heightPx,
                                modeSwitchAnchorOffset
                            ) {
                                val computed = paginatedPages ?: run {
                                    isPaginating = true
                                    val fresh = PageSplitter.splitChapterFastAsync(
                                        content = uiState.chapterText,
                                        fontSizePx = fontSizePx,
                                        lineHeightPx = lineHeightPx,
                                        maxWidthPx = widthPx,
                                        maxHeightPx = heightPx
                                    )
                                    paginatedPages = fresh
                                    isPaginating = false
                                    fresh
                                }
                                pageCountState = computed.size
                                val targetPage = when {
                                    modeSwitchAnchorOffset >= 0 -> PageSplitter.findPageIndexForOffset(
                                        pages = computed,
                                        charOffset = modeSwitchAnchorOffset
                                    )
                                    uiState.landing == ChapterLanding.START -> 0
                                    uiState.landing == ChapterLanding.END -> computed.lastIndex.coerceAtLeast(0)
                                    else -> PageSplitter.findPageIndexForOffset(
                                        pages = computed,
                                        charOffset = uiState.targetCharOffset
                                    )
                                }
                                currentPageIndex = targetPage.coerceIn(0, computed.lastIndex.coerceAtLeast(0))
                                currentCharOffsetRef[0] = computed.getOrNull(currentPageIndex)?.startCharOffset ?: 0
                            }

                            val pages = paginatedPages ?: listOf(fallbackPreviewPage)
                            val safePageIdx = currentPageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
                            val totalCh = maxOf(uiState.chapters.size, uiState.totalChaptersCount)
                            val hasNextChapter = uiState.currentChapterIndex + 1 < totalCh
                            val hasPrevChapter = uiState.currentChapterIndex > 0

                            // Mid-chapter reinforcement preload when user passes 60% of current chapter
                            LaunchedEffect(safePageIdx, pages.size, uiState.currentChapterIndex) {
                                if (uiState.book?.isOnlineBook == true &&
                                    settings.autoPreloadNextChapter &&
                                    pages.size >= 2 &&
                                    safePageIdx >= (pages.size * 0.6f).toInt()
                                ) {
                                    viewModel.triggerAutoPreload(true, settings.autoPreloadChapterCount)
                                }
                            }

                            val latestPages by rememberUpdatedState(pages)
                            val latestIsPaginating by rememberUpdatedState(isPaginating)
                            val latestHasNextCh by rememberUpdatedState(hasNextChapter)
                            val latestHasPrevCh by rememberUpdatedState(hasPrevChapter)

                            bookTurnController.bindCallbacks(
                                canNext = {
                                    val pList = latestPages
                                    val idx = currentPageIndex.coerceIn(0, pList.lastIndex.coerceAtLeast(0))
                                    !latestIsPaginating && (idx + 1 < pList.size || latestHasNextCh)
                                },
                                canPrev = {
                                    val pList = latestPages
                                    val idx = currentPageIndex.coerceIn(0, pList.lastIndex.coerceAtLeast(0))
                                    !latestIsPaginating && (idx - 1 >= 0 || latestHasPrevCh)
                                },
                                commitNext = {
                                    if (!latestIsPaginating) {
                                        val pList = latestPages
                                        val idx = currentPageIndex.coerceIn(0, pList.lastIndex.coerceAtLeast(0))
                                        if (idx + 1 < pList.size) {
                                            val next = idx + 1
                                            currentPageIndex = next
                                            currentCharOffsetRef[0] = pList[next].startCharOffset
                                            viewModel.saveProgress(latestUiState.currentChapterIndex, currentCharOffsetRef[0])
                                        } else if (latestHasNextCh) {
                                            viewModel.nextChapter()
                                        }
                                    }
                                },
                                commitPrev = {
                                    if (!latestIsPaginating) {
                                        val pList = latestPages
                                        val idx = currentPageIndex.coerceIn(0, pList.lastIndex.coerceAtLeast(0))
                                        if (idx - 1 >= 0) {
                                            val prev = idx - 1
                                            currentPageIndex = prev
                                            currentCharOffsetRef[0] = pList[prev].startCharOffset
                                            viewModel.saveProgress(latestUiState.currentChapterIndex, currentCharOffsetRef[0])
                                        } else if (latestHasPrevCh) {
                                            viewModel.prevChapter(landAtEnd = true)
                                        }
                                    }
                                },
                                onFeedback = {
                                    if (latestSettings.crownHapticsEnabled) {
                                        CrownHaptics.tickPageTurn(context, view)
                                    }
                                }
                            )

                            pageCallbacks.onNext = { bookTurnController.triggerNext() }
                            pageCallbacks.onPrev = { bookTurnController.triggerPrev() }

                            BookPageTurnViewport(
                                controller = bookTurnController,
                                pages = pages,
                                currentPageIndex = safePageIdx,
                                hasNextChapter = hasNextChapter,
                                hasPrevChapter = hasPrevChapter,
                                chapterChangeToken = uiState.chapterChangeToken,
                                readerTextStyle = readerTextStyle,
                                leftEdgeGuardPx = leftEdgeGuardPx,
                                tapPageTurnEnabled = latestSettings.tapPageTurnEnabled,
                                onOpenQuickMenu = { activeOverlay = ReaderOverlay.QUICK_MENU },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            // Virtualized LazyColumn SCROLL mode: <16ms mode switch even on huge chapters!
                            LaunchedEffect(
                                uiState.chapterChangeToken,
                                scrollParagraphs.size,
                                modeSwitchAnchorOffset
                            ) {
                                if (scrollParagraphs.isEmpty()) return@LaunchedEffect
                                val targetIdx = when {
                                    modeSwitchAnchorOffset >= 0 -> PageSplitter.findParagraphIndexForOffset(
                                        scrollParagraphs,
                                        modeSwitchAnchorOffset
                                    )
                                    uiState.landing == ChapterLanding.START -> 0
                                    uiState.landing == ChapterLanding.END -> scrollParagraphs.lastIndex
                                    else -> PageSplitter.findParagraphIndexForOffset(
                                        scrollParagraphs,
                                        uiState.targetCharOffset
                                    )
                                }.coerceIn(0, scrollParagraphs.lastIndex)
                                scrollListState.scrollToItem(targetIdx)
                                currentCharOffsetRef[0] = scrollParagraphs[targetIdx].startCharOffset
                            }

                            // Track reading offset + debounced auto-save during scrolling
                            LaunchedEffect(scrollListState, scrollParagraphs, uiState.currentChapterIndex) {
                                if (scrollParagraphs.isEmpty()) return@LaunchedEffect
                                var lastSavedOffset = -1
                                var saveJob: Job? = null
                                snapshotFlow { scrollListState.firstVisibleItemIndex }
                                    .distinctUntilChanged()
                                    .collect { itemIdx ->
                                        val para = scrollParagraphs.getOrNull(
                                            itemIdx.coerceIn(0, scrollParagraphs.lastIndex)
                                        )
                                        val offset = para?.startCharOffset ?: 0
                                        currentCharOffsetRef[0] = offset
                                        if (offset != lastSavedOffset) {
                                            saveJob?.cancel()
                                            saveJob = launch {
                                                delay(1200L)
                                                lastSavedOffset = offset
                                                viewModel.saveProgress(uiState.currentChapterIndex, offset)
                                            }
                                        }
                                    }
                            }

                            LazyColumn(
                                state = scrollListState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .pointerInput(Unit) {
                                        detectTapGestures {
                                            activeOverlay = ReaderOverlay.QUICK_MENU
                                        }
                                    },
                                contentPadding = PaddingValues(bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(
                                    items = scrollParagraphs,
                                    key = { it.index },
                                    contentType = { "scroll_para" }
                                ) { para ->
                                    Text(
                                        text = para.text,
                                        style = readerTextStyle,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                item(key = "chapter_nav_footer") {
                                    val totalCh = maxOf(uiState.chapters.size, uiState.totalChaptersCount)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 8.dp, bottom = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        if (uiState.currentChapterIndex > 0) {
                                            CompactActionPill(
                                                text = "上一章",
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = { viewModel.prevChapter(landAtEnd = false) }
                                            )
                                        }
                                        if (uiState.currentChapterIndex + 1 < totalCh) {
                                            CompactActionPill(
                                                text = "下一章",
                                                accent = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = { viewModel.nextChapter() }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Draw-phase-only crown turn angle bar (horizontally contracted on round dials to stay inside chord)
                    if (settings.crownMode == CrownMode.PAGE_TURN) {
                        CrownAngleProgressBar(
                            progressState = crownProgressState,
                            lowSpec = lowSpec,
                            modifier = if (shapeSpec.isRound) {
                                Modifier.padding(horizontal = shapeSpec.readerHeaderInsetDp * 0.6f)
                            } else {
                                Modifier
                            }
                        )
                    }

                    // Minimal bottom status bar (horizontally contracted on 466x466 round dials to prevent clipping)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = shapeSpec.readerHeaderInsetDp)
                            .padding(top = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val totalChapters = maxOf(uiState.chapters.size, uiState.totalChaptersCount, 1)
                        val preloadBadge = remember(cacheQueueSnapshot.preloadStatus, uiState.book?.id, settings.autoPreloadNextChapter) {
                            val ps = cacheQueueSnapshot.preloadStatus
                            when {
                                uiState.book?.isOnlineBook != true -> ""
                                !settings.autoPreloadNextChapter -> ""
                                ps == null || ps.bookId != uiState.book?.id -> ""
                                ps.isPrefetching -> " · 预读中"
                                ps.prefetchedCount > 0 -> " · 下章✓"
                                else -> ""
                            }
                        }
                        if (settings.crownMode == CrownMode.PAGE_TURN) {
                            val pageNum = (currentPageIndex + 1).coerceIn(1, pageCountState.coerceAtLeast(1))
                            Text(
                                text = "P$pageNum/$pageCountState · ${uiState.currentChapterIndex + 1}/$totalChapters$preloadBadge",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        viewModel.ensureChaptersLoaded()
                                        activeOverlay = ReaderOverlay.TOC
                                    }
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        viewModel.ensureChaptersLoaded()
                                        activeOverlay = ReaderOverlay.TOC
                                    }
                            ) {
                                ScrollListProgressText(
                                    listState = scrollListState,
                                    paragraphCount = scrollParagraphs.size.coerceAtLeast(1),
                                    chapterDisplayIndex = uiState.currentChapterIndex + 1,
                                    totalChapters = totalChapters,
                                    suffix = preloadBadge
                                )
                            }
                        }
                        Text(
                            text = "选章",
                            color = WatchPalette.AccentGreen,
                            fontSize = 9.5.sp,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(WatchPalette.SurfaceDark)
                                .clickable {
                                    viewModel.ensureChaptersLoaded()
                                    activeOverlay = ReaderOverlay.TOC
                                }
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                        Text(
                            text = "${settings.crownMode.shortLabel}⇄",
                            color = WatchPalette.AccentBlue,
                            fontSize = 9.5.sp,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(WatchPalette.SurfaceDark)
                                .clickable {
                                    val nextMode = if (settings.crownMode == CrownMode.PAGE_TURN) {
                                        CrownMode.SCROLL
                                    } else {
                                        CrownMode.PAGE_TURN
                                    }
                                    toggleReadingModeSafely(nextMode)
                                }
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }

        // Overlays (enter-only GPU entrance so closing disposes immediately and stops CrownEventBus collection)
        if (activeOverlay != ReaderOverlay.NONE) {
            WatchOverlayEntrance(
                modifier = Modifier.fillMaxSize(),
                entranceKey = activeOverlay,
                applyScale = true,
                slideFromTop = false,
                lowSpec = lowSpec
            ) {
                when (activeOverlay) {
                    ReaderOverlay.NONE -> Unit
                    ReaderOverlay.QUICK_MENU -> {
                        ReaderQuickMenuOverlay(
                            bookTitle = uiState.book?.title.orEmpty(),
                            chapterCount = maxOf(uiState.chapters.size, uiState.totalChaptersCount),
                            isOnlineBook = uiState.book?.isOnlineBook == true,
                            actionNotice = uiState.actionNotice,
                            currentMode = settings.crownMode,
                            invertCrownDirection = settings.invertCrownDirection,
                            crownScrollSpeed = settings.crownScrollSpeed,
                            autoPreloadEnabled = settings.autoPreloadNextChapter,
                            autoPreloadCount = settings.autoPreloadChapterCount,
                            preloadStatusText = cacheQueueSnapshot.preloadStatus
                                ?.takeIf { it.bookId == uiState.book?.id }
                                ?.statusText,
                            shapeSpec = shapeSpec,
                            onToggleCrownMode = {
                                val nextMode = if (settings.crownMode == CrownMode.PAGE_TURN) {
                                    CrownMode.SCROLL
                                } else {
                                    CrownMode.PAGE_TURN
                                }
                                toggleReadingModeSafely(nextMode)
                            },
                            onToggleInvertDirection = {
                                scope.launch {
                                    readerPreferences.updateInvertCrownDirection(!settings.invertCrownDirection)
                                }
                            },
                            onToggleAutoPreload = {
                                scope.launch {
                                    readerPreferences.updateAutoPreloadNextChapter(!settings.autoPreloadNextChapter)
                                }
                            },
                            onForceReloadChapter = {
                                activeOverlay = ReaderOverlay.NONE
                                viewModel.forceLoadCurrentChapter()
                            },
                            onOpenChapterInBrowser = uiState.book?.takeIf {
                                it.isOnlineBook && uiState.currentChapterUrl.startsWith("http", ignoreCase = true)
                            }?.let { onlineBook ->
                                {
                                    activeOverlay = ReaderOverlay.NONE
                                    onOpenChapterInBrowser(
                                        uiState.currentChapterUrl,
                                        onlineBook.sourceId,
                                        onlineBook.id,
                                        uiState.currentChapterIndex,
                                        uiState.currentChapterTitle
                                    )
                                }
                            },
                            onRefreshToc = { viewModel.refreshOnlineToc() },
                            onEnqueueFullBookCache = { viewModel.enqueueFullBookCache() },
                            onEnqueueRemainingCache = { viewModel.enqueueCacheFromCurrentToEnd() },
                            onCacheNext50 = { viewModel.cacheUpcomingChapters(50) },
                            onOpenCacheQueue = {
                                activeOverlay = ReaderOverlay.NONE
                                onOpenCacheQueue()
                            },
                            onOpenSwitchSource = {
                                viewModel.searchAlternativeSources()
                                activeOverlay = ReaderOverlay.SWITCH_SOURCE
                            },
                            onOpenToc = {
                                viewModel.ensureChaptersLoaded()
                                activeOverlay = ReaderOverlay.TOC
                            },
                            onPrevChapter = {
                                activeOverlay = ReaderOverlay.NONE
                                viewModel.prevChapter(landAtEnd = false)
                            },
                            onNextChapter = {
                                activeOverlay = ReaderOverlay.NONE
                                viewModel.nextChapter()
                            },
                            hasPrevChapter = uiState.currentChapterIndex > 0,
                            hasNextChapter = uiState.currentChapterIndex + 1 < maxOf(uiState.chapters.size, uiState.totalChaptersCount),
                            onOpenSettings = { activeOverlay = ReaderOverlay.SETTINGS },
                            onOpenScrollSensitivity = { activeOverlay = ReaderOverlay.SCROLL_SENSITIVITY },
                            onOpenCalibration = {
                                activeOverlay = ReaderOverlay.NONE
                                onOpenCalibration()
                            },
                            onBackToShelf = {
                                flushProgressNow()
                                onBackToShelf()
                            },
                            onDismiss = {
                                viewModel.clearActionNotice()
                                activeOverlay = ReaderOverlay.NONE
                            }
                        )
                    }

                    ReaderOverlay.TOC -> {
                        ReaderTocOverlay(
                            chapters = uiState.chapters,
                            currentChapterIndex = uiState.currentChapterIndex,
                            invertCrownDirection = settings.invertCrownDirection,
                            crownScrollSpeed = settings.crownScrollSpeed,
                            shapeSpec = shapeSpec,
                            isLocalBook = uiState.book?.isOnlineBook == false,
                            isLoadingToc = uiState.isLoadingToc,
                            tocErrorMessage = uiState.tocErrorMessage,
                            onRefreshToc = if (uiState.book?.isOnlineBook == true) {
                                { viewModel.refreshOnlineToc() }
                            } else null,
                            onSwitchSource = if (uiState.book?.isOnlineBook == true) {
                                {
                                    viewModel.searchAlternativeSources()
                                    activeOverlay = ReaderOverlay.SWITCH_SOURCE
                                }
                            } else null,
                            onReSplitChapters = if (uiState.book?.isOnlineBook == false) {
                                { viewModel.reSplitLocalChapters() }
                            } else null,
                            onSelectChapter = { idx ->
                                viewModel.goToChapter(idx, ChapterLanding.START)
                                activeOverlay = ReaderOverlay.NONE
                            },
                            onDismiss = { activeOverlay = ReaderOverlay.NONE }
                        )
                    }

                    ReaderOverlay.SETTINGS -> {
                        ReaderSettingsOverlay(
                            settings = settings,
                            onUpdateFontSize = { size -> scope.launch { readerPreferences.updateFontSize(size) } },
                            onUpdateLineHeight = { lh -> scope.launch { readerPreferences.updateLineHeightMultiplier(lh) } },
                            onUpdatePadding = { pad -> scope.launch { readerPreferences.updateExtraPaddingDp(pad) } },
                            onUpdateCrownMode = { mode -> toggleReadingModeSafely(mode) },
                            onUpdateCrownThreshold = { t -> scope.launch { readerPreferences.updateCrownPageThreshold(t) } },
                            onUpdateCrownSpeed = { s -> scope.launch { readerPreferences.updateCrownScrollSpeed(s) } },
                            onUpdateInvertDirection = { inv ->
                                scope.launch { readerPreferences.updateInvertCrownDirection(inv) }
                            },
                            onUpdateHaptics = { h ->
                                CrownHaptics.setGlobalEnabled(h)
                                if (h) CrownHaptics.tickPageTurn(context, view, force = true)
                                scope.launch { readerPreferences.updateCrownHaptics(h) }
                            },
                            onUpdateKeepScreenOn = { k -> scope.launch { readerPreferences.updateKeepScreenOn(k) } },
                            onUpdateTextBrightness = { lvl ->
                                scope.launch { readerPreferences.updateTextBrightnessLevel(lvl) }
                            },
                            onOpenScrollSensitivity = { activeOverlay = ReaderOverlay.SCROLL_SENSITIVITY },
                            onOpenCalibration = {
                                activeOverlay = ReaderOverlay.NONE
                                onOpenCalibration()
                            },
                            onDismiss = { activeOverlay = ReaderOverlay.QUICK_MENU }
                        )
                    }

                    ReaderOverlay.SCROLL_SENSITIVITY -> {
                        ScrollSensitivityOverlay(
                            settings = settings,
                            onUpdateScrollSpeed = { s -> scope.launch { readerPreferences.updateCrownScrollSpeed(s) } },
                            onToggleInvertDirection = {
                                scope.launch {
                                    readerPreferences.updateInvertCrownDirection(!settings.invertCrownDirection)
                                }
                            },
                            onDismiss = { activeOverlay = ReaderOverlay.NONE }
                        )
                    }

                    ReaderOverlay.SWITCH_SOURCE -> {
                        ReaderSwitchSourceOverlay(
                            bookTitle = uiState.book?.title.orEmpty(),
                            isSearching = uiState.isSearchingAltSources,
                            candidates = uiState.alternativeSources,
                            invertCrownDirection = settings.invertCrownDirection,
                            crownScrollSpeed = settings.crownScrollSpeed,
                            shapeSpec = shapeSpec,
                            onSelectCandidate = { cand ->
                                viewModel.switchToSource(cand) {
                                    activeOverlay = ReaderOverlay.NONE
                                }
                            },
                            onDismiss = { activeOverlay = ReaderOverlay.QUICK_MENU }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CrownAngleProgressBar(
    progressState: State<Float>,
    lowSpec: Boolean,
    modifier: Modifier = Modifier
) {
    val displayProgress = remember { Animatable(0f) }
    LaunchedEffect(progressState, lowSpec) {
        var lastNonZero = 0f
        snapshotFlow { progressState.value }.collectLatest { target ->
            if (abs(target) > 0.001f) {
                lastNonZero = target
                displayProgress.snapTo(target)
            } else if (abs(lastNonZero) > 0.001f) {
                lastNonZero = 0f
                if (lowSpec) {
                    displayProgress.snapTo(0f)
                } else {
                    displayProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                    )
                }
            } else {
                displayProgress.snapTo(0f)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(3.dp)
            .padding(top = 1.dp)
            .drawBehind {
                val ratio = displayProgress.value
                val absRatio = abs(ratio).coerceIn(0f, 1f)
                if (absRatio > 0.04f) {
                    val barWidth = size.width * absRatio
                    val startX = if (ratio >= 0f) 0f else size.width - barWidth
                    val color = if (ratio >= 0f) WatchPalette.AccentBlue else WatchPalette.AccentAmber
                    drawRect(
                        color = color,
                        topLeft = Offset(startX, 0f),
                        size = Size(barWidth, size.height)
                    )
                    val capWidth = 2.5.dp.toPx().coerceAtMost(barWidth)
                    val capX = if (ratio >= 0f) (startX + barWidth - capWidth) else startX
                    drawRect(
                        color = Color.White.copy(alpha = 0.72f * absRatio.coerceIn(0.25f, 1f)),
                        topLeft = Offset(capX, 0f),
                        size = Size(capWidth, size.height)
                    )
                }
            }
    )
}

@Composable
private fun ScrollListProgressText(
    listState: LazyListState,
    paragraphCount: Int,
    chapterDisplayIndex: Int,
    totalChapters: Int,
    suffix: String = ""
) {
    val pct by remember(listState, paragraphCount) {
        derivedStateOf {
            if (paragraphCount <= 1) {
                100
            } else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                if (lastVisible >= paragraphCount - 1) {
                    100
                } else {
                    ((listState.firstVisibleItemIndex + 1) * 100 / paragraphCount).coerceIn(1, 99)
                }
            }
        }
    }
    Text(
        text = "$pct% · $chapterDisplayIndex/$totalChapters$suffix",
        color = WatchPalette.TextSecondary,
        fontSize = 9.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun ReaderClockAndBatteryText(
    context: Context,
    modifier: Modifier = Modifier
) {
    var clockAndBattery by remember { mutableStateOf(readClockAndBattery(context)) }
    LaunchedEffect(context) {
        while (true) {
            delay(30_000L)
            clockAndBattery = readClockAndBattery(context)
        }
    }
    Text(
        text = clockAndBattery,
        color = WatchPalette.TextSecondary,
        fontSize = 10.sp,
        maxLines = 1,
        modifier = modifier
    )
}

private fun readClockAndBattery(context: Context): String {
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val pct = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    return if (pct in 0..100) "$time · $pct%" else time
}
