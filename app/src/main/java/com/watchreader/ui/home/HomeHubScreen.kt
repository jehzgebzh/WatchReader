package com.watchreader.ui.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.BuildConfig
import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.cache.OnlineCacheQueueSnapshot
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.update.UpdateStage
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.update.WatchUpdateState
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallProgress
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.ui.theme.ScreenShapeSpec
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import com.watchreader.ui.update.ExpandableChangelogBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 5-page horizontal book-like Home Hub structure:
 * - Page 0 (Standalone Home): 看书（继续阅读 + 我的书架）
 * - Page 1 (Function 1/4): 找书与书源（线上搜书、搜书浏览器、书源与网站中心、书籍）
 * - Page 2 (Function 2/4): 导书与缓存（在线缓存队列、Wi-Fi 助手、本地文件、链接备忘）
 * - Page 3 (Function 3/4): 表冠与设备（表冠校准、设备与屏幕适配、存储与清理）
 * - Page 4 (Function 4/4): 工具与更新（WebView 独立下载、浏览器设置、线上自主更新 + 作者与声明）
 */
@Immutable
enum class HomeHorizontalPage(
    val title: String,
    val shortLabel: String,
    val accentColor: Color,
    val isReadingHome: Boolean = false
) {
    READING_HOME("看书", "看书", WatchPalette.AccentBlue, isReadingHome = true),
    DISCOVER_SOURCES("找书与书源", "找书", WatchPalette.AccentBlue),
    IMPORT_CACHE("导书与缓存", "导书", WatchPalette.AccentGreen),
    CROWN_DEVICE("表冠与设备", "设备", WatchPalette.AccentAmber),
    SYSTEM_UPDATE("工具与更新", "系统", WatchPalette.AccentPurple)
}

private val HOME_PAGES: List<HomeHorizontalPage> = HomeHorizontalPage.entries
private var startupUpdateCheckCompletedInSession = false
private val HeroCardShape = RoundedCornerShape(15.dp)
private val CompactRowShape = RoundedCornerShape(12.dp)
private val MiniBadgeShape = RoundedCornerShape(7.dp)
private val StatusChipShape = RoundedCornerShape(9.dp)

// Pre-allocated book-like page-turn fold & shadow colors (zero allocations per draw frame)
private val HomeFlipShadowColors = listOf(
    Color(0xB8000000),
    Color(0x44000000),
    Color.Transparent
)
private val HomeFlipCurlColors = listOf(
    Color.Transparent,
    Color(0xFF1A202D),
    Color(0xFF334057),
    Color(0xFF141923)
)

/**
 * Horizontal book-like WatchReader Home Hub:
 * - 1 standalone Reading Home page + 4 domain-grouped feature pages = 5 crisp horizontal pages.
 * - Swiping horizontally OR rotating the watch crown flips pages smoothly with draw-phase-only
 *   book-turn depth, spine shadow, and zero per-frame recomposition.
 */
@Composable
fun HomeHubScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    readerPreferences: ReaderPreferences,
    initialPageIndex: Int = 0,
    onActivePageChanged: (Int) -> Unit = {},
    onOpenBookshelf: () -> Unit,
    onOpenBook: (Long) -> Unit,
    onOpenBookToc: (Long) -> Unit = onOpenBook,
    onOpenOnlineSearch: () -> Unit,
    onOpenWebBrowser: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenBooksLink: () -> Unit,
    onOpenWifiTransfer: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenCustomLinks: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenDeviceAdapt: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenWebViewDownload: () -> Unit,
    onOpenCacheQueue: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val enabledSourceCount by sourceRepository.observeEnabledSourceCount().collectAsStateWithLifecycle(initialValue = 0)
    val persistedSettings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = null)
    val settings = persistedSettings ?: ReaderSettings()
    val webViewStatus by WebViewHealthManager.statusFlow.collectAsStateWithLifecycle()
    val webViewInstallProgress by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
    val updateState by WatchUpdateManager.stateFlow.collectAsStateWithLifecycle()
    val cacheQueueSnapshot by OnlineCacheQueueManager.snapshotFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)
    val latestOnPageChanged by rememberUpdatedState(onActivePageChanged)
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    // Deferred silent autonomous background update check: runs at most once per app session
    // after DataStore emits persisted settings and WatchReaderApp's startup migration settles.
    val latestPersistedSettings by rememberUpdatedState(persistedSettings)
    LaunchedEffect(Unit) {
        if (startupUpdateCheckCompletedInSession) return@LaunchedEffect
        val loaded = snapshotFlow { persistedSettings }.filterNotNull().first()
        delay(if (lowSpec) 1800L else 600L)
        val currentLoaded = latestPersistedSettings ?: loaded
        if (!startupUpdateCheckCompletedInSession &&
            currentLoaded.autoCheckUpdates &&
            currentLoaded.updateManifestUrl.isNotBlank()
        ) {
            startupUpdateCheckCompletedInSession = true
            WatchUpdateManager.checkForUpdate(context, currentLoaded.updateManifestUrl, silent = true)
        }
    }

    val config = LocalConfiguration.current
    val displayMetrics = context.resources.displayMetrics
    val detected = remember(
        config.isScreenRound,
        config.screenWidthDp,
        config.screenHeightDp,
        config.densityDpi,
        displayMetrics.widthPixels,
        displayMetrics.heightPixels
    ) {
        WatchDeviceDetector.detect(config, displayMetrics)
    }
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var showFirstLaunchCard by remember { mutableStateOf(false) }
    var initialPresetAppliedInSession by remember { mutableStateOf(false) }

    // Automatic first-launch device & screen-shape detection (strictly waits for persistedSettings != null)
    LaunchedEffect(persistedSettings, detected) {
        val loaded = persistedSettings ?: return@LaunchedEffect
        if (loaded.firstLaunchDetected) {
            showFirstLaunchCard = false
        } else if (!initialPresetAppliedInSession) {
            initialPresetAppliedInSession = true
            readerPreferences.applyInitialDevicePreset(
                preset = detected.matchedPreset,
                applyCrownDefaultsIfUnset = true,
                markConfirmed = false
            )
            showFirstLaunchCard = true
        }
    }

    val clampedInitial = initialPageIndex.coerceIn(0, HOME_PAGES.lastIndex)
    val pagerState = rememberPagerState(
        initialPage = clampedInitial,
        pageCount = { HOME_PAGES.size }
    )
    var crownTargetPage by remember { mutableIntStateOf(clampedInitial) }
    var lastHapticPage by remember { mutableIntStateOf(clampedInitial) }
    val crownStepper = remember { HomeCrownPagerStepper() }

    LaunchedEffect(settings.crownPageThreshold) {
        crownStepper.updateFromReaderThreshold(settings.crownPageThreshold)
    }

    // Keep crown target page & NavHost saved index synced when user swipes horizontally
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { settled ->
                crownTargetPage = settled
                latestOnPageChanged(settled)
                if (settled != lastHapticPage) {
                    lastHapticPage = settled
                    if (latestSettings.crownHapticsEnabled) {
                        CrownHaptics.tickPageTurn(context, view)
                    }
                }
            }
    }

    // Rotary crown turns horizontal pages smoothly just like flipping book pages
    LaunchedEffect(pagerState, lifecycleOwner, lowSpec) {
        var scrollAnimJob: Job? = null
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { raw ->
                if (showFirstLaunchCard) return@collect
                val s = latestSettings
                val directed = s.applyCrownDirection(raw.deltaPixels)
                val nextPage = crownStepper.onRotaryDelta(
                    directedDeltaPx = directed,
                    uptimeMillis = raw.uptimeMillis,
                    currentTargetPage = crownTargetPage,
                    pageCount = HOME_PAGES.size
                )
                if (nextPage != null) {
                    crownTargetPage = nextPage
                    lastHapticPage = nextPage
                    latestOnPageChanged(nextPage)
                    if (s.crownHapticsEnabled) CrownHaptics.tickPageTurn(context, view)
                    scrollAnimJob?.cancel()
                    scrollAnimJob = launch {
                        pagerState.animateScrollToPage(
                            page = nextPage,
                            animationSpec = WatchMotion.pagerCrownSpec(lowSpec)
                        )
                    }
                }
            }
        }
    }

    val recentBook = books.firstOrNull()
    val localCount = remember(books) { books.count { !it.isOnlineBook } }
    val onlineCount = remember(books) { books.count { it.isOnlineBook } }

    val pagerFlingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        snapPositionalThreshold = 0.25f,
        snapAnimationSpec = WatchMotion.pagerSnapSpec(lowSpec)
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        HorizontalPager(
            state = pagerState,
            key = { HOME_PAGES[it].ordinal },
            beyondViewportPageCount = 1,
            flingBehavior = pagerFlingBehavior,
            userScrollEnabled = !showFirstLaunchCard,
            modifier = Modifier.fillMaxSize()
        ) { pageIndex ->
            val page = HOME_PAGES[pageIndex]

            // ZERO offscreen FBOs (alpha stays 1f, no 3D rotationY rebuild) + ZERO per-frame
            // Brush/Shader allocations (pre-baked once in drawWithCache and translated via GPU)!
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val offset = pagerState.getOffsetDistanceInPages(pageIndex)
                        if (offset > 0.001f && offset < 0.999f) {
                            // Subtle underneath page parallax like a real book leaf emerging beneath
                            translationX = -offset * size.width * 0.12f
                        }
                    }
                    .drawWithCache {
                        val baseShadowW = (size.width * 0.14f).coerceAtLeast(1f)
                        val cachedShadowBrush = Brush.horizontalGradient(
                            colors = HomeFlipShadowColors,
                            startX = 0f,
                            endX = baseShadowW
                        )
                        val baseCurlW = (size.width * 0.075f).coerceAtLeast(1f)
                        val cachedCurlBrush = Brush.horizontalGradient(
                            colors = HomeFlipCurlColors,
                            startX = 0f,
                            endX = baseCurlW
                        )
                        val gleamW = 1.4f * density
                        onDrawWithContent {
                            drawContent()
                            val offset = pagerState.getOffsetDistanceInPages(pageIndex)
                            val absOffset = abs(offset).coerceIn(0f, 1f)
                            if (absOffset > 0.01f && absOffset < 0.99f) {
                                val arch = sin(absOffset * PI).toFloat().coerceIn(0f, 1f)
                                if (offset > 0f) {
                                    // Pure OLED ambient dimming quad (0 offscreen FBOs!)
                                    drawRect(Color.Black.copy(alpha = absOffset * 0.36f))
                                    val shadowW = (arch * baseShadowW).coerceAtLeast(4f)
                                    val sx = (shadowW / baseShadowW).coerceAtLeast(0.01f)
                                    withTransform({
                                        scale(scaleX = sx, scaleY = 1f, pivot = Offset.Zero)
                                    }) {
                                        drawRect(
                                            brush = cachedShadowBrush,
                                            topLeft = Offset.Zero,
                                            size = Size(baseShadowW, size.height)
                                        )
                                    }
                                } else if (offset < 0f && !lowSpec) {
                                    val lipW = (arch * baseCurlW).coerceAtLeast(3f)
                                    val lipLeft = (size.width - lipW).coerceAtLeast(0f)
                                    val sx = (lipW / baseCurlW).coerceAtLeast(0.01f)
                                    withTransform({
                                        translate(left = lipLeft, top = 0f)
                                        scale(scaleX = sx, scaleY = 1f, pivot = Offset.Zero)
                                    }) {
                                        drawRect(
                                            brush = cachedCurlBrush,
                                            topLeft = Offset.Zero,
                                            size = Size(baseCurlW, size.height)
                                        )
                                    }
                                    drawRect(
                                        color = Color(0xFFDCE7FA).copy(alpha = arch * 0.42f),
                                        topLeft = Offset((size.width - gleamW).coerceAtLeast(0f), 0f),
                                        size = Size(gleamW, size.height)
                                    )
                                }
                            }
                        }
                    }
            ) {
                HorizontalHomePageScaffold(
                    page = page,
                    pageIndex = pageIndex,
                    totalPages = HOME_PAGES.size,
                    shapeSpec = shapeSpec,
                    recentBook = recentBook,
                    totalBookCount = books.size,
                    localCount = localCount,
                    onlineCount = onlineCount,
                    enabledSourceCount = enabledSourceCount,
                    settings = settings,
                    webViewStatus = webViewStatus,
                    webViewInstallProgress = webViewInstallProgress,
                    updateState = updateState,
                    cacheQueueSnapshot = cacheQueueSnapshot,
                    onJumpToPage = { idx ->
                        crownTargetPage = idx
                        latestOnPageChanged(idx)
                        scope.launch {
                            pagerState.animateScrollToPage(
                                page = idx,
                                animationSpec = WatchMotion.pagerCrownSpec(lowSpec)
                            )
                        }
                    },
                    onOpenBookshelf = onOpenBookshelf,
                    onOpenBook = onOpenBook,
                    onOpenBookToc = onOpenBookToc,
                    onOpenOnlineSearch = onOpenOnlineSearch,
                    onOpenWebBrowser = onOpenWebBrowser,
                    onOpenSources = onOpenSources,
                    onOpenBooksLink = onOpenBooksLink,
                    onOpenWifiTransfer = onOpenWifiTransfer,
                    onOpenLocalFiles = onOpenLocalFiles,
                    onOpenStorage = onOpenStorage,
                    onOpenCustomLinks = onOpenCustomLinks,
                    onOpenCalibration = onOpenCalibration,
                    onOpenDeviceAdapt = onOpenDeviceAdapt,
                    onOpenBrowserSettings = onOpenBrowserSettings,
                    onOpenAppUpdate = onOpenAppUpdate,
                    onOpenWebViewDownload = onOpenWebViewDownload,
                    onOpenCacheQueue = onOpenCacheQueue
                )
            }
        }

        // Draw-phase-only bottom page indicator bounded to a compact bottom strip (90% smaller GPU dirty rect!):
        // - Round dials: curves along the exact bottom circular bezel arc using full screen diameter.
        // - Square watches: centered horizontal expanding pill bar.
        HorizontalPageDotIndicator(
            pagerState = pagerState,
            pageCount = HOME_PAGES.size,
            isRound = shapeSpec.isRound,
            roundDiameterDp = minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp).toFloat(),
            modifier = Modifier
                .fillMaxWidth()
                .height(if (shapeSpec.isRound) 40.dp else 18.dp)
                .align(Alignment.BottomCenter)
        )

        // First-launch one-time device adaptation overlay (never returns once confirmed)
        if (showFirstLaunchCard) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .verticalScroll(rememberScrollState())
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                WatchOverlayEntrance(
                    entranceKey = showFirstLaunchCard,
                    applyScale = true,
                    slideFromTop = false,
                    lowSpec = lowSpec
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(HeroCardShape)
                            .background(WatchPalette.CardSurfaceFlat)
                            .border(0.9.dp, WatchPalette.AccentGreen.copy(alpha = 0.65f), HeroCardShape)
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "已完成设备自动适配",
                            color = WatchPalette.AccentGreen,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = "设备：${detected.displayLabel}\n形状：${if (shapeSpec.isRound) "圆屏" else "方屏"} · ${shapeSpec.activePreset.displayName}",
                            color = WatchPalette.TextPrimary,
                            fontSize = 10.5.sp,
                            lineHeight = 14.5.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(9.dp))
                        CompactActionPill(
                            text = "确认使用当前适配",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                showFirstLaunchCard = false
                                scope.launch { readerPreferences.markFirstLaunchConfirmed() }
                            }
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        CompactActionPill(
                            text = "切换品牌/方圆预设",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                showFirstLaunchCard = false
                                scope.launch { readerPreferences.markFirstLaunchConfirmed() }
                                onOpenDeviceAdapt()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HorizontalHomePageScaffold(
    page: HomeHorizontalPage,
    pageIndex: Int,
    totalPages: Int,
    shapeSpec: ScreenShapeSpec,
    recentBook: BookEntity?,
    totalBookCount: Int,
    localCount: Int,
    onlineCount: Int,
    enabledSourceCount: Int,
    settings: ReaderSettings,
    webViewStatus: WebViewHealthStatus,
    webViewInstallProgress: WebViewInstallProgress,
    updateState: WatchUpdateState,
    cacheQueueSnapshot: OnlineCacheQueueSnapshot,
    onJumpToPage: (Int) -> Unit,
    onOpenBookshelf: () -> Unit,
    onOpenBook: (Long) -> Unit,
    onOpenBookToc: (Long) -> Unit,
    onOpenOnlineSearch: () -> Unit,
    onOpenWebBrowser: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenBooksLink: () -> Unit,
    onOpenWifiTransfer: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenCustomLinks: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenDeviceAdapt: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenWebViewDownload: () -> Unit,
    onOpenCacheQueue: () -> Unit
) {
    // Pure OLED black page background (zero full-screen vertical gradient overdraw during swipes!)
    val isCompactRound = shapeSpec.isRound && shapeSpec.screenWidthDp <= 200
    val headerTopPad = shapeSpec.homeHeaderTopDp
    val headerHPad = shapeSpec.homeHeaderHorizontalInsetDp
    val contentHPad = shapeSpec.homeContentHorizontalDp
    val contentBottomPad = shapeSpec.homeContentBottomDp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .padding(top = headerTopPad, bottom = contentBottomPad),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Circular-chord-safe top bar showing current horizontal page title + page counter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = headerHPad),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val headerText = if (page.isReadingHome) {
                if (isCompactRound) {
                    "腕阅 · ${shapeSpec.badgeText}"
                } else {
                    "腕阅 v${BuildConfig.VERSION_NAME} · ${shapeSpec.badgeText}"
                }
            } else {
                "${page.title} · $pageIndex/${(totalPages - 1).coerceAtLeast(1)}"
            }
            Text(
                text = headerText,
                color = if (page.isReadingHome) WatchPalette.AccentBlue else page.accentColor,
                fontSize = if (isCompactRound) 9.5.sp else 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(if (isCompactRound) 4.dp else 5.dp))

        // Main content area strictly inside circular chord safe-area box
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = contentHPad)
        ) {
        when (page) {
            HomeHorizontalPage.READING_HOME -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    StandaloneReadingHomePage(
                        recentBook = recentBook,
                        totalBookCount = totalBookCount,
                        localCount = localCount,
                        onlineCount = onlineCount,
                        isCompactRound = isCompactRound,
                        updateState = updateState,
                        cacheQueueSnapshot = cacheQueueSnapshot,
                        webViewStatus = webViewStatus,
                        webViewInstallProgress = webViewInstallProgress,
                        onOpenBook = onOpenBook,
                        onOpenBookToc = onOpenBookToc,
                        onOpenBookshelf = onOpenBookshelf,
                        onOpenOnlineSearch = onOpenOnlineSearch,
                        onOpenAppUpdate = onOpenAppUpdate,
                        onOpenCacheQueue = onOpenCacheQueue,
                        onOpenWebViewDownload = onOpenWebViewDownload,
                        onSwipeHintClick = { onJumpToPage(1) }
                    )
                }
            }

            HomeHorizontalPage.DISCOVER_SOURCES -> {
                FunctionGroupScrollColumn(isRound = shapeSpec.isRound, isCompactRound = isCompactRound) {
                    CompactHomeFeatureRow(
                        badge = "搜",
                        title = "线上搜书",
                        subtitle = "$enabledSourceCount 源聚合 · 作者精确 · 权重排序",
                        badgeColor = WatchPalette.AccentBlue,
                        compact = isCompactRound,
                        onClick = onOpenOnlineSearch
                    )
                    CompactHomeFeatureRow(
                        badge = "网",
                        title = "搜书浏览器",
                        subtitle = "全屏抓文 · 解除下载限制 · 历史记录",
                        badgeColor = WatchPalette.AccentPurple,
                        compact = isCompactRound,
                        onClick = onOpenWebBrowser
                    )
                    CompactHomeFeatureRow(
                        badge = "源",
                        title = "书源与网站中心",
                        subtitle = "压缩包 / JSON / Legado / 网站登录",
                        badgeColor = WatchPalette.AccentGreen,
                        compact = isCompactRound,
                        onClick = onOpenSources
                    )
                    CompactHomeFeatureRow(
                        badge = "书",
                        title = "书籍",
                        subtitle = "手机扫码或复制书籍链接 · 更多源",
                        badgeColor = WatchPalette.AccentAmber,
                        compact = isCompactRound,
                        onClick = onOpenBooksLink
                    )
                }
            }

            HomeHorizontalPage.IMPORT_CACHE -> {
                val cacheSub = when {
                    cacheQueueSnapshot.runningTask != null -> {
                        val rt = cacheQueueSnapshot.runningTask!!
                        "缓存中 ${rt.progressPercent}% (${rt.cachedCount}/${rt.totalTargetChapters}章)"
                    }
                    cacheQueueSnapshot.pausedCount > 0 ->
                        "${cacheQueueSnapshot.pausedCount} 本已暂停断点 · 点此续传"
                    settings.autoPreloadNextChapter ->
                        "断点队列 · 自动预读后 ${settings.autoPreloadChapterCount} 章"
                    else -> "整本后台队列 · 断点续传 · 预读设置"
                }
                FunctionGroupScrollColumn(isRound = shapeSpec.isRound, isCompactRound = isCompactRound) {
                    CompactHomeFeatureRow(
                        badge = "队",
                        title = "在线缓存队列",
                        subtitle = cacheSub,
                        badgeColor = if (cacheQueueSnapshot.pausedCount > 0 && cacheQueueSnapshot.runningTask == null) {
                            WatchPalette.AccentAmber
                        } else {
                            WatchPalette.AccentGreen
                        },
                        compact = isCompactRound,
                        progressFraction = cacheQueueSnapshot.runningTask?.progressFraction,
                        onClick = onOpenCacheQueue
                    )
                    CompactHomeFeatureRow(
                        badge = "传",
                        title = "Wi-Fi 无线助手",
                        subtitle = "扫码传书 · PDF 转书 · 导备忘录",
                        badgeColor = WatchPalette.AccentBlue,
                        compact = isCompactRound,
                        onClick = onOpenWifiTransfer
                    )
                    CompactHomeFeatureRow(
                        badge = "档",
                        title = "本地文件浏览",
                        subtitle = "扫描目录 · TXT / EPUB / 压缩包入架",
                        badgeColor = WatchPalette.AccentAmber,
                        compact = isCompactRound,
                        onClick = onOpenLocalFiles
                    )
                    CompactHomeFeatureRow(
                        badge = "链",
                        title = "链接备忘",
                        subtitle = "纯展示不跳转 · 一键复制转发",
                        badgeColor = WatchPalette.AccentGreen,
                        compact = isCompactRound,
                        onClick = onOpenCustomLinks
                    )
                }
            }

            HomeHorizontalPage.CROWN_DEVICE -> {
                FunctionGroupScrollColumn(isRound = shapeSpec.isRound, isCompactRound = isCompactRound) {
                    CompactHomeFeatureRow(
                        badge = "冠",
                        title = "表冠灵敏度校准",
                        subtitle = "翻页阈值 ${settings.crownPageThreshold.toInt()} · 滚速 ${settings.crownScrollSpeed.toInt()}${if (settings.invertCrownDirection) " · 反转" else ""}",
                        badgeColor = WatchPalette.AccentBlue,
                        compact = isCompactRound,
                        onClick = onOpenCalibration
                    )
                    CompactHomeFeatureRow(
                        badge = "表",
                        title = "设备与屏幕适配",
                        subtitle = "${shapeSpec.activePreset.displayName} · ${WatchPerfProfile.current.tierLabel}",
                        badgeColor = WatchPalette.AccentGreen,
                        compact = isCompactRound,
                        onClick = onOpenDeviceAdapt
                    )
                    CompactHomeFeatureRow(
                        badge = "清",
                        title = "存储与缓存清理",
                        subtitle = "释放手表在线章节与下载缓存空间",
                        badgeColor = Color(0xFF64748B),
                        compact = isCompactRound,
                        onClick = onOpenStorage
                    )
                }
            }

            HomeHorizontalPage.SYSTEM_UPDATE -> {
                val wvSubtitle = when {
                    webViewInstallProgress.stage == WebViewInstallStage.DOWNLOADING ->
                        "自主下载中 ${webViewInstallProgress.percent}% · 断点续传"
                    webViewInstallProgress.stage == WebViewInstallStage.PAUSED ->
                        "已暂停 ${webViewInstallProgress.percent}% · 点此续传"
                    webViewStatus is WebViewHealthStatus.Available -> {
                        val v = webViewStatus.majorVersion
                        if (v > 0) "系统 WebView v$v 已就绪" else "系统 WebView 已就绪"
                    }
                    else -> "后台下载校验 · 坏包自动删源重下"
                }
                val remote = updateState.manifest
                val hasNew = updateState.stage == UpdateStage.UPDATE_AVAILABLE && remote != null
                FunctionGroupScrollColumn(isRound = shapeSpec.isRound, isCompactRound = isCompactRound) {
                    CompactHomeFeatureRow(
                        badge = "W",
                        title = "WebView 独立下载",
                        subtitle = wvSubtitle,
                        badgeColor = if (webViewStatus.isReady) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                        compact = isCompactRound,
                        onClick = onOpenWebViewDownload
                    )
                    CompactHomeFeatureRow(
                        badge = "设",
                        title = "浏览器与镜像设置",
                        subtitle = "菜单球 · ${if (settings.browserDefaultDesktop) "桌面模式" else "移动模式"} · 主页镜像",
                        badgeColor = WatchPalette.AccentPurple,
                        compact = isCompactRound,
                        onClick = onOpenBrowserSettings
                    )
                    CompactHomeFeatureRow(
                        badge = "更",
                        title = if (hasNew) "发现新版本 v${remote!!.versionName}" else "线上自主更新",
                        subtitle = if (hasNew) "点此自主校验并在线安装更新" else "当前 v${BuildConfig.VERSION_NAME} · 检查线上更新",
                        badgeColor = WatchPalette.AccentBlue,
                        compact = isCompactRound,
                        onClick = onOpenAppUpdate
                    )
                    if (hasNew && remote!!.changelog.isNotBlank()) {
                        ExpandableChangelogBox(
                            title = "更新描述",
                            changelog = remote.changelog,
                            defaultExpanded = false
                        )
                    }
                    // Author credit & non-commercial notice preserved intact on System page
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = buildAnnotatedString {
                                withStyle(SpanStyle(color = WatchPalette.TextSecondary)) { append("作者：") }
                                withStyle(SpanStyle(color = WatchPalette.AuthorGreen, fontWeight = FontWeight.Bold)) {
                                    append("@b站叫我陈大爷就好")
                                }
                            },
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "不可商用！！！纯为爱发电！！！",
                            color = WatchPalette.AccentAmber,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        }
    }
}

/**
 * Standalone Reading Home Page (Page 0):
 * Dedicated strictly to reading — Continue Reading hero + My Bookshelf entry, with optional
 * single-line alert pill for live OTA updates / background cache / WebView setup.
 */
@Composable
private fun StandaloneReadingHomePage(
    recentBook: BookEntity?,
    totalBookCount: Int,
    localCount: Int,
    onlineCount: Int,
    isCompactRound: Boolean,
    updateState: WatchUpdateState,
    cacheQueueSnapshot: OnlineCacheQueueSnapshot,
    webViewStatus: WebViewHealthStatus,
    webViewInstallProgress: WebViewInstallProgress,
    onOpenBook: (Long) -> Unit,
    onOpenBookToc: (Long) -> Unit,
    onOpenBookshelf: () -> Unit,
    onOpenOnlineSearch: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenCacheQueue: () -> Unit,
    onOpenWebViewDownload: () -> Unit,
    onSwipeHintClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val liveCache = cacheQueueSnapshot.runningTask
        when {
            updateState.stage == UpdateStage.UPDATE_AVAILABLE && updateState.manifest != null -> {
                HomeAlertPill(
                    text = "发现新版本 v${updateState.manifest.versionName} · 点此升级 ›",
                    color = WatchPalette.AccentBlue,
                    onClick = onOpenAppUpdate
                )
            }
            liveCache != null -> {
                HomeAlertPill(
                    text = "后台缓存 ${liveCache.progressPercent}% (${liveCache.cachedCount}/${liveCache.totalTargetChapters}章) ›",
                    color = WatchPalette.AccentGreen,
                    onClick = onOpenCacheQueue
                )
            }
            webViewStatus.needsAction && webViewInstallProgress.stage != WebViewInstallStage.DECLINED -> {
                HomeAlertPill(
                    text = "缺少/需升级 WebView · 点此处理 ›",
                    color = WatchPalette.AccentAmber,
                    onClick = onOpenWebViewDownload
                )
            }
        }

        if (recentBook != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .watchTactilePress { onOpenBook(recentBook.id) }
                    .clip(HeroCardShape)
                    .background(WatchPalette.CardSurfaceFlat)
                    .border(0.9.dp, WatchPalette.AccentBlue.copy(alpha = 0.58f), HeroCardShape)
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "继续阅读",
                        color = WatchPalette.AccentBlue,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (recentBook.isOnlineBook) "在线 · ${recentBook.progressPercent}%"
                        else "${recentBook.format} · ${recentBook.progressPercent}%",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = recentBook.title,
                    color = WatchPalette.TextPrimary,
                    fontSize = if (isCompactRound) 13.sp else 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = if (isCompactRound) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "第 ${recentBook.currentChapterIndex + 1} / ${recentBook.totalChapters.coerceAtLeast(1)} 章",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "选章 ›",
                        color = WatchPalette.AccentGreen,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(StatusChipShape)
                            .background(WatchPalette.AccentGreen.copy(alpha = 0.16f))
                            .clickable { onOpenBookToc(recentBook.id) }
                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                IosProgressBar(
                    progress = recentBook.progressPercent / 100f,
                    color = WatchPalette.AccentBlue
                )
            }

            // Dedicated Bookshelf entry right below Continue Reading
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .watchTactilePress(onClick = onOpenBookshelf)
                    .clip(CompactRowShape)
                    .background(WatchPalette.CardSurfaceFlat)
                    .border(0.8.dp, WatchPalette.BevelBorderFlat, CompactRowShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "我的书架",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "共 $totalBookCount 本（本地 $localCount · 在线 $onlineCount）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "打开 ›",
                    color = WatchPalette.AccentBlue,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(HeroCardShape)
                    .background(WatchPalette.CardSurfaceFlat)
                    .border(0.9.dp, WatchPalette.AccentBlue.copy(alpha = 0.5f), HeroCardShape)
                    .padding(horizontal = 11.dp, vertical = 11.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "书架暂无书籍",
                    color = WatchPalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "点下方搜书找书，或横滑/旋冠访问 4 页功能",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CompactActionPill(
                        text = "去搜书",
                        accent = true,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenOnlineSearch
                    )
                    CompactActionPill(
                        text = "进书架",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenBookshelf
                    )
                }
            }
        }

        Text(
            text = "左滑或旋冠进入功能页 ›",
            color = WatchPalette.TextSecondary.copy(alpha = 0.78f),
            fontSize = 9.5.sp,
            modifier = Modifier.clickable(onClick = onSwipeHintClick)
        )
    }
}

@Composable
private fun FunctionGroupScrollColumn(
    isRound: Boolean,
    isCompactRound: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(if (isCompactRound) 4.5.dp else 5.5.dp)
    ) {
        content()
        Spacer(modifier = Modifier.height(if (isRound) 12.dp else 4.dp))
    }
}

@Composable
private fun CompactHomeFeatureRow(
    badge: String,
    title: String,
    subtitle: String,
    badgeColor: Color,
    compact: Boolean = false,
    progressFraction: Float? = null,
    onClick: () -> Unit
) {
    val badgeSize = if (compact) 21.dp else 23.dp
    // Zero-shader solid OLED badge: avoids allocating 14 verticalGradient shaders during horizontal swipes
    val badgeMod = Modifier
        .size(badgeSize)
        .clip(MiniBadgeShape)
        .background(badgeColor)
        .border(0.5.dp, Color(0x44FFFFFF), MiniBadgeShape)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .watchTactilePress(onClick = onClick)
            .clip(CompactRowShape)
            .background(WatchPalette.CardSurfaceFlat)
            .border(0.75.dp, WatchPalette.BevelBorderFlat, CompactRowShape)
            .padding(horizontal = if (compact) 7.dp else 9.dp, vertical = if (compact) 5.5.dp else 6.5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = badgeMod, contentAlignment = Alignment.Center) {
                Text(
                    text = badge,
                    color = Color.White,
                    fontSize = if (compact) 10.sp else 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.width(if (compact) 6.dp else 7.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = WatchPalette.TextPrimary,
                    fontSize = if (compact) 11.sp else 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        color = WatchPalette.TextSecondary,
                        fontSize = if (compact) 8.8.sp else 9.2.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = "›",
                color = WatchPalette.TextSecondary,
                fontSize = if (compact) 12.sp else 13.5.sp,
                modifier = Modifier.padding(start = 3.dp)
            )
        }
        if (progressFraction != null) {
            Spacer(modifier = Modifier.height(3.5.dp))
            IosProgressBar(progress = progressFraction, color = badgeColor)
        }
    }
}

@Composable
private fun HomeAlertPill(
    text: String,
    color: Color,
    onClick: () -> Unit
) {
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val pulseAlphaState: State<Float>? = if (WatchMotion.allowAmbientPulse(lowSpec)) {
        val transition = rememberInfiniteTransition(label = "home_alert_pulse")
        transition.animateFloat(
            initialValue = WatchMotion.AMBIENT_PULSE_MIN_ALPHA,
            targetValue = WatchMotion.AMBIENT_PULSE_MAX_ALPHA,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = WatchMotion.AMBIENT_PULSE_DURATION_MS,
                    easing = FastOutSlowInEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "home_alert_alpha"
        )
    } else {
        null
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .watchTactilePress(lowSpec = lowSpec, onClick = onClick)
            .clip(StatusChipShape)
            .background(color.copy(alpha = 0.16f))
            .drawBehind {
                val pulseAlpha = pulseAlphaState?.value ?: 0.55f
                val cornerPx = 9.dp.toPx()
                drawRoundRect(
                    color = color.copy(alpha = pulseAlpha * 0.68f),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    style = Stroke(width = 0.8.dp.toPx())
                )
                val dotRadius = 2.1.dp.toPx()
                drawCircle(
                    color = color.copy(alpha = pulseAlpha),
                    radius = dotRadius,
                    center = Offset(7.5.dp.toPx() + dotRadius, size.height / 2f)
                )
            }
            .padding(start = 15.dp, end = 8.dp, top = 3.5.dp, bottom = 3.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Draw-phase-only bottom page indicator (0 recompositions during horizontal page flips):
 * - Round dials: curves the 5 page indicators cleanly along the bottom circular bezel arc,
 *   rendering the active page as a glowing curved arc pill so even 360px dials have zero clipping.
 * - Square watches: renders a centered horizontal expanding pill bar along the bottom edge.
 */
@Composable
private fun HorizontalPageDotIndicator(
    pagerState: PagerState,
    pageCount: Int,
    isRound: Boolean,
    roundDiameterDp: Float,
    modifier: Modifier = Modifier
) {
    val inactiveColor = Color(0x45FFFFFF)
    val activeColor = WatchPalette.AccentBlue
    val widths = remember(pageCount) { FloatArray(pageCount) }

    Canvas(modifier = modifier) {
        if (pageCount <= 1) return@Canvas
        val exactPage = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
            .coerceIn(0f, (pageCount - 1).toFloat())

        if (isRound) {
            val dotRadius = 2.2.dp.toPx()
            val strokePx = 3.8.dp.toPx()
            val bezelInset = 9.dp.toPx()
            val fullDiameter = maxOf(size.width, roundDiameterDp.dp.toPx())
            val arcDiameter = (fullDiameter - bezelInset * 2f).coerceAtLeast(60f)
            val r = arcDiameter / 2f
            val cx = size.width / 2f
            // Strip sits at bottom of full circular watch dial -> circle center lies above this strip
            val cy = size.height - fullDiameter / 2f
            val arcTopLeft = Offset(cx - r, cy - r)
            val arcSize = Size(arcDiameter, arcDiameter)

            val stepDeg = 8.2f
            val spanDeg = stepDeg * (pageCount - 1)
            val leftStartDeg = 90f + spanDeg / 2f

            for (i in 0 until pageCount) {
                val deg = leftStartDeg - i * stepDeg
                val rad = deg * (PI / 180.0)
                val px = cx + (r * cos(rad)).toFloat()
                val py = cy + (r * sin(rad)).toFloat()
                val proximity = (1f - abs(exactPage - i)).coerceIn(0f, 1f)
                drawCircle(
                    color = inactiveColor,
                    radius = dotRadius * (1f + 0.45f * proximity),
                    center = Offset(px, py)
                )
            }

            val activeCenterDeg = leftStartDeg - exactPage * stepDeg
            val swipeStretch = (abs(pagerState.currentPageOffsetFraction) * 2f).coerceIn(0f, 1f)
            val activeSweepDeg = 7.2f + (13.5f - 7.2f) * swipeStretch
            drawArc(
                color = activeColor,
                startAngle = activeCenterDeg - activeSweepDeg / 2f,
                sweepAngle = activeSweepDeg,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        } else {
            val dotSize = 4.5.dp.toPx()
            val activePillW = 13.dp.toPx()
            val spacing = 5.dp.toPx()

            var totalW = 0f
            for (idx in 0 until pageCount) {
                val proximity = (1f - abs(exactPage - idx)).coerceIn(0f, 1f)
                val w = dotSize + (activePillW - dotSize) * proximity
                widths[idx] = w
                totalW += w
            }
            totalW += spacing * (pageCount - 1)

            var x = (size.width - totalW) / 2f
            val cy = size.height / 2f
            val radius = CornerRadius(dotSize / 2f, dotSize / 2f)

            for (i in 0 until pageCount) {
                val w = widths[i]
                val proximity = (1f - abs(exactPage - i)).coerceIn(0f, 1f)
                val color = if (proximity > 0.35f) {
                    activeColor.copy(alpha = 0.45f + 0.55f * proximity)
                } else {
                    inactiveColor
                }
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, cy - dotSize / 2f),
                    size = Size(w, dotSize),
                    cornerRadius = radius
                )
                x += w + spacing
            }
        }
    }
}
