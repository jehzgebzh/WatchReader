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

enum class BookChapterDownloadStatus {
    DOWNLOADING,
    PAUSED,
    INTERRUPTED
}

@Immutable
data class BookChapterDownloadCheckpoint(
    val taskId: String,
    val kind: String = KIND_WEB_BROWSER,
    val title: String,
    val author: String = "",
    val sourceName: String = "",
    val sourceUrl: String,
    val sourceId: Long = 0L,
    val summaryHint: String = "",
    val chapters: List<WebChapterLink> = emptyList(),
    val nextChapterIndex: Int = 0,
    val savedChapters: Int = 0,
    val skippedChapters: Int = 0,
    val committedBodyBytes: Long = 0L,
    val completedChapterUrls: List<String> = emptyList(),
    val firstChapterSnippet: String = "",
    val bodyTempFilePath: String = "",
    val status: BookChapterDownloadStatus = BookChapterDownloadStatus.DOWNLOADING,
    val stopReason: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val totalChapters: Int get() = chapters.size
    val progressPercent: Int
        get() = if (totalChapters <= 0) 0 else ((nextChapterIndex * 100) / totalChapters).coerceIn(0, 100)

    companion object {
        const val KIND_WEB_BROWSER = "WEB_BROWSER"
        const val KIND_ONLINE_SOURCE = "ONLINE_SOURCE"
    }
}

/**
 * Persistent chapter-level checkpoint store for resumable book downloads across BOTH:
 * 1. Book-search browser batch chapter scraping (`WebBookExtractor.downloadChaptersResumable`)
 * 2. Online book-source offline TXT downloads (`BookRepository.downloadOnlineBookOffline`)
 *
 * Guarantees:
 * - Preserves exact `nextChapterIndex` + flushed `.body.part` file on disk after manual pause,
 *   network error, HTTP 401/403/429, CAPTCHA, paywall, backgrounding, or full process kill.
 * - Automatically converts any `DOWNLOADING` task found after process restart into `INTERRUPTED`
 *   so users can resume from the next chapter with 1 tap without losing prior chapters.
 */
object BookChapterDownloadStore {

    private const val PREF_NAME = "watchreader_book_chapter_checkpoints"
    private const val KEY_CHECKPOINTS = "book_chapter_checkpoints_v1"
    private const val MAX_CHECKPOINTS = 24

    private val gson = Gson()
    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private var backingFile: File? = null

    private val _checkpointsFlow = MutableStateFlow<List<BookChapterDownloadCheckpoint>>(emptyList())
    val checkpointsFlow: StateFlow<List<BookChapterDownloadCheckpoint>> = _checkpointsFlow.asStateFlow()

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        synchronized(lock) {
            prefs = sp
            backingFile = null
            val loaded = loadFromJson(sp.getString(KEY_CHECKPOINTS, null))
            val normalized = normalizeAfterProcessRestart(loaded)
            _checkpointsFlow.value = normalized
            if (normalized != loaded) persistLocked(normalized)
        }
    }

    /** Deterministic file-backed init for pure-JVM process-restart unit tests. */
    internal fun initWithStateFile(stateFile: File) {
        synchronized(lock) {
            prefs = null
            backingFile = stateFile
            val raw = if (stateFile.exists()) {
                runCatching { stateFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            } else null
            val loaded = loadFromJson(raw)
            val normalized = normalizeAfterProcessRestart(loaded)
            _checkpointsFlow.value = normalized
            if (normalized != loaded) persistLocked(normalized)
        }
    }

    /** Clears RAM without deleting disk state (simulates process kill in tests). */
    internal fun resetInMemoryForTest() {
        synchronized(lock) {
            prefs = null
            backingFile = null
            _checkpointsFlow.value = emptyList()
        }
    }

    fun getAll(): List<BookChapterDownloadCheckpoint> = _checkpointsFlow.value

    fun findByTaskId(taskId: String): BookChapterDownloadCheckpoint? =
        _checkpointsFlow.value.firstOrNull { it.taskId == taskId }

    fun findResumableByUrl(kind: String, sourceUrl: String): BookChapterDownloadCheckpoint? {
        val clean = sourceUrl.trim().substringBefore('#')
        return _checkpointsFlow.value.firstOrNull {
            it.kind == kind && it.sourceUrl.trim().substringBefore('#').equals(clean, ignoreCase = true)
        }
    }

    fun buildTaskId(kind: String, sourceUrl: String, sourceId: Long = 0L): String {
        val clean = sourceUrl.trim().substringBefore('#').lowercase()
        val hash = clean.hashCode().toUInt().toString(16)
        return "${kind.lowercase()}_${sourceId}_$hash"
    }

    fun upsert(checkpoint: BookChapterDownloadCheckpoint) {
        synchronized(lock) {
            val current = _checkpointsFlow.value.toMutableList()
            val idx = current.indexOfFirst { it.taskId == checkpoint.taskId }
            val stamped = checkpoint.copy(updatedAtMs = System.currentTimeMillis())
            if (idx >= 0) {
                current[idx] = stamped
            } else {
                current.add(0, stamped)
            }
            val trimmed = current
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_CHECKPOINTS)
            _checkpointsFlow.value = trimmed
            persistLocked(trimmed)
        }
    }

    fun remove(taskId: String, deleteTempFile: Boolean = true) {
        val removed = synchronized(lock) {
            val current = _checkpointsFlow.value.toMutableList()
            val target = current.firstOrNull { it.taskId == taskId }
            if (target != null) {
                current.removeAll { it.taskId == taskId }
                _checkpointsFlow.value = current
                persistLocked(current)
            }
            target
        }
        if (deleteTempFile && removed != null && removed.bodyTempFilePath.isNotBlank()) {
            runCatching { File(removed.bodyTempFilePath).delete() }
        }
    }

    internal fun normalizeAfterProcessRestart(
        list: List<BookChapterDownloadCheckpoint>
    ): List<BookChapterDownloadCheckpoint> {
        return list.mapNotNull { cp ->
            val tempFile = cp.bodyTempFilePath.takeIf { it.isNotBlank() }?.let(::File)
            val hasValidTemp = tempFile != null && tempFile.exists()
            if (cp.savedChapters > 0 && (!hasValidTemp || (cp.committedBodyBytes > 0L && tempFile!!.length() < cp.committedBodyBytes))) {
                // Temp file was wiped or truncated below committed watermark; rewind cleanly to 0
                cp.copy(
                    nextChapterIndex = 0,
                    savedChapters = 0,
                    skippedChapters = 0,
                    committedBodyBytes = 0L,
                    completedChapterUrls = emptyList(),
                    status = BookChapterDownloadStatus.INTERRUPTED,
                    stopReason = "缓存临时文件已失效，点继续将从头重新下载"
                )
            } else if (cp.status == BookChapterDownloadStatus.DOWNLOADING) {
                cp.copy(
                    status = BookChapterDownloadStatus.INTERRUPTED,
                    stopReason = if (cp.savedChapters > 0) {
                        "上次下载意外中断，已保留前 ${cp.savedChapters} 章进度，可接续下载"
                    } else {
                        "上次下载意外中断，可点击继续下载"
                    }
                )
            } else {
                cp
            }
        }
    }

    private fun loadFromJson(raw: String?): List<BookChapterDownloadCheckpoint> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<BookChapterDownloadCheckpoint>>() {}.type
            gson.fromJson<List<BookChapterDownloadCheckpoint>>(raw, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(list: List<BookChapterDownloadCheckpoint>) {
        val sp = prefs
        val file = backingFile
        if (sp == null && file == null) return
        runCatching {
            val json = gson.toJson(list)
            if (sp != null) {
                sp.edit().putString(KEY_CHECKPOINTS, json).apply()
            }
            if (file != null) {
                file.parentFile?.mkdirs()
                file.writeText(json, StandardCharsets.UTF_8)
            }
        }
    }
}
