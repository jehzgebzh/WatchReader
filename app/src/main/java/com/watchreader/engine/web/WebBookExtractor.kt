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

/**
 * Pure-Kotlin reader-mode web extractor & chapter packager:
 * - Extracts clean main article text via readability density scoring
 * - Generates a concise summary header and detects inline chapters
 * - Detects chapter directory links (regex + container link clustering)
 * - Politely downloads selected chapters into a single offline UTF-8 TXT book
 * - Respects login/CAPTCHA/rate-limit walls (stops and reports clearly without bypassing)
 */
object WebBookExtractor {

    const val MAX_BATCH_CHAPTERS = 150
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

    suspend fun analyzeUrl(url: String): WebPageAnalysis = withContext(Dispatchers.IO) {
        val cleanUrl = normalizeInputUrl(url)
        val resp = SourceHttpClient.getText(cleanUrl)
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
        analyzeHtml(resp.bodyText, resp.finalUrl)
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

        // Extract main article text
        val mainText = extractMainReadableText(doc.clone())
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

    suspend fun downloadChaptersAsTxt(
        title: String,
        sourceUrl: String,
        summaryHint: String,
        chapters: List<WebChapterLink>,
        maxChapters: Int,
        destDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (WebDownloadProgress) -> Unit = {}
    ): WebDownloadResult = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim().ifBlank { "网页连载" }
        val targetList = chapters.take(maxChapters.coerceIn(1, MAX_BATCH_CHAPTERS))
        if (targetList.isEmpty()) {
            throw IllegalStateException("未识别到可下载的章节目录")
        }

        val collected = mutableListOf<Pair<String, String>>()
        var skipped = 0
        var stoppedReason: String? = null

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
                    succeeded = collected.size
                )
            )

            val fetched = runCatching { SourceHttpClient.getText(ch.url) }.getOrNull()
            if (fetched == null) {
                skipped++
            } else if (fetched.code == 401 || fetched.code == 403 || fetched.code == 429) {
                stoppedReason = "抓取至「${ch.title}」时遇到 HTTP ${fetched.code} 访问限制，已自动停止"
                break
            } else if (fetched.code !in 200..299 || fetched.bodyText.isBlank()) {
                skipped++
            } else {
                val doc = Jsoup.parse(fetched.bodyText, fetched.finalUrl)
                if (isLikelyChallengePage(doc, fetched.bodyText.lowercase())) {
                    stoppedReason = "抓取至「${ch.title}」时检测到人机校验页面，已自动停止"
                    break
                }
                val text = extractMainReadableText(doc)
                val paywallReason = com.watchreader.engine.source.PaywallDetector.detectReason(
                    fetched.code, fetched.finalUrl, text
                )
                if (paywallReason != null) {
                    stoppedReason = "抓取至「${ch.title}」时遇到付费墙，已自动停止"
                    break
                }
                if (text.length >= 20) {
                    collected.add(ch.title to text)
                } else {
                    skipped++
                }
            }

            onProgress(
                WebDownloadProgress(
                    completed = idx + 1,
                    total = targetList.size,
                    currentTitle = ch.title,
                    succeeded = collected.size
                )
            )
            if (idx + 1 < targetList.size) {
                delay(POLITE_DELAY_MS)
            }
        }

        if (collected.isEmpty()) {
            throw IllegalStateException(stoppedReason ?: "未能从目录链接中提取到正文内容，可能目标站点依赖登录或动态加密")
        }

        val effectiveSummary = summaryHint.ifBlank {
            collected.first().second.replace("\n", " ").take(130)
        }
        val file = buildSafeTxtFile(destDir, cleanTitle)
        file.parentFile?.mkdirs()
        file.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
            writer.write(
                buildHeaderBlock(
                    title = cleanTitle,
                    sourceUrl = sourceUrl,
                    summary = effectiveSummary,
                    chapterCount = collected.size
                )
            )
            writer.write("\n\n")
            collected.forEachIndexed { idx, (rawChTitle, content) ->
                val normalizedHeading = ensureChapterHeading(idx + 1, rawChTitle)
                writer.write(normalizedHeading)
                writer.write("\n\n")
                writer.write(content)
                writer.write("\n\n")
            }
        }

        WebDownloadResult(
            file = file,
            title = cleanTitle,
            savedChapters = collected.size,
            skippedChapters = skipped,
            stoppedReason = stoppedReason
        )
    }

    internal fun detectChapterLinks(doc: Document, pageUrl: String): List<WebChapterLink> {
        doc.select("script, style, nav, footer, .navbox, .ws-header, .breadcrumb, .pagination").remove()
        val pageHost = runCatching { URI(pageUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        val normalizedSelf = pageUrl.substringBefore('#').trimEnd('/')

        // Strategy A: Explicit chapter-title pattern links across main containers
        val regexCandidates = LinkedHashMap<String, String>()
        for (a in doc.select("a[href]")) {
            val text = a.text().replace(Regex("""\s+"""), " ").trim()
            if (text.length < 2 || text.length > 60) continue
            if (isNavNoise(text)) continue
            val href = LegadoRuleEvaluator.resolveUrl(pageUrl, a.attr("href"))
            if (!isValidHttpLink(href, normalizedSelf)) continue
            val linkHost = runCatching { URI(href).host?.lowercase().orEmpty() }.getOrDefault("")
            if (pageHost.isNotBlank() && linkHost.isNotBlank() && linkHost != pageHost) continue

            if (CHAPTER_TITLE_REGEX.containsMatchIn(text)) {
                regexCandidates.putIfAbsent(href, text)
            }
        }
        if (regexCandidates.size >= 3) {
            return regexCandidates.entries.mapIndexed { idx, (url, title) ->
                WebChapterLink(index = idx, title = title, url = url)
            }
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
                val text = a.text().replace(Regex("""\s+"""), " ").trim()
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

        val chosen = if (bestCluster.size >= regexCandidates.size) {
            bestCluster
        } else {
            regexCandidates.entries.map { it.key to it.value }
        }
        return chosen.mapIndexed { idx, (url, title) ->
            WebChapterLink(index = idx, title = title, url = url)
        }
    }

    internal fun extractMainReadableText(doc: Document): String {
        doc.select(
            "script, style, noscript, iframe, form, button, input, select, svg, canvas, " +
                "header, footer, nav, aside, .ads, .ad, .advertisement, .comment, .comments, " +
                ".sidebar, .breadcrumb, .pagination, .pagenav, .pagenav1, .share-bottom, " +
                "table.ws-header, .ws-header, .ws-noexport, .noprint, .mw-editsection, " +
                ".navbox, .licenseContainer, .catlinks, sup.reference, .toc, .grb-bar"
        ).remove()

        // Priority selectors used by mainstream article & book pages
        val prioritySelectors = listOf(
            ".newstext", "#content", ".content", "#chaptercontent", ".chapter-content",
            ".read-content", ".book-content", ".mw-parser-output", "article", "main",
            ".post-content", ".entry-content"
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

        val target = bestElement ?: doc.body() ?: return ""
        return elementToCleanParagraphs(target)
    }

    private fun scoreTextContainer(el: Element): Double {
        val textLen = el.text().trim().length
        if (textLen < 40) return 0.0
        val linkTextLen = el.select("a").sumOf { it.text().trim().length }
        val linkRatio = linkTextLen.toDouble() / textLen.toDouble()
        if (linkRatio > 0.55) return 0.0

        val pCount = el.select("p, br").size
        val punctuationBonus = el.text().count { it in "。，！？；：,.!?;:" } * 4.0
        return (textLen * (1.0 - linkRatio)) + (pCount * 15.0) + punctuationBonus
    }

    private fun elementToCleanParagraphs(el: Element): String {
        val html = el.html()
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("""</div>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</h[1-6]>""", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("""</li>""", RegexOption.IGNORE_CASE), "\n")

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
            rawTitle.isNotBlank() -> rawTitle.split(Regex("""\s*[-_|—·]\s*""")).firstOrNull()?.trim().orEmpty()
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
        val clean = rawTitle.replace(Regex("""\s+"""), " ").trim()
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

    private fun buildSafeTxtFile(destDir: File, title: String): File {
        val safe = title.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_").trim().take(40)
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
