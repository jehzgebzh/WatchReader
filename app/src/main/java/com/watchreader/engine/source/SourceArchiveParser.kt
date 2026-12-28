package com.watchreader.engine.source

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

data class ParsedWebsiteEntry(
    val name: String,
    val siteUrl: String,
    val searchUrlTemplate: String = "",
    val isOpds: Boolean = false
)

data class ParsedSourceArchiveResult(
    val legadoObjects: List<JsonObject>,
    val websiteEntries: List<ParsedWebsiteEntry>,
    val scannedJsonFiles: Int,
    val failedEntries: List<String>
)

/**
 * Pure-JVM parser for local book source archives (`.zip`) and standalone `.json` / `.txt` files.
 * - Safely extracts nested `.json` / `.txt` source manifests from `.zip` archives with strict
 *   Zip-Slip path validation, entry count limits, and memory caps suitable for smartwatches.
 * - Recognizes Legado JSON objects/arrays, wrapped containers (`sources`/`bookSources`/`data`),
 *   and custom website / OPDS JSON entries.
 */
object SourceArchiveParser {

    private const val MAX_ZIP_ENTRIES = 256
    private const val MAX_SINGLE_ENTRY_BYTES = 12 * 1024 * 1024
    private const val MAX_TOTAL_EXTRACTED_BYTES = 24 * 1024 * 1024

    fun parseFromStream(inputStream: InputStream, fileName: String): ParsedSourceArchiveResult {
        val lower = fileName.trim().lowercase()
        val bytes = readBounded(inputStream, MAX_TOTAL_EXTRACTED_BYTES)
        if (bytes.isEmpty()) {
            throw IllegalArgumentException("文件内容为空：$fileName")
        }
        val isZipMagic = bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())

        return if (lower.endsWith(".zip") || isZipMagic) {
            parseZipBytes(bytes)
        } else {
            val text = decodeTextSmart(bytes)
            val legados = mutableListOf<JsonObject>()
            val websites = mutableListOf<ParsedWebsiteEntry>()
            val failed = mutableListOf<String>()
            val ok = parseJsonPayload(text, legados, websites)
            if (!ok) failed.add(fileName)
            ParsedSourceArchiveResult(
                legadoObjects = legados,
                websiteEntries = websites,
                scannedJsonFiles = 1,
                failedEntries = failed
            )
        }
    }

    private fun parseZipBytes(zipBytes: ByteArray): ParsedSourceArchiveResult {
        val legados = mutableListOf<JsonObject>()
        val websites = mutableListOf<ParsedWebsiteEntry>()
        val failed = mutableListOf<String>()
        var scannedCount = 0
        var totalRead = 0
        var entryCount = 0

        ZipInputStream(zipBytes.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    failed.add("压缩包文件数量超过上限($MAX_ZIP_ENTRIES)，已截断")
                    break
                }
                val entryName = entry.name.orEmpty()
                if (entry.isDirectory || isUnsafeOrIgnoredEntry(entryName)) {
                    zis.closeEntry()
                    continue
                }
                val lowerName = entryName.lowercase()
                if (!lowerName.endsWith(".json") && !lowerName.endsWith(".txt")) {
                    zis.closeEntry()
                    continue
                }

                val remainingBudget = (MAX_TOTAL_EXTRACTED_BYTES - totalRead).coerceAtMost(MAX_SINGLE_ENTRY_BYTES)
                if (remainingBudget <= 0) {
                    failed.add("$entryName（超过安全解压内存上限）")
                    zis.closeEntry()
                    break
                }

                val entryBytes = readBounded(zis, remainingBudget)
                totalRead += entryBytes.size
                zis.closeEntry()

                if (entryBytes.isEmpty()) continue
                scannedCount++
                val text = decodeTextSmart(entryBytes)
                if (!parseJsonPayload(text, legados, websites)) {
                    failed.add(entryName.substringAfterLast('/'))
                }
            }
        }

        if (scannedCount == 0 && failed.isEmpty()) {
            throw IllegalArgumentException("压缩包内未找到 .json 或 .txt 格式的书源文件")
        }
        return ParsedSourceArchiveResult(
            legadoObjects = legados,
            websiteEntries = websites,
            scannedJsonFiles = scannedCount,
            failedEntries = failed
        )
    }

    internal fun parseJsonPayload(
        rawText: String,
        outLegado: MutableList<JsonObject>,
        outWebsites: MutableList<ParsedWebsiteEntry>
    ): Boolean {
        val clean = rawText.trim().removePrefix("\uFEFF")
        if (clean.isEmpty()) return false

        val parsed = runCatching { JsonParser.parseString(clean) }.getOrNull() ?: return false
        val items = extractObjectList(parsed)
        if (items.isEmpty()) return false

        var recognizedAny = false
        for (obj in items) {
            if (isLegadoSourceObject(obj)) {
                outLegado.add(obj)
                recognizedAny = true
            } else {
                val web = tryExtractWebsiteEntry(obj)
                if (web != null) {
                    outWebsites.add(web)
                    recognizedAny = true
                }
            }
        }
        return recognizedAny
    }

    private fun extractObjectList(root: JsonElement): List<JsonObject> {
        return when {
            root.isJsonArray -> root.asJsonArray.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            root.isJsonObject -> {
                val obj = root.asJsonObject
                val wrapperKeys = listOf("bookSources", "sources", "websites", "sites", "list", "data")
                for (key in wrapperKeys) {
                    val child = obj.get(key)
                    if (child != null && child.isJsonArray) {
                        val nested = child.asJsonArray.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
                        if (nested.isNotEmpty()) return nested
                    }
                }
                listOf(obj)
            }
            else -> emptyList()
        }
    }

    private fun isLegadoSourceObject(obj: JsonObject): Boolean {
        val hasLegadoKeys = obj.has("bookSourceUrl") ||
            obj.has("ruleSearch") ||
            obj.has("ruleToc") ||
            obj.has("ruleContent") ||
            obj.has("ruleSearchUrl") ||
            obj.has("ruleChapterList") ||
            obj.has("ruleBookContent")
        if (!hasLegadoKeys) return false
        val name = obj.optStr("bookSourceName").ifBlank { obj.optStr("name") }
        val url = obj.optStr("bookSourceUrl").ifBlank { obj.optStr("url") }
        val searchUrl = obj.optStr("searchUrl").ifBlank { obj.optStr("ruleSearchUrl") }
        return name.isNotBlank() && (url.isNotBlank() || searchUrl.isNotBlank())
    }

    private fun tryExtractWebsiteEntry(obj: JsonObject): ParsedWebsiteEntry? {
        val rawUrl = obj.optStr("siteUrl")
            .ifBlank { obj.optStr("catalogUrl") }
            .ifBlank { obj.optStr("url") }
            .ifBlank { obj.optStr("baseUrl") }
        if (rawUrl.isBlank()) return null
        val normalizedUrl = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
            rawUrl
        } else if (rawUrl.contains('.')) {
            "https://$rawUrl"
        } else {
            return null
        }
        val name = obj.optStr("name")
            .ifBlank { obj.optStr("title") }
            .ifBlank { obj.optStr("bookSourceName") }
            .ifBlank { normalizedUrl.substringAfter("://").substringBefore('/') }
        val searchTemplate = obj.optStr("searchUrlTemplate")
            .ifBlank { obj.optStr("searchTemplate") }
            .ifBlank { obj.optStr("searchUrl") }
        val explicitType = obj.optStr("type").uppercase()
        val isOpds = explicitType == SourceType.OPDS.name ||
            obj.has("catalogUrl") ||
            normalizedUrl.lowercase().contains("opds")
        return ParsedWebsiteEntry(
            name = name,
            siteUrl = normalizedUrl,
            searchUrlTemplate = searchTemplate,
            isOpds = isOpds
        )
    }

    private fun isUnsafeOrIgnoredEntry(entryName: String): Boolean {
        val normalized = entryName.replace('\\', '/')
        if (normalized.contains("..") || normalized.startsWith("/")) return true
        val filePart = normalized.substringAfterLast('/')
        if (normalized.startsWith("__MACOSX/") || filePart.startsWith(".")) return true
        return false
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            if (total + read > maxBytes) {
                throw IllegalArgumentException("书源文件体积超过安全上限（${maxBytes / (1024 * 1024)} MB）")
            }
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    internal fun decodeTextSmart(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // Strip UTF-8 BOM if present
        val offset = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) 3 else 0

        val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            utf8Decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        }.getOrElse {
            val gbk = runCatching { Charset.forName("GB18030") }.getOrDefault(StandardCharsets.UTF_8)
            String(bytes, offset, bytes.size - offset, gbk)
        }
    }

    private fun JsonObject.optStr(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }
}
