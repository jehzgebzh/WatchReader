package com.watchreader.data.repo

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.db.BookSourceSummary
import com.watchreader.data.db.SearchHistoryEntity
import java.util.concurrent.atomic.AtomicBoolean
import com.watchreader.engine.source.ArchiveOrgProvider
import com.watchreader.engine.source.CustomWebsiteConfig
import com.watchreader.engine.source.LegadoRuleEvaluator
import com.watchreader.engine.source.LegadoWebConfig
import com.watchreader.engine.source.OpdsConfig
import com.watchreader.engine.source.OpenLibraryProvider
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SfacgFreeProvider
import com.watchreader.engine.source.SourceArchiveParser
import com.watchreader.engine.source.SourceDeduplicator
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.source.SourceType
import com.watchreader.engine.source.SyosetuProvider
import com.watchreader.engine.source.WebDavConfig
import com.watchreader.engine.source.WikisourceProvider
import com.watchreader.engine.source.ZonghengFreeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class ImportSourceReport(
    val importedCount: Int,
    val jsWarningCount: Int,
    val skippedCount: Int,
    val duplicateSkippedCount: Int = 0
)

data class ArchiveImportReport(
    val importedLegadoCount: Int,
    val importedWebsiteCount: Int,
    val scannedFilesCount: Int,
    val duplicateSkippedCount: Int,
    val skippedCount: Int,
    val jsWarningCount: Int,
    val failedEntries: List<String> = emptyList()
) {
    val totalImportedCount: Int get() = importedLegadoCount + importedWebsiteCount
}

data class SourceDedupReport(
    val removedCount: Int,
    val duplicateGroupCount: Int,
    val remainingCount: Int,
    val removedIds: Set<Long>
)

data class SourceAuditReport(
    val totalChecked: Int,
    val severeInvalidCount: Int,
    val webViewWarningCount: Int,
    val disabledCount: Int
)

class SourceRepository(private val database: AppDatabase) {

    private val sourceDao = database.bookSourceDao()
    private val historyDao = database.searchHistoryDao()
    private val gson = Gson()
    private val builtInsVerifiedInSession = AtomicBoolean(false)

    fun observeSources(): Flow<List<BookSourceEntity>> = sourceDao.observeAllSources()

    fun observeEnabledSourceCount(): Flow<Int> = sourceDao.observeEnabledSourceCount()

    fun observeSourceSummaries(): Flow<List<BookSourceSummary>> = sourceDao.observeSourceSummaries()

    suspend fun getAllSourcesSnapshot(): List<BookSourceEntity> = withContext(Dispatchers.IO) {
        sourceDao.getAllSourcesSnapshot()
    }

    suspend fun getEnabledSources(): List<BookSourceEntity> = withContext(Dispatchers.IO) {
        sourceDao.getEnabledSources()
    }

    companion object {
        /**
         * Pure helper for manual "next source" switching after search finishes:
         * Picks the first enabled source not yet tried for the current query (and not the current
         * active source). When all enabled sources have been tried, wraps cleanly to the next
         * source after [currentActiveId] so the user is never dead-ended.
         */
        fun pickNextManualSwitchSourceId(
            enabledSourceIds: List<Long>,
            currentActiveId: Long,
            triedSourceIds: Set<Long>
        ): Long? {
            if (enabledSourceIds.isEmpty()) return null
            val untried = enabledSourceIds.firstOrNull { it !in triedSourceIds && it != currentActiveId }
            if (untried != null) return untried
            val idx = enabledSourceIds.indexOf(currentActiveId)
            return if (idx >= 0) {
                enabledSourceIds[(idx + 1) % enabledSourceIds.size]
            } else {
                enabledSourceIds.first()
            }
        }

        /**
         * Pure helper for selecting the next batch of unsearched sources when manually switching
         * batches after an aggregated search finishes.
         */
        fun selectUnsearchedBatchIds(
            orderedEnabledIds: List<Long>,
            excludeIds: Set<Long>,
            maxCount: Int
        ): Pair<List<Long>, Int> {
            val remaining = orderedEnabledIds.filter { it !in excludeIds }
            if (remaining.isEmpty()) return emptyList<Long>() to 0
            val batch = remaining.take(maxCount.coerceAtLeast(1))
            val leftover = (remaining.size - batch.size).coerceAtLeast(0)
            return batch to leftover
        }
    }

    /**
     * Loads full [BookSourceEntity] rows (with configJson) ONLY for the top prioritized enabled sources,
     * avoiding multi-MB SQLite reads when the user has imported hundreds of Legado sources.
     * Returns `(loadedSources, totalEnabledCount)`.
     */
    suspend fun getEnabledSourcesCapped(maxCount: Int): Pair<List<BookSourceEntity>, Int> = withContext(Dispatchers.IO) {
        val summaries = sourceDao.getEnabledSourceSummaries()
        if (summaries.isEmpty()) return@withContext emptyList<BookSourceEntity>() to 0
        val prioritized = summaries.sortedWith(
            compareBy<BookSourceSummary> { it.hasUnsupportedJs }
                .thenBy { summarySpeedPriority(it.type) }
                .thenByDescending { it.addedAt }
        )
        val topIds = prioritized.take(maxCount.coerceAtLeast(1)).map { it.id }
        val loadedById = sourceDao.getSourcesByIds(topIds).associateBy { it.id }
        val orderedLoaded = topIds.mapNotNull { loadedById[it] }
        orderedLoaded to summaries.size
    }

    /**
     * Loads the next batch of prioritized enabled sources excluding [excludeIds], enabling
     * post-search manual "换下一批未搜书源" even when hundreds of sources are enabled.
     * Returns `Triple(loadedBatch, totalEnabledCount, remainingUnsearchedAfterThisBatch)`.
     */
    suspend fun getEnabledSourcesBatch(
        excludeIds: Set<Long>,
        maxCount: Int
    ): Triple<List<BookSourceEntity>, Int, Int> = withContext(Dispatchers.IO) {
        val summaries = sourceDao.getEnabledSourceSummaries()
        if (summaries.isEmpty()) return@withContext Triple(emptyList(), 0, 0)
        val prioritizedIds = summaries.sortedWith(
            compareBy<BookSourceSummary> { it.hasUnsupportedJs }
                .thenBy { summarySpeedPriority(it.type) }
                .thenByDescending { it.addedAt }
        ).map { it.id }
        val (batchIds, remainingAfter) = selectUnsearchedBatchIds(prioritizedIds, excludeIds, maxCount)
        if (batchIds.isEmpty()) return@withContext Triple(emptyList(), summaries.size, 0)
        val loadedById = sourceDao.getSourcesByIds(batchIds).associateBy { it.id }
        val orderedLoaded = batchIds.mapNotNull { loadedById[it] }
        Triple(orderedLoaded, summaries.size, remainingAfter)
    }

    private fun summarySpeedPriority(type: String): Int {
        return when (runCatching { SourceType.valueOf(type) }.getOrDefault(SourceType.LEGADO)) {
            SourceType.LEGADO_WEB -> 0
            SourceType.CUSTOM_WEBSITE -> 1
            SourceType.ZONGHENG_FREE, SourceType.SFACG_FREE -> 2
            SourceType.LEGADO -> 3
            SourceType.OPDS -> 4
            SourceType.WEBDAV -> 5
            SourceType.WIKISOURCE, SourceType.OPEN_LIBRARY, SourceType.ARCHIVE_ORG, SourceType.SYOSETU -> 6
        }
    }

    suspend fun getSourceById(sourceId: Long): BookSourceEntity? = withContext(Dispatchers.IO) {
        sourceDao.getSourceById(sourceId)
    }

    /**
     * Seeds built-in legal public-domain Chinese & bilingual book sources on first run
     * (and automatically upgrades older installs that only had the single Gutenberg source)
     * without touching any user-imported book sources.
     */
    suspend fun ensureDefaultPublicOpdsSeeded() = withContext(Dispatchers.IO) {
        if (builtInsVerifiedInSession.get()) return@withContext
        val existing = sourceDao.getSourceSummariesSnapshot()
        // Migrate old m.gutenberg.org URL (301 redirect) to direct www.gutenberg.org
        val oldGutenberg = existing.firstOrNull {
            it.type == SourceType.OPDS.name && it.baseUrl.contains("m.gutenberg.org", ignoreCase = true)
        }
        if (oldGutenberg != null) {
            val fullOld = sourceDao.getSourceById(oldGutenberg.id)
            if (fullOld != null) {
                val newCfg = OpdsConfig(
                    catalogUrl = "https://www.gutenberg.org/ebooks/search.opds/",
                    searchUrlTemplate = "https://www.gutenberg.org/ebooks/search.opds/?query={searchTerms}"
                )
                sourceDao.insertSource(
                    fullOld.copy(
                        name = "古腾堡工程（Project Gutenberg）",
                        baseUrl = newCfg.catalogUrl,
                        configJson = gson.toJson(newCfg)
                    )
                )
            }
        }
        val hasLatestBuiltIns = existing.any { it.type == SourceType.WIKISOURCE.name } &&
            existing.any { it.type == SourceType.OPEN_LIBRARY.name } &&
            existing.any { it.type == SourceType.SYOSETU.name } &&
            existing.any { it.type == SourceType.ZONGHENG_FREE.name } &&
            existing.any { it.type == SourceType.SFACG_FREE.name } &&
            existing.any { it.baseUrl.contains("standardebooks.org", ignoreCase = true) }
        if (existing.isNotEmpty() && hasLatestBuiltIns) {
            builtInsVerifiedInSession.set(true)
            return@withContext
        }
        insertMissingBuiltInSources(forceEnable = false)
        builtInsVerifiedInSession.set(true)
    }

    /**
     * Restores all built-in legal Chinese & public-domain sources without removing user-imported sources.
     */
    suspend fun restoreBuiltInSources(): Int = withContext(Dispatchers.IO) {
        insertMissingBuiltInSources(forceEnable = true)
    }

    suspend fun setAllSourcesEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        sourceDao.setAllEnabled(enabled)
    }

    /**
     * Finds and deletes duplicate book sources across the entire database using canonical URL keys,
     * preserving the highest-quality enabled entry in each duplicate group.
     */
    suspend fun deduplicateSources(): SourceDedupReport = withContext(Dispatchers.IO) {
        val all = sourceDao.getAllSourcesSnapshot()
        val plan = SourceDeduplicator.planDeduplication(all)
        if (plan.duplicateIds.isNotEmpty()) {
            // Chunk SQL IN deletions to stay well below SQLite's 999-parameter limit
            plan.duplicateIds.chunked(200).forEach { chunk ->
                sourceDao.deleteSourcesByIds(chunk)
            }
        }
        SourceDedupReport(
            removedCount = plan.duplicateIds.size,
            duplicateGroupCount = plan.duplicateGroups,
            remainingCount = plan.kept.size,
            removedIds = plan.duplicateIds.toSet()
        )
    }

    /**
     * Offline structural integrity audit for all stored book sources.
     * Disables structurally broken or unsupported-WebView sources so searches stay fast and clean.
     */
    suspend fun auditAndDisableBrokenSources(): SourceAuditReport = withContext(Dispatchers.IO) {
        val all = sourceDao.getAllSourcesSnapshot()
        var severe = 0
        var webViewWarn = 0
        var disabled = 0
        for (src in all) {
            val issue = SourceDeduplicator.auditSourceIntegrity(src)
            if (issue != null) {
                if (issue.severe) severe++ else webViewWarn++
                if (src.enabled) {
                    sourceDao.setSourceEnabled(src.id, false)
                    disabled++
                }
            }
        }
        SourceAuditReport(
            totalChecked = all.size,
            severeInvalidCount = severe,
            webViewWarningCount = webViewWarn,
            disabledCount = disabled
        )
    }

    private suspend fun insertMissingBuiltInSources(forceEnable: Boolean): Int {
        var addedOrUpdated = 0
        for (spec in builtInPublicSources()) {
            val existing = sourceDao.findByBaseUrlAndType(spec.baseUrl, spec.type)
            if (existing == null) {
                sourceDao.insertSource(spec)
                addedOrUpdated++
            } else if (forceEnable) {
                sourceDao.insertSource(
                    spec.copy(id = existing.id, enabled = true)
                )
                addedOrUpdated++
            }
        }
        return addedOrUpdated
    }

    private fun builtInPublicSources(): List<BookSourceEntity> {
        val gutenbergCfg = OpdsConfig(
            catalogUrl = "https://www.gutenberg.org/ebooks/search.opds/",
            searchUrlTemplate = "https://www.gutenberg.org/ebooks/search.opds/?query={searchTerms}"
        )
        val zdicBookRule = """
            {
              "bookSourceName": "汉典古籍（搜书名）",
              "bookSourceUrl": "https://gj.zdic.net",
              "searchUrl": "https://gj.zdic.net/e/search/index.php?keyboard={{key}}&show=book",
              "ruleSearch": {
                "bookList": "class.search-result-item",
                "name": "class.result-section@tag.a.0@text",
                "author": "class.result-author@text",
                "bookUrl": "class.result-section@tag.a.0@href",
                "lastChapter": "class.result-title@text"
              },
              "ruleToc": {
                "chapterList": "class.article-bookdata@tag.li@tag.a",
                "chapterName": "text",
                "chapterUrl": "href"
              },
              "ruleContent": {
                "content": "class.newstext@html"
              }
            }
        """.trimIndent()

        val zdicAuthorRule = """
            {
              "bookSourceName": "汉典古籍（搜作者）",
              "bookSourceUrl": "https://gj.zdic.net/#author",
              "searchUrl": "https://gj.zdic.net/e/search/index.php?keyboard={{key}}&show=author",
              "ruleSearch": {
                "bookList": "class.search-result-item",
                "name": "class.result-section@tag.a.0@text",
                "author": "class.result-author@text",
                "bookUrl": "class.result-section@tag.a.0@href",
                "lastChapter": "class.result-title@text"
              },
              "ruleToc": {
                "chapterList": "class.article-bookdata@tag.li@tag.a",
                "chapterName": "text",
                "chapterUrl": "href"
              },
              "ruleContent": {
                "content": "class.newstext@html"
              }
            }
        """.trimIndent()

        return listOf(
            BookSourceEntity(
                name = "纵横中文网（免费公众章）",
                type = SourceType.ZONGHENG_FREE.name,
                baseUrl = ZonghengFreeProvider.DEFAULT_BASE_URL,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"stopAtPaywall":true}"""
            ),
            BookSourceEntity(
                name = "SF轻小说（免费公众章）",
                type = SourceType.SFACG_FREE.name,
                baseUrl = SfacgFreeProvider.DEFAULT_BASE_URL,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"stopAtPaywall":true}"""
            ),
            BookSourceEntity(
                name = "汉典古籍（搜书名）",
                type = SourceType.LEGADO.name,
                baseUrl = "https://gj.zdic.net",
                enabled = true,
                hasUnsupportedJs = false,
                configJson = zdicBookRule
            ),
            BookSourceEntity(
                name = "汉典古籍（搜作者）",
                type = SourceType.LEGADO.name,
                baseUrl = "https://gj.zdic.net/#author",
                enabled = true,
                hasUnsupportedJs = false,
                configJson = zdicAuthorRule
            ),
            BookSourceEntity(
                name = "古腾堡工程（Project Gutenberg）",
                type = SourceType.OPDS.name,
                baseUrl = gutenbergCfg.catalogUrl,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(gutenbergCfg)
            ),
            BookSourceEntity(
                name = "Standard Ebooks（精品排版公版）",
                type = SourceType.OPDS.name,
                baseUrl = "https://standardebooks.org/feeds/opds",
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(
                    OpdsConfig(
                        catalogUrl = "https://standardebooks.org/feeds/opds",
                        searchUrlTemplate = "https://standardebooks.org/feeds/opds/all?query={searchTerms}"
                    )
                )
            ),
            BookSourceEntity(
                name = "中文维基文库（简体公版）",
                type = SourceType.WIKISOURCE.name,
                baseUrl = WikisourceProvider.DEFAULT_API_URL,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"lang":"zh-cn"}"""
            ),
            BookSourceEntity(
                name = "Open Library（开放图书馆）",
                type = SourceType.OPEN_LIBRARY.name,
                baseUrl = OpenLibraryProvider.DEFAULT_BASE_URL,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"access":"public"}"""
            ),
            BookSourceEntity(
                name = "Internet Archive（中文书库）",
                type = SourceType.ARCHIVE_ORG.name,
                baseUrl = ArchiveOrgProvider.DEFAULT_BASE_URL,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = """{"formats":["EPUB","DjVuTXT"]}"""
            ),
            BookSourceEntity(
                name = "Syosetu（日本官方轻小说API）",
                type = SourceType.SYOSETU.name,
                baseUrl = SyosetuProvider.DEFAULT_API_URL,
                enabled = false,
                hasUnsupportedJs = false,
                configJson = """{"lang":"ja"}"""
            )
        )
    }

    suspend fun setSourceEnabled(sourceId: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        sourceDao.setSourceEnabled(sourceId, enabled)
    }

    suspend fun deleteSource(sourceId: Long) = withContext(Dispatchers.IO) {
        sourceDao.deleteSourceById(sourceId)
    }

    suspend fun addOpdsSource(
        name: String,
        catalogUrl: String,
        searchUrlTemplate: String = "",
        username: String = "",
        password: String = ""
    ): Long = withContext(Dispatchers.IO) {
        val cleanUrl = catalogUrl.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "OPDS 地址必须以 http:// 或 https:// 开头"
        }
        val cleanName = name.trim().ifBlank { "OPDS 书库" }
        val cfg = OpdsConfig(
            catalogUrl = cleanUrl,
            searchUrlTemplate = searchUrlTemplate.trim(),
            username = username.trim(),
            password = password
        )
        val existing = sourceDao.findByBaseUrlAndType(cleanUrl, SourceType.OPDS.name)
        sourceDao.insertSource(
            BookSourceEntity(
                id = existing?.id ?: 0L,
                name = cleanName,
                type = SourceType.OPDS.name,
                baseUrl = cleanUrl,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(cfg)
            )
        )
    }

    suspend fun addWebDavSource(
        name: String,
        serverUrl: String,
        username: String,
        password: String
    ): Long = withContext(Dispatchers.IO) {
        val cleanUrl = serverUrl.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "WebDAV 地址必须以 http:// 或 https:// 开头"
        }
        val cleanName = name.trim().ifBlank { "WebDAV 书库" }
        val cfg = WebDavConfig(
            serverUrl = cleanUrl,
            username = username.trim(),
            password = password
        )
        val existing = sourceDao.findByBaseUrlAndType(cleanUrl, SourceType.WEBDAV.name)
        sourceDao.insertSource(
            BookSourceEntity(
                id = existing?.id ?: 0L,
                name = cleanName,
                type = SourceType.WEBDAV.name,
                baseUrl = cleanUrl,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(cfg)
            )
        )
    }

    suspend fun addCustomWebsiteSource(
        name: String,
        siteUrl: String,
        searchUrlTemplate: String = ""
    ): Long = withContext(Dispatchers.IO) {
        val raw = siteUrl.trim()
        val cleanUrl = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            raw
        } else {
            "https://$raw"
        }
        val hostFallback = cleanUrl.substringAfter("://").substringBefore('/').ifBlank { "自定义网站" }
        val cleanName = name.trim().ifBlank { hostFallback }
        val cfg = CustomWebsiteConfig(
            siteUrl = cleanUrl,
            searchUrlTemplate = searchUrlTemplate.trim(),
            preferDownloadLinks = true
        )
        val existing = sourceDao.findByBaseUrlAndType(cleanUrl, SourceType.CUSTOM_WEBSITE.name)
        sourceDao.insertSource(
            BookSourceEntity(
                id = existing?.id ?: 0L,
                name = cleanName,
                type = SourceType.CUSTOM_WEBSITE.name,
                baseUrl = cleanUrl,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(cfg)
            )
        )
    }

    /**
     * Smart 1-click importer (v2.0.0 #2): detects whether the pasted URL is a Legado JSON
     * subscription, an OPDS catalog feed, or a regular public website / download site.
     */
    suspend fun importWebsiteOrSourceAuto(
        rawUrl: String,
        customName: String = "",
        searchTemplate: String = ""
    ): String = withContext(Dispatchers.IO) {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotBlank()) { "请输入网站地址或书源订阅链接" }
        val url = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val lower = url.lowercase()
        when {
            lower.endsWith(".json") || lower.contains("booksource") || lower.contains("shuyuan") -> {
                val report = importLegadoFromUrl(url)
                "已识别并导入 ${report.importedCount} 个 Legado 书源"
            }
            lower.contains("opds") || lower.endsWith(".atom") || lower.endsWith(".xml") -> {
                addOpdsSource(customName.ifBlank { url.substringAfter("://").substringBefore('/') }, url, searchTemplate)
                "已识别并添加 OPDS 书库源"
            }
            else -> {
                addCustomWebsiteSource(customName, url, searchTemplate)
                "已添加直连网站/下载站源（搜书输入 * 可浏览站内书目与直下文件）"
            }
        }
    }

    suspend fun addLegadoWebSource(
        name: String,
        serverUrl: String,
        accessToken: String = ""
    ): Long = withContext(Dispatchers.IO) {
        val cleanUrl = serverUrl.trim().trimEnd('/')
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "Legado Web 服务地址必须以 http:// 或 https:// 开头（例如 http://192.168.1.100:1122）"
        }
        val cleanName = name.trim().ifBlank { "手机 Legado 书架" }
        val cfg = LegadoWebConfig(
            serverUrl = cleanUrl,
            accessToken = accessToken.trim()
        )
        val existing = sourceDao.findByBaseUrlAndType(cleanUrl, SourceType.LEGADO_WEB.name)
        sourceDao.insertSource(
            BookSourceEntity(
                id = existing?.id ?: 0L,
                name = cleanName,
                type = SourceType.LEGADO_WEB.name,
                baseUrl = cleanUrl,
                enabled = true,
                hasUnsupportedJs = false,
                configJson = gson.toJson(cfg)
            )
        )
    }

    /**
     * Imports a single Legado JSON book source object or a JSON array of Legado book sources.
     * Deduplicates within the batch and merges against existing sources in memory via canonical
     * URL keys before batch-inserting (fast even for hundreds of user-imported sources).
     */
    suspend fun importLegadoJson(rawJson: String): ImportSourceReport = withContext(Dispatchers.IO) {
        val parsed = runCatching { JsonParser.parseString(rawJson.trim().removePrefix("\uFEFF")) }.getOrNull()
            ?: throw IllegalArgumentException("JSON 格式无效，请检查书源内容")

        val objects: List<JsonObject> = when {
            parsed.isJsonArray -> parsed.asJsonArray.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            parsed.isJsonObject -> listOf(parsed.asJsonObject)
            else -> emptyList()
        }
        importLegadoObjects(objects)
    }

    /**
     * Imports a local `.zip` archive or `.json` / `.txt` file containing Legado book sources
     * and/or website / OPDS JSON entries, deduplicating automatically.
     */
    suspend fun importSourcesFromStream(
        inputStream: java.io.InputStream,
        fileName: String
    ): ArchiveImportReport = withContext(Dispatchers.IO) {
        val parsed = SourceArchiveParser.parseFromStream(inputStream, fileName)
        val legadoReport = if (parsed.legadoObjects.isNotEmpty()) {
            importLegadoObjects(parsed.legadoObjects)
        } else {
            ImportSourceReport(0, 0, 0, 0)
        }

        var webImported = 0
        var webDup = 0
        val seenWebKeys = HashSet<String>()
        for (web in parsed.websiteEntries) {
            val typeName = if (web.isOpds) SourceType.OPDS.name else SourceType.CUSTOM_WEBSITE.name
            val key = SourceDeduplicator.canonicalSourceKey(web.siteUrl, typeName)
            if (!seenWebKeys.add(key)) {
                webDup++
                continue
            }
            if (web.isOpds) {
                addOpdsSource(web.name, web.siteUrl, web.searchUrlTemplate)
            } else {
                addCustomWebsiteSource(web.name, web.siteUrl, web.searchUrlTemplate)
            }
            webImported++
        }

        ArchiveImportReport(
            importedLegadoCount = legadoReport.importedCount,
            importedWebsiteCount = webImported,
            scannedFilesCount = parsed.scannedJsonFiles,
            duplicateSkippedCount = legadoReport.duplicateSkippedCount + webDup,
            skippedCount = legadoReport.skippedCount,
            jsWarningCount = legadoReport.jsWarningCount,
            failedEntries = parsed.failedEntries
        )
    }

    suspend fun importSourcesFromLocalFile(file: java.io.File): ArchiveImportReport = withContext(Dispatchers.IO) {
        require(file.exists() && file.isFile) { "文件不存在或无法读取：${file.name}" }
        file.inputStream().use { stream ->
            importSourcesFromStream(stream, file.name)
        }
    }

    private suspend fun importLegadoObjects(objects: List<JsonObject>): ImportSourceReport {

        val existingByCanonicalKey = HashMap<String, BookSourceEntity>()
        for (src in sourceDao.getAllSourcesSnapshot()) {
            if (src.type == SourceType.LEGADO.name) {
                existingByCanonicalKey[SourceDeduplicator.canonicalSourceKey(src.baseUrl, src.type)] = src
            }
        }

        val batchByKey = LinkedHashMap<String, BookSourceEntity>()
        var jsWarn = 0
        var skipped = 0
        var dupSkipped = 0

        for (obj in objects) {
            val name = obj.optStr("bookSourceName").ifBlank { obj.optStr("name") }
            val url = obj.optStr("bookSourceUrl").ifBlank { obj.optStr("url") }
            val searchUrl = obj.optStr("searchUrl")
            if (name.isBlank() || (url.isBlank() && searchUrl.isBlank())) {
                skipped++
                continue
            }
            val normalizedUrl = url.ifBlank { searchUrl.substringBefore(",{") }.trim()
            val canonicalKey = SourceDeduplicator.canonicalSourceKey(normalizedUrl, SourceType.LEGADO.name)
            val rawObjStr = gson.toJson(obj)
            val hasUnsupported = LegadoRuleEvaluator.containsUnsupportedJs(rawObjStr)
            if (hasUnsupported) jsWarn++

            val prevInBatch = batchByKey[canonicalKey]
            if (prevInBatch != null) {
                dupSkipped++
                // Keep the richer / non-unsupported rule if duplicate appears in the same file
                if (prevInBatch.hasUnsupportedJs && !hasUnsupported || rawObjStr.length > prevInBatch.configJson.length) {
                    batchByKey[canonicalKey] = prevInBatch.copy(
                        name = name,
                        baseUrl = normalizedUrl,
                        hasUnsupportedJs = hasUnsupported,
                        configJson = rawObjStr
                    )
                }
                continue
            }

            val existing = existingByCanonicalKey[canonicalKey]
            batchByKey[canonicalKey] = BookSourceEntity(
                id = existing?.id ?: 0L,
                name = name,
                type = SourceType.LEGADO.name,
                baseUrl = normalizedUrl,
                enabled = existing?.enabled ?: !hasUnsupported,
                hasUnsupportedJs = hasUnsupported,
                configJson = rawObjStr
            )
        }

        val toPersist = batchByKey.values.toList()
        if (toPersist.isNotEmpty()) {
            toPersist.chunked(100).forEach { chunk ->
                sourceDao.insertSources(chunk)
            }
        }

        return ImportSourceReport(
            importedCount = toPersist.size,
            jsWarningCount = jsWarn,
            skippedCount = skipped,
            duplicateSkippedCount = dupSkipped
        )
    }

    suspend fun importLegadoFromUrl(subscriptionUrl: String): ImportSourceReport = withContext(Dispatchers.IO) {
        val cleanUrl = subscriptionUrl.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "订阅地址必须以 http:// 或 https:// 开头"
        }
        val resp = SourceHttpClient.getText(cleanUrl)
        if (resp.code !in 200..299 || resp.bodyText.isBlank()) {
            throw IllegalStateException("拉取订阅失败 HTTP ${resp.code}")
        }
        importLegadoJson(resp.bodyText)
    }

    fun observeSearchHistory(): Flow<List<SearchHistoryEntity>> = historyDao.observeHistory()

    suspend fun recordSearch(keyword: String, mode: SearchFilterMode) = withContext(Dispatchers.IO) {
        val clean = keyword.trim()
        if (clean.isNotEmpty()) {
            historyDao.upsert(
                SearchHistoryEntity(
                    keyword = clean,
                    mode = mode.name,
                    searchedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun clearSearchHistory() = withContext(Dispatchers.IO) {
        historyDao.clearAll()
    }

    private fun JsonObject.optStr(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }
}
