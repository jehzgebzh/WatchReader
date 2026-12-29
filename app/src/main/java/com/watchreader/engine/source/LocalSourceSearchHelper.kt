package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceSummary
import java.util.Locale

enum class LocalSourceFilterCategory(val label: String) {
    ALL("全部书源"),
    ENABLED("仅已启用"),
    DISABLED("仅已停用"),
    LEGADO("自定义 Legado"),
    PUBLIC("内置公版/开放")
}

/**
 * Pure JVM-testable search & ranking engine for local WatchReader book sources and local
 * `.zip` / `.json` source archive files:
 * - Multi-token whitespace AND search (e.g. "笔趣 启用", "json 番茄")
 * - Matches source name, baseUrl/domain, type badge/name, and enabled/disabled status keywords
 * - Ranks exact name > prefix name > substring name > domain match > enabled sources first
 */
object LocalSourceSearchHelper {

    private val TYPE_BADGES: Map<String, String> =
        SourceType.entries.associate { it.name to it.badge.lowercase(Locale.ROOT) }

    fun tokenizeQuery(rawQuery: String): List<String> {
        return rawQuery
            .trim()
            .lowercase(Locale.ROOT)
            .split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }
    }

    fun filterAndRankSources(
        sources: List<BookSourceSummary>,
        rawQuery: String,
        category: LocalSourceFilterCategory = LocalSourceFilterCategory.ALL
    ): List<BookSourceSummary> {
        val tokens = tokenizeQuery(rawQuery)
        val filtered = sources.filter { src ->
            if (!matchesCategory(src, category)) return@filter false
            if (tokens.isEmpty()) return@filter true
            val nameLower = src.name.lowercase(Locale.ROOT)
            val urlLower = src.baseUrl.lowercase(Locale.ROOT)
            val typeLower = src.type.lowercase(Locale.ROOT)
            val badgeLower = TYPE_BADGES[src.type].orEmpty()
            val stateKeywords = if (src.enabled) "启用 已启用 开启 enabled on" else "停用 已停用 禁用 关闭 disabled off"
            tokens.all { token ->
                nameLower.contains(token) ||
                    urlLower.contains(token) ||
                    typeLower.contains(token) ||
                    badgeLower.contains(token) ||
                    stateKeywords.contains(token)
            }
        }
        if (tokens.isEmpty()) return filtered

        val joinedQuery = tokens.joinToString(" ")
        return filtered.sortedWith(
            compareBy<BookSourceSummary> { scoreSourceMatch(it, joinedQuery, tokens) }
                .thenByDescending { it.enabled }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
    }

    private fun matchesCategory(
        src: BookSourceSummary,
        category: LocalSourceFilterCategory
    ): Boolean = when (category) {
        LocalSourceFilterCategory.ALL -> true
        LocalSourceFilterCategory.ENABLED -> src.enabled
        LocalSourceFilterCategory.DISABLED -> !src.enabled
        LocalSourceFilterCategory.LEGADO ->
            src.type == SourceType.LEGADO.name || src.type == SourceType.LEGADO_WEB.name
        LocalSourceFilterCategory.PUBLIC ->
            src.type != SourceType.LEGADO.name && src.type != SourceType.LEGADO_WEB.name
    }

    private fun scoreSourceMatch(
        src: BookSourceSummary,
        joinedQuery: String,
        tokens: List<String>
    ): Int {
        val nameLower = src.name.lowercase(Locale.ROOT)
        val urlLower = src.baseUrl.lowercase(Locale.ROOT)
        return when {
            nameLower == joinedQuery -> 0
            nameLower.startsWith(joinedQuery) -> 1
            nameLower.contains(joinedQuery) -> 2
            tokens.all { nameLower.contains(it) } -> 3
            urlLower.contains(joinedQuery) -> 4
            else -> 5
        }
    }

    /**
     * Filters local `.zip` / `.json` source archive entries by filename, folder hint, or format tag
     * using multi-token AND matching with exact/prefix filename matches ranked first.
     */
    fun <T> filterLocalArchiveItems(
        items: List<T>,
        rawQuery: String,
        displayNameOf: (T) -> String,
        folderHintOf: (T) -> String,
        formatBadgeOf: (T) -> String
    ): List<T> {
        val tokens = tokenizeQuery(rawQuery)
        if (tokens.isEmpty()) return items
        val joinedQuery = tokens.joinToString(" ")
        return items
            .filter { item ->
                val name = displayNameOf(item).lowercase(Locale.ROOT)
                val folder = folderHintOf(item).lowercase(Locale.ROOT)
                val badge = formatBadgeOf(item).lowercase(Locale.ROOT)
                tokens.all { tok ->
                    name.contains(tok) || folder.contains(tok) || badge.contains(tok)
                }
            }
            .sortedWith(
                compareBy<T> { item ->
                    val name = displayNameOf(item).lowercase(Locale.ROOT)
                    when {
                        name == joinedQuery -> 0
                        name.startsWith(joinedQuery) -> 1
                        name.contains(joinedQuery) -> 2
                        else -> 3
                    }
                }.thenBy { displayNameOf(it).lowercase(Locale.ROOT) }
            )
    }
}
