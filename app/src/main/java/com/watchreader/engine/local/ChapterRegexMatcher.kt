package com.watchreader.engine.local

/**
 * Smart chapter heading recognizer & classifier (v2.0.0).
 * Recognizes diverse Chinese/English/numbered heading formats while actively filtering out
 * dialogue lines, narration sentences, and noisy non-headings.
 */
object ChapterRegexMatcher {

    /** Priority tier: 2 = strong explicit chapter heading, 1 = secondary numbered/section heading */
    data class HeadingMatch(
        val cleanTitle: String,
        val priority: Int
    )

    private val leadingDecorRegex = Regex("""^[\s\u3000★☆●◆■□▪▫※\-—_=+·•]+""")
    private val bracketPrefixRegex = Regex("""^[【\[《（(]([^】\]》）)]+)[】\]》）)]\s*(.*)$""")

    // Tier 2: Unambiguous chapter / volume / prologue markers
    private val strongPatterns = listOf(
        // Optional prefix like "正文 " or "卷一 " followed by "第X章/回/节/卷/部/篇/集/幕/话"
        Regex("""^(?:(?:正文|外传|番外|卷[0-9零〇一二三四五六七八九十百千万两]+)\s+)?第\s*[0-9零〇一二三四五六七八九十百千万两]+\s*[章回节卷部篇集幕话折](?:[\s：:.\-—·、,，!！?？].*)?$"""),
        // "卷一 标题" / "上卷 标题" / "第一卷"
        Regex("""^(?:上|中|下|前|后)?卷\s*[0-9零〇一二三四五六七八九十百千万两]+(?:[\s：:.\-—·、].*)?$"""),
        // Named structural sections (standalone or followed by separator + short title)
        Regex("""^(楔子|序章|序言|序幕|自序|前言|引子|引言|导言|尾声|终章|大结局|后记|跋|番外(?:[0-9一二三四五六七八九十]+)?)(?:[\s：:.\-—·、]+.{1,28})?$"""),
        // English chapter styles: Chapter 1 / CHAPTER IV / Part 2 / Book One
        Regex("""^(?:Chapter|CHAPTER|Part|PART|Book|BOOK|Section|SECTION|Act|ACT)\s+[0-9IVXLCDM]+(?:[\s:.\-—]+.{1,40})?$"""),
        Regex("""^(?:Prologue|Epilogue|Introduction|Preface|Afterword)(?:[\s:.\-—]+.{1,36})?$""", RegexOption.IGNORE_CASE)
    )

    // Tier 1: Numbered headings ("001 标题", "1. 标题", "1、标题", "一、标题", "（一）标题")
    private val secondaryPatterns = listOf(
        Regex("""^(?:0*[1-9][0-9]{0,3})\s*[.、:：\-\s]\s*\S.{0,30}$"""),
        Regex("""^[一二三四五六七八九十百千]{1,4}[、.．]\s*\S.{0,30}$"""),
        Regex("""^[（(][0-9一二三四五六七八九十]{1,4}[）)]\s*\S.{0,30}$""")
    )

    // Dialogue & sentence rejection guards
    private val quoteOpenChars = setOf('“', '「', '『', '"', '\'', '‘')
    private val sentenceEndChars = setOf('。', '，', ',', '；', ';', '”', '」', '』', '：', ':')
    private val bodyNarrationKeywords = listOf(
        "说道", "问道", "笑道", "喊道", "回答", "看着", "觉得", "心想",
        "虽然", "但是", "因为", "所以", "如果", "可是", "然而", "已经", "正在"
    )

    fun isChapterHeading(line: String): Boolean = matchHeading(line) != null

    fun matchHeading(line: String): HeadingMatch? {
        val raw = line.trim()
        if (raw.isEmpty() || raw.length > 52) return null

        // Reject lines starting with dialogue quotes or indented quotation dialogue
        if (raw.first() in quoteOpenChars) return null

        // Strip mild decorative bullets (e.g. "☆、第1章 启程" -> "第1章 启程")
        var candidate = raw.replace(leadingDecorRegex, "").trim()
        if (candidate.startsWith("、") || candidate.startsWith(".")) {
            candidate = candidate.substring(1).trim()
        }
        val bracketMatch = bracketPrefixRegex.matchEntire(candidate)
        val testText = if (bracketMatch != null) {
            val head = bracketMatch.groupValues[1].trim()
            val tail = bracketMatch.groupValues[2].trim()
            if (tail.isNotEmpty()) "$head $tail" else head
        } else {
            candidate
        }
        if (testText.isEmpty() || testText.length > 44) return null

        // Reject prose sentences (ending in period/comma/quote or containing multiple clauses)
        if (testText.last() in sentenceEndChars) return null
        val commaCount = testText.count { it == '，' || it == ',' || it == '。' }
        if (commaCount >= 2) return null

        // Check strong unambiguous patterns first
        if (strongPatterns.any { it.matches(testText) }) {
            // Even for strong prefixes like "前言...", reject if it reads like a full narration sentence
            if (testText.length > 22 && bodyNarrationKeywords.any { testText.contains(it) }) {
                return null
            }
            return HeadingMatch(cleanTitle = testText, priority = 2)
        }

        // Check secondary numbered patterns with stricter prose guards
        if (testText.length <= 32 && secondaryPatterns.any { it.matches(testText) }) {
            if (testText.contains('。') || testText.contains('？') || testText.contains('！')) return null
            if (bodyNarrationKeywords.any { testText.contains(it) }) return null
            // Reject dates/years like "2024年..." or numbers followed by measure words ("100 万元")
            if (Regex("""^\d{4}\s*年""").containsMatchIn(testText)) return null
            if (Regex("""^\d+\s*(万|亿|千|百|余|多|元|块|斤|米|公里|分钟|小时|天|月|年|岁|个|只|件|次|步|倍)""").containsMatchIn(testText)) {
                return null
            }
            return HeadingMatch(cleanTitle = testText, priority = 1)
        }

        return null
    }
}
