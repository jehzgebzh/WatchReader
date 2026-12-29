package com.watchreader.ui.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.ChapterEntity
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.ChapterRescueBus
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ChapterLanding {
    START,
    END,
    SAVED_OFFSET
}

data class ReaderUiState(
    val book: BookEntity? = null,
    val chapters: List<ChapterEntity> = emptyList(),
    val totalChaptersCount: Int = 0,
    val currentChapterIndex: Int = 0,
    val currentChapterTitle: String = "",
    val currentChapterUrl: String = "",
    val chapterText: String = "",
    val targetCharOffset: Int = 0,
    val landing: ChapterLanding = ChapterLanding.SAVED_OFFSET,
    val chapterChangeToken: Int = 0,
    val isLoading: Boolean = true,
    val isForceLoading: Boolean = false,
    val isLoadingToc: Boolean = false,
    val errorMessage: String? = null,
    val tocErrorMessage: String? = null,
    val actionNotice: String? = null,
    val isSearchingAltSources: Boolean = false,
    val alternativeSources: List<OnlineBookResult> = emptyList()
) {
    /**
     * Pure state transition when browser capture or force-read succeeds.
     */
    fun withRescuedContent(content: String, notice: String): ReaderUiState {
        val clean = content.trim()
        if (clean.isEmpty()) return withRescueFailure(errorMessage ?: "抓取正文为空，请重试或换源")
        return copy(
            chapterText = clean,
            targetCharOffset = 0,
            landing = ChapterLanding.START,
            chapterChangeToken = chapterChangeToken + 1,
            isLoading = false,
            isForceLoading = false,
            errorMessage = null,
            actionNotice = notice
        )
    }

    /**
     * Pure state transition when browser capture or force-read fails/returns empty:
     * guarantees `isLoading` and `isForceLoading` are strictly cleared so the reader never stalls.
     */
    fun withRescueFailure(reason: String): ReaderUiState {
        return copy(
            isLoading = false,
            isForceLoading = false,
            errorMessage = if (chapterText.isBlank()) reason.ifBlank { errorMessage ?: "本章正文为空" } else errorMessage
        )
    }

    /**
     * Pure TOC loading / loaded / failure state transitions (100% JVM unit-testable):
     * guarantees `isLoadingToc` never sticks true and surfaces exact errors when TOC is empty/failed.
     */
    fun withTocLoading(): ReaderUiState = copy(
        isLoadingToc = true,
        tocErrorMessage = null
    )

    fun withTocLoaded(
        loadedChapters: List<ChapterEntity>,
        isOnlineBook: Boolean
    ): ReaderUiState {
        val emptyHint = if (loadedChapters.isEmpty()) {
            if (isOnlineBook) "当前书源暂未解析到章节目录，请刷新目录或换源"
            else "当前本地书籍暂未解析到章节，请点击「重新智能分章」"
        } else {
            null
        }
        return copy(
            chapters = loadedChapters,
            totalChaptersCount = loadedChapters.size,
            isLoadingToc = false,
            tocErrorMessage = emptyHint
        )
    }

    fun withTocLoadFailure(reason: String): ReaderUiState = copy(
        isLoadingToc = false,
        tocErrorMessage = reason.ifBlank { "章节目录加载失败，请重试" }
    )
}

class ReaderViewModel(
    private val bookId: Long,
    private val bookRepository: BookRepository,
    private val sourceRepository: SourceRepository,
    private val onlineSearchEngine: OnlineSearchEngine
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()
    private val isCheckingRescuedCache = java.util.concurrent.atomic.AtomicBoolean(false)
    private var chapterLoadJob: Job? = null

    init {
        loadBook()
        observeRescuedChapterEvents()
    }

    private fun observeRescuedChapterEvents() {
        viewModelScope.launch {
            ChapterRescueBus.events.collect { ev ->
                if (ev.bookId != bookId) return@collect
                val cur = _uiState.value
                if (ev.chapterIndex != cur.currentChapterIndex) return@collect
                applyRescuedChapterContent(ev.chapterIndex, ev.content)
            }
        }
    }

    internal fun applyRescuedChapterContent(chapterIndex: Int, content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) {
            _uiState.update { it.withRescueFailure(it.errorMessage ?: "本章正文为空，请尝试网页直看或换源") }
            return
        }
        val cur = _uiState.value
        if (cur.currentChapterIndex != chapterIndex) return
        if (cur.errorMessage == null && cur.chapterText == clean && !cur.isLoading && !cur.isForceLoading) return
        bookRepository.saveProgressFireAndForget(bookId, chapterIndex, 0)
        _uiState.update {
            it.withRescuedContent(clean, "已从网页抓取并自动刷新本章正文")
        }
    }

    /**
     * Fast-start local/online chapter loader (v2.0.0):
     * Reads ONLY the active chapter first so text renders in < 50ms, then loads the full TOC
     * in the background without blocking first paint.
     */
    private fun loadBook() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            val book = bookRepository.getBook(bookId)
            if (book == null) {
                _uiState.update { it.copy(isLoading = false, errorMessage = "书籍不存在或已被删除") }
                return@launch
            }
            val startIdx = book.currentChapterIndex.coerceAtLeast(0)
            var activeChapter = bookRepository.getChapterAtIndex(bookId, startIdx)
            var preloadedChapters: List<ChapterEntity>? = null
            if (activeChapter == null) {
                val all = bookRepository.getChapters(bookId)
                preloadedChapters = all
                if (all.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            book = book,
                            chapters = emptyList(),
                            totalChaptersCount = 0,
                            isLoading = false,
                            isLoadingToc = false,
                            errorMessage = "未解析到有效章节",
                            tocErrorMessage = if (book.isOnlineBook) {
                                "当前书源暂未解析到章节目录，请刷新目录或换源"
                            } else {
                                "当前本地书籍暂未解析到章节，请点击「重新智能分章」"
                            }
                        )
                    }
                    return@launch
                }
                activeChapter = all[startIdx.coerceIn(0, all.lastIndex)]
            }

            val resolvedIdx = activeChapter.chapterIndex
            val cleanChapterUrl = extractCleanHttpChapterUrl(book, activeChapter)
            runCatching { bookRepository.readChapterContent(book, activeChapter) }
                .onSuccess { content ->
                    _uiState.update {
                        it.copy(
                            book = book,
                            chapters = preloadedChapters ?: it.chapters,
                            totalChaptersCount = maxOf(book.totalChapters, preloadedChapters?.size ?: 1),
                            currentChapterIndex = resolvedIdx,
                            currentChapterTitle = activeChapter.title,
                            currentChapterUrl = cleanChapterUrl,
                            chapterText = content,
                            targetCharOffset = book.currentCharOffset.coerceIn(0, content.length),
                            landing = ChapterLanding.SAVED_OFFSET,
                            chapterChangeToken = it.chapterChangeToken + 1,
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = null
                        )
                    }
                    // Load full TOC list asynchronously in background if not already loaded
                    if (preloadedChapters == null) {
                        launch {
                            runCatching { bookRepository.getChapters(bookId) }
                                .onSuccess { all ->
                                    _uiState.update {
                                        it.withTocLoaded(all, isOnlineBook = book.isOnlineBook)
                                    }
                                }
                                .onFailure { err ->
                                    _uiState.update {
                                        it.withTocLoadFailure("目录读取失败：${err.message ?: "存储异常"}")
                                    }
                                }
                        }
                    }
                }
                .onFailure { err ->
                    val all = preloadedChapters ?: bookRepository.getChapters(bookId)
                    _uiState.update {
                        it.copy(
                            book = book,
                            chapters = all,
                            totalChaptersCount = all.size.coerceAtLeast(book.totalChapters),
                            currentChapterIndex = resolvedIdx,
                            currentChapterTitle = activeChapter.title,
                            currentChapterUrl = cleanChapterUrl,
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = err.message ?: "章节加载失败"
                        )
                    }
                }
        }
    }

    /**
     * Ensures the full TOC list is loaded in memory (for both online and local books) whenever
     * the user opens the Chapter Picker. Handles empty DB TOCs and load failures gracefully
     * without leaving a stuck loading spinner.
     */
    fun ensureChaptersLoaded() {
        val state = _uiState.value
        if (state.isLoadingToc) return
        if (state.chapters.isNotEmpty() && state.chapters.size >= state.totalChaptersCount) return
        viewModelScope.launch {
            _uiState.update { it.withTocLoading() }
            val book = _uiState.value.book ?: runCatching { bookRepository.getBook(bookId) }.getOrNull()
            if (book == null) {
                _uiState.update { it.withTocLoadFailure("书籍不存在或已被移出书架") }
                return@launch
            }
            val dbChaptersResult = runCatching { bookRepository.getChapters(bookId) }
            val dbChapters = dbChaptersResult.getOrNull()
            if (dbChapters == null) {
                val err = dbChaptersResult.exceptionOrNull()
                _uiState.update {
                    it.withTocLoadFailure("章节目录读取失败：${err?.message ?: "数据库异常"}")
                }
                return@launch
            }
            if (dbChapters.isNotEmpty()) {
                _uiState.update { it.withTocLoaded(dbChapters, isOnlineBook = book.isOnlineBook) }
                return@launch
            }
            // DB has 0 chapters: for online books try refreshing TOC automatically; for local books show re-split hint
            if (book.isOnlineBook) {
                runCatching { bookRepository.refreshOnlineBookToc(book.id) }
                    .onSuccess {
                        val refreshed = runCatching { bookRepository.getChapters(book.id) }.getOrDefault(emptyList())
                        _uiState.update { it.withTocLoaded(refreshed, isOnlineBook = true) }
                    }
                    .onFailure { err ->
                        _uiState.update {
                            it.withTocLoadFailure("在线目录加载失败：${err.message ?: "网络或书源规则异常"}")
                        }
                    }
            } else {
                _uiState.update { it.withTocLoaded(emptyList(), isOnlineBook = false) }
            }
        }
    }

    fun goToChapter(index: Int, landing: ChapterLanding = ChapterLanding.START) {
        val state = _uiState.value
        val book = state.book ?: return
        chapterLoadJob?.cancel()
        chapterLoadJob = viewModelScope.launch {
            val chapter = state.chapters.firstOrNull { it.chapterIndex == index }
                ?: state.chapters.getOrNull(index)
                ?: bookRepository.getChapterAtIndex(book.id, index)
                ?: return@launch
            val cleanChapterUrl = extractCleanHttpChapterUrl(book, chapter)
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isForceLoading = false,
                    errorMessage = null,
                    currentChapterIndex = chapter.chapterIndex,
                    currentChapterTitle = chapter.title,
                    currentChapterUrl = cleanChapterUrl
                )
            }
            runCatching { bookRepository.readChapterContent(book, chapter) }
                .onSuccess { content ->
                    val offset = when (landing) {
                        ChapterLanding.START -> 0
                        ChapterLanding.END -> (content.length - 1).coerceAtLeast(0)
                        ChapterLanding.SAVED_OFFSET -> 0
                    }
                    bookRepository.saveProgressFireAndForget(book.id, chapter.chapterIndex, offset)
                    _uiState.update {
                        it.copy(
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            currentChapterUrl = cleanChapterUrl,
                            chapterText = content,
                            targetCharOffset = offset,
                            landing = landing,
                            chapterChangeToken = it.chapterChangeToken + 1,
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = null
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            currentChapterUrl = cleanChapterUrl,
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = err.message ?: "网络章节加载失败"
                        )
                    }
                }
        }
    }

    fun retryCurrentChapter() {
        val idx = _uiState.value.currentChapterIndex
        goToChapter(idx, ChapterLanding.START)
    }

    /**
     * User-requested aggressive force-read when normal source extraction returns empty ("我就要看这个").
     */
    fun forceLoadCurrentChapter() {
        val state = _uiState.value
        val book = state.book ?: return
        viewModelScope.launch {
            val chapter = state.chapters.getOrNull(state.currentChapterIndex)
                ?: bookRepository.getChapterAtIndex(book.id, state.currentChapterIndex)
                ?: return@launch
            val cleanChapterUrl = extractCleanHttpChapterUrl(book, chapter)
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isForceLoading = true,
                    errorMessage = null,
                    currentChapterUrl = cleanChapterUrl
                )
            }
            runCatching { bookRepository.forceReadChapterContent(book, chapter) }
                .onSuccess { content ->
                    bookRepository.saveProgressFireAndForget(book.id, chapter.chapterIndex, 0)
                    _uiState.update {
                        it.copy(
                            currentChapterIndex = chapter.chapterIndex,
                            currentChapterTitle = chapter.title,
                            currentChapterUrl = cleanChapterUrl,
                            chapterText = content,
                            targetCharOffset = 0,
                            landing = ChapterLanding.START,
                            chapterChangeToken = it.chapterChangeToken + 1,
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = null,
                            actionNotice = "已通过深度强制读取恢复本章正文"
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isForceLoading = false,
                            errorMessage = err.message ?: "强制深度读取未获取到正文，请点「网页直看」查看原网页"
                        )
                    }
                }
        }
    }

    /**
     * Reloads the current chapter from local cache when returning from WebBookBrowserScreen
     * after the user captured a live JS-rendered chapter back into the reader.
     */
    fun reloadFromCacheIfRescued() {
        val state = _uiState.value
        val book = state.book ?: return
        if (!book.isOnlineBook) return
        if (!isCheckingRescuedCache.compareAndSet(false, true)) return
        val idx = state.currentChapterIndex
        viewModelScope.launch {
            try {
                val hasCache = withContext(Dispatchers.IO) {
                    bookRepository.isOnlineChapterCached(book.id, idx)
                }
                if (!hasCache) {
                    // Browser capture failed or user exited without saving: guarantee no residual loading spinner!
                    if (_uiState.value.isForceLoading || (_uiState.value.isLoading && _uiState.value.errorMessage != null)) {
                        _uiState.update { it.withRescueFailure(it.errorMessage ?: "未抓取到正文，请重试或换源") }
                    }
                    return@launch
                }
                val chapter = _uiState.value.chapters.getOrNull(idx)
                    ?: bookRepository.getChapterAtIndex(book.id, idx)
                    ?: return@launch
                runCatching { bookRepository.readChapterContent(book, chapter) }
                    .onSuccess { fresh ->
                        if (fresh.isNotBlank()) {
                            applyRescuedChapterContent(idx, fresh)
                        } else {
                            _uiState.update { it.withRescueFailure(it.errorMessage ?: "未抓取到正文，请重试或换源") }
                        }
                    }
                    .onFailure { err ->
                        _uiState.update {
                            it.withRescueFailure(err.message ?: it.errorMessage ?: "读取缓存正文失败")
                        }
                    }
            } finally {
                isCheckingRescuedCache.set(false)
            }
        }
    }

    private fun extractCleanHttpChapterUrl(book: BookEntity, chapter: ChapterEntity): String {
        if (!book.isOnlineBook) return ""
        val raw = chapter.href.trim()
        if (raw.isEmpty()) return ""
        val (urlOnly, _) = com.watchreader.engine.source.LegadoRuleEvaluator.splitUrlAndOptions(raw)
        val resolved = com.watchreader.engine.source.LegadoRuleEvaluator.resolveUrl(book.bookUrl, urlOnly)
        return if (resolved.startsWith("http://", ignoreCase = true) ||
            resolved.startsWith("https://", ignoreCase = true)
        ) {
            resolved
        } else {
            ""
        }
    }

    fun nextChapter(): Boolean {
        val state = _uiState.value
        val total = maxOf(state.chapters.size, state.totalChaptersCount)
        if (state.currentChapterIndex + 1 >= total) return false
        goToChapter(state.currentChapterIndex + 1, ChapterLanding.START)
        return true
    }

    fun prevChapter(landAtEnd: Boolean = true): Boolean {
        val state = _uiState.value
        if (state.currentChapterIndex - 1 < 0) return false
        goToChapter(
            index = state.currentChapterIndex - 1,
            landing = if (landAtEnd) ChapterLanding.END else ChapterLanding.START
        )
        return true
    }

    /**
     * Application-scoped persistence: survives ReaderScreen disposal / back navigation / screen off.
     */
    fun saveProgress(chapterIndex: Int, charOffset: Int) {
        val book = _uiState.value.book ?: return
        bookRepository.saveProgressFireAndForget(book.id, chapterIndex, charOffset.coerceAtLeast(0))
    }

    fun reSplitLocalChapters() {
        val book = _uiState.value.book ?: return
        viewModelScope.launch {
            _uiState.update { it.withTocLoading().copy(actionNotice = "正在智能再次分章...") }
            runCatching { bookRepository.reSplitBookChapters(book.id) }
                .onSuccess { res ->
                    val updated = runCatching { bookRepository.getChapters(book.id) }.getOrDefault(emptyList())
                    _uiState.update {
                        it.withTocLoaded(updated, isOnlineBook = false).copy(
                            actionNotice = "再次分章完成（共 ${res.totalChapters} 章，已定位第 ${res.preservedChapterIndex + 1} 章）"
                        )
                    }
                    loadBook()
                }
                .onFailure { err ->
                    val msg = "再次分章失败：${err.message ?: "文件异常"}"
                    _uiState.update { it.withTocLoadFailure(msg).copy(actionNotice = msg) }
                }
        }
    }

    fun refreshOnlineToc() {
        val book = _uiState.value.book ?: return
        if (!book.isOnlineBook) return
        viewModelScope.launch {
            _uiState.update { it.withTocLoading().copy(actionNotice = "正在刷新目录...") }
            runCatching { bookRepository.refreshOnlineBookToc(book.id) }
                .onSuccess { count ->
                    val updatedChapters = runCatching { bookRepository.getChapters(book.id) }.getOrDefault(emptyList())
                    _uiState.update {
                        it.withTocLoaded(updatedChapters, isOnlineBook = true).copy(
                            actionNotice = if (updatedChapters.isNotEmpty()) "目录已更新（共 $count 章）"
                            else "书源未返回有效章节，请尝试换源"
                        )
                    }
                }
                .onFailure { err ->
                    val msg = "在线目录刷新失败：${err.message ?: "网络异常"}"
                    _uiState.update { it.withTocLoadFailure(msg).copy(actionNotice = msg) }
                }
        }
    }

    fun triggerAutoPreload(enabled: Boolean, count: Int) {
        val state = _uiState.value
        val book = state.book ?: return
        if (!book.isOnlineBook || state.chapters.isEmpty()) return
        OnlineCacheQueueManager.triggerAutoPreload(
            book = book,
            chapters = state.chapters,
            currentIndex = state.currentChapterIndex,
            enabled = enabled,
            count = count
        )
    }

    fun enqueueFullBookCache() {
        val book = _uiState.value.book ?: return
        if (!book.isOnlineBook) return
        viewModelScope.launch {
            OnlineCacheQueueManager.enqueueFullBook(book.id)
                .onSuccess { task ->
                    _uiState.update {
                        it.copy(
                            actionNotice = "《${book.title}》整本已加入后台缓存队列（${task.cachedCount}/${task.totalTargetChapters}章，退出阅读仍继续）"
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(actionNotice = "入队失败：${err.message ?: "请先刷新目录"}") }
                }
        }
    }

    fun enqueueCacheFromCurrentToEnd() {
        val state = _uiState.value
        val book = state.book ?: return
        if (!book.isOnlineBook || state.chapters.isEmpty()) return
        viewModelScope.launch {
            OnlineCacheQueueManager.enqueueRange(
                bookId = book.id,
                startChapterIndex = state.currentChapterIndex,
                endChapterIndex = state.chapters.lastIndex
            ).onSuccess { task ->
                _uiState.update {
                    it.copy(
                        actionNotice = "已加入队列：第 ${task.startChapterIndex + 1}~${task.endChapterIndex + 1} 章（支持暂停与断点续传）"
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(actionNotice = "入队失败：${err.message ?: "请先刷新目录"}") }
            }
        }
    }

    fun cacheUpcomingChapters(count: Int) {
        val state = _uiState.value
        val book = state.book ?: return
        if (!book.isOnlineBook || state.chapters.isEmpty()) return
        val start = (state.currentChapterIndex + 1).coerceAtMost(state.chapters.lastIndex)
        val end = (start + count - 1).coerceAtMost(state.chapters.lastIndex)
        viewModelScope.launch {
            OnlineCacheQueueManager.enqueueRange(
                bookId = book.id,
                startChapterIndex = start,
                endChapterIndex = end
            ).onSuccess { task ->
                _uiState.update {
                    it.copy(
                        actionNotice = "已加入后台队列：后 ${end - start + 1} 章（已缓存 ${task.cachedCount}/${task.totalTargetChapters}）"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(actionNotice = "加入缓存队列失败：${err.message ?: "网络异常"}")
                }
            }
        }
    }

    fun searchAlternativeSources() {
        val book = _uiState.value.book ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(isSearchingAltSources = true, alternativeSources = emptyList(), actionNotice = null)
            }
            val streamableTypes = setOf(
                SourceType.LEGADO.name,
                SourceType.LEGADO_WEB.name,
                SourceType.ZONGHENG_FREE.name,
                SourceType.SFACG_FREE.name,
                SourceType.WIKISOURCE.name,
                SourceType.CUSTOM_WEBSITE.name
            )
            val enabledStreamSources = sourceRepository.getEnabledSources()
                .filter { it.type in streamableTypes }
            val results = onlineSearchEngine.searchAllBlocking(
                sources = enabledStreamSources,
                keyword = book.title,
                filterMode = SearchFilterMode.TITLE
            )
            _uiState.update {
                it.copy(
                    isSearchingAltSources = false,
                    alternativeSources = results
                )
            }
        }
    }

    fun switchToSource(candidate: OnlineBookResult, onDone: () -> Unit) {
        val book = _uiState.value.book ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, actionNotice = "正在切换书源...") }
            runCatching { bookRepository.switchOnlineBookSource(book.id, candidate) }
                .onSuccess {
                    _uiState.update { it.copy(actionNotice = "已换源：${candidate.sourceName}") }
                    loadBook()
                    onDone()
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            actionNotice = "换源失败：${err.message ?: "无法解析目录"}"
                        )
                    }
                }
        }
    }

    fun clearActionNotice() {
        _uiState.update { it.copy(actionNotice = null) }
    }

    class Factory(
        private val bookId: Long,
        private val bookRepository: BookRepository,
        private val sourceRepository: SourceRepository,
        private val onlineSearchEngine: OnlineSearchEngine
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReaderViewModel(bookId, bookRepository, sourceRepository, onlineSearchEngine) as T
        }
    }
}
