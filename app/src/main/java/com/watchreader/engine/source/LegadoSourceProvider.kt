package com.watchreader.engine.source

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Watch-friendly Legado (阅读) book source provider supporting:
 * - Sandboxed `@js:` / `<js>...</js>` rule scripts (via Mozilla Rhino with timeout & zero-reflection)
 * - GET/POST searchUrl with `{{key}}`/`{{page}}`/inline JS mustache expressions
 * - Source-level custom headers, transient per-source cookies, HTML CSS/shorthand & JSONPath
 *   extraction for search, book info, TOC, and chapter content.
 */
class LegadoSourceProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.LEGADO
    private val gson = Gson()
    private val sourceCookies = ConcurrentHashMap<Long, LegadoCookieJsBinding>()

    private fun cookieJarFor(sourceId: Long): LegadoCookieJsBinding {
        return sourceCookies.computeIfAbsent(sourceId) { LegadoCookieJsBinding() }
    }

    private fun parseSourceHeaders(root: JsonObject): Map<String, String> {
        val raw = root.str("header")
        if (raw.isBlank()) return emptyMap()
        val obj = LegadoJsEngine.parseLenientJsonObject(raw) ?: return emptyMap()
        val map = LinkedHashMap<String, String>()
        obj.entrySet().forEach { (k, v) ->
            if (v.isJsonPrimitive) map[k] = v.asString
        }
        return map
    }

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
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)

        // Resolve @js: / <js> / inline {{...}} in searchUrl
        val resolvedSearchSpec = resolveSearchUrlSpec(
            baseUrl = baseUrl,
            sourceName = source.name,
            searchUrlSpec = searchUrlSpec,
            keyword = keyword,
            page = 1,
            sourceHeaders = sourceHeaders,
            cookieJar = cookieJar
        )
        if (resolvedSearchSpec.isBlank()) return emptyList()

        val response = executeTemplatedRequest(
            baseUrl = baseUrl,
            searchUrlSpec = resolvedSearchSpec,
            keyword = keyword,
            page = 1,
            sourceHeaders = sourceHeaders,
            cookieJar = cookieJar
        )
        if (response.code !in 200..299) {
            throw IllegalStateException("HTTP ${response.code}")
        }
        if (response.bodyText.isBlank()) return emptyList()

        val listRuleRaw = searchRule.str("bookList")
        val nameRule = searchRule.str("name")
        val authorRule = searchRule.str("author")
        val bookUrlRule = searchRule.str("bookUrl")
        val lastChapterRule = searchRule.str("lastChapter")
        val introRule = searchRule.str("intro")

        val baseJsCtx = LegadoJsContext(
            result = response.bodyText,
            baseUrl = response.finalUrl.ifBlank { baseUrl },
            key = keyword,
            page = 1,
            sourceUrl = baseUrl,
            sourceName = source.name,
            headers = sourceHeaders
        )
        val listSplit = LegadoRuleEvaluator.splitRuleAndJs(listRuleRaw)
        val preProcessedBody = LegadoRuleEvaluator.applyPreJs(
            rawText = response.bodyText,
            splitRule = listSplit,
            jsContext = baseJsCtx,
            cookieJar = cookieJar
        )

        val rawResults = mutableListOf<OnlineBookResult>()
        val jsonRoot = LegadoRuleEvaluator.tryParseJson(preProcessedBody)

        if (jsonRoot != null) {
            var items = if (listSplit.coreRule.isNotBlank()) {
                LegadoRuleEvaluator.selectJsonList(jsonRoot, listSplit.coreRule)
            } else {
                listOf(jsonRoot)
            }
            if (listSplit.postScripts.isNotEmpty()) {
                val serialized = gson.toJson(items)
                val postOut = LegadoRuleEvaluator.applyPostJs(serialized, listSplit, baseJsCtx, cookieJar)
                val reparsed = LegadoRuleEvaluator.tryParseJson(postOut)
                if (reparsed != null) {
                    items = if (reparsed.isJsonArray) reparsed.asJsonArray.toList() else listOf(reparsed)
                }
            }
            for (item in items) {
                val itemCtx = baseJsCtx.copy(result = item.toString())
                val title = evalJsonFieldWithJs(item, nameRule, itemCtx, cookieJar)
                val rawUrl = evalJsonFieldWithJs(item, bookUrlRule, itemCtx, cookieJar)
                val url = LegadoRuleEvaluator.resolveUrl(response.finalUrl, rawUrl)
                if (title.isBlank() || url.isBlank()) continue
                val author = evalJsonFieldWithJs(item, authorRule, itemCtx, cookieJar).ifBlank { "未知作者" }
                rawResults.add(
                    OnlineBookResult(
                        sourceId = source.id,
                        sourceName = source.name,
                        sourceType = SourceType.LEGADO,
                        title = title,
                        author = author,
                        bookUrl = url,
                        intro = evalJsonFieldWithJs(item, introRule, itemCtx, cookieJar),
                        lastChapter = evalJsonFieldWithJs(item, lastChapterRule, itemCtx, cookieJar)
                    )
                )
            }
        } else {
            val htmlForParse = if (listSplit.coreRule.isBlank() && listSplit.postScripts.isNotEmpty()) {
                LegadoRuleEvaluator.applyPostJs(preProcessedBody, listSplit, baseJsCtx, cookieJar)
            } else {
                preProcessedBody
            }
            val doc = Jsoup.parse(htmlForParse, response.finalUrl)
            val elements = LegadoRuleEvaluator.selectHtmlElements(doc, listSplit.coreRule)
            for (el in elements) {
                val itemCtx = baseJsCtx.copy(result = el.outerHtml())
                val title = evalHtmlFieldWithJs(el, nameRule, itemCtx, cookieJar)
                val rawUrl = evalHtmlFieldWithJs(el, bookUrlRule, itemCtx, cookieJar)
                val url = LegadoRuleEvaluator.resolveUrl(response.finalUrl, rawUrl)
                if (title.isBlank() || url.isBlank()) continue
                val author = evalHtmlFieldWithJs(el, authorRule, itemCtx, cookieJar).ifBlank { "未知作者" }
                rawResults.add(
                    OnlineBookResult(
                        sourceId = source.id,
                        sourceName = source.name,
                        sourceType = SourceType.LEGADO,
                        title = title,
                        author = author,
                        bookUrl = url,
                        intro = evalHtmlFieldWithJs(el, introRule, itemCtx, cookieJar),
                        lastChapter = evalHtmlFieldWithJs(el, lastChapterRule, itemCtx, cookieJar)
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
        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)

        // Step 1: Resolve TOC URL from book detail page if ruleBookInfo.tocUrl is defined
        var resolvedTocUrl = tocUrl.ifBlank { bookUrl }
        val infoTocRule = bookInfoRule?.str("tocUrl").orEmpty()
        if (tocUrl.isBlank() && infoTocRule.isNotBlank()) {
            val infoResp = SourceHttpClient.getText(bookUrl, headers = mergeCookieHeader(sourceHeaders, cookieJar, bookUrl))
            if (infoResp.code in 200..299 && infoResp.bodyText.isNotBlank()) {
                val infoCtx = LegadoJsContext(
                    result = infoResp.bodyText,
                    baseUrl = infoResp.finalUrl,
                    sourceUrl = baseUrl,
                    sourceName = source.name,
                    headers = sourceHeaders
                )
                val jsonInfo = LegadoRuleEvaluator.tryParseJson(infoResp.bodyText)
                val extracted = if (jsonInfo != null) {
                    evalJsonFieldWithJs(jsonInfo, infoTocRule, infoCtx, cookieJar)
                } else {
                    evalHtmlFieldWithJs(
                        Jsoup.parse(infoResp.bodyText, infoResp.finalUrl),
                        infoTocRule,
                        infoCtx,
                        cookieJar
                    )
                }
                if (extracted.isNotBlank()) {
                    val cleanUrl = LegadoRuleEvaluator.splitUrlAndOptions(extracted).first
                    resolvedTocUrl = LegadoRuleEvaluator.resolveUrl(infoResp.finalUrl, cleanUrl)
                }
            }
        }

        // Step 2: Fetch and parse TOC list
        val tocResp = SourceHttpClient.getText(
            resolvedTocUrl,
            headers = mergeCookieHeader(sourceHeaders, cookieJar, resolvedTocUrl)
        )
        if (tocResp.code !in 200..299 || tocResp.bodyText.isBlank()) return emptyList()

        val listRuleRaw = tocRule.str("chapterList")
        val nameRule = tocRule.str("chapterName")
        val urlRule = tocRule.str("chapterUrl")
        val tocJsCtx = LegadoJsContext(
            result = tocResp.bodyText,
            baseUrl = tocResp.finalUrl,
            sourceUrl = baseUrl,
            sourceName = source.name,
            headers = sourceHeaders
        )
        val tocSplit = LegadoRuleEvaluator.splitRuleAndJs(listRuleRaw)
        val preTocBody = LegadoRuleEvaluator.applyPreJs(tocResp.bodyText, tocSplit, tocJsCtx, cookieJar)

        val chapters = mutableListOf<OnlineChapterItem>()
        val jsonToc = LegadoRuleEvaluator.tryParseJson(preTocBody)
        if (jsonToc != null) {
            var items = if (tocSplit.coreRule.isNotBlank()) {
                LegadoRuleEvaluator.selectJsonList(jsonToc, tocSplit.coreRule)
            } else {
                listOf(jsonToc)
            }
            if (tocSplit.postScripts.isNotEmpty()) {
                val postOut = LegadoRuleEvaluator.applyPostJs(gson.toJson(items), tocSplit, tocJsCtx, cookieJar)
                val reparsed = LegadoRuleEvaluator.tryParseJson(postOut)
                if (reparsed != null) {
                    items = if (reparsed.isJsonArray) reparsed.asJsonArray.toList() else listOf(reparsed)
                }
            }
            items.forEach { item ->
                val itemCtx = tocJsCtx.copy(result = item.toString())
                val chName = evalJsonFieldWithJs(item, nameRule, itemCtx, cookieJar)
                val chUrl = LegadoRuleEvaluator.resolveUrl(
                    tocResp.finalUrl,
                    evalJsonFieldWithJs(item, urlRule, itemCtx, cookieJar)
                )
                if (chName.isNotBlank() && chUrl.isNotBlank()) {
                    chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                }
            }
        } else {
            val doc = Jsoup.parse(preTocBody, tocResp.finalUrl)
            val elements = LegadoRuleEvaluator.selectHtmlElements(doc, tocSplit.coreRule)
            for (el in elements) {
                val itemCtx = tocJsCtx.copy(result = el.outerHtml())
                val chName = evalHtmlFieldWithJs(el, nameRule, itemCtx, cookieJar)
                val chUrl = LegadoRuleEvaluator.resolveUrl(
                    tocResp.finalUrl,
                    evalHtmlFieldWithJs(el, urlRule, itemCtx, cookieJar)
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
        val contentRuleRaw = root.obj("ruleContent")?.str("content").orEmpty()
        if (contentRuleRaw.isBlank()) return ""

        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)

        val resp = SourceHttpClient.getText(
            chapterUrl,
            headers = mergeCookieHeader(sourceHeaders, cookieJar, chapterUrl)
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节加载失败 HTTP ${resp.code}")
        }

        val contentJsCtx = LegadoJsContext(
            result = resp.bodyText,
            baseUrl = resp.finalUrl,
            sourceUrl = baseUrl,
            sourceName = source.name,
            headers = sourceHeaders
        )
        val split = LegadoRuleEvaluator.splitRuleAndJs(contentRuleRaw)
        val preBody = LegadoRuleEvaluator.applyPreJs(resp.bodyText, split, contentJsCtx, cookieJar)

        val jsonRoot = LegadoRuleEvaluator.tryParseJson(preBody)
        val extracted = if (jsonRoot != null) {
            if (split.coreRule.isNotBlank()) LegadoRuleEvaluator.evalJsonString(jsonRoot, split.coreRule) else preBody
        } else {
            val doc = Jsoup.parse(preBody, resp.finalUrl)
            doc.select("script, style").remove()
            if (split.coreRule.isNotBlank()) {
                val ruleToRun = if (split.coreRule.contains("@")) split.coreRule else "${split.coreRule}@html"
                LegadoRuleEvaluator.evalHtmlString(doc, ruleToRun)
            } else {
                doc.body().text()
            }
        }
        val postProcessed = LegadoRuleEvaluator.applyPostJs(extracted, split, contentJsCtx, cookieJar)
        val rawContent = if (postProcessed.contains("<p", ignoreCase = true) || postProcessed.contains("<br", ignoreCase = true)) {
            htmlFragmentToParagraphs(postProcessed)
        } else {
            postProcessed
        }
        return cleanChapterText(rawContent)
    }

    internal fun resolveSearchUrlSpec(
        baseUrl: String,
        sourceName: String,
        searchUrlSpec: String,
        keyword: String,
        page: Int,
        sourceHeaders: Map<String, String>,
        cookieJar: LegadoCookieJsBinding,
        ajaxHandler: ((String, Map<String, String>) -> String)? = null
    ): String {
        val trimmed = searchUrlSpec.trim()
        val jsCtx = LegadoJsContext(
            result = "",
            baseUrl = baseUrl,
            key = keyword,
            page = page,
            sourceUrl = baseUrl,
            sourceName = sourceName,
            headers = sourceHeaders,
            ajaxHandler = ajaxHandler
        )
        val split = LegadoRuleEvaluator.splitRuleAndJs(trimmed)
        return when {
            trimmed.startsWith("@js:", ignoreCase = true) -> {
                LegadoJsEngine.eval(trimmed.substring(4), jsCtx, cookieJar).trim()
            }
            split.hasJs -> {
                val afterPre = LegadoRuleEvaluator.applyPreJs(split.coreRule, split, jsCtx, cookieJar)
                LegadoRuleEvaluator.applyPostJs(afterPre, split, jsCtx, cookieJar).trim()
            }
            else -> LegadoJsEngine.evalInlineMustache(trimmed, jsCtx, cookieJar)
        }
    }

    private fun evalJsonFieldWithJs(
        node: com.google.gson.JsonElement,
        rule: String,
        jsCtx: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        if (rule.isBlank()) return ""
        val split = LegadoRuleEvaluator.splitRuleAndJs(rule)
        val baseVal = if (split.coreRule.isNotBlank()) {
            LegadoRuleEvaluator.evalJsonString(node, split.coreRule)
        } else {
            node.toString()
        }
        return LegadoRuleEvaluator.applyPostJs(baseVal, split, jsCtx, cookieJar).trim()
    }

    private fun evalHtmlFieldWithJs(
        el: org.jsoup.nodes.Element,
        rule: String,
        jsCtx: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        if (rule.isBlank()) return ""
        val split = LegadoRuleEvaluator.splitRuleAndJs(rule)
        val baseVal = if (split.coreRule.isNotBlank()) {
            LegadoRuleEvaluator.evalHtmlString(el, split.coreRule)
        } else {
            el.text()
        }
        return LegadoRuleEvaluator.applyPostJs(baseVal, split, jsCtx, cookieJar).trim()
    }

    private fun mergeCookieHeader(
        baseHeaders: Map<String, String>,
        cookieJar: LegadoCookieJsBinding,
        url: String
    ): Map<String, String> {
        val cookieStr = cookieJar.cookieHeaderFor(url)
        if (cookieStr.isBlank()) return baseHeaders
        val merged = LinkedHashMap<String, String>(baseHeaders)
        if (merged.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            merged["Cookie"] = cookieStr
        }
        return merged
    }

    private fun executeTemplatedRequest(
        baseUrl: String,
        searchUrlSpec: String,
        keyword: String,
        page: Int,
        sourceHeaders: Map<String, String> = emptyMap(),
        cookieJar: LegadoCookieJsBinding = LegadoCookieJsBinding()
    ): HttpTextResponse {
        // Legado supports "url,{method:'POST',body:'...',charset:'gbk',headers:{...}}"
        val (urlTemplate, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(searchUrlSpec)

        val method = optObj?.str("method")?.uppercase().orEmpty().ifBlank { "GET" }
        val charsetName = optObj?.str("charset").orEmpty().ifBlank { "UTF-8" }
        val encodedKey = runCatching { URLEncoder.encode(keyword, charsetName) }.getOrDefault(keyword)

        val headers = LinkedHashMap<String, String>(sourceHeaders)
        optObj?.obj("headers")?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) headers[k] = v.asString
        }

        val resolvedUrl = LegadoRuleEvaluator.resolveUrl(
            baseUrl,
            urlTemplate
                .replace("{{key}}", encodedKey)
                .replace("{{page}}", page.toString())
        )
        val finalHeaders = mergeCookieHeader(headers, cookieJar, resolvedUrl)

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
                headers = finalHeaders,
                charsetHint = charsetName
            )
        } else {
            SourceHttpClient.getText(
                url = resolvedUrl,
                headers = finalHeaders,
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
