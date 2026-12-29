package com.watchreader.ui.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.WatchToastBanner
import com.google.gson.Gson
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.engine.web.BrowserDownloadManager
import com.watchreader.engine.web.BrowserDownloadPolicy
import com.watchreader.engine.web.BrowserDownloadRecord
import com.watchreader.engine.web.BrowserDownloadStatus
import com.watchreader.engine.web.LiteWebPage
import com.watchreader.engine.web.WebBookExtractor
import com.watchreader.engine.web.WebDownloadProgress
import com.watchreader.engine.web.WebPageAnalysis
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

private const val DEFAULT_START_URL = "https://cn.bing.com/"
private const val FANQIE_HOME_URL = "https://fanqienovel.com/"
private const val QIMAO_HOME_URL = "https://www.qimao.com/"
private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
private const val MOBILE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 11; WatchReader) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

private enum class BrowserOverlay {
    NONE,
    MENU,
    ADDRESS,
    HISTORY,
    DOWNLOADS,
    PROACTIVE_DOWNLOAD,
    CALIBRATOR
}

/**
 * WatchReader Built-in Book Browser:
 * - Full-screen WebView with disabled edge-swipe exit conflict (exited cleanly via Menu or Back).
 * - Consolidated floating Menu button anchored at bottom-left with first-launch centered size/position calibrator.
 * - Persistent Room browsing history & persistent download history (unrestricted formats).
 * - TXT/EPUB auto-import to bookshelf; ZIP/JSON source archives offer 1-tap import in Download History.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebBookBrowserScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository? = null,
    readerPreferences: ReaderPreferences,
    initialUrl: String = "",
    sourceId: Long = 0L,
    attachBookId: Long = 0L,
    attachChapterIndex: Int = -1,
    attachChapterTitle: String = "",
    onOpenBook: (Long) -> Unit,
    onOpenWifiAssistant: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val history by bookRepository.observeBrowserHistory().collectAsStateWithLifecycle(initialValue = emptyList())
    val downloads by BrowserDownloadHistoryStore.recordsFlow.collectAsStateWithLifecycle()
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    val hasExplicitInitialUrl = initialUrl.startsWith("http://", ignoreCase = true) ||
        initialUrl.startsWith("https://", ignoreCase = true)
    val isChapterRescueMode = attachBookId > 0L && attachChapterIndex >= 0

    var currentUrl by remember(initialUrl) {
        mutableStateOf(
            if (hasExplicitInitialUrl) initialUrl else settings.browserHomepage.ifBlank { DEFAULT_START_URL }
        )
    }
    var hasManualNavigation by remember(initialUrl) { mutableStateOf(hasExplicitInitialUrl) }
    var currentTitle by remember(attachChapterTitle) {
        mutableStateOf(attachChapterTitle.ifBlank { "搜书浏览器" })
    }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var isDesktopMode by remember { mutableStateOf(settings.browserDefaultDesktop) }

    var activeOverlay by remember { mutableStateOf(BrowserOverlay.NONE) }
    var addressInput by remember { mutableStateOf("") }
    var proactiveDownloadUrl by remember { mutableStateOf("") }

    var isExtracting by remember { mutableStateOf(false) }
    var analysisResult by remember { mutableStateOf<WebPageAnalysis?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var isNoticeDanger by remember { mutableStateOf(false) }

    var isDownloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf<WebDownloadProgress?>(null) }
    var savedBookId by remember { mutableStateOf<Long?>(null) }
    var savedBanner by remember { mutableStateOf<String?>(null) }
    val cancelFlag = remember { AtomicBoolean(false) }

    val webViewRef = remember { mutableStateOf<WebView?>(null) }
    var webViewInitError by remember { mutableStateOf<String?>(null) }

    val booksDir = remember(context) { File(context.filesDir, "books").apply { mkdirs() } }
    val downloadsDir = remember(context) {
        (context.getExternalFilesDir("Downloads") ?: File(context.filesDir, "downloads")).apply { mkdirs() }
    }
    val gson = remember { Gson() }

    // Trigger centered calibrator on first launch of Browser (#3)
    var firstLaunchChecked by remember { mutableStateOf(false) }
    LaunchedEffect(settings.browserMenuCalibrated) {
        if (!firstLaunchChecked) {
            firstLaunchChecked = true
            if (!settings.browserMenuCalibrated) {
                activeOverlay = BrowserOverlay.CALIBRATOR
            }
        }
    }

    // Auto-clear transient toast notices after 4s
    LaunchedEffect(statusNotice) {
        if (statusNotice != null) {
            delay(4000L)
            statusNotice = null
        }
    }

    fun showToast(msg: String, danger: Boolean = false) {
        statusNotice = msg
        isNoticeDanger = danger
    }

    fun downloadBrowserFile(
        url: String,
        decision: BrowserDownloadPolicy.DownloadDecision,
        refererUrl: String = currentUrl
    ) {
        val fileName = decision.suggestedFileName
        val isBook = decision.category == BrowserDownloadPolicy.DownloadCategory.BOOK
        val isApk = decision.extension.equals("apk", ignoreCase = true)
        val targetDir = when {
            isBook -> booksDir
            isApk -> ApkInstallerHelper.getAppExternalReadableApkDir(context)
            else -> downloadsDir
        }
        val destFile = File(targetDir, fileName)

        val reqHeaders = LinkedHashMap<String, String>()
        val webCookie = runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")
        if (webCookie.isNotBlank()) reqHeaders["Cookie"] = webCookie
        if (refererUrl.startsWith("http://", true) || refererUrl.startsWith("https://", true)) {
            reqHeaders["Referer"] = refererUrl
        }
        reqHeaders["User-Agent"] = if (isDesktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT

        BrowserDownloadManager.startNewDownload(
            url = url,
            fileName = fileName,
            extension = decision.extension,
            destFile = destFile,
            headers = reqHeaders,
            autoImportToShelf = isBook,
            bookRepository = bookRepository,
            onApkDownloaded = { downloadedFile, apkName ->
                ApkInstallerHelper.saveApkToReadableLocalDir(context, downloadedFile, apkName)
                    .getOrNull()?.primaryDisplayPath
            },
            onBookImported = { bookId, title, chapters ->
                scope.launch {
                    savedBookId = bookId
                    savedBanner = "已下载并自动分章导入：《$title》（${chapters}章）"
                }
            },
            onStatusNotice = { msg, danger ->
                scope.launch { showToast(msg, danger = danger) }
            }
        )
        activeOverlay = BrowserOverlay.DOWNLOADS
        showToast("已开始下载：$fileName（支持暂停与断点续传）")
    }

    // Create WebView safely once; short-circuit immediately if WebViewHealthManager already proved
    // HarmonyOS/ROM has no activated system WebView provider (zero wasted main-thread IPC/crash),
    // and report any unexpected runtime init crash back to WebViewHealthManager to eliminate false positives.
    val webView = remember(context) {
        val knownStatus = WebViewHealthManager.statusFlow.value
        if (knownStatus is WebViewHealthStatus.Missing) {
            webViewInitError = knownStatus.reason
            null
        } else if (knownStatus is WebViewHealthStatus.Unusable &&
            (knownStatus.isWhitelistBlocked || !knownStatus.disabledPackageName.isNullOrBlank())
        ) {
            webViewInitError = knownStatus.reason
            null
        } else {
            runCatching {
                WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(android.graphics.Color.BLACK)
                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    setSupportZoom(true)
                    builtInZoomControls = true
                    displayZoomControls = false
                    setSupportMultipleWindows(false)
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    cacheMode = WebSettings.LOAD_DEFAULT
                    userAgentString = if (isDesktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
                }
                if (isDesktopMode) setInitialScale(42)

                setDownloadListener { url, _, contentDisposition, mimetype, _ ->
                    val decision = BrowserDownloadPolicy.evaluateDownload(url, contentDisposition, mimetype)
                    downloadBrowserFile(url, decision, currentUrl)
                    if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val uriStr = request?.url?.toString().orEmpty()
                        if (!(uriStr.startsWith("http://", true) || uriStr.startsWith("https://", true))) {
                            return true
                        }
                        // Direct downloadable file link -> download immediately and track in Download History
                        if (BrowserDownloadPolicy.isDirectDownloadFileUrl(uriStr)) {
                            val dec = BrowserDownloadPolicy.evaluateDownload(uriStr)
                            downloadBrowserFile(uriStr, dec, currentUrl)
                            return true
                        }
                        hasManualNavigation = true
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        if (!url.isNullOrBlank()) currentUrl = url
                        canGoBack = view?.canGoBack() == true
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        val finalUrl = url?.takeIf { it.isNotBlank() } ?: currentUrl
                        currentUrl = finalUrl
                        val t = view?.title?.trim().orEmpty()
                        if (t.isNotBlank()) currentTitle = t
                        canGoBack = view?.canGoBack() == true
                        loadProgress = 100
                        // Record persistent browser history (#13)
                        if (finalUrl.startsWith("http://", true) || finalUrl.startsWith("https://", true)) {
                            scope.launch {
                                bookRepository.recordBrowserVisit(finalUrl, t.ifBlank { finalUrl })
                            }
                        }
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        loadProgress = newProgress
                    }

                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) currentTitle = title.trim()
                    }
                }
                // Sync saved book-source cookies into WebView before loading chapter URL
                if (sourceId > 0L && hasExplicitInitialUrl) {
                    val savedCookie = com.watchreader.engine.source.SourceCookieStore
                        .getCredentials(sourceId)?.cookieHeader.orEmpty()
                    if (savedCookie.isNotBlank()) {
                        runCatching {
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            savedCookie.split(';').forEach { part ->
                                val trimmed = part.trim()
                                if (trimmed.contains('=')) cm.setCookie(currentUrl, trimmed)
                            }
                            cm.flush()
                        }
                    }
                }
                    loadUrl(currentUrl)
                }
            }.onFailure { err ->
                WebViewHealthManager.reportRuntimeWebViewFailure(err)
                webViewInitError = err.message ?: "当前手表未激活可用的系统 WebView 组件"
            }.getOrNull()
        }
    }

    LaunchedEffect(webView) { webViewRef.value = webView }

    // Sync saved DataStore homepage once it loads (before any manual navigation)
    LaunchedEffect(webView, settings.browserHomepage) {
        val targetHome = settings.browserHomepage.ifBlank { DEFAULT_START_URL }
        if (!hasManualNavigation && !currentUrl.equals(targetHome, ignoreCase = true)) {
            currentUrl = targetHome
            webView?.loadUrl(targetHome)
        }
    }

    // Thorough cleanup on exit so WebView never drains watch battery or RAM
    DisposableEffect(webView) {
        onDispose {
            webView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearHistory()
                    wv.removeAllViews()
                    wv.destroy()
                }
            }
            webViewRef.value = null
        }
    }

    // Hardware back closes overlays first or goes back in WebView before exiting browser
    BackHandler {
        when {
            activeOverlay != BrowserOverlay.NONE -> activeOverlay = BrowserOverlay.NONE
            analysisResult != null -> analysisResult = null
            savedBookId != null -> savedBookId = null
            webViewRef.value?.canGoBack() == true -> webViewRef.value?.goBack()
            else -> onBack()
        }
    }

    // Support rotary crown scrolling inside the WebView
    LaunchedEffect(webView, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    if (activeOverlay == BrowserOverlay.NONE && analysisResult == null && !isDownloading && savedBookId == null) {
                        val s = latestSettings
                        s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 26f) * 1.4f
                    } else 0f
                },
                onFrameDelta = { dy ->
                    val px = dy.toInt()
                    if (px != 0) webView?.scrollBy(0, px)
                }
            )
        }
    }

    fun navigateTo(rawInput: String) {
        val target = WebBookExtractor.normalizeInputUrl(rawInput)
        hasManualNavigation = true
        currentUrl = target
        activeOverlay = BrowserOverlay.NONE
        savedBanner = null
        savedBookId = null
        webViewRef.value?.loadUrl(target)
    }

    suspend fun captureRenderedHtml(): String {
        val wv = webViewRef.value ?: return ""
        val rawJsResult = suspendCancellableCoroutine<String?> { cont ->
            wv.evaluateJavascript(
                "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })()"
            ) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }
        if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return ""
        return runCatching { gson.fromJson(rawJsResult, String::class.java) }.getOrDefault("")
    }

    fun captureChapterBackToReader(overrideUrl: String? = null) {
        if (!isChapterRescueMode || isExtracting) return
        activeOverlay = BrowserOverlay.NONE
        isExtracting = true
        scope.launch {
            try {
                runCatching {
                    val targetUrl = overrideUrl?.takeIf { it.isNotBlank() }
                        ?: webViewRef.value?.url?.takeIf { it.isNotBlank() }
                        ?: currentUrl

                    // Absorb fresh WebView cookies back into SourceCookieStore so subsequent chapters stay logged in
                    if (sourceId > 0L && targetUrl.startsWith("http", ignoreCase = true)) {
                        val freshCookie = runCatching { CookieManager.getInstance().getCookie(targetUrl).orEmpty() }.getOrDefault("")
                        if (freshCookie.isNotBlank()) {
                            val existingHeaders = com.watchreader.engine.source.SourceCookieStore
                                .getCredentials(sourceId)?.customHeaders.orEmpty()
                            com.watchreader.engine.source.SourceCookieStore.saveLoginCredentials(
                                sourceId = sourceId,
                                urlOrDomain = targetUrl,
                                cookieHeader = freshCookie,
                                customHeaders = existingHeaders
                            )
                        }
                    }

                    // 4s timeout protects Android 7 low-spec WebView from hanging forever in "抓取中..."
                    val renderedHtml = if (webViewRef.value != null) {
                        withTimeoutOrNull(4_000L) { captureRenderedHtml() }.orEmpty()
                    } else {
                        ""
                    }
                    val extracted = withContext(Dispatchers.IO) {
                        val fromDom = if (renderedHtml.length > 40) {
                            WebBookExtractor.extractDeepChapterContent(renderedHtml, targetUrl, aggressive = true)
                        } else {
                            ""
                        }
                        if (fromDom.isNotBlank()) {
                            fromDom
                        } else {
                            val resp = SourceHttpClient.getText(targetUrl)
                            WebBookExtractor.extractDeepChapterContent(resp.bodyText, resp.finalUrl.ifBlank { targetUrl }, aggressive = true)
                        }
                    }
                    if (extracted.isBlank()) {
                        throw IllegalStateException("当前页面未检测到可读正文（若需登录请先完成登录后再点抓取）")
                    }
                    bookRepository.saveManualOnlineChapterContent(attachBookId, attachChapterIndex, extracted)
                    onBack()
                }.onFailure { err ->
                    showToast(err.message ?: "抓取回阅读器失败", danger = true)
                }
            } finally {
                isExtracting = false
            }
        }
    }

    fun analyzeCurrentPage(saveSingleImmediately: Boolean) {
        if (isExtracting || isDownloading) return
        activeOverlay = BrowserOverlay.NONE
        isExtracting = true
        savedBanner = null
        savedBookId = null

        scope.launch {
            runCatching {
                val html = captureRenderedHtml()
                val pageUrl = webViewRef.value?.url?.takeIf { it.isNotBlank() } ?: currentUrl
                val analysis = withContext(Dispatchers.IO) {
                    if (html.length > 80) {
                        WebBookExtractor.analyzeHtml(html, pageUrl)
                    } else {
                        WebBookExtractor.analyzeUrl(pageUrl)
                    }
                }
                if (saveSingleImmediately) {
                    val file = withContext(Dispatchers.IO) {
                        WebBookExtractor.saveSinglePageAsTxt(analysis, booksDir)
                    }
                    val imported = bookRepository.importLocalFile(file)
                    BrowserDownloadHistoryStore.upsert(
                        BrowserDownloadRecord(
                            fileName = file.name,
                            url = pageUrl,
                            localPath = file.absolutePath,
                            extension = "txt",
                            sizeBytes = file.length(),
                            status = BrowserDownloadStatus.SUCCESS,
                            importedBookId = imported.id,
                            note = "网页正文抓取入架（${imported.totalChapters}章）"
                        )
                    )
                    savedBookId = imported.id
                    savedBanner = "已存为离线书《${imported.title}》（${imported.totalChapters}章）"
                } else {
                    analysisResult = analysis
                }
            }.onFailure { err ->
                showToast(err.message ?: "网页解析失败", danger = true)
            }
            isExtracting = false
        }
    }

    fun startChapterDownload(analysis: WebPageAnalysis, maxCount: Int) {
        if (isDownloading) return
        isDownloading = true
        cancelFlag.set(false)
        savedBanner = null
        savedBookId = null
        downloadProgress = WebDownloadProgress(0, minOf(maxCount, analysis.detectedChapters.size), "准备抓取...", 0)

        scope.launch {
            runCatching {
                val dl = WebBookExtractor.downloadChaptersAsTxt(
                    title = analysis.title,
                    sourceUrl = analysis.pageUrl,
                    summaryHint = analysis.summary,
                    chapters = analysis.detectedChapters,
                    maxChapters = maxCount,
                    destDir = booksDir,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { p -> downloadProgress = p }
                )
                val imported = bookRepository.importLocalFile(dl.file)
                BrowserDownloadHistoryStore.upsert(
                    BrowserDownloadRecord(
                        fileName = dl.file.name,
                        url = analysis.pageUrl,
                        localPath = dl.file.absolutePath,
                        extension = "txt",
                        sizeBytes = dl.file.length(),
                        status = BrowserDownloadStatus.SUCCESS,
                        importedBookId = imported.id,
                        note = "批量分章抓取入架（${dl.savedChapters}章）"
                    )
                )
                savedBookId = imported.id
                savedBanner = "已打包下载《${imported.title}》（${dl.savedChapters}章，自动分章完成）"
                analysisResult = null
            }.onFailure { err ->
                showToast(err.message ?: "分章下载失败", danger = true)
            }
            isDownloading = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        if (webViewInitError != null || webView == null) {
            val wvInstall by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
            var httpUrlInput by remember { mutableStateOf(currentUrl) }
            LaunchedEffect(currentUrl) { httpUrlInput = currentUrl }
            val fallbackScroll = rememberScrollState()
            var litePage by remember { mutableStateOf<LiteWebPage?>(null) }
            var liteLoading by remember { mutableStateOf(false) }
            var liteError by remember { mutableStateOf<String?>(null) }
            val liteBackStack = remember { mutableListOf<String>() }

            // Coalesced rotary crown scrolling inside zero-WebView browser mode
            LaunchedEffect(fallbackScroll, lifecycleOwner) {
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    CrownEventBus.collectCoalescedScrollDeltas(
                        transform = { raw ->
                            if (activeOverlay != BrowserOverlay.NONE || analysisResult != null) 0f
                            else latestSettings.applyCrownDirection(raw.deltaPixels) * latestSettings.crownScrollSpeed
                        },
                        onFrameDelta = { delta ->
                            fallbackScroll.dispatchRawDelta(delta)
                        }
                    )
                }
            }

            fun openLitePage(targetUrl: String, pushHistory: Boolean = true) {
                val normalized = WebBookExtractor.normalizeInputUrl(targetUrl)
                if (pushHistory && litePage != null && !litePage!!.url.equals(normalized, ignoreCase = true)) {
                    liteBackStack.add(litePage!!.url)
                    if (liteBackStack.size > 20) liteBackStack.removeAt(0)
                }
                currentUrl = normalized
                httpUrlInput = normalized
                scope.launch {
                    liteLoading = true
                    liteError = null
                    runCatching {
                        WebBookExtractor.browseLiteUrl(normalized)
                    }.onSuccess { page ->
                        litePage = page
                        currentTitle = page.title
                        bookRepository.recordBrowserVisit(page.url, page.title.ifBlank { page.url })
                        fallbackScroll.scrollTo(0)
                    }.onFailure { err ->
                        liteError = err.message ?: "网页打开失败"
                    }
                    liteLoading = false
                }
            }

            LaunchedEffect(Unit) {
                if (currentUrl.startsWith("http://", true) || currentUrl.startsWith("https://", true)) {
                    openLitePage(currentUrl, pushHistory = false)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = shapeSpec.listHorizontalDp, vertical = shapeSpec.listVerticalEdgeDp)
                    .verticalScroll(fallbackScroll),
                verticalArrangement = Arrangement.spacedBy(7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "极速网页浏览",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }

                // Pure-HTTP no-WebView full interactive browser (works on Huawei HarmonyOS 4 even when third-party WebViews are blocked!)
                IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "无 WebView 极速模式（鸿蒙 4 全功能可用）",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "不依赖系统 WebView，纯 HTTP 极速打开网页、点击站内链接、识别章节入架或直链下载书源/APK：",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(WatchPalette.SurfaceElevated)
                            .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                            .padding(horizontal = 8.dp, vertical = 7.dp)
                    ) {
                        if (httpUrlInput.isBlank()) {
                            Text(
                                text = "输入网址（如 https://...）",
                                color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                                fontSize = 10.5.sp
                            )
                        }
                        BasicTextField(
                            value = httpUrlInput,
                            onValueChange = { httpUrlInput = it },
                            singleLine = true,
                            textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                            cursorBrush = SolidColor(WatchPalette.AccentBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = if (liteLoading) "加载中..." else "打开网页",
                            accent = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!liteLoading && httpUrlInput.isNotBlank()) {
                                    openLitePage(httpUrlInput)
                                }
                            }
                        )
                        if (liteBackStack.isNotEmpty()) {
                            CompactActionPill(
                                text = "上一页",
                                modifier = Modifier.weight(0.8f),
                                onClick = {
                                    val prev = liteBackStack.removeAt(liteBackStack.lastIndex)
                                    openLitePage(prev, pushHistory = false)
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(5.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "下载记录(${downloads.size})",
                            modifier = Modifier.weight(1f),
                            onClick = { activeOverlay = BrowserOverlay.DOWNLOADS }
                        )
                        CompactActionPill(
                            text = "直链下载",
                            modifier = Modifier.weight(1f),
                            onClick = { activeOverlay = BrowserOverlay.PROACTIVE_DOWNLOAD }
                        )
                    }
                    Spacer(modifier = Modifier.height(5.dp))
                    if (isChapterRescueMode) {
                        CompactActionPill(
                            text = if (isExtracting) "正在强制抓取..." else "强制提取本章正文回阅读器",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (!isExtracting && httpUrlInput.isNotBlank()) {
                                    captureChapterBackToReader(WebBookExtractor.normalizeInputUrl(httpUrlInput))
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                    }
                    CompactActionPill(
                        text = if (isExtracting) "正在抓取解析..." else "识别章节目录并批量离线",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isExtracting && httpUrlInput.isNotBlank()) {
                                val normalized = WebBookExtractor.normalizeInputUrl(httpUrlInput)
                                currentUrl = normalized
                                scope.launch {
                                    isExtracting = true
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            WebBookExtractor.analyzeUrl(normalized)
                                        }
                                    }.onSuccess { parsed ->
                                        analysisResult = parsed
                                        bookRepository.recordBrowserVisit(
                                            parsed.pageUrl,
                                            parsed.title.ifBlank { parsed.pageUrl }
                                        )
                                    }.onFailure { err ->
                                        showToast("抓取失败：${err.message ?: "网络异常"}", danger = true)
                                    }
                                    isExtracting = false
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "直接抓当前页正文存书架",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isExtracting && httpUrlInput.isNotBlank()) {
                                val normalized = WebBookExtractor.normalizeInputUrl(httpUrlInput)
                                currentUrl = normalized
                                scope.launch {
                                    isExtracting = true
                                    runCatching {
                                        val parsed = withContext(Dispatchers.IO) {
                                            WebBookExtractor.analyzeUrl(normalized)
                                        }
                                        val file = withContext(Dispatchers.IO) {
                                            WebBookExtractor.saveSinglePageAsTxt(parsed, booksDir)
                                        }
                                        val imported = bookRepository.importLocalFile(file)
                                        savedBookId = imported.id
                                        savedBanner = "已存为离线书《${imported.title}》（${imported.totalChapters}章）"
                                    }.onFailure { err ->
                                        showToast("抓取失败：${err.message ?: "网络异常"}", danger = true)
                                    }
                                    isExtracting = false
                                }
                            }
                        }
                    )
                    if (history.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(5.dp))
                        CompactActionPill(
                            text = "浏览历史 (${history.size} 条)",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { activeOverlay = BrowserOverlay.HISTORY }
                        )
                    }
                }

                // Rendered Pure-HTTP page preview + clickable links / direct downloads
                if (!liteError.isNullOrBlank()) {
                    IosTactileCard(accentGlow = WatchPalette.DangerRed, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "页面加载失败：${liteError.orEmpty()}",
                            color = WatchPalette.DangerRed,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
                val loadedLite = litePage
                if (loadedLite != null) {
                    IosTactileCard(accentGlow = WatchPalette.AccentGreen, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = loadedLite.title,
                            color = WatchPalette.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (loadedLite.detectedChaptersCount > 0) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "已识别约 ${loadedLite.detectedChaptersCount} 条章节链接（点上方「识别章节目录」可批量离线）",
                                color = WatchPalette.AccentGreen,
                                fontSize = 9.sp
                            )
                        }
                        if (loadedLite.isAccessBlocked) {
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = loadedLite.blockReason,
                                color = WatchPalette.AccentAmber,
                                fontSize = 9.5.sp
                            )
                        } else if (loadedLite.previewText.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = loadedLite.previewText,
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp,
                                lineHeight = 14.5.sp,
                                maxLines = 12,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (loadedLite.links.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "页内链接（点此继续浏览或下载，共 ${loadedLite.links.size} 条）",
                                color = WatchPalette.AccentBlue,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                loadedLite.links.take(24).forEach { link ->
                                    val label = if (link.isDownloadableFile) {
                                        "⬇ [${link.fileExt.uppercase()}] ${link.title}"
                                    } else {
                                        "› ${link.title}"
                                    }
                                    CompactActionPill(
                                        text = label,
                                        accent = link.isDownloadableFile,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            if (link.isDownloadableFile) {
                                                val decision = BrowserDownloadPolicy.evaluateDownload(
                                                    url = link.url,
                                                    contentDisposition = null,
                                                    mimeType = null
                                                )
                                                downloadBrowserFile(link.url, decision, loadedLite.url)
                                            } else {
                                                openLitePage(link.url)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // WebView repair & Wi-Fi transfer fallback card
                IosTactileCard(accentGlow = WatchPalette.AccentAmber, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = webViewInitError ?: "系统未提供 WebView 组件",
                        color = WatchPalette.AccentAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (wvInstall.message.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = wvInstall.message,
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp
                        )
                    }
                    if (!wvInstall.errorReason.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "原因：${wvInstall.errorReason}",
                            color = WatchPalette.DangerRed,
                            fontSize = 9.5.sp
                        )
                    }
                    if (wvInstall.stage == WebViewInstallStage.DOWNLOADING || wvInstall.stage == WebViewInstallStage.VERIFYING) {
                        Spacer(modifier = Modifier.height(6.dp))
                        IosProgressBar(
                            progress = (wvInstall.percent / 100f).coerceIn(0.05f, 1f),
                            color = WatchPalette.AccentBlue
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (wvInstall.stage == WebViewInstallStage.DOWNLOADING) {
                                CompactActionPill(
                                    text = "暂停下载（保留断点）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { WebViewHealthManager.pauseDownload() }
                                )
                            }
                            CompactActionPill(
                                text = "取消并清理临时文件",
                                danger = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { WebViewHealthManager.cancelDownload(context) }
                            )
                        }
                    } else {
                        if (wvInstall.stage == WebViewInstallStage.PAUSED || (wvInstall.stage == WebViewInstallStage.FAILED && wvInstall.hasPartialDownload)) {
                            Spacer(modifier = Modifier.height(5.dp))
                            IosProgressBar(
                                progress = (wvInstall.percent / 100f).coerceIn(0.03f, 1f),
                                color = if (wvInstall.stage == WebViewInstallStage.PAUSED) WatchPalette.AccentAmber else WatchPalette.DangerRed
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (wvInstall.stage == WebViewInstallStage.PAUSED || (wvInstall.stage == WebViewInstallStage.FAILED && wvInstall.hasPartialDownload)) {
                                CompactActionPill(
                                    text = "继续下载 WebView（断点续传 ${wvInstall.percent}%）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        WebViewHealthManager.startDownloadAndInstall(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl
                                        )
                                    }
                                )
                                CompactActionPill(
                                    text = "取消并清理临时文件",
                                    danger = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { WebViewHealthManager.cancelDownload(context) }
                                )
                            }
                            CompactActionPill(
                                text = "引导安装系统 WebView",
                                accent = wvInstall.stage != WebViewInstallStage.PAUSED && !wvInstall.hasPartialDownload,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val sys = WebViewHealthManager.tryOpenSystemWebViewInstallEntry(context)
                                    if (!sys.launched) {
                                        WebViewHealthManager.startDownloadAndInstall(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl
                                        )
                                    }
                                }
                            )
                            if (wvInstall.hasCachedApk) {
                                CompactActionPill(
                                    text = "流式安装已下载包（华为推荐）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            val ok = WebViewHealthManager.retryInstallCachedApkAsync(
                                                context,
                                                ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                                            )
                                            if (!ok) {
                                                WebViewHealthManager.startDownloadAndInstall(
                                                    context = context,
                                                    overrideDownloadUrl = latestSettings.webviewDownloadUrl,
                                                    strategy = ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                                                )
                                            }
                                        }
                                    }
                                )
                                CompactActionPill(
                                    text = "改用系统安装器安装（免重下）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            WebViewHealthManager.retryInstallCachedApkAsync(
                                                context,
                                                ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                                            )
                                        }
                                    }
                                )
                                CompactActionPill(
                                    text = "导出 APK 到下载目录手动安装",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            WebViewHealthManager.exportCachedApkForManualInstallAsync(context)
                                                .onSuccess { showToast("已导出：${it.name}，请在文件管理点击安装") }
                                                .onFailure { showToast(it.message ?: "导出失败", danger = true) }
                                        }
                                    }
                                )
                            } else {
                                CompactActionPill(
                                    text = "应用内直接下载并安装（华为兼容）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        WebViewHealthManager.startDownloadAndInstall(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl
                                        )
                                    }
                                )
                            }
                            if (!wvInstall.exportedApkPath.isNullOrBlank()) {
                                Text(
                                    text = "已导出：${wvInstall.exportedApkPath}",
                                    color = WatchPalette.AccentGreen,
                                    fontSize = 9.sp,
                                    lineHeight = 12.5.sp
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "用手机 Wi-Fi 网页转书",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWifiAssistant
                    )
                }

                if (!statusNotice.isNullOrBlank()) {
                    Text(
                        text = statusNotice.orEmpty(),
                        color = if (isNoticeDanger) WatchPalette.DangerRed else WatchPalette.AccentGreen,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp
                    )
                }
            }
        } else {
            // Full-screen unobstructed WebView canvas
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize()
            )

            // Thin 2dp top loading progress indicator (draw-phase only — zero layout passes on WebView ticks)
            if (loadProgress in 1..99) {
                val animatedFraction = animateFloatAsState(
                    targetValue = (loadProgress / 100f).coerceIn(0f, 1f),
                    animationSpec = WatchMotion.progressSpec(lowSpec),
                    label = "webview_load_progress"
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .height(2.dp)
                        .drawBehind {
                            val w = size.width * animatedFraction.value.coerceIn(0f, 1f)
                            if (w > 0.5f) {
                                drawRect(
                                    color = WatchPalette.AccentBlue,
                                    size = Size(w, size.height)
                                )
                            }
                        }
                )
            }

            // Transient status / download-rejection toast at top (GPU-only slide, no FBO alpha/scale over WebView)
            if (statusNotice != null || isExtracting) {
                WatchToastBanner(
                    text = if (isExtracting) "正在分析网页正文与目录..." else statusNotice.orEmpty(),
                    isDanger = !isExtracting && isNoticeDanger,
                    applyScale = false,
                    slideFromTop = true,
                    lowSpec = lowSpec,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            start = if (shapeSpec.isRound) shapeSpec.modalHorizontalDp else shapeSpec.listHorizontalDp,
                            end = if (shapeSpec.isRound) shapeSpec.modalHorizontalDp else shapeSpec.listHorizontalDp,
                            top = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerTopDp + 4.dp
                        )
                )
            }

            // In chapter-rescue mode, offer a compact 1-tap pill at bottom-right to send live JS DOM text back to Reader
            if (isChapterRescueMode && activeOverlay == BrowserOverlay.NONE && analysisResult == null && !isDownloading && savedBookId == null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = shapeSpec.listHorizontalDp.coerceAtLeast(10.dp),
                            bottom = (shapeSpec.readerBottomDp + 6.dp).coerceAtLeast(14.dp)
                        )
                        .clip(RoundedCornerShape(14.dp))
                        .background(WatchPalette.AccentGreen.copy(alpha = 0.92f))
                        .border(0.8.dp, Color.White.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                        .clickable {
                            if (settings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            captureChapterBackToReader()
                        }
                        .padding(horizontal = 9.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (isExtracting) "抓取中..." else "抓回阅读器",
                        color = Color.Black,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Customizable Floating Menu Button anchored at Bottom-Left (#3)
            if (activeOverlay == BrowserOverlay.NONE && analysisResult == null && !isDownloading && savedBookId == null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .offset(
                            x = settings.browserMenuOffsetXDp.dp,
                            y = (-settings.browserMenuOffsetYDp).dp
                        )
                        .size(settings.browserMenuSizeDp.dp)
                        .clip(CircleShape)
                        .background(WatchPalette.AccentPillBrush)
                        .border(1.dp, Color.White.copy(alpha = 0.65f), CircleShape)
                        .clickable {
                            if (settings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            activeOverlay = BrowserOverlay.MENU
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "菜单",
                        color = Color.White,
                        fontSize = (settings.browserMenuSizeDp * 0.25f).coerceIn(9f, 13f).sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Consolidated iOS-style Browser Menu Overlay (#3)
        if (activeOverlay == BrowserOverlay.MENU) {
            WatchOverlayEntrance(
                entranceKey = "browser_menu",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.94f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = currentTitle.ifBlank { "浏览器菜单" },
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        CompactActionPill(
                            text = "收起",
                            onClick = { activeOverlay = BrowserOverlay.NONE }
                        )
                    }

                    // Full-width vertically stacked browser menu (100% readable labels)
                    if (isChapterRescueMode) {
                        CompactActionPill(
                            text = "抓取当前页正文回阅读器（第${attachChapterIndex + 1}章）",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { captureChapterBackToReader() }
                        )
                    }
                    Text(
                        text = "快捷跳转",
                        color = WatchPalette.AccentAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    val onFanqie = currentUrl.contains("fanqienovel.com", ignoreCase = true)
                    val onQimao = currentUrl.contains("qimao.com", ignoreCase = true)
                    CompactActionPill(
                        text = if (onFanqie) "番茄小说（当前页）" else "快捷跳转：番茄小说",
                        accent = onFanqie,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { navigateTo(FANQIE_HOME_URL) }
                    )
                    CompactActionPill(
                        text = if (onQimao) "七猫小说（当前页）" else "快捷跳转：七猫小说",
                        accent = onQimao,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { navigateTo(QIMAO_HOME_URL) }
                    )

                    CompactActionPill(
                        text = "搜书 / 输入网址",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            addressInput = currentUrl
                            activeOverlay = BrowserOverlay.ADDRESS
                        }
                    )
                    CompactActionPill(
                        text = "浏览历史 (${history.size} 条)",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { activeOverlay = BrowserOverlay.HISTORY }
                    )
                    CompactActionPill(
                        text = "主动下载当前页 / 指定链接",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            proactiveDownloadUrl = webViewRef.value?.url?.takeIf { it.isNotBlank() } ?: currentUrl
                            activeOverlay = BrowserOverlay.PROACTIVE_DOWNLOAD
                        }
                    )
                    CompactActionPill(
                        text = "下载记录 (${downloads.size} 条)",
                        accent = downloads.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { activeOverlay = BrowserOverlay.DOWNLOADS }
                    )
                    CompactActionPill(
                        text = "抓取当前页正文保存",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { analyzeCurrentPage(saveSingleImmediately = true) }
                    )
                    CompactActionPill(
                        text = "识别章节目录批量下载",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { analyzeCurrentPage(saveSingleImmediately = false) }
                    )
                    CompactActionPill(
                        text = if (canGoBack) "← 返回上一页" else "返回上一页",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            webViewRef.value?.takeIf { it.canGoBack() }?.goBack()
                            activeOverlay = BrowserOverlay.NONE
                        }
                    )
                    CompactActionPill(
                        text = "刷新当前网页",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            webViewRef.value?.reload()
                            activeOverlay = BrowserOverlay.NONE
                        }
                    )
                    CompactActionPill(
                        text = "网页缩小 －",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { webViewRef.value?.zoomOut() }
                    )
                    CompactActionPill(
                        text = "网页放大 ＋",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { webViewRef.value?.zoomIn() }
                    )
                    CompactActionPill(
                        text = if (isDesktopMode) "切换为手机版网页" else "切换为电脑版网页",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            isDesktopMode = !isDesktopMode
                            webViewRef.value?.let { wv ->
                                wv.settings.userAgentString =
                                    if (isDesktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
                                wv.setInitialScale(if (isDesktopMode) 42 else 0)
                                wv.reload()
                            }
                            activeOverlay = BrowserOverlay.NONE
                        }
                    )
                    CompactActionPill(
                        text = "浏览器与镜像设置",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            activeOverlay = BrowserOverlay.NONE
                            onOpenBrowserSettings()
                        }
                    )
                    CompactActionPill(
                        text = "校准悬浮菜单按键",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { activeOverlay = BrowserOverlay.CALIBRATOR }
                    )
                    CompactActionPill(
                        text = "退出搜书浏览器",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onBack
                    )
                }
            }
            }
        }

        // Address / Search Input Overlay
        if (activeOverlay == BrowserOverlay.ADDRESS) {
            WatchOverlayEntrance(
                entranceKey = "browser_address",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                BrowserAddressOverlay(
                    initialText = addressInput,
                    shapeSpec = shapeSpec,
                    onNavigate = { navigateTo(it) },
                    onCancel = { activeOverlay = BrowserOverlay.NONE }
                )
            }
        }

        // Persistent Browsing History Overlay (#13)
        if (activeOverlay == BrowserOverlay.HISTORY) {
            WatchOverlayEntrance(
                entranceKey = "browser_history",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "浏览历史 (${history.size})",
                            color = WatchPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (history.isNotEmpty()) {
                                CompactActionPill(
                                    text = "清空",
                                    danger = true,
                                    onClick = { scope.launch { bookRepository.clearBrowserHistory() } }
                                )
                            }
                            CompactActionPill(
                                text = "返回",
                                onClick = { activeOverlay = BrowserOverlay.MENU }
                            )
                        }
                    }

                    if (history.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "暂无浏览记录",
                                color = WatchPalette.TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(history, key = { it.url }) { entry ->
                                IosTactileCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { navigateTo(entry.url) }
                                ) {
                                    Text(
                                        text = entry.title,
                                        color = WatchPalette.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${fmt.format(Date(entry.visitedAt))} · ${entry.url.substringAfter("://")}",
                                        color = WatchPalette.TextSecondary,
                                        fontSize = 9.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        }

        // Proactive Download Sheet (v2.4.0 #1): trigger download on current page or any target resource URL
        if (activeOverlay == BrowserOverlay.PROACTIVE_DOWNLOAD) {
            WatchOverlayEntrance(
                entranceKey = "browser_proactive_dl",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "主动下载资源",
                            color = WatchPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        CompactActionPill(text = "返回", onClick = { activeOverlay = BrowserOverlay.MENU })
                    }
                    Text(
                        text = "可直接下载当前页或任意目标链接（支持 TXT/EPUB/ZIP/JSON/PDF/APK 等任意格式），并写入下载记录。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                    val activePageUrl = webViewRef.value?.url?.takeIf { it.isNotBlank() } ?: currentUrl
                    CompactActionPill(
                        text = "主动下载当前页面资源",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (activePageUrl.startsWith("http://", true) || activePageUrl.startsWith("https://", true)) {
                                activeOverlay = BrowserOverlay.NONE
                                val baseDecision = BrowserDownloadPolicy.evaluateDownload(activePageUrl)
                                val finalDecision = if (baseDecision.extension.isBlank()) {
                                    val cleanTitle = currentTitle
                                        .replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
                                        .trim()
                                        .take(40)
                                        .ifBlank { "page_${System.currentTimeMillis()}" }
                                    baseDecision.copy(extension = "html", suggestedFileName = "$cleanTitle.html")
                                } else {
                                    baseDecision
                                }
                                downloadBrowserFile(activePageUrl, finalDecision, activePageUrl)
                            } else {
                                showToast("当前页面地址不支持直接下载", danger = true)
                            }
                        }
                    )
                    Text(
                        text = "或输入/粘贴目标资源直链",
                        color = WatchPalette.AccentBlue,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                            .padding(horizontal = 9.dp, vertical = 8.dp)
                    ) {
                        if (proactiveDownloadUrl.isEmpty()) {
                            Text(
                                text = "https://...（TXT/EPUB/ZIP/JSON 等）",
                                color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                                fontSize = 10.5.sp
                            )
                        }
                        BasicTextField(
                            value = proactiveDownloadUrl,
                            onValueChange = { proactiveDownloadUrl = it },
                            singleLine = true,
                            textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.5.sp),
                            cursorBrush = SolidColor(WatchPalette.AccentBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    CompactActionPill(
                        text = "立即下载此目标链接",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val raw = proactiveDownloadUrl.trim()
                            val target = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                                raw
                            } else if (raw.contains('.')) {
                                "https://$raw"
                            } else {
                                ""
                            }
                            if (target.isBlank()) {
                                showToast("请输入有效的 http/https 下载链接", danger = true)
                            } else {
                                activeOverlay = BrowserOverlay.NONE
                                val dec = BrowserDownloadPolicy.evaluateDownload(target)
                                downloadBrowserFile(target, dec, activePageUrl)
                            }
                        }
                    )
                    CompactActionPill(
                        text = "查看下载记录 (${downloads.size} 条)",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { activeOverlay = BrowserOverlay.DOWNLOADS }
                    )
                }
            }
            }
        }

        // Persistent Download History Overlay (v2.3.3)
        if (activeOverlay == BrowserOverlay.DOWNLOADS) {
            WatchOverlayEntrance(
                entranceKey = "browser_downloads",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "下载记录 (${downloads.size})",
                            color = WatchPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (downloads.isNotEmpty()) {
                            CompactActionPill(
                                text = "清空",
                                danger = true,
                                onClick = {
                                    downloads.forEach { d ->
                                        if (d.status == BrowserDownloadStatus.DOWNLOADING) {
                                            BrowserDownloadManager.cancel(d.id)
                                        }
                                    }
                                    BrowserDownloadHistoryStore.clearAll(deleteLocalFiles = false)
                                }
                            )
                        }
                        CompactActionPill(
                            text = "返回",
                            onClick = { activeOverlay = BrowserOverlay.MENU }
                        )
                    }

                    if (downloads.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "暂无下载记录\n（已解除格式限制，任意下载文件都会记录于此）",
                                color = WatchPalette.TextSecondary,
                                fontSize = 11.5.sp,
                                textAlign = TextAlign.Center,
                                lineHeight = 16.sp
                            )
                        }
                    } else {
                        val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            items(downloads, key = { it.id }, contentType = { "download_record" }) { rec ->
                                val statusColor = when (rec.status) {
                                    BrowserDownloadStatus.SUCCESS -> WatchPalette.AccentGreen
                                    BrowserDownloadStatus.DOWNLOADING -> WatchPalette.AccentBlue
                                    BrowserDownloadStatus.PAUSED -> WatchPalette.AccentAmber
                                    BrowserDownloadStatus.FAILED -> WatchPalette.DangerRed
                                }
                                val statusLabel = when (rec.status) {
                                    BrowserDownloadStatus.SUCCESS -> "已完成"
                                    BrowserDownloadStatus.DOWNLOADING -> "下载中 ${rec.progressPercent}%"
                                    BrowserDownloadStatus.PAUSED -> "已暂停 ${rec.progressPercent}%"
                                    BrowserDownloadStatus.FAILED -> "失败"
                                }
                                val displayBytes = if (rec.status == BrowserDownloadStatus.SUCCESS) {
                                    rec.sizeBytes
                                } else if (rec.totalBytes > 0L) {
                                    rec.totalBytes
                                } else {
                                    rec.downloadedBytes
                                }
                                val sizeStr = when {
                                    displayBytes <= 0L -> ""
                                    displayBytes < 1024L -> "${displayBytes}B"
                                    displayBytes < 1024L * 1024L -> "${displayBytes / 1024L}KB"
                                    else -> String.format(Locale.US, "%.1fMB", displayBytes / (1024f * 1024f))
                                }
                                val extLower = rec.extension.lowercase()
                                val localFile = remember(rec.localPath) {
                                    rec.localPath.takeIf { it.isNotBlank() }?.let(::File)
                                }
                                val fileExists = localFile?.exists() == true

                                IosTactileCard(
                                    accentGlow = if (rec.status == BrowserDownloadStatus.PAUSED) WatchPalette.AccentAmber else null,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = rec.fileName,
                                        color = WatchPalette.TextPrimary,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = buildString {
                                            append(statusLabel)
                                            if (extLower.isNotBlank()) append(" · ${extLower.uppercase()}")
                                            if (sizeStr.isNotBlank()) append(" · $sizeStr")
                                            append(" · ${fmt.format(Date(rec.createdAt))}")
                                        },
                                        color = statusColor,
                                        fontSize = 10.sp
                                    )
                                    if (rec.status == BrowserDownloadStatus.DOWNLOADING ||
                                        rec.status == BrowserDownloadStatus.PAUSED ||
                                        (rec.status == BrowserDownloadStatus.FAILED && rec.downloadedBytes > 0L)
                                    ) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        IosProgressBar(
                                            progress = (rec.progressPercent / 100f).coerceIn(0.03f, 1f),
                                            color = statusColor
                                        )
                                    }
                                    if (rec.note.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = rec.note,
                                            color = WatchPalette.TextSecondary,
                                            fontSize = 10.sp,
                                            lineHeight = 14.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (rec.localPath.isNotBlank()) {
                                        val shortPath = remember(rec.localPath) {
                                            val normalized = rec.localPath.replace('\\', '/')
                                            val parts = normalized.split('/').filter { it.isNotBlank() }
                                            if (parts.size >= 2) "${parts[parts.size - 2]}/${parts.last()}" else normalized
                                        }
                                        Text(
                                            text = "路径：$shortPath",
                                            color = WatchPalette.TextSecondary.copy(alpha = 0.8f),
                                            fontSize = 9.5.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        if (rec.importedBookId != null) {
                                            CompactActionPill(
                                                text = "立即阅读此书",
                                                accent = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = { onOpenBook(rec.importedBookId) }
                                            )
                                        } else if (rec.status == BrowserDownloadStatus.SUCCESS && fileExists) {
                                            if (extLower == "txt" || extLower == "epub") {
                                                CompactActionPill(
                                                    text = "导入书架并分章",
                                                    accent = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                    onClick = {
                                                        scope.launch {
                                                            runCatching { bookRepository.importLocalFile(localFile) }
                                                                .onSuccess { book ->
                                                                    BrowserDownloadHistoryStore.upsert(
                                                                        rec.copy(
                                                                            importedBookId = book.id,
                                                                            note = "已入架（${book.totalChapters}章）"
                                                                        )
                                                                    )
                                                                    showToast("已入架：《${book.title}》")
                                                                }
                                                                .onFailure { err ->
                                                                    showToast("导入失败：${err.message ?: "格式异常"}", danger = true)
                                                                }
                                                        }
                                                    }
                                                )
                                            } else if (extLower == "apk") {
                                                CompactActionPill(
                                                    text = "应用内流式安装 APK（华为推荐）",
                                                    accent = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                    onClick = {
                                                        val compat = ApkInstallerHelper.inspectApkCompatibility(context, localFile)
                                                        if (!compat.valid) {
                                                            showToast(compat.errorReason ?: "APK 校验失败", danger = true)
                                                            return@CompactActionPill
                                                        }
                                                        if (!ApkInstallerHelper.canRequestPackageInstalls(context)) {
                                                            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(
                                                                context,
                                                                localFile,
                                                                rec.fileName
                                                            )
                                                            val hasDedicated = ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(context)
                                                            val guidance = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                                                                localApkPath = readablePath,
                                                                isHuaweiOrHonor = ApkInstallerHelper.isHuaweiOrHonorDevice(),
                                                                hasDedicatedSettingsUi = hasDedicated
                                                            )
                                                            BrowserDownloadHistoryStore.upsert(
                                                                rec.copy(note = guidance)
                                                            )
                                                            if (hasDedicated && ApkInstallerHelper.tryOpenDedicatedUnknownSourcesSettings(context)) {
                                                                showToast("请先开启「允许安装未知应用」；本地路径：$readablePath")
                                                            } else {
                                                                showToast(guidance, danger = true)
                                                            }
                                                            return@CompactActionPill
                                                        }
                                                        val res = ApkInstallerHelper.launchApkInstall(
                                                            context = context,
                                                            apkFile = localFile,
                                                            installTag = ApkInstallerHelper.TAG_BROWSER_APK,
                                                            strategy = ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                                                        )
                                                        if (res.launched) {
                                                            showToast("已启动${res.method}，请确认安装")
                                                        } else {
                                                            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(
                                                                context,
                                                                localFile,
                                                                rec.fileName
                                                            )
                                                            showToast("安装失败，本地 APK 路径：$readablePath", danger = true)
                                                        }
                                                    }
                                                )
                                                CompactActionPill(
                                                    text = "用系统安装器安装 APK",
                                                    modifier = Modifier.fillMaxWidth(),
                                                    onClick = {
                                                        if (!ApkInstallerHelper.canRequestPackageInstalls(context) &&
                                                            !ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(context)
                                                        ) {
                                                            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(
                                                                context,
                                                                localFile,
                                                                rec.fileName
                                                            )
                                                            val guidance = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                                                                localApkPath = readablePath,
                                                                isHuaweiOrHonor = ApkInstallerHelper.isHuaweiOrHonorDevice(),
                                                                hasDedicatedSettingsUi = false
                                                            )
                                                            BrowserDownloadHistoryStore.upsert(rec.copy(note = guidance))
                                                            showToast(guidance, danger = true)
                                                            return@CompactActionPill
                                                        }
                                                        val res = ApkInstallerHelper.launchApkInstall(
                                                            context = context,
                                                            apkFile = localFile,
                                                            installTag = ApkInstallerHelper.TAG_BROWSER_APK,
                                                            strategy = ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                                                        )
                                                        if (res.launched) {
                                                            showToast("已调起${res.method}")
                                                        } else {
                                                            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(
                                                                context,
                                                                localFile,
                                                                rec.fileName
                                                            )
                                                            showToast("调起失败，本地 APK 路径：$readablePath", danger = true)
                                                        }
                                                    }
                                                )
                                                CompactActionPill(
                                                    text = "导出 APK 到下载目录手动安装",
                                                    modifier = Modifier.fillMaxWidth(),
                                                    onClick = {
                                                        ApkInstallerHelper.exportApkForManualInstall(context, localFile, rec.fileName)
                                                            .onSuccess { dest ->
                                                                BrowserDownloadHistoryStore.upsert(
                                                                    rec.copy(note = "已导出至 ${dest.absolutePath}")
                                                                )
                                                                showToast("已导出到：${dest.name}，可在文件管理点击安装")
                                                            }
                                                            .onFailure { err ->
                                                                showToast("导出失败：${err.message ?: "存储不可写"}", danger = true)
                                                            }
                                                    }
                                                )
                                            } else if ((extLower == "zip" || extLower == "json") && sourceRepository != null) {
                                                CompactActionPill(
                                                    text = "解析并导入为书源",
                                                    accent = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                    onClick = {
                                                        scope.launch {
                                                            runCatching { sourceRepository.importSourcesFromLocalFile(localFile) }
                                                                .onSuccess { rep ->
                                                                    val msg = "已导入 ${rep.importedLegadoCount} 个书源 + ${rep.importedWebsiteCount} 个网站源"
                                                                    BrowserDownloadHistoryStore.upsert(rec.copy(note = msg))
                                                                    showToast(msg)
                                                                }
                                                                .onFailure { err ->
                                                                    showToast("书源解析失败：${err.message ?: "非书源格式"}", danger = true)
                                                                }
                                                        }
                                                    }
                                                )
                                            }
                                        } else if (rec.status == BrowserDownloadStatus.DOWNLOADING) {
                                            CompactActionPill(
                                                text = "暂停下载",
                                                accent = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = {
                                                    BrowserDownloadManager.pause(rec.id)
                                                    showToast("正在暂停：${rec.fileName}")
                                                }
                                            )
                                            CompactActionPill(
                                                text = "取消并清理临时文件",
                                                danger = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = {
                                                    BrowserDownloadManager.cancel(rec.id)
                                                    showToast("已取消并清理临时文件")
                                                }
                                            )
                                        } else if (rec.status == BrowserDownloadStatus.PAUSED ||
                                            rec.status == BrowserDownloadStatus.FAILED
                                        ) {
                                            CompactActionPill(
                                                text = if (rec.status == BrowserDownloadStatus.PAUSED) {
                                                    "继续下载（断点续传）"
                                                } else if (rec.downloadedBytes > 0L) {
                                                    "继续 / 重试下载（断点续传）"
                                                } else {
                                                    "重试下载"
                                                },
                                                accent = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = {
                                                    val freshCookie = runCatching {
                                                        CookieManager.getInstance().getCookie(rec.url).orEmpty()
                                                    }.getOrDefault("")
                                                    val extra = if (freshCookie.isNotBlank()) {
                                                        mapOf("Cookie" to freshCookie)
                                                    } else emptyMap()
                                                    BrowserDownloadManager.resumeOrRetry(
                                                        recordId = rec.id,
                                                        overrideHeaders = extra,
                                                        bookRepository = bookRepository,
                                                        onBookImported = { bookId, title, chapters ->
                                                            scope.launch {
                                                                savedBookId = bookId
                                                                savedBanner = "已续传完成并入架：《$title》（${chapters}章）"
                                                            }
                                                        },
                                                        onStatusNotice = { msg, danger ->
                                                            scope.launch { showToast(msg, danger = danger) }
                                                        }
                                                    )
                                                }
                                            )
                                            CompactActionPill(
                                                text = "取消并清理临时文件",
                                                danger = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = {
                                                    BrowserDownloadManager.cancel(rec.id)
                                                    showToast("已取消并清理临时文件")
                                                }
                                            )
                                        }
                                        if (rec.status == BrowserDownloadStatus.SUCCESS) {
                                            CompactActionPill(
                                                text = "删除记录",
                                                danger = true,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = { BrowserDownloadHistoryStore.remove(rec.id, deleteLocalFile = false) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }

        // First-launch & on-demand Menu Calibrator Overlay (#3)
        if (activeOverlay == BrowserOverlay.CALIBRATOR) {
            WatchOverlayEntrance(
                entranceKey = "browser_calibrator",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                BrowserMenuCalibratorOverlay(
                    isFirstLaunch = !settings.browserMenuCalibrated,
                    initialSizeDp = settings.browserMenuSizeDp,
                    initialOffsetXDp = settings.browserMenuOffsetXDp,
                    initialOffsetYDp = settings.browserMenuOffsetYDp,
                    shapeSpec = shapeSpec,
                    onSave = { sizeDp, xDp, yDp ->
                        scope.launch {
                            readerPreferences.updateBrowserMenuLayout(sizeDp, xDp, yDp, markCalibrated = true)
                            activeOverlay = BrowserOverlay.NONE
                            showToast("菜单位置已保存，随时可在菜单中重新调整")
                        }
                    },
                    onCancel = if (settings.browserMenuCalibrated) {
                        { activeOverlay = BrowserOverlay.MENU }
                    } else null
                )
            }
        }

        // Chapter analysis & batch download sheet
        val analysis = analysisResult
        if (analysis != null) {
            WatchOverlayEntrance(
                entranceKey = "browser_analysis_${analysis.pageUrl}",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "网页识别结果",
                            color = WatchPalette.AccentGreen,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        CompactActionPill(text = "关闭", onClick = { analysisResult = null })
                    }
                    Text(
                        text = analysis.title,
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (analysis.summary.isNotBlank()) {
                        Text(
                            text = analysis.summary,
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "检测到目录章节：${analysis.detectedChapters.size} 章",
                        color = WatchPalette.AccentBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (analysis.detectedChapters.isNotEmpty()) {
                        CompactActionPill(
                            text = "下载前 20 章并分章",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { startChapterDownload(analysis, 20) }
                        )
                        CompactActionPill(
                            text = "下载前 50 章并分章",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { startChapterDownload(analysis, 50) }
                        )
                        if (analysis.detectedChapters.size > 50) {
                            CompactActionPill(
                                text = "下载前 120 章并分章",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { startChapterDownload(analysis, 120) }
                            )
                        }
                    }
                    CompactActionPill(
                        text = "仅保存当前页正文为 TXT",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            analysisResult = null
                            analyzeCurrentPage(saveSingleImmediately = true)
                        }
                    )
                }
            }
            }
        }

        // Download progress overlay
        if (isDownloading) {
            val p = downloadProgress
            WatchOverlayEntrance(
                entranceKey = "browser_dl_progress",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.94f))
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = "正在下载并分章...",
                        color = WatchPalette.AccentBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    Text(
                        text = "${p?.completed ?: 0} / ${p?.total ?: 1} · ${p?.currentTitle.orEmpty()}",
                        color = WatchPalette.TextPrimary,
                        fontSize = 11.sp,
                        maxLines = 2
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    CompactActionPill(
                        text = "停止下载",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { cancelFlag.set(true) }
                    )
                }
            }
            }
        }

        // Saved book confirmation banner
        val readyBookId = savedBookId
        if (readyBookId != null && !isDownloading) {
            WatchOverlayEntrance(
                entranceKey = "browser_saved_$readyBookId",
                applyScale = (webView == null),
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.92f))
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(
                    accentGlow = WatchPalette.AccentGreen,
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = savedBanner ?: "书籍已导入书架",
                        color = WatchPalette.AccentGreen,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactActionPill(
                            text = "立即打开阅读",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                savedBookId = null
                                onOpenBook(readyBookId)
                            }
                        )
                        CompactActionPill(
                            text = "继续浏览网页",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { savedBookId = null }
                        )
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun BrowserAddressOverlay(
    initialText: String,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onNavigate: (String) -> Unit,
    onCancel: () -> Unit
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    var text by remember { mutableStateOf(initialText) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
            .padding(
                horizontal = shapeSpec.listHorizontalDp,
                vertical = shapeSpec.listVerticalEdgeDp
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "搜索或输入网址",
                    color = WatchPalette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "取消", onClick = onCancel)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(
                        onGo = {
                            keyboardController?.hide()
                            onNavigate(text)
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            CompactActionPill(
                text = "前往 / 必应搜书",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    keyboardController?.hide()
                    onNavigate(text)
                }
            )
            Text(text = "快捷跳转", color = WatchPalette.AccentAmber, fontSize = 11.sp)
            CompactActionPill(
                text = "番茄小说官网",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onNavigate(FANQIE_HOME_URL) }
            )
            CompactActionPill(
                text = "七猫小说官网",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onNavigate(QIMAO_HOME_URL) }
            )
            Text(text = "其他快捷书站", color = WatchPalette.TextSecondary, fontSize = 11.sp)
            CompactActionPill(
                text = "必应搜书",
                modifier = Modifier.fillMaxWidth(),
                onClick = { onNavigate("https://cn.bing.com/") }
            )
            CompactActionPill(
                text = "汉典古籍",
                modifier = Modifier.fillMaxWidth(),
                onClick = { onNavigate("https://gj.zdic.net/") }
            )
            CompactActionPill(
                text = "纵横中文网",
                modifier = Modifier.fillMaxWidth(),
                onClick = { onNavigate("https://www.zongheng.com/") }
            )
        }
    }
}
