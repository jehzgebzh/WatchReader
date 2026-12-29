package com.watchreader.engine.source

import com.google.gson.Gson
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.device.WatchPerfProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private data class SourceSearchBatch(
    val sourceName: String,
    val items: List<OnlineBookResult>,
    val errorSummary: String? = null
)

/**
 * Watch-friendly aggregated online search engine with concurrency throttling (Semaphore=3)
 * and per-source timeout (16s) plus clear error diagnostics so failures are never silently hidden.
 */
class OnlineSearchEngine {

    private val gson = Gson()
    private val legadoProvider = LegadoSourceProvider()
    private val opdsProvider = OpdsProvider()
    private val archiveOrgProvider = ArchiveOrgProvider()
    private val providers: Map<SourceType, OnlineBookProvider> = mapOf(
        SourceType.LEGADO to legadoProvider,
        SourceType.LEGADO_WEB to LegadoWebServiceProvider(),
        SourceType.ZONGHENG_FREE to ZonghengFreeProvider(),
        SourceType.SFACG_FREE to SfacgFreeProvider(),
        SourceType.OPDS to opdsProvider,
        SourceType.WEBDAV to WebDavProvider(),
        SourceType.WIKISOURCE to WikisourceProvider(),
        SourceType.ARCHIVE_ORG to archiveOrgProvider,
        SourceType.OPEN_LIBRARY to OpenLibraryProvider(),
        SourceType.SYOSETU to SyosetuProvider(),
        SourceType.CUSTOM_WEBSITE to GenericWebsiteProvider()
    )

    companion object {
        private const val MAX_CONCURRENT_SOURCES = 4
        private const val PER_SOURCE_TIMEOUT_MS = 9_500L
        /** Coalesce intermediate search UI updates so 24-48 source callbacks don't thrash LazyColumn recomposition */
        private const val MIN_UI_EMIT_INTERVAL_MS = 180L
        /** Protect watch CPU/RAM/battery when user enables dozens or hundreds of sources simultaneously */
        const val MAX_UNPINNED_SOURCES_PER_SEARCH = 24
        const val MAX_SIMILAR_SOURCES_PER_SEARCH = 16
    }

    /**
     * Selects and prioritizes the sources to query for a single search pass, protecting
     * resource-constrained smartwatches from unbounded fan-out while never clipping pinned single-source searches.
     */
    internal fun selectSourcesForSearch(
        sources: List<BookSourceEntity>,
        maxCount: Int = MAX_UNPINNED_SOURCES_PER_SEARCH
    ): Pair<List<BookSourceEntity>, Boolean> {
        val ordered = sources.sortedWith(
            compareBy<BookSourceEntity> { it.hasUnsupportedJs }
                .thenBy { sourceSpeedPriority(it) }
                .thenByDescending { it.addedAt }
        )
        return if (ordered.size > maxCount) {
            ordered.take(maxCount) to true
        } else {
            ordered to false
        }
    }

    fun searchStreaming(
        sources: List<BookSourceEntity>,
        keyword: String,
        filterMode: SearchFilterMode,
        weights: BookSelectionWeights = BookSelectionWeights.DEFAULT
    ): Flow<SearchProgressEvent> = flow {
        val cleanKeyword = keyword.trim()
        if (cleanKeyword.isEmpty() || sources.isEmpty()) {
            emit(
                SearchProgressEvent(
                    results = emptyList(),
                    completedSources = 0,
                    totalSources = sources.size,
                    finished = true,
                    warningMessage = if (sources.isEmpty()) "请先启用或导入至少一个书源" else null
                )
            )
            return@flow
        }

        val activeFanOut = WatchPerfProfile.current.searchFanOutLimit.coerceIn(1, MAX_UNPINNED_SOURCES_PER_SEARCH)
        val activeConcurrency = WatchPerfProfile.current.searchConcurrentThreads.coerceIn(1, MAX_CONCURRENT_SOURCES)
        val (orderedSources, wasCapped) = selectSourcesForSearch(sources, activeFanOut)
        val queriesToRun = buildSearchQueries(cleanKeyword, filterMode)
        val total = orderedSources.size * queriesToRun.size
        val capNotice = if (wasCapped) {
            "已启用 ${sources.size} 源，为防手表卡顿优先检索前 ${orderedSources.size} 源（可在书源管理锁定单源）"
        } else null
        emit(SearchProgressEvent(emptyList(), 0, total, finished = false, warningMessage = capNotice))

        val channel = Channel<SourceSearchBatch>(Channel.UNLIMITED)
        val semaphore = Semaphore(activeConcurrency)

        coroutineScope {
            val producer = launch(Dispatchers.IO) {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                for (qTerm in queriesToRun) {
                    val effectiveMode = if (filterMode == SearchFilterMode.SIMILAR_CONTENT) {
                        SearchFilterMode.ALL
                    } else {
                        filterMode
                    }
                    for (source in orderedSources) {
                        jobs.add(
                            async {
                                semaphore.withPermit {
                                    val type = parseSourceType(source.type)
                                    val provider = providers[type]
                                    val batch = if (provider != null) {
                                        val timed = withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                                            runCatching { provider.search(source, qTerm, effectiveMode) }
                                        }
                                        when {
                                            timed == null -> SourceSearchBatch(
                                                sourceName = source.name,
                                                items = emptyList(),
                                                errorSummary = "${source.name} 响应超时"
                                            )
                                            timed.isFailure -> SourceSearchBatch(
                                                sourceName = source.name,
                                                items = emptyList(),
                                                errorSummary = "${source.name}：${formatReadableError(timed.exceptionOrNull())}"
                                            )
                                            else -> SourceSearchBatch(
                                                sourceName = source.name,
                                                items = timed.getOrDefault(emptyList())
                                            )
                                        }
                                    } else {
                                        SourceSearchBatch(source.name, emptyList())
                                    }
                                    channel.send(batch)
                                }
                            }
                        )
                    }
                }
                jobs.awaitAll()
                channel.close()
            }

            val merged = mutableListOf<OnlineBookResult>()
            val seenKeys = HashSet<String>()
            val errors = LinkedHashSet<String>()
            var completed = 0
            var lastEmitMs = 0L
            var hasEmittedNonEmpty = false
            var lastSorted: List<OnlineBookResult> = emptyList()
            var dirtySinceLastSort = false

            for (batch in channel) {
                completed++
                if (!batch.errorSummary.isNullOrBlank()) {
                    errors.add(batch.errorSummary)
                }
                var addedCount = 0
                for (item in batch.items) {
                    // Enforce strict exact author matching across ALL providers in AUTHOR mode
                    if (filterMode == SearchFilterMode.AUTHOR &&
                        !SearchResultFilter.matchesAuthorExact(item.author, cleanKeyword)
                    ) {
                        continue
                    }
                    val key = "${item.sourceId}|${item.bookUrl}"
                    if (seenKeys.add(key)) {
                        merged.add(item.copy(workCategory = WorkCategoryClassifier.classify(item, cleanKeyword)))
                        addedCount++
                    }
                }
                if (addedCount > 0) dirtySinceLastSort = true
                val isDone = completed >= total
                val nowMs = System.currentTimeMillis()
                val shouldEmitFirstHits = !hasEmittedNonEmpty && merged.isNotEmpty()
                val shouldEmit = isDone || shouldEmitFirstHits || (nowMs - lastEmitMs >= MIN_UI_EMIT_INTERVAL_MS)
                if (!shouldEmit) continue

                if (dirtySinceLastSort) {
                    val annotated = SimilarBookMatcher.annotateMatchTags(merged, cleanKeyword, filterMode)
                    lastSorted = annotated.sortedByDescending {
                        SearchResultFilter.relevanceScore(it, cleanKeyword, filterMode, weights)
                    }
                    dirtySinceLastSort = false
                }
                if (lastSorted.isNotEmpty()) hasEmittedNonEmpty = true
                lastEmitMs = nowMs

                val warning = when {
                    isDone && lastSorted.isEmpty() && errors.isNotEmpty() -> errors.take(2).joinToString("；")
                    wasCapped -> capNotice
                    else -> null
                }
                emit(
                    SearchProgressEvent(
                        results = lastSorted,
                        completedSources = completed,
                        totalSources = total,
                        finished = isDone,
                        warningMessage = warning
                    )
                )
            }
            producer.join()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Cross-source discovery for books with similar titles or similar content/themes to [seedBook].
     */
    fun searchSimilarBooksStreaming(
        sources: List<BookSourceEntity>,
        seedBook: OnlineBookResult,
        byContent: Boolean
    ): Flow<SearchProgressEvent> = flow {
        val queries = SimilarBookMatcher.buildSeedExpansionQueries(seedBook, byContent)
        if (queries.isEmpty() || sources.isEmpty()) {
            emit(SearchProgressEvent(emptyList(), 0, 0, finished = true, warningMessage = "暂无可检索书源"))
            return@flow
        }
        val activeFanOut = WatchPerfProfile.current.searchFanOutLimit.coerceIn(1, MAX_SIMILAR_SOURCES_PER_SEARCH)
        val activeConcurrency = WatchPerfProfile.current.searchConcurrentThreads.coerceIn(1, MAX_CONCURRENT_SOURCES)
        val (cappedSources, _) = selectSourcesForSearch(sources, activeFanOut)
        val total = cappedSources.size * queries.size
        emit(SearchProgressEvent(emptyList(), 0, total, finished = false))

        val channel = Channel<SourceSearchBatch>(Channel.UNLIMITED)
        val semaphore = Semaphore(activeConcurrency)
        val seedKey = "${seedBook.sourceId}|${seedBook.bookUrl}"

        coroutineScope {
            val producer = launch(Dispatchers.IO) {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                for (qTerm in queries) {
                    for (source in cappedSources) {
                        jobs.add(
                            async {
                                semaphore.withPermit {
                                    val provider = providers[parseSourceType(source.type)]
                                    val items = if (provider != null) {
                                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                                            runCatching { provider.search(source, qTerm, SearchFilterMode.ALL) }
                                                .getOrDefault(emptyList())
                                        }.orEmpty()
                                    } else {
                                        emptyList()
                                    }
                                    channel.send(SourceSearchBatch(source.name, items))
                                }
                            }
                        )
                    }
                }
                jobs.awaitAll()
                channel.close()
            }

            val merged = mutableListOf<OnlineBookResult>()
            val seenKeys = HashSet<String>().apply { add(seedKey) }
            var completed = 0
            var lastEmitMs = 0L
            var hasEmittedNonEmpty = false
            var lastDecorated: List<OnlineBookResult> = emptyList()
            var dirtySinceLastScore = false

            for (batch in channel) {
                completed++
                var addedCount = 0
                for (item in batch.items) {
                    val key = "${item.sourceId}|${item.bookUrl}"
                    if (seenKeys.add(key)) {
                        merged.add(item)
                        addedCount++
                    }
                }
                if (addedCount > 0) dirtySinceLastScore = true
                val isDone = completed >= total
                val nowMs = System.currentTimeMillis()
                val shouldEmit = isDone || (!hasEmittedNonEmpty && merged.isNotEmpty()) ||
                    (nowMs - lastEmitMs >= MIN_UI_EMIT_INTERVAL_MS)
                if (!shouldEmit) continue

                if (dirtySinceLastScore) {
                    val scored = if (byContent) {
                        SimilarBookMatcher.findSimilarContentBooks(seedBook, merged, limit = 20)
                    } else {
                        SimilarBookMatcher.findSimilarTitleBooks(seedBook, merged, limit = 20)
                    }
                    lastDecorated = scored.map { m ->
                        m.book.copy(matchTag = m.reason, similarityScore = m.score)
                    }
                    dirtySinceLastScore = false
                }
                if (lastDecorated.isNotEmpty()) hasEmittedNonEmpty = true
                lastEmitMs = nowMs
                emit(
                    SearchProgressEvent(
                        results = lastDecorated,
                        completedSources = completed,
                        totalSources = total,
                        finished = isDone
                    )
                )
            }
            producer.join()
        }
    }.flowOn(Dispatchers.IO)

    private fun buildSearchQueries(cleanKeyword: String, mode: SearchFilterMode): List<String> {
        val list = LinkedHashSet<String>()
        list.add(cleanKeyword)
        when (mode) {
            SearchFilterMode.SIMILAR_CONTENT -> {
                SimilarBookMatcher.expandSimilarQueries(cleanKeyword, mode).forEach { list.add(it) }
            }
            SearchFilterMode.TITLE, SearchFilterMode.ALL -> {
                // Add 1 core title stem for long titles (>=4 chars) to surface similar titles/editions
                val norm = SimilarBookMatcher.normalizeTitle(cleanKeyword)
                if (norm.length >= 4) {
                    val stem = norm.take(2)
                    if (stem != norm) list.add(stem)
                }
            }
            SearchFilterMode.AUTHOR -> Unit
        }
        return list.take(2)
    }

    suspend fun searchAllBlocking(
        sources: List<BookSourceEntity>,
        keyword: String,
        filterMode: SearchFilterMode,
        weights: BookSelectionWeights = BookSelectionWeights.DEFAULT
    ): List<OnlineBookResult> = withContext(Dispatchers.IO) {
        var latest = emptyList<OnlineBookResult>()
        searchStreaming(sources, keyword, filterMode, weights).collect { ev ->
            latest = ev.results
        }
        latest
    }

    suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> = withContext(Dispatchers.IO) {
        val provider = providers[parseSourceType(source.type)] ?: return@withContext emptyList()
        provider.fetchToc(source, bookUrl, tocUrl)
    }

    suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String = withContext(Dispatchers.IO) {
        val provider = providers[parseSourceType(source.type)]
            ?: throw IllegalStateException("不支持的书源类型：${source.type}")
        provider.fetchChapterContent(source, chapterUrl)
    }

    /**
     * Aggressive user-triggered chapter rescue when normal source rules return empty ("我就要看这个"),
     * strictly verifying the destination page matches the original book/chapter before extracting.
     */
    suspend fun forceFetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String,
        expectedBookTitle: String = "",
        expectedChapterTitle: String = ""
    ): String = withContext(Dispatchers.IO) {
        val type = parseSourceType(source.type)
        if (type == SourceType.LEGADO) {
            return@withContext legadoProvider.forceFetchChapterContent(
                source = source,
                chapterUrl = chapterUrl,
                expectedBookTitle = expectedBookTitle,
                expectedChapterTitle = expectedChapterTitle
            )
        }
        val (cleanUrl, _) = LegadoRuleEvaluator.splitUrlAndOptions(chapterUrl)
        val resolvedUrl = LegadoRuleEvaluator.resolveUrl(source.baseUrl, cleanUrl)
        val headers = SourceCookieStore.buildRequestHeaders(
            sourceId = source.id,
            requestUrl = resolvedUrl,
            baseUrl = source.baseUrl,
            baseHeaders = emptyMap()
        )
        val resp = SourceHttpClient.getText(resolvedUrl, headers = headers)
        if (resp.code == 401 || resp.code == 403) {
            throw IllegalStateException("该页面返回 HTTP ${resp.code}（需要登录），请点「网页直看」登录后抓取")
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节请求失败 HTTP ${resp.code}，请尝试「网页直看」")
        }
        val finalUrl = resp.finalUrl.ifBlank { resolvedUrl }
        val relevance = com.watchreader.engine.web.WebBookExtractor.verifyPageMatchesOriginalBook(
            requestedUrl = resolvedUrl,
            finalUrl = finalUrl,
            html = resp.bodyText,
            expectedBookTitle = expectedBookTitle,
            expectedChapterTitle = expectedChapterTitle
        )
        if (!relevance.isValid) {
            throw IllegalStateException(relevance.rejectReason)
        }
        com.watchreader.engine.web.WebBookExtractor.extractDeepChapterContent(
            html = resp.bodyText,
            pageUrl = finalUrl,
            aggressive = true
        )
    }

    suspend fun downloadDirectBook(
        source: BookSourceEntity,
        book: OnlineBookResult,
        destDir: File
    ): File = withContext(Dispatchers.IO) {
        val (user, pass) = extractBasicAuth(source)
        val (finalUrl, resolvedFormat) = when {
            book.downloadUrl.isNotBlank() -> book.downloadUrl to book.downloadFormat.ifBlank { "EPUB" }
            book.opdsEntryUrl.startsWith(ArchiveOrgProvider.ARCHIVE_URI_PREFIX) ->
                archiveOrgProvider.resolveDownloadFile(book.opdsEntryUrl)
            book.opdsEntryUrl.isNotBlank() ->
                opdsProvider.resolveAcquisitionDownload(source, book.opdsEntryUrl)
            else -> throw IllegalStateException("未找到可用的书籍下载地址")
        }

        val ext = resolvedFormat.lowercase().ifBlank { "epub" }
        val safeTitle = book.title.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_").take(48)
        val destFile = File(destDir, "${safeTitle.ifBlank { "book_${System.currentTimeMillis()}" }}.$ext")
        SourceHttpClient.downloadToFile(
            url = finalUrl,
            destFile = destFile,
            basicAuthUser = user,
            basicAuthPass = pass
        )
    }

    private fun formatReadableError(err: Throwable?): String {
        return when (err) {
            null -> "未知错误"
            is UnknownHostException -> "网络未连接或域名无法解析"
            is SocketTimeoutException -> "网络连接超时"
            else -> err.message?.take(48)?.ifBlank { err.javaClass.simpleName } ?: "请求失败"
        }
    }

    private fun extractBasicAuth(source: BookSourceEntity): Pair<String, String> {
        return when (parseSourceType(source.type)) {
            SourceType.OPDS -> {
                val cfg = runCatching { gson.fromJson(source.configJson, OpdsConfig::class.java) }.getOrNull()
                (cfg?.username.orEmpty()) to (cfg?.password.orEmpty())
            }
            SourceType.WEBDAV -> {
                val cfg = runCatching { gson.fromJson(source.configJson, WebDavConfig::class.java) }.getOrNull()
                (cfg?.username.orEmpty()) to (cfg?.password.orEmpty())
            }
            SourceType.LEGADO, SourceType.LEGADO_WEB, SourceType.ZONGHENG_FREE, SourceType.SFACG_FREE,
            SourceType.WIKISOURCE, SourceType.ARCHIVE_ORG, SourceType.OPEN_LIBRARY, SourceType.SYOSETU,
            SourceType.CUSTOM_WEBSITE -> "" to ""
        }
    }

    private fun sourceSpeedPriority(source: BookSourceEntity): Int {
        return when (parseSourceType(source.type)) {
            SourceType.LEGADO_WEB -> 0
            SourceType.CUSTOM_WEBSITE -> 1
            SourceType.ZONGHENG_FREE, SourceType.SFACG_FREE -> 2
            SourceType.LEGADO -> 3
            SourceType.OPDS -> 4
            SourceType.WEBDAV -> 5
            SourceType.WIKISOURCE, SourceType.OPEN_LIBRARY, SourceType.ARCHIVE_ORG, SourceType.SYOSETU -> 6
        }
    }

    private fun parseSourceType(raw: String): SourceType {
        return runCatching { SourceType.valueOf(raw) }.getOrDefault(SourceType.LEGADO)
    }
}
