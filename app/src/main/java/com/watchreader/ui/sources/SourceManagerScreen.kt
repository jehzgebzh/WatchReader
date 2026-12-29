package com.watchreader.ui.sources

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.db.BookSourceSummary
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.source.LocalSourceFilterCategory
import com.watchreader.engine.source.LocalSourceSearchHelper
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.source.SourceType
import com.watchreader.server.LanAddressResolver
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

private val SOURCE_TYPE_BADGES: Map<String, String> =
    SourceType.entries.associate { it.name to it.badge }

@Composable
fun SourceManagerScreen(
    sourceRepository: SourceRepository,
    readerPreferences: ReaderPreferences,
    onOpenWifiAssistant: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val sources by sourceRepository.observeSourceSummaries().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var showAddLegadoWebDialog by remember { mutableStateOf(false) }
    var showAddWebsiteDialog by remember { mutableStateOf(false) }
    var showLocalArchivePicker by remember { mutableStateOf(false) }
    var loginTargetSource by remember { mutableStateOf<BookSourceEntity?>(null) }
    var loggedInIds by remember { mutableStateOf(SourceCookieStore.getLoggedInSourceIds()) }
    var filterQuery by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(LocalSourceFilterCategory.ALL) }

    val activeSourceId = settings.activeSearchSourceId
    val enabledSources = remember(sources) { sources.filter { it.enabled } }
    val pinnedSource = remember(sources, activeSourceId) {
        if (activeSourceId > 0L) sources.firstOrNull { it.id == activeSourceId } else null
    }
    val isSingleSourceMode = pinnedSource != null
    val isCompactRound = shapeSpec.isRound && minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp) <= 200
    val isSearchingLocal = filterQuery.isNotBlank() || activeFilter != LocalSourceFilterCategory.ALL
    val filteredSources = remember(sources, filterQuery, activeFilter) {
        LocalSourceSearchHelper.filterAndRankSources(
            sources = sources,
            rawQuery = filterQuery,
            category = activeFilter
        )
    }

    LaunchedEffect(Unit) {
        sourceRepository.ensureDefaultPublicOpdsSeeded()
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    val s = latestSettings
                    s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
                },
                onFrameDelta = { delta ->
                    listState.dispatchRawDelta(delta)
                }
            )
        }
    }

    fun switchToNextSource() {
        val pool = enabledSources.ifEmpty { sources }
        if (pool.isEmpty()) {
            feedbackBanner = "暂无可切换书源，请先恢复内置源或导入"
            return
        }
        scope.launch {
            val currentIdx = pool.indexOfFirst { it.id == activeSourceId }
            val nextTarget = when {
                currentIdx < 0 -> pool.first()
                currentIdx + 1 < pool.size -> pool[currentIdx + 1]
                else -> null // wrap back to All-Enabled mode
            }
            if (nextTarget == null) {
                readerPreferences.updateActiveSearchSourceId(0L)
                feedbackBanner = "已切换为：全部已启用聚合搜 (${pool.size}个)"
            } else {
                if (!nextTarget.enabled) {
                    sourceRepository.setSourceEnabled(nextTarget.id, true)
                }
                readerPreferences.updateActiveSearchSourceId(nextTarget.id)
                feedbackBanner = "已换源 → ${nextTarget.name}"
            }
            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isCompactRound) "书源 (${sources.size})" else "书源管理 (${sources.size})",
                        color = WatchPalette.TextPrimary,
                        fontSize = if (isCompactRound) 14.sp else 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            // Pinned top local book-source search & category filter bar
            item(key = "source_filter_bar") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceDark)
                            .border(
                                width = if (filterQuery.isNotBlank()) 1.dp else 0.8.dp,
                                color = if (filterQuery.isNotBlank()) WatchPalette.AccentBlue else WatchPalette.GlassBorderSubtle,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = if (isCompactRound) 8.dp else 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (filterQuery.isEmpty()) {
                                Text(
                                    text = if (isCompactRound) "搜书源（名/域名/类型）" else "搜索本地书源（名称/域名/类型）",
                                    color = WatchPalette.TextSecondary,
                                    fontSize = if (isCompactRound) 10.5.sp else 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = filterQuery,
                                onValueChange = { filterQuery = it },
                                singleLine = true,
                                textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                                cursorBrush = SolidColor(WatchPalette.AccentBlue),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (filterQuery.isNotEmpty()) {
                            Text(
                                text = "清空",
                                color = WatchPalette.AccentBlue,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .watchTactilePress(lowSpec = lowSpec) { filterQuery = "" }
                                    .padding(start = 6.dp)
                            )
                        }
                    }
                    CompactActionPill(
                        text = if (isCompactRound) {
                            "筛选：${activeFilter.label} (${filteredSources.size}/${sources.size})"
                        } else {
                            "分组筛选：${activeFilter.label}（${filteredSources.size}/${sources.size} · 点此切换）"
                        },
                        accent = activeFilter != LocalSourceFilterCategory.ALL,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val all = LocalSourceFilterCategory.entries
                            activeFilter = all[(all.indexOf(activeFilter) + 1) % all.size]
                        }
                    )
                    if (isSearchingLocal && filteredSources.isNotEmpty()) {
                        val firstMatch = filteredSources.first()
                        val disabledMatches = filteredSources.filter { !it.enabled }
                        val onLockFirst: () -> Unit = {
                            scope.launch {
                                if (!firstMatch.enabled) {
                                    sourceRepository.setSourceEnabled(firstMatch.id, true)
                                }
                                readerPreferences.updateActiveSearchSourceId(firstMatch.id)
                                feedbackBanner = "已锁定搜索命中源：${firstMatch.name}"
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                        val onEnableMatches: () -> Unit = {
                            scope.launch {
                                disabledMatches.forEach { src ->
                                    sourceRepository.setSourceEnabled(src.id, true)
                                }
                                feedbackBanner = "已批量启用 ${disabledMatches.size} 个命中书源"
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                        val onResetSearch: () -> Unit = {
                            filterQuery = ""
                            activeFilter = LocalSourceFilterCategory.ALL
                        }
                        if (isCompactRound) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                CompactActionPill(
                                    text = "锁定首项：${firstMatch.name}",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onLockFirst
                                )
                                if (disabledMatches.isNotEmpty()) {
                                    CompactActionPill(
                                        text = "启用全部命中 (${disabledMatches.size})",
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = onEnableMatches
                                    )
                                } else {
                                    CompactActionPill(
                                        text = "重置搜索",
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = onResetSearch
                                    )
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                CompactActionPill(
                                    text = "锁定首项",
                                    accent = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = onLockFirst
                                )
                                if (disabledMatches.isNotEmpty()) {
                                    CompactActionPill(
                                        text = "启用命中(${disabledMatches.size})",
                                        modifier = Modifier.weight(1f),
                                        onClick = onEnableMatches
                                    )
                                } else if (filterQuery.isNotEmpty() || activeFilter != LocalSourceFilterCategory.ALL) {
                                    CompactActionPill(
                                        text = "重置搜索",
                                        modifier = Modifier.weight(1f),
                                        onClick = onResetSearch
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // When actively searching/filtering local sources, jump straight to matching results
            if (!isSearchingLocal) {
                // Default Source Quick Switcher Card (Toggle + 1-Tap Cycle Switch)
                item(key = "default_source_switch_card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isSingleSourceMode) WatchPalette.AccentBlue.copy(alpha = 0.16f)
                            else WatchPalette.AccentGreen.copy(alpha = 0.14f)
                        )
                        .border(
                            1.dp,
                            if (isSingleSourceMode) WatchPalette.AccentBlue else WatchPalette.AccentGreen,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 11.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    // Top row: Default Source Mode Toggle Switch
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "默认书源切换",
                            color = WatchPalette.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        val pillColorState = animateColorAsState(
                            targetValue = if (isSingleSourceMode) WatchPalette.AccentBlue else WatchPalette.AccentGreen,
                            animationSpec = WatchMotion.switchTrackColorSpec(lowSpec),
                            label = "source_mode_pill_color"
                        )
                        val modeFractionState = animateFloatAsState(
                            targetValue = if (isSingleSourceMode) 1f else 0f,
                            animationSpec = WatchMotion.switchThumbSpec(lowSpec),
                            label = "source_mode_thumb"
                        )
                        val density = LocalDensity.current
                        val dotTravelPx = remember(density) { with(density) { 44.dp.toPx() } }
                        val textShiftPx = remember(density) { with(density) { 12.dp.toPx() } }

                        Box(
                            modifier = Modifier
                                .width(66.dp)
                                .watchTactilePress(lowSpec = lowSpec) {
                                    scope.launch {
                                        if (isSingleSourceMode) {
                                            readerPreferences.updateActiveSearchSourceId(0L)
                                            feedbackBanner = "已切换开关：全部已启用书源聚合"
                                        } else {
                                            val first = enabledSources.firstOrNull() ?: sources.firstOrNull()
                                            if (first != null) {
                                                if (!first.enabled) {
                                                    sourceRepository.setSourceEnabled(first.id, true)
                                                }
                                                readerPreferences.updateActiveSearchSourceId(first.id)
                                                feedbackBanner = "已开启单源默认：${first.name}"
                                            }
                                        }
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                    }
                                }
                                .clip(RoundedCornerShape(14.dp))
                                .drawBehind {
                                    drawRoundRect(
                                        color = pillColorState.value,
                                        cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                                    )
                                }
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer {
                                        translationX = dotTravelPx * modeFractionState.value
                                    }
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(WatchPalette.PureBlack)
                            )
                            Text(
                                text = if (isSingleSourceMode) "单源" else "聚合",
                                color = WatchPalette.PureBlack,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.graphicsLayer {
                                    translationX = textShiftPx * (1f - modeFractionState.value)
                                }
                            )
                        }
                    }

                    // Active default source display
                    Text(
                        text = if (pinnedSource != null) {
                            "当前默认：★ ${pinnedSource.name}"
                        } else {
                            "当前默认：全部已启用聚合 (${enabledSources.size}个)"
                        },
                        color = if (pinnedSource != null) WatchPalette.AccentBlue else WatchPalette.AccentGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    // Full-width stacked switching actions
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        CompactActionPill(
                            text = "一键切换下一个默认源 ↻",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { switchToNextSource() }
                        )
                        CompactActionPill(
                            text = "全部已启用源聚合搜索",
                            accent = !isSingleSourceMode,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    readerPreferences.updateActiveSearchSourceId(0L)
                                    feedbackBanner = "已切回：全部已启用聚合搜索"
                                    if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                }
                            }
                        )
                    }
                }
            }

            // Quick toolbar stacked full-width vertically (including dedup & offline rule check)
            item(key = "quick_actions") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CompactActionPill(
                        text = "一键删除重复书源（智能去重）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val report = sourceRepository.deduplicateSources()
                                if (activeSourceId > 0L && activeSourceId in report.removedIds) {
                                    readerPreferences.updateActiveSearchSourceId(0L)
                                }
                                feedbackBanner = if (report.removedCount > 0) {
                                    "已删除 ${report.removedCount} 个重复书源（合并 ${report.duplicateGroupCount} 组），剩余 ${report.remainingCount} 个"
                                } else {
                                    "当前 ${report.remainingCount} 个书源无重复项"
                                }
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        }
                    )
                    CompactActionPill(
                        text = "离线规则自检（停用残缺/异常源）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val audit = sourceRepository.auditAndDisableBrokenSources()
                                feedbackBanner = if (audit.disabledCount > 0) {
                                    "已检测 ${audit.totalChecked} 源：停用 ${audit.disabledCount} 个异常源（残缺 ${audit.severeInvalidCount} / 需WebView ${audit.webViewWarningCount}）"
                                } else {
                                    "已检测 ${audit.totalChecked} 源，当前启用源规则结构均正常"
                                }
                            }
                        }
                    )
                    CompactActionPill(
                        text = "恢复内置中文与公版书源",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val cnt = sourceRepository.restoreBuiltInSources()
                                feedbackBanner = "已更新并启用 $cnt 个内置中文/公版书源"
                            }
                        }
                    )
                    CompactActionPill(
                        text = "全部启用（${sources.size}源）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                sourceRepository.setAllSourcesEnabled(true)
                                feedbackBanner = "已启用全部书源"
                            }
                        }
                    )
                    CompactActionPill(
                        text = "全部停用（方便单选换源）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                sourceRepository.setAllSourcesEnabled(false)
                                readerPreferences.updateActiveSearchSourceId(0L)
                                feedbackBanner = "已停用全部书源，可在上方搜索启用常用源"
                            }
                        }
                    )
                }
            }
            } // end if (!isSearchingLocal)

            if (feedbackBanner != null) {
                item(key = "feedback") {
                    WatchOverlayEntrance(
                        entranceKey = feedbackBanner,
                        applyScale = false,
                        slideFromTop = false,
                        lowSpec = lowSpec
                    ) {
                        Text(
                            text = feedbackBanner.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            }

            if (!isSearchingLocal) {
            item(key = "local_archive_cta") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec) { showLocalArchivePicker = true }
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.AccentAmber.copy(alpha = 0.2f))
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "+ 导入本地压缩包 / JSON 书源",
                        color = WatchPalette.AccentAmber,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "自动解压 .zip 压缩包并解析内含的 JSON 网站/Legado 书源（自动去重）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            item(key = "custom_website_cta") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec) { showAddWebsiteDialog = true }
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.AccentPurple.copy(alpha = 0.2f))
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "+ 直连网站 / 下载站 / 书源链接",
                        color = WatchPalette.AccentPurple,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "直接粘贴小说站、TXT/EPUB 下载站、OPDS 或 Legado 订阅 URL",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            item(key = "legado_web_cta") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec) { showAddLegadoWebDialog = true }
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.AccentGreen.copy(alpha = 0.16f))
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "+ 直连手机 Legado Web 服务",
                        color = WatchPalette.AccentGreen,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "连开源「阅读」App 同步书架并离线下载（搜 * 列全书架）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            item(key = "wifi_import_cta") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .watchTactilePress(lowSpec = lowSpec, onClick = onOpenWifiAssistant)
                        .clip(RoundedCornerShape(12.dp))
                        .background(WatchPalette.AccentBlue.copy(alpha = 0.2f))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "+ 通过 Wi-Fi 助手导入更多书源",
                        color = WatchPalette.AccentBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "手机扫码支持导入 Legado JSON / 订阅链接 / OPDS / WebDAV",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }
            } // end if (!isSearchingLocal)

            if (filteredSources.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = if (sources.isEmpty()) {
                            "暂无书源，可点上方「恢复内置中文与公版书源」或通过 Wi-Fi 导入。"
                        } else {
                            "当前筛选条件下无匹配书源，可切换分组或清空搜索词。"
                        },
                        color = WatchPalette.TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            } else {
                items(
                    items = filteredSources,
                    key = { it.id },
                    contentType = { "source_card" }
                ) { source ->
                    val isPinned = activeSourceId == source.id
                    val isLoggedIn = source.id in loggedInIds
                    SourceItemCard(
                        source = source,
                        isPinned = isPinned,
                        isLoggedIn = isLoggedIn,
                        onSelectActive = {
                            scope.launch {
                                if (isPinned) {
                                    readerPreferences.updateActiveSearchSourceId(0L)
                                    feedbackBanner = "已取消锁定，切回全部聚合搜索"
                                } else {
                                    if (!source.enabled) {
                                        sourceRepository.setSourceEnabled(source.id, true)
                                    }
                                    readerPreferences.updateActiveSearchSourceId(source.id)
                                    feedbackBanner = "已设为默认书源：${source.name}"
                                }
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }
                        },
                        onLogin = {
                            scope.launch {
                                val full = sourceRepository.getSourceById(source.id)
                                if (full != null) {
                                    loginTargetSource = full
                                } else {
                                    feedbackBanner = "未找到该书源配置"
                                }
                            }
                        },
                        onToggle = {
                            scope.launch {
                                val nextEnabled = !source.enabled
                                sourceRepository.setSourceEnabled(source.id, nextEnabled)
                                if (!nextEnabled && isPinned) {
                                    readerPreferences.updateActiveSearchSourceId(0L)
                                }
                            }
                        },
                        onDelete = {
                            scope.launch {
                                if (isPinned) {
                                    readerPreferences.updateActiveSearchSourceId(0L)
                                }
                                SourceCookieStore.clearLogin(source.id)
                                loggedInIds = SourceCookieStore.getLoggedInSourceIds()
                                sourceRepository.deleteSource(source.id)
                            }
                        }
                    )
                }
            }
        }

        if (showLocalArchivePicker) {
            LocalSourceArchivePickerOverlay(
                sourceRepository = sourceRepository,
                shapeSpec = shapeSpec,
                onImported = { msg ->
                    showLocalArchivePicker = false
                    feedbackBanner = msg
                    if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                },
                onDismiss = { showLocalArchivePicker = false }
            )
        }

        loginTargetSource?.let { target ->
            SourceLoginOverlay(
                source = target,
                shapeSpec = shapeSpec,
                onSaved = { msg ->
                    loginTargetSource = null
                    loggedInIds = SourceCookieStore.getLoggedInSourceIds()
                    feedbackBanner = msg
                    if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                },
                onCleared = { msg ->
                    loginTargetSource = null
                    loggedInIds = SourceCookieStore.getLoggedInSourceIds()
                    feedbackBanner = msg
                },
                onDismiss = { loginTargetSource = null }
            )
        }

        if (showAddWebsiteDialog) {
            WatchOverlayEntrance(
                entranceKey = "add_website_overlay",
                lowSpec = lowSpec
            ) {
                AddCustomWebsiteOverlay(
                    shapeSpec = shapeSpec,
                    onAdd = { name, siteUrl, searchTemplate ->
                        scope.launch {
                            runCatching {
                                sourceRepository.importWebsiteOrSourceAuto(
                                    rawUrl = siteUrl,
                                    customName = name,
                                    searchTemplate = searchTemplate
                                )
                            }.onSuccess { msg ->
                                showAddWebsiteDialog = false
                                feedbackBanner = msg
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }.onFailure { err ->
                                feedbackBanner = err.message ?: "导入网站源失败"
                            }
                        }
                    },
                    onDismiss = { showAddWebsiteDialog = false }
                )
            }
        }

        if (showAddLegadoWebDialog) {
            WatchOverlayEntrance(
                entranceKey = "add_legado_web_overlay",
                lowSpec = lowSpec
            ) {
                AddLegadoWebOverlay(
                    shapeSpec = shapeSpec,
                    onAdd = { name, url, token ->
                        scope.launch {
                            runCatching {
                                val newId = sourceRepository.addLegadoWebSource(name, url, token)
                                readerPreferences.updateActiveSearchSourceId(newId)
                            }.onSuccess {
                                showAddLegadoWebDialog = false
                                feedbackBanner = "已添加并设为默认：${name.ifBlank { "手机 Legado 书架" }}（去搜书输入 * 可看全书架）"
                                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                            }.onFailure { err ->
                                feedbackBanner = err.message ?: "添加失败"
                                showAddLegadoWebDialog = false
                            }
                        }
                    },
                    onDismiss = { showAddLegadoWebDialog = false }
                )
            }
        }
    }
}

@Composable
private fun AddLegadoWebOverlay(
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onAdd: (name: String, serverUrl: String, token: String) -> Unit,
    onDismiss: () -> Unit
) {
    val defaultPrefix = remember {
        val ip = LanAddressResolver.inspectNetwork().ipAddress.orEmpty()
        val prefix = ip.substringBeforeLast('.', "")
        if (prefix.isNotBlank()) "http://$prefix.:1122" else "http://192.168.1.:1122"
    }
    var urlInput by remember { mutableStateOf(defaultPrefix) }
    var tokenInput by remember { mutableStateOf("") }
    val urlFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.97f))
            .padding(horizontal = shapeSpec.listHorizontalDp, vertical = shapeSpec.listVerticalEdgeDp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "连手机 Legado 服务",
                    color = WatchPalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "关闭", onClick = onDismiss)
            }
            Text(
                text = "在手机「阅读」App 打开 Web 服务，填入显示的地址（如 http://192.168.1.5:1122）：",
                color = WatchPalette.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(1.dp, WatchPalette.Divider, RoundedCornerShape(9.dp))
                    .clickable {
                        urlFocus.requestFocus()
                        keyboard?.show()
                    }
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(urlFocus)
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(1.dp, WatchPalette.Divider, RoundedCornerShape(9.dp))
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                if (tokenInput.isEmpty()) {
                    Text(
                        text = "可选：访问令牌 Token（没开可留空）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                BasicTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            CompactActionPill(
                text = "保存并设为默认书源",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    keyboard?.hide()
                    onAdd("手机 Legado 书架", urlInput, tokenInput)
                }
            )
        }
    }
}

@Composable
private fun SourceItemCard(
    source: BookSourceSummary,
    isPinned: Boolean,
    isLoggedIn: Boolean,
    onSelectActive: () -> Unit,
    onLogin: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit
) {
    val typeLabel = SOURCE_TYPE_BADGES[source.type] ?: source.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(WatchPalette.SurfaceDark)
            .border(
                width = if (isPinned) 1.dp else 0.dp,
                color = if (isPinned) WatchPalette.AccentBlue else WatchPalette.SurfaceDark,
                shape = RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = (if (isPinned) "★ " else "") + source.name,
            color = if (source.enabled) WatchPalette.TextPrimary else WatchPalette.TextSecondary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = "$typeLabel" +
                (if (isLoggedIn) " · 已登录✓" else "") +
                (if (source.hasUnsupportedJs) " · ⚠需WebView" else "") +
                "\n${source.baseUrl}",
            color = when {
                isLoggedIn -> WatchPalette.AccentGreen
                source.hasUnsupportedJs -> WatchPalette.AccentAmber
                else -> WatchPalette.TextSecondary
            },
            fontSize = 11.sp,
            lineHeight = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            CompactActionPill(
                text = if (isPinned) "当前默认搜书源 ✓" else "设为默认搜书源",
                accent = isPinned,
                modifier = Modifier.fillMaxWidth(),
                onClick = onSelectActive
            )
            if (source.type == SourceType.LEGADO.name || source.type == SourceType.CUSTOM_WEBSITE.name) {
                CompactActionPill(
                    text = if (isLoggedIn) "登录态 / Cookie 管理 ✓" else "书源登录 / 配置 Cookie",
                    accent = isLoggedIn,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onLogin
                )
            }
            CompactActionPill(
                text = if (source.enabled) "状态：已启用（点此停用）" else "状态：已停用（点此启用）",
                accent = source.enabled && !isPinned,
                modifier = Modifier.fillMaxWidth(),
                onClick = onToggle
            )
            CompactActionPill(
                text = "删除此书源",
                danger = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun AddCustomWebsiteOverlay(
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onAdd: (name: String, siteUrl: String, searchTemplate: String) -> Unit,
    onDismiss: () -> Unit
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val scrollState = rememberScrollState()
    var siteUrl by remember { mutableStateOf("https://") }
    var siteName by remember { mutableStateOf("") }
    var searchTemplate by remember { mutableStateOf("") }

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
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "直连网站 / 下载站",
                    color = WatchPalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "取消", onClick = onDismiss)
            }
            Text(
                text = "粘贴小说站、TXT/EPUB 下载站、OPDS 或 Legado JSON 订阅链接，系统会自动识别类型。",
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp,
                lineHeight = 14.sp
            )

            Text(text = "网站 / 下载站 / 订阅 URL", color = WatchPalette.AccentBlue, fontSize = 11.sp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = siteUrl,
                    onValueChange = { siteUrl = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Text(text = "显示名称（可留空自动取域名）", color = WatchPalette.TextSecondary, fontSize = 10.sp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = siteName,
                    onValueChange = { siteName = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 12.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Text(text = "站内搜索模板（可选，含 {key}）", color = WatchPalette.TextSecondary, fontSize = 10.sp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = searchTemplate,
                    onValueChange = { searchTemplate = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(2.dp))
            CompactActionPill(
                text = "自动识别并添加",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    keyboardController?.hide()
                    onAdd(siteName.trim(), siteUrl.trim(), searchTemplate.trim())
                }
            )
        }
    }
}
