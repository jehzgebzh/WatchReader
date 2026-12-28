package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Built-in provider for public free chapters on Zongheng (zongheng.com).
 * Strictly respects paywalls: stops collecting TOC immediately upon reaching the first VIP chapter
 * (`li.vip`), and throws [PaywallStopException] if any chapter hits a subscription/VIP wall.
 */
class ZonghengFreeProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.ZONGHENG_FREE

    companion object {
        const val DEFAULT_BASE_URL = "https://search.zongheng.com"
        private const val SEARCH_API = "https://search.zongheng.com/search/book"
        private const val TOC_BASE = "https://book.zongheng.com/showchapter"
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val clean = keyword.trim()
        if (clean.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val resp = SourceHttpClient.getText("$SEARCH_API?keyword=$encoded&pageNo=1&pageNum=16")
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("纵横搜索失败 HTTP ${resp.code}")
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
        val list = root.getAsJsonObject("data")
            ?.getAsJsonObject("datas")
            ?.getAsJsonArray("list")
            ?: return emptyList()

        val results = mutableListOf<OnlineBookResult>()
        for (el in list) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val bookId = obj.get("bookId")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val rawName = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val title = Jsoup.parse(rawName).text().trim()
            if (bookId.isBlank() || title.isBlank()) continue

            val author = obj.get("authorName")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                .ifBlank { "纵横作者" }
            val cate = obj.get("catePName")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val desc = Jsoup.parse(obj.get("description")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
                .text().trim()
            val tocUrl = "$TOC_BASE/$bookId.html"

            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.ZONGHENG_FREE,
                title = title,
                author = author,
                bookUrl = tocUrl,
                tocUrl = tocUrl,
                intro = (if (cate.isNotBlank()) "[$cate] " else "") + desc.take(200),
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
            throw IllegalStateException("获取纵横目录失败 HTTP ${resp.code}")
        }
        return parseFreeTocHtml(resp.bodyText, resp.finalUrl)
    }

    /**
     * Parses only free public chapters and stops immediately at the first VIP paywall chapter.
     */
    internal fun parseFreeTocHtml(html: String, baseUrl: String): List<OnlineChapterItem> {
        val doc = Jsoup.parse(html, baseUrl)
        val chapters = mutableListOf<OnlineChapterItem>()
        for (li in doc.select("li.col-4")) {
            val classes = li.classNames().map { it.lowercase() }
            if ("vip" in classes) {
                // Hit paywall boundary: stop immediately and never include VIP chapters
                break
            }
            val a = li.selectFirst("a[href]") ?: continue
            val chTitle = a.text().trim()
            val chUrl = LegadoRuleEvaluator.resolveUrl(baseUrl, a.attr("href"))
            if (chUrl.contains("/vip/", ignoreCase = true)) {
                break
            }
            if (chTitle.isNotBlank() && chUrl.isNotBlank()) {
                chapters.add(OnlineChapterItem(index = chapters.size, title = chTitle, url = chUrl))
            }
        }
        return chapters
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val resp = SourceHttpClient.getText(chapterUrl)
        PaywallDetector.detectReason(resp.code, resp.finalUrl, "")?.let { throw PaywallStopException(it) }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节加载失败 HTTP ${resp.code}")
        }
        val doc = Jsoup.parse(resp.bodyText, resp.finalUrl)
        if (doc.selectFirst(".vip-chapter, .order-box, .sub-box") != null) {
            throw PaywallStopException("已到达纵横 VIP 付费墙，已自动停止；请前往官网正版订阅")
        }
        val contentEl = doc.selectFirst("div.content")
        val paragraphs = contentEl?.select("p")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val bodyText = if (paragraphs.isNotEmpty()) {
            paragraphs.joinToString("\n\n")
        } else {
            contentEl?.text()?.trim().orEmpty()
        }
        PaywallDetector.detectReason(resp.code, resp.finalUrl, bodyText)?.let {
            throw PaywallStopException(it)
        }
        if (bodyText.isBlank()) {
            throw PaywallStopException("本章无公开免费正文（可能为付费章节），已自动停止")
        }
        return bodyText
    }
}
