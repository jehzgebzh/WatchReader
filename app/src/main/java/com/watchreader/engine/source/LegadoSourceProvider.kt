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
            sourceId = source.id,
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

        // Fallback: many novel sites redirect an exact search directly to the book detail page
        if (rawResults.isEmpty()) {
            val bookInfoRule = root.obj("ruleBookInfo")
            if (bookInfoRule != null) {
                val fallback = extractDirectDetailFallback(
                    source = source,
                    response = response,
                    bookInfoRule = bookInfoRule,
                    baseJsCtx = baseJsCtx,
                    cookieJar = cookieJar
                )
                if (fallback != null) rawResults.add(fallback)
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

    private fun extractDirectDetailFallback(
        source: BookSourceEntity,
        response: HttpTextResponse,
        bookInfoRule: JsonObject,
        baseJsCtx: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): OnlineBookResult? {
        val nameRule = bookInfoRule.str("name")
        if (nameRule.isBlank()) return null
        val authorRule = bookInfoRule.str("author")
        val introRule = bookInfoRule.str("intro")
        val tocUrlRule = bookInfoRule.str("tocUrl")
        val lastChRule = bookInfoRule.str("lastChapter")

        val jsonInfo = LegadoRuleEvaluator.tryParseJson(response.bodyText)
        val title: String
        val author: String
        val intro: String
        val tocUrl: String
        val lastCh: String
        if (jsonInfo != null) {
            title = evalJsonFieldWithJs(jsonInfo, nameRule, baseJsCtx, cookieJar)
            author = evalJsonFieldWithJs(jsonInfo, authorRule, baseJsCtx, cookieJar).ifBlank { "未知作者" }
            intro = evalJsonFieldWithJs(jsonInfo, introRule, baseJsCtx, cookieJar)
            tocUrl = evalJsonFieldWithJs(jsonInfo, tocUrlRule, baseJsCtx, cookieJar)
            lastCh = evalJsonFieldWithJs(jsonInfo, lastChRule, baseJsCtx, cookieJar)
        } else {
            val doc = Jsoup.parse(response.bodyText, response.finalUrl)
            title = evalHtmlFieldWithJs(doc, nameRule, baseJsCtx, cookieJar)
            author = evalHtmlFieldWithJs(doc, authorRule, baseJsCtx, cookieJar).ifBlank { "未知作者" }
            intro = evalHtmlFieldWithJs(doc, introRule, baseJsCtx, cookieJar)
            tocUrl = evalHtmlFieldWithJs(doc, tocUrlRule, baseJsCtx, cookieJar)
            lastCh = evalHtmlFieldWithJs(doc, lastChRule, baseJsCtx, cookieJar)
        }
        if (title.isBlank()) return null
        return OnlineBookResult(
            sourceId = source.id,
            sourceName = source.name,
            sourceType = SourceType.LEGADO,
            title = title,
            author = author,
            bookUrl = response.finalUrl,
            tocUrl = if (tocUrl.isNotBlank()) LegadoRuleEvaluator.resolveUrl(response.finalUrl, tocUrl) else "",
            intro = intro,
            lastChapter = lastCh
        )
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
        var resolvedTocUrlSpec = tocUrl.ifBlank { bookUrl }
        val infoTocRule = bookInfoRule?.str("tocUrl").orEmpty()
        if (tocUrl.isBlank() && infoTocRule.isNotBlank()) {
            val infoResp = executeResolvedUrlSpec(
                sourceId = source.id,
                baseUrl = baseUrl,
                urlSpec = bookUrl,
                sourceHeaders = sourceHeaders,
                cookieJar = cookieJar
            )
            if (infoResp.code in 200..299 && infoResp.bodyText.isNotBlank()) {
                val infoCtx = LegadoJsContext(
                    result = infoResp.bodyText,
                    baseUrl = infoResp.finalUrl,
                    sourceUrl = baseUrl,
                    sourceName = source.name,
                    headers = sourceHeaders
                )
                val initRule = bookInfoRule?.str("init").orEmpty()
                val infoBody = if (initRule.isNotBlank()) {
                    val initSplit = LegadoRuleEvaluator.splitRuleAndJs(initRule)
                    LegadoRuleEvaluator.applyPostJs(
                        LegadoRuleEvaluator.applyPreJs(infoResp.bodyText, initSplit, infoCtx, cookieJar),
                        initSplit,
                        infoCtx,
                        cookieJar
                    )
                } else {
                    infoResp.bodyText
                }
                val jsonInfo = LegadoRuleEvaluator.tryParseJson(infoBody)
                val extracted = if (jsonInfo != null) {
                    evalJsonFieldWithJs(jsonInfo, infoTocRule, infoCtx, cookieJar)
                } else {
                    evalHtmlFieldWithJs(
                        Jsoup.parse(infoBody, infoResp.finalUrl),
                        infoTocRule,
                        infoCtx,
                        cookieJar
                    )
                }
                if (extracted.isNotBlank()) {
                    val (urlPart, optPart) = splitRawUrlAndOptionSuffix(extracted)
                    val abs = LegadoRuleEvaluator.resolveUrl(infoResp.finalUrl, urlPart)
                    resolvedTocUrlSpec = if (optPart.isNotBlank()) "$abs,$optPart" else abs
                }
            }
        }

        // Step 2: Fetch and parse TOC list (supporting up to 5 paginated nextTocUrl pages)
        val listRuleRaw = tocRule.str("chapterList")
        val nameRule = tocRule.str("chapterName")
        val urlRule = tocRule.str("chapterUrl")
        val nextTocRule = tocRule.str("nextTocUrl")
        val preUpdateJs = tocRule.str("preUpdateJs")

        val chapters = mutableListOf<OnlineChapterItem>()
        val seenUrls = HashSet<String>()
        val visitedPages = HashSet<String>()
        var currentSpec = resolvedTocUrlSpec
        var pageCount = 0

        while (currentSpec.isNotBlank() && pageCount < 5) {
            if (!visitedPages.add(currentSpec)) break
            pageCount++

            val tocResp = executeResolvedUrlSpec(
                sourceId = source.id,
                baseUrl = baseUrl,
                urlSpec = currentSpec,
                sourceHeaders = sourceHeaders,
                cookieJar = cookieJar
            )
            if (tocResp.code !in 200..299 || tocResp.bodyText.isBlank()) break

            val tocJsCtx = LegadoJsContext(
                result = tocResp.bodyText,
                baseUrl = tocResp.finalUrl,
                sourceUrl = baseUrl,
                sourceName = source.name,
                headers = sourceHeaders
            )
            val preScriptedBody = if (preUpdateJs.isNotBlank()) {
                LegadoJsEngine.eval(preUpdateJs, tocJsCtx, cookieJar).ifBlank { tocResp.bodyText }
            } else {
                tocResp.bodyText
            }

            val tocSplit = LegadoRuleEvaluator.splitRuleAndJs(listRuleRaw)
            val preTocBody = LegadoRuleEvaluator.applyPreJs(preScriptedBody, tocSplit, tocJsCtx, cookieJar)

            val jsonToc = LegadoRuleEvaluator.tryParseJson(preTocBody)
            var nextUrlCandidate = ""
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
                    val rawChUrl = evalJsonFieldWithJs(item, urlRule, itemCtx, cookieJar)
                    val chUrl = resolveUrlPreservingOptions(tocResp.finalUrl, rawChUrl)
                    if (chName.isNotBlank() && chUrl.isNotBlank() && seenUrls.add(chUrl)) {
                        chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                    }
                }
                if (nextTocRule.isNotBlank()) {
                    nextUrlCandidate = evalJsonFieldWithJs(jsonToc, nextTocRule, tocJsCtx, cookieJar)
                }
            } else {
                val doc = Jsoup.parse(preTocBody, tocResp.finalUrl)
                val elements = LegadoRuleEvaluator.selectHtmlElements(doc, tocSplit.coreRule)
                for (el in elements) {
                    val itemCtx = tocJsCtx.copy(result = el.outerHtml())
                    val chName = evalHtmlFieldWithJs(el, nameRule, itemCtx, cookieJar)
                    val rawChUrl = evalHtmlFieldWithJs(el, urlRule, itemCtx, cookieJar)
                    val chUrl = resolveUrlPreservingOptions(tocResp.finalUrl, rawChUrl)
                    if (chName.isNotBlank() && chUrl.isNotBlank() && seenUrls.add(chUrl)) {
                        chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                    }
                }
                if (nextTocRule.isNotBlank()) {
                    nextUrlCandidate = evalHtmlFieldWithJs(doc, nextTocRule, tocJsCtx, cookieJar)
                }
            }

            currentSpec = if (nextUrlCandidate.isNotBlank()) {
                resolveUrlPreservingOptions(tocResp.finalUrl, nextUrlCandidate)
            } else {
                ""
            }
        }
        return chapters
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val root = parseConfigObject(source.configJson) ?: return ""
        val contentRuleObj = root.obj("ruleContent") ?: return ""
        val contentRuleRaw = contentRuleObj.str("content")
        if (contentRuleRaw.isBlank()) return ""
        val nextContentRule = contentRuleObj.str("nextContentUrl")
        val replaceRegexRule = contentRuleObj.str("replaceRegex")

        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)

        val parts = mutableListOf<String>()
        val visited = HashSet<String>()
        var currentUrlSpec = chapterUrl
        var page = 0

        while (currentUrlSpec.isNotBlank() && page < 6) {
            if (!visited.add(currentUrlSpec)) break
            page++

            val resp = executeResolvedUrlSpec(
                sourceId = source.id,
                baseUrl = baseUrl,
                urlSpec = currentUrlSpec,
                sourceHeaders = sourceHeaders,
                cookieJar = cookieJar
            )
            if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
                if (page == 1) throw IllegalStateException("章节加载失败 HTTP ${resp.code}")
                break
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
            val extracted: String
            val nextRaw: String
            if (jsonRoot != null) {
                extracted = if (split.coreRule.isNotBlank()) {
                    LegadoRuleEvaluator.evalJsonString(jsonRoot, split.coreRule, resp.finalUrl)
                } else {
                    preBody
                }
                nextRaw = if (nextContentRule.isNotBlank()) {
                    evalJsonFieldWithJs(jsonRoot, nextContentRule, contentJsCtx, cookieJar)
                } else {
                    ""
                }
            } else {
                val doc = Jsoup.parse(preBody, resp.finalUrl)
                doc.select("script, style").remove()
                extracted = if (split.coreRule.isNotBlank()) {
                    val ruleToRun = if (split.coreRule.contains("@")) split.coreRule else "${split.coreRule}@html"
                    LegadoRuleEvaluator.evalHtmlString(doc, ruleToRun, resp.finalUrl)
                } else {
                    doc.body().text()
                }
                nextRaw = if (nextContentRule.isNotBlank()) {
                    evalHtmlFieldWithJs(doc, nextContentRule, contentJsCtx, cookieJar)
                } else {
                    ""
                }
            }

            val postProcessed = LegadoRuleEvaluator.applyPostJs(extracted, split, contentJsCtx, cookieJar)
            val rawContent = if (postProcessed.contains("<p", ignoreCase = true) || postProcessed.contains("<br", ignoreCase = true)) {
                htmlFragmentToParagraphs(postProcessed)
            } else {
                postProcessed
            }
            if (rawContent.isNotBlank()) {
                parts.add(rawContent)
            }

            currentUrlSpec = if (nextRaw.isNotBlank()) {
                resolveUrlPreservingOptions(resp.finalUrl, nextRaw)
            } else {
                ""
            }
        }

        var combined = parts.joinToString("\n\n")
        if (replaceRegexRule.isNotBlank() && combined.isNotBlank()) {
            combined = applyContentReplaceRegex(combined, replaceRegexRule)
        }
        return cleanChapterText(combined)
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
            LegadoRuleEvaluator.evalJsonString(node, split.coreRule, jsCtx.baseUrl)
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
            LegadoRuleEvaluator.evalHtmlString(el, split.coreRule, jsCtx.baseUrl)
        } else {
            el.text()
        }
        return LegadoRuleEvaluator.applyPostJs(baseVal, split, jsCtx, cookieJar).trim()
    }

    private fun executeResolvedUrlSpec(
        sourceId: Long,
        baseUrl: String,
        urlSpec: String,
        sourceHeaders: Map<String, String>,
        cookieJar: LegadoCookieJsBinding
    ): HttpTextResponse {
        val (urlPart, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(urlSpec)
        val method = optObj?.str("method")?.uppercase().orEmpty().ifBlank { "GET" }
        val charsetName = optObj?.str("charset").orEmpty().ifBlank { "" }
        val resolvedUrl = LegadoRuleEvaluator.resolveUrl(baseUrl, urlPart)

        val headers = LinkedHashMap<String, String>(sourceHeaders)
        optObj?.obj("headers")?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) headers[k] = v.asString
        }
        val finalHeaders = SourceCookieStore.buildRequestHeaders(
            sourceId = sourceId,
            requestUrl = resolvedUrl,
            baseUrl = baseUrl,
            baseHeaders = headers,
            runtimeCookieJar = cookieJar
        )

        val resp = if (method == "POST") {
            val rawBody = optObj?.str("body").orEmpty()
            val effCharset = charsetName.ifBlank { "UTF-8" }
            val contentType = if (rawBody.trim().startsWith("{")) {
                "application/json; charset=$effCharset"
            } else {
                "application/x-www-form-urlencoded; charset=$effCharset"
            }
            SourceHttpClient.postText(
                url = resolvedUrl,
                body = rawBody,
                contentType = contentType,
                headers = finalHeaders,
                charsetHint = charsetName.ifBlank { null }
            )
        } else {
            SourceHttpClient.getText(
                url = resolvedUrl,
                headers = finalHeaders,
                charsetHint = charsetName.ifBlank { null }
            )
        }
        if (resp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(sourceId, resp.finalUrl.ifBlank { resolvedUrl }, resp.setCookies)
        }
        return resp
    }

    private fun executeTemplatedRequest(
        sourceId: Long = 0L,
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
        val finalHeaders = SourceCookieStore.buildRequestHeaders(
            sourceId = sourceId,
            requestUrl = resolvedUrl,
            baseUrl = baseUrl,
            baseHeaders = headers,
            runtimeCookieJar = cookieJar
        )

        val resp = if (method == "POST") {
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
        if (resp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(sourceId, resp.finalUrl.ifBlank { resolvedUrl }, resp.setCookies)
        }
        return resp
    }

    private fun splitRawUrlAndOptionSuffix(spec: String): Pair<String, String> {
        val idx = spec.indexOf(",{")
        if (idx < 0) return spec.trim() to ""
        return spec.substring(0, idx).trim() to spec.substring(idx + 1).trim()
    }

    private fun resolveUrlPreservingOptions(baseUrl: String, rawSpec: String): String {
        val (urlPart, optPart) = splitRawUrlAndOptionSuffix(rawSpec)
        val abs = LegadoRuleEvaluator.resolveUrl(baseUrl, urlPart)
        if (abs.isBlank()) return ""
        return if (optPart.isNotBlank()) "$abs,$optPart" else abs
    }

    private fun applyContentReplaceRegex(content: String, rule: String): String {
        var current = content
        for (line in rule.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split("##")
            val pattern = parts.getOrNull(1)?.ifBlank { parts[0] } ?: parts[0]
            val replacement = parts.getOrNull(2).orEmpty()
            if (pattern.isNotBlank()) {
                current = runCatching { Regex(pattern).replace(current, replacement) }.getOrDefault(current)
            }
        }
        return current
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
