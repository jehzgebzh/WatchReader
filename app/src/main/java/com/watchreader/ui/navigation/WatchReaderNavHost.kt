package com.watchreader.ui.navigation

import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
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
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.update.AppUpdateScreen
import com.watchreader.ui.webview.WebViewDownloadScreen
import com.watchreader.ui.wifi.WifiTransferScreen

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
    val currentEntry = backStack.lastOrNull() ?: WatchBackStackEntry(id = 0L, route = WatchRoute.Home)
    val currentRoute = (currentEntry.route as? WatchRoute) ?: WatchRoute.Home
    val canGoBack = backStack.size > 1

    DisposableEffect(Unit) {
        onDispose {
            backStack.forEach { it.dispose() }
        }
    }

    fun navigate(route: WatchRoute) {
        if (backStack.lastOrNull()?.route != route) {
            backStack.add(WatchBackStackEntry(id = nextEntryId++, route = route))
        }
    }

    fun navigateReplacingToHome(route: WatchRoute) {
        while (backStack.size > 1) {
            val popped = backStack.removeAt(backStack.lastIndex)
            popped.dispose()
        }
        backStack.add(WatchBackStackEntry(id = nextEntryId++, route = route))
    }

    fun popBackStack() {
        if (backStack.size > 1) {
            val popped = backStack.removeAt(backStack.lastIndex)
            popped.dispose()
        }
    }

    BackHandler(enabled = canGoBack) {
        popBackStack()
    }

    // Disable edge-swipe dismiss ONLY on Web Browser so horizontal page panning never accidentally exits.
    val allowSwipeDismiss = canGoBack && currentRoute !is WatchRoute.WebBrowser
    val density = LocalDensity.current
    val edgeZonePx = with(density) { 36.dp.toPx() }
    // Read exclusively inside graphicsLayer draw phase so back-swipe dragging causes ZERO recompositions!
    val swipeOffsetXState = remember(currentRoute) { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .then(
                if (allowSwipeDismiss) {
                    Modifier.pointerInput(currentRoute, edgeZonePx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (down.position.x > edgeZonePx) {
                                return@awaitEachGesture
                            }
                            var totalDragX = 0f
                            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                                if (over > 0f) {
                                    change.consume()
                                    totalDragX = over
                                    swipeOffsetXState.floatValue = totalDragX.coerceAtLeast(0f)
                                }
                            }
                            if (drag != null && totalDragX > 0f) {
                                val completed = horizontalDrag(drag.id) { change ->
                                    val dx = change.positionChange().x
                                    if (dx != 0f) {
                                        change.consume()
                                        totalDragX = (totalDragX + dx).coerceAtLeast(0f)
                                        swipeOffsetXState.floatValue = totalDragX
                                    }
                                }
                                val dismissThreshold = (size.width * 0.28f).coerceAtLeast(48f)
                                val shouldDismiss = completed && totalDragX >= dismissThreshold
                                swipeOffsetXState.floatValue = 0f
                                if (shouldDismiss) {
                                    popBackStack()
                                }
                            } else {
                                swipeOffsetXState.floatValue = 0f
                            }
                        }
                    }
                } else {
                    Modifier
                }
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (allowSwipeDismiss) {
                        Modifier.graphicsLayer {
                            val ox = swipeOffsetXState.floatValue
                            if (ox > 0.5f) {
                                translationX = ox
                            }
                        }
                    } else {
                        Modifier
                    }
                )
        ) {
            key(currentEntry.id) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides currentEntry) {
                    when (val route = currentRoute) {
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
