package com.watchreader.engine.source

import com.google.gson.Gson
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder

/**
 * Standard OPDS Atom XML catalog provider (Calibre, Komga, Kavita, Project Gutenberg, etc.).
 * Supports:
 * - Direct acquisition entries (.epub / .txt)
 * - Two-level OPDS book entries (e.g. Project Gutenberg rel="subsection" -> /ebooks/11.opds -> .epub)
 * - OpenSearch template discovery & optional HTTP Basic Auth
 */
class OpdsProvider : OnlineBookProvider {

    private val gson = Gson()

    override val supportedType: SourceType = SourceType.OPDS

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val config = runCatching { gson.fromJson(source.configJson, OpdsConfig::class.java) }
            .getOrNull() ?: OpdsConfig(catalogUrl = source.baseUrl)
        val catalogUrl = config.catalogUrl.ifBlank { source.baseUrl }
        if (catalogUrl.isBlank()) throw IllegalStateException("OPDS 地址为空")

        val encodedKw = URLEncoder.encode(keyword.trim(), "UTF-8")
        var serverFiltered = false

        // 1. If user provided an explicit searchUrlTemplate, query it directly
        val feedResponse = if (config.searchUrlTemplate.isNotBlank()) {
            serverFiltered = true
            val searchUrl = config.searchUrlTemplate
                .replace("{searchTerms}", encodedKw)
                .replace("{{key}}", encodedKw)
            SourceHttpClient.getText(
                url = searchUrl,
                basicAuthUser = config.username,
                basicAuthPass = config.password
            )
        } else {
            // 2. Fetch root catalog and discover OpenSearch template if present
            val rootResp = SourceHttpClient.getText(
                url = catalogUrl,
                basicAuthUser = config.username,
                basicAuthPass = config.password
            )
            if (rootResp.code !in 200..299) {
                throw IllegalStateException("HTTP ${rootResp.code}")
            }

            val discoveredSearchUrl = discoverOpenSearchUrl(rootResp.bodyText, rootResp.finalUrl, config, encodedKw)
            if (discoveredSearchUrl != null) {
                serverFiltered = true
                SourceHttpClient.getText(
                    url = discoveredSearchUrl,
                    basicAuthUser = config.username,
                    basicAuthPass = config.password
                )
            } else {
                rootResp
            }
        }

        if (feedResponse.code !in 200..299) {
            throw IllegalStateException("HTTP ${feedResponse.code}")
        }
        if (feedResponse.bodyText.isBlank()) return emptyList()

        val results = parseOpdsFeedEntries(
            xml = feedResponse.bodyText,
            baseUrl = feedResponse.finalUrl,
            source = source,
            keyword = keyword,
            filterMode = filterMode,
            serverFiltered = serverFiltered
        )
        // Helpful fallback for Project Gutenberg: Chinese classics in Gutenberg are often indexed in
        // Traditional Chinese (e.g. 三國志演義 instead of 三国演义), so try full traditional and 2-char stem.
        if (results.isEmpty() && config.searchUrlTemplate.isNotBlank() && filterMode != SearchFilterMode.AUTHOR) {
            val cleanKw = keyword.trim()
            val fallbackQueries = linkedSetOf<String>()
            toTraditionalChineseHint(cleanKw)?.let { if (it != cleanKw) fallbackQueries.add(it) }
            if (cleanKw.length >= 3) {
                val shortStem = cleanKw.take(2)
                fallbackQueries.add(toTraditionalChineseHint(shortStem) ?: shortStem)
            }
            for (altKw in fallbackQueries) {
                val altEncoded = URLEncoder.encode(altKw, "UTF-8")
                val altUrl = config.searchUrlTemplate
                    .replace("{searchTerms}", altEncoded)
                    .replace("{{key}}", altEncoded)
                val altResp = runCatching {
                    SourceHttpClient.getText(
                        url = altUrl,
                        basicAuthUser = config.username,
                        basicAuthPass = config.password
                    )
                }.getOrNull()
                if (altResp != null && altResp.code in 200..299 && altResp.bodyText.isNotBlank()) {
                    val altParsed = parseOpdsFeedEntries(
                        xml = altResp.bodyText,
                        baseUrl = altResp.finalUrl,
                        source = source,
                        keyword = altKw,
                        filterMode = filterMode,
                        serverFiltered = true
                    )
                    if (altParsed.isNotEmpty()) return altParsed
                }
            }
        }
        return results
    }

    /**
     * Resolves a two-level OPDS book entry page (such as Project Gutenberg `/ebooks/11.opds`)
     * into a concrete EPUB or TXT download URL.
     */
    suspend fun resolveAcquisitionDownload(
        source: BookSourceEntity,
        opdsEntryUrl: String
    ): Pair<String, String> {
        val config = runCatching { gson.fromJson(source.configJson, OpdsConfig::class.java) }
            .getOrNull() ?: OpdsConfig(catalogUrl = source.baseUrl)
        val resp = SourceHttpClient.getText(
            url = opdsEntryUrl,
            basicAuthUser = config.username,
            basicAuthPass = config.password
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("获取书籍下载地址失败 HTTP ${resp.code}")
        }
        return extractBestAcquisitionLink(resp.bodyText, resp.finalUrl)
            ?: throw IllegalStateException("该书暂未提供 EPUB 或 TXT 格式下载")
    }

    internal fun extractBestAcquisitionLink(xml: String, baseUrl: String): Pair<String, String>? {
        val doc = Jsoup.parse(xml, baseUrl, Parser.xmlParser())
        var epubNoImages = ""
        var epubAny = ""
        var txtUrl = ""

        for (link in doc.select("entry > link[href], link[href]")) {
            val rel = link.attr("rel").lowercase()
            val type = link.attr("type").lowercase()
            val href = LegadoRuleEvaluator.resolveUrl(baseUrl, link.attr("href"))
            if (href.isBlank()) continue
            val isAcquisition = rel.contains("acquisition") || rel.isEmpty()
            if (!isAcquisition) continue

            when {
                type.contains("epub") || href.contains(".epub", ignoreCase = true) -> {
                    if (href.contains("noimages", ignoreCase = true) && epubNoImages.isBlank()) {
                        epubNoImages = href
                    } else if (epubAny.isBlank()) {
                        epubAny = href
                    }
                }
                type.contains("text/plain") || href.endsWith(".txt", ignoreCase = true) -> {
                    if (txtUrl.isBlank()) txtUrl = href
                }
            }
        }

        val chosenEpub = epubNoImages.ifBlank { epubAny }
        return when {
            chosenEpub.isNotBlank() -> chosenEpub to "EPUB"
            txtUrl.isNotBlank() -> txtUrl to "TXT"
            else -> null
        }
    }

    internal fun parseOpdsFeedEntries(
        xml: String,
        baseUrl: String,
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode,
        serverFiltered: Boolean = false
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(xml, baseUrl, Parser.xmlParser())
        val allCandidates = mutableListOf<OnlineBookResult>()

        for (entry in doc.select("entry")) {
            val title = entry.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isBlank() || isNavigationPlaceholder(title)) continue

            val rawContent = entry.selectFirst("content")?.text()?.trim().orEmpty()
            val summary = entry.selectFirst("summary")?.text()?.trim().orEmpty()
            val authorFromTag = entry.select("author > name").joinToString(" / ") { it.text().trim() }
            val author = when {
                authorFromTag.isNotBlank() -> authorFromTag
                rawContent.isNotBlank() &&
                    rawContent.length <= 80 &&
                    !rawContent.contains("match your search", ignoreCase = true) &&
                    !rawContent.contains("ebooks", ignoreCase = true) -> rawContent
                else -> "未知作者"
            }

            var epubNoImages = ""
            var epubUrl = ""
            var txtUrl = ""
            var subEntryUrl = ""

            for (link in entry.select("link[href]")) {
                val rel = link.attr("rel").lowercase()
                val type = link.attr("type").lowercase()
                val href = LegadoRuleEvaluator.resolveUrl(baseUrl, link.attr("href"))
                if (href.isBlank()) continue

                val isAcquisition = rel.contains("acquisition") || rel.isEmpty()
                if (isAcquisition) {
                    when {
                        type.contains("epub") || href.contains(".epub", ignoreCase = true) -> {
                            if (href.contains("noimages", ignoreCase = true) && epubNoImages.isBlank()) {
                                epubNoImages = href
                            } else if (epubUrl.isBlank()) {
                                epubUrl = href
                            }
                        }
                        type.contains("text/plain") || href.endsWith(".txt", ignoreCase = true) -> {
                            if (txtUrl.isBlank()) txtUrl = href
                        }
                    }
                } else if (rel.contains("subsection") &&
                    (type.contains("atom") || type.contains("opds") || href.endsWith(".opds", ignoreCase = true))
                ) {
                    if (!isFacetNavigationUrl(href) && subEntryUrl.isBlank()) {
                        subEntryUrl = href
                    }
                }
            }

            val chosenEpub = epubNoImages.ifBlank { epubUrl }
            val dlUrl = chosenEpub.ifBlank { txtUrl }
            val dlFormat = when {
                chosenEpub.isNotBlank() -> "EPUB"
                txtUrl.isNotBlank() -> "TXT"
                subEntryUrl.isNotBlank() -> "EPUB"
                else -> ""
            }
            if (dlUrl.isBlank() && subEntryUrl.isBlank()) continue

            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.OPDS,
                title = title,
                author = author,
                bookUrl = dlUrl.ifBlank { subEntryUrl },
                intro = summary.ifBlank {
                    if (rawContent != author) rawContent else ""
                }.take(240),
                lastChapter = if (dlUrl.isNotBlank()) "直下 $dlFormat" else "公版 EPUB · 点击下载",
                downloadUrl = dlUrl,
                downloadFormat = dlFormat,
                opdsEntryUrl = if (dlUrl.isBlank()) subEntryUrl else ""
            )
            allCandidates.add(item)
        }

        val filtered = allCandidates.filter {
            SearchResultFilter.matchesFilter(
                title = it.title,
                author = it.author,
                keyword = keyword,
                mode = filterMode,
                serverFiltered = serverFiltered
            )
        }
        return filtered.take(25)
    }

    private fun isNavigationPlaceholder(title: String): Boolean {
        val lower = title.lowercase()
        return lower == "authors" ||
            lower == "subjects" ||
            lower == "bookshelves" ||
            lower == "no records found." ||
            lower.startsWith("no records found") ||
            lower.startsWith("next page") ||
            lower.startsWith("previous page")
    }

    private fun isFacetNavigationUrl(href: String): Boolean {
        val lower = href.lowercase()
        return lower.contains("/authors/search") ||
            lower.contains("/subjects/search") ||
            lower.contains("/bookshelves/search") ||
            lower.endsWith("/ebooks.opds/") ||
            lower.endsWith("/ebooks.opds")
    }

    private fun discoverOpenSearchUrl(
        xml: String,
        baseUrl: String,
        config: OpdsConfig,
        encodedKw: String
    ): String? {
        val doc = Jsoup.parse(xml, baseUrl, Parser.xmlParser())
        val searchLink = doc.select("link[rel=search]").firstOrNull() ?: return null
        val href = LegadoRuleEvaluator.resolveUrl(baseUrl, searchLink.attr("href"))
        if (href.isBlank()) return null

        if (href.contains("{searchTerms}")) {
            return href.replace("{searchTerms}", encodedKw)
        }
        val type = searchLink.attr("type").lowercase()
        if (type.contains("opensearchdescription") || href.endsWith(".xml", ignoreCase = true)) {
            val descResp = runCatching {
                SourceHttpClient.getText(
                    url = href,
                    basicAuthUser = config.username,
                    basicAuthPass = config.password
                )
            }.getOrNull() ?: return null
            if (descResp.code in 200..299) {
                val descDoc = Jsoup.parse(descResp.bodyText, descResp.finalUrl, Parser.xmlParser())
                val template = descDoc.select("Url[template]").firstOrNull {
                    it.attr("type").contains("atom", ignoreCase = true)
                }?.attr("template")
                    ?: descDoc.selectFirst("Url[template]")?.attr("template")
                if (!template.isNullOrBlank()) {
                    return LegadoRuleEvaluator.resolveUrl(
                        descResp.finalUrl,
                        template.replace("{searchTerms}", encodedKw)
                    )
                }
            }
        }
        return null
    }

    private fun toTraditionalChineseHint(simplified: String): String? {
        val map = mapOf(
            '国' to '國', '红' to '紅', '楼' to '樓', '梦' to '夢', '游' to '遊', '记' to '記',
            '浒' to '滸', '传' to '傳', '演' to '演', '义' to '義', '鲁' to '魯', '论' to '論',
            '语' to '語', '经' to '經', '书' to '書', '诗' to '詩', '词' to '詞', '斋' to '齋',
            '志' to '誌', '异' to '異', '资' to '資', '通' to '通', '鉴' to '鑑', '孙' to '孫',
            '庄' to '莊', '韩' to '韓', '战' to '戰', '策' to '策', '汉' to '漢', '东' to '東',
            '华' to '華', '龙' to '龍', '风' to '風', '云' to '雲', '剑' to '劍', '侠' to '俠',
            '罗' to '羅', '贯' to '貫', '吴' to '吳', '施' to '施', '兰' to '蘭', '儒' to '儒'
        )
        var changed = false
        val sb = StringBuilder(simplified.length)
        for (ch in simplified) {
            val mapped = map[ch]
            if (mapped != null && mapped != ch) {
                sb.append(mapped)
                changed = true
            } else {
                sb.append(ch)
            }
        }
        return if (changed) sb.toString() else null
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> = emptyList()

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String = ""
}
