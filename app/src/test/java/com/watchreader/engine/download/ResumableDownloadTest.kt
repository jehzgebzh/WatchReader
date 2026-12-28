package com.watchreader.engine.download

import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.engine.web.BrowserDownloadManager
import com.watchreader.engine.web.BrowserDownloadRecord
import com.watchreader.engine.web.BrowserDownloadStatus
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive unit tests for pause & HTTP Range resumable download engine and browser persistence:
 * 1. Pause mid-flight -> Range 206 resume -> byte-identical completion.
 * 2. Server ignores Range (returns 200 OK) -> safe truncate & restart without spliced corruption.
 * 3. Server ETag or Content-Range total length changed -> safe fallback restart without corruption.
 * 4. Process restart recovery of PAUSED & interrupted DOWNLOADING records -> Range resume completion.
 * 5. Cancel cleans up both `.part` temporary file and persisted record.
 * 6. Truncated stream (Content-Length mismatch) is rejected and never marked complete.
 */
class ResumableDownloadTest {

    @After
    fun tearDown() {
        BrowserDownloadHistoryStore.resetForTest()
    }

    private class ThrottledBytesInputStream(
        private val data: ByteArray,
        private val chunkSize: Int = 8 * 1024,
        private val delayPerChunkMs: Long = 8L
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int {
            if (pos >= data.size) return -1
            return data[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            if (delayPerChunkMs > 0L) {
                try {
                    Thread.sleep(delayPerChunkMs)
                } catch (_: InterruptedException) {
                    // ignore
                }
            }
            val toCopy = minOf(len, chunkSize, data.size - pos)
            System.arraycopy(data, pos, b, off, toCopy)
            pos += toCopy
            return toCopy
        }
    }

    private class MockRangeDownloadServer(
        initialPayload: ByteArray,
        initialEtag: String = "\"etag-v1\"",
        initialLastMod: String = "Mon, 28 Dec 2026 10:00:00 GMT",
        var supportRange: Boolean = true,
        var truncateAfterBytes: Int = -1,
        var short206ContentLengthBytes: Int = -1,
        var delayPerChunkMs: Long = 6L
    ) : NanoHTTPD("127.0.0.1", 0) {

        val payloadRef = AtomicReference(initialPayload)
        val etagRef = AtomicReference(initialEtag)
        val lastModRef = AtomicReference(initialLastMod)
        val receivedRangeHeaders = CopyOnWriteArrayList<String?>()

        override fun serve(session: IHTTPSession): Response {
            val payload = payloadRef.get()
            val etag = etagRef.get()
            val lastMod = lastModRef.get()
            val rangeHeader = session.headers["range"]
            receivedRangeHeaders.add(rangeHeader)

            if (supportRange && !rangeHeader.isNullOrBlank()) {
                val match = Regex("""bytes=(\d+)-""").find(rangeHeader)
                val start = match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                if (start >= payload.size) {
                    val r416 = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                    r416.addHeader("Content-Range", "bytes */${payload.size}")
                    r416.addHeader("ETag", etag)
                    return r416
                }
                val slice = payload.copyOfRange(start.toInt(), payload.size)
                if (truncateAfterBytes > 0) {
                    val truncated = slice.copyOf(minOf(truncateAfterBytes, slice.size))
                    val resp = newFixedLengthResponse(
                        Response.Status.PARTIAL_CONTENT,
                        "application/octet-stream",
                        ByteArrayInputStream(truncated),
                        slice.size.toLong() // Advertise full remaining Content-Length but cut off early!
                    )
                    resp.addHeader("Accept-Ranges", "bytes")
                    resp.addHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                    resp.addHeader("ETag", etag)
                    resp.addHeader("Last-Modified", lastMod)
                    return resp
                }
                if (short206ContentLengthBytes > 0) {
                    val shortSlice = slice.copyOf(minOf(short206ContentLengthBytes, slice.size))
                    val resp = newFixedLengthResponse(
                        Response.Status.PARTIAL_CONTENT,
                        "application/octet-stream",
                        ByteArrayInputStream(shortSlice),
                        shortSlice.size.toLong() // Stream matches Content-Length, but shorter than Content-Range/total!
                    )
                    resp.addHeader("Accept-Ranges", "bytes")
                    resp.addHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                    resp.addHeader("ETag", etag)
                    resp.addHeader("Last-Modified", lastMod)
                    return resp
                }
                val resp = newFixedLengthResponse(
                    Response.Status.PARTIAL_CONTENT,
                    "application/octet-stream",
                    ThrottledBytesInputStream(slice, delayPerChunkMs = delayPerChunkMs),
                    slice.size.toLong()
                )
                resp.addHeader("Accept-Ranges", "bytes")
                resp.addHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                resp.addHeader("ETag", etag)
                resp.addHeader("Last-Modified", lastMod)
                return resp
            }

            if (truncateAfterBytes > 0) {
                val truncated = payload.copyOf(minOf(truncateAfterBytes, payload.size))
                val resp = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/octet-stream",
                    ByteArrayInputStream(truncated),
                    payload.size.toLong() // Advertise full length but terminate early!
                )
                resp.addHeader("ETag", etag)
                return resp
            }

            val resp = newFixedLengthResponse(
                Response.Status.OK,
                "application/octet-stream",
                ThrottledBytesInputStream(payload, delayPerChunkMs = delayPerChunkMs),
                payload.size.toLong()
            )
            resp.addHeader("ETag", etag)
            resp.addHeader("Last-Modified", lastMod)
            return resp
        }
    }

    private fun deterministicBytes(size: Int, seed: Int): ByteArray {
        return ByteArray(size) { i -> ((i * 31 + seed) and 0xFF).toByte() }
    }

    @Test
    fun pauseMidFlightAndResumeViaHttp206RangeProducesByteIdenticalFile() {
        val payload = deterministicBytes(128 * 1024, seed = 7)
        val server = MockRangeDownloadServer(payload, initialEtag = "\"apk-v1\"", delayPerChunkMs = 10L)
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_206_").toFile()
        try {
            val url = "http://127.0.0.1:${server.listeningPort}/app.apk"
            val destFile = File(tempDir, "app.apk")
            val partFile = File(tempDir, "app.apk.part")

            // Phase 1: Start download and pause once >= 24KB received
            val control1 = DownloadControlHandle()
            val outcome1 = ResumableHttpDownloader.download(
                url = url,
                destFile = destFile,
                tempFile = partFile,
                control = control1,
                onProgress = { p ->
                    if (p.downloadedBytes >= 24 * 1024L && !control1.isPaused) {
                        control1.requestPause()
                    }
                }
            )
            assertTrue("Expected Paused outcome, got $outcome1", outcome1 is ResumableDownloadOutcome.Paused)
            val paused = outcome1 as ResumableDownloadOutcome.Paused
            assertTrue("Part file must be preserved on pause", partFile.exists())
            assertTrue("Partial bytes must be > 0 and < full size", paused.downloadedBytes in 1L until payload.size.toLong())
            assertEquals(paused.downloadedBytes, partFile.length())
            assertFalse("Destination file must not exist while paused", destFile.exists())

            // Phase 2: Resume with persisted checkpoint -> must send Range header and get 206
            val checkpoint = ResumableCheckpoint(
                url = url,
                etag = paused.etag,
                lastModified = paused.lastModified,
                totalBytes = paused.totalBytes,
                downloadedBytes = paused.downloadedBytes
            )
            val outcome2 = ResumableHttpDownloader.download(
                url = url,
                destFile = destFile,
                tempFile = partFile,
                checkpoint = checkpoint
            )
            assertTrue("Expected Completed outcome, got $outcome2", outcome2 is ResumableDownloadOutcome.Completed)
            val completed = outcome2 as ResumableDownloadOutcome.Completed
            assertEquals(paused.downloadedBytes, completed.resumedFromBytes)
            assertFalse(completed.fellBackToRestart)
            assertEquals("bytes=${paused.downloadedBytes}-", server.receivedRangeHeaders.last())
            assertTrue(destFile.exists())
            assertFalse("Temp part file should be removed after promotion", partFile.exists())
            assertArrayEquals(payload, destFile.readBytes())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun serverReturningHttp200InsteadOf206SafelyTruncatesAndRestartsWithoutCorruption() {
        val payload = deterministicBytes(64 * 1024, seed = 13)
        val server = MockRangeDownloadServer(payload, supportRange = false, delayPerChunkMs = 0L)
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_200_fallback_").toFile()
        try {
            val url = "http://127.0.0.1:${server.listeningPort}/book.epub"
            val destFile = File(tempDir, "book.epub")
            val partFile = File(tempDir, "book.epub.part")

            // Seed a pre-existing partial file (simulating a previously paused task)
            partFile.writeBytes(payload.copyOf(16 * 1024))
            val checkpoint = ResumableCheckpoint(
                url = url,
                etag = "\"etag-v1\"",
                totalBytes = payload.size.toLong(),
                downloadedBytes = partFile.length()
            )

            val outcome = ResumableHttpDownloader.download(
                url = url,
                destFile = destFile,
                tempFile = partFile,
                checkpoint = checkpoint
            )
            assertTrue("Expected Completed outcome, got $outcome", outcome is ResumableDownloadOutcome.Completed)
            val completed = outcome as ResumableDownloadOutcome.Completed
            assertTrue("Must mark fellBackToRestart=true on HTTP 200", completed.fellBackToRestart)
            assertEquals(0L, completed.resumedFromBytes)
            assertEquals(payload.size.toLong(), destFile.length())
            assertArrayEquals("File must not be spliced/corrupted", payload, destFile.readBytes())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun etagChangeAndTotalLengthChangeBothTriggerSafeCleanRestart() {
        val payloadV1 = deterministicBytes(64 * 1024, seed = 21)
        val payloadV2SameSize = deterministicBytes(64 * 1024, seed = 99)
        val payloadV3DifferentSize = deterministicBytes(80 * 1024, seed = 55)

        val server = MockRangeDownloadServer(payloadV1, initialEtag = "\"v1\"", supportRange = true, delayPerChunkMs = 0L)
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_etag_size_").toFile()
        try {
            val url = "http://127.0.0.1:${server.listeningPort}/update.apk"

            // Case A: ETag changed while paused (same total size) -> MUST discard old bytes & download v2 cleanly
            val destA = File(tempDir, "case_etag.apk")
            val partA = File(tempDir, "case_etag.apk.part")
            partA.writeBytes(payloadV1.copyOf(20 * 1024))
            server.payloadRef.set(payloadV2SameSize)
            server.etagRef.set("\"v2\"")

            val outA = ResumableHttpDownloader.download(
                url = url,
                destFile = destA,
                tempFile = partA,
                checkpoint = ResumableCheckpoint(
                    url = url,
                    etag = "\"v1\"",
                    totalBytes = payloadV1.size.toLong(),
                    downloadedBytes = partA.length()
                )
            )
            assertTrue("Expected Completed outcome on ETag change fallback, got $outA", outA is ResumableDownloadOutcome.Completed)
            val compA = outA as ResumableDownloadOutcome.Completed
            assertTrue(compA.fellBackToRestart)
            assertArrayEquals("ETag fallback must produce exact v2 content", payloadV2SameSize, destA.readBytes())

            // Case B: Total length changed while paused (even if ETag omitted) -> MUST restart cleanly
            val destB = File(tempDir, "case_size.apk")
            val partB = File(tempDir, "case_size.apk.part")
            partB.writeBytes(payloadV2SameSize.copyOf(20 * 1024))
            server.payloadRef.set(payloadV3DifferentSize)
            server.etagRef.set("")

            val outB = ResumableHttpDownloader.download(
                url = url,
                destFile = destB,
                tempFile = partB,
                checkpoint = ResumableCheckpoint(
                    url = url,
                    etag = "",
                    totalBytes = payloadV2SameSize.size.toLong(),
                    downloadedBytes = partB.length()
                )
            )
            assertTrue("Expected Completed outcome on length change fallback, got $outB", outB is ResumableDownloadOutcome.Completed)
            val compB = outB as ResumableDownloadOutcome.Completed
            assertTrue(compB.fellBackToRestart)
            assertEquals(payloadV3DifferentSize.size.toLong(), destB.length())
            assertArrayEquals("Size change fallback must produce exact v3 content", payloadV3DifferentSize, destB.readBytes())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun processRestartRestoresPausedAndInterruptedTasksAndCompletesViaRangeResume() = runBlocking {
        val payload = deterministicBytes(72 * 1024, seed = 42)
        val server = MockRangeDownloadServer(payload, initialEtag = "\"persist-v1\"", supportRange = true, delayPerChunkMs = 0L)
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_restart_").toFile()
        try {
            val stateFile = File(tempDir, "downloads_state.json")
            val destPaused = File(tempDir, "paused_file.apk")
            val partPaused = File(tempDir, "paused_file.apk.part")
            val destInterrupted = File(tempDir, "interrupted_file.txt")
            val partInterrupted = File(tempDir, "interrupted_file.txt.part")

            partPaused.writeBytes(payload.copyOf(25 * 1024))
            partInterrupted.writeBytes(payload.copyOf(18 * 1024))

            BrowserDownloadHistoryStore.initWithStateFile(stateFile)
            val url = "http://127.0.0.1:${server.listeningPort}/file.bin"
            val recPaused = BrowserDownloadRecord(
                id = "rec-paused",
                fileName = "paused_file.apk",
                url = url,
                localPath = destPaused.absolutePath,
                extension = "apk",
                status = BrowserDownloadStatus.PAUSED,
                downloadedBytes = partPaused.length(),
                totalBytes = payload.size.toLong(),
                tempFilePath = partPaused.absolutePath,
                etag = "\"persist-v1\""
            )
            val recInterrupted = BrowserDownloadRecord(
                id = "rec-killed",
                fileName = "interrupted_file.txt",
                url = url,
                localPath = destInterrupted.absolutePath,
                extension = "txt",
                status = BrowserDownloadStatus.DOWNLOADING,
                downloadedBytes = 1024L, // stale before crash
                totalBytes = payload.size.toLong(),
                tempFilePath = partInterrupted.absolutePath,
                etag = "\"persist-v1\""
            )
            BrowserDownloadHistoryStore.upsert(recPaused)
            BrowserDownloadHistoryStore.upsert(recInterrupted)

            // Simulate full process death and cold restart
            BrowserDownloadHistoryStore.resetForTest()
            assertTrue(BrowserDownloadHistoryStore.recordsFlow.value.isEmpty())

            BrowserDownloadHistoryStore.initWithStateFile(stateFile)
            val restoredPaused = BrowserDownloadHistoryStore.getById("rec-paused")
            val restoredKilled = BrowserDownloadHistoryStore.getById("rec-killed")
            assertNotNull(restoredPaused)
            assertNotNull(restoredKilled)
            assertEquals(BrowserDownloadStatus.PAUSED, restoredPaused!!.status)
            assertEquals(25 * 1024L, restoredPaused.downloadedBytes)
            // Leftover DOWNLOADING with surviving .part must be recovered as PAUSED with actual disk length
            assertEquals(BrowserDownloadStatus.PAUSED, restoredKilled!!.status)
            assertEquals(18 * 1024L, restoredKilled.downloadedBytes)

            // Resume restored paused task -> must finish cleanly via Range 206
            val outcome = BrowserDownloadManager.executeSynchronously(restoredPaused)
            assertTrue(outcome is ResumableDownloadOutcome.Completed)
            assertEquals(25 * 1024L, (outcome as ResumableDownloadOutcome.Completed).resumedFromBytes)
            assertArrayEquals(payload, destPaused.readBytes())
            val finalRec = BrowserDownloadHistoryStore.getById("rec-paused")
            assertEquals(BrowserDownloadStatus.SUCCESS, finalRec?.status)
            assertEquals(payload.size.toLong(), finalRec?.sizeBytes)
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cancelDeletesTempFileAndPersistedRecordAndTruncatedStreamFailsIntegrityCheck() {
        val payload = deterministicBytes(48 * 1024, seed = 77)
        val server = MockRangeDownloadServer(
            payload,
            initialEtag = "\"trunc-v1\"",
            truncateAfterBytes = 10 * 1024,
            delayPerChunkMs = 0L
        )
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_cancel_integrity_").toFile()
        try {
            // 1. Integrity check: truncated stream (10KB received vs 48KB Content-Length) must FAIL
            val url = "http://127.0.0.1:${server.listeningPort}/broken.apk"
            val destBroken = File(tempDir, "broken.apk")
            val partBroken = File(tempDir, "broken.apk.part")
            val outBroken = ResumableHttpDownloader.download(
                url = url,
                destFile = destBroken,
                tempFile = partBroken
            )
            assertTrue("Truncated stream must fail integrity check, got $outBroken", outBroken is ResumableDownloadOutcome.Failed)
            assertFalse("Corrupted destination file must never be promoted", destBroken.exists())
            assertTrue("Partial temp file should be retained for retry/resume", partBroken.exists())

            // 2. Cancel removes temp file AND removes persisted record
            val stateFile = File(tempDir, "cancel_state.json")
            BrowserDownloadHistoryStore.initWithStateFile(stateFile)
            val rec = BrowserDownloadRecord(
                id = "rec-to-cancel",
                fileName = "broken.apk",
                url = url,
                localPath = destBroken.absolutePath,
                extension = "apk",
                status = BrowserDownloadStatus.PAUSED,
                downloadedBytes = partBroken.length(),
                totalBytes = payload.size.toLong(),
                tempFilePath = partBroken.absolutePath
            )
            BrowserDownloadHistoryStore.upsert(rec)
            assertNotNull(BrowserDownloadHistoryStore.getById("rec-to-cancel"))

            BrowserDownloadManager.cancel("rec-to-cancel")

            assertFalse("Temp file must be deleted on cancel", partBroken.exists())
            assertTrue("Record must be removed on cancel", BrowserDownloadHistoryStore.getById("rec-to-cancel") == null)
            // Verify persistence also removed it across restart
            BrowserDownloadHistoryStore.resetForTest()
            BrowserDownloadHistoryStore.initWithStateFile(stateFile)
            assertTrue(BrowserDownloadHistoryStore.recordsFlow.value.isEmpty())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resumed206ContentLengthMismatchNeverMarksCompleteAndAllowsCleanRecovery() = runBlocking {
        val payload = deterministicBytes(64 * 1024, seed = 88)
        val server = MockRangeDownloadServer(
            payload,
            initialEtag = "\"resume-integrity-v1\"",
            supportRange = true,
            delayPerChunkMs = 0L
        )
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val tempDir = Files.createTempDirectory("resumable_206_integrity_").toFile()
        try {
            val stateFile = File(tempDir, "resume_integrity_state.json")
            BrowserDownloadHistoryStore.initWithStateFile(stateFile)
            val url = "http://127.0.0.1:${server.listeningPort}/firmware.apk"

            // Case 1: 206 resume stream terminates early (written < declared Content-Length)
            val dest1 = File(tempDir, "trunc_206.apk")
            val part1 = File(tempDir, "trunc_206.apk.part")
            part1.writeBytes(payload.copyOf(20 * 1024))
            val rec1 = BrowserDownloadRecord(
                id = "rec-206-trunc",
                fileName = "trunc_206.apk",
                url = url,
                localPath = dest1.absolutePath,
                extension = "apk",
                status = BrowserDownloadStatus.PAUSED,
                downloadedBytes = part1.length(),
                totalBytes = payload.size.toLong(),
                tempFilePath = part1.absolutePath,
                etag = "\"resume-integrity-v1\""
            )
            BrowserDownloadHistoryStore.upsert(rec1)

            server.truncateAfterBytes = 12 * 1024 // Only 12KB sent when remaining Content-Length is 44KB
            val failOut1 = BrowserDownloadManager.executeSynchronously(rec1)
            assertTrue("Truncated 206 resume MUST fail, got $failOut1", failOut1 is ResumableDownloadOutcome.Failed)
            assertFalse("Incomplete resumed file MUST NOT be promoted to dest", dest1.exists())
            assertTrue("Partial temp file should be retained for next resume", part1.exists())
            assertEquals(BrowserDownloadStatus.FAILED, BrowserDownloadHistoryStore.getById("rec-206-trunc")?.status)

            // Case 2: 206 response declares Content-Length shorter than Content-Range/total (stream finishes cleanly at short length)
            val dest2 = File(tempDir, "short_cl_206.apk")
            val part2 = File(tempDir, "short_cl_206.apk.part")
            part2.writeBytes(payload.copyOf(20 * 1024))
            val rec2 = BrowserDownloadRecord(
                id = "rec-206-short-cl",
                fileName = "short_cl_206.apk",
                url = url,
                localPath = dest2.absolutePath,
                extension = "apk",
                status = BrowserDownloadStatus.PAUSED,
                downloadedBytes = part2.length(),
                totalBytes = payload.size.toLong(),
                tempFilePath = part2.absolutePath,
                etag = "\"resume-integrity-v1\""
            )
            BrowserDownloadHistoryStore.upsert(rec2)

            server.truncateAfterBytes = -1
            server.short206ContentLengthBytes = 10 * 1024 // Server sends 10KB with Content-Length: 10240 while Content-Range total is 65536
            val failOut2 = BrowserDownloadManager.executeSynchronously(rec2)
            assertTrue("Short Content-Length 206 resume MUST fail, got $failOut2", failOut2 is ResumableDownloadOutcome.Failed)
            assertFalse("Short resumed file MUST NOT be promoted to dest", dest2.exists())
            assertEquals(BrowserDownloadStatus.FAILED, BrowserDownloadHistoryStore.getById("rec-206-short-cl")?.status)

            // Case 3: Pure validator rejects all 4 mismatch combinations
            assertNotNull(
                ResumableHttpDownloader.verifyCompletedIntegrity(
                    appendMode = true,
                    resumedFrom = 20_000L,
                    writtenThisPass = 10_000L,
                    declaredContentLength = 40_000L,
                    expectedFinalTotal = 60_000L,
                    rangeExpectedBytes = 40_000L,
                    actualFileLen = 30_000L
                )
            )
            assertNotNull(
                ResumableHttpDownloader.verifyCompletedIntegrity(
                    appendMode = true,
                    resumedFrom = 20_000L,
                    writtenThisPass = 40_000L,
                    declaredContentLength = 40_000L,
                    expectedFinalTotal = 60_000L,
                    rangeExpectedBytes = 40_000L,
                    actualFileLen = 59_000L // actual disk bytes != resumedFrom + Content-Length
                )
            )
            assertNotNull(
                ResumableHttpDownloader.verifyCompletedIntegrity(
                    appendMode = true,
                    resumedFrom = 20_000L,
                    writtenThisPass = 30_000L,
                    declaredContentLength = 30_000L,
                    expectedFinalTotal = 60_000L,
                    rangeExpectedBytes = 40_000L,
                    actualFileLen = 50_000L
                )
            )
            assertEquals(
                null,
                ResumableHttpDownloader.verifyCompletedIntegrity(
                    appendMode = true,
                    resumedFrom = 20_000L,
                    writtenThisPass = 40_000L,
                    declaredContentLength = 40_000L,
                    expectedFinalTotal = 60_000L,
                    rangeExpectedBytes = 40_000L,
                    actualFileLen = 60_000L
                )
            )

            // Case 4: Once server recovers, retrying rec1 resumes cleanly to 100% byte-identical completion!
            server.short206ContentLengthBytes = -1
            val recoveredRec1 = BrowserDownloadHistoryStore.getById("rec-206-trunc")!!
            val okOut = BrowserDownloadManager.executeSynchronously(recoveredRec1)
            assertTrue("Retry after failed 206 resume should complete cleanly, got $okOut", okOut is ResumableDownloadOutcome.Completed)
            assertEquals(BrowserDownloadStatus.SUCCESS, BrowserDownloadHistoryStore.getById("rec-206-trunc")?.status)
            assertArrayEquals(payload, dest1.readBytes())
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }
}
