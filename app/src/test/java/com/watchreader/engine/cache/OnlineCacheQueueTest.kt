package com.watchreader.engine.cache

import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookFormat
import com.watchreader.data.db.BookOrigin
import com.watchreader.data.db.ChapterEntity
import com.watchreader.engine.source.PaywallStopException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class OnlineCacheQueueTest {

    private lateinit var tempDir: File
    private lateinit var storeFile: File
    private lateinit var cacheRoot: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("watchreader_cache_queue_test").toFile()
        storeFile = File(tempDir, "online_cache_queue.json")
        cacheRoot = File(tempDir, "online_cache").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        runBlocking { OnlineCacheQueueManager.pauseAll() }
        tempDir.deleteRecursively()
    }

    private class FakeChapterDelegate(
        private val cacheRoot: File,
        private val books: Map<Long, BookEntity>,
        private val chaptersByBook: Map<Long, List<ChapterEntity>>,
        var onFetchChapter: suspend (BookEntity, ChapterEntity) -> String = { book, ch ->
            "正文：${book.title} - ${ch.title}"
        }
    ) : OnlineChapterDownloadDelegate {

        val fetchCounts = ConcurrentHashMap<String, AtomicInteger>()

        private fun chapterFile(bookId: Long, chapterIndex: Int): File =
            File(File(cacheRoot, bookId.toString()), "$chapterIndex.txt")

        override suspend fun getBook(bookId: Long): BookEntity? = books[bookId]

        override suspend fun getChapters(bookId: Long): List<ChapterEntity> =
            chaptersByBook[bookId].orEmpty()

        override fun isChapterCached(bookId: Long, chapterIndex: Int): Boolean {
            val f = chapterFile(bookId, chapterIndex)
            return f.exists() && f.length() > 0L
        }

        override fun countCachedChapters(bookId: Long, startIndex: Int, endIndex: Int): Int {
            var c = 0
            for (i in startIndex..endIndex) {
                if (isChapterCached(bookId, i)) c++
            }
            return c
        }

        override suspend fun fetchAndCacheChapter(
            book: BookEntity,
            chapter: ChapterEntity,
            warmMemoryCache: Boolean
        ): Boolean {
            val key = "${book.id}:${chapter.chapterIndex}"
            fetchCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
            val text = onFetchChapter(book, chapter)
            if (text.isBlank()) return false
            val target = chapterFile(book.id, chapter.chapterIndex)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${chapter.chapterIndex}.txt.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            tmp.renameTo(target)
            return true
        }

        override fun deleteCachedChaptersForBook(bookId: Long) {
            File(cacheRoot, bookId.toString()).deleteRecursively()
        }

        fun fetchCountFor(bookId: Long, chapterIndex: Int): Int =
            fetchCounts["$bookId:$chapterIndex"]?.get() ?: 0
    }

    private fun makeOnlineBook(id: Long, title: String, chapterCount: Int): Pair<BookEntity, List<ChapterEntity>> {
        val book = BookEntity(
            id = id,
            title = title,
            author = "测试作者",
            format = BookFormat.ONLINE.name,
            origin = BookOrigin.ONLINE.name,
            filePath = "online://1/$id",
            totalChapters = chapterCount,
            sourceId = 1L,
            bookUrl = "https://example.test/book/$id"
        )
        val chapters = (0 until chapterCount).map { idx ->
            ChapterEntity(
                bookId = id,
                chapterIndex = idx,
                title = "第${idx + 1}章 测试标题",
                href = "https://example.test/book/$id/ch/$idx"
            )
        }
        return book to chapters
    }

    @Test
    fun enqueueFullBook_cachesAllChaptersAndMarksCompleted() = runBlocking {
        val (book, chapters) = makeOnlineBook(1L, "凡人修仙传", 6)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(1L to book), mapOf(1L to chapters))
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)

        val enqueued = OnlineCacheQueueManager.enqueueFullBook(1L)
        assertTrue(enqueued.isSuccess)
        OnlineCacheQueueManager.awaitIdleForTest()

        val task = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 1L }
        assertEquals(CacheTaskStatus.COMPLETED, task.status)
        assertEquals(6, task.cachedCount)
        assertEquals(100, task.progressPercent)
        for (i in 0 until 6) {
            assertTrue("Chapter $i should be cached on disk", delegate.isChapterCached(1L, i))
            assertEquals(1, delegate.fetchCountFor(1L, i))
        }
    }

    @Test
    fun pauseAndResume_skipsAlreadyCachedChaptersWithZeroDuplicateRequests() = runBlocking {
        val (book, chapters) = makeOnlineBook(2L, "诡秘之主", 8)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(2L to book), mapOf(2L to chapters))
        delegate.onFetchChapter = { b, ch ->
            // Pause right after chapter 2 is fetched
            if (ch.chapterIndex == 3) {
                OnlineCacheQueueManager.pauseTask(2L)
                delay(80L)
            }
            "正文 ${b.title} #${ch.chapterIndex}"
        }
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)

        OnlineCacheQueueManager.enqueueFullBook(2L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val pausedTask = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 2L }
        assertEquals(CacheTaskStatus.PAUSED, pausedTask.status)
        assertTrue("Should have cached at least chapters 0..2 before pause", pausedTask.cachedCount >= 3)
        assertTrue("Should not have finished all 8 chapters while paused", pausedTask.cachedCount < 8)

        // Remove pause trigger and resume from checkpoint
        delegate.onFetchChapter = { b, ch -> "正文 ${b.title} #${ch.chapterIndex}" }
        OnlineCacheQueueManager.resumeTask(2L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val completedTask = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 2L }
        assertEquals(CacheTaskStatus.COMPLETED, completedTask.status)
        assertEquals(8, completedTask.cachedCount)
        // Chapters 0, 1, 2 were already cached before pause -> must NOT be re-fetched on resume!
        for (i in 0..2) {
            assertEquals("Chapter $i must not be re-fetched after resume", 1, delegate.fetchCountFor(2L, i))
        }
    }

    @Test
    fun processRestartRecovery_restoresRunningTaskAsPausedAndResumesFromCheckpoint() = runBlocking {
        val (book, chapters) = makeOnlineBook(3L, "三体", 5)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(3L to book), mapOf(3L to chapters))

        // Simulate 2 chapters already written on disk & queue file left in RUNNING state before sudden kill
        for (i in 0..1) {
            val f = File(File(cacheRoot, "3"), "$i.txt")
            f.parentFile?.mkdirs()
            f.writeText("已缓存第${i + 1}章", Charsets.UTF_8)
        }
        val persistedStore = OnlineCacheQueueStore(storeFile)
        persistedStore.save(
            listOf(
                OnlineCacheTask(
                    bookId = 3L,
                    bookTitle = book.title,
                    startChapterIndex = 0,
                    endChapterIndex = 4,
                    nextChapterIndex = 2,
                    cachedCount = 2,
                    status = CacheTaskStatus.RUNNING
                )
            )
        )

        // Cold restart: initForTest loads & recovers store
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)
        val recovered = OnlineCacheQueueManager.snapshotFlow.value.tasks.firstOrNull { it.bookId == 3L }
        assertNotNull(recovered)
        assertEquals(CacheTaskStatus.PAUSED, recovered!!.status)
        assertEquals(2, recovered.nextChapterIndex)
        assertTrue(recovered.lastError.orEmpty().contains("断点"))

        // Resume and verify only chapters 2..4 are fetched
        OnlineCacheQueueManager.resumeTask(3L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val finished = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 3L }
        assertEquals(CacheTaskStatus.COMPLETED, finished.status)
        assertEquals(5, finished.cachedCount)
        assertEquals(0, delegate.fetchCountFor(3L, 0))
        assertEquals(0, delegate.fetchCountFor(3L, 1))
        assertEquals(1, delegate.fetchCountFor(3L, 2))
        assertEquals(1, delegate.fetchCountFor(3L, 3))
        assertEquals(1, delegate.fetchCountFor(3L, 4))
    }

    @Test
    fun networkFailureAndRetry_tracksFailedChaptersAndBackfillsOnResume() = runBlocking {
        val (book, chapters) = makeOnlineBook(4L, "雪中悍刀行", 5)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(4L to book), mapOf(4L to chapters))
        var failNetwork = true
        delegate.onFetchChapter = { b, ch ->
            if (failNetwork && ch.chapterIndex >= 2) {
                throw IOException("模拟断网超时")
            }
            "正文 ${b.title} #${ch.chapterIndex}"
        }
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)

        OnlineCacheQueueManager.enqueueFullBook(4L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val failedTask = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 4L }
        assertEquals(CacheTaskStatus.FAILED, failedTask.status)
        assertEquals(2, failedTask.cachedCount)
        assertTrue(failedTask.failedChapterIndices.contains(2))

        // Restore network and resume -> must fill remaining 3 chapters and mark COMPLETED
        failNetwork = false
        OnlineCacheQueueManager.resumeTask(4L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val doneTask = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 4L }
        assertEquals(CacheTaskStatus.COMPLETED, doneTask.status)
        assertEquals(5, doneTask.cachedCount)
        assertTrue(doneTask.failedChapterIndices.isEmpty())
    }

    @Test
    fun paywallEncounter_stopsCleanlyAndPreservesFreeChapters() = runBlocking {
        val (book, chapters) = makeOnlineBook(5L, "付费测试书", 6)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(5L to book), mapOf(5L to chapters))
        delegate.onFetchChapter = { b, ch ->
            if (ch.chapterIndex == 3) throw PaywallStopException("第4章为VIP付费章节")
            "免费正文 ${b.title} #${ch.chapterIndex}"
        }
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)

        OnlineCacheQueueManager.enqueueFullBook(5L)
        OnlineCacheQueueManager.awaitIdleForTest()

        val stopped = OnlineCacheQueueManager.snapshotFlow.value.tasks.first { it.bookId == 5L }
        assertEquals(CacheTaskStatus.STOPPED_PAYWALL, stopped.status)
        assertEquals(3, stopped.cachedCount)
        assertTrue(delegate.isChapterCached(5L, 0))
        assertTrue(delegate.isChapterCached(5L, 2))
        assertFalse(delegate.isChapterCached(5L, 3))
    }

    @Test
    fun autoPreloadNextChapters_prefetchesConfiguredWindowAndRespectsToggle() = runBlocking {
        val (book, chapters) = makeOnlineBook(6L, "自动预读测试", 10)
        val delegate = FakeChapterDelegate(cacheRoot, mapOf(6L to book), mapOf(6L to chapters))
        OnlineCacheQueueManager.initForTest(storeFile, delegate, delayBetweenChaptersMs = 0L)

        // Disabled -> zero fetches
        OnlineCacheQueueManager.triggerAutoPreload(book, chapters, currentIndex = 1, enabled = false, count = 3)
        OnlineCacheQueueManager.awaitIdleForTest()
        assertFalse(delegate.isChapterCached(6L, 2))
        assertEquals("自动预读已关闭", OnlineCacheQueueManager.snapshotFlow.value.preloadStatus?.statusText)

        // Enabled with count = 3 from chapter 1 -> prefetches chapters 2, 3, 4
        OnlineCacheQueueManager.triggerAutoPreload(book, chapters, currentIndex = 1, enabled = true, count = 3)
        OnlineCacheQueueManager.awaitIdleForTest()
        assertTrue(delegate.isChapterCached(6L, 2))
        assertTrue(delegate.isChapterCached(6L, 3))
        assertTrue(delegate.isChapterCached(6L, 4))
        assertFalse(delegate.isChapterCached(6L, 5))
        assertEquals(3, OnlineCacheQueueManager.snapshotFlow.value.preloadStatus?.prefetchedCount)
        assertTrue(OnlineCacheQueueManager.snapshotFlow.value.preloadStatus?.statusText.orEmpty().contains("✓"))

        // Triggering again on same chapter -> zero duplicate network fetches
        OnlineCacheQueueManager.triggerAutoPreload(book, chapters, currentIndex = 1, enabled = true, count = 3)
        OnlineCacheQueueManager.awaitIdleForTest()
        assertEquals(1, delegate.fetchCountFor(6L, 2))
        assertEquals(1, delegate.fetchCountFor(6L, 3))
        assertEquals(1, delegate.fetchCountFor(6L, 4))

        // Cleanup removal test
        OnlineCacheQueueManager.removeTask(6L, deleteCachedFiles = true)
        assertFalse(delegate.isChapterCached(6L, 2))
    }
}
