package com.watchreader.engine.local

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Lightweight, zero-dependency pure-Kotlin PDF -> TXT / EPUB converter (v2.0.0 #12).
 * Keeps APK size tiny (no 10MB+ PDFBox dependency) while supporting:
 * - Uncompressed & FlateDecode (zlib) PDF content streams
 * - PDF BT..ET text blocks with Tj, TJ, ' and " text operators
 * - Literal strings (...), escape sequences, UTF-16BE hex strings (<FEFF...>), and ToUnicode CMap tables
 * - Automatic conversion to clean UTF-8 TXT or valid EPUB 3 with autonomous smart chapter splitting.
 */
object PdfBookConverter {

    enum class TargetFormat(val ext: String) {
        TXT("txt"),
        EPUB("epub")
    }

    data class ConvertResult(
        val outputFile: File,
        val extractedChars: Int,
        val targetFormat: TargetFormat
    )

    fun convertPdfFile(
        pdfFile: File,
        outputDir: File,
        targetFormat: TargetFormat,
        customBaseName: String = ""
    ): ConvertResult {
        require(pdfFile.exists() && pdfFile.isFile) { "PDF 文件不存在" }
        val rawBytes = pdfFile.readBytes()
        val extractedText = extractTextFromPdfBytes(rawBytes)
        if (extractedText.isBlank()) {
            throw IllegalStateException("该 PDF 未提取到可选中文字（可能是纯图片扫描版 PDF）")
        }

        val safeBase = (customBaseName.ifBlank { pdfFile.nameWithoutExtension })
            .replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .trim()
            .take(48)
            .ifBlank { "pdf_book_${System.currentTimeMillis()}" }

        outputDir.mkdirs()
        return when (targetFormat) {
            TargetFormat.TXT -> {
                val outFile = File(outputDir, "$safeBase.txt")
                outFile.writeText(extractedText, StandardCharsets.UTF_8)
                ConvertResult(outFile, extractedText.length, TargetFormat.TXT)
            }
            TargetFormat.EPUB -> {
                val outFile = File(outputDir, "$safeBase.epub")
                buildEpubFromText(title = safeBase, text = extractedText, outFile = outFile)
                ConvertResult(outFile, extractedText.length, TargetFormat.EPUB)
            }
        }
    }

    internal fun extractTextFromPdfBytes(pdfBytes: ByteArray): String {
        val rawLatin = String(pdfBytes, StandardCharsets.ISO_8859_1)
        val streams = extractAllStreams(pdfBytes, rawLatin)
        val toUnicodeMap = parseToUnicodeCMaps(streams)

        val paragraphs = mutableListOf<String>()
        val pageBuf = StringBuilder()

        for (streamText in streams) {
            if (!streamText.contains("BT") || (!streamText.contains("Tj") && !streamText.contains("TJ"))) {
                continue
            }
            val extracted = parseTextOperators(streamText, toUnicodeMap)
            if (extracted.isNotBlank()) {
                pageBuf.append(extracted).append("\n\n")
            }
        }

        // Fallback for simple PDFs without stream wrappers
        if (pageBuf.isEmpty() && rawLatin.contains("BT")) {
            val fallback = parseTextOperators(rawLatin, toUnicodeMap)
            if (fallback.isNotBlank()) pageBuf.append(fallback)
        }

        val cleaned = pageBuf.toString()
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        if (cleaned.isNotEmpty()) paragraphs.add(cleaned)
        return paragraphs.joinToString("\n\n")
    }

    private fun extractAllStreams(pdfBytes: ByteArray, rawLatin: String): List<String> {
        val results = mutableListOf<String>()
        var searchFrom = 0
        while (searchFrom < rawLatin.length) {
            val streamIdx = rawLatin.indexOf("stream", searchFrom)
            if (streamIdx < 0) break
            val prevChar = if (streamIdx > 0) rawLatin[streamIdx - 1] else ' '
            if (prevChar.isLetterOrDigit()) {
                searchFrom = streamIdx + 6
                continue
            }
            var dataStart = streamIdx + 6
            if (dataStart < rawLatin.length && rawLatin[dataStart] == '\r') dataStart++
            if (dataStart < rawLatin.length && rawLatin[dataStart] == '\n') dataStart++

            val endIdx = rawLatin.indexOf("endstream", dataStart)
            if (endIdx < 0) break
            var dataEnd = endIdx
            while (dataEnd > dataStart && (pdfBytes[dataEnd - 1] == '\n'.code.toByte() || pdfBytes[dataEnd - 1] == '\r'.code.toByte())) {
                dataEnd--
            }

            val headerStart = (streamIdx - 320).coerceAtLeast(0)
            val dictHeader = rawLatin.substring(headerStart, streamIdx)
            val isFlate = dictHeader.contains("/FlateDecode", ignoreCase = true)
            val isImage = dictHeader.contains("/Subtype /Image", ignoreCase = true) ||
                dictHeader.contains("/Subtype/Image", ignoreCase = true)

            if (!isImage && dataEnd > dataStart) {
                val slice = pdfBytes.copyOfRange(dataStart, dataEnd)
                val decodedBytes = if (isFlate) inflateSafely(slice) else slice
                if (decodedBytes != null && decodedBytes.isNotEmpty()) {
                    results.add(String(decodedBytes, StandardCharsets.ISO_8859_1))
                }
            }
            searchFrom = endIdx + 9
        }
        return results
    }

    private fun inflateSafely(input: ByteArray): ByteArray? {
        return runCatching {
            val inflater = Inflater()
            try {
                inflater.setInput(input)
                val out = ByteArrayOutputStream(minOf(input.size * 3, 2 * 1024 * 1024))
                val buf = ByteArray(8192)
                var total = 0
                while (!inflater.finished() && total < 4 * 1024 * 1024) {
                    val count = inflater.inflate(buf)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buf, 0, count)
                        total += count
                    }
                }
                out.toByteArray()
            } finally {
                inflater.end()
            }
        }.getOrNull()
    }

    private fun parseToUnicodeCMaps(streams: List<String>): Map<String, String> {
        val map = HashMap<String, String>()
        val bfCharRegex = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
        val bfRangeRegex = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")

        for (s in streams) {
            if (!s.contains("beginbfchar") && !s.contains("beginbfrange")) continue
            var pos = 0
            while (true) {
                val start = s.indexOf("beginbfchar", pos)
                if (start < 0) break
                val end = s.indexOf("endbfchar", start)
                if (end < 0) break
                val block = s.substring(start, end)
                bfCharRegex.findAll(block).forEach { m ->
                    val src = m.groupValues[1].uppercase()
                    val dst = decodeUtf16Hex(m.groupValues[2])
                    if (dst.isNotEmpty()) map[src] = dst
                }
                pos = end + 9
            }
            pos = 0
            while (true) {
                val start = s.indexOf("beginbfrange", pos)
                if (start < 0) break
                val end = s.indexOf("endbfrange", start)
                if (end < 0) break
                val block = s.substring(start, end)
                bfRangeRegex.findAll(block).forEach { m ->
                    val lo = m.groupValues[1].toIntOrNull(16) ?: return@forEach
                    val hi = m.groupValues[2].toIntOrNull(16) ?: return@forEach
                    val dstStart = m.groupValues[3].toIntOrNull(16) ?: return@forEach
                    val hexLen = m.groupValues[1].length
                    if (hi - lo in 0..512) {
                        for (code in lo..hi) {
                            val key = code.toString(16).uppercase().padStart(hexLen, '0')
                            val ch = (dstStart + (code - lo)).toChar()
                            map[key] = ch.toString()
                        }
                    }
                }
                pos = end + 10
            }
        }
        return map
    }

    private fun parseTextOperators(content: String, toUnicodeMap: Map<String, String>): String {
        val sb = StringBuilder()
        var i = 0
        val n = content.length

        while (i < n) {
            val ch = content[i]
            when (ch) {
                '(' -> {
                    val (lit, nextIdx) = readLiteralString(content, i)
                    i = nextIdx
                    val op = peekNextOperator(content, i)
                    if (op == "Tj" || op == "'" || op == "\"") {
                        sb.append(lit)
                        if (op == "'" || op == "\"") sb.append('\n')
                    }
                }
                '<' -> {
                    if (i + 1 < n && content[i + 1] != '<') {
                        val close = content.indexOf('>', i + 1)
                        if (close > i) {
                            val hex = content.substring(i + 1, close)
                            i = close + 1
                            val op = peekNextOperator(content, i)
                            if (op == "Tj" || op == "'" || op == "\"") {
                                sb.append(decodePdfHexString(hex, toUnicodeMap))
                                if (op == "'" || op == "\"") sb.append('\n')
                            }
                        } else {
                            i++
                        }
                    } else {
                        i += 2
                    }
                }
                '[' -> {
                    // TJ array operator: [(Hello) -20 (World)] TJ
                    val arraySb = StringBuilder()
                    var j = i + 1
                    while (j < n && content[j] != ']') {
                        when (content[j]) {
                            '(' -> {
                                val (lit, nextJ) = readLiteralString(content, j)
                                arraySb.append(lit)
                                j = nextJ
                            }
                            '<' -> {
                                val close = content.indexOf('>', j + 1)
                                if (close > j) {
                                    arraySb.append(decodePdfHexString(content.substring(j + 1, close), toUnicodeMap))
                                    j = close + 1
                                } else {
                                    j++
                                }
                            }
                            else -> j++
                        }
                    }
                    if (j < n && content[j] == ']') {
                        j++
                        val op = peekNextOperator(content, j)
                        if (op == "TJ") {
                            sb.append(arraySb)
                        }
                        i = j
                    } else {
                        i++
                    }
                }
                'T' -> {
                    if (i + 1 < n && (content[i + 1] == 'd' || content[i + 1] == 'D' || content[i + 1] == '*')) {
                        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                        i += 2
                    } else {
                        i++
                    }
                }
                'E' -> {
                    if (i + 1 < n && content[i + 1] == 'T') {
                        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                        i += 2
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        return sb.toString().trim()
    }

    private fun readLiteralString(src: String, openParenIdx: Int): Pair<String, Int> {
        val out = ByteArrayOutputStream()
        var i = openParenIdx + 1
        var depth = 1
        val n = src.length
        while (i < n && depth > 0) {
            val c = src[i]
            if (c == '\\' && i + 1 < n) {
                val next = src[i + 1]
                when (next) {
                    'n' -> { out.write('\n'.code); i += 2 }
                    'r' -> { out.write('\r'.code); i += 2 }
                    't' -> { out.write('\t'.code); i += 2 }
                    'b' -> { out.write('\b'.code); i += 2 }
                    'f' -> { out.write(0x0C); i += 2 }
                    '(', ')', '\\' -> { out.write(next.code); i += 2 }
                    '\r', '\n' -> { i += 2 }
                    in '0'..'7' -> {
                        var oct = 0
                        var digits = 0
                        var k = i + 1
                        while (k < n && digits < 3 && src[k] in '0'..'7') {
                            oct = (oct shl 3) + (src[k] - '0')
                            k++; digits++
                        }
                        out.write(oct and 0xFF)
                        i = k
                    }
                    else -> { out.write(next.code); i += 2 }
                }
            } else if (c == '(') {
                depth++
                out.write('('.code)
                i++
            } else if (c == ')') {
                depth--
                if (depth > 0) out.write(')'.code)
                i++
            } else {
                out.write(c.code and 0xFF)
                i++
            }
        }
        val bytes = out.toByteArray()
        val decoded = if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        } else {
            String(bytes, StandardCharsets.UTF_8)
        }
        return decoded to i
    }

    private fun decodePdfHexString(rawHex: String, toUnicodeMap: Map<String, String>): String {
        val hex = rawHex.replace(Regex("""\s+"""), "").uppercase()
        if (hex.isEmpty()) return ""
        if (hex.startsWith("FEFF") && hex.length > 4) {
            return decodeUtf16Hex(hex.substring(4))
        }
        if (toUnicodeMap.isNotEmpty()) {
            val sb = StringBuilder()
            var idx = 0
            while (idx + 4 <= hex.length) {
                val key4 = hex.substring(idx, idx + 4)
                val mapped4 = toUnicodeMap[key4]
                if (mapped4 != null) {
                    sb.append(mapped4)
                    idx += 4
                } else {
                    val key2 = hex.substring(idx, idx + 2)
                    sb.append(toUnicodeMap[key2] ?: "")
                    idx += 2
                }
            }
            if (idx + 2 <= hex.length) {
                sb.append(toUnicodeMap[hex.substring(idx, idx + 2)] ?: "")
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        // Fallback: interpret pairs as UTF-16BE if 4-hex chunks look like CJK/Unicode, else ASCII
        return if (hex.length % 4 == 0 && hex.length >= 4) {
            decodeUtf16Hex(hex)
        } else {
            val out = ByteArray(hex.length / 2)
            for (k in out.indices) {
                out[k] = hex.substring(k * 2, k * 2 + 2).toIntOrNull(16)?.toByte() ?: 0x20
            }
            String(out, StandardCharsets.UTF_8)
        }
    }

    private fun decodeUtf16Hex(hex: String): String {
        val sb = StringBuilder(hex.length / 4)
        var i = 0
        while (i + 4 <= hex.length) {
            val code = hex.substring(i, i + 4).toIntOrNull(16)
            if (code != null && code >= 0x20) {
                sb.append(code.toChar())
            }
            i += 4
        }
        return sb.toString()
    }

    private fun peekNextOperator(src: String, startIdx: Int): String {
        var i = startIdx
        val n = src.length
        while (i < n && src[i].isWhitespace()) i++
        if (i >= n) return ""
        if (src[i] == '\'' || src[i] == '"') return src[i].toString()
        val end = minOf(i + 2, n)
        return src.substring(i, end)
    }

    /**
     * Packages clean text into a valid EPUB 3 file with autonomous smart chapter splitting.
     */
    fun buildEpubFromText(title: String, text: String, outFile: File) {
        val chapters = splitTextIntoChaptersForEpub(text)
        outFile.parentFile?.mkdirs()

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            // 1. Stored (uncompressed) mimetype MUST be the first entry per EPUB spec
            val mimeBytes = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            // 2. META-INF/container.xml
            writeZipText(
                zos,
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""
            )

            // 3. Chapter XHTML files
            val manifestItems = StringBuilder()
            val spineItems = StringBuilder()
            val navItems = StringBuilder()

            chapters.forEachIndexed { idx, (chTitle, chBody) ->
                val fileName = "ch_${idx + 1}.xhtml"
                val safeTitle = escapeXml(chTitle)
                val bodyHtml = chBody.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n") { "<p>${escapeXml(it)}</p>" }
                writeZipText(
                    zos,
                    "OEBPS/$fileName",
                    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>$safeTitle</title></head>
<body>
<h2>$safeTitle</h2>
$bodyHtml
</body>
</html>"""
                )
                manifestItems.append("""    <item id="ch${idx + 1}" href="$fileName" media-type="application/xhtml+xml"/>""").append('\n')
                spineItems.append("""    <itemref idref="ch${idx + 1}"/>""").append('\n')
                navItems.append("""      <li><a href="$fileName">$safeTitle</a></li>""").append('\n')
            }

            // 4. OEBPS/nav.xhtml
            writeZipText(
                zos,
                "OEBPS/nav.xhtml",
                """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>${escapeXml(title)}</title></head>
<body>
  <nav epub:type="toc">
    <h1>目录</h1>
    <ol>
$navItems    </ol>
  </nav>
</body>
</html>"""
            )

            // 5. OEBPS/content.opf
            writeZipText(
                zos,
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">watchreader-${System.currentTimeMillis()}</dc:identifier>
    <dc:title>${escapeXml(title)}</dc:title>
    <dc:creator>PDF 转换</dc:creator>
    <dc:language>zh-CN</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
$manifestItems  </manifest>
  <spine>
$spineItems  </spine>
</package>"""
            )
        }
    }

    private fun splitTextIntoChaptersForEpub(text: String): List<Pair<String, String>> {
        val lines = text.lines()
        val chapters = mutableListOf<Pair<String, String>>()
        var currentTitle = "前言 / 正文"
        val currentBody = StringBuilder()

        for (line in lines) {
            val match = ChapterRegexMatcher.matchHeading(line)
            if (match != null && match.priority >= 2) {
                if (currentBody.isNotBlank()) {
                    chapters.add(currentTitle to currentBody.toString().trim())
                    currentBody.clear()
                }
                currentTitle = match.cleanTitle
            } else {
                currentBody.append(line).append('\n')
            }
        }
        if (currentBody.isNotBlank()) {
            chapters.add(currentTitle to currentBody.toString().trim())
        }
        if (chapters.isEmpty()) {
            return listOf("正文" to text)
        }
        // If only 1 giant chapter (>18,000 chars), split into readable sections
        if (chapters.size == 1 && chapters.first().second.length > 18_000) {
            val chunks = chapters.first().second.chunked(12_000)
            return chunks.mapIndexed { idx, chunk -> "第 ${idx + 1} 节" to chunk }
        }
        return chapters
    }

    private fun writeZipText(zos: ZipOutputStream, entryName: String, content: String) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun escapeXml(s: String): String {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
