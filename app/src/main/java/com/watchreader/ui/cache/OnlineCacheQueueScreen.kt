package com.watchreader.ui.cache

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.cache.CacheTaskStatus
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.cache.OnlineCacheTask
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosSectionHeader
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

/**
 * Dedicated visual management screen for the background online book cache queue:
 * - Real-time queue progress, pause/resume with chapter-level checkpoint recovery, priority reorder,
 *   and optional disk cache cleanup.
 * - Auto-preload next-chapter toggle and prefetch count configuration.
 * - One-tap enqueue of any online book currently on the bookshelf.
 */
@Composable
fun OnlineCacheQueueScreen(
    bookRepository: BookRepository,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onBack: () -> Unit
) {
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val queueSnapshot by OnlineCacheQueueManager.snapshotFlow.collectAsStateWithLifecycle()
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var statusNotice by remember { mutableStateOf<String?>(null) }

    val onlineBooks = remember(books) { books.filter { it.isOnlineBook } }
    val queuedBookIds = remember(queueSnapshot.tasks) { queueSnapshot.tasks.map { it.bookId }.toSet() }
    val unqueuedOnlineBooks = remember(onlineBooks, queuedBookIds) {
        onlineBooks.filterNot { it.id in queuedBookIds }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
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
                bottom = shapeSpec.listVerticalEdgeDp + 22.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "queue_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "在线缓存队列",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            // Queue live summary & global controls
            item(key = "queue_summary") {
                val running = queueSnapshot.runningTask
                val summaryGlow = when {
                    running != null -> WatchPalette.AccentBlue
                    queueSnapshot.pausedCount > 0 -> WatchPalette.AccentAmber
                    queueSnapshot.completedCount > 0 -> WatchPalette.AccentGreen
                    else -> null
                }
                IosTactileCard(accentGlow = summaryGlow, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = when {
                            running != null -> "后台缓存中：${running.bookTitle}"
                            queueSnapshot.activeCount > 0 -> "队列准备中（${queueSnapshot.activeCount} 本待缓存）"
                            queueSnapshot.pausedCount > 0 -> "已暂停 ${queueSnapshot.pausedCount} 本（保留章节断点）"
                            queueSnapshot.tasks.isNotEmpty() -> "队列任务已全部结束"
                            else -> "当前队列空闲"
                        },
                        color = if (running != null) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "活动 ${queueSnapshot.activeCount} · 暂停 ${queueSnapshot.pausedCount} · 已完成 ${queueSnapshot.completedCount}（退页/杀进程均保留断点）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                    if (running != null) {
                        Spacer(modifier = Modifier.height(5.dp))
                        key(running.bookId) {
                            IosProgressBar(
                                progress = running.progressFraction,
                                color = WatchPalette.AccentBlue
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${running.cachedCount}/${running.totalTargetChapters}章 (${running.progressPercent}%) · ${running.currentChapterTitle}",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (queueSnapshot.tasks.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(7.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (queueSnapshot.activeCount > 0) {
                                CompactActionPill(
                                    text = "全部暂停（保留断点）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        OnlineCacheQueueManager.pauseAll()
                                        statusNotice = "已暂停全部队列任务，已缓存章节完整保留"
                                    }
                                )
                            }
                            if (queueSnapshot.tasks.any { it.canResume }) {
                                CompactActionPill(
                                    text = "全部继续断点续传",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        OnlineCacheQueueManager.resumeAll()
                                        statusNotice = "已恢复断点续传，自动跳过已缓存章节"
                                    }
                                )
                            }
                            if (queueSnapshot.completedCount > 0) {
                                CompactActionPill(
                                    text = "清理已完成记录（保留已缓存正文）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        OnlineCacheQueueManager.clearCompletedTasks()
                                        statusNotice = "已清理已完成列表项"
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Auto-preload next chapter card
            item(key = "auto_preload_card") {
                IosTactileCard(
                    accentGlow = if (settings.autoPreloadNextChapter) WatchPalette.AccentGreen else null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "阅读时自动预读下一章",
                        color = WatchPalette.TextPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val livePreload = queueSnapshot.preloadStatus?.statusText
                    Text(
                        text = buildString {
                            append("打开在线章节或翻到当前章后半段时，自动后台预读后 ")
                            append(settings.autoPreloadChapterCount)
                            append(" 章并预热内存，翻章零等待。")
                            if (!livePreload.isNullOrBlank()) {
                                append("\n最近预读状态：")
                                append(livePreload)
                            }
                        },
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    CompactActionPill(
                        text = if (settings.autoPreloadNextChapter) "自动预读：已开启 ✓" else "自动预读：已关闭（点此开启）",
                        accent = settings.autoPreloadNextChapter,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val next = !settings.autoPreloadNextChapter
                                readerPreferences.updateAutoPreloadNextChapter(next)
                                statusNotice = if (next) "已开启自动预读下一章" else "已关闭自动预读"
                            }
                        }
                    )
                    if (settings.autoPreloadNextChapter) {
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = "预读章数：当前后 ${settings.autoPreloadChapterCount} 章",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            listOf(1, 2, 3, 5).forEach { cnt ->
                                CompactActionPill(
                                    text = "${cnt}章",
                                    accent = settings.autoPreloadChapterCount == cnt,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            readerPreferences.updateAutoPreloadChapterCount(cnt)
                                            statusNotice = "已设置为自动预读后 $cnt 章"
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (!statusNotice.isNullOrBlank()) {
                item(key = "queue_notice") {
                    WatchOverlayEntrance(
                        entranceKey = statusNotice,
                        applyScale = false,
                        slideFromTop = false,
                        lowSpec = lowSpec
                    ) {
                        Text(
                            text = statusNotice.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }

            // Active & persisted queue items
            if (queueSnapshot.tasks.isNotEmpty()) {
                item(key = "tasks_header") {
                    IosSectionHeader(title = "缓存队列 (${queueSnapshot.tasks.size})")
                }
                items(items = queueSnapshot.tasks, key = { "task_${it.bookId}" }) { task ->
                    CacheTaskCard(
                        task = task,
                        isTop = queueSnapshot.tasks.firstOrNull()?.bookId == task.bookId,
                        onPause = {
                            OnlineCacheQueueManager.pauseTask(task.bookId)
                            statusNotice = "已暂停《${task.bookTitle}》"
                        },
                        onResume = {
                            OnlineCacheQueueManager.resumeTask(task.bookId)
                            statusNotice = "继续断点续传《${task.bookTitle}》"
                        },
                        onMoveToTop = {
                            OnlineCacheQueueManager.moveTaskToTop(task.bookId)
                            statusNotice = "已将《${task.bookTitle}》优先置顶"
                        },
                        onOpenBook = { onOpenBook(task.bookId) },
                        onRemoveKeepFiles = {
                            OnlineCacheQueueManager.removeTask(task.bookId, deleteCachedFiles = false)
                            statusNotice = "已移出队列（保留已缓存章节）"
                        },
                        onRemoveAndDeleteFiles = {
                            OnlineCacheQueueManager.removeTask(task.bookId, deleteCachedFiles = true)
                            statusNotice = "已移出并清理《${task.bookTitle}》缓存文件"
                        }
                    )
                }
            }

            // One-tap enqueue from bookshelf online books
            item(key = "shelf_online_header") {
                IosSectionHeader(
                    title = "书架在线书籍",
                    trailing = "${onlineBooks.size} 本"
                )
            }
            if (onlineBooks.isEmpty()) {
                item(key = "shelf_online_empty") {
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "书架暂无在线书籍。请先到「线上搜书」把书籍加入书架，即可一键整本加入后台缓存队列。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            } else if (unqueuedOnlineBooks.isEmpty()) {
                item(key = "shelf_online_all_queued") {
                    Text(
                        text = "书架内全部 ${onlineBooks.size} 本在线书均已在上方队列中。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp
                    )
                }
            } else {
                if (unqueuedOnlineBooks.size > 1) {
                    item(key = "enqueue_all_online") {
                        CompactActionPill(
                            text = "一键将剩余 ${unqueuedOnlineBooks.size} 本在线书全部整本入队",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    var added = 0
                                    for (b in unqueuedOnlineBooks) {
                                        if (OnlineCacheQueueManager.enqueueFullBook(b.id).isSuccess) {
                                            added++
                                        }
                                    }
                                    statusNotice = "已将 $added 本在线书整本加入后台缓存队列"
                                }
                            }
                        )
                    }
                }
                items(items = unqueuedOnlineBooks, key = { "shelf_book_${it.id}" }) { book ->
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = book.title,
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${book.author.ifBlank { "未知作者" }} · 共 ${book.totalChapters.coerceAtLeast(1)} 章 · 读至第 ${book.currentChapterIndex + 1} 章",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            CompactActionPill(
                                text = "整本加入后台缓存队列",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        OnlineCacheQueueManager.enqueueFullBook(book.id)
                                            .onSuccess {
                                                statusNotice = "《${book.title}》整本已加入缓存队列"
                                            }
                                            .onFailure { err ->
                                                statusNotice = "入队失败：${err.message}"
                                            }
                                    }
                                }
                            )
                            if (book.currentChapterIndex > 0) {
                                CompactActionPill(
                                    text = "仅缓存剩余章节（第 ${book.currentChapterIndex + 1} 章起）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            val end = (book.totalChapters - 1).coerceAtLeast(book.currentChapterIndex)
                                            OnlineCacheQueueManager.enqueueRange(
                                                bookId = book.id,
                                                startChapterIndex = book.currentChapterIndex,
                                                endChapterIndex = end
                                            ).onSuccess {
                                                statusNotice = "《${book.title}》剩余章节已加入队列"
                                            }.onFailure { err ->
                                                statusNotice = "入队失败：${err.message}"
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CacheTaskCard(
    task: OnlineCacheTask,
    isTop: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onMoveToTop: () -> Unit,
    onOpenBook: () -> Unit,
    onRemoveKeepFiles: () -> Unit,
    onRemoveAndDeleteFiles: () -> Unit
) {
    val statusColor = when (task.status) {
        CacheTaskStatus.RUNNING -> WatchPalette.AccentBlue
        CacheTaskStatus.QUEUED -> WatchPalette.AccentPurple
        CacheTaskStatus.PAUSED -> WatchPalette.AccentAmber
        CacheTaskStatus.COMPLETED -> WatchPalette.AccentGreen
        CacheTaskStatus.FAILED, CacheTaskStatus.STOPPED_PAYWALL -> WatchPalette.DangerRed
    }

    IosTactileCard(
        accentGlow = if (task.status == CacheTaskStatus.RUNNING) WatchPalette.AccentBlue else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = task.bookTitle,
                color = WatchPalette.TextPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(statusColor.copy(alpha = 0.22f))
                    .border(0.6.dp, statusColor.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = task.status.label,
                    color = statusColor,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "范围：第 ${task.startChapterIndex + 1}~${task.endChapterIndex + 1} 章 · 已缓存 ${task.cachedCount}/${task.totalTargetChapters} 章 (${task.progressPercent}%)",
            color = WatchPalette.TextSecondary,
            fontSize = 9.5.sp
        )
        Spacer(modifier = Modifier.height(4.dp))
        key(task.bookId) {
            IosProgressBar(progress = task.progressFraction, color = statusColor)
        }

        if (task.currentChapterTitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "当前：${task.currentChapterTitle}",
                color = WatchPalette.TextPrimary.copy(alpha = 0.85f),
                fontSize = 9.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!task.lastError.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = task.lastError,
                color = if (task.status == CacheTaskStatus.PAUSED) WatchPalette.AccentAmber else WatchPalette.DangerRed,
                fontSize = 9.5.sp,
                lineHeight = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(7.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (task.status) {
                CacheTaskStatus.RUNNING -> {
                    CompactActionPill(
                        text = "暂停缓存（保留断点）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPause
                    )
                }
                CacheTaskStatus.QUEUED -> {
                    if (!isTop) {
                        CompactActionPill(
                            text = "优先置顶缓存",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onMoveToTop
                        )
                    }
                    CompactActionPill(
                        text = "暂停排队",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPause
                    )
                }
                CacheTaskStatus.PAUSED, CacheTaskStatus.FAILED, CacheTaskStatus.STOPPED_PAYWALL -> {
                    CompactActionPill(
                        text = if (task.failedChapterIndices.isNotEmpty()) {
                            "断点续传并补漏 (${task.failedChapterIndices.size} 章失败)"
                        } else {
                            "从第 ${task.nextChapterIndex + 1} 章断点续传"
                        },
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onResume
                    )
                }
                CacheTaskStatus.COMPLETED -> Unit
            }

            CompactActionPill(
                text = "打开阅读",
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenBook
            )
            CompactActionPill(
                text = "移出队列（保留已缓存章节）",
                modifier = Modifier.fillMaxWidth(),
                onClick = onRemoveKeepFiles
            )
            CompactActionPill(
                text = "移出并清理本地缓存",
                danger = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onRemoveAndDeleteFiles
            )
        }
    }
}
