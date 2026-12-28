package com.watchreader.engine.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BundledLegadoPackTest {

    @Test
    fun `bundled Legado asset contains all 670 valid sources`() {
        val asset = File("src/main/assets/${BundledLegadoPack.ASSET_PATH}")
        assertTrue("Expected bundled bookSource.json at ${asset.absolutePath}", asset.isFile)

        val entries = asset.bufferedReader(Charsets.UTF_8).use { BundledLegadoPack.parse(it) }

        assertEquals(BundledLegadoPack.EXPECTED_COUNT, entries.size)
        assertEquals(entries.size, entries.map { it.baseUrl }.toSet().size)
        assertTrue(entries.all { it.name.isNotBlank() && it.baseUrl.isNotBlank() && it.configJson.isNotBlank() })
        assertTrue(entries.any { it.name == "笔趣阁zdzn" && it.baseUrl == "https://www.smepc.com" })

        // 2.2.2's Rhino engine supports @js/<js>; only WebView/loginCheckJs entries stay flagged.
        val flagged = entries.count { it.hasUnsupportedJs }
        assertTrue("Expected some WebView/loginCheckJs entries to remain flagged, got $flagged", flagged in 1..entries.size)
        assertFalse(entries.first { it.baseUrl == "https://www.smepc.com" }.configJson.contains("webView"))
    }
}
