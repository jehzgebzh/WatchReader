package com.watchreader.engine.source

import com.google.gson.Gson
import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * WebDAV personal cloud library provider (Alist, Jianguoyun, Nextcloud, Synology, etc.).
 * Discovers .txt and .epub files via PROPFIND (Depth 1) and matches title/author from filenames
 * such as "书名 - 作者.epub", "《书名》作者.txt", or directory/filename keywords.
 */
class WebDavProvider : OnlineBookProvider {

    private val gson = Gson()

    override val supportedType: SourceType = SourceType.WEBDAV

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val config = runCatching { gson.fromJson(source.configJson, WebDavConfig::class.java) }
            .getOrNull() ?: WebDavConfig(serverUrl = source.baseUrl)
        val rootUrl = config.serverUrl.ifBlank { source.baseUrl }
        if (rootUrl.isBlank()) return emptyList()

        val resp = SourceHttpClient.propfindXml(
            url = rootUrl,
            depth = 1,
            basicAuthUser = config.username,
            basicAuthPass = config.password
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) return emptyList()

        return parsePropfindResults(
            xml = resp.bodyText,
            baseUrl = resp.finalUrl,
            source = source,
            keyword = keyword,
            filterMode = filterMode
        )
    }

    internal fun parsePropfindResults(
        xml: String,
        baseUrl: String,
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val doc = Jsoup.parse(xml, baseUrl, Parser.xmlParser())
        val results = mutableListOf<OnlineBookResult>()

        for (responseEl in doc.select("*|response, response")) {
            val hrefRaw = responseEl.selectFirst("*|href, href")?.text()?.trim().orEmpty()
            if (hrefRaw.isBlank()) continue
            val resolvedUrl = LegadoRuleEvaluator.resolveUrl(baseUrl, hrefRaw)
            if (resolvedUrl.trimEnd('/').equals(baseUrl.trimEnd('/'), ignoreCase = true)) continue

            val decodedName = runCatching {
                URLDecoder.decode(hrefRaw.trimEnd('/').substringAfterLast('/'), StandardCharsets.UTF_8.name())
            }.getOrDefault(hrefRaw.substringAfterLast('/'))

            val ext = decodedName.substringAfterLast('.', "").uppercase()
            if (ext != "TXT" && ext != "EPUB") continue

            val stem = decodedName.substringBeforeLast('.')
            val (parsedTitle, parsedAuthor) = splitTitleAndAuthor(stem)

            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.WEBDAV,
                title = parsedTitle,
                author = parsedAuthor,
                bookUrl = resolvedUrl,
                intro = "WebDAV 文件：$decodedName",
                lastChapter = "网盘直下 $ext",
                downloadUrl = resolvedUrl,
                downloadFormat = ext
            )
            val matched = if (filterMode == SearchFilterMode.AUTHOR) {
                SearchResultFilter.matchesFilter(item.title, item.author, keyword, filterMode)
            } else {
                SearchResultFilter.matchesFilter(item.title, item.author, keyword, filterMode) ||
                    decodedName.contains(keyword.trim(), ignoreCase = true)
            }
            if (matched) {
                results.add(item)
            }
        }
        return results.take(30)
    }

    internal fun splitTitleAndAuthor(stem: String): Pair<String, String> {
        val trimmed = stem.trim()
        // Pattern 1: "书名 - 作者" or "书名_作者"
        val dashIdx = trimmed.indexOf(" - ")
        if (dashIdx > 0 && dashIdx + 3 < trimmed.length) {
            return trimmed.substring(0, dashIdx).trim() to trimmed.substring(dashIdx + 3).trim()
        }
        // Pattern 2: "《书名》作者"
        val bookMarkMatch = Regex("""^《(.+?)》\s*(.+)?$""").find(trimmed)
        if (bookMarkMatch != null) {
            val title = bookMarkMatch.groupValues[1].trim()
            val author = bookMarkMatch.groupValues[2].trim().ifBlank { "WebDAV 书库" }
            return title to author
        }
        return trimmed to "WebDAV 书库"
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
