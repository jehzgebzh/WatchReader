package com.watchreader.engine.source

import androidx.compose.runtime.Immutable
import com.watchreader.data.db.BookSourceEntity

enum class SourceType(val displayName: String, val badge: String) {
    LEGADO("Legado规则", "规则"),
    LEGADO_WEB("Legado服务", "Web伴侣"),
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

enum class WorkCategory(val label: String) {
    ORIGINAL("原著"),
    SPIN_OFF("外传"),
    FANFIC("同人")
}

/**
 * User-configurable online book selection weights across Original / Spin-off / Fanfic works.
 * Normalized ratios actively drive search result ranking in [SearchResultFilter.relevanceScore].
 */
@Immutable
data class BookSelectionWeights(
    val original: Int = DEFAULT_ORIGINAL,
    val spinOff: Int = DEFAULT_SPIN_OFF,
    val fanfic: Int = DEFAULT_FANFIC
) {
    companion object {
        const val DEFAULT_ORIGINAL = 60
        const val DEFAULT_SPIN_OFF = 25
        const val DEFAULT_FANFIC = 15
        val DEFAULT = BookSelectionWeights()
    }

    val safeOriginal: Int get() = original.coerceIn(0, 100)
    val safeSpinOff: Int get() = spinOff.coerceIn(0, 100)
    val safeFanfic: Int get() = fanfic.coerceIn(0, 100)
    val totalWeight: Int get() = safeOriginal + safeSpinOff + safeFanfic

    fun rawWeight(category: WorkCategory): Int = when (category) {
        WorkCategory.ORIGINAL -> safeOriginal
        WorkCategory.SPIN_OFF -> safeSpinOff
        WorkCategory.FANFIC -> safeFanfic
    }

    fun normalizedRatio(category: WorkCategory): Float {
        val sum = totalWeight
        if (sum <= 0) return 1f / 3f
        return rawWeight(category).toFloat() / sum.toFloat()
    }

    fun percent(category: WorkCategory): Int = (normalizedRatio(category) * 100f).toInt()

    fun summaryLabel(): String = "原${percent(WorkCategory.ORIGINAL)}%/外${percent(WorkCategory.SPIN_OFF)}%/同${percent(WorkCategory.FANFIC)}%"
}

/**
 * Classifies an online search result into Original / Spin-off / Fanfic using title & intro signals.
 */
object WorkCategoryClassifier {

    private val FANFIC_REGEX = Regex(
        """同人|二创|衍生同人|综漫|诸天|无限流|穿越之|重生之|系统|签到|开局|反派|配角|攻略|盘点|剧透|直播间|魔改|从.{1,10}开始|在.{1,10}当|斗罗之|火影之|海贼之|霍格沃茨之|柯南之|漫威之|西游之|三国之.{0,8}(?:系统|签到|开局|重生|穿越)|fanfic|doujin""",
        RegexOption.IGNORE_CASE
    )

    private val SPIN_OFF_REGEX = Regex(
        """外传|番外|前传|后传|别传|续传|续集|续篇|新传|秘传|逸史|补遗|补编|旁传|特别篇|衍生篇|序传|side\s*story|gaiden|spin[-\s]?off""",
        RegexOption.IGNORE_CASE
    )

    fun classify(item: OnlineBookResult, keyword: String = ""): WorkCategory {
        return classify(item.title, item.intro, keyword)
    }

    fun classify(title: String, intro: String = "", keyword: String = ""): WorkCategory {
        val cleanTitle = title.trim()
        val combined = "$cleanTitle ${intro.take(140)}"
        val kw = keyword.trim()
        // If the query itself explicitly asks for a known classic title (e.g. exact match), treat exact title as Original
        if (kw.isNotBlank() && cleanTitle.equals(kw, ignoreCase = true) && !FANFIC_REGEX.containsMatchIn(cleanTitle)) {
            return WorkCategory.ORIGINAL
        }
        return when {
            FANFIC_REGEX.containsMatchIn(cleanTitle) -> WorkCategory.FANFIC
            SPIN_OFF_REGEX.containsMatchIn(cleanTitle) -> WorkCategory.SPIN_OFF
            FANFIC_REGEX.containsMatchIn(combined) -> WorkCategory.FANFIC
            SPIN_OFF_REGEX.containsMatchIn(combined) -> WorkCategory.SPIN_OFF
            else -> WorkCategory.ORIGINAL
        }
    }
}

@Immutable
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
    val similarityScore: Float = 0f,
    val workCategory: WorkCategory = WorkCategory.ORIGINAL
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

    private val AUTHOR_PREFIX_REGEX = Regex("""^(?:作者|著|原著|编著|撰|编|文|by)\s*[:：]?\s*""", RegexOption.IGNORE_CASE)
    private val AUTHOR_BRACKET_META_REGEX = Regex("""[\(\[（【][^)\]）】]{1,12}[\)\]）】]""")
    private val AUTHOR_ROLE_SUFFIX_REGEX = Regex("""\s*(?:原著|编著|著|撰|编|译|校注|整理|作品)$""")
    private val AUTHOR_MULTI_SPLIT_REGEX = Regex("""[/、,，;&＆|]+""")
    private val UNKNOWN_AUTHORS = setOf("", "未知", "未知作者", "佚名", "无名氏", "unknown", "自定义网站")

    /**
     * Normalizes a single author segment by removing decorative role labels (e.g. "作者：金庸 著", "[明]罗贯中")
     * without loosening substring matching.
     */
    internal fun normalizeSingleAuthorName(raw: String): String {
        var s = raw.trim()
            .replace('\u3000', ' ')
            .replace(Regex("""\s+"""), " ")
        s = AUTHOR_PREFIX_REGEX.replace(s, "").trim()
        s = AUTHOR_BRACKET_META_REGEX.replace(s, "").trim()
        s = AUTHOR_ROLE_SUFFIX_REGEX.replace(s, "").trim()
        return s.lowercase()
    }

    /**
     * Strict exact author matching:
     * Splits multi-author fields (e.g. "罗贯中 / 施耐庵") and requires an exact normalized match
     * against at least one author name. Never allows substring/contains/fuzzy matches so searching
     * "金庸" will NEVER include "金庸新" or "小金庸".
     */
    fun matchesAuthorExact(candidateAuthor: String, queryAuthor: String): Boolean {
        val target = normalizeSingleAuthorName(queryAuthor)
        if (target.isEmpty()) return false
        val rawCand = candidateAuthor.trim()
        if (rawCand.isEmpty()) return false

        val wholeNorm = normalizeSingleAuthorName(rawCand)
        if (wholeNorm in UNKNOWN_AUTHORS) return false
        if (wholeNorm == target) return true

        val parts = AUTHOR_MULTI_SPLIT_REGEX.split(rawCand)
            .map { normalizeSingleAuthorName(it) }
            .filter { it.isNotEmpty() && it !in UNKNOWN_AUTHORS }
        return parts.any { it == target }
    }

    fun matchesFilter(
        title: String,
        author: String,
        keyword: String,
        mode: SearchFilterMode,
        serverFiltered: Boolean = false
    ): Boolean {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty()) return true
        // Author search MUST ALWAYS enforce strict exact author matching, even when server-filtered!
        if (mode == SearchFilterMode.AUTHOR) {
            return matchesAuthorExact(author, keyword)
        }
        // When the upstream server already searched by keyword and user chose ALL,
        // keep server results so cross-script (简/繁) or subtitle matches are never dropped.
        if (serverFiltered && (mode == SearchFilterMode.ALL || mode == SearchFilterMode.SIMILAR_CONTENT)) return true

        val t = title.lowercase()
        val a = author.lowercase()
        val tokens = kw.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return when (mode) {
            SearchFilterMode.TITLE -> tokens.all { t.contains(it) } || t.contains(kw) ||
                SimilarBookMatcher.titleSimilarity(title, keyword) >= 0.32f
            SearchFilterMode.AUTHOR -> matchesAuthorExact(author, keyword)
            SearchFilterMode.ALL, SearchFilterMode.SIMILAR_CONTENT ->
                tokens.all { t.contains(it) || a.contains(it) } || t.contains(kw) || a.contains(kw) ||
                    SimilarBookMatcher.titleSimilarity(title, keyword) >= 0.30f
        }
    }

    fun relevanceScore(
        item: OnlineBookResult,
        keyword: String,
        mode: SearchFilterMode,
        weights: BookSelectionWeights = BookSelectionWeights.DEFAULT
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
                if (matchesAuthorExact(item.author, keyword)) score += 140
                if (t == kw) score += 20
            }
            SearchFilterMode.SIMILAR_CONTENT -> {
                val (contentSim, _) = SimilarBookMatcher.queryContentSimilarity(keyword, item)
                score += (contentSim * 120f).toInt()
                score += (titleSim * 35f).toInt()
            }
            SearchFilterMode.ALL -> {
                if (t == kw || matchesAuthorExact(item.author, keyword)) score += 120
                else if (t.startsWith(kw) || a.startsWith(kw)) score += 70
                else if (t.contains(kw) || a.contains(kw)) score += 40
                score += (titleSim * 50f).toInt()
            }
        }
        if (item.isDirectDownload) score += 8

        // Apply user-configured Original / Spin-off / Fanfic selection weight
        val category = WorkCategoryClassifier.classify(item, keyword)
        val rawW = weights.rawWeight(category)
        if (weights.totalWeight > 0) {
            score += if (rawW == 0) {
                -80
            } else {
                (weights.normalizedRatio(category) * 200f).toInt()
            }
        }
        return score
    }
}
