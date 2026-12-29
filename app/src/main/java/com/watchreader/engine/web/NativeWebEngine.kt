package com.watchreader.engine.web

import androidx.compose.runtime.Immutable
import com.watchreader.engine.source.HttpTextResponse
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.source.SourceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Immutable
sealed interface NativeWebBlock {
    @Immutable
    data class Heading(val text: String, val level: Int = 2) : NativeWebBlock

    @Immutable
    data class Paragraph(val text: String) : NativeWebBlock

    @Immutable
    data class ImageItem(val alt: String, val url: String) : NativeWebBlock
}

@Immutable
data class NativeWebLink(
    val title: String,
    val url: String,
    val isDownloadableFile: Boolean = false,
    val fileExt: String = ""
)

@Immutable
data class NativeWebFormField(
    val name: String,
    val label: String,
    val type: String,
    val initialValue: String = "",
    val isPassword: Boolean = false
)

@Immutable
data class NativeWebForm(
    val id: String,
    val actionUrl: String,
    val method: String,
    val charset: String = "UTF-8",
    val isLoginForm: Boolean,
    val isSearchForm: Boolean,
    val fields: List<NativeWebFormField>,
    val hiddenFields: Map<String, String> = emptyMap(),
    val submitLabel: String = "提交"
)

@Immutable
data class NativeWebDocument(
    val url: String,
    val title: String,
    val blocks: List<NativeWebBlock>,
    val forms: List<NativeWebForm>,
    val links: List<NativeWebLink>,
    val prevPageUrl: String? = null,
    val nextPageUrl: String? = null,
    val tocUrl: String? = null,
    val detectedChaptersCount: Int = 0,
    val isAccessBlocked: Boolean = false,
    val blockReason: String = "",
    val capturedCookieCount: Int = 0,
    val fullPlainText: String = ""
)

data class NativeLoginSubmitResult(
    val success: Boolean,
    val finalUrl: String,
    val cookieHeader: String,
    val cookieCount: Int,
    val message: String,
    val responseDocument: NativeWebDocument? = null
)

/**
 * Pure-Kotlin zero-WebView native webpage rendering, form submission, and cookie engine.
 * Designed specifically so Huawei Watch 4 (HarmonyOS 4 with system WebView stripped) and all
 * Android 7-14 smartwatches can browse novel sites, submit search/login forms, paginate chapters,
 * view inline images on demand, and download files without ever instantiating `android.webkit.WebView`.
 */
object NativeWebEngine {

    private val DOWNLOAD_EXTS = setOf("txt", "epub", "zip", "json", "apk", "pdf", "rar", "7z")
    private val SKIP_INPUT_TYPES = setOf("hidden", "submit", "button", "image", "reset", "file", "checkbox", "radio")
    private val SEARCH_HINTS = listOf("search", "query", "keyword", "q", "wd", "word", "key", "s", "搜", "查", "找")
    private val PREV_TEXT_PATTERNS = listOf("上一章", "上一页", "上章", "上页", "前一章", "前一页", "prev", "previous")
    private val NEXT_TEXT_PATTERNS = listOf("下一章", "下一页", "下章", "下页", "后一章", "后一页", "next")
    private val TOC_TEXT_PATTERNS = listOf("目录", "章节目录", "返回目录", "书页", "返回书页", "章节列表")
    private val NOISE_SELECTORS = "script, style, noscript, iframe, svg, canvas, footer, nav, .ad, .ads, .advert, #comment, .comment, .comments"

    // Domain-scoped in-memory Cookie jar for zero-WebView browsing sessions
    private val domainCookies = ConcurrentHashMap<String, MutableMap<String, String>>()

    fun clearSessionCookies() {
        domainCookies.clear()
    }

    internal fun hostKey(url: String): String {
        return runCatching { URI(url.trim()).host?.lowercase(Locale.US).orEmpty() }
            .getOrDefault("")
            .removePrefix("www.")
    }

    fun recordSetCookies(url: String, setCookies: List<String>): Int {
        if (setCookies.isEmpty()) return 0
        val host = hostKey(url)
        if (host.isBlank()) return 0
        val jar = domainCookies.computeIfAbsent(host) { ConcurrentHashMap() }
        var added = 0
        for (raw in setCookies) {
            val firstPair = raw.substringBefore(';').trim()
            val eq = firstPair.indexOf('=')
            if (eq <= 0) continue
            val name = firstPair.substring(0, eq).trim()
            val value = firstPair.substring(eq + 1).trim()
            if (name.isBlank()) continue
            if (value.equals("deleted", ignoreCase = true) || value.isEmpty()) {
                jar.remove(name)
            } else {
                jar[name] = value
                added++
            }
        }
        return added
    }

    fun getCookieHeaderForUrl(url: String, sourceId: Long = 0L): String {
        val merged = LinkedHashMap<String, String>()
        if (sourceId > 0L) {
            val saved = SourceCookieStore.getCredentials(sourceId)?.cookieHeader.orEmpty()
            SourceCookieStore.parseCookiePairs(saved).forEach { (k, v) -> merged[k] = v }
        } else {
            val domainSaved = SourceCookieStore.buildRequestHeaders(0L, url, url)["Cookie"].orEmpty()
            SourceCookieStore.parseCookiePairs(domainSaved).forEach { (k, v) -> merged[k] = v }
        }
        val host = hostKey(url)
        if (host.isNotBlank()) {
            domainCookies[host]?.forEach { (k, v) -> merged[k] = v }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    suspend fun openUrl(
        url: String,
        refererUrl: String = "",
        sourceId: Long = 0L
    ): NativeWebDocument = withContext(Dispatchers.IO) {
        val cleanUrl = WebBookExtractor.normalizeInputUrl(url)
        val headers = buildHeaders(cleanUrl, refererUrl, sourceId)
        val resp = SourceHttpClient.getText(cleanUrl, headers = headers)
        processHttpResponse(cleanUrl, resp)
    }

    suspend fun submitForm(
        form: NativeWebForm,
        userFieldValues: Map<String, String>,
        refererUrl: String = "",
        sourceId: Long = 0L
    ): NativeWebDocument = withContext(Dispatchers.IO) {
        val combinedParams = LinkedHashMap<String, String>()
        form.hiddenFields.forEach { (k, v) -> combinedParams[k] = v }
        form.fields.forEach { f ->
            val v = userFieldValues[f.name] ?: f.initialValue
            combinedParams[f.name] = v
        }
        val charset = runCatching { Charset.forName(form.charset.ifBlank { "UTF-8" }) }
            .getOrDefault(StandardCharsets.UTF_8)
        val encodedPairs = combinedParams.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, charset.name())}=${URLEncoder.encode(v, charset.name())}"
        }

        val actionUrl = WebBookExtractor.normalizeInputUrl(form.actionUrl)
        val headers = buildHeaders(actionUrl, refererUrl, sourceId)
        val resp = if (form.method.equals("POST", ignoreCase = true)) {
            SourceHttpClient.postText(
                url = actionUrl,
                body = encodedPairs,
                contentType = "application/x-www-form-urlencoded; charset=${charset.name()}",
                headers = headers
            )
        } else {
            val targetUrl = appendQueryParams(actionUrl, encodedPairs)
            SourceHttpClient.getText(targetUrl, headers = headers)
        }
        processHttpResponse(actionUrl, resp)
    }

    /**
     * Submits a detected login form without WebView, merges any Set-Cookie headers with existing
     * domain cookies, and returns the resulting Cookie header ready for [SourceCookieStore].
     */
    suspend fun submitLoginForm(
        form: NativeWebForm,
        userFieldValues: Map<String, String>,
        refererUrl: String = "",
        sourceId: Long = 0L
    ): NativeLoginSubmitResult = withContext(Dispatchers.IO) {
        val doc = submitForm(
            form = form,
            userFieldValues = userFieldValues,
            refererUrl = refererUrl,
            sourceId = sourceId
        )
        val cookieHeader = getCookieHeaderForUrl(doc.url, sourceId)
        val cookiePairs = SourceCookieStore.parseCookiePairs(cookieHeader)
        when {
            doc.isAccessBlocked -> NativeLoginSubmitResult(
                success = false,
                finalUrl = doc.url,
                cookieHeader = cookieHeader,
                cookieCount = cookiePairs.size,
                message = "登录页需要人机验证或滑块（${doc.blockReason}），建议在手机浏览器登录后通过 Wi-Fi 助手同步 Cookie",
                responseDocument = doc
            )
            cookiePairs.isNotEmpty() -> NativeLoginSubmitResult(
                success = true,
                finalUrl = doc.url,
                cookieHeader = cookieHeader,
                cookieCount = cookiePairs.size,
                message = "免 WebView 表单提交成功，已获取 ${cookiePairs.size} 项 Cookie",
                responseDocument = doc
            )
            else -> NativeLoginSubmitResult(
                success = false,
                finalUrl = doc.url,
                cookieHeader = "",
                cookieCount = 0,
                message = "表单已提交但网站未返回登录 Cookie（可能需要 JS 加密或验证码），请用手机浏览器登录后通过 Wi-Fi 助手同步 Cookie",
                responseDocument = doc
            )
        }
    }

    /**
     * Downloads raw image bytes for on-demand inline image display in native Compose browser.
     */
    suspend fun fetchImageBytes(
        imageUrl: String,
        refererUrl: String = "",
        sourceId: Long = 0L,
        maxBytes: Int = 2 * 1024 * 1024
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cleanUrl = imageUrl.trim()
        if (!(cleanUrl.startsWith("http://", true) || cleanUrl.startsWith("https://", true))) {
            return@withContext null
        }
        val headers = buildHeaders(cleanUrl, refererUrl, sourceId)
        val reqBuilder = Request.Builder()
            .url(cleanUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 11; WatchReader) Mobile Safari/537.36")
        headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v) }
        runCatching {
            SourceHttpClient.client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) return@use null
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > maxBytes) null else bytes
            }
        }.getOrNull()
    }

    private fun buildHeaders(url: String, refererUrl: String, sourceId: Long): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        val cookie = getCookieHeaderForUrl(url, sourceId)
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        if (refererUrl.startsWith("http://", true) || refererUrl.startsWith("https://", true)) {
            headers["Referer"] = refererUrl
        }
        return headers
    }

    private fun appendQueryParams(baseUrl: String, encodedQuery: String): String {
        if (encodedQuery.isBlank()) return baseUrl
        val noHash = baseUrl.substringBefore('#')
        val sep = if (noHash.contains('?')) '&' else '?'
        return "$noHash$sep$encodedQuery"
    }

    private fun processHttpResponse(requestUrl: String, resp: HttpTextResponse): NativeWebDocument {
        val finalUrl = resp.finalUrl.ifBlank { requestUrl }
        val capturedCount = recordSetCookies(finalUrl, resp.setCookies)
        if (resp.code == 401 || resp.code == 403 || resp.code == 429) {
            return NativeWebDocument(
                url = finalUrl,
                title = "访问受限 (HTTP ${resp.code})",
                blocks = emptyList(),
                forms = emptyList(),
                links = emptyList(),
                isAccessBlocked = true,
                blockReason = "网站返回 HTTP ${resp.code}（需要登录、验证码或存在访问频率限制）",
                capturedCookieCount = capturedCount
            )
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("网页打开失败 (HTTP ${resp.code})")
        }
        return parseHtml(finalUrl, resp.bodyText, capturedCount)
    }

    /**
     * Pure JVM-testable HTML -> Native Compose blocks + forms + pagination + clickable links parser.
     */
    fun parseHtml(pageUrl: String, html: String, capturedCookieCount: Int = 0): NativeWebDocument {
        val analysis = WebBookExtractor.analyzeHtml(html, pageUrl)
        val doc = Jsoup.parse(html, pageUrl)

        val forms = extractForms(doc, pageUrl)
        val (prevUrl, nextUrl, tocUrl) = extractPaginationLinks(doc, pageUrl)
        val links = extractNavigableLinks(doc, pageUrl)
        val blocks = extractReadableBlocks(doc, analysis)

        return NativeWebDocument(
            url = analysis.pageUrl.ifBlank { pageUrl },
            title = analysis.title.ifBlank { pageUrl },
            blocks = blocks,
            forms = forms,
            links = links,
            prevPageUrl = prevUrl,
            nextPageUrl = nextUrl,
            tocUrl = tocUrl,
            detectedChaptersCount = analysis.detectedChapters.size,
            isAccessBlocked = analysis.isAccessBlocked,
            blockReason = analysis.blockReason,
            capturedCookieCount = capturedCookieCount,
            fullPlainText = analysis.singlePageText
        )
    }

    private fun extractForms(doc: Document, pageUrl: String): List<NativeWebForm> {
        val out = mutableListOf<NativeWebForm>()
        val formElements = doc.select("form")
        for ((idx, formEl) in formElements.withIndex()) {
            val rawAction = formEl.absUrl("action").ifBlank { pageUrl }.trim()
            if (!(rawAction.startsWith("http://", true) || rawAction.startsWith("https://", true))) continue
            val method = formEl.attr("method").trim().uppercase(Locale.US).ifBlank { "GET" }
            val charset = formEl.attr("accept-charset").trim().substringBefore(' ').substringBefore(',').ifBlank { "UTF-8" }

            val visibleFields = mutableListOf<NativeWebFormField>()
            val hiddenFields = LinkedHashMap<String, String>()
            var hasPassword = false
            var submitLabel = ""

            for (input in formEl.select("input, textarea")) {
                val tag = input.tagName().lowercase(Locale.US)
                val type = if (tag == "textarea") "text" else input.attr("type").trim().lowercase(Locale.US).ifBlank { "text" }
                val name = input.attr("name").trim()
                val value = input.attr("value").trim()

                if (type == "submit" || type == "button") {
                    if (submitLabel.isBlank()) submitLabel = value.ifBlank { input.text().trim() }
                    continue
                }
                if (type == "hidden") {
                    if (name.isNotBlank()) hiddenFields[name] = value
                    continue
                }
                if (type in SKIP_INPUT_TYPES) continue
                if (name.isBlank()) continue

                val isPass = type == "password"
                if (isPass) hasPassword = true
                val label = input.attr("placeholder").trim()
                    .ifBlank { input.attr("aria-label").trim() }
                    .ifBlank { findLabelForInput(formEl, input.id()) }
                    .ifBlank { name }
                visibleFields.add(
                    NativeWebFormField(
                        name = name,
                        label = label.take(28),
                        type = type,
                        initialValue = value,
                        isPassword = isPass
                    )
                )
                if (visibleFields.size >= 4) break
            }

            if (visibleFields.isEmpty()) continue
            if (submitLabel.isBlank()) {
                submitLabel = formEl.select("button[type=submit], button").firstOrNull()?.text()?.trim().orEmpty()
            }

            val formTextHint = (rawAction + " " + visibleFields.joinToString(" ") { "${it.name} ${it.label} ${it.type}" } + " " + submitLabel)
                .lowercase(Locale.US)
            val isLogin = hasPassword || formTextHint.contains("login") || formTextHint.contains("signin") || formTextHint.contains("登录")
            val isSearch = !isLogin && (
                visibleFields.any { it.type == "search" } ||
                    SEARCH_HINTS.any { hint -> formTextHint.contains(hint) } ||
                    visibleFields.size == 1
                )

            if (!isLogin && !isSearch) continue

            out.add(
                NativeWebForm(
                    id = "form_${idx}_${rawAction.hashCode()}",
                    actionUrl = rawAction,
                    method = if (method == "POST") "POST" else "GET",
                    charset = charset,
                    isLoginForm = isLogin,
                    isSearchForm = isSearch,
                    fields = visibleFields,
                    hiddenFields = hiddenFields,
                    submitLabel = submitLabel.take(12).ifBlank { if (isLogin) "表单登录" else "站内搜索" }
                )
            )
            if (out.size >= 3) break
        }
        // Prefer search form first in browser; callers looking for login can filter `isLoginForm`
        return out.sortedByDescending { it.isSearchForm }
    }

    private fun findLabelForInput(formEl: Element, id: String): String {
        if (id.isBlank()) return ""
        return runCatching {
            formEl.select("label[for=$id]").firstOrNull()?.text()?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun extractPaginationLinks(doc: Document, pageUrl: String): Triple<String?, String?, String?> {
        var prev: String? = null
        var next: String? = null
        var toc: String? = null

        for (a in doc.select("a[href]")) {
            val href = a.absUrl("href").trim()
            if (!(href.startsWith("http://", true) || href.startsWith("https://", true))) continue
            if (href.equals(pageUrl, ignoreCase = true)) continue
            val text = a.text().replace(Regex("\\s+"), "").trim().lowercase(Locale.US)
            if (text.isBlank() || text.length > 14) continue

            if (prev == null && PREV_TEXT_PATTERNS.any { text == it || text.contains(it) }) {
                prev = href
            } else if (next == null && NEXT_TEXT_PATTERNS.any { text == it || text.contains(it) }) {
                next = href
            } else if (toc == null && TOC_TEXT_PATTERNS.any { text == it || text.contains(it) }) {
                toc = href
            }
            if (prev != null && next != null && toc != null) break
        }
        return Triple(prev, next, toc)
    }

    private fun extractNavigableLinks(doc: Document, pageUrl: String): List<NativeWebLink> {
        val seen = LinkedHashSet<String>()
        val links = mutableListOf<NativeWebLink>()
        for (a in doc.select("a[href]")) {
            val absUrl = a.absUrl("href").trim()
            if (!(absUrl.startsWith("http://", true) || absUrl.startsWith("https://", true))) continue
            if (absUrl.equals(pageUrl, ignoreCase = true)) continue
            val cleanTitle = a.text().replace(Regex("\\s+"), " ").trim()
            if (cleanTitle.length < 2 || cleanTitle.length > 64) continue
            if (!seen.add(absUrl)) continue

            val pathPart = absUrl.substringBefore('?').substringBefore('#')
            val ext = pathPart.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.US)
            val isDownloadable = ext in DOWNLOAD_EXTS
            links.add(
                NativeWebLink(
                    title = cleanTitle,
                    url = absUrl,
                    isDownloadableFile = isDownloadable,
                    fileExt = if (isDownloadable) ext else ""
                )
            )
            if (links.size >= 40) break
        }
        return links.sortedByDescending { it.isDownloadableFile }
    }

    private fun extractReadableBlocks(doc: Document, analysis: WebPageAnalysis): List<NativeWebBlock> {
        val blocks = mutableListOf<NativeWebBlock>()
        val seenImages = LinkedHashSet<String>()

        // 1. Clean prose paragraphs from WebBookExtractor's battle-tested extractor
        if (analysis.singlePageText.isNotBlank()) {
            val lines = analysis.singlePageText
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            for ((i, line) in lines.withIndex()) {
                if (i == 0 && line.length <= 40 && !line.endsWith("。") && !line.endsWith("”")) {
                    blocks.add(NativeWebBlock.Heading(line, level = 1))
                } else {
                    blocks.add(NativeWebBlock.Paragraph(line))
                }
                if (blocks.size >= 80) break
            }
        }

        // 2. Fallback to cleaned DOM headings & paragraphs if page is a portal/search-result page
        if (blocks.isEmpty()) {
            val cloned = doc.clone()
            cloned.select(NOISE_SELECTORS).remove()
            for (el in cloned.select("h1, h2, h3, p")) {
                val t = el.text().replace(Regex("\\s+"), " ").trim()
                if (t.length < 4) continue
                val tag = el.tagName().lowercase(Locale.US)
                if (tag.startsWith("h")) {
                    blocks.add(NativeWebBlock.Heading(t.take(80), level = tag.substring(1).toIntOrNull() ?: 2))
                } else {
                    blocks.add(NativeWebBlock.Paragraph(t.take(400)))
                }
                if (blocks.size >= 30) break
            }
        }

        // 3. Collect up to 6 meaningful content images (skip tiny icons/avatars/tracking pixels)
        val clonedForImg = doc.clone()
        clonedForImg.select(NOISE_SELECTORS).remove()
        val imgContainer = clonedForImg.select("article, main, #content, .content, .chapter-content, body").firstOrNull()
        if (imgContainer != null) {
            for (img in imgContainer.select("img[src], img[data-src]")) {
                val src = img.absUrl("data-src").ifBlank { img.absUrl("src") }.trim()
                if (!(src.startsWith("http://", true) || src.startsWith("https://", true))) continue
                val lowerSrc = src.lowercase(Locale.US)
                if (lowerSrc.contains("avatar") || lowerSrc.contains("icon") || lowerSrc.contains("logo") ||
                    lowerSrc.contains("qrcode") || lowerSrc.endsWith(".svg") || lowerSrc.endsWith(".ico")
                ) continue
                val wAttr = img.attr("width").toIntOrNull() ?: 999
                val hAttr = img.attr("height").toIntOrNull() ?: 999
                if (wAttr < 64 || hAttr < 64) continue
                if (!seenImages.add(src)) continue
                val alt = img.attr("alt").trim().ifBlank { "网页图片 ${seenImages.size}" }
                blocks.add(NativeWebBlock.ImageItem(alt = alt.take(30), url = src))
                if (seenImages.size >= 6) break
            }
        }
        return blocks
    }
}
