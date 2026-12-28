package com.watchreader.engine.source

import com.google.gson.Gson
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.web.WebBookExtractor
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * Universal direct website & download-site provider (v2.0.0 #2):
 * Lets users add ANY public book website, catalog page, or TXT/EPUB download site directly as a
 * searchable & readable source without writing JSON rules.
 *
 * - Direct .txt / .epub links on the target page appear as instant offline-downloadable results.
 * - Regular HTML book/catalog links use WebBookExtractor to auto-detect TOC and read chapters
 *   with strict PaywallDetector protection.
 */
class GenericWebsiteProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.CUSTOM_WEBSITE
    private val gson = Gson()

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val cfg = runCatching {
            gson.fromJson(source.configJson, CustomWebsiteConfig::class.java)
        }.getOrNull() ?: CustomWebsiteConfig(siteUrl = source.baseUrl)

        val baseUrl = cfg.siteUrl.ifBlank { source.baseUrl }.trim()
        if (baseUrl.isBlank()) return emptyList()

        val kw = keyword.trim()
        val encoded = URLEncoder.encode(kw, "UTF-8")
        val targetUrl = when {
            cfg.searchUrlTemplate.isNotBlank() && kw != "*" -> {
                cfg.searchUrlTemplate
                    .replace("{{key}}", encoded)
                    .replace("{key}", encoded)
                    .replace("{searchTerms}", encoded)
            }
            else -> baseUrl
        }

        val headers = SourceCookieStore.buildRequestHeaders(source.id, targetUrl, baseUrl)
        val resp = SourceHttpClient.getText(targetUrl, headers = headers)
        if (resp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(source.id, resp.finalUrl.ifBlank { targetUrl }, resp.setCookies)
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) return emptyList()
        val finalUrl = resp.finalUrl.ifBlank { targetUrl }

        // If user did not configure a searchUrlTemplate and typed a real keyword,
        // automatically discover and submit the site's built-in <form> search box (GET or POST)!
        if (cfg.searchUrlTemplate.isBlank() && kw.isNotBlank() && kw != "*") {
            val formResult = trySubmitDiscoveredSearchForm(source, resp.bodyText, finalUrl, kw, baseUrl, filterMode)
            if (formResult.isNotEmpty()) return formResult
        }

        return parseWebsiteLinks(source, resp.bodyText, finalUrl, kw, filterMode, cfg.searchUrlTemplate.isNotBlank())
    }

    internal data class DiscoveredSearchForm(
        val actionUrl: String,
        val method: String,
        val queryParamName: String,
        val extraFields: Map<String, String>,
        val charset: String
    )

    internal fun discoverSearchForm(html: String, pageUrl: String): DiscoveredSearchForm? {
        val doc = Jsoup.parse(html, pageUrl)
        val charset = detectHtmlCharsetHint(html)
        val knownNames = setOf(
            "q", "query", "key", "keyword", "keywords", "searchkey", "search",
            "wd", "word", "kw", "s", "title", "bookname", "searchvalue"
        )
        for (form in doc.select("form")) {
            val inputs = form.select("input")
            val queryInput = inputs.firstOrNull { inp ->
                val type = inp.attr("type").lowercase()
                val name = inp.attr("name").trim().lowercase()
                name.isNotEmpty() && (type == "search" || name in knownNames)
            } ?: inputs.firstOrNull { inp ->
                val type = inp.attr("type").lowercase()
                val name = inp.attr("name").trim()
                val placeholder = inp.attr("placeholder")
                name.isNotEmpty() && (type == "" || type == "text") &&
                    (placeholder.contains("搜") || placeholder.contains("书") || placeholder.contains("search", true))
            } ?: continue

            val paramName = queryInput.attr("name").trim()
            val rawAction = form.attr("action").trim()
            val actionUrl = if (rawAction.isBlank()) {
                pageUrl
            } else {
                LegadoRuleEvaluator.resolveUrl(pageUrl, rawAction)
            }
            if (!actionUrl.startsWith("http://", true) && !actionUrl.startsWith("https://", true)) continue
            val method = form.attr("method").trim().uppercase().ifBlank { "GET" }
            val extra = LinkedHashMap<String, String>()
            for (inp in inputs) {
                val n = inp.attr("name").trim()
                val t = inp.attr("type").lowercase()
                if (n.isNotEmpty() && n != paramName && t == "hidden") {
                    extra[n] = inp.attr("value")
                }
            }
            return DiscoveredSearchForm(
                actionUrl = actionUrl,
                method = if (method == "POST") "POST" else "GET",
                queryParamName = paramName,
                extraFields = extra,
                charset = charset
            )
        }
        return null
    }

    private fun detectHtmlCharsetHint(html: String): String {
        val head = html.take(1500).lowercase()
        return when {
            head.contains("charset=gbk") || head.contains("charset=\"gbk\"") ||
                head.contains("charset=gb2312") || head.contains("charset=\"gb2312\"") ||
                head.contains("charset=gb18030") -> "GBK"
            else -> "UTF-8"
        }
    }

    private fun trySubmitDiscoveredSearchForm(
        source: BookSourceEntity,
        homeHtml: String,
        homeUrl: String,
        keyword: String,
        baseUrl: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val form = discoverSearchForm(homeHtml, homeUrl) ?: return emptyList()
        val encodedKw = runCatching { URLEncoder.encode(keyword, form.charset) }.getOrDefault(keyword)
        val params = buildString {
            append(URLEncoder.encode(form.queryParamName, "UTF-8")).append('=').append(encodedKw)
            for ((k, v) in form.extraFields) {
                append('&')
                append(URLEncoder.encode(k, "UTF-8")).append('=')
                append(runCatching { URLEncoder.encode(v, form.charset) }.getOrDefault(v))
            }
        }
        val headers = SourceCookieStore.buildRequestHeaders(source.id, form.actionUrl, baseUrl)
        val searchResp = runCatching {
            if (form.method == "POST") {
                SourceHttpClient.postText(
                    url = form.actionUrl,
                    body = params,
                    contentType = "application/x-www-form-urlencoded; charset=${form.charset}",
                    headers = headers,
                    charsetHint = form.charset
                )
            } else {
                val sep = if (form.actionUrl.contains('?')) "&" else "?"
                SourceHttpClient.getText(
                    url = "${form.actionUrl}$sep$params",
                    headers = headers,
                    charsetHint = form.charset
                )
            }
        }.getOrNull() ?: return emptyList()

        if (searchResp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(source.id, searchResp.finalUrl.ifBlank { form.actionUrl }, searchResp.setCookies)
        }
        if (searchResp.code !in 200..299 || searchResp.bodyText.isBlank()) return emptyList()
        return parseWebsiteLinks(
            source = source,
            html = searchResp.bodyText,
            pageUrl = searchResp.finalUrl.ifBlank { form.actionUrl },
            keyword = keyword,
            filterMode = filterMode,
            serverSearched = true
        )
    }

    internal fun parseWebsiteLinks(
        source: BookSourceEntity,
        html: String,
        pageUrl: String,
        keyword: String,
        filterMode: SearchFilterMode,
        serverSearched: Boolean
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(html, pageUrl)
        val results = mutableListOf<OnlineBookResult>()
        val seenUrls = HashSet<String>()
        val listAll = keyword == "*" || keyword.isBlank()

        for (anchor in doc.select("a[href]")) {
            val absUrl = anchor.absUrl("href").trim()
            if (absUrl.isBlank() || !(absUrl.startsWith("http://") || absUrl.startsWith("https://"))) continue
            if (!seenUrls.add(absUrl)) continue

            val rawTitle = anchor.text().replace(Regex("""\s+"""), " ").trim()
                .ifBlank { anchor.attr("title").trim() }
                .ifBlank { absUrl.substringAfterLast('/').substringBefore('?') }
            if (rawTitle.length < 2 || rawTitle.length > 90) continue

            val lowerPath = absUrl.substringBefore('?').substringBefore('#').lowercase()
            val downloadExt = when {
                lowerPath.endsWith(".epub") -> "EPUB"
                lowerPath.endsWith(".txt") -> "TXT"
                else -> ""
            }

            // Skip common non-book navigation links unless direct TXT/EPUB download
            if (downloadExt.isEmpty() && isLikelyNavLink(rawTitle, absUrl)) continue

            val extractedAuthor = if (downloadExt.isNotEmpty()) "直连下载 ($downloadExt)" else "自定义网站"
            val matchAuthorArg = if (filterMode == SearchFilterMode.AUTHOR) extractedAuthor else source.name
            if (!listAll && !SearchResultFilter.matchesFilter(rawTitle, matchAuthorArg, keyword, filterMode, serverFiltered = serverSearched && results.size < 18)) {
                continue
            }

            val cleanTitle = rawTitle
                .removeSuffix(".txt").removeSuffix(".TXT")
                .removeSuffix(".epub").removeSuffix(".EPUB")
                .trim()
            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.CUSTOM_WEBSITE,
                    title = cleanTitle.ifBlank { rawTitle },
                    author = if (downloadExt.isNotEmpty()) "直连下载 ($downloadExt)" else "自定义网站",
                    bookUrl = absUrl,
                    tocUrl = absUrl,
                    intro = "来源站点：${source.name}",
                    lastChapter = if (downloadExt.isNotEmpty()) "直下 $downloadExt 文件" else "网页自动分章阅读",
                    downloadUrl = if (downloadExt.isNotEmpty()) absUrl else "",
                    downloadFormat = downloadExt
                )
            )
            if (results.size >= 30) break
        }

        // If the target page itself is a readable article/TOC page with no matching sub-links
        if (results.isEmpty() && filterMode != SearchFilterMode.AUTHOR && (listAll || doc.title().contains(keyword, ignoreCase = true))) {
            val pageTitle = doc.title().trim().ifBlank { source.name }
            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.CUSTOM_WEBSITE,
                    title = pageTitle,
                    author = "自定义网站",
                    bookUrl = pageUrl,
                    tocUrl = pageUrl,
                    intro = "直接解析该站点页面目录与正文"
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
        val headers = SourceCookieStore.buildRequestHeaders(source.id, target, source.baseUrl)
        val resp = SourceHttpClient.getText(target, headers = headers)
        if (resp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(source.id, resp.finalUrl.ifBlank { target }, resp.setCookies)
        }
        val analysis = if (resp.code in 200..299 && resp.bodyText.isNotBlank()) {
            WebBookExtractor.analyzeHtml(resp.bodyText, resp.finalUrl.ifBlank { target })
        } else {
            WebBookExtractor.analyzeUrl(target)
        }
        if (analysis.detectedChapters.isNotEmpty()) {
            return analysis.detectedChapters.mapIndexed { idx, ch ->
                OnlineChapterItem(index = idx, title = ch.title, url = ch.url)
            }
        }
        // Single-page article/book fallback
        return listOf(OnlineChapterItem(index = 0, title = analysis.title.ifBlank { "正文" }, url = target))
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val headers = SourceCookieStore.buildRequestHeaders(source.id, chapterUrl, source.baseUrl)
        val resp = SourceHttpClient.getText(chapterUrl, headers = headers)
        if (resp.setCookies.isNotEmpty()) {
            SourceCookieStore.absorbSetCookies(source.id, resp.finalUrl.ifBlank { chapterUrl }, resp.setCookies)
        }
        val analysis = WebBookExtractor.analyzeHtml(resp.bodyText, resp.finalUrl.ifBlank { chapterUrl })
        val paywallReason = PaywallDetector.detectReason(resp.code, resp.finalUrl.ifBlank { chapterUrl }, analysis.singlePageText)
        if (paywallReason != null) {
            throw PaywallStopException(paywallReason)
        }
        if (resp.code !in 200..299) {
            throw IllegalStateException("站点返回 HTTP ${resp.code}")
        }
        return analysis.singlePageText
    }

    private fun isLikelyNavLink(title: String, url: String): Boolean {
        val lower = title.lowercase()
        val navWords = setOf(
            "首页", "主页", "登录", "注册", "关于我们", "联系我们", "隐私政策",
            "返回顶部", "上一页", "下一页", "末页", "下载客户端", "home", "login", "register"
        )
        if (lower in navWords) return true
        val lowerUrl = url.lowercase()
        if (lowerUrl.contains("javascript:") || lowerUrl.contains("/login") || lowerUrl.contains("/register")) {
            return true
        }
        return false
    }
}
