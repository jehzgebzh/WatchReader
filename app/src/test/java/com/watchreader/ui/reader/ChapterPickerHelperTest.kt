package com.watchreader.ui.reader

import com.watchreader.data.db.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterPickerHelperTest {

    private fun sampleChapters(count: Int, online: Boolean): List<ChapterEntity> {
        return (0 until count).map { idx ->
            ChapterEntity(
                bookId = if (online) 10L else 20L,
                chapterIndex = idx,
                title = when (idx) {
                    0 -> "序章 初入江湖"
                    49 -> "第50章 筑基突破"
                    99 -> "第100章 宗门大比"
                    count - 1 -> "第${count}章 大结局"
                    else -> "第${idx + 1}章 历练之行"
                },
                startOffset = idx * 1000L,
                endOffset = (idx + 1) * 1000L,
                href = if (online) "https://book.example.com/ch/${idx + 1}.html" else ""
            )
        }
    }

    @Test
    fun parseDirectChapterIndex_handlesNumbersAndChineseChapterFormats() {
        assertEquals(0, ChapterPickerHelper.parseDirectChapterIndex("1", 500))
        assertEquals(49, ChapterPickerHelper.parseDirectChapterIndex("50", 500))
        assertEquals(99, ChapterPickerHelper.parseDirectChapterIndex("第100章", 500))
        assertEquals(99, ChapterPickerHelper.parseDirectChapterIndex("第 100 回", 500))
        assertEquals(11, ChapterPickerHelper.parseDirectChapterIndex("#12", 500))
        // Exceeding total clamps cleanly to last chapter
        assertEquals(499, ChapterPickerHelper.parseDirectChapterIndex("9999", 500))
        // Invalid or non-numeric returns null
        assertNull(ChapterPickerHelper.parseDirectChapterIndex("", 500))
        assertNull(ChapterPickerHelper.parseDirectChapterIndex("0", 500))
        assertNull(ChapterPickerHelper.parseDirectChapterIndex("大结局", 500))
    }

    @Test
    fun filterAndSortChapters_worksIdenticallyForOnlineAndLocalBooks() {
        val onlineChapters = sampleChapters(200, online = true)
        val localChapters = sampleChapters(200, online = false)

        for (chapters in listOf(onlineChapters, localChapters)) {
            // Ascending vs descending full list
            val asc = ChapterPickerHelper.filterAndSortChapters(chapters, "", reverseOrder = false)
            val desc = ChapterPickerHelper.filterAndSortChapters(chapters, "", reverseOrder = true)
            assertEquals(200, asc.size)
            assertEquals(0, asc.first().chapterIndex)
            assertEquals(199, desc.first().chapterIndex)

            // Keyword search matches title
            val kw = ChapterPickerHelper.filterAndSortChapters(chapters, "筑基", reverseOrder = false)
            assertEquals(1, kw.size)
            assertEquals(49, kw.first().chapterIndex)

            // Direct chapter number query includes exact chapter
            val byNum = ChapterPickerHelper.filterAndSortChapters(chapters, "第100章", reverseOrder = false)
            assertTrue(byNum.any { it.chapterIndex == 99 })

            // Display position maps accurately in both ascending & descending views
            assertEquals(49, ChapterPickerHelper.findDisplayPosition(asc, 49))
            assertEquals(150, ChapterPickerHelper.findDisplayPosition(desc, 49))
        }
    }

    @Test
    fun quickJumpHelpers_clampStepAndPercentageAnchorsCleanly() {
        assertEquals(100, ChapterPickerHelper.computeSteppedChapterIndex(0, +100, 500))
        assertEquals(0, ChapterPickerHelper.computeSteppedChapterIndex(20, -100, 500))
        assertEquals(499, ChapterPickerHelper.computeSteppedChapterIndex(450, +100, 500))

        assertEquals(0, ChapterPickerHelper.computePercentChapterIndex(0f, 500))
        assertEquals(249, ChapterPickerHelper.computePercentChapterIndex(0.5f, 500))
        assertEquals(499, ChapterPickerHelper.computePercentChapterIndex(1f, 500))
    }

    @Test
    fun onlineBook_emptyOrFailedToc_neverSticksLoadingAndRecoversOnRefresh() {
        val loading = ReaderUiState().withTocLoading()
        assertTrue(loading.isLoadingToc)
        assertNull(loading.tocErrorMessage)
        assertEquals(
            TocDisplayState.LOADING,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = loading.chapters.size,
                displayedCount = 0,
                isLoadingToc = loading.isLoadingToc,
                tocErrorMessage = loading.tocErrorMessage,
                rawQuery = ""
            )
        )

        // Network/source failure clears loading spinner and enters ERROR state cleanly
        val failed = loading.withTocLoadFailure("在线目录加载失败：HTTP 503")
        assertFalse("isLoadingToc must clear on failure", failed.isLoadingToc)
        assertTrue(failed.tocErrorMessage.orEmpty().contains("HTTP 503"))
        assertEquals(
            TocDisplayState.ERROR,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = failed.chapters.size,
                displayedCount = 0,
                isLoadingToc = failed.isLoadingToc,
                tocErrorMessage = failed.tocErrorMessage,
                rawQuery = ""
            )
        )

        // Online book returning 0 chapters sets actionable refresh/switch-source hint and does not spin
        val emptyOnline = loading.withTocLoaded(emptyList(), isOnlineBook = true)
        assertFalse(emptyOnline.isLoadingToc)
        assertTrue(emptyOnline.tocErrorMessage.orEmpty().contains("刷新目录或换源"))
        assertEquals(
            TocDisplayState.ERROR,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = emptyOnline.chapters.size,
                displayedCount = 0,
                isLoadingToc = emptyOnline.isLoadingToc,
                tocErrorMessage = emptyOnline.tocErrorMessage,
                rawQuery = ""
            )
        )

        // Subsequent refresh succeeds and immediately enters CONTENT state
        val recovered = emptyOnline.withTocLoaded(sampleChapters(120, online = true), isOnlineBook = true)
        assertFalse(recovered.isLoadingToc)
        assertNull(recovered.tocErrorMessage)
        assertEquals(120, recovered.chapters.size)
        assertEquals(
            TocDisplayState.CONTENT,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = recovered.chapters.size,
                displayedCount = recovered.chapters.size,
                isLoadingToc = recovered.isLoadingToc,
                tocErrorMessage = recovered.tocErrorMessage,
                rawQuery = ""
            )
        )
    }

    @Test
    fun localBook_emptyOrFailedToc_neverSticksLoadingAndRecoversAfterReSplit() {
        val loading = ReaderUiState().withTocLoading()

        // Local book with 0 parsed chapters surfaces re-split guidance instead of infinite spinner
        val emptyLocal = loading.withTocLoaded(emptyList(), isOnlineBook = false)
        assertFalse(emptyLocal.isLoadingToc)
        assertTrue(emptyLocal.tocErrorMessage.orEmpty().contains("重新智能分章"))
        assertEquals(
            TocDisplayState.ERROR,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = emptyLocal.chapters.size,
                displayedCount = 0,
                isLoadingToc = emptyLocal.isLoadingToc,
                tocErrorMessage = emptyLocal.tocErrorMessage,
                rawQuery = ""
            )
        )

        // Failed re-split (e.g. file removed/unreadable) never leaves isLoadingToc stuck true
        val failedSplit = emptyLocal.withTocLoading().withTocLoadFailure("再次分章失败：本地文件不可读")
        assertFalse(failedSplit.isLoadingToc)
        assertTrue(failedSplit.tocErrorMessage.orEmpty().contains("本地文件不可读"))
        assertEquals(
            TocDisplayState.ERROR,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = failedSplit.chapters.size,
                displayedCount = 0,
                isLoadingToc = failedSplit.isLoadingToc,
                tocErrorMessage = failedSplit.tocErrorMessage,
                rawQuery = ""
            )
        )

        // Successful re-split recovers full local chapter picker cleanly
        val recovered = failedSplit.withTocLoaded(sampleChapters(80, online = false), isOnlineBook = false)
        assertFalse(recovered.isLoadingToc)
        assertNull(recovered.tocErrorMessage)
        assertEquals(80, recovered.chapters.size)
        assertEquals(
            TocDisplayState.CONTENT,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = recovered.chapters.size,
                displayedCount = recovered.chapters.size,
                isLoadingToc = recovered.isLoadingToc,
                tocErrorMessage = recovered.tocErrorMessage,
                rawQuery = ""
            )
        )
    }

    @Test
    fun emptyChapterList_searchJumpAndSortHelpersStaySafeWithZeroCrash() {
        val empty = emptyList<ChapterEntity>()
        assertNull(ChapterPickerHelper.parseDirectChapterIndex("1", 0))
        assertNull(ChapterPickerHelper.parseDirectChapterIndex("第100章", 0))
        assertTrue(ChapterPickerHelper.filterAndSortChapters(empty, "", reverseOrder = false).isEmpty())
        assertTrue(ChapterPickerHelper.filterAndSortChapters(empty, "第10章", reverseOrder = true).isEmpty())
        assertEquals(0, ChapterPickerHelper.computeSteppedChapterIndex(0, +100, 0))
        assertEquals(0, ChapterPickerHelper.computeSteppedChapterIndex(0, -100, 0))
        assertEquals(0, ChapterPickerHelper.computePercentChapterIndex(0.5f, 0))
        assertEquals(0, ChapterPickerHelper.findDisplayPosition(empty, 5))

        // Empty book with no error message and not loading must resolve EMPTY_BOOK_TOC (never LOADING)
        assertEquals(
            TocDisplayState.EMPTY_BOOK_TOC,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = 0,
                displayedCount = 0,
                isLoadingToc = false,
                tocErrorMessage = null,
                rawQuery = ""
            )
        )

        // Non-empty book with unmatched search query resolves EMPTY_SEARCH_RESULT
        assertEquals(
            TocDisplayState.EMPTY_SEARCH_RESULT,
            ChapterPickerHelper.resolveTocDisplayState(
                totalChapters = 100,
                displayedCount = 0,
                isLoadingToc = false,
                tocErrorMessage = null,
                rawQuery = "完全不存在的章节"
            )
        )
    }
}
