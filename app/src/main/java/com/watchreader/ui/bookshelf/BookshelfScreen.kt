package com.watchreader.ui.bookshelf

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.ui.components.watchTactileScale
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

private enum class ShelfFilter(val label: String) {
    ALL("全部"),
    LOCAL("本地"),
    ONLINE("在线")
}

private enum class ShelfSort(val label: String) {
    RECENT("最近"),
    TITLE("书名")
}

/**
 * Dedicated full-screen Bookshelf page (v2.0.0 #8):
 * Supports searching all saved books (both local & online) by title/author/format,
 * origin filtering, sorting, fast local scan import, and long-press management (re-split / remove).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BookshelfScreen(
    bookRepository: BookRepository,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onOpenBookToc: (Long) -> Unit = onOpenBook,
    onOpenOnlineSearch: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenCacheQueue: () -> Unit,
    onBack: () -> Unit
) {
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val cacheQueueSnapshot by OnlineCacheQueueManager.snapshotFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ShelfFilter.ALL) }
    var sortMode by remember { mutableStateOf(ShelfSort.RECENT) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var pendingManageBook by remember { mutableStateOf<BookEntity?>(null) }
    val latestPendingManage by rememberUpdatedState(pendingManageBook)

    val filteredBooks = remember(books, searchQuery, filter, sortMode) {
        val q = searchQuery.trim().lowercase()
        val list = books.filter { book ->
            val matchFilter = when (filter) {
                ShelfFilter.ALL -> true
                ShelfFilter.LOCAL -> !book.isOnlineBook
                ShelfFilter.ONLINE -> book.isOnlineBook
            }
            if (!matchFilter) return@filter false
            if (q.isEmpty()) return@filter true
            book.title.lowercase().contains(q) ||
                book.author.lowercase().contains(q) ||
                book.format.lowercase().contains(q) ||
                book.lastChapterTitle.lowercase().contains(q)
        }
        when (sortMode) {
            ShelfSort.RECENT -> list
            ShelfSort.TITLE -> list.sortedBy { it.title.lowercase() }
        }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    if (latestPendingManage != null) 0f
                    else latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta ->
                    listState.dispatchRawDelta(delta)
                }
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
            item(key = "shelf_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "我的书架 (${filteredBooks.size})",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "主页", onClick = onBack)
                }
            }

            // Built-in bookshelf search bar (searches local + online books)
            item(key = "shelf_search") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.SurfaceDark)
                        .border(0.8.dp, WatchPalette.BevelBorderFlat, RoundedCornerShape(12.dp))
                        .padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "搜书架（书名/作者，含在线）",
                                color = WatchPalette.TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = WatchPalette.TextPrimary,
                                fontSize = 12.sp
                            ),
                            cursorBrush = SolidColor(WatchPalette.AccentBlue),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = { keyboardController?.hide() }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        Text(
                            text = "清空",
                            color = WatchPalette.AccentBlue,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clickable { searchQuery = "" }
                                .padding(start = 6.dp)
                        )
                    }
                }
            }

            // Filter, Sort & Quick Actions stacked full-width vertically so every label is 100% readable
            item(key = "shelf_filters") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CompactActionPill(
                        text = "分类筛选：${filter.label}（点此切换）",
                        accent = filter != ShelfFilter.ALL,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val entries = ShelfFilter.entries
                            filter = entries[(entries.indexOf(filter) + 1) % entries.size]
                        }
                    )
                    CompactActionPill(
                        text = "排序方式：${if (sortMode == ShelfSort.RECENT) "最近阅读" else "按书名 A-Z"}（点此切换）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            sortMode = if (sortMode == ShelfSort.RECENT) ShelfSort.TITLE else ShelfSort.RECENT
                        }
                    )
                }
            }

            item(key = "shelf_quick_actions") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CompactActionPill(
                        text = "扫描导入本地书籍",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val count = bookRepository.scanAndImportLocalBooks()
                                statusBanner = if (count > 0) "已导入 $count 本新书" else "暂未发现新书籍"
                            }
                        }
                    )
                    CompactActionPill(
                        text = "浏览本地文件夹",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenLocalFiles
                    )
                    CompactActionPill(
                        text = "去线上搜书",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenOnlineSearch
                    )
                    CompactActionPill(
                        text = if (cacheQueueSnapshot.activeCount > 0) {
                            "在线缓存队列（进行中 ${cacheQueueSnapshot.activeCount} 本）›"
                        } else if (cacheQueueSnapshot.pausedCount > 0) {
                            "在线缓存队列（${cacheQueueSnapshot.pausedCount} 本待续传）›"
                        } else {
                            "在线缓存队列与自动预读 ›"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenCacheQueue
                    )
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                item(key = "shelf_banner") {
                    Text(
                        text = statusBanner.orEmpty(),
                        color = WatchPalette.AccentGreen,
                        fontSize = 11.sp
                    )
                }
            }

            if (filteredBooks.isEmpty()) {
                item(key = "shelf_empty") {
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (searchQuery.isNotBlank()) {
                                "书架中未找到包含「$searchQuery」的书籍"
                            } else {
                                "当前分类暂无书籍，可通过线上搜书直接入架，或通过 Wi-Fi / 本地文件导入。"
                            },
                            color = WatchPalette.TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            } else {
                items(
                    items = filteredBooks,
                    key = { it.id },
                    contentType = { "book_card" }
                ) { book ->
                    BookItemCard(
                        book = book,
                        onClick = { onOpenBook(book.id) },
                        onOpenTocClick = { onOpenBookToc(book.id) },
                        onLongClick = { pendingManageBook = book },
                        onManageClick = { pendingManageBook = book }
                    )
                }
            }

            item(key = "shelf_tip") {
                Text(
                    text = "提示：点击书籍内「管理/重分章」或长按书籍可再次分章与移出书架",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.sp
                )
            }
        }

        // Long-press book management modal (safe inscribed-circle inset + scrollable for 466x466 round dials)
        val targetBook = pendingManageBook
        if (targetBook != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.92f))
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                WatchOverlayEntrance(entranceKey = targetBook.id) {
                    IosTactileCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = targetBook.title,
                            color = WatchPalette.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "${targetBook.author} · ${if (targetBook.isOnlineBook) "在线书籍" else targetBook.format}",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        CompactActionPill(
                            text = "自由选择想看章节（${targetBook.totalChapters.coerceAtLeast(1)}章）›",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val id = targetBook.id
                                pendingManageBook = null
                                onOpenBookToc(id)
                            }
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        if (targetBook.isOnlineBook) {
                            CompactActionPill(
                                text = "整本加入后台缓存队列（断点续传）",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        OnlineCacheQueueManager.enqueueFullBook(targetBook.id)
                                            .onSuccess {
                                                statusBanner = "《${targetBook.title}》整本已加入后台缓存队列"
                                            }
                                            .onFailure { e ->
                                                statusBanner = "加入队列失败：${e.message}"
                                            }
                                        pendingManageBook = null
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.height(5.dp))
                        }
                        CompactActionPill(
                            text = if (targetBook.isOnlineBook) "再次分章 / 刷新目录（保留进度）" else "智能再次分章节（保留原书与进度）",
                            accent = !targetBook.isOnlineBook,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    runCatching { bookRepository.reSplitBookChapters(targetBook.id) }
                                        .onSuccess { res ->
                                            statusBanner = "《${targetBook.title}》再次分章完成：共 ${res.totalChapters} 章（已定位第 ${res.preservedChapterIndex + 1} 章）"
                                        }
                                        .onFailure { e -> statusBanner = "再次分章失败：${e.message}" }
                                    pendingManageBook = null
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            CompactActionPill(
                                text = "仅移出书架（保留文件）",
                                danger = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        bookRepository.deleteBook(targetBook, deleteSourceFile = false)
                                        statusBanner = "已移出《${targetBook.title}》"
                                        pendingManageBook = null
                                    }
                                }
                            )
                            if (!targetBook.isOnlineBook) {
                                CompactActionPill(
                                    text = "删除书籍及本地源文件",
                                    danger = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            bookRepository.deleteBook(targetBook, deleteSourceFile = true)
                                            statusBanner = "已删除《${targetBook.title}》及源文件"
                                            pendingManageBook = null
                                        }
                                    }
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        CompactActionPill(
                            text = "取消",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { pendingManageBook = null }
                        )
                    }
                }
            }
        }
    }
}

private val BookCardShape = RoundedCornerShape(14.dp)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookItemCard(
    book: BookEntity,
    onClick: () -> Unit,
    onOpenTocClick: () -> Unit,
    onLongClick: () -> Unit,
    onManageClick: () -> Unit
) {
    val cardInteractionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .watchTactileScale(interactionSource = cardInteractionSource, enabled = true)
            .clip(BookCardShape)
            .background(WatchPalette.CardSurfaceFlat)
            .border(0.8.dp, WatchPalette.BevelBorderFlat, BookCardShape)
            .combinedClickable(
                interactionSource = cardInteractionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(horizontal = 11.dp, vertical = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = book.title,
                color = WatchPalette.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        if (book.isOnlineBook) WatchPalette.AccentGreen.copy(alpha = 0.22f)
                        else WatchPalette.AccentBlue.copy(alpha = 0.22f)
                    )
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = if (book.isOnlineBook) "在线" else book.format,
                    color = if (book.isOnlineBook) WatchPalette.AccentGreen else WatchPalette.AccentBlue,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(3.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = book.author.ifBlank { "未知作者" },
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${book.currentChapterIndex + 1}/${book.totalChapters.coerceAtLeast(1)}章 · ${book.progressPercent}%",
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp
            )
        }
        Spacer(modifier = Modifier.height(5.dp))
        IosProgressBar(
            progress = book.progressPercent / 100f,
            color = if (book.isOnlineBook) WatchPalette.AccentGreen else WatchPalette.AccentBlue
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactActionPill(
                text = "选章节",
                accent = true,
                modifier = Modifier.weight(1f),
                onClick = onOpenTocClick
            )
            CompactActionPill(
                text = "管理/分章",
                modifier = Modifier.weight(1f),
                onClick = onManageClick
            )
        }
    }
}

private val SharedPillShape = RoundedCornerShape(18.dp)

/**
 * Shared iOS-inspired tactile pill button used across all WatchReader screens.
 */
@Composable
fun CompactActionPill(
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    danger: Boolean = false,
    hapticFeedback: Boolean = true,
    onClick: () -> Unit
) {
    val textColor = when {
        danger || accent -> Color.White
        else -> WatchPalette.TextPrimary
    }
    // Zero-shader solid OLED pill across all tiers: keeps scrolling lists & buttons locked at 60fps
    val flatColor = when {
        danger -> WatchPalette.DangerPillFlat
        accent -> WatchPalette.AccentPillFlat
        else -> WatchPalette.NeutralPillFlat
    }
    Box(
        modifier = modifier
            .watchTactilePress(hapticFeedback = hapticFeedback, onClick = onClick)
            .clip(SharedPillShape)
            .background(flatColor)
            .border(0.8.dp, WatchPalette.BevelBorderFlat, SharedPillShape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
