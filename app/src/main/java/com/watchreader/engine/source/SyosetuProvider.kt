package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Official public Syosetu ("Shosetsuka ni Narou") open Novel API provider
 * (`https://api.syosetu.com/novelapi/api/`). No API key required; covers free Japanese web novels.
 */
class SyosetuProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.SYOSETU

    companion object {
        const val DEFAULT_API_URL = "https://api.syosetu.com/novelapi/api/"
        private const val NCODE_BASE = "https://ncode.syosetu.com"
        private val HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Accept" to "application/json,text/html"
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
        val scopeFlags = when (filterMode) {
            SearchFilterMode.TITLE -> "&title=1"
            SearchFilterMode.AUTHOR -> "&wname=1"
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT -> "&title=1&ex=1&keyword=1&wname=1"
        }
        val apiBase = source.baseUrl.ifBlank { DEFAULT_API_URL }
        val url = "$apiBase?out=json&lim=15&of=t-n-w-s-ga$scopeFlags&word=$encoded"

        val resp = SourceHttpClient.getText(url, headers = HEADERS)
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
        val arr = runCatching { JsonParser.parseString(jsonText.trim()).asJsonArray }.getOrNull()
            ?: return emptyList()
        val results = mutableListOf<OnlineBookResult>()

        // Index 0 in Syosetu API is {"allcount": N}; book entries start from index 1
        for (i in 1 until arr.size()) {
            val obj = arr[i].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val ncode = obj.get("ncode")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase().orEmpty()
            if (title.isBlank() || ncode.isBlank()) continue

            val writer = obj.get("writer")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                .ifBlank { "Syosetu" }
            if (filterMode == SearchFilterMode.AUTHOR && keyword.isNotBlank() &&
                !SearchResultFilter.matchesAuthorExact(writer, keyword)
            ) {
                continue
            }
            val story = obj.get("story")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val episodes = obj.get("general_all_no")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0

            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.SYOSETU,
                    title = title,
                    author = writer,
                    bookUrl = "$NCODE_BASE/$ncode/",
                    intro = story.take(220),
                    lastChapter = if (episodes > 1) "全 $episodes 话 · 日文" else "短篇 · 日文"
                )
            )
        }
        return results
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val target = tocUrl.ifBlank { bookUrl }
        val resp = SourceHttpClient.getText(target, headers = HEADERS)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("获取 Syosetu 目录失败 HTTP ${resp.code}")
        }
        val doc = Jsoup.parse(resp.bodyText, resp.finalUrl)
        val links = doc.select("a.p-eplist__subtitle, dl.novel_sublist2 dd.subtitle a")
        if (links.isEmpty()) {
            // Short story: content sits directly on bookUrl
            val pageTitle = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { "全文" }
            return listOf(OnlineChapterItem(index = 0, title = pageTitle, url = resp.finalUrl))
        }
        return links.mapIndexedNotNull { idx, a ->
            val chTitle = a.text().trim()
            val chUrl = LegadoRuleEvaluator.resolveUrl(resp.finalUrl, a.attr("href"))
            if (chTitle.isBlank() || chUrl.isBlank()) null
            else OnlineChapterItem(index = idx, title = chTitle, url = chUrl)
        }
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val resp = SourceHttpClient.getText(chapterUrl, headers = HEADERS)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("加载 Syosetu 章节失败 HTTP ${resp.code}")
        }
        val doc = Jsoup.parse(resp.bodyText, resp.finalUrl)
        val container = doc.selectFirst(".p-novel__text, #novel_honbun")
            ?: throw IllegalStateException("未能解析章节正文")
        val paragraphs = container.select("p").map { it.text().trim() }.filter { it.isNotEmpty() }
        return if (paragraphs.isNotEmpty()) {
            paragraphs.joinToString("\n\n")
        } else {
            container.text().trim()
        }
    }
}
