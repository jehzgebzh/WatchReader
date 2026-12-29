package com.watchreader.engine.source

import android.os.Looper
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.download.ResumableDownloadOutcome
import com.watchreader.engine.download.ResumableHttpDownloader
import com.watchreader.engine.web.NativeWebEngine
import com.watchreader.engine.web.StoredWebCookie
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class CapturedSetCookie(
    val responseUrl: String,
    val headerValue: String
)

data class HttpTextResponse(
    val code: Int,
    val finalUrl: String,
    val bodyText: String,
    val contentType: String,
    val setCookies: List<String> = emptyList(),
    val setCookieEntries: List<CapturedSetCookie> = emptyList()
)

object SourceHttpClient {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 11; WatchReader) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var initializedClient: OkHttpClient? = null

    private val evictionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val client: OkHttpClient by lazy {
        val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
        val maxIdleConnections = if (lowSpec) 2 else 5
        val keepAliveSec = if (lowSpec) 60L else 120L
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(maxIdleConnections, keepAliveSec, TimeUnit.SECONDS))
            // Include COMPATIBLE_TLS alongside MODERN_TLS so Android 7.0 (API 24) Conscrypt works with legacy TLS 1.2 cipher suites
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .writeTimeout(9, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
            .also { initializedClient = it }
    }

    fun evictIdleConnections() {
        val activeClient = initializedClient ?: return
        val isMainThread = runCatching {
            Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
        }.getOrDefault(false)
        if (isMainThread) {
            evictionScope.launch {
                runCatching { activeClient.connectionPool.evictAll() }
            }
        } else {
            runCatching { activeClient.connectionPool.evictAll() }
        }
    }

    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        charsetHint: String? = null,
        basicAuthUser: String = "",
        basicAuthPass: String = ""
    ): HttpTextResponse {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
        applyHeadersAndAuth(reqBuilder, headers, basicAuthUser, basicAuthPass)
        return executeText(reqBuilder.build(), charsetHint)
    }

    fun postText(
        url: String,
        body: String,
        contentType: String = "application/x-www-form-urlencoded; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
        charsetHint: String? = null,
        basicAuthUser: String = "",
        basicAuthPass: String = ""
    ): HttpTextResponse {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .post(body.toRequestBody(contentType.toMediaType()))
        applyHeadersAndAuth(reqBuilder, headers, basicAuthUser, basicAuthPass)
        return executeText(reqBuilder.build(), charsetHint)
    }

    fun propfindXml(
        url: String,
        depth: Int = 1,
        basicAuthUser: String = "",
        basicAuthPass: String = ""
    ): HttpTextResponse {
        val propfindBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:displayname/>
                <d:getcontentlength/>
                <d:resourcetype/>
              </d:prop>
            </d:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Depth", depth.toString())
            .method("PROPFIND", propfindBody)
        applyHeadersAndAuth(reqBuilder, emptyMap(), basicAuthUser, basicAuthPass)
        return executeText(reqBuilder.build(), "UTF-8")
    }

    fun downloadToFile(
        url: String,
        destFile: File,
        basicAuthUser: String = "",
        basicAuthPass: String = "",
        headers: Map<String, String> = emptyMap()
    ): File {
        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders["User-Agent"] = USER_AGENT
        headers.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) mergedHeaders[k] = v }
        if (basicAuthUser.isNotBlank()) {
            mergedHeaders["Authorization"] = Credentials.basic(basicAuthUser, basicAuthPass)
        }
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        when (val outcome = ResumableHttpDownloader.download(
            url = url,
            destFile = destFile,
            tempFile = partFile,
            headers = mergedHeaders
        )) {
            is ResumableDownloadOutcome.Completed -> return outcome.destFile
            is ResumableDownloadOutcome.Failed -> throw IllegalStateException(outcome.errorMessage)
            is ResumableDownloadOutcome.Paused -> throw IllegalStateException("下载已暂停")
            ResumableDownloadOutcome.Cancelled -> throw IllegalStateException("下载已取消")
        }
    }

    private fun applyHeadersAndAuth(
        builder: Request.Builder,
        headers: Map<String, String>,
        user: String,
        pass: String
    ) {
        var hasAccept = false
        var hasAcceptLang = false
        for ((k, v) in headers) {
            if (k.isNotBlank() && v.isNotBlank()) {
                if (k.equals("Accept", ignoreCase = true)) hasAccept = true
                if (k.equals("Accept-Language", ignoreCase = true)) hasAcceptLang = true
                builder.header(k, v)
            }
        }
        if (!hasAccept) {
            builder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.8,*/*;q=0.7")
        }
        if (!hasAcceptLang) {
            builder.header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        if (user.isNotBlank()) {
            builder.header("Authorization", Credentials.basic(user, pass))
        }
    }

    private fun executeText(request: Request, charsetHint: String?): HttpTextResponse {
        val inFlightCookies = LinkedHashMap<String, StoredWebCookie>()
        val callClient = client.newBuilder()
            .addNetworkInterceptor { chain ->
                val origReq = chain.request()
                val reqUrl = origReq.url.toString()
                val nowMs = System.currentTimeMillis()
                val reqToSend = if (inFlightCookies.isNotEmpty()) {
                    val reqHost = NativeWebEngine.hostKey(reqUrl)
                    val reqPath = NativeWebEngine.extractRequestPath(reqUrl)
                    val matched = inFlightCookies.values
                        .filter { !it.isExpiredAt(nowMs) && NativeWebEngine.domainMatches(reqHost, it) && NativeWebEngine.pathMatches(reqPath, it.path) }
                        .sortedBy { it.path.length }
                    if (matched.isNotEmpty()) {
                        val merged = LinkedHashMap<String, String>()
                        origReq.header("Cookie")?.let { existing ->
                            SourceCookieStore.parseCookiePairs(existing).forEach { (k, v) -> merged[k] = v }
                        }
                        matched.forEach { c -> merged[c.name] = c.value }
                        val headerVal = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
                        origReq.newBuilder().header("Cookie", headerVal).build()
                    } else {
                        origReq
                    }
                } else {
                    origReq
                }
                val hopResp = chain.proceed(reqToSend)
                val hopSetCookies = hopResp.headers("Set-Cookie")
                if (hopSetCookies.isNotEmpty()) {
                    val hopNow = System.currentTimeMillis()
                    for (raw in hopSetCookies) {
                        val parsed = NativeWebEngine.parseSetCookie(reqUrl, raw, hopNow) ?: continue
                        val key = "${parsed.domain}|${parsed.path}|${parsed.name}"
                        if (parsed.isExpiredAt(hopNow)) {
                            inFlightCookies.remove(key)
                        } else {
                            inFlightCookies[key] = parsed
                        }
                    }
                }
                hopResp
            }
            .build()

        callClient.newCall(request).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val contentType = resp.header("Content-Type").orEmpty()
            val charset = resolveCharset(charsetHint, contentType, bytes)
            val responseChain = ArrayList<okhttp3.Response>()
            var cur: okhttp3.Response? = resp
            while (cur != null) {
                responseChain.add(cur)
                cur = cur.priorResponse
            }
            val setCookies = ArrayList<String>()
            val setCookieEntries = ArrayList<CapturedSetCookie>()
            for (r in responseChain.asReversed()) {
                val hopUrl = r.request.url.toString()
                val hopCookies = r.headers("Set-Cookie")
                setCookies.addAll(hopCookies)
                hopCookies.forEach { raw ->
                    setCookieEntries.add(CapturedSetCookie(responseUrl = hopUrl, headerValue = raw))
                }
            }
            return HttpTextResponse(
                code = resp.code,
                finalUrl = resp.request.url.toString(),
                bodyText = String(bytes, charset),
                contentType = contentType,
                setCookies = setCookies,
                setCookieEntries = setCookieEntries
            )
        }
    }

    internal fun resolveCharset(hint: String?, contentType: String, bytes: ByteArray): Charset {
        if (!hint.isNullOrBlank()) {
            runCatching { return Charset.forName(hint.trim()) }
        }
        val ctMatch = Regex("""charset=["']?([A-Za-z0-9\-_]+)""", RegexOption.IGNORE_CASE).find(contentType)
        if (ctMatch != null) {
            val ctName = ctMatch.groupValues[1].trim()
            if (!ctName.equals("iso-8859-1", ignoreCase = true)) {
                runCatching { return Charset.forName(ctName) }
            }
        }
        // Probe first 4KB for HTML <meta charset=...> / <meta http-equiv="Content-Type" ...>
        val headAscii = String(bytes, 0, minOf(bytes.size, 4096), StandardCharsets.ISO_8859_1)
        val metaMatch = Regex("""charset\s*=\s*["']?([A-Za-z0-9\-_]+)""", RegexOption.IGNORE_CASE).find(headAscii)
        if (metaMatch != null) {
            val metaName = metaMatch.groupValues[1].trim()
            val mapped = if (metaName.equals("gb2312", ignoreCase = true) || metaName.equals("gbk", ignoreCase = true)) {
                "GB18030"
            } else {
                metaName
            }
            runCatching { return Charset.forName(mapped) }
        }
        // Validate strict UTF-8; fall back to GB18030 for legacy Chinese GBK/GB2312 sites missing meta charset
        if (bytes.isNotEmpty() && !isValidUtf8(bytes)) {
            runCatching { return Charset.forName("GB18030") }
        }
        return StandardCharsets.UTF_8
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 8192)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            decoder.decode(ByteBuffer.wrap(bytes, 0, sampleLen))
            true
        }.getOrDefault(false)
    }
}
