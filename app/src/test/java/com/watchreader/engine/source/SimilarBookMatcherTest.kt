package com.watchreader.engine.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimilarBookMatcherTest {

    private fun book(
        id: Long,
        title: String,
        author: String,
        intro: String = "",
        sourceName: String = "汉典古籍"
    ) = OnlineBookResult(
        sourceId = id,
        sourceName = sourceName,
        sourceType = SourceType.LEGADO,
        title = title,
        author = author,
        bookUrl = "https://example.org/b/$id",
        intro = intro
    )

    @Test
    fun `titleSimilarity normalizes Traditional-Simplified and edition suffixes`() {
        val exactTrad = SimilarBookMatcher.titleSimilarity("三国演义", "《三國演義》(全集)")
        assertEquals(1.0f, exactTrad, 0.001f)

        val closeSeries = SimilarBookMatcher.titleSimilarity("三国演义", "三國志演義 (Chinese)")
        val related = SimilarBookMatcher.titleSimilarity("三国演义", "三国志")
        val unrelated = SimilarBookMatcher.titleSimilarity("三国演义", "红楼梦")

        assertTrue("Expected high similarity for 三國志演義: $closeSeries", closeSeries >= 0.70f)
        assertTrue("Expected related similarity for 三国志: $related", related >= 0.50f)
        assertTrue("Expected unrelated title to score low: $unrelated", unrelated < 0.15f)
    }

    @Test
    fun `findSimilarTitleBooks and findSimilarContentBooks rank relevant matches`() {
        val seed = book(1, "三国演义", "罗贯中", "汉末三国，曹操刘备诸葛亮群雄逐鹿历史演义")
        val pool = listOf(
            seed,
            book(2, "三國志演義 (Chinese)", "罗贯中", "三国演义古腾堡公版", sourceName = "古腾堡"),
            book(3, "三国志", "陈寿", "魏书蜀书吴书三国正史"),
            book(4, "五代秘史", "罗贯中", "五代十国历史演义小说"),
            book(5, "Alice in Wonderland", "Lewis Carroll", "Fantasy adventure down the rabbit hole")
        )

        val simTitles = SimilarBookMatcher.findSimilarTitleBooks(seed, pool)
        assertTrue(simTitles.isNotEmpty())
        assertEquals("三國志演義 (Chinese)", simTitles.first().book.title)

        val simContents = SimilarBookMatcher.findSimilarContentBooks(seed, pool)
        assertTrue(simContents.any { it.book.title == "三国志" })
        assertTrue(simContents.any { it.book.title == "五代秘史" })
        assertTrue(simContents.none { it.book.title == "Alice in Wonderland" })
    }

    @Test
    fun `expandSimilarQueries expands thematic content queries and long title stems`() {
        val contentExp = SimilarBookMatcher.expandSimilarQueries("诸葛亮 赤壁", SearchFilterMode.SIMILAR_CONTENT)
        assertTrue("Expected 三国 seed in $contentExp", contentExp.any { it.contains("三国") })

        val titleExp = SimilarBookMatcher.expandSimilarQueries("红楼梦脂评本", SearchFilterMode.TITLE)
        assertTrue("Expected 红楼 stem in $titleExp", titleExp.any { it == "红楼" })
    }

    @Test
    fun `annotateMatchTags adds readable tags for exact, similar title, and similar content`() {
        val list = listOf(
            book(1, "三国演义", "罗贯中"),
            book(2, "三国志", "陈寿", "汉末三国正史")
        )
        val tagged = SimilarBookMatcher.annotateMatchTags(list, "三国演义", SearchFilterMode.ALL)
        assertEquals("精准匹配", tagged[0].matchTag)
        assertTrue(tagged[1].matchTag.contains("相似书名"))
    }
}
