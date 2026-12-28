package com.watchreader.engine.local

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Lightweight, zero-WebView EPUB 2 & EPUB 3 parser tailored for smartwatches.
 * - Reads META-INF/container.xml -> OPF metadata, manifest & spine reading order.
 * - Extracts human-readable titles from EPUB 3 nav.xhtml or EPUB 2 toc.ncx.
 * - Loads only the requested chapter XHTML on demand and extracts clean paragraphs.
 */
class EpubBookParser : LocalBookParser {

    override fun canHandle(file: File): Boolean {
        return file.extension.equals("epub", ignoreCase = true)
    }

    override fun parseMetadata(file: File): ParsedBookMeta {
        ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip)
                ?: throw IllegalArgumentException("无法找到 EPUB 的 OPF 目录文件")
            val opfBaseDir = parentDir(opfPath)
            val opfXml = readEntryText(zip, opfPath)
                ?: throw IllegalArgumentException("无法读取 OPF 文件: $opfPath")
            val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())

            val title = opfDoc.select("metadata > dc|title, metadata > title").firstOrNull()?.text()
                ?.takeIf { it.isNotBlank() }
                ?: file.nameWithoutExtension.ifBlank { "未命名 EPUB" }

            val author = opfDoc.select("metadata > dc|creator, metadata > creator").firstOrNull()?.text()
                ?.takeIf { it.isNotBlank() }
                ?: "未知作者"

            // Build manifest id -> (resolvedPath, mediaType, properties)
            data class ManifestItem(val path: String, val mediaType: String, val properties: String)

            val manifest = mutableMapOf<String, ManifestItem>()
            var navPath: String? = null
            var ncxPath: String? = null

            for (item in opfDoc.select("manifest > item")) {
                val id = item.attr("id")
                val href = item.attr("href")
                if (id.isBlank() || href.isBlank()) continue
                val resolved = resolveZipPath(opfBaseDir, href)
                val mediaType = item.attr("media-type")
                val properties = item.attr("properties")
                manifest[id] = ManifestItem(resolved, mediaType, properties)

                if (properties.split(" ").any { it == "nav" }) {
                    navPath = resolved
                }
                if (mediaType.equals("application/x-dtbncx+xml", ignoreCase = true)) {
                    ncxPath = resolved
                }
            }

            val spineEl = opfDoc.selectFirst("spine")
            val tocId = spineEl?.attr("toc").orEmpty()
            if (ncxPath == null && tocId.isNotBlank()) {
                ncxPath = manifest[tocId]?.path
            }

            // Build path -> title lookup from EPUB 3 nav or EPUB 2 ncx
            val tocTitles = mutableMapOf<String, String>()
            if (navPath != null) {
                parseNavTitles(zip, navPath, tocTitles)
            }
            if (tocTitles.isEmpty() && ncxPath != null) {
                parseNcxTitles(zip, ncxPath, tocTitles)
            }

            // Extract ordered spine items
            val chapters = mutableListOf<ParsedChapterMeta>()
            for (itemRef in opfDoc.select("spine > itemref")) {
                val idRef = itemRef.attr("idref")
                val manifestItem = manifest[idRef] ?: continue
                if (!isHtmlLike(manifestItem.mediaType, manifestItem.path)) continue
                val normalizedPath = normalizePath(manifestItem.path)
                val chapterTitle = tocTitles[normalizedPath]
                    ?: tocTitles[normalizedPath.substringAfterLast('/')]
                    ?: "第 ${chapters.size + 1} 节"
                chapters.add(
                    ParsedChapterMeta(
                        chapterIndex = chapters.size,
                        title = chapterTitle,
                        href = normalizedPath
                    )
                )
            }

            if (chapters.isEmpty()) {
                throw IllegalArgumentException("EPUB 中未找到可阅读的正文章节")
            }

            return ParsedBookMeta(
                title = title,
                author = author,
                charset = "UTF-8",
                chapters = chapters
            )
        }
    }

    override fun readChapterContent(
        file: File,
        chapterIndex: Int,
        startOffset: Long,
        endOffset: Long,
        href: String,
        charsetName: String
    ): String {
        if (href.isBlank() || !file.exists()) return ""
        ZipFile(file).use { zip ->
            val html = readEntryText(zip, href) ?: return ""
            return extractCleanText(html)
        }
    }

    private fun findOpfPath(zip: ZipFile): String? {
        val containerXml = readEntryText(zip, "META-INF/container.xml")
        if (containerXml != null) {
            val doc = Jsoup.parse(containerXml, "", Parser.xmlParser())
            val fullPath = doc.selectFirst("rootfile")?.attr("full-path")
            if (!fullPath.isNullOrBlank()) return normalizePath(fullPath)
        }
        // Fallback: locate any .opf entry inside the archive
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (!entry.isDirectory && entry.name.endsWith(".opf", ignoreCase = true)) {
                return normalizePath(entry.name)
            }
        }
        return null
    }

    private fun parseNavTitles(zip: ZipFile, navPath: String, out: MutableMap<String, String>) {
        val navHtml = readEntryText(zip, navPath) ?: return
        val navDir = parentDir(navPath)
        val doc = Jsoup.parse(navHtml)
        val tocNav = doc.select("nav").firstOrNull { nav ->
            nav.attr("epub:type").contains("toc", ignoreCase = true) ||
                nav.attr("type").contains("toc", ignoreCase = true)
        } ?: doc.selectFirst("nav") ?: return

        for (a in tocNav.select("a[href]")) {
            val label = a.text().trim()
            val rawHref = a.attr("href").substringBefore('#').trim()
            if (label.isNotBlank() && rawHref.isNotBlank()) {
                val resolved = resolveZipPath(navDir, rawHref)
                out.putIfAbsent(resolved, label)
            }
        }
    }

    private fun parseNcxTitles(zip: ZipFile, ncxPath: String, out: MutableMap<String, String>) {
        val ncxXml = readEntryText(zip, ncxPath) ?: return
        val ncxDir = parentDir(ncxPath)
        val doc = Jsoup.parse(ncxXml, "", Parser.xmlParser())
        for (navPoint in doc.select("navPoint")) {
            val label = navPoint.selectFirst("navLabel > text")?.text()?.trim().orEmpty()
            val src = navPoint.selectFirst("content")?.attr("src")?.substringBefore('#')?.trim().orEmpty()
            if (label.isNotBlank() && src.isNotBlank()) {
                val resolved = resolveZipPath(ncxDir, src)
                out.putIfAbsent(resolved, label)
            }
        }
    }

    internal fun extractCleanText(xhtml: String): String {
        val doc: Document = Jsoup.parse(xhtml)
        doc.select("script, style, head, nav, svg").remove()
        val body = doc.body() ?: return doc.text().trim()
        val paragraphs = mutableListOf<String>()
        val inlineBuffer = StringBuilder()

        fun flushInline() {
            val text = inlineBuffer.toString().replace(Regex("""[ \t\u00A0]+"""), " ").trim()
            if (text.isNotEmpty()) {
                paragraphs.add(text)
            }
            inlineBuffer.clear()
        }

        val blockTags = setOf(
            "p", "div", "h1", "h2", "h3", "h4", "h5", "h6",
            "li", "blockquote", "section", "article", "tr", "pre"
        )

        fun walk(node: Node) {
            when (node) {
                is TextNode -> {
                    val t = node.text()
                    if (t.isNotBlank()) {
                        inlineBuffer.append(t)
                    } else if (inlineBuffer.isNotEmpty() && !inlineBuffer.endsWith(" ")) {
                        inlineBuffer.append(' ')
                    }
                }
                is Element -> {
                    val tag = node.tagName().lowercase()
                    if (tag == "br") {
                        flushInline()
                    } else if (tag in blockTags) {
                        flushInline()
                        node.childNodes().forEach(::walk)
                        flushInline()
                    } else {
                        node.childNodes().forEach(::walk)
                    }
                }
            }
        }

        walk(body)
        flushInline()
        return paragraphs.joinToString("\n\n")
    }

    private fun readEntryText(zip: ZipFile, path: String): String? {
        val entry = zip.getEntry(path)
            ?: zip.getEntry(path.removePrefix("/"))
            ?: findEntryCaseInsensitive(zip, path)
            ?: return null
        return zip.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun findEntryCaseInsensitive(zip: ZipFile, path: String): java.util.zip.ZipEntry? {
        val target = normalizePath(path)
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (normalizePath(e.name).equals(target, ignoreCase = true)) {
                return e
            }
        }
        return null
    }

    private fun isHtmlLike(mediaType: String, path: String): Boolean {
        val mt = mediaType.lowercase()
        val p = path.lowercase()
        return mt.contains("html") || mt.contains("xml") ||
            p.endsWith(".xhtml") || p.endsWith(".html") || p.endsWith(".htm")
    }

    private fun parentDir(path: String): String {
        val normalized = normalizePath(path)
        val idx = normalized.lastIndexOf('/')
        return if (idx >= 0) normalized.substring(0, idx) else ""
    }

    private fun resolveZipPath(baseDir: String, rawHref: String): String {
        val decoded = runCatching { URLDecoder.decode(rawHref, "UTF-8") }.getOrDefault(rawHref)
        val combined = if (baseDir.isBlank()) decoded else "$baseDir/$decoded"
        return normalizePath(combined)
    }

    private fun normalizePath(raw: String): String {
        val parts = raw.replace('\\', '/').split('/')
        val stack = ArrayDeque<String>()
        for (part in parts) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }
}
