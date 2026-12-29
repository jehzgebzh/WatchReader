package com.watchreader.ui.wifi

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.prefs.CustomLinkMemo
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.ImportSourceReport
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.memo.ParsedMemoDraft
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.web.WebBookExtractor
import com.watchreader.engine.web.WebPageAnalysis
import com.watchreader.server.ClientConnectionInfo
import com.watchreader.server.LanAddressResolver
import com.watchreader.server.LanNetworkInfo
import com.watchreader.server.LanNetworkKind
import com.watchreader.server.PendingStagedBook
import com.watchreader.server.QrCodeGenerator
import com.watchreader.server.ReceivedBookRecord
import com.watchreader.server.WifiAssistantServer
import com.watchreader.server.WifiTransferDelegate
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

private class AndroidWifiTransferDelegate(
    private val context: Context,
    private val bookRepository: BookRepository,
    private val sourceRepository: SourceRepository,
    private val onlineSearchEngine: OnlineSearchEngine,
    private val readerPreferences: ReaderPreferences
) : WifiTransferDelegate {

    override val targetBooksDir: File
        get() = bookRepository.internalBooksDir

    override fun loadWebAssetHtml(): String {
        return context.assets.open("web/index.html")
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
    }

    override fun getNetworkInfo(): LanNetworkInfo = LanAddressResolver.inspectNetwork()

    override fun listBooksSync(): List<BookEntity> = runBlocking(Dispatchers.IO) {
        bookRepository.getAllBooksSnapshot()
    }

    override fun importUploadedFileSync(file: File): BookEntity = runBlocking(Dispatchers.IO) {
        bookRepository.importLocalFile(file)
    }

    override fun deleteBookSync(bookId: Long): Boolean = runBlocking(Dispatchers.IO) {
        bookRepository.deleteBookById(bookId, deleteSourceFile = false)
    }

    override fun listSourcesSync(): List<BookSourceEntity> = runBlocking(Dispatchers.IO) {
        sourceRepository.ensureDefaultPublicOpdsSeeded()
        sourceRepository.getAllSourcesSnapshot()
    }

    override fun importLegadoJsonSync(rawJson: String): ImportSourceReport = runBlocking(Dispatchers.IO) {
        sourceRepository.importLegadoJson(rawJson)
    }

    override fun importLegadoUrlSync(url: String): ImportSourceReport = runBlocking(Dispatchers.IO) {
        sourceRepository.importLegadoFromUrl(url)
    }

    override fun addOpdsSourceSync(
        name: String,
        catalogUrl: String,
        searchTemplate: String,
        username: String,
        password: String
    ): Long = runBlocking(Dispatchers.IO) {
        sourceRepository.addOpdsSource(name, catalogUrl, searchTemplate, username, password)
    }

    override fun addWebDavSourceSync(
        name: String,
        serverUrl: String,
        username: String,
        password: String
    ): Long = runBlocking(Dispatchers.IO) {
        sourceRepository.addWebDavSource(name, serverUrl, username, password)
    }

    override fun addLegadoWebSourceSync(
        name: String,
        serverUrl: String,
        accessToken: String
    ): Long = runBlocking(Dispatchers.IO) {
        sourceRepository.addLegadoWebSource(name, serverUrl, accessToken)
    }

    override fun addCustomWebsiteSync(
        name: String,
        siteUrl: String,
        searchTemplate: String
    ): String = runBlocking(Dispatchers.IO) {
        sourceRepository.importWebsiteOrSourceAuto(siteUrl, name, searchTemplate)
    }

    override fun toggleSourceSync(sourceId: Long, enabled: Boolean) = runBlocking(Dispatchers.IO) {
        sourceRepository.setSourceEnabled(sourceId, enabled)
    }

    override fun deleteSourceSync(sourceId: Long) = runBlocking(Dispatchers.IO) {
        sourceRepository.deleteSource(sourceId)
    }

    override fun isSourceLoggedInSync(sourceId: Long): Boolean {
        return com.watchreader.engine.source.SourceCookieStore.hasSavedLogin(sourceId)
    }

    override fun saveSourceLoginSync(
        sourceId: Long,
        urlOrDomain: String,
        cookieHeader: String,
        authorization: String
    ): String = runBlocking(Dispatchers.IO) {
        val src = sourceRepository.getAllSourcesSnapshot().firstOrNull { it.id == sourceId }
        val targetDomain = urlOrDomain.ifBlank { src?.baseUrl.orEmpty() }
        val extraHeaders = LinkedHashMap<String, String>()
        if (authorization.isNotBlank()) {
            extraHeaders["Authorization"] = authorization.trim()
        }
        com.watchreader.engine.source.SourceCookieStore.saveLoginCredentials(
            sourceId = sourceId,
            urlOrDomain = targetDomain,
            cookieHeader = cookieHeader.trim(),
            customHeaders = extraHeaders
        )
        "已同步「${src?.name ?: "书源#$sourceId"}」的登录 Cookie"
    }

    override fun searchOnlineSync(keyword: String, mode: SearchFilterMode): List<OnlineBookResult> =
        runBlocking(Dispatchers.IO) {
            sourceRepository.ensureDefaultPublicOpdsSeeded()
            sourceRepository.recordSearch(keyword, mode)
            val enabled = sourceRepository.getEnabledSources()
            val weights = readerPreferences.settingsFlow.first().bookSelectionWeights
            onlineSearchEngine.searchAllBlocking(enabled, keyword, mode, weights)
        }

    override fun pushOnlineBookSync(book: OnlineBookResult): BookEntity = runBlocking(Dispatchers.IO) {
        bookRepository.addOnlineBookToShelf(book)
    }

    override fun analyzeWebPageSync(url: String): WebPageAnalysis = runBlocking(Dispatchers.IO) {
        WebBookExtractor.analyzeUrl(url)
    }

    override fun downloadWebBookSync(
        url: String,
        mode: String,
        maxChapters: Int,
        customTitle: String
    ): BookEntity = runBlocking(Dispatchers.IO) {
        val analysis = WebBookExtractor.analyzeUrl(url)
        if (analysis.isAccessBlocked) {
            throw IllegalStateException(analysis.blockReason.ifBlank { "网页受限，无法抓取" })
        }
        val titleToUse = customTitle.ifBlank { analysis.title }
        val txtFile = if (mode == "chapters" || (mode == "auto" && analysis.detectedChapters.isNotEmpty())) {
            val res = WebBookExtractor.downloadChaptersAsTxt(
                title = titleToUse,
                sourceUrl = analysis.pageUrl,
                summaryHint = analysis.summary,
                chapters = analysis.detectedChapters,
                maxChapters = maxChapters,
                destDir = targetBooksDir
            )
            res.file
        } else {
            WebBookExtractor.saveSinglePageAsTxt(analysis, targetBooksDir, customTitle = titleToUse)
        }
        bookRepository.importLocalFile(txtFile)
    }

    override fun listLinkMemosSync(): List<CustomLinkMemo> = runBlocking(Dispatchers.IO) {
        readerPreferences.getCustomLinkMemosSnapshot()
    }

    override fun addLinkMemoSync(title: String, url: String, note: String): CustomLinkMemo =
        runBlocking(Dispatchers.IO) {
            readerPreferences.addCustomLinkMemo(title, url, note)
        }

    override fun importLinkMemosBatchSync(drafts: List<ParsedMemoDraft>): Int =
        runBlocking(Dispatchers.IO) {
            readerPreferences.addCustomLinkMemosBatch(drafts)
        }

    override fun deleteLinkMemoSync(id: String) = runBlocking(Dispatchers.IO) {
        readerPreferences.deleteCustomLinkMemo(id)
    }

    override fun getUpdateManifestUrlSync(): String = runBlocking(Dispatchers.IO) {
        readerPreferences.getUpdateManifestUrlSnapshot()
    }

    override fun setUpdateManifestUrlSync(url: String) = runBlocking(Dispatchers.IO) {
        readerPreferences.updateManifestUrl(url)
    }

    override fun getWebViewDownloadUrlSync(): String = runBlocking(Dispatchers.IO) {
        readerPreferences.getWebViewDownloadUrlSnapshot()
    }

    override fun setWebViewDownloadUrlSync(url: String) = runBlocking(Dispatchers.IO) {
        readerPreferences.updateWebViewDownloadUrl(url)
    }
}

@Composable
fun WifiTransferScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    onlineSearchEngine: OnlineSearchEngine,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scrollState = rememberScrollState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var server by remember { mutableStateOf<WifiAssistantServer?>(null) }
    var serverPort by remember { mutableIntStateOf(WifiAssistantServer.DEFAULT_PORT) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var netInfo by remember {
        mutableStateOf(
            LanNetworkInfo(
                kind = LanNetworkKind.NONE,
                ipAddress = null,
                prefixLength = 0,
                interfaceName = null
            )
        )
    }
    var refreshCounter by remember { mutableIntStateOf(0) }
    var showCrossSubnetDetail by remember { mutableStateOf(false) }

    // Keep watch screen & Wi-Fi radio awake while Wi-Fi transfer page is open
    // (prevents Huawei Watch battery saver from falling back to Bluetooth proxy mid-upload)
    DisposableEffect(view, context) {
        val prev = view.keepScreenOn
        view.keepScreenOn = true
        val wifiLock = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm?.createWifiLock(mode, "WatchReader:WifiTransfer")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        onDispose {
            view.keepScreenOn = prev
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
        }
    }

    // Start NanoHTTPD off main thread (prevents StrictMode/jank on Android 7 Wear 2100 watches), cleanly stop on leave
    DisposableEffect(Unit) {
        val delegate = AndroidWifiTransferDelegate(
            context = context.applicationContext,
            bookRepository = bookRepository,
            sourceRepository = sourceRepository,
            onlineSearchEngine = onlineSearchEngine,
            readerPreferences = readerPreferences
        )
        var startedRef: WifiAssistantServer? = null
        var disposed = false

        val startJob = scope.launch(Dispatchers.IO) {
            var started: WifiAssistantServer? = null
            var chosenPort = WifiAssistantServer.DEFAULT_PORT
            var lastErr: String? = null

            for (candidatePort in WifiAssistantServer.DEFAULT_PORT..(WifiAssistantServer.DEFAULT_PORT + 7)) {
                if (disposed) break
                val s = WifiAssistantServer(candidatePort, delegate)
                val ok = runCatching {
                    s.start(30_000, false)
                    true
                }.onFailure { err ->
                    lastErr = err.message
                    runCatching { s.stop() }
                }.getOrDefault(false)

                if (ok) {
                    started = s
                    chosenPort = candidatePort
                    break
                }
            }

            if (disposed) {
                runCatching { started?.stop() }
                return@launch
            }
            startedRef = started
            withContext(Dispatchers.Main) {
                if (started != null) {
                    serverPort = chosenPort
                    server = started
                    serverError = null
                } else {
                    serverError = "局域网服务启动失败：${lastErr ?: "端口占用"}"
                }
            }
        }

        onDispose {
            disposed = true
            startJob.cancel()
            val toStop = startedRef ?: server
            server = null
            if (toStop != null) {
                scope.launch(Dispatchers.IO) { runCatching { toStop.stop() } }
            }
        }
    }

    // Inspect network interfaces off main thread on enter & refresh (zero main-thread stalls on Android 7)
    LaunchedEffect(refreshCounter) {
        netInfo = withContext(Dispatchers.IO) { LanAddressResolver.inspectNetwork() }
    }

    // Crown scrolling support inside Wi-Fi transfer page
    LaunchedEffect(scrollState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    val s = latestSettings
                    s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
                },
                onFrameDelta = { delta -> scrollState.dispatchRawDelta(delta) }
            )
        }
    }

    val url = remember(netInfo, serverPort) {
        if (netInfo.isLanUsable) "http://${netInfo.ipAddress}:$serverPort" else null
    }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url, lowSpec) {
        qrBitmap = if (url != null) {
            withContext(Dispatchers.Default) {
                QrCodeGenerator.generateBitmap(url, sizePx = if (lowSpec) 220 else 320)
            }
        } else {
            null
        }
    }

    val liveStatus by (server?.lastStatus?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf("正在启动服务...") })
    val receivedBooks by (server?.receivedBooks?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(emptyList<ReceivedBookRecord>()) })
    val pendingStaged by (server?.pendingStagedBooks?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(emptyList<PendingStagedBook>()) })
    val clientConn: ClientConnectionInfo? by (server?.clientConnection?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf<ClientConnectionInfo?>(null) })

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .verticalScroll(scrollState)
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else 8.dp,
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val conn = clientConn
        val crossSubnetConn = conn?.takeIf { !it.sameSubnet }
        val isCrossSubnet = crossSubnetConn != null

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isCrossSubnet) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 6.dp)
                        .watchTactilePress(lowSpec = lowSpec) { showCrossSubnetDetail = !showCrossSubnetDetail }
                        .clip(RoundedCornerShape(8.dp))
                        .background(WatchPalette.AccentAmber.copy(alpha = 0.2f))
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = if (showCrossSubnetDetail) "⚠ 跨网段 ▴" else "⚠ 跨网段 ▾",
                        color = WatchPalette.AccentAmber,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Text(
                    text = "Wi-Fi 传书",
                    color = WatchPalette.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            CompactActionPill(text = "返回", onClick = onBack)
        }

        when {
            serverError != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.SurfaceDark)
                        .padding(12.dp)
                ) {
                    Text(
                        text = serverError.orEmpty(),
                        color = WatchPalette.DangerRed,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
            }

            url == null -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.SurfaceDark)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = when (netInfo.kind) {
                            LanNetworkKind.BLUETOOTH_ONLY -> "手表当前仅通过蓝牙代理联网（未连 Wi-Fi）"
                            LanNetworkKind.CELLULAR_ONLY -> "手表当前仅连蜂窝网络（未连 Wi-Fi）"
                            else -> "手表未连接 Wi-Fi 局域网"
                        },
                        color = WatchPalette.DangerRed,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "无线传书要求手表与手机处于同一 Wi-Fi 网段。华为等手表省电时默认走蓝牙代理，请先点下方按钮打开手表 Wi-Fi 连上路由器（或手机热点），再点刷新。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    CompactActionPill(
                        text = "打开手表 Wi-Fi 设置",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val opened = runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                                true
                            }.getOrDefault(false)
                            if (!opened) {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    )
                    CompactActionPill(
                        text = "刷新 Wi-Fi 状态",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { refreshCounter++ }
                    )
                }
            }

            else -> {
                // Keep QR code ALWAYS on the first screen (never pushed below fold on 189x248dp watch!)
                val currentQr = qrBitmap
                if (currentQr != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .padding(6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = currentQr.asImageBitmap(),
                            contentDescription = "Wi-Fi 传书二维码",
                            modifier = Modifier.size(if (shapeSpec.isRound) 128.dp else 144.dp)
                        )
                    }
                }

                // Compact URL + 1-line status right under QR (fits within 248dp first viewport)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(WatchPalette.SurfaceDark)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = url,
                        color = WatchPalette.AccentBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isCrossSubnet) {
                            if (showCrossSubnetDetail) "⚠ 跨网段 · 点此收起" else "⚠ 跨网段 · 点此展开详情"
                        } else {
                            "网段 ${netInfo.subnetHint} · $liveStatus"
                        },
                        color = if (isCrossSubnet) WatchPalette.AccentAmber else WatchPalette.AccentGreen,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (isCrossSubnet) {
                            Modifier.watchTactilePress(lowSpec = lowSpec) { showCrossSubnetDetail = !showCrossSubnetDetail }
                        } else {
                            Modifier
                        }
                    )
                }

                // Detailed cross-subnet warning collapsed by default; expands cleanly below QR on tap
                if (showCrossSubnetDetail && crossSubnetConn != null) {
                    WatchOverlayEntrance(
                        entranceKey = "cross_subnet_detail",
                        applyScale = true,
                        slideFromTop = true,
                        lowSpec = lowSpec,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .watchTactilePress(lowSpec = lowSpec) { showCrossSubnetDetail = false }
                                .clip(RoundedCornerShape(12.dp))
                                .background(WatchPalette.AccentAmber.copy(alpha = 0.18f))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "⚠ 手机与手表不在同一网段",
                                color = WatchPalette.AccentAmber,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "手机 IP：${crossSubnetConn.clientIp}\n手表网段：${netInfo.subnetHint}\n建议将手机和手表切到同一 Wi-Fi，避免传输卡顿或中断（点击收起）。",
                                color = WatchPalette.AccentAmber,
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }

                // Clear troubleshooting box when phone hasn't connected yet
                if (conn == null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "扫码打不开？请核对网段：",
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "1. 确认手机未用 4G/5G 流量，且 Wi-Fi 处于 ${netInfo.subnetHint} 网段；\n" +
                                "2. 避开「访客 Wi-Fi」或关闭路由器 AP 隔离；\n" +
                                "3. 若手机开了代理/VPN，请勾选绕过局域网。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                }

                CompactActionPill(
                    text = "刷新 Wi-Fi 地址",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { refreshCounter++ }
                )
            }
        }

        if (pendingStaged.isNotEmpty()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "待确认入架（${pendingStaged.size}本）",
                color = WatchPalette.AccentAmber,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.fillMaxWidth()
            )
            pendingStaged.forEach { staged ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.AccentAmber.copy(alpha = 0.14f))
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = "《${staged.displayTitle}》(${staged.format})",
                        color = WatchPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "是否加入书架并自动分章？（不添加将删除文件）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp
                    )
                    CompactActionPill(
                        text = "加入书架并自动分章",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching { server?.decideStagedBookSync(staged.fileName, addToShelf = true) }
                                }
                            }
                        }
                    )
                    CompactActionPill(
                        text = "不添加并删除文件",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    runCatching { server?.decideStagedBookSync(staged.fileName, addToShelf = false) }
                                }
                            }
                        }
                    )
                }
            }
        }

        if (receivedBooks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "本次已接收（${receivedBooks.size}本 · 点此开读）",
                color = WatchPalette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth()
            )
            receivedBooks.forEach { rec ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec) { onOpenBook(rec.bookId) }
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.SurfaceElevated)
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = rec.title,
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${rec.format} · ${rec.chapters}章 · 点击立即阅读",
                        color = WatchPalette.AccentGreen,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}
