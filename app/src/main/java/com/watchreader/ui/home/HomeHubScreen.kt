package com.watchreader.ui.home

import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RectF
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.snapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.Text
import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private const val CARD_HEIGHT_DP = 70f
private const val TOOL_BAR_HEIGHT_DP = 30f
private const val ITEM_SPACING_DP = 6f
private const val HEADER_SAFE_HEIGHT_DP = 30f

private val StackCardShape = RoundedCornerShape(STACK_CARD_CORNER_RADIUS_DP.dp)
private val StackBadgeShape = RoundedCornerShape(6.dp)
private val ToolPillShape = RoundedCornerShape(13.dp)
private val HeaderChipShape = RoundedCornerShape(12.dp)
private val FooterPillShape = RoundedCornerShape(16.dp)

private enum class ToolBarIconType {
    LOCAL,
    IMPORT,
    CALIBRATE,
    CLEAN
}

@Suppress("UNUSED_PARAMETER")
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeHubScreen(
    bookRepository: BookRepository,
    sourceRepository: SourceRepository,
    readerPreferences: ReaderPreferences,
    onOpenBookshelf: () -> Unit,
    onOpenBook: (Long) -> Unit,
    onOpenOnlineSearch: () -> Unit,
    onOpenWebBrowser: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenWifiTransfer: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenCustomLinks: () -> Unit,
    onOpenCalibration: () -> Unit,
    onOpenDeviceAdapt: () -> Unit,
    onOpenBrowserSettings: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenSettingsHelp: () -> Unit = {}
) {
    val context = LocalContext.current
    val books by bookRepository.observeBooks().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)

    var startupUpdateChecked by remember { mutableStateOf(false) }
    LaunchedEffect(settings.autoCheckUpdates, settings.updateManifestUrl) {
        if (!startupUpdateChecked && settings.autoCheckUpdates && settings.updateManifestUrl.isNotBlank()) {
            startupUpdateChecked = true
            WatchUpdateManager.checkForUpdate(context, settings.updateManifestUrl, silent = true)
        }
    }

    val config = LocalConfiguration.current
    val detected = remember(config.isScreenRound, config.screenWidthDp, config.screenHeightDp, config.densityDpi) {
        WatchDeviceDetector.detect(config)
    }
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    var statusFeedback by remember { mutableStateOf<String?>(null) }
    var pendingManageBook by remember { mutableStateOf<BookEntity?>(null) }
    val latestPendingManage by rememberUpdatedState(pendingManageBook)

    LaunchedEffect(settings.firstLaunchDetected, detected) {
        if (!settings.firstLaunchDetected) {
            readerPreferences.applyInitialDevicePreset(detected.matchedPreset, applyCrownDefaultsIfUnset = true)
        }
    }

    LaunchedEffect(statusFeedback) {
        if (statusFeedback != null) {
            delay(2200L)
            statusFeedback = null
        }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var lastCrownEventMs = 0L
            var isSnapping = false
            var snapJob: Job? = null
            CrownEventBus.events.collect { event ->
                if (latestPendingManage != null) return@collect
                lastCrownEventMs = android.os.SystemClock.uptimeMillis()
                // If a previous spring snap animation is in flight when the user resumes spinning,
                // cancel the stale animation immediately so it never fights the new crown input
                // and never skips the final snap after the new burst finishes.
                if (isSnapping) {
                    snapJob?.cancel()
                    snapJob = null
                    isSnapping = false
                }
                val directed = latestSettings.applyCrownDirection(event.deltaPixels)
                listState.dispatchRawDelta(directed * latestSettings.crownScrollSpeed)
                // Coalesce settle watcher while waiting: avoid cancelling & spawning 60-100 coroutines/sec
                // during rapid continuous spins, while guaranteeing an accurate center snap after every stop.
                if (snapJob == null || snapJob?.isActive != true) {
                    snapJob = launch {
                        while (true) {
                            while (true) {
                                val elapsed = android.os.SystemClock.uptimeMillis() - lastCrownEventMs
                                val remaining = STACK_CROWN_SETTLE_DELAY_MS - elapsed
                                if (remaining <= 0L) break
                                delay(remaining)
                            }
                            while (listState.isScrollInProgress) {
                                delay(16L)
                            }
                            // Re-check after scroll settles in case new ticks arrived during deceleration
                            if (android.os.SystemClock.uptimeMillis() - lastCrownEventMs < STACK_CROWN_SETTLE_DELAY_MS) {
                                continue
                            }
                            val snapStartMs = lastCrownEventMs
                            val layoutInfo = listState.layoutInfo
                            val viewportCenterY =
                                (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                            var nearestOffset = 0f
                            var nearestAbs = Float.POSITIVE_INFINITY
                            var found = false
                            val visible = layoutInfo.visibleItemsInfo
                            for (i in visible.indices) {
                                val info = visible[i]
                                if (info.contentType == "book") {
                                    val delta = (info.offset + info.size / 2f) - viewportCenterY
                                    val absDelta = abs(delta)
                                    if (absDelta < nearestAbs) {
                                        nearestAbs = absDelta
                                        nearestOffset = delta
                                        found = true
                                    }
                                }
                            }
                            if (found && nearestAbs > 0.5f) {
                                isSnapping = true
                                try {
                                    listState.animateScrollBy(
                                        value = nearestOffset,
                                        animationSpec = spring(
                                            dampingRatio = STACK_SNAP_DAMPING_RATIO,
                                            stiffness = STACK_SNAP_STIFFNESS
                                        )
                                    )
                                } finally {
                                    isSnapping = false
                                }
                            }
                            // If a new crown tick landed right at the tail of animateScrollBy, loop and re-settle
                            if (lastCrownEventMs == snapStartMs) break
                        }
                    }
                }
            }
        }
    }

    val baseSnapProvider = remember(listState) {
        SnapLayoutInfoProvider(lazyListState = listState, snapPosition = SnapPosition.Center)
    }
    val flingThresholdPx = with(density) { 260.dp.toPx() }
    val smartStackSnapProvider = remember(listState, baseSnapProvider, flingThresholdPx) {
        object : SnapLayoutInfoProvider {
            override fun calculateApproachOffset(velocity: Float, decayOffset: Float): Float {
                return baseSnapProvider.calculateApproachOffset(velocity, decayOffset)
            }

            override fun calculateSnapOffset(velocity: Float): Float {
                val layoutInfo = listState.layoutInfo
                val viewportCenter =
                    (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                val visible = layoutInfo.visibleItemsInfo
                if (listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset == 0 &&
                    velocity <= 0f
                ) {
                    return 0f
                }

                var lowerBoundOffset = Float.NEGATIVE_INFINITY
                var upperBoundOffset = Float.POSITIVE_INFINITY
                var hasBook = false
                for (i in visible.indices) {
                    val item = visible[i]
                    if (item.contentType != "book") continue
                    hasBook = true
                    val itemCenter = item.offset + item.size / 2f
                    val offset = itemCenter - viewportCenter
                    if (offset <= 0f && offset > lowerBoundOffset) {
                        lowerBoundOffset = offset
                    }
                    if (offset >= 0f && offset < upperBoundOffset) {
                        upperBoundOffset = offset
                    }
                }
                if (!hasBook) return 0f

                return when {
                    velocity > flingThresholdPx && upperBoundOffset.isFinite() -> upperBoundOffset
                    velocity < -flingThresholdPx && lowerBoundOffset.isFinite() -> lowerBoundOffset
                    lowerBoundOffset.isFinite() && upperBoundOffset.isFinite() -> {
                        if (abs(lowerBoundOffset) <= abs(upperBoundOffset)) {
                            lowerBoundOffset
                        } else {
                            upperBoundOffset
                        }
                    }
                    upperBoundOffset.isFinite() -> upperBoundOffset
                    lowerBoundOffset.isFinite() -> lowerBoundOffset
                    else -> 0f
                }
            }
        }
    }
    val decaySpec = rememberSplineBasedDecay<Float>()
    val stackFlingBehavior = remember(smartStackSnapProvider, decaySpec) {
        snapFlingBehavior(
            snapLayoutInfoProvider = smartStackSnapProvider,
            decayAnimationSpec = decaySpec,
            snapAnimationSpec = spring(
                dampingRatio = STACK_SNAP_DAMPING_RATIO,
                stiffness = STACK_SNAP_STIFFNESS
            )
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        val viewportWidthDp = maxWidth.value
        val viewportHeightDp = maxHeight.value
        val isCompactWidth = viewportWidthDp < 205f
        val viewportHeightPx = with(density) { maxHeight.toPx() }
        val cardHeightPx = with(density) { CARD_HEIGHT_DP.dp.toPx() }
        val maxOffsetPx = calculateMaxOffsetPx(viewportHeightPx, cardHeightPx)

        val (topPaddingDp, bottomPaddingDp) = remember(viewportHeightDp) {
            calculateVerticalPaddingForCentering(
                viewportHeightDp = viewportHeightDp,
                cardHeightDp = CARD_HEIGHT_DP,
                toolBarHeightDp = TOOL_BAR_HEIGHT_DP,
                itemSpacingDp = ITEM_SPACING_DP,
                headerSafeHeightDp = HEADER_SAFE_HEIGHT_DP
            )
        }

        LazyColumn(
            state = listState,
            flingBehavior = stackFlingBehavior,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = topPaddingDp.dp,
                bottom = bottomPaddingDp.dp
            ),
            verticalArrangement = Arrangement.spacedBy(ITEM_SPACING_DP.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Item 0: Scheme A compact 4-pill tool bar that naturally scrolls away
            item(key = "tool_bar", contentType = "toolbar") {
                val outerArcPad = if (shapeSpec.isRound) 2.dp else 0.dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth(if (!shapeSpec.isRound) 0.92f else 0.78f)
                        .height(TOOL_BAR_HEIGHT_DP.dp),
                    horizontalArrangement = Arrangement.spacedBy(
                        if (isCompactWidth) 3.dp else 4.dp,
                        Alignment.CenterHorizontally
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompactToolPill(
                        label = "本地",
                        iconType = ToolBarIconType.LOCAL,
                        isCompactWidth = isCompactWidth,
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = outerArcPad),
                        onClick = onOpenLocalFiles
                    )
                    CompactToolPill(
                        label = "导入",
                        iconType = ToolBarIconType.IMPORT,
                        isCompactWidth = isCompactWidth,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                val count = bookRepository.scanAndImportLocalBooks()
                                statusFeedback = if (count > 0) "已导入 $count 本新书" else "暂未发现新书籍"
                            }
                        }
                    )
                    CompactToolPill(
                        label = "校准",
                        iconType = ToolBarIconType.CALIBRATE,
                        isCompactWidth = isCompactWidth,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenCalibration
                    )
                    CompactToolPill(
                        label = "清理",
                        iconType = ToolBarIconType.CLEAN,
                        isCompactWidth = isCompactWidth,
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = outerArcPad),
                        onClick = onOpenStorage
                    )
                }
            }

            if (books.isEmpty()) {
                item(key = "empty_books", contentType = "empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(STACK_CARD_WIDTH_FRACTION)
                            .clip(StackCardShape)
                            .background(WatchPalette.StackCardSurface)
                            .border(
                                width = 0.8.dp,
                                color = WatchPalette.StackCardBorder,
                                shape = StackCardShape
                            )
                            .clickable(onClick = onOpenLocalFiles)
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "书架暂无书籍",
                                color = WatchPalette.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = "点击导入本地图书或前往设置与帮助搜书",
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = books,
                    key = { _, book -> "book_${book.id}" },
                    contentType = { _, _ -> "book" }
                ) { _, book ->
                    val itemKey = "book_${book.id}"
                    // Coarse 5-tier zIndex only updates on tier crossings (~95% fewer recompositions)
                    val zTier by remember(itemKey, maxOffsetPx) {
                        derivedStateOf {
                            val layoutInfo = listState.layoutInfo
                            val viewportCenterY =
                                (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                            val visible = layoutInfo.visibleItemsInfo
                            var itemCenterY = viewportCenterY + maxOffsetPx
                            for (i in visible.indices) {
                                val info = visible[i]
                                if (info.key == itemKey) {
                                    itemCenterY = info.offset + info.size / 2f
                                    break
                                }
                            }
                            val distRatio = abs(itemCenterY - viewportCenterY) / maxOffsetPx.coerceAtLeast(1f)
                            when {
                                distRatio < 0.25f -> 4f
                                distRatio < 0.55f -> 3f
                                distRatio < 0.85f -> 2f
                                distRatio < 1.20f -> 1f
                                else -> 0f
                            }
                        }
                    }

                    SmartStackBookCard(
                        book = book,
                        isCompactWidth = isCompactWidth,
                        modifier = Modifier
                            .zIndex(zTier)
                            // Pure Layer-Phase 3D SmartStack transform: ZERO recompositions per scroll frame!
                            .graphicsLayer {
                                val layoutInfo = listState.layoutInfo
                                val viewportCenterY =
                                    (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                                val visible = layoutInfo.visibleItemsInfo
                                var itemCenterY = viewportCenterY + maxOffsetPx
                                for (i in visible.indices) {
                                    val info = visible[i]
                                    if (info.key == itemKey) {
                                        itemCenterY = info.offset + info.size / 2f
                                        break
                                    }
                                }
                                val safeMax = maxOffsetPx.coerceAtLeast(1f)
                                val rawOffset = itemCenterY - viewportCenterY
                                val normalizedOffset = (rawOffset / safeMax).coerceIn(-1f, 1f)
                                val t = abs(normalizedOffset)
                                val scale = STACK_CENTER_SCALE + (STACK_EDGE_SCALE - STACK_CENTER_SCALE) * t
                                scaleX = scale
                                scaleY = scale
                                alpha = STACK_CENTER_ALPHA + (STACK_EDGE_ALPHA - STACK_CENTER_ALPHA) * t
                                rotationX = if (normalizedOffset == 0f) 0f else -normalizedOffset * STACK_MAX_ROTATE_X_DEG
                                translationY = if (rawOffset == 0f) 0f else -rawOffset * STACK_SPACING_COMPRESSION_FACTOR * t
                                cameraDistance = STACK_CAMERA_DISTANCE
                            },
                        onClick = { onOpenBook(book.id) },
                        onLongClick = { pendingManageBook = book }
                    )
                }
            }

            // Trailing entry to Settings & Help (never a snap target)
            item(key = "settings_help_entry", contentType = "footer") {
                Box(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clip(FooterPillShape)
                        .background(WatchPalette.StackPillSurface)
                        .border(0.7.dp, WatchPalette.StackCardBorder, FooterPillShape)
                        .clickable(onClick = onOpenSettingsHelp)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "设置与帮助 · 更多功能 ›",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Overlay 1: GPU-cached Radial vignette mask (zero shader allocations per frame)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val brush = Brush.radialGradient(
                        0.0f to Color.Transparent,
                        0.56f to Color.Transparent,
                        0.85f to Color.Black.copy(alpha = 0.58f),
                        1.0f to Color.Black
                    )
                    onDrawBehind { drawRect(brush = brush) }
                }
        )

        // Overlay 2: Top centered header [book icon] 腕阅 -> opens SettingsHelpScreen
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
                .clip(HeaderChipShape)
                .clickable(onClick = onOpenSettingsHelp)
                .semantics { contentDescription = "腕阅设置与帮助" }
                .padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            OpenBookHeaderIcon(modifier = Modifier.size(13.dp))
            Text(
                text = "腕阅",
                color = WatchPalette.TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }

        // Non-blocking import status toast near top when triggered
        AnimatedVisibility(
            visible = !statusFeedback.isNullOrBlank(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 28.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(HeaderChipShape)
                    .background(WatchPalette.StackCardSurface.copy(alpha = 0.94f))
                    .border(0.7.dp, WatchPalette.AccentBlue.copy(alpha = 0.55f), HeaderChipShape)
                    .padding(horizontal = 10.dp, vertical = 3.dp)
            ) {
                Text(
                    text = statusFeedback.orEmpty(),
                    color = WatchPalette.AccentBlue,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        // Overlay 3: Draw-phase-only Right-edge curved dot indicator (ZERO HomeHub recompositions on scroll!)
        CurvedDotIndicatorOverlay(
            listState = listState,
            totalBooks = books.size,
            modifier = Modifier.fillMaxSize()
        )

        // Overlay 4: GPU-layered static Bottom curved hint "旋转表冠上下翻阅"
        BottomCurvedHintOverlay(
            text = "旋转表冠上下翻阅",
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {}
        )

        // Long-press book management modal
        val targetBook = pendingManageBook
        if (targetBook != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.92f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { pendingManageBook = null }
                    )
                    .padding(horizontal = (viewportWidthDp * 0.09f).coerceIn(14f, 26f).dp),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = targetBook.title,
                        color = WatchPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "${targetBook.author} · ${if (targetBook.isOnlineBook) "在线书籍" else targetBook.format}",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (!targetBook.isOnlineBook) {
                        CompactActionPill(
                            text = "智能重新分章（修复乱序目录）",
                            accent = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    runCatching { bookRepository.reSplitLocalBook(targetBook.id) }
                                        .onSuccess { c ->
                                            statusFeedback = "《${targetBook.title}》重分章完成（共 $c 章）"
                                        }
                                        .onFailure { e ->
                                            statusFeedback = "重分章失败：${e.message}"
                                        }
                                    pendingManageBook = null
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        CompactActionPill(
                            text = "仅移出书架（保留文件）",
                            danger = true,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    bookRepository.deleteBook(targetBook, deleteSourceFile = false)
                                    statusFeedback = "已移出《${targetBook.title}》"
                                    pendingManageBook = null
                                }
                            }
                        )
                        if (!targetBook.isOnlineBook) {
                            CompactActionPill(
                                text = "删除书籍及本地源文件",
                                danger = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        bookRepository.deleteBook(targetBook, deleteSourceFile = true)
                                        statusFeedback = "已删除《${targetBook.title}》及源文件"
                                        pendingManageBook = null
                                    }
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    CompactActionPill(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pendingManageBook = null }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SmartStackBookCard(
    book: BookEntity,
    isCompactWidth: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.97f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "stack_card_press"
    )
    val cardShape = StackCardShape
    val badgeLabel = if (book.isOnlineBook) "在线" else book.format
    val metaLabel = if (book.isOnlineBook) {
        "在线 · ${book.totalChapters.coerceAtLeast(1)}章"
    } else {
        "本地${book.format} · ${book.totalChapters.coerceAtLeast(1)}章"
    }

    Box(
        modifier = modifier
            .fillMaxWidth(STACK_CARD_WIDTH_FRACTION)
            .height(CARD_HEIGHT_DP.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(cardShape)
            .background(WatchPalette.StackCardSurface)
            .border(0.8.dp, WatchPalette.StackCardBorder, cardShape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(
                horizontal = if (isCompactWidth) 10.dp else 13.dp,
                vertical = if (isCompactWidth) 9.dp else 10.dp
            )
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ClosedBookIcon(
                modifier = Modifier.size(if (isCompactWidth) 16.dp else 18.dp),
                tint = Color(0xFF9CA6B8)
            )
            Spacer(modifier = Modifier.width(if (isCompactWidth) 7.dp else 9.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = book.title,
                        color = WatchPalette.TextPrimary,
                        fontSize = if (isCompactWidth) 12.5.sp else 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(if (isCompactWidth) 4.dp else 6.dp))
                    Box(
                        modifier = Modifier
                            .clip(StackBadgeShape)
                            .background(WatchPalette.StackBadgeBg)
                            .padding(
                                horizontal = if (isCompactWidth) 5.dp else 6.dp,
                                vertical = 1.5.dp
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = badgeLabel,
                            color = WatchPalette.StackBadgeText,
                            fontSize = if (isCompactWidth) 9.sp else 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = metaLabel,
                        color = WatchPalette.TextSecondary,
                        fontSize = if (isCompactWidth) 9.5.sp else 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(if (isCompactWidth) 4.dp else 6.dp))
                    Text(
                        text = "已读 ${book.progressPercent}%",
                        color = Color(0xFFA8B2C4),
                        fontSize = if (isCompactWidth) 9.5.sp else 10.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                IosProgressBar(
                    progress = book.progressPercent / 100f,
                    color = WatchPalette.StackProgressFill,
                    trackColor = WatchPalette.StackProgressTrack
                )
            }
        }
    }
}

@Composable
private fun CompactToolPill(
    label: String,
    iconType: ToolBarIconType,
    isCompactWidth: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val pillShape = ToolPillShape
    Row(
        modifier = modifier
            .height(28.dp)
            .clip(pillShape)
            .background(WatchPalette.StackPillSurface)
            .border(0.6.dp, WatchPalette.StackCardBorder, pillShape)
            .clickable(onClick = onClick)
            .padding(horizontal = if (isCompactWidth) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        ToolBarIcon(
            type = iconType,
            tint = Color(0xFFB8C2D4),
            modifier = Modifier.size(if (isCompactWidth) 8.5.dp else 10.dp)
        )
        Spacer(modifier = Modifier.width(if (isCompactWidth) 1.5.dp else 2.5.dp))
        Text(
            text = label,
            color = WatchPalette.TextPrimary,
            fontSize = if (isCompactWidth) 8.5.sp else 9.2.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun OpenBookHeaderIcon(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val leftPage = Path().apply {
                moveTo(w * 0.48f, h * 0.22f)
                lineTo(w * 0.08f, h * 0.14f)
                lineTo(w * 0.08f, h * 0.80f)
                lineTo(w * 0.48f, h * 0.88f)
                close()
            }
            val rightPage = Path().apply {
                moveTo(w * 0.52f, h * 0.22f)
                lineTo(w * 0.92f, h * 0.14f)
                lineTo(w * 0.92f, h * 0.80f)
                lineTo(w * 0.52f, h * 0.88f)
                close()
            }
            onDrawBehind {
                drawPath(leftPage, color = Color(0xFFE5EAF2))
                drawPath(rightPage, color = Color(0xFFBAC3D4))
            }
        }
    )
}

@Composable
private fun ClosedBookIcon(
    modifier: Modifier = Modifier,
    tint: Color
) {
    Box(
        modifier = modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val corner = CornerRadius(w * 0.16f, w * 0.16f)
            val topLeft = Offset(w * 0.14f, h * 0.08f)
            val rectSize = Size(w * 0.74f, h * 0.84f)
            val spineStart = Offset(w * 0.30f, h * 0.14f)
            val spineEnd = Offset(w * 0.30f, h * 0.86f)
            val pageStart = Offset(w * 0.24f, h * 0.74f)
            val pageEnd = Offset(w * 0.82f, h * 0.74f)
            val strokeW = w * 0.08f
            onDrawBehind {
                drawRoundRect(
                    color = tint,
                    topLeft = topLeft,
                    size = rectSize,
                    cornerRadius = corner
                )
                drawLine(
                    color = WatchPalette.StackCardSurface,
                    start = spineStart,
                    end = spineEnd,
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = WatchPalette.StackCardSurface,
                    start = pageStart,
                    end = pageEnd,
                    strokeWidth = strokeW,
                    cap = StrokeCap.Round
                )
            }
        }
    )
}

@Composable
private fun ToolBarIcon(
    type: ToolBarIconType,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val stroke = Stroke(width = w * 0.13f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            val cachedPath: Path? = when (type) {
                ToolBarIconType.LOCAL -> Path().apply {
                    moveTo(w * 0.10f, h * 0.24f)
                    lineTo(w * 0.40f, h * 0.24f)
                    lineTo(w * 0.50f, h * 0.34f)
                    lineTo(w * 0.90f, h * 0.34f)
                    lineTo(w * 0.90f, h * 0.82f)
                    lineTo(w * 0.10f, h * 0.82f)
                    close()
                }
                ToolBarIconType.IMPORT -> Path().apply {
                    moveTo(w * 0.14f, h * 0.68f)
                    lineTo(w * 0.14f, h * 0.86f)
                    lineTo(w * 0.86f, h * 0.86f)
                    lineTo(w * 0.86f, h * 0.68f)
                }
                ToolBarIconType.CLEAN -> Path().apply {
                    moveTo(w * 0.34f, h * 0.48f)
                    lineTo(w * 0.56f, h * 0.66f)
                    lineTo(w * 0.30f, h * 0.88f)
                    lineTo(w * 0.14f, h * 0.74f)
                    close()
                }
                ToolBarIconType.CALIBRATE -> null
            }
            onDrawBehind {
                when (type) {
                    ToolBarIconType.LOCAL -> drawPath(cachedPath!!, color = tint)
                    ToolBarIconType.IMPORT -> {
                        drawLine(tint, Offset(w * 0.50f, h * 0.14f), Offset(w * 0.50f, h * 0.64f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                        drawLine(tint, Offset(w * 0.30f, h * 0.46f), Offset(w * 0.50f, h * 0.66f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                        drawLine(tint, Offset(w * 0.70f, h * 0.46f), Offset(w * 0.50f, h * 0.66f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                        drawPath(cachedPath!!, color = tint, style = stroke)
                    }
                    ToolBarIconType.CALIBRATE -> {
                        val c = Offset(w * 0.50f, h * 0.50f)
                        drawCircle(color = tint, radius = w * 0.24f, center = c, style = stroke)
                        for (i in 0 until 6) {
                            val rad = Math.toRadians((i * 60).toDouble())
                            val x1 = c.x + (w * 0.28f * cos(rad)).toFloat()
                            val y1 = c.y + (h * 0.28f * sin(rad)).toFloat()
                            val x2 = c.x + (w * 0.42f * cos(rad)).toFloat()
                            val y2 = c.y + (h * 0.42f * sin(rad)).toFloat()
                            drawLine(tint, Offset(x1, y1), Offset(x2, y2), strokeWidth = w * 0.14f, cap = StrokeCap.Round)
                        }
                    }
                    ToolBarIconType.CLEAN -> {
                        drawLine(tint, Offset(w * 0.78f, h * 0.16f), Offset(w * 0.44f, h * 0.54f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                        drawPath(cachedPath!!, color = tint)
                    }
                }
            }
        }
    )
}

@Composable
private fun CurvedDotIndicatorOverlay(
    listState: LazyListState,
    totalBooks: Int,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Read listState.layoutInfo strictly in draw phase -> ZERO recompositions on scroll!
        val layoutInfo = listState.layoutInfo
        val viewportCenterY = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
        val visible = layoutInfo.visibleItemsInfo
        var nearestListIdx = -1
        var nearestDist = Float.POSITIVE_INFINITY
        for (i in visible.indices) {
            val info = visible[i]
            if (info.contentType == "book") {
                val dist = abs((info.offset + info.size / 2f) - viewportCenterY)
                if (dist < nearestDist) {
                    nearestDist = dist
                    nearestListIdx = info.index
                }
            }
        }
        val activeBookIndex = if (nearestListIdx >= 0 && totalBooks > 0) {
            (nearestListIdx - 1).coerceIn(0, totalBooks - 1)
        } else {
            0
        }
        val indicator = computeCurvedIndicatorDots(totalBooks, activeBookIndex)
        val dotCount = indicator.dotCount
        val activeDotIndex = indicator.activeDotIndex
        if (dotCount <= 0) return@Canvas

        val insetPx = 8.dp.toPx()
        val isSquareish = abs(w - h) <= 4f
        val cx: Float
        val cy: Float
        val radius: Float
        val startDeg: Float
        val endDeg: Float

        if (isSquareish) {
            cx = w / 2f
            cy = h / 2f
            radius = (min(w, h) / 2f - insetPx).coerceAtLeast(10f)
            startDeg = -32f
            endDeg = 32f
        } else {
            radius = (min(w, h) * 0.5f).coerceAtLeast(10f)
            cx = w - radius - insetPx
            cy = h / 2f
            startDeg = -28f
            endDeg = 28f
        }

        val inactiveRadius = 1.7.dp.toPx()
        val activeRadius = 2.8.dp.toPx()
        val activeHaloRadius = 5.0.dp.toPx()

        for (i in 0 until dotCount) {
            val frac = if (dotCount <= 1) 0.5f else i.toFloat() / (dotCount - 1).toFloat()
            val angleRad = Math.toRadians((startDeg + (endDeg - startDeg) * frac).toDouble())
            val dotX = cx + (radius * cos(angleRad)).toFloat()
            val dotY = cy + (radius * sin(angleRad)).toFloat()
            val center = Offset(dotX, dotY)

            if (i == activeDotIndex) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.28f),
                    radius = activeHaloRadius,
                    center = center
                )
                drawCircle(
                    color = Color.White,
                    radius = activeRadius,
                    center = center
                )
            } else {
                drawCircle(
                    color = Color(0x4DFFFFFF),
                    radius = inactiveRadius,
                    center = center
                )
            }
        }
    }
}

@Composable
private fun BottomCurvedHintOverlay(
    text: String,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val textPaint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(230, 142, 151, 168)
            textSize = with(density) { 9.5.sp.toPx() }
            textAlign = Paint.Align.CENTER
        }
    }
    val arcPath = remember { AndroidPath() }
    val arcBounds = remember { RectF() }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val bottomInsetPx = 10.dp.toPx()
        val isSquareish = abs(w - h) <= 4f
        arcPath.reset()

        if (isSquareish) {
            val radius = (min(w, h) / 2f - bottomInsetPx).coerceAtLeast(10f)
            val cx = w / 2f
            val cy = h / 2f
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            arcPath.addArc(arcBounds, 122f, -64f)
        } else {
            val bottomY = h - bottomInsetPx
            val radius = (w * 0.9f).coerceAtLeast(10f)
            val cx = w / 2f
            val cy = bottomY - radius
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            arcPath.addArc(arcBounds, 112f, -44f)
        }

        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawTextOnPath(text, arcPath, 0f, 0f, textPaint)
        }
    }
}
