package com.watchreader.ui.search

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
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
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.data.db.BookSourceSummary
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.BookSelectionWeights
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.web.BookChapterDownloadCheckpoint
import com.watchreader.engine.web.BookChapterDownloadStore
import com.watchreader.engine.web.WebBookExtractor
import com.watchreader.engine.source.SearchResultFilter
import com.watchreader.engine.source.SimilarBookMatcher
import com.watchreader.engine.source.SourceType
import com.watchreader.engine.source.WorkCategory
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun OnlineSearchScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    onlineSearchEngine: OnlineSearchEngine,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onOpenSources: () -> Unit,
    onOpenWifiAssistant: () -> Unit,
    onOpenCacheQueue: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val inputFocusRequester = remember { FocusRequester() }
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val savedBookKeys = remember(books) {
        books.map { it.bookUrl }.filter { it.isNotBlank() }.toSet() +
            books.map { it.title.trim().lowercase() }.toSet()
    }
    val history by sourceRepository.observeSearchHistory().collectAsStateWithLifecycle(initialValue = emptyList())
    val sources by sourceRepository.observeSourceSummaries().collectAsStateWithLifecycle(initialValue = emptyList())
    val enabledSources = remember(sources) { sources.filter { it.enabled } }
    val pinnedSource = remember(sources, settings.activeSearchSourceId) {
        if (settings.activeSearchSourceId > 0L) {
            sources.firstOrNull { it.id == settings.activeSearchSourceId }
        } else {
            null
        }
    }
    val hasVoiceInput = remember { hasSpeechRecognizer(context) }

    var keyword by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf(SearchFilterMode.ALL) }
    var results by remember { mutableStateOf<List<OnlineBookResult>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }
    var completedSources by remember { mutableIntStateOf(0) }
    var totalSources by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var selectedBook by remember { mutableStateOf<OnlineBookResult?>(null) }
    var showSourcePicker by remember { mutableStateOf(false) }
    var showSearchPrefs by remember { mutableStateOf(false) }
    var isAddingBook by remember { mutableStateOf(false) }
    var downloadStatusText by remember { mutableStateOf<String?>(null) }
    var addError by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var resultHeaderLabel by remember { mutableStateOf<String?>(null) }
    var lastSearchedQueryKey by remember { mutableStateOf("") }
    var searchedSourceIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var hasCompletedSearch by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        sourceRepository.ensureDefaultPublicOpdsSeeded()
    }

    fun executeSimilarSearch(seedBook: OnlineBookResult, byContent: Boolean) {
        selectedBook = null
        searchJob?.cancel()
        searchJob = scope.launch {
            isSearching = true
            statusBanner = null
            results = emptyList()
            resultHeaderLabel = if (byContent) {
                "与《${seedBook.title}》内容相似"
            } else {
                "与《${seedBook.title}》书名相似"
            }
            sourceRepository.ensureDefaultPublicOpdsSeeded()
            val (cappedEnabled, _) = sourceRepository.getEnabledSourcesCapped(
                OnlineSearchEngine.MAX_SIMILAR_SOURCES_PER_SEARCH
            )
            if (cappedEnabled.isEmpty()) {
                isSearching = false
                statusBanner = "暂无已启用书源"
                return@launch
            }
            onlineSearchEngine.searchSimilarBooksStreaming(cappedEnabled, seedBook, byContent).collect { event ->
                results = event.results
                completedSources = event.completedSources
                totalSources = event.totalSources
                isSearching = !event.finished
                if (event.finished && event.results.isEmpty()) {
                    statusBanner = if (byContent) {
                        "暂未跨源找到与《${seedBook.title}》内容相似的其他书籍"
                    } else {
                        "暂未跨源找到与《${seedBook.title}》书名相似的其他版本"
                    }
                }
            }
        }
    }

    fun executeSearch(
        query: String = keyword,
        mode: SearchFilterMode = filterMode,
        overrideSourceId: Long? = null,
        excludeSourceIds: Set<Long> = emptySet(),
        customHeaderLabel: String? = null
    ) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            statusBanner = "请输入作品名、作者名或内容关键词"
            return
        }
        val queryKey = "${clean.lowercase()}|${mode.name}"
        if (queryKey != lastSearchedQueryKey) {
            lastSearchedQueryKey = queryKey
            searchedSourceIds = emptySet()
        }
        keyword = clean
        filterMode = mode
        resultHeaderLabel = customHeaderLabel
        keyboardController?.hide()
        searchJob?.cancel()
        searchJob = scope.launch {
            isSearching = true
            hasCompletedSearch = false
            statusBanner = null
            results = emptyList()
            sourceRepository.ensureDefaultPublicOpdsSeeded()
            sourceRepository.recordSearch(clean, mode)

            val targetId = overrideSourceId ?: latestSettings.activeSearchSourceId
            val targetSources: List<com.watchreader.data.db.BookSourceEntity>
            var cappedHint: String? = null
            if (excludeSourceIds.isNotEmpty()) {
                val (batch, totalEnabled, remainingAfter) = sourceRepository.getEnabledSourcesBatch(
                    excludeIds = excludeSourceIds,
                    maxCount = OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH
                )
                targetSources = batch
                if (batch.isEmpty()) {
                    isSearching = false
                    hasCompletedSearch = true
                    statusBanner = "全部 $totalEnabled 个已启用书源均已检索完，可点下方「手动挑选书源」或「重置并全部重搜」"
                    return@launch
                }
                cappedHint = if (remainingAfter > 0) {
                    "已换新一批 ${batch.size} 个书源检索（还有 $remainingAfter 个未搜书源可继续换批）"
                } else {
                    "已检索剩余全部 ${batch.size} 个未搜书源"
                }
            } else if (targetId > 0L) {
                val single = sourceRepository.getSourceById(targetId)
                if (single != null) {
                    targetSources = listOf(single)
                } else {
                    val (capped, totalEnabled) = sourceRepository.getEnabledSourcesCapped(
                        OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH
                    )
                    targetSources = capped
                    if (totalEnabled > capped.size) {
                        cappedHint = "已启用 $totalEnabled 源，先检索前 ${capped.size} 源；不满意可点下方「换下一批未搜书源」"
                    }
                }
            } else {
                val (capped, totalEnabled) = sourceRepository.getEnabledSourcesCapped(
                    OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH
                )
                targetSources = capped
                if (totalEnabled > capped.size) {
                    cappedHint = "已启用 $totalEnabled 源，先检索前 ${capped.size} 源；不满意可点下方「换下一批未搜书源」"
                }
            }

            if (targetSources.isEmpty()) {
                isSearching = false
                hasCompletedSearch = true
                statusBanner = "暂无已启用书源，请点上方「切换」或「书源设置」启用"
                return@launch
            }

            searchedSourceIds = searchedSourceIds + targetSources.map { it.id }

            onlineSearchEngine.searchStreaming(
                sources = targetSources,
                keyword = clean,
                filterMode = mode,
                weights = latestSettings.bookSelectionWeights
            ).collect { event ->
                results = event.results
                completedSources = event.completedSources
                totalSources = event.totalSources
                isSearching = !event.finished
                if (event.finished) {
                    hasCompletedSearch = true
                }
                if (event.warningMessage != null) {
                    statusBanner = event.warningMessage
                } else if (event.finished && event.results.isEmpty()) {
                    statusBanner = if (mode == SearchFilterMode.AUTHOR) {
                        "未找到作者精确匹配「$clean」的作品（已过滤非同名作者），可点下方手动换源重搜"
                    } else if (targetId > 0L && excludeSourceIds.isEmpty()) {
                        "当前单源未找到「$clean」，可点下方「换下一个书源」或「手动选源」重搜"
                    } else {
                        "当前书源未找到「$clean」，可点下方手动换源继续搜"
                    }
                } else if (event.finished && cappedHint != null) {
                    statusBanner = cappedHint
                }
            }
        }
    }

    fun switchToNextSourceAndReSearch() {
        val enabledIds = enabledSources.map { it.id }
        val nextId = SourceRepository.pickNextManualSwitchSourceId(
            enabledSourceIds = enabledIds,
            currentActiveId = latestSettings.activeSearchSourceId,
            triedSourceIds = searchedSourceIds
        )
        if (nextId == null) {
            statusBanner = "暂无可切换的已启用书源，请先到书源管理启用"
            return
        }
        val nextSrc = enabledSources.firstOrNull { it.id == nextId }
        scope.launch {
            readerPreferences.updateActiveSearchSourceId(nextId)
            executeSearch(
                query = keyword,
                mode = filterMode,
                overrideSourceId = nextId,
                customHeaderLabel = "已切换单源：${nextSrc?.name ?: "书源#$nextId"}"
            )
        }
    }

    fun searchNextUnsearchedBatch() {
        val unsearchedCount = enabledSources.count { it.id !in searchedSourceIds }
        if (unsearchedCount <= 0) {
            searchedSourceIds = emptySet()
            scope.launch {
                readerPreferences.updateActiveSearchSourceId(0L)
                executeSearch(query = keyword, mode = filterMode, overrideSourceId = 0L)
            }
        } else {
            scope.launch {
                readerPreferences.updateActiveSearchSourceId(0L)
                executeSearch(
                    query = keyword,
                    mode = filterMode,
                    overrideSourceId = 0L,
                    excludeSourceIds = searchedSourceIds,
                    customHeaderLabel = "已切换下一批未搜书源（剩余 $unsearchedCount 源）"
                )
            }
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotBlank()) {
                executeSearch(spoken, filterMode)
            }
        }
    }

    // Frame-coalesced crown scrolling support (1 layout pass per vsync frame)
    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    if (selectedBook != null || showSourcePicker || showSearchPrefs) 0f
                    else {
                        val s = latestSettings
                        s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
                    }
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
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "线上搜书",
                        color = WatchPalette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            // Active source quick switcher bar
            item(key = "source_switcher") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec) { showSourcePicker = true }
                        .clip(RoundedCornerShape(10.dp))
                        .background(WatchPalette.SurfaceDark)
                        .border(
                            1.dp,
                            if (pinnedSource != null) WatchPalette.AccentBlue else WatchPalette.Divider,
                            RoundedCornerShape(10.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (pinnedSource != null) "当前单源" else "当前书源",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp
                        )
                        Text(
                            text = pinnedSource?.name ?: "全部已启用 (${enabledSources.size}个)",
                            color = if (pinnedSource != null) WatchPalette.AccentBlue else WatchPalette.AccentGreen,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "切换 ▾",
                        color = WatchPalette.AccentBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Search input box
            item(key = "search_input") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(1.dp, WatchPalette.Divider, RoundedCornerShape(10.dp))
                            .clickable {
                                inputFocusRequester.requestFocus()
                                keyboardController?.show()
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        if (keyword.isEmpty()) {
                            Text(
                                text = if (filterMode == SearchFilterMode.SIMILAR_CONTENT) {
                                    "输入题材/人物/内容词(如 诸葛亮)..."
                                } else {
                                    "点此输入作品名或作者名..."
                                },
                                color = WatchPalette.TextSecondary,
                                fontSize = 13.sp
                            )
                        }
                        BasicTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = WatchPalette.TextPrimary,
                                fontSize = 14.sp
                            ),
                            cursorBrush = SolidColor(WatchPalette.AccentBlue),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { executeSearch() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(inputFocusRequester)
                        )
                    }

                    // Full-width stacked search mode selector & action buttons
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        CompactActionPill(
                            text = if (filterMode == SearchFilterMode.AUTHOR) {
                                "匹配模式：作者精确匹配（点此切换）"
                            } else {
                                "匹配模式：${filterMode.label}（点此切换）"
                            },
                            accent = filterMode != SearchFilterMode.ALL,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val all = SearchFilterMode.entries
                                val next = all[(all.indexOf(filterMode) + 1) % all.size]
                                filterMode = next
                                if (keyword.isNotBlank()) executeSearch(keyword, next)
                            }
                        )
                        val dlCountLabel = if (settings.onlineDownloadChapterCount == 0) {
                            "全本"
                        } else {
                            "${settings.onlineDownloadChapterCount}章"
                        }
                        CompactActionPill(
                            text = "选书权重(${settings.bookSelectionWeights.summaryLabel()}) · 下载$dlCountLabel",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showSearchPrefs = true }
                        )
                        CompactActionPill(
                            text = if (isSearching) "搜索中..." else "立即搜索",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { executeSearch() }
                        )
                        if (hasVoiceInput) {
                            CompactActionPill(
                                text = "语音输入搜书",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    runCatching {
                                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                            putExtra(
                                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                                            )
                                            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出书名或作者名")
                                        }
                                        voiceLauncher.launch(intent)
                                    }.onFailure {
                                        statusBanner = "语音输入不可用，可点「手机代搜」"
                                    }
                                }
                            )
                        } else {
                            CompactActionPill(
                                text = "手机 Wi-Fi 代搜",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onOpenWifiAssistant
                            )
                        }
                    }
                }
            }

            if (isSearching || statusBanner != null) {
                item(key = "status") {
                    Text(
                        text = if (isSearching) {
                            "正在检索书源 ($completedSources/$totalSources) · 已找到 ${results.size} 本"
                        } else {
                            statusBanner.orEmpty()
                        },
                        color = if (isSearching) WatchPalette.AccentBlue else WatchPalette.AccentAmber,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }

            // Post-search manual source-switching card (available both when results are found and when empty)
            if (!isSearching && hasCompletedSearch && keyword.isNotBlank() && enabledSources.isNotEmpty()) {
                item(key = "manual_switch_top") {
                    val triedCount = enabledSources.count { it.id in searchedSourceIds }
                    val remainingUnsearched = (enabledSources.size - triedCount).coerceAtLeast(0)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(0.8.dp, WatchPalette.AccentBlue.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = "不满意搜索结果？手动换源（已搜 $triedCount/${enabledSources.size} 源）",
                            color = WatchPalette.AccentBlue,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (enabledSources.size > 1) {
                            CompactActionPill(
                                text = if (remainingUnsearched > 0) {
                                    "换下一个未搜书源重搜（剩 $remainingUnsearched 源）"
                                } else {
                                    "顺序换下一个单源重搜"
                                },
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { switchToNextSourceAndReSearch() }
                            )
                        }
                        if (remainingUnsearched > 0) {
                            CompactActionPill(
                                text = "换下一批未搜书源继续聚合搜（剩 $remainingUnsearched 源）",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { searchNextUnsearchedBatch() }
                            )
                        } else if (pinnedSource != null && enabledSources.size > 1) {
                            CompactActionPill(
                                text = "切回全部已启用书源聚合重搜",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    searchedSourceIds = emptySet()
                                    scope.launch {
                                        readerPreferences.updateActiveSearchSourceId(0L)
                                        executeSearch(keyword, filterMode, overrideSourceId = 0L)
                                    }
                                }
                            )
                        }
                        CompactActionPill(
                            text = "手动挑选指定书源重搜 ›",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showSourcePicker = true }
                        )
                    }
                }
            }

            // Results list
            if (results.isNotEmpty()) {
                if (resultHeaderLabel != null) {
                    item(key = "similar_header") {
                        Text(
                            text = resultHeaderLabel.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                items(items = results, key = { "${it.sourceId}_${it.bookUrl}" }) { item ->
                    val alreadyInShelf = item.bookUrl in savedBookKeys ||
                        item.title.trim().lowercase() in savedBookKeys
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .watchTactilePress(lowSpec = lowSpec) {
                                selectedBook = item
                                addError = null
                                downloadStatusText = null
                            }
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .padding(horizontal = 11.dp, vertical = 9.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = item.title,
                                color = WatchPalette.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.padding(horizontal = 3.dp))
                            CompactActionPill(
                                text = if (alreadyInShelf) "已在书架✓" else "+存书架",
                                accent = !alreadyInShelf,
                                onClick = {
                                    if (alreadyInShelf || isAddingBook) return@CompactActionPill
                                    isAddingBook = true
                                    statusBanner = "正在保存《${item.title}》到书架..."
                                    scope.launch {
                                        runCatching { bookRepository.addOnlineBookToShelf(item) }
                                            .onSuccess { book ->
                                                isAddingBook = false
                                                statusBanner = "已保存到书架：《${book.title}》"
                                            }
                                            .onFailure { err ->
                                                isAddingBook = false
                                                statusBanner = "保存失败：${err.message ?: "请点进详情重试"}"
                                            }
                                    }
                                }
                            )
                        }
                        if (item.matchTag.isNotBlank()) {
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = item.matchTag,
                                color = if (item.matchTag.contains("精准") || item.matchTag.contains("命中")) {
                                    WatchPalette.AccentGreen
                                } else {
                                    WatchPalette.AccentAmber
                                },
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "[${item.workCategory.label}] ${item.author} · ${item.sourceName}",
                            color = WatchPalette.AccentBlue,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.lastChapter.isNotBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = item.lastChapter,
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else if (!isSearching) {
                // Quick Chinese classics test keywords for 1-tap verification
                item(key = "quick_samples") {
                    Column(
                        modifier = Modifier.padding(top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = "快捷试搜（点击直搜）",
                            color = WatchPalette.TextSecondary,
                            fontSize = 11.sp
                        )
                        listOf("三国演义", "红楼梦", "鲁迅").forEach { sample ->
                            CompactActionPill(
                                text = "试搜：$sample",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { executeSearch(sample, SearchFilterMode.ALL) }
                            )
                        }
                    }
                }
                if (history.isNotEmpty()) {
                    item(key = "history_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "搜索历史",
                                color = WatchPalette.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "清空",
                                color = WatchPalette.DangerRed,
                                fontSize = 11.sp,
                                modifier = Modifier.watchTactilePress(lowSpec = lowSpec) {
                                    scope.launch { sourceRepository.clearSearchHistory() }
                                }
                            )
                        }
                    }
                    items(history, key = { "hist_${it.keyword}" }) { entry ->
                        val mode = runCatching { SearchFilterMode.valueOf(entry.mode) }
                            .getOrDefault(SearchFilterMode.ALL)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .watchTactilePress(lowSpec = lowSpec) { executeSearch(entry.keyword, mode) }
                                .clip(RoundedCornerShape(10.dp))
                                .background(WatchPalette.SurfaceDark)
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = entry.keyword,
                                color = WatchPalette.TextPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = mode.label,
                                color = WatchPalette.TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }

        // Source Switcher Overlay
        if (showSourcePicker) {
            WatchOverlayEntrance(
                entranceKey = "search_source_picker",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                SourcePickerOverlay(
                    sources = sources,
                    activeSourceId = settings.activeSearchSourceId,
                    searchedSourceIds = searchedSourceIds,
                    shapeSpec = shapeSpec,
                    onSelectSource = { selectedId ->
                        showSourcePicker = false
                        scope.launch {
                            if (selectedId > 0L) {
                                val chosen = sources.firstOrNull { it.id == selectedId }
                                if (chosen != null && !chosen.enabled) {
                                    sourceRepository.setSourceEnabled(selectedId, true)
                                }
                            } else {
                                searchedSourceIds = emptySet()
                            }
                            readerPreferences.updateActiveSearchSourceId(selectedId)
                            if (keyword.isNotBlank()) {
                                executeSearch(keyword, filterMode, overrideSourceId = selectedId)
                            }
                        }
                    },
                    onManageSources = {
                        showSourcePicker = false
                        onOpenSources()
                    },
                    onDismiss = { showSourcePicker = false }
                )
            }
        }

        // Book Detail & Add-to-Shelf Overlay
        val detail = selectedBook
        if (detail != null) {
            WatchOverlayEntrance(
                entranceKey = "search_detail_${detail.sourceId}_${detail.bookUrl}",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
                    .padding(
                        horizontal = shapeSpec.listHorizontalDp,
                        vertical = shapeSpec.listVerticalEdgeDp
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "书籍详情",
                            color = WatchPalette.TextSecondary,
                            fontSize = 12.sp
                        )
                        CompactActionPill(
                            text = "关闭",
                            onClick = { if (!isAddingBook) selectedBook = null }
                        )
                    }
                    Text(
                        text = detail.title,
                        color = WatchPalette.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "作者：${detail.author}\n来源：${detail.sourceName} (${detail.sourceType.displayName})",
                        color = WatchPalette.AccentBlue,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    if (detail.intro.isNotBlank()) {
                        Text(
                            text = detail.intro,
                            color = WatchPalette.TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                    if (downloadStatusText != null) {
                        Text(
                            text = downloadStatusText.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                    val offlinePauseFlag = remember(detail.bookUrl) { java.util.concurrent.atomic.AtomicBoolean(false) }
                    val onlineCheckpoints by BookChapterDownloadStore.checkpointsFlow.collectAsStateWithLifecycle()
                    val existingOnlineCp = remember(detail.bookUrl, detail.sourceId, onlineCheckpoints) {
                        val tid = BookChapterDownloadStore.buildTaskId(
                            BookChapterDownloadCheckpoint.KIND_ONLINE_SOURCE,
                            detail.bookUrl,
                            detail.sourceId
                        )
                        onlineCheckpoints.firstOrNull { it.taskId == tid }
                    }
                    if (isAddingBook && downloadStatusText?.startsWith("下载中") == true) {
                        CompactActionPill(
                            text = "暂停下载并保留进度（可续下）",
                            danger = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { offlinePauseFlag.set(true) }
                        )
                    }
                    if (addError != null) {
                        Text(
                            text = addError.orEmpty(),
                            color = WatchPalette.DangerRed,
                            fontSize = 12.sp
                        )
                    }
                    CompactActionPill(
                        text = when {
                            isAddingBook -> "处理中..."
                            detail.isDirectDownload -> "下载并立即阅读"
                            else -> "立即在线阅读"
                        },
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isAddingBook) return@CompactActionPill
                            isAddingBook = true
                            downloadStatusText = null
                            addError = null
                            scope.launch {
                                runCatching { bookRepository.addOnlineBookToShelf(detail) }
                                    .onSuccess { book ->
                                        isAddingBook = false
                                        selectedBook = null
                                        onOpenBook(book.id)
                                    }
                                    .onFailure { err ->
                                        isAddingBook = false
                                        addError = err.message ?: "加入书架失败"
                                    }
                            }
                        }
                    )
                    CompactActionPill(
                        text = if (detail.bookUrl in savedBookKeys) "已保存到书架 ✓" else "仅保存到书架",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (isAddingBook) return@CompactActionPill
                            isAddingBook = true
                            downloadStatusText = "正在保存到书架..."
                            addError = null
                            scope.launch {
                                runCatching { bookRepository.addOnlineBookToShelf(detail) }
                                    .onSuccess { book ->
                                        isAddingBook = false
                                        downloadStatusText = "已保存到书架：《${book.title}》"
                                        statusBanner = "已保存到书架：《${book.title}》"
                                    }
                                    .onFailure { err ->
                                        isAddingBook = false
                                        downloadStatusText = null
                                        addError = err.message ?: "保存失败"
                                    }
                            }
                        }
                    )
                    if (!detail.isDirectDownload) {
                        CompactActionPill(
                            text = "入架并整本加入后台缓存队列",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (isAddingBook) return@CompactActionPill
                                isAddingBook = true
                                addError = null
                                downloadStatusText = "正在入架并加入后台缓存队列..."
                                scope.launch {
                                    runCatching {
                                        val book = bookRepository.addOnlineBookToShelf(detail)
                                        OnlineCacheQueueManager.enqueueFullBook(book.id).getOrThrow()
                                        book
                                    }.onSuccess { book ->
                                        isAddingBook = false
                                        selectedBook = null
                                        statusBanner = "《${book.title}》已加入后台整本缓存队列"
                                        onOpenCacheQueue()
                                    }.onFailure { err ->
                                        isAddingBook = false
                                        downloadStatusText = null
                                        addError = err.message ?: "加入后台缓存队列失败"
                                    }
                                }
                            }
                        )
                        val configuredCount = settings.onlineDownloadChapterCount
                        val customLabel = if (configuredCount == 0) "全本" else "前 $configuredCount 章"
                        val primaryDownloadLabel = if (existingOnlineCp != null && existingOnlineCp.nextChapterIndex > 0) {
                            "继续下载（已下 ${existingOnlineCp.savedChapters}/${existingOnlineCp.totalChapters} 章）"
                        } else {
                            "离线下载（$customLabel）"
                        }
                        CompactActionPill(
                            text = primaryDownloadLabel,
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (isAddingBook) return@CompactActionPill
                                isAddingBook = true
                                addError = null
                                offlinePauseFlag.set(false)
                                downloadStatusText = if (existingOnlineCp != null && existingOnlineCp.nextChapterIndex > 0) {
                                    "正在从第 ${existingOnlineCp.nextChapterIndex + 1} 章接续下载..."
                                } else {
                                    "准备下载（$customLabel）..."
                                }
                                scope.launch {
                                    runCatching {
                                        bookRepository.downloadOnlineBookOffline(
                                            result = detail,
                                            maxChapters = configuredCount,
                                            isCancelled = { offlinePauseFlag.get() }
                                        ) { done, total, chTitle ->
                                            downloadStatusText = "下载中 ($done/$total)：$chTitle"
                                        }
                                    }.onSuccess { book ->
                                        isAddingBook = false
                                        downloadStatusText = null
                                        selectedBook = null
                                        onOpenBook(book.id)
                                    }.onFailure { err ->
                                        isAddingBook = false
                                        downloadStatusText = null
                                        addError = err.message ?: "离线下载失败"
                                    }
                                }
                            }
                        )
                        if (configuredCount != 0 && existingOnlineCp == null) {
                            CompactActionPill(
                                text = "离线下载全本",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    if (isAddingBook) return@CompactActionPill
                                    isAddingBook = true
                                    addError = null
                                    offlinePauseFlag.set(false)
                                    downloadStatusText = "准备下载全本..."
                                    scope.launch {
                                        runCatching {
                                            bookRepository.downloadOnlineBookOffline(
                                                result = detail,
                                                maxChapters = 0,
                                                isCancelled = { offlinePauseFlag.get() }
                                            ) { done, total, chTitle ->
                                                downloadStatusText = "下载中 ($done/$total)：$chTitle"
                                            }
                                        }.onSuccess { book ->
                                            isAddingBook = false
                                            downloadStatusText = null
                                            selectedBook = null
                                            onOpenBook(book.id)
                                        }.onFailure { err ->
                                            isAddingBook = false
                                            downloadStatusText = null
                                            addError = err.message ?: "全本下载失败"
                                        }
                                    }
                                }
                            )
                        }
                        if (existingOnlineCp != null && existingOnlineCp.savedChapters > 0 && !isAddingBook) {
                            CompactActionPill(
                                text = "先将已下 ${existingOnlineCp.savedChapters} 章入书架",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    isAddingBook = true
                                    addError = null
                                    scope.launch {
                                        runCatching {
                                            val dl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                WebBookExtractor.finalizePartialCheckpointToTxt(
                                                    existingOnlineCp,
                                                    bookRepository.internalBooksDir,
                                                    removeCheckpointAfter = false
                                                )
                                            }
                                            bookRepository.importLocalFile(dl.file)
                                        }.onSuccess { book ->
                                            isAddingBook = false
                                            selectedBook = null
                                            onOpenBook(book.id)
                                        }.onFailure { err ->
                                            isAddingBook = false
                                            addError = err.message ?: "导入已下章节失败"
                                        }
                                    }
                                }
                            )
                        }
                        CompactActionPill(
                            text = "自定义下载章数 / 选书权重",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showSearchPrefs = true }
                        )
                    }

                    // Manual switch source for this exact book + Similar discovery actions
                    Spacer(modifier = Modifier.height(2.dp))
                    CompactActionPill(
                        text = "换源找本书（排除当前源重搜）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isAddingBook) {
                                val excludeCurrent = setOf(detail.sourceId)
                                val bookTitle = detail.title
                                selectedBook = null
                                executeSearch(
                                    query = bookTitle,
                                    mode = SearchFilterMode.TITLE,
                                    overrideSourceId = 0L,
                                    excludeSourceIds = excludeCurrent,
                                    customHeaderLabel = "换源查找：《$bookTitle》（已排除 ${detail.sourceName}）"
                                )
                            }
                        }
                    )
                    CompactActionPill(
                        text = "全网找相似书名",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isAddingBook) executeSimilarSearch(detail, byContent = false)
                        }
                    )
                    CompactActionPill(
                        text = "全网找相似内容/题材",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!isAddingBook) executeSimilarSearch(detail, byContent = true)
                        }
                    )

                    // Instant on-device recommendations from current result pool
                    val localSimilarTitles = remember(detail, results) {
                        SimilarBookMatcher.findSimilarTitleBooks(detail, results, limit = 3)
                    }
                    val localSimilarContents = remember(detail, results) {
                        SimilarBookMatcher.findSimilarContentBooks(detail, results, limit = 3)
                    }

                    if (localSimilarTitles.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "相似书名推荐",
                            color = WatchPalette.AccentAmber,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        localSimilarTitles.forEach { m ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .watchTactilePress(lowSpec = lowSpec) {
                                        if (!isAddingBook) {
                                            selectedBook = m.book
                                            addError = null
                                            downloadStatusText = null
                                        }
                                    }
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(WatchPalette.SurfaceDark)
                                    .padding(horizontal = 9.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = m.book.title,
                                    color = WatchPalette.TextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${m.reason} · ${m.book.author}",
                                    color = WatchPalette.TextSecondary,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (localSimilarContents.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "相似内容推荐",
                            color = WatchPalette.AccentGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        localSimilarContents.forEach { m ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .watchTactilePress(lowSpec = lowSpec) {
                                        if (!isAddingBook) {
                                            selectedBook = m.book
                                            addError = null
                                            downloadStatusText = null
                                        }
                                    }
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(WatchPalette.SurfaceDark)
                                    .padding(horizontal = 9.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = m.book.title,
                                    color = WatchPalette.TextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${m.reason} · ${m.book.sourceName}",
                                    color = WatchPalette.TextSecondary,
                                    fontSize = 10.sp,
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
        if (showSearchPrefs) {
            WatchOverlayEntrance(
                entranceKey = "search_prefs_overlay",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                OnlineSearchPrefsOverlay(
                    initialWeights = settings.bookSelectionWeights,
                    initialDownloadChapters = settings.onlineDownloadChapterCount,
                    shapeSpec = shapeSpec,
                    onSave = { newWeights, newChapterCount ->
                        scope.launch {
                            readerPreferences.updateBookSelectionWeights(
                                original = newWeights.safeOriginal,
                                spinOff = newWeights.safeSpinOff,
                                fanfic = newWeights.safeFanfic
                            )
                            readerPreferences.updateOnlineDownloadChapterCount(newChapterCount)
                            // Immediately re-sort currently displayed search results with new weights
                            if (results.isNotEmpty() && keyword.isNotBlank()) {
                                results = results.sortedByDescending {
                                    SearchResultFilter.relevanceScore(it, keyword, filterMode, newWeights)
                                }
                            }
                            val cntDesc = if (newChapterCount == 0) "全本" else "${newChapterCount}章"
                            statusBanner = "已保存：权重 ${newWeights.summaryLabel()} · 下载 $cntDesc"
                            showSearchPrefs = false
                        }
                    },
                    onDismiss = { showSearchPrefs = false }
                )
            }
        }
    }
}

@Composable
private fun OnlineSearchPrefsOverlay(
    initialWeights: BookSelectionWeights,
    initialDownloadChapters: Int,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSave: (BookSelectionWeights, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var orig by remember { mutableIntStateOf(initialWeights.safeOriginal) }
    var spin by remember { mutableIntStateOf(initialWeights.safeSpinOff) }
    var fan by remember { mutableIntStateOf(initialWeights.safeFanfic) }
    var chapterInput by remember {
        mutableStateOf(if (initialDownloadChapters == 0) "0" else initialDownloadChapters.toString())
    }
    var validationError by remember { mutableStateOf<String?>(null) }

    val previewWeights = BookSelectionWeights(orig, spin, fan)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.97f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = shapeSpec.listHorizontalDp,
                    end = shapeSpec.listHorizontalDp,
                    top = shapeSpec.listVerticalEdgeDp,
                    bottom = shapeSpec.listVerticalEdgeDp + 20.dp
                ),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "选书权重与下载章数",
                    color = WatchPalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                CompactActionPill(text = "关闭", onClick = onDismiss)
            }

            Text(
                text = "当前占比：${previewWeights.summaryLabel()}（实时参与搜索排序）",
                color = WatchPalette.AccentGreen,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )

            WeightStepperCard(
                label = "原著权重",
                value = orig,
                percent = previewWeights.percent(WorkCategory.ORIGINAL),
                onChange = { orig = it.coerceIn(0, 100) }
            )
            WeightStepperCard(
                label = "外传权重",
                value = spin,
                percent = previewWeights.percent(WorkCategory.SPIN_OFF),
                onChange = { spin = it.coerceIn(0, 100) }
            )
            WeightStepperCard(
                label = "同人权重",
                value = fan,
                percent = previewWeights.percent(WorkCategory.FANFIC),
                onChange = { fan = it.coerceIn(0, 100) }
            )

            Text(text = "快捷权重方案", color = WatchPalette.TextSecondary, fontSize = 10.5.sp)
            CompactActionPill(
                text = "原著优先 (70 / 20 / 10)",
                modifier = Modifier.fillMaxWidth(),
                onClick = { orig = 70; spin = 20; fan = 10 }
            )
            CompactActionPill(
                text = "外传优先 (20 / 70 / 10)",
                modifier = Modifier.fillMaxWidth(),
                onClick = { orig = 20; spin = 70; fan = 10 }
            )
            CompactActionPill(
                text = "同人优先 (10 / 15 / 75)",
                modifier = Modifier.fillMaxWidth(),
                onClick = { orig = 10; spin = 15; fan = 75 }
            )
            CompactActionPill(
                text = "三类均衡 (34 / 33 / 33)",
                modifier = Modifier.fillMaxWidth(),
                onClick = { orig = 34; spin = 33; fan = 33 }
            )

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "自定义在线下载章数（0 = 全本，上限 ${ReaderPreferences.MAX_ONLINE_DOWNLOAD_CHAPTERS} 章）",
                color = WatchPalette.AccentBlue,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 8.dp)
            ) {
                if (chapterInput.isEmpty()) {
                    Text(
                        text = "输入正整数或 0(全本)",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                        fontSize = 11.sp
                    )
                }
                BasicTextField(
                    value = chapterInput,
                    onValueChange = {
                        chapterInput = it
                        validationError = null
                    },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 13.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CompactActionPill(
                    text = "设为 20 章",
                    accent = chapterInput == "20",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { chapterInput = "20"; validationError = null }
                )
                CompactActionPill(
                    text = "设为 50 章",
                    accent = chapterInput == "50",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { chapterInput = "50"; validationError = null }
                )
                CompactActionPill(
                    text = "设为 100 章",
                    accent = chapterInput == "100",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { chapterInput = "100"; validationError = null }
                )
                CompactActionPill(
                    text = "设为全本 (0)",
                    accent = chapterInput == "0" || chapterInput == "全本",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { chapterInput = "0"; validationError = null }
                )
            }

            if (validationError != null) {
                Text(
                    text = validationError.orEmpty(),
                    color = WatchPalette.DangerRed,
                    fontSize = 11.sp
                )
            }

            CompactActionPill(
                text = "保存权重与下载设置",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val parsed = ReaderPreferences.parseOnlineDownloadChapterCount(chapterInput)
                    if (parsed == null) {
                        validationError = "请输入 0（全本）或 1~${ReaderPreferences.MAX_ONLINE_DOWNLOAD_CHAPTERS} 的整数"
                    } else {
                        onSave(previewWeights, parsed)
                    }
                }
            )
        }
    }
}

@Composable
private fun WeightStepperCard(
    label: String,
    value: Int,
    percent: Int,
    onChange: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(WatchPalette.SurfaceDark)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "$label：$value（占 $percent%）",
            color = WatchPalette.TextPrimary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CompactActionPill(
                text = "-10",
                modifier = Modifier.weight(1f),
                onClick = { onChange(value - 10) }
            )
            CompactActionPill(
                text = "+10",
                accent = true,
                modifier = Modifier.weight(1f),
                onClick = { onChange(value + 10) }
            )
        }
    }
}

@Composable
private fun SourcePickerOverlay(
    sources: List<BookSourceSummary>,
    activeSourceId: Long,
    searchedSourceIds: Set<Long>,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSelectSource: (Long) -> Unit,
    onManageSources: () -> Unit,
    onDismiss: () -> Unit
) {
    val isAllSelected = activeSourceId == 0L || sources.none { it.id == activeSourceId }
    val enabledCount = sources.count { it.enabled }
    var filterQuery by remember { mutableStateOf("") }
    var onlyUnsearched by remember { mutableStateOf(false) }

    val filteredSources = remember(sources, filterQuery, onlyUnsearched, searchedSourceIds) {
        val q = filterQuery.trim().lowercase()
        sources
            .filter { src ->
                val matchText = q.isEmpty() || src.name.lowercase().contains(q)
                val matchUnsearched = !onlyUnsearched || src.id !in searchedSourceIds
                matchText && matchUnsearched
            }
            .sortedWith(
                compareBy<BookSourceSummary> { it.id in searchedSourceIds }
                    .thenByDescending { it.enabled }
            )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.97f))
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            item(key = "picker_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "手动切换书源 (${filteredSources.size})",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "关闭", onClick = onDismiss)
                }
            }

            item(key = "picker_filter") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(0.8.dp, WatchPalette.Divider, RoundedCornerShape(10.dp))
                            .padding(horizontal = 9.dp, vertical = 8.dp)
                    ) {
                        if (filterQuery.isEmpty()) {
                            Text(
                                text = "输入书源名快速筛选...",
                                color = WatchPalette.TextSecondary.copy(alpha = 0.7f),
                                fontSize = 11.sp
                            )
                        }
                        BasicTextField(
                            value = filterQuery,
                            onValueChange = { filterQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(WatchPalette.AccentBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (searchedSourceIds.isNotEmpty()) {
                        CompactActionPill(
                            text = if (onlyUnsearched) "筛选：仅看未搜过书源 ✓" else "筛选：仅看未搜过书源",
                            accent = onlyUnsearched,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { onlyUnsearched = !onlyUnsearched }
                        )
                    }
                }
            }

            item(key = "picker_all") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress { onSelectSource(0L) }
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isAllSelected) WatchPalette.AccentGreen.copy(alpha = 0.2f)
                            else WatchPalette.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (isAllSelected) WatchPalette.AccentGreen else WatchPalette.Divider,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 11.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = (if (isAllSelected) "✓ " else "") + "全部已启用书源（聚合重搜）",
                        color = if (isAllSelected) WatchPalette.AccentGreen else WatchPalette.TextPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "同时检索已启用的 $enabledCount 个书源",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            items(filteredSources, key = { "pick_${it.id}" }) { src ->
                val selected = activeSourceId == src.id
                val alreadySearched = src.id in searchedSourceIds
                val badge = runCatching { SourceType.valueOf(src.type).badge }.getOrDefault(src.type)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress { onSelectSource(src.id) }
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (selected) WatchPalette.AccentBlue.copy(alpha = 0.22f)
                            else WatchPalette.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (selected) WatchPalette.AccentBlue else WatchPalette.Divider,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 11.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = (if (selected) "✓ " else "") + src.name,
                        color = if (selected) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val triedLabel = when {
                        alreadySearched -> " · 本次已搜过"
                        searchedSourceIds.isNotEmpty() -> " · 未搜过"
                        else -> ""
                    }
                    Text(
                        text = "$badge · ${if (src.enabled) "已启用" else "点选将自动启用"}$triedLabel",
                        color = if (!alreadySearched && searchedSourceIds.isNotEmpty()) {
                            WatchPalette.AccentGreen
                        } else {
                            WatchPalette.TextSecondary
                        },
                        fontSize = 10.5.sp
                    )
                }
            }

            item(key = "picker_manage") {
                CompactActionPill(
                    text = "管理 / 导入更多书源 ›",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onManageSources
                )
            }
        }
    }
}

private fun hasSpeechRecognizer(context: Context): Boolean {
    return runCatching {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .resolveActivity(context.packageManager) != null
    }.getOrDefault(false)
}
