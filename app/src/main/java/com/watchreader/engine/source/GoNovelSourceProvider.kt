package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URI
import java.net.URLEncoder

/**
 * Pure-HTTP ports of the first go-novel-dl source batch.
 *
 * Each adapter keeps go-novel-dl's site key, so a WatchReader source can be traced
 * back to the upstream registry. Network access continues to go through
 * [SourceHttpClient]; no WebView and no JavaScript engine are required.
 */
class GoNovelSourceProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.GO_NOVEL

    companion object {
        private const val MAX_SEARCH_RESULTS = 20
        private const val MAX_TOC_PAGES = 80
        private const val MAX_CHAPTER_PAGES = 30
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        val key = siteKey(source)
        val base = source.baseUrl.trimEnd('/')
        val hits = when (key) {
            "biquge345" -> searchBiquge345(source, base, clean, filterMode)
            "biquge5", "fsshu" -> searchBiqugePaged(source, base, clean)
            "aaatxt" -> searchAaatxt(source, base, clean)
            "linovel" -> searchLinovel(source, base, clean)
            "shuhaige" -> searchShuhaige(source, base, clean)
            else -> emptyList()
        }
        return hits.filter {
            SearchResultFilter.matchesFilter(
                title = it.title,
                author = it.author,
                keyword = clean,
                mode = filterMode,
                serverFiltered = true
            )
        }.take(MAX_SEARCH_RESULTS)
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val target = tocUrl.ifBlank { bookUrl }.trim()
        if (target.isEmpty()) return emptyList()
        return when (siteKey(source)) {
            "biquge345" -> fetchBiquge345Toc(target)
            "biquge5", "fsshu" -> fetchBiqugePagedToc(target)
            "aaatxt" -> fetchAaatxtToc(target)
            "linovel" -> fetchLinovelToc(target)
            "shuhaige" -> fetchShuhaigeToc(target)
            else -> emptyList()
        }
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val key = siteKey(source)
        val text = when (key) {
            "biquge345" -> fetchBiquge345Content(chapterUrl)
            "biquge5", "fsshu" -> fetchBiqugePagedContent(chapterUrl)
            "aaatxt" -> fetchAaatxtContent(chapterUrl)
            "linovel" -> fetchLinovelContent(chapterUrl)
            "shuhaige" -> fetchShuhaigeContent(chapterUrl)
            else -> ""
        }
        if (text.isBlank()) throw IllegalStateException("章节正文为空")
        PaywallDetector.detectReason(200, chapterUrl, text)?.let { throw PaywallStopException(it) }
        return text
    }

    // ---------------------------------------------------------------------
    // 笔趣阁·345
    // ---------------------------------------------------------------------

    private fun searchBiquge345(
        source: BookSourceEntity,
        base: String,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val types = if (filterMode == SearchFilterMode.AUTHOR) {
            listOf("author")
        } else {
            listOf("articlename", "author")
        }
        for (type in types) {
            val form = "type=${URLEncoder.encode(type, "UTF-8")}" +
                "&s=${URLEncoder.encode(keyword, "UTF-8")}&submit="
            val resp = SourceHttpClient.postText(
                url = "$base/s.php",
                body = form,
                contentType = "application/x-www-form-urlencoded; charset=UTF-8",
                headers = mapOf("Referer" to "$base/")
            )
            if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
                throw IllegalStateException("笔趣阁345搜索失败 HTTP ${resp.code}")
            }
            val hits = parseBiquge345Search(resp.bodyText, resp.finalUrl, source)
            if (hits.isNotEmpty() || type == types.last()) return hits
        }
        return emptyList()
    }

    internal fun parseBiquge345Search(
        html: String,
        baseUrl: String,
        source: BookSourceEntity
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        return doc.select("ul.search > li").mapNotNull { li ->
            if (li.hasClass("fen")) return@mapNotNull null
            val link = li.selectFirst("span.name a[href]") ?: return@mapNotNull null
            val url = absoluteUrl(link, baseUrl)
            if (url.isBlank() || !seen.add(url)) return@mapNotNull null
            val title = cleanInline(link.text())
            if (title.isBlank()) return@mapNotNull null
            OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.GO_NOVEL,
                title = title,
                author = cleanInline(li.selectFirst("span.zuo a, span.zuo")?.text().orEmpty())
                    .ifBlank { "未知作者" },
                bookUrl = url,
                lastChapter = cleanInline(li.selectFirst("span.jie a, span.jie")?.text().orEmpty())
            )
        }
    }

    private fun fetchBiquge345Toc(bookUrl: String): List<OnlineChapterItem> {
        val resp = requestText(bookUrl, mapOf("Referer" to originOf(bookUrl) + "/"))
        return parseBiquge345Toc(resp.bodyText, resp.finalUrl)
    }

    internal fun parseBiquge345Toc(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val bookId = Regex("""/book/(\d+)/?""").find(baseUrl)?.groupValues?.getOrNull(1).orEmpty()
        val seen = HashSet<String>()
        val chapters = mutableListOf<OnlineChapterItem>()
        val links = doc.select(".info a[href]").ifEmpty { doc.select("a[href*=/chapter/]") }
        for (a in links) {
            val path = pathOf(a.absUrl("href").ifBlank { a.attr("href") })
            val match = Regex("""/chapter/(\d+)/(\d+)\.html""").find(path) ?: continue
            if (bookId.isNotBlank() && match.groupValues[1] != bookId) continue
            val url = absoluteUrl(a, baseUrl)
            val title = cleanInline(a.text()).ifBlank { a.attr("title").trim() }
            if (url.isNotBlank() && title.isNotBlank() && seen.add(url)) {
                chapters.add(OnlineChapterItem(chapters.size, title, url))
            }
        }
        return chapters
    }

    private fun fetchBiquge345Content(chapterUrl: String): String {
        val resp = requestText(chapterUrl, mapOf("Referer" to originOf(chapterUrl) + "/"))
        return parseBiquge345Content(resp.bodyText, resp.finalUrl)
    }

    internal fun parseBiquge345Content(html: String, baseUrl: String): String {
        val doc = Jsoup.parse(html, baseUrl)
        val container = doc.selectFirst("#txt") ?: doc.selectFirst("div.txt") ?: return ""
        val lines = blockLines(container).map { line ->
            line.replace("（本章未完，请点击下一页继续阅读）", "")
                .replace("(本章未完，请点击下一页继续阅读)", "")
                .trim()
        }.filterNot { line ->
            line.isEmpty() ||
                (line.length < 120 && (
                    line.contains("xbiquge345.com", true) ||
                        line.contains("biquge345.com", true) ||
                        line.contains("笔趣阁", true) ||
                        line.startsWith("一秒记住")
                    ))
        }
        return lines.joinToString("\n")
    }

    // ---------------------------------------------------------------------
    // 笔趣阁分页模板（biquge5 / fsshu）
    // ---------------------------------------------------------------------

    private fun searchBiqugePaged(
        source: BookSourceEntity,
        base: String,
        keyword: String
    ): List<OnlineBookResult> {
        val url = "$base/search.php?q=${URLEncoder.encode(keyword, "UTF-8")}"
        val resp = requestText(url, mapOf("Referer" to "$base/"))
        return parseBiqugePagedSearch(resp.bodyText, resp.finalUrl, source)
    }

    internal fun parseBiqugePagedSearch(
        html: String,
        baseUrl: String,
        source: BookSourceEntity
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        val result = mutableListOf<OnlineBookResult>()
        for (row in doc.select("dl")) {
            if (row.selectFirst("dt") == null) continue
            val link = row.selectFirst("h3 a[href]") ?: continue
            val url = absoluteUrl(link, baseUrl)
            if (url.isBlank() || !seen.add(url)) continue
            val title = cleanInline(link.text()).replace(Regex("""^\[[^\]]{1,16}]\s*"""), "").trim()
            if (title.isBlank()) continue
            val fields = row.select("dd.book_other")
            val authorField = fields.firstOrNull { cleanInline(it.text()).startsWith("作者：") }
            val author = cleanInline(
                authorField?.selectFirst("span")?.text() ?: authorField?.text().orEmpty()
            ).removePrefix("作者：").removePrefix("作者:").trim().ifBlank { "未知作者" }
            val latestField = fields.firstOrNull { cleanInline(it.text()).startsWith("最新章节：") }
            val latest = cleanInline(
                latestField?.selectFirst("a")?.text() ?: latestField?.text().orEmpty()
            ).removePrefix("最新章节：").removePrefix("最新章节:").trim()
            result.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.GO_NOVEL,
                    title = title,
                    author = author,
                    bookUrl = url,
                    lastChapter = latest
                )
            )
        }
        return result
    }

    private fun fetchBiqugePagedToc(bookUrl: String): List<OnlineChapterItem> {
        val first = requestText(bookUrl, mapOf("Referer" to originOf(bookUrl) + "/"))
        val base = bookUrl.substringBefore("#").trimEnd('/')
        val maxPage = if (bookUrl.contains("fsshu.com", ignoreCase = true)) {
            // fsshu's first page only advertises the next page, not the final index.
            // Probe in order until an index page is empty, as the upstream adapter does.
            if (first.bodyText.contains("book_list2") && first.bodyText.contains("index_")) 50 else 1
        } else {
            Regex("""index_(\d+)\.html""")
                .findAll(first.bodyText)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull()
                ?.coerceIn(1, MAX_TOC_PAGES)
                ?: 1
        }
        val chapters = mutableListOf<OnlineChapterItem>()
        val seen = HashSet<String>()
        for (page in 1..maxPage) {
            val resp = if (page == 1) {
                first
            } else {
                val pageUrl = "$base/index_$page.html"
                // Some templates link a few trailing pages that no longer exist.
                // Keep the chapters already collected instead of failing the whole TOC.
                runCatching { requestText(pageUrl, mapOf("Referer" to base + "/")) }.getOrNull()
                    ?: break
            }
            val items = parseBiqugePagedTocPage(resp.bodyText, resp.finalUrl)
            if (page > 1 && items.isEmpty()) break
            for (item in items) {
                if (seen.add(item.url)) {
                    chapters.add(OnlineChapterItem(chapters.size, item.title, item.url))
                }
            }
        }
        return chapters
    }

    internal fun parseBiqugePagedTocPage(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        return doc.select(".book_list2 a[href]").mapNotNull { a ->
            val url = absoluteUrl(a, baseUrl)
            val title = cleanInline(a.text())
            if (url.isBlank() || title.isBlank() || !seen.add(url)) return@mapNotNull null
            OnlineChapterItem(0, title, url)
        }
    }

    private fun fetchBiqugePagedContent(chapterUrl: String): String {
        val match = Regex("""^(.*?)(?:_\d+)?\.html(?:[?#].*)?$""").find(chapterUrl)
        val stem = match?.groupValues?.getOrNull(1) ?: chapterUrl.substringBeforeLast('.')
        val pages = mutableListOf<String>()
        val referer = originOf(chapterUrl) + "/"
        for (page in 1..MAX_CHAPTER_PAGES) {
            val url = if (page == 1) "$stem.html" else "${stem}_$page.html"
            val resp = requestText(url, mapOf("Referer" to referer))
            pages.add(resp.bodyText)
            if (page == MAX_CHAPTER_PAGES || !resp.bodyText.contains("_${page + 1}.html")) break
        }
        return parseBiqugePagedContent(pages)
    }

    internal fun parseBiqugePagedContent(htmlPages: List<String>): String {
        val paragraphs = mutableListOf<String>()
        for (raw in htmlPages) {
            val doc = Jsoup.parse(raw)
            var containers: List<Element> = doc.select("article")
            if (containers.isEmpty()) {
                val fallback = doc.selectFirst(
                    "div#content, div#chaptercontent, div#booktxt, div.content, div.showtxt"
                )
                if (fallback != null) containers = listOf(fallback)
            }
            for (container in containers) {
                for (rawLine in blockLines(container)) {
                    val line = rawLine
                        .replace("（本章未完，请点击下一页继续阅读）", "")
                        .replace("(本章未完，请点击下一页继续阅读)", "")
                        .trim()
                    if (line.isBlank()) continue
                    if (isBiqugeNoise(line)) continue
                    paragraphs.add(line)
                }
            }
        }
        return paragraphs.joinToString("\n")
    }

    private fun isBiqugeNoise(line: String): Boolean {
        if (line.length > 140 || line.contains("http", true)) return false
        return line.contains("biquge5.com", true) ||
            line.contains("fsshu.com", true) ||
            line.contains("笔趣阁", true) ||
            line.startsWith("一秒记住") ||
            line.startsWith("最新网址") ||
            line.startsWith("本章未完")
    }

    // ---------------------------------------------------------------------
    // 3A电子书（页面在 2026 年改版，选择器按当前线上模板实现）
    // ---------------------------------------------------------------------

    private fun searchAaatxt(
        source: BookSourceEntity,
        base: String,
        keyword: String
    ): List<OnlineBookResult> {
        val encodedKeyword = URLEncoder.encode(keyword, "GBK")
        val encodedSubmit = URLEncoder.encode("搜 索", "GBK")
        val url = "$base/search.php?keyword=$encodedKeyword&submit=$encodedSubmit"
        val resp = requestText(url, mapOf("Referer" to "$base/"))
        return parseAaatxtSearch(resp.bodyText, resp.finalUrl, source)
    }

    internal fun parseAaatxtSearch(
        html: String,
        baseUrl: String,
        source: BookSourceEntity
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        val results = mutableListOf<OnlineBookResult>()
        for (row in doc.select("div.sortlist ul.listtxt")) {
            val link = row.selectFirst("li.bookname a[href]") ?: continue
            val url = absoluteUrl(link, baseUrl)
            if (url.isBlank() || !seen.add(url)) continue
            val title = cleanInline(link.text())
            if (title.isBlank()) continue
            val details = cleanInline(row.nextElementSibling()?.takeIf { it.tagName() == "details" }?.text().orEmpty())
                .removePrefix("简介：")
            // The mobile template concatenates "作者：作者名" directly with the intro
            // (for example "作者：刘慈欣1.疯狂年代"). Only accept the match when a
            // clear boundary follows, otherwise show 未知作者 rather than a wrong name.
            val authorMatch = Regex(
                """作者[：:]\s*([\u4e00-\u9fffA-Za-z·•._-]{2,24}?)(?=\s|[0-9]|[，,。；;：:（(]|$)"""
            ).find(details)
            val author = authorMatch?.groupValues?.getOrNull(1).orEmpty().ifBlank { "未知作者" }
            val intro = if (authorMatch != null) {
                details.substring(authorMatch.range.last + 1).trim().take(240)
            } else {
                details.take(240)
            }
            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.GO_NOVEL,
                    title = title,
                    author = author,
                    bookUrl = url,
                    intro = intro
                )
            )
        }
        return results
    }

    private fun fetchAaatxtToc(bookUrl: String): List<OnlineChapterItem> {
        val resp = requestText(bookUrl, mapOf("Referer" to originOf(bookUrl) + "/"))
        return parseAaatxtToc(resp.bodyText, resp.finalUrl)
    }

    internal fun parseAaatxtToc(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val links = doc.select("div.booklist a[href]").ifEmpty { doc.select("#ml a[href]") }
        val seen = HashSet<String>()
        val chapters = mutableListOf<OnlineChapterItem>()
        for (a in links) {
            val url = absoluteUrl(a, baseUrl)
            if (!Regex("""/yuedu/\d+_\d+\.html""").containsMatchIn(pathOf(url))) continue
            val title = cleanInline(a.text())
            if (url.isNotBlank() && title.isNotBlank() && seen.add(url)) {
                chapters.add(OnlineChapterItem(chapters.size, title, url))
            }
        }
        return chapters
    }

    private fun fetchAaatxtContent(chapterUrl: String): String {
        val resp = requestText(chapterUrl, mapOf("Referer" to originOf(chapterUrl) + "/"))
        return parseAaatxtContent(resp.bodyText, resp.finalUrl)
    }

    internal fun parseAaatxtContent(html: String, baseUrl: String): String {
        val doc = Jsoup.parse(html, baseUrl)
        val container = doc.selectFirst("#content article")
            ?: doc.selectFirst("div.chapter")
            ?: doc.selectFirst("#content")
            ?: return ""
        val noise = listOf(
            "按键盘上方向键", "未阅读完", "加入书签", "已便下次继续阅读",
            "更多原创手机电子书", "免费TXT小说下载", "声明：本书由", "仅供交流学习使用"
        )
        return blockLines(container)
            .filterNot { line -> noise.any { line.contains(it) } }
            .joinToString("\n")
    }

    // ---------------------------------------------------------------------
    // 轻之文库（在线页面比上游当前适配器多了一层新版目录结构）
    // ---------------------------------------------------------------------

    private fun searchLinovel(
        source: BookSourceEntity,
        base: String,
        keyword: String
    ): List<OnlineBookResult> {
        val url = "$base/search/?kw=${URLEncoder.encode(keyword, "UTF-8")}"
        val resp = requestText(url)
        return parseLinovelSearch(resp.bodyText, resp.finalUrl, source)
    }

    internal fun parseLinovelSearch(
        html: String,
        baseUrl: String,
        source: BookSourceEntity
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        return doc.select("a.search-book[href]").mapNotNull { a ->
            val url = absoluteUrl(a, baseUrl)
            if (url.isBlank() || !seen.add(url)) return@mapNotNull null
            val title = cleanInline(
                a.selectFirst(".book-title")?.text() ?: a.selectFirst(".book-name")?.text().orEmpty()
            )
            if (title.isBlank()) return@mapNotNull null
            val author = cleanInline(
                a.selectFirst(".author")?.text() ?: a.selectFirst(".book-extra")?.text().orEmpty()
            ).replace(Regex("""\s*[/丨]\s*著\s*$"""), "").trim().ifBlank { "未知作者" }
            OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.GO_NOVEL,
                title = title,
                author = author,
                bookUrl = url,
                intro = cleanInline(a.selectFirst(".intro")?.text().orEmpty()).take(240)
            )
        }
    }

    private fun fetchLinovelToc(bookUrl: String): List<OnlineChapterItem> {
        val resp = requestText(bookUrl)
        return parseLinovelToc(resp.bodyText, resp.finalUrl)
    }

    internal fun parseLinovelToc(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val volumes = doc.select("div.catalog-list div.volume-wrp")
        val links = if (volumes.isNotEmpty()) {
            volumes.flatMap { it.select("ul.chapter-list a[href]") }
        } else {
            doc.select("div.catalog-list ul.chapter-list a[href]").ifEmpty {
                doc.select("ul.chapter-list a[href]")
            }
        }
        val seen = HashSet<String>()
        val chapters = mutableListOf<OnlineChapterItem>()
        for (a in links) {
            val url = absoluteUrl(a, baseUrl)
            if (!Regex("""/book/\d+/\d+\.html""").containsMatchIn(pathOf(url))) continue
            val title = cleanInline(a.text())
            if (title.isNotBlank() && seen.add(url)) {
                chapters.add(OnlineChapterItem(chapters.size, title, url))
            }
        }
        return chapters
    }

    private fun fetchLinovelContent(chapterUrl: String): String {
        val resp = requestText(chapterUrl)
        return parseLinovelContent(resp.bodyText, resp.finalUrl)
    }

    internal fun parseLinovelContent(html: String, baseUrl: String): String {
        val doc = Jsoup.parse(html, baseUrl)
        val body = doc.selectFirst("article.readerArticle")
            ?: doc.selectFirst("div.article-text")
            ?: doc.selectFirst("article")
            ?: return ""
        val paragraphs = body.select("p").map { cleanInline(it.text()) }.filter { it.isNotEmpty() }
        val text = if (paragraphs.isNotEmpty()) paragraphs.joinToString("\n") else blockLines(body).joinToString("\n")
        return text.lines().filter { it.isNotBlank() }.joinToString("\n")
    }

    // ---------------------------------------------------------------------
    // 书海阁
    // ---------------------------------------------------------------------

    private fun searchShuhaige(
        source: BookSourceEntity,
        base: String,
        keyword: String
    ): List<OnlineBookResult> {
        val form = "searchtype=all&searchkey=${URLEncoder.encode(keyword, "UTF-8")}"
        val now = System.currentTimeMillis() / 1000
        val headers = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Referer" to "$base/",
            "Origin" to base,
            "Cookie" to "Hm_lpvt_3094b20ed277f38e8f9ac2b2b29d6263=$now; Hm_lpvt_c3da01855456ad902664af23cc3254cb=$now"
        )
        val resp = SourceHttpClient.postText(
            url = "$base/search.html",
            body = form,
            contentType = "application/x-www-form-urlencoded; charset=UTF-8",
            headers = headers
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("书海阁搜索失败 HTTP ${resp.code}")
        }
        return parseShuhaigeSearch(resp.bodyText, resp.finalUrl, source)
    }

    internal fun parseShuhaigeSearch(
        html: String,
        baseUrl: String,
        source: BookSourceEntity
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val seen = HashSet<String>()
        val results = mutableListOf<OnlineBookResult>()
        for (row in doc.select("#sitembox dl")) {
            val link = row.selectFirst("h3 a[href]") ?: row.selectFirst("dt a[href]") ?: continue
            val url = absoluteUrl(link, baseUrl)
            if (!Regex("""^/\d+/?$""").matches(pathOf(url)) || !seen.add(url)) continue
            val title = cleanInline(link.text()).ifBlank {
                cleanInline(row.selectFirst("img[alt]")?.attr("alt").orEmpty())
            }
            if (title.isBlank()) continue
            val author = cleanInline(
                row.selectFirst(".book_other span")?.text()
                    ?: row.selectFirst("span.book_other")?.text().orEmpty()
            ).ifBlank { "未知作者" }
            val latest = cleanInline(
                row.selectFirst("a.book_other")?.text()
                    ?: row.selectFirst(".book_other a")?.text().orEmpty()
            )
            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.GO_NOVEL,
                    title = title,
                    author = author,
                    bookUrl = url,
                    lastChapter = latest
                )
            )
        }
        return results
    }

    private fun fetchShuhaigeToc(bookUrl: String): List<OnlineChapterItem> {
        val resp = requestText(bookUrl, mapOf("Referer" to originOf(bookUrl) + "/", "User-Agent" to DESKTOP_UA))
        return parseShuhaigeToc(resp.bodyText, resp.finalUrl)
    }

    internal fun parseShuhaigeToc(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val links = doc.select("#list dd a[href]").ifEmpty { doc.select("#list a[href]") }
        val expectedBookId = Regex("""^/(\d+)/?$""").find(pathOf(baseUrl))?.groupValues?.getOrNull(1).orEmpty()
        val seen = HashSet<String>()
        val chapters = mutableListOf<OnlineChapterItem>()
        for (a in links) {
            val url = absoluteUrl(a, baseUrl)
            val match = Regex("""^/(\d+)/\d+(?:_\d+)?\.html$""").find(pathOf(url)) ?: continue
            if (expectedBookId.isNotBlank() && match.groupValues[1] != expectedBookId) continue
            val title = cleanInline(a.text())
            if (title.isNotBlank() && seen.add(url)) {
                chapters.add(OnlineChapterItem(chapters.size, title, url))
            }
        }
        return chapters
    }

    private fun fetchShuhaigeContent(chapterUrl: String): String {
        val match = Regex("""^(.*?)(?:_\d+)?\.html(?:[?#].*)?$""").find(chapterUrl)
        val stem = match?.groupValues?.getOrNull(1) ?: chapterUrl.substringBeforeLast('.')
        val pages = mutableListOf<String>()
        val headers = mapOf("Referer" to originOf(chapterUrl) + "/", "User-Agent" to DESKTOP_UA)
        for (page in 1..MAX_CHAPTER_PAGES) {
            val url = if (page == 1) "$stem.html" else "${stem}_$page.html"
            val resp = requestText(url, headers)
            pages.add(resp.bodyText)
            if (page == MAX_CHAPTER_PAGES || !resp.bodyText.contains("_${page + 1}.html")) break
        }
        return parseShuhaigeContent(pages)
    }

    internal fun parseShuhaigeContent(htmlPages: List<String>): String {
        val paragraphs = mutableListOf<String>()
        for (raw in htmlPages) {
            val doc = Jsoup.parse(raw)
            val content = doc.selectFirst("#content") ?: continue
            for (line in blockLines(content)) {
                val cleaned = line.trim().removeSuffix("(本章完)").removeSuffix("（本章完）").trim()
                if (cleaned.isBlank()) continue
                if (cleaned.length < 120 && (
                        cleaned.contains("shuhaige.net", true) ||
                            cleaned.contains("书海阁", true) ||
                            cleaned.contains("点击下一页") ||
                            cleaned.contains("最新网址")
                        )
                ) continue
                paragraphs.add(cleaned)
            }
        }
        return paragraphs.joinToString("\n")
    }

    // ---------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------

    private fun siteKey(source: BookSourceEntity): String {
        val configured = runCatching {
            JsonParser.parseString(source.configJson).asJsonObject.get("siteKey")?.asString.orEmpty()
        }.getOrDefault("").trim().lowercase()
        if (configured.isNotBlank()) return configured
        return GoNovelSourceCatalog.entries.firstOrNull {
            source.baseUrl.startsWith(it.baseUrl, ignoreCase = true)
        }?.key.orEmpty()
    }

    private fun requestText(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): HttpTextResponse {
        var resp = SourceHttpClient.getText(url = url, headers = headers, timeoutSeconds = 30)
        if (resp.code == 429 || resp.code in 500..599) {
            Thread.sleep(250)
            resp = SourceHttpClient.getText(url = url, headers = headers, timeoutSeconds = 30)
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("请求失败 HTTP ${resp.code}")
        }
        return resp
    }

    private fun absoluteUrl(a: Element, baseUrl: String): String {
        return a.absUrl("href").ifBlank {
            LegadoRuleEvaluator.resolveUrl(baseUrl, a.attr("href").trim())
        }.trim()
    }

    private fun originOf(url: String): String {
        return runCatching {
            val uri = URI(url)
            "${uri.scheme}://${uri.rawAuthority}"
        }.getOrDefault(url.substringBefore("/", url))
    }

    private fun pathOf(url: String): String {
        return runCatching { URI(url).path.orEmpty() }.getOrDefault(url.substringBefore('?').substringBefore('#'))
    }

    private fun blockLines(container: Element): List<String> {
        val clone = container.clone()
        clone.select("script, style, noscript").remove()
        val raw = StringBuilder()
        val blockTags = setOf(
            "p", "div", "section", "article", "li", "ul", "ol", "dl", "dd", "dt",
            "blockquote", "h1", "h2", "h3", "h4", "h5", "h6"
        )
        fun boundary() {
            if (raw.isNotEmpty() && raw[raw.length - 1] != '\n') raw.append('\n')
        }
        fun walk(node: Node) {
            when (node) {
                is TextNode -> raw.append(node.wholeText)
                is Element -> {
                    val tag = node.tagName().lowercase()
                    if (tag == "br") {
                        raw.append('\n')
                    } else {
                        val isBlock = tag in blockTags
                        if (isBlock) boundary()
                        for (child in node.childNodes()) walk(child)
                        if (isBlock) boundary()
                    }
                }
            }
        }
        for (child in clone.childNodes()) walk(child)
        return raw.toString()
            .replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .split('\n')
            .map { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun cleanInline(raw: String): String {
        return raw.replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
