package com.watchreader.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.ui.bookshelf.BookshelfScreen
import com.watchreader.ui.browser.BrowserSettingsScreen
import com.watchreader.ui.browser.WebBookBrowserScreen
import com.watchreader.ui.cache.OnlineCacheQueueScreen
import com.watchreader.ui.calibration.CrownCalibrationScreen
import com.watchreader.ui.device.DeviceAdaptScreen
import com.watchreader.ui.files.LocalFileBrowserScreen
import com.watchreader.ui.home.HomeHubScreen
import com.watchreader.ui.links.BooksLinkScreen
import com.watchreader.ui.links.CustomLinksScreen
import com.watchreader.ui.reader.ReaderScreen
import com.watchreader.ui.search.OnlineSearchScreen
import com.watchreader.ui.sources.SourceManagerScreen
import com.watchreader.ui.storage.StorageManagerScreen
import com.watchreader.ui.theme.LocalWatchHapticsEnabled
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.update.AppUpdateScreen
import com.watchreader.ui.webview.WebViewDownloadScreen
import com.watchreader.ui.wifi.WifiTransferScreen
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Immutable
private sealed interface WatchRoute {
    data object Home : WatchRoute
    data object Bookshelf : WatchRoute
    data class Reader(val bookId: Long, val openTocOnStart: Boolean = false) : WatchRoute
    data object OnlineSearch : WatchRoute
    data class WebBrowser(
        val initialUrl: String = "",
        val sourceId: Long = 0L,
        val attachBookId: Long = 0L,
        val attachChapterIndex: Int = -1,
        val attachChapterTitle: String = ""
    ) : WatchRoute
    data object BrowserSettings : WatchRoute
    data object Sources : WatchRoute
    data object WifiTransfer : WatchRoute
    data object LocalFiles : WatchRoute
    data object StorageManager : WatchRoute
    data object CustomLinks : WatchRoute
    data object BooksLink : WatchRoute
    data object Calibration : WatchRoute
    data object DeviceAdapt : WatchRoute
    data object AppUpdate : WatchRoute
    data object WebViewDownload : WatchRoute
    data object OnlineCacheQueue : WatchRoute
}

/**
 * Per-entry back-stack owner so screen-scoped ViewModels (such as ReaderViewModel holding full
 * chapter text & TOC lists) are immediately cleared on pop instead of leaking in Activity scope.
 */
internal class WatchBackStackEntry(
    val id: Long,
    val route: Any
) : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()

    fun dispose() {
        viewModelStore.clear()
    }
}

/**
 * Pure Compose Foundation watch navigation host with native left-edge swipe-to-back & hardware BACK.
 * Replaces `androidx.wear.compose.navigation.SwipeDismissableNavHost` so the app natively supports
 * Android 7.0+ (API 24+) with zero extra offscreen layer overhead on low-RAM legacy watches.
 */
@Composable
fun WatchReaderNavHost(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    onlineSearchEngine: OnlineSearchEngine,
    readerPreferences: ReaderPreferences
) {
    var nextEntryId by remember { mutableLongStateOf(2L) }
    var savedHomePageIndex by remember { mutableIntStateOf(0) }
    val backStack = remember {
        mutableStateListOf(WatchBackStackEntry(id = 1L, route = WatchRoute.Home))
    }
    val pendingDisposeEntries = remember { mutableStateListOf<WatchBackStackEntry>() }
    var snapExitEntryId by remember { mutableLongStateOf(-1L) }
    val currentEntry = backStack.lastOrNull() ?: WatchBackStackEntry(id = 0L, route = WatchRoute.Home)
    val currentRoute = (currentEntry.route as? WatchRoute) ?: WatchRoute.Home
    val canGoBack = backStack.size > 1
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val hapticsEnabled by remember(readerPreferences) {
        readerPreferences.settingsFlow
            .map { it.crownHapticsEnabled }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = true)
    LaunchedEffect(hapticsEnabled) {
        CrownHaptics.setGlobalEnabled(hapticsEnabled)
    }
    val scope = rememberCoroutineScope()
    val transition = updateTransition(targetState = currentEntry, label = "watch_nav_transition")

    // Defer ViewModelStore disposal until AnimatedContent finishes transitioning so exiting
    // screens never lose ViewModel state mid-slide.
    LaunchedEffect(transition.currentState, transition.targetState, transition.isRunning) {
        if (!transition.isRunning && transition.currentState == transition.targetState) {
            snapExitEntryId = -1L
            if (pendingDisposeEntries.isNotEmpty()) {
                val toDispose = pendingDisposeEntries.toList()
                pendingDisposeEntries.clear()
                toDispose.forEach { it.dispose() }
            }
        }
    }

    // Reconcile hardware key consumer flag authoritatively across route transitions (e.g. Reader <-> Calibration
    // or Reader -> WebBrowser) so an exiting route's onDispose never clobbers the entering route.
    val shouldConsumeHardwareKeys =
        currentRoute is WatchRoute.Reader || currentRoute is WatchRoute.Calibration
    DisposableEffect(shouldConsumeHardwareKeys, currentEntry.id, transition.currentState, transition.isRunning) {
        CrownEventBus.hardwareKeyConsumerActive = shouldConsumeHardwareKeys
        onDispose { }
    }

    DisposableEffect(Unit) {
        onDispose {
            CrownEventBus.hardwareKeyConsumerActive = false
            backStack.forEach { it.dispose() }
            pendingDisposeEntries.forEach { it.dispose() }
        }
    }

    // Read exclusively inside graphicsLayer draw phase so back-swipe dragging causes ZERO recompositions!
    val swipeOffsetAnim = remember(currentEntry.id) { Animatable(0f) }
    val swipeDragOffsetState = remember(currentEntry.id) { mutableFloatStateOf(0f) }
    val isDraggingSwipeState = remember(currentEntry.id) { mutableStateOf(false) }
    var swipeAnimJob by remember(currentEntry.id) { mutableStateOf<Job?>(null) }

    fun navigate(route: WatchRoute) {
        if (backStack.lastOrNull()?.route != route) {
            swipeAnimJob?.cancel()
            backStack.add(WatchBackStackEntry(id = nextEntryId++, route = route))
        }
    }

    fun navigateReplacingToHome(route: WatchRoute) {
        swipeAnimJob?.cancel()
        while (backStack.size > 1) {
            val popped = backStack.removeAt(backStack.lastIndex)
            pendingDisposeEntries.add(popped)
        }
        backStack.add(WatchBackStackEntry(id = nextEntryId++, route = route))
    }

    fun popBackStack(fromEdgeSwipe: Boolean = false) {
        if (backStack.size > 1) {
            swipeAnimJob?.cancel()
            val popped = backStack.removeAt(backStack.lastIndex)
            if (fromEdgeSwipe) {
                snapExitEntryId = popped.id
            }
            pendingDisposeEntries.add(popped)
        }
    }

    BackHandler(enabled = canGoBack) {
        popBackStack()
    }

    // Disable edge-swipe dismiss ONLY on Web Browser so horizontal page panning never accidentally exits.
    val allowSwipeDismiss = canGoBack && currentRoute !is WatchRoute.WebBrowser
    val density = LocalDensity.current
    val edgeZonePx = with(density) { 36.dp.toPx() }

    CompositionLocalProvider(LocalWatchHapticsEnabled provides hapticsEnabled) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .then(
                if (allowSwipeDismiss) {
                    Modifier.pointerInput(currentEntry.id, edgeZonePx, lowSpec) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (down.position.x > edgeZonePx) {
                                return@awaitEachGesture
                            }
                            swipeAnimJob?.cancel()
                            var totalDragX = swipeOffsetAnim.value.coerceAtLeast(0f)
                            var didStartDrag = false
                            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                                if (over > 0f || totalDragX > 0f) {
                                    change.consume()
                                    didStartDrag = true
                                    totalDragX = (totalDragX + over).coerceAtLeast(0f)
                                    isDraggingSwipeState.value = true
                                    swipeDragOffsetState.floatValue = totalDragX
                                }
                            }
                            if (drag != null && didStartDrag) {
                                val completed = horizontalDrag(drag.id) { change ->
                                    val dx = change.positionChange().x
                                    if (dx != 0f) {
                                        change.consume()
                                        totalDragX = (totalDragX + dx).coerceAtLeast(0f)
                                        swipeDragOffsetState.floatValue = totalDragX
                                    }
                                }
                                val widthF = size.width.toFloat().coerceAtLeast(1f)
                                val dismissThreshold = (widthF * 0.28f).coerceAtLeast(48f)
                                val shouldDismiss = completed && totalDragX >= dismissThreshold
                                val releaseX = totalDragX.coerceIn(0f, widthF)
                                swipeDragOffsetState.floatValue = releaseX
                                swipeAnimJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    swipeOffsetAnim.snapTo(releaseX)
                                    isDraggingSwipeState.value = false
                                    if (shouldDismiss) {
                                        val remainingRatio = (1f - releaseX / widthF).coerceIn(0.08f, 1f)
                                        val maxDur = WatchMotion.navSlideDurationMs(lowSpec)
                                        val durationMs = (maxDur * remainingRatio).toInt().coerceIn(45, maxDur)
                                        swipeOffsetAnim.animateTo(
                                            targetValue = widthF,
                                            animationSpec = tween(
                                                durationMillis = durationMs,
                                                easing = FastOutSlowInEasing
                                            )
                                        )
                                        popBackStack(fromEdgeSwipe = true)
                                    } else {
                                        swipeOffsetAnim.animateTo(
                                            targetValue = 0f,
                                            animationSpec = WatchMotion.navCancelSpring(lowSpec)
                                        )
                                    }
                                }
                            } else if (swipeOffsetAnim.value > 0.5f) {
                                isDraggingSwipeState.value = false
                                swipeAnimJob = scope.launch {
                                    swipeOffsetAnim.animateTo(
                                        targetValue = 0f,
                                        animationSpec = WatchMotion.navCancelSpring(lowSpec)
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        transition.AnimatedContent(
            contentKey = { it.id },
            transitionSpec = {
                val isWebBrowserTransition =
                    initialState.route is WatchRoute.WebBrowser ||
                        targetState.route is WatchRoute.WebBrowser
                val isSnapPop = initialState.id == snapExitEntryId
                if (isWebBrowserTransition || isSnapPop) {
                    (EnterTransition.None togetherWith ExitTransition.None).apply {
                        targetContentZIndex = 0f
                    }
                } else {
                    val isForward = targetState.id > initialState.id
                    val slideSpec = WatchMotion.navSlideSpec(lowSpec)
                    if (isForward) {
                        (slideInHorizontally(animationSpec = slideSpec) { width -> width } togetherWith
                            slideOutHorizontally(animationSpec = slideSpec) { width -> -width / 4 }).apply {
                            targetContentZIndex = 1f
                        }
                    } else {
                        (slideInHorizontally(animationSpec = slideSpec) { width -> -width / 4 } togetherWith
                            slideOutHorizontally(animationSpec = slideSpec) { width -> width }).apply {
                            targetContentZIndex = -1f
                        }
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (allowSwipeDismiss) {
                        Modifier.graphicsLayer {
                            val ox = if (isDraggingSwipeState.value) {
                                swipeDragOffsetState.floatValue
                            } else {
                                swipeOffsetAnim.value
                            }
                            if (ox > 0.5f) {
                                translationX = ox
                            }
                        }
                    } else {
                        Modifier
                    }
                )
        ) { entry ->
            val route = (entry.route as? WatchRoute) ?: WatchRoute.Home
            CompositionLocalProvider(LocalViewModelStoreOwner provides entry) {
                when (route) {
                    WatchRoute.Home -> HomeHubScreen(
                        bookRepository = bookRepository,
                        sourceRepository = sourceRepository,
                        readerPreferences = readerPreferences,
                        initialPageIndex = savedHomePageIndex,
                        onActivePageChanged = { savedHomePageIndex = it },
                        onOpenBookshelf = { navigate(WatchRoute.Bookshelf) },
                        onOpenBook = { bookId -> navigate(WatchRoute.Reader(bookId)) },
                        onOpenBookToc = { bookId -> navigate(WatchRoute.Reader(bookId, openTocOnStart = true)) },
                        onOpenOnlineSearch = { navigate(WatchRoute.OnlineSearch) },
                        onOpenWebBrowser = { navigate(WatchRoute.WebBrowser()) },
                        onOpenSources = { navigate(WatchRoute.Sources) },
                        onOpenBooksLink = { navigate(WatchRoute.BooksLink) },
                        onOpenWifiTransfer = { navigate(WatchRoute.WifiTransfer) },
                        onOpenLocalFiles = { navigate(WatchRoute.LocalFiles) },
                        onOpenStorage = { navigate(WatchRoute.StorageManager) },
                        onOpenCustomLinks = { navigate(WatchRoute.CustomLinks) },
                        onOpenCalibration = { navigate(WatchRoute.Calibration) },
                        onOpenDeviceAdapt = { navigate(WatchRoute.DeviceAdapt) },
                        onOpenBrowserSettings = { navigate(WatchRoute.BrowserSettings) },
                        onOpenAppUpdate = { navigate(WatchRoute.AppUpdate) },
                        onOpenWebViewDownload = { navigate(WatchRoute.WebViewDownload) },
                        onOpenCacheQueue = { navigate(WatchRoute.OnlineCacheQueue) }
                    )

                    WatchRoute.Bookshelf -> BookshelfScreen(
                        bookRepository = bookRepository,
                        readerPreferences = readerPreferences,
                        onOpenBook = { bookId -> navigate(WatchRoute.Reader(bookId)) },
                        onOpenBookToc = { bookId -> navigate(WatchRoute.Reader(bookId, openTocOnStart = true)) },
                        onOpenOnlineSearch = { navigate(WatchRoute.OnlineSearch) },
                        onOpenLocalFiles = { navigate(WatchRoute.LocalFiles) },
                        onOpenCacheQueue = { navigate(WatchRoute.OnlineCacheQueue) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.OnlineSearch -> OnlineSearchScreen(
                        bookRepository = bookRepository,
                        sourceRepository = sourceRepository,
                        onlineSearchEngine = onlineSearchEngine,
                        readerPreferences = readerPreferences,
                        onOpenBook = { bookId -> navigateReplacingToHome(WatchRoute.Reader(bookId)) },
                        onOpenSources = { navigate(WatchRoute.Sources) },
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onOpenCacheQueue = { navigate(WatchRoute.OnlineCacheQueue) },
                        onBack = { popBackStack() }
                    )

                    is WatchRoute.WebBrowser -> WebBookBrowserScreen(
                        bookRepository = bookRepository,
                        sourceRepository = sourceRepository,
                        readerPreferences = readerPreferences,
                        initialUrl = route.initialUrl,
                        sourceId = route.sourceId,
                        attachBookId = route.attachBookId,
                        attachChapterIndex = route.attachChapterIndex,
                        attachChapterTitle = route.attachChapterTitle,
                        onOpenBook = { bookId -> navigateReplacingToHome(WatchRoute.Reader(bookId)) },
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onOpenBrowserSettings = { navigate(WatchRoute.BrowserSettings) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.BrowserSettings -> BrowserSettingsScreen(
                        bookRepository = bookRepository,
                        readerPreferences = readerPreferences,
                        onBack = { popBackStack() }
                    )

                    WatchRoute.Sources -> SourceManagerScreen(
                        sourceRepository = sourceRepository,
                        readerPreferences = readerPreferences,
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.WifiTransfer -> WifiTransferScreen(
                        bookRepository = bookRepository,
                        sourceRepository = sourceRepository,
                        onlineSearchEngine = onlineSearchEngine,
                        readerPreferences = readerPreferences,
                        onOpenBook = { bookId -> navigateReplacingToHome(WatchRoute.Reader(bookId)) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.LocalFiles -> LocalFileBrowserScreen(
                        bookRepository = bookRepository,
                        readerPreferences = readerPreferences,
                        onOpenBook = { bookId -> navigateReplacingToHome(WatchRoute.Reader(bookId)) },
                        onBack = { popBackStack() }
                    )

                    is WatchRoute.Reader -> ReaderScreen(
                        bookId = route.bookId,
                        bookRepository = bookRepository,
                        sourceRepository = sourceRepository,
                        onlineSearchEngine = onlineSearchEngine,
                        readerPreferences = readerPreferences,
                        openTocOnStart = route.openTocOnStart,
                        onBackToShelf = { popBackStack() },
                        onOpenCalibration = { navigate(WatchRoute.Calibration) },
                        onOpenCacheQueue = { navigate(WatchRoute.OnlineCacheQueue) },
                        onOpenChapterInBrowser = { chUrl, srcId, bId, chIdx, chTitle ->
                            navigate(
                                WatchRoute.WebBrowser(
                                    initialUrl = chUrl,
                                    sourceId = srcId,
                                    attachBookId = bId,
                                    attachChapterIndex = chIdx,
                                    attachChapterTitle = chTitle
                                )
                            )
                        }
                    )

                    WatchRoute.Calibration -> CrownCalibrationScreen(
                        readerPreferences = readerPreferences,
                        onBack = { popBackStack() }
                    )

                    WatchRoute.DeviceAdapt -> DeviceAdaptScreen(
                        readerPreferences = readerPreferences,
                        onBack = { popBackStack() }
                    )

                    WatchRoute.StorageManager -> StorageManagerScreen(
                        bookRepository = bookRepository,
                        readerPreferences = readerPreferences,
                        onBack = { popBackStack() }
                    )

                    WatchRoute.CustomLinks -> CustomLinksScreen(
                        readerPreferences = readerPreferences,
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.BooksLink -> BooksLinkScreen(
                        readerPreferences = readerPreferences,
                        onBack = { popBackStack() }
                    )

                    WatchRoute.AppUpdate -> AppUpdateScreen(
                        readerPreferences = readerPreferences,
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.WebViewDownload -> WebViewDownloadScreen(
                        readerPreferences = readerPreferences,
                        onOpenWifiAssistant = { navigate(WatchRoute.WifiTransfer) },
                        onBack = { popBackStack() }
                    )

                    WatchRoute.OnlineCacheQueue -> OnlineCacheQueueScreen(
                        bookRepository = bookRepository,
                        readerPreferences = readerPreferences,
                        onOpenBook = { bookId -> navigate(WatchRoute.Reader(bookId)) },
                        onBack = { popBackStack() }
                    )
                }
            }
        }
    }
    }
}
