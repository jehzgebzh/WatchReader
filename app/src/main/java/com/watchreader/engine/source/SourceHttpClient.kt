package com.watchreader.engine.source

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class HttpTextResponse(
    val code: Int,
    val finalUrl: String,
    val bodyText: String,
    val contentType: String
)

object SourceHttpClient {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 11; WatchReader) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .writeTimeout(9, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        charsetHint: String? = null,
        basicAuthUser: String = "",
        basicAuthPass: String = "",
        timeoutSeconds: Long = 0
    ): HttpTextResponse {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
        applyHeadersAndAuth(reqBuilder, headers, basicAuthUser, basicAuthPass)
        return executeText(reqBuilder.build(), charsetHint, clientForTimeout(timeoutSeconds))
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
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
        applyHeadersAndAuth(reqBuilder, headers, basicAuthUser, basicAuthPass)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("下载失败 HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("响应体为空")
            destFile.parentFile?.mkdirs()
            val tmp = File(destFile.parentFile, ".dl_${System.currentTimeMillis()}_${destFile.name}")
            try {
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                return destFile
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }

    private fun applyHeadersAndAuth(
        builder: Request.Builder,
        headers: Map<String, String>,
        user: String,
        pass: String
    ) {
        for ((k, v) in headers) {
            if (k.isNotBlank() && v.isNotBlank()) {
                builder.header(k, v)
            }
        }
        if (user.isNotBlank()) {
            builder.header("Authorization", Credentials.basic(user, pass))
        }
    }

    private fun clientForTimeout(timeoutSeconds: Long): OkHttpClient {
        if (timeoutSeconds <= 0) return client
        return client.newBuilder()
            .connectTimeout(minOf(timeoutSeconds, 10), TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    private fun executeText(
        request: Request,
        charsetHint: String?,
        httpClient: OkHttpClient = client
    ): HttpTextResponse {
        httpClient.newCall(request).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val contentType = resp.header("Content-Type").orEmpty()
            val charset = resolveCharset(charsetHint, contentType, bytes)
            return HttpTextResponse(
                code = resp.code,
                finalUrl = resp.request.url.toString(),
                bodyText = String(bytes, charset),
                contentType = contentType
            )
        }
    }

    private fun resolveCharset(hint: String?, contentType: String, bytes: ByteArray): Charset {
        if (!hint.isNullOrBlank()) {
            runCatching { return Charset.forName(hint.trim()) }
        }
        val ctMatch = Regex("""charset=([A-Za-z0-9\-_]+)""", RegexOption.IGNORE_CASE).find(contentType)
        if (ctMatch != null) {
            runCatching { return Charset.forName(ctMatch.groupValues[1]) }
        }
        // Probe first 1KB for HTML <meta charset=...>
        val headAscii = String(bytes, 0, minOf(bytes.size, 1024), StandardCharsets.ISO_8859_1)
        val metaMatch = Regex("""charset=["']?([A-Za-z0-9\-_]+)""", RegexOption.IGNORE_CASE).find(headAscii)
        if (metaMatch != null) {
            runCatching { return Charset.forName(metaMatch.groupValues[1]) }
        }
        return StandardCharsets.UTF_8
    }
}
