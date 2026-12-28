package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import java.net.URI

data class SourceDedupPlan(
    val kept: List<BookSourceEntity>,
    val duplicateIds: List<Long>,
    val duplicateGroups: Int
)

data class SourceHealthIssue(
    val sourceId: Long,
    val sourceName: String,
    val reason: String,
    val severe: Boolean
)

/**
 * Pure-Kotlin book source URL canonicalizer, deduplicator, and offline rule-integrity auditor.
 * Operates strictly offline on local metadata/rules (never makes third-party requests).
 */
object SourceDeduplicator {

    private val SEMANTIC_ROUTE_FRAGMENTS = setOf("author", "title", "book", "search")

    /**
     * Produces a canonical deduplication key for a book source's `(type, baseUrl)`:
     * - Trims whitespace and normalizes scheme (`http` and `https` map to same host+path key)
     * - Lowercases host, removes default port `:80`/`:443` and trailing `/`
     * - Preserves known semantic mode fragments (e.g. `#author`) while stripping decorative tags (`#tag`, `#🎃`, `##备注`)
     */
    fun canonicalSourceKey(baseUrl: String, type: String): String {
        val raw = baseUrl.trim()
        val beforeDoubleHash = raw.substringBefore("##").trim()
        val hashIdx = beforeDoubleHash.indexOf('#')
        val urlWithoutHash = if (hashIdx >= 0) beforeDoubleHash.substring(0, hashIdx).trim() else beforeDoubleHash
        val rawFragment = if (hashIdx >= 0) beforeDoubleHash.substring(hashIdx + 1).trim().lowercase() else ""
        val keepFragment = if (rawFragment in SEMANTIC_ROUTE_FRAGMENTS) "#$rawFragment" else ""

        val normalizedUrl = runCatching {
            val withScheme = if (urlWithoutHash.contains("://")) urlWithoutHash else "https://$urlWithoutHash"
            val uri = URI(withScheme)
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) {
                urlWithoutHash.lowercase().trimEnd('/')
            } else {
                val portPart = when (uri.port) {
                    -1, 80, 443 -> ""
                    else -> ":${uri.port}"
                }
                val pathPart = uri.rawPath.orEmpty().trimEnd('/')
                val queryPart = uri.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
                "$host$portPart$pathPart$queryPart"
            }
        }.getOrElse {
            urlWithoutHash
                .removePrefix("https://")
                .removePrefix("http://")
                .lowercase()
                .trimEnd('/')
        }

        return "${type.trim().uppercase()}|$normalizedUrl$keepFragment"
    }

    /**
     * Finds duplicate sources sharing the same canonical `(type, URL)` key and selects the best
     * entry to keep per group (prefers enabled > fully supported > richer config > newer).
     */
    fun planDeduplication(sources: List<BookSourceEntity>): SourceDedupPlan {
        if (sources.size <= 1) {
            return SourceDedupPlan(kept = sources, duplicateIds = emptyList(), duplicateGroups = 0)
        }

        val grouped = LinkedHashMap<String, MutableList<BookSourceEntity>>()
        for (src in sources) {
            val key = canonicalSourceKey(src.baseUrl, src.type)
            grouped.computeIfAbsent(key) { mutableListOf() }.add(src)
        }

        val kept = mutableListOf<BookSourceEntity>()
        val duplicateIds = mutableListOf<Long>()
        var dupGroups = 0

        for (group in grouped.values) {
            if (group.size == 1) {
                kept.add(group[0])
            } else {
                dupGroups++
                val ranked = group.sortedWith(
                    compareByDescending<BookSourceEntity> { it.enabled }
                        .thenByDescending { !it.hasUnsupportedJs }
                        .thenByDescending { it.configJson.length }
                        .thenByDescending { it.addedAt }
                        .thenBy { it.id }
                )
                kept.add(ranked.first())
                for (i in 1 until ranked.size) {
                    duplicateIds.add(ranked[i].id)
                }
            }
        }

        return SourceDedupPlan(
            kept = kept,
            duplicateIds = duplicateIds,
            duplicateGroups = dupGroups
        )
    }

    /**
     * Offline structural check for a book source's JSON configuration & required selectors.
     * Returns null if structurally healthy, or a [SourceHealthIssue] describing what is missing.
     */
    fun auditSourceIntegrity(source: BookSourceEntity): SourceHealthIssue? {
        if (source.baseUrl.isBlank()) {
            return SourceHealthIssue(source.id, source.name, "缺少站点基础 URL", severe = true)
        }
        val type = runCatching { SourceType.valueOf(source.type) }.getOrDefault(SourceType.LEGADO)
        if (type != SourceType.LEGADO) return null

        val obj = runCatching { JsonParser.parseString(source.configJson).asJsonObject }.getOrNull()
            ?: return SourceHealthIssue(source.id, source.name, "JSON 配置损坏", severe = true)

        val searchUrl = obj.get("searchUrl")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        if (searchUrl.isBlank()) {
            return SourceHealthIssue(source.id, source.name, "缺少 searchUrl 搜索地址", severe = true)
        }
        val ruleSearch = obj.get("ruleSearch")?.takeIf { it.isJsonObject }?.asJsonObject
        val bookList = ruleSearch?.get("bookList")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        if (bookList.isBlank()) {
            return SourceHealthIssue(source.id, source.name, "缺少 ruleSearch.bookList 规则", severe = true)
        }
        val ruleToc = obj.get("ruleToc")?.takeIf { it.isJsonObject }?.asJsonObject
        val chapterList = ruleToc?.get("chapterList")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val ruleContent = obj.get("ruleContent")?.takeIf { it.isJsonObject }?.asJsonObject
        val contentRule = ruleContent?.get("content")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        if (chapterList.isBlank() || contentRule.isBlank()) {
            return SourceHealthIssue(source.id, source.name, "缺少目录或正文解析规则", severe = true)
        }
        if (LegadoRuleEvaluator.containsUnsupportedJs(source.configJson)) {
            return SourceHealthIssue(source.id, source.name, "依赖无头 WebView 或登录校验脚本", severe = false)
        }
        return null
    }
}
