package com.watchreader.engine.source

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import java.net.URLEncoder

/**
 * Companion LAN client for the open-source Legado (gedoor/legado) built-in Web Service
 * and compatible self-hosted reader backends (e.g. hectorqin/reader).
 *
 * Standard endpoints:
 * - GET <base>/getBookshelf
 * - GET <base>/getChapterList?url=<encodedBookUrl>
 * - GET <base>/getBookContent?url=<encodedBookUrl>&index=<chapterIndex>
 * Optional auth header: `X-Legado-Token: <token>`
 */
class LegadoWebServiceProvider : OnlineBookProvider {

    private val gson = Gson()

    override val supportedType: SourceType = SourceType.LEGADO_WEB

    companion object {
        private const val CHAPTER_REF_PREFIX = "legado_web_ch://"
    }

    override suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val cfg = parseConfig(source)
        val base = cfg.serverUrl.trimEnd('/')
        if (base.isBlank()) throw IllegalStateException("未配置 Legado Web 服务地址")

        val resp = SourceHttpClient.getText(
            url = "$base/getBookshelf",
            headers = authHeaders(cfg)
        )
        if (resp.code == 401 || resp.code == 403) {
            throw IllegalStateException("访问令牌(Token)无效或未授权 HTTP ${resp.code}")
        }
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("无法连接 Legado Web 服务 HTTP ${resp.code}")
        }
        return parseBookshelfResponse(resp.bodyText, source, keyword, filterMode)
    }

    override suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem> {
        val cfg = parseConfig(source)
        val base = cfg.serverUrl.trimEnd('/')
        if (base.isBlank()) return emptyList()

        val encodedUrl = URLEncoder.encode(bookUrl, "UTF-8")
        val resp = SourceHttpClient.getText(
            url = "$base/getChapterList?url=$encodedUrl",
            headers = authHeaders(cfg)
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("获取目录失败 HTTP ${resp.code}")
        }
        return parseChapterListResponse(resp.bodyText, bookUrl)
    }

    override suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String {
        val cfg = parseConfig(source)
        val base = cfg.serverUrl.trimEnd('/')
        if (base.isBlank()) throw IllegalStateException("未配置 Legado Web 服务地址")

        val (bookUrl, index) = decodeChapterRef(chapterUrl)
        val encodedUrl = URLEncoder.encode(bookUrl, "UTF-8")
        val resp = SourceHttpClient.getText(
            url = "$base/getBookContent?url=$encodedUrl&index=$index",
            headers = authHeaders(cfg)
        )
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("加载正文失败 HTTP ${resp.code}")
        }
        val text = parseBookContentResponse(resp.bodyText)
        if (text.isBlank()) {
            throw IllegalStateException("Legado 服务返回的正文为空")
        }
        return text
    }

    internal fun parseBookshelfResponse(
        jsonText: String,
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult> {
        val arr = extractDataArray(jsonText) ?: return emptyList()
        val cleanKw = keyword.trim()
        val showAllShelf = cleanKw == "*" || cleanKw == "书架" || cleanKw.equals("all", ignoreCase = true)

        val results = mutableListOf<OnlineBookResult>()
        for (el in arr) {
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val title = obj.str("name").ifBlank { obj.str("title") }
            val bookUrl = obj.str("bookUrl").ifBlank { obj.str("url") }
            if (title.isBlank() || bookUrl.isBlank()) continue

            val author = obj.str("author").ifBlank { "手机书架" }
            val intro = obj.str("intro")
            val latest = obj.str("latestChapterTitle").ifBlank { obj.str("durChapterTitle") }
            val tocUrl = obj.str("tocUrl")

            val item = OnlineBookResult(
                sourceId = source.id,
                sourceName = source.name,
                sourceType = SourceType.LEGADO_WEB,
                title = title,
                author = author,
                bookUrl = bookUrl,
                tocUrl = tocUrl,
                intro = intro.take(240),
                lastChapter = latest.ifBlank { "手机 Legado 书架" }
            )

            val matched = if (filterMode == SearchFilterMode.AUTHOR) {
                SearchResultFilter.matchesFilter(item.title, item.author, cleanKw, filterMode)
            } else {
                showAllShelf ||
                    SearchResultFilter.matchesFilter(item.title, item.author, cleanKw, filterMode) ||
                    (filterMode == SearchFilterMode.SIMILAR_CONTENT &&
                        SimilarBookMatcher.queryContentSimilarity(cleanKw, item).first >= 0.22f) ||
                    intro.contains(cleanKw, ignoreCase = true)
            }

            if (matched) {
                results.add(item)
            }
        }
        return results.take(40)
    }

    internal fun parseChapterListResponse(jsonText: String, bookUrl: String): List<OnlineChapterItem> {
        val arr = extractDataArray(jsonText) ?: return emptyList()
        val chapters = mutableListOf<OnlineChapterItem>()
        arr.forEachIndexed { fallbackIdx, el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
            val title = obj.str("title").ifBlank { "第${fallbackIdx + 1}章" }
            val idx = obj.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: fallbackIdx
            chapters.add(
                OnlineChapterItem(
                    index = chapters.size,
                    title = title,
                    url = encodeChapterRef(bookUrl, idx)
                )
            )
        }
        return chapters
    }

    internal fun parseBookContentResponse(rawBody: String): String {
        val trimmed = rawBody.trim()
        val extracted = if (trimmed.startsWith("{")) {
            val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull()
            val dataEl = obj?.get("data")
            when {
                dataEl == null || dataEl.isJsonNull -> ""
                dataEl.isJsonPrimitive -> dataEl.asString
                dataEl.isJsonObject -> dataEl.asJsonObject.str("content").ifBlank { dataEl.asJsonObject.str("text") }
                else -> dataEl.toString()
            }
        } else {
            trimmed
        }
        return extracted.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    }

    internal fun encodeChapterRef(bookUrl: String, index: Int): String =
        "$CHAPTER_REF_PREFIX$index|$bookUrl"

    internal fun decodeChapterRef(ref: String): Pair<String, Int> {
        if (!ref.startsWith(CHAPTER_REF_PREFIX)) return ref to 0
        val payload = ref.removePrefix(CHAPTER_REF_PREFIX)
        val sep = payload.indexOf('|')
        if (sep <= 0) return payload to 0
        val idx = payload.substring(0, sep).toIntOrNull() ?: 0
        val url = payload.substring(sep + 1)
        return url to idx
    }

    private fun extractDataArray(jsonText: String): JsonArray? {
        val parsed = runCatching { JsonParser.parseString(jsonText.trim()) }.getOrNull() ?: return null
        return when {
            parsed.isJsonArray -> parsed.asJsonArray
            parsed.isJsonObject -> {
                val obj = parsed.asJsonObject
                val isSuccess = obj.get("isSuccess")?.takeIf { it.isJsonPrimitive }?.asBoolean
                if (isSuccess == false) {
                    val errMsg = obj.str("errorMsg").ifBlank { "Legado 服务返回错误" }
                    throw IllegalStateException(errMsg)
                }
                obj.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
            }
            else -> null
        }
    }

    private fun parseConfig(source: BookSourceEntity): LegadoWebConfig {
        val parsed = runCatching { gson.fromJson(source.configJson, LegadoWebConfig::class.java) }.getOrNull()
        return if (parsed != null && parsed.serverUrl.isNotBlank()) {
            parsed
        } else {
            LegadoWebConfig(serverUrl = source.baseUrl)
        }
    }

    private fun authHeaders(cfg: LegadoWebConfig): Map<String, String> {
        val map = mutableMapOf("Accept" to "application/json")
        if (cfg.accessToken.isNotBlank()) {
            map["X-Legado-Token"] = cfg.accessToken.trim()
        }
        return map
    }

    private fun JsonObject.str(key: String): String {
        val el: JsonElement = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }
}
