package com.watchreader.engine.source

import kotlin.math.min
import kotlin.math.sqrt

data class ScoredBookMatch(
    val book: OnlineBookResult,
    val score: Float,
    val reason: String
)

private data class ThemeProfile(
    val label: String,
    val keywords: Set<String>,
    val searchSeeds: List<String>
)

/**
 * Lightweight on-device similarity engine for WatchReader online search:
 * 1. Similar-Title matching: Traditional/Simplified normalization + edition-suffix stripping +
 *    character Bigram Dice coefficient + LCS overlap.
 * 2. Similar-Content matching: character 2-gram TF cosine similarity + literary theme tagging +
 *    author affinity + smart query expansion (capped to 2 expansions to protect watch battery).
 */
object SimilarBookMatcher {

    private val TRAD_TO_SIMP = mapOf(
        '國' to '国', '紅' to '红', '樓' to '楼', '夢' to '梦', '遊' to '游', '記' to '记',
        '滸' to '浒', '傳' to '传', '義' to '义', '魯' to '鲁', '論' to '论', '語' to '语',
        '經' to '经', '書' to '书', '詩' to '诗', '詞' to '词', '齋' to '斋', '誌' to '志',
        '異' to '异', '資' to '资', '鑑' to '鉴', '孫' to '孙', '莊' to '庄', '韓' to '韩',
        '戰' to '战', '漢' to '汉', '東' to '东', '華' to '华', '龍' to '龙', '風' to '风',
        '雲' to '云', '劍' to '剑', '俠' to '侠', '羅' to '罗', '貫' to '贯', '吳' to '吴',
        '蘭' to '兰', '說' to '说', '話' to '话', '學' to '学', '問' to '问', '無' to '无',
        '與' to '与', '為' to '为', '萬' to '万', '開' to '开', '關' to '关', '門' to '门',
        '馬' to '马', '鳥' to '鸟', '長' to '长', '飛' to '飞', '點' to '点', '評' to '评',
        '匯' to '汇', '體' to '体', '圖' to '图', '歷' to '历', '紀' to '纪', '錄' to '录',
        '選' to '选', '編' to '编', '輯' to '辑', '譯' to '译', '雜' to '杂', '舊' to '旧',
        '雙' to '双', '實' to '实', '寶' to '宝', '宮' to '宫', '寶' to '宝', '鏡' to '镜'
    )

    private val EDITION_NOISE_REGEX = Regex(
        """(\([^)]*\)|（[^）]*）|\[[^\]]*]|【[^】]*】|全集|全本|精校版?|脂评汇校本?|简体横排|白话|注释版?|评点本?|上册|下册|中册|卷[一二三四五六七八九十\d]+|volume\s*\d+|chinese|english)""",
        RegexOption.IGNORE_CASE
    )

    private val PUNCT_REGEX = Regex("""[\s《》〈〉「」『』“”"'·•\-—_:：,，.。!！?？/\\|;；、~`]+""")

    private val STOP_WORDS = setOf(
        "的", "了", "和", "是", "在", "与", "之", "中", "为", "有", "一", "不", "人", "上", "下",
        "the", "and", "of", "in", "to", "a", "an", "by", "for", "with", "on"
    )

    private val THEME_PROFILES = listOf(
        ThemeProfile(
            label = "三国历史",
            keywords = setOf("三国", "曹操", "刘备", "诸葛亮", "孙权", "赤壁", "魏书", "蜀书", "吴书", "罗贯中", "陈寿", "汉末", "关羽", "张飞", "司马懿"),
            searchSeeds = listOf("三国", "史记")
        ),
        ThemeProfile(
            label = "历史演义",
            keywords = setOf("史记", "资治通鉴", "演义", "列国", "春秋", "战国", "汉书", "唐书", "明史", "隋唐", "水浒", "梁山", "宋江", "五代", "司马迁", "正史", "秘史"),
            searchSeeds = listOf("演义", "史记")
        ),
        ThemeProfile(
            label = "红学世情",
            keywords = setOf("红楼", "石头记", "贾宝玉", "林黛玉", "薛宝钗", "曹雪芹", "金瓶梅", "儒林外史", "世情", "大观园", "脂评"),
            searchSeeds = listOf("红楼梦", "儒林外史")
        ),
        ThemeProfile(
            label = "神魔志怪",
            keywords = setOf("西游", "孙悟空", "封神", "聊斋", "山海经", "搜神记", "狐仙", "妖怪", "鬼怪", "神仙", "仙侠", "修仙", "奇幻", "吴承恩", "蒲松龄"),
            searchSeeds = listOf("西游记", "聊斋")
        ),
        ThemeProfile(
            label = "武侠江湖",
            keywords = setOf("武侠", "江湖", "剑客", "大侠", "三侠五义", "七侠五义", "侠客", "刀剑", "武林", "镖局", "少林"),
            searchSeeds = listOf("侠义", "水浒")
        ),
        ThemeProfile(
            label = "诸子经典",
            keywords = setOf("论语", "孟子", "老子", "道德经", "庄子", "韩非子", "墨子", "孙子兵法", "易经", "周易", "礼记", "大学", "中庸", "经部", "子部"),
            searchSeeds = listOf("论语", "道德经")
        ),
        ThemeProfile(
            label = "诗词散文",
            keywords = setOf("唐诗", "宋词", "诗经", "楚辞", "古文观止", "李白", "杜甫", "苏轼", "辛弃疾", "李清照", "诗词", "词选", "文集", "随笔", "散文"),
            searchSeeds = listOf("唐诗", "苏轼")
        ),
        ThemeProfile(
            label = "近现代文学",
            keywords = setOf("鲁迅", "呐喊", "彷徨", "朝花夕拾", "野草", "朱自清", "老舍", "张爱玲", "巴金", "沈从文", "民国", "杂文", "短篇"),
            searchSeeds = listOf("鲁迅", "呐喊")
        ),
        ThemeProfile(
            label = "推理悬疑",
            keywords = setOf("侦探", "破案", "福尔摩斯", "悬疑", "推理", "公案", "狄公案", "包公案", "sherlock", "holmes", "detective", "mystery"),
            searchSeeds = listOf("公案", "Sherlock")
        ),
        ThemeProfile(
            label = "世界名著",
            keywords = setOf("alice", "wonderland", "pride", "prejudice", "austen", "dickens", "carroll", "shakespeare", "melville", "verne", "adventure", "novel"),
            searchSeeds = listOf("Alice", "Pride")
        )
    )

    fun normalizeText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.lowercase()) {
            sb.append(TRAD_TO_SIMP[ch] ?: ch)
        }
        return sb.toString()
    }

    fun normalizeTitle(rawTitle: String): String {
        val simplified = normalizeText(rawTitle)
        val noEdition = EDITION_NOISE_REGEX.replace(simplified, " ")
        return PUNCT_REGEX.replace(noEdition, "").trim()
    }

    /**
     * Computes similarity in [0.0, 1.0] between two book titles using normalized Bigram Dice + LCS.
     */
    fun titleSimilarity(titleA: String, titleB: String): Float {
        val a = normalizeTitle(titleA)
        val b = normalizeTitle(titleB)
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f

        val containsBonus = when {
            a.contains(b) || b.contains(a) -> {
                val ratio = min(a.length, b.length).toFloat() / maxOf(a.length, b.length).toFloat()
                0.55f + 0.35f * ratio
            }
            else -> 0f
        }

        val dice = bigramDice(a, b)
        val lcs = lcsLength(a, b).toFloat() / maxOf(a.length, b.length).toFloat()
        val commonPrefix = commonPrefixLength(a, b)
        val prefixBonus = if (commonPrefix >= 2) {
            (commonPrefix.toFloat() / min(a.length, b.length).toFloat()) * 0.18f
        } else {
            0f
        }
        val combined = (0.55f * dice + 0.45f * lcs + prefixBonus).coerceIn(0f, 1f)
        return maxOf(combined, containsBonus).coerceIn(0f, 1f)
    }

    fun extractThemes(text: String): Set<String> {
        val norm = normalizeText(text)
        if (norm.isBlank()) return emptySet()
        val matched = LinkedHashSet<String>()
        for (profile in THEME_PROFILES) {
            if (profile.keywords.any { kw -> norm.contains(kw) }) {
                matched.add(profile.label)
            }
        }
        return matched
    }

    /**
     * Evaluates content/theme similarity between a free-text query and an online book result.
     */
    fun queryContentSimilarity(query: String, book: OnlineBookResult): Pair<Float, String> {
        val normQuery = normalizeText(query)
        val bookBlob = normalizeText("${book.title} ${book.author} ${book.intro} ${book.lastChapter}")
        val queryThemes = extractThemes(normQuery)
        val bookThemes = extractThemes(bookBlob)
        val sharedThemes = queryThemes.intersect(bookThemes)

        val cosine = bigramCosine(normQuery, bookBlob)
        val themeScore = if (sharedThemes.isNotEmpty()) {
            0.48f + 0.15f * min(sharedThemes.size, 3)
        } else {
            0f
        }
        val titleOverlap = titleSimilarity(query, book.title)
        val finalScore = maxOf(cosine * 0.85f + themeScore * 0.55f, themeScore, titleOverlap * 0.7f)
            .coerceIn(0f, 1f)

        val reason = when {
            sharedThemes.isNotEmpty() -> "同题材：${sharedThemes.first()}"
            cosine >= 0.25f -> "内容相似 ${(finalScore * 100).toInt()}%"
            titleOverlap >= 0.45f -> "相似书名 ${(titleOverlap * 100).toInt()}%"
            else -> "关联内容"
        }
        return finalScore to reason
    }

    /**
     * Computes content & thematic similarity between two books.
     */
    fun contentSimilarity(seed: OnlineBookResult, candidate: OnlineBookResult): Pair<Float, String> {
        val seedBlob = normalizeText("${seed.title} ${seed.author} ${seed.intro} ${seed.lastChapter}")
        val candBlob = normalizeText("${candidate.title} ${candidate.author} ${candidate.intro} ${candidate.lastChapter}")

        val seedThemes = extractThemes(seedBlob)
        val candThemes = extractThemes(candBlob)
        val sharedThemes = seedThemes.intersect(candThemes)

        val sameAuthor = isMeaningfulSameAuthor(seed.author, candidate.author)
        val cosine = bigramCosine(seedBlob, candBlob)
        val titleSim = titleSimilarity(seed.title, candidate.title)

        var score = cosine * 0.72f
        if (sharedThemes.isNotEmpty()) {
            score += 0.36f + 0.10f * min(sharedThemes.size - 1, 2)
        }
        if (sameAuthor) {
            score += 0.28f
        }
        if (titleSim in 0.25f..0.85f) {
            score += titleSim * 0.18f
        }
        val clamped = score.coerceIn(0f, 1f)

        val reason = when {
            sameAuthor && sharedThemes.isNotEmpty() -> "同作者 · ${sharedThemes.first()}"
            sameAuthor -> "同作者：${candidate.author}"
            sharedThemes.isNotEmpty() -> "同题材：${sharedThemes.first()}"
            clamped >= 0.22f -> "内容相似 ${(clamped * 100).toInt()}%"
            else -> ""
        }
        return clamped to reason
    }

    fun findSimilarTitleBooks(
        seed: OnlineBookResult,
        pool: List<OnlineBookResult>,
        limit: Int = 8
    ): List<ScoredBookMatch> {
        val seedKey = "${seed.sourceId}|${seed.bookUrl}"
        return pool.asSequence()
            .filter { "${it.sourceId}|${it.bookUrl}" != seedKey }
            .map { cand ->
                val sim = titleSimilarity(seed.title, cand.title)
                val reason = when {
                    sim >= 0.95f -> "同名/异版 (${cand.sourceName})"
                    sim >= 0.65f -> "高度相似书名 ${(sim * 100).toInt()}%"
                    else -> "相似书名 ${(sim * 100).toInt()}%"
                }
                ScoredBookMatch(cand, sim, reason)
            }
            .filter { it.score >= 0.30f }
            .sortedByDescending { it.score }
            .take(limit)
            .toList()
    }

    fun findSimilarContentBooks(
        seed: OnlineBookResult,
        pool: List<OnlineBookResult>,
        limit: Int = 8
    ): List<ScoredBookMatch> {
        val seedKey = "${seed.sourceId}|${seed.bookUrl}"
        val seedNormTitle = normalizeTitle(seed.title)
        return pool.asSequence()
            .filter { "${it.sourceId}|${it.bookUrl}" != seedKey }
            // Prefer genuinely different works rather than exact duplicate titles from another source
            .filter { normalizeTitle(it.title) != seedNormTitle }
            .map { cand ->
                val (sim, reason) = contentSimilarity(seed, cand)
                ScoredBookMatch(cand, sim, reason)
            }
            .filter { it.score >= 0.18f && it.reason.isNotBlank() }
            .sortedByDescending { it.score }
            .take(limit)
            .toList()
    }

    /**
     * Generates up to 2 lightweight fallback/expansion search terms for similar titles or similar content.
     */
    fun expandSimilarQueries(keyword: String, mode: SearchFilterMode): List<String> {
        val clean = normalizeText(keyword).trim()
        if (clean.isEmpty()) return emptyList()
        val expansions = LinkedHashSet<String>()

        if (mode == SearchFilterMode.SIMILAR_CONTENT) {
            for (profile in THEME_PROFILES) {
                if (profile.keywords.any { clean.contains(it) }) {
                    profile.searchSeeds.forEach { seed ->
                        if (!seed.equals(clean, ignoreCase = true)) {
                            expansions.add(seed)
                        }
                    }
                }
                if (expansions.size >= 2) break
            }
        }

        // Core title stem fallback (e.g. "三国演义" -> "三国", "红楼梦脂评本" -> "红楼")
        val normTitle = normalizeTitle(clean)
        if (normTitle.length >= 3) {
            val stem2 = normTitle.take(2)
            if (stem2 != clean) expansions.add(stem2)
        }
        // If multi-word phrase, also try the longest meaningful token
        val tokens = clean.split(Regex("""[\s，,。、]+"""))
            .map { it.trim() }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .sortedByDescending { it.length }
        tokens.firstOrNull()?.let { tok ->
            if (tok != clean) expansions.add(tok)
        }

        return expansions.take(2)
    }

    /**
     * Builds targeted queries to search across all sources for books similar to [seed].
     */
    fun buildSeedExpansionQueries(seed: OnlineBookResult, byContent: Boolean): List<String> {
        val queries = LinkedHashSet<String>()
        val normTitle = normalizeTitle(seed.title)
        if (!byContent) {
            // Similar titles: full normalized title + 2-char core stem
            if (normTitle.length >= 2) queries.add(normTitle)
            if (normTitle.length >= 3) queries.add(normTitle.take(2))
        } else {
            // Similar content: theme seeds + author name (if meaningful)
            val blob = normalizeText("${seed.title} ${seed.author} ${seed.intro}")
            for (profile in THEME_PROFILES) {
                if (profile.keywords.any { blob.contains(it) }) {
                    profile.searchSeeds.forEach { s ->
                        if (normalizeTitle(s) != normTitle) queries.add(s)
                    }
                }
                if (queries.size >= 2) break
            }
            val cleanAuthor = seed.author.trim()
            if (cleanAuthor.length in 2..12 && !isGenericAuthor(cleanAuthor)) {
                queries.add(cleanAuthor)
            }
            if (queries.isEmpty() && normTitle.length >= 2) {
                queries.add(normTitle.take(2))
            }
        }
        return queries.take(2)
    }

    /**
     * Annotates search results with readable match badges (精准命中 / 相似书名 / 内容相似).
     */
    fun annotateMatchTags(
        results: List<OnlineBookResult>,
        keyword: String,
        mode: SearchFilterMode
    ): List<OnlineBookResult> {
        val normKw = normalizeTitle(keyword)
        return results.map { item ->
            val titleSim = titleSimilarity(item.title, keyword)
            val normTitle = normalizeTitle(item.title)
            val normAuthor = normalizeText(item.author)

            val (tag, simScore) = when (mode) {
                SearchFilterMode.SIMILAR_CONTENT -> {
                    val (cSim, cReason) = queryContentSimilarity(keyword, item)
                    cReason to cSim
                }
                SearchFilterMode.AUTHOR -> {
                    if (SearchResultFilter.matchesAuthorExact(item.author, keyword)) "作者精确命中" to 1f
                    else "关联作者" to 0.5f
                }
                SearchFilterMode.TITLE, SearchFilterMode.ALL -> {
                    when {
                        normKw.isNotEmpty() && normTitle == normKw -> "精准匹配" to 1f
                        normKw.isNotEmpty() && normTitle.contains(normKw) -> "书名命中" to maxOf(0.85f, titleSim)
                        normAuthor.contains(normalizeText(keyword)) -> "作者命中" to 0.9f
                        titleSim >= 0.40f -> "相似书名 ${(titleSim * 100).toInt()}%" to titleSim
                        else -> {
                            val (cSim, cReason) = queryContentSimilarity(keyword, item)
                            if (cSim >= 0.25f) cReason to cSim else "相似书名" to titleSim
                        }
                    }
                }
            }
            item.copy(matchTag = tag, similarityScore = simScore)
        }
    }

    private fun isMeaningfulSameAuthor(a: String, b: String): Boolean {
        val na = normalizeText(a).trim()
        val nb = normalizeText(b).trim()
        if (na.length < 2 || nb.length < 2) return false
        if (isGenericAuthor(na) || isGenericAuthor(nb)) return false
        return na == nb || na.contains(nb) || nb.contains(na)
    }

    private fun isGenericAuthor(author: String): Boolean {
        val lower = author.lowercase()
        return lower.contains("未知") || lower.contains("公开") || lower.contains("维基") ||
            lower.contains("open library") || lower.contains("webdav") || lower.contains("gutenberg")
    }

    private fun toBigrams(text: String): Map<String, Int> {
        val cleaned = PUNCT_REGEX.replace(text, "")
        if (cleaned.isEmpty()) return emptyMap()
        if (cleaned.length == 1) return mapOf(cleaned to 1)
        val counts = HashMap<String, Int>(cleaned.length)
        for (i in 0 until cleaned.length - 1) {
            val bg = cleaned.substring(i, i + 2)
            counts[bg] = (counts[bg] ?: 0) + 1
        }
        return counts
    }

    private fun bigramDice(a: String, b: String): Float {
        val mapA = toBigrams(a)
        val mapB = toBigrams(b)
        if (mapA.isEmpty() || mapB.isEmpty()) return 0f
        var intersection = 0
        for ((k, va) in mapA) {
            val vb = mapB[k] ?: continue
            intersection += min(va, vb)
        }
        val total = mapA.values.sum() + mapB.values.sum()
        return if (total == 0) 0f else (2f * intersection) / total.toFloat()
    }

    private fun bigramCosine(a: String, b: String): Float {
        val mapA = toBigrams(a)
        val mapB = toBigrams(b)
        if (mapA.isEmpty() || mapB.isEmpty()) return 0f
        var dot = 0.0
        for ((k, va) in mapA) {
            val vb = mapB[k] ?: continue
            dot += va.toDouble() * vb.toDouble()
        }
        if (dot == 0.0) return 0f
        val normA = sqrt(mapA.values.sumOf { it.toDouble() * it.toDouble() })
        val normB = sqrt(mapB.values.sumOf { it.toDouble() * it.toDouble() })
        return if (normA == 0.0 || normB == 0.0) 0f else (dot / (normA * normB)).toFloat().coerceIn(0f, 1f)
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = min(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private fun lcsLength(a: String, b: String): Int {
        val s1 = if (a.length > 32) a.take(32) else a
        val s2 = if (b.length > 32) b.take(32) else b
        var prev = IntArray(s2.length + 1)
        var curr = IntArray(s2.length + 1)
        for (i in 1..s1.length) {
            for (j in 1..s2.length) {
                curr[j] = if (s1[i - 1] == s2[j - 1]) {
                    prev[j - 1] + 1
                } else {
                    maxOf(prev[j], curr[j - 1])
                }
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[s2.length]
    }
}
