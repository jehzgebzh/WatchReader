package com.watchreader.engine.web

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.download.DownloadControlHandle
import com.watchreader.engine.download.ResumableCheckpoint
import com.watchreader.engine.download.ResumableDownloadOutcome
import com.watchreader.engine.download.ResumableHttpDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-scoped resumable download manager for WebView browser downloads & proactive URL
 * downloads. Survives Compose navigation/backgrounding and persists full pause/resume checkpoints
 * inside [BrowserDownloadHistoryStore].
 */
object BrowserDownloadManager {

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeHandles = ConcurrentHashMap<String, DownloadControlHandle>()

    fun isTaskRunning(recordId: String): Boolean = activeHandles.containsKey(recordId)

    fun startNewDownload(
        url: String,
        fileName: String,
        extension: String,
        destFile: File,
        headers: Map<String, String> = emptyMap(),
        autoImportToShelf: Boolean = false,
        bookRepository: BookRepository? = null,
        client: OkHttpClient = ResumableHttpDownloader.defaultDownloadClient,
        onBookImported: ((Long, String, Int) -> Unit)? = null,
        onApkDownloaded: ((File, String) -> String?)? = null,
        onStatusNotice: ((String, Boolean) -> Unit)? = null
    ): BrowserDownloadRecord {
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")
        val record = BrowserDownloadRecord(
            id = UUID.randomUUID().toString(),
            fileName = fileName,
            url = url,
            localPath = destFile.absolutePath,
            extension = extension,
            sizeBytes = 0L,
            status = BrowserDownloadStatus.DOWNLOADING,
            note = "正在连接...",
            downloadedBytes = 0L,
            totalBytes = -1L,
            tempFilePath = tempFile.absolutePath,
            headersJson = if (headers.isEmpty()) "" else gson.toJson(headers),
            autoImportToShelf = autoImportToShelf
        )
        BrowserDownloadHistoryStore.upsert(record)
        launchExecution(
            record = record,
            bookRepository = bookRepository,
            client = client,
            onBookImported = onBookImported,
            onApkDownloaded = onApkDownloaded,
            onStatusNotice = onStatusNotice
        )
        return record
    }

    fun resumeOrRetry(
        recordId: String,
        overrideHeaders: Map<String, String> = emptyMap(),
        bookRepository: BookRepository? = null,
        client: OkHttpClient = ResumableHttpDownloader.defaultDownloadClient,
        onBookImported: ((Long, String, Int) -> Unit)? = null,
        onApkDownloaded: ((File, String) -> String?)? = null,
        onStatusNotice: ((String, Boolean) -> Unit)? = null
    ): Boolean {
        if (activeHandles.containsKey(recordId)) return false
        val existing = BrowserDownloadHistoryStore.getById(recordId) ?: return false
        if (existing.status == BrowserDownloadStatus.SUCCESS) return false

        val destFile = File(existing.localPath)
        val tempFile = if (existing.tempFilePath.isNotBlank()) {
            File(existing.tempFilePath)
        } else {
            File(destFile.parentFile, "${destFile.name}.part")
        }
        val persistedHeaders = parseHeaders(existing.headersJson)
        val mergedHeaders = LinkedHashMap<String, String>().apply {
            putAll(persistedHeaders)
            overrideHeaders.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) put(k, v) }
        }
        val existingBytes = if (tempFile.exists()) tempFile.length() else 0L
        val resumedRecord = existing.copy(
            status = BrowserDownloadStatus.DOWNLOADING,
            downloadedBytes = existingBytes,
            tempFilePath = tempFile.absolutePath,
            headersJson = if (mergedHeaders.isEmpty()) "" else gson.toJson(mergedHeaders),
            note = if (existingBytes > 0L) "正在断点续传..." else "正在重新下载..."
        )
        BrowserDownloadHistoryStore.upsert(resumedRecord)
        launchExecution(
            record = resumedRecord,
            bookRepository = bookRepository,
            client = client,
            onBookImported = onBookImported,
            onApkDownloaded = onApkDownloaded,
            onStatusNotice = onStatusNotice
        )
        return true
    }

    fun pause(recordId: String): Boolean {
        val handle = activeHandles[recordId] ?: return false
        handle.requestPause()
        return true
    }

    fun cancel(recordId: String) {
        val handle = activeHandles.remove(recordId)
        if (handle != null) {
            handle.requestCancel()
        }
        BrowserDownloadHistoryStore.remove(
            recordId = recordId,
            deleteLocalFile = false,
            deleteTempFile = true
        )
    }

    /**
     * Synchronous execution helper (also directly callable by pure-JVM tests without sleeping).
     */
    internal suspend fun executeSynchronously(
        record: BrowserDownloadRecord,
        control: DownloadControlHandle = DownloadControlHandle(),
        bookRepository: BookRepository? = null,
        client: OkHttpClient = ResumableHttpDownloader.defaultDownloadClient,
        onBookImported: ((Long, String, Int) -> Unit)? = null,
        onApkDownloaded: ((File, String) -> String?)? = null,
        onStatusNotice: ((String, Boolean) -> Unit)? = null
    ): ResumableDownloadOutcome {
        activeHandles[record.id] = control
        val destFile = File(record.localPath)
        val tempFile = if (record.tempFilePath.isNotBlank()) {
            File(record.tempFilePath)
        } else {
            File(destFile.parentFile, "${destFile.name}.part")
        }
        val headers = parseHeaders(record.headersJson)
        val checkpoint = ResumableCheckpoint(
            url = record.url,
            etag = record.etag,
            lastModified = record.lastModified,
            totalBytes = record.totalBytes,
            downloadedBytes = if (tempFile.exists()) tempFile.length() else record.downloadedBytes
        )

        var latestRecord = record
        return try {
            val outcome = ResumableHttpDownloader.download(
                url = record.url,
                destFile = destFile,
                tempFile = tempFile,
                checkpoint = checkpoint,
                headers = headers,
                control = control,
                client = client,
                onProgress = { progress ->
                    val prefix = when {
                        progress.fellBackToRestart -> "已从头下载："
                        progress.resumedFromBytes > 0L -> "断点续传中："
                        else -> "下载中："
                    }
                    val noteText = if (progress.totalBytes > 0L) {
                        "$prefix${progress.percent}% (${formatBytes(progress.downloadedBytes)} / ${formatBytes(progress.totalBytes)})"
                    } else {
                        "${prefix}已下载 ${formatBytes(progress.downloadedBytes)}"
                    }
                    latestRecord = latestRecord.copy(
                        status = BrowserDownloadStatus.DOWNLOADING,
                        downloadedBytes = progress.downloadedBytes,
                        totalBytes = progress.totalBytes,
                        etag = progress.etag.ifBlank { latestRecord.etag },
                        lastModified = progress.lastModified.ifBlank { latestRecord.lastModified },
                        tempFilePath = tempFile.absolutePath,
                        note = noteText
                    )
                    BrowserDownloadHistoryStore.upsert(latestRecord)
                }
            )

            when (outcome) {
                is ResumableDownloadOutcome.Completed -> {
                    val fileSize = outcome.destFile.length()
                    if (latestRecord.autoImportToShelf && bookRepository != null) {
                        val imported = runCatching { bookRepository.importLocalFile(outcome.destFile) }
                        imported.onSuccess { book ->
                            BrowserDownloadHistoryStore.upsert(
                                latestRecord.copy(
                                    sizeBytes = fileSize,
                                    downloadedBytes = fileSize,
                                    totalBytes = fileSize,
                                    status = BrowserDownloadStatus.SUCCESS,
                                    importedBookId = book.id,
                                    tempFilePath = "",
                                    etag = outcome.etag,
                                    lastModified = outcome.lastModified,
                                    note = "已自动分章入架（${book.totalChapters}章）"
                                )
                            )
                            onBookImported?.invoke(book.id, book.title, book.totalChapters)
                        }.onFailure { err ->
                            BrowserDownloadHistoryStore.upsert(
                                latestRecord.copy(
                                    sizeBytes = fileSize,
                                    downloadedBytes = fileSize,
                                    totalBytes = fileSize,
                                    status = BrowserDownloadStatus.SUCCESS,
                                    tempFilePath = "",
                                    etag = outcome.etag,
                                    lastModified = outcome.lastModified,
                                    note = "已下载完成（自动入架失败：${err.message ?: "可手动导入"}）"
                                )
                            )
                            onStatusNotice?.invoke("下载完成，可在下载记录手动导入", false)
                        }
                    } else {
                        val extLower = latestRecord.extension.lowercase()
                        val mirroredPath = if (extLower == "apk") {
                            runCatching { onApkDownloaded?.invoke(outcome.destFile, latestRecord.fileName) }.getOrNull()
                        } else null
                        val doneNote = when {
                            outcome.fellBackToRestart && !outcome.fallbackReason.isNullOrBlank() ->
                                "已完成（${outcome.fallbackReason}）"
                            extLower == "zip" || extLower == "json" ->
                                "已保存，可在「下载记录」一键导入书源"
                            extLower == "apk" && !mirroredPath.isNullOrBlank() ->
                                "已保存到本地目录：$mirroredPath（可在下载记录或本地文件安装）"
                            extLower == "apk" ->
                                "已下载完成，可在「下载记录」或「本地文件」安装 APK"
                            else ->
                                "已下载完成并校验通过"
                        }
                        BrowserDownloadHistoryStore.upsert(
                            latestRecord.copy(
                                sizeBytes = fileSize,
                                downloadedBytes = fileSize,
                                totalBytes = fileSize,
                                status = BrowserDownloadStatus.SUCCESS,
                                tempFilePath = "",
                                etag = outcome.etag,
                                lastModified = outcome.lastModified,
                                note = doneNote
                            )
                        )
                        onStatusNotice?.invoke("下载完成：${latestRecord.fileName}", false)
                    }
                }

                is ResumableDownloadOutcome.Paused -> {
                    val pct = if (outcome.totalBytes > 0L) {
                        ((outcome.downloadedBytes * 100L) / outcome.totalBytes).toInt().coerceIn(0, 100)
                    } else 0
                    val pausedNote = if (outcome.totalBytes > 0L) {
                        "已暂停：$pct% (${formatBytes(outcome.downloadedBytes)} / ${formatBytes(outcome.totalBytes)})，点击继续续传"
                    } else {
                        "已暂停：已保存 ${formatBytes(outcome.downloadedBytes)}，点击继续续传"
                    }
                    BrowserDownloadHistoryStore.upsert(
                        latestRecord.copy(
                            status = BrowserDownloadStatus.PAUSED,
                            downloadedBytes = outcome.downloadedBytes,
                            totalBytes = outcome.totalBytes,
                            etag = outcome.etag,
                            lastModified = outcome.lastModified,
                            tempFilePath = outcome.tempFile.absolutePath,
                            note = pausedNote
                        )
                    )
                    onStatusNotice?.invoke("已暂停下载：${latestRecord.fileName}", false)
                }

                ResumableDownloadOutcome.Cancelled -> {
                    BrowserDownloadHistoryStore.remove(
                        recordId = latestRecord.id,
                        deleteLocalFile = false,
                        deleteTempFile = true
                    )
                    onStatusNotice?.invoke("已取消并清理临时文件", false)
                }

                is ResumableDownloadOutcome.Failed -> {
                    BrowserDownloadHistoryStore.upsert(
                        latestRecord.copy(
                            status = BrowserDownloadStatus.FAILED,
                            downloadedBytes = outcome.downloadedBytes,
                            totalBytes = outcome.totalBytes,
                            etag = outcome.etag,
                            lastModified = outcome.lastModified,
                            tempFilePath = outcome.tempFile.absolutePath,
                            note = "下载失败：${outcome.errorMessage}"
                        )
                    )
                    onStatusNotice?.invoke("下载失败：${outcome.errorMessage}", true)
                }
            }
            outcome
        } finally {
            activeHandles.remove(record.id, control)
        }
    }

    private fun launchExecution(
        record: BrowserDownloadRecord,
        bookRepository: BookRepository?,
        client: OkHttpClient,
        onBookImported: ((Long, String, Int) -> Unit)?,
        onApkDownloaded: ((File, String) -> String?)?,
        onStatusNotice: ((String, Boolean) -> Unit)?
    ) {
        val control = DownloadControlHandle()
        activeHandles[record.id] = control
        scope.launch {
            executeSynchronously(
                record = record,
                control = control,
                bookRepository = bookRepository,
                client = client,
                onBookImported = onBookImported,
                onApkDownloaded = onApkDownloaded,
                onStatusNotice = onStatusNotice
            )
        }
    }

    private fun parseHeaders(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        return runCatching {
            val type = object : TypeToken<Map<String, String>>() {}.type
            gson.fromJson<Map<String, String>>(json, type).orEmpty()
        }.getOrDefault(emptyMap())
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes <= 0L -> "0B"
            bytes < 1024L -> "${bytes}B"
            bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
            else -> String.format(Locale.US, "%.1fMB", bytes / (1024f * 1024f))
        }
    }
}
