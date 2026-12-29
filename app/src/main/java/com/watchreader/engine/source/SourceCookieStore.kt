package com.watchreader.engine.source

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.watchreader.engine.web.NativeWebEngine
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class SourceLoginCredentials(
    val sourceId: Long,
    val domain: String = "",
    val cookieHeader: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class LoginUiField(
    val name: String,
    val type: String = "text"
)

data class SourceLoginSpec(
    val requiresLogin: Boolean,
    val loginUrl: String,
    val loginUiFields: List<LoginUiField>
)

/**
 * Inspects a Legado or CustomWebsite config JSON to determine login URL, loginUi fields,
 * and whether the source explicitly declares login requirements.
 */
object SourceLoginInspector {

    fun extractLoginSpec(configJson: String, baseUrl: String): SourceLoginSpec {
        val cleanBase = baseUrl.trim().substringBefore('#')
        val root = runCatching { JsonParser.parseString(configJson).asJsonObject }.getOrNull()
            ?: return SourceLoginSpec(requiresLogin = false, loginUrl = cleanBase, loginUiFields = emptyList())

        val rawLoginUrl = root.get("loginUrl")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val rawLoginCheckJs = root.get("loginCheckJs")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val rawLoginUi = root.get("loginUi")?.let { el ->
            when {
                el.isJsonPrimitive -> el.asString.trim()
                el.isJsonArray -> el.toString()
                else -> ""
            }
        }.orEmpty()

        val fields = parseLoginUiFields(rawLoginUi)
        val requiresLogin = rawLoginUrl.isNotBlank() || rawLoginCheckJs.isNotBlank() || fields.isNotEmpty()
        val resolvedLoginUrl = when {
            rawLoginUrl.isNotBlank() -> LegadoRuleEvaluator.resolveUrl(cleanBase, rawLoginUrl)
            else -> cleanBase
        }
        return SourceLoginSpec(
            requiresLogin = requiresLogin,
            loginUrl = resolvedLoginUrl,
            loginUiFields = fields
        )
    }

    private fun parseLoginUiFields(rawLoginUi: String): List<LoginUiField> {
        if (rawLoginUi.isBlank()) return emptyList()
        val arr = runCatching { JsonParser.parseString(rawLoginUi).asJsonArray }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LoginUiField>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val name = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val type = obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty().ifBlank { "text" }
            if (name.isNotBlank() && !type.equals("button", ignoreCase = true)) {
                out.add(LoginUiField(name = name, type = type))
            }
        }
        return out
    }
}

/**
 * Persistent per-source & per-domain Cookie and custom login header store.
 * - Survives app restarts via SharedPreferences (initialized in WatchReaderApp.onCreate).
 * - Also functions in pure-JVM unit tests without Android Context (in-memory mode).
 * - Automatically absorbs HTTP Set-Cookie headers and merges manual / WebView login cookies.
 */
object SourceCookieStore {

    private const val PREF_NAME = "watchreader_source_auth"
    private const val KEY_CREDS_MAP = "source_creds_v1"

    private val gson = Gson()
    private val persistLock = Any()
    private var prefs: SharedPreferences? = null
    private var backingFile: File? = null
    private val bySourceId = ConcurrentHashMap<Long, SourceLoginCredentials>()
    private val byDomainCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        synchronized(persistLock) {
            prefs = sp
            backingFile = null
            loadFromJson(sp.getString(KEY_CREDS_MAP, null))
        }
    }

    /** File-backed initialization for pure-JVM restart persistence unit tests. */
    internal fun initWithStateFile(stateFile: File) {
        synchronized(persistLock) {
            prefs = null
            backingFile = stateFile
            bySourceId.clear()
            byDomainCookies.clear()
            val raw = if (stateFile.exists()) {
                runCatching { stateFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            } else null
            loadFromJson(raw)
        }
    }

    /** Clears in-memory state (useful for unit tests). */
    internal fun resetForTest() {
        synchronized(persistLock) {
            prefs = null
            backingFile = null
            bySourceId.clear()
            byDomainCookies.clear()
        }
    }

    fun getCredentials(sourceId: Long): SourceLoginCredentials? = bySourceId[sourceId]

    fun hasSavedLogin(sourceId: Long): Boolean {
        val c = bySourceId[sourceId] ?: return false
        return c.cookieHeader.isNotBlank() || c.customHeaders.isNotEmpty()
    }

    fun getLoggedInSourceIds(): Set<Long> {
        return bySourceId.values
            .filter { it.cookieHeader.isNotBlank() || it.customHeaders.isNotEmpty() }
            .map { it.sourceId }
            .toSet()
    }

    fun saveLoginCredentials(
        sourceId: Long,
        urlOrDomain: String,
        cookieHeader: String,
        customHeaders: Map<String, String> = emptyMap()
    ) {
        val domain = extractHost(urlOrDomain)
        val cleanCookie = normalizeCookieHeader(cookieHeader)
        val cleanHeaders = customHeaders.entries
            .mapNotNull { (k, v) ->
                val ck = k.trim()
                val cv = v.trim()
                if (ck.isNotEmpty() && cv.isNotEmpty()) ck to cv else null
            }
            .toMap(LinkedHashMap())

        val entry = SourceLoginCredentials(
            sourceId = sourceId,
            domain = domain,
            cookieHeader = cleanCookie,
            customHeaders = cleanHeaders,
            updatedAt = System.currentTimeMillis()
        )
        bySourceId[sourceId] = entry
        if (domain.isNotBlank() && cleanCookie.isNotBlank()) {
            val map = byDomainCookies.computeIfAbsent(domain) { ConcurrentHashMap() }
            parseCookiePairs(cleanCookie).forEach { (k, v) -> map[k] = v }
        }
        persistToPrefs()
    }

    fun clearLogin(sourceId: Long) {
        val removed = bySourceId.remove(sourceId)
        if (removed != null && removed.domain.isNotBlank()) {
            byDomainCookies.remove(removed.domain)
        }
        persistToPrefs()
    }

    /**
     * Captures HTTP `Set-Cookie` response headers and merges them into the source/domain store,
     * honoring RFC 6265 Max-Age / Expires revocation semantics.
     */
    fun absorbSetCookies(
        sourceId: Long,
        requestUrl: String,
        setCookieHeaders: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (setCookieHeaders.isEmpty()) return
        val host = extractHost(requestUrl)
        val parsedNew = LinkedHashMap<String, String>()
        val removedNames = LinkedHashSet<String>()
        for (raw in setCookieHeaders) {
            val parsed = NativeWebEngine.parseSetCookie(requestUrl, raw, nowMs)
            if (parsed != null) {
                if (parsed.isExpiredAt(nowMs)) {
                    parsedNew.remove(parsed.name)
                    removedNames.add(parsed.name)
                } else {
                    removedNames.remove(parsed.name)
                    parsedNew[parsed.name] = parsed.value
                }
            } else {
                val firstPair = raw.substringBefore(';').trim()
                val eqIdx = firstPair.indexOf('=')
                if (eqIdx <= 0) continue
                val name = firstPair.substring(0, eqIdx).trim()
                val value = firstPair.substring(eqIdx + 1).trim()
                if (name.isNotEmpty()) {
                    if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
                        parsedNew.remove(name)
                        removedNames.add(name)
                    } else {
                        removedNames.remove(name)
                        parsedNew[name] = value
                    }
                }
            }
        }
        if (parsedNew.isEmpty() && removedNames.isEmpty()) return

        if (host.isNotBlank()) {
            val domainMap = byDomainCookies.computeIfAbsent(host) { ConcurrentHashMap() }
            removedNames.forEach { domainMap.remove(it) }
            domainMap.putAll(parsedNew)
        }

        if (sourceId > 0L) {
            bySourceId.compute(sourceId) { _, prev ->
                val merged = LinkedHashMap<String, String>()
                if (prev != null && prev.cookieHeader.isNotBlank()) {
                    merged.putAll(parseCookiePairs(prev.cookieHeader))
                }
                removedNames.forEach { merged.remove(it) }
                merged.putAll(parsedNew)
                val mergedStr = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
                SourceLoginCredentials(
                    sourceId = sourceId,
                    domain = prev?.domain?.ifBlank { host } ?: host,
                    cookieHeader = mergedStr,
                    customHeaders = prev?.customHeaders.orEmpty(),
                    updatedAt = System.currentTimeMillis()
                )
            }
            persistToPrefs()
        }
    }

    /**
     * Merges source config headers, persisted custom login headers, stored/session cookies,
     * and an automatic `Referer` header (when absent) for reliable website access.
     */
    fun buildRequestHeaders(
        sourceId: Long,
        requestUrl: String,
        baseUrl: String,
        baseHeaders: Map<String, String> = emptyMap(),
        runtimeCookieJar: LegadoCookieJsBinding? = null
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>(baseHeaders)
        val creds = bySourceId[sourceId]
        if (creds != null) {
            for ((k, v) in creds.customHeaders) {
                if (k.isNotBlank() && v.isNotBlank()) {
                    merged[k] = v
                }
            }
        }

        // Merge cookies in priority order: domain cookies < persisted source cookies < explicit header < runtime JS jar
        val cookiePairs = LinkedHashMap<String, String>()
        val host = extractHost(requestUrl).ifBlank { extractHost(baseUrl) }
        if (host.isNotBlank()) {
            byDomainCookies[host]?.let { dm ->
                cookiePairs.putAll(dm)
            }
        }
        if (creds != null && creds.cookieHeader.isNotBlank()) {
            cookiePairs.putAll(parseCookiePairs(creds.cookieHeader))
        }
        val existingCookieKey = merged.keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }
        if (existingCookieKey != null) {
            cookiePairs.putAll(parseCookiePairs(merged[existingCookieKey].orEmpty()))
        }
        val runtimeCookie = runtimeCookieJar?.cookieHeaderFor(requestUrl).orEmpty()
        if (runtimeCookie.isNotBlank()) {
            cookiePairs.putAll(parseCookiePairs(runtimeCookie))
        }
        if (cookiePairs.isNotEmpty()) {
            if (existingCookieKey != null && existingCookieKey != "Cookie") {
                merged.remove(existingCookieKey)
            }
            merged["Cookie"] = cookiePairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

        // Add default Referer if not explicitly supplied by source rules
        if (merged.keys.none { it.equals("Referer", ignoreCase = true) }) {
            val cleanRef = baseUrl.trim().substringBefore('#')
            if (cleanRef.startsWith("http://", true) || cleanRef.startsWith("https://", true)) {
                merged["Referer"] = cleanRef
            }
        }
        return merged
    }

    internal fun normalizeCookieHeader(raw: String): String {
        val pairs = parseCookiePairs(raw)
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    internal fun parseCookiePairs(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.replace('\n', ';')
            .replace('\r', ';')
            .split(';')
            .forEach { part ->
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val k = trimmed.substring(0, eq).trim()
                    val v = trimmed.substring(eq + 1).trim()
                    if (k.isNotEmpty()) out[k] = v
                }
            }
        return out
    }

    private fun extractHost(urlOrDomain: String): String {
        val clean = urlOrDomain.trim().substringBefore('#')
        if (clean.isBlank()) return ""
        return runCatching {
            val uri = if (clean.contains("://")) URI(clean) else URI("https://$clean")
            uri.host?.lowercase().orEmpty()
        }.getOrDefault("")
    }

    private fun loadFromJson(raw: String?) {
        if (raw.isNullOrBlank()) return
        runCatching {
            val type = object : TypeToken<List<SourceLoginCredentials>>() {}.type
            val list: List<SourceLoginCredentials> = gson.fromJson(raw, type) ?: emptyList()
            list.forEach { creds ->
                bySourceId[creds.sourceId] = creds
                if (creds.domain.isNotBlank() && creds.cookieHeader.isNotBlank()) {
                    val dm = byDomainCookies.computeIfAbsent(creds.domain) { ConcurrentHashMap() }
                    dm.putAll(parseCookiePairs(creds.cookieHeader))
                }
            }
        }
    }

    private fun persistToPrefs() {
        synchronized(persistLock) {
            val sp = prefs
            val file = backingFile
            if (sp == null && file == null) return
            runCatching {
                val json = gson.toJson(bySourceId.values.toList())
                if (sp != null) {
                    sp.edit().putString(KEY_CREDS_MAP, json).apply()
                }
                if (file != null) {
                    file.parentFile?.mkdirs()
                    file.writeText(json, StandardCharsets.UTF_8)
                }
            }
        }
    }
}
