package com.watchreader.engine.v2

import com.watchreader.data.db.BookEntity
import com.watchreader.data.prefs.CustomLinkMemo
import com.watchreader.engine.memo.ParsedMemoDraft
import com.watchreader.engine.memo.PhoneMemoImporter
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.server.LanNetworkInfo
import com.watchreader.server.LanNetworkKind
import com.watchreader.server.WifiAssistantServer
import com.watchreader.server.WifiTransferDelegate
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

class PhoneMemoAndWebViewTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseXiaomiAndHuaweiPlainTextNotesPreservesTitlesUrlsNotesAndUnparsedBlocks() {
        val sample = """
            创建时间：2026-12-28 10:15
            1. 古腾堡公版书库
            https://www.gutenberg.org/
            备注：7万本免费公版电子书，支持 EPUB 直接下载

            【中文维基文库】
            https://zh.wikisource.org/wiki/Wikisource:%E9%A6%96%E9%A1%B5。
            说明：古典文献与诗词合集

            这是一段没有链接的购物清单备忘，不应被静默丢弃
        """.trimIndent()

        val result = PhoneMemoImporter.parse(sample, fileName = "xiaomi_note.txt")
        assertTrue("Expected parse success", result.ok)
        assertEquals(2, result.items.size)
        assertEquals("古腾堡公版书库", result.items[0].title)
        assertEquals("https://www.gutenberg.org/", result.items[0].url)
        assertTrue(result.items[0].note.contains("7万本免费公版电子书"))

        assertEquals("中文维基文库", result.items[1].title)
        assertFalse("Trailing CJK punctuation must be stripped", result.items[1].url.endsWith("。"))
        assertTrue(result.items[1].note.contains("古典文献"))

        assertEquals("Non-URL text block must be retained in unparsedBlocks", 1, result.unparsedBlocks.size)
        assertTrue(result.unparsedBlocks[0].contains("购物清单"))
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun parseAppleNotesHtmlExportExtractsAnchorsAndBareUrls() {
        val html = """
            <!DOCTYPE html>
            <html><head><meta charset="UTF-8"><title>Apple Notes</title></head>
            <body>
              <h2>公版电子书收藏</h2>
              <div><a href="https://standardebooks.org/">Standard Ebooks</a> - 排版精良的公版 EPUB</div>
              <div>书格古籍数字馆：www.shuge.org 免费高清古籍</div>
              <p>纯文字随笔记录，不包含网址</p>
            </body></html>
        """.trimIndent()

        val result = PhoneMemoImporter.parse(html, fileName = "apple_notes.html")
        assertTrue(result.ok)
        assertTrue(result.detectedFormat.contains("HTML"))
        assertEquals(2, result.items.size)
        assertEquals("Standard Ebooks", result.items[0].title)
        assertEquals("https://standardebooks.org/", result.items[0].url)
        assertTrue(result.items[0].note.contains("排版精良"))
        assertEquals("https://www.shuge.org", result.items[1].url)
        assertTrue("Non-URL paragraph must be preserved", result.unparsedBlocks.any { it.contains("纯文字随笔") })
    }

    @Test
    fun parseBinaryOrUnrecognizedContentGivesExplicitErrorWithoutSilentDrop() {
        val binaryRes = PhoneMemoImporter.parse("PK\u0003\u0004\u0000\u0000fake-sdocx", fileName = "memo.sdocx")
        assertFalse(binaryRes.ok)
        assertTrue(binaryRes.errorMessage.orEmpty().contains("三星笔记"))

        val noUrlRes = PhoneMemoImporter.parse("今天记得给手表充电\n下午三点开会", fileName = "oppo_note.txt")
        assertFalse(noUrlRes.ok)
        assertTrue(noUrlRes.items.isEmpty())
        assertTrue(noUrlRes.unparsedBlocks.isNotEmpty())
        assertTrue(noUrlRes.errorMessage.orEmpty().contains("未能"))
    }

    @Test
    fun wifiAssistantServerParsesAndBatchImportsPhoneMemosEndToEnd() {
        val storedMemos = mutableListOf<CustomLinkMemo>()
        val booksDir = tempFolder.newFolder("books")
        val delegate = object : WifiTransferDelegate {
            override val targetBooksDir: File = booksDir
            override fun loadWebAssetHtml(): String = "<html>ok</html>"
            override fun getNetworkInfo(): LanNetworkInfo =
                LanNetworkInfo(LanNetworkKind.WIFI_LAN, "192.168.1.50", 24, "wlan0")

            override fun listBooksSync(): List<BookEntity> = emptyList()
            override fun importUploadedFileSync(file: File): BookEntity = throw UnsupportedOperationException()
            override fun deleteBookSync(bookId: Long): Boolean = false

            override fun listLinkMemosSync(): List<CustomLinkMemo> = storedMemos.toList()
            override fun addLinkMemoSync(title: String, url: String, note: String): CustomLinkMemo {
                val m = CustomLinkMemo(title = title, url = url, note = note)
                storedMemos.add(m)
                return m
            }

            override fun importLinkMemosBatchSync(drafts: List<ParsedMemoDraft>): Int {
                var added = 0
                for (d in drafts) {
                    if (storedMemos.none { it.url.equals(d.url, ignoreCase = true) }) {
                        storedMemos.add(CustomLinkMemo(title = d.title, url = d.url, note = d.note))
                        added++
                    }
                }
                return added
            }

            override fun deleteLinkMemoSync(id: String) {
                storedMemos.removeAll { it.id == id }
            }
        }

        val server = WifiAssistantServer(0, delegate)
        server.start()
        try {
            val port = server.listeningPort
            // 1. Parse raw phone memo text
            val parseResp = postJson(
                "http://127.0.0.1:$port/api/memos/parse",
                """{"fileName":"oppo_note.txt","content":"[Open Library](https://openlibrary.org/) 开放图书馆\nhttps://gj.zdic.net/ 汉典古籍"}"""
            )
            assertTrue("Parse endpoint should return ok=true: $parseResp", parseResp.contains("\"ok\":true"))
            assertTrue(parseResp.contains("openlibrary.org"))
            assertTrue(parseResp.contains("gj.zdic.net"))

            // 2. Confirm batch import of previewed & edited items
            val importResp = postJson(
                "http://127.0.0.1:$port/api/memos/import-batch",
                """{"items":[{"title":"开放图书馆","url":"https://openlibrary.org/","note":"已编辑备注"},{"title":"汉典古籍","url":"https://gj.zdic.net/","note":"古籍阅读"}]}"""
            )
            assertTrue("Import endpoint should report 2 imported: $importResp", importResp.contains("\"imported\":2"))

            // 3. Verify GET /api/memos returns both written items
            val listResp = getText("http://127.0.0.1:$port/api/memos")
            assertTrue(listResp.contains("开放图书馆"))
            assertTrue(listResp.contains("已编辑备注"))
            assertTrue(listResp.contains("汉典古籍"))
            assertEquals(2, storedMemos.size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun webViewHealthEvaluationAndAbiAssetResolutionWorkAccurately() {
        assertEquals(124, WebViewHealthManager.parseMajorVersion("124.0.6367.82"))
        assertEquals(74, WebViewHealthManager.parseMajorVersion("74.0.3729.185"))
        assertEquals(0, WebViewHealthManager.parseMajorVersion(null))

        val missing = WebViewHealthManager.evaluatePackage(null, null)
        assertTrue(missing is WebViewHealthStatus.Missing)
        assertTrue(missing.needsAction)

        val outdated = WebViewHealthManager.evaluatePackage("com.android.webview", "69.0.3497.100")
        assertTrue(outdated is WebViewHealthStatus.Outdated)
        assertTrue(outdated.needsAction)

        val ready = WebViewHealthManager.evaluatePackage("com.google.android.webview", "124.0.6367.82")
        assertTrue(ready is WebViewHealthStatus.Available)
        assertTrue(ready.isReady)
        assertFalse(ready.needsAction)

        val (abi64, url64) = WebViewHealthManager.resolveDownloadAssetForAbis(arrayOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("arm64-v8a", abi64)
        assertTrue(url64.endsWith("arm64_SystemWebView.apk"))

        val (abi32, url32) = WebViewHealthManager.resolveDownloadAssetForAbis(arrayOf("armeabi-v7a"))
        assertEquals("armeabi-v7a", abi32)
        assertTrue(url32.endsWith("arm_SystemWebView.apk"))

        // Custom mirror URL & {abi}/{abiFull} placeholder resolution
        assertEquals(
            "https://mirror.example.com/arm_SystemWebView.apk",
            WebViewHealthManager.resolveCustomMirrorUrl(
                "https://mirror.example.com/{abi}_SystemWebView.apk",
                arrayOf("armeabi-v7a")
            )
        )
        assertEquals(
            "https://mirror.example.com/arm64-v8a/webview.apk",
            WebViewHealthManager.resolveCustomMirrorUrl(
                "https://mirror.example.com/{abiFull}/webview.apk",
                arrayOf("arm64-v8a")
            )
        )
        assertEquals(null, WebViewHealthManager.resolveCustomMirrorUrl("", arrayOf("arm64-v8a")))
        assertEquals(null, WebViewHealthManager.resolveCustomMirrorUrl("ftp://bad/wv.apk", arrayOf("arm64-v8a")))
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
