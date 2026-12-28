package com.watchreader.engine.source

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
import java.io.StringReader
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
    val ajaxHandler: ((url: String, headers: Map<String, String>) -> String)? = null
)

/**
 * Safe, zero-reflection read-only `source` object exposed to Legado JS rules.
 */
class LegadoSourceJsBinding(
    @JvmField val key: String,
    @JvmField val bookSourceUrl: String,
    @JvmField val bookSourceName: String
) {
    private val vars = ConcurrentHashMap<String, String>()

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
 * Sandboxed `java` helper bridge exposing standard Legado text/encoding/rule/HTTP methods
 * while completely blocking arbitrary Java reflection, file I/O, or OS process execution.
 */
class LegadoJsBridge(
    private val ctx: LegadoJsContext,
    private val cookieJar: LegadoCookieJsBinding,
    private val ajaxCount: AtomicInteger
) {
    companion object {
        private const val MAX_AJAX_CALLS_PER_SCRIPT = 3
    }

    private var currentContent: String = ctx.result

    fun setContent(content: Any?): String {
        currentContent = content?.toString().orEmpty()
        return currentContent
    }

    fun ajax(urlSpec: String?): String {
        val raw = urlSpec?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        if (ajaxCount.incrementAndGet() > MAX_AJAX_CALLS_PER_SCRIPT) {
            throw IllegalStateException("单次 JS 脚本请求次数超过上限（$MAX_AJAX_CALLS_PER_SCRIPT）")
        }
        val resolved = LegadoRuleEvaluator.resolveUrl(ctx.baseUrl.ifBlank { ctx.sourceUrl }, raw)
        val mergedHeaders = LinkedHashMap<String, String>(ctx.headers)
        val cookieHeader = cookieJar.cookieHeaderFor(resolved)
        if (cookieHeader.isNotBlank() && mergedHeaders.keys.none { it.equals("Cookie", true) }) {
            mergedHeaders["Cookie"] = cookieHeader
        }
        ctx.ajaxHandler?.let { handler ->
            return handler(resolved, mergedHeaders)
        }
        return runCatching {
            val (urlPart, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(resolved)
            val method = optObj?.get("method")?.takeIf { it.isJsonPrimitive }?.asString?.uppercase() ?: "GET"
            val charsetHint = optObj?.get("charset")?.takeIf { it.isJsonPrimitive }?.asString ?: "UTF-8"
            optObj?.get("headers")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
                if (v.isJsonPrimitive) mergedHeaders[k] = v.asString
            }
            if (method == "POST") {
                val body = optObj?.get("body")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val contentType = if (body.trim().startsWith("{")) {
                    "application/json; charset=$charsetHint"
                } else {
                    "application/x-www-form-urlencoded; charset=$charsetHint"
                }
                SourceHttpClient.postText(
                    url = urlPart,
                    body = body,
                    contentType = contentType,
                    headers = mergedHeaders,
                    charsetHint = charsetHint
                ).bodyText
            } else {
                SourceHttpClient.getText(
                    url = urlPart,
                    headers = mergedHeaders,
                    charsetHint = charsetHint
                ).bodyText
            }
        }.getOrDefault("")
    }

    fun getString(rule: String?): String {
        if (rule.isNullOrBlank() || currentContent.isBlank()) return ""
        val json = LegadoRuleEvaluator.tryParseJson(currentContent)
        return if (json != null) {
            LegadoRuleEvaluator.evalJsonString(json, rule)
        } else {
            val doc = Jsoup.parse(currentContent, ctx.baseUrl.ifBlank { ctx.sourceUrl })
            LegadoRuleEvaluator.evalHtmlString(doc, rule)
        }
    }

    fun base64Decode(str: String?): String {
        val raw = str?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return runCatching {
            String(Base64.getDecoder().decode(raw), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    fun base64Encode(str: String?): String {
        val raw = str.orEmpty()
        return runCatching {
            Base64.getEncoder().encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
        }.getOrDefault("")
    }

    fun md5Encode(str: String?): String {
        val digest = MessageDigest.getInstance("MD5").digest(str.orEmpty().toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun md5Encode16(str: String?): String {
        val full = md5Encode(str)
        return if (full.length >= 24) full.substring(8, 24) else full
    }

    fun encodeURI(str: String?): String = encodeURI(str, "UTF-8")

    fun encodeURI(str: String?, enc: String?): String {
        val charset = enc?.trim().orEmpty().ifBlank { "UTF-8" }
        return runCatching { URLEncoder.encode(str.orEmpty(), charset) }.getOrDefault(str.orEmpty())
    }

    fun hexDecodeToString(hex: String?): String {
        val clean = hex?.replace(Regex("""\s+"""), "").orEmpty()
        if (clean.length < 2 || clean.length % 2 != 0) return ""
        return runCatching {
            val bytes = ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
            String(bytes, Charset.forName("UTF-8"))
        }.getOrDefault("")
    }

    fun toast(msg: Any?) { /* safe no-op on watch */ }
    fun longToast(msg: Any?) { /* safe no-op on watch */ }
    fun log(msg: Any?) { /* safe no-op */ }
}

/**
 * Pure-Java sandboxed Mozilla Rhino engine for standard Legado `@js:` / `<js>...</js>` rules.
 * - Android-safe interpreter mode (`optimizationLevel = -1`, works across API 26-34 & all 4 CPU ABIs).
 * - Strict zero-reflection `ClassShutter` + removed Java package globals.
 * - Uncatchable instruction-observer wall-clock timeout preventing watch hangs or battery drain.
 */
object LegadoJsEngine {

    private const val DEFAULT_TIMEOUT_MS = 2_500L
    private const val INSTRUCTION_OBSERVER_THRESHOLD = 10_000

    private val ALLOWED_BRIDGE_CLASSES = setOf(
        LegadoJsBridge::class.java.name,
        LegadoSourceJsBinding::class.java.name,
        LegadoCookieJsBinding::class.java.name,
        "java.lang.String",
        "java.lang.Integer",
        "java.lang.Long",
        "java.lang.Double",
        "java.lang.Float",
        "java.lang.Boolean",
        "java.lang.Object"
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
                bookSourceName = jsContext.sourceName
            )
            val bridge = LegadoJsBridge(jsContext, cookieJar, AtomicInteger(0))

            ScriptableObject.putProperty(scope, "result", jsContext.result)
            ScriptableObject.putProperty(scope, "baseUrl", jsContext.baseUrl.ifBlank { jsContext.sourceUrl })
            ScriptableObject.putProperty(scope, "key", jsContext.key)
            ScriptableObject.putProperty(scope, "page", jsContext.page)
            ScriptableObject.putProperty(scope, "source", Context.javaToJS(sourceBinding, scope))
            ScriptableObject.putProperty(scope, "java", Context.javaToJS(bridge, scope))
            ScriptableObject.putProperty(scope, "cookie", Context.javaToJS(cookieJar, scope))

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
        val regex = Regex("""\{\{([\s\S]+?)\}\}""")
        return regex.replace(template) { m ->
            val expr = m.groupValues[1].trim()
            when (expr) {
                "key" -> jsContext.key
                "page" -> jsContext.page.toString()
                "baseUrl" -> jsContext.baseUrl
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
