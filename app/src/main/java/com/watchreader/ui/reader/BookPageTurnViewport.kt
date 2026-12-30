package com.watchreader.ui.reader

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.layout.ReaderPage
import com.watchreader.ui.components.Text
import com.watchreader.ui.theme.WatchPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Controller coordinating both interactive finger-drag book flips and programmatic flips
 * (tap zones, rotary crown ticks, hardware side buttons) with rapid-turn interruptibility.
 */
@Stable
class BookPageTurnController(
    private val scope: CoroutineScope,
    private val lowSpec: Boolean
) {
    internal val progressAnim = Animatable(0f)
    internal val dragProgressState = mutableFloatStateOf(0f)
    internal var useDragProgress by mutableStateOf(false)
    internal var activeDirection by mutableStateOf(BookPageTurnDirection.NONE)
    internal var animatingJob: Job? = null

    private var onCommitNext: () -> Unit = {}
    private var onCommitPrev: () -> Unit = {}
    private var canTurnNext: () -> Boolean = { true }
    private var canTurnPrev: () -> Boolean = { true }
    private var onTurnFeedback: () -> Unit = {}

    /**
     * Draw-phase-only progress getter (read exclusively inside graphicsLayer / drawWithContent).
     */
    internal fun currentProgress(): Float =
        if (useDragProgress) dragProgressState.floatValue else progressAnim.value

    fun bindCallbacks(
        canNext: () -> Boolean,
        canPrev: () -> Boolean,
        commitNext: () -> Unit,
        commitPrev: () -> Unit,
        onFeedback: () -> Unit = {}
    ) {
        canTurnNext = canNext
        canTurnPrev = canPrev
        onCommitNext = commitNext
        onCommitPrev = commitPrev
        onTurnFeedback = onFeedback
    }

    /**
     * Immediately settles any in-flight page turn (committing it if it was turning forward/back)
     * so rapid rotary crown ticks or taps never drop or stall.
     */
    private fun settleInFlightImmediately() {
        val dir = activeDirection
        if (animatingJob?.isActive == true) {
            animatingJob?.cancel()
            animatingJob = null
            if (!useDragProgress) {
                when (dir) {
                    BookPageTurnDirection.NEXT -> onCommitNext()
                    BookPageTurnDirection.PREV -> onCommitPrev()
                    BookPageTurnDirection.NONE -> Unit
                }
            }
            useDragProgress = false
            dragProgressState.floatValue = 0f
            activeDirection = BookPageTurnDirection.NONE
            scope.launch { progressAnim.snapTo(0f) }
        }
    }

    fun resetInstant() {
        animatingJob?.cancel()
        animatingJob = null
        useDragProgress = false
        dragProgressState.floatValue = 0f
        activeDirection = BookPageTurnDirection.NONE
        scope.launch { progressAnim.snapTo(0f) }
    }

    fun triggerNext() {
        settleInFlightImmediately()
        if (!canTurnNext()) return
        launchTurnAnimation(BookPageTurnDirection.NEXT, initialProgress = 0f)
    }

    fun triggerPrev() {
        settleInFlightImmediately()
        if (!canTurnPrev()) return
        launchTurnAnimation(BookPageTurnDirection.PREV, initialProgress = 0f)
    }

    internal fun beginInteractiveDrag(direction: BookPageTurnDirection): Boolean {
        if (direction == BookPageTurnDirection.NEXT && !canTurnNext()) return false
        if (direction == BookPageTurnDirection.PREV && !canTurnPrev()) return false
        animatingJob?.cancel()
        animatingJob = null
        dragProgressState.floatValue = 0f
        useDragProgress = true
        activeDirection = direction
        return true
    }

    internal fun updateInteractiveDrag(progress: Float) {
        dragProgressState.floatValue = progress.coerceIn(0f, 1f)
    }

    internal fun finishInteractiveDrag(velocityPxPerSec: Float) {
        val dir = activeDirection
        if (dir == BookPageTurnDirection.NONE) {
            useDragProgress = false
            return
        }
        val current = dragProgressState.floatValue
        val commit = BookPageTurnPhysics.shouldCommitTurn(current, velocityPxPerSec, dir)
        if (commit) {
            launchTurnAnimation(dir, initialProgress = current)
        } else {
            launchCancelAnimation(initialProgress = current)
        }
    }

    internal fun cancelInteractiveDrag() {
        if (activeDirection == BookPageTurnDirection.NONE) {
            useDragProgress = false
            return
        }
        launchCancelAnimation(initialProgress = dragProgressState.floatValue)
    }

    private fun launchTurnAnimation(
        direction: BookPageTurnDirection,
        initialProgress: Float
    ) {
        animatingJob?.cancel()
        activeDirection = direction
        onTurnFeedback()
        val baseMs = BookPageTurnPhysics.resolveTurnDurationMs(lowSpec)
        animatingJob = scope.launch {
            progressAnim.snapTo(initialProgress.coerceIn(0f, 1f))
            useDragProgress = false
            val durationMs = BookPageTurnPhysics.remainingDurationMs(
                currentProgress = progressAnim.value,
                targetProgress = 1f,
                baseDurationMs = baseMs
            )
            progressAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMs, easing = FastOutSlowInEasing)
            )
            val committedDir = activeDirection
            when (committedDir) {
                BookPageTurnDirection.NEXT -> onCommitNext()
                BookPageTurnDirection.PREV -> onCommitPrev()
                BookPageTurnDirection.NONE -> Unit
            }
            progressAnim.snapTo(0f)
            dragProgressState.floatValue = 0f
            activeDirection = BookPageTurnDirection.NONE
        }
    }

    private fun launchCancelAnimation(initialProgress: Float) {
        animatingJob?.cancel()
        val baseMs = BookPageTurnPhysics.resolveCancelDurationMs(lowSpec)
        animatingJob = scope.launch {
            progressAnim.snapTo(initialProgress.coerceIn(0f, 1f))
            useDragProgress = false
            val durationMs = BookPageTurnPhysics.remainingDurationMs(
                currentProgress = progressAnim.value,
                targetProgress = 0f,
                baseDurationMs = baseMs
            )
            progressAnim.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = durationMs, easing = FastOutSlowInEasing)
            )
            dragProgressState.floatValue = 0f
            activeDirection = BookPageTurnDirection.NONE
        }
    }
}

@Composable
fun rememberBookPageTurnController(): BookPageTurnController {
    val scope = rememberCoroutineScope()
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    return remember(scope, lowSpec) {
        BookPageTurnController(scope = scope, lowSpec = lowSpec)
    }
}

// Pre-allocated paper curl & cast shadow colors (0 allocations per animation frame)
private val PaperCurlDark = Color(0xFF0E1117)
private val PaperCurlMid = Color(0xFF283142)
private val PaperCurlSheen = Color(0xFF39455C)
private val PaperCurlLipColors = listOf(
    Color.Transparent,
    PaperCurlDark,
    PaperCurlMid,
    PaperCurlSheen,
    Color(0xFF1A202C)
)
private val PaperCastShadowColors = listOf(
    Color(0xD6000000),
    Color(0x78000000),
    Color(0x22000000),
    Color.Transparent
)
private val PaperLowSpecShadowColors = listOf(
    Color(0xB8000000),
    Color.Transparent
)

/**
 * Hardware-accelerated realistic book-page turning viewport for [com.watchreader.engine.crown.CrownMode.PAGE_TURN].
 *
 * Key performance guarantees:
 * - At rest: composes ONLY the single active page (zero hidden offscreen layers).
 * - During flip/drag: composes at most 2 pages (underneath + turning sheet); ALL per-frame motion,
 *   3D lift, folded paper lip, crease highlight, and cast shadow execute strictly inside GPU draw
 *   lambdas (`graphicsLayer` + `drawWithContent`) with ZERO text recompositions.
 * - On Android 7 / low-RAM watches: automatically switches to flat GPU translation + lightweight
 *   2-stop paper shadow so smooth book turning runs at 60fps without 3D matrix or offscreen-layer cost.
 */
@Composable
fun BookPageTurnViewport(
    controller: BookPageTurnController,
    pages: List<ReaderPage>,
    currentPageIndex: Int,
    hasNextChapter: Boolean,
    hasPrevChapter: Boolean,
    chapterChangeToken: Int,
    readerTextStyle: TextStyle,
    leftEdgeGuardPx: Float,
    tapPageTurnEnabled: Boolean,
    onOpenQuickMenu: () -> Unit,
    modifier: Modifier = Modifier
) {
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
    val latestTapEnabled by rememberUpdatedState(tapPageTurnEnabled)
    val latestOpenMenu by rememberUpdatedState(onOpenQuickMenu)

    // Cleanly reset any in-flight page turn when chapter switches
    LaunchedEffect(chapterChangeToken) {
        controller.resetInstant()
    }

    val safeIdx = currentPageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
    val currentPageText = pages.getOrNull(safeIdx)?.text.orEmpty()
    val nextPageText = pages.getOrNull(safeIdx + 1)?.text
    val prevPageText = pages.getOrNull(safeIdx - 1)?.text

    val direction = controller.activeDirection

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(leftEdgeGuardPx, controller) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Preserve left bezel edge so WatchReaderNavHost edge-swipe-to-back works cleanly.
                    if (down.position.x < leftEdgeGuardPx) {
                        return@awaitEachGesture
                    }
                    var totalDragX = 0f
                    var activeDir = BookPageTurnDirection.NONE
                    val velocityTracker = VelocityTracker()
                    val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                        val tentativeDir = if (over < 0f) {
                            BookPageTurnDirection.NEXT
                        } else {
                            BookPageTurnDirection.PREV
                        }
                        if (controller.beginInteractiveDrag(tentativeDir)) {
                            change.consume()
                            activeDir = tentativeDir
                            totalDragX = over
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                        }
                    }
                    if (drag != null && activeDir != BookPageTurnDirection.NONE) {
                        val widthF = size.width.toFloat().coerceAtLeast(1f)
                        controller.updateInteractiveDrag(
                            BookPageTurnPhysics.computeDragProgress(totalDragX, widthF, activeDir)
                        )
                        val completed = horizontalDrag(drag.id) { change ->
                            val dx = change.positionChange().x
                            if (dx != 0f) {
                                change.consume()
                                totalDragX += dx
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                controller.updateInteractiveDrag(
                                    BookPageTurnPhysics.computeDragProgress(totalDragX, widthF, activeDir)
                                )
                            }
                        }
                        if (completed) {
                            val vx = runCatching { velocityTracker.calculateVelocity().x }.getOrDefault(0f)
                            controller.finishInteractiveDrag(vx)
                        } else {
                            controller.cancelInteractiveDrag()
                        }
                    }
                }
            }
            .pointerInput(controller) {
                detectTapGestures { offset ->
                    val ratioX = offset.x / size.width.toFloat().coerceAtLeast(1f)
                    when {
                        !latestTapEnabled -> latestOpenMenu()
                        ratioX < 0.26f -> controller.triggerPrev()
                        ratioX > 0.74f -> controller.triggerNext()
                        else -> latestOpenMenu()
                    }
                }
            }
    ) {
        if (direction == BookPageTurnDirection.NONE) {
            // Idle fast path: single page, zero extra layers, zero overdraw!
            BookPageSheet(
                text = currentPageText,
                placeholderHint = null,
                textStyle = readerTextStyle,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val isNext = direction == BookPageTurnDirection.NEXT
            val underneathText = if (isNext) nextPageText else currentPageText
            val underneathHint = if (isNext && nextPageText == null) {
                if (hasNextChapter) "翻至下一章 ›" else "已读至全书末尾"
            } else {
                null
            }
            val topText = if (isNext) currentPageText else prevPageText
            val topHint = if (!isNext && prevPageText == null) {
                if (hasPrevChapter) "‹ 返回上一章" else "已是本书第一页"
            } else {
                null
            }

            // Layer 1 (Underneath book page): ZERO offscreen FBOs, ZERO per-frame Brush/Shader allocations!
            // Pre-bakes a single shadow Brush once per viewport size via drawWithCache and slides/scales it on GPU.
            BookPageSheet(
                text = underneathText.orEmpty(),
                placeholderHint = underneathHint,
                textStyle = readerTextStyle,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val s = BookPageTurnPhysics.computeUnderPageScale(
                            progress = controller.currentProgress(),
                            direction = direction,
                            lowSpec = lowSpec
                        )
                        scaleX = s
                        scaleY = s
                    }
                    .drawWithCache {
                        val baseShadowW = (size.width * 0.22f).coerceAtLeast(1f)
                        val cachedShadowBrush = Brush.horizontalGradient(
                            colors = if (lowSpec) PaperLowSpecShadowColors else PaperCastShadowColors,
                            startX = 0f,
                            endX = baseShadowW
                        )
                        onDrawWithContent {
                            drawContent()
                            val p = controller.currentProgress()
                            val dimAlpha = BookPageTurnPhysics.computeUnderPageDimAlpha(p, direction)
                            if (dimAlpha > 0.005f) {
                                drawRect(Color.Black.copy(alpha = dimAlpha))
                            }
                            val shadowW = BookPageTurnPhysics.computeCastShadowWidthPx(p, size.width, direction)
                            if (shadowW > 1f) {
                                val foldX = BookPageTurnPhysics.computeFoldEdgeX(p, size.width, direction)
                                    .coerceIn(0f, size.width)
                                val scaleX = (shadowW / baseShadowW).coerceAtLeast(0.01f)
                                withTransform({
                                    translate(left = foldX, top = 0f)
                                    scale(scaleX = scaleX, scaleY = 1f, pivot = Offset.Zero)
                                }) {
                                    drawRect(
                                        brush = cachedShadowBrush,
                                        topLeft = Offset.Zero,
                                        size = Size(baseShadowW, size.height)
                                    )
                                }
                            }
                        }
                    }
            )

            // Layer 2 (Top turning book page): pure 2D GPU translationX (zero 3D FBO rebuild) +
            // pre-baked curved paper back-lip Brush positioned via GPU transform (0 allocations/frame!)
            BookPageSheet(
                text = topText.orEmpty(),
                placeholderHint = topHint,
                textStyle = readerTextStyle,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationX = BookPageTurnPhysics.computeTopTranslationX(
                            progress = controller.currentProgress(),
                            widthPx = size.width,
                            direction = direction
                        )
                    }
                    .drawWithCache {
                        val baseCurlW = (size.width * 0.12f).coerceAtLeast(1f)
                        val cachedCurlBrush = Brush.horizontalGradient(
                            colors = PaperCurlLipColors,
                            startX = 0f,
                            endX = baseCurlW
                        )
                        val spineLineW = 1.5f * density
                        onDrawWithContent {
                            drawContent()
                            val p = controller.currentProgress()
                            val lipW = BookPageTurnPhysics.computeCurlLipWidthPx(p, size.width, lowSpec)
                            if (lipW > 1.5f) {
                                val lipLeft = (size.width - lipW).coerceAtLeast(0f)
                                val scaleX = (lipW / baseCurlW).coerceAtLeast(0.01f)
                                withTransform({
                                    translate(left = lipLeft, top = 0f)
                                    scale(scaleX = scaleX, scaleY = 1f, pivot = Offset.Zero)
                                }) {
                                    drawRect(
                                        brush = cachedCurlBrush,
                                        topLeft = Offset.Zero,
                                        size = Size(baseCurlW, size.height)
                                    )
                                }
                            }
                            val spineAlpha = BookPageTurnPhysics.computeSpineHighlightAlpha(p)
                            if (spineAlpha > 0.01f) {
                                drawRect(
                                    color = Color(0xFFDCE7FA).copy(alpha = spineAlpha),
                                    topLeft = Offset((size.width - spineLineW).coerceAtLeast(0f), 0f),
                                    size = Size(spineLineW, size.height)
                                )
                            }
                        }
                    }
            )
        }
    }
}

@Composable
private fun BookPageSheet(
    text: String,
    placeholderHint: String?,
    textStyle: TextStyle,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.background(WatchPalette.PureBlack)
    ) {
        if (placeholderHint != null && text.isBlank()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = placeholderHint,
                    color = WatchPalette.TextSecondary,
                    fontSize = 13.sp
                )
            }
        } else {
            Text(
                text = text,
                style = textStyle,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
