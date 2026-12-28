package com.watchreader.ui.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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
import com.watchreader.ui.theme.ScreenShapeSpec
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import com.watchreader.ui.update.ExpandableChangelogBox
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

@Immutable
enum class HomeFeaturePageId(
    val shortTitle: String,
    val badge: String,
    val accentColor: Color
) {
    CONTINUE_READING("继续阅读", "阅", WatchPalette.AccentBlue),
    BOOKSHELF("我的书架", "架", WatchPalette.AccentBlue),
    ONLINE_SEARCH("线上搜书", "搜", WatchPalette.AccentBlue),
    WEB_BROWSER("搜书浏览器", "网", WatchPalette.AccentPurple),
    SOURCES("书源与网站", "源", WatchPalette.AccentGreen),
    BOOKS_LINK("书籍", "书", WatchPalette.AccentAmber),
    CACHE_QUEUE("在线缓存队列", "队", WatchPalette.AccentGreen),
    WIFI_TRANSFER("Wi-Fi 助手", "传", WatchPalette.AccentBlue),
    LOCAL_FILES("本地文件", "档", WatchPalette.AccentAmber),
    CUSTOM_LINKS("链接备忘", "链", WatchPalette.AccentGreen),
    STORAGE("存储与清理", "清", Color(0xFF64748B)),
    CALIBRATION("表冠校准", "冠", WatchPalette.AccentBlue),
    DEVICE_ADAPT("设备与适配", "表", WatchPalette.AccentGreen),
    WEBVIEW_DOWNLOAD("WebView下载", "W", WatchPalette.AccentAmber),
    BROWSER_SETTINGS("浏览器设置", "设", WatchPalette.AccentPurple),
    APP_UPDATE_ABOUT("更新与关于", "更", WatchPalette.AccentBlue)
}

private val ALL_HOME_PAGES: List<HomeFeaturePageId> = HomeFeaturePageId.entries
private val HeroBadgeShape = RoundedCornerShape(14.dp)
private val StatusChipShape = RoundedCornerShape(10.dp)
private val PageCardShape = RoundedCornerShape(16.dp)

/**
 * WatchReader Standalone Crown-Navigable Feature Pages Hub:
 * - Every feature has its own dedicated full-screen visitable page inside a high-performance
 *   [VerticalPager] (beyondViewportPageCount = 1), eliminating cramped lists and text clipping
 *   on both 466x466 round dials and square watches.
 * - Rotary crown steps crisply page-by-page via [HomeCrownPagerStepper] with rapid-spin target
 *   tracking and zero per-frame recomposition (all depth/scale/rail animations run exclusively
 *   in GPU draw phase).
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

    // Silent autonomous background update check ONLY after DataStore has emitted persisted settings
    var startupUpdateChecked by remember { mutableStateOf(false) }
    LaunchedEffect(persistedSettings) {
        val loaded = persistedSettings ?: return@LaunchedEffect
        if (!startupUpdateChecked && loaded.autoCheckUpdates && loaded.updateManifestUrl.isNotBlank()) {
            startupUpdateChecked = true
            WatchUpdateManager.checkForUpdate(context, loaded.updateManifestUrl, silent = true)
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

    val clampedInitial = initialPageIndex.coerceIn(0, ALL_HOME_PAGES.lastIndex)
    val pagerState = rememberPagerState(
        initialPage = clampedInitial,
        pageCount = { ALL_HOME_PAGES.size }
    )
    var crownTargetPage by remember { mutableIntStateOf(clampedInitial) }
    val crownStepper = remember { HomeCrownPagerStepper() }

    LaunchedEffect(settings.crownPageThreshold) {
        crownStepper.updateFromReaderThreshold(settings.crownPageThreshold)
    }

    // Keep crown target page & NavHost saved index synced when user swipes via touch
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { settled ->
                crownTargetPage = settled
                latestOnPageChanged(settled)
            }
    }

    // Crisp crown-driven page-by-page navigation with rapid-spin target tracking & zero dropped clicks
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
                    pageCount = ALL_HOME_PAGES.size
                )
                if (nextPage != null) {
                    crownTargetPage = nextPage
                    latestOnPageChanged(nextPage)
                    if (s.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                    scrollAnimJob?.cancel()
                    scrollAnimJob = launch {
                        val animSpec = if (lowSpec) {
                            tween<Float>(durationMillis = 155, easing = FastOutSlowInEasing)
                        } else {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        }
                        pagerState.animateScrollToPage(page = nextPage, animationSpec = animSpec)
                    }
                }
            }
        }
    }

    val recentBook = books.firstOrNull()
    val localCount = remember(books) { books.count { !it.isOnlineBook } }
    val onlineCount = remember(books) { books.count { it.isOnlineBook } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        VerticalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize()
        ) { pageIndex ->
            val pageId = ALL_HOME_PAGES[pageIndex]
            val nextPageTitle = ALL_HOME_PAGES.getOrNull(pageIndex + 1)?.shortTitle
            val prevPageTitle = ALL_HOME_PAGES.getOrNull(pageIndex - 1)?.shortTitle

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // Draw-phase-only 3D-inspired depth/scale transition (0 recompositions!)
                        val offset = pagerState.getOffsetDistanceInPages(pageIndex)
                        val absOffset = abs(offset).coerceIn(0f, 1f)
                        if (lowSpec) {
                            alpha = 1f - absOffset * 0.55f
                        } else {
                            val scale = 1f - absOffset * 0.12f
                            scaleX = scale
                            scaleY = scale
                            alpha = 1f - absOffset * 0.65f
                            translationY = offset * size.height * 0.06f
                        }
                    }
            ) {
                StandaloneFeaturePageContent(
                    pageId = pageId,
                    pageIndex = pageIndex,
                    totalPages = ALL_HOME_PAGES.size,
                    nextPageTitle = nextPageTitle,
                    prevPageTitle = prevPageTitle,
                    shapeSpec = shapeSpec,
                    lowSpec = lowSpec,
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
                    onJumpToPage = { targetIdx ->
                        crownTargetPage = targetIdx
                        scope.launch { pagerState.animateScrollToPage(targetIdx) }
                    },
                    onOpenBookshelf = onOpenBookshelf,
                    onOpenBook = onOpenBook,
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

        // Draw-phase-only bezel page rail indicator (arc on round watches, vertical bar on square watches)
        WatchFeaturePageRailIndicator(
            pagerState = pagerState,
            pageCount = ALL_HOME_PAGES.size,
            isRound = shapeSpec.isRound,
            modifier = Modifier.fillMaxSize()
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
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PageCardShape)
                        .background(WatchPalette.CardSurfaceFlat)
                        .border(0.9.dp, WatchPalette.AccentGreen.copy(alpha = 0.65f), PageCardShape)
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

@Composable
private fun StandaloneFeaturePageContent(
    pageId: HomeFeaturePageId,
    pageIndex: Int,
    totalPages: Int,
    nextPageTitle: String?,
    prevPageTitle: String?,
    shapeSpec: ScreenShapeSpec,
    lowSpec: Boolean,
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
    val accent = when (pageId) {
        HomeFeaturePageId.WEBVIEW_DOWNLOAD ->
            if (webViewStatus.isReady) WatchPalette.AccentGreen else WatchPalette.AccentAmber
        HomeFeaturePageId.CACHE_QUEUE ->
            if (cacheQueueSnapshot.runningTask != null) WatchPalette.AccentGreen
            else if (cacheQueueSnapshot.pausedCount > 0) WatchPalette.AccentAmber
            else WatchPalette.AccentGreen
        else -> pageId.accentColor
    }

    // Subtle OLED radial glow at top on standard tier; pure black zero-shader on Android 7 low-spec
    val bgModifier = if (lowSpec) {
        Modifier.background(WatchPalette.PureBlack)
    } else {
        val pageGlowBrush = remember(accent) {
            Brush.verticalGradient(
                colors = listOf(
                    accent.copy(alpha = 0.18f),
                    WatchPalette.PureBlack,
                    WatchPalette.PureBlack
                )
            )
        }
        Modifier.background(pageGlowBrush)
    }

    val hPad = if (shapeSpec.isRound) shapeSpec.modalHorizontalDp else shapeSpec.listHorizontalDp
    val topPad = if (shapeSpec.isRound) (shapeSpec.readerTopDp + 2.dp) else 10.dp
    val bottomPad = if (shapeSpec.isRound) (shapeSpec.readerBottomDp + 2.dp) else 10.dp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(bgModifier)
            .padding(start = hPad, end = hPad + 6.dp, top = topPad, bottom = bottomPad),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top mini index indicator (contracted safely inside circular top chord)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.readerHeaderInsetDp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (pageIndex == 0) {
                    "腕阅 v${BuildConfig.VERSION_NAME} · ${shapeSpec.badgeText}"
                } else {
                    "${pageIndex + 1} / $totalPages · 旋冠切换"
                },
                color = if (pageIndex == 0) WatchPalette.AccentBlue else WatchPalette.TextSecondary,
                fontSize = 9.5.sp,
                fontWeight = if (pageIndex == 0) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Center hero body tailored for each standalone feature page
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            when (pageId) {
                HomeFeaturePageId.CONTINUE_READING -> {
                    ContinueReadingHeroPage(
                        recentBook = recentBook,
                        lowSpec = lowSpec,
                        updateState = updateState,
                        cacheQueueSnapshot = cacheQueueSnapshot,
                        webViewStatus = webViewStatus,
                        webViewInstallProgress = webViewInstallProgress,
                        onOpenBook = onOpenBook,
                        onOpenOnlineSearch = onOpenOnlineSearch,
                        onOpenBookshelf = onOpenBookshelf,
                        onOpenAppUpdate = onOpenAppUpdate,
                        onOpenCacheQueue = onOpenCacheQueue,
                        onOpenWebViewDownload = onOpenWebViewDownload
                    )
                }

                HomeFeaturePageId.APP_UPDATE_ABOUT -> {
                    UpdateAndAboutFeaturePage(
                        updateState = updateState,
                        lowSpec = lowSpec,
                        onOpenAppUpdate = onOpenAppUpdate
                    )
                }

                else -> {
                    StandardFeaturePageCard(
                        pageId = pageId,
                        accent = accent,
                        lowSpec = lowSpec,
                        totalBookCount = totalBookCount,
                        localCount = localCount,
                        onlineCount = onlineCount,
                        enabledSourceCount = enabledSourceCount,
                        settings = settings,
                        shapeSpec = shapeSpec,
                        webViewStatus = webViewStatus,
                        webViewInstallProgress = webViewInstallProgress,
                        cacheQueueSnapshot = cacheQueueSnapshot,
                        onPrimaryAction = when (pageId) {
                            HomeFeaturePageId.BOOKSHELF -> onOpenBookshelf
                            HomeFeaturePageId.ONLINE_SEARCH -> onOpenOnlineSearch
                            HomeFeaturePageId.WEB_BROWSER -> onOpenWebBrowser
                            HomeFeaturePageId.SOURCES -> onOpenSources
                            HomeFeaturePageId.BOOKS_LINK -> onOpenBooksLink
                            HomeFeaturePageId.CACHE_QUEUE -> onOpenCacheQueue
                            HomeFeaturePageId.WIFI_TRANSFER -> onOpenWifiTransfer
                            HomeFeaturePageId.LOCAL_FILES -> onOpenLocalFiles
                            HomeFeaturePageId.CUSTOM_LINKS -> onOpenCustomLinks
                            HomeFeaturePageId.STORAGE -> onOpenStorage
                            HomeFeaturePageId.CALIBRATION -> onOpenCalibration
                            HomeFeaturePageId.DEVICE_ADAPT -> onOpenDeviceAdapt
                            HomeFeaturePageId.WEBVIEW_DOWNLOAD -> onOpenWebViewDownload
                            HomeFeaturePageId.BROWSER_SETTINGS -> onOpenBrowserSettings
                            else -> onOpenBookshelf
                        }
                    )
                }
            }
        }

        // Bottom next-page cue (tappable too for quick stepping without spinning!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.readerHeaderInsetDp)
                .clickable(enabled = nextPageTitle != null || prevPageTitle != null) {
                    if (nextPageTitle != null) onJumpToPage(pageIndex + 1)
                    else onJumpToPage(0)
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (nextPageTitle != null) {
                    "↓ 下页：$nextPageTitle"
                } else {
                    "↑ 回到首页：继续阅读"
                },
                color = WatchPalette.TextSecondary.copy(alpha = 0.85f),
                fontSize = 9.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ContinueReadingHeroPage(
    recentBook: BookEntity?,
    lowSpec: Boolean,
    updateState: WatchUpdateState,
    cacheQueueSnapshot: OnlineCacheQueueSnapshot,
    webViewStatus: WebViewHealthStatus,
    webViewInstallProgress: WebViewInstallProgress,
    onOpenBook: (Long) -> Unit,
    onOpenOnlineSearch: () -> Unit,
    onOpenBookshelf: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenCacheQueue: () -> Unit,
    onOpenWebViewDownload: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Priority status pill (at most 1 compact pill so Hero card never overflows small round dials)
        val liveCache = cacheQueueSnapshot.runningTask
        when {
            updateState.stage == UpdateStage.UPDATE_AVAILABLE && updateState.manifest != null -> {
                StatusAlertChip(
                    text = "发现新版本 v${updateState.manifest.versionName} · 点此升级 ›",
                    color = WatchPalette.AccentBlue,
                    onClick = onOpenAppUpdate
                )
            }
            liveCache != null -> {
                StatusAlertChip(
                    text = "后台缓存 ${liveCache.progressPercent}% (${liveCache.cachedCount}/${liveCache.totalTargetChapters}章) ›",
                    color = WatchPalette.AccentGreen,
                    onClick = onOpenCacheQueue
                )
            }
            webViewStatus.needsAction && webViewInstallProgress.stage != WebViewInstallStage.DECLINED -> {
                StatusAlertChip(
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
                    .clip(PageCardShape)
                    .background(WatchPalette.CardSurfaceFlat)
                    .border(0.9.dp, WatchPalette.AccentBlue.copy(alpha = 0.55f), PageCardShape)
                    .clickable { onOpenBook(recentBook.id) }
                    .padding(horizontal = 11.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (recentBook.isOnlineBook) "在线续读 · ${recentBook.progressPercent}%"
                    else "${recentBook.format} 续读 · ${recentBook.progressPercent}%",
                    color = WatchPalette.AccentBlue,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = recentBook.title,
                    color = WatchPalette.TextPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "第 ${recentBook.currentChapterIndex + 1} / ${recentBook.totalChapters.coerceAtLeast(1)} 章",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.sp,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.height(6.dp))
                IosProgressBar(
                    progress = recentBook.progressPercent / 100f,
                    color = WatchPalette.AccentBlue
                )
            }
            CompactActionPill(
                text = "继续阅读 ›",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onOpenBook(recentBook.id) }
            )
        } else {
            FeatureHeroBadge(badge = "阅", accent = WatchPalette.AccentBlue, lowSpec = lowSpec)
            Text(
                text = "腕阅 WatchReader",
                color = WatchPalette.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Text(
                text = "转动表冠逐页访问全部功能\n翻页支持仿真书本翻页效果",
                color = WatchPalette.TextSecondary,
                fontSize = 10.5.sp,
                lineHeight = 14.5.sp,
                textAlign = TextAlign.Center
            )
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
}

@Composable
private fun StandardFeaturePageCard(
    pageId: HomeFeaturePageId,
    accent: Color,
    lowSpec: Boolean,
    totalBookCount: Int,
    localCount: Int,
    onlineCount: Int,
    enabledSourceCount: Int,
    settings: ReaderSettings,
    shapeSpec: ScreenShapeSpec,
    webViewStatus: WebViewHealthStatus,
    webViewInstallProgress: WebViewInstallProgress,
    cacheQueueSnapshot: OnlineCacheQueueSnapshot,
    onPrimaryAction: () -> Unit
) {
    val (title, subtitle, statusChip, ctaText) = when (pageId) {
        HomeFeaturePageId.BOOKSHELF -> Quad(
            "我的书架",
            "本地 $localCount 本 · 在线 $onlineCount 本\n支持书内检索与重新分章",
            "共 $totalBookCount 本藏书",
            "进入我的书架 ›"
        )
        HomeFeaturePageId.ONLINE_SEARCH -> Quad(
            "线上搜书",
            "多源聚合检索 · 作者精确匹配\n支持原著/外传/同人权重排序",
            "$enabledSourceCount 源已启用",
            "开始线上搜书 ›"
        )
        HomeFeaturePageId.WEB_BROWSER -> Quad(
            "搜书浏览器",
            "全屏抓文 · 解除下载限制\n支持断点续传与下载记录",
            "内置网页抓取",
            "打开搜书浏览器 ›"
        )
        HomeFeaturePageId.SOURCES -> Quad(
            "书源与网站中心",
            "导入压缩包 / JSON / Legado 规则\n支持网站登录与书源管理",
            "$enabledSourceCount 源已启用",
            "管理书源与网站 ›"
        )
        HomeFeaturePageId.BOOKS_LINK -> Quad(
            "书籍",
            "手机扫码或复制蓝奏云书籍链接\n纯展示 · 更多源下载入口",
            "专属书源链接",
            "打开书籍页面 ›"
        )
        HomeFeaturePageId.CACHE_QUEUE -> {
            val rt = cacheQueueSnapshot.runningTask
            val chip = when {
                rt != null -> "缓存中 ${rt.progressPercent}% (${rt.cachedCount}/${rt.totalTargetChapters}章)"
                cacheQueueSnapshot.pausedCount > 0 -> "${cacheQueueSnapshot.pausedCount} 本已暂停断点"
                settings.autoPreloadNextChapter -> "自动预读后 ${settings.autoPreloadChapterCount} 章"
                else -> "后台队列空闲"
            }
            Quad(
                "在线缓存队列",
                "整本后台队列 · 断点续传\n可配置自动预读下章数",
                chip,
                "管理缓存队列 ›"
            )
        }
        HomeFeaturePageId.WIFI_TRANSFER -> Quad(
            "Wi-Fi 无线助手",
            "手机扫码传书 · PDF 智能转书\n同步备忘录与导入书源",
            "局域网快传",
            "开启无线助手 ›"
        )
        HomeFeaturePageId.LOCAL_FILES -> Quad(
            "本地文件浏览",
            "扫描手表目录 · 逐本询问入架\n支持 TXT / EPUB / 压缩包",
            "本地扫描导入",
            "浏览本地文件 ›"
        )
        HomeFeaturePageId.CUSTOM_LINKS -> Quad(
            "链接备忘",
            "纯展示不跳转 · 一键复制转发\n保存常用小说站点备忘",
            "纯净备忘录",
            "打开链接备忘 ›"
        )
        HomeFeaturePageId.STORAGE -> Quad(
            "存储与缓存清理",
            "查看空间占用并一键清理\n释放手表在线章节与临时文件",
            "空间优化",
            "进入存储清理 ›"
        )
        HomeFeaturePageId.CALIBRATION -> Quad(
            "表冠灵敏度校准",
            "翻页角度阈值 ${settings.crownPageThreshold.toInt()} · 滚速 ${settings.crownScrollSpeed.toInt()}\n支持表冠方向反转与震动反馈",
            if (settings.invertCrownDirection) "表冠已反转" else "表冠正向",
            "进入表冠校准 ›"
        )
        HomeFeaturePageId.DEVICE_ADAPT -> Quad(
            "设备与屏幕适配",
            "当前：${shapeSpec.activePreset.displayName}\n${WatchPerfProfile.current.tierLabel}",
            shapeSpec.badgeText,
            "进入设备适配 ›"
        )
        HomeFeaturePageId.WEBVIEW_DOWNLOAD -> {
            val wvChip = when {
                webViewInstallProgress.stage == WebViewInstallStage.DOWNLOADING ->
                    "下载中 ${webViewInstallProgress.percent}%"
                webViewInstallProgress.stage == WebViewInstallStage.PAUSED ->
                    "已暂停 ${webViewInstallProgress.percent}%"
                webViewStatus is WebViewHealthStatus.Available -> {
                    val v = webViewStatus.majorVersion
                    if (v > 0) "WebView v$v 已就绪" else "WebView 已就绪"
                }
                else -> "待下载 / 自愈修复"
            }
            Quad(
                "WebView 独立下载",
                "后台自主下载校验安装包\n损坏包体自动删源重下",
                wvChip,
                "进入 WebView 管理 ›"
            )
        }
        HomeFeaturePageId.BROWSER_SETTINGS -> Quad(
            "浏览器与镜像设置",
            "自定义菜单悬浮球位置与尺寸\n默认桌面模式 · 主页与镜像源",
            if (settings.browserDefaultDesktop) "默认桌面版" else "默认移动版",
            "进入浏览器设置 ›"
        )
        else -> Quad(pageId.shortTitle, "", "", "进入 ›")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPrimaryAction),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FeatureHeroBadge(badge = pageId.badge, accent = accent, lowSpec = lowSpec)

        Text(
            text = title,
            color = WatchPalette.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (statusChip.isNotBlank()) {
            Box(
                modifier = Modifier
                    .clip(StatusChipShape)
                    .background(accent.copy(alpha = 0.16f))
                    .border(0.7.dp, accent.copy(alpha = 0.45f), StatusChipShape)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = statusChip,
                    color = accent,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (pageId == HomeFeaturePageId.CACHE_QUEUE && cacheQueueSnapshot.runningTask != null) {
            IosProgressBar(
                progress = cacheQueueSnapshot.runningTask!!.progressFraction,
                color = WatchPalette.AccentGreen,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }

        Text(
            text = subtitle,
            color = WatchPalette.TextSecondary,
            fontSize = 10.5.sp,
            lineHeight = 14.5.sp,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.height(1.dp))

        CompactActionPill(
            text = ctaText,
            accent = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = onPrimaryAction
        )
    }
}

@Composable
private fun UpdateAndAboutFeaturePage(
    updateState: WatchUpdateState,
    lowSpec: Boolean,
    onOpenAppUpdate: () -> Unit
) {
    val remote = updateState.manifest
    val hasNew = updateState.stage == UpdateStage.UPDATE_AVAILABLE && remote != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        FeatureHeroBadge(badge = "更", accent = WatchPalette.AccentBlue, lowSpec = lowSpec)

        Text(
            text = if (hasNew) "发现新版本 v${remote!!.versionName}" else "线上自主更新",
            color = if (hasNew) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        if (hasNew && remote!!.changelog.isNotBlank()) {
            ExpandableChangelogBox(
                title = "更新描述",
                changelog = remote.changelog,
                defaultExpanded = false
            )
        } else {
            Text(
                text = "当前 v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n手表自主校验签名并在线安装",
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                textAlign = TextAlign.Center
            )
        }

        CompactActionPill(
            text = if (hasNew) "前往下载安装更新 ›" else "检查并安装更新 ›",
            accent = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenAppUpdate
        )

        // Author credit & non-commercial notice preserved intact
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = WatchPalette.TextSecondary)) { append("作者：") }
                withStyle(SpanStyle(color = WatchPalette.AuthorGreen, fontWeight = FontWeight.Bold)) {
                    append("@b站叫我陈大爷就好")
                }
            },
            fontSize = 10.5.sp,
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

@Composable
private fun FeatureHeroBadge(
    badge: String,
    accent: Color,
    lowSpec: Boolean
) {
    val badgeMod = if (lowSpec) {
        Modifier
            .size(38.dp)
            .clip(HeroBadgeShape)
            .background(accent)
    } else {
        val brush = remember(accent) {
            Brush.verticalGradient(listOf(accent.copy(alpha = 0.96f), accent.copy(alpha = 0.62f)))
        }
        Modifier
            .size(38.dp)
            .clip(HeroBadgeShape)
            .background(brush)
            .border(0.8.dp, Color(0x66FFFFFF), HeroBadgeShape)
    }
    Box(
        modifier = badgeMod,
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = badge,
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun StatusAlertChip(
    text: String,
    color: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(StatusChipShape)
            .background(color.copy(alpha = 0.16f))
            .border(0.8.dp, color.copy(alpha = 0.55f), StatusChipShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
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
 * Draw-phase-only bezel page progress rail (0 recompositions during scroll/crown flips):
 * - Round dials: sleek right-edge circular arc rail hugging the curved watch bezel.
 * - Square watches: crisp right-edge vertical pill rail.
 */
@Composable
private fun WatchFeaturePageRailIndicator(
    pagerState: PagerState,
    pageCount: Int,
    isRound: Boolean,
    modifier: Modifier = Modifier
) {
    val trackColor = Color(0x33FFFFFF)
    val thumbColor = WatchPalette.AccentBlue

    Canvas(modifier = modifier) {
        if (pageCount <= 1) return@Canvas
        val exactPage = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
            .coerceIn(0f, (pageCount - 1).toFloat())
        val fraction = exactPage / (pageCount - 1).toFloat()

        if (isRound) {
            val strokePx = 3.dp.toPx()
            val inset = 5.dp.toPx()
            val diameter = minOf(size.width, size.height) - inset * 2f
            val topLeft = Offset(
                x = (size.width - diameter) / 2f,
                y = (size.height - diameter) / 2f
            )
            val arcSize = Size(diameter, diameter)
            val totalSweep = 56f
            val startAngle = -totalSweep / 2f
            val thumbSweep = (totalSweep / pageCount.toFloat()).coerceIn(6f, 16f)
            val thumbStart = startAngle + fraction * (totalSweep - thumbSweep)

            drawArc(
                color = trackColor,
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
            drawArc(
                color = thumbColor,
                startAngle = thumbStart,
                sweepAngle = thumbSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        } else {
            val barW = 3.dp.toPx()
            val railH = size.height * 0.44f
            val railTop = (size.height - railH) / 2f
            val railX = size.width - barW - 4.dp.toPx()
            val thumbH = (railH / pageCount.toFloat()).coerceIn(10.dp.toPx(), 24.dp.toPx())
            val thumbTop = railTop + fraction * (railH - thumbH)
            val radius = CornerRadius(barW / 2f, barW / 2f)

            drawRoundRect(
                color = trackColor,
                topLeft = Offset(railX, railTop),
                size = Size(barW, railH),
                cornerRadius = radius
            )
            drawRoundRect(
                color = thumbColor,
                topLeft = Offset(railX, thumbTop),
                size = Size(barW, thumbH),
                cornerRadius = radius
            )
        }
    }
}

private data class Quad(
    val first: String,
    val second: String,
    val third: String,
    val fourth: String
)
