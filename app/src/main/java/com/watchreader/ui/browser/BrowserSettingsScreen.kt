package com.watchreader.ui.browser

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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.data.prefs.BrowserEngineMode
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosCapsuleSwitch
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

/**
 * Dedicated Browser Settings screen (v2.0.0 #3):
 * Configure bottom-left floating menu button size & X/Y position, re-launch centered calibrator,
 * default Desktop/Mobile UA, homepage, and clear browsing history.
 */
@Composable
fun BrowserSettingsScreen(
    bookRepository: BookRepository,
    readerPreferences: ReaderPreferences,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var showCalibrator by remember { mutableStateOf(false) }
    var showWebViewMirrorOverlay by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    if (!showCalibrator && !showWebViewMirrorOverlay) {
                        latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                    } else 0f
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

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
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "浏览器设置",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "browser_engine_mode") {
                val activeEngineMode = BrowserEngineMode.fromId(settings.browserEngineMode)
                IosTactileCard(accentGlow = WatchPalette.AccentGreen, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "浏览器内核选项",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "可直接选用腕阅自带原生浏览器（免 WebView、省内存、支持多引擎搜书），或按系统情况使用 WebView",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        listOf(
                            BrowserEngineMode.BUILTIN_NATIVE to "自带原生浏览器（免 WebView 轻量）",
                            BrowserEngineMode.AUTO to "自动选择（默认）",
                            BrowserEngineMode.SYSTEM_WEBVIEW to "系统 WebView（完整网页渲染）"
                        ).forEach { (mode, label) ->
                            val isSelected = activeEngineMode == mode
                            CompactActionPill(
                                text = if (isSelected) "$label ✓" else label,
                                accent = isSelected,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        readerPreferences.updateBrowserEngineMode(mode)
                                        statusBanner = "已切换为：${mode.label}"
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            item(key = "menu_calib_card") {
                IosTactileCard(accentGlow = WatchPalette.AccentPurple, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "左下角悬浮菜单按钮",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "尺寸：${settings.browserMenuSizeDp.toInt()} dp · 左边距 ${settings.browserMenuOffsetXDp.toInt()} · 底边距 ${settings.browserMenuOffsetYDp.toInt()}",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    CompactActionPill(
                        text = "打开可视化大小与方位校准",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { showCalibrator = true }
                    )
                }
            }

            item(key = "desktop_mode") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "默认电脑版模式",
                                color = WatchPalette.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "桌面 UA + 自由缩放更易找小说目录",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.sp
                            )
                        }
                        IosCapsuleSwitch(
                            checked = settings.browserDefaultDesktop,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    readerPreferences.updateBrowserDefaultDesktop(checked)
                                    statusBanner = if (checked) "已设为默认电脑版" else "已设为默认手机版"
                                }
                            }
                        )
                    }
                }
            }

            item(key = "homepage") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "默认启动主页",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    val presets = listOf(
                        "必应搜索" to "https://cn.bing.com/",
                        "百度搜索" to "https://www.baidu.com/",
                        "汉典古籍" to "https://gj.zdic.net/",
                        "古腾堡" to "https://www.gutenberg.org/"
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        presets.forEach { (label, url) ->
                            CompactActionPill(
                                text = if (settings.browserHomepage.equals(url, ignoreCase = true)) "$label（当前主页）" else label,
                                accent = settings.browserHomepage.equals(url, ignoreCase = true),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        readerPreferences.updateBrowserHomepage(url)
                                        statusBanner = "已设主页为：$label"
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            item(key = "webview_mirror") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "WebView 下载源镜像",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = settings.webviewDownloadUrl.ifBlank { "默认：官方开源 Bromite/Cromite（按 CPU 架构自动选）" },
                        color = if (settings.webviewDownloadUrl.isBlank()) WatchPalette.TextSecondary else WatchPalette.AccentBlue,
                        fontSize = 9.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        CompactActionPill(
                            text = "配置自定义 WebView 镜像",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showWebViewMirrorOverlay = true }
                        )
                        if (settings.webviewDownloadUrl.isNotBlank()) {
                            CompactActionPill(
                                text = "恢复默认官方开源源",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        readerPreferences.updateWebViewDownloadUrl("")
                                        statusBanner = "已恢复默认 WebView 下载源"
                                    }
                                }
                            )
                        }
                    }
                }
            }

            item(key = "download_policy_info") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "下载管理（已解除格式限制）",
                        color = WatchPalette.AccentGreen,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "支持下载任意格式文件并持久化保存下载记录；TXT/EPUB 自动入架，ZIP/JSON 书源可在下载记录中一键导入。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                }
            }

            item(key = "clear_downloads") {
                CompactActionPill(
                    text = "清空浏览器下载记录",
                    danger = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        BrowserDownloadHistoryStore.clearAll(deleteLocalFiles = false)
                        statusBanner = "已清空全部浏览器下载记录"
                    }
                )
            }

            item(key = "clear_history") {
                CompactActionPill(
                    text = "清空浏览器浏览历史",
                    danger = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            bookRepository.clearBrowserHistory()
                            statusBanner = "已清空全部浏览历史"
                        }
                    }
                )
            }

            if (!statusBanner.isNullOrBlank()) {
                item(key = "status") {
                    WatchOverlayEntrance(
                        entranceKey = statusBanner,
                        applyScale = false,
                        slideFromTop = false,
                        lowSpec = lowSpec
                    ) {
                        Text(
                            text = statusBanner.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        if (showCalibrator) {
            WatchOverlayEntrance(
                entranceKey = "browser_settings_calibrator",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                BrowserMenuCalibratorOverlay(
                    isFirstLaunch = false,
                    initialSizeDp = settings.browserMenuSizeDp,
                    initialOffsetXDp = settings.browserMenuOffsetXDp,
                    initialOffsetYDp = settings.browserMenuOffsetYDp,
                    shapeSpec = shapeSpec,
                    onSave = { sizeDp, xDp, yDp ->
                        scope.launch {
                            readerPreferences.updateBrowserMenuLayout(sizeDp, xDp, yDp, markCalibrated = true)
                            showCalibrator = false
                            statusBanner = "菜单按键已更新（${sizeDp.toInt()}dp · X=${xDp.toInt()} Y=${yDp.toInt()}）"
                        }
                    },
                    onCancel = { showCalibrator = false }
                )
            }
        }

        if (showWebViewMirrorOverlay) {
            WatchOverlayEntrance(
                entranceKey = "browser_settings_mirror",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                WebViewMirrorConfigOverlay(
                    initialUrl = settings.webviewDownloadUrl,
                    shapeSpec = shapeSpec,
                    onSave = { url ->
                        scope.launch {
                            readerPreferences.updateWebViewDownloadUrl(url)
                            showWebViewMirrorOverlay = false
                            statusBanner = if (url.isBlank()) "已恢复默认 WebView 下载源" else "已保存自定义 WebView 镜像地址"
                        }
                    },
                    onCancel = { showWebViewMirrorOverlay = false }
                )
            }
        }
    }
}

@Composable
private fun WebViewMirrorConfigOverlay(
    initialUrl: String,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSave: (String) -> Unit,
    onCancel: () -> Unit
) {
    var input by remember { mutableStateOf(initialUrl) }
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
                    text = "WebView 下载源",
                    color = WatchPalette.TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "取消", onClick = onCancel)
            }
            Text(
                text = "填入自定义 APK 镜像直链（支持 {abi} 占位符自动替换 arm/arm64/x86），留空则使用内置官方开源源。",
                color = WatchPalette.TextSecondary,
                fontSize = 9.5.sp,
                lineHeight = 13.5.sp
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                if (input.isEmpty()) {
                    Text(
                        text = "https://mirror/.../{abi}_SystemWebView.apk",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                        fontSize = 10.sp
                    )
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CompactActionPill(
                    text = "保存自定义镜像",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSave(input.trim()) }
                )
                CompactActionPill(
                    text = "留空并恢复默认源",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSave("") }
                )
            }
        }
    }
}

/**
 * Interactive visual calibrator for the browser's floating menu button (v2.0.0 #3).
 * On first launch, starts previewing the button centered on screen so circular watches never clip it,
 * letting the user fine-tune size and bottom-left placement with live safe-circle guide ring.
 */
@Composable
fun BrowserMenuCalibratorOverlay(
    isFirstLaunch: Boolean,
    initialSizeDp: Float,
    initialOffsetXDp: Float,
    initialOffsetYDp: Float,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSave: (sizeDp: Float, offsetXDp: Float, offsetYDp: Float) -> Unit,
    onCancel: (() -> Unit)? = null
) {
    val isRoundScreen = shapeSpec.isRound
    val minSide = minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp).coerceAtLeast(160)
    // Exact inscribed-circle safe bottom-left anchor: R * (1 - 1/sqrt(2)) + 4dp ≈ 0.293 * R + 4dp
    val roundSafeCorner = ((minSide / 2f) * 0.293f + 5f).coerceIn(28f, 44f)

    // On first launch, start button centered horizontally & vertically so circular watches never clip it
    val defaultX = if (isFirstLaunch) {
        ((shapeSpec.screenWidthDp - initialSizeDp) / 2f).coerceIn(10f, 120f)
    } else {
        initialOffsetXDp
    }
    val defaultY = if (isFirstLaunch) {
        ((shapeSpec.screenHeightDp - initialSizeDp) / 2f).coerceIn(14f, 120f)
    } else {
        initialOffsetYDp
    }

    var sizeDp by remember { mutableFloatStateOf(initialSizeDp) }
    var offsetXDp by remember { mutableFloatStateOf(defaultX) }
    var offsetYDp by remember { mutableFloatStateOf(defaultY) }
    var previewOnly by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = if (previewOnly) 0.72f else 0.92f))
    ) {
        // Round-screen boundary reference ring
        if (isRoundScreen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
                    .border(1.2.dp, WatchPalette.AccentAmber.copy(alpha = 0.5f), CircleShape)
            )
        }

        // Live floating menu button preview at exact user coordinates (lambda offset avoids recomposition on Android 7)
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset { IntOffset(offsetXDp.dp.roundToPx(), (-offsetYDp).dp.roundToPx()) }
                .size(sizeDp.dp)
                .clip(CircleShape)
                .background(WatchPalette.AccentPillBrush)
                .border(1.2.dp, Color.White.copy(alpha = 0.8f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "菜单",
                color = Color.White,
                fontSize = (sizeDp * 0.25f).coerceIn(9f, 13f).sp,
                fontWeight = FontWeight.Bold
            )
        }

        if (previewOnly) {
            // Unobstructed full-screen preview mode so user can inspect exact button placement inside circle
            CompactActionPill(
                text = "返回调节",
                accent = true,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (isRoundScreen) 30.dp else 10.dp),
                onClick = { previewOnly = false }
            )
        } else {
            // Scrollable controls inside round-safe inscribed horizontal/vertical insets (never clipped!)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = shapeSpec.listHorizontalDp,
                        end = shapeSpec.listHorizontalDp,
                        top = shapeSpec.listVerticalEdgeDp,
                        bottom = shapeSpec.listVerticalEdgeDp
                    )
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(5.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (isFirstLaunch) "调整菜单大小与位置" else "校准菜单按键",
                    color = WatchPalette.AccentAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompactActionPill(
                        text = "－",
                        modifier = Modifier.weight(1f),
                        onClick = { sizeDp = (sizeDp - 4f).coerceIn(32f, 58f) }
                    )
                    Text(
                        text = "${sizeDp.toInt()}dp",
                        color = WatchPalette.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    CompactActionPill(
                        text = "＋",
                        modifier = Modifier.weight(1f),
                        onClick = { sizeDp = (sizeDp + 4f).coerceIn(32f, 58f) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CompactActionPill(
                        text = "←",
                        modifier = Modifier.weight(1f),
                        onClick = { offsetXDp = (offsetXDp - 8f).coerceIn(0f, 140f) }
                    )
                    CompactActionPill(
                        text = "→",
                        modifier = Modifier.weight(1f),
                        onClick = { offsetXDp = (offsetXDp + 8f).coerceIn(0f, 140f) }
                    )
                    CompactActionPill(
                        text = "↑",
                        modifier = Modifier.weight(1f),
                        onClick = { offsetYDp = (offsetYDp + 8f).coerceIn(0f, 140f) }
                    )
                    CompactActionPill(
                        text = "↓",
                        modifier = Modifier.weight(1f),
                        onClick = { offsetYDp = (offsetYDp - 8f).coerceIn(0f, 140f) }
                    )
                }
                CompactActionPill(
                    text = "快捷位置：左下角（方屏）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        offsetXDp = 10f
                        offsetYDp = 12f
                    }
                )
                CompactActionPill(
                    text = "快捷位置：左下角（圆屏安全区）",
                    accent = isRoundScreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        offsetXDp = roundSafeCorner
                        offsetYDp = roundSafeCorner
                    }
                )
                CompactActionPill(
                    text = "快捷位置：屏幕居中",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        offsetXDp = ((shapeSpec.screenWidthDp - sizeDp) / 2f).coerceIn(10f, 120f)
                        offsetYDp = ((shapeSpec.screenHeightDp - sizeDp) / 2f).coerceIn(14f, 120f)
                    }
                )
                CompactActionPill(
                    text = "全屏预览按键位置",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { previewOnly = true }
                )
                CompactActionPill(
                    text = "保存菜单位置与大小",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSave(sizeDp, offsetXDp, offsetYDp) }
                )
                if (onCancel != null) {
                    CompactActionPill(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancel
                    )
                }
            }
        }
    }
}
