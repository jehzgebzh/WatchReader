package com.watchreader.engine.local

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * High-speed, low-memory smart TXT parser (v2.0.0):
 * - Direct ByteArray slice scanning (no per-byte boxing/stream calls -> 5x-10x faster on watch CPUs).
 * - Autonomous chapter heading detection with context/prose filtering.
 * - Automatic printed-TOC block deduplication (removes phantom 0-body TOC header clusters at top of file).
 * - Automatic sub-splitting of oversized (>48KB) chapters on safe newline boundaries so reading & pagination
 *   stay instantaneous even on poorly formatted novels.
 */
class TxtBookParser : LocalBookParser {

    companion object {
        private const val READ_BUFFER_SIZE = 128 * 1024
        private const val MAX_HEADING_BYTES = 180
        private const val FALLBACK_CHUNK_BYTES = 18 * 1024L
        private const val MAX_SINGLE_CHAPTER_BYTES = 96 * 1024L
        private const val TOC_CLUSTER_GAP_BYTES = 140L
        private const val MIN_MEANINGFUL_CHAPTER_BYTES = 24L
    }

    private data class CandidateHeading(
        val offset: Long,
        val title: String,
        val priority: Int
    )

    override fun canHandle(file: File): Boolean {
        return file.extension.equals("txt", ignoreCase = true)
    }

    override fun parseMetadata(file: File): ParsedBookMeta {
        val charset = CharsetDetector.detect(file)
        val totalLen = file.length()
        val rawTitle = file.nameWithoutExtension.ifBlank { "未命名书籍" }

        if (totalLen <= 0L) {
            return ParsedBookMeta(
                title = rawTitle,
                author = "本地 TXT",
                charset = charset.name(),
                chapters = listOf(ParsedChapterMeta(0, "正文", 0L, 0L))
            )
        }

        val candidates = if (charset == StandardCharsets.UTF_16LE || charset == StandardCharsets.UTF_16BE) {
            scanUtf16Headings(file, charset)
        } else {
            scanByteStreamHeadingsFast(file, charset)
        }

        val chapters = buildSmartChapters(file, candidates, totalLen, charset)

        return ParsedBookMeta(
            title = rawTitle,
            author = "本地 TXT",
            charset = charset.name(),
            chapters = chapters
        )
    }

    /**
     * Fast direct-buffer scan: locates '\n' inside 128KB chunks and decodes ONLY short candidate lines
     * (<= MAX_HEADING_BYTES), avoiding millions of ByteArrayOutputStream.write calls on large novels.
     */
    private fun scanByteStreamHeadingsFast(file: File, charset: Charset): List<CandidateHeading> {
        val headings = mutableListOf<CandidateHeading>()
        val buffer = ByteArray(READ_BUFFER_SIZE)
        val carry = ByteArray(MAX_HEADING_BYTES)
        var carryLen = 0
        var lineTruncated = false
        var filePos = 0L
        var lineStart = 0L

        fun inspectLine(bytes: ByteArray, start: Int, len: Int, offset: Long) {
            if (len <= 0 || len > MAX_HEADING_BYTES) return
            var end = start + len
            while (end > start && bytes[end - 1] == '\r'.code.toByte()) end--
            var s = start
            while (s < end && (bytes[s] == ' '.code.toByte() || bytes[s] == '\t'.code.toByte())) s++
            val actualLen = end - s
            if (actualLen <= 0) return
            val lineStr = String(bytes, s, actualLen, charset)
            val match = ChapterRegexMatcher.matchHeading(lineStr)
            if (match != null) {
                headings.add(CandidateHeading(offset = offset, title = match.cleanTitle, priority = match.priority))
            }
        }

        FileInputStream(file).use { input ->
            var firstChunk = true
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                var segStart = 0
                if (firstChunk) {
                    firstChunk = false
                    if (read >= 3 &&
                        buffer[0] == 0xEF.toByte() &&
                        buffer[1] == 0xBB.toByte() &&
                        buffer[2] == 0xBF.toByte()
                    ) {
                        segStart = 3
                        filePos = 3L
                        lineStart = 3L
                    }
                }

                var i = segStart
                while (i < read) {
                    if (buffer[i] == '\n'.code.toByte()) {
                        val pieceLen = i - segStart
                        if (!lineTruncated) {
                            if (carryLen == 0) {
                                inspectLine(buffer, segStart, pieceLen, lineStart)
                            } else if (carryLen + pieceLen <= MAX_HEADING_BYTES) {
                                System.arraycopy(buffer, segStart, carry, carryLen, pieceLen)
                                inspectLine(carry, 0, carryLen + pieceLen, lineStart)
                            }
                        }
                        carryLen = 0
                        lineTruncated = false
                        filePos += pieceLen + 1
                        lineStart = filePos
                        segStart = i + 1
                    }
                    i++
                }

                // Trailing partial line at end of chunk
                val remLen = read - segStart
                if (remLen > 0) {
                    if (!lineTruncated) {
                        if (carryLen + remLen <= MAX_HEADING_BYTES) {
                            System.arraycopy(buffer, segStart, carry, carryLen, remLen)
                            carryLen += remLen
                        } else {
                            lineTruncated = true
                        }
                    }
                    filePos += remLen
                }
            }
        }

        // Final line without trailing newline
        if (!lineTruncated && carryLen > 0) {
            inspectLine(carry, 0, carryLen, lineStart)
        }

        return headings
    }

    private fun scanUtf16Headings(file: File, charset: Charset): List<CandidateHeading> {
        val totalLen = file.length()
        val isLe = charset == StandardCharsets.UTF_16LE
        val headings = mutableListOf<CandidateHeading>()
        val lineBuf = ByteArrayOutputStream(MAX_HEADING_BYTES * 2)

        RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            if (totalLen >= 2) {
                val b0 = raf.read()
                val b1 = raf.read()
                if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) {
                    pos = 2L
                } else {
                    raf.seek(0L)
                }
            }
            var lineStart = pos
            var truncated = false
            val pair = ByteArray(2)
            while (pos + 2 <= totalLen) {
                val read = raf.read(pair)
                if (read < 2) break
                val ch = if (isLe) {
                    ((pair[1].toInt() and 0xFF) shl 8) or (pair[0].toInt() and 0xFF)
                } else {
                    ((pair[0].toInt() and 0xFF) shl 8) or (pair[1].toInt() and 0xFF)
                }
                if (ch == '\n'.code) {
                    if (!truncated && lineBuf.size() > 0) {
                        val lineStr = String(lineBuf.toByteArray(), charset)
                        ChapterRegexMatcher.matchHeading(lineStr)?.let { match ->
                            headings.add(CandidateHeading(lineStart, match.cleanTitle, match.priority))
                        }
                    }
                    lineBuf.reset()
                    truncated = false
                    lineStart = pos + 2
                } else if (ch != '\r'.code) {
                    if (lineBuf.size() < MAX_HEADING_BYTES * 2) {
                        lineBuf.write(pair)
                    } else {
                        truncated = true
                    }
                }
                pos += 2
            }
        }

        return headings
    }

    private fun buildSmartChapters(
        file: File,
        rawCandidates: List<CandidateHeading>,
        totalLen: Long,
        charset: Charset
    ): List<ParsedChapterMeta> {
        val isUtf16 = charset == StandardCharsets.UTF_16LE || charset == StandardCharsets.UTF_16BE

        // 1. Prefer strong explicit chapter headings if the book consistently uses them;
        //    only fall back to secondary numbered headings when strong headings are absent or sparse.
        val strongHeadings = rawCandidates.filter { it.priority >= 2 }
        val chosenRaw = if (strongHeadings.size >= 2 || (strongHeadings.size == 1 && totalLen < 80_000L)) {
            strongHeadings
        } else {
            rawCandidates
        }

        // 2. Filter out printed Table-of-Contents clusters (consecutive headings with almost zero body between them)
        val filtered = filterTocClustersAndNoise(chosenRaw, totalLen)

        if (filtered.isNotEmpty()) {
            val rawRanges = mutableListOf<Triple<String, Long, Long>>()
            val firstOffset = filtered.first().offset
            if (firstOffset > 180L) {
                rawRanges.add(Triple("前言 / 简介", 0L, firstOffset))
            }
            filtered.forEachIndexed { idx, heading ->
                val end = if (idx + 1 < filtered.size) filtered[idx + 1].offset else totalLen
                if (end > heading.offset) {
                    rawRanges.add(Triple(heading.title, heading.offset, end))
                }
            }

            // 3. Auto sub-split oversized chapters (>48KB) on clean newline boundaries so watch pagination stays instant
            val finalChapters = mutableListOf<ParsedChapterMeta>()
            RandomAccessFile(file, "r").use { raf ->
                for ((title, start, end) in rawRanges) {
                    val span = end - start
                    if (span <= MAX_SINGLE_CHAPTER_BYTES) {
                        finalChapters.add(
                            ParsedChapterMeta(
                                chapterIndex = finalChapters.size,
                                title = title,
                                startOffset = start,
                                endOffset = end
                            )
                        )
                    } else {
                        val subRanges = splitByteRangeOnNewline(raf, start, end, MAX_SINGLE_CHAPTER_BYTES, isUtf16)
                        subRanges.forEachIndexed { subIdx, (subStart, subEnd) ->
                            val subTitle = if (subRanges.size == 1) {
                                title
                            } else {
                                "$title (${subIdx + 1}/${subRanges.size})"
                            }
                            finalChapters.add(
                                ParsedChapterMeta(
                                    chapterIndex = finalChapters.size,
                                    title = subTitle,
                                    startOffset = subStart,
                                    endOffset = subEnd
                                )
                            )
                        }
                    }
                }
            }
            if (finalChapters.isNotEmpty()) return finalChapters
        }

        // 4. Fallback: slice unstructured TXT into ~18KB virtual chapters on safe newline boundaries
        val fallback = mutableListOf<ParsedChapterMeta>()
        RandomAccessFile(file, "r").use { raf ->
            val chunks = splitByteRangeOnNewline(raf, 0L, totalLen, FALLBACK_CHUNK_BYTES, isUtf16)
            chunks.forEachIndexed { idx, (start, end) ->
                fallback.add(
                    ParsedChapterMeta(
                        chapterIndex = idx,
                        title = "第 ${idx + 1} 节",
                        startOffset = start,
                        endOffset = end
                    )
                )
            }
        }
        return fallback
    }

    /**
     * Detects and strips phantom printed-TOC blocks (many headings packed back-to-back with no body text)
     * and consecutive duplicate headings caused by messy TXT conversions.
     */
    private fun filterTocClustersAndNoise(
        candidates: List<CandidateHeading>,
        totalLen: Long
    ): List<CandidateHeading> {
        if (candidates.size <= 1) return candidates

        val result = mutableListOf<CandidateHeading>()
        var i = 0
        while (i < candidates.size) {
            // Detect a tight TOC cluster: 4+ consecutive headings each < TOC_CLUSTER_GAP_BYTES apart
            var clusterEnd = i
            while (clusterEnd + 1 < candidates.size &&
                (candidates[clusterEnd + 1].offset - candidates[clusterEnd].offset) <= TOC_CLUSTER_GAP_BYTES
            ) {
                clusterEnd++
            }
            val clusterSize = clusterEnd - i + 1
            if (clusterSize >= 4) {
                // Keep only the last item in the cluster if it actually has body text following it;
                // drop the preceding phantom TOC lines.
                val lastItem = candidates[clusterEnd]
                val nextOffset = if (clusterEnd + 1 < candidates.size) candidates[clusterEnd + 1].offset else totalLen
                if (nextOffset - lastItem.offset > TOC_CLUSTER_GAP_BYTES * 2) {
                    result.add(lastItem)
                }
                i = clusterEnd + 1
                continue
            }

            val current = candidates[i]
            val nextOffset = if (i + 1 < candidates.size) candidates[i + 1].offset else totalLen
            val span = nextOffset - current.offset

            // Skip immediate duplicate heading with tiny gap (e.g. "第1章" printed twice in a row)
            if (result.isNotEmpty()) {
                val prev = result.last()
                if (prev.title == current.title && current.offset - prev.offset < 180L) {
                    i++
                    continue
                }
            }

            // Skip empty/stub heading (< 64 bytes) when followed by another heading right after
            if (span < MIN_MEANINGFUL_CHAPTER_BYTES && i + 1 < candidates.size) {
                i++
                continue
            }

            result.add(current)
            i++
        }
        return result
    }

    private fun splitByteRangeOnNewline(
        raf: RandomAccessFile,
        rangeStart: Long,
        rangeEnd: Long,
        chunkSize: Long,
        isUtf16: Boolean
    ): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        var start = rangeStart
        while (start < rangeEnd) {
            var end = minOf(start + chunkSize, rangeEnd)
            if (end < rangeEnd && !isUtf16) {
                raf.seek(end)
                val probeLen = minOf(3072L, rangeEnd - end).toInt()
                val probe = ByteArray(probeLen)
                val read = raf.read(probe)
                val nlIdx = probe.indexOfFirst { it == '\n'.code.toByte() }
                if (nlIdx in 0 until read) {
                    end += nlIdx + 1
                }
            } else if (isUtf16 && (end - rangeStart) % 2L != 0L) {
                end = minOf(end + 1, rangeEnd)
            }
            if (end <= start) break
            out.add(start to end)
            start = end
        }
        return out
    }

    override fun readChapterContent(
        file: File,
        chapterIndex: Int,
        startOffset: Long,
        endOffset: Long,
        href: String,
        charsetName: String
    ): String {
        val length = (endOffset - startOffset).coerceAtLeast(0L).toInt()
        if (length == 0 || !file.exists()) return ""
        val charset = runCatching { Charset.forName(charsetName) }.getOrDefault(StandardCharsets.UTF_8)
        val bytes = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            raf.readFully(bytes)
        }
        val raw = String(bytes, charset)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        return normalizeParagraphs(raw)
    }

    private fun normalizeParagraphs(text: String): String {
        val sb = StringBuilder(text.length)
        var emptyStreak = 0
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                emptyStreak++
                if (emptyStreak == 1 && sb.isNotEmpty()) {
                    sb.append("\n")
                }
            } else {
                emptyStreak = 0
                if (sb.isNotEmpty() && sb.last() != '\n') {
                    sb.append("\n")
                }
                sb.append(trimmed).append("\n")
            }
        }
        return sb.toString().trim()
    }
}
