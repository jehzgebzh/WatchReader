package com.watchreader.engine.web

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.watchreader.engine.source.CapturedSetCookie
import com.watchreader.engine.source.HttpTextResponse
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.source.SourceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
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

@Immutable
data class StoredWebCookie(
    val name: String,
    val value: String,
    val domain: String,
    val hostOnly: Boolean = true,
    val path: String = "/",
    val expiresAtMs: Long = Long.MAX_VALUE,
    val persistent: Boolean = false
) {
    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs <= nowMs
}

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

    private const val PREF_NAME = "watchreader_native_web_cookies"
    private const val KEY_COOKIES = "native_web_cookies_v1"
    private const val MAX_STORED_COOKIES = 256

    private val DOWNLOAD_EXTS = setOf("txt", "epub", "zip", "json", "apk", "pdf", "rar", "7z")
    private val SKIP_INPUT_TYPES = setOf("hidden", "submit", "button", "image", "reset", "file", "checkbox", "radio")
    private val SEARCH_HINTS = listOf("search", "query", "keyword", "q", "wd", "word", "key", "s", "搜", "查", "找")
    private val PREV_TEXT_PATTERNS = listOf("上一章", "上一页", "上章", "上页", "前一章", "前一页", "prev", "previous")
    private val NEXT_TEXT_PATTERNS = listOf("下一章", "下一页", "下章", "下页", "后一章", "后一页", "next")
    private val TOC_TEXT_PATTERNS = listOf("目录", "章节目录", "返回目录", "书页", "返回书页", "章节列表")
    private val NOISE_SELECTORS = "script, style, noscript, iframe, svg, canvas, footer, nav, .ad, .ads, .advert, #comment, .comment, .comments"

    private val COOKIE_DATE_PATTERNS = listOf(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEE, dd-MMM-yyyy HH:mm:ss zzz",
        "EEE, dd MMM yy HH:mm:ss zzz",
        "EEE, dd-MMM-yy HH:mm:ss zzz",
        "EEEE, dd-MMM-yy HH:mm:ss zzz",
        "EEE MMM d HH:mm:ss yyyy"
    )

    private val gson = Gson()
    private val cookieLock = Any()
    private var prefs: SharedPreferences? = null
    private var backingFile: File? = null

    // Keyed by "$domain|$path|$name" (RFC 6265 uniqueness tuple)
    private val storedCookies = ConcurrentHashMap<String, StoredWebCookie>()

    /**
     * Initializes disk persistence for zero-WebView browser cookies so login sessions survive
     * watch app restarts / background process kills while automatically pruning expired cookies.
     */
    fun init(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        synchronized(cookieLock) {
            prefs = sp
            backingFile = null
            loadCookiesFromJsonLocked(sp.getString(KEY_COOKIES, null), nowMs)
        }
    }

    /** File-backed initialization for pure-JVM restart persistence unit tests. */
    internal fun initWithStateFile(stateFile: File, nowMs: Long = System.currentTimeMillis()) {
        synchronized(cookieLock) {
            prefs = null
            backingFile = stateFile
            storedCookies.clear()
            val raw = if (stateFile.exists()) {
                runCatching { stateFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            } else null
            loadCookiesFromJsonLocked(raw, nowMs)
        }
    }

    /** Simulates process death in tests by clearing RAM state without deleting disk state. */
    internal fun resetInMemoryForTest() {
        synchronized(cookieLock) {
            prefs = null
            backingFile = null
            storedCookies.clear()
        }
    }

    fun clearSessionCookies() {
        synchronized(cookieLock) {
            storedCookies.clear()
            persistCookiesLocked()
        }
    }

    internal fun hostKey(url: String): String {
        return runCatching { URI(url.trim()).host?.lowercase(Locale.US).orEmpty() }
            .getOrDefault("")
    }

    internal fun extractRequestPath(url: String): String {
        val rawPath = runCatching { URI(url.trim()).rawPath }.getOrNull().orEmpty()
        return if (rawPath.startsWith("/")) rawPath else "/"
    }

    internal fun defaultCookiePath(url: String): String {
        val reqPath = extractRequestPath(url)
        if (reqPath.isEmpty() || !reqPath.startsWith("/")) return "/"
        val lastSlash = reqPath.lastIndexOf('/')
        return if (lastSlash <= 0) "/" else reqPath.substring(0, lastSlash)
    }

    internal fun pathMatches(requestPath: String, cookiePath: String): Boolean {
        val normReq = if (requestPath.startsWith("/")) requestPath else "/$requestPath"
        val normCookie = if (cookiePath.startsWith("/")) cookiePath else "/$cookiePath"
        if (normReq == normCookie) return true
        if (normReq.startsWith(normCookie)) {
            if (normCookie.endsWith("/")) return true
            if (normReq.length > normCookie.length && normReq[normCookie.length] == '/') return true
        }
        return false
    }

    internal fun domainMatches(requestHost: String, cookie: StoredWebCookie): Boolean {
        val req = requestHost.lowercase(Locale.US)
        val dom = cookie.domain.lowercase(Locale.US)
        if (req.isBlank() || dom.isBlank()) return false
        if (cookie.hostOnly) return req == dom
        return req == dom || req.endsWith(".$dom")
    }

    internal fun parseHttpDateToEpochMs(rawDate: String): Long? {
        val trimmed = rawDate.trim()
        if (trimmed.isEmpty()) return null
        val gmt = TimeZone.getTimeZone("GMT")
        for (pattern in COOKIE_DATE_PATTERNS) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = gmt
                    isLenient = true
                }.parse(trimmed)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /**
     * Parses a single RFC 6265 `Set-Cookie` header against the exact response URL that emitted it,
     * resolving `Domain`, `Path` (including RFC 6265 default-path), `Max-Age` (takes precedence over
     * `Expires`), and `Expires`.
     */
    fun parseSetCookie(
        responseUrl: String,
        rawSetCookie: String,
        nowMs: Long = System.currentTimeMillis()
    ): StoredWebCookie? {
        val reqHost = hostKey(responseUrl)
        if (reqHost.isBlank()) return null

        val segments = rawSetCookie.split(';')
        val firstPair = segments.firstOrNull()?.trim().orEmpty()
        val eq = firstPair.indexOf('=')
        if (eq <= 0) return null
        val name = firstPair.substring(0, eq).trim()
        val value = firstPair.substring(eq + 1).trim()
        if (name.isBlank()) return null

        var domainAttr: String? = null
        var pathAttr: String? = null
        var maxAgeSec: Long? = null
        var expiresMs: Long? = null

        for (i in 1 until segments.size) {
            val part = segments[i].trim()
            if (part.isEmpty()) continue
            val aEq = part.indexOf('=')
            if (aEq <= 0) continue
            val attrName = part.substring(0, aEq).trim().lowercase(Locale.US)
            val attrVal = part.substring(aEq + 1).trim()
            when (attrName) {
                "path" -> if (attrVal.startsWith("/")) pathAttr = attrVal
                "domain" -> {
                    val cleaned = attrVal.removePrefix(".").lowercase(Locale.US)
                    if (cleaned.isNotBlank()) domainAttr = cleaned
                }
                "max-age" -> {
                    val sec = attrVal.toLongOrNull()
                    if (sec != null) maxAgeSec = sec
                }
                "expires" -> {
                    val parsed = parseHttpDateToEpochMs(attrVal)
                    if (parsed != null) expiresMs = parsed
                }
            }
        }

        val effectiveDomain: String
        val hostOnly: Boolean
        if (domainAttr != null) {
            val isIp = reqHost.all { it.isDigit() || it == '.' || it == ':' }
            val validDomain = if (isIp) {
                reqHost == domainAttr
            } else {
                reqHost == domainAttr || reqHost.endsWith(".$domainAttr")
            }
            if (!validDomain) return null
            effectiveDomain = domainAttr
            hostOnly = isIp
        } else {
            effectiveDomain = reqHost
            hostOnly = true
        }

        val effectivePath = pathAttr ?: defaultCookiePath(responseUrl)

        val (finalExpiresAt, persistent) = when {
            value.equals("deleted", ignoreCase = true) || value.isEmpty() -> 0L to true
            maxAgeSec != null -> {
                if (maxAgeSec <= 0L) 0L to true
                else {
                    val deltaMs = if (maxAgeSec > Long.MAX_VALUE / 1000L) Long.MAX_VALUE - nowMs else maxAgeSec * 1000L
                    val target = if (nowMs > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else nowMs + deltaMs
                    target to true
                }
            }
            expiresMs != null -> expiresMs to true
            else -> Long.MAX_VALUE to false
        }

        return StoredWebCookie(
            name = name,
            value = value,
            domain = effectiveDomain,
            hostOnly = hostOnly,
            path = effectivePath,
            expiresAtMs = finalExpiresAt,
            persistent = persistent
        )
    }

    fun recordSetCookies(
        url: String,
        setCookies: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (setCookies.isEmpty()) return 0
        return recordCapturedSetCookies(
            entries = setCookies.map { CapturedSetCookie(responseUrl = url, headerValue = it) },
            nowMs = nowMs
        )
    }

    fun recordCapturedSetCookies(
        entries: List<CapturedSetCookie>,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (entries.isEmpty()) return 0
        var activeAdded = 0
        var mutated = false
        synchronized(cookieLock) {
            for (entry in entries) {
                val parsed = parseSetCookie(entry.responseUrl, entry.headerValue, nowMs) ?: continue
                val key = cookieStorageKey(parsed.domain, parsed.path, parsed.name)
                if (parsed.isExpiredAt(nowMs)) {
                    if (storedCookies.remove(key) != null) {
                        mutated = true
                    }
                } else {
                    storedCookies[key] = parsed
                    activeAdded++
                    mutated = true
                }
            }
            if (storedCookies.size > MAX_STORED_COOKIES) {
                pruneOverflowCookiesLocked(nowMs)
                mutated = true
            }
            if (mutated) {
                persistCookiesLocked()
            }
        }
        return activeAdded
    }

    fun getCookieHeaderForUrl(
        url: String,
        sourceId: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val merged = LinkedHashMap<String, String>()
        if (sourceId > 0L) {
            val saved = SourceCookieStore.getCredentials(sourceId)?.cookieHeader.orEmpty()
            SourceCookieStore.parseCookiePairs(saved).forEach { (k, v) -> merged[k] = v }
        } else {
            val domainSaved = SourceCookieStore.buildRequestHeaders(0L, url, url)["Cookie"].orEmpty()
            SourceCookieStore.parseCookiePairs(domainSaved).forEach { (k, v) -> merged[k] = v }
        }
        val reqHost = hostKey(url)
        val reqPath = extractRequestPath(url)
        if (reqHost.isNotBlank()) {
            var prunedExpired = false
            val matching = ArrayList<StoredWebCookie>()
            synchronized(cookieLock) {
                val iter = storedCookies.entries.iterator()
                while (iter.hasNext()) {
                    val cookie = iter.next().value
                    if (cookie.isExpiredAt(nowMs)) {
                        iter.remove()
                        prunedExpired = true
                    } else if (domainMatches(reqHost, cookie) && pathMatches(reqPath, cookie.path)) {
                        matching.add(cookie)
                    }
                }
                if (prunedExpired) {
                    persistCookiesLocked()
                }
            }
            // Shorter paths first so more specific paths override if the same cookie name exists
            matching.sortBy { it.path.length }
            matching.forEach { c -> merged[c.name] = c.value }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun getAllActiveCookiesForDomain(
        url: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val reqHost = hostKey(url)
        if (reqHost.isBlank()) return ""
        val merged = LinkedHashMap<String, String>()
        val matching = ArrayList<StoredWebCookie>()
        synchronized(cookieLock) {
            storedCookies.values.forEach { c ->
                if (!c.isExpiredAt(nowMs) && domainMatches(reqHost, c)) {
                    matching.add(c)
                }
            }
        }
        matching.sortBy { it.path.length }
        matching.forEach { c -> merged[c.name] = c.value }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun cookieStorageKey(domain: String, path: String, name: String): String {
        return "${domain.lowercase(Locale.US)}|$path|$name"
    }

    private fun pruneOverflowCookiesLocked(nowMs: Long) {
        val expiredKeys = storedCookies.entries.filter { it.value.isExpiredAt(nowMs) }.map { it.key }
        expiredKeys.forEach { storedCookies.remove(it) }
        while (storedCookies.size > MAX_STORED_COOKIES) {
            val oldest = storedCookies.entries.minByOrNull { it.value.expiresAtMs }?.key ?: break
            storedCookies.remove(oldest)
        }
    }

    private fun loadCookiesFromJsonLocked(raw: String?, nowMs: Long) {
        if (raw.isNullOrBlank()) return
        var pruned = false
        runCatching {
            val type = object : TypeToken<List<StoredWebCookie>>() {}.type
            val list: List<StoredWebCookie> = gson.fromJson(raw, type) ?: emptyList()
            for (c in list) {
                if (c.name.isBlank() || c.domain.isBlank()) continue
                if (c.isExpiredAt(nowMs)) {
                    pruned = true
                } else {
                    storedCookies[cookieStorageKey(c.domain, c.path, c.name)] = c
                }
            }
        }
        if (pruned) {
            persistCookiesLocked()
        }
    }

    private fun persistCookiesLocked() {
        val sp = prefs
        val file = backingFile
        if (sp == null && file == null) return
        runCatching {
            val json = gson.toJson(storedCookies.values.toList())
            if (sp != null) {
                sp.edit().putString(KEY_COOKIES, json).apply()
            }
            if (file != null) {
                file.parentFile?.mkdirs()
                file.writeText(json, StandardCharsets.UTF_8)
            }
        }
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
        val mergedPairs = LinkedHashMap<String, String>()
        SourceCookieStore.parseCookiePairs(getAllActiveCookiesForDomain(doc.url)).forEach { (k, v) -> mergedPairs[k] = v }
        SourceCookieStore.parseCookiePairs(getCookieHeaderForUrl(doc.url, sourceId)).forEach { (k, v) -> mergedPairs[k] = v }
        val cookieHeader = mergedPairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val cookiePairs = mergedPairs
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
        val capturedCount = if (resp.setCookieEntries.isNotEmpty()) {
            recordCapturedSetCookies(resp.setCookieEntries)
        } else {
            recordSetCookies(finalUrl, resp.setCookies)
        }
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
