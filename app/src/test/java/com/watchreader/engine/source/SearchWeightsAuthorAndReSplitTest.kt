package com.watchreader.engine.source

import com.watchreader.data.db.ChapterEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.local.TxtBookParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets

class SearchWeightsAuthorAndReSplitTest {

    @Test
    fun authorExactMatchRejectsSubstringAndFuzzyAuthorsWhileAcceptingNormalizedAndMultiAuthor() {
        // Exact matches & decorative role labels
        assertTrue(SearchResultFilter.matchesAuthorExact("金庸", "金庸"))
        assertTrue(SearchResultFilter.matchesAuthorExact("作者：金庸 著", "金庸"))
        assertTrue(SearchResultFilter.matchesAuthorExact("[明]罗贯中", "罗贯中"))
        assertTrue(SearchResultFilter.matchesAuthorExact("罗贯中 / 施耐庵", "罗贯中"))
        assertTrue(SearchResultFilter.matchesAuthorExact("辰东", " 辰东 "))

        // Substring / fuzzy / lookalike authors MUST be rejected
        assertFalse(SearchResultFilter.matchesAuthorExact("金庸新", "金庸"))
        assertFalse(SearchResultFilter.matchesAuthorExact("新金庸", "金庸"))
        assertFalse(SearchResultFilter.matchesAuthorExact("金庸传作者", "金庸"))
        assertFalse(SearchResultFilter.matchesAuthorExact("辰东粉丝", "辰东"))
        assertFalse(SearchResultFilter.matchesAuthorExact("老辰东", "辰东"))
        assertFalse(SearchResultFilter.matchesAuthorExact("未知作者", "金庸"))
        assertFalse(SearchResultFilter.matchesAuthorExact("", "金庸"))

        // matchesFilter in AUTHOR mode MUST enforce exact match even when serverFiltered = true
        assertFalse(
            SearchResultFilter.matchesFilter(
                title = "金庸武侠全集评注",
                author = "金庸新",
                keyword = "金庸",
                mode = SearchFilterMode.AUTHOR,
                serverFiltered = true
            )
        )
        assertTrue(
            SearchResultFilter.matchesFilter(
                title = "射雕英雄传",
                author = "金庸 著",
                keyword = "金庸",
                mode = SearchFilterMode.AUTHOR,
                serverFiltered = true
            )
        )
    }

    @Test
    fun bookSelectionWeightsActivelyReorderOriginalSpinOffAndFanficResults() {
        val original = OnlineBookResult(
            sourceId = 1L,
            sourceName = "S1",
            sourceType = SourceType.LEGADO,
            title = "斗破苍穹",
            author = "天蚕土豆",
            bookUrl = "https://ex.test/1",
            intro = "经典玄幻长篇小说"
        )
        val spinOff = OnlineBookResult(
            sourceId = 1L,
            sourceName = "S1",
            sourceType = SourceType.LEGADO,
            title = "斗破苍穹外传·药老传奇",
            author = "天蚕土豆",
            bookUrl = "https://ex.test/2",
            intro = "官方外传故事"
        )
        val fanfic = OnlineBookResult(
            sourceId = 1L,
            sourceName = "S1",
            sourceType = SourceType.LEGADO,
            title = "斗破苍穹同人：开局签到异火系统",
            author = "同人作者",
            bookUrl = "https://ex.test/3",
            intro = "穿越斗气大陆绑定系统"
        )

        assertEquals(WorkCategory.ORIGINAL, WorkCategoryClassifier.classify(original, "斗破苍穹"))
        assertEquals(WorkCategory.SPIN_OFF, WorkCategoryClassifier.classify(spinOff, "斗破苍穹"))
        assertEquals(WorkCategory.FANFIC, WorkCategoryClassifier.classify(fanfic, "斗破苍穹"))

        val pool = listOf(fanfic, spinOff, original)

        // Original-heavy weights -> Original ranks 1st
        val origFirst = pool.sortedByDescending {
            SearchResultFilter.relevanceScore(
                it,
                "斗破苍穹",
                SearchFilterMode.TITLE,
                BookSelectionWeights(original = 80, spinOff = 15, fanfic = 5)
            )
        }
        assertEquals(original.bookUrl, origFirst.first().bookUrl)

        // Fanfic-heavy weights -> Fanfic rises to 1st
        val fanficFirst = pool.sortedByDescending {
            SearchResultFilter.relevanceScore(
                it,
                "斗破苍穹",
                SearchFilterMode.TITLE,
                BookSelectionWeights(original = 5, spinOff = 5, fanfic = 90)
            )
        }
        assertEquals(fanfic.bookUrl, fanficFirst.first().bookUrl)

        // Spin-off-heavy weights -> Spin-off rises to 1st
        val spinOffFirst = pool.sortedByDescending {
            SearchResultFilter.relevanceScore(
                it,
                "斗破苍穹",
                SearchFilterMode.TITLE,
                BookSelectionWeights(original = 5, spinOff = 90, fanfic = 5)
            )
        }
        assertEquals(spinOff.bookUrl, spinOffFirst.first().bookUrl)
    }

    @Test
    fun parseOnlineDownloadChapterCountHandlesFullBookExactBoundsAndInvalidInputs() {
        assertEquals(0, ReaderPreferences.parseOnlineDownloadChapterCount("0"))
        assertEquals(0, ReaderPreferences.parseOnlineDownloadChapterCount("全本"))
        assertEquals(0, ReaderPreferences.parseOnlineDownloadChapterCount("ALL"))
        assertEquals(45, ReaderPreferences.parseOnlineDownloadChapterCount("45"))
        assertEquals(120, ReaderPreferences.parseOnlineDownloadChapterCount("120章"))
        assertEquals(
            ReaderPreferences.MAX_ONLINE_DOWNLOAD_CHAPTERS,
            ReaderPreferences.parseOnlineDownloadChapterCount("999999")
        )
        assertNull(ReaderPreferences.parseOnlineDownloadChapterCount(""))
        assertNull(ReaderPreferences.parseOnlineDownloadChapterCount("-10"))
        assertNull(ReaderPreferences.parseOnlineDownloadChapterCount("abc"))
    }

    @Test
    fun reSplitPreservesProgressByByteOffsetTitleAndIsIdempotentOnTxtBooks() {
        // 1. Byte-offset preservation
        val oldTxt = listOf(
            ChapterEntity(bookId = 1L, chapterIndex = 0, title = "前半部", startOffset = 0L, endOffset = 500L),
            ChapterEntity(bookId = 1L, chapterIndex = 1, title = "后半部", startOffset = 500L, endOffset = 1000L)
        )
        val newTxt = listOf(
            ChapterEntity(bookId = 1L, chapterIndex = 0, title = "第1章", startOffset = 0L, endOffset = 250L),
            ChapterEntity(bookId = 1L, chapterIndex = 1, title = "第2章", startOffset = 250L, endOffset = 500L),
            ChapterEntity(bookId = 1L, chapterIndex = 2, title = "第3章", startOffset = 500L, endOffset = 750L),
            ChapterEntity(bookId = 1L, chapterIndex = 3, title = "第4章", startOffset = 750L, endOffset = 1000L)
        )
        assertEquals(2, BookRepository.resolvePreservedChapterIndex(oldTxt, 1, newTxt))

        // 2. Title match preservation for online / EPUB chapters
        val oldOnline = listOf(
            ChapterEntity(bookId = 2L, chapterIndex = 0, title = "第1章 初遇"),
            ChapterEntity(bookId = 2L, chapterIndex = 1, title = "第2章 破局")
        )
        val newOnline = listOf(
            ChapterEntity(bookId = 2L, chapterIndex = 0, title = "楔子"),
            ChapterEntity(bookId = 2L, chapterIndex = 1, title = "第1章 初遇"),
            ChapterEntity(bookId = 2L, chapterIndex = 2, title = "第2章 破局")
        )
        assertEquals(2, BookRepository.resolvePreservedChapterIndex(oldOnline, 1, newOnline))

        // 3. Idempotent TXT re-splitting preserves exact content and chapter count
        val tmp = File.createTempFile("resplit_test_", ".txt")
        try {
            val content = buildString {
                append("第一章 风起云涌\n")
                append("这是第一章的正文内容，用于测试再次分章不会丢失或损坏原文。\n".repeat(12))
                append("第二章 群雄逐鹿\n")
                append("这是第二章的正文内容，验证多次分章结果完全一致。\n".repeat(12))
                append("第三章 决战赤壁\n")
                append("这是第三章的正文内容，验证章节顺序不混乱。\n".repeat(12))
            }
            tmp.writeText(content, StandardCharsets.UTF_8)
            val parser = TxtBookParser()
            val firstPass = parser.parseMetadata(tmp)
            val secondPass = parser.parseMetadata(tmp)
            assertEquals(3, firstPass.chapters.size)
            assertEquals(firstPass.chapters.size, secondPass.chapters.size)
            assertEquals(firstPass.chapters.map { it.title }, secondPass.chapters.map { it.title })
            assertEquals(content, tmp.readText(StandardCharsets.UTF_8))
        } finally {
            tmp.delete()
        }
    }
}
