package com.watchreader.ui.reader

import com.watchreader.data.db.ChapterEntity

enum class TocDisplayState {
    LOADING,
    ERROR,
    EMPTY_BOOK_TOC,
    EMPTY_SEARCH_RESULT,
    CONTENT
}

/**
 * Pure, JVM unit-testable chapter selection & quick-jump helper shared by online and local books.
 * Powers instant chapter-number direct jump, keyword search, ascending/descending sorting,
 * empty/error state resolution, and watch-friendly +/-10/+/-100/percentage jump anchors.
 */
object ChapterPickerHelper {

    private val CHAPTER_NUMBER_REGEX = Regex("""^(?:第\s*)?#?(\d{1,6})(?:\s*[章回节话卷])?$""")

    /**
     * Deterministically resolves what [ReaderTocOverlay] renders so neither online nor local books
     * ever get stuck on an infinite "正在加载章节目录..." spinner when TOC is empty or failed.
     */
    fun resolveTocDisplayState(
        totalChapters: Int,
        displayedCount: Int,
        isLoadingToc: Boolean,
        tocErrorMessage: String?,
        rawQuery: String
    ): TocDisplayState {
        if (displayedCount > 0) return TocDisplayState.CONTENT
        if (isLoadingToc && totalChapters == 0) return TocDisplayState.LOADING
        if (!tocErrorMessage.isNullOrBlank() && totalChapters == 0) return TocDisplayState.ERROR
        if (totalChapters == 0) return TocDisplayState.EMPTY_BOOK_TOC
        return if (rawQuery.isNotBlank()) TocDisplayState.EMPTY_SEARCH_RESULT else TocDisplayState.EMPTY_BOOK_TOC
    }

    /**
     * Parses a direct 1-based chapter number from user input such as "520", "第520章", "#520", "520回".
     * Returns a valid 0-based chapter index within [0 until totalChapters], or `null` if the query
     * is not a chapter number or out of range.
     */
    fun parseDirectChapterIndex(rawQuery: String, totalChapters: Int): Int? {
        if (totalChapters <= 0) return null
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return null
        val match = CHAPTER_NUMBER_REGEX.matchEntire(trimmed) ?: return null
        val oneBased = match.groupValues[1].toIntOrNull() ?: return null
        if (oneBased < 1) return null
        return (oneBased - 1).coerceIn(0, totalChapters - 1)
    }

    /**
     * Filters and sorts chapters for [ReaderTocOverlay]:
     * - Supports case-insensitive title substring search AND 1-based chapter index matching.
     * - Supports ascending (`reverseOrder = false`) and descending (`reverseOrder = true`) display.
     */
    fun filterAndSortChapters(
        chapters: List<ChapterEntity>,
        rawQuery: String,
        reverseOrder: Boolean
    ): List<ChapterEntity> {
        if (chapters.isEmpty()) return emptyList()
        val ordered = if (reverseOrder) chapters.asReversed() else chapters
        val q = rawQuery.trim()
        if (q.isEmpty()) return ordered

        val lower = q.lowercase()
        val directIdx = parseDirectChapterIndex(q, chapters.size)
        val digitsOnly = q.filter { it.isDigit() }

        return ordered.filter { ch ->
            (directIdx != null && ch.chapterIndex == directIdx) ||
                ch.title.lowercase().contains(lower) ||
                (digitsOnly.isNotEmpty() && (ch.chapterIndex + 1).toString().contains(digitsOnly))
        }
    }

    /**
     * Computes a clamped target list position for relative step buttons (-100, -10, +10, +100).
     */
    fun computeSteppedChapterIndex(
        currentIndex: Int,
        delta: Int,
        totalChapters: Int
    ): Int {
        if (totalChapters <= 0) return 0
        return (currentIndex + delta).coerceIn(0, totalChapters - 1)
    }

    /**
     * Computes the exact 0-based chapter index corresponding to a percentage anchor (0f..1f).
     */
    fun computePercentChapterIndex(fraction: Float, totalChapters: Int): Int {
        if (totalChapters <= 1) return 0
        val clamped = fraction.coerceIn(0f, 1f)
        return ((totalChapters - 1) * clamped).toInt().coerceIn(0, totalChapters - 1)
    }

    /**
     * Finds the display list index in [displayedChapters] corresponding to [targetChapterIndex],
     * accounting for ascending/descending order and active search filters.
     */
    fun findDisplayPosition(
        displayedChapters: List<ChapterEntity>,
        targetChapterIndex: Int
    ): Int {
        if (displayedChapters.isEmpty()) return 0
        val exact = displayedChapters.indexOfFirst { it.chapterIndex == targetChapterIndex }
        if (exact >= 0) return exact
        // Nearest chapter fallback when filtered
        var bestPos = 0
        var bestDist = Int.MAX_VALUE
        for (i in displayedChapters.indices) {
            val d = kotlin.math.abs(displayedChapters[i].chapterIndex - targetChapterIndex)
            if (d < bestDist) {
                bestDist = d
                bestPos = i
            }
        }
        return bestPos
    }
}
