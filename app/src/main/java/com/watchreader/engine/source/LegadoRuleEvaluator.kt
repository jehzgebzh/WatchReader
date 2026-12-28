package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URI

/**
 * Pure-Kotlin evaluator for Legado (阅读) book source rules with sandboxed `@js:` / `<js>` support.
 * Supports:
 * - Sandboxed Rhino JS blocks (`<js>...</js>` pre/post stages and `@js:` suffixes)
 * - JSONPath expressions (`$.data.list[*]`, `$.name`, `data.items[0].title`)
 * - Jsoup CSS selectors & Legado shorthand (`class.xxx.0@tag.a.0@text`, `id.content@textNodes`, `text.目录@href`)
 * - Fallback chaining (`ruleA || ruleB`) and concatenation (`ruleA && ruleB`)
 * - Regex post-processing (`##pattern##replacement` or `##pattern`)
 */
object LegadoRuleEvaluator {

    data class SplitJsRule(
        val preScripts: List<String>,
        val coreRule: String,
        val postScripts: List<String>
    ) {
        val hasJs: Boolean get() = preScripts.isNotEmpty() || postScripts.isNotEmpty()
    }

    private val JS_TAG_REGEX = Regex("""<js>([\s\S]*?)</js>""", RegexOption.IGNORE_CASE)

    fun containsJsScript(rawJson: String): Boolean {
        return rawJson.contains("@js:", ignoreCase = true) ||
            rawJson.contains("<js>", ignoreCase = true)
    }

    /**
     * `@js:` and `<js>` rule scripts and interactive login/cookie sources are now natively supported.
     * Flag only constructs that strictly require headless WebView rendering during background scraping.
     */
    fun containsUnsupportedJs(rawJson: String): Boolean {
        return rawJson.contains("'webView': true", ignoreCase = true) ||
            rawJson.contains("\"webView\": true", ignoreCase = true) ||
            rawJson.contains("\"webView\":true", ignoreCase = true)
    }

    /**
     * Splits a Legado rule into leading `<js>...</js>` pre-processors, static selector core,
     * and trailing `@js:...` / `<js>...</js>` post-processors.
     */
    fun splitRuleAndJs(rawRule: String?): SplitJsRule {
        val trimmed = rawRule?.trim().orEmpty()
        if (trimmed.isEmpty()) return SplitJsRule(emptyList(), "", emptyList())

        // Whole rule is pure @js:
        if (trimmed.startsWith("@js:", ignoreCase = true)) {
            return SplitJsRule(
                preScripts = emptyList(),
                coreRule = "",
                postScripts = listOf(trimmed.substring(4).trim())
            )
        }

        val preScripts = mutableListOf<String>()
        val postScripts = mutableListOf<String>()
        var working = trimmed

        // Extract leading <js>...</js> blocks
        while (true) {
            val match = JS_TAG_REGEX.find(working)
            if (match != null && match.range.first == 0) {
                preScripts.add(match.groupValues[1].trim())
                working = working.substring(match.range.last + 1).trim()
            } else {
                break
            }
        }

        // Extract trailing @js:... block
        val atJsIdx = working.indexOf("@js:", ignoreCase = true)
        if (atJsIdx >= 0) {
            postScripts.add(working.substring(atJsIdx + 4).trim())
            working = working.substring(0, atJsIdx).trim()
        }

        // Extract any remaining trailing <js>...</js> blocks
        val remainingTags = JS_TAG_REGEX.findAll(working).toList()
        if (remainingTags.isNotEmpty()) {
            for (m in remainingTags) {
                postScripts.add(m.groupValues[1].trim())
            }
            working = JS_TAG_REGEX.replace(working, "").trim()
        }

        return SplitJsRule(
            preScripts = preScripts.filter { it.isNotBlank() },
            coreRule = working,
            postScripts = postScripts.filter { it.isNotBlank() }
        )
    }

    /**
     * Splits `"https://host/search,{'method':'POST','body':'...'}"` into URL + leniently parsed options JSON.
     */
    fun splitUrlAndOptions(urlSpec: String): Pair<String, com.google.gson.JsonObject?> {
        val trimmed = urlSpec.trim()
        val optionSplit = trimmed.indexOf(",{")
        if (optionSplit < 0) return trimmed to null
        val urlPart = trimmed.substring(0, optionSplit).trim()
        val optPart = trimmed.substring(optionSplit + 1).trim()
        return urlPart to LegadoJsEngine.parseLenientJsonObject(optPart)
    }

    /**
     * Runs leading `<js>...</js>` blocks on raw response text prior to HTML/JSON parsing.
     */
    fun applyPreJs(
        rawText: String,
        splitRule: SplitJsRule,
        jsContext: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        if (splitRule.preScripts.isEmpty()) return rawText
        var current = rawText
        for (script in splitRule.preScripts) {
            current = LegadoJsEngine.eval(
                script = script,
                jsContext = jsContext.copy(result = current),
                cookieJar = cookieJar
            )
        }
        return current
    }

    /**
     * Runs trailing `@js:` / `<js>...</js>` post-processing scripts on an extracted string value.
     */
    fun applyPostJs(
        extracted: String,
        splitRule: SplitJsRule,
        jsContext: LegadoJsContext,
        cookieJar: LegadoCookieJsBinding
    ): String {
        if (splitRule.postScripts.isEmpty()) return extracted
        var current = extracted
        for (script in splitRule.postScripts) {
            current = LegadoJsEngine.eval(
                script = script,
                jsContext = jsContext.copy(result = current),
                cookieJar = cookieJar
            )
        }
        return current
    }

    fun resolveUrl(baseUrl: String, rawUrl: String): String {
        val cleaned = rawUrl.trim()
        if (cleaned.isEmpty()) return ""
        if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            return cleaned
        }
        if (cleaned.startsWith("//")) {
            val scheme = baseUrl.substringBefore("://", "https")
            return "$scheme:$cleaned"
        }
        return runCatching {
            URI(baseUrl).resolve(cleaned).toString()
        }.getOrDefault(cleaned)
    }

    fun tryParseJson(text: String): JsonElement? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
        return runCatching { JsonParser.parseString(trimmed) }.getOrNull()
    }

    fun selectJsonList(root: JsonElement, rule: String?): List<JsonElement> {
        if (rule.isNullOrBlank()) return emptyList()
        for (alt in splitAlternatives(rule)) {
            val path = alt.substringBefore("##").trim().removePrefix("@json:").trim()
            val items = evaluateJsonPathList(root, path)
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    private val MUSTACHE_REGEX = Regex("""\{\{([\s\S]*?)\}\}""")

    fun evalJsonString(node: JsonElement, rule: String?, baseUrl: String = ""): String {
        if (rule.isNullOrBlank()) return ""
        val split = splitRuleAndJs(rule)
        val staticRule = split.coreRule
        if (staticRule.isEmpty()) return ""
        if (staticRule.contains("{{") && staticRule.contains("}}")) {
            val interpolated = MUSTACHE_REGEX.replace(staticRule) { m ->
                val expr = m.groupValues[1].trim()
                when {
                    expr == "baseUrl" -> baseUrl
                    else -> evalJsonString(node, expr, baseUrl)
                }
            }.trim()
            if (interpolated.isNotBlank()) return interpolated
        }
        for (alt in splitAlternatives(staticRule)) {
            val concatParts = splitTopLevelAnd(alt)
            if (concatParts.size > 1) {
                val joined = concatParts.mapNotNull { part ->
                    evalSingleJsonAlt(node, part).takeIf { it.isNotBlank() }
                }.joinToString(" · ").trim()
                if (joined.isNotBlank()) return joined
            } else {
                val single = evalSingleJsonAlt(node, alt)
                if (single.isNotBlank()) return single
            }
        }
        return ""
    }

    private fun evalSingleJsonAlt(node: JsonElement, alt: String): String {
        val (expr, regexParts) = splitRegex(alt)
        val cleanExpr = expr.removePrefix("@json:").trim()
        val values = evaluateJsonPathList(node, cleanExpr)
        val raw = values.mapNotNull { el ->
            when {
                el.isJsonNull -> null
                el.isJsonPrimitive -> el.asString
                else -> el.toString()
            }
        }.joinToString("\n").trim()
        return applyRegexParts(raw, regexParts)
    }

    fun selectHtmlElements(root: Element, rule: String?): List<Element> {
        if (rule.isNullOrBlank()) return emptyList()
        val staticRule = splitRuleAndJs(rule).coreRule
        for (alt in splitAlternatives(staticRule)) {
            val clean = alt.substringBefore("##").removePrefix("@css:").trim()
            if (clean.isEmpty()) continue
            val elements = when {
                clean.contains("%%") -> {
                    val groups = clean.split("%%").map { part ->
                        val p = part.trim().removePrefix("@css:").trim()
                        if (p.isEmpty()) emptyList() else traverseHtmlChain(listOf(root), p.split('@'))
                    }
                    interleaveLists(groups)
                }
                clean.contains("&&") -> {
                    val merged = mutableListOf<Element>()
                    for (part in clean.split("&&")) {
                        val p = part.trim().removePrefix("@css:").trim()
                        if (p.isNotEmpty()) {
                            merged.addAll(traverseHtmlChain(listOf(root), p.split('@')))
                        }
                    }
                    merged
                }
                else -> traverseHtmlChain(listOf(root), clean.split('@'))
            }
            if (elements.isNotEmpty()) return elements
        }
        return emptyList()
    }

    fun evalHtmlString(root: Element, rule: String?, baseUrl: String = ""): String {
        if (rule.isNullOrBlank()) return ""
        val staticRule = splitRuleAndJs(rule).coreRule
        if (staticRule.isEmpty()) return ""
        if (staticRule.contains("{{") && staticRule.contains("}}")) {
            val interpolated = MUSTACHE_REGEX.replace(staticRule) { m ->
                val expr = m.groupValues[1].trim()
                when {
                    expr == "baseUrl" -> baseUrl
                    expr.startsWith("@@") -> evalHtmlString(root, expr.removePrefix("@@"), baseUrl)
                    expr.startsWith("@") -> evalHtmlString(root, expr.removePrefix("@"), baseUrl)
                    else -> evalHtmlString(root, expr, baseUrl)
                }
            }.trim()
            if (interpolated.isNotBlank()) return interpolated
        }
        for (alt in splitAlternatives(staticRule)) {
            val concatParts = splitTopLevelAnd(alt)
            if (concatParts.size > 1) {
                val joined = concatParts.mapNotNull { part ->
                    evalSingleHtmlAlt(root, part).takeIf { it.isNotBlank() }
                }.joinToString(" · ").trim()
                if (joined.isNotBlank()) return joined
            } else {
                val single = evalSingleHtmlAlt(root, alt)
                if (single.isNotBlank()) return single
            }
        }
        return ""
    }

    private fun evalSingleHtmlAlt(root: Element, alt: String): String {
        val (rawExpr, regexParts) = splitRegex(alt)
        val expr = rawExpr.removePrefix("@css:").trim()
        if (expr.isEmpty()) return ""

        val parts = expr.split('@').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""

        val knownExtractors = setOf("text", "textnodes", "owntext", "html", "all", "href", "src", "content", "title", "alt", "data-original", "data-src")
        val lastLower = parts.last().lowercase()
        val hasExplicitExtractor = parts.size >= 2 || lastLower in knownExtractors

        val selectorParts = if (hasExplicitExtractor && parts.size > 1) parts.dropLast(1)
        else if (parts.size == 1 && lastLower in knownExtractors) emptyList()
        else parts
        val extractor = if (hasExplicitExtractor) parts.last() else "text"

        val targets = if (selectorParts.isEmpty()) {
            listOf(root)
        } else {
            traverseHtmlChain(listOf(root), selectorParts)
        }
        if (targets.isEmpty()) return ""

        val extracted = extractAttribute(targets, extractor)
        return applyRegexParts(extracted, regexParts)
    }

    private fun extractAttribute(elements: List<Element>, extractor: String): String {
        val raw = when (extractor.lowercase()) {
            "text" -> elements.joinToString("\n") { it.text().trim() }.trim()
            "owntext" -> elements.joinToString("\n") { it.ownText().trim() }.trim()
            "textnodes" -> elements.flatMap { el ->
                el.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }
            }.joinToString("\n")
            "html", "all" -> elements.joinToString("\n") { it.html() }.trim()
            "href" -> elements.firstNotNullOfOrNull { el ->
                el.attr("href").takeIf { it.isNotBlank() }
            }.orEmpty()
            "src" -> elements.firstNotNullOfOrNull { el ->
                el.attr("data-original").takeIf { it.isNotBlank() }
                    ?: el.attr("data-src").takeIf { it.isNotBlank() }
                    ?: el.attr("src").takeIf { it.isNotBlank() }
            }.orEmpty()
            else -> elements.firstNotNullOfOrNull { el ->
                el.attr(extractor).takeIf { it.isNotBlank() }
            }.orEmpty()
        }
        return raw.replace("\uFEFF", "").replace("\u00A0", " ").trim()
    }

    private fun traverseHtmlChain(start: List<Element>, segments: List<String>): List<Element> {
        var current = start
        for (seg in segments) {
            val s = seg.trim()
            if (s.isEmpty()) continue
            val next = mutableListOf<Element>()
            for (el in current) {
                next.addAll(selectSingleSegment(el, s))
            }
            current = next
            if (current.isEmpty()) break
        }
        return current
    }

    private fun selectSingleSegment(el: Element, seg: String): List<Element> {
        // Support Legado shorthand: class.foo.0 / tag.a.1 / tag.tr!0 / tag.dd[0:20] / id.content / text.完整目录 / children
        if (seg.equals("children", ignoreCase = true)) {
            return el.children().toList()
        }
        if (seg.startsWith("text.")) {
            val needle = seg.removePrefix("text.").trim()
            if (needle.isEmpty()) return emptyList()
            return el.allElements.filter { it.ownText().contains(needle) || it.text().trim() == needle }
        }

        // Parse Legado exclude suffix (`!0`, `!0:1`, `!-1`) or bracket slice (`[0:5]`, `[-1]`, `[0,2]`)
        val (baseWithoutFilter, filterSpec) = splitIndexFilter(seg)
        val (selectorExpr, dotIndexSuffix) = parseIndexSuffix(baseWithoutFilter)

        val cssQuery = when {
            selectorExpr.startsWith("class.") -> {
                val cls = selectorExpr.removePrefix("class.").trim().split(Regex("""\s+""")).filter { it.isNotBlank() }.joinToString(".")
                if (cls.isEmpty()) "" else ".$cls"
            }
            selectorExpr.startsWith("id.") -> {
                "#${selectorExpr.removePrefix("id.").trim()}"
            }
            selectorExpr.startsWith("tag.") -> {
                selectorExpr.removePrefix("tag.").trim()
            }
            else -> selectorExpr
        }
        if (cssQuery.isBlank()) return emptyList()

        val matched: List<Element> = runCatching { el.select(cssQuery).toList() }.getOrElse { emptyList() }
        if (matched.isEmpty()) return emptyList()

        val afterDot = if (dotIndexSuffix != null) {
            val resolvedIdx = if (dotIndexSuffix < 0) matched.size + dotIndexSuffix else dotIndexSuffix
            if (resolvedIdx in matched.indices) listOf(matched[resolvedIdx]) else emptyList()
        } else {
            matched
        }
        return if (filterSpec != null) applyIndexFilter(afterDot, filterSpec) else afterDot
    }

    private data class IndexFilterSpec(val exclude: Boolean, val expr: String)

    private fun splitIndexFilter(seg: String): Pair<String, IndexFilterSpec?> {
        // Check trailing `!indices` (e.g. tag.tr!0 or class.list!0:1)
        val bangIdx = seg.indexOf('!')
        if (bangIdx > 0 && !seg.substring(0, bangIdx).contains('[')) {
            val expr = seg.substring(bangIdx + 1).trim()
            if (expr.isNotEmpty() && expr.all { it.isDigit() || it == ':' || it == ',' || it == '-' }) {
                return seg.substring(0, bangIdx).trim() to IndexFilterSpec(exclude = true, expr = expr)
            }
        }
        // Check trailing bracket slice `[0:5]`, `[!0:1]`, `[-1]`, `[0,2]` (not CSS attribute selectors containing `=`)
        if (seg.endsWith(']')) {
            val openIdx = seg.lastIndexOf('[')
            if (openIdx > 0) {
                val inside = seg.substring(openIdx + 1, seg.length - 1).trim()
                if (inside.isNotEmpty() && !inside.contains('=')) {
                    val isExclude = inside.startsWith('!')
                    val expr = inside.removePrefix("!").trim()
                    if (expr.isNotEmpty() && expr.all { it.isDigit() || it == ':' || it == ',' || it == '-' }) {
                        return seg.substring(0, openIdx).trim() to IndexFilterSpec(exclude = isExclude, expr = expr)
                    }
                }
            }
        }
        return seg to null
    }

    private fun applyIndexFilter(items: List<Element>, spec: IndexFilterSpec): List<Element> {
        if (items.isEmpty()) return emptyList()
        val n = items.size
        val selectedIndices = LinkedHashSet<Int>()

        for (token in spec.expr.split(',')) {
            val part = token.trim()
            if (part.isEmpty()) continue
            if (part.contains(':')) {
                val bounds = part.split(':')
                val rawStart = bounds.getOrNull(0)?.trim()?.toIntOrNull()
                val rawEnd = bounds.getOrNull(1)?.trim()?.toIntOrNull()
                val step = bounds.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it != 0 } ?: 1
                val start = resolveSliceIndex(rawStart ?: 0, n)
                // In Legado `!0:1` excludes indices 0 and 1 (inclusive end when exclude or bracket range)
                val endInclusive = if (rawEnd == null) {
                    n - 1
                } else {
                    resolveSliceIndex(rawEnd, n).coerceAtMost(n - 1)
                }
                if (step > 0 && start <= endInclusive) {
                    var i = start
                    while (i <= endInclusive) {
                        if (i in 0 until n) selectedIndices.add(i)
                        i += step
                    }
                }
            } else {
                val rawIdx = part.toIntOrNull() ?: continue
                val resolved = if (rawIdx < 0) n + rawIdx else rawIdx
                if (resolved in 0 until n) selectedIndices.add(resolved)
            }
        }

        return if (spec.exclude) {
            items.filterIndexed { index, _ -> index !in selectedIndices }
        } else {
            selectedIndices.mapNotNull { idx -> items.getOrNull(idx) }
        }
    }

    private fun resolveSliceIndex(raw: Int, size: Int): Int {
        val resolved = if (raw < 0) size + raw else raw
        return resolved.coerceIn(0, size)
    }

    private fun interleaveLists(groups: List<List<Element>>): List<Element> {
        val maxLen = groups.maxOfOrNull { it.size } ?: return emptyList()
        val out = mutableListOf<Element>()
        for (i in 0 until maxLen) {
            for (g in groups) {
                if (i < g.size) out.add(g[i])
            }
        }
        return out
    }

    private fun splitTopLevelAnd(expr: String): List<String> {
        // Avoid splitting `&&` that appears inside a `##regex` suffix
        val hashIdx = expr.indexOf("##")
        val target = if (hashIdx >= 0) expr.substring(0, hashIdx) else expr
        if (!target.contains("&&")) return listOf(expr)
        val suffix = if (hashIdx >= 0) expr.substring(hashIdx) else ""
        val parts = target.split("&&").map { it.trim() }.filter { it.isNotEmpty() }
        return if (parts.size <= 1) listOf(expr)
        else parts.mapIndexed { idx, p -> if (idx == parts.lastIndex) p + suffix else p }
    }

    private fun parseIndexSuffix(seg: String): Pair<String, Int?> {
        // Matches e.g. "class.item.0", "tag.a.-1", "li.0"
        val dotIdx = seg.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < seg.lastIndex) {
            val maybeNum = seg.substring(dotIdx + 1).toIntOrNull()
            if (maybeNum != null) {
                return seg.substring(0, dotIdx) to maybeNum
            }
        }
        return seg to null
    }

    private fun evaluateJsonPathList(root: JsonElement, rawPath: String): List<JsonElement> {
        val cleaned = rawPath.trim().removePrefix("$").removePrefix(".")
        if (cleaned.isEmpty()) {
            return if (root.isJsonArray) root.asJsonArray.toList() else listOf(root)
        }

        var current = listOf(root)
        // Tokenize by '.' while keeping bracket indices like list[0] or list[*]
        val segments = cleaned.split('.').filter { it.isNotBlank() }
        for (segment in segments) {
            val bracketStart = segment.indexOf('[')
            val keyName = if (bracketStart >= 0) segment.substring(0, bracketStart) else segment
            val indexExpr = if (bracketStart >= 0 && segment.endsWith(']')) {
                segment.substring(bracketStart + 1, segment.length - 1)
            } else {
                null
            }

            val next = mutableListOf<JsonElement>()
            for (item in current) {
                val stepped: List<JsonElement> = when {
                    keyName.isEmpty() -> listOf(item)
                    item.isJsonObject -> {
                        val member = item.asJsonObject.get(keyName)
                        if (member != null && !member.isJsonNull) listOf(member) else emptyList()
                    }
                    item.isJsonArray -> {
                        item.asJsonArray.mapNotNull { el ->
                            if (el.isJsonObject) el.asJsonObject.get(keyName) else null
                        }.filter { !it.isJsonNull }
                    }
                    else -> emptyList()
                }

                for (s in stepped) {
                    when {
                        indexExpr == "*" || indexExpr == "" -> {
                            if (s.isJsonArray) next.addAll(s.asJsonArray) else next.add(s)
                        }
                        indexExpr != null -> {
                            val idx = indexExpr.toIntOrNull()
                            if (idx != null && s.isJsonArray) {
                                val arr = s.asJsonArray
                                val resolved = if (idx < 0) arr.size() + idx else idx
                                if (resolved in 0 until arr.size()) next.add(arr[resolved])
                            }
                        }
                        else -> {
                            next.add(s)
                        }
                    }
                }
            }
            current = next
            if (current.isEmpty()) break
        }

        // If the final node is a single JsonArray, unwrap it for list queries
        return if (current.size == 1 && current[0].isJsonArray) {
            current[0].asJsonArray.toList()
        } else {
            current
        }
    }

    private fun splitAlternatives(rule: String): List<String> {
        return rule.split("||").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun splitRegex(expr: String): Pair<String, List<String>> {
        val parts = expr.split("##")
        return parts.first().trim() to parts.drop(1)
    }

    private fun applyRegexParts(input: String, regexParts: List<String>): String {
        if (input.isEmpty() || regexParts.isEmpty()) return input
        val pattern = regexParts.getOrNull(0).orEmpty()
        val replacement = regexParts.getOrNull(1).orEmpty()
        val onlyFirst = regexParts.size >= 3 && regexParts[2].isEmpty()
        if (pattern.isEmpty()) return input
        return runCatching {
            val regex = Regex(pattern)
            if (onlyFirst) {
                regex.replaceFirst(input, replacement).trim()
            } else {
                regex.replace(input, replacement).trim()
            }
        }.getOrDefault(input)
    }
}
