package com.watchreader.data.repo

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookFormat
import com.watchreader.data.db.BookOrigin
import com.watchreader.data.db.BrowserHistoryEntity
import com.watchreader.data.db.ChapterEntity
import com.watchreader.engine.cache.OnlineChapterDownloadDelegate
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.local.EpubBookParser
import com.watchreader.engine.local.LocalBookParser
import com.watchreader.engine.local.TxtBookParser
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

data class RescuedChapterEvent(
    val bookId: Long,
    val chapterIndex: Int,
    val content: String
)

/**
 * Lightweight in-process reactive event bus so saving a chapter captured from WebBookBrowserScreen
 * immediately refreshes an active ReaderViewModel on the back stack with zero flicker or double-load.
 */
object ChapterRescueBus {
    private val _events = MutableSharedFlow<RescuedChapterEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<RescuedChapterEvent> = _events.asSharedFlow()

    internal val activeSubscriberCount: Int
        get() = _events.subscriptionCount.value

    /**
     * Publishes rescued non-blank chapter content. Blank/failed captures are strictly rejected
     * so ReaderViewModel never wipes its actionable error state or enters an empty loading state.
     */
    fun publish(bookId: Long, chapterIndex: Int, content: String): Boolean {
        val clean = content.trim()
        if (clean.isEmpty()) return false
        return _events.tryEmit(RescuedChapterEvent(bookId, chapterIndex, clean))
    }
}

data class ReSplitBookResult(
    val totalChapters: Int,
    val preservedChapterIndex: Int
)

class BookRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val sourceRepository: SourceRepository,
    private val onlineSearchEngine: OnlineSearchEngine
) {
    private val bookDao = database.bookDao()
    private val chapterDao = database.chapterDao()
    private val browserHistoryDao = database.browserHistoryDao()
    private val parsers: List<LocalBookParser> = listOf(TxtBookParser(), EpubBookParser())
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Adaptive in-memory LRU chapter cache (4 chapters on Android 7 / low-RAM watches, 8 on modern watches)
    private val chapterTextCache = ChapterMemoryLruCache {
        WatchPerfProfile.current.chapterMemoryLruSize
    }

    private fun cacheKey(bookId: Long, chapterIndex: Int): String = "$bookId:$chapterIndex"

    private fun invalidateBookCache(bookId: Long) {
        chapterTextCache.invalidateBook(bookId)
    }

    /**
     * Releases in-memory chapter text LRU entries when Android reports memory pressure
     * (critical for 512MB-1GB Android 7 smartwatches) without touching disk cache or progress.
     */
    fun clearMemoryChapterCache(): Int = chapterTextCache.clear()

    val internalBooksDir: File
        get() = File(context.filesDir, "books").apply { mkdirs() }

    val adbImportBooksDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "books").apply { mkdirs() }

    private val onlineCacheRoot: File
        get() = File(context.filesDir, "online_cache").apply { mkdirs() }

    fun observeBooks(): Flow<List<BookEntity>> = bookDao.observeAllBooks()

    suspend fun getAllBooksSnapshot(): List<BookEntity> = withContext(Dispatchers.IO) {
        bookDao.getAllBooksSnapshot()
    }

    suspend fun getBook(bookId: Long): BookEntity? = withContext(Dispatchers.IO) {
        bookDao.getBookById(bookId)
    }

    suspend fun getChapters(bookId: Long): List<ChapterEntity> = withContext(Dispatchers.IO) {
        chapterDao.getChaptersForBook(bookId)
    }

    suspend fun getChapterAtIndex(bookId: Long, chapterIndex: Int): ChapterEntity? = withContext(Dispatchers.IO) {
        chapterDao.getChapter(bookId, chapterIndex)
    }

    fun observeBrowserHistory(): Flow<List<BrowserHistoryEntity>> = browserHistoryDao.observeHistory()

    suspend fun recordBrowserVisit(url: String, title: String) = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (cleanUrl.startsWith("http://", true) || cleanUrl.startsWith("https://", true)) {
            browserHistoryDao.upsert(
                BrowserHistoryEntity(
                    url = cleanUrl,
                    title = title.trim().ifBlank { cleanUrl.substringAfter("://").take(36) },
                    visitedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun deleteBrowserHistory(url: String) = withContext(Dispatchers.IO) {
        browserHistoryDao.deleteByUrl(url)
    }

    suspend fun clearBrowserHistory() = withContext(Dispatchers.IO) {
        browserHistoryDao.clearAll()
    }

    private val sampleBookVerifiedInSession = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun ensureSampleBookInstalled() = withContext(Dispatchers.IO) {
        if (sampleBookVerifiedInSession.get()) return@withContext
        val sampleFile = File(internalBooksDir, "腕阅上手指南.txt")
        if (!sampleFile.exists()) {
            context.assets.open("sample/welcome.txt").use { input ->
                sampleFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
        if (bookDao.getBookByFilePath(sampleFile.absolutePath) == null) {
            importLocalFile(sampleFile)
        }
        sampleBookVerifiedInSession.set(true)
    }

    suspend fun scanAndImportLocalBooks(): Int = withContext(Dispatchers.IO) {
        var imported = 0
        val dirs = listOf(internalBooksDir, adbImportBooksDir).distinctBy { it.absolutePath }
        for (dir in dirs) {
            val files = dir.listFiles().orEmpty()
            for (file in files) {
                if (!file.isFile) continue
                if (parsers.none { it.canHandle(file) }) continue
                if (bookDao.getBookByFilePath(file.absolutePath) != null) continue
                runCatching {
                    importLocalFile(file)
                    imported++
                }
            }
        }
        imported
    }

    suspend fun importPickedFile(sourceFile: File): BookEntity = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            throw IllegalArgumentException("文件不存在或无法读取")
        }
        if (parsers.none { it.canHandle(sourceFile) }) {
            throw IllegalArgumentException("目前仅支持 TXT 与 EPUB 格式")
        }
        val alreadyInsideApp =
            sourceFile.parentFile?.absolutePath == internalBooksDir.absolutePath ||
                sourceFile.parentFile?.absolutePath == adbImportBooksDir.absolutePath

        val targetFile = if (alreadyInsideApp) {
            sourceFile
        } else {
            val dest = File(internalBooksDir, sourceFile.name)
            if (!dest.exists() || dest.length() != sourceFile.length()) {
                sourceFile.inputStream().use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            dest
        }
        importLocalFile(targetFile)
    }

    suspend fun importFromContentUri(uri: Uri): BookEntity = withContext(Dispatchers.IO) {
        val displayName = resolveDisplayName(uri) ?: "导入书籍_${System.currentTimeMillis()}.txt"
        val safeName = displayName.replace(Regex("""[\\/:*?"<>|]"""), "_")
        val destFile = File(internalBooksDir, safeName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalArgumentException("无法打开所选文件")
        importLocalFile(destFile)
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        }.getOrNull()
    }

    suspend fun importLocalFile(file: File): BookEntity = withContext(Dispatchers.IO) {
        val parser = parsers.firstOrNull { it.canHandle(file) }
            ?: throw IllegalArgumentException("不支持的文件格式: ${file.name}")
        val meta = parser.parseMetadata(file)
        val format = if (file.extension.equals("epub", ignoreCase = true)) {
            BookFormat.EPUB
        } else {
            BookFormat.TXT
        }

        val existing = bookDao.getBookByFilePath(file.absolutePath)
        val safeChapterIndex = (existing?.currentChapterIndex ?: 0)
            .coerceIn(0, (meta.chapters.size - 1).coerceAtLeast(0))
        val bookEntity = BookEntity(
            id = existing?.id ?: 0L,
            title = meta.title,
            author = meta.author,
            format = format.name,
            origin = BookOrigin.LOCAL.name,
            filePath = file.absolutePath,
            charset = meta.charset,
            totalChapters = meta.chapters.size,
            currentChapterIndex = safeChapterIndex,
            currentCharOffset = existing?.currentCharOffset ?: 0,
            fileSizeBytes = file.length(),
            addedAt = existing?.addedAt ?: System.currentTimeMillis(),
            lastReadAt = existing?.lastReadAt ?: 0L
        )

        val bookId = bookDao.insertBook(bookEntity)
        chapterDao.replaceChaptersForBook(
            bookId,
            meta.chapters.map { ch ->
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = ch.chapterIndex,
                    title = ch.title,
                    startOffset = ch.startOffset,
                    endOffset = ch.endOffset,
                    href = ch.href
                )
            }
        )
        invalidateBookCache(bookId)
        bookEntity.copy(id = bookId)
    }

    /**
     * Phase 3: Adds an online search result to the watch bookshelf.
     * - Direct-download OPDS / WebDAV books are downloaded locally as EPUB/TXT for full offline reading.
     * - Chapter-streamed Legado rule books index their TOC into Room and cache chapters on demand.
     */
    suspend fun addOnlineBookToShelf(result: OnlineBookResult): BookEntity = withContext(Dispatchers.IO) {
        val source = sourceRepository.getSourceById(result.sourceId)
            ?: throw IllegalStateException("对应书源不存在或已被删除")

        if (result.isDirectDownload) {
            val downloadedFile = onlineSearchEngine.downloadDirectBook(source, result, internalBooksDir)
            val imported = importLocalFile(downloadedFile)
            return@withContext imported
        }

        val existing = bookDao.getOnlineBookByUrl(result.bookUrl)
        val chapters = onlineSearchEngine.fetchToc(source, result.bookUrl, result.tocUrl)
        if (chapters.isEmpty()) {
            throw IllegalStateException("未能从该书源解析到目录，建议尝试换源")
        }

        val onlineEntity = BookEntity(
            id = existing?.id ?: 0L,
            title = result.title,
            author = result.author.ifBlank { "未知作者" },
            format = BookFormat.ONLINE.name,
            origin = BookOrigin.ONLINE.name,
            filePath = "online://${source.id}/${result.bookUrl.hashCode()}",
            charset = "UTF-8",
            totalChapters = chapters.size,
            currentChapterIndex = (existing?.currentChapterIndex ?: 0).coerceIn(0, chapters.lastIndex),
            currentCharOffset = existing?.currentCharOffset ?: 0,
            fileSizeBytes = 0L,
            addedAt = existing?.addedAt ?: System.currentTimeMillis(),
            lastReadAt = existing?.lastReadAt ?: System.currentTimeMillis(),
            sourceId = source.id,
            bookUrl = result.bookUrl,
            tocUrl = result.tocUrl,
            intro = result.intro,
            lastChapterTitle = result.lastChapter.ifBlank { chapters.last().title }
        )

        val bookId = bookDao.insertBook(onlineEntity)
        chapterDao.replaceChaptersForBook(
            bookId,
            chapters.mapIndexed { idx, ch ->
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = idx,
                    title = ch.title,
                    href = ch.url
                )
            }
        )
        invalidateBookCache(bookId)
        onlineEntity.copy(id = bookId)
    }

    /**
     * Downloads an online book locally for full offline reading with persistent chapter-level
     * checkpoint resume:
     * - Direct-download OPDS / OpenLibrary / Archive books download their EPUB/TXT directly.
     * - Chapter-based sources (Zdic Guji, Wikisource, Legado) fetch chapters sequentially into a
     *   persistent `.body.part` file backed by [com.watchreader.engine.web.BookChapterDownloadStore].
     * - If stopped for any reason (manual pause, network drop, 3 consecutive failures, paywall,
     *   or process kill), exact chapter progress & `.body.part` are preserved so re-triggering
     *   resumes seamlessly from `nextChapterIndex` without re-downloading prior chapters.
     */
    suspend fun downloadOnlineBookOffline(
        result: OnlineBookResult,
        maxChapters: Int = 30,
        isCancelled: () -> Boolean = { false },
        onProgress: (completed: Int, total: Int, chapterTitle: String) -> Unit = { _, _, _ -> }
    ): BookEntity = withContext(Dispatchers.IO) {
        val source = sourceRepository.getSourceById(result.sourceId)
            ?: throw IllegalStateException("对应书源不存在或已被删除")

        if (result.isDirectDownload) {
            onProgress(0, 1, "正在下载 ${result.downloadFormat.ifBlank { "EPUB" }}...")
            val downloadedFile = onlineSearchEngine.downloadDirectBook(source, result, internalBooksDir)
            onProgress(1, 1, "正在导入书架...")
            return@withContext importLocalFile(downloadedFile)
        }

        val taskId = com.watchreader.engine.web.BookChapterDownloadStore.buildTaskId(
            kind = com.watchreader.engine.web.BookChapterDownloadCheckpoint.KIND_ONLINE_SOURCE,
            sourceUrl = result.bookUrl,
            sourceId = result.sourceId
        )
        val existingCp = com.watchreader.engine.web.BookChapterDownloadStore.findByTaskId(taskId)

        val targets: List<com.watchreader.engine.web.WebChapterLink> =
            if (existingCp != null && existingCp.chapters.isNotEmpty() && existingCp.nextChapterIndex > 0) {
                existingCp.chapters
            } else {
                onProgress(0, 1, "正在获取目录...")
                val chapters = onlineSearchEngine.fetchToc(source, result.bookUrl, result.tocUrl)
                if (chapters.isEmpty()) {
                    throw IllegalStateException("未能从该书源获取到章节目录")
                }
                val limit = if (maxChapters <= 0) {
                    com.watchreader.data.prefs.ReaderPreferences.MAX_ONLINE_DOWNLOAD_CHAPTERS
                } else {
                    maxChapters.coerceIn(1, com.watchreader.data.prefs.ReaderPreferences.MAX_ONLINE_DOWNLOAD_CHAPTERS)
                }
                val deduped = com.watchreader.engine.web.WebBookExtractor.deduplicateChapterLinks(
                    chapters.mapIndexed { i, ch ->
                        com.watchreader.engine.web.WebChapterLink(index = i, title = ch.title, url = ch.url)
                    }
                )
                deduped.take(limit)
            }

        val checkpointDir = File(internalBooksDir, ".book_checkpoints").apply { mkdirs() }
        val tempBodyFile = existingCp?.bodyTempFilePath
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: File(checkpointDir, "$taskId.body.part")
        tempBodyFile.parentFile?.mkdirs()

        val hasValidWatermark = existingCp != null &&
            (existingCp.committedBodyBytes <= 0L || tempBodyFile.length() >= existingCp.committedBodyBytes)
        val canAppend = existingCp != null &&
            existingCp.nextChapterIndex > 0 &&
            existingCp.savedChapters > 0 &&
            tempBodyFile.exists() &&
            tempBodyFile.length() > 0L &&
            hasValidWatermark

        if (canAppend && existingCp!!.committedBodyBytes > 0L &&
            tempBodyFile.length() > existingCp.committedBodyBytes
        ) {
            runCatching {
                java.io.RandomAccessFile(tempBodyFile, "rw").use { raf ->
                    raf.setLength(existingCp.committedBodyBytes)
                }
            }
        }

        var cursor = if (canAppend) existingCp!!.nextChapterIndex.coerceIn(0, targets.size) else 0
        var savedCount = if (canAppend) existingCp!!.savedChapters else 0
        var skipped = if (canAppend) existingCp!!.skippedChapters else 0
        var committedBytes = if (canAppend) {
            if (existingCp!!.committedBodyBytes > 0L) existingCp.committedBodyBytes else tempBodyFile.length()
        } else {
            0L
        }
        val completedUrls = LinkedHashSet<String>()
        if (canAppend) {
            existingCp!!.completedChapterUrls.forEach { completedUrls.add(it) }
            for (i in 0 until cursor) {
                completedUrls.add(com.watchreader.engine.web.WebBookExtractor.normalizeChapterUrlKey(targets[i].url))
            }
        }
        if (!canAppend && tempBodyFile.exists()) {
            runCatching { tempBodyFile.delete() }
        }

        var cp = com.watchreader.engine.web.BookChapterDownloadCheckpoint(
            taskId = taskId,
            kind = com.watchreader.engine.web.BookChapterDownloadCheckpoint.KIND_ONLINE_SOURCE,
            title = result.title,
            author = result.author,
            sourceName = result.sourceName,
            sourceUrl = result.bookUrl,
            sourceId = result.sourceId,
            chapters = targets,
            nextChapterIndex = cursor,
            savedChapters = savedCount,
            skippedChapters = skipped,
            committedBodyBytes = committedBytes,
            completedChapterUrls = completedUrls.toList(),
            bodyTempFilePath = tempBodyFile.absolutePath,
            status = com.watchreader.engine.web.BookChapterDownloadStatus.DOWNLOADING
        )
        com.watchreader.engine.web.BookChapterDownloadStore.upsert(cp)

        var stopReason: String? = null
        var stoppedStatus: com.watchreader.engine.web.BookChapterDownloadStatus? = null
        var consecutiveFailures = 0

        try {
            java.io.BufferedWriter(
                java.io.OutputStreamWriter(
                    java.io.FileOutputStream(tempBodyFile, canAppend),
                    StandardCharsets.UTF_8
                )
            ).use { bodyWriter ->
                while (cursor < targets.size) {
                    if (isCancelled()) {
                        stoppedStatus = com.watchreader.engine.web.BookChapterDownloadStatus.PAUSED
                        stopReason = "已暂停下载，已保留前 $savedCount 章进度（再次点击离线下载即可从第 ${cursor + 1} 章接续）"
                        break
                    }
                    val ch = targets[cursor]
                    val chUrlKey = com.watchreader.engine.web.WebBookExtractor.normalizeChapterUrlKey(ch.url)
                    if (chUrlKey in completedUrls) {
                        cursor++
                        continue
                    }
                    onProgress(cursor, targets.size, ch.title)
                    val attempt = runCatching {
                        onlineSearchEngine.fetchChapterContent(source, ch.url)
                    }
                    val err = attempt.exceptionOrNull()
                    if (err is com.watchreader.engine.source.PaywallStopException) {
                        stoppedStatus = com.watchreader.engine.web.BookChapterDownloadStatus.INTERRUPTED
                        stopReason = "${err.message ?: "遇到付费墙"}，已保留前 $savedCount 章进度（登录后可续下或导出已下章节）"
                        break
                    }
                    val text = attempt.getOrDefault("")
                    if (text.isNotBlank()) {
                        consecutiveFailures = 0
                        savedCount++
                        val heading = if (com.watchreader.engine.local.ChapterRegexMatcher.isChapterHeading(ch.title)) {
                            ch.title
                        } else {
                            "第${savedCount}章 ${ch.title}"
                        }
                        bodyWriter.write(heading)
                        bodyWriter.write("\n\n")
                        bodyWriter.write(text)
                        bodyWriter.write("\n\n")
                        bodyWriter.flush()
                        committedBytes = tempBodyFile.length()
                        completedUrls.add(chUrlKey)
                        cursor++
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures >= 3) {
                            stoppedStatus = com.watchreader.engine.web.BookChapterDownloadStatus.INTERRUPTED
                            stopReason = "连续抓取失败（停在第 ${cursor + 1} 章），已保留前 $savedCount 章进度，稍后可接续下载"
                            break
                        }
                        skipped++
                        cursor++
                    }

                    cp = cp.copy(
                        nextChapterIndex = cursor,
                        savedChapters = savedCount,
                        skippedChapters = skipped,
                        committedBodyBytes = committedBytes,
                        completedChapterUrls = completedUrls.toList(),
                        status = com.watchreader.engine.web.BookChapterDownloadStatus.DOWNLOADING
                    )
                    com.watchreader.engine.web.BookChapterDownloadStore.upsert(cp)
                    onProgress(cursor, targets.size, ch.title)
                    if (cursor < targets.size) {
                        kotlinx.coroutines.delay(150L)
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            com.watchreader.engine.web.BookChapterDownloadStore.upsert(
                cp.copy(
                    nextChapterIndex = cursor,
                    savedChapters = savedCount,
                    skippedChapters = skipped,
                    status = com.watchreader.engine.web.BookChapterDownloadStatus.INTERRUPTED,
                    stopReason = "下载被中断，已保留前 $savedCount 章进度（可从第 ${cursor + 1} 章续下）"
                )
            )
            throw ce
        }

        if (stoppedStatus != null) {
            val savedCp = cp.copy(
                nextChapterIndex = cursor,
                savedChapters = savedCount,
                skippedChapters = skipped,
                status = stoppedStatus!!,
                stopReason = stopReason.orEmpty()
            )
            com.watchreader.engine.web.BookChapterDownloadStore.upsert(savedCp)
            throw IllegalStateException(savedCp.stopReason)
        }

        if (savedCount == 0) {
            com.watchreader.engine.web.BookChapterDownloadStore.remove(taskId, deleteTempFile = true)
            throw IllegalStateException("章节正文下载失败，请检查网络或尝试换源")
        }

        // Use the exact same filename builder as WebBookExtractor.finalizePartialCheckpointToTxt
        // so partial import -> resume -> full completion ALWAYS updates the same bookshelf entry in-place!
        val outFile = com.watchreader.engine.web.WebBookExtractor.buildSafeTxtFile(internalBooksDir, result.title)
        outFile.parentFile?.mkdirs()
        outFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            writer.write("《${result.title}》\n")
            writer.write("作者：${result.author}\n")
            writer.write("来源：${result.sourceName} · 已下载 $savedCount 章")
            writer.write("\n========================================\n\n")
            tempBodyFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    writer.write(buf, 0, n)
                }
            }
        }
        com.watchreader.engine.web.BookChapterDownloadStore.remove(taskId, deleteTempFile = true)
        importLocalFile(outFile)
    }

    suspend fun readChapterContent(book: BookEntity, chapter: ChapterEntity): String =
        withContext(Dispatchers.IO) {
            val key = cacheKey(book.id, chapter.chapterIndex)
            chapterTextCache.get(key)?.let { return@withContext it }

            if (!book.isOnlineBook) {
                val file = File(book.filePath)
                val parser = parsers.firstOrNull { it.canHandle(file) }
                    ?: return@withContext "无法解析该文件格式"
                val content = parser.readChapterContent(
                    file = file,
                    chapterIndex = chapter.chapterIndex,
                    startOffset = chapter.startOffset,
                    endOffset = chapter.endOffset,
                    href = chapter.href,
                    charsetName = book.charset
                )
                chapterTextCache.put(key, content)
                return@withContext content
            }

            // Online book: serve from local chapter cache if already downloaded
            val cacheFile = chapterCacheFile(book.id, chapter.chapterIndex)
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                val cached = cacheFile.readText(StandardCharsets.UTF_8)
                chapterTextCache.put(key, cached)
                return@withContext cached
            }

            val source = sourceRepository.getSourceById(book.sourceId)
                ?: throw IllegalStateException("书源已删除，请在菜单中「换源」")
            val content = onlineSearchEngine.fetchChapterContent(source, chapter.href)
            if (content.isBlank()) {
                throw IllegalStateException("本章正文为空（可点下方「强制深度读取」或「网页直看」直接查看）")
            }
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeText(content, StandardCharsets.UTF_8)
            chapterTextCache.put(key, content)
            content
        }

    /**
     * Force-fetches an online chapter bypassing stale caches and broken source CSS/JS rules,
     * using aggressive deep HTML/script/visible-text extraction.
     */
    suspend fun forceReadChapterContent(book: BookEntity, chapter: ChapterEntity): String =
        withContext(Dispatchers.IO) {
            if (!book.isOnlineBook) {
                return@withContext readChapterContent(book, chapter)
            }
            val source = sourceRepository.getSourceById(book.sourceId)
                ?: throw IllegalStateException("书源已删除，请尝试「网页直看」或「在线换源」")
            val content = onlineSearchEngine.forceFetchChapterContent(
                source = source,
                chapterUrl = chapter.href,
                expectedBookTitle = book.title,
                expectedChapterTitle = chapter.title
            )
            if (content.isBlank()) {
                throw IllegalStateException("静态页面未检测到原小说正文（已过滤非正文与推荐内容；可能为 JS 动态渲染），请点「网页直看 / JS 抓取」")
            }
            saveManualOnlineChapterContent(book.id, chapter.chapterIndex, content)
            content
        }

    /**
     * Atomically saves rescued chapter text (from force-read or in-app WebView live DOM capture)
     * to both disk chapter cache and in-memory LRU cache.
     */
    suspend fun saveManualOnlineChapterContent(
        bookId: Long,
        chapterIndex: Int,
        content: String
    ) = withContext(Dispatchers.IO) {
        val clean = content.trim()
        if (clean.isEmpty()) return@withContext
        val targetFile = chapterCacheFile(bookId, chapterIndex)
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "$chapterIndex.txt.tmp")
        tmpFile.writeText(clean, StandardCharsets.UTF_8)
        if (targetFile.exists() && !tmpFile.renameTo(targetFile)) {
            targetFile.writeText(clean, StandardCharsets.UTF_8)
            tmpFile.delete()
        } else if (!targetFile.exists()) {
            tmpFile.renameTo(targetFile)
        }
        chapterTextCache.put(cacheKey(bookId, chapterIndex), clean)
        ChapterRescueBus.publish(bookId, chapterIndex, clean)
    }

    /**
     * Silently prefetches the next [count] online chapters to local cache so flipping chapters
     * stays snappy and survives brief Wi-Fi dropouts.
     */
    suspend fun prefetchNextOnlineChapters(
        book: BookEntity,
        chapters: List<ChapterEntity>,
        currentIndex: Int,
        count: Int = 2
    ) = withContext(Dispatchers.IO) {
        if (!book.isOnlineBook) return@withContext
        val source = sourceRepository.getSourceById(book.sourceId) ?: return@withContext
        for (offset in 1..count) {
            val targetIdx = currentIndex + offset
            if (targetIdx !in chapters.indices) break
            val cacheFile = chapterCacheFile(book.id, targetIdx)
            if (cacheFile.exists() && cacheFile.length() > 0L) continue
            runCatching {
                val content = onlineSearchEngine.fetchChapterContent(source, chapters[targetIdx].href)
                if (content.isNotBlank()) {
                    cacheFile.parentFile?.mkdirs()
                    cacheFile.writeText(content, StandardCharsets.UTF_8)
                }
            }
        }
    }

    suspend fun refreshOnlineBookToc(bookId: Long): Int = withContext(Dispatchers.IO) {
        val book = bookDao.getBookById(bookId) ?: throw IllegalStateException("书籍不存在")
        if (!book.isOnlineBook) return@withContext book.totalChapters
        val source = sourceRepository.getSourceById(book.sourceId)
            ?: throw IllegalStateException("原书源已删除，请换源")
        val chapters = onlineSearchEngine.fetchToc(source, book.bookUrl, book.tocUrl)
        if (chapters.isEmpty()) throw IllegalStateException("刷新目录失败或目录为空")

        chapterDao.deleteChaptersForBook(bookId)
        chapterDao.insertChapters(
            chapters.mapIndexed { idx, ch ->
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = idx,
                    title = ch.title,
                    href = ch.url
                )
            }
        )
        bookDao.updateOnlineBookSource(
            bookId = bookId,
            sourceId = source.id,
            bookUrl = book.bookUrl,
            tocUrl = book.tocUrl,
            totalChapters = chapters.size,
            lastChapterTitle = chapters.last().title
        )
        chapters.size
    }

    suspend fun switchOnlineBookSource(bookId: Long, candidate: OnlineBookResult): BookEntity =
        withContext(Dispatchers.IO) {
            val book = bookDao.getBookById(bookId) ?: throw IllegalStateException("书籍不存在")
            val newSource = sourceRepository.getSourceById(candidate.sourceId)
                ?: throw IllegalStateException("目标书源不存在")
            val chapters = onlineSearchEngine.fetchToc(newSource, candidate.bookUrl, candidate.tocUrl)
            if (chapters.isEmpty()) {
                throw IllegalStateException("目标书源目录为空，换源失败")
            }

            // Clear stale cached chapters from old source
            File(onlineCacheRoot, bookId.toString()).deleteRecursively()

            chapterDao.deleteChaptersForBook(bookId)
            chapterDao.insertChapters(
                chapters.mapIndexed { idx, ch ->
                    ChapterEntity(
                        bookId = bookId,
                        chapterIndex = idx,
                        title = ch.title,
                        href = ch.url
                    )
                }
            )
            val clampedIdx = book.currentChapterIndex.coerceIn(0, chapters.lastIndex)
            bookDao.updateOnlineBookSource(
                bookId = bookId,
                sourceId = newSource.id,
                bookUrl = candidate.bookUrl,
                tocUrl = candidate.tocUrl,
                totalChapters = chapters.size,
                lastChapterTitle = chapters.last().title
            )
            bookDao.updateReadingProgress(bookId, clampedIdx, 0)
            bookDao.getBookById(bookId) ?: book
        }

    suspend fun saveProgress(bookId: Long, chapterIndex: Int, charOffset: Int) =
        withContext(Dispatchers.IO) {
            bookDao.updateReadingProgress(
                bookId = bookId,
                chapterIndex = chapterIndex,
                charOffset = charOffset
            )
        }

    /**
     * Application-scoped fire-and-forget progress persistence so exiting ReaderScreen or
     * cancelling ViewModelScope NEVER drops the user's saved reading position.
     */
    fun saveProgressFireAndForget(bookId: Long, chapterIndex: Int, charOffset: Int) {
        persistScope.launch {
            runCatching {
                bookDao.updateReadingProgress(
                    bookId = bookId,
                    chapterIndex = chapterIndex.coerceAtLeast(0),
                    charOffset = charOffset.coerceAtLeast(0),
                    lastReadAt = System.currentTimeMillis()
                )
            }
        }
    }

    /**
     * Re-splits an existing book's chapter index safely (works for local/downloaded TXT & EPUB
     * as well as online books):
     * - Never modifies or deletes original book file content.
     * - Validates non-empty chapter extraction before atomically replacing chapters in Room,
     *   guaranteeing idempotency and preventing duplicate/corrupted chapters or data loss.
     * - Preserves reading progress by byte offset (TXT), matching title, or proportional ratio.
     */
    suspend fun reSplitBookChapters(bookId: Long): ReSplitBookResult = withContext(Dispatchers.IO) {
        val book = bookDao.getBookById(bookId) ?: throw IllegalStateException("书籍不存在")
        val oldChapters = chapterDao.getChaptersForBook(bookId)
        val oldIndex = book.currentChapterIndex.coerceAtLeast(0)

        val newEntities: List<ChapterEntity> = if (!book.isOnlineBook) {
            val file = File(book.filePath)
            if (!file.exists()) throw IllegalStateException("本地书籍文件不存在，无法再次分章")
            val parser = parsers.firstOrNull { it.canHandle(file) }
                ?: throw IllegalStateException("不支持的本地文件格式")
            val meta = parser.parseMetadata(file)
            if (meta.chapters.isEmpty()) {
                throw IllegalStateException("重新分章结果为空，已保留原有章节结构以防数据丢失")
            }
            meta.chapters.mapIndexed { idx, ch ->
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = idx,
                    title = ch.title.trim().ifBlank { "第${idx + 1}章" },
                    startOffset = ch.startOffset,
                    endOffset = ch.endOffset,
                    href = ch.href
                )
            }
        } else {
            val source = sourceRepository.getSourceById(book.sourceId)
                ?: throw IllegalStateException("对应在线书源已删除，请先换源后再重分章")
            val remote = onlineSearchEngine.fetchToc(source, book.bookUrl, book.tocUrl)
            val deduped = LinkedHashMap<String, com.watchreader.engine.source.OnlineChapterItem>()
            for (ch in remote) {
                val key = ch.url.trim().ifBlank { ch.title.trim() }
                if (key.isNotEmpty() && !deduped.containsKey(key)) {
                    deduped[key] = ch
                }
            }
            if (deduped.isEmpty()) {
                throw IllegalStateException("未获取到有效在线章节，已保留原有目录")
            }
            deduped.values.mapIndexed { idx, ch ->
                ChapterEntity(
                    bookId = bookId,
                    chapterIndex = idx,
                    title = ch.title.trim().ifBlank { "第${idx + 1}章" },
                    href = ch.url
                )
            }
        }

        val preservedIndex = resolvePreservedChapterIndex(
            oldChapters = oldChapters,
            oldChapterIndex = oldIndex,
            newChapters = newEntities
        )

        chapterDao.replaceChaptersForBook(bookId, newEntities)
        bookDao.updateTotalChapters(bookId, newEntities.size)
        bookDao.updateReadingProgress(bookId, preservedIndex, 0)
        invalidateBookCache(bookId)
        ReSplitBookResult(
            totalChapters = newEntities.size,
            preservedChapterIndex = preservedIndex
        )
    }

    suspend fun reSplitLocalBook(bookId: Long): Int = reSplitBookChapters(bookId).totalChapters

    companion object {
        /**
         * Maps the user's previous reading chapter index onto a newly re-split chapter list:
         * 1. Byte-offset containment (for local TXT books where startOffset/endOffset are real byte positions).
         * 2. Normalized chapter title match (for EPUB / online books).
         * 3. Proportional progress fallback (clamped safely to valid bounds).
         */
        fun resolvePreservedChapterIndex(
            oldChapters: List<ChapterEntity>,
            oldChapterIndex: Int,
            newChapters: List<ChapterEntity>
        ): Int {
            if (newChapters.isEmpty()) return 0
            val newLast = newChapters.lastIndex
            if (oldChapters.isEmpty()) return oldChapterIndex.coerceIn(0, newLast)

            val oldCh = oldChapters.getOrNull(oldChapterIndex.coerceIn(0, oldChapters.lastIndex))
                ?: return oldChapterIndex.coerceIn(0, newLast)

            // 1. Byte offset mapping for TXT books
            val hasByteOffsets = oldCh.endOffset > oldCh.startOffset &&
                newChapters.any { it.endOffset > it.startOffset }
            if (hasByteOffsets) {
                val anchorOffset = oldCh.startOffset
                val byOffset = newChapters.indexOfFirst { anchorOffset in it.startOffset until it.endOffset }
                if (byOffset >= 0) return byOffset
                val nearest = newChapters.indexOfLast { it.startOffset <= anchorOffset }
                if (nearest >= 0) return nearest
            }

            // 2. Normalized title match
            val oldNormTitle = oldCh.title.trim().replace(Regex("""\s+"""), "")
            if (oldNormTitle.isNotEmpty()) {
                val byTitle = newChapters.indexOfFirst {
                    it.title.trim().replace(Regex("""\s+"""), "").equals(oldNormTitle, ignoreCase = true)
                }
                if (byTitle >= 0) return byTitle
            }

            // 3. Proportional progress mapping
            val oldLast = oldChapters.lastIndex.coerceAtLeast(1)
            val ratio = (oldChapterIndex.coerceIn(0, oldChapters.lastIndex).toFloat() / oldLast.toFloat())
            return kotlin.math.round(ratio * newLast.toFloat()).toInt().coerceIn(0, newLast)
        }
    }

    suspend fun deleteBook(book: BookEntity, deleteSourceFile: Boolean = false) =
        withContext(Dispatchers.IO) {
            bookDao.deleteBookById(book.id)
            if (book.isOnlineBook) {
                File(onlineCacheRoot, book.id.toString()).deleteRecursively()
            } else if (deleteSourceFile) {
                runCatching { File(book.filePath).delete() }
            }
        }

    suspend fun deleteBookById(bookId: Long, deleteSourceFile: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val book = bookDao.getBookById(bookId) ?: return@withContext false
            deleteBook(book, deleteSourceFile)
            true
        }

    /**
     * Phase 4: Batch caches the next [count] chapters of an online book to local cache for
     * offline commuting, stopping cleanly if a paywall is encountered.
     */
    suspend fun cacheUpcomingOnlineChapters(
        book: BookEntity,
        chapters: List<ChapterEntity>,
        startIndex: Int,
        count: Int,
        onProgress: (done: Int, total: Int, title: String) -> Unit = { _, _, _ -> }
    ): Pair<Int, String?> = withContext(Dispatchers.IO) {
        if (!book.isOnlineBook) return@withContext 0 to null
        val source = sourceRepository.getSourceById(book.sourceId)
            ?: throw IllegalStateException("书源已删除，请先在线换源")

        val endExclusive = minOf(chapters.size, startIndex + count.coerceIn(1, 100))
        if (startIndex >= endExclusive) return@withContext 0 to null
        val total = endExclusive - startIndex
        var cachedCount = 0
        var stopNote: String? = null

        for (i in startIndex until endExclusive) {
            val ch = chapters[i]
            val step = i - startIndex
            onProgress(step, total, ch.title)
            val cacheFile = chapterCacheFile(book.id, ch.chapterIndex)
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                cachedCount++
                onProgress(step + 1, total, ch.title)
                continue
            }
            val res = runCatching { onlineSearchEngine.fetchChapterContent(source, ch.href) }
            val err = res.exceptionOrNull()
            if (err is com.watchreader.engine.source.PaywallStopException) {
                stopNote = "遇到付费墙，已自动停止"
                break
            }
            val text = res.getOrDefault("")
            if (text.isNotBlank()) {
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeText(text, StandardCharsets.UTF_8)
                cachedCount++
            }
            onProgress(step + 1, total, ch.title)
            if (i + 1 < endExclusive) {
                kotlinx.coroutines.delay(140L)
            }
        }
        cachedCount to stopNote
    }

    data class StorageUsageInfo(
        val localBooksBytes: Long,
        val localBookFilesCount: Int,
        val onlineCacheBytes: Long,
        val onlineCacheFilesCount: Int,
        val webViewCacheBytes: Long
    ) {
        val totalBytes: Long get() = localBooksBytes + onlineCacheBytes + webViewCacheBytes
    }

    suspend fun inspectStorageUsage(): StorageUsageInfo = withContext(Dispatchers.IO) {
        val (booksBytes, booksCount) = measureDirectory(internalBooksDir)
        val (cacheBytes, cacheCount) = measureDirectory(onlineCacheRoot)
        val webViewDir = File(context.dataDir, "app_webview")
        val httpCacheDir = context.cacheDir
        val (wvBytes, _) = measureDirectory(webViewDir)
        val (appCacheBytes, _) = measureDirectory(httpCacheDir)
        StorageUsageInfo(
            localBooksBytes = booksBytes,
            localBookFilesCount = booksCount,
            onlineCacheBytes = cacheBytes,
            onlineCacheFilesCount = cacheCount,
            webViewCacheBytes = wvBytes + appCacheBytes
        )
    }

    suspend fun clearOnlineChapterCache(): Long = withContext(Dispatchers.IO) {
        val (before, _) = measureDirectory(onlineCacheRoot)
        onlineCacheRoot.listFiles()?.forEach { it.deleteRecursively() }
        before
    }

    suspend fun clearBrowserAndAppCache(): Long = withContext(Dispatchers.IO) {
        val webViewCache = File(context.dataDir, "app_webview/Default/Cache")
        val webViewCodeCache = File(context.dataDir, "app_webview/Default/Code Cache")
        val (b1, _) = measureDirectory(webViewCache)
        val (b2, _) = measureDirectory(webViewCodeCache)
        val (b3, _) = measureDirectory(context.cacheDir)
        runCatching { webViewCache.deleteRecursively() }
        runCatching { webViewCodeCache.deleteRecursively() }
        runCatching { context.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
        b1 + b2 + b3
    }

    private fun measureDirectory(dir: File): Pair<Long, Int> {
        if (!dir.exists()) return 0L to 0
        var bytes = 0L
        var files = 0
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                bytes += f.length()
                files++
            }
        }
        return bytes to files
    }

    private fun chapterCacheFile(bookId: Long, chapterIndex: Int): File {
        return File(File(onlineCacheRoot, bookId.toString()), "$chapterIndex.txt")
    }

    fun isOnlineChapterCached(bookId: Long, chapterIndex: Int): Boolean {
        val f = chapterCacheFile(bookId, chapterIndex)
        return f.exists() && f.length() > 0L
    }

    fun countCachedOnlineChapters(bookId: Long, startIndex: Int, endIndex: Int): Int {
        if (endIndex < startIndex) return 0
        val bookDir = File(onlineCacheRoot, bookId.toString())
        if (!bookDir.exists()) return 0
        var count = 0
        for (idx in startIndex..endIndex) {
            val f = File(bookDir, "$idx.txt")
            if (f.exists() && f.length() > 0L) count++
        }
        return count
    }

    /**
     * Fetches a single online chapter and persists it atomically via a temporary `.tmp` file
     * so sudden watch shutdowns or network drops never leave half-written corrupt chapter files.
     */
    suspend fun fetchAndCacheOnlineChapterAtomic(
        book: BookEntity,
        chapter: ChapterEntity,
        warmMemoryCache: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        if (!book.isOnlineBook) return@withContext false
        val targetFile = chapterCacheFile(book.id, chapter.chapterIndex)
        if (targetFile.exists() && targetFile.length() > 0L) {
            if (warmMemoryCache) {
                runCatching {
                    val cached = targetFile.readText(StandardCharsets.UTF_8)
                    chapterTextCache.put(cacheKey(book.id, chapter.chapterIndex), cached)
                }
            }
            return@withContext true
        }
        val source = sourceRepository.getSourceById(book.sourceId)
            ?: throw IllegalStateException("书源已删除，请先在线换源")
        val content = onlineSearchEngine.fetchChapterContent(source, chapter.href)
        if (content.isBlank()) return@withContext false

        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${chapter.chapterIndex}.txt.tmp")
        tmpFile.writeText(content, StandardCharsets.UTF_8)
        if (targetFile.exists() && !tmpFile.renameTo(targetFile)) {
            targetFile.writeText(content, StandardCharsets.UTF_8)
            tmpFile.delete()
        } else if (!targetFile.exists()) {
            tmpFile.renameTo(targetFile)
        }

        if (warmMemoryCache) {
            chapterTextCache.put(cacheKey(book.id, chapter.chapterIndex), content)
        }
        true
    }

    fun clearOnlineCacheForBook(bookId: Long) {
        invalidateBookCache(bookId)
        File(onlineCacheRoot, bookId.toString()).deleteRecursively()
    }

    fun asOnlineChapterDownloadDelegate(): OnlineChapterDownloadDelegate {
        val repo = this
        return object : OnlineChapterDownloadDelegate {
            override suspend fun getBook(bookId: Long): BookEntity? = repo.getBook(bookId)
            override suspend fun getChapters(bookId: Long): List<ChapterEntity> = repo.getChapters(bookId)
            override fun isChapterCached(bookId: Long, chapterIndex: Int): Boolean =
                repo.isOnlineChapterCached(bookId, chapterIndex)

            override fun countCachedChapters(bookId: Long, startIndex: Int, endIndex: Int): Int =
                repo.countCachedOnlineChapters(bookId, startIndex, endIndex)

            override suspend fun fetchAndCacheChapter(
                book: BookEntity,
                chapter: ChapterEntity,
                warmMemoryCache: Boolean
            ): Boolean = repo.fetchAndCacheOnlineChapterAtomic(book, chapter, warmMemoryCache)

            override fun deleteCachedChaptersForBook(bookId: Long) = repo.clearOnlineCacheForBook(bookId)
        }
    }
}

/**
 * Thread-safe bounded LRU chapter text cache with dynamic capacity limit and trim-memory clear().
 */
internal class ChapterMemoryLruCache(
    private val maxEntriesProvider: () -> Int
) {
    private val lock = Any()
    private val map = object : LinkedHashMap<String, String>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > maxEntriesProvider().coerceAtLeast(1)
        }
    }

    fun get(key: String): String? = synchronized(lock) { map[key] }

    fun put(key: String, value: String) {
        synchronized(lock) { map[key] = value }
    }

    fun invalidateBook(bookId: Long) {
        val prefix = "$bookId:"
        synchronized(lock) {
            map.keys.removeAll { it.startsWith(prefix) }
        }
    }

    fun clear(): Int = synchronized(lock) {
        val prev = map.size
        map.clear()
        prev
    }

    fun size(): Int = synchronized(lock) { map.size }
}
