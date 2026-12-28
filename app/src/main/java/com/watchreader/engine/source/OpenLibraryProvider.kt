package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import java.net.URLEncoder

/**
 * Built-in legal open e-book library provider backed by Open Library's official Search API
 * (openlibrary.org/search.json). Filters to publicly downloadable full-text editions (`public`)
 * and resolves their linked Internet Archive identifier into direct EPUB / TXT downloads.
 */
class OpenLibraryProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.OPEN_LIBRARY

    companion object {
        const val DEFAULT_BASE_URL = "https://openlibrary.org"
        private val API_HEADERS = mapOf(
            "User-Agent" to "WatchReader/1.0 (Android Smartwatch Public-Domain Reader)",
            "Accept" to "application/json"
        )
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()

        val encoded = URLEncoder.encode(clean, "UTF-8")
        val queryParam = when (filterMode) {
            SearchFilterMode.TITLE -> "title=$encoded"
            SearchFilterMode.AUTHOR -> "author=$encoded"
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT -> "q=$encoded"
        }
        val url = "$DEFAULT_BASE_URL/search.json?$queryParam&has_fulltext=true&limit=18" +
            "&fields=key,title,author_name,ia,ebook_access,public_scan_b"

        val resp = SourceHttpClient.getText(url, headers = API_HEADERS)
        if (resp.code !in 200..299) {
            throw IllegalStateException("HTTP ${resp.code}")
        }
        return parseSearchJson(resp.bodyText, source, clean, filterMode)
    }

    internal fun parseSearchJson(
        jsonText: String,
        source: BookSourceEntity,
        keyword: String = "",
        filterMode: SearchFilterMode = SearchFilterMode.ALL
    ): List<OnlineBookResult> {
        val root = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull()
            ?: return emptyList()
        val docs = root.getAsJsonArray("docs") ?: return emptyList()

        val results = mutableListOf<OnlineBookResult>()
        for (el in docs) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            if (title.isBlank()) continue

            val access = obj.get("ebook_access")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val publicScan = obj.get("public_scan_b")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            if (!access.equals("public", ignoreCase = true) && !publicScan) continue

            val iaList = readStringList(obj.get("ia"))
            val chosenIa = pickBestPublicIaId(iaList) ?: continue

            val author = readStringList(obj.get("author_name"))
                .take(2)
                .joinToString(" / ")
                .ifBlank { "Open Library" }
            if (filterMode == SearchFilterMode.AUTHOR && keyword.isNotBlank() &&
                !SearchResultFilter.matchesAuthorExact(author, keyword)
            ) {
                continue
            }
            val workKey = obj.get("key")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.OPEN_LIBRARY,
                    title = title,
                    author = author,
                    bookUrl = if (workKey.isNotBlank()) "$DEFAULT_BASE_URL$workKey" else "$DEFAULT_BASE_URL/works/$chosenIa",
                    intro = "Open Library 公版全本 ($chosenIa)",
                    lastChapter = "公版可下 EPUB/TXT",
                    downloadFormat = "EPUB",
                    opdsEntryUrl = "${ArchiveOrgProvider.ARCHIVE_URI_PREFIX}$chosenIa"
                )
            )
        }
        return results.take(15)
    }

    internal fun pickBestPublicIaId(ids: List<String>): String? {
        if (ids.isEmpty()) return null
        // Prefer Gutenberg / clean public scans over borrow-only ISBN/BWB scans
        return ids.firstOrNull { it.endsWith("gut", ignoreCase = true) }
            ?: ids.firstOrNull { id ->
                !id.startsWith("isbn_", ignoreCase = true) &&
                    !id.startsWith("bwb_", ignoreCase = true)
            }
            ?: ids.first()
    }

    private fun readStringList(el: JsonElement?): List<String> {
        if (el == null || el.isJsonNull) return emptyList()
        return when {
            el.isJsonPrimitive -> listOf(el.asString.trim()).filter { it.isNotEmpty() }
            el.isJsonArray -> el.asJsonArray.mapNotNull {
                it.takeIf { p -> p.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
            }
            else -> emptyList()
        }
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> = emptyList()

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String = ""
}
