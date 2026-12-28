package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Built-in legal public-domain Chinese classic & modern literature provider backed by
 * Chinese Wikisource's official MediaWiki API (zh.wikisource.org/w/api.php) with automatic
 * Simplified Chinese conversion (`variant=zh-cn`).
 */
class WikisourceProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.WIKISOURCE

    companion object {
        const val DEFAULT_API_URL = "https://zh.wikisource.org/w/api.php"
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
        val apiUrl = source.baseUrl.ifBlank { DEFAULT_API_URL }
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()

        val srQuery = when (filterMode) {
            SearchFilterMode.TITLE -> "intitle:$clean"
            SearchFilterMode.AUTHOR -> clean
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT -> clean
        }
        val encoded = URLEncoder.encode(srQuery, "UTF-8")
        val url = "$apiUrl?action=query&list=search&srnamespace=0&srlimit=18&srsearch=$encoded&variant=zh-cn&format=json"

        val resp = SourceHttpClient.getText(url, headers = API_HEADERS)
        if (resp.code !in 200..299) {
            throw IllegalStateException("HTTP ${resp.code}")
        }
        return parseSearchJson(resp.bodyText, source, clean, filterMode)
    }

    internal fun parseSearchJson(
        jsonText: String,
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val root = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull()
            ?: return emptyList()
        val arr = root.getAsJsonObject("query")?.getAsJsonArray("search") ?: return emptyList()

        val seenBookRoots = LinkedHashSet<String>()
        val results = mutableListOf<OnlineBookResult>()

        for (el in arr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val rawTitle = obj.get("title")?.asString?.trim().orEmpty()
            if (rawTitle.isBlank()) continue

            // Collapse chapter subpages like "三國演義/第001回" to their book root "三國演義"
            val rootTitle = rawTitle.substringBefore('/').trim()
            if (rootTitle.isBlank() || !seenBookRoots.add(rootTitle)) continue

            val rawSnippet = obj.get("snippet")?.asString.orEmpty()
            val cleanSnippet = Jsoup.parse(rawSnippet).text().trim()
            val author = extractAuthorFromSnippet(cleanSnippet)

            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.WIKISOURCE,
                title = rootTitle,
                author = author,
                bookUrl = rootTitle,
                intro = cleanSnippet.take(180),
                lastChapter = "简体公版 · 分章阅读"
            )
            val passFilter = when (filterMode) {
                SearchFilterMode.AUTHOR -> {
                    author.contains(keyword, ignoreCase = true) ||
                        cleanSnippet.contains(keyword, ignoreCase = true) ||
                        rootTitle.contains(keyword, ignoreCase = true)
                }
                else -> true
            }
            if (passFilter) {
                results.add(item)
            }
        }
        return results.take(15)
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val apiUrl = source.baseUrl.ifBlank { DEFAULT_API_URL }
        val pageTitle = tocUrl.ifBlank { bookUrl }.trim()
        if (pageTitle.isBlank()) return emptyList()

        // 1. Check subpages via allpages prefix (covers multi-chapter classics like 三國演義/第001回)
        val encodedPrefix = URLEncoder.encode("$pageTitle/", "UTF-8")
        val subUrl = "$apiUrl?action=query&list=allpages&apprefix=$encodedPrefix&aplimit=200&format=json"
        val subResp = SourceHttpClient.getText(subUrl, headers = API_HEADERS)
        if (subResp.code in 200..299 && subResp.bodyText.isNotBlank()) {
            val subChapters = parseSubpagesToc(subResp.bodyText, pageTitle)
            if (subChapters.isNotEmpty()) {
                return subChapters
            }
        }

        // 2. Fallback: inspect internal links on the root page for linked chapters, or read root page directly
        val encodedPage = URLEncoder.encode(pageTitle, "UTF-8")
        val parseUrl = "$apiUrl?action=parse&page=$encodedPage&prop=links|text&variant=zh-cn&format=json"
        val parseResp = SourceHttpClient.getText(parseUrl, headers = API_HEADERS)
        if (parseResp.code in 200..299 && parseResp.bodyText.isNotBlank()) {
            val parsedHtml = extractParsedHtml(parseResp.bodyText)
            val cleanedRootText = cleanWikisourceHtml(parsedHtml)
            if (cleanedRootText.length >= 120) {
                return listOf(OnlineChapterItem(index = 0, title = pageTitle, url = pageTitle))
            }
            // If root page is a short TOC index linking to sibling pages, collect main-namespace links
            val linkedChapters = extractLinkedChaptersFromHtml(parsedHtml, pageTitle)
            if (linkedChapters.isNotEmpty()) {
                return linkedChapters
            }
        }

        return listOf(OnlineChapterItem(index = 0, title = pageTitle, url = pageTitle))
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val apiUrl = source.baseUrl.ifBlank { DEFAULT_API_URL }
        val encodedPage = URLEncoder.encode(chapterUrl.trim(), "UTF-8")
        val url = "$apiUrl?action=parse&page=$encodedPage&prop=text&variant=zh-cn&format=json"
        val resp = SourceHttpClient.getText(url, headers = API_HEADERS)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("维基文库加载失败 HTTP ${resp.code}")
        }
        val html = extractParsedHtml(resp.bodyText)
        val cleaned = cleanWikisourceHtml(html)
        if (cleaned.isBlank()) {
            throw IllegalStateException("该章节暂无正文内容")
        }
        return cleaned
    }

    internal fun parseSubpagesToc(jsonText: String, rootTitle: String): List<OnlineChapterItem> {
        val root = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull()
            ?: return emptyList()
        val arr = root.getAsJsonObject("query")?.getAsJsonArray("allpages") ?: return emptyList()
        val prefix = "$rootTitle/"
        val rawTitles = arr.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.get("title")?.asString?.trim()
        }.filter { it.startsWith(prefix) && it.length > prefix.length }

        // Sort naturally so 第1回..第10回..第100回 stay in order
        val sorted = rawTitles.sortedWith(compareBy { naturalSortKey(it.removePrefix(prefix)) })
        return sorted.mapIndexed { idx, fullTitle ->
            OnlineChapterItem(
                index = idx,
                title = fullTitle.removePrefix(prefix).replace("/", " · "),
                url = fullTitle
            )
        }
    }

    internal fun cleanWikisourceHtml(html: String): String {
        if (html.isBlank()) return ""
        val doc = Jsoup.parseBodyFragment(html)
        // Remove MediaWiki navigation headers, footers, edit links, tables, references, scripts
        doc.select(
            "table.ws-header, .ws-header, .ws-noexport, .noprint, .mw-editsection, " +
                ".navbox, .licenseContainer, .catlinks, sup.reference, script, style, .toc"
        ).remove()

        val paragraphs = mutableListOf<String>()
        val blocks = doc.select("p, dd, li, h2, h3, h4, div.poem")
        if (blocks.isNotEmpty()) {
            for (el in blocks) {
                val t = el.text().trim()
                if (t.length >= 2 && !t.startsWith("姊妹计划") && !t.startsWith("本作品")) {
                    if (paragraphs.lastOrNull() != t) {
                        paragraphs.add(t)
                    }
                }
            }
        }
        if (paragraphs.isEmpty()) {
            val fallback = doc.body().text().trim()
            if (fallback.isNotBlank()) return fallback
        }
        return paragraphs.joinToString("\n\n")
    }

    private fun extractLinkedChaptersFromHtml(html: String, rootTitle: String): List<OnlineChapterItem> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parseBodyFragment(html)
        doc.select("table.ws-header, .ws-header, .ws-noexport, .noprint, .navbox, .licenseContainer").remove()
        val chapters = mutableListOf<OnlineChapterItem>()
        val seen = HashSet<String>()
        for (a in doc.select("a[href^=/wiki/]")) {
            val href = a.attr("href")
            if (href.contains(':')) continue // skip Author:, Category:, Help:, etc.
            val titleAttr = a.attr("title").trim()
            val label = a.text().trim()
            if (titleAttr.isBlank() || label.isBlank() || titleAttr == rootTitle) continue
            if (seen.add(titleAttr)) {
                chapters.add(OnlineChapterItem(index = chapters.size, title = label, url = titleAttr))
            }
            if (chapters.size >= 150) break
        }
        return chapters
    }

    private fun extractParsedHtml(jsonText: String): String {
        val root = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull() ?: return ""
        return root.getAsJsonObject("parse")
            ?.getAsJsonObject("text")
            ?.get("*")?.asString.orEmpty()
    }

    private fun extractAuthorFromSnippet(snippet: String): String {
        val m = Regex("""作者[：:]\s*([^\s　，。；;、()（）]{1,16})""").find(snippet)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { "中文维基文库" }
    }

    private fun naturalSortKey(input: String): String {
        return Regex("""\d+""").replace(input) { it.value.padStart(6, '0') }
    }
}
