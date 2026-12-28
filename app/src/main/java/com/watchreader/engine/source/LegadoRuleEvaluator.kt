package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.nodes.Element
import java.net.URI

/**
 * Pure-Kotlin evaluator for Legado (阅读 2.0 / 3.0) book source rules with sandboxed `@js:` / `<js>` support.
 * Supports:
 * - Sandboxed Rhino JS blocks (`<js>...</js>` pre/post stages and `@js:` suffixes)
 * - XPath expressions (`@XPath:`, `//div[@class='book']//a/@href`, `[contains(@class,'x')]`, `[1]`, `[last()]`, `[position()>1]`)
 * - Advanced JSONPath (`$.data.list[*]`, `$..title`, `$.items[0:20]`, `$['key']`, `[?(@.status=='1')]`)
 * - Jsoup CSS selectors & Legado shorthand (`class.xxx.0@tag.a.0@text`, `id.content@textNodes`, `text.目录@href`, `children`, `!0:1`, `[0:5]`)
 * - Reverse list prefix (`-class.list@tag.a`, `-$.data.chapters[*]`) and `+` explicit order prefix
 * - AllInOne regex list (`:regex`) with `$1`/`$2` capture-group extraction
 * - Variable passing (`@put:{k:rule}` / `@get:{k}`)
 * - Fallback chaining (`||`), concatenation (`&&`), interleaving (`%%`), and regex post-processing (`##pat##rep` and `##pat##rep###` first-match-only)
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
    private val PUT_BLOCK_REGEX = Regex("""@put:\s*\{([^{}]*)\}""", RegexOption.IGNORE_CASE)
    private val GET_TOKEN_REGEX = Regex("""@get:\s*\{([^{}]+)\}""", RegexOption.IGNORE_CASE)
    private val PURE_GET_REGEX = Regex("""^\s*@get:\s*\{([^{}]+)\}\s*$""", RegexOption.IGNORE_CASE)
    private val CAPTURE_GROUP_REF_REGEX = Regex("""\$(\d+)""")
    private val JSON_FILTER_CMP_REGEX = Regex("""@\.([\w-]+)\s*(==|!=|>|<|>=|<=)\s*['"]?([^'"]+)['"]?""")
    private val JSON_FILTER_KEY_REGEX = Regex("""@\.([\w-]+)""")

    /**
     * Replaces `{{ ... }}` blocks while respecting nested `{ ... }` pairs (e.g. `{{@get:{bid}}}`
     * or JS object literals inside mustache expressions).
     */
    internal fun replaceMustacheBlocks(input: String, transform: (String) -> String): String {
        if (!input.contains("{{")) return input
        val sb = StringBuilder(input.length)
        var i = 0
        val n = input.length
        while (i < n) {
            if (i + 1 < n && input[i] == '{' && input[i + 1] == '{') {
                var j = i + 2
                var braceDepth = 0
                var closeIdx = -1
                while (j < n) {
                    val ch = input[j]
                    if (ch == '{') {
                        braceDepth++
                        j++
                    } else if (ch == '}') {
                        if (braceDepth == 0 && j + 1 < n && input[j + 1] == '}') {
                            closeIdx = j
                            break
                        }
                        if (braceDepth > 0) braceDepth--
                        j++
                    } else {
                        j++
                    }
                }
                if (closeIdx >= 0) {
                    val expr = input.substring(i + 2, closeIdx)
                    sb.append(transform(expr))
                    i = closeIdx + 2
                    continue
                }
            }
            sb.append(input[i])
            i++
        }
        return sb.toString()
    }

    fun containsJsScript(rawJson: String): Boolean {
        return rawJson.contains("@js:", ignoreCase = true) ||
            rawJson.contains("<js>", ignoreCase = true)
    }

    /**
     * `@js:` and `<js>` rule scripts, XPath, AllInOne regex, and interactive login/cookie sources
     * are natively supported. Only flag constructs that strictly require headless WebView JS DOM rendering.
     */
    fun containsUnsupportedJs(rawJson: String): Boolean {
        return rawJson.contains("'webView': true", ignoreCase = true) ||
            rawJson.contains("\"webView\": true", ignoreCase = true) ||
            rawJson.contains("\"webView\":true", ignoreCase = true)
    }

    fun isReverseListRule(rawRule: String?): Boolean {
        val core = splitRuleAndJs(rawRule).coreRule.trim()
        return core.startsWith("-") && !core.startsWith("--") && core.length > 1
    }

    fun isAllInOneRegexRule(rawRule: String?): Boolean {
        val core = stripOrderPrefix(splitRuleAndJs(rawRule).coreRule).trim()
        return core.startsWith(":") && core.length > 1
    }

    internal fun stripOrderPrefix(rule: String): String {
        val t = rule.trim()
        return when {
            t.startsWith("-") && !t.startsWith("--") && t.length > 1 -> t.substring(1).trim()
            t.startsWith("+") && t.length > 1 -> t.substring(1).trim()
            else -> t
        }
    }

    internal fun isXPathExpression(expr: String): Boolean {
        val t = expr.trim()
        if (t.startsWith("@xpath:", ignoreCase = true)) return true
        if (t.startsWith("//") || t.startsWith("./") || t.startsWith("/html") || t.startsWith("/body")) return true
        if (t.startsWith("(") && (t.contains("//") || t.contains("/@"))) return true
        return false
    }

    /**
     * Extracts and evaluates any `@put:{k1:rule1, k2:rule2}` directives embedded in [rule],
     * storing evaluated values into [vars], and returns the rule with `@put:{...}` stripped.
     */
    fun extractAndEvalPuts(
        rule: String,
        vars: MutableMap<String, String>,
        evaluator: (String) -> String
    ): String {
        if (!rule.contains("@put:", ignoreCase = true)) return rule
        var cleaned = rule
        for (match in PUT_BLOCK_REGEX.findAll(rule).toList()) {
            val body = match.groupValues[1].trim()
            val obj = LegadoJsEngine.parseLenientJsonObject("{$body}")
            if (obj != null) {
                for ((k, v) in obj.entrySet()) {
                    if (v.isJsonPrimitive) {
                        val subRule = v.asString.trim()
                        if (subRule.isNotEmpty()) {
                            val evaluated = evaluator(subRule)
                            if (evaluated.isNotBlank()) vars[k] = evaluated
                        }
                    }
                }
            } else {
                // Fallback simple key:value parser for unquoted Legado rules containing colons
                for (pair in body.split(',')) {
                    val colon = pair.indexOf(':')
                    if (colon > 0) {
                        val k = pair.substring(0, colon).trim().trim('"', '\'')
                        val subRule = pair.substring(colon + 1).trim().trim('"', '\'')
                        if (k.isNotEmpty() && subRule.isNotEmpty()) {
                            val evaluated = evaluator(subRule)
                            if (evaluated.isNotBlank()) vars[k] = evaluated
                        }
                    }
                }
            }
            cleaned = cleaned.replace(match.value, "")
        }
        return cleaned.trim()
    }

    /**
     * Replaces `@get:{varName}` tokens in a rule or extracted string using [vars].
     */
    fun replaceGetTokens(text: String, vars: Map<String, String>): String {
        if (text.isEmpty() || !text.contains("@get:", ignoreCase = true)) return text
        return GET_TOKEN_REGEX.replace(text) { m ->
            val key = m.groupValues[1].trim().trim('"', '\'')
            vars[key].orEmpty()
        }
    }

    /**
     * Evaluates Legado AllInOne regex list (`:pattern`) against [rawText], returning each match's
     * group list (`[fullMatch, group1, group2, ...]`). Reverses order when prefixed with `-`.
     */
    fun selectRegexMatches(rawText: String, rule: String?): List<List<String>> {
        if (rule.isNullOrBlank() || rawText.isBlank()) return emptyList()
        val reverse = isReverseListRule(rule)
        val core = stripOrderPrefix(splitRuleAndJs(rule).coreRule).trim()
        if (!core.startsWith(":")) return emptyList()
        val pattern = core.substring(1).trim()
        if (pattern.isEmpty()) return emptyList()
        val matches = runCatching {
            Regex(pattern, setOf(RegexOption.DOT_MATCHES_ALL))
                .findAll(rawText)
                .map { it.groupValues }
                .toList()
        }.getOrDefault(emptyList())
        return if (reverse) matches.reversed() else matches
    }

    /**
     * Evaluates a field rule referencing AllInOne regex capture groups (`$1`, `$2`, `https://x/$1.html`,
     * or `$1##pattern##replacement`).
     */
    fun evalRegexGroupField(groups: List<String>, rule: String?, vars: Map<String, String> = emptyMap()): String {
        if (rule.isNullOrBlank() || groups.isEmpty()) return ""
        val staticRule = replaceGetTokens(splitRuleAndJs(rule).coreRule, vars)
        if (staticRule.isEmpty()) return ""
        for (alt in splitAlternatives(staticRule)) {
            val regexSpec = splitRegex(alt)
            val replaced = CAPTURE_GROUP_REF_REGEX.replace(regexSpec.selectorExpr) { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: -1
                groups.getOrNull(idx).orEmpty()
            }.trim()
            val post = applyRegexSpec(replaced, regexSpec)
            if (post.isNotBlank()) return post
        }
        return ""
    }

    /**
     * Splits a Legado rule into leading `<js>...</js>` pre-processors, static selector core,
     * and trailing `@js:...` / `<js>...</js>` post-processors.
     */
    fun splitRuleAndJs(rawRule: String?): SplitJsRule {
        val trimmed = rawRule?.trim().orEmpty()
        if (trimmed.isEmpty()) return SplitJsRule(emptyList(), "", emptyList())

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

        while (true) {
            val match = JS_TAG_REGEX.find(working)
            if (match != null && match.range.first == 0) {
                preScripts.add(match.groupValues[1].trim())
                working = working.substring(match.range.last + 1).trim()
            } else {
                break
            }
        }

        val atJsIdx = working.indexOf("@js:", ignoreCase = true)
        if (atJsIdx >= 0) {
            postScripts.add(working.substring(atJsIdx + 4).trim())
            working = working.substring(0, atJsIdx).trim()
        }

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
     * Also supports Legado 2.0 `@` POST shorthand (`url@body`) and `|char=gbk` charset suffix.
     */
    fun splitUrlAndOptions(urlSpec: String): Pair<String, com.google.gson.JsonObject?> {
        var trimmed = urlSpec.trim()
        // Handle Legado 2.0 trailing `|char=gbk`
        var legacyCharset: String? = null
        val pipeCharIdx = trimmed.indexOf("|char=", ignoreCase = true)
        if (pipeCharIdx > 0 && !trimmed.contains(",{")) {
            legacyCharset = trimmed.substring(pipeCharIdx + 6).substringBefore('&').substringBefore('|').trim()
            trimmed = trimmed.substring(0, pipeCharIdx).trim()
        }

        val optionSplit = trimmed.indexOf(",{")
        if (optionSplit >= 0) {
            val urlPart = trimmed.substring(0, optionSplit).trim()
            val optPart = trimmed.substring(optionSplit + 1).trim()
            val parsed = LegadoJsEngine.parseLenientJsonObject(optPart)
            if (legacyCharset != null && parsed != null && !parsed.has("charset")) {
                parsed.addProperty("charset", legacyCharset)
            }
            return urlPart to parsed
        }

        // Legado 2.0 POST shorthand: `https://host/search.php@key=searchKey&page=1`
        val schemeEnd = trimmed.indexOf("://").let { if (it >= 0) it + 3 else 0 }
        val pathStart = trimmed.indexOf('/', schemeEnd).let { if (it >= 0) it else trimmed.length }
        val atPostIdx = trimmed.indexOf('@', pathStart)
        if (atPostIdx > pathStart) {
            val urlPart = trimmed.substring(0, atPostIdx).trim()
            val bodyPart = trimmed.substring(atPostIdx + 1).trim()
            val opt = com.google.gson.JsonObject().apply {
                addProperty("method", "POST")
                addProperty("body", bodyPart)
                if (!legacyCharset.isNullOrBlank()) addProperty("charset", legacyCharset)
            }
            return urlPart to opt
        }

        if (!legacyCharset.isNullOrBlank()) {
            val opt = com.google.gson.JsonObject().apply {
                addProperty("charset", legacyCharset)
            }
            return trimmed to opt
        }
        return trimmed to null
    }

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
        val reverse = isReverseListRule(rule)
        val coreRule = stripOrderPrefix(splitRuleAndJs(rule).coreRule)
        for (alt in splitAlternatives(coreRule)) {
            val clean = alt.substringBefore("##").trim().removePrefix("@json:").trim()
            if (clean.isEmpty()) continue
            val items = when {
                clean.contains("&&") -> {
                    val merged = mutableListOf<JsonElement>()
                    for (part in clean.split("&&")) {
                        val p = part.trim().removePrefix("@json:").trim()
                        if (p.isNotEmpty()) merged.addAll(evaluateJsonPathList(root, p))
                    }
                    merged
                }
                else -> evaluateJsonPathList(root, clean)
            }
            if (items.isNotEmpty()) return if (reverse) items.reversed() else items
        }
        return emptyList()
    }

    fun evalJsonString(
        node: JsonElement,
        rule: String?,
        baseUrl: String = "",
        vars: MutableMap<String, String> = mutableMapOf()
    ): String {
        if (rule.isNullOrBlank()) return ""
        val split = splitRuleAndJs(rule)
        var staticRule = split.coreRule
        if (staticRule.isEmpty()) return ""
        staticRule = extractAndEvalPuts(staticRule, vars) { sub -> evalJsonString(node, sub, baseUrl, vars) }
        if (staticRule.isEmpty()) return ""
        PURE_GET_REGEX.matchEntire(staticRule)?.let { m ->
            val key = m.groupValues[1].trim().trim('"', '\'')
            return vars[key].orEmpty()
        }

        if (staticRule.contains("{{") && staticRule.contains("}}")) {
            val interpolated = replaceMustacheBlocks(staticRule) { rawExpr ->
                val expr = rawExpr.trim()
                when {
                    expr == "baseUrl" -> baseUrl
                    expr.startsWith("@get:", ignoreCase = true) -> replaceGetTokens(expr, vars)
                    else -> evalJsonString(node, expr, baseUrl, vars)
                }
            }.trim()
            val resolved = replaceGetTokens(interpolated, vars)
            if (resolved.isNotBlank()) return resolved
        }
        staticRule = replaceGetTokens(staticRule, vars)
        if (staticRule.isEmpty()) return ""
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
        val regexSpec = splitRegex(alt)
        val cleanExpr = regexSpec.selectorExpr.removePrefix("@json:").removePrefix("@Default:").trim()
        val values = evaluateJsonPathList(node, cleanExpr)
        val raw = values.mapNotNull { el ->
            when {
                el.isJsonNull -> null
                el.isJsonPrimitive -> el.asString
                else -> el.toString()
            }
        }.joinToString("\n").trim()
        return applyRegexSpec(raw, regexSpec)
    }

    fun selectHtmlElements(root: Element, rule: String?): List<Element> {
        if (rule.isNullOrBlank()) return emptyList()
        val reverse = isReverseListRule(rule)
        val staticRule = stripOrderPrefix(splitRuleAndJs(rule).coreRule)
        for (alt in splitAlternatives(staticRule)) {
            val clean = alt.substringBefore("##")
                .removePrefix("@css:")
                .removePrefix("@Default:")
                .trim()
            if (clean.isEmpty()) continue
            val elements = when {
                isXPathExpression(clean) -> evaluateXPathElements(root, clean)
                clean.contains("%%") -> {
                    val groups = clean.split("%%").map { part ->
                        val p = part.trim().removePrefix("@css:").removePrefix("@Default:").trim()
                        when {
                            p.isEmpty() -> emptyList()
                            isXPathExpression(p) -> evaluateXPathElements(root, p)
                            else -> traverseHtmlChain(listOf(root), p.split('@'))
                        }
                    }
                    interleaveLists(groups)
                }
                clean.contains("&&") -> {
                    val merged = mutableListOf<Element>()
                    for (part in clean.split("&&")) {
                        val p = part.trim().removePrefix("@css:").removePrefix("@Default:").trim()
                        if (p.isNotEmpty()) {
                            if (isXPathExpression(p)) {
                                merged.addAll(evaluateXPathElements(root, p))
                            } else {
                                merged.addAll(traverseHtmlChain(listOf(root), p.split('@')))
                            }
                        }
                    }
                    merged
                }
                else -> traverseHtmlChain(listOf(root), clean.split('@'))
            }
            if (elements.isNotEmpty()) return if (reverse) elements.reversed() else elements
        }
        return emptyList()
    }

    fun evalHtmlString(
        root: Element,
        rule: String?,
        baseUrl: String = "",
        vars: MutableMap<String, String> = mutableMapOf()
    ): String {
        if (rule.isNullOrBlank()) return ""
        var staticRule = splitRuleAndJs(rule).coreRule
        if (staticRule.isEmpty()) return ""
        staticRule = extractAndEvalPuts(staticRule, vars) { sub -> evalHtmlString(root, sub, baseUrl, vars) }
        if (staticRule.isEmpty()) return ""
        PURE_GET_REGEX.matchEntire(staticRule)?.let { m ->
            val key = m.groupValues[1].trim().trim('"', '\'')
            return vars[key].orEmpty()
        }

        if (staticRule.contains("{{") && staticRule.contains("}}")) {
            val interpolated = replaceMustacheBlocks(staticRule) { rawExpr ->
                val expr = rawExpr.trim()
                when {
                    expr == "baseUrl" -> baseUrl
                    expr.startsWith("@get:", ignoreCase = true) -> replaceGetTokens(expr, vars)
                    expr.startsWith("@@") -> evalHtmlString(root, expr.removePrefix("@@"), baseUrl, vars)
                    expr.startsWith("@") -> evalHtmlString(root, expr.removePrefix("@"), baseUrl, vars)
                    else -> evalHtmlString(root, expr, baseUrl, vars)
                }
            }.trim()
            val resolved = replaceGetTokens(interpolated, vars)
            if (resolved.isNotBlank()) return resolved
        }
        staticRule = replaceGetTokens(staticRule, vars)
        if (staticRule.isEmpty()) return ""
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
        val regexSpec = splitRegex(alt)
        val expr = regexSpec.selectorExpr
            .removePrefix("@css:")
            .removePrefix("@Default:")
            .trim()
        if (expr.isEmpty()) return ""

        if (isXPathExpression(expr)) {
            val xpathVal = evaluateXPathString(root, expr)
            return applyRegexSpec(xpathVal, regexSpec)
        }

        val parts = expr.split('@').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""

        val knownExtractors = setOf(
            "text", "textnodes", "owntext", "html", "outerhtml", "all",
            "href", "src", "content", "title", "alt", "value",
            "data-original", "data-src", "data-url", "data-href", "data-id"
        )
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
        return applyRegexSpec(extracted, regexSpec)
    }

    private fun extractAttribute(elements: List<Element>, extractor: String): String {
        val raw = when (extractor.lowercase()) {
            "text" -> elements.joinToString("\n") { it.text().trim() }.trim()
            "owntext" -> elements.joinToString("\n") { it.ownText().trim() }.trim()
            "textnodes" -> elements.flatMap { el ->
                el.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }
            }.joinToString("\n")
            "html", "all" -> elements.joinToString("\n") { it.html() }.trim()
            "outerhtml" -> elements.joinToString("\n") { it.outerHtml() }.trim()
            "href" -> elements.firstNotNullOfOrNull { el ->
                el.attr("href").takeIf { it.isNotBlank() }
                    ?: el.attr("data-href").takeIf { it.isNotBlank() }
                    ?: el.attr("data-url").takeIf { it.isNotBlank() }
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

    // ==================== Lightweight Pure-Kotlin XPath Evaluator ====================

    private fun evaluateXPathElements(root: Element, rawXPath: String): List<Element> {
        val cleaned = rawXPath.trim().removePrefix("@xpath:").removePrefix("@XPath:").trim()
        if (cleaned.isEmpty()) return emptyList()
        // Support XPath union `a | b`
        val unions = splitTopLevelPipe(cleaned)
        val out = LinkedHashSet<Element>()
        for (branch in unions) {
            val (steps, _) = parseXPathSteps(branch)
            out.addAll(runXPathSteps(listOf(root), steps))
        }
        return out.toList()
    }

    private fun evaluateXPathString(root: Element, rawXPath: String): String {
        val cleaned = rawXPath.trim().removePrefix("@xpath:").removePrefix("@XPath:").trim()
        if (cleaned.isEmpty()) return ""
        val unions = splitTopLevelPipe(cleaned)
        for (branch in unions) {
            val (steps, terminalExtractor) = parseXPathSteps(branch)
            val targets = runXPathSteps(listOf(root), steps)
            if (targets.isEmpty()) continue
            val value = when {
                terminalExtractor == null || terminalExtractor == "string()" || terminalExtractor == "//text()" ->
                    targets.joinToString("\n") { it.text().trim() }.trim()
                terminalExtractor == "text()" ->
                    targets.flatMap { el ->
                        val direct = el.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }
                        if (direct.isNotEmpty()) direct else listOfNotNull(el.text().trim().takeIf { it.isNotEmpty() })
                    }.joinToString("\n").trim()
                terminalExtractor == "node()" ->
                    targets.joinToString("\n") { it.html() }.trim()
                terminalExtractor.startsWith("@") -> {
                    val attr = terminalExtractor.substring(1).trim()
                    extractAttribute(targets, attr)
                }
                else -> targets.joinToString("\n") { it.text().trim() }.trim()
            }
            if (value.isNotBlank()) return value.replace("\uFEFF", "").replace("\u00A0", " ").trim()
        }
        return ""
    }

    private data class XPathStep(
        val descendant: Boolean,
        val nodeTest: String,
        val predicates: List<String>
    )

    private fun parseXPathSteps(expr: String): Pair<List<XPathStep>, String?> {
        var s = expr.trim()
        if (s.startsWith("(") && s.endsWith(")")) {
            s = s.substring(1, s.length - 1).trim()
        }

        // Check trailing terminal extractors like `/@href`, `/text()`, `//text()`, `/string()`, `/node()`
        var terminal: String? = null
        val terminalPatterns = listOf("//text()", "/text()", "/string()", "/node()")
        for (tp in terminalPatterns) {
            if (s.endsWith(tp, ignoreCase = true)) {
                terminal = tp.lowercase().removePrefix("/")
                if (tp == "//text()") terminal = "//text()"
                s = s.substring(0, s.length - tp.length)
                break
            }
        }
        if (terminal == null) {
            val lastSlashAt = s.lastIndexOf("/@")
            if (lastSlashAt >= 0 && !s.substring(lastSlashAt).contains(']')) {
                terminal = s.substring(lastSlashAt + 1).trim()
                s = s.substring(0, lastSlashAt)
            }
        }

        // Tokenize by `/` and `//` respecting `[...]` brackets and quotes
        val steps = mutableListOf<XPathStep>()
        var i = 0
        val n = s.length
        while (i < n) {
            var descendant = false
            if (s.startsWith("//", i)) {
                descendant = true
                i += 2
            } else if (s[i] == '/') {
                descendant = false
                i += 1
            } else if (i == 0 && s.startsWith("./")) {
                descendant = false
                i += 2
            }
            val start = i
            var bracketDepth = 0
            var inQuote: Char? = null
            while (i < n) {
                val c = s[i]
                if (inQuote != null) {
                    if (c == inQuote) inQuote = null
                } else {
                    when (c) {
                        '\'', '"' -> inQuote = c
                        '[' -> bracketDepth++
                        ']' -> if (bracketDepth > 0) bracketDepth--
                        '/' -> if (bracketDepth == 0) break
                    }
                }
                i++
            }
            val token = s.substring(start, i).trim()
            if (token.isEmpty() || token == ".") continue

            val firstBracket = token.indexOf('[')
            val nodeTest = if (firstBracket >= 0) token.substring(0, firstBracket).trim() else token
            val predicates = if (firstBracket >= 0) extractXPathPredicates(token.substring(firstBracket)) else emptyList()
            steps.add(XPathStep(descendant = descendant, nodeTest = nodeTest.ifBlank { "*" }, predicates = predicates))
        }
        return steps to terminal
    }

    private fun extractXPathPredicates(raw: String): List<String> {
        val list = mutableListOf<String>()
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '[') {
                var depth = 0
                var inQuote: Char? = null
                val start = i + 1
                while (i < raw.length) {
                    val c = raw[i]
                    if (inQuote != null) {
                        if (c == inQuote) inQuote = null
                    } else {
                        when (c) {
                            '\'', '"' -> inQuote = c
                            '[' -> depth++
                            ']' -> {
                                depth--
                                if (depth == 0) {
                                    list.add(raw.substring(start, i).trim())
                                    break
                                }
                            }
                        }
                    }
                    i++
                }
            }
            i++
        }
        return list
    }

    private fun runXPathSteps(start: List<Element>, steps: List<XPathStep>): List<Element> {
        var current = start
        for (step in steps) {
            val next = LinkedHashSet<Element>()
            for (el in current) {
                val rawCandidates: List<Element> = when {
                    step.nodeTest == ".." -> listOfNotNull(el.parent())
                    step.nodeTest.startsWith("following-sibling::") -> {
                        val tag = step.nodeTest.removePrefix("following-sibling::").trim()
                        val sibs = mutableListOf<Element>()
                        var cur = el.nextElementSibling()
                        while (cur != null) {
                            if (tag == "*" || cur.tagName().equals(tag, ignoreCase = true)) sibs.add(cur)
                            cur = cur.nextElementSibling()
                        }
                        sibs
                    }
                    step.descendant -> {
                        if (step.nodeTest == "*") el.allElements.drop(1)
                        else runCatching { el.select(step.nodeTest).toList() }.getOrDefault(emptyList())
                    }
                    else -> {
                        el.children().filter { child ->
                            step.nodeTest == "*" || child.tagName().equals(step.nodeTest, ignoreCase = true)
                        }
                    }
                }
                var filtered = rawCandidates
                for (pred in step.predicates) {
                    filtered = applyXPathPredicate(filtered, pred)
                    if (filtered.isEmpty()) break
                }
                next.addAll(filtered)
            }
            current = next.toList()
            if (current.isEmpty()) break
        }
        return current
    }

    private fun applyXPathPredicate(candidates: List<Element>, pred: String): List<Element> {
        if (candidates.isEmpty() || pred.isBlank()) return candidates
        val p = pred.trim()

        // 1-based numeric index: [1], [2]
        p.toIntOrNull()?.let { oneBased ->
            val idx = oneBased - 1
            return if (idx in candidates.indices) listOf(candidates[idx]) else emptyList()
        }
        if (p.equals("last()", ignoreCase = true)) {
            return listOf(candidates.last())
        }
        Regex("""last\(\)\s*-\s*(\d+)""", RegexOption.IGNORE_CASE).matchEntire(p)?.let { m ->
            val offset = m.groupValues[1].toIntOrNull() ?: 0
            val idx = candidates.lastIndex - offset
            return if (idx in candidates.indices) listOf(candidates[idx]) else emptyList()
        }
        Regex("""position\(\)\s*(>=|<=|>|<|=)\s*(\d+)""", RegexOption.IGNORE_CASE).matchEntire(p)?.let { m ->
            val op = m.groupValues[1]
            val target = m.groupValues[2].toIntOrNull() ?: return candidates
            return candidates.filterIndexed { idx, _ ->
                val pos = idx + 1
                when (op) {
                    ">" -> pos > target
                    ">=" -> pos >= target
                    "<" -> pos < target
                    "<=" -> pos <= target
                    "=" -> pos == target
                    else -> true
                }
            }
        }

        // Boolean AND / OR inside predicates
        if (p.contains(" and ", ignoreCase = true)) {
            return p.split(Regex("""\s+and\s+""", RegexOption.IGNORE_CASE))
                .fold(candidates) { acc, sub -> applyXPathPredicate(acc, sub) }
        }
        if (p.contains(" or ", ignoreCase = true)) {
            val out = LinkedHashSet<Element>()
            for (sub in p.split(Regex("""\s+or\s+""", RegexOption.IGNORE_CASE))) {
                out.addAll(applyXPathPredicate(candidates, sub))
            }
            return out.toList()
        }

        // Negation: not(...)
        if (p.startsWith("not(", ignoreCase = true) && p.endsWith(")")) {
            val inner = p.substring(4, p.length - 1).trim()
            val matched = applyXPathPredicate(candidates, inner).toSet()
            return candidates.filterNot { it in matched }
        }

        // contains(@attr, 'val') or contains(text(), 'val') or contains(., 'val')
        Regex("""contains\(\s*(@[\w:-]+|text\(\)|\.)\s*,\s*['"]([^'"]*)['"]\s*\)""", RegexOption.IGNORE_CASE)
            .matchEntire(p)?.let { m ->
                val lhs = m.groupValues[1]
                val needle = m.groupValues[2]
                return candidates.filter { el ->
                    val actual = when {
                        lhs.startsWith("@") -> el.attr(lhs.substring(1))
                        else -> el.text()
                    }
                    actual.contains(needle, ignoreCase = false)
                }
            }

        // starts-with(@attr, 'val')
        Regex("""starts-with\(\s*(@[\w:-]+|text\(\)|\.)\s*,\s*['"]([^'"]*)['"]\s*\)""", RegexOption.IGNORE_CASE)
            .matchEntire(p)?.let { m ->
                val lhs = m.groupValues[1]
                val prefix = m.groupValues[2]
                return candidates.filter { el ->
                    val actual = if (lhs.startsWith("@")) el.attr(lhs.substring(1)) else el.text()
                    actual.startsWith(prefix)
                }
            }

        // Equality / inequality: @attr='val' / @attr!='val' / text()='val'
        Regex("""(@[\w:-]+|text\(\)|\.)\s*(!?=)\s*['"]([^'"]*)['"]""").matchEntire(p)?.let { m ->
            val lhs = m.groupValues[1]
            val op = m.groupValues[2]
            val expected = m.groupValues[3]
            return candidates.filter { el ->
                val actual = if (lhs.startsWith("@")) el.attr(lhs.substring(1)).trim() else el.text().trim()
                if (op == "!=") actual != expected else actual == expected
            }
        }

        // Attribute presence: [@href]
        if (p.startsWith("@")) {
            val attr = p.substring(1).trim()
            return candidates.filter { it.hasAttr(attr) && it.attr(attr).isNotBlank() }
        }

        // Child tag presence: [a]
        if (p.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
            return candidates.filter { it.select(p).isNotEmpty() }
        }

        return candidates
    }

    private fun splitTopLevelPipe(expr: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var depth = 0
        var inQuote: Char? = null
        for (i in expr.indices) {
            val c = expr[i]
            if (inQuote != null) {
                if (c == inQuote) inQuote = null
            } else {
                when (c) {
                    '\'', '"' -> inQuote = c
                    '(', '[' -> depth++
                    ')', ']' -> if (depth > 0) depth--
                    '|' -> if (depth == 0) {
                        parts.add(expr.substring(start, i).trim())
                        start = i + 1
                    }
                }
            }
        }
        parts.add(expr.substring(start).trim())
        return parts.filter { it.isNotEmpty() }
    }

    // ==================== Jsoup / Legado Shorthand Chain Evaluator ====================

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
        if (seg.equals("children", ignoreCase = true)) {
            return el.children().toList()
        }
        if (seg.startsWith("text.")) {
            val needle = seg.removePrefix("text.").trim()
            if (needle.isEmpty()) return emptyList()
            return el.allElements.filter { it.ownText().contains(needle) || it.text().trim() == needle }
        }

        val (baseWithoutFilter, filterSpec) = splitIndexFilter(seg)
        val (selectorExpr, dotIndexSuffix) = parseIndexSuffix(baseWithoutFilter)

        val cssQuery = when {
            selectorExpr.startsWith("class.") -> {
                val cls = selectorExpr.removePrefix("class.").trim()
                    .split(Regex("""\s+""")).filter { it.isNotBlank() }.joinToString(".")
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
        val bangIdx = seg.indexOf('!')
        if (bangIdx > 0 && !seg.substring(0, bangIdx).contains('[')) {
            val expr = seg.substring(bangIdx + 1).trim()
            if (expr.isNotEmpty() && expr.all { it.isDigit() || it == ':' || it == ',' || it == '-' }) {
                return seg.substring(0, bangIdx).trim() to IndexFilterSpec(exclude = true, expr = expr)
            }
        }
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
        val hashIdx = expr.indexOf("##")
        val target = if (hashIdx >= 0) expr.substring(0, hashIdx) else expr
        if (!target.contains("&&")) return listOf(expr)
        val suffix = if (hashIdx >= 0) expr.substring(hashIdx) else ""
        val parts = target.split("&&").map { it.trim() }.filter { it.isNotEmpty() }
        return if (parts.size <= 1) listOf(expr)
        else parts.mapIndexed { idx, p -> if (idx == parts.lastIndex) p + suffix else p }
    }

    private fun parseIndexSuffix(seg: String): Pair<String, Int?> {
        val dotIdx = seg.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < seg.lastIndex) {
            val maybeNum = seg.substring(dotIdx + 1).toIntOrNull()
            if (maybeNum != null) {
                return seg.substring(0, dotIdx) to maybeNum
            }
        }
        return seg to null
    }

    // ==================== Advanced JSONPath Evaluator ====================

    private data class JsonPathToken(
        val recursive: Boolean,
        val keyName: String,
        val bracketExpr: String?
    )

    private fun tokenizeJsonPath(rawPath: String): List<JsonPathToken> {
        var s = rawPath.trim()
        if (s.startsWith("$")) s = s.substring(1)
        val tokens = mutableListOf<JsonPathToken>()
        var i = 0
        val n = s.length
        while (i < n) {
            var recursive = false
            if (s.startsWith("..", i)) {
                recursive = true
                i += 2
            } else if (s[i] == '.') {
                i += 1
            }
            if (i >= n) break

            val keyStart = i
            while (i < n && s[i] != '.' && s[i] != '[') i++
            var keyName = s.substring(keyStart, i).trim()

            var bracketExpr: String? = null
            if (i < n && s[i] == '[') {
                val bStart = i + 1
                var depth = 0
                var inQuote: Char? = null
                while (i < n) {
                    val c = s[i]
                    if (inQuote != null) {
                        if (c == inQuote) inQuote = null
                    } else {
                        when (c) {
                            '\'', '"' -> inQuote = c
                            '[' -> depth++
                            ']' -> {
                                depth--
                                if (depth == 0) {
                                    bracketExpr = s.substring(bStart, i).trim()
                                    i++
                                    break
                                }
                            }
                        }
                    }
                    i++
                }
            }

            // Handle quoted key syntax like $['book-name'] or $["list"]
            if (keyName.isEmpty() && bracketExpr != null &&
                ((bracketExpr.startsWith("'") && bracketExpr.endsWith("'")) ||
                    (bracketExpr.startsWith("\"") && bracketExpr.endsWith("\"")))
            ) {
                keyName = bracketExpr.substring(1, bracketExpr.length - 1)
                bracketExpr = null
            }

            if (keyName.isNotEmpty() || bracketExpr != null) {
                tokens.add(JsonPathToken(recursive, keyName, bracketExpr))
            }
        }
        return tokens
    }

    private fun collectDescendantsByKey(node: JsonElement, key: String, out: MutableList<JsonElement>) {
        when {
            node.isJsonObject -> {
                val obj = node.asJsonObject
                val direct = obj.get(key)
                if (direct != null && !direct.isJsonNull) out.add(direct)
                for ((_, v) in obj.entrySet()) {
                    if (v.isJsonObject || v.isJsonArray) collectDescendantsByKey(v, key, out)
                }
            }
            node.isJsonArray -> {
                for (el in node.asJsonArray) {
                    if (el.isJsonObject || el.isJsonArray) collectDescendantsByKey(el, key, out)
                }
            }
        }
    }

    private fun evaluateJsonPathList(root: JsonElement, rawPath: String): List<JsonElement> {
        val cleaned = rawPath.trim()
        if (cleaned.isEmpty() || cleaned == "$" || cleaned == "$[*]") {
            return if (root.isJsonArray) root.asJsonArray.toList() else listOf(root)
        }

        val tokens = tokenizeJsonPath(cleaned)
        if (tokens.isEmpty()) {
            return if (root.isJsonArray) root.asJsonArray.toList() else listOf(root)
        }

        var current = listOf(root)
        for (token in tokens) {
            val next = mutableListOf<JsonElement>()
            for (item in current) {
                val stepped: List<JsonElement> = when {
                    token.keyName.isEmpty() -> listOf(item)
                    token.recursive -> {
                        val found = mutableListOf<JsonElement>()
                        collectDescendantsByKey(item, token.keyName, found)
                        found
                    }
                    token.keyName == "*" -> when {
                        item.isJsonObject -> item.asJsonObject.entrySet().map { it.value }.filterNot { it.isJsonNull }
                        item.isJsonArray -> item.asJsonArray.toList()
                        else -> emptyList()
                    }
                    item.isJsonObject -> {
                        val member = item.asJsonObject.get(token.keyName)
                        if (member != null && !member.isJsonNull) listOf(member) else emptyList()
                    }
                    item.isJsonArray -> {
                        item.asJsonArray.mapNotNull { el ->
                            if (el.isJsonObject) el.asJsonObject.get(token.keyName) else null
                        }.filter { !it.isJsonNull }
                    }
                    else -> emptyList()
                }

                for (s in stepped) {
                    applyJsonBracket(s, token.bracketExpr, next)
                }
            }
            current = next
            if (current.isEmpty()) break
        }

        return if (current.size == 1 && current[0].isJsonArray) {
            current[0].asJsonArray.toList()
        } else {
            current
        }
    }

    private fun applyJsonBracket(node: JsonElement, expr: String?, out: MutableList<JsonElement>) {
        if (expr == null) {
            out.add(node)
            return
        }
        if (expr == "*" || expr.isEmpty()) {
            if (node.isJsonArray) out.addAll(node.asJsonArray) else out.add(node)
            return
        }
        // Filter expression: ?(@.field=='val') or ?(@.field!=0) or ?(@.field)
        if (expr.startsWith("?(") && expr.endsWith(")")) {
            val items = if (node.isJsonArray) node.asJsonArray.toList() else listOf(node)
            val cond = expr.substring(2, expr.length - 1).trim()
            for (el in items) {
                if (matchesJsonFilter(el, cond)) out.add(el)
            }
            return
        }
        // Array slice: start:end (Python/JSONPath half-open [start, end))
        if (expr.contains(':') && node.isJsonArray) {
            val arr = node.asJsonArray
            val n = arr.size()
            val parts = expr.split(':')
            val rawStart = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
            val rawEnd = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: n
            val start = (if (rawStart < 0) n + rawStart else rawStart).coerceIn(0, n)
            val end = (if (rawEnd < 0) n + rawEnd else rawEnd).coerceIn(start, n)
            for (idx in start until end) out.add(arr[idx])
            return
        }
        // Comma-separated indices: 0,2,-1
        if (expr.contains(',') && node.isJsonArray) {
            val arr = node.asJsonArray
            val n = arr.size()
            for (tok in expr.split(',')) {
                val raw = tok.trim().toIntOrNull() ?: continue
                val resolved = if (raw < 0) n + raw else raw
                if (resolved in 0 until n) out.add(arr[resolved])
            }
            return
        }
        // Single numeric index
        val idx = expr.toIntOrNull()
        if (idx != null && node.isJsonArray) {
            val arr = node.asJsonArray
            val resolved = if (idx < 0) arr.size() + idx else idx
            if (resolved in 0 until arr.size()) out.add(arr[resolved])
        }
    }

    private fun matchesJsonFilter(el: JsonElement, cond: String): Boolean {
        if (!el.isJsonObject) return false
        val obj = el.asJsonObject
        JSON_FILTER_CMP_REGEX.matchEntire(cond)?.let { m ->
            val field = m.groupValues[1]
            val op = m.groupValues[2]
            val expected = m.groupValues[3].trim()
            val actualEl = obj.get(field) ?: return op == "!="
            val actual = if (actualEl.isJsonPrimitive) actualEl.asString.trim() else actualEl.toString()
            return when (op) {
                "==" -> actual.equals(expected, ignoreCase = true)
                "!=" -> !actual.equals(expected, ignoreCase = true)
                ">" -> (actual.toDoubleOrNull() ?: 0.0) > (expected.toDoubleOrNull() ?: 0.0)
                "<" -> (actual.toDoubleOrNull() ?: 0.0) < (expected.toDoubleOrNull() ?: 0.0)
                ">=" -> (actual.toDoubleOrNull() ?: 0.0) >= (expected.toDoubleOrNull() ?: 0.0)
                "<=" -> (actual.toDoubleOrNull() ?: 0.0) <= (expected.toDoubleOrNull() ?: 0.0)
                else -> false
            }
        }
        JSON_FILTER_KEY_REGEX.matchEntire(cond)?.let { m ->
            val actualEl = obj.get(m.groupValues[1]) ?: return false
            return !actualEl.isJsonNull && (!actualEl.isJsonPrimitive || actualEl.asString.isNotBlank())
        }
        return true
    }

    private fun splitAlternatives(rule: String): List<String> {
        return rule.split("||").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private data class RegexModifierSpec(
        val selectorExpr: String,
        val pattern: String,
        val replacement: String,
        val onlyFirstExtract: Boolean
    )

    private fun splitRegex(expr: String): RegexModifierSpec {
        val trimmed = expr.trim()
        val firstHash = trimmed.indexOf("##")
        if (firstHash < 0) {
            return RegexModifierSpec(trimmed, "", "", false)
        }
        val selector = trimmed.substring(0, firstHash).trim()
        var tail = trimmed.substring(firstHash + 2)
        val onlyFirst = tail.endsWith("###")
        if (onlyFirst) {
            tail = tail.dropLast(3)
        }
        val sep = tail.indexOf("##")
        val pattern = if (sep >= 0) tail.substring(0, sep) else tail
        val replacement = if (sep >= 0) tail.substring(sep + 2) else ""
        return RegexModifierSpec(selector, pattern, replacement, onlyFirst)
    }

    private fun applyRegexSpec(input: String, spec: RegexModifierSpec): String {
        if (input.isEmpty() || spec.pattern.isEmpty()) return input
        return runCatching {
            val regex = Regex(spec.pattern, setOf(RegexOption.DOT_MATCHES_ALL))
            if (spec.onlyFirstExtract) {
                // Legado `##pattern##replacement###` or `##pattern###`: return ONLY the first matched region
                val match = regex.find(input) ?: return@runCatching ""
                if (spec.replacement.isEmpty()) {
                    match.value.trim()
                } else {
                    CAPTURE_GROUP_REF_REGEX.replace(spec.replacement) { gm ->
                        val idx = gm.groupValues[1].toIntOrNull() ?: 0
                        match.groupValues.getOrNull(idx).orEmpty()
                    }.trim()
                }
            } else {
                regex.replace(input, spec.replacement).trim()
            }
        }.getOrDefault(input)
    }
}
