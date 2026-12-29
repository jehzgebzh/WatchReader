package com.watchreader.engine.layout

import android.annotation.SuppressLint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import com.watchreader.engine.device.WatchPerfProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

@Immutable
data class ReaderPage(
    val pageIndex: Int,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val text: String
)

@Immutable
data class ScrollParagraph(
    val index: Int,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val text: String
)

/**
 * High-speed O(N) chapter paginator & scroll paragraph splitter (v2.0.1 hotfix).
 *
 * Key architecture:
 * - `splitChapterFastAsync` runs 100% off the Main Thread on `Dispatchers.Default` using pure
 *   Android `StaticLayout.Builder` with `BREAK_STRATEGY_SIMPLE` in O(N) single-pass 16KB chunks
 *   instead of calling Compose `TextMeasurer` O(N^2) times on the UI thread.
 * - Zero Main Thread blocking, zero AndroidUiDispatcher trampoline starvation, zero ANR even on
 *   massive 200KB+ unsplit chapters!
 */
object PageSplitter {

    private const val MEASURE_WINDOW_CHARS = 900
    private const val STATIC_LAYOUT_CHUNK_CHARS = 16_000
    private const val MAX_SCROLL_CHUNK_CHARS = 520

    private data class PageCacheKey(
        val contentHash: Int,
        val contentLen: Int,
        val sampleHeadHash: Int,
        val fontSizePxInt: Int,
        val lineHeightPxInt: Int,
        val maxWidthPx: Int,
        val maxHeightPx: Int
    )

    private val threadLocalTextPaint = object : ThreadLocal<TextPaint>() {
        override fun initialValue(): TextPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG)
    }

    private val pageCacheLock = Any()
    private val pageCache = object : LinkedHashMap<PageCacheKey, List<ReaderPage>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PageCacheKey, List<ReaderPage>>?): Boolean {
            val maxEntries = if (WatchPerfProfile.current.isLowSpecSmoothMode) 3 else 6
            return size > maxEntries
        }
    }

    fun clearCache(): Int = synchronized(pageCacheLock) {
        val count = pageCache.size
        pageCache.clear()
        count
    }

    internal fun cacheSizeForTest(): Int = synchronized(pageCacheLock) { pageCache.size }

    /**
     * O(N) background-thread chapter paginator using Android StaticLayout + TextPaint,
     * backed by a bounded LRU cache so revisiting chapters or toggling modes resolves in 0ms.
     */
    suspend fun splitChapterFastAsync(
        content: String,
        fontSizePx: Float,
        lineHeightPx: Float,
        maxWidthPx: Int,
        maxHeightPx: Int
    ): List<ReaderPage> = withContext(Dispatchers.Default) {
        if (content.isEmpty() || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return@withContext listOf(ReaderPage(0, 0, content.length, content))
        }

        val cacheKey = PageCacheKey(
            contentHash = content.hashCode(),
            contentLen = content.length,
            sampleHeadHash = content.take(64).hashCode(),
            fontSizePxInt = (fontSizePx * 10f).toInt(),
            lineHeightPxInt = (lineHeightPx * 10f).toInt(),
            maxWidthPx = maxWidthPx,
            maxHeightPx = maxHeightPx
        )
        synchronized(pageCacheLock) { pageCache[cacheKey] }?.let { return@withContext it }

        // Slight width safety margin (96%) prevents any single line from wrapping an extra line in Compose Text
        val safeWidthPx = (maxWidthPx * 0.96f).toInt().coerceAtLeast(32)
        val safeLineHeightPx = lineHeightPx.coerceAtLeast(fontSizePx * 1.05f).coerceAtLeast(10f)
        // Exact number of Compose lines that fit cleanly in maxHeightPx without bottom clipping
        val maxLinesPerPage = ((maxHeightPx - 2f) / safeLineHeightPx).toInt().coerceAtLeast(1)

        val textSizePx = fontSizePx.coerceAtLeast(8f)
        val paint = (threadLocalTextPaint.get() ?: TextPaint(TextPaint.ANTI_ALIAS_FLAG).also {
            threadLocalTextPaint.set(it)
        }).apply {
            isAntiAlias = true
            textSize = textSizePx
            typeface = null
            letterSpacing = 0f
        }

        val pages = mutableListOf<ReaderPage>()
        var chunkStart = 0
        var pageIndex = 0

        while (chunkStart < content.length) {
            coroutineContext.ensureActive()

            while (chunkStart < content.length && content[chunkStart] == '\n') {
                chunkStart++
            }
            if (chunkStart >= content.length) break

            var chunkEnd = minOf(chunkStart + STATIC_LAYOUT_CHUNK_CHARS, content.length)
            if (chunkEnd < content.length) {
                val nlPos = content.lastIndexOf('\n', chunkEnd - 1)
                if (nlPos > chunkStart + STATIC_LAYOUT_CHUNK_CHARS / 2) {
                    chunkEnd = nlPos + 1
                }
            }

            @SuppressLint("WrongConstant")
            val layout = StaticLayout.Builder
                .obtain(content, chunkStart, chunkEnd, paint, safeWidthPx)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()

            val totalLines = layout.lineCount
            var lineIdx = 0
            while (lineIdx < totalLines) {
                // Skip leading empty blank lines at the top of a new page
                while (lineIdx < totalLines) {
                    val ls = layout.getLineStart(lineIdx)
                    val le = layout.getLineEnd(lineIdx)
                    if (isLineBlank(content, ls, le)) {
                        lineIdx++
                    } else {
                        break
                    }
                }
                if (lineIdx >= totalLines) break

                val pageStartOffset = layout.getLineStart(lineIdx)
                val endLineExclusive = minOf(lineIdx + maxLinesPerPage, totalLines)
                val pageEndOffset = layout.getLineEnd(endLineExclusive - 1)
                    .coerceAtLeast(pageStartOffset + 1)
                    .coerceAtMost(chunkEnd)

                val pageText = content.substring(pageStartOffset, pageEndOffset).trimEnd()
                if (pageText.isNotEmpty()) {
                    pages.add(
                        ReaderPage(
                            pageIndex = pageIndex++,
                            startCharOffset = pageStartOffset,
                            endCharOffset = pageEndOffset,
                            text = pageText
                        )
                    )
                }
                lineIdx = endLineExclusive
            }

            chunkStart = chunkEnd
        }

        val finalPages = if (pages.isEmpty()) {
            listOf(ReaderPage(0, 0, content.length, content))
        } else {
            pages
        }
        synchronized(pageCacheLock) {
            pageCache[cacheKey] = finalPages
        }
        finalPages
    }

    private fun isLineBlank(content: String, start: Int, end: Int): Boolean {
        for (i in start until end) {
            val c = content[i]
            if (c != '\n' && c != '\r' && c != ' ' && c != '\t') return false
        }
        return true
    }

    /**
     * Kept for existing Compose-based unit tests & reference compatibility.
     */
    fun splitChapter(
        content: String,
        textMeasurer: TextMeasurer,
        textStyle: TextStyle,
        maxWidthPx: Int,
        maxHeightPx: Int
    ): List<ReaderPage> {
        if (content.isEmpty() || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return listOf(ReaderPage(0, 0, content.length, content))
        }

        val pages = mutableListOf<ReaderPage>()
        val constraints = Constraints(maxWidth = maxWidthPx, maxHeight = maxHeightPx)
        var cursor = 0
        var pageIndex = 0

        while (cursor < content.length) {
            while (cursor < content.length && content[cursor] == '\n') {
                cursor++
            }
            if (cursor >= content.length) break

            val windowEnd = minOf(cursor + MEASURE_WINDOW_CHARS, content.length)
            val slice = content.substring(cursor, windowEnd)
            val layout = textMeasurer.measure(
                text = slice,
                style = textStyle,
                constraints = constraints
            )

            var lastFittingLine = 0
            for (line in 0 until layout.lineCount) {
                if (layout.getLineBottom(line) <= maxHeightPx.toFloat()) {
                    lastFittingLine = line
                } else {
                    break
                }
            }

            val localEnd = layout.getLineEnd(lastFittingLine, visibleEnd = true)
                .coerceAtLeast(1)
                .coerceAtMost(slice.length)

            val pageEnd = cursor + localEnd
            pages.add(
                ReaderPage(
                    pageIndex = pageIndex,
                    startCharOffset = cursor,
                    endCharOffset = pageEnd,
                    text = content.substring(cursor, pageEnd).trimEnd()
                )
            )
            cursor = pageEnd
            pageIndex++
        }

        return if (pages.isEmpty()) {
            listOf(ReaderPage(0, 0, content.length, content))
        } else {
            pages
        }
    }

    /**
     * Splits a chapter into bounded paragraphs for virtualized LazyColumn scrolling.
     */
    fun splitIntoScrollParagraphs(content: String): List<ScrollParagraph> {
        if (content.isEmpty()) return emptyList()
        val result = mutableListOf<ScrollParagraph>()
        var cursor = 0
        while (cursor < content.length) {
            while (cursor < content.length && content[cursor] == '\n') {
                cursor++
            }
            if (cursor >= content.length) break
            val nextNl = content.indexOf('\n', cursor)
            val paraEnd = if (nextNl < 0) content.length else nextNl
            if (paraEnd - cursor <= MAX_SCROLL_CHUNK_CHARS) {
                val slice = content.substring(cursor, paraEnd).trim()
                if (slice.isNotEmpty()) {
                    result.add(ScrollParagraph(result.size, cursor, paraEnd, slice))
                }
                cursor = paraEnd + 1
            } else {
                var subStart = cursor
                while (subStart < paraEnd) {
                    var subEnd = minOf(subStart + MAX_SCROLL_CHUNK_CHARS, paraEnd)
                    if (subEnd < paraEnd) {
                        val breakAt = content.lastIndexOfAny(
                            charArrayOf('。', '！', '？', '；', '.', '!', '?'),
                            startIndex = subEnd - 1
                        )
                        if (breakAt > subStart + MAX_SCROLL_CHUNK_CHARS / 2) {
                            subEnd = breakAt + 1
                        }
                    }
                    val slice = content.substring(subStart, subEnd).trim()
                    if (slice.isNotEmpty()) {
                        result.add(ScrollParagraph(result.size, subStart, subEnd, slice))
                    }
                    subStart = subEnd
                }
                cursor = paraEnd + 1
            }
        }
        return result
    }

    fun findPageIndexForOffset(pages: List<ReaderPage>, charOffset: Int): Int {
        if (pages.isEmpty()) return 0
        val idx = pages.indexOfLast { charOffset >= it.startCharOffset }
        return if (idx >= 0) idx else 0
    }

    fun findParagraphIndexForOffset(paragraphs: List<ScrollParagraph>, charOffset: Int): Int {
        if (paragraphs.isEmpty()) return 0
        val idx = paragraphs.indexOfLast { charOffset >= it.startCharOffset }
        return if (idx >= 0) idx else 0
    }
}
