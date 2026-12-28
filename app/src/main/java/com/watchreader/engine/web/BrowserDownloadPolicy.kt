package com.watchreader.engine.web

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Strict download policy for WatchReader built-in Book Browser (v2.0.0 #13):
 * Allows ONLY .txt and .epub files; immediately rejects every other downloadable file format.
 */
object BrowserDownloadPolicy {

    data class DownloadDecision(
        val allowed: Boolean,
        val extension: String,
        val suggestedFileName: String,
        val rejectReason: String = ""
    )

    private val ALLOWED_EXTENSIONS = setOf("txt", "epub")

    private val BLOCKED_LINK_EXTENSIONS = setOf(
        "apk", "xapk", "apks", "zip", "rar", "7z", "tar", "gz", "bz2",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "mobi", "azw", "azw3", "fb2", "djvu",
        "exe", "msi", "dmg", "pkg", "deb", "rpm", "iso", "img", "bin", "sh", "bat",
        "mp3", "mp4", "mkv", "avi", "mov", "flac", "wav", "m4a", "ogg",
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "ico", "ttf", "otf", "woff", "woff2"
    )

    /**
     * Evaluates a WebView download event (`setDownloadListener`).
     * ONLY allows verified .txt or .epub downloads; rejects everything else.
     */
    fun evaluateDownload(
        url: String,
        contentDisposition: String? = null,
        mimeType: String? = null
    ): DownloadDecision {
        val rawName = extractFileName(url, contentDisposition)
        val extFromName = rawName.substringAfterLast('.', "").lowercase()
        val lowerMime = mimeType.orEmpty().substringBefore(';').trim().lowercase()

        val resolvedExt = when {
            extFromName in ALLOWED_EXTENSIONS -> extFromName
            extFromName.isNotBlank() -> extFromName
            lowerMime == "application/epub+zip" -> "epub"
            lowerMime == "text/plain" -> "txt"
            else -> ""
        }

        if (resolvedExt in ALLOWED_EXTENSIONS) {
            val cleanBase = rawName
                .substringBeforeLast('.', rawName)
                .replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
                .trim()
                .take(48)
                .ifBlank { "browser_book_${System.currentTimeMillis()}" }
            return DownloadDecision(
                allowed = true,
                extension = resolvedExt,
                suggestedFileName = "$cleanBase.$resolvedExt"
            )
        }

        val label = if (resolvedExt.isNotBlank()) ".$resolvedExt" else lowerMime.ifBlank { "未知格式" }
        return DownloadDecision(
            allowed = false,
            extension = resolvedExt,
            suggestedFileName = rawName,
            rejectReason = "已拒绝下载：仅允许 TXT / EPUB 格式（已拦截 $label）"
        )
    }

    /**
     * Checks whether a clicked navigation URL points directly to a downloadable non-TXT/EPUB file
     * so we can intercept and reject it before WebView even tries to trigger a download.
     */
    fun detectBlockedDirectFileUrl(url: String): String? {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val lastSeg = cleanPath.substringAfterLast('/', "")
        val dotIdx = lastSeg.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx >= lastSeg.lastIndex) return null
        val ext = lastSeg.substring(dotIdx + 1).lowercase()
        if (ext in BLOCKED_LINK_EXTENSIONS) {
            return "已拒绝下载：仅允许 TXT / EPUB 格式（已拦截 .$ext）"
        }
        return null
    }

    fun isDirectAllowedBookUrl(url: String): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val lastSeg = cleanPath.substringAfterLast('/', "")
        val ext = lastSeg.substringAfterLast('.', "").lowercase()
        return ext in ALLOWED_EXTENSIONS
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
