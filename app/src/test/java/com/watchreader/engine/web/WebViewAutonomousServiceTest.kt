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

    @Test
    fun harmonyOs4InstalledThirdPartyWebViewNotActivatedIsNeverReportedAvailable() {
        // Exact HarmonyOS 4 (API 29) scenario from watch screenshot:
        // org.bromite.webview 108.0.5359.156 is installed on disk, but WebView.getCurrentWebViewPackage() == null
        val status = WebViewHealthManager.evaluateProviderState(
            sdkInt = 29,
            activePackageName = null,
            activeVersionName = null,
            installedCandidates = listOf(
                WebViewHealthManager.InstalledProviderCandidate(
                    packageName = "org.bromite.webview",
                    versionName = "108.0.5359.156",
                    enabled = true
                )
            ),
            isHuaweiOrHonor = true
        )
        assertTrue("Installed-but-unactivated Bromite must be Unusable, got $status", status is WebViewHealthStatus.Unusable)
        val unusable = status as WebViewHealthStatus.Unusable
        assertFalse(unusable.isReady)
        assertTrue(unusable.isWhitelistBlocked)
        assertEquals("org.bromite.webview", unusable.installedInactivePackage)
        assertTrue(unusable.reason.contains("白名单"))

        // When system actually activates a provider, report Available
        val activeStatus = WebViewHealthManager.evaluateProviderState(
            sdkInt = 29,
            activePackageName = "com.huawei.webview",
            activeVersionName = "112.0.5615.136",
            installedCandidates = emptyList(),
            isHuaweiOrHonor = true
        )
        assertTrue(activeStatus is WebViewHealthStatus.Available)
        assertTrue(activeStatus.isReady)

        // Disabled preinstalled system WebView surfaces actionable enable prompt
        val disabledStatus = WebViewHealthManager.evaluateProviderState(
            sdkInt = 29,
            activePackageName = null,
            activeVersionName = null,
            installedCandidates = listOf(
                WebViewHealthManager.InstalledProviderCandidate(
                    packageName = "com.huawei.webview",
                    versionName = "100.0.0.1",
                    enabled = false
                )
            ),
            isHuaweiOrHonor = true
        )
        assertTrue(disabledStatus is WebViewHealthStatus.Unusable)
        assertEquals("com.huawei.webview", (disabledStatus as WebViewHealthStatus.Unusable).disabledPackageName)

        // Android 7.0 (API 24) without getCurrentWebViewPackage() still detects enabled package
        val android7Status = WebViewHealthManager.evaluateProviderState(
            sdkInt = 24,
            activePackageName = null,
            activeVersionName = null,
            installedCandidates = listOf(
                WebViewHealthManager.InstalledProviderCandidate(
                    packageName = "com.android.chrome",
                    versionName = "95.0.4638.74",
                    enabled = true
                )
            ),
            isHuaweiOrHonor = false
        )
        assertTrue(android7Status is WebViewHealthStatus.Available)
    }

    @Test
    fun liteZeroWebViewPageParserExtractsPreviewAndPrioritizesDownloadableLinks() {
        val html = """
            <html><head><title>测试小说资源页</title></head>
            <body>
              <article>
                <h1>测试小说资源页</h1>
                <p>第一段测试正文内容，确保无 WebView 极速浏览模式可以清晰提取标题、正文预览与站内链接。</p>
                <p>第二段测试正文内容，支持点击目录链接继续浏览，也支持直链下载书源与电子书。</p>
                <a href="/book/1001.html">第一章 初入江湖</a>
                <a href="/files/sources.json">下载最新书源配置</a>
                <a href="/files/demo.apk">下载工具包</a>
                <a href="/book/1002.html">第二章 风云再起</a>
              </article>
            </body></html>
        """.trimIndent()
        val page = WebBookExtractor.parseLiteWebPage("https://novel.example.com/index.html", html)
        assertEquals("测试小说资源页", page.title)
        assertTrue(page.previewText.contains("第一段测试正文内容"))
        assertEquals(4, page.links.size)
        // Downloadable links (.json, .apk) must be prioritized at top
        assertTrue(page.links[0].isDownloadableFile)
        assertTrue(page.links[1].isDownloadableFile)
        assertFalse(page.links[2].isDownloadableFile)
        assertEquals("https://novel.example.com/book/1001.html", page.links[2].url)
    }

    @Test
    fun runtimeWebViewInitFailurePreventsRepeatedFalsePositiveUntilProviderChanges() {
        // Even if a modified ROM returns a non-null activePackageName, once real WebView(context)
        // failed for that exact package@version, evaluateProviderState must keep returning Unusable.
        val crashed = WebViewHealthManager.evaluateProviderState(
            sdkInt = 29,
            activePackageName = "org.bromite.webview",
            activeVersionName = "108.0.5359.156",
            installedCandidates = emptyList(),
            isHuaweiOrHonor = true,
            priorRuntimeFailure = "org.bromite.webview@108.0.5359.156" to "UnsatisfiedLinkError"
        )
        assertTrue("Previously crashed provider must stay Unusable, got $crashed", crashed is WebViewHealthStatus.Unusable)
        assertFalse(crashed.isReady)

        // Once the ROM switches or upgrades to a different provider/version, it becomes Available again
        val upgraded = WebViewHealthManager.evaluateProviderState(
            sdkInt = 29,
            activePackageName = "com.huawei.webview",
            activeVersionName = "114.0.5735.196",
            installedCandidates = emptyList(),
            isHuaweiOrHonor = true,
            priorRuntimeFailure = "org.bromite.webview@108.0.5359.156" to "UnsatisfiedLinkError"
        )
        assertTrue("Upgraded/switched provider must recover to Available", upgraded is WebViewHealthStatus.Available)
        assertTrue(upgraded.isReady)
    }
}
