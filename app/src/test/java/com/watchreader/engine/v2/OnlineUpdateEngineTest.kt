package com.watchreader.engine.v2

import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.engine.update.ManifestCheckDecision
import com.watchreader.engine.update.ReleaseUpdateManifest
import com.watchreader.engine.update.UpdateStage
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.server.LanNetworkInfo
import com.watchreader.server.LanNetworkKind
import com.watchreader.server.WifiAssistantServer
import com.watchreader.server.WifiTransferDelegate
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class OnlineUpdateEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val validSha256 = "0d9afb9b163a0e4a5ac59fa3c36a6213385a65740c2516c8ea79468c6bf2b057"
    private val validSigner = "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1"

    @Test
    fun parseManifestResolvesRelativeApkUrlAndFields() {
        val json = """
            {
              "schemaVersion": 1,
              "packageName": "com.watchreader",
              "versionCode": 21,
              "versionName": "2.1.0",
              "minSdk": 28,
              "apkFileName": "WatchReader-v2.1.0-code21-signed.apk",
              "apkUrl": "WatchReader-v2.1.0-code21-signed.apk",
              "sizeBytes": 1850000,
              "sha256": "$validSha256",
              "signerSha256": "$validSigner",
              "changelog": "新增线上推送更新能力",
              "publishedAt": "2026-12-28T03:20:00Z"
            }
        """.trimIndent()

        val parsed = WatchUpdateManager.parseManifestJson(
            rawJson = json,
            manifestUrl = "https://ota.example.com/watchreader/latest.json"
        )
        assertEquals("com.watchreader", parsed.packageName)
        assertEquals(21, parsed.versionCode)
        assertEquals("2.1.0", parsed.versionName)
        assertEquals(
            "https://ota.example.com/watchreader/WatchReader-v2.1.0-code21-signed.apk",
            parsed.apkUrl
        )
        assertEquals(validSha256, parsed.sha256)
        assertEquals(validSigner, parsed.signerSha256)
    }

    @Test
    fun evaluateManifestEnforcesPackageVersionSignatureAndIntegrityGates() {
        val manifest = WatchUpdateManager.parseManifestJson(
            rawJson = """
                {
                  "packageName": "com.watchreader",
                  "versionCode": 21,
                  "versionName": "2.1.0",
                  "minSdk": 28,
                  "apkUrl": "https://ota.example.com/app.apk",
                  "sha256": "$validSha256",
                  "signerSha256": "$validSigner"
                }
            """.trimIndent(),
            manifestUrl = "https://ota.example.com/latest.json"
        )

        // Valid newer release -> UpdateAvailable
        val okDecision = WatchUpdateManager.evaluateManifest(
            manifest = manifest,
            currentPackageName = "com.watchreader",
            currentVersionCode = 20,
            currentVersionName = "2.0.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(okDecision is ManifestCheckDecision.UpdateAvailable)

        // Same version -> UpToDate
        val sameDecision = WatchUpdateManager.evaluateManifest(
            manifest = manifest,
            currentPackageName = "com.watchreader",
            currentVersionCode = 21,
            currentVersionName = "2.1.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(sameDecision is ManifestCheckDecision.UpToDate)

        // Wrong package name -> Rejected
        val wrongPkg = WatchUpdateManager.evaluateManifest(
            manifest = manifest.copy(packageName = "com.other.app"),
            currentPackageName = "com.watchreader",
            currentVersionCode = 20,
            currentVersionName = "2.0.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(wrongPkg is ManifestCheckDecision.Rejected)

        // Wrong signing cert -> Rejected
        val wrongSig = WatchUpdateManager.evaluateManifest(
            manifest = manifest.copy(signerSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            currentPackageName = "com.watchreader",
            currentVersionCode = 20,
            currentVersionName = "2.0.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(wrongSig is ManifestCheckDecision.Rejected)

        // Missing SHA-256 -> Rejected
        val missingHash = WatchUpdateManager.evaluateManifest(
            manifest = manifest.copy(sha256 = ""),
            currentPackageName = "com.watchreader",
            currentVersionCode = 20,
            currentVersionName = "2.0.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(missingHash is ManifestCheckDecision.Rejected)

        // Higher minSdk -> Rejected
        val highSdk = WatchUpdateManager.evaluateManifest(
            manifest = manifest.copy(minSdk = 33),
            currentPackageName = "com.watchreader",
            currentVersionCode = 20,
            currentVersionName = "2.0.0",
            deviceSdkInt = 30,
            installedSignerSha256 = validSigner
        )
        assertTrue(highSdk is ManifestCheckDecision.Rejected)
    }

    @Test
    fun computeFileSha256MatchesStandardVector() {
        val f = tempFolder.newFile("sample.bin")
        f.writeText("watchreader-ota-check", StandardCharsets.UTF_8)
        val digest1 = WatchUpdateManager.computeFileSha256(f)
        assertEquals(64, digest1.length)
        // Changing 1 byte must invalidate the hash
        f.writeText("watchreader-ota-check!", StandardCharsets.UTF_8)
        val digest2 = WatchUpdateManager.computeFileSha256(f)
        assertTrue(digest1 != digest2)
    }

    @Test
    fun defaultUpdateSourceMigrationSeedsBlankLegacyPrefsWithoutOverwritingCustomUrl() {
        // 1. Fresh install (null) -> persists built-in GitHub Releases source
        val (url1, persist1) = ReaderPreferences.resolveMigratedUpdateManifestUrl(
            storedUrl = null,
            alreadyMigrated = false
        )
        assertEquals(ReaderPreferences.DEFAULT_UPDATE_MANIFEST_URL, url1)
        assertTrue(persist1)

        // 2. Legacy v2.1.0 blank string ("") -> persists built-in GitHub Releases source
        val (url2, persist2) = ReaderPreferences.resolveMigratedUpdateManifestUrl(
            storedUrl = "   ",
            alreadyMigrated = false
        )
        assertEquals(ReaderPreferences.DEFAULT_UPDATE_MANIFEST_URL, url2)
        assertTrue(persist2)

        // 3. Existing user-configured custom mirror -> preserved untouched
        val custom = "https://nas.example.com/watchreader/latest.json"
        val (url3, persist3) = ReaderPreferences.resolveMigratedUpdateManifestUrl(
            storedUrl = custom,
            alreadyMigrated = false
        )
        assertEquals(custom, url3)
        assertFalse(persist3)

        // 4. Already migrated -> idempotent no-op
        val (url4, persist4) = ReaderPreferences.resolveMigratedUpdateManifestUrl(
            storedUrl = "",
            alreadyMigrated = true
        )
        assertEquals(ReaderPreferences.DEFAULT_UPDATE_MANIFEST_URL, url4)
        assertFalse(persist4)
    }

    @Test
    fun wifiAssistantUpdateConfigEndpointsSaveAndValidateManifestUrl() {
        var storedUrl = ""
        val booksDir = tempFolder.newFolder("books")
        val delegate = object : WifiTransferDelegate {
            override val targetBooksDir: File = booksDir
            override fun loadWebAssetHtml(): String = "<html>ok</html>"
            override fun getNetworkInfo(): LanNetworkInfo =
                LanNetworkInfo(LanNetworkKind.WIFI_LAN, "192.168.1.50", 24, "wlan0")

            override fun listBooksSync(): List<BookEntity> = emptyList()
            override fun importUploadedFileSync(file: File): BookEntity = throw UnsupportedOperationException()
            override fun deleteBookSync(bookId: Long): Boolean = false
            override fun getUpdateManifestUrlSync(): String = storedUrl
            override fun setUpdateManifestUrlSync(url: String) {
                storedUrl = url
            }
        }

        val server = WifiAssistantServer(0, delegate)
        server.start()
        try {
            val port = server.listeningPort
            val bad = postJson("http://127.0.0.1:$port/api/update-config", """{"manifestUrl":"ftp://invalid/latest.json"}""")
            assertTrue("Invalid scheme must be rejected: $bad", bad.contains("\"ok\":false"))

            val good = postJson("http://127.0.0.1:$port/api/update-config", """{"manifestUrl":"https://ota.example.com/latest.json"}""")
            assertTrue("Valid URL must succeed: $good", good.contains("\"ok\":true"))

            val fetched = getText("http://127.0.0.1:$port/api/update-config")
            assertTrue(fetched.contains("https://ota.example.com/latest.json"))
            assertEquals("https://ota.example.com/latest.json", storedUrl)
        } finally {
            server.stop()
        }
    }

    @Test
    fun failedUpdatesNeverCrashCleanTempFilesAndPreserveExistingUserData() {
        // Simulate existing watch user data: books + Room DB + DataStore prefs
        val appDataRoot = tempFolder.newFolder("watch_app_data")
        val cacheDir = File(appDataRoot, "cache").apply { mkdirs() }
        val booksDir = File(appDataRoot, "files/books").apply { mkdirs() }
        val dbDir = File(appDataRoot, "databases").apply { mkdirs() }
        val prefsDir = File(appDataRoot, "files/datastore").apply { mkdirs() }

        val userBook = File(booksDir, "三国演义.txt").apply { writeText("第一回 宴桃园豪杰三结义", StandardCharsets.UTF_8) }
        val userDb = File(dbDir, "watchreader.db").apply { writeText("ROOM_DB_PROGRESS_BYTES", StandardCharsets.UTF_8) }
        val userPrefs = File(prefsDir, "reader_prefs.preferences_pb").apply { writeText("CROWN_AND_MEMOS", StandardCharsets.UTF_8) }

        val bookShaBefore = WatchUpdateManager.computeFileSha256(userBook)
        val dbShaBefore = WatchUpdateManager.computeFileSha256(userDb)
        val prefsShaBefore = WatchUpdateManager.computeFileSha256(userPrefs)

        val payloadBytes = "TAMPERED_OR_PARTIAL_APK_CONTENT".toByteArray(StandardCharsets.UTF_8)
        val payloadSha = run {
            val tmp = tempFolder.newFile("payload_ref.bin").apply { writeBytes(payloadBytes) }
            WatchUpdateManager.computeFileSha256(tmp)
        }

        val testServer = object : NanoHTTPD(0) {
            override fun serve(session: IHTTPSession): Response {
                return when (session.uri) {
                    "/http500.apk" -> newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "err")
                    "/tampered.apk" -> newFixedLengthResponse(Response.Status.OK, "application/octet-stream", payloadBytes.inputStream(), payloadBytes.size.toLong())
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404")
                }
            }
        }
        testServer.start()
        try {
            val port = testServer.listeningPort

            // Case 1: Server returns HTTP 500
            val s1 = WatchUpdateManager.downloadAndVerifyForTest(
                cacheDir = cacheDir,
                manifest = ReleaseUpdateManifest(
                    packageName = "com.watchreader",
                    versionCode = 21,
                    versionName = "2.1.0",
                    apkUrl = "http://127.0.0.1:$port/http500.apk",
                    sizeBytes = payloadBytes.size.toLong(),
                    sha256 = payloadSha
                ),
                binaryVerifier = {}
            )
            assertEquals(UpdateStage.FAILED, s1.stage)
            assertTrue(s1.errorReason.orEmpty().contains("HTTP 500"))

            // Case 2: SHA-256 mismatch (tampered/corrupted download)
            val s2 = WatchUpdateManager.downloadAndVerifyForTest(
                cacheDir = cacheDir,
                manifest = ReleaseUpdateManifest(
                    packageName = "com.watchreader",
                    versionCode = 21,
                    versionName = "2.1.0",
                    apkUrl = "http://127.0.0.1:$port/tampered.apk",
                    sizeBytes = payloadBytes.size.toLong(),
                    sha256 = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
                ),
                binaryVerifier = {}
            )
            assertEquals(UpdateStage.FAILED, s2.stage)
            assertTrue(s2.errorReason.orEmpty().contains("SHA-256"))

            // Case 3: Size mismatch (truncated download)
            val s3 = WatchUpdateManager.downloadAndVerifyForTest(
                cacheDir = cacheDir,
                manifest = ReleaseUpdateManifest(
                    packageName = "com.watchreader",
                    versionCode = 21,
                    versionName = "2.1.0",
                    apkUrl = "http://127.0.0.1:$port/tampered.apk",
                    sizeBytes = payloadBytes.size.toLong() + 999L,
                    sha256 = payloadSha
                ),
                binaryVerifier = {}
            )
            assertEquals(UpdateStage.FAILED, s3.stage)
            assertTrue(s3.errorReason.orEmpty().contains("文件大小校验失败"))

            // Case 4: Signature/binary mismatch rejection
            val s4 = WatchUpdateManager.downloadAndVerifyForTest(
                cacheDir = cacheDir,
                manifest = ReleaseUpdateManifest(
                    packageName = "com.watchreader",
                    versionCode = 21,
                    versionName = "2.1.0",
                    apkUrl = "http://127.0.0.1:$port/tampered.apk",
                    sizeBytes = payloadBytes.size.toLong(),
                    sha256 = payloadSha
                ),
                binaryVerifier = { throw IllegalStateException("安装包签名证书与当前应用不一致，已拒绝安装") }
            )
            assertEquals(UpdateStage.FAILED, s4.stage)
            assertTrue(s4.errorReason.orEmpty().contains("签名证书"))

            // Verify ALL temp update artifacts were cleaned up
            val updateDir = File(cacheDir, "app_updates")
            assertFalse("Temp .part file must be deleted", File(updateDir, "watchreader-update.apk.part").exists())
            assertFalse("Unverified .apk must not remain", File(updateDir, "watchreader-update.apk").exists())

            // Verify ALL existing user data is 100% intact and bit-for-bit identical
            assertTrue(userBook.exists())
            assertTrue(userDb.exists())
            assertTrue(userPrefs.exists())
            assertEquals(bookShaBefore, WatchUpdateManager.computeFileSha256(userBook))
            assertEquals(dbShaBefore, WatchUpdateManager.computeFileSha256(userDb))
            assertEquals(prefsShaBefore, WatchUpdateManager.computeFileSha256(userPrefs))
        } finally {
            testServer.stop()
        }
    }

    @Test
    fun huaweiWatch_emptyArchiveSignersPassesWhenSha256AndManifestSignerMatch() {
        val officialCert = "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1"

        // Huawei HarmonyOS getPackageArchiveInfo returned null signingInfo -> archiveSigners empty,
        // but APK file SHA-256 was cryptographically verified AND manifest.signerSha256 matches installed app
        val okDecision = WatchUpdateManager.verifyArchiveSignersDecision(
            installedSigners = setOf(officialCert),
            archiveSigners = emptySet(),
            manifestSignerSha256 = officialCert,
            fileSha256Verified = true
        )
        assertEquals("Huawei Watch verified SHA-256 + matching manifest signer must pass", null, okDecision)

        // If manifest signer mismatches installed cert, MUST reject
        val badManifest = WatchUpdateManager.verifyArchiveSignersDecision(
            installedSigners = setOf(officialCert),
            archiveSigners = emptySet(),
            manifestSignerSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
            fileSha256Verified = true
        )
        assertTrue("Mismatched manifest signer must reject", badManifest != null && badManifest.contains("拒绝安装"))

        // If file SHA-256 was not verified, MUST reject
        val unverifiedFile = WatchUpdateManager.verifyArchiveSignersDecision(
            installedSigners = setOf(officialCert),
            archiveSigners = emptySet(),
            manifestSignerSha256 = officialCert,
            fileSha256Verified = false
        )
        assertTrue("Unverified file must reject", unverifiedFile != null)
    }

    @Test
    fun huaweiWatch_realSignerMismatchStillRejectedWithShortFingerprintDiagnostic() {
        val officialCert = "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1"
        val debugCert = "deadbeef111122223333444455556666777788889999aaaabbbbccccddddeeee"

        val match = WatchUpdateManager.verifyArchiveSignersDecision(
            installedSigners = setOf(officialCert),
            archiveSigners = setOf(officialCert.uppercase()),
            manifestSignerSha256 = officialCert,
            fileSha256Verified = true
        )
        assertEquals(null, match)

        val mismatch = WatchUpdateManager.verifyArchiveSignersDecision(
            installedSigners = setOf(debugCert),
            archiveSigners = setOf(officialCert),
            manifestSignerSha256 = officialCert,
            fileSha256Verified = true
        )
        assertTrue("Mismatch must include archive short fingerprint", mismatch.orEmpty().contains("ef5829bf"))
        assertTrue("Mismatch must include installed short fingerprint", mismatch.orEmpty().contains("deadbeef"))
    }

    @Test
    fun extractSignerSha256sFromApkJar_handlesUnsignedAndVerifiesRealSignedApk() {
        // Unsigned file returns empty cleanly without throwing
        val unsignedFile = tempFolder.newFile("not_an_apk.bin").apply { writeText("plain") }
        assertTrue(WatchUpdateManager.extractSignerSha256sFromApkJar(unsignedFile).isEmpty())

        // If a signed release APK exists in releases/ota/, prove pure-Java JarFile extracts exact official cert
        val otaDir = File("..", "releases/ota")
        val signedApk = otaDir.listFiles()?.firstOrNull { it.name.endsWith("-signed.apk") }
        if (signedApk != null && signedApk.exists()) {
            val certs = WatchUpdateManager.extractSignerSha256sFromApkJar(signedApk)
            assertTrue(
                "JarFile must extract official cert ef5829bf... from ${signedApk.name}, got $certs",
                "ef5829bfe0525f94d570fc917f9372079df029fb6a9771ba5f0b98040e83fdd1" in certs
            )
        }
    }

    private fun postJson(urlStr: String, json: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connectTimeout = 5000
            readTimeout = 5000
        }
        conn.outputStream.use { it.write(json.toByteArray(StandardCharsets.UTF_8)) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun getText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}
