package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSourceSearchHelperTest {

    private val sampleSources = listOf(
        BookSourceSummary(
            id = 1L,
            name = "笔趣阁极速源",
            type = SourceType.LEGADO.name,
            baseUrl = "https://www.biquge.example.com",
            enabled = true,
            hasUnsupportedJs = false,
            addedAt = 100L
        ),
        BookSourceSummary(
            id = 2L,
            name = "全网笔趣",
            type = SourceType.LEGADO.name,
            baseUrl = "https://m.quanwang.example.com",
            enabled = false,
            hasUnsupportedJs = false,
            addedAt = 200L
        ),
        BookSourceSummary(
            id = 3L,
            name = "笔趣",
            type = SourceType.CUSTOM_WEBSITE.name,
            baseUrl = "https://biqu.site",
            enabled = true,
            hasUnsupportedJs = false,
            addedAt = 300L
        ),
        BookSourceSummary(
            id = 4L,
            name = "Project Gutenberg",
            type = SourceType.OPDS.name,
            baseUrl = "https://gutendex.com",
            enabled = true,
            hasUnsupportedJs = false,
            addedAt = 400L
        )
    )

    @Test
    fun filterAndRankSourcesRanksExactThenPrefixThenSubstringAndSupportsMultiToken() {
        val ranked = LocalSourceSearchHelper.filterAndRankSources(sampleSources, "笔趣")
        assertEquals(listOf(3L, 1L, 2L), ranked.map { it.id })

        // Multi-token AND query combining name + disabled status keyword
        val disabledOnly = LocalSourceSearchHelper.filterAndRankSources(sampleSources, "笔趣 停用")
        assertEquals(listOf(2L), disabledOnly.map { it.id })

        // Domain match
        val byDomain = LocalSourceSearchHelper.filterAndRankSources(sampleSources, "gutendex")
        assertEquals(listOf(4L), byDomain.map { it.id })

        // Category filter + query combined
        val enabledLegado = LocalSourceSearchHelper.filterAndRankSources(
            sources = sampleSources,
            rawQuery = "笔趣",
            category = LocalSourceFilterCategory.LEGADO
        )
        assertEquals(listOf(1L, 2L), enabledLegado.map { it.id })

        val noMatch = LocalSourceSearchHelper.filterAndRankSources(sampleSources, "完全不存在的关键词")
        assertTrue(noMatch.isEmpty())
    }

    @Test
    fun filterLocalArchiveItemsMatchesNameFolderAndFormatWithMultiTokenRanking() {
        data class MockArchive(val name: String, val folder: String, val badge: String)

        val files = listOf(
            MockArchive("go-novel-dl-book-sources.json", "Download", "JSON"),
            MockArchive("笔趣阁合集书源.zip", "Download/WatchReader", "ZIP"),
            MockArchive("番茄书源备份.json", "应用专属书库", "JSON"),
            MockArchive("精选书源合集.zip", "Download", "ZIP")
        )

        val zipOnly = LocalSourceSearchHelper.filterLocalArchiveItems(
            items = files,
            rawQuery = "zip 笔趣",
            displayNameOf = { it.name },
            folderHintOf = { it.folder },
            formatBadgeOf = { it.badge }
        )
        assertEquals(listOf("笔趣阁合集书源.zip"), zipOnly.map { it.name })

        val byFolder = LocalSourceSearchHelper.filterLocalArchiveItems(
            items = files,
            rawQuery = "专属",
            displayNameOf = { it.name },
            folderHintOf = { it.folder },
            formatBadgeOf = { it.badge }
        )
        assertEquals(listOf("番茄书源备份.json"), byFolder.map { it.name })

        val blankReturnsAll = LocalSourceSearchHelper.filterLocalArchiveItems(
            items = files,
            rawQuery = "   ",
            displayNameOf = { it.name },
            folderHintOf = { it.folder },
            formatBadgeOf = { it.badge }
        )
        assertEquals(files.size, blankReturnsAll.size)
    }
}
