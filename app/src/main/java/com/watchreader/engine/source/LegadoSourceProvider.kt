package com.watchreader.engine.source

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Lightweight Legado (阅读) book source provider supporting the core rule subset:
 * GET/POST searchUrl with {{key}}/{{page}}, headers & charset, HTML CSS/shorthand & JSONPath
 * extraction for search, book info, TOC, and chapter content.
 */
class LegadoSourceProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.LEGADO

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val root = parseConfigObject(source.configJson) ?: return emptyList()
        val searchUrlSpec = root.str("searchUrl")
        if (searchUrlSpec.isBlank()) return emptyList()

        val searchRule = root.obj("ruleSearch") ?: return emptyList()
        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val response = executeTemplatedRequest(baseUrl, searchUrlSpec, keyword, page = 1)
        if (response.code !in 200..299) {
            throw IllegalStateException("HTTP ${response.code}")
        }
        if (response.bodyText.isBlank()) return emptyList()

        val listRule = searchRule.str("bookList")
        val nameRule = searchRule.str("name")
        val authorRule = searchRule.str("author")
        val bookUrlRule = searchRule.str("bookUrl")
        val lastChapterRule = searchRule.str("lastChapter")
        val introRule = searchRule.str("intro")

        val jsonRoot = LegadoRuleEvaluator.tryParseJson(response.bodyText)
        val rawResults = mutableListOf<OnlineBookResult>()

        if (jsonRoot != null) {
            val items = LegadoRuleEvaluator.selectJsonList(jsonRoot, listRule)
            for (item in items) {
                val title = LegadoRuleEvaluator.evalJsonString(item, nameRule)
                val url = LegadoRuleEvaluator.resolveUrl(
                    response.finalUrl,
                    LegadoRuleEvaluator.evalJsonString(item, bookUrlRule)
                )
                if (title.isBlank() || url.isBlank()) continue
                val author = LegadoRuleEvaluator.evalJsonString(item, authorRule).ifBlank { "未知作者" }
                rawResults.add(
                    OnlineBookResult(
                        sourceId = source.id,
                        sourceName = source.name,
                        sourceType = SourceType.LEGADO,
                        title = title,
                        author = author,
                        bookUrl = url,
                        intro = LegadoRuleEvaluator.evalJsonString(item, introRule),
                        lastChapter = LegadoRuleEvaluator.evalJsonString(item, lastChapterRule)
                    )
                )
            }
        } else {
            val doc = Jsoup.parse(response.bodyText, response.finalUrl)
            val elements = LegadoRuleEvaluator.selectHtmlElements(doc, listRule)
            for (el in elements) {
                val title = LegadoRuleEvaluator.evalHtmlString(el, nameRule)
                val url = LegadoRuleEvaluator.resolveUrl(
                    response.finalUrl,
                    LegadoRuleEvaluator.evalHtmlString(el, bookUrlRule)
                )
                if (title.isBlank() || url.isBlank()) continue
                val author = LegadoRuleEvaluator.evalHtmlString(el, authorRule).ifBlank { "未知作者" }
                rawResults.add(
                    OnlineBookResult(
                        sourceId = source.id,
                        sourceName = source.name,
                        sourceType = SourceType.LEGADO,
                        title = title,
                        author = author,
                        bookUrl = url,
                        intro = LegadoRuleEvaluator.evalHtmlString(el, introRule),
                        lastChapter = LegadoRuleEvaluator.evalHtmlString(el, lastChapterRule)
                    )
                )
            }
        }

        return rawResults
            .filter {
                SearchResultFilter.matchesFilter(
                    title = it.title,
                    author = it.author,
                    keyword = keyword,
                    mode = filterMode,
                    serverFiltered = true
                )
            }
            .take(20)
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val root = parseConfigObject(source.configJson) ?: return emptyList()
        val bookInfoRule = root.obj("ruleBookInfo")
        val tocRule = root.obj("ruleToc") ?: return emptyList()

        // Step 1: Resolve TOC URL from book detail page if ruleBookInfo.tocUrl is defined
        var resolvedTocUrl = tocUrl.ifBlank { bookUrl }
        val infoTocRule = bookInfoRule?.str("tocUrl").orEmpty()
        if (tocUrl.isBlank() && infoTocRule.isNotBlank()) {
            val infoResp = SourceHttpClient.getText(bookUrl)
            if (infoResp.code in 200..299 && infoResp.bodyText.isNotBlank()) {
                val jsonInfo = LegadoRuleEvaluator.tryParseJson(infoResp.bodyText)
                val extracted = if (jsonInfo != null) {
                    LegadoRuleEvaluator.evalJsonString(jsonInfo, infoTocRule)
                } else {
                    LegadoRuleEvaluator.evalHtmlString(
                        Jsoup.parse(infoResp.bodyText, infoResp.finalUrl),
                        infoTocRule
                    )
                }
                if (extracted.isNotBlank()) {
                    resolvedTocUrl = LegadoRuleEvaluator.resolveUrl(infoResp.finalUrl, extracted)
                }
            }
        }

        // Step 2: Fetch and parse TOC list
        val tocResp = SourceHttpClient.getText(resolvedTocUrl)
        if (tocResp.code !in 200..299 || tocResp.bodyText.isBlank()) return emptyList()

        val listRule = tocRule.str("chapterList")
        val nameRule = tocRule.str("chapterName")
        val urlRule = tocRule.str("chapterUrl")

        val chapters = mutableListOf<OnlineChapterItem>()
        val jsonToc = LegadoRuleEvaluator.tryParseJson(tocResp.bodyText)
        if (jsonToc != null) {
            val items = LegadoRuleEvaluator.selectJsonList(jsonToc, listRule)
            items.forEachIndexed { idx, item ->
                val chName = LegadoRuleEvaluator.evalJsonString(item, nameRule)
                val chUrl = LegadoRuleEvaluator.resolveUrl(
                    tocResp.finalUrl,
                    LegadoRuleEvaluator.evalJsonString(item, urlRule)
                )
                if (chName.isNotBlank() && chUrl.isNotBlank()) {
                    chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                }
            }
        } else {
            val doc = Jsoup.parse(tocResp.bodyText, tocResp.finalUrl)
            val elements = LegadoRuleEvaluator.selectHtmlElements(doc, listRule)
            for (el in elements) {
                val chName = LegadoRuleEvaluator.evalHtmlString(el, nameRule)
                val chUrl = LegadoRuleEvaluator.resolveUrl(
                    tocResp.finalUrl,
                    LegadoRuleEvaluator.evalHtmlString(el, urlRule)
                )
                if (chName.isNotBlank() && chUrl.isNotBlank()) {
                    chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                }
            }
        }
        return chapters
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val root = parseConfigObject(source.configJson) ?: return ""
        val contentRule = root.obj("ruleContent")?.str("content").orEmpty()
        if (contentRule.isBlank()) return ""

        val resp = SourceHttpClient.getText(chapterUrl)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节加载失败 HTTP ${resp.code}")
        }

        val jsonRoot = LegadoRuleEvaluator.tryParseJson(resp.bodyText)
        val rawContent = if (jsonRoot != null) {
            LegadoRuleEvaluator.evalJsonString(jsonRoot, contentRule)
        } else {
            val doc = Jsoup.parse(resp.bodyText, resp.finalUrl)
            doc.select("script, style").remove()
            val ruleToRun = if (contentRule.contains("@")) contentRule else "$contentRule@html"
            val extracted = LegadoRuleEvaluator.evalHtmlString(doc, ruleToRun)
            if (extracted.contains("<p", ignoreCase = true) || extracted.contains("<br", ignoreCase = true)) {
                htmlFragmentToParagraphs(extracted)
            } else {
                extracted
            }
        }
        return cleanChapterText(rawContent)
    }

    private fun executeTemplatedRequest(
        baseUrl: String,
        searchUrlSpec: String,
        keyword: String,
        page: Int
    ): HttpTextResponse {
        // Legado supports "url,{method:'POST',body:'...',charset:'gbk',headers:{...}}"
        val optionSplit = searchUrlSpec.indexOf(",{")
        val urlTemplate = if (optionSplit >= 0) searchUrlSpec.substring(0, optionSplit).trim() else searchUrlSpec.trim()
        val optObj = if (optionSplit >= 0) {
            runCatching {
                JsonParser.parseString(searchUrlSpec.substring(optionSplit + 1)).asJsonObject
            }.getOrNull()
        } else {
            null
        }

        val method = optObj?.str("method")?.uppercase().orEmpty().ifBlank { "GET" }
        val charsetName = optObj?.str("charset").orEmpty().ifBlank { "UTF-8" }
        val encodedKey = runCatching { URLEncoder.encode(keyword, charsetName) }.getOrDefault(keyword)

        val headers = mutableMapOf<String, String>()
        optObj?.obj("headers")?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) headers[k] = v.asString
        }

        val resolvedUrl = LegadoRuleEvaluator.resolveUrl(
            baseUrl,
            urlTemplate
                .replace("{{key}}", encodedKey)
                .replace("{{page}}", page.toString())
        )

        return if (method == "POST") {
            val rawBody = optObj?.str("body").orEmpty()
                .replace("{{key}}", encodedKey)
                .replace("{{page}}", page.toString())
            val contentType = if (rawBody.trim().startsWith("{")) {
                "application/json; charset=$charsetName"
            } else {
                "application/x-www-form-urlencoded; charset=$charsetName"
            }
            SourceHttpClient.postText(
                url = resolvedUrl,
                body = rawBody,
                contentType = contentType,
                headers = headers,
                charsetHint = charsetName
            )
        } else {
            SourceHttpClient.getText(
                url = resolvedUrl,
                headers = headers,
                charsetHint = charsetName
            )
        }
    }

    private fun htmlFragmentToParagraphs(html: String): String {
        val withNewlines = html
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("""</div>""", RegexOption.IGNORE_CASE), "\n")
        return Jsoup.parse(withNewlines).wholeText()
    }

    private fun cleanChapterText(raw: String): String {
        return raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    private fun parseConfigObject(json: String): JsonObject? {
        return runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
    }

    private fun JsonObject.str(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }

    private fun JsonObject.obj(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
    }
}
