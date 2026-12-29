package com.watchreader.engine.web

import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.server.LanNetworkInfo
import com.watchreader.server.LanNetworkKind
import com.watchreader.server.WifiAssistantServer
import com.watchreader.server.WifiTransferDelegate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class NativeWebEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        NativeWebEngine.clearSessionCookies()
    }

    @After
    fun tearDown() {
        NativeWebEngine.clearSessionCookies()
    }

    @Test
    fun parseHtml_extractsBlocksFormsPaginationImagesAndPrioritizesDownloads() {
        val html = """
            <html><head><title>第十二章 破晓 - 苍穹录</title></head>
            <body>
              <form action="/search" method="get">
                <input type="search" name="q" placeholder="搜书名或作者" />
                <button type="submit">搜书</button>
              </form>
              <article id="content">
                <h1>第十二章 破晓</h1>
                <p>清晨的薄雾笼罩着山谷，远处的钟声缓缓响起，惊起林间数只飞鸟，拉开了新篇章的序幕。</p>
                <p>少年背起行囊踏上石阶，回望了一眼身后的古镇，坚定地朝着北方关隘走去。</p>
                <img src="/assets/logo.png" width="32" height="32" alt="站标" />
                <img src="/images/scene_12.jpg" width="600" height="400" alt="山谷晨雾插图" />
              </article>
              <div class="pager">
                <a href="/book/1/11.html">上一章</a>
                <a href="/book/1/index.html">返回目录</a>
                <a href="/book/1/13.html">下一章</a>
              </div>
              <div class="downloads">
                <a href="/dl/cangqiong.txt">全本 TXT 下载</a>
                <a href="/dl/sources.zip">打包书源下载</a>
              </div>
            </body></html>
        """.trimIndent()

        val doc = NativeWebEngine.parseHtml("https://read.example.com/book/1/12.html", html)

        assertEquals("第十二章 破晓", doc.title)
        assertTrue(doc.blocks.any { it is NativeWebBlock.Paragraph && it.text.contains("清晨的薄雾") })
        // Meaningful 600x400 image kept, 32x32 logo filtered out
        val images = doc.blocks.filterIsInstance<NativeWebBlock.ImageItem>()
        assertEquals(1, images.size)
        assertEquals("https://read.example.com/images/scene_12.jpg", images.first().url)

        // Search form detected
        assertEquals(1, doc.forms.size)
        assertTrue(doc.forms[0].isSearchForm)
        assertFalse(doc.forms[0].isLoginForm)
        assertEquals("https://read.example.com/search", doc.forms[0].actionUrl)
        assertEquals("q", doc.forms[0].fields[0].name)

        // Pagination links detected
        assertEquals("https://read.example.com/book/1/11.html", doc.prevPageUrl)
        assertEquals("https://read.example.com/book/1/index.html", doc.tocUrl)
        assertEquals("https://read.example.com/book/1/13.html", doc.nextPageUrl)

        // Downloadable links prioritized at top
        assertTrue(doc.links.size >= 2)
        assertTrue(doc.links[0].isDownloadableFile)
        assertTrue(doc.links[1].isDownloadableFile)
    }

    @Test
    fun nativeWebEngine_endToEndSearchAndLoginFormWithCookiePersistenceNoWebView() = runBlocking {
        var lastReceivedCsrf = ""
        fun parseParams(raw: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            raw.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    out[k] = v
                }
            }
            return out
        }

        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { client ->
                        client.soTimeout = 5_000
                        val input = BufferedInputStream(client.getInputStream())
                        val headerBuf = ByteArrayOutputStream()
                        var prev3 = 0; var prev2 = 0; var prev1 = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                            prev3 = prev2; prev2 = prev1; prev1 = b
                        }
                        val headerText = headerBuf.toString(StandardCharsets.ISO_8859_1.name())
                        val lines = headerText.split("\r\n").filter { it.isNotBlank() }
                        if (lines.isEmpty()) return@use
                        val reqParts = lines[0].split(' ')
                        val method = reqParts.getOrElse(0) { "GET" }
                        val target = reqParts.getOrElse(1) { "/" }
                        val path = target.substringBefore('?')
                        val query = target.substringAfter('?', "")
                        val reqHeaders = LinkedHashMap<String, String>()
                        for (i in 1 until lines.size) {
                            val colon = lines[i].indexOf(':')
                            if (colon > 0) {
                                reqHeaders[lines[i].substring(0, colon).trim().lowercase()] =
                                    lines[i].substring(colon + 1).trim()
                            }
                        }
                        val contentLen = reqHeaders["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLen)
                        var readSoFar = 0
                        while (readSoFar < contentLen) {
                            val n = input.read(bodyBytes, readSoFar, contentLen - readSoFar)
                            if (n <= 0) break
                            readSoFar += n
                        }
                        val bodyText = String(bodyBytes, 0, readSoFar, StandardCharsets.UTF_8)

                        fun send(status: String, extraHeaders: List<String>, body: String) {
                            val payload = body.toByteArray(StandardCharsets.UTF_8)
                            val sb = StringBuilder()
                            sb.append("HTTP/1.1 ").append(status).append("\r\n")
                            sb.append("Content-Type: text/html; charset=utf-8\r\n")
                            sb.append("Content-Length: ").append(payload.size).append("\r\n")
                            sb.append("Connection: close\r\n")
                            extraHeaders.forEach { sb.append(it).append("\r\n") }
                            sb.append("\r\n")
                            val out = client.getOutputStream()
                            out.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(payload)
                            out.flush()
                        }

                        when (path) {
                            "/search" -> {
                                val q = parseParams(query)["kw"].orEmpty()
                                send(
                                    "200 OK",
                                    emptyList(),
                                    """
                                    <html><head><title>搜索结果：$q</title></head>
                                    <body>
                                      <article>
                                        <p>为您找到关于「$q」的热门小说共 1 本，支持零 WebView 原生浏览与章节抓取。</p>
                                        <a href="/vip/chapter1">进入《$q》VIP 第一章</a>
                                      </article>
                                    </body></html>
                                    """.trimIndent()
                                )
                            }

                            "/login" -> {
                                if (method.equals("GET", ignoreCase = true)) {
                                    send(
                                        "200 OK",
                                        emptyList(),
                                        """
                                        <html><head><title>书站登录</title></head>
                                        <body>
                                          <form action="/login" method="post">
                                            <input type="hidden" name="_csrf" value="csrf_token_987" />
                                            <input type="text" name="username" placeholder="账号" />
                                            <input type="password" name="password" placeholder="密码" />
                                            <button type="submit">立即登录</button>
                                          </form>
                                        </body></html>
                                        """.trimIndent()
                                    )
                                } else {
                                    val params = parseParams(bodyText)
                                    lastReceivedCsrf = params["_csrf"].orEmpty()
                                    val user = params["username"].orEmpty()
                                    val pass = params["password"].orEmpty()
                                    if (user == "reader" && pass == "secret" && lastReceivedCsrf == "csrf_token_987") {
                                        // Simulate real-world 302 redirect login with multiple Set-Cookie headers
                                        send(
                                            "302 Found",
                                            listOf(
                                                "Set-Cookie: sid=watch_session_ok; Path=/; HttpOnly",
                                                "Set-Cookie: uid=42; Path=/",
                                                "Location: /member"
                                            ),
                                            ""
                                        )
                                    } else {
                                        send("200 OK", emptyList(), "<html><body>登录失败</body></html>")
                                    }
                                }
                            }

                            "/member" -> {
                                send(
                                    "200 OK",
                                    emptyList(),
                                    "<html><head><title>登录成功</title></head><body><p>欢迎回来 reader，登录态已生效。</p></body></html>"
                                )
                            }

                            "/vip/chapter1" -> {
                                val cookie = reqHeaders["cookie"].orEmpty()
                                if (cookie.contains("sid=watch_session_ok") && cookie.contains("uid=42")) {
                                    send(
                                        "200 OK",
                                        emptyList(),
                                        "<html><head><title>VIP 第一章</title></head><body><article><p>已通过免 WebView Cookie 鉴权，成功读取 VIP 章节正文内容，全程无需系统 WebView 服务。</p></article></body></html>"
                                    )
                                } else {
                                    send("401 Unauthorized", emptyList(), "未登录")
                                }
                            }

                            else -> send("404 Not Found", emptyList(), "404")
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"

            // 1. Submit GET search form without WebView
            val searchForm = NativeWebForm(
                id = "search_1",
                actionUrl = "$base/search",
                method = "GET",
                isLoginForm = false,
                isSearchForm = true,
                fields = listOf(NativeWebFormField("kw", "搜索", "search")),
                submitLabel = "搜书"
            )
            val searchDoc = NativeWebEngine.submitForm(searchForm, mapOf("kw" to "诡秘之主"))
            assertTrue(searchDoc.title.contains("诡秘之主"))
            assertTrue(searchDoc.links.any { it.url == "$base/vip/chapter1" })

            // 2. Visiting VIP chapter before login returns access blocked (HTTP 401)
            val blockedDoc = NativeWebEngine.openUrl("$base/vip/chapter1")
            assertTrue(blockedDoc.isAccessBlocked)
            assertTrue(blockedDoc.blockReason.contains("401"))

            // 3. Open login page -> auto-detect login form + hidden CSRF -> submit -> capture Set-Cookie across 302 redirect
            val loginPage = NativeWebEngine.openUrl("$base/login")
            val detectedLogin = loginPage.forms.firstOrNull { it.isLoginForm }
            assertNotNull("Must detect HTML login form", detectedLogin)
            assertEquals("csrf_token_987", detectedLogin!!.hiddenFields["_csrf"])

            val loginResult = NativeWebEngine.submitLoginForm(
                form = detectedLogin,
                userFieldValues = mapOf("username" to "reader", "password" to "secret"),
                refererUrl = "$base/login"
            )
            assertTrue("Zero-WebView form login must succeed: ${loginResult.message}", loginResult.success)
            assertEquals("csrf_token_987", lastReceivedCsrf)
            assertTrue(loginResult.cookieHeader.contains("sid=watch_session_ok"))
            assertTrue(loginResult.cookieHeader.contains("uid=42"))
            assertEquals(2, loginResult.cookieCount)

            // 4. Re-open VIP chapter -> domain cookie jar automatically authenticates!
            val authedDoc = NativeWebEngine.openUrl("$base/vip/chapter1")
            assertFalse(authedDoc.isAccessBlocked)
            assertTrue(authedDoc.fullPlainText.contains("成功读取 VIP 章节正文内容"))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun wifiAssistantServer_syncsSourceLoginCookieAndReportsLoggedInState() {
        val booksDir = tempFolder.newFolder("books_wifi_cookie")
        var savedSourceId = 0L
        var savedCookie = ""
        val delegate = object : WifiTransferDelegate {
            override val targetBooksDir: File = booksDir
            override fun loadWebAssetHtml(): String = "<html>ok</html>"
            override fun getNetworkInfo(): LanNetworkInfo =
                LanNetworkInfo(LanNetworkKind.WIFI_LAN, "192.168.1.88", 24, "wlan0")
            override fun listBooksSync(): List<BookEntity> = emptyList()
            override fun importUploadedFileSync(file: File): BookEntity = throw UnsupportedOperationException()
            override fun deleteBookSync(bookId: Long): Boolean = false
            override fun listSourcesSync(): List<BookSourceEntity> = listOf(
                BookSourceEntity(
                    id = 77L,
                    name = "VIP书源",
                    type = "LEGADO",
                    baseUrl = "https://vip.example.com",
                    configJson = "{}"
                )
            )
            override fun isSourceLoggedInSync(sourceId: Long): Boolean = sourceId == savedSourceId && savedCookie.isNotBlank()
            override fun saveSourceLoginSync(
                sourceId: Long,
                urlOrDomain: String,
                cookieHeader: String,
                authorization: String
            ): String {
                savedSourceId = sourceId
                savedCookie = cookieHeader
                return "已同步 VIP书源 Cookie"
            }
        }

        val server = WifiAssistantServer(0, delegate)
        server.start()
        try {
            val port = server.listeningPort
            val before = getText("http://127.0.0.1:$port/api/sources")
            assertTrue("Before sync loggedIn must be false: $before", before.contains("\"loggedIn\":false"))

            val resp = postJson(
                "http://127.0.0.1:$port/api/sources/login-cookie",
                """{"sourceId":77,"url":"https://vip.example.com","cookie":"token=abc123; uid=9"}"""
            )
            assertTrue("Cookie sync must succeed: $resp", resp.contains("\"ok\":true"))
            assertEquals(77L, savedSourceId)
            assertEquals("token=abc123; uid=9", savedCookie)

            val after = getText("http://127.0.0.1:$port/api/sources")
            assertTrue("After sync loggedIn must be true: $after", after.contains("\"loggedIn\":true"))
        } finally {
            server.stop()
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
