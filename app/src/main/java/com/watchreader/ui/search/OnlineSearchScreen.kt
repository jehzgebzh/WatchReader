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
import androidx.wear.compose.material.Text
import com.watchreader.data.db.BookSourceSummary
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SimilarBookMatcher
import com.watchreader.engine.source.SourceType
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
    var isAddingBook by remember { mutableStateOf(false) }
    var downloadStatusText by remember { mutableStateOf<String?>(null) }
    var addError by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var resultHeaderLabel by remember { mutableStateOf<String?>(null) }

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
        overrideSourceId: Long? = null
    ) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            statusBanner = "请输入作品名、作者名或内容关键词"
            return
        }
        keyword = clean
        filterMode = mode
        resultHeaderLabel = null
        keyboardController?.hide()
        searchJob?.cancel()
        searchJob = scope.launch {
            isSearching = true
            statusBanner = null
            results = emptyList()
            sourceRepository.ensureDefaultPublicOpdsSeeded()
            sourceRepository.recordSearch(clean, mode)

            val targetId = overrideSourceId ?: latestSettings.activeSearchSourceId
            val targetSources: List<com.watchreader.data.db.BookSourceEntity>
            var cappedHint: String? = null
            if (targetId > 0L) {
                val single = sourceRepository.getSourceById(targetId)
                if (single != null) {
                    targetSources = listOf(single)
                } else {
                    val (capped, totalEnabled) = sourceRepository.getEnabledSourcesCapped(
                        OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH
                    )
                    targetSources = capped
                    if (totalEnabled > capped.size) {
                        cappedHint = "已启用 $totalEnabled 源，为保证手表流畅仅检索前 ${capped.size} 优先源（可锁定单源精准搜索）"
                    }
                }
            } else {
                val (capped, totalEnabled) = sourceRepository.getEnabledSourcesCapped(
                    OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH
                )
                targetSources = capped
                if (totalEnabled > capped.size) {
                    cappedHint = "已启用 $totalEnabled 源，为保证手表流畅仅检索前 ${capped.size} 优先源（可锁定单源精准搜索）"
                }
            }

            if (targetSources.isEmpty()) {
                isSearching = false
                statusBanner = "暂无已启用书源，请点上方「切换」或「书源设置」启用"
                return@launch
            }

            onlineSearchEngine.searchStreaming(targetSources, clean, mode).collect { event ->
                results = event.results
                completedSources = event.completedSources
                totalSources = event.totalSources
                isSearching = !event.finished
                if (event.warningMessage != null) {
                    statusBanner = event.warningMessage
                } else if (event.finished && event.results.isEmpty()) {
                    statusBanner = if (targetId > 0L) {
                        "当前单源未找到「$clean」，可点上方「切换」换其他书源或切回全部聚合"
                    } else {
                        "未找到匹配「$clean」的书籍，可换关键词或通过 Wi-Fi 导入更多 Legado 书源"
                    }
                } else if (event.finished && cappedHint != null) {
                    statusBanner = cappedHint
                }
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

    // Crown scrolling support
    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { raw ->
                if (selectedBook == null && !showSourcePicker) {
                    val s = latestSettings
                    val directed = s.applyCrownDirection(raw.deltaPixels)
                    listState.dispatchRawDelta(directed * s.crownScrollSpeed.coerceIn(4f, 24f))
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
                        .clip(RoundedCornerShape(10.dp))
                        .background(WatchPalette.SurfaceDark)
                        .border(
                            1.dp,
                            if (pinnedSource != null) WatchPalette.AccentBlue else WatchPalette.Divider,
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { showSourcePicker = true }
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

                    // Filter mode selector in clean 2x2 grid: 综合 / 作品名 / 作者名 / 相似内容
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            listOf(SearchFilterMode.ALL, SearchFilterMode.TITLE).forEach { mode ->
                                CompactActionPill(
                                    text = mode.label,
                                    accent = filterMode == mode,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        filterMode = mode
                                        if (keyword.isNotBlank()) executeSearch(keyword, mode)
                                    }
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            listOf(SearchFilterMode.AUTHOR, SearchFilterMode.SIMILAR_CONTENT).forEach { mode ->
                                CompactActionPill(
                                    text = mode.label,
                                    accent = filterMode == mode,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        filterMode = mode
                                        if (keyword.isNotBlank()) executeSearch(keyword, mode)
                                    }
                                )
                            }
                        }
                    }

                    // Action buttons: Search + Voice/Phone-assisted search
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = if (isSearching) "搜索中" else "立即搜索",
                            accent = true,
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1.1f),
                            onClick = { executeSearch() }
                        )
                        if (hasVoiceInput) {
                            CompactActionPill(
                                text = "语音",
                                horizontalPadding = 4.dp,
                                modifier = Modifier.weight(0.9f),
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
                                text = "手机代搜",
                                horizontalPadding = 4.dp,
                                modifier = Modifier.weight(1f),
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
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .clickable {
                                selectedBook = item
                                addError = null
                                downloadStatusText = null
                            }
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
                            text = "${item.author} · ${item.sourceName}",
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            listOf("三国演义", "红楼梦", "鲁迅").forEach { sample ->
                                CompactActionPill(
                                    text = sample,
                                    modifier = Modifier.weight(1f),
                                    onClick = { executeSearch(sample, SearchFilterMode.ALL) }
                                )
                            }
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
                                modifier = Modifier.clickable {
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
                                .clip(RoundedCornerShape(10.dp))
                                .background(WatchPalette.SurfaceDark)
                                .clickable { executeSearch(entry.keyword, mode) }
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
            SourcePickerOverlay(
                sources = sources,
                activeSourceId = settings.activeSearchSourceId,
                shapeSpec = shapeSpec,
                onSelectSource = { selectedId ->
                    showSourcePicker = false
                    scope.launch {
                        if (selectedId > 0L) {
                            val chosen = sources.firstOrNull { it.id == selectedId }
                            if (chosen != null && !chosen.enabled) {
                                sourceRepository.setSourceEnabled(selectedId, true)
                            }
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

        // Book Detail & Add-to-Shelf Overlay
        val detail = selectedBook
        if (detail != null) {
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
                    if (addError != null) {
                        Text(
                            text = addError.orEmpty(),
                            color = WatchPalette.DangerRed,
                            fontSize = 12.sp
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        CompactActionPill(
                            text = when {
                                isAddingBook -> "处理中..."
                                detail.isDirectDownload -> "下载阅读"
                                else -> "在线阅读"
                            },
                            accent = true,
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(1.05f),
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
                            text = if (detail.bookUrl in savedBookKeys) "已在书架✓" else "存书架",
                            horizontalPadding = 4.dp,
                            modifier = Modifier.weight(0.95f),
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
                    }
                    if (!detail.isDirectDownload) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            CompactActionPill(
                                text = "下载前30章",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (isAddingBook) return@CompactActionPill
                                    isAddingBook = true
                                    addError = null
                                    downloadStatusText = "准备下载..."
                                    scope.launch {
                                        runCatching {
                                            bookRepository.downloadOnlineBookOffline(
                                                result = detail,
                                                maxChapters = 30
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
                            CompactActionPill(
                                text = "下载全本",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (isAddingBook) return@CompactActionPill
                                    isAddingBook = true
                                    addError = null
                                    downloadStatusText = "准备下载全本..."
                                    scope.launch {
                                        runCatching {
                                            bookRepository.downloadOnlineBookOffline(
                                                result = detail,
                                                maxChapters = 150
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
                    }

                    // Cross-source Similar Title & Similar Content discovery actions
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        CompactActionPill(
                            text = "找相似书名",
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!isAddingBook) executeSimilarSearch(detail, byContent = false)
                            }
                        )
                        CompactActionPill(
                            text = "找相似内容",
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (!isAddingBook) executeSimilarSearch(detail, byContent = true)
                            }
                        )
                    }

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
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(WatchPalette.SurfaceDark)
                                    .clickable {
                                        if (!isAddingBook) {
                                            selectedBook = m.book
                                            addError = null
                                            downloadStatusText = null
                                        }
                                    }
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
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(WatchPalette.SurfaceDark)
                                    .clickable {
                                        if (!isAddingBook) {
                                            selectedBook = m.book
                                            addError = null
                                            downloadStatusText = null
                                        }
                                    }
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
}

@Composable
private fun SourcePickerOverlay(
    sources: List<BookSourceSummary>,
    activeSourceId: Long,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSelectSource: (Long) -> Unit,
    onManageSources: () -> Unit,
    onDismiss: () -> Unit
) {
    val isAllSelected = activeSourceId == 0L || sources.none { it.id == activeSourceId }
    val enabledCount = sources.count { it.enabled }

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
                        text = "切换搜索书源",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "关闭", onClick = onDismiss)
                }
            }

            item(key = "picker_all") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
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
                        .clickable { onSelectSource(0L) }
                        .padding(horizontal = 11.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = (if (isAllSelected) "✓ " else "") + "全部已启用书源（聚合搜）",
                        color = if (isAllSelected) WatchPalette.AccentGreen else WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "同时检索已启用的 $enabledCount 个书源",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }

            items(sources, key = { "pick_${it.id}" }) { src ->
                val selected = activeSourceId == src.id
                val badge = runCatching { SourceType.valueOf(src.type).badge }.getOrDefault(src.type)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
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
                        .clickable { onSelectSource(src.id) }
                        .padding(horizontal = 11.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = (if (selected) "✓ " else "") + src.name,
                        color = if (selected) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$badge · ${if (src.enabled) "已启用" else "点选将自动启用"}",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp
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
