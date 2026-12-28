package com.watchreader.engine.web

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

enum class BrowserDownloadStatus {
    DOWNLOADING,
    SUCCESS,
    FAILED
}

@Immutable
data class BrowserDownloadRecord(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val url: String,
    val localPath: String = "",
    val extension: String = "",
    val sizeBytes: Long = 0L,
    val status: BrowserDownloadStatus = BrowserDownloadStatus.DOWNLOADING,
    val note: String = "",
    val importedBookId: Long? = null,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * Persistent store for built-in book browser download history.
 * - Persists up to 100 recent download records in SharedPreferences (zero Room migration risk).
 * - Exposes a reactive [StateFlow] for instant Compose updates on watches.
 * - Also works cleanly in pure-JVM unit tests without Android Context.
 */
object BrowserDownloadHistoryStore {

    private const val PREF_NAME = "watchreader_browser_downloads"
    private const val KEY_RECORDS = "download_records_v1"
    private const val MAX_RECORDS = 100

    private val gson = Gson()
    private val lock = Any()
    private var prefs: SharedPreferences? = null

    private val _recordsFlow = MutableStateFlow<List<BrowserDownloadRecord>>(emptyList())
    val recordsFlow: StateFlow<List<BrowserDownloadRecord>> = _recordsFlow.asStateFlow()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        synchronized(lock) {
            prefs = sp
            val loaded = loadFromPrefs(sp)
            // Any leftover DOWNLOADING entries from a killed process become FAILED
            val normalized = loaded.map { rec ->
                if (rec.status == BrowserDownloadStatus.DOWNLOADING) {
                    rec.copy(status = BrowserDownloadStatus.FAILED, note = "下载中断（应用曾退出）")
                } else {
                    rec
                }
            }
            _recordsFlow.value = normalized
            if (normalized != loaded) {
                persistLocked(normalized)
            }
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            prefs = null
            _recordsFlow.value = emptyList()
        }
    }

    fun upsert(record: BrowserDownloadRecord) {
        synchronized(lock) {
            val current = _recordsFlow.value.toMutableList()
            val idx = current.indexOfFirst { it.id == record.id }
            if (idx >= 0) {
                current[idx] = record
            } else {
                current.add(0, record)
            }
            val trimmed = current
                .sortedByDescending { it.createdAt }
                .take(MAX_RECORDS)
            _recordsFlow.value = trimmed
            persistLocked(trimmed)
        }
    }

    fun remove(recordId: String, deleteLocalFile: Boolean = false) {
        synchronized(lock) {
            val existing = _recordsFlow.value.firstOrNull { it.id == recordId }
            if (deleteLocalFile && existing != null && existing.localPath.isNotBlank()) {
                runCatching { File(existing.localPath).delete() }
            }
            val updated = _recordsFlow.value.filterNot { it.id == recordId }
            _recordsFlow.value = updated
            persistLocked(updated)
        }
    }

    fun clearAll(deleteLocalFiles: Boolean = false) {
        synchronized(lock) {
            if (deleteLocalFiles) {
                _recordsFlow.value.forEach { rec ->
                    if (rec.localPath.isNotBlank()) {
                        runCatching { File(rec.localPath).delete() }
                    }
                }
            }
            _recordsFlow.value = emptyList()
            persistLocked(emptyList())
        }
    }

    private fun loadFromPrefs(sp: SharedPreferences): List<BrowserDownloadRecord> {
        val raw = sp.getString(KEY_RECORDS, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<BrowserDownloadRecord>>() {}.type
            gson.fromJson<List<BrowserDownloadRecord>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(records: List<BrowserDownloadRecord>) {
        val sp = prefs ?: return
        runCatching {
            sp.edit().putString(KEY_RECORDS, gson.toJson(records)).apply()
        }
    }
}
