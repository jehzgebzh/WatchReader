package com.watchreader.server

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.prefs.CustomLinkMemo
import com.watchreader.data.repo.ImportSourceReport
import com.watchreader.engine.memo.ParsedMemoDraft
import com.watchreader.engine.memo.PhoneMemoImporter
import com.watchreader.engine.source.OnlineBookResult
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.web.WebPageAnalysis
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class ReceivedBookRecord(
    val bookId: Long,
    val title: String,
    val format: String,
    val chapters: Int,
    val sizeBytes: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

data class PendingStagedBook(
    val fileName: String,
    val displayTitle: String,
    val format: String,
    val sizeBytes: Long,
    val fromPdf: Boolean = false,
    val stagedAtMs: Long = System.currentTimeMillis()
)

data class ClientConnectionInfo(
    val clientIp: String,
    val sameSubnet: Boolean,
    val lastSeenMs: Long = System.currentTimeMillis()
)

interface WifiTransferDelegate {
    val targetBooksDir: File
    fun loadWebAssetHtml(): String
    fun getNetworkInfo(): LanNetworkInfo
    fun listBooksSync(): List<BookEntity>
    fun importUploadedFileSync(file: File): BookEntity
    fun deleteBookSync(bookId: Long): Boolean

    // Phase 3: Source management & phone-assisted search APIs (default no-ops for minimal test delegates)
    fun listSourcesSync(): List<BookSourceEntity> = emptyList()
    fun importLegadoJsonSync(rawJson: String): ImportSourceReport = ImportSourceReport(0, 0, 0)
    fun importLegadoUrlSync(url: String): ImportSourceReport = ImportSourceReport(0, 0, 0)
    fun addOpdsSourceSync(
        name: String,
        catalogUrl: String,
        searchTemplate: String,
        username: String,
        password: String
    ): Long = 0L

    fun addWebDavSourceSync(name: String, serverUrl: String, username: String, password: String): Long = 0L
    fun addLegadoWebSourceSync(name: String, serverUrl: String, accessToken: String): Long = 0L
    fun addCustomWebsiteSync(name: String, siteUrl: String, searchTemplate: String): String = "已添加"
    fun toggleSourceSync(sourceId: Long, enabled: Boolean) = Unit
    fun deleteSourceSync(sourceId: Long) = Unit
    fun isSourceLoggedInSync(sourceId: Long): Boolean = false
    fun saveSourceLoginSync(
        sourceId: Long,
        urlOrDomain: String,
        cookieHeader: String,
        authorization: String
    ): String {
        throw UnsupportedOperationException("未实现书源 Cookie 同步")
    }
    fun searchOnlineSync(keyword: String, mode: SearchFilterMode): List<OnlineBookResult> = emptyList()
    fun pushOnlineBookSync(book: OnlineBookResult): BookEntity {
        throw UnsupportedOperationException("未实现在线推书")
    }
    fun analyzeWebPageSync(url: String): WebPageAnalysis {
        throw UnsupportedOperationException("未实现网页分析")
    }
    fun downloadWebBookSync(url: String, mode: String, maxChapters: Int, customTitle: String): BookEntity {
        throw UnsupportedOperationException("未实现网页转书")
    }

    // Blank user-managed custom link memos (pure display + clipboard copy, no in-app navigation)
    fun listLinkMemosSync(): List<CustomLinkMemo> = emptyList()
    fun addLinkMemoSync(title: String, url: String, note: String): CustomLinkMemo {
        throw UnsupportedOperationException("未实现链接备忘")
    }
    fun importLinkMemosBatchSync(drafts: List<ParsedMemoDraft>): Int {
        var added = 0
        for (d in drafts) {
            if (d.url.isNotBlank()) {
                addLinkMemoSync(d.title, d.url, d.note)
                added++
            }
        }
        return added
    }
    fun deleteLinkMemoSync(id: String) = Unit

    // Watch autonomous update manifest URL & WebView mirror URL configuration (read/set via Wi-Fi Assistant)
    fun getUpdateManifestUrlSync(): String = ""
    fun setUpdateManifestUrlSync(url: String) = Unit
    fun getWebViewDownloadUrlSync(): String = ""
    fun setWebViewDownloadUrlSync(url: String) = Unit
}

/**
 * Embedded lightweight LAN HTTP server (NanoHTTPD) powering the 3-in-1 Wi-Fi Assistant:
 * 1. Streaming local TXT / EPUB upload
 * 2. Universal book source import & management (Legado JSON / subscription URL / OPDS / WebDAV)
 * 3. Phone-assisted online book search (by title / author) & 1-tap push to watch bookshelf
 */
class WifiAssistantServer(
    port: Int,
    private val delegate: WifiTransferDelegate
) : NanoHTTPD(port) {

    private val gson = Gson()

    companion object {
        const val DEFAULT_PORT = 8088
        const val MAX_UPLOAD_BYTES = 120L * 1024L * 1024L
        private const val MAX_JSON_BODY_BYTES = 4 * 1024 * 1024
        private const val IO_BUFFER_SIZE = 32 * 1024
        private val SUPPORTED_EXTS = setOf("txt", "epub", "pdf")

        fun sanitizeFilename(rawName: String?): String {
            val baseName = rawName.orEmpty().substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = baseName.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_").trim()
            return cleaned.ifBlank { "book_${System.currentTimeMillis()}.txt" }
        }

        fun escapeJson(value: String): String {
            val sb = StringBuilder(value.length + 8)
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            return sb.toString()
        }
    }

    private val _receivedBooks = MutableStateFlow<List<ReceivedBookRecord>>(emptyList())
    val receivedBooks: StateFlow<List<ReceivedBookRecord>> = _receivedBooks.asStateFlow()

    private val _pendingStagedBooks = MutableStateFlow<List<PendingStagedBook>>(emptyList())
    val pendingStagedBooks: StateFlow<List<PendingStagedBook>> = _pendingStagedBooks.asStateFlow()

    private val stagedDir: File
        get() = File(delegate.targetBooksDir, ".staged").apply { mkdirs() }

    private fun refreshStagedList() {
        val list = stagedDir.listFiles().orEmpty()
            .filter { it.isFile && (it.extension.equals("txt", true) || it.extension.equals("epub", true)) }
            .sortedByDescending { it.lastModified() }
            .map { f ->
                PendingStagedBook(
                    fileName = f.name,
                    displayTitle = f.nameWithoutExtension,
                    format = f.extension.uppercase(),
                    sizeBytes = f.length(),
                    stagedAtMs = f.lastModified()
                )
            }
        _pendingStagedBooks.value = list
    }

    /**
     * Resolves a staged TXT/EPUB book: either moves & auto-splits into the Bookshelf,
     * or permanently deletes the staged file when user declines.
     */
    fun decideStagedBookSync(fileName: String, addToShelf: Boolean): BookEntity? {
        val safeName = sanitizeFilename(fileName)
        val stagedFile = File(stagedDir, safeName)
        if (!stagedFile.exists() || !stagedFile.isFile) {
            refreshStagedList()
            return null
        }
        if (!addToShelf) {
            stagedFile.delete()
            refreshStagedList()
            _lastStatus.value = "已放弃并删除：$safeName"
            return null
        }
        val destFile = File(delegate.targetBooksDir.apply { mkdirs() }, safeName)
        if (destFile.exists()) destFile.delete()
        if (!stagedFile.renameTo(destFile)) {
            stagedFile.copyTo(destFile, overwrite = true)
            stagedFile.delete()
        }
        _lastStatus.value = "正在智能分章入架：$safeName..."
        val book = delegate.importUploadedFileSync(destFile)
        recordReceivedBook(book)
        refreshStagedList()
        return book
    }

    private val _lastStatus = MutableStateFlow("等待手机扫码连接...")
    val lastStatus: StateFlow<String> = _lastStatus.asStateFlow()

    private val _clientConnection = MutableStateFlow<ClientConnectionInfo?>(null)
    val clientConnection: StateFlow<ClientConnectionInfo?> = _clientConnection.asStateFlow()

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method
        val remoteIp = normalizeRemoteIp(session.remoteIpAddress)
        val netInfo = delegate.getNetworkInfo()
        val sameSubnet = if (remoteIp == "127.0.0.1") {
            true
        } else {
            LanAddressResolver.isSameSubnet(netInfo.ipAddress, remoteIp, netInfo.prefixLength)
        }
        if (remoteIp.isNotBlank()) {
            _clientConnection.value = ClientConnectionInfo(
                clientIp = remoteIp,
                sameSubnet = sameSubnet
            )
            if (!sameSubnet && _lastStatus.value == "等待手机扫码连接...") {
                _lastStatus.value = "跨网段访问：手机 $remoteIp 不在 ${netInfo.subnetHint}"
            } else if (sameSubnet && _lastStatus.value == "等待手机扫码连接...") {
                _lastStatus.value = "手机已连接（$remoteIp）"
            }
        }

        return try {
            when {
                method == Method.GET && (uri == "/" || uri == "/index.html") -> {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        "text/html; charset=utf-8",
                        delegate.loadWebAssetHtml()
                    )
                }

                method == Method.GET && uri == "/api/ping" -> {
                    val watchIp = netInfo.ipAddress.orEmpty()
                    val subnetHint = netInfo.subnetHint
                    val warning = if (!sameSubnet && watchIp.isNotBlank()) {
                        "手机($remoteIp)与手表($watchIp)不在同一网段($subnetHint)，建议切到同一 Wi-Fi 以免传输中断"
                    } else {
                        ""
                    }
                    jsonOk(
                        """{"ok":true,"app":"WatchReader","watchIp":"${escapeJson(watchIp)}",""" +
                            """"subnetHint":"${escapeJson(subnetHint)}","clientIp":"${escapeJson(remoteIp)}",""" +
                            """"sameSubnet":$sameSubnet,"warning":"${escapeJson(warning)}"}"""
                    )
                }

                // Local books & staged folder-scan endpoints
                method == Method.GET && uri == "/api/books" -> handleListBooks()
                method == Method.POST && uri == "/api/upload" -> handleRawUpload(session)
                method == Method.DELETE && uri == "/api/books" -> handleDeleteBook(session)
                method == Method.GET && uri == "/api/staged" -> handleListStaged()
                method == Method.POST && uri == "/api/staged/decide" -> handleDecideStaged(session)

                // Phase 3 & v2.0.0: Book sources endpoints
                method == Method.GET && uri == "/api/sources" -> handleListSources()
                method == Method.POST && uri == "/api/sources/import-legado" -> handleImportLegado(session)
                method == Method.POST && uri == "/api/sources/add-opds" -> handleAddOpds(session)
                method == Method.POST && uri == "/api/sources/add-webdav" -> handleAddWebDav(session)
                method == Method.POST && uri == "/api/sources/add-legado-web" -> handleAddLegadoWeb(session)
                method == Method.POST && uri == "/api/sources/add-website" -> handleAddWebsite(session)
                method == Method.POST && uri == "/api/sources/toggle" -> handleToggleSource(session)
                method == Method.POST && uri == "/api/sources/login-cookie" -> handleSaveSourceLoginCookie(session)
                method == Method.DELETE && uri == "/api/sources" -> handleDeleteSource(session)

                // Phase 3: Phone-assisted online search & push
                method == Method.GET && uri == "/api/search" -> handleOnlineSearch(session)
                method == Method.POST && uri == "/api/push-book" -> handlePushOnlineBook(session)

                // Built-in Web Grabber endpoints
                method == Method.POST && uri == "/api/web/analyze" -> handleAnalyzeWebPage(session)
                method == Method.POST && uri == "/api/web/download" -> handleDownloadWebBook(session)

                // User-managed custom link memo endpoints
                method == Method.GET && uri == "/api/memos" -> handleListMemos()
                method == Method.POST && uri == "/api/memos" -> handleAddMemo(session)
                method == Method.POST && uri == "/api/memos/parse" -> handleParsePhoneMemo(session)
                method == Method.POST && uri == "/api/memos/import-batch" -> handleImportMemosBatch(session)
                method == Method.DELETE && uri == "/api/memos" -> handleDeleteMemo(session)

                // Watch autonomous update manifest URL configuration
                method == Method.GET && uri == "/api/update-config" -> handleGetUpdateConfig()
                method == Method.POST && uri == "/api/update-config" -> handleSetUpdateConfig(session)

                else -> jsonError(Response.Status.NOT_FOUND, "未找到接口: $uri")
            }
        } catch (e: Exception) {
            _lastStatus.value = "请求出错：${e.message ?: "未知错误"}"
            jsonError(Response.Status.INTERNAL_ERROR, e.message ?: "服务器内部错误")
        }
    }

    private fun handleListBooks(): Response {
        val books = delegate.listBooksSync()
        val itemsJson = books.joinToString(separator = ",") { b ->
            """{"id":${b.id},"title":"${escapeJson(b.title)}","author":"${escapeJson(b.author)}",""" +
                """"format":"${escapeJson(b.format)}","origin":"${escapeJson(b.origin)}",""" +
                """"totalChapters":${b.totalChapters},"progressPercent":${b.progressPercent},""" +
                """"fileSizeBytes":${b.fileSizeBytes}}"""
        }
        return jsonOk("""{"ok":true,"books":[$itemsJson]}""")
    }

    private fun handleRawUpload(session: IHTTPSession): Response {
        val queryName = session.parameters["name"]?.firstOrNull()
        val headerName = session.headers["x-file-name"]?.let {
            runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrDefault(it)
        }
        val safeName = sanitizeFilename(queryName ?: headerName)
        val ext = safeName.substringAfterLast('.', "").lowercase()
        if (ext !in SUPPORTED_EXTS) {
            return jsonError(Response.Status.BAD_REQUEST, "仅支持上传 .txt / .epub / .pdf 文件")
        }
        val mode = session.parameters["mode"]?.firstOrNull()?.lowercase().orEmpty()
        val isStageMode = mode == "stage"
        val pdfTargetStr = session.parameters["pdfTarget"]?.firstOrNull()?.lowercase().orEmpty()
        val pdfTarget = if (pdfTargetStr == "epub") {
            com.watchreader.engine.local.PdfBookConverter.TargetFormat.EPUB
        } else {
            com.watchreader.engine.local.PdfBookConverter.TargetFormat.TXT
        }

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength <= 0L) {
            return jsonError(Response.Status.BAD_REQUEST, "文件内容为空或缺少 Content-Length")
        }
        if (contentLength > MAX_UPLOAD_BYTES) {
            return jsonError(Response.Status.BAD_REQUEST, "单个文件不能超过 120 MB")
        }

        _lastStatus.value = "正在接收：$safeName..."

        val booksDir = delegate.targetBooksDir.apply { mkdirs() }
        val tempFile = File(booksDir, ".uploading_${System.currentTimeMillis()}_$safeName")

        try {
            val input = session.inputStream
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var remaining = contentLength

            FileOutputStream(tempFile).use { output ->
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }

            if (remaining > 0L) {
                tempFile.delete()
                _lastStatus.value = "传输中断：$safeName"
                return jsonError(Response.Status.BAD_REQUEST, "文件上传未完成，请重试")
            }

            val destDir = if (isStageMode) stagedDir else booksDir
            val finalFile: File = if (ext == "pdf") {
                _lastStatus.value = "正在转换 PDF → ${pdfTarget.ext.uppercase()}..."
                val converted = com.watchreader.engine.local.PdfBookConverter.convertPdfFile(
                    pdfFile = tempFile,
                    outputDir = destDir,
                    targetFormat = pdfTarget,
                    customBaseName = safeName.substringBeforeLast('.')
                )
                tempFile.delete()
                converted.outputFile
            } else {
                val target = File(destDir, safeName)
                if (target.exists()) target.delete()
                if (!tempFile.renameTo(target)) {
                    tempFile.copyTo(target, overwrite = true)
                    tempFile.delete()
                }
                target
            }

            if (isStageMode) {
                refreshStagedList()
                _lastStatus.value = "待确认入架：${finalFile.name}"
                return jsonOk(
                    """{"ok":true,"staged":true,"file":{"fileName":"${escapeJson(finalFile.name)}",""" +
                        """"displayTitle":"${escapeJson(finalFile.nameWithoutExtension)}",""" +
                        """"format":"${escapeJson(finalFile.extension.uppercase())}","sizeBytes":${finalFile.length()}}}"""
                )
            }

            _lastStatus.value = "正在智能分章解析：${finalFile.name}..."
            val book = delegate.importUploadedFileSync(finalFile)
            recordReceivedBook(book)
            return jsonOk(
                """{"ok":true,"staged":false,"book":{"id":${book.id},"title":"${escapeJson(book.title)}",""" +
                    """"format":"${escapeJson(book.format)}","totalChapters":${book.totalChapters}}}"""
            )
        } catch (e: Exception) {
            tempFile.delete()
            _lastStatus.value = "导入失败：${e.message ?: safeName}"
            return jsonError(Response.Status.INTERNAL_ERROR, "处理失败：${e.message ?: "文件损坏"}")
        }
    }

    private fun handleListStaged(): Response {
        refreshStagedList()
        val itemsJson = _pendingStagedBooks.value.joinToString(",") { s ->
            """{"fileName":"${escapeJson(s.fileName)}","displayTitle":"${escapeJson(s.displayTitle)}",""" +
                """"format":"${escapeJson(s.format)}","sizeBytes":${s.sizeBytes}}"""
        }
        return jsonOk("""{"ok":true,"staged":[$itemsJson]}""")
    }

    private fun handleDecideStaged(session: IHTTPSession): Response {
        val obj = JsonParser.parseString(readRequestBodyText(session)).asJsonObject
        val fileName = obj.optStr("fileName")
        val action = obj.optStr("action").lowercase()
        if (fileName.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "缺少文件名")
        }
        return if (action == "add") {
            val book = decideStagedBookSync(fileName, addToShelf = true)
                ?: return jsonError(Response.Status.NOT_FOUND, "待确认文件不存在")
            jsonOk(
                """{"ok":true,"action":"add","book":{"id":${book.id},"title":"${escapeJson(book.title)}",""" +
                    """"format":"${escapeJson(book.format)}","totalChapters":${book.totalChapters}}}"""
            )
        } else {
            decideStagedBookSync(fileName, addToShelf = false)
            jsonOk("""{"ok":true,"action":"delete"}""")
        }
    }

    private fun handleAddWebsite(session: IHTTPSession): Response {
        val obj = JsonParser.parseString(readRequestBodyText(session)).asJsonObject
        val name = obj.optStr("name")
        val url = obj.optStr("siteUrl").ifBlank { obj.optStr("url") }
        val tpl = obj.optStr("searchUrlTemplate")
        val msg = delegate.addCustomWebsiteSync(name, url, tpl)
        _lastStatus.value = msg
        return jsonOk("""{"ok":true,"message":"${escapeJson(msg)}"}""")
    }

    private fun handleDeleteBook(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "缺少书籍 ID")
        val deleted = delegate.deleteBookSync(id)
        return if (deleted) {
            _receivedBooks.update { list -> list.filterNot { it.bookId == id } }
            jsonOk("""{"ok":true}""")
        } else {
            jsonError(Response.Status.NOT_FOUND, "书籍不存在")
        }
    }

    private fun handleListSources(): Response {
        val sources = delegate.listSourcesSync()
        val itemsJson = sources.joinToString(",") { s ->
            val loggedIn = delegate.isSourceLoggedInSync(s.id)
            """{"id":${s.id},"name":"${escapeJson(s.name)}","type":"${escapeJson(s.type)}",""" +
                """"baseUrl":"${escapeJson(s.baseUrl)}","enabled":${s.enabled},""" +
                """"loggedIn":$loggedIn,"hasUnsupportedJs":${s.hasUnsupportedJs}}"""
        }
        return jsonOk("""{"ok":true,"sources":[$itemsJson]}""")
    }

    private fun handleSaveSourceLoginCookie(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "请求体必须是有效 JSON")
        val sourceId = obj.get("sourceId")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        if (sourceId <= 0L) {
            return jsonError(Response.Status.BAD_REQUEST, "缺少有效书源 ID")
        }
        val cookie = obj.optStr("cookie")
        val authorization = obj.optStr("authorization")
        val urlOrDomain = obj.optStr("url")
        if (cookie.isBlank() && authorization.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "Cookie 与 Authorization 不能同时为空")
        }
        val msg = delegate.saveSourceLoginSync(sourceId, urlOrDomain, cookie, authorization)
        _lastStatus.value = msg
        return jsonOk("""{"ok":true,"message":"${escapeJson(msg)}"}""")
    }

    private fun handleImportLegado(session: IHTTPSession): Response {
        val bodyText = readRequestBodyText(session)
        if (bodyText.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "书源内容为空")
        }
        val trimmed = bodyText.trim()
        val report = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            _lastStatus.value = "正在拉取订阅书源..."
            delegate.importLegadoUrlSync(trimmed)
        } else {
            val maybeObj = runCatching { JsonParser.parseString(trimmed) }.getOrNull()
            if (maybeObj != null && maybeObj.isJsonObject && maybeObj.asJsonObject.has("subscriptionUrl")) {
                val subUrl = maybeObj.asJsonObject.get("subscriptionUrl").asString
                _lastStatus.value = "正在拉取订阅书源..."
                delegate.importLegadoUrlSync(subUrl)
            } else {
                _lastStatus.value = "正在导入 Legado 书源..."
                delegate.importLegadoJsonSync(trimmed)
            }
        }
        _lastStatus.value = "已导入 ${report.importedCount} 个书源"
        return jsonOk(
            """{"ok":true,"importedCount":${report.importedCount},""" +
                """"jsWarningCount":${report.jsWarningCount},"skippedCount":${report.skippedCount}}"""
        )
    }

    private fun handleAddOpds(session: IHTTPSession): Response {
        val obj = JsonParser.parseString(readRequestBodyText(session)).asJsonObject
        val name = obj.optStr("name")
        val url = obj.optStr("catalogUrl")
        val template = obj.optStr("searchUrlTemplate")
        val user = obj.optStr("username")
        val pass = obj.optStr("password")
        val id = delegate.addOpdsSourceSync(name, url, template, user, pass)
        _lastStatus.value = "已添加 OPDS 书库：${name.ifBlank { url }}"
        return jsonOk("""{"ok":true,"id":$id}""")
    }

    private fun handleAddWebDav(session: IHTTPSession): Response {
        val obj = JsonParser.parseString(readRequestBodyText(session)).asJsonObject
        val name = obj.optStr("name")
        val url = obj.optStr("serverUrl")
        val user = obj.optStr("username")
        val pass = obj.optStr("password")
        val id = delegate.addWebDavSourceSync(name, url, user, pass)
        _lastStatus.value = "已添加 WebDAV 网盘：${name.ifBlank { url }}"
        return jsonOk("""{"ok":true,"id":$id}""")
    }

    private fun handleAddLegadoWeb(session: IHTTPSession): Response {
        val obj = JsonParser.parseString(readRequestBodyText(session)).asJsonObject
        val name = obj.optStr("name")
        val url = obj.optStr("serverUrl")
        val token = obj.optStr("accessToken")
        val id = delegate.addLegadoWebSourceSync(name, url, token)
        _lastStatus.value = "已添加 Legado Web 服务：${name.ifBlank { url }}"
        return jsonOk("""{"ok":true,"id":$id}""")
    }

    private fun handleToggleSource(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "缺少书源 ID")
        val enabled = session.parameters["enabled"]?.firstOrNull()?.toBooleanStrictOrNull() ?: true
        delegate.toggleSourceSync(id, enabled)
        return jsonOk("""{"ok":true}""")
    }

    private fun handleDeleteSource(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "缺少书源 ID")
        delegate.deleteSourceSync(id)
        return jsonOk("""{"ok":true}""")
    }

    private fun handleOnlineSearch(session: IHTTPSession): Response {
        val keyword = session.parameters["q"]?.firstOrNull().orEmpty().trim()
        if (keyword.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "请输入作品名或作者名")
        }
        val modeName = session.parameters["mode"]?.firstOrNull().orEmpty().uppercase()
        val mode = runCatching { SearchFilterMode.valueOf(modeName) }.getOrDefault(SearchFilterMode.ALL)
        _lastStatus.value = "手机代搜：$keyword..."
        val results = delegate.searchOnlineSync(keyword, mode)
        _lastStatus.value = "代搜完成：找到 ${results.size} 本"
        return jsonOk("""{"ok":true,"results":${gson.toJson(results)}}""")
    }

    private fun handlePushOnlineBook(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val item = gson.fromJson(body, OnlineBookResult::class.java)
            ?: return jsonError(Response.Status.BAD_REQUEST, "无效书籍参数")
        _lastStatus.value = "正在拉取入架：${item.title}..."
        val book = delegate.pushOnlineBookSync(item)
        recordReceivedBook(book)
        return jsonOk(
            """{"ok":true,"book":{"id":${book.id},"title":"${escapeJson(book.title)}",""" +
                """"format":"${escapeJson(book.format)}","totalChapters":${book.totalChapters}}}"""
        )
    }

    private fun handleAnalyzeWebPage(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "JSON 格式无效")
        val url = obj.optStr("url")
        if (url.isBlank()) return jsonError(Response.Status.BAD_REQUEST, "请粘贴网页网址")
        _lastStatus.value = "正在分析网页..."
        val analysis = delegate.analyzeWebPageSync(url)
        _lastStatus.value = if (analysis.isAccessBlocked) {
            "网页受限：${analysis.blockReason}"
        } else {
            "已识别《${analysis.title}》（目录 ${analysis.detectedChapters.size} 章）"
        }
        val previewChapters = analysis.detectedChapters.take(8).map { it.title }
        return jsonOk(
            """{"ok":true,"title":"${escapeJson(analysis.title)}","summary":"${escapeJson(analysis.summary)}",""" +
                """"pageUrl":"${escapeJson(analysis.pageUrl)}","singlePageCharCount":${analysis.singlePageCharCount},""" +
                """"inlineChapterCount":${analysis.inlineChapterCount},"chapterCount":${analysis.detectedChapters.size},""" +
                """"previewChapters":${gson.toJson(previewChapters)},"isAccessBlocked":${analysis.isAccessBlocked},""" +
                """"blockReason":"${escapeJson(analysis.blockReason)}"}"""
        )
    }

    private fun handleDownloadWebBook(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "JSON 格式无效")
        val url = obj.optStr("url")
        if (url.isBlank()) return jsonError(Response.Status.BAD_REQUEST, "请粘贴网页网址")
        val mode = obj.optStr("mode").ifBlank { "auto" }
        val maxChapters = obj.get("maxChapters")?.takeIf { it.isJsonPrimitive }?.asInt ?: 50
        val customTitle = obj.optStr("title")
        _lastStatus.value = "正在抓取网页并分章整理..."
        val book = delegate.downloadWebBookSync(url, mode, maxChapters, customTitle)
        recordReceivedBook(book)
        return jsonOk(
            """{"ok":true,"book":{"id":${book.id},"title":"${escapeJson(book.title)}",""" +
                """"format":"${escapeJson(book.format)}","totalChapters":${book.totalChapters}}}"""
        )
    }

    private fun handleListMemos(): Response {
        val memos = delegate.listLinkMemosSync()
        val jsonItems = memos.joinToString(",") { m ->
            """{"id":"${escapeJson(m.id)}","title":"${escapeJson(m.title)}",""" +
                """"url":"${escapeJson(m.url)}","note":"${escapeJson(m.note)}","createdAt":${m.createdAt}}"""
        }
        return jsonOk("""{"ok":true,"memos":[$jsonItems]}""")
    }

    private fun handleAddMemo(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "请求格式错误")
        val title = obj.optStr("title")
        val url = obj.optStr("url")
        val note = obj.optStr("note")
        if (url.isBlank()) return jsonError(Response.Status.BAD_REQUEST, "请输入网址链接")
        val saved = delegate.addLinkMemoSync(title, url, note)
        _lastStatus.value = "已保存链接备忘：${saved.title}"
        return jsonOk(
            """{"ok":true,"memo":{"id":"${escapeJson(saved.id)}","title":"${escapeJson(saved.title)}",""" +
                """"url":"${escapeJson(saved.url)}","note":"${escapeJson(saved.note)}","createdAt":${saved.createdAt}}}"""
        )
    }

    private fun handleDeleteMemo(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()?.trim().orEmpty()
        if (id.isBlank()) return jsonError(Response.Status.BAD_REQUEST, "缺少备忘 ID")
        delegate.deleteLinkMemoSync(id)
        _lastStatus.value = "已删除链接备忘"
        return jsonOk("""{"ok":true}""")
    }

    private fun handleParsePhoneMemo(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "请求格式错误")
        val content = obj.get("content")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val fileName = obj.optStr("fileName")
        val parsed = PhoneMemoImporter.parse(content, fileName)
        val itemsJson = parsed.items.joinToString(",") { item ->
            """{"title":"${escapeJson(item.title)}","url":"${escapeJson(item.url)}",""" +
                """"note":"${escapeJson(item.note)}","sourceHint":"${escapeJson(item.sourceHint)}"}"""
        }
        val unparsedJson = parsed.unparsedBlocks.joinToString(",") { "\"${escapeJson(it)}\"" }
        val warningsJson = parsed.warnings.joinToString(",") { "\"${escapeJson(it)}\"" }
        val errJson = parsed.errorMessage?.let { "\"${escapeJson(it)}\"" } ?: "null"
        return jsonOk(
            """{"ok":${parsed.ok},"detectedFormat":"${escapeJson(parsed.detectedFormat)}",""" +
                """"items":[$itemsJson],"unparsedBlocks":[$unparsedJson],""" +
                """"warnings":[$warningsJson],"error":$errJson}"""
        )
    }

    private fun handleImportMemosBatch(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "请求格式错误")
        val arr = obj.getAsJsonArray("items")
            ?: return jsonError(Response.Status.BAD_REQUEST, "缺少要导入的备忘条目列表")
        val drafts = mutableListOf<ParsedMemoDraft>()
        for (el in arr) {
            val itemObj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val url = itemObj.optStr("url")
            if (url.isBlank()) continue
            drafts.add(
                ParsedMemoDraft(
                    title = itemObj.optStr("title"),
                    url = url,
                    note = itemObj.optStr("note")
                )
            )
        }
        if (drafts.isEmpty()) {
            return jsonError(Response.Status.BAD_REQUEST, "请至少勾选一条包含有效网址的备忘")
        }
        val imported = delegate.importLinkMemosBatchSync(drafts)
        val skipped = (drafts.size - imported).coerceAtLeast(0)
        _lastStatus.value = "已从备忘录导入 $imported 条链接备忘"
        return jsonOk("""{"ok":true,"imported":$imported,"skipped":$skipped}""")
    }

    private fun handleGetUpdateConfig(): Response {
        val url = delegate.getUpdateManifestUrlSync()
        val wvUrl = delegate.getWebViewDownloadUrlSync()
        return jsonOk(
            """{"ok":true,"manifestUrl":"${escapeJson(url)}","webviewDownloadUrl":"${escapeJson(wvUrl)}"}"""
        )
    }

    private fun handleSetUpdateConfig(session: IHTTPSession): Response {
        val body = readRequestBodyText(session)
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return jsonError(Response.Status.BAD_REQUEST, "请求格式错误")
        if (obj.has("manifestUrl")) {
            val url = obj.optStr("manifestUrl")
            if (url.isNotBlank() && !(url.startsWith("http://", true) || url.startsWith("https://", true))) {
                return jsonError(Response.Status.BAD_REQUEST, "更新清单地址必须以 http:// 或 https:// 开头")
            }
            delegate.setUpdateManifestUrlSync(url)
        }
        if (obj.has("webviewDownloadUrl")) {
            val wvUrl = obj.optStr("webviewDownloadUrl")
            if (wvUrl.isNotBlank() && !(wvUrl.startsWith("http://", true) || wvUrl.startsWith("https://", true))) {
                return jsonError(Response.Status.BAD_REQUEST, "WebView 镜像地址必须以 http:// 或 https:// 开头")
            }
            delegate.setWebViewDownloadUrlSync(wvUrl)
        }
        val finalManifest = delegate.getUpdateManifestUrlSync()
        val finalWv = delegate.getWebViewDownloadUrlSync()
        _lastStatus.value = "已更新手表更新源与 WebView 镜像配置"
        return jsonOk(
            """{"ok":true,"manifestUrl":"${escapeJson(finalManifest)}","webviewDownloadUrl":"${escapeJson(finalWv)}"}"""
        )
    }

    private fun recordReceivedBook(book: BookEntity) {
        val record = ReceivedBookRecord(
            bookId = book.id,
            title = book.title,
            format = book.format,
            chapters = book.totalChapters,
            sizeBytes = book.fileSizeBytes
        )
        _receivedBooks.update { list ->
            listOf(record) + list.filterNot { it.bookId == record.bookId }
        }
        _lastStatus.value = "已入架：${book.title}（${book.totalChapters}章）"
    }

    private fun readRequestBodyText(session: IHTTPSession): String {
        val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength <= 0) return ""
        if (contentLength > MAX_JSON_BODY_BYTES) {
            throw IllegalArgumentException("请求体过大（上限 4 MB）")
        }
        val bytes = ByteArray(contentLength)
        var offset = 0
        val input = session.inputStream
        while (offset < contentLength) {
            val read = input.read(bytes, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }
        return String(bytes, 0, offset, StandardCharsets.UTF_8)
    }

    private fun com.google.gson.JsonObject.optStr(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }

    private fun normalizeRemoteIp(raw: String?): String {
        return raw.orEmpty().trim().removePrefix("::ffff:")
    }

    private fun jsonOk(json: String): Response {
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)
    }

    private fun jsonError(status: Response.Status, message: String): Response {
        return newFixedLengthResponse(
            status,
            "application/json; charset=utf-8",
            """{"ok":false,"error":"${escapeJson(message)}"}"""
        )
    }
}
