package com.watchreader.engine.web

import com.watchreader.engine.local.ChapterRegexMatcher
import com.watchreader.engine.source.LegadoRuleEvaluator
import com.watchreader.engine.source.SourceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WebChapterLink(
    val index: Int,
    val title: String,
    val url: String
)

data class LiteWebLink(
    val title: String,
    val url: String,
    val isDownloadableFile: Boolean = false,
    val fileExt: String = ""
)

data class LiteWebPage(
    val url: String,
    val title: String,
    val previewText: String,
    val links: List<LiteWebLink>,
    val detectedChaptersCount: Int,
    val isAccessBlocked: Boolean = false,
    val blockReason: String = ""
)

data class WebPageAnalysis(
    val pageUrl: String,
    val title: String,
    val summary: String,
    val singlePageText: String,
    val singlePageCharCount: Int,
    val inlineChapterCount: Int,
    val detectedChapters: List<WebChapterLink>,
    val isAccessBlocked: Boolean = false,
    val blockReason: String = ""
)

data class WebDownloadProgress(
    val completed: Int,
    val total: Int,
    val currentTitle: String,
    val succeeded: Int
)

data class WebDownloadResult(
    val file: File,
    val title: String,
    val savedChapters: Int,
    val skippedChapters: Int,
    val stoppedReason: String? = null
)

sealed class ResumableChapterDownloadOutcome {
    data class Completed(
        val result: WebDownloadResult
    ) : ResumableChapterDownloadOutcome()

    data class StoppedWithCheckpoint(
        val checkpoint: BookChapterDownloadCheckpoint,
        val reason: String
    ) : ResumableChapterDownloadOutcome()
}

/**
 * Pure-Kotlin reader-mode web extractor & chapter packager:
 * - Extracts clean main article text via readability density scoring
 * - Generates a concise summary header and detects inline chapters
 * - Detects chapter directory links (regex + container link clustering)
 * - Politely downloads selected chapters into a single offline UTF-8 TXT book
 * - Respects login/CAPTCHA/rate-limit walls (stops and reports clearly without bypassing)
 */
object WebBookExtractor {

    const val MAX_BATCH_CHAPTERS = 10_000
    const val DOWNLOAD_ALL_CHAPTERS = 0
    private const val POLITE_DELAY_MS = 220L

    private val CHAPTER_TITLE_REGEX = Regex(
        """(第\s*[0-9零一二两三四五六七八九十百千万]+\s*[章回节卷篇集部话幕])|""" +
            """(^(?:chapter|chap\.?|ch\.?)\s*\d+)|""" +
            """(^卷\s*[0-9一二三四五六七八九十]+)|""" +
            """(^(?:序章|序言|前言|楔子|引子|尾声|番外|后记|终章))|""" +
            """(^\d{1,4}[\.、\s　]+\S{2,30}$)""",
        RegexOption.IGNORE_CASE
    )

    private val NAV_NOISE_TITLES = setOf(
        "首页", "主页", "返回首页", "上一页", "下一页", "上一章", "下一章", "目录", "返回目录",
        "登录", "注册", "书架", "加入书架", "推荐", "排行", "排行榜", "分类", "搜索", "联系我们",
        "关于我们", "隐私政策", "免责声明", "客户端", "下载app", "报错", "举报", "投诉", "评论",
        "home", "next", "prev", "previous", "login", "register", "sign in", "menu", "search"
    )

    private val BLOCK_SIGNATURES = listOf(
        "just a moment...",
        "checking your browser",
        "cf-turnstile",
        "g-recaptcha",
        "h-captcha",
        "verify you are human",
        "请完成安全验证",
        "人机验证",
        "滑块验证",
        "captcha"
    )

    private val LITE_DOWNLOAD_EXTS = setOf("txt", "epub", "zip", "json", "apk", "pdf", "rar", "7z")

    /**
     * Pure-HTTP zero-WebView interactive page fetcher for watches where the OS has no active
     * system WebView provider (e.g. Huawei HarmonyOS 4 watches blocking third-party WebViews).
     * Extracts clean readable preview text + clickable navigable/downloadable links.
     */
    suspend fun browseLiteUrl(url: String): LiteWebPage = withContext(Dispatchers.IO) {
        val cleanUrl = normalizeInputUrl(url)
        val resp = SourceHttpClient.getText(cleanUrl)
        val finalUrl = resp.finalUrl.ifBlank { cleanUrl }
        if (resp.code == 401 || resp.code == 403 || resp.code == 429) {
            return@withContext LiteWebPage(
                url = finalUrl,
                title = "访问受限 (HTTP ${resp.code})",
                previewText = "",
                links = emptyList(),
                detectedChaptersCount = 0,
                isAccessBlocked = true,
                blockReason = "该网站返回 HTTP ${resp.code}（需要登录或存在访问限制）"
            )
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("网页打开失败 (HTTP ${resp.code})")
        }
        parseLiteWebPage(finalUrl, resp.bodyText)
    }

    internal fun parseLiteWebPage(pageUrl: String, html: String): LiteWebPage {
        val analysis = analyzeHtml(html, pageUrl)
        val doc = Jsoup.parse(html, pageUrl)
        val seenUrls = LinkedHashSet<String>()
        val links = mutableListOf<LiteWebLink>()

        for (a in doc.select("a[href]")) {
            val absUrl = a.absUrl("href").trim()
            if (!(absUrl.startsWith("http://", true) || absUrl.startsWith("https://", true))) continue
            if (absUrl.equals(pageUrl, ignoreCase = true)) continue
            val cleanTitle = a.text().replace(Regex("\\s+"), " ").trim()
            if (cleanTitle.length < 2 || cleanTitle.length > 60) continue
            if (!seenUrls.add(absUrl)) continue

            val pathPart = absUrl.substringBefore('?').substringBefore('#')
            val ext = pathPart.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.US)
            val isDownloadable = ext in LITE_DOWNLOAD_EXTS
            links.add(
                LiteWebLink(
                    title = cleanTitle,
                    url = absUrl,
                    isDownloadableFile = isDownloadable,
                    fileExt = if (isDownloadable) ext else ""
                )
            )
            if (links.size >= 36) break
        }

        // Prioritize downloadable resource links first, then chapter/article links
        val orderedLinks = links.sortedByDescending { it.isDownloadableFile }
        val preview = analysis.singlePageText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(18)
            .joinToString("\n")
            .take(900)

        return LiteWebPage(
            url = analysis.pageUrl.ifBlank { pageUrl },
            title = analysis.title.ifBlank { pageUrl },
            previewText = preview.ifBlank { analysis.summary },
            links = orderedLinks,
            detectedChaptersCount = analysis.detectedChapters.size,
            isAccessBlocked = analysis.isAccessBlocked,
            blockReason = analysis.blockReason
        )
    }

    /**
     * Builds full request headers for web scraping & chapter downloads:
     * merges persisted zero-WebView/book-source cookies, optional WebView CookieManager cookies,
     * and an automatic Referer header to pass anti-hotlink checks on novel websites.
     */
    fun buildFetchHeaders(
        url: String,
        refererUrl: String = "",
        sourceId: Long = 0L,
        extraHeaders: Map<String, String> = emptyMap()
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) headers[k] = v
        }
        val cookiePairs = LinkedHashMap<String, String>()
        val nativeCookie = NativeWebEngine.getCookieHeaderForUrl(url, sourceId)
        if (nativeCookie.isNotBlank()) {
            com.watchreader.engine.source.SourceCookieStore.parseCookiePairs(nativeCookie)
                .forEach { (k, v) -> cookiePairs[k] = v }
        }
        val existingCookieKey = headers.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }
        if (existingCookieKey != null) {
            com.watchreader.engine.source.SourceCookieStore.parseCookiePairs(headers[existingCookieKey].orEmpty())
                .forEach { (k, v) -> cookiePairs[k] = v }
            if (existingCookieKey != "Cookie") headers.remove(existingCookieKey)
        }
        if (cookiePairs.isNotEmpty()) {
            headers["Cookie"] = cookiePairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
        if (headers.keys.none { it.equals("Referer", ignoreCase = true) }) {
            val cleanRef = refererUrl.trim().substringBefore('#')
            if (cleanRef.startsWith("http://", true) || cleanRef.startsWith("https://", true)) {
                headers["Referer"] = cleanRef
            } else {
                val origin = runCatching {
                    val u = URI(url.trim())
                    if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}/" else ""
                }.getOrDefault("")
                if (origin.isNotBlank()) headers["Referer"] = origin
            }
        }
        return headers
    }

    /**
     * Sanitizes raw scraped/user URLs before passing to OkHttp so stray spaces, brackets, or
     * control characters never crash `Request.Builder().url(...)` with `IllegalArgumentException`.
     */
    fun sanitizeHttpUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
            .replace("\r", "")
            .replace("\n", "")
            .replace("\t", "")
        if (trimmed.isEmpty()) return trimmed
        return trimmed
            .replace(" ", "%20")
            .replace("[", "%5B")
            .replace("]", "%5D")
            .replace("|", "%7C")
            .replace("<", "%3C")
            .replace(">", "%3E")
            .replace("\"", "%22")
            .replace("{", "%7B")
            .replace("}", "%7D")
            .replace("^", "%5E")
            .replace("`", "%60")
    }

    /**
     * Fetches a webpage with full Cookie/Referer headers, absorbs returned Set-Cookie entries,
     * and automatically follows up to [maxMetaRedirects] lightweight HTML `<meta refresh>` or
     * inline JS redirect shells (e.g., Bing `/ck/a` or novel-site jump pages).
     */
    suspend fun fetchFollowingRedirects(
        url: String,
        refererUrl: String = "",
        sourceId: Long = 0L,
        extraHeaders: Map<String, String> = emptyMap(),
        maxMetaRedirects: Int = 2
    ): com.watchreader.engine.source.HttpTextResponse = withContext(Dispatchers.IO) {
        var currentUrl = sanitizeHttpUrl(NativeWebEngine.unwrapSearchResultUrl(normalizeInputUrl(url)))
        var currentReferer = sanitizeHttpUrl(refererUrl)
        var resp = SourceHttpClient.getText(
            currentUrl,
            headers = buildFetchHeaders(currentUrl, currentReferer, sourceId, extraHeaders)
        )
        absorbResponseCookies(currentUrl, resp)

        var hops = 0
        while (hops < maxMetaRedirects && resp.code in 200..299 && resp.bodyText.isNotBlank()) {
            val baseUrl = resp.finalUrl.ifBlank { currentUrl }
            val nextUrl = extractRedirectUrl(resp.bodyText, baseUrl)
                ?.let { sanitizeHttpUrl(NativeWebEngine.unwrapSearchResultUrl(it)) }
            if (nextUrl.isNullOrBlank() || nextUrl.equals(baseUrl, ignoreCase = true)) break
            currentReferer = baseUrl
            currentUrl = nextUrl
            resp = SourceHttpClient.getText(
                currentUrl,
                headers = buildFetchHeaders(currentUrl, currentReferer, sourceId, extraHeaders)
            )
            absorbResponseCookies(currentUrl, resp)
            hops++
        }
        resp
    }

    private fun absorbResponseCookies(
        requestUrl: String,
        resp: com.watchreader.engine.source.HttpTextResponse
    ) {
        if (resp.setCookieEntries.isNotEmpty()) {
            NativeWebEngine.recordCapturedSetCookies(resp.setCookieEntries)
        } else if (resp.setCookies.isNotEmpty()) {
            NativeWebEngine.recordSetCookies(resp.finalUrl.ifBlank { requestUrl }, resp.setCookies)
        }
    }

    suspend fun analyzeUrl(
        url: String,
        refererUrl: String = "",
        sourceId: Long = 0L,
        extraHeaders: Map<String, String> = emptyMap()
    ): WebPageAnalysis = withContext(Dispatchers.IO) {
        val cleanUrl = NativeWebEngine.unwrapSearchResultUrl(normalizeInputUrl(url))
        val resp = fetchFollowingRedirects(
            url = cleanUrl,
            refererUrl = refererUrl,
            sourceId = sourceId,
            extraHeaders = extraHeaders
        )
        if (resp.code == 401 || resp.code == 403 || resp.code == 429) {
            return@withContext WebPageAnalysis(
                pageUrl = resp.finalUrl.ifBlank { cleanUrl },
                title = "访问受限",
                summary = "",
                singlePageText = "",
                singlePageCharCount = 0,
                inlineChapterCount = 0,
                detectedChapters = emptyList(),
                isAccessBlocked = true,
                blockReason = "目标网页返回 HTTP ${resp.code}（需要登录或限制访问）"
            )
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("网页加载失败 HTTP ${resp.code}")
        }
        analyzeHtml(resp.bodyText, resp.finalUrl.ifBlank { cleanUrl })
    }

    fun analyzeHtml(html: String, pageUrl: String): WebPageAnalysis {
        val doc = Jsoup.parse(html, pageUrl)
        val rawLower = html.lowercase()
        val rawTitle = extractCleanTitle(doc, pageUrl)

        val blocked = isLikelyChallengePage(doc, rawLower)
        if (blocked) {
            return WebPageAnalysis(
                pageUrl = pageUrl,
                title = rawTitle,
                summary = "",
                singlePageText = "",
                singlePageCharCount = 0,
                inlineChapterCount = 0,
                detectedChapters = emptyList(),
                isAccessBlocked = true,
                blockReason = "该网页触发了人机校验或登录验证，请先在页面确认可正常阅读后再提取"
            )
        }

        // Detect directory links BEFORE stripping structural elements
        val chapters = detectChapterLinks(doc.clone(), pageUrl)

        // Extract main article text (with deep fallback for JS-embedded / short / non-standard chapter pages)
        val standardText = extractMainReadableText(doc.clone())
        val mainText = if (standardText.length >= 30) {
            standardText
        } else {
            val deep = extractDeepChapterContent(html, pageUrl, aggressive = false)
            if (deep.length > standardText.length) deep else standardText
        }
        val inlineChapters = countInlineChapters(mainText)
        val summary = buildSummary(doc, mainText, chapters)

        return WebPageAnalysis(
            pageUrl = pageUrl,
            title = rawTitle,
            summary = summary,
            singlePageText = mainText,
            singlePageCharCount = mainText.length,
            inlineChapterCount = inlineChapters,
            detectedChapters = chapters
        )
    }

    fun saveSinglePageAsTxt(
        analysis: WebPageAnalysis,
        destDir: File,
        customTitle: String = ""
    ): File {
        if (analysis.isAccessBlocked) {
            throw IllegalStateException(analysis.blockReason.ifBlank { "网页受限，无法提取" })
        }
        val body = analysis.singlePageText.trim()
        if (body.length < 30) {
            throw IllegalStateException("当前页面未检测到足够的正文内容（少于30字），若为目录页请点「识别目录下载」")
        }

        val finalTitle = customTitle.trim().ifBlank { analysis.title }.ifBlank { "网页收藏" }
        val file = buildSafeTxtFile(destDir, finalTitle)
        val formatted = buildString {
            append(buildHeaderBlock(finalTitle, analysis.pageUrl, analysis.summary, chapterCount = maxOf(1, analysis.inlineChapterCount)))
            append("\n\n")
            if (analysis.inlineChapterCount == 0) {
                append("第1章 ").append(finalTitle).append("\n\n")
            }
            append(body)
            append("\n")
        }
        file.parentFile?.mkdirs()
        file.writeText(formatted, StandardCharsets.UTF_8)
        return file
    }

    internal fun normalizeChapterUrlKey(url: String): String {
        val clean = url.trim().substringBefore('#').trimEnd('/')
        return runCatching {
            val u = URI(clean)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.lowercase().orEmpty()
            val path = u.rawPath.orEmpty().trimEnd('/')
            val query = u.rawQuery?.let { "?$it" }.orEmpty()
            if (scheme.isNotBlank() && host.isNotBlank()) "$scheme://$host$path$query" else clean
        }.getOrDefault(clean)
    }

    /**
     * Deduplicates chapter links while preserving true reading order:
     * - Removes duplicate URLs (ignoring `#fragment` and trailing `/`).
     * - Detects common Chinese novel-site "最新章节" preview blocks at the top of a TOC (where
     *   recent chapters appear first and then reappear in order inside the main chapter list) and
     *   keeps the later main-TOC occurrence so chapters never end up scrambled as `[100, 99, 1, 2...]`.
     */
    fun deduplicateChapterLinks(chapters: List<WebChapterLink>): List<WebChapterLink> {
        if (chapters.size <= 1) return chapters
        val keyed = chapters.map { ch -> normalizeChapterUrlKey(ch.url) to ch }
        val occurrences = HashMap<String, MutableList<Int>>()
        keyed.forEachIndexed { idx, (key, _) ->
            occurrences.computeIfAbsent(key) { mutableListOf() }.add(idx)
        }
        // Any duplicate that appears in the first 15 entries AND reappears later (index >= 1) is a
        // classic "最新章节置顶" preview duplicate — drop the early preview and keep the later main TOC slot.
        val previewWindow = minOf(15, chapters.size / 2)
        val dropIndices = HashSet<Int>()
        for ((_, positions) in occurrences) {
            if (positions.size <= 1) continue
            val first = positions.first()
            val last = positions.last()
            if (first < previewWindow && last > first) {
                // Keep the last occurrence (main TOC order), drop earlier preview duplicates
                for (p in positions) {
                    if (p != last) dropIndices.add(p)
                }
            } else {
                // Normal duplicate inside main list: keep the first occurrence
                for (p in positions) {
                    if (p != first) dropIndices.add(p)
                }
            }
        }
        val out = ArrayList<WebChapterLink>(chapters.size - dropIndices.size)
        keyed.forEachIndexed { idx, (_, ch) ->
            if (idx !in dropIndices) {
                out.add(ch.copy(index = out.size))
            }
        }
        return out
    }

    /**
     * Resolves the chapter slice to download: `maxChapters <= 0` ([DOWNLOAD_ALL_CHAPTERS]) selects
     * ALL detected directory chapters (up to [MAX_BATCH_CHAPTERS] safety cap), deduplicated in reading order.
     */
    internal fun resolveTargetChapters(
        chapters: List<WebChapterLink>,
        maxChapters: Int
    ): List<WebChapterLink> {
        if (chapters.isEmpty()) return emptyList()
        val deduped = deduplicateChapterLinks(chapters)
        val limit = if (maxChapters <= 0) {
            minOf(deduped.size, MAX_BATCH_CHAPTERS)
        } else {
            maxChapters.coerceIn(1, MAX_BATCH_CHAPTERS)
        }
        return deduped.take(limit)
    }

    /**
     * Resumable chapter-level batch downloader backed by [BookChapterDownloadStore] + a persistent
     * `.body.part` append file.
     * - On manual pause, network failure (3 consecutive chapter failures), HTTP 401/403/429,
     *   CAPTCHA, paywall, IO error, or coroutine cancellation/process kill, preserves exact
     *   `nextChapterIndex` and `.body.part` on disk and returns [ResumableChapterDownloadOutcome.StoppedWithCheckpoint].
     * - Calling again with the saved checkpoint resumes seamlessly from `nextChapterIndex` without
     *   re-downloading earlier chapters.
     */
    suspend fun downloadChaptersResumable(
        title: String,
        sourceUrl: String,
        summaryHint: String,
        chapters: List<WebChapterLink>,
        maxChapters: Int,
        destDir: File,
        existingCheckpoint: BookChapterDownloadCheckpoint? = null,
        sourceId: Long = 0L,
        extraHeaders: Map<String, String> = emptyMap(),
        politeDelayMs: Long = POLITE_DELAY_MS,
        isCancelled: () -> Boolean = { false },
        onProgress: (WebDownloadProgress) -> Unit = {}
    ): ResumableChapterDownloadOutcome = withContext(Dispatchers.IO) {
        val cleanTitle = (existingCheckpoint?.title ?: title).trim().ifBlank { "网页连载" }
        val targetList = if (existingCheckpoint != null && existingCheckpoint.chapters.isNotEmpty()) {
            existingCheckpoint.chapters
        } else {
            resolveTargetChapters(chapters, maxChapters)
        }
        if (targetList.isEmpty()) {
            throw IllegalStateException("未识别到可下载的章节目录")
        }

        val checkpointDir = File(destDir, ".book_checkpoints").apply { mkdirs() }
        val taskId = existingCheckpoint?.taskId
            ?: BookChapterDownloadStore.buildTaskId(BookChapterDownloadCheckpoint.KIND_WEB_BROWSER, sourceUrl, sourceId)
        val tempBodyFile = existingCheckpoint?.bodyTempFilePath
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: File(checkpointDir, "$taskId.body.part")
        tempBodyFile.parentFile?.mkdirs()

        val hasValidWatermark = existingCheckpoint != null &&
            (existingCheckpoint.committedBodyBytes <= 0L || tempBodyFile.length() >= existingCheckpoint.committedBodyBytes)
        val canAppend = existingCheckpoint != null &&
            existingCheckpoint.nextChapterIndex > 0 &&
            existingCheckpoint.savedChapters > 0 &&
            tempBodyFile.exists() &&
            tempBodyFile.length() > 0L &&
            hasValidWatermark

        // Crash-window guard: if process died AFTER writing a chapter to `.body.part` and BEFORE
        // persisting `checkpoint`, truncate trailing uncommitted bytes back to `committedBodyBytes`
        // so resuming NEVER produces a duplicate or half-written chapter.
        if (canAppend && existingCheckpoint!!.committedBodyBytes > 0L &&
            tempBodyFile.length() > existingCheckpoint.committedBodyBytes
        ) {
            runCatching {
                java.io.RandomAccessFile(tempBodyFile, "rw").use { raf ->
                    raf.setLength(existingCheckpoint.committedBodyBytes)
                }
            }
        }

        var cursor = if (canAppend) existingCheckpoint!!.nextChapterIndex.coerceIn(0, targetList.size) else 0
        var savedCount = if (canAppend) existingCheckpoint!!.savedChapters else 0
        var skipped = if (canAppend) existingCheckpoint!!.skippedChapters else 0
        var committedBytes = if (canAppend) {
            if (existingCheckpoint!!.committedBodyBytes > 0L) existingCheckpoint.committedBodyBytes else tempBodyFile.length()
        } else {
            0L
        }
        val completedUrls = LinkedHashSet<String>()
        if (canAppend) {
            existingCheckpoint!!.completedChapterUrls.forEach { completedUrls.add(it) }
            // Also seed from already-passed prefix so legacy checkpoints without completedChapterUrls never duplicate
            for (i in 0 until cursor) {
                completedUrls.add(normalizeChapterUrlKey(targetList[i].url))
            }
        }
        var firstChapterSnippet = if (canAppend) existingCheckpoint!!.firstChapterSnippet else ""
        if (!canAppend && tempBodyFile.exists()) {
            runCatching { tempBodyFile.delete() }
        }

        var checkpoint = BookChapterDownloadCheckpoint(
            taskId = taskId,
            kind = BookChapterDownloadCheckpoint.KIND_WEB_BROWSER,
            title = cleanTitle,
            sourceUrl = existingCheckpoint?.sourceUrl?.ifBlank { sourceUrl } ?: sourceUrl,
            sourceId = existingCheckpoint?.sourceId ?: sourceId,
            summaryHint = existingCheckpoint?.summaryHint?.ifBlank { summaryHint } ?: summaryHint,
            chapters = targetList,
            nextChapterIndex = cursor,
            savedChapters = savedCount,
            skippedChapters = skipped,
            committedBodyBytes = committedBytes,
            completedChapterUrls = completedUrls.toList(),
            firstChapterSnippet = firstChapterSnippet,
            bodyTempFilePath = tempBodyFile.absolutePath,
            status = BookChapterDownloadStatus.DOWNLOADING,
            stopReason = ""
        )
        BookChapterDownloadStore.upsert(checkpoint)

        var stoppedStatus: BookChapterDownloadStatus? = null
        var stoppedReason: String? = null
        var consecutiveNetworkErrors = 0

        try {
            java.io.BufferedWriter(
                java.io.OutputStreamWriter(
                    java.io.FileOutputStream(tempBodyFile, canAppend),
                    StandardCharsets.UTF_8
                )
            ).use { bodyWriter ->
                while (cursor < targetList.size) {
                    if (isCancelled()) {
                        stoppedStatus = BookChapterDownloadStatus.PAUSED
                        stoppedReason = "已暂停，保留前 $savedCount 章进度（可从第 ${cursor + 1} 章续下）"
                        break
                    }
                    val ch = targetList[cursor]
                    val chUrlKey = normalizeChapterUrlKey(ch.url)
                    if (chUrlKey in completedUrls) {
                        cursor++
                        continue
                    }
                    onProgress(
                        WebDownloadProgress(
                            completed = cursor,
                            total = targetList.size,
                            currentTitle = ch.title,
                            succeeded = savedCount
                        )
                    )

                    val fetchAttempt = runCatching {
                        fetchFollowingRedirects(
                            url = ch.url,
                            refererUrl = checkpoint.sourceUrl,
                            sourceId = checkpoint.sourceId,
                            extraHeaders = extraHeaders,
                            maxMetaRedirects = 1
                        )
                    }
                    val fetched = fetchAttempt.getOrNull()
                    if (fetched == null) {
                        consecutiveNetworkErrors++
                        if (consecutiveNetworkErrors >= 3) {
                            stoppedStatus = BookChapterDownloadStatus.INTERRUPTED
                            stoppedReason = "网络连续异常（停在第 ${cursor + 1} 章「${ch.title}」），已保留前 $savedCount 章进度，联网后可接续下载"
                            break
                        }
                        skipped++
                        cursor++
                    } else if (fetched.code == 401 || fetched.code == 403 || fetched.code == 429) {
                        stoppedStatus = BookChapterDownloadStatus.INTERRUPTED
                        stoppedReason = "抓取至第 ${cursor + 1} 章「${ch.title}」遇到 HTTP ${fetched.code} 访问限制，已保留前 $savedCount 章进度，可稍后接续下载"
                        break
                    } else if (fetched.code !in 200..299 || fetched.bodyText.isBlank()) {
                        consecutiveNetworkErrors++
                        if (consecutiveNetworkErrors >= 3) {
                            stoppedStatus = BookChapterDownloadStatus.INTERRUPTED
                            stoppedReason = "站点连续返回 HTTP ${fetched.code}（第 ${cursor + 1} 章），已保留前 $savedCount 章进度，可稍后接续下载"
                            break
                        }
                        skipped++
                        cursor++
                    } else {
                        consecutiveNetworkErrors = 0
                        val finalChUrl = fetched.finalUrl.ifBlank { ch.url }
                        val doc = Jsoup.parse(fetched.bodyText, finalChUrl)
                        if (isLikelyChallengePage(doc, fetched.bodyText.lowercase())) {
                            stoppedStatus = BookChapterDownloadStatus.INTERRUPTED
                            stoppedReason = "抓取至第 ${cursor + 1} 章「${ch.title}」触发人机校验，已保留前 $savedCount 章进度，通过验证后可接续下载"
                            break
                        }
                        val standardText = extractMainReadableText(doc)
                        val text = if (standardText.length >= 20) {
                            standardText
                        } else {
                            val deep = extractDeepChapterContent(fetched.bodyText, finalChUrl, aggressive = false)
                            if (deep.length > standardText.length) deep else standardText
                        }
                        val paywallReason = com.watchreader.engine.source.PaywallDetector.detectReason(
                            fetched.code, finalChUrl, text
                        )
                        if (paywallReason != null) {
                            stoppedStatus = BookChapterDownloadStatus.INTERRUPTED
                            stoppedReason = "抓取至第 ${cursor + 1} 章「${ch.title}」遇到付费墙，已保留前 $savedCount 章进度（登录后可续下或直接入架）"
                            break
                        }
                        if (text.length >= 20) {
                            savedCount++
                            if (firstChapterSnippet.isEmpty()) {
                                firstChapterSnippet = text.replace("\n", " ").take(130)
                            }
                            val normalizedHeading = ensureChapterHeading(savedCount, ch.title)
                            bodyWriter.write(normalizedHeading)
                            bodyWriter.write("\n\n")
                            bodyWriter.write(text)
                            bodyWriter.write("\n\n")
                            bodyWriter.flush()
                            committedBytes = tempBodyFile.length()
                            completedUrls.add(chUrlKey)
                        } else {
                            skipped++
                        }
                        cursor++
                    }

                    // Persist resumable checkpoint immediately after each chapter advance
                    checkpoint = checkpoint.copy(
                        nextChapterIndex = cursor,
                        savedChapters = savedCount,
                        skippedChapters = skipped,
                        committedBodyBytes = committedBytes,
                        completedChapterUrls = completedUrls.toList(),
                        firstChapterSnippet = firstChapterSnippet,
                        status = BookChapterDownloadStatus.DOWNLOADING
                    )
                    BookChapterDownloadStore.upsert(checkpoint)

                    onProgress(
                        WebDownloadProgress(
                            completed = cursor,
                            total = targetList.size,
                            currentTitle = ch.title,
                            succeeded = savedCount
                        )
                    )
                    if (politeDelayMs > 0L && cursor < targetList.size) {
                        delay(politeDelayMs)
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            val pausedCp = checkpoint.copy(
                nextChapterIndex = cursor,
                savedChapters = savedCount,
                skippedChapters = skipped,
                firstChapterSnippet = firstChapterSnippet,
                status = BookChapterDownloadStatus.INTERRUPTED,
                stopReason = "下载已中断，已保留前 $savedCount 章进度（可从第 ${cursor + 1} 章续下）"
            )
            BookChapterDownloadStore.upsert(pausedCp)
            throw ce
        } catch (err: Exception) {
            val errCp = checkpoint.copy(
                nextChapterIndex = cursor,
                savedChapters = savedCount,
                skippedChapters = skipped,
                firstChapterSnippet = firstChapterSnippet,
                status = BookChapterDownloadStatus.INTERRUPTED,
                stopReason = "下载异常中断（${err.message ?: "存储/网络异常"}），已保留前 $savedCount 章进度，可接续下载"
            )
            BookChapterDownloadStore.upsert(errCp)
            return@withContext ResumableChapterDownloadOutcome.StoppedWithCheckpoint(
                checkpoint = errCp,
                reason = errCp.stopReason
            )
        }

        if (stoppedStatus != null) {
            val savedCp = checkpoint.copy(
                nextChapterIndex = cursor,
                savedChapters = savedCount,
                skippedChapters = skipped,
                firstChapterSnippet = firstChapterSnippet,
                status = stoppedStatus!!,
                stopReason = stoppedReason.orEmpty()
            )
            BookChapterDownloadStore.upsert(savedCp)
            return@withContext ResumableChapterDownloadOutcome.StoppedWithCheckpoint(
                checkpoint = savedCp,
                reason = savedCp.stopReason
            )
        }

        if (savedCount == 0) {
            BookChapterDownloadStore.remove(taskId, deleteTempFile = true)
            throw IllegalStateException("未能从目录链接中提取到正文内容，可能目标站点依赖登录或动态加密")
        }

        val finalResult = assembleCheckpointToFinalTxt(
            checkpoint = checkpoint.copy(
                nextChapterIndex = cursor,
                savedChapters = savedCount,
                skippedChapters = skipped,
                firstChapterSnippet = firstChapterSnippet
            ),
            destDir = destDir,
            stoppedReason = null
        )
        BookChapterDownloadStore.remove(taskId, deleteTempFile = true)
        ResumableChapterDownloadOutcome.Completed(finalResult)
    }

    /**
     * Converts an existing paused/interrupted [BookChapterDownloadCheckpoint] into a readable
     * offline UTF-8 TXT book right away (without waiting to finish remaining chapters).
     */
    fun finalizePartialCheckpointToTxt(
        checkpoint: BookChapterDownloadCheckpoint,
        destDir: File,
        removeCheckpointAfter: Boolean = false
    ): WebDownloadResult {
        if (checkpoint.savedChapters <= 0) {
            throw IllegalStateException("当前尚无已下载的完整章节可导出")
        }
        val tempFile = File(checkpoint.bodyTempFilePath)
        if (!tempFile.exists() || tempFile.length() <= 0L) {
            throw IllegalStateException("章节缓存文件不存在，请点继续下载重新获取")
        }
        val res = assembleCheckpointToFinalTxt(
            checkpoint = checkpoint,
            destDir = destDir,
            stoppedReason = checkpoint.stopReason.ifBlank { "已保存前 ${checkpoint.savedChapters} 章" }
        )
        if (removeCheckpointAfter) {
            BookChapterDownloadStore.remove(checkpoint.taskId, deleteTempFile = true)
        }
        return res
    }

    private fun assembleCheckpointToFinalTxt(
        checkpoint: BookChapterDownloadCheckpoint,
        destDir: File,
        stoppedReason: String?
    ): WebDownloadResult {
        val tempBodyFile = File(checkpoint.bodyTempFilePath)
        val effectiveSummary = checkpoint.summaryHint.ifBlank { checkpoint.firstChapterSnippet }
        val file = buildSafeTxtFile(destDir, checkpoint.title)
        file.parentFile?.mkdirs()
        file.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            writer.write(
                buildHeaderBlock(
                    title = checkpoint.title,
                    sourceUrl = checkpoint.sourceUrl,
                    summary = effectiveSummary,
                    chapterCount = checkpoint.savedChapters
                )
            )
            writer.write("\n\n")
            tempBodyFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    writer.write(buf, 0, n)
                }
            }
        }
        return WebDownloadResult(
            file = file,
            title = checkpoint.title,
            savedChapters = checkpoint.savedChapters,
            skippedChapters = checkpoint.skippedChapters,
            stoppedReason = stoppedReason
        )
    }

    suspend fun downloadChaptersAsTxt(
        title: String,
        sourceUrl: String,
        summaryHint: String,
        chapters: List<WebChapterLink>,
        maxChapters: Int,
        destDir: File,
        sourceId: Long = 0L,
        extraHeaders: Map<String, String> = emptyMap(),
        politeDelayMs: Long = POLITE_DELAY_MS,
        isCancelled: () -> Boolean = { false },
        onProgress: (WebDownloadProgress) -> Unit = {}
    ): WebDownloadResult = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim().ifBlank { "网页连载" }
        val targetList = resolveTargetChapters(chapters, maxChapters)
        if (targetList.isEmpty()) {
            throw IllegalStateException("未识别到可下载的章节目录")
        }

        destDir.mkdirs()
        // Stream chapters directly to a temp file so downloading 1,000+ chapters stays < 64 KB RAM on watches
        val tempBodyFile = File(destDir, ".webdl_${System.nanoTime()}.body.tmp")
        var savedCount = 0
        var firstChapterSnippet = ""
        var skipped = 0
        var stoppedReason: String? = null

        try {
            tempBodyFile.bufferedWriter(StandardCharsets.UTF_8).use { bodyWriter ->
                for ((idx, ch) in targetList.withIndex()) {
                    if (isCancelled()) {
                        stoppedReason = "已手动停止，保留已抓取章节"
                        break
                    }
                    onProgress(
                        WebDownloadProgress(
                            completed = idx,
                            total = targetList.size,
                            currentTitle = ch.title,
                            succeeded = savedCount
                        )
                    )

                    val fetched = runCatching {
                        fetchFollowingRedirects(
                            url = ch.url,
                            refererUrl = sourceUrl,
                            sourceId = sourceId,
                            extraHeaders = extraHeaders,
                            maxMetaRedirects = 1
                        )
                    }.getOrNull()
                    if (fetched == null) {
                        skipped++
                    } else if (fetched.code == 401 || fetched.code == 403 || fetched.code == 429) {
                        stoppedReason = "抓取至「${ch.title}」时遇到 HTTP ${fetched.code} 访问限制，已自动停止"
                        break
                    } else if (fetched.code !in 200..299 || fetched.bodyText.isBlank()) {
                        skipped++
                    } else {
                        val finalChUrl = fetched.finalUrl.ifBlank { ch.url }
                        val doc = Jsoup.parse(fetched.bodyText, finalChUrl)
                        if (isLikelyChallengePage(doc, fetched.bodyText.lowercase())) {
                            stoppedReason = "抓取至「${ch.title}」时检测到人机校验页面，已自动停止"
                            break
                        }
                        val standardText = extractMainReadableText(doc)
                        val text = if (standardText.length >= 20) {
                            standardText
                        } else {
                            val deep = extractDeepChapterContent(fetched.bodyText, finalChUrl, aggressive = false)
                            if (deep.length > standardText.length) deep else standardText
                        }
                        val paywallReason = com.watchreader.engine.source.PaywallDetector.detectReason(
                            fetched.code, finalChUrl, text
                        )
                        if (paywallReason != null) {
                            stoppedReason = "抓取至「${ch.title}」时遇到付费墙，已自动停止"
                            break
                        }
                        if (text.length >= 20) {
                            savedCount++
                            if (firstChapterSnippet.isEmpty()) {
                                firstChapterSnippet = text.replace("\n", " ").take(130)
                            }
                            val normalizedHeading = ensureChapterHeading(savedCount, ch.title)
                            bodyWriter.write(normalizedHeading)
                            bodyWriter.write("\n\n")
                            bodyWriter.write(text)
                            bodyWriter.write("\n\n")
                        } else {
                            skipped++
                        }
                    }

                    onProgress(
                        WebDownloadProgress(
                            completed = idx + 1,
                            total = targetList.size,
                            currentTitle = ch.title,
                            succeeded = savedCount
                        )
                    )
                    if (politeDelayMs > 0L && idx + 1 < targetList.size) {
                        delay(politeDelayMs)
                    }
                }
            }

            if (savedCount == 0) {
                throw IllegalStateException(stoppedReason ?: "未能从目录链接中提取到正文内容，可能目标站点依赖登录或动态加密")
            }

            val effectiveSummary = summaryHint.ifBlank { firstChapterSnippet }
            val file = buildSafeTxtFile(destDir, cleanTitle)
            file.parentFile?.mkdirs()
            file.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                writer.write(
                    buildHeaderBlock(
                        title = cleanTitle,
                        sourceUrl = sourceUrl,
                        summary = effectiveSummary,
                        chapterCount = savedCount
                    )
                )
                writer.write("\n\n")
                tempBodyFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        writer.write(buf, 0, n)
                    }
                }
            }

            WebDownloadResult(
                file = file,
                title = cleanTitle,
                savedChapters = savedCount,
                skippedChapters = skipped,
                stoppedReason = stoppedReason
            )
        } finally {
            runCatching { tempBodyFile.delete() }
        }
    }

    internal fun detectChapterLinks(doc: Document, pageUrl: String): List<WebChapterLink> {
        doc.select("script, style, nav, footer, .navbox, .ws-header, .breadcrumb, .pagination").remove()
        val pageHost = runCatching { URI(pageUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        val normalizedSelf = pageUrl.substringBefore('#').trimEnd('/')

        // Strategy A: Explicit chapter-title pattern links across main containers
        // Collect raw ordered matches first (allowing deduplicateChapterLinks to strip "最新章节" top preview duplicates!)
        val regexCandidates = ArrayList<WebChapterLink>()
        for (a in doc.select("a[href]")) {
            val text = MULTI_WHITESPACE_REGEX.replace(a.text(), " ").trim()
            if (text.length < 2 || text.length > 60) continue
            if (isNavNoise(text)) continue
            val href = LegadoRuleEvaluator.resolveUrl(pageUrl, a.attr("href"))
            if (!isValidHttpLink(href, normalizedSelf)) continue
            val linkHost = runCatching { URI(href).host?.lowercase().orEmpty() }.getOrDefault("")
            if (pageHost.isNotBlank() && linkHost.isNotBlank() && linkHost != pageHost) continue

            if (CHAPTER_TITLE_REGEX.containsMatchIn(text)) {
                regexCandidates.add(WebChapterLink(index = regexCandidates.size, title = text, url = href))
            }
        }
        val dedupedRegex = deduplicateChapterLinks(regexCandidates)
        if (dedupedRegex.size >= 3) {
            return dedupedRegex
        }

        // Strategy B: Best single container holding a dense list of same-host chapter links
        // (covers classics catalogs like Zdic Guji .article-bookdata, Wikisource TOCs, blog series)
        var bestCluster = emptyList<Pair<String, String>>()
        val containers = doc.select("ul, ol, dl, table, div.article-bookdata, div.chapter-list, div.listmain, div#list, main, article, div")
        for (container in containers) {
            // Skip oversized wrapper containers that wrap the whole page
            if (container.tagName() == "div" && container.select("a[href]").size > 400) continue
            val directOrNestedLinks = container.select("a[href]")
            if (directOrNestedLinks.size < 4) continue

            val cluster = LinkedHashMap<String, String>()
            for (a in directOrNestedLinks) {
                val text = MULTI_WHITESPACE_REGEX.replace(a.text(), " ").trim()
                if (text.length < 2 || text.length > 50 || isNavNoise(text)) continue
                val href = LegadoRuleEvaluator.resolveUrl(pageUrl, a.attr("href"))
                if (!isValidHttpLink(href, normalizedSelf)) continue
                val linkHost = runCatching { URI(href).host?.lowercase().orEmpty() }.getOrDefault("")
                if (pageHost.isNotBlank() && linkHost != pageHost) continue
                // Skip obvious tag/category/author/search links
                val pathLower = runCatching { URI(href).path?.lowercase().orEmpty() }.getOrDefault("")
                if (pathLower.contains("/tag") || pathLower.contains("/category") ||
                    pathLower.contains("/search") || pathLower.contains("author:") ||
                    pathLower.contains("special:") || pathLower.contains("/user")
                ) {
                    continue
                }
                cluster.putIfAbsent(href, text)
            }

            if (cluster.size >= 5 && cluster.size > bestCluster.size) {
                // Verify links share a common path prefix (directory structure)
                val paths = cluster.keys.mapNotNull { runCatching { URI(it).path }.getOrNull() }
                val commonDepthMatch = hasConsistentPathPattern(paths)
                if (commonDepthMatch) {
                    bestCluster = cluster.entries.map { it.key to it.value }
                }
            }
        }

        return if (bestCluster.size >= dedupedRegex.size) {
            deduplicateChapterLinks(
                bestCluster.mapIndexed { idx, (url, title) ->
                    WebChapterLink(index = idx, title = title, url = url)
                }
            )
        } else {
            dedupedRegex
        }
    }

    private val META_REFRESH_URL_REGEX = Regex(
        """url\s*=\s*['"]?([^'">;\s]+)['"]?""",
        RegexOption.IGNORE_CASE
    )
    private val JS_REDIRECT_REGEX = Regex(
        """(?:window\.)?(?:top\.)?location(?:\.href)?\s*=\s*['"]([^'"]+)['"]|location\.(?:replace|assign)\(\s*['"]([^'"]+)['"]\s*\)""",
        RegexOption.IGNORE_CASE
    )
    private val BING_JS_REDIRECT_REGEX = Regex(
        """\bvar\s+u\s*=\s*['"](https?://[^'"]+)['"]""",
        RegexOption.IGNORE_CASE
    )
    private val SCRIPT_CONTENT_ASSIGN_REGEX = Regex(
        """(?:["']?(?:chapter_?content|book_?content|chapterText|articleBody|content|txt)["']?\s*[:=]\s*)(["'])((?:\\.|(?!\1)[\s\S]){20,}?)\1""",
        RegexOption.IGNORE_CASE
    )
    private val UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
    private val MULTI_WHITESPACE_REGEX = Regex("""\s+""")
    private val HTML_BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_CLOSE_P_REGEX = Regex("""</p>""", RegexOption.IGNORE_CASE)
    private val HTML_CLOSE_DIV_REGEX = Regex("""</div>""", RegexOption.IGNORE_CASE)
    private val HTML_CLOSE_HEADING_REGEX = Regex("""</h[1-6]>""", RegexOption.IGNORE_CASE)
    private val HTML_CLOSE_LI_REGEX = Regex("""</li>""", RegexOption.IGNORE_CASE)
    private val TITLE_SEP_REGEX = Regex("""\s*[-_|—·]\s*""")
    private val UNSAFE_FILE_CHARS_REGEX = Regex("""[<>:"/\\|?*\u0000-\u001F]""")
    private val NON_WORD_NORM_REGEX = Regex("""[^\p{L}\p{N}\u4E00-\u9FFF]+""")
    private val CHAPTER_NUM_EXTRACT_REGEX = Regex("""第\s*([0-9零一二两三四五六七八九十百千万]+)\s*[章回节卷话]""")

    /**
     * Containers that hold navigation, ads, comments, site disclaimers, or OTHER novels'
     * recommendations ("猜你喜欢 / 热门推荐 / 相关小说") — MUST be stripped so force-extraction
     * NEVER pulls another novel's blurb or site chrome instead of the original novel chapter!
     */
    private const val NON_CHAPTER_NOISE_SELECTORS =
        "script, style, noscript, iframe, form, button, input, select, svg, canvas, " +
            "header, footer, nav, aside, .header, .footer, .topbar, .bottom, .menu, .nav, " +
            ".ads, .ad, .advertisement, .comment, .comments, .review, .pinglun, " +
            ".sidebar, .breadcrumb, .pagination, .pagenav, .pagenav1, .chapter-nav, " +
            ".bottem, .bottem1, .bottem2, .page_chapter, .share-bottom, " +
            ".recommend, .tuijian, .related, .similar, .hot, .hotbook, .rank, .ranking, " +
            ".top-books, .like, .guess, .booklist, .book-list, .other-books, .author-other, " +
            ".chapter-list, .listmain, .latest, .update-list, .copyright, .disclaimer, " +
            ".statement, .notice, .announce, .read-tip, .tips, .report, " +
            ".book-info, .bookinfo, .intro, .summary, " +
            "[id*=recommend], [id*=tuijian], [id*=related], [id*=rank], [id*=hotbook], " +
            "[id*=guess], [id*=comment], [id*=pinglun], [id*=footer], [id*=copyright], " +
            "[class*=recommend], [class*=tuijian], [class*=related], [class*=rank], " +
            "[class*=hotbook], [class*=guess], [class*=like-book], [class*=booklist], " +
            "[class*=comment], [class*=pinglun], [class*=copyright], [class*=disclaimer], " +
            "table.ws-header, .ws-header, .ws-noexport, .noprint, .mw-editsection, " +
            ".navbox, .licenseContainer, .catlinks, sup.reference, .toc, .grb-bar"

    private val ERROR_PAGE_TITLE_SIGNATURES = listOf(
        "404", "403", "500", "502", "503", "not found", "error", "页面不存在", "找不到页面",
        "章节不存在", "书籍不存在", "资源不存在", "内容不存在", "已被删除", "已下架",
        "站点维护", "系统维护", "访问出错", "参数错误", "请先登录", "用户登录"
    )

    private val BOILERPLATE_LINE_SIGNATURES = listOf(
        "本站所有小说", "版权归原作者", "免责声明", "如有侵权请联系", "热门推荐", "猜你喜欢",
        "同类推荐", "相关推荐", "大家都在看", "最新更新列表", "热门排行榜", "点击这里跳转",
        "请开启javascript", "请开启 javascript", "正在加载章节", "页面加载中", "章节报错",
        "加入书架", "投推荐票", "手机阅读请访问", "all rights reserved"
    )

    data class ChapterRelevanceResult(
        val isValid: Boolean,
        val rejectReason: String = ""
    )

    /**
     * Verifies that a fetched chapter webpage genuinely belongs to the original novel/chapter
     * rather than a hijacked redirect, site homepage, 404 error page, or a different novel.
     */
    fun verifyPageMatchesOriginalBook(
        requestedUrl: String,
        finalUrl: String,
        html: String,
        expectedBookTitle: String = "",
        expectedChapterTitle: String = ""
    ): ChapterRelevanceResult {
        val reqUri = runCatching { URI(requestedUrl) }.getOrNull()
        val finUri = runCatching { URI(finalUrl.ifBlank { requestedUrl }) }.getOrNull()

        // 1. Detect cross-domain hijack (ignoring same-root subdomain shifts like www. <-> m.)
        if (reqUri != null && finUri != null) {
            val reqRoot = rootDomain(reqUri.host.orEmpty())
            val finRoot = rootDomain(finUri.host.orEmpty())
            if (reqRoot.isNotBlank() && finRoot.isNotBlank() && !reqRoot.equals(finRoot, ignoreCase = true)) {
                return ChapterRelevanceResult(
                    isValid = false,
                    rejectReason = "章节链接跳转至无关域名（$finRoot ≠ $reqRoot，非原书源站点），已拦截防误抓，请点「网页直看」或「在线换源」"
                )
            }
            // 2. Detect deep chapter URL redirected back to homepage / error / search / login
            val reqPath = reqUri.path.orEmpty().trimEnd('/')
            val finPath = finUri.path.orEmpty().trimEnd('/').lowercase()
            val reqWasDeep = reqPath.count { it == '/' } >= 1 && reqPath.length >= 4
            val finIsHomepageOrError = finPath.isEmpty() ||
                finPath == "/index.html" || finPath == "/index.htm" || finPath == "/index.php" ||
                finPath == "/home" || finPath == "/404" || finPath == "/404.html" ||
                finPath == "/error" || finPath == "/error.html"
            if (reqWasDeep && finIsHomepageOrError) {
                return ChapterRelevanceResult(
                    isValid = false,
                    rejectReason = "该章节链接已跳转回网站首页或错误页（非原小说正文），请点「网页直看」核对或「在线换源」"
                )
            }
        }

        val doc = runCatching { Jsoup.parse(html, finalUrl.ifBlank { requestedUrl }) }.getOrNull()
            ?: return ChapterRelevanceResult(true)
        val rawPageTitle = doc.title().trim()
        val h1Text = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val combinedHeading = "$rawPageTitle $h1Text".trim()
        val combinedLower = combinedHeading.lowercase()

        // 3. Reject obvious 404 / deleted / error pages
        if (combinedHeading.isNotBlank() && ERROR_PAGE_TITLE_SIGNATURES.any { combinedLower.contains(it) }) {
            return ChapterRelevanceResult(
                isValid = false,
                rejectReason = "目标网页为异常提示页（${rawPageTitle.take(28)}），无原小说正文，请点「在线换源」"
            )
        }

        // 4. Reject pages whose title/H1 affirmatively names a DIFFERENT novel/book
        val normExpectedBook = normalizeIdentityText(expectedBookTitle)
        val normExpectedChapter = normalizeIdentityText(expectedChapterTitle)
        val normPageHeading = normalizeIdentityText(combinedHeading)

        if (normExpectedBook.length >= 2 && normPageHeading.length >= 4) {
            val matchesBook = hasIdentityOverlap(normExpectedBook, normPageHeading)
            val matchesChapter = normExpectedChapter.length >= 2 &&
                hasIdentityOverlap(normExpectedChapter, normPageHeading)
            val expectedNum = CHAPTER_NUM_EXTRACT_REGEX.find(expectedChapterTitle)?.groupValues?.getOrNull(1).orEmpty()
            val pageNum = CHAPTER_NUM_EXTRACT_REGEX.find(combinedHeading)?.groupValues?.getOrNull(1).orEmpty()
            val matchesChapterNum = expectedNum.isNotEmpty() && expectedNum == pageNum

            if (!matchesBook && !matchesChapter && !matchesChapterNum) {
                // Only reject when the page heading affirmatively looks like a specific book/site title
                // (not a generic placeholder like "阅读页" or "在线阅读" or empty heading)
                val looksGeneric = combinedHeading.length <= 6 ||
                    combinedLower.contains("阅读") && combinedHeading.length <= 10 ||
                    combinedLower.contains("chapter") && pageNum.isEmpty()
                if (!looksGeneric) {
                    val displayPageTitle = (h1Text.ifBlank { rawPageTitle }).take(26)
                    return ChapterRelevanceResult(
                        isValid = false,
                        rejectReason = "抓取网页「$displayPageTitle」与原书《$expectedBookTitle》不符（疑似跳转到其他小说或推荐页），已阻止误抓；请点「网页直看」核对或「在线换源」"
                    )
                }
            }
        }
        return ChapterRelevanceResult(true)
    }

    private fun rootDomain(host: String): String {
        val parts = host.lowercase().trim().split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        val lastTwo = parts.takeLast(2).joinToString(".")
        // Handle compound TLDs like .com.cn / .co.uk / .org.cn
        val compoundSecond = parts[parts.size - 2]
        return if (compoundSecond in setOf("com", "net", "org", "co", "gov", "edu") && parts.size >= 3) {
            parts.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }

    private fun normalizeIdentityText(raw: String): String {
        return NON_WORD_NORM_REGEX.replace(raw.trim().lowercase(), "")
    }

    private fun hasIdentityOverlap(expectedNorm: String, pageNorm: String): Boolean {
        if (expectedNorm.length < 2 || pageNorm.isEmpty()) return false
        if (pageNorm.contains(expectedNorm)) return true
        // Strip leading "第X章" prefix when comparing chapter title stem
        val stripped = expectedNorm.replace(Regex("""^第[0-9零一二两三四五六七八九十百千万]+[章回节卷话]"""), "")
        val probe = if (stripped.length >= 2) stripped else expectedNorm
        if (probe.length >= 2 && pageNorm.contains(probe)) return true
        // Check any 2-char bigram match for long book titles (handles minor subtitle / 简繁 diffs)
        val n = probe.length
        if (n >= 3) {
            var hits = 0
            val totalBigrams = n - 1
            for (i in 0 until totalBigrams) {
                if (pageNorm.contains(probe.substring(i, i + 2))) hits++
            }
            if (hits >= 2 || (totalBigrams <= 3 && hits >= 1)) return true
        }
        return false
    }

    /**
     * Checks whether extracted text looks like site boilerplate / navigation / book-list junk
     * rather than genuine novel chapter prose.
     */
    internal fun isLikelyNonChapterJunk(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        val lower = clean.lowercase()
        val lines = clean.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return true

        val boilerplateLines = lines.count { line ->
            val l = line.lowercase()
            BOILERPLATE_LINE_SIGNATURES.any { sig -> l.contains(sig) } || isNavNoise(line)
        }
        if (boilerplateLines * 2 >= lines.size && clean.length < 400) return true
        if (BOILERPLATE_LINE_SIGNATURES.count { lower.contains(it) } >= 3 && clean.length < 500) return true

        // Pure list of recommended book titles / chapter links (many short lines with almost no prose punctuation)
        if (lines.size >= 6) {
            val shortLinkLikeLines = lines.count { it.length <= 22 && !it.any { ch -> ch in "。！？，；”" } }
            if (shortLinkLikeLines.toDouble() / lines.size.toDouble() >= 0.78) return true
        }
        return false
    }

    /**
     * Detects `<meta http-equiv="refresh">` or simple inline JS redirects (`location.href = '...'`)
     * on thin redirect shell pages so chapter fetches can follow through automatically.
     */
    fun extractRedirectUrl(html: String, baseUrl: String): String? {
        if (html.isBlank()) return null
        val doc = runCatching { Jsoup.parse(html, baseUrl) }.getOrNull() ?: return null
        // Avoid false redirect hits on full article pages that merely mention `location.href` inside UI scripts
        val visibleLen = doc.body()?.text()?.trim()?.length ?: 0

        val metaRefresh = doc.select("meta[http-equiv]")
            .firstOrNull { it.attr("http-equiv").equals("refresh", ignoreCase = true) }
            ?.attr("content")
            .orEmpty()
        if (metaRefresh.isNotBlank()) {
            val match = META_REFRESH_URL_REGEX.find(metaRefresh)
            val target = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (target.isNotBlank()) {
                val resolved = LegadoRuleEvaluator.resolveUrl(baseUrl, target)
                if (resolved.startsWith("http", ignoreCase = true) && resolved != baseUrl) {
                    return resolved
                }
            }
        }

        if (visibleLen < 220) {
            for (script in doc.select("script")) {
                val js = script.data()
                if (js.isBlank() || js.length > 4_000) continue
                val m = JS_REDIRECT_REGEX.find(js)
                val target = if (m != null) {
                    m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                } else {
                    // Bing `/ck/a` & search redirect shells: `var u = "https://...";`
                    val bingMatch = BING_JS_REDIRECT_REGEX.find(js)
                    bingMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
                }
                if (target.isNotBlank() && !target.startsWith("javascript:", true)) {
                    val resolved = LegadoRuleEvaluator.resolveUrl(baseUrl, target)
                    if (resolved.startsWith("http", ignoreCase = true) && resolved != baseUrl) {
                        return resolved
                    }
                }
            }
        }
        return null
    }

    /**
     * Multi-tier deep chapter extractor designed to rescue book sources whose rules return blank
     * WITHOUT contaminating the reader with other novels' recommendations, site footers, or 404 junk:
     * 1. Mainstream readability density extraction (tightest chapter prose container, zero raw-body dump)
     * 2. Embedded JSON-LD (`articleBody`), `__NEXT_DATA__`, and `<script>` chapter variables (prose-validated)
     * 3. Explicit chapter container / short-chapter `<p>` / `<pre>` rescue (prologues, poems, author notes)
     * 4. When [aggressive] is true: clean paragraph/block prose extraction after stripping ALL
     *    recommendation/rank/nav/comment/copyright containers & rejecting boilerplate/link lists.
     */
    fun extractDeepChapterContent(
        html: String,
        pageUrl: String,
        aggressive: Boolean = false
    ): String {
        if (html.isBlank()) return ""
        val rawDoc = runCatching { Jsoup.parse(html, pageUrl) }.getOrNull() ?: return ""

        // Tier 1: Strict readability extraction (strips all recommend/sidebar/nav/comment noise & picks tightest container)
        val standard = extractMainReadableText(rawDoc.clone())
        if (standard.length >= 25 && !isLikelyNonChapterJunk(standard)) return standard

        // Tier 2: Embedded JSON-LD / __NEXT_DATA__ / inline <script> chapter string variables
        val fromScript = extractFromEmbeddedScriptsOrDataAttrs(rawDoc)
        if (fromScript.length >= 16 && !isLikelyNonChapterJunk(fromScript)) return fromScript

        // Tier 3: Short-chapter / explicit chapter container / <pre> rescue (prologues, poems, author notes)
        val fromShort = extractShortOrFallbackBlocks(rawDoc.clone())
        if (fromShort.length >= 8 && !isLikelyNonChapterJunk(fromShort)) return fromShort
        if (standard.isNotBlank() && !isLikelyNonChapterJunk(standard)) return standard

        // Tier 4 (User explicitly requested force-read): clean prose blocks after stripping ALL noise & link lists
        if (aggressive) {
            val bodyDoc = rawDoc.clone()
            bodyDoc.select(NON_CHAPTER_NOISE_SELECTORS).remove()
            // Also drop ul/ol/dl link menus so other novels' titles/recommendations are never dumped
            bodyDoc.select("ul, ol, dl").forEach { listEl ->
                val txtLen = listEl.text().trim().length.coerceAtLeast(1)
                val linkLen = listEl.select("a").sumOf { it.text().trim().length }
                if (linkLen.toDouble() / txtLen.toDouble() >= 0.35) {
                    listEl.remove()
                }
            }
            val body = bodyDoc.body() ?: return ""
            val forced = elementToCleanParagraphs(body)
            if (forced.length >= 8 && !isLikelyNonChapterJunk(forced)) return forced
        }
        return ""
    }

    private fun extractFromEmbeddedScriptsOrDataAttrs(doc: Document): String {
        // 2a. Explicit data-content / data-text attributes
        for (attr in listOf("data-content", "data-text", "data-chapter-content")) {
            val el = doc.selectFirst("[$attr]")
            val valText = el?.attr(attr)?.trim().orEmpty()
            if (valText.length >= 20) {
                val cleaned = cleanPossiblyHtmlOrEscapedText(valText)
                if (cleaned.length >= 16) return cleaned
            }
        }

        // 2b. <noscript> or <textarea> holding chapter body
        for (el in doc.select("noscript, textarea")) {
            val raw = el.html().ifBlank { el.text() }.trim()
            if (raw.length >= 20) {
                val cleaned = cleanPossiblyHtmlOrEscapedText(raw)
                if (cleaned.length >= 16) return cleaned
            }
        }

        // 2c. JSON-LD (`articleBody` / `text`) or __NEXT_DATA__ or inline JS string variable
        var best = ""
        for (script in doc.select("script")) {
            val data = script.data()
            if (data.length < 24) continue
            for (m in SCRIPT_CONTENT_ASSIGN_REGEX.findAll(data)) {
                val rawStr = m.groupValues.getOrNull(2).orEmpty()
                if (rawStr.length < 20) continue
                val decoded = cleanPossiblyHtmlOrEscapedText(unescapeJsString(rawStr))
                // Skip obvious CSS/JS code snippets masquerading as `content`
                if (looksLikeCodeNoise(decoded)) continue
                if (decoded.length > best.length) {
                    best = decoded
                }
            }
        }
        return best
    }

    private fun extractShortOrFallbackBlocks(doc: Document): String {
        doc.select(NON_CHAPTER_NOISE_SELECTORS).remove()
        val selectors = listOf(
            "#chaptercontent", ".chapter-content", "#BookText", "#booktxt", "#txtContent",
            "#nr", "#nr1", "#chapter_content", ".read-content", ".book-content",
            ".txtnav", ".showtxt", ".yd_text2", ".content_read", "#htmlContent", "#articlecontent",
            "#content", ".content", "article", "main", "pre"
        )
        for (sel in selectors) {
            for (el in doc.select(sel)) {
                val txtLen = el.text().trim().length
                if (txtLen < 8) continue
                val linkLen = el.select("a").sumOf { it.text().trim().length }
                if (linkLen.toDouble() / txtLen.toDouble() > 0.35) continue
                val cleaned = elementToCleanParagraphs(el)
                if (cleaned.length >= 8 && !isLikelyNonChapterJunk(cleaned)) return cleaned
            }
        }
        val paragraphs = doc.select("p")
            .filter { p ->
                val t = p.text().trim()
                val aLen = p.select("a").sumOf { it.text().trim().length }
                t.length >= 6 && aLen.toDouble() / t.length.toDouble() < 0.35 && !isNavNoise(t)
            }
            .map { it.text().replace("\u00A0", " ").trim() }
        if (paragraphs.isNotEmpty()) {
            val joined = paragraphs.joinToString("\n\n")
            if (!isLikelyNonChapterJunk(joined)) return joined
        }
        return ""
    }

    private fun unescapeJsString(raw: String): String {
        var s = raw
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\\r", "\n")
            .replace("\\t", " ")
            .replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\'", "'")
            .replace("\\\\", "\\")
        if (s.contains("\\u")) {
            s = UNICODE_ESCAPE_REGEX.replace(s) { m ->
                val cp = m.groupValues[1].toIntOrNull(16)
                if (cp != null) cp.toChar().toString() else m.value
            }
        }
        return s
    }

    private fun cleanPossiblyHtmlOrEscapedText(raw: String): String {
        val withBreaks = HTML_BR_REGEX.replace(raw, "\n")
            .let { HTML_CLOSE_P_REGEX.replace(it, "\n\n") }
            .let { HTML_CLOSE_DIV_REGEX.replace(it, "\n") }
        val plain = if (withBreaks.contains('<') && withBreaks.contains('>')) {
            Jsoup.parse(withBreaks).wholeText()
        } else {
            org.jsoup.parser.Parser.unescapeEntities(withBreaks, false)
        }
        return plain.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\u00A0", " ")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    private fun looksLikeCodeNoise(text: String): Boolean {
        val t = text.trim()
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return true
        if (t.startsWith("function(") || t.startsWith("var ") || t.contains("document.getElementById")) return true
        val cjkOrAlpha = t.count { it.code >= 0x4E00 || it.isLetter() }
        return cjkOrAlpha < 8
    }

    internal fun extractMainReadableText(doc: Document): String {
        doc.select(NON_CHAPTER_NOISE_SELECTORS).remove()

        // Priority selectors ordered from most specific novel-chapter IDs to general article wrappers
        val prioritySelectors = listOf(
            "#chaptercontent", ".chapter-content", "#BookText", "#booktxt", "#txtContent",
            "#nr", "#nr1", "#chapter_content", ".txtnav", ".read-section", ".showtxt",
            ".yd_text2", ".content_read", "#htmlContent", "#articlecontent", ".article-content",
            ".read-content", ".book-content", ".newstext", "#content", ".content",
            ".mw-parser-output", "article", "main", ".post-content", ".entry-content", "pre"
        )
        var bestElement: Element? = null
        var bestScore = 0.0

        for (sel in prioritySelectors) {
            for (el in doc.select(sel)) {
                val score = scoreTextContainer(el) * 1.35
                if (score > bestScore) {
                    bestScore = score
                    bestElement = el
                }
            }
        }

        // General readability scan across all divs/sections if priority score is weak
        if (bestScore < 160.0) {
            for (el in doc.select("div, section")) {
                val score = scoreTextContainer(el)
                if (score > bestScore) {
                    bestScore = score
                    bestElement = el
                }
            }
        }

        // NEVER fall back to raw doc.body() when no genuine readable container passed scoring!
        val chosen = bestElement ?: return ""
        val tightest = refineToTightestProseContainer(chosen)
        val extracted = elementToCleanParagraphs(tightest)
        return if (isLikelyNonChapterJunk(extracted)) "" else extracted
    }

    /**
     * If an outer layout wrapper (e.g. `<div class="content">`) beat a nested chapter box
     * (`<div id="BookText">`) simply by wrapping extra sibling headers/blurbs, descend to the
     * tightest descendant container that still holds >= 68% of the prose length with lower link noise.
     */
    private fun refineToTightestProseContainer(root: Element): Element {
        var current = root
        repeat(4) {
            val curLen = current.text().trim().length.coerceAtLeast(1)
            val betterChild = current.children()
                .filter { it.tagName() in setOf("div", "article", "section", "main", "pre") }
                .firstOrNull { child ->
                    val childLen = child.text().trim().length
                    val childScore = scoreTextContainer(child)
                    childLen >= (curLen * 0.68).toInt() && childScore >= 80.0
                }
            if (betterChild != null) {
                current = betterChild
            } else {
                return current
            }
        }
        return current
    }

    private fun scoreTextContainer(el: Element): Double {
        val text = el.text().trim()
        val textLen = text.length
        if (textLen < 40) return 0.0
        val linkTextLen = el.select("a").sumOf { it.text().trim().length }
        val linkRatio = linkTextLen.toDouble() / textLen.toDouble()
        if (linkRatio > 0.38) return 0.0

        val pCount = el.select("p, br").size
        val punctuationBonus = text.count { it in "。，！？；：,.!?;:" } * 4.0
        // Penalize containers packed with <li> items (usually book/recommendation lists, not chapters)
        val liCount = el.select("li").size
        val liPenalty = if (liCount >= 4 && pCount < liCount) liCount * 35.0 else 0.0
        return ((textLen * (1.0 - linkRatio)) + (pCount * 15.0) + punctuationBonus - liPenalty).coerceAtLeast(0.0)
    }

    private fun elementToCleanParagraphs(el: Element): String {
        val html = HTML_BR_REGEX.replace(el.html(), "\n")
            .let { HTML_CLOSE_P_REGEX.replace(it, "\n\n") }
            .let { HTML_CLOSE_DIV_REGEX.replace(it, "\n") }
            .let { HTML_CLOSE_HEADING_REGEX.replace(it, "\n\n") }
            .let { HTML_CLOSE_LI_REGEX.replace(it, "\n") }

        val plain = Jsoup.parse(html).wholeText()
        return plain.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("上一章") &&
                    !line.startsWith("下一章") &&
                    !line.startsWith("返回目录") &&
                    !line.startsWith("姊妹计划")
            }
            .joinToString("\n\n")
    }

    private fun extractCleanTitle(doc: Document, pageUrl: String): String {
        val h1 = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val rawTitle = doc.title().trim()
        val candidate = when {
            h1.length in 2..36 -> h1
            rawTitle.isNotBlank() -> rawTitle.split(TITLE_SEP_REGEX).firstOrNull()?.trim().orEmpty()
            else -> ""
        }
        return candidate.ifBlank {
            runCatching { URI(pageUrl).host.orEmpty() }.getOrDefault("网页书籍")
        }.take(40)
    }

    private fun buildSummary(doc: Document, mainText: String, chapters: List<WebChapterLink>): String {
        val metaDesc = doc.selectFirst("meta[name=description], meta[property=og:description]")
            ?.attr("content")?.trim().orEmpty()
        val snippetFromBody = mainText.lineSequence()
            .filter { it.length >= 16 }
            .take(3)
            .joinToString(" ")
            .take(140)
        return when {
            snippetFromBody.length >= 24 -> snippetFromBody
            metaDesc.length >= 12 -> metaDesc.take(140)
            chapters.isNotEmpty() -> "共识别 ${chapters.size} 个目录章节，首章：${chapters.first().title}"
            else -> "由腕阅内置浏览器提取整理"
        }
    }

    private fun countInlineChapters(text: String): Int {
        var count = 0
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.length in 2..40 && ChapterRegexMatcher.isChapterHeading(trimmed)) {
                count++
            }
        }
        return count
    }

    private fun buildHeaderBlock(title: String, sourceUrl: String, summary: String, chapterCount: Int): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        return buildString {
            append("《").append(title).append("》\n")
            append("来源：").append(sourceUrl).append("\n")
            append("整理时间：").append(dateStr).append(" · 共 ").append(chapterCount).append(" 章\n")
            if (summary.isNotBlank()) {
                append("内容摘要：").append(summary).append("\n")
            }
            append("========================================")
        }
    }

    private fun ensureChapterHeading(index: Int, rawTitle: String): String {
        val clean = MULTI_WHITESPACE_REGEX.replace(rawTitle, " ").trim()
        return if (ChapterRegexMatcher.isChapterHeading(clean)) {
            clean
        } else {
            "第${index}章 $clean"
        }
    }

    private fun isLikelyChallengePage(doc: Document, rawLower: String): Boolean {
        val textLen = doc.body()?.text()?.trim()?.length ?: 0
        if (textLen > 1200) return false
        return BLOCK_SIGNATURES.any { sig -> rawLower.contains(sig) }
    }

    private fun isNavNoise(text: String): Boolean {
        val lower = text.lowercase()
        return lower in NAV_NOISE_TITLES ||
            lower.startsWith("上一") ||
            lower.startsWith("下一") ||
            lower.contains("登录") ||
            lower.contains("注册")
    }

    private fun isValidHttpLink(href: String, normalizedSelf: String): Boolean {
        if (!href.startsWith("http://", ignoreCase = true) && !href.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val clean = href.substringBefore('#').trimEnd('/')
        if (clean.equals(normalizedSelf, ignoreCase = true)) return false
        if (clean.endsWith(".jpg", true) || clean.endsWith(".png", true) ||
            clean.endsWith(".css", true) || clean.endsWith(".js", true) ||
            clean.endsWith(".pdf", true) || clean.endsWith(".zip", true)
        ) {
            return false
        }
        return true
    }

    private fun hasConsistentPathPattern(paths: List<String>): Boolean {
        if (paths.size < 5) return false
        val parentCounts = paths.groupingBy { p ->
            val clean = p.trimEnd('/')
            val lastSlash = clean.lastIndexOf('/')
            if (lastSlash > 0) clean.substring(0, lastSlash) else "/"
        }.eachCount()
        val topGroupCount = parentCounts.values.maxOrNull() ?: 0
        return topGroupCount >= (paths.size * 0.55).toInt().coerceAtLeast(4)
    }

    internal fun buildSafeTxtFile(destDir: File, title: String): File {
        val safe = UNSAFE_FILE_CHARS_REGEX.replace(title, "_").trim().take(40)
            .ifBlank { "web_book_${System.currentTimeMillis()}" }
        return File(destDir, "$safe.txt")
    }

    fun normalizeInputUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return "https://cn.bing.com/"
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        // Looks like a domain name (e.g. "gj.zdic.net" or "zh.wikisource.org/wiki/...")
        if (!trimmed.contains(' ') && trimmed.contains('.') && !trimmed.startsWith(".")) {
            return "https://$trimmed"
        }
        // Otherwise treat as a web search query via Bing
        val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
        return "https://cn.bing.com/search?q=$encoded"
    }
}
