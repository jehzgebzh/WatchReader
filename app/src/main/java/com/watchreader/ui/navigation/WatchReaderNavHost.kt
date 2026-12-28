package com.watchreader.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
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
import com.watchreader.ui.update.AppUpdateScreen
import com.watchreader.ui.webview.WebViewDownloadScreen
import com.watchreader.ui.wifi.WifiTransferScreen

private object Routes {
    const val HOME = "home"
    const val BOOKSHELF = "bookshelf"
    const val READER = "reader/{bookId}"
    const val ONLINE_SEARCH = "online_search"
    const val WEB_BROWSER = "web_browser"
    const val BROWSER_SETTINGS = "browser_settings"
    const val SOURCES = "sources"
    const val WIFI_TRANSFER = "wifi_transfer"
    const val LOCAL_FILES = "local_files"
    const val STORAGE_MANAGER = "storage_manager"
    const val CUSTOM_LINKS = "custom_links"
    const val BOOKS_LINK = "books_link"
    const val CALIBRATION = "calibration"
    const val DEVICE_ADAPT = "device_adapt"
    const val APP_UPDATE = "app_update"
    const val WEBVIEW_DOWNLOAD = "webview_download"
    const val ONLINE_CACHE_QUEUE = "online_cache_queue"

    fun reader(bookId: Long) = "reader/$bookId"
}

@Composable
fun WatchReaderNavHost(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    onlineSearchEngine: OnlineSearchEngine,
    readerPreferences: ReaderPreferences
) {
    val navController = rememberSwipeDismissableNavController()
    val backStackEntry by navController.currentBackStackEntryFlow.collectAsStateWithLifecycle(initialValue = null)
    val currentRoute = backStackEntry?.destination?.route

    // Disable edge-swipe dismiss ONLY on Web Browser so horizontal page panning never accidentally exits (#3).
    // Reader keeps native left-edge swipe-to-exit enabled (PAGE_TURN reserves the left edge for exit).
    val allowSwipeDismiss = currentRoute != Routes.WEB_BROWSER

    SwipeDismissableNavHost(
        navController = navController,
        startDestination = Routes.HOME,
        userSwipeEnabled = allowSwipeDismiss
    ) {
        composable(Routes.HOME) {
            HomeHubScreen(
                bookRepository = bookRepository,
                sourceRepository = sourceRepository,
                readerPreferences = readerPreferences,
                onOpenBookshelf = { navController.navigate(Routes.BOOKSHELF) },
                onOpenBook = { bookId -> navController.navigate(Routes.reader(bookId)) },
                onOpenOnlineSearch = { navController.navigate(Routes.ONLINE_SEARCH) },
                onOpenWebBrowser = { navController.navigate(Routes.WEB_BROWSER) },
                onOpenSources = { navController.navigate(Routes.SOURCES) },
                onOpenBooksLink = { navController.navigate(Routes.BOOKS_LINK) },
                onOpenWifiTransfer = { navController.navigate(Routes.WIFI_TRANSFER) },
                onOpenLocalFiles = { navController.navigate(Routes.LOCAL_FILES) },
                onOpenStorage = { navController.navigate(Routes.STORAGE_MANAGER) },
                onOpenCustomLinks = { navController.navigate(Routes.CUSTOM_LINKS) },
                onOpenCalibration = { navController.navigate(Routes.CALIBRATION) },
                onOpenDeviceAdapt = { navController.navigate(Routes.DEVICE_ADAPT) },
                onOpenBrowserSettings = { navController.navigate(Routes.BROWSER_SETTINGS) },
                onOpenAppUpdate = { navController.navigate(Routes.APP_UPDATE) },
                onOpenWebViewDownload = { navController.navigate(Routes.WEBVIEW_DOWNLOAD) },
                onOpenCacheQueue = { navController.navigate(Routes.ONLINE_CACHE_QUEUE) }
            )
        }

        composable(Routes.BOOKSHELF) {
            BookshelfScreen(
                bookRepository = bookRepository,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId -> navController.navigate(Routes.reader(bookId)) },
                onOpenOnlineSearch = { navController.navigate(Routes.ONLINE_SEARCH) },
                onOpenLocalFiles = { navController.navigate(Routes.LOCAL_FILES) },
                onOpenCacheQueue = { navController.navigate(Routes.ONLINE_CACHE_QUEUE) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.ONLINE_SEARCH) {
            OnlineSearchScreen(
                bookRepository = bookRepository,
                sourceRepository = sourceRepository,
                onlineSearchEngine = onlineSearchEngine,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId ->
                    navController.navigate(Routes.reader(bookId)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onOpenSources = { navController.navigate(Routes.SOURCES) },
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onOpenCacheQueue = { navController.navigate(Routes.ONLINE_CACHE_QUEUE) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.WEB_BROWSER) {
            WebBookBrowserScreen(
                bookRepository = bookRepository,
                sourceRepository = sourceRepository,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId ->
                    navController.navigate(Routes.reader(bookId)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onOpenBrowserSettings = { navController.navigate(Routes.BROWSER_SETTINGS) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.BROWSER_SETTINGS) {
            BrowserSettingsScreen(
                bookRepository = bookRepository,
                readerPreferences = readerPreferences,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.SOURCES) {
            SourceManagerScreen(
                sourceRepository = sourceRepository,
                readerPreferences = readerPreferences,
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.WIFI_TRANSFER) {
            WifiTransferScreen(
                bookRepository = bookRepository,
                sourceRepository = sourceRepository,
                onlineSearchEngine = onlineSearchEngine,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId ->
                    navController.navigate(Routes.reader(bookId)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.LOCAL_FILES) {
            LocalFileBrowserScreen(
                bookRepository = bookRepository,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId ->
                    navController.navigate(Routes.reader(bookId)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.READER,
            arguments = listOf(navArgument("bookId") { type = NavType.LongType })
        ) { entry ->
            val bookId = entry.arguments?.getLong("bookId") ?: return@composable
            ReaderScreen(
                bookId = bookId,
                bookRepository = bookRepository,
                sourceRepository = sourceRepository,
                onlineSearchEngine = onlineSearchEngine,
                readerPreferences = readerPreferences,
                onBackToShelf = { navController.popBackStack() },
                onOpenCalibration = { navController.navigate(Routes.CALIBRATION) },
                onOpenCacheQueue = { navController.navigate(Routes.ONLINE_CACHE_QUEUE) }
            )
        }

        composable(Routes.CALIBRATION) {
            CrownCalibrationScreen(
                readerPreferences = readerPreferences,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.DEVICE_ADAPT) {
            DeviceAdaptScreen(
                readerPreferences = readerPreferences,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.STORAGE_MANAGER) {
            StorageManagerScreen(
                bookRepository = bookRepository,
                readerPreferences = readerPreferences,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.CUSTOM_LINKS) {
            CustomLinksScreen(
                readerPreferences = readerPreferences,
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.BOOKS_LINK) {
            BooksLinkScreen(
                readerPreferences = readerPreferences,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.APP_UPDATE) {
            AppUpdateScreen(
                readerPreferences = readerPreferences,
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.WEBVIEW_DOWNLOAD) {
            WebViewDownloadScreen(
                readerPreferences = readerPreferences,
                onOpenWifiAssistant = { navController.navigate(Routes.WIFI_TRANSFER) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.ONLINE_CACHE_QUEUE) {
            OnlineCacheQueueScreen(
                bookRepository = bookRepository,
                readerPreferences = readerPreferences,
                onOpenBook = { bookId -> navController.navigate(Routes.reader(bookId)) },
                onBack = { navController.popBackStack() }
            )
        }
    }
}
