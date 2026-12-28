package com.watchreader.engine.cache

import androidx.compose.runtime.Immutable
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.ChapterEntity

enum class CacheTaskStatus(val label: String) {
    QUEUED("排队中"),
    RUNNING("缓存中"),
    PAUSED("已暂停"),
    COMPLETED("已完成"),
    FAILED("已中断"),
    STOPPED_PAYWALL("付费墙停止")
}

@Immutable
data class OnlineCacheTask(
    val bookId: Long,
    val bookTitle: String,
    val author: String = "",
    val sourceId: Long = 0L,
    val startChapterIndex: Int = 0,
    val endChapterIndex: Int = 0,
    val nextChapterIndex: Int = 0,
    val cachedCount: Int = 0,
    val failedChapterIndices: List<Int> = emptyList(),
    val status: CacheTaskStatus = CacheTaskStatus.QUEUED,
    val currentChapterTitle: String = "",
    val lastError: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val totalTargetChapters: Int
        get() = (endChapterIndex - startChapterIndex + 1).coerceAtLeast(1)

    val progressFraction: Float
        get() = (cachedCount.toFloat() / totalTargetChapters.toFloat()).coerceIn(0f, 1f)

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val isActive: Boolean
        get() = status == CacheTaskStatus.QUEUED || status == CacheTaskStatus.RUNNING

    val canResume: Boolean
        get() = status == CacheTaskStatus.PAUSED || status == CacheTaskStatus.FAILED
}

@Immutable
data class PreloadStatus(
    val bookId: Long,
    val currentChapterIndex: Int,
    val prefetchedCount: Int,
    val requestedCount: Int,
    val isPrefetching: Boolean,
    val statusText: String
)

@Immutable
data class OnlineCacheQueueSnapshot(
    val tasks: List<OnlineCacheTask> = emptyList(),
    val activeTaskBookId: Long? = null,
    val isWorkerRunning: Boolean = false,
    val preloadStatus: PreloadStatus? = null
) {
    val activeCount: Int get() = tasks.count { it.isActive }
    val pausedCount: Int get() = tasks.count { it.status == CacheTaskStatus.PAUSED }
    val completedCount: Int get() = tasks.count { it.status == CacheTaskStatus.COMPLETED }
    val runningTask: OnlineCacheTask? get() = tasks.firstOrNull { it.status == CacheTaskStatus.RUNNING }
}

/**
 * Decoupled chapter persistence/network delegate so [OnlineCacheQueueManager] can run against
 * [com.watchreader.data.repo.BookRepository] in production and deterministic fakes/NanoHTTPD in tests.
 */
interface OnlineChapterDownloadDelegate {
    suspend fun getBook(bookId: Long): BookEntity?
    suspend fun getChapters(bookId: Long): List<ChapterEntity>
    fun isChapterCached(bookId: Long, chapterIndex: Int): Boolean
    fun countCachedChapters(bookId: Long, startIndex: Int, endIndex: Int): Int

    /**
     * Fetches and atomically writes chapter content to local disk cache.
     * Returns true when non-blank content is persisted, false if empty.
     * Throws [com.watchreader.engine.source.PaywallStopException] on paywall, or IOException on network error.
     */
    suspend fun fetchAndCacheChapter(
        book: BookEntity,
        chapter: ChapterEntity,
        warmMemoryCache: Boolean = false
    ): Boolean

    fun deleteCachedChaptersForBook(bookId: Long)
}
