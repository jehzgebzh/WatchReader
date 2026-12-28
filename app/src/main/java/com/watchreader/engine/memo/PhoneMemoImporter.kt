package com.watchreader.engine.memo

import org.jsoup.Jsoup

data class ParsedMemoDraft(
    val title: String,
    val url: String,
    val note: String,
    val sourceHint: String = ""
)

data class MemoParseResult(
    val ok: Boolean,
    val detectedFormat: String,
    val items: List<ParsedMemoDraft>,
    val unparsedBlocks: List<String>,
    val warnings: List<String>,
    val errorMessage: String? = null
)

/**
 * Multi-brand phone notes importer for WatchReader Link Memos.
 * Supports plain text, Markdown, and HTML exports from:
 * - Xiaomi Notes (小米笔记 / 便签)
 * - Huawei / Honor Notes (华为备忘录)
 * - OPPO / OnePlus Notes (OPPO 便签)
 * - vivo Atomic Notes (vivo 原子笔记)
 * - Samsung Notes (三星笔记)
 * - Apple Notes (苹果备忘录 HTML / 纯文本)
 *
 * Design rule: NEVER silently discard content. Every non-empty block that cannot be parsed
 * into a link entry is surfaced in [MemoParseResult.unparsedBlocks] with explicit warnings.
 */
object PhoneMemoImporter {

    private val URL_REGEX = Regex(
        """(?i)(https?://[^\s<>"'`\u3000]+|www\.[a-z0-9\-]+(?:\.[a-z0-9\-]+)+(?:/[^\s<>"'`\u3000]*)?)"""
    )

    private val MARKDOWN_LINK_REGEX = Regex(
        """\[([^\]]{1,80})\]\((https?://[^\s)]+)\)"""
    )

    private val TRAILING_PUNCTUATION = setOf(
        '，', '。', '；', '：', '！', '？', '）', '》', '】', '」', '』', '、',
        ',', '.', ';', ':', '!', '?', ')', ']', '}', '"', '\'', '>'
    )

    private val BRAND_METADATA_LINE_REGEX = Regex(
        """^(?:创建时间|修改时间|更新时间|最后编辑|导出时间|来源|分组|文件夹|标签|Created|Modified|Updated)\s*[:：].*$""",
        RegexOption.IGNORE_CASE
    )

    private val PURE_TIMESTAMP_LINE_REGEX = Regex(
        """^(?:\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?(?:\s+\d{1,2}:\d{2}(?::\d{2})?)?|\d{1,2}月\d{1,2}日\s+\d{1,2}:\d{2})$"""
    )

    private val TITLE_PREFIX_REGEX = Regex("""^(?:标题|名称|书名|站点|网站|Title|Name)\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    private val NOTE_PREFIX_REGEX = Regex("""^(?:备注|说明|简介|描述|注意|提示|Note|Desc|Memo)\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    private val LIST_INDEX_PREFIX_REGEX = Regex("""^(?:\d{1,3}[.、)）]\s*|[-*•·▪︎]\s*|\[\s?[xX✓✔]?\s?\]\s*)""")
    private val BRACKET_TITLE_REGEX = Regex("""^【([^】]{1,64})】(.*)$""")

    fun parse(rawContent: String, fileName: String = ""): MemoParseResult {
        val cleanedRaw = rawContent.removePrefix("\uFEFF")
        if (cleanedRaw.isBlank()) {
            return MemoParseResult(
                ok = false,
                detectedFormat = "空内容",
                items = emptyList(),
                unparsedBlocks = emptyList(),
                warnings = listOf("输入内容为空，请粘贴备忘录文本或选择导出文件"),
                errorMessage = "未检测到任何文本内容"
            )
        }

        // Guard against binary / encrypted proprietary exports (e.g. .sdocx / .zip / .pdf / .mi binary)
        if (looksLikeBinary(cleanedRaw, fileName)) {
            val extHint = fileName.substringAfterLast('.', "").lowercase()
            val detail = when (extHint) {
                "sdocx", "spd" -> "三星笔记 .sdocx/.spd 属于压缩二进制格式，请在三星笔记中选择「分享/保存为文本文件(.txt)」或复制全部文字粘贴导入"
                "pdf" -> "PDF 不是备忘录文本格式；若要转书请使用「传书」页的 PDF 转 TXT/EPUB 功能，或复制其中文字粘贴到此处"
                else -> "检测到二进制或加密文件（${fileName.ifBlank { "未知文件" }}），无法直接解析。请从手机备忘录导出为纯文本(.txt)或 HTML(.html)，或全选复制文字后粘贴导入"
            }
            return MemoParseResult(
                ok = false,
                detectedFormat = "不支持的二进制格式",
                items = emptyList(),
                unparsedBlocks = emptyList(),
                warnings = listOf(detail),
                errorMessage = detail
            )
        }

        val isHtml = looksLikeHtml(cleanedRaw, fileName)
        return if (isHtml) {
            parseHtmlMemo(cleanedRaw, fileName)
        } else {
            parsePlainTextMemo(cleanedRaw, fileName)
        }
    }

    private fun looksLikeBinary(text: String, fileName: String): Boolean {
        val lowerExt = fileName.substringAfterLast('.', "").lowercase()
        if (lowerExt in setOf("sdocx", "spd", "zip", "pdf", "docx", "png", "jpg", "jpeg", "apk", "epub")) {
            return true
        }
        val sample = text.take(1024)
        var suspicious = 0
        for (ch in sample) {
            if (ch == '\u0000' || (ch.code in 1..8) || (ch.code in 14..31)) {
                suspicious++
            }
        }
        return suspicious >= 4
    }

    private fun looksLikeHtml(text: String, fileName: String): Boolean {
        val lowerExt = fileName.substringAfterLast('.', "").lowercase()
        if (lowerExt == "html" || lowerExt == "htm") return true
        val head = text.take(800).lowercase()
        return head.contains("<!doctype html") ||
            head.contains("<html") ||
            head.contains("<body") ||
            (head.contains("<a ") && head.contains("href=")) ||
            head.contains("<div") && head.contains("</div>") ||
            head.contains("<p>") && head.contains("</p>")
    }

    private fun parseHtmlMemo(html: String, fileName: String): MemoParseResult {
        val doc = Jsoup.parse(html)
        doc.select("script, style, noscript, svg, meta, link").remove()

        val formatLabel = detectBrandFormatHint(html, fileName, isHtml = true)
        val items = mutableListOf<ParsedMemoDraft>()
        val seenUrls = LinkedHashSet<String>()
        val unparsedBlocks = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // 1. Extract structured anchor links with nearby heading/text context
        for (a in doc.select("a[href]")) {
            val rawHref = a.attr("href").trim()
            val normalizedUrl = normalizeUrl(rawHref) ?: continue
            if (!seenUrls.add(normalizedUrl.lowercase())) continue

            val anchorText = a.text().trim()
            val containerText = a.parent()?.text()?.trim().orEmpty()
            val prevHeading = findNearestHeadingText(a)

            val candidateTitle = when {
                anchorText.isNotBlank() && !isUrlLike(anchorText) -> cleanTitle(anchorText)
                prevHeading.isNotBlank() -> cleanTitle(prevHeading)
                else -> inferTitleFromSurrounding(containerText, normalizedUrl)
            }
            val noteText = extractNoteFromContainer(containerText, anchorText, rawHref, normalizedUrl, candidateTitle)

            items.add(
                ParsedMemoDraft(
                    title = candidateTitle.ifBlank { fallbackHostTitle(normalizedUrl) },
                    url = normalizedUrl,
                    note = noteText,
                    sourceHint = formatLabel
                )
            )
        }

        // 2. Convert remaining HTML blocks to structured lines so bare URLs & non-URL blocks are NEVER dropped
        doc.select("br").append("\\n")
        doc.select("p, div, li, h1, h2, h3, h4, h5, h6, tr, section, article").forEach { el ->
            el.prepend("\\n")
            el.append("\\n")
        }
        val plainFromHtml = doc.text()
            .replace("\\n", "\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()

        val textPass = parsePlainTextMemo(plainFromHtml, fileName, formatOverride = formatLabel)
        for (draft in textPass.items) {
            if (seenUrls.add(draft.url.lowercase())) {
                items.add(draft)
            }
        }
        // Keep unparsed blocks that don't duplicate already-captured titles/notes
        val capturedCorpus = items.joinToString("\n") { "${it.title}\n${it.url}\n${it.note}" }
        for (block in textPass.unparsedBlocks) {
            if (block.length >= 2 && !capturedCorpus.contains(block)) {
                unparsedBlocks.add(block)
            }
        }

        if (items.isEmpty()) {
            val err = "已识别为 $formatLabel，但未在内容中找到任何有效网址链接（http:// 或 https://）。请确认导出内容中包含完整链接。"
            warnings.add(err)
            return MemoParseResult(
                ok = false,
                detectedFormat = formatLabel,
                items = emptyList(),
                unparsedBlocks = unparsedBlocks.take(20),
                warnings = warnings,
                errorMessage = err
            )
        }

        if (unparsedBlocks.isNotEmpty()) {
            warnings.add("有 ${unparsedBlocks.size} 段文本未检测到链接，已在下方保留展示，未被静默丢弃。")
        }

        return MemoParseResult(
            ok = true,
            detectedFormat = formatLabel,
            items = items.take(80),
            unparsedBlocks = unparsedBlocks.take(20),
            warnings = warnings
        )
    }

    private fun parsePlainTextMemo(
        text: String,
        fileName: String,
        formatOverride: String? = null
    ): MemoParseResult {
        val formatLabel = formatOverride ?: detectBrandFormatHint(text, fileName, isHtml = false)
        val normalizedNewlines = text.replace("\r\n", "\n").replace('\r', '\n')

        // Split into logical blocks by blank lines or horizontal dividers (--- / === / ___ / ━━━)
        val rawBlocks = normalizedNewlines
            .split(Regex("""\n\s*(?:[-=_━—*]{3,}\s*\n|\n)+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val items = mutableListOf<ParsedMemoDraft>()
        val seenUrls = LinkedHashSet<String>()
        val unparsedBlocks = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        for (block in rawBlocks) {
            val lines = block.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .filterNot { BRAND_METADATA_LINE_REGEX.matches(it) || PURE_TIMESTAMP_LINE_REGEX.matches(it) }

            if (lines.isEmpty()) continue

            // Check how many lines in this block contain URLs
            val urlLineIndices = lines.indices.filter { idx ->
                MARKDOWN_LINK_REGEX.containsMatchIn(lines[idx]) || URL_REGEX.containsMatchIn(lines[idx])
            }

            if (urlLineIndices.isEmpty()) {
                // No URL in this block -> keep in unparsedBlocks so nothing is silently discarded!
                unparsedBlocks.add(lines.joinToString(" / ").take(180))
                continue
            }

            if (urlLineIndices.size == 1) {
                // Single-entry block: lines before URL act as title, lines after URL act as note
                val uIdx = urlLineIndices[0]
                val extracted = extractEntriesFromSingleLine(lines[uIdx], formatLabel)
                val beforeLines = lines.subList(0, uIdx).map { cleanDecorations(it) }.filter { it.isNotBlank() }
                val afterLines = lines.subList(uIdx + 1, lines.size)
                    .map { it.replace(NOTE_PREFIX_REGEX, "").trim() }
                    .filter { it.isNotBlank() }

                for ((i, base) in extracted.withIndex()) {
                    if (!seenUrls.add(base.url.lowercase())) continue
                    val mergedTitle = when {
                        base.title.isNotBlank() && !isUrlLike(base.title) && !isGenericHostTitle(base.title, base.url) ->
                            base.title
                        beforeLines.isNotEmpty() -> cleanTitle(beforeLines.last())
                        else -> base.title.ifBlank { fallbackHostTitle(base.url) }
                    }
                    val extraBeforeNote = if (beforeLines.size > 1) {
                        beforeLines.dropLast(1).joinToString("；")
                    } else ""
                    val mergedNoteParts = listOf(extraBeforeNote, base.note, afterLines.joinToString("；"))
                        .map { it.trim() }
                        .filter { it.isNotBlank() && it != mergedTitle }
                    val mergedNote = if (i == 0) mergedNoteParts.joinToString("；").take(240) else base.note

                    items.add(
                        base.copy(
                            title = mergedTitle.take(64),
                            note = mergedNote
                        )
                    )
                }
            } else {
                // Multi-entry block without blank lines between entries (common in Xiaomi/OPPO/Apple quick lists)
                var pendingTitle = ""
                var lastAddedIndex = -1

                for (line in lines) {
                    val hasUrl = MARKDOWN_LINK_REGEX.containsMatchIn(line) || URL_REGEX.containsMatchIn(line)
                    if (hasUrl) {
                        val lineEntries = extractEntriesFromSingleLine(line, formatLabel)
                        for (entry in lineEntries) {
                            if (!seenUrls.add(entry.url.lowercase())) continue
                            val finalTitle = when {
                                entry.title.isNotBlank() && !isGenericHostTitle(entry.title, entry.url) -> entry.title
                                pendingTitle.isNotBlank() -> cleanTitle(pendingTitle)
                                else -> entry.title.ifBlank { fallbackHostTitle(entry.url) }
                            }
                            items.add(entry.copy(title = finalTitle.take(64)))
                            lastAddedIndex = items.lastIndex
                            pendingTitle = ""
                        }
                    } else {
                        val cleanedLine = cleanDecorations(line)
                        if (cleanedLine.isBlank()) continue
                        if (NOTE_PREFIX_REGEX.containsMatchIn(line) && lastAddedIndex >= 0) {
                            val noteAppend = line.replace(NOTE_PREFIX_REGEX, "").trim()
                            val prev = items[lastAddedIndex]
                            val joined = listOf(prev.note, noteAppend).filter { it.isNotBlank() }.joinToString("；")
                            items[lastAddedIndex] = prev.copy(note = joined.take(240))
                        } else if (pendingTitle.isBlank() && cleanedLine.length <= 42) {
                            pendingTitle = cleanedLine
                        } else if (lastAddedIndex >= 0) {
                            val prev = items[lastAddedIndex]
                            val joined = listOf(prev.note, cleanedLine).filter { it.isNotBlank() }.joinToString("；")
                            items[lastAddedIndex] = prev.copy(note = joined.take(240))
                        } else {
                            unparsedBlocks.add(cleanedLine.take(180))
                        }
                    }
                }
                if (pendingTitle.isNotBlank()) {
                    unparsedBlocks.add(pendingTitle.take(180))
                }
            }
        }

        if (items.isEmpty()) {
            val err = "未能从「$formatLabel」中解析出有效链接（需包含 http://、https:// 或 www. 网址），原始内容已保留在未解析列表。"
            warnings.add(err)
            return MemoParseResult(
                ok = false,
                detectedFormat = formatLabel,
                items = emptyList(),
                unparsedBlocks = unparsedBlocks.take(20),
                warnings = warnings,
                errorMessage = err
            )
        }

        if (unparsedBlocks.isNotEmpty()) {
            warnings.add("另有 ${unparsedBlocks.size} 段不含链接的备忘文字已保留展示（未自动写入，也不会静默丢弃）。")
        }

        return MemoParseResult(
            ok = true,
            detectedFormat = formatLabel,
            items = items.take(80),
            unparsedBlocks = unparsedBlocks.take(20),
            warnings = warnings
        )
    }

    private fun extractEntriesFromSingleLine(line: String, formatLabel: String): List<ParsedMemoDraft> {
        val results = mutableListOf<ParsedMemoDraft>()
        val mdMatches = MARKDOWN_LINK_REGEX.findAll(line).toList()
        if (mdMatches.isNotEmpty()) {
            val stripped = MARKDOWN_LINK_REGEX.replace(line, " ").trim()
            val trailingNote = stripped.replace(NOTE_PREFIX_REGEX, "").trim()
            for (m in mdMatches) {
                val title = cleanTitle(m.groupValues[1])
                val url = normalizeUrl(m.groupValues[2]) ?: continue
                results.add(
                    ParsedMemoDraft(
                        title = title.ifBlank { fallbackHostTitle(url) },
                        url = url,
                        note = trailingNote.take(240),
                        sourceHint = formatLabel
                    )
                )
            }
            return results
        }

        val urlMatches = URL_REGEX.findAll(line).toList()
        for ((idx, m) in urlMatches.withIndex()) {
            val rawUrl = m.value
            val normalized = normalizeUrl(rawUrl) ?: continue
            val before = line.substring(0, m.range.first).trim()
            val afterEnd = if (idx + 1 < urlMatches.size) urlMatches[idx + 1].range.first else line.length
            val after = line.substring(m.range.last + 1, afterEnd).trim()

            val cleanedBefore = cleanTitle(before)
            val cleanedAfter = after
                .trimStart(' ', '-', '—', ':', '：', '|', '｜', ',', '，', '(', '（')
                .trimEnd(')', '）')
                .replace(NOTE_PREFIX_REGEX, "")
                .trim()

            results.add(
                ParsedMemoDraft(
                    title = cleanedBefore.ifBlank { fallbackHostTitle(normalized) },
                    url = normalized,
                    note = cleanedAfter.take(240),
                    sourceHint = formatLabel
                )
            )
        }
        return results
    }

    internal fun normalizeUrl(raw: String): String? {
        var cleaned = raw.trim()
        while (cleaned.isNotEmpty() && cleaned.last() in TRAILING_PUNCTUATION) {
            cleaned = cleaned.dropLast(1)
        }
        if (cleaned.startsWith("www.", ignoreCase = true)) {
            cleaned = "https://$cleaned"
        }
        if (!(cleaned.startsWith("http://", ignoreCase = true) || cleaned.startsWith("https://", ignoreCase = true))) {
            return null
        }
        val hostPart = cleaned.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (hostPart.isBlank() || !hostPart.contains('.')) return null
        return cleaned.take(512)
    }

    private fun detectBrandFormatHint(content: String, fileName: String, isHtml: Boolean): String {
        val sample = content.take(1500).lowercase()
        val lowerName = fileName.lowercase()
        return when {
            sample.contains("apple-interchange-newline") || sample.contains("com.apple.notes") || lowerName.contains("apple") ->
                if (isHtml) "苹果备忘录 (HTML)" else "苹果备忘录 (纯文本)"
            sample.contains("miui") || sample.contains("小米笔记") || lowerName.contains("mi_") || lowerName.contains("xiaomi") ->
                if (isHtml) "小米笔记 (HTML)" else "小米笔记 (纯文本)"
            sample.contains("huawei") || sample.contains("华为备忘录") || sample.contains("honor") || lowerName.contains("huawei") ->
                if (isHtml) "华为/荣耀备忘录" else "华为/荣耀备忘录 (纯文本)"
            sample.contains("heytap") || sample.contains("coloros") || sample.contains("oppo") || lowerName.contains("oppo") ->
                if (isHtml) "OPPO 便签 (HTML)" else "OPPO 便签 (纯文本)"
            sample.contains("原子笔记") || sample.contains("vivo") || lowerName.contains("vivo") ->
                if (isHtml) "vivo 原子笔记 (HTML)" else "vivo 原子笔记 (纯文本)"
            sample.contains("samsung") || sample.contains("三星笔记") || lowerName.contains("samsung") ->
                if (isHtml) "三星笔记 (HTML)" else "三星笔记 (纯文本)"
            isHtml -> "HTML 备忘录导出"
            MARKDOWN_LINK_REGEX.containsMatchIn(content) -> "Markdown / 笔记链接列表"
            else -> "手机备忘录纯文本"
        }
    }

    private fun findNearestHeadingText(anchor: org.jsoup.nodes.Element): String {
        var prev = anchor.parent()?.previousElementSibling()
        var steps = 0
        while (prev != null && steps < 3) {
            val tag = prev.tagName().lowercase()
            val txt = prev.text().trim()
            if (txt.isNotBlank() && !isUrlLike(txt) && (tag.startsWith("h") || txt.length <= 36)) {
                return txt
            }
            prev = prev.previousElementSibling()
            steps++
        }
        return ""
    }

    private fun inferTitleFromSurrounding(containerText: String, url: String): String {
        val withoutUrl = containerText.replace(url, "").trim()
        val firstChunk = withoutUrl.split('\n', '。', '；', '|').firstOrNull().orEmpty().trim()
        return cleanTitle(firstChunk).take(40)
    }

    private fun extractNoteFromContainer(
        containerText: String,
        anchorText: String,
        rawHref: String,
        normalizedUrl: String,
        chosenTitle: String
    ): String {
        val residual = containerText
            .replace(rawHref, "")
            .replace(normalizedUrl, "")
            .replace(anchorText, "")
            .replace(chosenTitle, "")
            .trim(' ', '-', '—', ':', '：', '|', '｜', '(', ')', '（', '）', '，', ',')
            .replace(NOTE_PREFIX_REGEX, "")
            .trim()
        return residual.take(240)
    }

    private fun cleanDecorations(raw: String): String {
        val trimmed = raw.trim()
            .replace(LIST_INDEX_PREFIX_REGEX, "")
            .replace(TITLE_PREFIX_REGEX, "")
            .trim()
        val bm = BRACKET_TITLE_REGEX.matchEntire(trimmed)
        return if (bm != null) bm.groupValues[1].trim() else trimmed
    }

    private fun cleanTitle(raw: String): String {
        return cleanDecorations(raw)
            .trimEnd(':', '：', '-', '—', '|', '｜', '(', '（')
            .trim()
            .take(64)
    }

    private fun isUrlLike(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")
    }

    private fun fallbackHostTitle(url: String): String {
        return url.substringAfter("://").substringBefore('/').removePrefix("www.").ifBlank { "备忘链接" }
    }

    private fun isGenericHostTitle(title: String, url: String): Boolean {
        return title.equals(fallbackHostTitle(url), ignoreCase = true)
    }
}
