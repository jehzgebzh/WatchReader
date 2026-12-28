package com.watchreader.engine.web

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Download classifier and filename resolver for the built-in Book Browser.
 * Unrestricted mode (v2.3.3): allows downloading all file formats (TXT, EPUB, ZIP, JSON, PDF, APK, etc.)
 * while classifying books and source archives for 1-tap import and sanitizing filenames safely.
 */
object BrowserDownloadPolicy {

    enum class DownloadCategory {
        BOOK,
        SOURCE_ARCHIVE,
        OTHER
    }

    data class DownloadDecision(
        val allowed: Boolean,
        val extension: String,
        val suggestedFileName: String,
        val rejectReason: String = "",
        val category: DownloadCategory = DownloadCategory.OTHER
    )

    private val BOOK_EXTENSIONS = setOf("txt", "epub")
    private val SOURCE_ARCHIVE_EXTENSIONS = setOf("zip", "json")
    private val DIRECT_DOWNLOAD_EXTENSIONS = setOf(
        "txt", "epub", "zip", "json", "pdf", "apk", "rar", "7z",
        "mobi", "azw", "azw3", "fb2", "doc", "docx", "mp3", "m4a", "mp4"
    )

    /**
     * Evaluates a WebView download event (`setDownloadListener`).
     * All formats are allowed; resolves clean filename, extension, and import category.
     */
    fun evaluateDownload(
        url: String,
        contentDisposition: String? = null,
        mimeType: String? = null
    ): DownloadDecision {
        val rawName = extractFileName(url, contentDisposition)
        val extFromName = rawName.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) }
            .orEmpty()
        val lowerMime = mimeType.orEmpty().substringBefore(';').trim().lowercase()

        val resolvedExt = when {
            extFromName.isNotBlank() -> extFromName
            lowerMime == "application/epub+zip" -> "epub"
            lowerMime == "text/plain" -> "txt"
            lowerMime == "application/zip" || lowerMime == "application/x-zip-compressed" -> "zip"
            lowerMime == "application/json" || lowerMime == "text/json" -> "json"
            lowerMime == "application/pdf" -> "pdf"
            lowerMime == "application/vnd.android.package-archive" -> "apk"
            else -> ""
        }

        val cleanBase = rawName
            .let { if (extFromName.isNotBlank()) it.substringBeforeLast('.') else it }
            .replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .trim()
            .take(56)
            .ifBlank { "download_${System.currentTimeMillis()}" }

        val suggested = if (resolvedExt.isNotBlank()) "$cleanBase.$resolvedExt" else cleanBase
        val category = when (resolvedExt) {
            in BOOK_EXTENSIONS -> DownloadCategory.BOOK
            in SOURCE_ARCHIVE_EXTENSIONS -> DownloadCategory.SOURCE_ARCHIVE
            else -> DownloadCategory.OTHER
        }

        return DownloadDecision(
            allowed = true,
            extension = resolvedExt,
            suggestedFileName = suggested,
            rejectReason = "",
            category = category
        )
    }

    /**
     * Download restrictions are lifted in v2.3.3 — always returns null (never blocks URLs).
     */
    fun detectBlockedDirectFileUrl(url: String): String? = null

    fun isDirectAllowedBookUrl(url: String): Boolean {
        val ext = extractDirectUrlExtension(url)
        return ext in BOOK_EXTENSIONS
    }

    fun isDirectDownloadFileUrl(url: String): Boolean {
        val ext = extractDirectUrlExtension(url)
        return ext in DIRECT_DOWNLOAD_EXTENSIONS
    }

    private fun extractDirectUrlExtension(url: String): String {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val lastSeg = cleanPath.substringAfterLast('/', "")
        val dotIdx = lastSeg.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx >= lastSeg.lastIndex) return ""
        return lastSeg.substring(dotIdx + 1).lowercase()
    }

    private fun extractFileName(url: String, contentDisposition: String?): String {
        if (!contentDisposition.isNullOrBlank()) {
            val utf8Match = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (utf8Match != null) {
                val decoded = runCatching {
                    URLDecoder.decode(utf8Match.groupValues[1].trim(), StandardCharsets.UTF_8.name())
                }.getOrDefault(utf8Match.groupValues[1].trim())
                if (decoded.isNotBlank()) return decoded
            }
            val plainMatch = Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (plainMatch != null) {
                val name = plainMatch.groupValues[1].trim()
                if (name.isNotBlank()) return name
            }
        }
        val pathSeg = url.substringBefore('?').substringBefore('#').substringAfterLast('/', "")
        return runCatching { URLDecoder.decode(pathSeg, StandardCharsets.UTF_8.name()) }
            .getOrDefault(pathSeg)
            .trim()
    }
}
