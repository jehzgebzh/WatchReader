package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity

/**
 * First batch of go-novel-dl adapters ported to WatchReader's pure-HTTP engine.
 *
 * The keys and default site URLs follow go-novel-dl's registry (commit 262264c).
 * Only adapters that can complete search -> TOC -> chapter are listed here; the
 * remaining go-novel-dl sites need their own site-specific rule work and are not
 * advertised as available until implemented.
 */
object GoNovelSourceCatalog {

    data class Entry(
        val key: String,
        val name: String,
        val baseUrl: String,
        val note: String
    )

    const val UPSTREAM_TOTAL = 41

    val entries: List<Entry> = listOf(
        Entry(
            key = "biquge345",
            name = "笔趣阁·345（go-novel-dl）",
            baseUrl = "https://www.xbiquge345.com",
            note = "支持搜索、目录、正文"
        ),
        Entry(
            key = "biquge5",
            name = "笔趣阁·biquge5（go-novel-dl）",
            baseUrl = "https://www.biquge5.com",
            note = "支持搜索、分页目录、正文"
        ),
        Entry(
            key = "fsshu",
            name = "笔趣阁·fsshu（go-novel-dl）",
            baseUrl = "https://www.fsshu.com",
            note = "支持搜索、分页目录、正文"
        ),
        Entry(
            key = "aaatxt",
            name = "3A电子书（go-novel-dl）",
            baseUrl = "http://www.aaatxt.com",
            note = "支持搜索、目录、正文"
        ),
        Entry(
            key = "linovel",
            name = "轻之文库（go-novel-dl）",
            baseUrl = "https://www.linovel.net",
            note = "支持搜索、分卷目录、正文"
        ),
        Entry(
            key = "shuhaige",
            name = "书海阁（go-novel-dl）",
            baseUrl = "https://www.shuhaige.net",
            note = "支持搜索、目录、正文"
        )
    )

    fun entryFor(key: String): Entry? = entries.firstOrNull { it.key == key }

    fun seededSources(): List<BookSourceEntity> = entries.map { entry ->
        BookSourceEntity(
            name = entry.name,
            type = SourceType.GO_NOVEL.name,
            baseUrl = entry.baseUrl,
            enabled = true,
            hasUnsupportedJs = false,
            configJson = """{"siteKey":"${entry.key}","source":"go-novel-dl"}"""
        )
    }
}
