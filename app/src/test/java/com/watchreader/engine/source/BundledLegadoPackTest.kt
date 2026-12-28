package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BundledLegadoPackTest {

    private val assetDir = File("src/main/assets/book_sources")

    private fun entries(): List<BundledLegadoPack.Entry> =
        File(assetDir, "bookSource.json").bufferedReader(Charsets.UTF_8).use {
            BundledLegadoPack.parse(it)
        }

    @Test
    fun `audited pack keeps only parseable text book sources`() {
        val entries = entries()
        assertEquals(475, BundledLegadoPack.EXPECTED_COUNT)
        assertEquals(BundledLegadoPack.EXPECTED_COUNT, entries.size)
        assertEquals(entries.size, entries.map { it.baseUrl }.toSet().size)
        assertTrue(entries.all { it.name.isNotBlank() && it.baseUrl.isNotBlank() && it.configJson.isNotBlank() })

        // Every bundled entry must pass WatchReader's own offline audit and be a text source.
        val survivors = entries.mapIndexed { index, entry ->
            val obj = JsonParser.parseString(entry.configJson).asJsonObject
            assertEquals("bookSourceType of ${entry.name}", 0, obj.get("bookSourceType")?.asInt)
            assertFalse("unsupported WebView/login JS in ${entry.name}", entry.hasUnsupportedJs)
            BookSourceEntity(
                id = index.toLong() + 1,
                name = entry.name,
                type = SourceType.LEGADO.name,
                baseUrl = entry.baseUrl,
                enabled = false,
                hasUnsupportedJs = entry.hasUnsupportedJs,
                configJson = entry.configJson
            )
        }
        val issues = survivors.mapNotNull { SourceDeduplicator.auditSourceIntegrity(it) }
        assertTrue("Unparseable sources survived: ${issues.joinToString { "${it.sourceName}:${it.reason}" }}", issues.isEmpty())

        // Representative removed entries: adult content, unsupported types and missing rules.
        val urls = entries.map { it.baseUrl }.toSet()
        assertFalse("https://sesebooks.com#🎃" in urls)
        assertFalse("https://m.rouwenwu14.com/" in urls)
        assertFalse("https://kgbook.com" in urls)
        assertFalse("https://m.vipxiaoshuo.org//" in urls)
        assertTrue("https://www.smepc.com" in urls)
    }

    @Test
    fun `removed URL hash manifest covers the 195 filtered v1 entries`() {
        val hashes = File(assetDir, "removed_v1_hashes.txt")
            .readLines(Charsets.US_ASCII)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        assertEquals(BundledLegadoPack.REMOVED_V1_COUNT, hashes.size)
        assertEquals(hashes.size, hashes.toSet().size)
        assertTrue(hashes.all { Regex("^[0-9a-f]{64}$").matches(it) })
        assertFalse(BundledLegadoPack.sha256("https://www.smepc.com") in hashes.toSet())
    }
}
