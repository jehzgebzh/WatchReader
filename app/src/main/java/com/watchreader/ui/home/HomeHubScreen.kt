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
import androidx.wear.compose.material.Text
import com.watchreader.BuildConfig
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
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
    onOpenAppUpdate: () -> Unit
) {
    val context = LocalContext.current
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val enabledSourceCount by sourceRepository.observeEnabledSourceCount().collectAsStateWithLifecycle(initialValue = 0)
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val webViewStatus by WebViewHealthManager.statusFlow.collectAsStateWithLifecycle()
    val webViewInstallProgress by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
    val updateState by WatchUpdateManager.stateFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)

    // Silent autonomous background update check on startup when manifest URL is configured
    var startupUpdateChecked by remember { mutableStateOf(false) }
    LaunchedEffect(settings.autoCheckUpdates, settings.updateManifestUrl) {
        if (!startupUpdateChecked && settings.autoCheckUpdates && settings.updateManifestUrl.isNotBlank()) {
            startupUpdateChecked = true
            WatchUpdateManager.checkForUpdate(context, settings.updateManifestUrl, silent = true)
        }
    }

    val config = LocalConfiguration.current
    val detected = remember(config.isScreenRound, config.screenWidthDp, config.screenHeightDp, config.densityDpi) {
        WatchDeviceDetector.detect(config)
    }
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var showFirstLaunchCard by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        bookRepository.ensureSampleBookInstalled()
        sourceRepository.ensureDefaultPublicOpdsSeeded()
    }

    // Automatic first-launch device & screen-shape detection + preset apply
    LaunchedEffect(settings.firstLaunchDetected, detected) {
        if (!settings.firstLaunchDetected) {
            readerPreferences.applyInitialDevicePreset(detected.matchedPreset, applyCrownDefaultsIfUnset = true)
            showFirstLaunchCard = true
        }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { event ->
                val directed = latestSettings.applyCrownDirection(event.deltaPixels)
                listState.dispatchRawDelta(directed * latestSettings.crownScrollSpeed)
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
            // App top bar
            item(key = "top_brand") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp),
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
                            text = if (shapeSpec.isRound) "圆屏适配" else "方屏适配",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.sp
                        )
                    }
                }
            }

            // First-launch auto-detection confirmation banner
            item(key = "first_launch_detect") {
                AnimatedVisibility(
                    visible = showFirstLaunchCard,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CompactActionPill(
                                text = "好的",
                                accent = true,
                                modifier = Modifier.weight(1f),
                                onClick = { showFirstLaunchCard = false }
                            )
                            CompactActionPill(
                                text = "换预设",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    showFirstLaunchCard = false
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            CompactActionPill(
                                text = "引导安装",
                                accent = true,
                                modifier = Modifier.weight(1f),
                                onClick = onOpenCustomLinks
                            )
                            CompactActionPill(
                                text = "暂不安装",
                                modifier = Modifier.weight(1f),
                                onClick = { WebViewHealthManager.markUserDeclined() }
                            )
                        }
                    }
                }
            }

            // Autonomous online update discovery banner
            if (updateState.stage == UpdateStage.UPDATE_AVAILABLE && updateState.manifest != null) {
                val remote = updateState.manifest!!
                item(key = "startup_update_available") {
                    IosTactileCard(
                        accentGlow = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenAppUpdate
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "发现新版本 v${remote.versionName}",
                                    color = WatchPalette.AccentBlue,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "手表可自主校验并安装更新",
                                    color = WatchPalette.TextSecondary,
                                    fontSize = 9.5.sp
                                )
                            }
                            Text(
                                text = "更新 ›",
                                color = WatchPalette.AccentBlue,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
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

            // Group 1: 发现与找书
            item(key = "section_discover") {
                IosSectionHeader(title = "发现与找书", trailing = "$enabledSourceCount 源已启用")
            }
            item(key = "grid_discover") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "搜",
                            title = "线上搜书",
                            subtitle = "多源+直存",
                            badgeColor = WatchPalette.AccentBlue,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenOnlineSearch
                        )
                        IosFeatureTile(
                            badge = "网",
                            title = "搜书浏览器",
                            subtitle = "抓文+历史",
                            badgeColor = WatchPalette.AccentPurple,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenWebBrowser
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "源",
                            title = "书源中心",
                            subtitle = "网站+Legado",
                            badgeColor = WatchPalette.AccentGreen,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenSources
                        )
                        IosFeatureTile(
                            badge = "书",
                            title = "书籍",
                            subtitle = "扫码+链接",
                            badgeColor = WatchPalette.AccentAmber,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenBooksLink
                        )
                    }
                }
            }

            // Group 2: 导入与工具
            item(key = "section_tools") {
                IosSectionHeader(title = "导入与工具")
            }
            item(key = "grid_tools") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "传",
                            title = "Wi-Fi助手",
                            subtitle = "含PDF转书",
                            badgeColor = WatchPalette.AccentBlue,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenWifiTransfer
                        )
                        IosFeatureTile(
                            badge = "档",
                            title = "本地文件",
                            subtitle = "文件夹扫描",
                            badgeColor = WatchPalette.AccentAmber,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenLocalFiles
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "链",
                            title = "链接备忘",
                            subtitle = "纯展示+复制",
                            badgeColor = WatchPalette.AccentGreen,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenCustomLinks
                        )
                        IosFeatureTile(
                            badge = "清",
                            title = "存储清理",
                            subtitle = "释放缓存",
                            badgeColor = Color(0xFF64748B),
                            modifier = Modifier.weight(1f),
                            onClick = onOpenStorage
                        )
                    }
                }
            }

            // Group 3: 设备与偏好
            item(key = "section_prefs") {
                IosSectionHeader(title = "设备与偏好", trailing = shapeSpec.activePreset.displayName.take(8))
            }
            item(key = "grid_prefs") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "冠",
                            title = "表冠校准",
                            subtitle = "翻页/滚动",
                            badgeColor = WatchPalette.AccentBlue,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenCalibration
                        )
                        IosFeatureTile(
                            badge = "表",
                            title = "设备适配",
                            subtitle = "品牌/方圆",
                            badgeColor = WatchPalette.AccentGreen,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenDeviceAdapt
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IosFeatureTile(
                            badge = "设",
                            title = "浏览器设置",
                            subtitle = "菜单/主页",
                            badgeColor = WatchPalette.AccentPurple,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenBrowserSettings
                        )
                        IosFeatureTile(
                            badge = "更",
                            title = "线上更新",
                            subtitle = if (updateState.stage == UpdateStage.UPDATE_AVAILABLE) "有新版本!" else "自主检查",
                            badgeColor = WatchPalette.AccentBlue,
                            modifier = Modifier.weight(1f),
                            onClick = onOpenAppUpdate
                        )
                    }
                }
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
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "腕阅 WatchReader v${BuildConfig.VERSION_NAME} · 扒肉条2阶段",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.7f),
                        fontSize = 9.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
