package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity

enum class SourceType(val displayName: String, val badge: String) {
    LEGADO("Legado规则", "规则"),
    LEGADO_WEB("Legado服务", "Web伴侣"),
    GO_NOVEL("go-novel-dl 书源", "内置适配"),
    ZONGHENG_FREE("纵横公众章", "免费连载"),
    SFACG_FREE("SF轻小说", "免费轻小说"),
    OPDS("OPDS书库", "OPDS"),
    WEBDAV("WebDAV网盘", "网盘"),
    WIKISOURCE("维基文库", "中文公版"),
    ARCHIVE_ORG("Archive书库", "直下书库"),
    OPEN_LIBRARY("开放图书馆", "开放馆"),
    SYOSETU("Syosetu官方", "日文轻小说"),
    CUSTOM_WEBSITE("自定义网站/下载站", "直连站")
}

/**
 * Thrown when a chapter hits a site's VIP paywall, subscription gate, or login wall.
 * Readers and batch downloaders MUST stop immediately and keep only free public chapters.
 */
class PaywallStopException(message: String) : IllegalStateException(message)

object PaywallDetector {
    private val PAYWALL_KEYWORDS = listOf(
        "订阅本章节", "订阅本章", "购买vip", "vip章节", "本章为vip", "付费章节",
        "需要订阅", "登录后阅读", "请登录后查看", "开通vip", "余额不足", "购买后阅读"
    )

    fun detectReason(httpCode: Int, url: String, plainText: String): String? {
        if (httpCode == 401 || httpCode == 402 || httpCode == 403) {
            return "遇到访问/付费限制 (HTTP $httpCode)，已自动停止"
        }
        val lowerUrl = url.lowercase()
        if (lowerUrl.contains("/vip/") || lowerUrl.contains("onebook_vip") || lowerUrl.contains("login")) {
            return "已到达付费/登录章节，已自动停止"
        }
        if (plainText.length < 600) {
            val lowerText = plainText.lowercase()
            if (PAYWALL_KEYWORDS.any { lowerText.contains(it) }) {
                return "检测到 VIP 付费墙提示，已自动停止；请前往官网正版订阅"
            }
        }
        return null
    }
}

enum class SearchFilterMode(val label: String) {
    ALL("综合"),
    TITLE("作品名"),
    AUTHOR("作者名"),
    SIMILAR_CONTENT("相似内容")
}

data class OnlineBookResult(
    val sourceId: Long,
    val sourceName: String,
    val sourceType: SourceType,
    val title: String,
    val author: String,
    val bookUrl: String,
    val tocUrl: String = "",
    val intro: String = "",
    val lastChapter: String = "",
    /** Non-blank when the source provides direct .epub / .txt download (OPDS / WebDAV) */
    val downloadUrl: String = "",
    val downloadFormat: String = "",
    /** Non-blank when an OPDS search entry points to a sub-entry (.opds) holding acquisition links */
    val opdsEntryUrl: String = "",
    /** Optional badge explaining why this book matched (e.g. "相似书名 86%" / "内容相似 · 历史演义") */
    val matchTag: String = "",
    val similarityScore: Float = 0f
) {
    val isDirectDownload: Boolean
        get() = (downloadUrl.isNotBlank() &&
            (downloadFormat.equals("EPUB", ignoreCase = true) || downloadFormat.equals("TXT", ignoreCase = true))) ||
            opdsEntryUrl.isNotBlank()
}

data class OnlineChapterItem(
    val index: Int,
    val title: String,
    val url: String
)

data class OpdsConfig(
    val catalogUrl: String = "",
    val searchUrlTemplate: String = "",
    val username: String = "",
    val password: String = ""
)

data class WebDavConfig(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = ""
)

data class LegadoWebConfig(
    val serverUrl: String = "",
    val accessToken: String = ""
)

data class CustomWebsiteConfig(
    val siteUrl: String = "",
    val searchUrlTemplate: String = "",
    val preferDownloadLinks: Boolean = true
)

data class SearchProgressEvent(
    val results: List<OnlineBookResult>,
    val completedSources: Int,
    val totalSources: Int,
    val finished: Boolean,
    val warningMessage: String? = null
)

interface OnlineBookProvider {
    val supportedType: SourceType

    suspend fun search(
        source: BookSourceEntity,
        keyword: String,
        filterMode: SearchFilterMode
    ): List<OnlineBookResult>

    suspend fun fetchToc(
        source: BookSourceEntity,
        bookUrl: String,
        tocUrl: String
    ): List<OnlineChapterItem>

    suspend fun fetchChapterContent(
        source: BookSourceEntity,
        chapterUrl: String
    ): String
}

object SearchResultFilter {

    fun matchesFilter(
        title: String,
        author: String,
        keyword: String,
        mode: SearchFilterMode,
        serverFiltered: Boolean = false
    ): Boolean {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty()) return true
        // When the upstream server already searched by keyword and user chose ALL,
        // keep server results so cross-script (简/繁) or subtitle matches are never dropped.
        if (serverFiltered && (mode == SearchFilterMode.ALL || mode == SearchFilterMode.SIMILAR_CONTENT)) return true

        val t = title.lowercase()
        val a = author.lowercase()
        val tokens = kw.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return when (mode) {
            SearchFilterMode.TITLE -> tokens.all { t.contains(it) } || t.contains(kw) ||
                SimilarBookMatcher.titleSimilarity(title, keyword) >= 0.32f
            SearchFilterMode.AUTHOR -> tokens.all { a.contains(it) } || a.contains(kw)
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT ->
                tokens.all { t.contains(it) || a.contains(it) } || t.contains(kw) || a.contains(kw) ||
                    SimilarBookMatcher.titleSimilarity(title, keyword) >= 0.30f
        }
    }

    fun relevanceScore(
        item: OnlineBookResult,
        keyword: String,
        mode: SearchFilterMode
    ): Int {
        val kw = keyword.trim().lowercase()
        val t = item.title.trim().lowercase()
        val a = item.author.trim().lowercase()
        var score = 0
        val titleSim = SimilarBookMatcher.titleSimilarity(item.title, keyword)
        when (mode) {
            SearchFilterMode.TITLE -> {
                if (t == kw) score += 120
                else if (t.startsWith(kw)) score += 75
                else if (t.contains(kw)) score += 45
                score += (titleSim * 65f).toInt()
            }
            SearchFilterMode.AUTHOR -> {
                if (a == kw) score += 120
                else if (a.startsWith(kw)) score += 75
                else if (a.contains(kw)) score += 45
            }
            SearchFilterMode.SIMILAR_CONTENT -> {
                val (contentSim, _) = SimilarBookMatcher.queryContentSimilarity(keyword, item)
                score += (contentSim * 120f).toInt()
                score += (titleSim * 35f).toInt()
            }
            SearchFilterMode.ALL -> {
                if (t == kw || a == kw) score += 120
                else if (t.startsWith(kw) || a.startsWith(kw)) score += 70
                else if (t.contains(kw) || a.contains(kw)) score += 40
                score += (titleSim * 50f).toInt()
            }
        }
        if (item.isDirectDownload) score += 8
        return score
    }
}
