package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URI

/**
 * Pure-Kotlin evaluator for the core subset of Legado (阅读) book source rules.
 * Supports:
 * - JSONPath expressions ($.data.list[*], $.name, data.items[0].title)
 * - Jsoup CSS selectors & Legado shorthand (class.xxx.0@tag.a.0@text, id.content@textNodes, a@href)
 * - Fallback chaining (ruleA || ruleB)
 * - Regex post-processing (##pattern##replacement or ##pattern)
 */
object LegadoRuleEvaluator {

    fun containsUnsupportedJs(rawJson: String): Boolean {
        return rawJson.contains("@js:", ignoreCase = true) ||
            rawJson.contains("<js>", ignoreCase = true)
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

    fun evalJsonString(node: JsonElement, rule: String?): String {
        if (rule.isNullOrBlank()) return ""
        for (alt in splitAlternatives(rule)) {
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
            val processed = applyRegexParts(raw, regexParts)
            if (processed.isNotBlank()) return processed
        }
        return ""
    }

    fun selectHtmlElements(root: Element, rule: String?): List<Element> {
        if (rule.isNullOrBlank()) return emptyList()
        for (alt in splitAlternatives(rule)) {
            val clean = alt.substringBefore("##").removePrefix("@css:").trim()
            if (clean.isEmpty()) continue
            val elements = traverseHtmlChain(listOf(root), clean.split('@'))
            if (elements.isNotEmpty()) return elements
        }
        return emptyList()
    }

    fun evalHtmlString(root: Element, rule: String?): String {
        if (rule.isNullOrBlank()) return ""
        for (alt in splitAlternatives(rule)) {
            val (rawExpr, regexParts) = splitRegex(alt)
            val expr = rawExpr.removePrefix("@css:").trim()
            if (expr.isEmpty()) continue

            val parts = expr.split('@').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue

            val knownExtractors = setOf("text", "textnodes", "owntext", "html", "href", "src", "content", "title", "alt")
            val lastLower = parts.last().lowercase()
            val hasExplicitExtractor = parts.size >= 2 || lastLower in knownExtractors

            val selectorParts = if (hasExplicitExtractor && parts.size > 1) parts.dropLast(1) else if (parts.size == 1 && lastLower in knownExtractors) emptyList() else parts
            val extractor = if (hasExplicitExtractor) parts.last() else "text"

            val targets = if (selectorParts.isEmpty()) {
                listOf(root)
            } else {
                traverseHtmlChain(listOf(root), selectorParts)
            }
            if (targets.isEmpty()) continue

            val extracted = extractAttribute(targets, extractor)
            val processed = applyRegexParts(extracted, regexParts)
            if (processed.isNotBlank()) return processed
        }
        return ""
    }

    private fun extractAttribute(elements: List<Element>, extractor: String): String {
        return when (extractor.lowercase()) {
            "text" -> elements.joinToString("\n") { it.text().trim() }.trim()
            "owntext" -> elements.joinToString("\n") { it.ownText().trim() }.trim()
            "textnodes" -> elements.flatMap { el ->
                el.textNodes().map { it.text().trim() }.filter { it.isNotEmpty() }
            }.joinToString("\n")
            "html" -> elements.joinToString("\n") { it.html() }.trim()
            "href", "src" -> elements.firstNotNullOfOrNull { el ->
                el.attr(extractor).takeIf { it.isNotBlank() }
            }.orEmpty()
            else -> elements.firstNotNullOfOrNull { el ->
                el.attr(extractor).takeIf { it.isNotBlank() }
            }.orEmpty()
        }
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
        // Support Legado shorthand: class.foo.0 / tag.a.1 / id.content / children
        if (seg.equals("children", ignoreCase = true)) {
            return el.children().toList()
        }

        val (selectorExpr, indexSuffix) = parseIndexSuffix(seg)
        val cssQuery = when {
            selectorExpr.startsWith("class.") -> {
                val cls = selectorExpr.removePrefix("class.").trim().replace(" ", ".")
                ".$cls"
            }
            selectorExpr.startsWith("id.") -> {
                "#${selectorExpr.removePrefix("id.").trim()}"
            }
            selectorExpr.startsWith("tag.") -> {
                selectorExpr.removePrefix("tag.").trim()
            }
            else -> selectorExpr
        }

        val matched: Elements = runCatching { el.select(cssQuery) }.getOrElse { Elements() }
        if (indexSuffix == null) return matched.toList()
        val resolvedIdx = if (indexSuffix < 0) matched.size + indexSuffix else indexSuffix
        return if (resolvedIdx in matched.indices) listOf(matched[resolvedIdx]) else emptyList()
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
        if (pattern.isEmpty()) return input
        return runCatching {
            Regex(pattern).replace(input, replacement).trim()
        }.getOrDefault(input)
    }
}
