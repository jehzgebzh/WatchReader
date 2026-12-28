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
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class BrowserDownloadStatus {
    DOWNLOADING,
    PAUSED,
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
    val createdAt: Long = System.currentTimeMillis(),
    // v2.4.2 resumable download checkpoint fields (backward-compatible defaults for Gson)
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val tempFilePath: String = "",
    val etag: String = "",
    val lastModified: String = "",
    val headersJson: String = "",
    val autoImportToShelf: Boolean = false
) {
    val progressPercent: Int
        get() = when {
            status == BrowserDownloadStatus.SUCCESS -> 100
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            else -> 0
        }
}

/**
 * Persistent store for built-in book browser download history & resumable checkpoints.
 * - Persists up to 100 recent download records in SharedPreferences (or a backing JSON file in JVM tests).
 * - Automatically recovers interrupted DOWNLOADING tasks as PAUSED on process restart when their
 *   `.part` temporary file still exists on disk.
 * - Exposes a reactive [StateFlow] for instant Compose updates on watches.
 */
object BrowserDownloadHistoryStore {

    private const val PREF_NAME = "watchreader_browser_downloads"
    private const val KEY_RECORDS = "download_records_v1"
    private const val MAX_RECORDS = 100

    private val gson = Gson()
    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private var backingFile: File? = null

    private val _recordsFlow = MutableStateFlow<List<BrowserDownloadRecord>>(emptyList())
    val recordsFlow: StateFlow<List<BrowserDownloadRecord>> = _recordsFlow.asStateFlow()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        synchronized(lock) {
            prefs = sp
            backingFile = null
            val loaded = loadFromJson(sp.getString(KEY_RECORDS, null))
            val normalized = normalizeAfterProcessRestart(loaded)
            _recordsFlow.value = normalized
            if (normalized != loaded) {
                persistLocked(normalized)
            }
        }
    }

    /**
     * File-backed initialization for pure-JVM process-restart & crash-recovery unit tests.
     */
    internal fun initWithStateFile(stateFile: File) {
        synchronized(lock) {
            prefs = null
            backingFile = stateFile
            val raw = if (stateFile.exists()) {
                runCatching { stateFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            } else null
            val loaded = loadFromJson(raw)
            val normalized = normalizeAfterProcessRestart(loaded)
            _recordsFlow.value = normalized
            if (normalized != loaded) {
                persistLocked(normalized)
            }
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            prefs = null
            backingFile = null
            _recordsFlow.value = emptyList()
        }
    }

    internal fun normalizeAfterProcessRestart(records: List<BrowserDownloadRecord>): List<BrowserDownloadRecord> {
        return records.map { rec ->
            when (rec.status) {
                BrowserDownloadStatus.DOWNLOADING -> {
                    val temp = rec.tempFilePath.takeIf { it.isNotBlank() }?.let(::File)
                    if (temp != null && temp.exists() && temp.length() > 0L) {
                        val len = temp.length()
                        rec.copy(
                            status = BrowserDownloadStatus.PAUSED,
                            downloadedBytes = len,
                            note = "上次下载中断，已保留进度，点击继续续传"
                        )
                    } else {
                        rec.copy(
                            status = BrowserDownloadStatus.FAILED,
                            downloadedBytes = 0L,
                            note = "下载中断（应用曾退出），点击可重新下载"
                        )
                    }
                }
                BrowserDownloadStatus.PAUSED -> {
                    val temp = rec.tempFilePath.takeIf { it.isNotBlank() }?.let(::File)
                    if (temp != null && temp.exists()) {
                        rec.copy(downloadedBytes = temp.length())
                    } else {
                        rec.copy(downloadedBytes = 0L)
                    }
                }
                else -> rec
            }
        }
    }

    fun getById(recordId: String): BrowserDownloadRecord? {
        return _recordsFlow.value.firstOrNull { it.id == recordId }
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

    fun remove(recordId: String, deleteLocalFile: Boolean = false, deleteTempFile: Boolean = true) {
        synchronized(lock) {
            val existing = _recordsFlow.value.firstOrNull { it.id == recordId }
            if (existing != null) {
                if (deleteTempFile && existing.tempFilePath.isNotBlank()) {
                    runCatching { File(existing.tempFilePath).delete() }
                }
                if (deleteLocalFile && existing.localPath.isNotBlank()) {
                    runCatching { File(existing.localPath).delete() }
                }
            }
            val updated = _recordsFlow.value.filterNot { it.id == recordId }
            _recordsFlow.value = updated
            persistLocked(updated)
        }
    }

    fun clearAll(deleteLocalFiles: Boolean = false) {
        synchronized(lock) {
            _recordsFlow.value.forEach { rec ->
                if (rec.tempFilePath.isNotBlank()) {
                    runCatching { File(rec.tempFilePath).delete() }
                }
                if (deleteLocalFiles && rec.localPath.isNotBlank()) {
                    runCatching { File(rec.localPath).delete() }
                }
            }
            _recordsFlow.value = emptyList()
            persistLocked(emptyList())
        }
    }

    private fun loadFromJson(raw: String?): List<BrowserDownloadRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<BrowserDownloadRecord>>() {}.type
            gson.fromJson<List<BrowserDownloadRecord>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(records: List<BrowserDownloadRecord>) {
        val json = gson.toJson(records)
        val sp = prefs
        if (sp != null) {
            runCatching { sp.edit().putString(KEY_RECORDS, json).apply() }
            return
        }
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json, StandardCharsets.UTF_8)
        }
    }
}
