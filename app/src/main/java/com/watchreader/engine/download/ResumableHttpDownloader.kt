package com.watchreader.engine.download

import com.watchreader.engine.device.WatchPerfProfile
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Checkpoint metadata persisted alongside a `.part` temporary file so downloads can safely resume
 * after manual pause, backgrounding, network drop, or full process kill.
 */
data class ResumableCheckpoint(
    val url: String = "",
    val etag: String = "",
    val lastModified: String = "",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L
)

/**
 * Cooperative control handle allowing UI / lifecycle callers to immediately pause or cancel an
 * active download (closing the underlying OkHttp Call so socket reads stop at once).
 */
class DownloadControlHandle {
    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    val isPaused: Boolean get() = paused.get()
    val isCancelled: Boolean get() = cancelled.get()

    internal fun attachCall(call: Call?) {
        activeCall.set(call)
        if (paused.get() || cancelled.get()) {
            runCatching { call?.cancel() }
        }
    }

    fun requestPause() {
        paused.set(true)
        runCatching { activeCall.get()?.cancel() }
    }

    fun requestCancel() {
        cancelled.set(true)
        runCatching { activeCall.get()?.cancel() }
    }
}

data class ResumableProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int,
    val etag: String,
    val lastModified: String,
    val resumedFromBytes: Long = 0L,
    val fellBackToRestart: Boolean = false
)

sealed class ResumableDownloadOutcome {
    data class Completed(
        val destFile: File,
        val totalBytes: Long,
        val etag: String,
        val lastModified: String,
        val resumedFromBytes: Long,
        val fellBackToRestart: Boolean,
        val fallbackReason: String? = null
    ) : ResumableDownloadOutcome()

    data class Paused(
        val tempFile: File,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val etag: String,
        val lastModified: String
    ) : ResumableDownloadOutcome()

    data object Cancelled : ResumableDownloadOutcome()

    data class Failed(
        val tempFile: File,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val etag: String,
        val lastModified: String,
        val errorMessage: String
    ) : ResumableDownloadOutcome()
}

internal data class ContentRangeInfo(
    val start: Long,
    val end: Long,
    val total: Long // -1 if "*"
)

/**
 * Shared HTTP Range resumable downloader used by WebView browser downloads, WebView component
 * installer, Watch OTA updater, and direct book-source downloads.
 *
 * Guarantees:
 * - Immediate stop on pause/cancel without waiting for read timeouts.
 * - Strict 206 Partial Content verification: checks range start offset, total size, ETag, and
 *   Last-Modified before appending; any mismatch or 200 OK safely truncates and restarts from 0
 *   so spliced/corrupted files can NEVER be produced.
 * - Preserves `.part` temp file on pause or transient network/IO failure; deletes `.part` on cancel.
 * - Verifies Content-Length / total byte count before atomically promoting `.part` to final file.
 */
object ResumableHttpDownloader {

    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 11; WatchReader) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    val defaultDownloadClient: OkHttpClient by lazy {
        val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode
        OkHttpClient.Builder()
            .connectionPool(
                ConnectionPool(
                    if (lowSpec) 2 else 4,
                    if (lowSpec) 60L else 120L,
                    TimeUnit.SECONDS
                )
            )
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    internal fun parseContentRange(header: String?): ContentRangeInfo? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
            .find(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalRaw = match.groupValues[3]
        val total = if (totalRaw == "*") -1L else (totalRaw.toLongOrNull() ?: -1L)
        return ContentRangeInfo(start, end, total)
    }

    internal fun parseUnsatisfiedTotal(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val match = Regex("""bytes\s+\*/(\d+)""", RegexOption.IGNORE_CASE).find(header.trim())
            ?: return -1L
        return match.groupValues[1].toLongOrNull() ?: -1L
    }

    internal fun verifyCompletedIntegrity(
        appendMode: Boolean,
        resumedFrom: Long,
        writtenThisPass: Long,
        declaredContentLength: Long,
        expectedFinalTotal: Long,
        rangeExpectedBytes: Long,
        actualFileLen: Long
    ): String? {
        if (declaredContentLength >= 0L && writtenThisPass != declaredContentLength) {
            return "传输不完整（本次接收 ${writtenThisPass}B，期望 Content-Length ${declaredContentLength}B），不得标记完成"
        }
        if (appendMode && declaredContentLength >= 0L && actualFileLen != resumedFrom + declaredContentLength) {
            return "续传字节数校验失败（实际文件 ${actualFileLen}B，期望 ${resumedFrom + declaredContentLength}B），不得标记完成"
        }
        if (appendMode && rangeExpectedBytes > 0L && writtenThisPass != rangeExpectedBytes) {
            return "续传区间长度不一致（本次写入 ${writtenThisPass}B，Content-Range 期望 ${rangeExpectedBytes}B），不得标记完成"
        }
        if (expectedFinalTotal > 0L && actualFileLen != expectedFinalTotal) {
            return "文件总长度完整性校验失败（实际 ${actualFileLen}B，期望 ${expectedFinalTotal}B），不得标记完成"
        }
        return null
    }

    /**
     * Pure validator deciding whether a 206 response is safe to append to an existing `.part` file.
     * Returns null if safe, or a human-readable fallback reason if the file changed on the server.
     */
    internal fun validatePartialResume(
        requestedOffset: Long,
        checkpoint: ResumableCheckpoint,
        contentRangeHeader: String?,
        responseEtag: String,
        responseLastModified: String
    ): Pair<Long, String?> {
        val rangeInfo = parseContentRange(contentRangeHeader)
            ?: return -1L to "服务端未返回有效 Content-Range，已安全从头下载"
        if (rangeInfo.start != requestedOffset) {
            return -1L to "续传偏移不一致（返回 ${rangeInfo.start}，期望 $requestedOffset），已安全从头下载"
        }
        if (checkpoint.totalBytes > 0L && rangeInfo.total > 0L && rangeInfo.total != checkpoint.totalBytes) {
            return -1L to "远端文件大小已变更（${checkpoint.totalBytes} -> ${rangeInfo.total}），已安全从头下载"
        }
        if (checkpoint.etag.isNotBlank() && responseEtag.isNotBlank() && responseEtag != checkpoint.etag) {
            return -1L to "远端文件 ETag 已变更，已安全从头下载"
        }
        if (checkpoint.etag.isBlank() &&
            checkpoint.lastModified.isNotBlank() &&
            responseLastModified.isNotBlank() &&
            responseLastModified != checkpoint.lastModified
        ) {
            return -1L to "远端文件修改时间已变更，已安全从头下载"
        }
        return rangeInfo.total to null
    }

    fun download(
        url: String,
        destFile: File,
        tempFile: File = File(destFile.parentFile, "${destFile.name}.part"),
        checkpoint: ResumableCheckpoint = ResumableCheckpoint(url = url),
        headers: Map<String, String> = emptyMap(),
        control: DownloadControlHandle = DownloadControlHandle(),
        client: OkHttpClient = defaultDownloadClient,
        maxBytes: Long = Long.MAX_VALUE,
        onProgress: (ResumableProgress) -> Unit = {}
    ): ResumableDownloadOutcome {
        destFile.parentFile?.mkdirs()
        tempFile.parentFile?.mkdirs()

        if (control.isCancelled) {
            runCatching { tempFile.delete() }
            return ResumableDownloadOutcome.Cancelled
        }
        if (control.isPaused) {
            val existing = if (tempFile.exists()) tempFile.length() else 0L
            return ResumableDownloadOutcome.Paused(
                tempFile = tempFile,
                downloadedBytes = existing,
                totalBytes = checkpoint.totalBytes,
                etag = checkpoint.etag,
                lastModified = checkpoint.lastModified
            )
        }

        var attemptOffset = if (tempFile.exists()) tempFile.length() else 0L
        var activeCheckpoint = checkpoint
        var fellBackToRestart = false
        var fallbackReason: String? = null

        // If local temp file somehow exceeded recorded totalBytes, safely reset from 0
        if (attemptOffset > 0L && activeCheckpoint.totalBytes > 0L && attemptOffset > activeCheckpoint.totalBytes) {
            runCatching { tempFile.delete() }
            attemptOffset = 0L
            fellBackToRestart = true
            fallbackReason = "本地临时文件超出预期大小，已安全从头下载"
        }

        // At most 2 passes: Pass 1 may attempt Range resume; if server metadata mismatches or returns
        // invalid 416, Pass 2 immediately restarts cleanly from byte 0 without splicing.
        for (pass in 0..1) {
            if (control.isCancelled) {
                runCatching { tempFile.delete() }
                return ResumableDownloadOutcome.Cancelled
            }
            if (control.isPaused) {
                val cur = if (tempFile.exists()) tempFile.length() else 0L
                return ResumableDownloadOutcome.Paused(
                    tempFile = tempFile,
                    downloadedBytes = cur,
                    totalBytes = activeCheckpoint.totalBytes,
                    etag = activeCheckpoint.etag,
                    lastModified = activeCheckpoint.lastModified
                )
            }

            val reqBuilder = Request.Builder().url(url).get()
            var hasUa = false
            for ((k, v) in headers) {
                if (k.isNotBlank() && v.isNotBlank()) {
                    if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                    if (!k.equals("Range", ignoreCase = true) && !k.equals("If-Range", ignoreCase = true)) {
                        reqBuilder.header(k, v)
                    }
                }
            }
            if (!hasUa) {
                reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
            }
            if (attemptOffset > 0L) {
                reqBuilder.header("Range", "bytes=$attemptOffset-")
            }

            val call = client.newCall(reqBuilder.build())
            control.attachCall(call)

            var trackedDownloaded = attemptOffset
            var trackedTotal = activeCheckpoint.totalBytes
            var trackedEtag = activeCheckpoint.etag
            var trackedLastMod = activeCheckpoint.lastModified
            var retryCleanFromZero = false

            try {
                call.execute().use { resp ->
                    val code = resp.code
                    val respEtag = resp.header("ETag")?.trim().orEmpty()
                    val respLastMod = resp.header("Last-Modified")?.trim().orEmpty()
                    val contentRange = resp.header("Content-Range")
                    val contentLength = resp.body?.contentLength() ?: -1L

                    // Handle HTTP 416 Range Not Satisfiable
                    if (code == 416 && attemptOffset > 0L) {
                        val serverTotal = parseUnsatisfiedTotal(contentRange)
                        if (serverTotal > 0L && attemptOffset == serverTotal && tempFile.exists()) {
                            // Local temp file already has every byte; verify and finalize!
                            promoteTempToDest(tempFile, destFile)
                            return ResumableDownloadOutcome.Completed(
                                destFile = destFile,
                                totalBytes = serverTotal,
                                etag = respEtag.ifBlank { trackedEtag },
                                lastModified = respLastMod.ifBlank { trackedLastMod },
                                resumedFromBytes = attemptOffset,
                                fellBackToRestart = fellBackToRestart,
                                fallbackReason = fallbackReason
                            )
                        }
                        if (pass == 0) {
                            runCatching { tempFile.delete() }
                            attemptOffset = 0L
                            activeCheckpoint = ResumableCheckpoint(url = url)
                            fellBackToRestart = true
                            fallbackReason = "续传区间失效(HTTP 416)，已安全从头下载"
                            retryCleanFromZero = true
                            return@use
                        }
                        return ResumableDownloadOutcome.Failed(
                            tempFile = tempFile,
                            downloadedBytes = attemptOffset,
                            totalBytes = trackedTotal,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            errorMessage = "下载失败 HTTP 416（区间不可满足）"
                        )
                    }

                    if (code !in 200..299) {
                        return ResumableDownloadOutcome.Failed(
                            tempFile = tempFile,
                            downloadedBytes = if (tempFile.exists()) tempFile.length() else 0L,
                            totalBytes = trackedTotal,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            errorMessage = "服务器返回 HTTP $code"
                        )
                    }

                    val appendMode: Boolean
                    val expectedFinalTotal: Long
                    val resumedFrom: Long
                    val rangeExpectedBytes: Long

                    if (attemptOffset > 0L && code == 206) {
                        val parsedRange = parseContentRange(contentRange)
                        val (parsedTotal, mismatchReason) = validatePartialResume(
                            requestedOffset = attemptOffset,
                            checkpoint = activeCheckpoint,
                            contentRangeHeader = contentRange,
                            responseEtag = respEtag,
                            responseLastModified = respLastMod
                        )
                        if (mismatchReason != null) {
                            if (pass == 0) {
                                runCatching { tempFile.delete() }
                                attemptOffset = 0L
                                activeCheckpoint = ResumableCheckpoint(url = url)
                                fellBackToRestart = true
                                fallbackReason = mismatchReason
                                retryCleanFromZero = true
                                return@use
                            }
                            return ResumableDownloadOutcome.Failed(
                                tempFile = tempFile,
                                downloadedBytes = 0L,
                                totalBytes = -1L,
                                etag = "",
                                lastModified = "",
                                errorMessage = mismatchReason
                            )
                        }
                        appendMode = true
                        resumedFrom = attemptOffset
                        rangeExpectedBytes = if (parsedRange != null && parsedRange.end >= parsedRange.start) {
                            parsedRange.end - parsedRange.start + 1L
                        } else -1L
                        expectedFinalTotal = when {
                            parsedTotal > 0L -> parsedTotal
                            contentLength >= 0L -> attemptOffset + contentLength
                            else -> activeCheckpoint.totalBytes
                        }
                        trackedEtag = respEtag.ifBlank { activeCheckpoint.etag }
                        trackedLastMod = respLastMod.ifBlank { activeCheckpoint.lastModified }
                    } else {
                        // Either fresh download (attemptOffset == 0) OR server returned 200 OK
                        // (ignoring Range): safely truncate and write from byte 0!
                        if (attemptOffset > 0L) {
                            fellBackToRestart = true
                            fallbackReason = "服务端不支持 Range 续传(HTTP $code)，已安全从头下载"
                        }
                        appendMode = false
                        resumedFrom = 0L
                        rangeExpectedBytes = -1L
                        trackedDownloaded = 0L
                        expectedFinalTotal = if (contentLength >= 0L) contentLength else -1L
                        trackedEtag = respEtag
                        trackedLastMod = respLastMod
                    }

                    trackedTotal = expectedFinalTotal
                    if (trackedTotal > maxBytes) {
                        return ResumableDownloadOutcome.Failed(
                            tempFile = tempFile,
                            downloadedBytes = trackedDownloaded,
                            totalBytes = trackedTotal,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            errorMessage = "文件体积超出上限，已中止下载"
                        )
                    }

                    val body = resp.body ?: return ResumableDownloadOutcome.Failed(
                        tempFile = tempFile,
                        downloadedBytes = if (tempFile.exists()) tempFile.length() else 0L,
                        totalBytes = trackedTotal,
                        etag = trackedEtag,
                        lastModified = trackedLastMod,
                        errorMessage = "服务器返回空响应体"
                    )

                    var writtenThisPass = 0L
                    var lastReportMs = 0L
                    var lastReportPct = -1

                    // Emit initial progress immediately so UI sees resumed offset or fallback restart
                    val initPct = computePercent(trackedDownloaded, trackedTotal)
                    onProgress(
                        ResumableProgress(
                            downloadedBytes = trackedDownloaded,
                            totalBytes = trackedTotal,
                            percent = initPct,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            resumedFromBytes = resumedFrom,
                            fellBackToRestart = fellBackToRestart
                        )
                    )

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile, appendMode).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (control.isCancelled) {
                                    output.flush()
                                    break
                                }
                                if (control.isPaused) {
                                    output.flush()
                                    break
                                }
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                writtenThisPass += read
                                trackedDownloaded += read

                                if (trackedDownloaded > maxBytes) {
                                    output.flush()
                                    return ResumableDownloadOutcome.Failed(
                                        tempFile = tempFile,
                                        downloadedBytes = trackedDownloaded,
                                        totalBytes = trackedTotal,
                                        etag = trackedEtag,
                                        lastModified = trackedLastMod,
                                        errorMessage = "下载流超过体积上限，已中止"
                                    )
                                }

                                val now = System.currentTimeMillis()
                                val pct = computePercent(trackedDownloaded, trackedTotal)
                                if (now - lastReportMs >= 200L || (pct != lastReportPct && pct == 100)) {
                                    lastReportMs = now
                                    lastReportPct = pct
                                    onProgress(
                                        ResumableProgress(
                                            downloadedBytes = trackedDownloaded,
                                            totalBytes = trackedTotal,
                                            percent = pct,
                                            etag = trackedEtag,
                                            lastModified = trackedLastMod,
                                            resumedFromBytes = resumedFrom,
                                            fellBackToRestart = fellBackToRestart
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    if (control.isCancelled) {
                        runCatching { tempFile.delete() }
                        return ResumableDownloadOutcome.Cancelled
                    }
                    if (control.isPaused) {
                        val savedLen = if (tempFile.exists()) tempFile.length() else trackedDownloaded
                        return ResumableDownloadOutcome.Paused(
                            tempFile = tempFile,
                            downloadedBytes = savedLen,
                            totalBytes = trackedTotal,
                            etag = trackedEtag,
                            lastModified = trackedLastMod
                        )
                    }

                    // Strict post-download integrity verification (never mark complete on byte mismatch)
                    val actualFileLen = if (tempFile.exists()) tempFile.length() else 0L
                    val integrityError = verifyCompletedIntegrity(
                        appendMode = appendMode,
                        resumedFrom = resumedFrom,
                        writtenThisPass = writtenThisPass,
                        declaredContentLength = contentLength,
                        expectedFinalTotal = expectedFinalTotal,
                        rangeExpectedBytes = rangeExpectedBytes,
                        actualFileLen = actualFileLen
                    )
                    if (integrityError != null) {
                        return ResumableDownloadOutcome.Failed(
                            tempFile = tempFile,
                            downloadedBytes = actualFileLen,
                            totalBytes = expectedFinalTotal.takeIf { it > 0L } ?: trackedTotal,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            errorMessage = integrityError
                        )
                    }

                    promoteTempToDest(tempFile, destFile)
                    onProgress(
                        ResumableProgress(
                            downloadedBytes = actualFileLen,
                            totalBytes = if (expectedFinalTotal > 0L) expectedFinalTotal else actualFileLen,
                            percent = 100,
                            etag = trackedEtag,
                            lastModified = trackedLastMod,
                            resumedFromBytes = resumedFrom,
                            fellBackToRestart = fellBackToRestart
                        )
                    )
                    return ResumableDownloadOutcome.Completed(
                        destFile = destFile,
                        totalBytes = actualFileLen,
                        etag = trackedEtag,
                        lastModified = trackedLastMod,
                        resumedFromBytes = resumedFrom,
                        fellBackToRestart = fellBackToRestart,
                        fallbackReason = fallbackReason
                    )
                }
            } catch (ioe: IOException) {
                if (control.isCancelled) {
                    runCatching { tempFile.delete() }
                    return ResumableDownloadOutcome.Cancelled
                }
                if (control.isPaused) {
                    val savedLen = if (tempFile.exists()) tempFile.length() else trackedDownloaded
                    return ResumableDownloadOutcome.Paused(
                        tempFile = tempFile,
                        downloadedBytes = savedLen,
                        totalBytes = trackedTotal,
                        etag = trackedEtag,
                        lastModified = trackedLastMod
                    )
                }
                val savedLen = if (tempFile.exists()) tempFile.length() else trackedDownloaded
                val readable = when (ioe) {
                    is UnknownHostException -> "网络未连接或域名无法解析（已保留进度，可点击继续）"
                    is SocketTimeoutException -> "网络读取超时（已保留进度，可点击继续）"
                    else -> "网络或读写中断：${ioe.message ?: ioe.javaClass.simpleName}"
                }
                return ResumableDownloadOutcome.Failed(
                    tempFile = tempFile,
                    downloadedBytes = savedLen,
                    totalBytes = trackedTotal,
                    etag = trackedEtag,
                    lastModified = trackedLastMod,
                    errorMessage = readable
                )
            } catch (e: Exception) {
                if (control.isCancelled) {
                    runCatching { tempFile.delete() }
                    return ResumableDownloadOutcome.Cancelled
                }
                if (control.isPaused) {
                    val savedLen = if (tempFile.exists()) tempFile.length() else trackedDownloaded
                    return ResumableDownloadOutcome.Paused(
                        tempFile = tempFile,
                        downloadedBytes = savedLen,
                        totalBytes = trackedTotal,
                        etag = trackedEtag,
                        lastModified = trackedLastMod
                    )
                }
                val savedLen = if (tempFile.exists()) tempFile.length() else trackedDownloaded
                return ResumableDownloadOutcome.Failed(
                    tempFile = tempFile,
                    downloadedBytes = savedLen,
                    totalBytes = trackedTotal,
                    etag = trackedEtag,
                    lastModified = trackedLastMod,
                    errorMessage = e.message ?: "下载异常"
                )
            } finally {
                control.attachCall(null)
            }
            if (retryCleanFromZero) continue
        }

        return ResumableDownloadOutcome.Failed(
            tempFile = tempFile,
            downloadedBytes = if (tempFile.exists()) tempFile.length() else 0L,
            totalBytes = activeCheckpoint.totalBytes,
            etag = activeCheckpoint.etag,
            lastModified = activeCheckpoint.lastModified,
            errorMessage = "续传重试次数超限，请稍后重试"
        )
    }

    private fun promoteTempToDest(tempFile: File, destFile: File) {
        if (destFile.exists()) destFile.delete()
        if (!tempFile.renameTo(destFile)) {
            tempFile.copyTo(destFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun computePercent(downloaded: Long, total: Long): Int {
        if (total <= 0L) return 0
        return ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
    }
}
