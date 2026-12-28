package com.watchreader.engine.source

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import java.io.Reader

/**
 * The 670-source Legado pack bundled with WatchReader 2.2.2.
 *
 * It is stored as an app asset and inserted by [com.watchreader.data.repo.SourceRepository].
 * Bundled entries start disabled so the normal aggregated search never fans out to hundreds
 * of external sites at once; users can enable individual sources, or use the explicit
 * "enable all" action when they really want that.
 */
object BundledLegadoPack {
    const val ASSET_PATH = "book_sources/bookSource.json"
    const val EXPECTED_COUNT = 670
    const val SEED_PREF_KEY = "bundled_legado_pack_670_v1_seeded"

    data class Entry(
        val name: String,
        val baseUrl: String,
        val configJson: String,
        val hasUnsupportedJs: Boolean
    )

    /**
     * Reads the top-level JSON array one object at a time so the 5 MB asset does not
     * need to be materialised as a single huge Gson tree on a memory-constrained watch.
     */
    fun parse(reader: Reader): List<Entry> {
        val gson = Gson()
        val objectAdapter = gson.getAdapter(JsonObject::class.java)
        val entries = ArrayList<Entry>(EXPECTED_COUNT)
        JsonReader(reader).use { json ->
            json.beginArray()
            while (json.hasNext()) {
                val obj = objectAdapter.read(json) ?: continue
                val name = obj.optString("bookSourceName").ifBlank { obj.optString("name") }
                val url = obj.optString("bookSourceUrl").ifBlank { obj.optString("url") }
                val searchUrl = obj.optString("searchUrl")
                if (name.isBlank() || (url.isBlank() && searchUrl.isBlank())) continue
                val baseUrl = url.ifBlank { searchUrl.substringBefore(",{") }.trim()
                if (baseUrl.isBlank()) continue
                val raw = gson.toJson(obj)
                entries.add(
                    Entry(
                        name = name,
                        baseUrl = baseUrl,
                        configJson = raw,
                        hasUnsupportedJs = LegadoRuleEvaluator.containsUnsupportedJs(raw)
                    )
                )
            }
            json.endArray()
        }
        return entries
    }

    private fun JsonObject.optString(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }
}
