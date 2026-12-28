package com.watchreader.engine.source

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import org.jsoup.Jsoup
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Uncatchable (Error subclass) timeout guard so infinite loops inside untrusted JS
 * (`try { while(true){} } catch(e) {}`) cannot freeze or drain the smartwatch.
 */
internal class LegadoJsTimeoutError(message: String) : Error(message)

/**
 * Execution context passed into sandboxed Legado `@js:` / `<js>...</js>` scripts.
 */
data class LegadoJsContext(
    val result: String = "",
    val baseUrl: String = "",
    val key: String = "",
    val page: Int = 1,
    val sourceUrl: String = "",
    val sourceName: String = "",
    val headers: Map<String, String> = emptyMap(),
    val ajaxHandler: ((url: String, headers: Map<String, String>) -> String)? = null,
    val sourceId: Long = 0L,
    val vars: MutableMap<String, String> = ConcurrentHashMap(),
    val bookName: String = "",
    val bookAuthor: String = "",
    val bookUrl: String = "",
    val tocUrl: String = "",
    val chapterTitle: String = "",
    val chapterUrl: String = "",
    val chapterIndex: Int = 0
)

/**
 * Pure-Kotlin RFC 4648 Base64 codec (works on Android 7.0+ API 24 AND JVM unit tests without
 * relying on API 26 `java.util.Base64`). Handles standard, URL-safe, whitespace, and missing padding.
 */
internal object CompatBase64 {
    private const val ENCODE_TABLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in ENCODE_TABLE.indices) this[ENCODE_TABLE[i].code] = i
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xFF
            val hasB1 = i < bytes.size
            val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
            val hasB2 = i < bytes.size
            val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0

            sb.append(ENCODE_TABLE[(b0 ushr 2) and 0x3F])
            sb.append(ENCODE_TABLE[((b0 and 0x03) shl 4) or ((b1 ushr 4) and 0x0F)])
            sb.append(if (hasB1) ENCODE_TABLE[((b1 and 0x0F) shl 2) or ((b2 ushr 6) and 0x03)] else '=')
            sb.append(if (hasB2) ENCODE_TABLE[b2 and 0x3F] else '=')
        }
        return sb.toString()
    }

    fun decode(input: String): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4 + 3)
        var buffer = 0
        var bitsLeft = 0
        for (ch in input) {
            if (ch == '=') break
            val code = ch.code
            if (code >= 128) continue
            val value = DECODE_TABLE[code]
            if (value < 0) continue
            buffer = (buffer shl 6) or value
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.write((buffer ushr bitsLeft) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

/**
 * Bounded process-scoped in-memory cache exposed as `cache` to Legado JS rules (e.g. token caching).
 */
class LegadoCacheJsBinding {
    private data class CacheEntry(val value: String, val expiresAtMs: Long)

    companion object {
        private const val MAX_ENTRIES = 128
        private val store = ConcurrentHashMap<String, CacheEntry>()

        internal fun clearForTest() {
            store.clear()
        }
    }

    fun get(key: String?): String {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return ""
        val entry = store[k] ?: return ""
        if (entry.expiresAtMs > 0L && System.currentTimeMillis() > entry.expiresAtMs) {
            store.remove(k)
            return ""
        }
        return entry.value
    }

    fun getInt(key: String?): Int = get(key).toIntOrNull() ?: 0

    fun put(key: String?, value: Any?) {
        put(key, value, 0)
    }

    fun put(key: String?, value: Any?, saveSeconds: Int) {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return
        if (store.size >= MAX_ENTRIES && !store.containsKey(k)) {
            val oldest = store.keys.firstOrNull()
            if (oldest != null) store.remove(oldest)
        }
        val exp = if (saveSeconds > 0) System.currentTimeMillis() + saveSeconds * 1000L else 0L
        store[k] = CacheEntry(value?.toString().orEmpty(), exp)
    }

    fun putMemory(key: String?, value: Any?) = put(key, value, 0)
    fun getFromMemory(key: String?): String = get(key)

    fun delete(key: String?) {
        val k = key?.trim().orEmpty()
        if (k.isNotEmpty()) store.remove(k)
    }

    fun deleteMemory(key: String?) = delete(key)
}

/**
 * Safe `book` object exposed to Legado JS rules (commonly accessed in TOC & content scripts).
 */
class LegadoBookJsBinding(
    @JvmField val name: String,
    @JvmField val author: String,
    @JvmField val bookUrl: String,
    @JvmField val tocUrl: String,
    private val vars: MutableMap<String, String>
) {
    fun getVariable(): String = vars["_book_var"].orEmpty()
    fun getVariable(key: String?): String = vars["_book_${key.orEmpty()}"].orEmpty()
    fun putVariable(key: String?, value: String?): String {
        val v = value.orEmpty()
        vars["_book_${key.orEmpty()}"] = v
        return v
    }
    fun setVariable(value: String?) {
        vars["_book_var"] = value.orEmpty()
    }
}

/**
 * Safe `chapter` object exposed to Legado JS rules during chapter content extraction.
 */
class LegadoChapterJsBinding(
    @JvmField val title: String,
    @JvmField val url: String,
    @JvmField val index: Int
)

/**
 * Response object returned by `java.connect(url)` / `java.get(url, headers)` / `java.post(url, body, headers)`.
 */
class LegadoJsHttpResponse(
    private val bodyStr: String,
    private val finalUrlStr: String,
    private val statusCode: Int,
    private val headerMap: Map<String, String> = emptyMap()
) {
    fun body(): String = bodyStr
    fun raw(): String = bodyStr
    fun url(): String = finalUrlStr
    fun code(): Int = statusCode
    fun header(name: String?): String {
        val n = name?.trim().orEmpty()
        if (n.isEmpty()) return ""
        return headerMap.entries.firstOrNull { it.key.equals(n, ignoreCase = true) }?.value.orEmpty()
    }
    fun headers(): Map<String, String> = headerMap
    override fun toString(): String = bodyStr
}

/**
 * Safe, zero-reflection `source` object exposed to Legado JS rules, bridged to saved login headers.
 */
class LegadoSourceJsBinding(
    @JvmField val key: String,
    @JvmField val bookSourceUrl: String,
    @JvmField val bookSourceName: String,
    private val sourceId: Long = 0L
) {
    private val vars = ConcurrentHashMap<String, String>()
    private val gson = Gson()

    fun getKey(): String = key
    fun getVariable(): String = vars["_default"].orEmpty()
    fun setVariable(v: String?) {
        vars["_default"] = v.orEmpty()
    }
    fun get(name: String): String = vars[name].orEmpty()
    fun put(name: String, value: String?): String {
        val clean = value.orEmpty()
        vars[name] = clean
        return clean
    }

    fun getLoginHeader(): String {
        val map = getLoginHeaderMap()
        return if (map.isEmpty()) "" else gson.toJson(map)
    }

    fun getLoginHeaderMap(): Map<String, String> {
        if (sourceId <= 0L) return emptyMap()
        val creds = SourceCookieStore.getCredentials(sourceId) ?: return emptyMap()
        val out = LinkedHashMap<String, String>(creds.customHeaders)
        if (creds.cookieHeader.isNotBlank()) out["Cookie"] = creds.cookieHeader
        return out
    }

    fun getLoginInfo(): String = getLoginHeader()
}

/**
 * Transient in-memory per-host cookie jar exposed as `cookie` to Legado JS rules.
 * Strictly isolated from Android WebView / system cookies.
 */
class LegadoCookieJsBinding {
    private val hostCookies = ConcurrentHashMap<String, MutableMap<String, String>>()

    private fun hostKey(urlOrKey: String): String {
        val trimmed = urlOrKey.trim()
        return runCatching { URI(trimmed).host?.lowercase() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: trimmed.lowercase()
    }

    fun getCookie(url: String): String {
        val map = hostCookies[hostKey(url)] ?: return ""
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun getKey(url: String, key: String): String {
        val map = hostCookies[hostKey(url)] ?: return ""
        return map[key].orEmpty()
    }

    fun setCookie(url: String, cookieStr: String?) {
        val raw = cookieStr?.trim().orEmpty()
        if (raw.isEmpty()) return
        val map = hostCookies.computeIfAbsent(hostKey(url)) { ConcurrentHashMap() }
        parsePairs(raw).forEach { (k, v) -> map[k] = v }
    }

    fun replaceCookie(url: String, cookieStr: String?) {
        val map = hostCookies.computeIfAbsent(hostKey(url)) { ConcurrentHashMap() }
        parsePairs(cookieStr.orEmpty()).forEach { (k, v) -> map[k] = v }
    }

    fun removeCookie(url: String) {
        hostCookies.remove(hostKey(url))
    }

    internal fun cookieHeaderFor(url: String): String = getCookie(url)

    private fun parsePairs(raw: String): List<Pair<String, String>> {
        return raw.split(';')
            .map { it.trim() }
            .filter { it.contains('=') }
            .mapNotNull { seg ->
                val eq = seg.indexOf('=')
                val k = seg.substring(0, eq).trim()
                val v = seg.substring(eq + 1).trim()
                if (k.isNotEmpty()) k to v else null
            }
    }
}

/**
 * Sandboxed `java` helper bridge exposing standard Legado text/encoding/crypto/rule/HTTP methods
 * while completely blocking arbitrary Java reflection, file I/O, or OS process execution.
 */
class LegadoJsBridge(
    private val ctx: LegadoJsContext,
    private val cookieJar: LegadoCookieJsBinding,
    private val ajaxCount: AtomicInteger
) {
    companion object {
        private const val MAX_AJAX_CALLS_PER_SCRIPT = 5
    }

    private var currentContent: String = ctx.result

    fun setContent(content: Any?): String {
        currentContent = content?.toString().orEmpty()
        return currentContent
    }

    fun get(key: String?): String = ctx.vars[key?.trim().orEmpty()].orEmpty()

    fun put(key: String?, value: Any?): String {
        val k = key?.trim().orEmpty()
        val v = value?.toString().orEmpty()
        if (k.isNotEmpty()) ctx.vars[k] = v
        return v
    }

    private fun performHttp(
        urlSpec: String,
        overrideMethod: String? = null,
        overrideBody: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): LegadoJsHttpResponse {
        val raw = urlSpec.trim()
        if (raw.isEmpty()) return LegadoJsHttpResponse("", "", 0)
        if (ajaxCount.incrementAndGet() > MAX_AJAX_CALLS_PER_SCRIPT) {
            throw IllegalStateException("单次 JS 脚本请求次数超过上限（$MAX_AJAX_CALLS_PER_SCRIPT）")
        }
        val (rawUrlPart, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(raw)
        val resolvedUrl = LegadoRuleEvaluator.resolveUrl(ctx.baseUrl.ifBlank { ctx.sourceUrl }, rawUrlPart)
        val mergedHeaders = LinkedHashMap<String, String>(ctx.headers)
        optObj?.get("headers")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) mergedHeaders[k] = v.asString
        }
        mergedHeaders.putAll(extraHeaders)
        val finalHeaders = SourceCookieStore.buildRequestHeaders(
            sourceId = ctx.sourceId,
            requestUrl = resolvedUrl,
            baseUrl = ctx.sourceUrl.ifBlank { ctx.baseUrl },
            baseHeaders = mergedHeaders,
            runtimeCookieJar = cookieJar
        )

        ctx.ajaxHandler?.let { handler ->
            val body = handler(resolvedUrl, finalHeaders)
            return LegadoJsHttpResponse(body, resolvedUrl, 200)
        }

        return runCatching {
            val method = overrideMethod?.uppercase()
                ?: optObj?.get("method")?.takeIf { it.isJsonPrimitive }?.asString?.uppercase()
                ?: "GET"
            val charsetHint = optObj?.get("charset")?.takeIf { it.isJsonPrimitive }?.asString ?: "UTF-8"
            val resp = if (method == "POST") {
                val body = overrideBody
                    ?: optObj?.get("body")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val contentType = finalHeaders.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
                    ?: if (body.trim().startsWith("{")) {
                        "application/json; charset=$charsetHint"
                    } else {
                        "application/x-www-form-urlencoded; charset=$charsetHint"
                    }
                SourceHttpClient.postText(
                    url = resolvedUrl,
                    body = body,
                    contentType = contentType,
                    headers = finalHeaders,
                    charsetHint = charsetHint
                )
            } else {
                SourceHttpClient.getText(
                    url = resolvedUrl,
                    headers = finalHeaders,
                    charsetHint = charsetHint
                )
            }
            if (resp.setCookies.isNotEmpty()) {
                SourceCookieStore.absorbSetCookies(ctx.sourceId, resp.finalUrl.ifBlank { resolvedUrl }, resp.setCookies)
                resp.setCookies.forEach { cookieJar.setCookie(resp.finalUrl.ifBlank { resolvedUrl }, it) }
            }
            LegadoJsHttpResponse(resp.bodyText, resp.finalUrl.ifBlank { resolvedUrl }, resp.code)
        }.getOrDefault(LegadoJsHttpResponse("", resolvedUrl, 0))
    }

    private fun parseHeaderArg(headersArg: Any?): Map<String, String> {
        if (headersArg == null) return emptyMap()
        if (headersArg is Map<*, *>) {
            val out = LinkedHashMap<String, String>()
            headersArg.forEach { (k, v) ->
                if (k != null && v != null) out[k.toString()] = v.toString()
            }
            return out
        }
        val obj = LegadoJsEngine.parseLenientJsonObject(headersArg.toString()) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.entrySet().forEach { (k, v) ->
            if (v.isJsonPrimitive) out[k] = v.asString
        }
        return out
    }

    fun ajax(urlSpec: String?): String = performHttp(urlSpec.orEmpty()).body()

    fun connect(urlSpec: String?): LegadoJsHttpResponse = performHttp(urlSpec.orEmpty())

    fun connect(urlSpec: String?, headerJson: Any?): LegadoJsHttpResponse =
        performHttp(urlSpec.orEmpty(), extraHeaders = parseHeaderArg(headerJson))

    fun get(urlSpec: String?, headersArg: Any?): LegadoJsHttpResponse =
        performHttp(urlSpec.orEmpty(), overrideMethod = "GET", extraHeaders = parseHeaderArg(headersArg))

    fun post(urlSpec: String?, body: String?, headersArg: Any?): LegadoJsHttpResponse =
        performHttp(
            urlSpec = urlSpec.orEmpty(),
            overrideMethod = "POST",
            overrideBody = body.orEmpty(),
            extraHeaders = parseHeaderArg(headersArg)
        )

    fun getString(rule: String?): String = getString(rule, false)

    fun getString(rule: String?, isUrl: Boolean): String {
        if (rule.isNullOrBlank() || currentContent.isBlank()) return ""
        val base = ctx.baseUrl.ifBlank { ctx.sourceUrl }
        val json = LegadoRuleEvaluator.tryParseJson(currentContent)
        val raw = if (json != null) {
            LegadoRuleEvaluator.evalJsonString(json, rule, base, ctx.vars)
        } else {
            val doc = Jsoup.parse(currentContent, base)
            LegadoRuleEvaluator.evalHtmlString(doc, rule, base, ctx.vars)
        }
        return if (isUrl && raw.isNotBlank()) LegadoRuleEvaluator.resolveUrl(base, raw) else raw
    }

    fun getStringList(rule: String?): Array<String> {
        if (rule.isNullOrBlank() || currentContent.isBlank()) return emptyArray()
        val base = ctx.baseUrl.ifBlank { ctx.sourceUrl }
        val json = LegadoRuleEvaluator.tryParseJson(currentContent)
        if (json != null) {
            return LegadoRuleEvaluator.selectJsonList(json, rule).mapNotNull { el ->
                when {
                    el.isJsonNull -> null
                    el.isJsonPrimitive -> el.asString
                    else -> el.toString()
                }
            }.toTypedArray()
        }
        val doc = Jsoup.parse(currentContent, base)
        return LegadoRuleEvaluator.selectHtmlElements(doc, rule).map { it.text().trim() }.toTypedArray()
    }

    fun getElements(rule: String?): Array<String> {
        if (rule.isNullOrBlank() || currentContent.isBlank()) return emptyArray()
        val base = ctx.baseUrl.ifBlank { ctx.sourceUrl }
        val json = LegadoRuleEvaluator.tryParseJson(currentContent)
        if (json != null) {
            return LegadoRuleEvaluator.selectJsonList(json, rule).map { it.toString() }.toTypedArray()
        }
        val doc = Jsoup.parse(currentContent, base)
        return LegadoRuleEvaluator.selectHtmlElements(doc, rule).map { it.outerHtml() }.toTypedArray()
    }

    fun base64Decode(str: String?): String = base64Decode(str, "UTF-8")

    fun base64Decode(str: String?, charset: String?): String {
        val raw = str?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return runCatching {
            val cs = Charset.forName(charset?.trim().orEmpty().ifBlank { "UTF-8" })
            String(CompatBase64.decode(raw), cs)
        }.getOrDefault("")
    }

    fun base64Encode(str: String?): String = base64Encode(str, 0)

    fun base64Encode(str: String?, @Suppress("UNUSED_PARAMETER") flags: Int): String {
        return runCatching {
            CompatBase64.encode(str.orEmpty().toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault("")
    }

    fun md5Encode(str: String?): String = hashHex("MD5", str.orEmpty())

    fun md5Encode16(str: String?): String {
        val full = md5Encode(str)
        return if (full.length >= 24) full.substring(8, 24) else full
    }

    fun sha1Encode(str: String?): String = hashHex("SHA-1", str.orEmpty())

    fun sha256Encode(str: String?): String = hashHex("SHA-256", str.orEmpty())

    fun hmacHex(data: String?, key: String?, algorithm: String?): String {
        val alg = algorithm?.trim().orEmpty().ifBlank { "HmacSHA256" }
        return runCatching {
            val mac = Mac.getInstance(alg)
            mac.init(SecretKeySpec(key.orEmpty().toByteArray(StandardCharsets.UTF_8), alg))
            mac.doFinal(data.orEmpty().toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    fun aesDecodeToString(str: String?, key: String?, transformation: String?, iv: String?): String {
        return runCatching {
            val rawBytes = str.orEmpty().toByteArray(StandardCharsets.ISO_8859_1)
            decryptSymmetric("AES", rawBytes, key.orEmpty(), transformation ?: "AES/CBC/PKCS5Padding", iv)
        }.getOrDefault("")
    }

    fun aesBase64DecodeToString(str: String?, key: String?, transformation: String?, iv: String?): String {
        return runCatching {
            val cipherBytes = CompatBase64.decode(str.orEmpty())
            decryptSymmetric("AES", cipherBytes, key.orEmpty(), transformation ?: "AES/CBC/PKCS5Padding", iv)
        }.getOrDefault("")
    }

    fun aesEncodeToBase64String(str: String?, key: String?, transformation: String?, iv: String?): String {
        return runCatching {
            val trans = transformation?.trim().orEmpty().ifBlank { "AES/CBC/PKCS5Padding" }
            val cipher = Cipher.getInstance(trans)
            val keySpec = SecretKeySpec(key.orEmpty().toByteArray(StandardCharsets.UTF_8), "AES")
            if (trans.contains("ECB", ignoreCase = true) || iv.isNullOrEmpty()) {
                cipher.init(Cipher.ENCRYPT_MODE, keySpec)
            } else {
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv.toByteArray(StandardCharsets.UTF_8)))
            }
            CompatBase64.encode(cipher.doFinal(str.orEmpty().toByteArray(StandardCharsets.UTF_8)))
        }.getOrDefault("")
    }

    fun desDecodeToString(str: String?, key: String?, transformation: String?, iv: String?): String {
        return runCatching {
            val cipherBytes = CompatBase64.decode(str.orEmpty())
            decryptSymmetric("DES", cipherBytes, key.orEmpty(), transformation ?: "DES/ECB/PKCS5Padding", iv)
        }.getOrDefault("")
    }

    private fun decryptSymmetric(
        alg: String,
        cipherBytes: ByteArray,
        key: String,
        transformation: String,
        iv: String?
    ): String {
        val trans = transformation.trim().ifBlank { "$alg/CBC/PKCS5Padding" }
        val cipher = Cipher.getInstance(trans)
        val keySpec = SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), alg)
        if (trans.contains("ECB", ignoreCase = true) || iv.isNullOrEmpty()) {
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
        } else {
            cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv.toByteArray(StandardCharsets.UTF_8)))
        }
        return String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
    }

    private fun hashHex(algorithm: String, text: String): String {
        return runCatching {
            val digest = MessageDigest.getInstance(algorithm).digest(text.toByteArray(StandardCharsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    fun encodeURI(str: String?): String = encodeURI(str, "UTF-8")

    fun encodeURI(str: String?, enc: String?): String {
        val charset = enc?.trim().orEmpty().ifBlank { "UTF-8" }
        return runCatching { URLEncoder.encode(str.orEmpty(), charset) }.getOrDefault(str.orEmpty())
    }

    fun decodeURI(str: String?): String = decodeURI(str, "UTF-8")

    fun decodeURI(str: String?, enc: String?): String {
        val charset = enc?.trim().orEmpty().ifBlank { "UTF-8" }
        return runCatching { URLDecoder.decode(str.orEmpty(), charset) }.getOrDefault(str.orEmpty())
    }

    fun hexDecodeToString(hex: String?): String {
        val clean = hex?.replace(Regex("""\s+"""), "").orEmpty()
        if (clean.length < 2 || clean.length % 2 != 0) return ""
        return runCatching {
            val bytes = ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
            String(bytes, StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    fun hexEncodeToString(str: String?): String {
        return str.orEmpty().toByteArray(StandardCharsets.UTF_8).joinToString("") { "%02x".format(it) }
    }

    fun htmlFormat(html: String?): String {
        val raw = html.orEmpty()
        if (raw.isBlank()) return ""
        val withBreaks = raw
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("""</div>""", RegexOption.IGNORE_CASE), "\n")
        return Jsoup.parse(withBreaks).wholeText().trim()
    }

    fun timeFormat(timestamp: Long): String {
        return runCatching {
            val ms = if (timestamp in 1L..9_999_999_999L) timestamp * 1000L else timestamp
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))
        }.getOrDefault("")
    }

    fun timeFormatUTC(timestamp: Long, format: String?, sh: Int): String {
        return runCatching {
            val ms = if (timestamp in 1L..9_999_999_999L) timestamp * 1000L else timestamp
            val fmt = SimpleDateFormat(format?.ifBlank { "yyyy-MM-dd HH:mm:ss" } ?: "yyyy-MM-dd HH:mm:ss", Locale.US)
            val sign = if (sh >= 0) "+" else "-"
            fmt.timeZone = TimeZone.getTimeZone("GMT$sign${kotlin.math.abs(sh)}")
            fmt.format(Date(ms))
        }.getOrDefault("")
    }

    fun randomUUID(): String = UUID.randomUUID().toString()
    fun t2s(str: String?): String = str.orEmpty()
    fun s2t(str: String?): String = str.orEmpty()
    fun toast(msg: Any?) { /* safe no-op on watch */ }
    fun longToast(msg: Any?) { /* safe no-op on watch */ }
    fun log(msg: Any?) { /* safe no-op */ }
}

/**
 * Pure-Java sandboxed Mozilla Rhino engine for standard Legado `@js:` / `<js>...</js>` rules.
 * - Android-safe interpreter mode (`optimizationLevel = -1`, works across API 24-34 & all 4 CPU ABIs).
 * - Strict zero-reflection `ClassShutter` + removed Java package globals.
 * - Uncatchable instruction-observer wall-clock timeout preventing watch hangs or battery drain.
 */
object LegadoJsEngine {

    private const val DEFAULT_TIMEOUT_MS = 2_500L
    private const val INSTRUCTION_OBSERVER_THRESHOLD = 10_000

    private val ALLOWED_BRIDGE_CLASSES = setOf(
        LegadoJsBridge::class.java.name,
        LegadoJsHttpResponse::class.java.name,
        LegadoSourceJsBinding::class.java.name,
        LegadoCookieJsBinding::class.java.name,
        LegadoCacheJsBinding::class.java.name,
        LegadoBookJsBinding::class.java.name,
        LegadoChapterJsBinding::class.java.name,
        "java.lang.String",
        "[Ljava.lang.String;",
        "java.lang.Integer",
        "java.lang.Long",
        "java.lang.Double",
        "java.lang.Float",
        "java.lang.Boolean",
        "java.lang.Object",
        "java.util.LinkedHashMap",
        "java.util.HashMap",
        "java.util.Collections\$EmptyMap"
    )

    private val sandboxShutter = ClassShutter { fullClassName ->
        fullClassName in ALLOWED_BRIDGE_CLASSES
    }

    private class TimedSandboxedContext(
        factory: ContextFactory,
        val deadlineMs: Long
    ) : Context(factory)

    private class TimedSandboxFactory(
        private val timeoutMs: Long
    ) : ContextFactory() {

        override fun makeContext(): Context {
            val cx = TimedSandboxedContext(this, System.currentTimeMillis() + timeoutMs)
            cx.optimizationLevel = -1 // Mandatory on Android ART/Dalvik (no JVM bytecode emit)
            cx.languageVersion = Context.VERSION_ES6
            cx.wrapFactory.isJavaPrimitiveWrap = false // Unwrap Java String/Number/Boolean to native JS primitives so `.length` works
            cx.instructionObserverThreshold = INSTRUCTION_OBSERVER_THRESHOLD
            cx.setClassShutter(sandboxShutter)
            return cx
        }

        override fun observeInstructionCount(cx: Context?, instructionCount: Int) {
            val timed = cx as? TimedSandboxedContext ?: return
            if (System.currentTimeMillis() > timed.deadlineMs) {
                throw LegadoJsTimeoutError("JS 脚本执行超时（>${timeoutMs}ms），已安全终止")
            }
        }
    }

    /**
     * Evaluates a Legado JS snippet inside a strict timeout + zero-reflection sandbox.
     * Returns the stringified result (or throws on security violation / timeout / syntax error).
     */
    fun eval(
        script: String,
        jsContext: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding = LegadoCookieJsBinding(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): String {
        val code = script.trim()
        if (code.isEmpty()) return jsContext.result

        val factory = TimedSandboxFactory(timeoutMs.coerceIn(100L, 6_000L))
        val cx = factory.enterContext()
        try {
            val scope = cx.initSafeStandardObjects()
            // Remove Rhino Java-package importer globals so scripts cannot reach java.lang.Runtime/File
            val forbiddenGlobals = listOf(
                "Packages", "javax", "org", "com", "edu", "net",
                "JavaAdapter", "JavaImporter", "importClass", "importPackage", "getClass"
            )
            for (g in forbiddenGlobals) {
                ScriptableObject.deleteProperty(scope, g)
            }

            val sourceBinding = LegadoSourceJsBinding(
                key = jsContext.sourceUrl.ifBlank { jsContext.baseUrl },
                bookSourceUrl = jsContext.sourceUrl.ifBlank { jsContext.baseUrl },
                bookSourceName = jsContext.sourceName,
                sourceId = jsContext.sourceId
            )
            val bridge = LegadoJsBridge(jsContext, cookieJar, AtomicInteger(0))
            val cacheBinding = LegadoCacheJsBinding()
            val bookBinding = LegadoBookJsBinding(
                name = jsContext.bookName,
                author = jsContext.bookAuthor,
                bookUrl = jsContext.bookUrl.ifBlank { jsContext.baseUrl },
                tocUrl = jsContext.tocUrl,
                vars = jsContext.vars
            )
            val chapterBinding = LegadoChapterJsBinding(
                title = jsContext.chapterTitle,
                url = jsContext.chapterUrl,
                index = jsContext.chapterIndex
            )

            ScriptableObject.putProperty(scope, "result", jsContext.result)
            ScriptableObject.putProperty(scope, "baseUrl", jsContext.baseUrl.ifBlank { jsContext.sourceUrl })
            ScriptableObject.putProperty(scope, "key", jsContext.key)
            ScriptableObject.putProperty(scope, "page", jsContext.page)
            ScriptableObject.putProperty(scope, "source", Context.javaToJS(sourceBinding, scope))
            ScriptableObject.putProperty(scope, "java", Context.javaToJS(bridge, scope))
            ScriptableObject.putProperty(scope, "cookie", Context.javaToJS(cookieJar, scope))
            ScriptableObject.putProperty(scope, "cache", Context.javaToJS(cacheBinding, scope))
            ScriptableObject.putProperty(scope, "book", Context.javaToJS(bookBinding, scope))
            ScriptableObject.putProperty(scope, "chapter", Context.javaToJS(chapterBinding, scope))

            // Inject Web standard atob/btoa helpers backed by CompatBase64
            cx.evaluateString(
                scope,
                "function atob(s){return String(java.base64Decode(String(s||'')));} " +
                    "function btoa(s){return String(java.base64Encode(String(s||'')));}",
                "legado_polyfills.js",
                1,
                null
            )

            val rawOut = cx.evaluateString(scope, code, "legado_rule.js", 1, null)
            return when {
                rawOut == null || rawOut is Undefined -> ""
                else -> Context.toString(rawOut)
            }
        } finally {
            Context.exit()
        }
    }

    /**
     * Evaluates any inline `{{...}}` JS expressions inside a string (leaving simple `{{key}}` and
     * `{{page}}` fast-pathed without spinning up Rhino).
     */
    fun evalInlineMustache(
        template: String,
        jsContext: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding = LegadoCookieJsBinding()
    ): String {
        if (!template.contains("{{")) return template
        return LegadoRuleEvaluator.replaceMustacheBlocks(template) { rawExpr ->
            val expr = rawExpr.trim()
            when {
                expr == "key" -> jsContext.key
                expr == "page" -> jsContext.page.toString()
                expr == "baseUrl" -> jsContext.baseUrl
                expr.startsWith("@get:", ignoreCase = true) ->
                    LegadoRuleEvaluator.replaceGetTokens(expr, jsContext.vars)
                else -> runCatching { eval(expr, jsContext, cookieJar) }.getOrDefault("")
            }
        }
    }

    internal fun parseLenientJsonObject(raw: String): JsonObject? {
        return runCatching {
            val reader = JsonReader(StringReader(raw.trim())).apply { strictness = Strictness.LENIENT }
            JsonParser.parseReader(reader).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()
    }
}
