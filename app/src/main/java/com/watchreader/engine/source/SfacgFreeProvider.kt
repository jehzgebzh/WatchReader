package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Built-in provider for public free chapters on SFACG (book.sfacg.com).
 * Strictly respects paywalls: stops collecting TOC immediately upon encountering the first
 * `/vip/` chapter link, and throws [PaywallStopException] if any chapter hits a paywall.
 */
class SfacgFreeProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.SFACG_FREE

    companion object {
        const val DEFAULT_BASE_URL = "https://s.sfacg.com"
        private const val BOOK_HOST = "https://book.sfacg.com"
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val resp = SourceHttpClient.getText("$DEFAULT_BASE_URL/?Key=$encoded&S=1&SS=0")
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("SF轻小说搜索失败 HTTP ${resp.code}")
        }
        return parseSearchHtml(resp.bodyText, resp.finalUrl, source, clean, filterMode)
    }

    internal fun parseSearchHtml(
        html: String,
        baseUrl: String,
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, baseUrl)
        val results = mutableListOf<OnlineBookResult>()

        for (ul in doc.select("ul")) {
            val link = ul.selectFirst("a.orange_link2[href*=/Novel/]") ?: continue
            val title = link.text().trim()
            val novelUrl = LegadoRuleEvaluator.resolveUrl(BOOK_HOST, link.attr("href")).trimEnd('/')
            if (title.isBlank() || novelUrl.isBlank()) continue

            val fullText = ul.text()
            val authorMatch = Regex("""综合信息[：:]\s*([^/\s]{1,24})""").find(fullText)
            val author = authorMatch?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank { "SF作者" }
            val intro = fullText.substringAfter(authorMatch?.value.orEmpty(), "")
                .replace(Regex("""^\s*/\s*\d{4}/\d{1,2}/\d{1,2}\s*[\d:]*\s*"""), "")
                .trim()
                .take(200)

            val tocUrl = "$novelUrl/MainIndex/"
            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.SFACG_FREE,
                title = title,
                author = author,
                bookUrl = tocUrl,
                tocUrl = tocUrl,
                intro = intro,
                lastChapter = "仅免费公众章（遇VIP自动停止）"
            )
            if (SearchResultFilter.matchesFilter(item.title, item.author, keyword, filterMode, serverFiltered = true)) {
                results.add(item)
            }
        }
        return results.take(16)
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val target = tocUrl.ifBlank { bookUrl }
        val resp = SourceHttpClient.getText(target)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("获取 SF轻小说目录失败 HTTP ${resp.code}")
        }
        return parseFreeTocHtml(resp.bodyText, resp.finalUrl)
    }

    /**
     * Collects free public chapters (`/Novel/<id>/<vol>/<ch>/`) and stops immediately at the first `/vip/` link.
     */
    internal fun parseFreeTocHtml(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val chapters = mutableListOf<OnlineChapterItem>()
        val seen = HashSet<String>()
        val freeHrefPattern = Regex("""/Novel/\d+/\d+/\d+/?$""", RegexOption.IGNORE_CASE)

        for (a in doc.select("div.catalog-list a[href], div.story-catalog a[href], a[href]")) {
            val rawHref = a.attr("href").trim()
            if (rawHref.contains("/vip/", ignoreCase = true)) {
                // Stop immediately at first VIP paywall chapter
                if (chapters.isNotEmpty()) break else continue
            }
            if (!freeHrefPattern.containsMatchIn(rawHref)) continue
            val resolved = LegadoRuleEvaluator.resolveUrl(BOOK_HOST, rawHref)
            val title = a.attr("title").trim().ifBlank { a.text().trim() }
            if (title.isNotBlank() && seen.add(resolved)) {
                chapters.add(OnlineChapterItem(index = chapters.size, title = title, url = resolved))
            }
        }
        return chapters
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        if (chapterUrl.contains("/vip/", ignoreCase = true)) {
            throw PaywallStopException("已到达 SF轻小说 VIP 付费墙，已自动停止；请前往官网正版订阅")
        }
        val resp = SourceHttpClient.getText(chapterUrl)
        PaywallDetector.detectReason(resp.code, resp.finalUrl, "")?.let { throw PaywallStopException(it) }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节加载失败 HTTP ${resp.code}")
        }
        val doc = Jsoup.parse(resp.bodyText, resp.finalUrl)
        val bodyEl = doc.selectFirst("#ChapterBody, div.article-content")
        val paragraphs = bodyEl?.select("p")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val text = if (paragraphs.isNotEmpty()) {
            paragraphs.joinToString("\n\n")
        } else {
            bodyEl?.text()?.trim().orEmpty()
        }
        PaywallDetector.detectReason(resp.code, resp.finalUrl, text)?.let {
            throw PaywallStopException(it)
        }
        if (text.isBlank()) {
            if (bodyEl?.selectFirst("img") != null) {
                return "【本章为插图/人设图章节，手表纯文本阅读模式已略过图片，请翻至下一章】"
            }
            throw PaywallStopException("本章无公开免费正文（可能为付费章节），已自动停止")
        }
        return text
    }
}
