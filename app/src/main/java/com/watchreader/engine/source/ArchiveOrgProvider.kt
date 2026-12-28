package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import java.net.URLEncoder

/**
 * Built-in legal open-archive e-book provider backed by Internet Archive's public JSON API
 * (archive.org), focused on directly downloadable EPUB and TXT books (including Chinese classics).
 */
class ArchiveOrgProvider : OnlineBookProvider {

    override val supportedType: SourceType = SourceType.ARCHIVE_ORG

    companion object {
        const val DEFAULT_BASE_URL = "https://archive.org"
        const val ARCHIVE_URI_PREFIX = "archive://"
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val clean = keyword.trim().replace("\"", "")
        if (clean.isEmpty()) return emptyList()

        val fieldQuery = when (filterMode) {
            SearchFilterMode.TITLE -> "title:(\"$clean\")"
            SearchFilterMode.AUTHOR -> "creator:(\"$clean\")"
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT -> "(title:(\"$clean\") OR creator:(\"$clean\"))"
        }
        val fullQuery = "$fieldQuery AND mediatype:(texts) AND (format:EPUB OR format:DjVuTXT)"
        val encodedQ = URLEncoder.encode(fullQuery, "UTF-8")
        val url = "$DEFAULT_BASE_URL/advancedsearch.php?q=$encodedQ" +
            "&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=format&rows=18&output=json"

        val resp = SourceHttpClient.getText(url)
        if (resp.code !in 200..299) {
            throw IllegalStateException("HTTP ${resp.code}")
        }
        return parseSearchJson(resp.bodyText, source, clean, filterMode)
    }

    internal fun parseSearchJson(
        jsonText: String,
        source: BookSourceEntity,
        keyword: String = "",
        filterMode: SearchFilterMode = SearchFilterMode.ALL
    ): List<OnlineBookResult> {
        val root = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull()
            ?: return emptyList()
        val docs = root.getAsJsonObject("response")?.getAsJsonArray("docs") ?: return emptyList()

        val results = mutableListOf<OnlineBookResult>()
        for (el in docs) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = obj.get("identifier")?.asString?.trim().orEmpty()
            val title = readStringOrFirst(obj.get("title"))
            if (id.isBlank() || title.isBlank()) continue

            val author = readStringOrFirst(obj.get("creator")).ifBlank { "公开馆藏" }
            if (filterMode == SearchFilterMode.AUTHOR && keyword.isNotBlank() &&
                !SearchResultFilter.matchesAuthorExact(author, keyword)
            ) {
                continue
            }
            val formats = readStringList(obj.get("format"))
            val hasEpub = formats.any { it.contains("epub", ignoreCase = true) }
            val fmt = if (hasEpub) "EPUB" else "TXT"

            results.add(
                OnlineBookResult(
                    sourceId = source.id,
                    sourceName = source.name,
                    sourceType = SourceType.ARCHIVE_ORG,
                    title = title,
                    author = author,
                    bookUrl = "$DEFAULT_BASE_URL/details/$id",
                    intro = "Internet Archive 公开馆藏 ($id)",
                    lastChapter = "可下载 $fmt 离线阅读",
                    downloadFormat = fmt,
                    opdsEntryUrl = "$ARCHIVE_URI_PREFIX$id"
                )
            )
        }
        return results.take(18)
    }

    /**
     * Resolves an Internet Archive identifier into a direct downloadable `.epub` or `.txt` file URL.
     */
    suspend fun resolveDownloadFile(identifier: String): Pair<String, String> {
        val cleanId = identifier.removePrefix(ARCHIVE_URI_PREFIX).trim()
        if (cleanId.isBlank()) throw IllegalStateException("缺少馆藏编号")
        val metaUrl = "$DEFAULT_BASE_URL/metadata/$cleanId/files"
        val resp = SourceHttpClient.getText(metaUrl)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("获取馆藏文件列表失败 HTTP ${resp.code}")
        }
        return extractBestFileUrl(cleanId, resp.bodyText)
            ?: throw IllegalStateException("该馆藏未提供可直下的 EPUB 或 TXT 文件")
    }

    internal fun extractBestFileUrl(identifier: String, filesJson: String): Pair<String, String>? {
        val root = runCatching { JsonParser.parseString(filesJson).asJsonObject }.getOrNull() ?: return null
        val arr = root.getAsJsonArray("result") ?: return null

        var epubName: String? = null
        var txtName: String? = null

        for (el in arr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = obj.get("name")?.asString?.trim().orEmpty()
            if (name.isBlank()) continue
            val lower = name.lowercase()
            if (lower.endsWith(".epub") && epubName == null) {
                epubName = name
            } else if (lower.endsWith(".txt") && !lower.endsWith("_meta.txt") && txtName == null) {
                txtName = name
            }
        }

        val chosen = epubName ?: txtName ?: return null
        val fmt = if (chosen.endsWith(".epub", ignoreCase = true)) "EPUB" else "TXT"
        val encodedPath = chosen.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return "$DEFAULT_BASE_URL/download/$identifier/$encodedPath" to fmt
    }

    private fun readStringOrFirst(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        return when {
            el.isJsonPrimitive -> el.asString.trim()
            el.isJsonArray && el.asJsonArray.size() > 0 ->
                el.asJsonArray[0].takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            else -> ""
        }
    }

    private fun readStringList(el: JsonElement?): List<String> {
        if (el == null || el.isJsonNull) return emptyList()
        return when {
            el.isJsonPrimitive -> listOf(el.asString)
            el.isJsonArray -> el.asJsonArray.mapNotNull { it.takeIf { p -> p.isJsonPrimitive }?.asString }
            else -> emptyList()
        }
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
