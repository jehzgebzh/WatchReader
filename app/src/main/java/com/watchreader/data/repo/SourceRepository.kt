package com.watchreader.data.repo

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.db.SearchHistoryEntity
import com.watchreader.engine.source.ArchiveOrgProvider
import com.watchreader.engine.source.BundledLegadoPack
import com.watchreader.engine.source.CustomWebsiteConfig
import com.watchreader.engine.source.LegadoRuleEvaluator
import com.watchreader.engine.source.LegadoWebConfig
import com.watchreader.engine.source.OpdsConfig
import com.watchreader.engine.source.OpenLibraryProvider
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SfacgFreeProvider
import com.watchreader.engine.source.SourceDeduplicator
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.source.SourceType
import com.watchreader.engine.source.SyosetuProvider
import com.watchreader.engine.source.WebDavConfig
import com.watchreader.engine.source.WikisourceProvider
import com.watchreader.engine.source.ZonghengFreeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ImportSourceReport(
    val importedCount: Int,
    val jsWarningCount: Int,
    val skippedCount: Int,
    val duplicateSkippedCount: Int = 0
)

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

class SourceRepository(
    private val database: AppDatabase,
    private val appContext: Context? = null
) {

    private val sourceDao = database.bookSourceDao()
    private val historyDao = database.searchHistoryDao()
    private val gson = Gson()
    private val seedMutex = Mutex()
    private val builtInPrefs by lazy(LazyThreadSafetyMode.NONE) {
        appContext?.getSharedPreferences("watchreader_builtin_sources", Context.MODE_PRIVATE)
    }

    fun observeSources(): Flow<List<BookSourceEntity>> = sourceDao.observeAllSources()

    suspend fun getAllSourcesSnapshot(): List<BookSourceEntity> = withContext(Dispatchers.IO) {
        sourceDao.getAllSourcesSnapshot()
    }

    suspend fun getEnabledSources(): List<BookSourceEntity> = withContext(Dispatchers.IO) {
        sourceDao.getEnabledSources()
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
        seedMutex.withLock {
            // The bundled 670-source pack makes the book source table several megabytes.
            // After the one-time migration, skip the full-table read on every screen entry.
            if (builtInPrefs?.getBoolean(BundledLegadoPack.SEED_PREF_KEY, false) == true) {
                return@withLock
            }
            val existing = sourceDao.getAllSourcesSnapshot()
            // Migrate old m.gutenberg.org URL (301 redirect) to direct www.gutenberg.org
            val oldGutenberg = existing.firstOrNull {
                it.type == SourceType.OPDS.name && it.baseUrl.contains("m.gutenberg.org", ignoreCase = true)
            }
            if (oldGutenberg != null) {
                val newCfg = OpdsConfig(
                    catalogUrl = "https://www.gutenberg.org/ebooks/search.opds/",
                    searchUrlTemplate = "https://www.gutenberg.org/ebooks/search.opds/?query={searchTerms}"
                )
                sourceDao.insertSource(
                    oldGutenberg.copy(
                        name = "古腾堡工程（Project Gutenberg）",
                        baseUrl = newCfg.catalogUrl,
                        configJson = gson.toJson(newCfg)
                    )
                )
            }
            val hasLatestBuiltIns = existing.any { it.type == SourceType.WIKISOURCE.name } &&
                existing.any { it.type == SourceType.OPEN_LIBRARY.name } &&
                existing.any { it.type == SourceType.SYOSETU.name } &&
                existing.any { it.type == SourceType.ZONGHENG_FREE.name } &&
                existing.any { it.type == SourceType.SFACG_FREE.name } &&
                existing.any { it.baseUrl.contains("standardebooks.org", ignoreCase = true) }
            if (!(existing.isNotEmpty() && hasLatestBuiltIns)) {
                insertMissingBuiltInSources(forceEnable = false)
            }
            seedBundledLegadoSources(force = false)
            builtInPrefs?.edit()?.putBoolean(BundledLegadoPack.SEED_PREF_KEY, true)?.apply()
        }
    }

    /**
     * Restores all built-in legal Chinese & public-domain sources without removing user-imported sources.
     */
    suspend fun restoreBuiltInSources(): Int = withContext(Dispatchers.IO) {
        insertMissingBuiltInSources(forceEnable = true)
    }

    /**
     * Re-adds missing sources from the bundled Legado pack. Existing entries are
     * never overwritten or re-enabled, so user choices/imports remain intact.
     */
    suspend fun restoreBundledLegadoSources(): Int = withContext(Dispatchers.IO) {
        seedMutex.withLock { seedBundledLegadoSources(force = true) }
    }

    private suspend fun seedBundledLegadoSources(force: Boolean): Int {
        val context = appContext ?: return 0
        val prefs = builtInPrefs ?: return 0
        if (!force && prefs.getBoolean(BundledLegadoPack.SEED_PREF_KEY, false)) return 0

        val entries = context.assets.open(BundledLegadoPack.ASSET_PATH)
            .bufferedReader(Charsets.UTF_8)
            .use { BundledLegadoPack.parse(it) }
        val knownUrls = sourceDao.getSourceBaseUrlsByType(SourceType.LEGADO.name).toHashSet()
        if (prefs.getBoolean(BundledLegadoPack.LEGACY_SEED_PREF_KEY, false)) {
            // Upgrade from the unsanitized 670-entry v1 bundle: remove only URLs that
            // belonged to that bundle and were filtered out of the audited v2 pack.
            val removedHashes = context.assets.open(BundledLegadoPack.REMOVED_HASHES_ASSET_PATH)
                .bufferedReader(Charsets.US_ASCII)
                .use { reader ->
                    reader.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
                }
            if (removedHashes.isNotEmpty()) {
                val removedIds = sourceDao.getAllSourcesSnapshot()
                    .filter { src ->
                        src.type == SourceType.LEGADO.name &&
                            BundledLegadoPack.sha256(src.baseUrl) in removedHashes
                    }
                    .map { it.id }
                removedIds.chunked(200).forEach { chunk -> sourceDao.deleteSourcesByIds(chunk) }
            }
        }
        val missing = entries.mapNotNull { entry ->
            if (!knownUrls.add(entry.baseUrl)) return@mapNotNull null
            BookSourceEntity(
                name = entry.name,
                type = SourceType.LEGADO.name,
                baseUrl = entry.baseUrl,
                // Never fan out an aggregate search to hundreds of sites by surprise.
                enabled = false,
                hasUnsupportedJs = entry.hasUnsupportedJs,
                configJson = entry.configJson
            )
        }
        if (missing.isNotEmpty()) {
            sourceDao.insertSources(missing)
        }
        prefs.edit()
            .putBoolean(BundledLegadoPack.SEED_PREF_KEY, true)
            .putBoolean(BundledLegadoPack.LEGACY_SEED_PREF_KEY, false)
            .apply()
        return missing.size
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
        val parsed = runCatching { JsonParser.parseString(rawJson.trim()) }.getOrNull()
            ?: throw IllegalArgumentException("JSON 格式无效，请检查书源内容")

        val objects: List<JsonObject> = when {
            parsed.isJsonArray -> parsed.asJsonArray.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            parsed.isJsonObject -> listOf(parsed.asJsonObject)
            else -> emptyList()
        }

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

        ImportSourceReport(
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
