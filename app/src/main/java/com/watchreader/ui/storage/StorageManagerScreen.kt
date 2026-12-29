package com.watchreader.ui.storage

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.BuildConfig
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun StorageManagerScreen(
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

    var usage by remember { mutableStateOf<BookRepository.StorageUsageInfo?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var isWorking by remember { mutableStateOf(false) }

    fun refreshUsage() {
        scope.launch {
            usage = bookRepository.inspectStorageUsage()
        }
    }

    LaunchedEffect(Unit) {
        refreshUsage()
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    val s = latestSettings
                    s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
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
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "存储与缓存",
                        color = WatchPalette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "summary_card") {
                val info = usage
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.SurfaceDark)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = "总占用：${formatBytes(info?.totalBytes ?: 0L)}",
                        color = WatchPalette.AccentBlue,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "本地书库：${formatBytes(info?.localBooksBytes ?: 0L)} (${info?.localBookFilesCount ?: 0} 本)",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp
                    )
                    Text(
                        text = "在线章节缓存：${formatBytes(info?.onlineCacheBytes ?: 0L)} (${info?.onlineCacheFilesCount ?: 0} 章)",
                        color = WatchPalette.TextSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        text = "浏览器与临时缓存：${formatBytes(info?.webViewCacheBytes ?: 0L)}",
                        color = WatchPalette.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            if (statusBanner != null) {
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
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            }

            item(key = "actions") {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    CompactActionPill(
                        text = if (isWorking) "清理中..." else "一键清理全部缓存（保留书架）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isWorking) return@CompactActionPill
                            isWorking = true
                            scope.launch {
                                val f1 = bookRepository.clearOnlineChapterCache()
                                val f2 = bookRepository.clearBrowserAndAppCache()
                                usage = bookRepository.inspectStorageUsage()
                                statusBanner = "已释放 ${formatBytes(f1 + f2)}（本地书籍与阅读进度已保留）"
                                isWorking = false
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                    )
                    CompactActionPill(
                        text = "仅清理在线章节缓存",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isWorking) return@CompactActionPill
                            isWorking = true
                            scope.launch {
                                val freed = bookRepository.clearOnlineChapterCache()
                                usage = bookRepository.inspectStorageUsage()
                                statusBanner = "已清理在线章节缓存 ${formatBytes(freed)}"
                                isWorking = false
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                    )
                    CompactActionPill(
                        text = "仅清理浏览器 WebView 缓存",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isWorking) return@CompactActionPill
                            isWorking = true
                            scope.launch {
                                val freed = bookRepository.clearBrowserAndAppCache()
                                usage = bookRepository.inspectStorageUsage()
                                statusBanner = "已清理浏览器缓存 ${formatBytes(freed)}"
                                isWorking = false
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                    )
                }
            }

            item(key = "version_footer") {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "腕阅 WatchReader v${BuildConfig.VERSION_NAME}\n清理缓存不会删除书架书籍、书源或表冠校准设置。",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.sp,
                    lineHeight = 14.sp
                )
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
