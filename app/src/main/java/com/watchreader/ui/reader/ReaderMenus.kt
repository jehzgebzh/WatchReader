package com.watchreader.ui.reader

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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import com.watchreader.ui.components.Text
import com.watchreader.data.db.ChapterEntity
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownMode
import com.watchreader.engine.crown.CrownSpeedPreset
import com.watchreader.engine.crown.CrownThresholdPreset
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import java.util.Locale

@Composable
fun ReaderQuickMenuOverlay(
    bookTitle: String,
    chapterCount: Int,
    isOnlineBook: Boolean,
    actionNotice: String?,
    currentMode: CrownMode,
    invertCrownDirection: Boolean,
    crownScrollSpeed: Float,
    autoPreloadEnabled: Boolean = true,
    autoPreloadCount: Int = 3,
    preloadStatusText: String? = null,
    onToggleCrownMode: () -> Unit,
    onToggleInvertDirection: () -> Unit,
    onToggleAutoPreload: () -> Unit = {},
    onForceReloadChapter: () -> Unit = {},
    onOpenChapterInBrowser: (() -> Unit)? = null,
    onRefreshToc: () -> Unit,
    onEnqueueFullBookCache: () -> Unit = {},
    onEnqueueRemainingCache: () -> Unit = {},
    onCacheNext50: () -> Unit,
    onOpenCacheQueue: () -> Unit = {},
    onOpenSwitchSource: () -> Unit,
    onOpenToc: () -> Unit,
    onPrevChapter: () -> Unit = {},
    onNextChapter: () -> Unit = {},
    hasPrevChapter: Boolean = false,
    hasNextChapter: Boolean = false,
    onOpenSettings: () -> Unit,
    onOpenScrollSensitivity: () -> Unit,
    onOpenCalibration: () -> Unit,
    onBackToShelf: () -> Unit,
    onDismiss: () -> Unit,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec = rememberScreenShapeSpec()
) {
    val scrollState = rememberScrollState()
    val latestInvert by rememberUpdatedState(invertCrownDirection)
    val latestSpeed by rememberUpdatedState(crownScrollSpeed)

    LaunchedEffect(scrollState) {
        CrownEventBus.collectCoalescedScrollDeltas(
            transform = { raw ->
                (if (latestInvert) -raw.deltaPixels else raw.deltaPixels) * latestSpeed
            },
            onFrameDelta = { delta -> scrollState.dispatchRawDelta(delta) }
        )
    }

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
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text(
                text = bookTitle.ifBlank { "阅读菜单" },
                color = WatchPalette.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = shapeSpec.listHeaderInsetDp)
            )

            // Primary chapter selection entry right at the top for both online and local books
            CompactActionPill(
                text = "自由选章 / 章节目录 ($chapterCount 章) ›",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenToc
            )

            if (hasPrevChapter || hasNextChapter) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (hasPrevChapter) {
                        CompactActionPill(
                            text = "‹ 上一章",
                            modifier = Modifier.weight(1f),
                            onClick = onPrevChapter
                        )
                    }
                    if (hasNextChapter) {
                        CompactActionPill(
                            text = "下一章 ›",
                            modifier = Modifier.weight(1f),
                            onClick = onNextChapter
                        )
                    }
                }
            }

            CompactActionPill(
                text = "阅读模式：${currentMode.displayName} ⇄",
                modifier = Modifier.fillMaxWidth(),
                onClick = onToggleCrownMode
            )

            CompactActionPill(
                text = if (invertCrownDirection) "表冠方向：反向（滚筒）" else "表冠方向：正向（默认）",
                modifier = Modifier.fillMaxWidth(),
                onClick = onToggleInvertDirection
            )

            if (isOnlineBook) {
                CompactActionPill(
                    text = "整本加入后台缓存队列（断点续传）",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onEnqueueFullBookCache
                )
                CompactActionPill(
                    text = "从本章缓存至结尾（后台队列）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onEnqueueRemainingCache
                )
                CompactActionPill(
                    text = "后台队列缓存后 50 章",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onCacheNext50
                )
                CompactActionPill(
                    text = "打开在线缓存队列管理 ›",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenCacheQueue
                )
                CompactActionPill(
                    text = if (autoPreloadEnabled) {
                        val suffix = if (!preloadStatusText.isNullOrBlank()) " · $preloadStatusText" else ""
                        "自动预读：开（后${autoPreloadCount}章$suffix）"
                    } else {
                        "自动预读下一章：已关闭"
                    },
                    accent = autoPreloadEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onToggleAutoPreload
                )
                CompactActionPill(
                    text = "刷新在线目录",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onRefreshToc
                )
                CompactActionPill(
                    text = "强制深度重抓本章正文",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onForceReloadChapter
                )
                if (onOpenChapterInBrowser != null) {
                    CompactActionPill(
                        text = "网页直看本章（JS 渲染）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenChapterInBrowser
                    )
                }
                CompactActionPill(
                    text = "在线换源",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenSwitchSource
                )
            }

            if (!actionNotice.isNullOrBlank()) {
                Text(
                    text = actionNotice,
                    color = WatchPalette.AccentGreen,
                    fontSize = 11.sp,
                    maxLines = 2
                )
            }

            CompactActionPill(
                text = "排版与表冠设置",
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenSettings
            )
            CompactActionPill(
                text = "滚动灵敏度调节",
                accent = currentMode == CrownMode.SCROLL,
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenScrollSensitivity
            )
            CompactActionPill(
                text = "表冠翻页角度校准",
                accent = currentMode == CrownMode.PAGE_TURN,
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenCalibration
            )
            CompactActionPill(
                text = "返回书架",
                modifier = Modifier.fillMaxWidth(),
                onClick = onBackToShelf
            )
            CompactActionPill(
                text = "继续阅读",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismiss
            )
        }
    }
}

private val TocSearchShape = RoundedCornerShape(10.dp)
private val TocRowShape = RoundedCornerShape(9.dp)
private val TocChipShape = RoundedCornerShape(8.dp)

@Composable
fun ReaderTocOverlay(
    chapters: List<ChapterEntity>,
    currentChapterIndex: Int,
    invertCrownDirection: Boolean,
    crownScrollSpeed: Float,
    isLocalBook: Boolean = false,
    isLoadingToc: Boolean = false,
    tocErrorMessage: String? = null,
    onRefreshToc: (() -> Unit)? = null,
    onSwitchSource: (() -> Unit)? = null,
    onReSplitChapters: (() -> Unit)? = null,
    onSelectChapter: (Int) -> Unit,
    onDismiss: () -> Unit,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec = rememberScreenShapeSpec()
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val latestInvert by rememberUpdatedState(invertCrownDirection)
    val latestSpeed by rememberUpdatedState(crownScrollSpeed)

    var searchQuery by remember { mutableStateOf("") }
    var reverseOrder by remember { mutableStateOf(false) }

    val displayedChapters = remember(chapters, searchQuery, reverseOrder) {
        ChapterPickerHelper.filterAndSortChapters(
            chapters = chapters,
            rawQuery = searchQuery,
            reverseOrder = reverseOrder
        )
    }
    val directJumpIndex = remember(searchQuery, chapters.size) {
        ChapterPickerHelper.parseDirectChapterIndex(searchQuery, chapters.size)
    }
    val directJumpChapter = remember(directJumpIndex, chapters) {
        directJumpIndex?.let { idx -> chapters.firstOrNull { it.chapterIndex == idx } ?: chapters.getOrNull(idx) }
    }

    // Center initial viewport cleanly on the currently active chapter
    LaunchedEffect(chapters.size, currentChapterIndex) {
        if (chapters.isNotEmpty() && searchQuery.isBlank()) {
            val pos = ChapterPickerHelper.findDisplayPosition(displayedChapters, currentChapterIndex)
            listState.scrollToItem(pos)
        }
    }

    LaunchedEffect(listState) {
        CrownEventBus.collectCoalescedScrollDeltas(
            transform = { raw ->
                (if (latestInvert) -raw.deltaPixels else raw.deltaPixels) * latestSpeed
            },
            onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
        )
    }

    fun scrollToChapterIndex(targetIdx: Int) {
        val pos = ChapterPickerHelper.findDisplayPosition(displayedChapters, targetIdx)
        scope.launch { listState.scrollToItem(pos) }
    }

    fun stepVisibleViewport(delta: Int) {
        if (displayedChapters.isEmpty()) return
        val firstVis = listState.firstVisibleItemIndex.coerceIn(0, displayedChapters.lastIndex)
        val curChIdx = displayedChapters[firstVis].chapterIndex
        val nextChIdx = ChapterPickerHelper.computeSteppedChapterIndex(
            currentIndex = curChIdx,
            delta = if (reverseOrder) -delta else delta,
            totalChapters = chapters.size
        )
        scrollToChapterIndex(nextChIdx)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerTopDp + 4.dp,
                bottom = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerBottomDp
            )
    ) {
        // Header row safely contracted inside round dial top chord
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.listHeaderInsetDp)
                .padding(bottom = 5.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "选章 (${chapters.size}章)",
                color = WatchPalette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (isLocalBook && onReSplitChapters != null) {
                    CompactActionPill(text = "重分章", onClick = onReSplitChapters)
                } else if (!isLocalBook && onRefreshToc != null) {
                    CompactActionPill(text = "刷新", onClick = onRefreshToc)
                }
                CompactActionPill(text = "返回", onClick = onDismiss)
            }
        }

        // Search / Direct chapter-number jump input (works identically for online & local books)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(TocSearchShape)
                .background(WatchPalette.SurfaceDark)
                .border(0.75.dp, WatchPalette.BevelBorderFlat, TocSearchShape)
                .padding(horizontal = 8.dp, vertical = 5.5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (searchQuery.isEmpty()) {
                    Text(
                        text = "搜章名或输章号直跳（如 100）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.5.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(
                        onGo = {
                            keyboardController?.hide()
                            directJumpChapter?.let { onSelectChapter(it.chapterIndex) }
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (searchQuery.isNotEmpty()) {
                Text(
                    text = "清空",
                    color = WatchPalette.AccentBlue,
                    fontSize = 9.5.sp,
                    modifier = Modifier
                        .watchTactilePress { searchQuery = "" }
                        .padding(start = 6.dp)
                )
            }
        }

        // Instant 1-tap direct jump pill whenever user typed a chapter number
        if (directJumpChapter != null) {
            Spacer(modifier = Modifier.height(4.dp))
            CompactActionPill(
                text = "直跳第 ${directJumpChapter.chapterIndex + 1} 章：${directJumpChapter.title}",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    keyboardController?.hide()
                    onSelectChapter(directJumpChapter.chapterIndex)
                }
            )
        }

        // Quick-jump toolbar (zero typing needed on tiny watch screens!)
        if (chapters.size > 1) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TocMiniChip(
                    text = "首章",
                    modifier = Modifier.weight(1f),
                    onClick = { scrollToChapterIndex(0) }
                )
                TocMiniChip(
                    text = "当前",
                    accent = true,
                    modifier = Modifier.weight(1f),
                    onClick = { scrollToChapterIndex(currentChapterIndex) }
                )
                TocMiniChip(
                    text = "50%",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        scrollToChapterIndex(
                            ChapterPickerHelper.computePercentChapterIndex(0.5f, chapters.size)
                        )
                    }
                )
                TocMiniChip(
                    text = "末章",
                    modifier = Modifier.weight(1f),
                    onClick = { scrollToChapterIndex(chapters.lastIndex) }
                )
                TocMiniChip(
                    text = if (reverseOrder) "倒序" else "正序",
                    accent = reverseOrder,
                    modifier = Modifier.weight(1.1f),
                    onClick = { reverseOrder = !reverseOrder }
                )
            }
            if (chapters.size >= 25 && searchQuery.isBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    if (chapters.size >= 120) {
                        TocMiniChip(text = "-100", modifier = Modifier.weight(1f)) { stepVisibleViewport(-100) }
                    }
                    TocMiniChip(text = "-10", modifier = Modifier.weight(1f)) { stepVisibleViewport(-10) }
                    TocMiniChip(text = "+10", modifier = Modifier.weight(1f)) { stepVisibleViewport(10) }
                    if (chapters.size >= 120) {
                        TocMiniChip(text = "+100", modifier = Modifier.weight(1f)) { stepVisibleViewport(100) }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        val displayState = ChapterPickerHelper.resolveTocDisplayState(
            totalChapters = chapters.size,
            displayedCount = displayedChapters.size,
            isLoadingToc = isLoadingToc,
            tocErrorMessage = tocErrorMessage,
            rawQuery = searchQuery
        )

        if (displayState != TocDisplayState.CONTENT) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when (displayState) {
                    TocDisplayState.LOADING -> {
                        Text(
                            text = if (isLocalBook) "正在解析本地章节目录..." else "正在加载在线章节目录...",
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.5.sp
                        )
                    }

                    TocDisplayState.ERROR, TocDisplayState.EMPTY_BOOK_TOC -> {
                        val isErr = displayState == TocDisplayState.ERROR
                        val msg = tocErrorMessage?.takeIf { it.isNotBlank() } ?: if (isLocalBook) {
                            "当前本地书籍暂未解析到章节，可尝试重新智能分章"
                        } else {
                            "当前书源暂未解析到章节目录，可尝试刷新目录或换源"
                        }
                        Text(
                            text = msg,
                            color = if (isErr) WatchPalette.DangerRed else WatchPalette.AccentAmber,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (isLocalBook) {
                            if (onReSplitChapters != null) {
                                CompactActionPill(
                                    text = "重新智能分章",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onReSplitChapters
                                )
                                Spacer(modifier = Modifier.height(5.dp))
                            }
                        } else {
                            if (onRefreshToc != null) {
                                CompactActionPill(
                                    text = "重新刷新在线目录",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onRefreshToc
                                )
                                Spacer(modifier = Modifier.height(5.dp))
                            }
                            if (onSwitchSource != null) {
                                CompactActionPill(
                                    text = "在线换源",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onSwitchSource
                                )
                                Spacer(modifier = Modifier.height(5.dp))
                            }
                        }
                        CompactActionPill(
                            text = "返回阅读",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onDismiss
                        )
                    }

                    TocDisplayState.EMPTY_SEARCH_RESULT -> {
                        Text(
                            text = "未找到匹配「$searchQuery」的章节",
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.sp
                        )
                        Spacer(modifier = Modifier.height(7.dp))
                        CompactActionPill(
                            text = "清空搜索条件",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { searchQuery = "" }
                        )
                    }

                    TocDisplayState.CONTENT -> Unit
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.5.dp)
            ) {
                items(
                    items = displayedChapters,
                    key = { it.chapterIndex },
                    contentType = { "toc_row" }
                ) { chapter ->
                    val isCurrent = chapter.chapterIndex == currentChapterIndex
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .watchTactilePress {
                                keyboardController?.hide()
                                onSelectChapter(chapter.chapterIndex)
                            }
                            .clip(TocRowShape)
                            .background(
                                if (isCurrent) WatchPalette.AccentBlue.copy(alpha = 0.22f)
                                else WatchPalette.CardSurfaceFlat
                            )
                            .border(
                                width = 0.7.dp,
                                color = if (isCurrent) WatchPalette.AccentBlue.copy(alpha = 0.55f) else WatchPalette.BevelBorderFlat,
                                shape = TocRowShape
                            )
                            .padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${chapter.chapterIndex + 1}. ",
                            color = if (isCurrent) WatchPalette.AccentBlue else WatchPalette.TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = chapter.title,
                            color = if (isCurrent) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (isCurrent) {
                            Text(
                                text = "当前",
                                color = WatchPalette.AccentBlue,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TocMiniChip(
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .watchTactilePress(onClick = onClick)
            .clip(TocChipShape)
            .background(if (accent) WatchPalette.AccentBlue.copy(alpha = 0.22f) else WatchPalette.SurfaceDark)
            .border(
                0.7.dp,
                if (accent) WatchPalette.AccentBlue.copy(alpha = 0.55f) else WatchPalette.BevelBorderFlat,
                TocChipShape
            )
            .padding(vertical = 4.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (accent) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
fun ReaderSettingsOverlay(
    settings: ReaderSettings,
    onUpdateFontSize: (Float) -> Unit,
    onUpdateLineHeight: (Float) -> Unit,
    onUpdatePadding: (Float) -> Unit,
    onUpdateCrownMode: (CrownMode) -> Unit,
    onUpdateCrownThreshold: (Float) -> Unit,
    onUpdateCrownSpeed: (Float) -> Unit,
    onUpdateInvertDirection: (Boolean) -> Unit,
    onUpdateHaptics: (Boolean) -> Unit,
    onUpdateKeepScreenOn: (Boolean) -> Unit,
    onUpdateTextBrightness: (Int) -> Unit,
    onOpenScrollSensitivity: () -> Unit,
    onOpenCalibration: () -> Unit,
    onDismiss: () -> Unit
) {
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scrollState = rememberScrollState()
    val latestSettings by rememberUpdatedState(settings)

    LaunchedEffect(scrollState) {
        CrownEventBus.collectCoalescedScrollDeltas(
            transform = { raw ->
                latestSettings.applyCrownDirection(raw.deltaPixels) * latestSettings.crownScrollSpeed
            },
            onFrameDelta = { delta -> scrollState.dispatchRawDelta(delta) }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .verticalScroll(scrollState)
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.listHeaderInsetDp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "排版与表冠设置",
                color = WatchPalette.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            CompactActionPill(text = "完成", onClick = onDismiss)
        }

        StepperRow(
            label = "字号",
            valueText = "${settings.fontSizeSp.toInt()}sp",
            onMinus = { onUpdateFontSize(settings.fontSizeSp - 1f) },
            onPlus = { onUpdateFontSize(settings.fontSizeSp + 1f) }
        )

        StepperRow(
            label = "行距",
            valueText = String.format(Locale.US, "%.2fx", settings.lineHeightMultiplier),
            onMinus = { onUpdateLineHeight(settings.lineHeightMultiplier - 0.1f) },
            onPlus = { onUpdateLineHeight(settings.lineHeightMultiplier + 0.1f) }
        )

        StepperRow(
            label = "边距",
            valueText = "${settings.extraPaddingDp.toInt()}dp",
            onMinus = { onUpdatePadding(settings.extraPaddingDp - 2f) },
            onPlus = { onUpdatePadding(settings.extraPaddingDp + 2f) }
        )

        Text(
            text = "OLED 护眼文字亮度（越暗越省电）",
            color = WatchPalette.TextSecondary,
            fontSize = 11.sp
        )
        listOf(0 to "夜间暗灰（最省电）", 1 to "柔和护眼（默认）", 2 to "户外高亮").forEach { (lvl, label) ->
            CompactActionPill(
                text = label,
                accent = settings.textBrightnessLevel == lvl,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onUpdateTextBrightness(lvl) }
            )
        }

        Text(
            text = "表冠模式（翻页模式同时支持左右滑动翻页）",
            color = WatchPalette.TextSecondary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
        CompactActionPill(
            text = "角度翻页模式",
            accent = settings.crownMode == CrownMode.PAGE_TURN,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onUpdateCrownMode(CrownMode.PAGE_TURN) }
        )
        CompactActionPill(
            text = "滚动看书模式",
            accent = settings.crownMode == CrownMode.SCROLL,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onUpdateCrownMode(CrownMode.SCROLL) }
        )

        CompactActionPill(
            text = if (settings.invertCrownDirection) {
                "反转表冠方向：开（滚筒反向）"
            } else {
                "反转表冠方向：关（正向顺手）"
            },
            accent = settings.invertCrownDirection,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onUpdateInvertDirection(!settings.invertCrownDirection) }
        )

        // Scroll sensitivity dedicated entry + quick stepper (1..40, independent of page-turn threshold)
        StepperRow(
            label = "滚动灵敏度",
            valueText = "${settings.crownScrollSpeed.toInt()}",
            minusLabel = "-2",
            plusLabel = "+2",
            onMinus = { onUpdateCrownSpeed(settings.crownScrollSpeed - 2f) },
            onPlus = { onUpdateCrownSpeed(settings.crownScrollSpeed + 2f) }
        )
        CompactActionPill(
            text = "进入独立「滚动灵敏度」试滑调节",
            accent = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenScrollSensitivity
        )

        StepperRow(
            label = "翻页角度阈值",
            valueText = "${settings.crownPageThreshold.toInt()}",
            minusLabel = "-10",
            plusLabel = "+10",
            onMinus = { onUpdateCrownThreshold(settings.crownPageThreshold - 10f) },
            onPlus = { onUpdateCrownThreshold(settings.crownPageThreshold + 10f) }
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CrownThresholdPreset.entries.forEach { preset ->
                CompactActionPill(
                    text = "${preset.thresholdPixels.toInt()}",
                    accent = kotlin.math.abs(settings.crownPageThreshold - preset.thresholdPixels) < 8f,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdateCrownThreshold(preset.thresholdPixels) }
                )
            }
        }
        CompactActionPill(
            text = "进入表冠翻页角度校准",
            modifier = Modifier.fillMaxWidth(),
            onClick = onOpenCalibration
        )

        CompactActionPill(
            text = if (settings.crownHapticsEnabled) "震动反馈（翻页/按键）：已开启" else "震动反馈（翻页/按键）：已关闭",
            accent = settings.crownHapticsEnabled,
            hapticFeedback = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onUpdateHaptics(!settings.crownHapticsEnabled) }
        )
        CompactActionPill(
            text = if (settings.keepScreenOn) "阅读屏幕常亮：已开启" else "阅读屏幕常亮：已关闭",
            accent = settings.keepScreenOn,
            modifier = Modifier.fillMaxWidth(),
            onClick = { onUpdateKeepScreenOn(!settings.keepScreenOn) }
        )

        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun StepperRow(
    label: String,
    valueText: String,
    minusLabel: String = "－",
    plusLabel: String = "＋",
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(WatchPalette.SurfaceDark)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$label $valueText",
            color = WatchPalette.TextPrimary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            CompactActionPill(text = minusLabel, onClick = onMinus)
            CompactActionPill(text = plusLabel, onClick = onPlus)
        }
    }
}

/**
 * Dedicated Scroll Sensitivity screen with a live crown-driven preview viewport.
 * Lets the user spin the crown right here and dial in exact scrolling speed (1..40)
 * without affecting their calibrated page-turn angle threshold.
 */
@Composable
fun ScrollSensitivityOverlay(
    settings: ReaderSettings,
    onUpdateScrollSpeed: (Float) -> Unit,
    onToggleInvertDirection: () -> Unit,
    onDismiss: () -> Unit
) {
    val shapeSpec = rememberScreenShapeSpec(settings)
    val previewScroll = rememberScrollState()
    val latestSettings by rememberUpdatedState(settings)

    // Crown directly drives the live preview box so user feels speed changes immediately
    LaunchedEffect(previewScroll) {
        CrownEventBus.collectCoalescedScrollDeltas(
            transform = { raw ->
                val s = latestSettings
                s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed
            },
            onFrameDelta = { delta -> previewScroll.dispatchRawDelta(delta) }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerTopDp + 4.dp,
                bottom = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerBottomDp + 4.dp
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.listHeaderInsetDp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "滚动灵敏度：${settings.crownScrollSpeed.toInt()}",
                color = WatchPalette.AccentBlue,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            CompactActionPill(text = "完成", accent = true, onClick = onDismiss)
        }

        // Live crown-driven test box
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(WatchPalette.SurfaceDark)
                .padding(horizontal = 9.dp, vertical = 7.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(previewScroll)
            ) {
                Text(
                    text = "【实时试滑区】现在直接拧动表冠试试滚动速度！\n\n" +
                        "1. 此设置仅调整「滚动看书」的滑动灵敏度，不会改动你已经调好的角度翻页阈值。\n\n" +
                        "2. 数值越大，拧动同样角度时文字滚得越快（范围 1 ~ 40）。\n\n" +
                        "3. 建议边拧表冠边点下方 -2 / +2 或快捷档位，直到滚动跟手、眼睛不累为止。\n\n" +
                        "4. 如果觉得滚屏方向相反，可点左下角「方向」一键切换。\n\n" +
                        "5. 继续向下滚动测试段落阅读手感……清晨的微风拂过湖面，文字在表盘上平稳滑过，清晰而安静。\n\n" +
                        "6. 已到达试滑区底部，向上拧表冠可测试回滚手感。",
                    color = WatchPalette.TextReader,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
        }

        // Quick preset row (4 / 8 / 14 / 22 / 32)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CrownSpeedPreset.entries.forEach { preset ->
                CompactActionPill(
                    text = preset.label,
                    accent = kotlin.math.abs(settings.crownScrollSpeed - preset.speed) < 1.5f,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdateScrollSpeed(preset.speed) }
                )
            }
        }

        // Fine adjustment + direction switch
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactActionPill(
                text = if (settings.invertCrownDirection) "方向:反" else "方向:正",
                modifier = Modifier.weight(1.2f),
                onClick = onToggleInvertDirection
            )
            CompactActionPill(
                text = "-2",
                modifier = Modifier.weight(1f),
                onClick = { onUpdateScrollSpeed(settings.crownScrollSpeed - 2f) }
            )
            CompactActionPill(
                text = "+2",
                modifier = Modifier.weight(1f),
                onClick = { onUpdateScrollSpeed(settings.crownScrollSpeed + 2f) }
            )
            CompactActionPill(
                text = "+5",
                modifier = Modifier.weight(1f),
                onClick = { onUpdateScrollSpeed(settings.crownScrollSpeed + 5f) }
            )
        }
    }
}

@Composable
fun ReaderSwitchSourceOverlay(
    bookTitle: String,
    isSearching: Boolean,
    candidates: List<OnlineBookResult>,
    invertCrownDirection: Boolean,
    crownScrollSpeed: Float,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec = rememberScreenShapeSpec(),
    onSelectCandidate: (OnlineBookResult) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState()
    val latestInvert by rememberUpdatedState(invertCrownDirection)
    val latestSpeed by rememberUpdatedState(crownScrollSpeed)

    LaunchedEffect(listState) {
        CrownEventBus.collectCoalescedScrollDeltas(
            transform = { raw ->
                (if (latestInvert) -raw.deltaPixels else raw.deltaPixels) * latestSpeed.coerceIn(4f, 24f)
            },
            onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerTopDp + 4.dp,
                bottom = if (shapeSpec.isRound) shapeSpec.listVerticalEdgeDp else shapeSpec.readerBottomDp
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shapeSpec.listHeaderInsetDp)
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "换源：$bookTitle",
                color = WatchPalette.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            CompactActionPill(text = "返回", onClick = onDismiss)
        }

        when {
            isSearching -> {
                Text(
                    text = "正在从已启用书源检索候选...",
                    color = WatchPalette.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
            candidates.isEmpty() -> {
                Text(
                    text = "暂未搜到其他匹配书源，请先通过 Wi-Fi 助手导入更多书源。",
                    color = WatchPalette.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    modifier = Modifier.padding(vertical = 10.dp)
                )
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(candidates, key = { "${it.sourceId}_${it.bookUrl}" }) { item ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .watchTactilePress { onSelectCandidate(item) }
                                .clip(RoundedCornerShape(10.dp))
                                .background(WatchPalette.SurfaceDark)
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = item.sourceName,
                                color = WatchPalette.AccentBlue,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${item.title} · ${item.author}",
                                color = WatchPalette.TextPrimary,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (item.lastChapter.isNotBlank()) {
                                Text(
                                    text = item.lastChapter,
                                    color = WatchPalette.TextSecondary,
                                    fontSize = 11.sp,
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
