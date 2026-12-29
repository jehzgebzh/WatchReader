package com.watchreader.ui.sources

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.repo.ArchiveImportReport
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.LocalSourceSearchHelper
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.source.SourceLoginInspector
import com.watchreader.engine.web.NativeWebEngine
import com.watchreader.engine.web.NativeWebForm
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.ScreenShapeSpec
import com.watchreader.ui.theme.WatchPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private data class LocalSourceFileItem(
    val file: File,
    val displayName: String,
    val folderHint: String,
    val formatBadge: String,
    val sizeText: String
)

/**
 * Full-width downward-stacked local archive (`.zip`) & `.json` book source picker overlay.
 * Supports both system DocumentPicker (SAF) and direct watch folder scanning (for watches without SAF).
 */
@Composable
fun LocalSourceArchivePickerOverlay(
    sourceRepository: SourceRepository,
    shapeSpec: ScreenShapeSpec,
    onImported: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var scannedFiles by remember { mutableStateOf<List<LocalSourceFileItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var isScanning by remember { mutableStateOf(true) }
    var isImporting by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var scanNonce by remember { mutableIntStateOf(0) }

    val filteredFiles = remember(scannedFiles, searchQuery) {
        LocalSourceSearchHelper.filterLocalArchiveItems(
            items = scannedFiles,
            rawQuery = searchQuery,
            displayNameOf = { it.displayName },
            folderHintOf = { it.folderHint },
            formatBadgeOf = { it.formatBadge }
        )
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw -> raw.deltaPixels * 10f },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    val hasSafPicker = remember {
        val probe = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        context.packageManager.resolveActivity(probe, 0) != null
    }

    fun formatArchiveSummary(fileName: String, report: ArchiveImportReport): String {
        val parts = mutableListOf<String>()
        if (report.importedLegadoCount > 0) parts.add("${report.importedLegadoCount} 个书源")
        if (report.importedWebsiteCount > 0) parts.add("${report.importedWebsiteCount} 个网站源")
        val importedDesc = if (parts.isEmpty()) "0 个有效源" else parts.joinToString(" + ")
        val extra = buildString {
            if (report.scannedFilesCount > 1) append("，扫描 ${report.scannedFilesCount} 个JSON")
            if (report.duplicateSkippedCount > 0) append("，自动去重 ${report.duplicateSkippedCount}")
            if (report.failedEntries.isNotEmpty()) append("，未识别 ${report.failedEntries.size} 项")
        }
        return "已从 $fileName 导入 $importedDesc$extra"
    }

    val documentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isImporting = true
            statusText = "正在解析并导入所选文件..."
            val name = resolveUriDisplayName(context, uri)
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        sourceRepository.importSourcesFromStream(stream, name)
                    } ?: throw IllegalStateException("无法读取所选文件流")
                }
            }.onSuccess { report ->
                isImporting = false
                if (report.totalImportedCount > 0) {
                    onImported(formatArchiveSummary(name, report))
                } else {
                    statusText = "文件 $name 中未识别到有效 JSON 书源或网站配置"
                }
            }.onFailure { err ->
                isImporting = false
                statusText = "导入失败：${err.message ?: "压缩包或 JSON 解析出错"}"
            }
        }
    }

    LaunchedEffect(scanNonce) {
        isScanning = true
        scannedFiles = withContext(Dispatchers.IO) {
            scanLocalSourceArchives(context)
        }
        isScanning = false
    }

    WatchOverlayEntrance(
        entranceKey = "local_source_archive_picker",
        applyScale = true,
        lowSpec = lowSpec,
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.98f))
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header") {
                val isCompactRound = shapeSpec.isRound && minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp) <= 200
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isCompactRound) "导入书源文件" else "本地压缩包/JSON导入",
                        color = WatchPalette.TextPrimary,
                        fontSize = if (isCompactRound) 13.5.sp else 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    CompactActionPill(text = "返回", onClick = onDismiss)
                }
            }

            item(key = "desc") {
                Text(
                    text = "支持 .zip 压缩包（自动解压并扫描全部嵌套 JSON 网站/Legado 书源）及单个 .json 文件，导入时自动去重。",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp
                )
            }

            item(key = "archive_search_bar") {
                val isCompactRound = shapeSpec.isRound && minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp) <= 200
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(
                                width = if (searchQuery.isNotBlank()) 1.dp else 0.8.dp,
                                color = if (searchQuery.isNotBlank()) WatchPalette.AccentBlue else WatchPalette.GlassBorderSubtle,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = if (isCompactRound) 8.dp else 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = if (isCompactRound) "搜书源文件（zip/json）" else "搜索本地书源文件（文件名/目录/zip）",
                                    color = WatchPalette.TextSecondary,
                                    fontSize = if (isCompactRound) 10.5.sp else 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                                cursorBrush = SolidColor(WatchPalette.AccentBlue),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (searchQuery.isNotEmpty()) {
                            Text(
                                text = "清空",
                                color = WatchPalette.AccentBlue,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .watchTactilePress(lowSpec = lowSpec) { searchQuery = "" }
                                    .padding(start = 6.dp)
                            )
                        }
                    }
                    if (!isScanning && scannedFiles.isNotEmpty()) {
                        Text(
                            text = if (searchQuery.isBlank()) {
                                "已扫描到 ${scannedFiles.size} 个本地书源文件"
                            } else {
                                "匹配 ${filteredFiles.size} / 共 ${scannedFiles.size} 个本地书源文件"
                            },
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp
                        )
                    }
                }
            }

            item(key = "actions") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (hasSafPicker) {
                        CompactActionPill(
                            text = if (isImporting) "正在解析导入..." else "从系统文件挑选 (.zip / .json)",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (!isImporting) {
                                    runCatching {
                                        documentLauncher.launch(
                                            arrayOf("application/zip", "application/json", "text/plain", "*/*")
                                        )
                                    }.onFailure {
                                        statusText = "当前手表无系统文件选择器，请直接使用下方扫描列表"
                                    }
                                }
                            }
                        )
                    }
                    CompactActionPill(
                        text = if (isScanning) "正在扫描手表存储..." else "重新扫描下载目录与专属目录",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { if (!isScanning && !isImporting) scanNonce++ }
                    )
                }
            }

            if (!statusText.isNullOrBlank()) {
                item(key = "status") {
                    Text(
                        text = statusText.orEmpty(),
                        color = WatchPalette.AccentAmber,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            if (!isScanning && scannedFiles.isEmpty()) {
                item(key = "empty") {
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "暂未扫描到 .zip / .json 书源文件",
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "可将书源压缩包或 JSON 放入手表 Download、WatchReader 或应用专属目录 Android/data/com.watchreader/files/Books 后点击重新扫描。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            } else if (!isScanning && filteredFiles.isEmpty()) {
                item(key = "no_match") {
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "未找到匹配「$searchQuery」的本地书源文件",
                            color = WatchPalette.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        CompactActionPill(
                            text = "清空搜索词",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { searchQuery = "" }
                        )
                    }
                }
            } else {
                items(
                    items = filteredFiles,
                    key = { it.file.absolutePath }
                ) { item ->
                    IosTactileCard(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isImporting) return@IosTactileCard
                            scope.launch {
                                isImporting = true
                                statusText = "正在解析 ${item.displayName}..."
                                runCatching {
                                    sourceRepository.importSourcesFromLocalFile(item.file)
                                }.onSuccess { report ->
                                    isImporting = false
                                    if (report.totalImportedCount > 0) {
                                        onImported(formatArchiveSummary(item.displayName, report))
                                    } else {
                                        statusText = "${item.displayName} 内未识别到有效 JSON 书源"
                                    }
                                }.onFailure { err ->
                                    isImporting = false
                                    statusText = "解析失败：${err.message ?: "请检查文件格式"}"
                                }
                            }
                        }
                    ) {
                        Text(
                            text = "[${item.formatBadge}] ${item.displayName}",
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${item.folderHint} · ${item.sizeText} · 点击直接导入",
                            color = WatchPalette.AccentBlue,
                            fontSize = 10.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Watch-friendly book source login overlay:
 * - Mode 1 (WebView available): opens the source's `loginUrl` (or `baseUrl`) in an interactive
 *   WebView so the user can sign in directly and capture cookies into [SourceCookieStore].
 * - Mode 2 (Manual Cookie / Token / Header): works on every watch including WebView-less watches
 *   and API-token sources, supporting declared `loginUi` fields plus raw Cookie & Authorization.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SourceLoginOverlay(
    source: BookSourceEntity,
    shapeSpec: ScreenShapeSpec,
    onSaved: (String) -> Unit,
    onCleared: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val loginSpec = remember(source.id, source.configJson, source.baseUrl) {
        SourceLoginInspector.extractLoginSpec(source.configJson, source.baseUrl)
    }
    val existingCreds = remember(source.id) { SourceCookieStore.getCredentials(source.id) }
    val webViewReady = remember { WebViewHealthManager.statusFlow.value.isReady }

    var useWebMode by remember { mutableStateOf(webViewReady && loginSpec.loginUrl.startsWith("http", ignoreCase = true)) }
    var currentWebUrl by remember { mutableStateOf(loginSpec.loginUrl) }
    var cookieInput by remember { mutableStateOf(existingCreds?.cookieHeader.orEmpty()) }
    var authHeaderInput by remember {
        mutableStateOf(
            existingCreds?.customHeaders?.entries
                ?.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }
                ?.value.orEmpty()
        )
    }
    val loginUiValues = remember(source.id) { mutableStateMapOf<String, String>() }
    var detectedNativeForm by remember(source.id) { mutableStateOf<NativeWebForm?>(null) }
    val nativeFormValues = remember(source.id) { mutableStateMapOf<String, String>() }
    var isNativeLoginBusy by remember { mutableStateOf(false) }
    var localHint by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
                webViewRef = null
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        if (useWebMode) {
            WatchOverlayEntrance(
                entranceKey = "source_login_web_${source.id}",
                applyScale = false,
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = if (shapeSpec.isRound) 10.dp else 4.dp,
                            end = if (shapeSpec.isRound) 10.dp else 4.dp,
                            top = if (shapeSpec.isRound) 22.dp else 6.dp,
                            bottom = if (shapeSpec.isRound) 18.dp else 6.dp
                        ),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "登录：${source.name}",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    CompactActionPill(text = "手动", onClick = { useWebMode = false })
                    CompactActionPill(text = "返回", onClick = onDismiss)
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                ) {
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.setSupportZoom(true)
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                webChromeClient = WebChromeClient()
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val next = request?.url?.toString().orEmpty()
                                        if (next.startsWith("http://", true) || next.startsWith("https://", true)) {
                                            currentWebUrl = next
                                            return false
                                        }
                                        return true
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (!url.isNullOrBlank()) currentWebUrl = url
                                    }
                                }
                                loadUrl(loginSpec.loginUrl)
                                webViewRef = this
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (!localHint.isNullOrBlank()) {
                    Text(
                        text = localHint.orEmpty(),
                        color = WatchPalette.AccentAmber,
                        fontSize = 10.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                CompactActionPill(
                    text = "完成登录并保存 Cookie",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val cm = CookieManager.getInstance()
                        runCatching { cm.flush() }
                        val candidates = listOf(currentWebUrl, loginSpec.loginUrl, source.baseUrl)
                            .map { it.trim().substringBefore('#') }
                            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
                            .distinct()
                        val mergedPairs = LinkedHashMap<String, String>()
                        for (u in candidates) {
                            val raw = runCatching { cm.getCookie(u).orEmpty() }.getOrDefault("")
                            SourceCookieStore.parseCookiePairs(raw).forEach { (k, v) -> mergedPairs[k] = v }
                        }
                        val mergedCookie = mergedPairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
                        if (mergedCookie.isBlank()) {
                            localHint = "尚未检测到登录 Cookie，请先在网页中完成登录或切换「手动」填写"
                        } else {
                            SourceCookieStore.saveLoginCredentials(
                                sourceId = source.id,
                                urlOrDomain = currentWebUrl.ifBlank { source.baseUrl },
                                cookieHeader = mergedCookie,
                                customHeaders = existingCreds?.customHeaders.orEmpty()
                            )
                            onSaved("已保存「${source.name}」的登录 Cookie（${mergedPairs.size}项）")
                        }
                    }
                )
                }
            }
        } else {
            WatchOverlayEntrance(
                entranceKey = "source_login_manual_${source.id}",
                applyScale = true,
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = shapeSpec.listHorizontalDp,
                            end = shapeSpec.listHorizontalDp,
                            top = shapeSpec.listVerticalEdgeDp,
                            bottom = shapeSpec.listVerticalEdgeDp + 16.dp
                        )
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "书源登录 · ${source.name}",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    CompactActionPill(text = "返回", onClick = onDismiss)
                }

                Text(
                    text = if (SourceCookieStore.hasSavedLogin(source.id)) {
                        "当前状态：已保存登录凭证（请求将自动携带 Cookie / 请求头）"
                    } else if (loginSpec.requiresLogin) {
                        "该书源声明需要登录（${loginSpec.loginUrl}）"
                    } else {
                        "可为该书源配置登录 Cookie 或 Authorization 请求头"
                    },
                    color = if (SourceCookieStore.hasSavedLogin(source.id)) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp
                )

                if (webViewReady && loginSpec.loginUrl.startsWith("http", ignoreCase = true)) {
                    CompactActionPill(
                        text = "打开网页直接登录（自动抓 Cookie）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { useWebMode = true }
                    )
                } else if (!webViewReady) {
                    Text(
                        text = "当前手表无系统 WebView（如华为 Watch 4 鸿蒙 4），已启用「免 WebView 表单直登」与「Wi-Fi 助手手机同步 Cookie」双通道。",
                        color = WatchPalette.AccentBlue,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                }

                if (loginSpec.loginUrl.startsWith("http", ignoreCase = true)) {
                    CompactActionPill(
                        text = if (isNativeLoginBusy) "正在探测登录表单..." else "免 WebView 探测网页登录表单",
                        accent = !webViewReady && detectedNativeForm == null,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isNativeLoginBusy) {
                                scope.launch {
                                    isNativeLoginBusy = true
                                    localHint = null
                                    runCatching {
                                        NativeWebEngine.openUrl(loginSpec.loginUrl, sourceId = source.id)
                                    }.onSuccess { doc ->
                                        val form = doc.forms.firstOrNull { it.isLoginForm } ?: doc.forms.firstOrNull()
                                        if (form != null) {
                                            detectedNativeForm = form
                                            form.fields.forEach { f ->
                                                if (!nativeFormValues.containsKey(f.name) && f.initialValue.isNotBlank()) {
                                                    nativeFormValues[f.name] = f.initialValue
                                                }
                                            }
                                            localHint = "已识别免 WebView 登录表单（${form.fields.size}项），填写后直接提交即可"
                                        } else {
                                            localHint = "该登录页为纯 JS 渲染或不含标准表单，请用手机浏览器登录后通过「Wi-Fi 无线助手」一键同步 Cookie"
                                        }
                                    }.onFailure { err ->
                                        localHint = "探测失败：${err.message ?: "网络异常"}，可直接手动粘贴或走 Wi-Fi 助手同步 Cookie"
                                    }
                                    isNativeLoginBusy = false
                                }
                            }
                        }
                    )
                }

                val activeNativeForm = detectedNativeForm
                if (activeNativeForm != null) {
                    IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "免 WebView 表单登录 (${activeNativeForm.method})",
                            color = WatchPalette.AccentBlue,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        activeNativeForm.fields.forEach { field ->
                            val curVal = nativeFormValues[field.name].orEmpty()
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 5.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(WatchPalette.SurfaceDark)
                                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                if (curVal.isEmpty()) {
                                    Text(
                                        text = field.label,
                                        color = WatchPalette.TextSecondary.copy(alpha = 0.6f),
                                        fontSize = 10.5.sp
                                    )
                                }
                                BasicTextField(
                                    value = curVal,
                                    onValueChange = { nativeFormValues[field.name] = it },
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
                            text = if (isNativeLoginBusy) "提交登录中..." else "免 WebView 提交并抓 Cookie",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (!isNativeLoginBusy) {
                                    scope.launch {
                                        isNativeLoginBusy = true
                                        localHint = null
                                        runCatching {
                                            NativeWebEngine.submitLoginForm(
                                                form = activeNativeForm,
                                                userFieldValues = nativeFormValues.toMap(),
                                                refererUrl = loginSpec.loginUrl,
                                                sourceId = source.id
                                            )
                                        }.onSuccess { res ->
                                            if (res.success && res.cookieHeader.isNotBlank()) {
                                                SourceCookieStore.saveLoginCredentials(
                                                    sourceId = source.id,
                                                    urlOrDomain = res.finalUrl.ifBlank { source.baseUrl },
                                                    cookieHeader = res.cookieHeader,
                                                    customHeaders = existingCreds?.customHeaders.orEmpty()
                                                )
                                                cookieInput = res.cookieHeader
                                                onSaved("免 WebView 登录成功，已保存「${source.name}」的 ${res.cookieCount} 项 Cookie")
                                            } else {
                                                localHint = res.message
                                            }
                                        }.onFailure { err ->
                                            localHint = "表单提交失败：${err.message ?: "网络异常"}"
                                        }
                                        isNativeLoginBusy = false
                                    }
                                }
                            }
                        )
                    }
                }

                if (loginSpec.loginUiFields.isNotEmpty()) {
                    Text(
                        text = "书源声明的登录字段",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    loginSpec.loginUiFields.forEach { field ->
                        Text(text = field.name, color = WatchPalette.TextSecondary, fontSize = 10.sp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(WatchPalette.SurfaceDark)
                                .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                                .padding(horizontal = 9.dp, vertical = 7.dp)
                        ) {
                            val curVal = loginUiValues[field.name].orEmpty()
                            if (curVal.isEmpty()) {
                                Text(
                                    text = "输入 ${field.name}",
                                    color = WatchPalette.TextSecondary.copy(alpha = 0.6f),
                                    fontSize = 11.sp
                                )
                            }
                            BasicTextField(
                                value = curVal,
                                onValueChange = { loginUiValues[field.name] = it },
                                singleLine = true,
                                textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.5.sp),
                                cursorBrush = SolidColor(WatchPalette.AccentBlue),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                Text(text = "Cookie（如 sid=xxx; token=yyy）", color = WatchPalette.AccentBlue, fontSize = 11.sp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(WatchPalette.SurfaceDark)
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                        .padding(horizontal = 9.dp, vertical = 8.dp)
                ) {
                    if (cookieInput.isEmpty()) {
                        Text(
                            text = "粘贴登录后的 Cookie 字符串",
                            color = WatchPalette.TextSecondary.copy(alpha = 0.6f),
                            fontSize = 11.sp
                        )
                    }
                    BasicTextField(
                        value = cookieInput,
                        onValueChange = { cookieInput = it },
                        textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.5.sp),
                        cursorBrush = SolidColor(WatchPalette.AccentBlue),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text(text = "Authorization / Token 请求头（可选）", color = WatchPalette.TextSecondary, fontSize = 10.5.sp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(WatchPalette.SurfaceDark)
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                        .padding(horizontal = 9.dp, vertical = 8.dp)
                ) {
                    if (authHeaderInput.isEmpty()) {
                        Text(
                            text = "如 Bearer eyJ...",
                            color = WatchPalette.TextSecondary.copy(alpha = 0.6f),
                            fontSize = 11.sp
                        )
                    }
                    BasicTextField(
                        value = authHeaderInput,
                        onValueChange = { authHeaderInput = it },
                        singleLine = true,
                        textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.5.sp),
                        cursorBrush = SolidColor(WatchPalette.AccentBlue),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (!localHint.isNullOrBlank()) {
                    Text(text = localHint.orEmpty(), color = WatchPalette.AccentAmber, fontSize = 10.5.sp)
                }

                CompactActionPill(
                    text = "保存登录凭证",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val extraHeaders = LinkedHashMap<String, String>()
                        if (authHeaderInput.isNotBlank()) {
                            extraHeaders["Authorization"] = authHeaderInput.trim()
                        }
                        val uiCookieExtras = loginUiValues.entries
                            .filter { it.value.isNotBlank() }
                            .joinToString("; ") { "${it.key}=${it.value.trim()}" }
                        val combinedCookie = listOf(cookieInput.trim(), uiCookieExtras)
                            .filter { it.isNotBlank() }
                            .joinToString("; ")
                        if (combinedCookie.isBlank() && extraHeaders.isEmpty()) {
                            localHint = "请先填写 Cookie 或 Authorization 凭证"
                        } else {
                            SourceCookieStore.saveLoginCredentials(
                                sourceId = source.id,
                                urlOrDomain = loginSpec.loginUrl.ifBlank { source.baseUrl },
                                cookieHeader = combinedCookie,
                                customHeaders = extraHeaders
                            )
                            onSaved("已保存「${source.name}」的登录凭证")
                        }
                    }
                )

                if (SourceCookieStore.hasSavedLogin(source.id)) {
                    CompactActionPill(
                        text = "清除已保存登录态",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            SourceCookieStore.clearLogin(source.id)
                            cookieInput = ""
                            authHeaderInput = ""
                            onCleared("已清除「${source.name}」的登录凭证")
                        }
                    )
                }
                }
            }
        }
    }
}

private fun resolveUriDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = c.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "book_source.zip" } ?: "book_source.zip"
}

private fun scanLocalSourceArchives(context: Context): List<LocalSourceFileItem> {
    val roots = linkedSetOf<File>()
    val ext = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
    if (ext != null && ext.exists()) {
        roots.add(File(ext, Environment.DIRECTORY_DOWNLOADS))
        roots.add(File(ext, "Download"))
        roots.add(File(ext, Environment.DIRECTORY_DOCUMENTS))
        roots.add(File(ext, "WatchReader"))
        roots.add(File(ext, "Android/data/com.tencent.mobileqq/Tencent/QQfile_recv"))
        roots.add(File(ext, "Download/WeiXin"))
        roots.add(ext)
    }
    context.getExternalFilesDir("Books")?.let { roots.add(it) }
    context.getExternalFilesDir(null)?.let { roots.add(it) }

    val seenPaths = HashSet<String>()
    val found = mutableListOf<LocalSourceFileItem>()

    fun collectFromDir(dir: File, depth: Int) {
        if (!dir.exists() || !dir.isDirectory || depth > 2) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (f in children) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                if (depth < 2 && f.name !in setOf("Android", "DCIM", "Pictures", "Movies", "Music", "Alarms")) {
                    collectFromDir(f, depth + 1)
                }
                continue
            }
            val lower = f.name.lowercase(Locale.ROOT)
            val badge = when {
                lower.endsWith(".zip") -> "ZIP"
                lower.endsWith(".json") -> "JSON"
                else -> null
            } ?: continue
            if (f.length() <= 0L || f.length() > 24L * 1024L * 1024L) continue
            val path = f.absolutePath
            if (!seenPaths.add(path)) continue
            found.add(
                LocalSourceFileItem(
                    file = f,
                    displayName = f.name,
                    folderHint = f.parentFile?.name.orEmpty().ifBlank { "存储目录" },
                    formatBadge = badge,
                    sizeText = formatFileSizeShort(f.length())
                )
            )
            if (found.size >= 60) return
        }
    }

    for (r in roots) {
        collectFromDir(r, depth = 0)
        if (found.size >= 60) break
    }
    return found.sortedByDescending { it.file.lastModified() }
}

private fun formatFileSizeShort(bytes: Long): String {
    return when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024f * 1024f))
    }
}
