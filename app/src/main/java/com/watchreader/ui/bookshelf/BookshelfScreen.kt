package com.watchreader.ui.bookshelf

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.Text
import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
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
    onOpenOnlineSearch: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onBack: () -> Unit
) {
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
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
            CrownEventBus.events.collect { event ->
                if (latestPendingManage == null) {
                    val directed = latestSettings.applyCrownDirection(event.deltaPixels)
                    listState.dispatchRawDelta(directed * latestSettings.crownScrollSpeed)
                }
            }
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
                    modifier = Modifier.fillMaxWidth(),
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
                        .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(12.dp))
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

            // Filter & Sort capsules
            item(key = "shelf_filters") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ShelfFilter.entries.forEach { f ->
                        val active = filter == f
                        CompactActionPill(
                            text = f.label,
                            accent = active,
                            horizontalPadding = 3.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { filter = f }
                        )
                    }
                    CompactActionPill(
                        text = if (sortMode == ShelfSort.RECENT) "最近" else "A-Z",
                        horizontalPadding = 3.dp,
                        onClick = {
                            sortMode = if (sortMode == ShelfSort.RECENT) ShelfSort.TITLE else ShelfSort.RECENT
                        }
                    )
                }
            }

            // Quick import row
            item(key = "shelf_quick_actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    CompactActionPill(
                        text = "扫导入",
                        horizontalPadding = 4.dp,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                val count = bookRepository.scanAndImportLocalBooks()
                                statusBanner = if (count > 0) "已导入 $count 本新书" else "暂未发现新书籍"
                            }
                        }
                    )
                    CompactActionPill(
                        text = "找本地",
                        horizontalPadding = 4.dp,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenLocalFiles
                    )
                    CompactActionPill(
                        text = "找在线",
                        accent = true,
                        horizontalPadding = 4.dp,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenOnlineSearch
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
                items(items = filteredBooks, key = { it.id }) { book ->
                    BookItemCard(
                        book = book,
                        onClick = { onOpenBook(book.id) },
                        onLongClick = { pendingManageBook = book }
                    )
                }
            }

            item(key = "shelf_tip") {
                Text(
                    text = "提示：长按任意书籍可智能重新分章或移出书架",
                    color = WatchPalette.TextSecondary,
                    fontSize = 10.sp
                )
            }
        }

        // Long-press book management modal
        val targetBook = pendingManageBook
        if (targetBook != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.92f))
                    .padding(horizontal = shapeSpec.listHorizontalDp + 4.dp),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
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
                    if (!targetBook.isOnlineBook) {
                        CompactActionPill(
                            text = "智能重新分章（修复乱序目录）",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    runCatching { bookRepository.reSplitLocalBook(targetBook.id) }
                                        .onSuccess { c -> statusBanner = "《${targetBook.title}》重分章完成（共 $c 章）" }
                                        .onFailure { e -> statusBanner = "重分章失败：${e.message}" }
                                    pendingManageBook = null
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CompactActionPill(
                            text = "移出书架",
                            danger = true,
                            modifier = Modifier.weight(1f),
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
                                text = "连文件删",
                                danger = true,
                                modifier = Modifier.weight(1f),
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookItemCard(
    book: BookEntity,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.97f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "book_card_scale"
    )
    val shape = RoundedCornerShape(14.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(WatchPalette.CardSurfaceBrush)
            .border(0.8.dp, WatchPalette.BevelBorderBrush, shape)
            .combinedClickable(
                interactionSource = interactionSource,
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
    horizontalPadding: androidx.compose.ui.unit.Dp = 6.dp,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "pill_scale"
    )

    val bgBrush = when {
        danger -> WatchPalette.DangerPillBrush
        accent -> WatchPalette.AccentPillBrush
        else -> WatchPalette.NeutralPillBrush
    }
    val textColor = when {
        danger || accent -> Color.White
        else -> WatchPalette.TextPrimary
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(SharedPillShape)
            .background(bgBrush)
            .border(0.8.dp, WatchPalette.BevelBorderBrush, SharedPillShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
