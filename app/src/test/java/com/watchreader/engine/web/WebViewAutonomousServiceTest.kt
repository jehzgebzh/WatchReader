package com.watchreader.engine.web

import android.content.pm.PackageInstaller
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies autonomous WebView download service self-healing behavior:
 * 1. Already downloaded & valid APK -> reuses directly with zero redundant network requests.
 * 2. Already downloaded but corrupt/unusable APK -> deletes corrupt source file & redownloads cleanly.
 * 3. Primary download source serves corrupt/unusable APK -> deletes bad file & automatically switches
 *    to fallback mirror to obtain a valid APK.
 * 4. PackageInstaller failure auto-heal rules trigger only on corrupt/incompatible packages (capped
 *    by MAX_AUTO_HEAL_ATTEMPTS) and never loop on user cancellation.
 */
class WebViewAutonomousServiceTest {

    private fun makeMockApkBytes(validMagic: Boolean, tag: Byte, size: Int = 64 * 1024): ByteArray {
        val bytes = ByteArray(size) { i -> ((i * 17 + tag.toInt()) and 0xFF).toByte() }
        if (validMagic) {
            bytes[0] = 0x50 // 'P'
            bytes[1] = 0x4B // 'K'
            bytes[2] = 0x03
            bytes[3] = 0x04
        } else {
            bytes[0] = 0x00
            bytes[1] = 0x00
            bytes[2] = 0x00
            bytes[3] = 0x00
        }
        return bytes
    }

    private fun isValidMockApk(file: File): Boolean {
        if (!file.exists() || file.length() < 32 * 1024) return false
        val head = ByteArray(4)
        file.inputStream().use { if (it.read(head) < 4) return false }
        return head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() && head[2] == 0x03.toByte() && head[3] == 0x04.toByte()
    }

    private class MockWebViewMirrorServer(
        private val routes: Map<String, ByteArray>
    ) : NanoHTTPD("127.0.0.1", 0) {
        val requestCount = AtomicInteger(0)

        override fun serve(session: IHTTPSession): Response {
            requestCount.incrementAndGet()
            val payload = routes[session.uri]
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.android.package-archive",
                ByteArrayInputStream(payload),
                payload.size.toLong()
            )
        }
    }

    @Test
    fun existingValidLocalApkIsReusedDirectlyWithoutRedownloading() {
        val validApk = makeMockApkBytes(validMagic = true, tag = 1)
        val server = MockWebViewMirrorServer(mapOf("/good.apk" to validApk))
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val dir = Files.createTempDirectory("wv_reuse_valid_").toFile()
        try {
            val localApk = File(dir, "SystemWebView.apk")
            localApk.writeBytes(validApk)

            assertEquals(
                LocalWebViewApkDecision.USE_EXISTING_VALID,
                WebViewHealthManager.evaluateLocalApkAndDecide(localApk, File(dir, "SystemWebView.apk.part"), ::isValidMockApk)
            )

            val result = WebViewHealthManager.runAutonomousHealDownloadForTest(
                workDir = dir,
                candidateUrls = listOf("http://127.0.0.1:${server.listeningPort}/good.apk"),
                apkValidator = ::isValidMockApk
            )
            assertTrue(result.success)
            assertTrue(result.usedExistingValid)
            assertFalse(result.deletedCorruptSource)
            assertEquals("Valid local APK must not trigger any network request", 0, server.requestCount.get())
            assertArrayEquals(validApk, result.finalFile!!.readBytes())
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptLocalSourceFileIsDeletedAutomaticallyAndRedownloadedCleanly() {
        val corruptLocal = makeMockApkBytes(validMagic = false, tag = 2, size = 40 * 1024)
        val freshValid = makeMockApkBytes(validMagic = true, tag = 9, size = 64 * 1024)
        val server = MockWebViewMirrorServer(mapOf("/fresh.apk" to freshValid))
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val dir = Files.createTempDirectory("wv_heal_local_corrupt_").toFile()
        try {
            val localApk = File(dir, "SystemWebView.apk")
            localApk.writeBytes(corruptLocal)

            assertEquals(
                LocalWebViewApkDecision.DELETE_AND_REDOWNLOAD,
                WebViewHealthManager.evaluateLocalApkAndDecide(localApk, File(dir, "SystemWebView.apk.part"), ::isValidMockApk)
            )

            val url = "http://127.0.0.1:${server.listeningPort}/fresh.apk"
            val result = WebViewHealthManager.runAutonomousHealDownloadForTest(
                workDir = dir,
                candidateUrls = listOf(url),
                apkValidator = ::isValidMockApk
            )
            assertTrue(result.success)
            assertFalse(result.usedExistingValid)
            assertTrue("Corrupt local source file must be deleted before redownload", result.deletedCorruptSource)
            assertEquals(url, result.chosenUrl)
            assertNotNull(result.finalFile)
            assertArrayEquals(freshValid, result.finalFile!!.readBytes())
            assertTrue(result.actionLog.contains("DELETED_CORRUPT_LOCAL_SOURCE"))
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun unusableDownloadedApkFromPrimarySourceIsDeletedAndHealedViaFallbackMirror() {
        val badPrimary = makeMockApkBytes(validMagic = false, tag = 3, size = 50 * 1024)
        val goodFallback = makeMockApkBytes(validMagic = true, tag = 7, size = 64 * 1024)
        val server = MockWebViewMirrorServer(
            mapOf(
                "/primary_bad.apk" to badPrimary,
                "/fallback_good.apk" to goodFallback
            )
        )
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        val dir = Files.createTempDirectory("wv_heal_mirror_fallback_").toFile()
        try {
            val primaryUrl = "http://127.0.0.1:${server.listeningPort}/primary_bad.apk"
            val fallbackUrl = "http://127.0.0.1:${server.listeningPort}/fallback_good.apk"

            val result = WebViewHealthManager.runAutonomousHealDownloadForTest(
                workDir = dir,
                candidateUrls = listOf(primaryUrl, fallbackUrl),
                apkValidator = ::isValidMockApk
            )
            assertTrue("Fallback mirror should heal corrupt primary download", result.success)
            assertTrue(result.deletedCorruptSource)
            assertEquals(fallbackUrl, result.chosenUrl)
            assertArrayEquals(goodFallback, result.finalFile!!.readBytes())
            assertTrue(result.actionLog.contains("DELETED_UNUSABLE_DOWNLOAD:$primaryUrl"))
            assertTrue(result.actionLog.contains("DOWNLOADED_AND_VERIFIED:$fallbackUrl"))
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun installFailureAutoHealTriggersOnlyForBadPackagesAndStopsAtAttemptCap() {
        assertTrue(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_INVALID, 0))
        assertTrue(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, 1))
        assertTrue(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_CONFLICT, 0))

        // Must stop once retry cap is reached (prevent infinite loop)
        assertFalse(
            WebViewHealthManager.shouldAutoHealOnInstallFailure(
                PackageInstaller.STATUS_FAILURE_INVALID,
                WebViewHealthManager.MAX_AUTO_HEAL_ATTEMPTS
            )
        )

        // User abort, low storage, or ROM popup block must NOT trigger blind wipe-and-loop
        assertFalse(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_ABORTED, 0))
        assertFalse(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_STORAGE, 0))
        assertFalse(WebViewHealthManager.shouldAutoHealOnInstallFailure(PackageInstaller.STATUS_FAILURE_BLOCKED, 0))
    }
}
