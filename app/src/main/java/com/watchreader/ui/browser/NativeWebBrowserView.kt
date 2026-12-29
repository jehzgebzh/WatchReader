package com.watchreader.ui.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.web.NativeWebBlock
import com.watchreader.engine.web.NativeWebDocument
import com.watchreader.engine.web.NativeWebEngine
import com.watchreader.engine.web.NativeWebForm
import com.watchreader.engine.web.WebBookExtractor
import com.watchreader.engine.web.WebSearchEngine
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.components.Text
import com.watchreader.ui.theme.ScreenShapeSpec
import com.watchreader.ui.theme.WatchPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure Compose zero-WebView interactive web browser for watches where system WebView is absent
 * or stripped (such as Huawei Watch 4 on latest HarmonyOS 4).
 * Supports:
 * - Native Compose rich-text rendering (headings, paragraphs, on-demand downsampled inline images)
 * - In-page `<form>` detection & native GET/POST submission (site search & login forms)
 * - Domain Cookie jar persistence + 1-tap save to book source
 * - Smart pagination (Prev / TOC / Next), multi-step back stack, direct downloads & book extraction
 * - Frame-coalesced rotary crown scrolling and 360px-480px round watch safe-area layout
 */
@Composable
internal fun NativeWebBrowserView(
    currentUrl: String,
    sourceId: Long,
    settings: ReaderSettings,
    shapeSpec: ScreenShapeSpec,
    isChapterRescueMode: Boolean,
    isExtracting: Boolean,
    downloadsCount: Int,
    historyCount: Int,
    webViewNotice: String,
    isOverlayOpen: Boolean,
    statusNotice: String?,
    isNoticeDanger: Boolean,
    onUrlChanged: (String, String) -> Unit,
    onRecordVisit: (String, String) -> Unit,
    onCaptureChapterToReader: (String) -> Unit,
    onAnalyzeChapters: (String) -> Unit,
    onSaveSinglePageToShelf: (String) -> Unit,
    onDownloadLink: (url: String, refererUrl: String) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenProactiveDownload: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenWifiAssistant: () -> Unit,
    canSwitchToSystemWebView: Boolean = false,
    onSwitchToSystemWebView: () -> Unit = {},
    onOpenInExternalBrowser: (String) -> Unit = {},
    onOpenBrowserSettings: () -> Unit = {},
    onShowToast: (String, Boolean) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestSettings by rememberUpdatedState(settings)
    val latestOverlayOpen by rememberUpdatedState(isOverlayOpen)
    val scrollState = rememberScrollState()
    val isCompactRound = shapeSpec.isRound && minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp) <= 200

    var urlInput by remember { mutableStateOf(currentUrl) }
    var doc by remember { mutableStateOf<NativeWebDocument?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var expandFullBody by remember { mutableStateOf(false) }
    var onlyDownloadLinks by remember { mutableStateOf(false) }
    var showAddressTools by remember { mutableStateOf(false) }
    var showSystemNote by remember { mutableStateOf(false) }
    var selectedSearchEngine by remember { mutableStateOf(WebSearchEngine.AUTO) }
    var lastSearchQuery by remember { mutableStateOf("") }
    var lastMatchedSearchEngine by remember { mutableStateOf<WebSearchEngine?>(null) }
    var lastSkippedSearchEngines by remember { mutableStateOf<List<WebSearchEngine>>(emptyList()) }
    var activeLoadJob by remember { mutableStateOf<Job?>(null) }
    val backStack = remember { mutableListOf<String>() }
    val formValues = remember { mutableStateMapOf<String, String>() }
    val loadedBitmaps = remember { mutableStateMapOf<String, ImageBitmap>() }
    val loadingImages = remember { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(currentUrl) {
        if (currentUrl.isNotBlank() && currentUrl != urlInput) {
            urlInput = currentUrl
        }
    }

    // Coalesced rotary crown scrolling
    LaunchedEffect(scrollState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    if (latestOverlayOpen) 0f
                    else latestSettings.applyCrownDirection(raw.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta -> scrollState.dispatchRawDelta(delta) }
            )
        }
    }

    fun applyLoadedDocument(loaded: NativeWebDocument) {
        val isPageSwitch = doc?.url != loaded.url
        doc = loaded
        if (loaded.matchedSearchEngine != null) {
            lastMatchedSearchEngine = loaded.matchedSearchEngine
            lastSkippedSearchEngines = loaded.skippedSearchEngines
        }
        if (isPageSwitch) {
            // Release previous page bitmaps & stale form inputs immediately for low-RAM watches
            loadedBitmaps.clear()
            loadingImages.clear()
            formValues.clear()
        }
        expandFullBody = false
        onlyDownloadLinks = false
        urlInput = loaded.url
        onUrlChanged(loaded.url, loaded.title)
        onRecordVisit(loaded.url, loaded.title.ifBlank { loaded.url })
        // Pre-seed form defaults
        loaded.forms.forEach { form ->
            form.fields.forEach { f ->
                val key = "${form.id}:${f.name}"
                if (!formValues.containsKey(key) && f.initialValue.isNotBlank()) {
                    formValues[key] = f.initialValue
                }
            }
        }
        scope.launch { scrollState.scrollTo(0) }
    }

    fun openNativeUrl(
        targetInput: String,
        pushHistory: Boolean = true,
        forceEngine: WebSearchEngine? = null
    ) {
        val trimmed = targetInput.trim()
        if (trimmed.isEmpty()) return
        val currentDocUrl = doc?.url
        val isSearch = forceEngine != null || NativeWebEngine.isLikelySearchQuery(trimmed)
        if (isSearch) {
            lastSearchQuery = trimmed
        }
        val previewUrl = if (isSearch) {
            NativeWebEngine.buildSearchUrl(trimmed, forceEngine ?: selectedSearchEngine)
        } else {
            WebBookExtractor.normalizeInputUrl(trimmed)
        }
        if (pushHistory && !currentDocUrl.isNullOrBlank() && !currentDocUrl.equals(previewUrl, ignoreCase = true)) {
            backStack.add(currentDocUrl)
            if (backStack.size > 24) backStack.removeAt(0)
        }
        urlInput = if (isSearch) trimmed else previewUrl
        // Cancel stale in-flight navigation so slow earlier responses never overwrite newer clicks
        activeLoadJob?.cancel()
        activeLoadJob = scope.launch {
            isLoading = true
            loadError = null
            runCatching {
                if (isSearch) {
                    NativeWebEngine.searchWebBooks(
                        rawQuery = trimmed,
                        preferredEngine = forceEngine ?: selectedSearchEngine,
                        sourceId = sourceId
                    )
                } else {
                    NativeWebEngine.openUrl(
                        url = previewUrl,
                        refererUrl = currentDocUrl.orEmpty(),
                        sourceId = sourceId
                    )
                }
            }.onSuccess { loaded ->
                applyLoadedDocument(loaded)
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    loadError = err.message ?: "网页打开失败"
                }
            }
            isLoading = false
        }
    }

    fun submitNativeForm(form: NativeWebForm) {
        val values = LinkedHashMap<String, String>()
        form.fields.forEach { f ->
            values[f.name] = formValues["${form.id}:${f.name}"].orEmpty()
        }
        val prevUrl = doc?.url.orEmpty()
        if (prevUrl.isNotBlank()) {
            backStack.add(prevUrl)
            if (backStack.size > 24) backStack.removeAt(0)
        }
        activeLoadJob?.cancel()
        activeLoadJob = scope.launch {
            isLoading = true
            loadError = null
            runCatching {
                NativeWebEngine.submitForm(
                    form = form,
                    userFieldValues = values,
                    refererUrl = prevUrl,
                    sourceId = sourceId
                )
            }.onSuccess { loaded ->
                applyLoadedDocument(loaded)
                if (form.isLoginForm && loaded.capturedCookieCount > 0) {
                    val cookieHdr = NativeWebEngine.getCookieHeaderForUrl(loaded.url, sourceId)
                    if (sourceId > 0L && cookieHdr.isNotBlank()) {
                        SourceCookieStore.saveLoginCredentials(
                            sourceId = sourceId,
                            urlOrDomain = loaded.url,
                            cookieHeader = cookieHdr
                        )
                        onShowToast("登录成功，已自动保存 ${loaded.capturedCookieCount} 项书源 Cookie", false)
                    } else {
                        onShowToast("表单已提交，已捕获 ${loaded.capturedCookieCount} 项网站 Cookie", false)
                    }
                }
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    loadError = err.message ?: "表单提交失败"
                }
            }
            isLoading = false
        }
    }

    // Auto-open initial URL when entering native zero-WebView browser
    LaunchedEffect(Unit) {
        if (currentUrl.startsWith("http://", true) || currentUrl.startsWith("https://", true)) {
            openNativeUrl(currentUrl, pushHistory = false)
        } else {
            showAddressTools = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = shapeSpec.listHorizontalDp, vertical = shapeSpec.listVerticalEdgeDp)
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(7.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 1. Round-safe header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.listHeaderInsetDp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isCompactRound) "原生浏览" else "原生网页浏览",
                color = WatchPalette.TextPrimary,
                fontSize = if (isCompactRound) 13.5.sp else 14.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            CompactActionPill(text = "返回", onClick = onBack)
        }

        // 2. Compact navigation + address bar toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (backStack.isNotEmpty()) {
                CompactActionPill(
                    text = "后退",
                    modifier = Modifier.weight(0.9f),
                    onClick = {
                        val prev = backStack.removeAt(backStack.lastIndex)
                        openNativeUrl(prev, pushHistory = false)
                    }
                )
            }
            CompactActionPill(
                text = if (showAddressTools) "收起搜书" else "搜书/网址",
                accent = doc == null || showAddressTools,
                modifier = Modifier.weight(1.2f),
                onClick = { showAddressTools = !showAddressTools }
            )
            CompactActionPill(
                text = if (isLoading) "加载中" else "刷新",
                modifier = Modifier.weight(0.9f),
                onClick = {
                    val u = urlInput.ifBlank { doc?.url.orEmpty() }
                    if (!isLoading && u.isNotBlank()) openNativeUrl(u, pushHistory = false)
                }
            )
        }

        if (isChapterRescueMode) {
            CompactActionPill(
                text = if (isExtracting) "正在强制抓取..." else "强制提取本章正文回阅读器",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val target = doc?.url?.ifBlank { urlInput } ?: urlInput
                    if (!isExtracting && target.isNotBlank()) {
                        onCaptureChapterToReader(WebBookExtractor.normalizeInputUrl(target))
                    }
                }
            )
        }

        // 3. Address & Browser Tools Drawer (auto-expanded when no page loaded)
        if (showAddressTools || doc == null) {
            IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(WatchPalette.SurfaceElevated)
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                        .padding(horizontal = 8.dp, vertical = 7.dp)
                ) {
                    if (urlInput.isBlank()) {
                        Text(
                            text = "输入书名搜书 或 网址 https://...",
                            color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                            fontSize = 10.5.sp
                        )
                    }
                    BasicTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                        cursorBrush = SolidColor(WatchPalette.AccentBlue),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(modifier = Modifier.height(5.dp))
                val activeMatchedEngine = doc?.matchedSearchEngine ?: lastMatchedSearchEngine
                val activeSkippedEngines = if (doc?.matchedSearchEngine != null) {
                    doc?.skippedSearchEngines.orEmpty()
                } else {
                    lastSkippedSearchEngines
                }
                val engineButtons = listOf(
                    WebSearchEngine.AUTO,
                    WebSearchEngine.BING,
                    WebSearchEngine.SOGOU,
                    WebSearchEngine.BAIDU
                )
                val onPickEngine: (WebSearchEngine) -> Unit = { engine ->
                    selectedSearchEngine = engine
                    val reSearchTarget = when {
                        NativeWebEngine.isLikelySearchQuery(urlInput) -> urlInput.trim()
                        doc?.matchedSearchEngine != null && lastSearchQuery.isNotBlank() -> lastSearchQuery
                        else -> ""
                    }
                    if (reSearchTarget.isNotBlank() && !isLoading) {
                        openNativeUrl(reSearchTarget, pushHistory = false, forceEngine = engine)
                        showAddressTools = false
                    }
                }
                if (isCompactRound) {
                    // 2x2 layout prevents any text clipping on 360px (180dp) compact round watches
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        engineButtons.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                pair.forEach { engine ->
                                    val isAutoHit = selectedSearchEngine == WebSearchEngine.AUTO && activeMatchedEngine == engine
                                    CompactActionPill(
                                        text = if (isAutoHit) "${engine.label}✓" else engine.label,
                                        accent = selectedSearchEngine == engine || isAutoHit,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onPickEngine(engine) }
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        engineButtons.forEach { engine ->
                            val isAutoHit = selectedSearchEngine == WebSearchEngine.AUTO && activeMatchedEngine == engine
                            CompactActionPill(
                                text = if (isAutoHit) "${engine.label}✓" else engine.label,
                                accent = selectedSearchEngine == engine || isAutoHit,
                                modifier = Modifier.weight(1f),
                                onClick = { onPickEngine(engine) }
                            )
                        }
                    }
                }
                val engineStatusText = NativeWebEngine.formatAutoEngineStatus(
                    selected = selectedSearchEngine,
                    matched = activeMatchedEngine,
                    skipped = activeSkippedEngines
                )
                if (engineStatusText.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = engineStatusText,
                        color = WatchPalette.AccentGreen,
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                val inputIsQuery = NativeWebEngine.isLikelySearchQuery(urlInput)
                CompactActionPill(
                    text = when {
                        isLoading -> "正在加载..."
                        inputIsQuery -> "多引擎网页搜书（${selectedSearchEngine.label}）"
                        else -> "前往此网页"
                    },
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (!isLoading && urlInput.isNotBlank()) {
                            openNativeUrl(urlInput)
                            showAddressTools = false
                        }
                    }
                )
                Spacer(modifier = Modifier.height(5.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    CompactActionPill(
                        text = "下载(${downloadsCount})",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenDownloads
                    )
                    CompactActionPill(
                        text = "直链下载",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenProactiveDownload
                    )
                }
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = if (isExtracting) "正在抓取目录..." else "识别章节目录并批量离线",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val u = urlInput.ifBlank { doc?.url.orEmpty() }
                        if (!isExtracting && u.isNotBlank()) {
                            onAnalyzeChapters(WebBookExtractor.normalizeInputUrl(u))
                        }
                    }
                )
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = "抓当前页正文存书架",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val u = urlInput.ifBlank { doc?.url.orEmpty() }
                        if (!isExtracting && u.isNotBlank()) {
                            onSaveSinglePageToShelf(WebBookExtractor.normalizeInputUrl(u))
                        }
                    }
                )
                if (historyCount > 0) {
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "浏览历史 ($historyCount)",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenHistory
                    )
                }
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = "用手表系统自带浏览器打开当前页",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val target = doc?.url?.ifBlank { urlInput } ?: urlInput
                        onOpenInExternalBrowser(WebBookExtractor.normalizeInputUrl(target))
                    }
                )
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = if (canSwitchToSystemWebView) "切换为系统 WebView 浏览器" else "系统 WebView 未激活（当前自带模式）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (canSwitchToSystemWebView) {
                            onSwitchToSystemWebView()
                        } else {
                            onShowToast(webViewNotice.ifBlank { "当前手表未激活系统 WebView，已保持自带原生浏览器" }, false)
                        }
                    }
                )
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = "浏览器设置",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBrowserSettings
                )
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = "用手机 Wi-Fi 助手转书 / 传 Cookie",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWifiAssistant
                )
            }
        }

        if (!statusNotice.isNullOrBlank()) {
            Text(
                text = statusNotice,
                color = if (isNoticeDanger) WatchPalette.DangerRed else WatchPalette.AccentGreen,
                fontSize = 10.sp,
                lineHeight = 14.sp
            )
        }

        if (!loadError.isNullOrBlank()) {
            IosTactileCard(accentGlow = WatchPalette.DangerRed, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "打开失败：${loadError.orEmpty()}",
                    color = WatchPalette.DangerRed,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp
                )
                Spacer(modifier = Modifier.height(5.dp))
                CompactActionPill(
                    text = "重试加载",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { if (urlInput.isNotBlank()) openNativeUrl(urlInput, pushHistory = false) }
                )
            }
        }

        val currentDoc = doc
        if (currentDoc != null) {
            val docEngineBadge = NativeWebEngine.formatAutoEngineStatus(
                selected = selectedSearchEngine,
                matched = currentDoc.matchedSearchEngine,
                skipped = currentDoc.skippedSearchEngines
            )
            if (docEngineBadge.isNotBlank() && !showAddressTools) {
                Text(
                    text = docEngineBadge,
                    color = WatchPalette.AccentGreen,
                    fontSize = 9.5.sp,
                    lineHeight = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            // 4. Native In-Page Forms (Site Search / Login Forms rendered without WebView!)
            if (currentDoc.forms.isNotEmpty()) {
                currentDoc.forms.take(2).forEach { form ->
                    IosTactileCard(
                        accentGlow = if (form.isLoginForm) WatchPalette.AccentAmber else WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (form.isLoginForm) "网页登录表单（免 WebView 直登）" else "网页站内搜索",
                            color = if (form.isLoginForm) WatchPalette.AccentAmber else WatchPalette.AccentBlue,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        form.fields.forEach { field ->
                            val fieldKey = "${form.id}:${field.name}"
                            val fieldVal = formValues[fieldKey].orEmpty()
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 5.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(WatchPalette.SurfaceElevated)
                                    .border(0.7.dp, WatchPalette.BevelBorderFlat, RoundedCornerShape(9.dp))
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                if (fieldVal.isEmpty()) {
                                    Text(
                                        text = field.label,
                                        color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = fieldVal,
                                    onValueChange = { formValues[fieldKey] = it },
                                    singleLine = true,
                                    visualTransformation = if (field.isPassword) {
                                        PasswordVisualTransformation()
                                    } else {
                                        VisualTransformation.None
                                    },
                                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        CompactActionPill(
                            text = if (isLoading) "提交中..." else form.submitLabel,
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { if (!isLoading) submitNativeForm(form) }
                        )
                    }
                }
            }

            // 5. Native Compose Rich-Text Webpage Reader Card
            IosTactileCard(
                accentGlow = if (currentDoc.isAccessBlocked) WatchPalette.AccentAmber else WatchPalette.AccentGreen,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = currentDoc.title,
                    color = WatchPalette.TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 16.sp
                )
                if (currentDoc.detectedChaptersCount > 0) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "已识别约 ${currentDoc.detectedChaptersCount} 条章节链接",
                        color = WatchPalette.AccentGreen,
                        fontSize = 9.5.sp
                    )
                }
                if (currentDoc.isAccessBlocked) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = currentDoc.blockReason,
                        color = WatchPalette.AccentAmber,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "用手机 Wi-Fi 助手协助登录 / 转书",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWifiAssistant
                    )
                } else if (currentDoc.blocks.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val displayBlocks = if (expandFullBody) currentDoc.blocks else currentDoc.blocks.take(10)
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        displayBlocks.forEach { block ->
                            when (block) {
                                is NativeWebBlock.Heading -> {
                                    Text(
                                        text = block.text,
                                        color = WatchPalette.AccentBlue,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        lineHeight = 15.5.sp
                                    )
                                }
                                is NativeWebBlock.Paragraph -> {
                                    Text(
                                        text = block.text,
                                        color = WatchPalette.TextPrimary.copy(alpha = 0.92f),
                                        fontSize = 10.8.sp,
                                        lineHeight = 16.sp
                                    )
                                }
                                is NativeWebBlock.ImageItem -> {
                                    val bmp = loadedBitmaps[block.url]
                                    val isImgLoading = loadingImages[block.url] == true
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = block.alt,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(max = 150.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        CompactActionPill(
                                            text = if (isImgLoading) "加载图片中..." else "🖼 查看图片：${block.alt}",
                                            modifier = Modifier.fillMaxWidth(),
                                            onClick = {
                                                if (!isImgLoading) {
                                                    loadingImages[block.url] = true
                                                    scope.launch {
                                                        val lowSpecImg = WatchPerfProfile.current.isLowSpecSmoothMode
                                                        val decoded = withContext(Dispatchers.IO) {
                                                            val bytes = NativeWebEngine.fetchImageBytes(
                                                                imageUrl = block.url,
                                                                refererUrl = currentDoc.url,
                                                                sourceId = sourceId
                                                            ) ?: return@withContext null
                                                            decodeSampledBitmap(
                                                                bytes = bytes,
                                                                maxDimPx = if (lowSpecImg) 300 else 420,
                                                                preferRgb565 = lowSpecImg
                                                            )
                                                        }
                                                        if (decoded != null) {
                                                            val maxCachedBitmaps = if (lowSpecImg) 3 else 6
                                                            if (loadedBitmaps.size >= maxCachedBitmaps) {
                                                                loadedBitmaps.keys.firstOrNull()?.let { loadedBitmaps.remove(it) }
                                                            }
                                                            loadedBitmaps[block.url] = decoded
                                                        } else {
                                                            onShowToast("图片加载失败或格式不支持", true)
                                                        }
                                                        loadingImages[block.url] = false
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (currentDoc.blocks.size > 10) {
                        Spacer(modifier = Modifier.height(6.dp))
                        CompactActionPill(
                            text = if (expandFullBody) "收起正文 ▲" else "展开全部正文（共 ${currentDoc.blocks.size} 段）▼",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { expandFullBody = !expandFullBody }
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "本页以导航链接为主，请点击下方站内链接或使用上方搜索表单。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp
                    )
                }

                // 6. Smart Prev / TOC / Next Pagination Bar
                if (currentDoc.prevPageUrl != null || currentDoc.tocUrl != null || currentDoc.nextPageUrl != null) {
                    Spacer(modifier = Modifier.height(7.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (currentDoc.prevPageUrl != null) {
                            CompactActionPill(
                                text = "上一页",
                                modifier = Modifier.weight(1f),
                                onClick = { openNativeUrl(currentDoc.prevPageUrl) }
                            )
                        }
                        if (currentDoc.tocUrl != null) {
                            CompactActionPill(
                                text = "目录",
                                modifier = Modifier.weight(0.8f),
                                onClick = { openNativeUrl(currentDoc.tocUrl) }
                            )
                        }
                        if (currentDoc.nextPageUrl != null) {
                            CompactActionPill(
                                text = "下一页",
                                accent = true,
                                modifier = Modifier.weight(1f),
                                onClick = { openNativeUrl(currentDoc.nextPageUrl) }
                            )
                        }
                    }
                }

                // Quick Save / Batch Chapter actions right under content
                if (currentDoc.fullPlainText.length >= 80 || currentDoc.detectedChaptersCount >= 3) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (currentDoc.detectedChaptersCount >= 3) {
                            CompactActionPill(
                                text = if (isExtracting) "正在解析目录..." else "批量离线目录 (${currentDoc.detectedChaptersCount}章)",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { if (!isExtracting) onAnalyzeChapters(currentDoc.url) }
                            )
                        }
                        if (currentDoc.fullPlainText.length >= 80) {
                            CompactActionPill(
                                text = "存当前页正文进书架",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { if (!isExtracting) onSaveSinglePageToShelf(currentDoc.url) }
                            )
                        }
                    }
                }
            }

            // 7. Clickable Page Links & Direct Download Resources
            if (currentDoc.links.isNotEmpty()) {
                val downloadableCount = currentDoc.links.count { it.isDownloadableFile }
                val visibleLinks = if (onlyDownloadLinks) {
                    currentDoc.links.filter { it.isDownloadableFile }
                } else {
                    currentDoc.links
                }
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "页内链接 (${visibleLinks.size})",
                            color = WatchPalette.AccentBlue,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (downloadableCount > 0) {
                            Text(
                                text = if (onlyDownloadLinks) "看全部" else "仅看下载($downloadableCount)",
                                color = WatchPalette.AccentGreen,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(WatchPalette.AccentGreen.copy(alpha = 0.16f))
                                    .clickable { onlyDownloadLinks = !onlyDownloadLinks }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(5.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        visibleLinks.take(30).forEach { link ->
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
                                        onDownloadLink(link.url, currentDoc.url)
                                    } else {
                                        openNativeUrl(link.url)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        // 8. Collapsed Native Engine Status Footnote (keeps focus on actual web content)
        IosTactileCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showSystemNote = !showSystemNote },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "免 WebView 原生引擎运行中",
                    color = WatchPalette.AccentGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (showSystemNote) "收起 ▲" else "说明 ▼",
                    color = WatchPalette.TextSecondary,
                    fontSize = 9.5.sp
                )
            }
            if (showSystemNote) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "$webViewNotice\n\n已启用零 WebView 原生 Compose 网页渲染器（适配华为 Watch 4 鸿蒙 4），无需系统 WebView 即可直接阅读正文、站内搜索、翻页与下载书源；若遇纯前端 JS/滑块页可点上方「用手机 Wi-Fi 助手」协同处理。",
                    color = WatchPalette.TextSecondary,
                    fontSize = 9.5.sp,
                    lineHeight = 13.5.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
    }
}

private fun decodeSampledBitmap(
    bytes: ByteArray,
    maxDimPx: Int,
    preferRgb565: Boolean = false
): ImageBitmap? {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        val maxOrig = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxOrig / sample > maxDimPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            if (preferRgb565) {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()
}
