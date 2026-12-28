package com.watchreader.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.watchreader.ui.components.Text
import com.watchreader.BuildConfig
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.update.UpdateStage
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosFeatureTile
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosSectionHeader
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import com.watchreader.ui.update.ExpandableChangelogBox
import kotlinx.coroutines.launch

/**
 * WatchReader v2.0.0 Home Hub:
 * - Clean iOS-inspired tactile cards organized strictly by functional domain.
 * - Automatic first-launch device & screen-shape detection card.
 * - Continue Reading hero card + dedicated Bookshelf entry.
 * - Author credit at the very bottom with green author handle.
 */
@Composable
fun HomeHubScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    readerPreferences: ReaderPreferences,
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
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var showFirstLaunchCard by remember { mutableStateOf(false) }
    var initialPresetAppliedInSession by remember { mutableStateOf(false) }

    // Automatic first-launch device & screen-shape detection:
    // Strictly waits for persistedSettings != null so dummy initialValue NEVER triggers a false popup!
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

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta ->
                    listState.dispatchRawDelta(delta)
                }
            )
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
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 18.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // App top bar (contracts smoothly on 466x466 round dials so neither side clips)
            item(key = "top_brand") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = "腕阅",
                            color = WatchPalette.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            color = WatchPalette.AccentBlue,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(WatchPalette.SurfaceElevated)
                            .border(0.6.dp, WatchPalette.GlassBorderSubtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = shapeSpec.badgeText,
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.sp
                        )
                    }
                }
            }

            // First-launch auto-detection confirmation banner (only emitted while unconfirmed; 0dp & never returns after confirm)
            if (showFirstLaunchCard) {
                item(key = "first_launch_detect", contentType = "banner") {
                    IosTactileCard(
                        accentGlow = WatchPalette.AccentGreen,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "已完成设备自动适配",
                            color = WatchPalette.AccentGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "设备：${detected.displayLabel}\n形状：${if (shapeSpec.isRound) "圆屏" else "方屏"} · 预设：${shapeSpec.activePreset.displayName}",
                            color = WatchPalette.TextPrimary,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                        Spacer(modifier = Modifier.height(7.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            CompactActionPill(
                                text = "确认使用当前适配",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    showFirstLaunchCard = false
                                    scope.launch { readerPreferences.markFirstLaunchConfirmed() }
                                }
                            )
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

            // Startup WebView availability alert (shown ONLY when WebView is missing/outdated and not declined)
            if (webViewStatus.needsAction && webViewInstallProgress.stage != WebViewInstallStage.DECLINED) {
                item(key = "startup_webview_alert") {
                    IosTactileCard(
                        accentGlow = WatchPalette.AccentAmber,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val titleTxt = when (webViewStatus) {
                            is WebViewHealthStatus.Outdated -> "系统 WebView 版本过低"
                            else -> "手表缺少 WebView 组件"
                        }
                        Text(
                            text = titleTxt,
                            color = WatchPalette.AccentAmber,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "可引导下载/安装系统 WebView，或暂不安装使用纯文本与复制模式。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            CompactActionPill(
                                text = "进入 WebView 独立下载页",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onOpenWebViewDownload
                            )
                            CompactActionPill(
                                text = "暂不安装（纯文本模式）",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { WebViewHealthManager.markUserDeclined() }
                            )
                        }
                    }
                }
            }

            // Autonomous online update discovery banner (with expandable/collapsible changelog)
            if (updateState.stage == UpdateStage.UPDATE_AVAILABLE && updateState.manifest != null) {
                val remote = updateState.manifest!!
                item(key = "startup_update_available") {
                    IosTactileCard(
                        accentGlow = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "发现新版本 v${remote.versionName}",
                                color = WatchPalette.AccentBlue,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "code ${remote.versionCode}",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.sp
                            )
                        }
                        if (remote.changelog.isNotBlank()) {
                            Spacer(modifier = Modifier.height(5.dp))
                            ExpandableChangelogBox(
                                title = "更新描述",
                                changelog = remote.changelog,
                                defaultExpanded = false
                            )
                        } else {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "手表可自主校验并安装更新",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.5.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        CompactActionPill(
                            text = "前往下载并安装更新 ›",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onOpenAppUpdate
                        )
                    }
                }
            }

            // Live background online cache queue banner (when running or paused with checkpoint)
            val liveRunningCache = cacheQueueSnapshot.runningTask
            if (liveRunningCache != null || cacheQueueSnapshot.activeCount > 0 || cacheQueueSnapshot.pausedCount > 0) {
                item(key = "live_cache_queue_banner") {
                    IosTactileCard(
                        accentGlow = if (liveRunningCache != null) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenCacheQueue
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (liveRunningCache != null) {
                                    "后台缓存中 · ${liveRunningCache.progressPercent}%"
                                } else if (cacheQueueSnapshot.activeCount > 0) {
                                    "缓存队列运行中 (${cacheQueueSnapshot.activeCount}本)"
                                } else {
                                    "有 ${cacheQueueSnapshot.pausedCount} 本缓存已暂停"
                                },
                                color = if (liveRunningCache != null) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "查看 ›",
                                color = WatchPalette.AccentBlue,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (liveRunningCache != null) {
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = "${liveRunningCache.bookTitle} (${liveRunningCache.cachedCount}/${liveRunningCache.totalTargetChapters}章)",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            IosProgressBar(
                                progress = liveRunningCache.progressFraction,
                                color = WatchPalette.AccentGreen
                            )
                        }
                    }
                }
            }

            // Continue Reading Hero Card
            if (recentBook != null) {
                item(key = "continue_reading") {
                    IosTactileCard(
                        accentGlow = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onOpenBook(recentBook.id) }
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
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (recentBook.isOnlineBook) "在线 · ${recentBook.progressPercent}%"
                                else "${recentBook.format} · ${recentBook.progressPercent}%",
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = recentBook.title,
                            color = WatchPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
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
                }
            }

            // Dedicated Bookshelf Entry Card (#8)
            item(key = "bookshelf_entry") {
                IosTactileCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBookshelf
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "我的书架",
                                color = WatchPalette.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "共 ${books.size} 本（本地 $localCount · 在线 $onlineCount）· 支持书内检索",
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = "打开 ›",
                            color = WatchPalette.AccentBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Group 1: 发现与找书（每张卡片独立 LazyColumn item，保证 60fps 懒回收不卡顿）
            item(key = "section_discover", contentType = "section_header") {
                IosSectionHeader(title = "发现与找书", trailing = "$enabledSourceCount 源已启用")
            }
            item(key = "tile_online_search", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "搜",
                    title = "线上搜书",
                    subtitle = "多源聚合检索 · 一键存书架",
                    badgeColor = WatchPalette.AccentBlue,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenOnlineSearch
                )
            }
            item(key = "tile_web_browser", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "网",
                    title = "搜书浏览器",
                    subtitle = "全屏抓文 · 快捷跳转 · 历史记录",
                    badgeColor = WatchPalette.AccentPurple,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWebBrowser
                )
            }
            item(key = "tile_sources", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "源",
                    title = "书源与网站中心",
                    subtitle = "导入压缩包 / 网站 / Legado / 登录",
                    badgeColor = WatchPalette.AccentGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenSources
                )
            }
            item(key = "tile_books_link", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "书",
                    title = "书籍",
                    subtitle = "手机扫码或复制书籍链接 · 纯展示",
                    badgeColor = WatchPalette.AccentAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBooksLink
                )
            }

            // Group 2: 导入与工具
            item(key = "section_tools", contentType = "section_header") {
                IosSectionHeader(title = "导入与工具")
            }
            item(key = "tile_cache_queue", contentType = "feature_tile") {
                val queueSub = when {
                    cacheQueueSnapshot.runningTask != null -> {
                        val rt = cacheQueueSnapshot.runningTask!!
                        "缓存中 ${rt.progressPercent}% (${rt.cachedCount}/${rt.totalTargetChapters}章)"
                    }
                    cacheQueueSnapshot.pausedCount > 0 ->
                        "${cacheQueueSnapshot.pausedCount} 本已暂停断点 · 点此续传"
                    settings.autoPreloadNextChapter ->
                        "整本断点缓存队列 · 自动预读后${settings.autoPreloadChapterCount}章"
                    else ->
                        "整本后台队列 · 断点续传 · 预读设置"
                }
                IosFeatureTile(
                    badge = "队",
                    title = "在线缓存队列",
                    subtitle = queueSub,
                    badgeColor = WatchPalette.AccentGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenCacheQueue
                )
            }
            item(key = "tile_wifi", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "传",
                    title = "Wi-Fi 无线助手",
                    subtitle = "扫码传书 · PDF 转书 · 导备忘录",
                    badgeColor = WatchPalette.AccentBlue,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWifiTransfer
                )
            }
            item(key = "tile_local_files", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "档",
                    title = "本地文件浏览",
                    subtitle = "扫描文件夹 · 逐本询问入架",
                    badgeColor = WatchPalette.AccentAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenLocalFiles
                )
            }
            item(key = "tile_custom_links", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "链",
                    title = "链接备忘",
                    subtitle = "纯展示不跳转 · 一键复制转发",
                    badgeColor = WatchPalette.AccentGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenCustomLinks
                )
            }
            item(key = "tile_storage", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "清",
                    title = "存储与缓存清理",
                    subtitle = "释放手表在线章节与缓存空间",
                    badgeColor = Color(0xFF64748B),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenStorage
                )
            }

            // Group 3: 设备与偏好
            item(key = "section_prefs", contentType = "section_header") {
                IosSectionHeader(title = "设备与偏好", trailing = shapeSpec.activePreset.displayName.take(8))
            }
            item(key = "tile_calibration", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "冠",
                    title = "表冠灵敏度校准",
                    subtitle = "调节翻页角度与滚动灵敏度",
                    badgeColor = WatchPalette.AccentBlue,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenCalibration
                )
            }
            item(key = "tile_device_adapt", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "表",
                    title = "设备与屏幕适配",
                    subtitle = "品牌预设 · 圆屏/方屏切换",
                    badgeColor = WatchPalette.AccentGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenDeviceAdapt
                )
            }
            item(key = "tile_webview_download", contentType = "feature_tile") {
                val wvSubtitle = when {
                    webViewInstallProgress.stage == WebViewInstallStage.DOWNLOADING ->
                        "自主下载中 ${webViewInstallProgress.percent}% · 支持断点续传"
                    webViewInstallProgress.stage == WebViewInstallStage.PAUSED ->
                        "已暂停 ${webViewInstallProgress.percent}% · 点此继续续传"
                    webViewStatus is WebViewHealthStatus.Available -> {
                        val v = (webViewStatus as WebViewHealthStatus.Available).majorVersion
                        if (v > 0) "系统 WebView v$v 已就绪 · 独立管理" else "系统 WebView 已就绪 · 独立管理"
                    }
                    else -> "后台自主下载校验 · 坏包自动删源重下"
                }
                IosFeatureTile(
                    badge = "网",
                    title = "WebView 独立下载",
                    subtitle = wvSubtitle,
                    badgeColor = if (webViewStatus.isReady) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenWebViewDownload
                )
            }
            item(key = "tile_browser_settings", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "设",
                    title = "浏览器与镜像设置",
                    subtitle = "菜单位置 · 主页 · WebView 镜像",
                    badgeColor = WatchPalette.AccentPurple,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenBrowserSettings
                )
            }
            item(key = "tile_app_update", contentType = "feature_tile") {
                IosFeatureTile(
                    badge = "更",
                    title = "线上自主更新",
                    subtitle = if (updateState.stage == UpdateStage.UPDATE_AVAILABLE) "发现新版本，点此升级" else "检测并自主校验安装更新",
                    badgeColor = WatchPalette.AccentBlue,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenAppUpdate
                )
            }

            // Bottom author credit (#10: Green author name at the very bottom of Home screen)
            item(key = "author_footer") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(color = WatchPalette.TextSecondary)) {
                                append("作者：")
                            }
                            withStyle(
                                SpanStyle(
                                    color = WatchPalette.AuthorGreen,
                                    fontWeight = FontWeight.Bold
                                )
                            ) {
                                append("@b站叫我陈大爷就好")
                            }
                        },
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "不可商用！！！纯为爱发电！！！",
                        color = WatchPalette.AccentAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "腕阅 WatchReader v${BuildConfig.VERSION_NAME} · 扒肉条3阶段",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.7f),
                        fontSize = 9.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
