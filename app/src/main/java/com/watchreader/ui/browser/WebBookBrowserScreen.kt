package com.watchreader.ui.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.Text
import com.google.gson.Gson
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.web.BrowserDownloadPolicy
import com.watchreader.engine.web.WebBookExtractor
import com.watchreader.engine.web.WebDownloadProgress
import com.watchreader.engine.web.WebPageAnalysis
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    CALIBRATOR
}

/**
 * WatchReader v2.0.0 Built-in Book Browser (#3 + #13):
 * - Full-screen WebView with disabled edge-swipe exit conflict (exited cleanly via Menu or Back).
 * - Consolidated floating Menu button anchored at bottom-left with first-launch centered size/position calibrator.
 * - Persistent Room browsing history.
 * - Strict download filter: allows ONLY .txt & .epub downloads and immediately rejects all other file types.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebBookBrowserScreen(
    bookRepository: BookRepository,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onOpenWifiAssistant: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val history by bookRepository.observeBrowserHistory().collectAsStateWithLifecycle(initialValue = emptyList())
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var currentUrl by remember { mutableStateOf(settings.browserHomepage.ifBlank { DEFAULT_START_URL }) }
    var hasManualNavigation by remember { mutableStateOf(false) }
    var currentTitle by remember { mutableStateOf("搜书浏览器") }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var isDesktopMode by remember { mutableStateOf(settings.browserDefaultDesktop) }

    var activeOverlay by remember { mutableStateOf(BrowserOverlay.NONE) }
    var addressInput by remember { mutableStateOf("") }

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

    fun downloadDirectAllowedBook(url: String, fileName: String) {
        if (isDownloading) return
        isDownloading = true
        downloadProgress = WebDownloadProgress(0, 1, "正在下载 $fileName...", 0)
        scope.launch {
            runCatching {
                val destFile = File(booksDir, fileName)
                withContext(Dispatchers.IO) {
                    SourceHttpClient.downloadToFile(url = url, destFile = destFile)
                }
                bookRepository.importLocalFile(destFile)
            }.onSuccess { imported ->
                savedBookId = imported.id
                savedBanner = "已下载并自动分章导入：《${imported.title}》（${imported.totalChapters}章）"
            }.onFailure { err ->
                showToast("下载失败：${err.message ?: "网络异常"}", danger = true)
            }
            isDownloading = false
        }
    }

    // Create WebView safely once with strict TXT/EPUB-only DownloadListener + History tracking
    val webView = remember(context) {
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
                    if (!decision.allowed) {
                        showToast(decision.rejectReason, danger = true)
                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                    } else {
                        downloadDirectAllowedBook(url, decision.suggestedFileName)
                    }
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
                        // Strict direct-link filter (#13): immediately reject non-TXT/EPUB file links
                        val blockedReason = BrowserDownloadPolicy.detectBlockedDirectFileUrl(uriStr)
                        if (blockedReason != null) {
                            showToast(blockedReason, danger = true)
                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            return true
                        }
                        // Direct .txt / .epub link -> download & import straight to shelf
                        if (BrowserDownloadPolicy.isDirectAllowedBookUrl(uriStr)) {
                            val dec = BrowserDownloadPolicy.evaluateDownload(uriStr)
                            if (dec.allowed) {
                                downloadDirectAllowedBook(uriStr, dec.suggestedFileName)
                                return true
                            }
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
                loadUrl(currentUrl)
            }
        }.onFailure { err ->
            webViewInitError = err.message ?: "当前手表未安装系统 WebView 组件"
        }.getOrNull()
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
            CrownEventBus.events.collect { raw ->
                if (activeOverlay == BrowserOverlay.NONE && analysisResult == null && !isDownloading && savedBookId == null) {
                    val s = latestSettings
                    val directed = s.applyCrownDirection(raw.deltaPixels)
                    val dy = (directed * s.crownScrollSpeed.coerceIn(4f, 26f) * 1.4f).toInt()
                    webView?.scrollBy(0, dy)
                }
            }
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
                        text = "极速网页抓书",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }

                // Pure-HTTP no-WebView book extractor (keeps 100% browser features working on Huawei watches without WebView!)
                IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "无 WebView 极速模式（全功能可用）",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "当前手表缺少系统 WebView，已自动启用纯 HTTP 抓书引擎。输入小说网址或目录页链接，即可解析正文、识别章节并离线入架：",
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
                    CompactActionPill(
                        text = if (isExtracting) "正在抓取解析..." else "抓取并识别章节目录",
                        accent = true,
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
                        CompactActionPill(
                            text = "取消下载",
                            danger = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { WebViewHealthManager.cancelDownload() }
                        )
                    } else {
                        Spacer(modifier = Modifier.height(6.dp))
                        CompactActionPill(
                            text = "下载/安装系统 WebView",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val sys = WebViewHealthManager.tryOpenSystemWebViewInstallEntry(context)
                                if (!sys.launched) {
                                    scope.launch {
                                        WebViewHealthManager.downloadAndInstallWebView(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl
                                        )
                                    }
                                }
                            }
                        )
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

            // Thin 2dp top loading progress indicator
            if (loadProgress in 1..99) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth(loadProgress / 100f)
                        .height(2.dp)
                        .background(WatchPalette.AccentBlue)
                )
            }

            // Transient status / download-rejection toast at top
            AnimatedVisibility(
                visible = statusNotice != null || isExtracting,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        start = shapeSpec.listHorizontalDp,
                        end = shapeSpec.listHorizontalDp,
                        top = shapeSpec.readerTopDp + 4.dp
                    )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isNoticeDanger) WatchPalette.DangerRedDark.copy(alpha = 0.94f)
                            else WatchPalette.SurfaceElevated.copy(alpha = 0.94f)
                        )
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (isExtracting) "正在分析网页正文与目录..." else statusNotice.orEmpty(),
                        color = Color.White,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        maxLines = 3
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

                    // Quick-jump shortcuts: Fanqie & Qimao (shortcuts only, NOT overriding start page)
                    Text(
                        text = "快捷跳转",
                        color = WatchPalette.AccentAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val onFanqie = currentUrl.contains("fanqienovel.com", ignoreCase = true)
                        val onQimao = currentUrl.contains("qimao.com", ignoreCase = true)
                        CompactActionPill(
                            text = if (onFanqie) "番茄小说 ●" else "番茄小说",
                            accent = onFanqie,
                            modifier = Modifier.weight(1f),
                            onClick = { navigateTo(FANQIE_HOME_URL) }
                        )
                        CompactActionPill(
                            text = if (onQimao) "七猫小说 ●" else "七猫小说",
                            accent = onQimao,
                            modifier = Modifier.weight(1f),
                            onClick = { navigateTo(QIMAO_HOME_URL) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "搜书/输网址",
                            accent = true,
                            modifier = Modifier.weight(1.2f),
                            onClick = {
                                addressInput = currentUrl
                                activeOverlay = BrowserOverlay.ADDRESS
                            }
                        )
                        CompactActionPill(
                            text = "历史 (${history.size})",
                            modifier = Modifier.weight(0.9f),
                            onClick = { activeOverlay = BrowserOverlay.HISTORY }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "抓正文保存",
                            accent = true,
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { analyzeCurrentPage(saveSingleImmediately = true) }
                        )
                        CompactActionPill(
                            text = "目录下载",
                            accent = true,
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { analyzeCurrentPage(saveSingleImmediately = false) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = if (canGoBack) "← 后退" else "后退",
                            modifier = Modifier.weight(1f),
                            onClick = {
                                webViewRef.value?.takeIf { it.canGoBack() }?.goBack()
                                activeOverlay = BrowserOverlay.NONE
                            }
                        )
                        CompactActionPill(
                            text = "刷新",
                            modifier = Modifier.weight(1f),
                            onClick = {
                                webViewRef.value?.reload()
                                activeOverlay = BrowserOverlay.NONE
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "缩小 －",
                            modifier = Modifier.weight(1f),
                            onClick = { webViewRef.value?.zoomOut() }
                        )
                        CompactActionPill(
                            text = "放大 ＋",
                            modifier = Modifier.weight(1f),
                            onClick = { webViewRef.value?.zoomIn() }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = if (isDesktopMode) "切手机版" else "切电脑版",
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1f),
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
                            text = "菜单设置",
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                activeOverlay = BrowserOverlay.NONE
                                onOpenBrowserSettings()
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "校准按键",
                            modifier = Modifier.weight(1f),
                            onClick = { activeOverlay = BrowserOverlay.CALIBRATOR }
                        )
                        CompactActionPill(
                            text = "退出浏览器",
                            danger = true,
                            modifier = Modifier.weight(1f),
                            onClick = onBack
                        )
                    }
                }
            }
        }

        // Address / Search Input Overlay
        if (activeOverlay == BrowserOverlay.ADDRESS) {
            BrowserAddressOverlay(
                initialText = addressInput,
                shapeSpec = shapeSpec,
                onNavigate = { navigateTo(it) },
                onCancel = { activeOverlay = BrowserOverlay.NONE }
            )
        }

        // Persistent Browsing History Overlay (#13)
        if (activeOverlay == BrowserOverlay.HISTORY) {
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

        // First-launch & on-demand Menu Calibrator Overlay (#3)
        if (activeOverlay == BrowserOverlay.CALIBRATOR) {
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

        // Chapter analysis & batch download sheet
        val analysis = analysisResult
        if (analysis != null) {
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            CompactActionPill(
                                text = "下载前20章",
                                accent = true,
                                modifier = Modifier.weight(1f),
                                onClick = { startChapterDownload(analysis, 20) }
                            )
                            CompactActionPill(
                                text = "下载前50章",
                                modifier = Modifier.weight(1f),
                                onClick = { startChapterDownload(analysis, 50) }
                            )
                        }
                        if (analysis.detectedChapters.size > 50) {
                            CompactActionPill(
                                text = "下载前120章",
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

        // Download progress overlay
        if (isDownloading) {
            val p = downloadProgress
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.94f))
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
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

        // Saved book confirmation banner
        val readyBookId = savedBookId
        if (readyBookId != null && !isDownloading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.92f))
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(accentGlow = WatchPalette.AccentGreen, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = savedBanner ?: "书籍已导入书架",
                        color = WatchPalette.AccentGreen,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CompactActionPill(
                            text = "继续浏览",
                            modifier = Modifier.weight(1f),
                            onClick = { savedBookId = null }
                        )
                        CompactActionPill(
                            text = "立即阅读",
                            accent = true,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                savedBookId = null
                                onOpenBook(readyBookId)
                            }
                        )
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
            Text(text = "快捷跳转", color = WatchPalette.AccentAmber, fontSize = 10.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                CompactActionPill(
                    text = "番茄小说",
                    accent = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigate(FANQIE_HOME_URL) }
                )
                CompactActionPill(
                    text = "七猫小说",
                    accent = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigate(QIMAO_HOME_URL) }
                )
            }
            Text(text = "其他快捷书站", color = WatchPalette.TextSecondary, fontSize = 10.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                CompactActionPill(
                    text = "必应",
                    horizontalPadding = 4.dp,
                    modifier = Modifier.weight(0.85f),
                    onClick = { onNavigate("https://cn.bing.com/") }
                )
                CompactActionPill(
                    text = "汉典古籍",
                    horizontalPadding = 4.dp,
                    modifier = Modifier.weight(1.3f),
                    onClick = { onNavigate("https://gj.zdic.net/") }
                )
                CompactActionPill(
                    text = "纵横",
                    horizontalPadding = 4.dp,
                    modifier = Modifier.weight(0.85f),
                    onClick = { onNavigate("https://www.zongheng.com/") }
                )
            }
        }
    }
}
