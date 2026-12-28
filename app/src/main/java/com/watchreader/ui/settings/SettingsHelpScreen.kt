package com.watchreader.ui.settings

import androidx.compose.foundation.background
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import com.watchreader.engine.update.UpdateStage
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosFeatureTile
import com.watchreader.ui.components.IosSectionHeader
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec

@Composable
fun SettingsHelpScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    readerPreferences: ReaderPreferences,
    onOpenBookshelf: () -> Unit,
    onOpenOnlineSearch: () -> Unit,
    onOpenWebBrowser: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenWifiTransfer: () -> Unit,
    onOpenCustomLinks: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenDeviceAdapt: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onBack: () -> Unit
) {
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val sources by sourceRepository.observeSources().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val webViewStatus by WebViewHealthManager.statusFlow.collectAsStateWithLifecycle()
    val webViewInstallProgress by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
    val updateState by WatchUpdateManager.stateFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)

    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { event ->
                val directed = latestSettings.applyCrownDirection(event.deltaPixels)
                listState.dispatchRawDelta(directed * latestSettings.crownScrollSpeed)
            }
        }
    }

    val localCount = remember(books) { books.count { !it.isOnlineBook } }
    val onlineCount = remember(books) { books.count { it.isOnlineBook } }
    val enabledSourceCount = remember(sources) { sources.count { it.enabled } }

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
            item(key = "settings_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "设置与帮助",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "usage_tips") {
                IosTactileCard(
                    accentGlow = WatchPalette.AccentBlue,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "操作指南与提示",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "长按书籍管理：长按书架中的任意书籍，可智能重新分章、仅移出书架或删除源文件。",
                        color = WatchPalette.TextPrimary,
                        fontSize = 10.5.sp,
                        lineHeight = 14.5.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "表冠翻阅：旋转表冠或上下滑动列表，松手后自动居中对齐。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.5.sp,
                        lineHeight = 14.5.sp
                    )
                }
            }

            if (webViewStatus.needsAction && webViewInstallProgress.stage != WebViewInstallStage.DECLINED) {
                item(key = "settings_webview_alert") {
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
                                text = "引导下载/安装 WebView",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onOpenCustomLinks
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

            if (updateState.stage == UpdateStage.UPDATE_AVAILABLE && updateState.manifest != null) {
                val remote = updateState.manifest!!
                item(key = "settings_update_alert") {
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

            item(key = "section_books_search") {
                IosSectionHeader(title = "书架与找书", trailing = "$enabledSourceCount 源已启用")
            }

            item(key = "group_books_search") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    IosFeatureTile(
                        badge = "架",
                        title = "我的书架（搜索与分类）",
                        subtitle = "共 ${books.size} 本（本地 $localCount · 在线 $onlineCount）",
                        badgeColor = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenBookshelf
                    )
                    IosFeatureTile(
                        badge = "搜",
                        title = "线上搜书",
                        subtitle = "多源聚合检索 · 一键存书架",
                        badgeColor = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenOnlineSearch
                    )
                    IosFeatureTile(
                        badge = "网",
                        title = "搜书浏览器",
                        subtitle = "全屏抓文 · 快捷跳转 · 历史记录",
                        badgeColor = WatchPalette.AccentPurple,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWebBrowser
                    )
                    IosFeatureTile(
                        badge = "源",
                        title = "书源与网站中心",
                        subtitle = "导入网站 / 下载站 / Legado / OPDS",
                        badgeColor = WatchPalette.AccentGreen,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenSources
                    )
                }
            }

            item(key = "section_transfer_tools") {
                IosSectionHeader(title = "传输与实用工具")
            }

            item(key = "group_transfer_tools") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    IosFeatureTile(
                        badge = "传",
                        title = "Wi-Fi 无线助手",
                        subtitle = "扫码传书 · PDF 转书 · 导备忘录",
                        badgeColor = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWifiTransfer
                    )
                    IosFeatureTile(
                        badge = "链",
                        title = "链接备忘",
                        subtitle = "纯展示不跳转 · 一键复制转发",
                        badgeColor = WatchPalette.AccentGreen,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenCustomLinks
                    )
                    IosFeatureTile(
                        badge = "清",
                        title = "存储与缓存清理",
                        subtitle = "释放手表在线章节与缓存空间",
                        badgeColor = Color(0xFF64748B),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenStorage
                    )
                }
            }

            item(key = "section_device_settings") {
                IosSectionHeader(
                    title = "设备与系统设置",
                    trailing = shapeSpec.activePreset.displayName.take(8)
                )
            }

            item(key = "group_device_settings") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    IosFeatureTile(
                        badge = "冠",
                        title = "表冠灵敏度校准",
                        subtitle = "调节翻页角度与滚动灵敏度",
                        badgeColor = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenCalibration
                    )
                    IosFeatureTile(
                        badge = "表",
                        title = "设备与屏幕适配",
                        subtitle = "品牌预设 · 圆屏/方屏切换",
                        badgeColor = WatchPalette.AccentGreen,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenDeviceAdapt
                    )
                    IosFeatureTile(
                        badge = "设",
                        title = "浏览器与镜像设置",
                        subtitle = "菜单位置 · 主页 · WebView 镜像",
                        badgeColor = WatchPalette.AccentPurple,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenBrowserSettings
                    )
                    IosFeatureTile(
                        badge = "更",
                        title = "线上自主更新",
                        subtitle = if (updateState.stage == UpdateStage.UPDATE_AVAILABLE) {
                            "发现新版本，点此升级"
                        } else {
                            "检测并自主校验安装更新"
                        },
                        badgeColor = WatchPalette.AccentBlue,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenAppUpdate
                    )
                }
            }

            item(key = "author_version_footer") {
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
                        text = "腕阅 WatchReader v${BuildConfig.VERSION_NAME}",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.75f),
                        fontSize = 9.5.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
