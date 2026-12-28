package com.watchreader.engine.source

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.web.WebBookExtractor
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Watch-friendly Legado (阅读 2.0 & 3.0) book source provider supporting:
 * - Automatic Legado 2.0 flat-field normalization (`ruleSearchUrl`, `ruleChapterList`, `ruleBookContent`, `@` POST, `|char=gbk`)
 * - Sandboxed `@js:` / `<js>...</js>` rule scripts (via Mozilla Rhino with timeout & zero-reflection)
 * - XPath, AllInOne `:regex` capture groups, advanced JSONPath, reverse `-` lists, `@put/@get` variables
 * - GET/POST searchUrl with `{{key}}`/`{{page}}`/`searchKey`/inline JS mustache expressions
 * - Automatic smart HTML TOC & content fallback via [WebBookExtractor] when a site's minor redesign breaks a CSS class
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
        val map = LinkedHashMap<String, String>()
        if (raw.isNotBlank()) {
            val obj = LegadoJsEngine.parseLenientJsonObject(raw)
            obj?.entrySet()?.forEach { (k, v) ->
                if (v.isJsonPrimitive) map[k] = v.asString
            }
        }
        val legacyUa = root.str("httpUserAgent")
        if (legacyUa.isNotBlank() && map.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            map["User-Agent"] = legacyUa
        }
        return map
    }

    /**
     * Seamlessly normalizes Legado 2.0 flat book-source JSON objects into the standard Legado 3.0
     * nested structure (`searchUrl`, `ruleSearch`, `ruleBookInfo`, `ruleToc`, `ruleContent`) while
     * leaving native 3.0 sources completely untouched.
     */
    internal fun normalizeLegadoConfig(raw: JsonObject): JsonObject {
        val hasLegacy2Keys = raw.has("ruleSearchUrl") ||
            raw.has("ruleSearchList") ||
            raw.has("ruleChapterList") ||
            raw.has("ruleBookContent")
        if (!hasLegacy2Keys) return raw

        val out = raw.deepCopy()
        if (out.str("searchUrl").isBlank() && raw.str("ruleSearchUrl").isNotBlank()) {
            out.addProperty(
                "searchUrl",
                raw.str("ruleSearchUrl")
                    .replace("searchKey", "{{key}}")
                    .replace("searchPage", "{{page}}")
            )
        }

        if (out.obj("ruleSearch") == null) {
            val rs = JsonObject()
            raw.str("ruleSearchList").takeIf { it.isNotBlank() }?.let { rs.addProperty("bookList", it) }
            raw.str("ruleSearchName").takeIf { it.isNotBlank() }?.let { rs.addProperty("name", it) }
            raw.str("ruleSearchAuthor").takeIf { it.isNotBlank() }?.let { rs.addProperty("author", it) }
            raw.str("ruleSearchNoteUrl").takeIf { it.isNotBlank() }?.let { rs.addProperty("bookUrl", it) }
            raw.str("ruleSearchLastChapter").takeIf { it.isNotBlank() }?.let { rs.addProperty("lastChapter", it) }
            raw.str("ruleSearchIntroduce").takeIf { it.isNotBlank() }?.let { rs.addProperty("intro", it) }
            if (rs.size() > 0) out.add("ruleSearch", rs)
        }

        if (out.obj("ruleBookInfo") == null) {
            val bi = JsonObject()
            raw.str("ruleBookInfoInit").takeIf { it.isNotBlank() }?.let { bi.addProperty("init", it) }
            raw.str("ruleBookName").takeIf { it.isNotBlank() }?.let { bi.addProperty("name", it) }
            raw.str("ruleBookAuthor").takeIf { it.isNotBlank() }?.let { bi.addProperty("author", it) }
            raw.str("ruleIntroduce").takeIf { it.isNotBlank() }?.let { bi.addProperty("intro", it) }
            raw.str("ruleChapterUrl").takeIf { it.isNotBlank() }?.let { bi.addProperty("tocUrl", it) }
            raw.str("ruleBookLastChapter").takeIf { it.isNotBlank() }?.let { bi.addProperty("lastChapter", it) }
            if (bi.size() > 0) out.add("ruleBookInfo", bi)
        }

        if (out.obj("ruleToc") == null) {
            val toc = JsonObject()
            raw.str("ruleChapterList").takeIf { it.isNotBlank() }?.let { toc.addProperty("chapterList", it) }
            raw.str("ruleChapterName").takeIf { it.isNotBlank() }?.let { toc.addProperty("chapterName", it) }
            raw.str("ruleContentUrl").takeIf { it.isNotBlank() }?.let { toc.addProperty("chapterUrl", it) }
            raw.str("ruleChapterUrlNext").takeIf { it.isNotBlank() }?.let { toc.addProperty("nextTocUrl", it) }
            if (toc.size() > 0) out.add("ruleToc", toc)
        }

        if (out.obj("ruleContent") == null) {
            val content = JsonObject()
            raw.str("ruleBookContent").takeIf { it.isNotBlank() }?.let { content.addProperty("content", it) }
            raw.str("ruleContentUrlNext").takeIf { it.isNotBlank() }?.let { content.addProperty("nextContentUrl", it) }
            if (content.size() > 0) out.add("ruleContent", content)
        }
        return out
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val rawRoot = parseConfigObject(source.configJson) ?: return emptyList()
        val root = normalizeLegadoConfig(rawRoot)
        val searchUrlSpec = root.str("searchUrl")
        if (searchUrlSpec.isBlank()) return emptyList()

        val searchRule = root.obj("ruleSearch") ?: return emptyList()
        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)

        val resolvedSearchSpec = resolveSearchUrlSpec(
            baseUrl = baseUrl,
            sourceName = source.name,
            searchUrlSpec = searchUrlSpec,
            keyword = keyword,
            page = 1,
            sourceHeaders = sourceHeaders,
            cookieJar = cookieJar,
            sourceId = source.id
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

        val sharedVars = ConcurrentHashMap<String, String>()
        val baseJsCtx = LegadoJsContext(
            result = response.bodyText,
            baseUrl = response.finalUrl.ifBlank { baseUrl },
            key = keyword,
            page = 1,
            sourceUrl = baseUrl,
            sourceName = source.name,
            headers = sourceHeaders,
            sourceId = source.id,
            vars = sharedVars
        )
        val listSplit = LegadoRuleEvaluator.splitRuleAndJs(listRuleRaw)
        val preProcessedBody = LegadoRuleEvaluator.applyPreJs(
            rawText = response.bodyText,
            splitRule = listSplit,
            jsContext = baseJsCtx,
            cookieJar = cookieJar
        )

        val rawResults = mutableListOf<OnlineBookResult>()

        // Branch 1: AllInOne `:regex` capture-group bookList
        if (LegadoRuleEvaluator.isAllInOneRegexRule(listRuleRaw)) {
            val matchGroupsList = LegadoRuleEvaluator.selectRegexMatches(preProcessedBody, listRuleRaw)
            for (groups in matchGroupsList) {
                val itemVars = ConcurrentHashMap(sharedVars)
                val itemCtx = baseJsCtx.copy(result = groups.firstOrNull().orEmpty(), vars = itemVars)
                val title = evalRegexFieldWithJs(groups, nameRule, itemCtx, cookieJar)
                val rawUrl = evalRegexFieldWithJs(groups, bookUrlRule, itemCtx, cookieJar)
                val url = resolveUrlPreservingOptions(response.finalUrl, rawUrl.ifBlank { response.finalUrl })
                if (title.isBlank() || url.isBlank()) continue
                val author = evalRegexFieldWithJs(groups, authorRule, itemCtx, cookieJar).ifBlank { "未知作者" }
                rawResults.add(
                    OnlineBookResult(
                        sourceId = source.id,
                        sourceName = source.name,
                        sourceType = SourceType.LEGADO,
                        title = title,
                        author = author,
                        bookUrl = url,
                        intro = evalRegexFieldWithJs(groups, introRule, itemCtx, cookieJar),
                        lastChapter = evalRegexFieldWithJs(groups, lastChapterRule, itemCtx, cookieJar)
                    )
                )
            }
        } else {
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
                    val itemVars = ConcurrentHashMap(sharedVars)
                    val itemCtx = baseJsCtx.copy(result = item.toString(), vars = itemVars)
                    val title = evalJsonFieldWithJs(item, nameRule, itemCtx, cookieJar)
                    val rawUrl = evalJsonFieldWithJs(item, bookUrlRule, itemCtx, cookieJar)
                    val url = resolveUrlPreservingOptions(response.finalUrl, rawUrl)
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
                    val itemVars = ConcurrentHashMap(sharedVars)
                    val itemCtx = baseJsCtx.copy(result = el.outerHtml(), vars = itemVars)
                    val title = evalHtmlFieldWithJs(el, nameRule, itemCtx, cookieJar)
                    val rawUrl = evalHtmlFieldWithJs(el, bookUrlRule, itemCtx, cookieJar)
                        .ifBlank { el.selectFirst("a[href]")?.attr("href").orEmpty() }
                    val url = resolveUrlPreservingOptions(response.finalUrl, rawUrl)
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
        val initRule = bookInfoRule.str("init")

        val effectiveBody = if (initRule.isNotBlank()) {
            applyInitRule(response.bodyText, initRule, baseJsCtx, cookieJar)
        } else {
            response.bodyText
        }

        val jsonInfo = LegadoRuleEvaluator.tryParseJson(effectiveBody)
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
            val doc = Jsoup.parse(effectiveBody, response.finalUrl)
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
            tocUrl = if (tocUrl.isNotBlank()) resolveUrlPreservingOptions(response.finalUrl, tocUrl) else "",
            intro = intro,
            lastChapter = lastCh
        )
    }

    private fun applyInitRule(
        rawBody: String,
        initRule: String,
        jsCtx: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        val split = LegadoRuleEvaluator.splitRuleAndJs(initRule)
        var current = LegadoRuleEvaluator.applyPreJs(rawBody, split, jsCtx, cookieJar)
        if (split.coreRule.isNotBlank()) {
            val json = LegadoRuleEvaluator.tryParseJson(current)
            if (json != null) {
                val picked = LegadoRuleEvaluator.selectJsonList(json, split.coreRule)
                if (picked.isNotEmpty()) {
                    current = if (picked.size == 1) picked.first().toString() else gson.toJson(picked)
                }
            } else {
                val doc = Jsoup.parse(current, jsCtx.baseUrl)
                val els = LegadoRuleEvaluator.selectHtmlElements(doc, split.coreRule)
                if (els.isNotEmpty()) {
                    current = els.joinToString("\n") { it.outerHtml() }
                }
            }
        }
        return LegadoRuleEvaluator.applyPostJs(current, split, jsCtx, cookieJar).ifBlank { rawBody }
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val rawRoot = parseConfigObject(source.configJson) ?: return emptyList()
        val root = normalizeLegadoConfig(rawRoot)
        val bookInfoRule = root.obj("ruleBookInfo")
        val tocRule = root.obj("ruleToc") ?: return emptyList()
        val baseUrl = source.baseUrl.ifBlank { root.str("bookSourceUrl") }
        val sourceHeaders = parseSourceHeaders(root)
        val cookieJar = cookieJarFor(source.id)
        val sharedVars = ConcurrentHashMap<String, String>()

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
                    headers = sourceHeaders,
                    sourceId = source.id,
                    vars = sharedVars,
                    bookUrl = bookUrl
                )
                val initRule = bookInfoRule?.str("init").orEmpty()
                val infoBody = if (initRule.isNotBlank()) {
                    applyInitRule(infoResp.bodyText, initRule, infoCtx, cookieJar)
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
                    resolvedTocUrlSpec = resolveUrlPreservingOptions(infoResp.finalUrl, extracted)
                }
            }
        }

        // Step 2: Fetch and parse TOC list (supporting up to 8 paginated nextTocUrl pages)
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
        var firstHtmlBody = ""
        var firstFinalUrl = ""

        while (currentSpec.isNotBlank() && pageCount < 8) {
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
            if (pageCount == 1) {
                firstHtmlBody = tocResp.bodyText
                firstFinalUrl = tocResp.finalUrl
            }

            val tocJsCtx = LegadoJsContext(
                result = tocResp.bodyText,
                baseUrl = tocResp.finalUrl,
                sourceUrl = baseUrl,
                sourceName = source.name,
                headers = sourceHeaders,
                sourceId = source.id,
                vars = sharedVars,
                bookUrl = bookUrl,
                tocUrl = resolvedTocUrlSpec
            )
            val preScriptedBody = if (preUpdateJs.isNotBlank()) {
                LegadoJsEngine.eval(preUpdateJs, tocJsCtx, cookieJar).ifBlank { tocResp.bodyText }
            } else {
                tocResp.bodyText
            }

            val tocSplit = LegadoRuleEvaluator.splitRuleAndJs(listRuleRaw)
            val preTocBody = LegadoRuleEvaluator.applyPreJs(preScriptedBody, tocSplit, tocJsCtx, cookieJar)
            var nextUrlCandidate = ""

            if (LegadoRuleEvaluator.isAllInOneRegexRule(listRuleRaw)) {
                val matchGroupsList = LegadoRuleEvaluator.selectRegexMatches(preTocBody, listRuleRaw)
                for (groups in matchGroupsList) {
                    val itemCtx = tocJsCtx.copy(result = groups.firstOrNull().orEmpty(), vars = ConcurrentHashMap(sharedVars))
                    val chName = evalRegexFieldWithJs(groups, nameRule, itemCtx, cookieJar)
                    val rawChUrl = evalRegexFieldWithJs(groups, urlRule, itemCtx, cookieJar)
                    val chUrl = resolveUrlPreservingOptions(tocResp.finalUrl, rawChUrl)
                    if (chName.isNotBlank() && chUrl.isNotBlank() && seenUrls.add(chUrl)) {
                        chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                    }
                }
            } else {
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
                        val itemCtx = tocJsCtx.copy(result = item.toString(), vars = ConcurrentHashMap(sharedVars))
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
                        val itemCtx = tocJsCtx.copy(result = el.outerHtml(), vars = ConcurrentHashMap(sharedVars))
                        val chName = evalHtmlFieldWithJs(el, nameRule, itemCtx, cookieJar)
                            .ifBlank { el.text().trim() }
                        val rawChUrl = evalHtmlFieldWithJs(el, urlRule, itemCtx, cookieJar)
                            .ifBlank { el.attr("href").ifBlank { el.selectFirst("a[href]")?.attr("href").orEmpty() } }
                        val chUrl = resolveUrlPreservingOptions(tocResp.finalUrl, rawChUrl)
                        if (chName.isNotBlank() && chUrl.isNotBlank() && seenUrls.add(chUrl)) {
                            chapters.add(OnlineChapterItem(index = chapters.size, title = chName, url = chUrl))
                        }
                    }
                    if (nextTocRule.isNotBlank()) {
                        nextUrlCandidate = evalHtmlFieldWithJs(doc, nextTocRule, tocJsCtx, cookieJar)
                    }
                }
            }

            currentSpec = if (nextUrlCandidate.isNotBlank()) {
                resolveUrlPreservingOptions(tocResp.finalUrl, nextUrlCandidate)
            } else {
                ""
            }
        }

        // Smart HTML TOC fallback: rescues sources whose CSS class changed slightly after a site redesign
        if (chapters.isEmpty() && firstHtmlBody.isNotBlank() && LegadoRuleEvaluator.tryParseJson(firstHtmlBody) == null) {
            val smartAnalysis = runCatching {
                WebBookExtractor.analyzeHtml(firstHtmlBody, firstFinalUrl.ifBlank { bookUrl })
            }.getOrNull()
            if (smartAnalysis != null && smartAnalysis.detectedChapters.isNotEmpty()) {
                smartAnalysis.detectedChapters.forEachIndexed { idx, ch ->
                    chapters.add(OnlineChapterItem(index = idx, title = ch.title, url = ch.url))
                }
            }
        }
        return chapters
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val rawRoot = parseConfigObject(source.configJson)
        val root = rawRoot?.let { normalizeLegadoConfig(it) }
        val contentRuleObj = root?.obj("ruleContent")
        val contentRuleRaw = contentRuleObj?.str("content").orEmpty()
        val nextContentRule = contentRuleObj?.str("nextContentUrl").orEmpty()
        val replaceRegexRule = contentRuleObj?.str("replaceRegex").orEmpty()

        val baseUrl = source.baseUrl.ifBlank { root?.str("bookSourceUrl").orEmpty() }
        val sourceHeaders = if (root != null) parseSourceHeaders(root) else emptyMap()
        val cookieJar = cookieJarFor(source.id)
        val sharedVars = ConcurrentHashMap<String, String>()

        val parts = mutableListOf<String>()
        val visited = HashSet<String>()
        var currentUrlSpec = chapterUrl
        var page = 0

        while (currentUrlSpec.isNotBlank() && page < 10) {
            if (!visited.add(currentUrlSpec)) break
            page++

            val resp = fetchWithHtmlRedirectFollow(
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
                headers = sourceHeaders,
                sourceId = source.id,
                vars = sharedVars,
                chapterUrl = resp.finalUrl
            )
            val split = LegadoRuleEvaluator.splitRuleAndJs(contentRuleRaw)
            val preBody = runCatching {
                LegadoRuleEvaluator.applyPreJs(resp.bodyText, split, contentJsCtx, cookieJar)
            }.getOrDefault(resp.bodyText)

            val jsonRoot = LegadoRuleEvaluator.tryParseJson(preBody)
            var extracted = ""
            var nextRaw = ""
            if (contentRuleRaw.isNotBlank()) {
                runCatching {
                    if (LegadoRuleEvaluator.isAllInOneRegexRule(contentRuleRaw)) {
                        val matches = LegadoRuleEvaluator.selectRegexMatches(preBody, contentRuleRaw)
                        extracted = matches.mapNotNull { g ->
                            (g.getOrNull(1) ?: g.firstOrNull())?.trim()?.takeIf { it.isNotEmpty() }
                        }.joinToString("\n\n")
                    } else if (jsonRoot != null) {
                        extracted = if (split.coreRule.isNotBlank()) {
                            LegadoRuleEvaluator.evalJsonString(jsonRoot, split.coreRule, resp.finalUrl, sharedVars)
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
                        val ruleUsesScript = split.coreRule.contains("script", ignoreCase = true)
                        if (!ruleUsesScript) {
                            doc.select("script, style").remove()
                        }
                        extracted = if (split.coreRule.isNotBlank()) {
                            val ruleToRun = when {
                                LegadoRuleEvaluator.isXPathExpression(split.coreRule) -> split.coreRule
                                split.coreRule.contains("@") -> split.coreRule
                                else -> "${split.coreRule}@html"
                            }
                            LegadoRuleEvaluator.evalHtmlString(doc, ruleToRun, resp.finalUrl, sharedVars)
                        } else {
                            ""
                        }
                        nextRaw = if (nextContentRule.isNotBlank()) {
                            evalHtmlFieldWithJs(doc, nextContentRule, contentJsCtx, cookieJar)
                        } else {
                            ""
                        }
                    }
                }
            }

            var postProcessed = runCatching {
                LegadoRuleEvaluator.applyPostJs(extracted, split, contentJsCtx, cookieJar)
            }.getOrDefault(extracted)
            // Automatic deep multi-tier rescue if rule is missing, empty, or returned tiny garbage due to template change
            if (postProcessed.trim().length < 6 && jsonRoot == null) {
                val fallback = runCatching {
                    WebBookExtractor.extractDeepChapterContent(preBody, resp.finalUrl, aggressive = false)
                }.getOrDefault("")
                if (fallback.isNotBlank()) {
                    PaywallDetector.detectReason(resp.code, resp.finalUrl, fallback)?.let { reason ->
                        throw PaywallStopException(reason)
                    }
                    postProcessed = fallback
                }
            }

            val rawContent = if (postProcessed.contains("<p", ignoreCase = true) ||
                postProcessed.contains("<br", ignoreCase = true) ||
                postProcessed.contains("<div", ignoreCase = true)
            ) {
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

        val combinedBeforeReplace = parts.joinToString("\n\n")
        var combined = combinedBeforeReplace
        if (replaceRegexRule.isNotBlank() && combined.isNotBlank()) {
            val replaced = applyContentReplaceRegex(combined, replaceRegexRule)
            // Guard: if a buggy source's replaceRegex wiped out the entire chapter, preserve original text!
            if (replaced.isNotBlank()) {
                combined = replaced
            }
        }
        return cleanChapterText(combined)
    }

    /**
     * Aggressive user-requested force-read mode ("我就要看这个"):
     * Fetches the chapter page directly (retrying plain GET if POST returned blank), follows HTML/JS
     * redirects, verifies the destination page genuinely belongs to the original novel/chapter (blocking
     * hijacked redirects, 404/homepage dumps, and other-novel recommendation blurbs), and extracts clean prose.
     */
    suspend fun forceFetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String,
        expectedBookTitle: String = "",
        expectedChapterTitle: String = ""
    ): String {
        val rawRoot = parseConfigObject(source.configJson)
        val root = rawRoot?.let { normalizeLegadoConfig(it) }
        val baseUrl = source.baseUrl.ifBlank { root?.str("bookSourceUrl").orEmpty() }
        val sourceHeaders = if (root != null) parseSourceHeaders(root) else emptyMap()
        val cookieJar = cookieJarFor(source.id)

        var resp = fetchWithHtmlRedirectFollow(
            sourceId = source.id,
            baseUrl = baseUrl,
            urlSpec = chapterUrl,
            sourceHeaders = sourceHeaders,
            cookieJar = cookieJar
        )
        // If chapterUrl used POST options and returned empty/error, retry plain GET on clean URL
        val (plainUrl, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(chapterUrl)
        val requestedHttpUrl = LegadoRuleEvaluator.resolveUrl(baseUrl, plainUrl)
        if ((resp.code !in 200..299 || resp.bodyText.isBlank()) && optObj != null && plainUrl.isNotBlank()) {
            resp = fetchWithHtmlRedirectFollow(
                sourceId = source.id,
                baseUrl = baseUrl,
                urlSpec = plainUrl,
                sourceHeaders = sourceHeaders,
                cookieJar = cookieJar
            )
        }
        if (resp.code == 401 || resp.code == 403) {
            throw IllegalStateException("该页面返回 HTTP ${resp.code}（需要登录），请点「网页直看」登录后抓取")
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("章节网页请求失败 HTTP ${resp.code}，请尝试「网页直看」")
        }

        // If response is JSON, extract ONLY legitimate chapter-body fields (never intro/recommend/other-book blurbs!)
        val json = LegadoRuleEvaluator.tryParseJson(resp.bodyText)
        if (json != null) {
            val chapterJsonText = findChapterTextInJson(json)
            if (chapterJsonText.isNotBlank()) {
                val formatted = if (chapterJsonText.contains('<') && chapterJsonText.contains('>')) {
                    htmlFragmentToParagraphs(chapterJsonText)
                } else {
                    chapterJsonText
                }
                val cleaned = cleanChapterText(formatted)
                if (cleaned.isNotBlank() && !WebBookExtractor.isLikelyNonChapterJunk(cleaned)) {
                    return cleaned
                }
            }
            throw IllegalStateException("接口返回中未找到原小说章节正文（已拦截推荐/简介等非正文数据），请点「网页直看」或「在线换源」")
        }

        val finalHttpUrl = resp.finalUrl.ifBlank { requestedHttpUrl }
        val relevance = WebBookExtractor.verifyPageMatchesOriginalBook(
            requestedUrl = requestedHttpUrl,
            finalUrl = finalHttpUrl,
            html = resp.bodyText,
            expectedBookTitle = expectedBookTitle,
            expectedChapterTitle = expectedChapterTitle
        )
        if (!relevance.isValid) {
            throw IllegalStateException(relevance.rejectReason)
        }

        val rescued = WebBookExtractor.extractDeepChapterContent(
            html = resp.bodyText,
            pageUrl = finalHttpUrl,
            aggressive = true
        )
        return cleanChapterText(rescued)
    }

    private fun fetchWithHtmlRedirectFollow(
        sourceId: Long,
        baseUrl: String,
        urlSpec: String,
        sourceHeaders: Map<String, String>,
        cookieJar: LegadoCookieJsBinding
    ): HttpTextResponse {
        var currentSpec = urlSpec
        var lastResp = executeResolvedUrlSpec(sourceId, baseUrl, currentSpec, sourceHeaders, cookieJar)
        repeat(2) {
            if (lastResp.code !in 200..299 || lastResp.bodyText.isBlank()) return lastResp
            val nextRedirect = WebBookExtractor.extractRedirectUrl(
                html = lastResp.bodyText,
                baseUrl = lastResp.finalUrl.ifBlank { baseUrl }
            ) ?: return lastResp
            if (nextRedirect == currentSpec || nextRedirect == lastResp.finalUrl) return lastResp
            currentSpec = nextRedirect
            lastResp = executeResolvedUrlSpec(sourceId, baseUrl, currentSpec, sourceHeaders, cookieJar)
        }
        return lastResp
    }

    /**
     * Extracts chapter prose from a JSON API response while strictly avoiding unrelated keys
     * like `recommend`, `intro`, `summary`, `description`, `notice`, or `error` that hold
     * OTHER novels' blurbs or site disclaimers.
     */
    private fun findChapterTextInJson(el: com.google.gson.JsonElement): String {
        val preferredKeys = setOf(
            "content", "chaptercontent", "chapter_content", "bookcontent", "book_content",
            "chaptertext", "chapter_text", "articlebody", "txt", "text", "body", "cpcontent"
        )
        val forbiddenKeys = setOf(
            "intro", "summary", "desc", "description", "recommend", "recommends", "related",
            "hot", "hotbooks", "rank", "notice", "announcement", "copyright", "disclaimer",
            "error", "errmsg", "message", "msg", "tip", "tips", "comment", "comments"
        )
        var bestPreferred = ""
        fun visit(node: com.google.gson.JsonElement, keyName: String) {
            val keyLower = keyName.lowercase()
            if (keyLower in forbiddenKeys) return
            when {
                node.isJsonPrimitive && node.asJsonPrimitive.isString -> {
                    val s = node.asString.trim()
                    if (s.length < 12 || s.startsWith("http://", true) || s.startsWith("https://", true)) return
                    if (keyLower in preferredKeys && s.length > bestPreferred.length) {
                        bestPreferred = s
                    }
                }
                node.isJsonObject -> node.asJsonObject.entrySet().forEach { (k, v) -> visit(v, k) }
                node.isJsonArray -> node.asJsonArray.forEach { visit(it, keyName) }
            }
        }
        visit(el, "")
        return bestPreferred
    }

    internal fun resolveSearchUrlSpec(
        baseUrl: String,
        sourceName: String,
        searchUrlSpec: String,
        keyword: String,
        page: Int,
        sourceHeaders: Map<String, String>,
        cookieJar: LegadoCookieJsBinding,
        ajaxHandler: ((String, Map<String, String>) -> String)? = null,
        sourceId: Long = 0L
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
            ajaxHandler = ajaxHandler,
            sourceId = sourceId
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

    private fun evalRegexFieldWithJs(
        groups: List<String>,
        rule: String,
        jsCtx: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        if (rule.isBlank()) return ""
        val split = LegadoRuleEvaluator.splitRuleAndJs(rule)
        val baseVal = if (split.coreRule.isNotBlank()) {
            LegadoRuleEvaluator.evalRegexGroupField(groups, split.coreRule, jsCtx.vars)
        } else {
            groups.firstOrNull().orEmpty()
        }
        return LegadoRuleEvaluator.applyPostJs(baseVal, split, jsCtx, cookieJar).trim()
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
            LegadoRuleEvaluator.evalJsonString(node, split.coreRule, jsCtx.baseUrl, jsCtx.vars)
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
            LegadoRuleEvaluator.evalHtmlString(el, split.coreRule, jsCtx.baseUrl, jsCtx.vars)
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
            val contentType = finalHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
                ?: if (rawBody.trim().startsWith("{")) {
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
            replaceSearchPlaceholders(urlTemplate, encodedKey, page)
        )
        val finalHeaders = SourceCookieStore.buildRequestHeaders(
            sourceId = sourceId,
            requestUrl = resolvedUrl,
            baseUrl = baseUrl,
            baseHeaders = headers,
            runtimeCookieJar = cookieJar
        )

        val resp = if (method == "POST") {
            val rawBody = replaceSearchPlaceholders(optObj?.str("body").orEmpty(), encodedKey, page)
            val contentType = finalHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
                ?: if (rawBody.trim().startsWith("{")) {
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

    private fun replaceSearchPlaceholders(template: String, encodedKey: String, page: Int): String {
        return template
            .replace("{{key}}", encodedKey)
            .replace("searchKey", encodedKey)
            .replace("{key}", encodedKey)
            .replace("{{page}}", page.toString())
            .replace("searchPage", page.toString())
            .replace("{page}", page.toString())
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
            val pattern: String
            val replacement: String
            if (trimmed.startsWith("##")) {
                pattern = parts.getOrNull(1).orEmpty()
                replacement = parts.getOrNull(2).orEmpty()
            } else {
                pattern = parts.getOrNull(0).orEmpty()
                replacement = parts.getOrNull(1).orEmpty()
            }
            if (pattern.isNotBlank()) {
                current = runCatching { Regex(pattern).replace(current, replacement) }.getOrDefault(current)
            }
        }
        return current
    }

    private fun htmlFragmentToParagraphs(html: String): String {
        val withNewlines = BR_TAG_REGEX.replace(html, "\n")
            .let { CLOSE_P_TAG_REGEX.replace(it, "\n\n") }
            .let { CLOSE_DIV_TAG_REGEX.replace(it, "\n") }
        return Jsoup.parse(withNewlines).wholeText()
    }

    companion object {
        private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val CLOSE_P_TAG_REGEX = Regex("""</p>""", RegexOption.IGNORE_CASE)
        private val CLOSE_DIV_TAG_REGEX = Regex("""</div>""", RegexOption.IGNORE_CASE)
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
