package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceManagementEnhancementTest {

    @Test
    fun canonicalSourceKeyNormalizesTrailingSlashSchemeAndDecorativeTags() {
        val k1 = SourceDeduplicator.canonicalSourceKey("https://Example.ORG/", "LEGADO")
        val k2 = SourceDeduplicator.canonicalSourceKey("http://example.org", "LEGADO")
        val k3 = SourceDeduplicator.canonicalSourceKey("https://example.org#🎃", "LEGADO")
        val k4 = SourceDeduplicator.canonicalSourceKey("https://example.org##备注", "LEGADO")
        assertEquals(k1, k2)
        assertEquals(k1, k3)
        assertEquals(k1, k4)

        // Semantic ASCII route fragments (like built-in #author) remain distinct
        val bookSearch = SourceDeduplicator.canonicalSourceKey("https://gj.zdic.net", "LEGADO")
        val authorSearch = SourceDeduplicator.canonicalSourceKey("https://gj.zdic.net/#author", "LEGADO")
        assertNotEquals(bookSearch, authorSearch)
    }

    @Test
    fun planDeduplicationKeepsBestEnabledEntryAndDropsDuplicates() {
        val sources = listOf(
            BookSourceEntity(
                id = 1L,
                name = "Demo A (old disabled)",
                type = SourceType.LEGADO.name,
                baseUrl = "http://demo.example.org/",
                enabled = false,
                hasUnsupportedJs = false,
                configJson = """{"a":1}""",
                addedAt = 100L
            ),
            BookSourceEntity(
                id = 2L,
                name = "Demo A (enabled clean)",
                type = SourceType.LEGADO.name,
                baseUrl = "https://demo.example.org#tag",
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"a":1,"ruleSearch":{"bookList":".item"}}""",
                addedAt = 200L
            ),
            BookSourceEntity(
                id = 3L,
                name = "Demo A (enabled webview)",
                type = SourceType.LEGADO.name,
                baseUrl = "https://DEMO.EXAMPLE.ORG",
                enabled = true,
                hasUnsupportedJs = true,
                configJson = """{"a":1,"webView":true}""",
                addedAt = 300L
            ),
            BookSourceEntity(
                id = 4L,
                name = "Unique OPDS",
                type = SourceType.OPDS.name,
                baseUrl = "https://opds.example.org/feed",
                enabled = true,
                configJson = "{}"
            )
        )

        val plan = SourceDeduplicator.planDeduplication(sources)
        assertEquals(1, plan.duplicateGroups)
        assertEquals(2, plan.kept.size)
        assertEquals(setOf(2L, 4L), plan.kept.map { it.id }.toSet())
        assertEquals(setOf(1L, 3L), plan.duplicateIds.toSet())
    }

    @Test
    fun auditSourceIntegrityFlagsBrokenOrWebViewOnlyAndPassesCleanJsSources() {
        val broken = BookSourceEntity(
            id = 10L,
            name = "Missing TOC",
            type = SourceType.LEGADO.name,
            baseUrl = "https://broken.example.org",
            configJson = """{"searchUrl":"/s?q={{key}}","ruleSearch":{"bookList":".row"}}"""
        )
        val brokenIssue = SourceDeduplicator.auditSourceIntegrity(broken)
        assertNotNull(brokenIssue)
        assertTrue(brokenIssue!!.severe)

        val webViewOnly = BookSourceEntity(
            id = 11L,
            name = "WebView Source",
            type = SourceType.LEGADO.name,
            baseUrl = "https://wv.example.org",
            configJson = """{"searchUrl":"/s?q={{key}},{'webView': true}","ruleSearch":{"bookList":".row"},"ruleToc":{"chapterList":"li a"},"ruleContent":{"content":"#c"}}"""
        )
        val wvIssue = SourceDeduplicator.auditSourceIntegrity(webViewOnly)
        assertNotNull(wvIssue)
        assertFalse(wvIssue!!.severe)

        val cleanWithJs = BookSourceEntity(
            id = 12L,
            name = "Clean JS Source",
            type = SourceType.LEGADO.name,
            baseUrl = "https://clean.example.org",
            configJson = """{"searchUrl":"@js:source.key + '/s?q=' + key","ruleSearch":{"bookList":".row"},"ruleToc":{"chapterList":"li a"},"ruleContent":{"content":"#c"}}"""
        )
        assertNull(SourceDeduplicator.auditSourceIntegrity(cleanWithJs))
    }

    @Test
    fun onlineSearchEngineCapsUnpinnedFanOutAndPrioritizesHealthySources() {
        val engine = OnlineSearchEngine()
        val hugeList = (1..60).map { i ->
            BookSourceEntity(
                id = i.toLong(),
                name = "Source $i",
                type = SourceType.LEGADO.name,
                baseUrl = "https://s$i.example.org",
                enabled = true,
                hasUnsupportedJs = (i <= 20), // First 20 are webView-only
                configJson = "{}"
            )
        }
        val (selected, capped) = engine.selectSourcesForSearch(hugeList)
        assertTrue(capped)
        assertEquals(OnlineSearchEngine.MAX_UNPINNED_SOURCES_PER_SEARCH, selected.size)
        // Healthy sources must be ranked ahead of webView-flagged sources
        assertTrue(selected.all { !it.hasUnsupportedJs })
    }
}
