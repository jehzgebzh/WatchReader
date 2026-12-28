package com.watchreader.engine.cache

import android.content.Context
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.ChapterEntity
import com.watchreader.engine.source.PaywallStopException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-scoped online book cache queue & auto-preload coordinator:
 * - Background sequential queue that survives leaving ReaderScreen / BookshelfScreen.
 * - True chapter-level resumable caching: scans real cached files on resume, skips already-cached
 *   chapters, retries failed chapters, persists checkpoints atomically after each chapter.
 * - Process-restart recovery: restores interrupted tasks as PAUSED with exact checkpoints intact.
 * - Smart auto-preload: prefetches next N chapters on demand while deduplicating against active
 *   queue downloads via [inFlightChapterKeys].
 */
object OnlineCacheQueueManager {

    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val DEFAULT_CHAPTER_DELAY_MS = 120L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val inFlightChapterKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var store: OnlineCacheQueueStore? = null

    @Volatile
    private var delegate: OnlineChapterDownloadDelegate? = null

    @Volatile
    private var chapterDelayMs: Long = DEFAULT_CHAPTER_DELAY_MS

    @Volatile
    private var useAndroidService: Boolean = true

    private var workerJob: Job? = null
    private var activeTaskJob: Job? = null
    private var preloadJob: Job? = null

    private val _snapshotFlow = MutableStateFlow(OnlineCacheQueueSnapshot())
    val snapshotFlow: StateFlow<OnlineCacheQueueSnapshot> = _snapshotFlow.asStateFlow()

    fun init(context: Context, downloadDelegate: OnlineChapterDownloadDelegate) {
        val appCtx = context.applicationContext
        synchronized(stateLock) {
            appContext = appCtx
            delegate = downloadDelegate
            chapterDelayMs = DEFAULT_CHAPTER_DELAY_MS
            useAndroidService = true
            val queueStore = OnlineCacheQueueStore(File(appCtx.filesDir, "online_cache_queue.json"))
            store = queueStore
            val recovered = queueStore.loadAndRecoverAfterRestart().map { task ->
                // Sync cachedCount with actual on-disk cache files
                val diskCount = downloadDelegate.countCachedChapters(
                    task.bookId,
                    task.startChapterIndex,
                    task.endChapterIndex
                )
                if (diskCount >= task.totalTargetChapters && task.status != CacheTaskStatus.COMPLETED) {
                    task.copy(
                        cachedCount = task.totalTargetChapters,
                        status = CacheTaskStatus.COMPLETED,
                        lastError = null
                    )
                } else {
                    task.copy(cachedCount = diskCount)
                }
            }
            queueStore.save(recovered)
            _snapshotFlow.value = OnlineCacheQueueSnapshot(
                tasks = recovered,
                activeTaskBookId = null,
                isWorkerRunning = false,
                preloadStatus = null
            )
        }
    }

    /**
     * Deterministic initialization hook for JVM unit tests (no Android Service dependency).
     */
    internal fun initForTest(
        storeFile: File,
        downloadDelegate: OnlineChapterDownloadDelegate,
        delayBetweenChaptersMs: Long = 0L
    ) {
        synchronized(stateLock) {
            workerJob?.cancel()
            activeTaskJob?.cancel()
            preloadJob?.cancel()
            workerJob = null
            activeTaskJob = null
            preloadJob = null
            inFlightChapterKeys.clear()
            appContext = null
            delegate = downloadDelegate
            chapterDelayMs = delayBetweenChaptersMs
            useAndroidService = false
            val queueStore = OnlineCacheQueueStore(storeFile)
            store = queueStore
            val recovered = queueStore.loadAndRecoverAfterRestart()
            _snapshotFlow.value = OnlineCacheQueueSnapshot(
                tasks = recovered,
                activeTaskBookId = null,
                isWorkerRunning = false,
                preloadStatus = null
            )
        }
    }

    suspend fun enqueueFullBook(bookId: Long): Result<OnlineCacheTask> {
        val d = delegate ?: return Result.failure(IllegalStateException("缓存队列未初始化"))
        val book = d.getBook(bookId) ?: return Result.failure(IllegalStateException("书籍不存在"))
        if (!book.isOnlineBook) {
            return Result.failure(IllegalArgumentException("仅在线书籍需要缓存队列，本地书籍已离线可读"))
        }
        val chapters = d.getChapters(bookId)
        if (chapters.isEmpty()) {
            return Result.failure(IllegalStateException("书籍目录为空，请先刷新目录"))
        }
        return enqueueRange(bookId, 0, chapters.lastIndex)
    }

    suspend fun enqueueRange(
        bookId: Long,
        startChapterIndex: Int,
        endChapterIndex: Int
    ): Result<OnlineCacheTask> {
        val d = delegate ?: return Result.failure(IllegalStateException("缓存队列未初始化"))
        val book = d.getBook(bookId) ?: return Result.failure(IllegalStateException("书籍不存在"))
        if (!book.isOnlineBook) {
            return Result.failure(IllegalArgumentException("仅在线书籍支持加入缓存队列"))
        }
        val chapters = d.getChapters(bookId)
        if (chapters.isEmpty()) {
            return Result.failure(IllegalStateException("书籍目录为空，请先刷新目录"))
        }
        val safeStart = startChapterIndex.coerceIn(0, chapters.lastIndex)
        val safeEnd = endChapterIndex.coerceIn(safeStart, chapters.lastIndex)

        val now = System.currentTimeMillis()
        val task = synchronized(stateLock) {
            val currentList = _snapshotFlow.value.tasks.toMutableList()
            val existingIdx = currentList.indexOfFirst { it.bookId == bookId }
            val existing = currentList.getOrNull(existingIdx)

            val mergedStart = if (existing != null && existing.status != CacheTaskStatus.COMPLETED) {
                minOf(existing.startChapterIndex, safeStart)
            } else {
                safeStart
            }
            val mergedEnd = if (existing != null && existing.status != CacheTaskStatus.COMPLETED) {
                maxOf(existing.endChapterIndex, safeEnd)
            } else {
                safeEnd
            }

            val cachedOnDisk = d.countCachedChapters(bookId, mergedStart, mergedEnd)
            val totalTarget = mergedEnd - mergedStart + 1
            val firstUncached = findFirstUncachedIndex(d, bookId, mergedStart, mergedEnd)
            val alreadyDone = cachedOnDisk >= totalTarget || firstUncached == null

            val updated = OnlineCacheTask(
                bookId = bookId,
                bookTitle = book.title,
                author = book.author,
                sourceId = book.sourceId,
                startChapterIndex = mergedStart,
                endChapterIndex = mergedEnd,
                nextChapterIndex = firstUncached ?: mergedEnd,
                cachedCount = cachedOnDisk.coerceAtMost(totalTarget),
                failedChapterIndices = emptyList(),
                status = if (alreadyDone) CacheTaskStatus.COMPLETED else CacheTaskStatus.QUEUED,
                currentChapterTitle = if (alreadyDone) {
                    "全部 $totalTarget 章已缓存"
                } else {
                    chapters.getOrNull(firstUncached ?: mergedStart)?.title.orEmpty()
                },
                lastError = null,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now
            )

            if (existingIdx >= 0) {
                currentList[existingIdx] = updated
            } else {
                currentList.add(updated)
            }
            persistAndEmitLocked(currentList)
            updated
        }

        if (task.status == CacheTaskStatus.QUEUED) {
            ensureWorkerStarted()
        }
        return Result.success(task)
    }

    fun pauseTask(bookId: Long) {
        synchronized(stateLock) {
            val isRunningThis = _snapshotFlow.value.activeTaskBookId == bookId
            if (isRunningThis) {
                activeTaskJob?.cancel()
            }
            updateTaskLocked(bookId) { t ->
                if (t.status == CacheTaskStatus.RUNNING || t.status == CacheTaskStatus.QUEUED) {
                    t.copy(
                        status = CacheTaskStatus.PAUSED,
                        lastError = "已手动暂停，随时可从断点续传",
                        updatedAt = System.currentTimeMillis()
                    )
                } else {
                    t
                }
            }
        }
    }

    fun pauseAll() {
        synchronized(stateLock) {
            activeTaskJob?.cancel()
            val now = System.currentTimeMillis()
            val updated = _snapshotFlow.value.tasks.map { t ->
                if (t.status == CacheTaskStatus.RUNNING || t.status == CacheTaskStatus.QUEUED) {
                    t.copy(
                        status = CacheTaskStatus.PAUSED,
                        lastError = "已全部暂停，保留断点",
                        updatedAt = now
                    )
                } else {
                    t
                }
            }
            persistAndEmitLocked(updated)
        }
    }

    fun resumeTask(bookId: Long) {
        val shouldStart = synchronized(stateLock) {
            var queued = false
            updateTaskLocked(bookId) { t ->
                if (t.status == CacheTaskStatus.PAUSED ||
                    t.status == CacheTaskStatus.FAILED ||
                    t.status == CacheTaskStatus.STOPPED_PAYWALL
                ) {
                    queued = true
                    t.copy(
                        status = CacheTaskStatus.QUEUED,
                        lastError = null,
                        updatedAt = System.currentTimeMillis()
                    )
                } else {
                    t
                }
            }
            queued
        }
        if (shouldStart) {
            ensureWorkerStarted()
        }
    }

    fun resumeAll() {
        val hasQueued = synchronized(stateLock) {
            val now = System.currentTimeMillis()
            var any = false
            val updated = _snapshotFlow.value.tasks.map { t ->
                if (t.status == CacheTaskStatus.PAUSED || t.status == CacheTaskStatus.FAILED) {
                    any = true
                    t.copy(
                        status = CacheTaskStatus.QUEUED,
                        lastError = null,
                        updatedAt = now
                    )
                } else {
                    if (t.status == CacheTaskStatus.QUEUED || t.status == CacheTaskStatus.RUNNING) any = true
                    t
                }
            }
            persistAndEmitLocked(updated)
            any
        }
        if (hasQueued) {
            ensureWorkerStarted()
        }
    }

    fun moveTaskToTop(bookId: Long) {
        synchronized(stateLock) {
            val current = _snapshotFlow.value.tasks.toMutableList()
            val idx = current.indexOfFirst { it.bookId == bookId }
            if (idx <= 0) return
            val item = current.removeAt(idx)
            val insertAt = current.indexOfFirst { it.status != CacheTaskStatus.RUNNING }.let {
                if (it < 0) 0 else it
            }
            current.add(insertAt, item.copy(updatedAt = System.currentTimeMillis()))
            persistAndEmitLocked(current)
        }
    }

    fun removeTask(bookId: Long, deleteCachedFiles: Boolean = false) {
        synchronized(stateLock) {
            if (_snapshotFlow.value.activeTaskBookId == bookId) {
                activeTaskJob?.cancel()
            }
            val filtered = _snapshotFlow.value.tasks.filterNot { it.bookId == bookId }
            persistAndEmitLocked(filtered)
        }
        if (deleteCachedFiles) {
            delegate?.deleteCachedChaptersForBook(bookId)
        }
    }

    fun clearCompletedTasks() {
        synchronized(stateLock) {
            val filtered = _snapshotFlow.value.tasks.filterNot { it.status == CacheTaskStatus.COMPLETED }
            persistAndEmitLocked(filtered)
        }
    }

    /**
     * Triggers smart auto-preload for the next [count] chapters while reading an online book.
     * Shares [inFlightChapterKeys] with the background queue so the same chapter is never fetched twice.
     */
    fun triggerAutoPreload(
        book: BookEntity,
        chapters: List<ChapterEntity>,
        currentIndex: Int,
        enabled: Boolean,
        count: Int
    ) {
        val d = delegate ?: return
        if (!book.isOnlineBook || chapters.isEmpty()) return
        if (!enabled || count <= 0) {
            _snapshotFlow.update {
                it.copy(
                    preloadStatus = PreloadStatus(
                        bookId = book.id,
                        currentChapterIndex = currentIndex,
                        prefetchedCount = 0,
                        requestedCount = 0,
                        isPrefetching = false,
                        statusText = "自动预读已关闭"
                    )
                )
            }
            return
        }

        val targetIndices = ((currentIndex + 1)..minOf(chapters.lastIndex, currentIndex + count)).toList()
        if (targetIndices.isEmpty()) {
            _snapshotFlow.update {
                it.copy(
                    preloadStatus = PreloadStatus(
                        bookId = book.id,
                        currentChapterIndex = currentIndex,
                        prefetchedCount = 0,
                        requestedCount = 0,
                        isPrefetching = false,
                        statusText = "已至最新章"
                    )
                )
            }
            return
        }

        preloadJob?.cancel()
        preloadJob = scope.launch {
            var readyCount = 0
            for (idx in targetIndices) {
                if (d.isChapterCached(book.id, idx)) readyCount++
            }
            if (readyCount >= targetIndices.size) {
                _snapshotFlow.update {
                    it.copy(
                        preloadStatus = PreloadStatus(
                            bookId = book.id,
                            currentChapterIndex = currentIndex,
                            prefetchedCount = readyCount,
                            requestedCount = targetIndices.size,
                            isPrefetching = false,
                            statusText = if (targetIndices.size == 1) "下章已预读✓" else "后${readyCount}章已预读✓"
                        )
                    )
                }
                return@launch
            }

            _snapshotFlow.update {
                it.copy(
                    preloadStatus = PreloadStatus(
                        bookId = book.id,
                        currentChapterIndex = currentIndex,
                        prefetchedCount = readyCount,
                        requestedCount = targetIndices.size,
                        isPrefetching = true,
                        statusText = "预读下章中..."
                    )
                )
            }

            for (idx in targetIndices) {
                if (!isActive) break
                if (d.isChapterCached(book.id, idx)) continue
                val key = chapterKey(book.id, idx)
                if (!inFlightChapterKeys.add(key)) {
                    // Already being fetched by the background queue; avoid duplicate HTTP request
                    continue
                }
                try {
                    val chapter = chapters[idx]
                    val ok = runCatching {
                        d.fetchAndCacheChapter(
                            book = book,
                            chapter = chapter,
                            warmMemoryCache = (idx == currentIndex + 1)
                        )
                    }.getOrDefault(false)
                    if (ok) {
                        readyCount++
                        // Also keep queue progress in sync if this book is in the cache queue
                        syncBookCachedCount(book.id)
                    }
                } finally {
                    inFlightChapterKeys.remove(key)
                }
            }

            val finalReady = targetIndices.count { d.isChapterCached(book.id, it) }
            val label = when {
                finalReady >= targetIndices.size && targetIndices.size == 1 -> "下章已预读✓"
                finalReady >= targetIndices.size -> "后${finalReady}章已预读✓"
                finalReady > 0 -> "已预读${finalReady}/${targetIndices.size}章"
                else -> "预读待重试"
            }
            _snapshotFlow.update {
                it.copy(
                    preloadStatus = PreloadStatus(
                        bookId = book.id,
                        currentChapterIndex = currentIndex,
                        prefetchedCount = finalReady,
                        requestedCount = targetIndices.size,
                        isPrefetching = false,
                        statusText = label
                    )
                )
            }
        }
    }

    /**
     * Wait helper used in tests to join current background worker deterministically.
     */
    internal suspend fun awaitIdleForTest() {
        workerJob?.join()
        preloadJob?.join()
    }

    private fun ensureWorkerStarted() {
        val ctx = appContext
        if (useAndroidService && ctx != null) {
            OnlineCacheQueueService.startQueue(ctx)
        } else {
            runWorkerFromService(onFinished = {})
        }
    }

    internal fun runWorkerFromService(onFinished: () -> Unit) {
        synchronized(stateLock) {
            if (workerJob?.isActive == true) return
            workerJob = scope.launch {
                _snapshotFlow.update { it.copy(isWorkerRunning = true) }
                try {
                    processQueueLoop()
                } finally {
                    _snapshotFlow.update {
                        it.copy(isWorkerRunning = false, activeTaskBookId = null)
                    }
                    onFinished()
                }
            }
        }
    }

    private suspend fun processQueueLoop() {
        while (true) {
            val nextTask = synchronized(stateLock) {
                _snapshotFlow.value.tasks.firstOrNull { it.status == CacheTaskStatus.QUEUED }
            } ?: break

            val job = scope.launch {
                executeSingleTask(nextTask.bookId)
            }
            synchronized(stateLock) {
                activeTaskJob = job
                _snapshotFlow.update { it.copy(activeTaskBookId = nextTask.bookId) }
            }
            job.join()
            synchronized(stateLock) {
                if (activeTaskJob === job) {
                    activeTaskJob = null
                }
                _snapshotFlow.update { it.copy(activeTaskBookId = null) }
            }
        }
    }

    private suspend fun executeSingleTask(bookId: Long) {
        val d = delegate ?: return
        val taskSnapshot = synchronized(stateLock) {
            _snapshotFlow.value.tasks.firstOrNull { it.bookId == bookId }
        } ?: return

        val book = d.getBook(bookId)
        val chapters = d.getChapters(bookId)
        if (book == null || chapters.isEmpty()) {
            synchronized(stateLock) {
                updateTaskLocked(bookId) {
                    it.copy(
                        status = CacheTaskStatus.FAILED,
                        lastError = "书籍或目录已失效，请返回书架刷新目录",
                        updatedAt = System.currentTimeMillis()
                    )
                }
            }
            return
        }

        val startIdx = taskSnapshot.startChapterIndex.coerceIn(0, chapters.lastIndex)
        val endIdx = taskSnapshot.endChapterIndex.coerceIn(startIdx, chapters.lastIndex)
        val totalTarget = endIdx - startIdx + 1

        synchronized(stateLock) {
            updateTaskLocked(bookId) {
                it.copy(
                    status = CacheTaskStatus.RUNNING,
                    lastError = null,
                    updatedAt = System.currentTimeMillis()
                )
            }
        }

        // Build resume work order: previously failed chapters first, then remaining chapters in range
        val orderedIndices = LinkedHashSet<Int>()
        for (f in taskSnapshot.failedChapterIndices) {
            if (f in startIdx..endIdx) orderedIndices.add(f)
        }
        val resumeStart = taskSnapshot.nextChapterIndex.coerceIn(startIdx, endIdx)
        for (i in resumeStart..endIdx) orderedIndices.add(i)
        for (i in startIdx until resumeStart) orderedIndices.add(i)

        val remainingFailures = taskSnapshot.failedChapterIndices
            .filter { it in startIdx..endIdx && !d.isChapterCached(bookId, it) }
            .toMutableSet()
        var consecutiveFailures = 0

        try {
            for (chapterIdx in orderedIndices) {
                if (!kotlin.coroutines.coroutineContext.isActive) throw CancellationException()

                // Check if user paused or removed this task externally
                val liveTask = synchronized(stateLock) {
                    _snapshotFlow.value.tasks.firstOrNull { it.bookId == bookId }
                }
                if (liveTask == null || liveTask.status != CacheTaskStatus.RUNNING) {
                    return
                }

                val chapter = chapters[chapterIdx]
                // True resumable skip: if already cached locally with non-zero bytes, zero network I/O!
                if (d.isChapterCached(bookId, chapterIdx)) {
                    remainingFailures.remove(chapterIdx)
                    val diskCount = d.countCachedChapters(bookId, startIdx, endIdx)
                    synchronized(stateLock) {
                        updateTaskLocked(bookId) {
                            it.copy(
                                cachedCount = diskCount.coerceAtMost(totalTarget),
                                nextChapterIndex = (chapterIdx + 1).coerceAtMost(endIdx),
                                failedChapterIndices = remainingFailures.sorted(),
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                    continue
                }

                synchronized(stateLock) {
                    updateTaskLocked(bookId) {
                        it.copy(
                            nextChapterIndex = chapterIdx,
                            currentChapterTitle = chapter.title,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                }

                val key = chapterKey(bookId, chapterIdx)
                if (!inFlightChapterKeys.add(key)) {
                    // Brief wait if auto-preload is actively fetching this exact chapter
                    delay(150L)
                    if (d.isChapterCached(bookId, chapterIdx)) {
                        remainingFailures.remove(chapterIdx)
                        syncBookCachedCount(bookId)
                        continue
                    }
                }

                val fetchResult = try {
                    runCatching { d.fetchAndCacheChapter(book, chapter, warmMemoryCache = false) }
                } finally {
                    inFlightChapterKeys.remove(key)
                }

                val err = fetchResult.exceptionOrNull()
                if (err is CancellationException) {
                    throw err
                }
                if (err is PaywallStopException) {
                    val diskCount = d.countCachedChapters(bookId, startIdx, endIdx)
                    synchronized(stateLock) {
                        updateTaskLocked(bookId) {
                            it.copy(
                                cachedCount = diskCount.coerceAtMost(totalTarget),
                                nextChapterIndex = chapterIdx,
                                status = CacheTaskStatus.STOPPED_PAYWALL,
                                currentChapterTitle = chapter.title,
                                lastError = err.message ?: "遇到付费墙，已保留前面已缓存章节",
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                    return
                }

                val ok = fetchResult.getOrDefault(false)
                if (ok) {
                    consecutiveFailures = 0
                    remainingFailures.remove(chapterIdx)
                    val diskCount = d.countCachedChapters(bookId, startIdx, endIdx)
                    synchronized(stateLock) {
                        updateTaskLocked(bookId) {
                            it.copy(
                                cachedCount = diskCount.coerceAtMost(totalTarget),
                                nextChapterIndex = (chapterIdx + 1).coerceAtMost(endIdx),
                                failedChapterIndices = remainingFailures.sorted(),
                                currentChapterTitle = chapter.title,
                                lastError = null,
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                } else {
                    consecutiveFailures++
                    remainingFailures.add(chapterIdx)
                    val reason = err?.message?.take(60) ?: "章节正文为空"
                    val diskCount = d.countCachedChapters(bookId, startIdx, endIdx)
                    synchronized(stateLock) {
                        updateTaskLocked(bookId) {
                            it.copy(
                                cachedCount = diskCount.coerceAtMost(totalTarget),
                                nextChapterIndex = chapterIdx,
                                failedChapterIndices = remainingFailures.sorted(),
                                lastError = "第${chapterIdx + 1}章失败：$reason",
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        synchronized(stateLock) {
                            updateTaskLocked(bookId) {
                                it.copy(
                                    status = CacheTaskStatus.FAILED,
                                    nextChapterIndex = chapterIdx,
                                    lastError = "连续 $consecutiveFailures 章失败（$reason），已保留断点可点重试",
                                    updatedAt = System.currentTimeMillis()
                                )
                            }
                        }
                        return
                    }
                }

                if (chapterDelayMs > 0L) {
                    delay(chapterDelayMs)
                }
            }

            // Final verification pass on disk
            val finalCached = d.countCachedChapters(bookId, startIdx, endIdx).coerceAtMost(totalTarget)
            val missingFirst = findFirstUncachedIndex(d, bookId, startIdx, endIdx)
            synchronized(stateLock) {
                updateTaskLocked(bookId) { current ->
                    if (current.status != CacheTaskStatus.RUNNING) {
                        current
                    } else if (missingFirst == null || finalCached >= totalTarget) {
                        current.copy(
                            cachedCount = totalTarget,
                            nextChapterIndex = endIdx,
                            failedChapterIndices = emptyList(),
                            status = CacheTaskStatus.COMPLETED,
                            currentChapterTitle = "全部 $totalTarget 章缓存完成",
                            lastError = null,
                            updatedAt = System.currentTimeMillis()
                        )
                    } else {
                        current.copy(
                            cachedCount = finalCached,
                            nextChapterIndex = missingFirst,
                            failedChapterIndices = remainingFailures.sorted(),
                            status = CacheTaskStatus.FAILED,
                            lastError = "已缓存 $finalCached/$totalTarget 章，仍有 ${totalTarget - finalCached} 章未完成，点继续补全",
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            // Preserve PAUSED status if pauseTask/pauseAll cancelled us
            synchronized(stateLock) {
                val diskCount = d.countCachedChapters(bookId, startIdx, endIdx).coerceAtMost(totalTarget)
                updateTaskLocked(bookId) { current ->
                    if (current.status == CacheTaskStatus.RUNNING) {
                        current.copy(
                            cachedCount = diskCount,
                            status = CacheTaskStatus.PAUSED,
                            lastError = "已暂停，断点保留在第 ${current.nextChapterIndex + 1} 章",
                            updatedAt = System.currentTimeMillis()
                        )
                    } else {
                        current.copy(cachedCount = diskCount)
                    }
                }
            }
            throw ce
        }
    }

    private fun syncBookCachedCount(bookId: Long) {
        val d = delegate ?: return
        synchronized(stateLock) {
            updateTaskLocked(bookId) { t ->
                val diskCount = d.countCachedChapters(bookId, t.startChapterIndex, t.endChapterIndex)
                    .coerceAtMost(t.totalTargetChapters)
                t.copy(cachedCount = diskCount)
            }
        }
    }

    private fun findFirstUncachedIndex(
        d: OnlineChapterDownloadDelegate,
        bookId: Long,
        startIdx: Int,
        endIdx: Int
    ): Int? {
        for (i in startIdx..endIdx) {
            if (!d.isChapterCached(bookId, i)) return i
        }
        return null
    }

    private fun updateTaskLocked(bookId: Long, transform: (OnlineCacheTask) -> OnlineCacheTask) {
        val list = _snapshotFlow.value.tasks.toMutableList()
        val idx = list.indexOfFirst { it.bookId == bookId }
        if (idx < 0) return
        list[idx] = transform(list[idx])
        persistAndEmitLocked(list)
    }

    private fun persistAndEmitLocked(tasks: List<OnlineCacheTask>) {
        store?.save(tasks)
        _snapshotFlow.update { it.copy(tasks = tasks) }
    }

    private fun chapterKey(bookId: Long, chapterIndex: Int): String = "$bookId:$chapterIndex"
}
