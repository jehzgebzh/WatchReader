package com.watchreader.engine.web

import com.watchreader.data.db.BookEntity
import com.watchreader.data.db.BookSourceEntity
import com.watchreader.data.prefs.BrowserEngineMode
import com.watchreader.engine.source.SourceCookieStore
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
        NativeWebEngine.resetInMemoryForTest()
        SourceCookieStore.resetForTest()
        BookChapterDownloadStore.resetInMemoryForTest()
    }

    @After
    fun tearDown() {
        NativeWebEngine.resetInMemoryForTest()
        SourceCookieStore.resetForTest()
        BookChapterDownloadStore.resetInMemoryForTest()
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

    @Test
    fun loginFormWithoutHiddenCsrfField_submitsCleanlyAndAuthenticates() = runBlocking {
        var capturedBodyParams: Map<String, String> = emptyMap()
        val (serverSocket, running, serverThread) = startTestHttpServer { method, path, _, headers, bodyText, send ->
            when (path) {
                "/simple-login" -> {
                    if (method.equals("GET", ignoreCase = true)) {
                        // Login form deliberately contains ZERO hidden CSRF fields
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>无CSRF简洁登录</title></head>
                            <body>
                              <form action="/simple-login" method="post">
                                <input type="text" name="account" placeholder="用户名" />
                                <input type="password" name="pwd" placeholder="密码" />
                                <button type="submit">登录</button>
                              </form>
                            </body></html>
                            """.trimIndent()
                        )
                    } else {
                        capturedBodyParams = parseQueryParams(bodyText)
                        if (capturedBodyParams["account"] == "alice" && capturedBodyParams["pwd"] == "pw123") {
                            send(
                                "302 Found",
                                listOf(
                                    "Set-Cookie: simple_sid=no_csrf_ok; Path=/; Max-Age=3600",
                                    "Location: /bookshelf"
                                ),
                                ""
                            )
                        } else {
                            send("401 Unauthorized", emptyList(), "认证失败")
                        }
                    }
                }

                "/bookshelf" -> {
                    val cookie = headers["cookie"].orEmpty()
                    if (cookie.contains("simple_sid=no_csrf_ok")) {
                        send(
                            "200 OK",
                            emptyList(),
                            "<html><head><title>个人书架</title></head><body><article><p>无 CSRF 表单鉴权通过，已进入会员书架正文页，无需任何隐藏令牌字段即可读取受保护章节内容。</p></article></body></html>"
                        )
                    } else {
                        send("401 Unauthorized", emptyList(), "未登录")
                    }
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val loginPage = NativeWebEngine.openUrl("$base/simple-login")
            val loginForm = loginPage.forms.firstOrNull { it.isLoginForm }
            assertNotNull("Login form without CSRF must still be detected", loginForm)
            assertTrue("hiddenFields must be empty when form has no CSRF", loginForm!!.hiddenFields.isEmpty())
            assertEquals(listOf("account", "pwd"), loginForm.fields.map { it.name })

            val result = NativeWebEngine.submitLoginForm(
                form = loginForm,
                userFieldValues = mapOf("account" to "alice", "pwd" to "pw123"),
                refererUrl = "$base/simple-login"
            )
            assertTrue("Login without CSRF should succeed: ${result.message}", result.success)
            assertEquals(setOf("account", "pwd"), capturedBodyParams.keys)
            assertTrue(result.cookieHeader.contains("simple_sid=no_csrf_ok"))

            val shelf = NativeWebEngine.openUrl("$base/bookshelf")
            assertFalse(shelf.isAccessBlocked)
            assertTrue(shelf.fullPlainText.contains("无 CSRF 表单鉴权通过"))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun redirectChain302_parsesSetCookiePathAndExpirationAccurately() = runBlocking {
        var lastVipCookieHeader = ""
        var lastVip2CookieHeader = ""
        var lastPublicCookieHeader = ""
        var lastAuthCookieHeader = ""

        val (serverSocket, running, serverThread) = startTestHttpServer { method, path, _, headers, _, send ->
            when (path) {
                "/auth/login" -> {
                    if (method.equals("GET", ignoreCase = true)) {
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>登录</title></head>
                            <body>
                              <form action="/auth/login" method="post">
                                <input type="text" name="u" />
                                <input type="password" name="p" />
                                <button type="submit">登录</button>
                              </form>
                            </body></html>
                            """.trimIndent()
                        )
                    } else {
                        // Hop 1 (302): sets Path=/vip future cookie + revokes old cookies via Max-Age=0 & past Expires
                        send(
                            "302 Found",
                            listOf(
                                "Set-Cookie: vip_sid=ok_vip; Path=/vip; Max-Age=3600; HttpOnly",
                                "Set-Cookie: revoked_maxage=should_drop; Path=/; Max-Age=0",
                                "Set-Cookie: revoked_expires=should_drop; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
                                "Location: /auth/bridge"
                            ),
                            ""
                        )
                    }
                }

                "/auth/bridge" -> {
                    // Hop 2 (302): sets root cookie with future RFC 1123 Expires + no-Path cookie (RFC 6265 default path = /auth)
                    send(
                        "302 Found",
                        listOf(
                            "Set-Cookie: global_uid=42; Path=/; Expires=Wed, 21 Oct 2035 07:28:00 GMT",
                            "Set-Cookie: auth_only=scoped_default",
                            "Location: /member"
                        ),
                        ""
                    )
                }

                "/member" -> {
                    send("200 OK", emptyList(), "<html><head><title>会员中心</title></head><body><p>欢迎</p></body></html>")
                }

                "/vip/chapter1" -> {
                    lastVipCookieHeader = headers["cookie"].orEmpty()
                    send("200 OK", emptyList(), "<html><head><title>VIP章</title></head><body><article><p>VIP内容</p></article></body></html>")
                }

                "/vip2/other" -> {
                    lastVip2CookieHeader = headers["cookie"].orEmpty()
                    send("200 OK", emptyList(), "<html><head><title>VIP2</title></head><body><p>公开页</p></body></html>")
                }

                "/public/home" -> {
                    lastPublicCookieHeader = headers["cookie"].orEmpty()
                    send("200 OK", emptyList(), "<html><head><title>首页</title></head><body><p>首页</p></body></html>")
                }

                "/auth/profile" -> {
                    lastAuthCookieHeader = headers["cookie"].orEmpty()
                    send("200 OK", emptyList(), "<html><head><title>鉴权资料</title></head><body><p>资料页</p></body></html>")
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            // Pre-seed cookies that MUST be revoked by Max-Age=0 and past Expires during 302 redirect
            NativeWebEngine.recordSetCookies(
                "$base/",
                listOf(
                    "revoked_maxage=old_val; Path=/; Max-Age=3600",
                    "revoked_expires=old_val; Path=/; Max-Age=3600"
                )
            )
            val preHeader = NativeWebEngine.getCookieHeaderForUrl("$base/public/home")
            assertTrue(preHeader.contains("revoked_maxage=old_val"))
            assertTrue(preHeader.contains("revoked_expires=old_val"))

            val loginPage = NativeWebEngine.openUrl("$base/auth/login")
            val loginForm = loginPage.forms.first { it.isLoginForm }
            val result = NativeWebEngine.submitLoginForm(
                form = loginForm,
                userFieldValues = mapOf("u" to "reader", "p" to "pass"),
                refererUrl = "$base/auth/login"
            )
            assertTrue(result.success)

            // 1. /vip/chapter1 receives vip_sid + global_uid, NEVER revoked or /auth-scoped cookies
            NativeWebEngine.openUrl("$base/vip/chapter1")
            assertTrue("vip_sid must match /vip/chapter1: $lastVipCookieHeader", lastVipCookieHeader.contains("vip_sid=ok_vip"))
            assertTrue("global_uid must match /vip/chapter1: $lastVipCookieHeader", lastVipCookieHeader.contains("global_uid=42"))
            assertFalse("Max-Age=0 cookie must be revoked: $lastVipCookieHeader", lastVipCookieHeader.contains("revoked_maxage"))
            assertFalse("Past Expires cookie must be revoked: $lastVipCookieHeader", lastVipCookieHeader.contains("revoked_expires"))
            assertFalse("/auth default-path cookie must NOT leak to /vip: $lastVipCookieHeader", lastVipCookieHeader.contains("auth_only"))

            // 2. /vip2/other must NOT match Path=/vip (RFC 6265 boundary check!)
            NativeWebEngine.openUrl("$base/vip2/other")
            assertFalse("Path=/vip must NOT match /vip2/other: $lastVip2CookieHeader", lastVip2CookieHeader.contains("vip_sid"))
            assertTrue(lastVip2CookieHeader.contains("global_uid=42"))

            // 3. /public/home receives only global_uid
            NativeWebEngine.openUrl("$base/public/home")
            assertFalse(lastPublicCookieHeader.contains("vip_sid"))
            assertFalse(lastPublicCookieHeader.contains("auth_only"))
            assertTrue(lastPublicCookieHeader.contains("global_uid=42"))

            // 4. /auth/profile receives default-path /auth cookie + global_uid, NOT /vip
            NativeWebEngine.openUrl("$base/auth/profile")
            assertTrue("Default-path /auth cookie must match /auth/profile: $lastAuthCookieHeader", lastAuthCookieHeader.contains("auth_only=scoped_default"))
            assertTrue(lastAuthCookieHeader.contains("global_uid=42"))
            assertFalse(lastAuthCookieHeader.contains("vip_sid"))

            // 5. Clock-based expiry verification: Max-Age=3600 expires when nowMs advances 2 hours, while 2035 Expires remains valid
            val twoHoursLaterMs = System.currentTimeMillis() + 2 * 3600_000L
            val futureVipHeader = NativeWebEngine.getCookieHeaderForUrl("$base/vip/chapter1", nowMs = twoHoursLaterMs)
            assertFalse("Max-Age=3600 cookie must expire after 2h: $futureVipHeader", futureVipHeader.contains("vip_sid"))
            assertTrue("2035 Expires cookie must still be active after 2h: $futureVipHeader", futureVipHeader.contains("global_uid=42"))

            // 6. Max-Age takes precedence over Expires per RFC 6265 §5.3
            val fixedNow = 1_700_000_000_000L
            val parsedPrecedence = NativeWebEngine.parseSetCookie(
                "https://read.example.com/book/1",
                "pref=1; Path=/; Expires=Wed, 21 Oct 2035 07:28:00 GMT; Max-Age=0",
                nowMs = fixedNow
            )
            assertNotNull(parsedPrecedence)
            assertTrue("Max-Age=0 must override future Expires", parsedPrecedence!!.isExpiredAt(fixedNow))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun cookiePersistence_survivesWatchAppRestartForBothBrowserAndBookSource() = runBlocking {
        val browserCookieFile = File(tempFolder.root, "native_web_cookies.json")
        val sourceCookieFile = File(tempFolder.root, "source_auth_cookies.json")
        val baseNowMs = System.currentTimeMillis()

        val (serverSocket, running, serverThread) = startTestHttpServer { method, path, _, headers, _, send ->
            when (path) {
                "/login" -> {
                    if (method.equals("GET", ignoreCase = true)) {
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>持久登录</title></head>
                            <body>
                              <form action="/login" method="post">
                                <input type="text" name="user" />
                                <input type="password" name="pass" />
                                <button type="submit">登录</button>
                              </form>
                            </body></html>
                            """.trimIndent()
                        )
                    } else {
                        send(
                            "302 Found",
                            listOf(
                                "Set-Cookie: persist_vip=watch_keep_alive; Path=/vip; Max-Age=86400",
                                "Set-Cookie: short_lived=soon_gone; Path=/; Max-Age=10",
                                "Location: /member"
                            ),
                            ""
                        )
                    }
                }

                "/member" -> send("200 OK", emptyList(), "<html><body>已登录</body></html>")

                "/vip/chapter2" -> {
                    val cookie = headers["cookie"].orEmpty()
                    if (cookie.contains("persist_vip=watch_keep_alive")) {
                        send(
                            "200 OK",
                            emptyList(),
                            "<html><head><title>VIP 第二章</title></head><body><article><p>手表重启后会员凭证仍有效，成功读取 VIP 第二章正文内容，无需重新输入账号密码即可持续追更。</p></article></body></html>"
                        )
                    } else {
                        send("401 Unauthorized", emptyList(), "登录已失效")
                    }
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"

            // Session 1 (before app restart): initialize disk stores, perform login & save source cookie
            NativeWebEngine.initWithStateFile(browserCookieFile, nowMs = baseNowMs)
            SourceCookieStore.initWithStateFile(sourceCookieFile)

            val loginForm = NativeWebEngine.openUrl("$base/login").forms.first { it.isLoginForm }
            val loginResult = NativeWebEngine.submitLoginForm(
                form = loginForm,
                userFieldValues = mapOf("user" to "watch_user", "pass" to "watch_pass"),
                refererUrl = "$base/login"
            )
            assertTrue(loginResult.success)
            assertTrue(browserCookieFile.exists())

            SourceCookieStore.saveLoginCredentials(
                sourceId = 88L,
                urlOrDomain = "https://vip-source.example.com",
                cookieHeader = loginResult.cookieHeader
            )
            assertTrue(sourceCookieFile.exists())

            // Simulate full watch app kill / reboot: wipe all in-memory cookie caches
            NativeWebEngine.resetInMemoryForTest()
            SourceCookieStore.resetForTest()
            assertEquals("", NativeWebEngine.getCookieHeaderForUrl("$base/vip/chapter2"))
            assertFalse(SourceCookieStore.hasSavedLogin(88L))

            // Session 2 (after watch restart, 60s later): reload persisted cookies from disk
            val afterRestartMs = baseNowMs + 60_000L
            NativeWebEngine.initWithStateFile(browserCookieFile, nowMs = afterRestartMs)
            SourceCookieStore.initWithStateFile(sourceCookieFile)

            // 1. Native browser keeps persistent Path=/vip login cookie across restart and purges expired short_lived cookie
            val restoredVipHeader = NativeWebEngine.getCookieHeaderForUrl("$base/vip/chapter2", nowMs = afterRestartMs)
            assertTrue("Persistent VIP cookie must survive restart: $restoredVipHeader", restoredVipHeader.contains("persist_vip=watch_keep_alive"))
            assertFalse("Expired 10s cookie must be pruned on restart: $restoredVipHeader", restoredVipHeader.contains("short_lived"))
            assertFalse(
                "Path=/vip scoping must remain enforced after restart",
                NativeWebEngine.getCookieHeaderForUrl("$base/public/page", nowMs = afterRestartMs).contains("persist_vip")
            )

            // 2. Real HTTP request to VIP chapter after restart succeeds without re-login
            val authedDoc = NativeWebEngine.openUrl("$base/vip/chapter2")
            assertFalse(authedDoc.isAccessBlocked)
            assertTrue(authedDoc.fullPlainText.contains("手表重启后会员凭证仍有效"))

            // 3. Book-source persisted login credentials survive restart (including Path=/vip cookie captured during login)
            assertTrue(SourceCookieStore.hasSavedLogin(88L))
            val sourceReqHeaders = SourceCookieStore.buildRequestHeaders(
                88L,
                "https://vip-source.example.com/vip/chapter2",
                "https://vip-source.example.com"
            )
            assertTrue(
                "Persisted source Cookie must survive restart: $sourceReqHeaders",
                sourceReqHeaders["Cookie"].orEmpty().contains("persist_vip=watch_keep_alive")
            )
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun searchEngineResults_unwrapBingAndDuckDuckGoAndFilterChromeNoise() {
        // Base64URL of "https://novel.example.org/book/99/" -> "aHR0cHM6Ly9ub3ZlbC5leGFtcGxlLm9yZy9ib29rLzk5Lw"
        val bingCkUrl = "https://cn.bing.com/ck/a?!&&p=123&u=a1aHR0cHM6Ly9ub3ZlbC5leGFtcGxlLm9yZy9ib29rLzk5Lw&ntb=1"
        assertEquals("https://novel.example.org/book/99/", NativeWebEngine.unwrapSearchResultUrl(bingCkUrl))

        val ddgUrl = "https://duckduckgo.com/l/?uddg=https%3A%2F%2Fm.readbook.net%2Finfo%2F42.html&rut=abc"
        assertEquals("https://m.readbook.net/info/42.html", NativeWebEngine.unwrapSearchResultUrl(ddgUrl))

        assertTrue(NativeWebEngine.isLikelySearchQuery("诡秘之主"))
        assertFalse(NativeWebEngine.isLikelySearchQuery("https://m.qidian.com"))
        assertFalse(NativeWebEngine.isLikelySearchQuery("biquge.com"))
        assertTrue(NativeWebEngine.buildSearchUrl("诡秘之主", WebSearchEngine.BING).contains("cn.bing.com/search"))
        assertTrue(NativeWebEngine.buildSearchUrl("诡秘之主", WebSearchEngine.SOGOU).contains("m.sogou.com/web/searchList.jsp"))
        assertTrue(NativeWebEngine.buildSearchUrl("诡秘之主", WebSearchEngine.BAIDU).contains("m.baidu.com/s"))

        val bingHtml = """
            <html><head><title>诡秘之主 小说 - 搜索</title></head>
            <body>
              <header>
                <a href="https://cn.bing.com/images/search?q=x">图片</a>
                <a href="https://go.microsoft.com/fwlink/?LinkId=1">微软隐私</a>
                <a href="https://beian.miit.gov.cn/">备案号</a>
              </header>
              <ol id="b_results">
                <li class="b_algo">
                  <h2><a href="$bingCkUrl">诡秘之主最新章节_起点中文网</a></h2>
                  <p>蒸汽与机械的浪潮中，谁能触及非凡？</p>
                </li>
                <li class="b_algo">
                  <h2><a href="$ddgUrl">诡秘之主全文免费阅读目录</a></h2>
                  <p>完整章节目录在线阅读与 TXT 打包。</p>
                </li>
              </ol>
            </body></html>
        """.trimIndent()

        val doc = NativeWebEngine.parseHtml("https://cn.bing.com/search?q=%E8%AF%A1%E7%A7%98", bingHtml)
        assertTrue("Must extract unwrapped search result links: ${doc.links}", doc.links.size >= 2)
        assertEquals("https://novel.example.org/book/99/", doc.links[0].url)
        assertEquals("https://m.readbook.net/info/42.html", doc.links[1].url)
        assertFalse(doc.links.any { it.url.contains("bing.com/images") || it.url.contains("microsoft.com") })
    }

    @Test
    fun webScrapingEndToEnd_cookieRefererJsRedirectAndDeepChapterDownload() = runBlocking {
        val outDir = tempFolder.newFolder("scraped_books")
        var ch1Referer = ""
        var ch2Referer = ""

        var serverBaseUrl = ""
        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, headers, _, send ->
            val cookie = headers["cookie"].orEmpty()
            val referer = headers["referer"].orEmpty()
            when (path) {
                "/jump/book" -> {
                    // Bing-style JS redirect shell (`var u = "https://...";`)
                    send(
                        "200 OK",
                        emptyList(),
                        """<html><head><script>var u = "$serverBaseUrl/book/toc"; window.location.href = u;</script></head><body>跳转中</body></html>"""
                    )
                }

                "/book/toc" -> {
                    if (!cookie.contains("vip_pass=watch_ok")) {
                        send("401 Unauthorized", emptyList(), "需鉴权")
                    } else {
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>沧元图目录</title></head>
                            <body>
                              <h1>沧元图</h1>
                              <ul id="chapters">
                                <li><a href="/book/ch1">第1章 孟川与云青萍</a></li>
                                <li><a href="/book/ch2">第2章 斩妖刀法入门</a></li>
                              </ul>
                            </body></html>
                            """.trimIndent()
                        )
                    }
                }

                "/book/ch1" -> {
                    ch1Referer = referer
                    if (!cookie.contains("vip_pass=watch_ok") || !referer.contains("/book/toc")) {
                        send("403 Forbidden", emptyList(), "防盗链拦截")
                    } else {
                        // Meta refresh redirect shell to real chapter page
                        send(
                            "200 OK",
                            emptyList(),
                            """<html><head><meta http-equiv="refresh" content="0;url=/book/ch1-real"></head><body></body></html>"""
                        )
                    }
                }

                "/book/ch1-real" -> {
                    if (!cookie.contains("vip_pass=watch_ok")) {
                        send("401 Unauthorized", emptyList(), "未鉴权")
                    } else {
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>第1章 孟川与云青萍</title></head>
                            <body><article><p>东宁府的清晨微风习习，少年手握长刀站在演武场中央，反复演练基础刀招，刀光如雪划破薄雾。</p></article></body></html>
                            """.trimIndent()
                        )
                    }
                }

                "/book/ch2" -> {
                    ch2Referer = referer
                    if (!cookie.contains("vip_pass=watch_ok") || !referer.contains("/book/toc")) {
                        send("403 Forbidden", emptyList(), "防盗链拦截")
                    } else {
                        // JSON-LD embedded prose to verify deep chapter fallback during batch scraping
                        send(
                            "200 OK",
                            emptyList(),
                            """
                            <html><head><title>第2章 斩妖刀法入门</title>
                            <script type="application/ld+json">
                            {"@type":"Article","articleBody":"夜色渐深，镜湖道院灯火通明。孟川静心体悟刀意，一刀劈出隐有雷鸣之势，终将斩妖刀法第一重练至大成。"}
                            </script></head><body><div id="app"></div></body></html>
                            """.trimIndent()
                        )
                    }
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            serverBaseUrl = base
            NativeWebEngine.recordSetCookies("$base/", listOf("vip_pass=watch_ok; Path=/; Max-Age=3600"))

            // 1. analyzeUrl follows JS redirect shell WITH persisted Cookie and detects TOC chapters
            val analysis = WebBookExtractor.analyzeUrl("$base/jump/book")
            assertFalse("Authenticated TOC must not be blocked", analysis.isAccessBlocked)
            assertEquals("$base/book/toc", analysis.pageUrl)
            assertEquals(2, analysis.detectedChapters.size)

            // 2. downloadChaptersAsTxt carries Cookie + Referer, follows meta-refresh, and uses deep JSON-LD fallback
            val dl = WebBookExtractor.downloadChaptersAsTxt(
                title = analysis.title,
                sourceUrl = analysis.pageUrl,
                summaryHint = analysis.summary,
                chapters = analysis.detectedChapters,
                maxChapters = 10,
                destDir = outDir
            )
            assertEquals(2, dl.savedChapters)
            assertEquals(0, dl.skippedChapters)
            assertTrue("Chapter 1 must carry TOC Referer: $ch1Referer", ch1Referer.contains("/book/toc"))
            assertTrue("Chapter 2 must carry TOC Referer: $ch2Referer", ch2Referer.contains("/book/toc"))
            val savedText = dl.file.readText(StandardCharsets.UTF_8)
            assertTrue(savedText.contains("东宁府的清晨微风习习"))
            assertTrue(savedText.contains("镜湖道院灯火通明"))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun multiEngineSearch_failsOverAutomaticallyOnHttp429RateLimitAndChallenge() = runBlocking {
        val hitEngines = mutableListOf<String>()
        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, _, _, send ->
            when (path) {
                "/engine/bing" -> {
                    hitEngines.add("BING")
                    send("429 Too Many Requests", emptyList(), "Rate limit exceeded")
                }

                "/engine/sogou" -> {
                    hitEngines.add("SOGOU")
                    send("200 OK", emptyList(), "<html><head><title>Just a moment...</title></head><body>Checking your browser...</body></html>")
                }

                "/engine/baidu" -> {
                    hitEngines.add("BAIDU")
                    send(
                        "200 OK",
                        emptyList(),
                        """
                        <html><head><title>道诡异仙 小说 - 搜索结果</title></head>
                        <body>
                          <div class="result">
                            <h3><a href="/novel/daogui/index.html">道诡异仙最新章节目录</a></h3>
                            <p>诡异的天道，异常的仙佛，李火旺踏上求真之路。</p>
                          </div>
                        </body></html>
                        """.trimIndent()
                    )
                }

                "/engine/ddg" -> {
                    hitEngines.add("DUCKDUCKGO")
                    send("200 OK", emptyList(), "<html><body>不应走到第4引擎</body></html>")
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val doc = NativeWebEngine.searchWebBooks(
                rawQuery = "道诡异仙",
                preferredEngine = WebSearchEngine.AUTO,
                urlBuilder = { _, engine ->
                    when (engine) {
                        WebSearchEngine.AUTO, WebSearchEngine.BING -> "$base/engine/bing"
                        WebSearchEngine.SOGOU -> "$base/engine/sogou"
                        WebSearchEngine.BAIDU -> "$base/engine/baidu"
                        WebSearchEngine.DUCKDUCKGO -> "$base/engine/ddg"
                    }
                }
            )
            assertEquals(listOf("BING", "SOGOU", "BAIDU"), hitEngines)
            assertFalse("Failover result must not be blocked", doc.isAccessBlocked)
            assertEquals(WebSearchEngine.BAIDU, doc.matchedSearchEngine)
            assertEquals(listOf(WebSearchEngine.BING, WebSearchEngine.SOGOU), doc.skippedSearchEngines)
            assertEquals(
                "自动模式 · 当前命中：百度（已自动跳过 必应/搜狗）",
                NativeWebEngine.formatAutoEngineStatus(
                    WebSearchEngine.AUTO,
                    doc.matchedSearchEngine,
                    doc.skippedSearchEngines
                )
            )
            assertEquals(
                "自动模式 · 当前命中：必应",
                NativeWebEngine.formatAutoEngineStatus(WebSearchEngine.AUTO, WebSearchEngine.BING, emptyList())
            )
            assertTrue("Failover must return real novel link: ${doc.links}", doc.links.any { it.url == "$base/novel/daogui/index.html" })
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun chainedJsAndMetaRedirect_extractsSinglePageChapterAndSavesToTxt() = runBlocking {
        val outDir = tempFolder.newFolder("single_page_redirect_books")
        var serverBaseUrl = ""
        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, _, _, send ->
            when (path) {
                "/entry-js" -> {
                    send(
                        "200 OK",
                        emptyList(),
                        """<html><head><script>window.location.href = "$serverBaseUrl/hop-meta";</script></head><body>正在跳转...</body></html>"""
                    )
                }

                "/hop-meta" -> {
                    send(
                        "200 OK",
                        emptyList(),
                        """<html><head><meta http-equiv="refresh" content="0;url=/chapter/final"></head><body></body></html>"""
                    )
                }

                "/chapter/final" -> {
                    send(
                        "200 OK",
                        emptyList(),
                        """
                        <html><head><title>第18章 剑气长存 - 剑来</title></head>
                        <body>
                          <article id="chapterContent">
                            <h1>第18章 剑气长存</h1>
                            <p>骊珠洞天的暮色缓缓垂落，陈平安背着竹箱走在青石板老街上，远方溪水潺潺流淌，倒映着漫天晚霞与山脊轮廓。</p>
                            <p>他停下脚步轻轻吐出一口浊气，握紧腰间那柄尚未开锋的铁剑，心里已经有了清晰而坚定的去处。</p>
                          </article>
                        </body></html>
                        """.trimIndent()
                    )
                }

                else -> send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            serverBaseUrl = base

            // 1. NativeWebEngine.openUrl follows JS -> Meta chain and renders chapter text directly
            val nativeDoc = NativeWebEngine.openUrl("$base/entry-js")
            assertEquals("$base/chapter/final", nativeDoc.url)
            assertFalse(nativeDoc.isAccessBlocked)
            assertTrue(nativeDoc.fullPlainText.contains("骊珠洞天的暮色缓缓垂落"))
            assertTrue(nativeDoc.blocks.any { it is NativeWebBlock.Paragraph && it.text.contains("握紧腰间那柄尚未开锋的铁剑") })

            // 2. WebBookExtractor.analyzeUrl + saveSinglePageAsTxt follows the same JS -> Meta chain and writes TXT
            val analysis = WebBookExtractor.analyzeUrl("$base/entry-js")
            assertEquals("$base/chapter/final", analysis.pageUrl)
            assertFalse(analysis.isAccessBlocked)
            val txtFile = WebBookExtractor.saveSinglePageAsTxt(analysis, outDir)
            assertTrue(txtFile.exists())
            val saved = txtFile.readText(StandardCharsets.UTF_8)
            assertTrue(saved.contains("第18章 剑气长存"))
            assertTrue(saved.contains("骊珠洞天的暮色缓缓垂落"))
            assertTrue(saved.contains("握紧腰间那柄尚未开锋的铁剑"))
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun downloadAllDirectoryChapters_bypassesOld150CapAndStreamsAllChaptersToTxt() = runBlocking {
        val outDir = tempFolder.newFolder("all_chapters_stream")
        val totalChapters = 180

        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, _, _, send ->
            if (path.startsWith("/ch/")) {
                val idx = path.removePrefix("/ch/").toIntOrNull() ?: 1
                send(
                    "200 OK",
                    emptyList(),
                    "<html><head><title>第${idx}章 章节正文</title></head><body><article><p>这是第${idx}章的完整流式抓取测试正文，山川湖海风声渐起，少年仗剑远行踏破重重迷雾。</p></article></body></html>"
                )
            } else {
                send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val chapters = (1..totalChapters).map { i ->
                WebChapterLink(index = i - 1, title = "第${i}章 风起青萍", url = "$base/ch/$i")
            }
            assertEquals(totalChapters, WebBookExtractor.resolveTargetChapters(chapters, WebBookExtractor.DOWNLOAD_ALL_CHAPTERS).size)
            assertEquals(20, WebBookExtractor.resolveTargetChapters(chapters, 20).size)

            val result = WebBookExtractor.downloadChaptersAsTxt(
                title = "长篇全本测试",
                sourceUrl = "$base/toc",
                summaryHint = "",
                chapters = chapters,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                politeDelayMs = 0L
            )
            assertEquals(totalChapters, result.savedChapters)
            assertEquals(0, result.skippedChapters)
            assertTrue(result.file.exists())
            val fullTxt = result.file.readText(StandardCharsets.UTF_8)
            assertTrue(fullTxt.contains("这是第1章的完整流式抓取测试正文"))
            assertTrue("Must bypass old 150-chapter cap", fullTxt.contains("这是第151章的完整流式抓取测试正文"))
            assertTrue("Must include final chapter 180", fullTxt.contains("这是第180章的完整流式抓取测试正文"))
            // Verify temporary streaming file was cleaned up
            assertTrue(outDir.listFiles()?.none { it.name.endsWith(".body.tmp") } == true)
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun browserEngineModeResolution_honorsBuiltinNativeAndSafeFallback() {
        assertEquals(BrowserEngineMode.BUILTIN_NATIVE, BrowserEngineMode.fromId("builtin_native"))
        assertEquals(BrowserEngineMode.SYSTEM_WEBVIEW, BrowserEngineMode.fromId("system_webview"))
        assertEquals(BrowserEngineMode.AUTO, BrowserEngineMode.fromId("unknown_value"))
        assertEquals(BrowserEngineMode.AUTO, BrowserEngineMode.fromId(null))

        // Choosing Built-in Native Browser ALWAYS uses zero-WebView engine even when system WebView is available
        assertEquals(
            BrowserEngineMode.BUILTIN_NATIVE,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.BUILTIN_NATIVE, isSystemWebViewReady = true)
        )
        assertEquals(
            BrowserEngineMode.BUILTIN_NATIVE,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.BUILTIN_NATIVE, isSystemWebViewReady = false)
        )
        // AUTO / SYSTEM_WEBVIEW use WebView when ready and safely fall back to Built-in Native on HarmonyOS 4
        assertEquals(
            BrowserEngineMode.SYSTEM_WEBVIEW,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.AUTO, isSystemWebViewReady = true)
        )
        assertEquals(
            BrowserEngineMode.BUILTIN_NATIVE,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.AUTO, isSystemWebViewReady = false)
        )
        assertEquals(
            BrowserEngineMode.SYSTEM_WEBVIEW,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.SYSTEM_WEBVIEW, isSystemWebViewReady = true)
        )
        assertEquals(
            BrowserEngineMode.BUILTIN_NATIVE,
            BrowserEngineMode.resolveEffective(BrowserEngineMode.SYSTEM_WEBVIEW, isSystemWebViewReady = false)
        )
        // Android 7.0/7.1 outdated WebView (< v80): AUTO auto-switches to lightweight Built-in Native,
        // while explicit SYSTEM_WEBVIEW still allows user override when WebView is installed
        assertEquals(
            BrowserEngineMode.BUILTIN_NATIVE,
            BrowserEngineMode.resolveEffective(
                preferred = BrowserEngineMode.AUTO,
                isSystemWebViewReady = true,
                isLegacyAndroid7OutdatedWebView = true
            )
        )
        assertEquals(
            BrowserEngineMode.SYSTEM_WEBVIEW,
            BrowserEngineMode.resolveEffective(
                preferred = BrowserEngineMode.SYSTEM_WEBVIEW,
                isSystemWebViewReady = true,
                isLegacyAndroid7OutdatedWebView = true
            )
        )
    }

    @Test
    fun android7WebViewFallback_honorsPriorRuntimeFailureSelfCorrection() {
        val compatCandidates = listOf(
            WebViewHealthManager.InstalledProviderCandidate(
                packageName = "com.android.webview",
                versionName = "55.0.2883.91",
                enabled = true
            )
        )
        // Before any runtime failure, Android 7 reports Outdated (55 < 80)
        val before = WebViewHealthManager.evaluateProviderState(
            sdkInt = 24,
            activePackageName = null,
            activeVersionName = null,
            installedCandidates = compatCandidates,
            priorRuntimeFailure = null
        )
        assertTrue("Expected Outdated on Android 7 Chrome 55, got $before", before is WebViewHealthStatus.Outdated)

        // After WebView(context) crashes at runtime on Android 7, evaluateProviderState MUST self-correct to Unusable
        val after = WebViewHealthManager.evaluateProviderState(
            sdkInt = 24,
            activePackageName = null,
            activeVersionName = null,
            installedCandidates = compatCandidates,
            priorRuntimeFailure = "com.android.webview@55.0.2883.91" to "UnsatisfiedLinkError"
        )
        assertTrue("Android 7 must honor priorRuntimeFailure, got $after", after is WebViewHealthStatus.Unusable)
        assertTrue((after as WebViewHealthStatus.Unusable).isWhitelistBlocked)
    }

    @Test
    fun sanitizeHttpUrl_encodesSpacesAndBracketsWithoutCrash() {
        val raw = "https://novel.example.com/book/诡秘之主 [全本]|txt?q=a b\n"
        val sanitized = WebBookExtractor.sanitizeHttpUrl(raw)
        assertFalse(sanitized.contains(' '))
        assertFalse(sanitized.contains('['))
        assertFalse(sanitized.contains(']'))
        assertFalse(sanitized.contains('|'))
        assertFalse(sanitized.contains('\n'))
        assertTrue(sanitized.contains("%20"))
        assertTrue(sanitized.contains("%5B"))
    }

    @Test
    fun resumableBookChapterDownload_preservesProgressOnPauseRateLimitAndProcessRestart() = runBlocking {
        val stateFile = File(tempFolder.root, "book_chapter_checkpoints.json")
        val outDir = tempFolder.newFolder("resumable_book_out")
        BookChapterDownloadStore.initWithStateFile(stateFile)

        val fetchedIndices = mutableListOf<Int>()
        var failChapter6With429 = true

        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, _, _, send ->
            if (path.startsWith("/rch/")) {
                val idx = path.removePrefix("/rch/").toIntOrNull() ?: 1
                fetchedIndices.add(idx)
                if (idx == 6 && failChapter6With429) {
                    send("429 Too Many Requests", emptyList(), "rate limit")
                } else {
                    send(
                        "200 OK",
                        emptyList(),
                        "<html><head><title>第${idx}章 续传测试</title></head><body><article><p>断点续传第${idx}章正文内容完整保留，山海之间微风吹拂长亭古道，绝不重复抓取已完成章节。</p></article></body></html>"
                    )
                }
            } else {
                send("404 Not Found", emptyList(), "404")
            }
        }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val chapters = (1..10).map { i -> WebChapterLink(index = i - 1, title = "第${i}章 续传", url = "$base/rch/$i") }

            // Pass 1: User manually pauses after 3 chapters completed
            var stopAfter3 = false
            val pass1 = WebBookExtractor.downloadChaptersResumable(
                title = "断点续传演义",
                sourceUrl = "$base/toc",
                summaryHint = "",
                chapters = chapters,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                politeDelayMs = 0L,
                isCancelled = { stopAfter3 },
                onProgress = { p -> if (p.completed >= 3) stopAfter3 = true }
            )
            assertTrue("Pass 1 must stop with checkpoint: $pass1", pass1 is ResumableChapterDownloadOutcome.StoppedWithCheckpoint)
            val cp1 = (pass1 as ResumableChapterDownloadOutcome.StoppedWithCheckpoint).checkpoint
            assertEquals(BookChapterDownloadStatus.PAUSED, cp1.status)
            assertEquals(3, cp1.nextChapterIndex)
            assertEquals(3, cp1.savedChapters)
            assertTrue(File(cp1.bodyTempFilePath).exists())

            // Pass 2: Resume from chapter 4 -> hits HTTP 429 on chapter 6 -> preserves chapters 1..5!
            val pass2 = WebBookExtractor.downloadChaptersResumable(
                title = cp1.title,
                sourceUrl = cp1.sourceUrl,
                summaryHint = "",
                chapters = chapters,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                existingCheckpoint = cp1,
                politeDelayMs = 0L
            )
            assertTrue("Pass 2 must interrupt on 429 with checkpoint: $pass2", pass2 is ResumableChapterDownloadOutcome.StoppedWithCheckpoint)
            val cp2 = (pass2 as ResumableChapterDownloadOutcome.StoppedWithCheckpoint).checkpoint
            assertEquals(BookChapterDownloadStatus.INTERRUPTED, cp2.status)
            assertEquals(5, cp2.nextChapterIndex)
            assertEquals(5, cp2.savedChapters)

            // Verify partial checkpoint can be finalized into a readable 5-chapter book right away
            val partialBook = WebBookExtractor.finalizePartialCheckpointToTxt(cp2, outDir, removeCheckpointAfter = false)
            assertEquals(5, partialBook.savedChapters)
            val partialText = partialBook.file.readText(StandardCharsets.UTF_8)
            assertTrue(partialText.contains("断点续传第1章正文内容"))
            assertTrue(partialText.contains("断点续传第5章正文内容"))

            // Simulate FULL app crash / process kill & restart!
            BookChapterDownloadStore.upsert(cp2.copy(status = BookChapterDownloadStatus.DOWNLOADING))
            BookChapterDownloadStore.resetInMemoryForTest()
            assertTrue(BookChapterDownloadStore.getAll().isEmpty())

            BookChapterDownloadStore.initWithStateFile(stateFile)
            val restored = BookChapterDownloadStore.findByTaskId(cp2.taskId)
            assertNotNull("Checkpoint must survive process restart", restored)
            assertEquals(BookChapterDownloadStatus.INTERRUPTED, restored!!.status)
            assertEquals(5, restored.nextChapterIndex)
            assertEquals(5, restored.savedChapters)

            // Pass 3: Server recovers -> resume from chapter 6 -> completes all 10 chapters WITHOUT re-fetching 1..5!
            fetchedIndices.clear()
            failChapter6With429 = false
            val pass3 = WebBookExtractor.downloadChaptersResumable(
                title = restored.title,
                sourceUrl = restored.sourceUrl,
                summaryHint = "",
                chapters = chapters,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                existingCheckpoint = restored,
                politeDelayMs = 0L
            )
            assertTrue("Pass 3 must complete cleanly: $pass3", pass3 is ResumableChapterDownloadOutcome.Completed)
            val completed = (pass3 as ResumableChapterDownloadOutcome.Completed).result
            assertEquals(10, completed.savedChapters)
            assertEquals(listOf(6, 7, 8, 9, 10), fetchedIndices)
            val finalTxt = completed.file.readText(StandardCharsets.UTF_8)
            for (i in 1..10) {
                assertTrue("Final TXT must contain chapter $i", finalTxt.contains("断点续传第${i}章正文内容"))
            }
            assertEquals(null, BookChapterDownloadStore.findByTaskId(cp2.taskId))
            assertFalse("Temp .body.part must be cleaned on completion", File(cp2.bodyTempFilePath).exists())
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun resumeAfterPartialImport_keepsExactChapterOrderAndEliminatesDuplicates() = runBlocking {
        val stateFile = File(tempFolder.root, "dedup_order_checkpoints.json")
        val outDir = tempFolder.newFolder("dedup_order_books")
        BookChapterDownloadStore.initWithStateFile(stateFile)

        // 1. Verify Biquge-style "最新章节置顶重复" TOC HTML is deduplicated into true ascending order 1..6
        val biqugeTocHtml = """
            <html><head><title>一念永恒目录</title></head>
            <body>
              <div class="latest">
                <a href="/book/6.html">第6章 灵尾鸡</a>
                <a href="/book/5.html">第5章 火灶房</a>
              </div>
              <div class="chapters">
                <a href="/book/1.html">第1章 他叫白小纯</a>
                <a href="/book/2.html">第2章 火灶房张大胖</a>
                <a href="/book/2.html#top">第2章 火灶房张大胖</a>
                <a href="/book/3.html">第3章 六句真言</a>
                <a href="/book/4.html">第4章 炼灵</a>
                <a href="/book/5.html">第5章 火灶房</a>
                <a href="/book/6.html">第6章 灵尾鸡</a>
              </div>
            </body></html>
        """.trimIndent()
        val tocAnalysis = WebBookExtractor.analyzeHtml(biqugeTocHtml, "https://biquge.example.com/book/")
        assertEquals(
            listOf("第1章 他叫白小纯", "第2章 火灶房张大胖", "第3章 六句真言", "第4章 炼灵", "第5章 火灶房", "第6章 灵尾鸡"),
            tocAnalysis.detectedChapters.map { it.title }
        )

        // 2. Simulate partial import at ch 3 + uncommitted trailing crash bytes in `.body.part` -> resume -> verify order & 0 duplicates!
        val (serverSocket, running, serverThread) = startTestHttpServer { _, path, _, _, _, send ->
            val idx = path.removePrefix("/b/").removeSuffix(".html").toIntOrNull()
            if (idx != null) {
                send(
                    "200 OK",
                    emptyList(),
                    "<html><head><title>第${idx}章 章节标题</title></head><body><article><p>一念永恒第${idx}章完整正文，灵溪宗南岸香云山上晨雾缭绕，青石小路蜿蜒穿过翠竹深处，远处药田微风拂过发出沙沙声响。白小纯背着手慢悠悠走在山道上，一边嘀咕着长生之道，一边认真打量着四周灵草长势，故事按顺序徐徐展开。</p></article></body></html>"
                )
            } else {
                send("404 Not Found", emptyList(), "404")
            }
        }
        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val rawWithDupes = listOf(
                WebChapterLink(0, "第6章 灵尾鸡", "$base/b/6.html"),
                WebChapterLink(1, "第5章 火灶房", "$base/b/5.html"),
                WebChapterLink(2, "第1章 他叫白小纯", "$base/b/1.html"),
                WebChapterLink(3, "第2章 火灶房张大胖", "$base/b/2.html"),
                WebChapterLink(4, "第2章 火灶房张大胖", "$base/b/2.html#dup"),
                WebChapterLink(5, "第3章 六句真言", "$base/b/3.html"),
                WebChapterLink(6, "第4章 炼灵", "$base/b/4.html"),
                WebChapterLink(7, "第5章 火灶房", "$base/b/5.html"),
                WebChapterLink(8, "第6章 灵尾鸡", "$base/b/6.html")
            )
            val longTitle = "一念永恒超长书名测试零一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥"

            var pauseAfter3 = false
            val p1 = WebBookExtractor.downloadChaptersResumable(
                title = longTitle,
                sourceUrl = "$base/b/",
                summaryHint = "",
                chapters = rawWithDupes,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                politeDelayMs = 0L,
                isCancelled = { pauseAfter3 },
                onProgress = { pr -> if (pr.completed >= 3) pauseAfter3 = true }
            )
            val cp1 = (p1 as ResumableChapterDownloadOutcome.StoppedWithCheckpoint).checkpoint
            assertEquals(3, cp1.savedChapters)
            assertTrue(cp1.committedBodyBytes > 0L)

            // User imports partial 3-chapter book to shelf first
            val partialFile = WebBookExtractor.finalizePartialCheckpointToTxt(cp1, outDir, removeCheckpointAfter = false).file

            // Simulate crash window: dirty uncommitted duplicate chapter 4 appended to `.body.part` BEFORE checkpoint updated
            File(cp1.bodyTempFilePath).appendText("第4章 炼灵\n\n未提交脏数据，续传必须按水位截断，绝不能出现双份第4章。\n\n")

            // Resume to completion
            val p2 = WebBookExtractor.downloadChaptersResumable(
                title = longTitle,
                sourceUrl = "$base/b/",
                summaryHint = "",
                chapters = rawWithDupes,
                maxChapters = WebBookExtractor.DOWNLOAD_ALL_CHAPTERS,
                destDir = outDir,
                existingCheckpoint = cp1,
                politeDelayMs = 0L
            )
            val finalRes = (p2 as ResumableChapterDownloadOutcome.Completed).result
            // Partial & completed TXT MUST resolve to the exact same path (in-place bookshelf update, zero duplicate books!)
            assertEquals(partialFile.absolutePath, finalRes.file.absolutePath)
            assertEquals(6, finalRes.savedChapters)

            // Parse with real TxtBookParser and verify exact ascending chapter order 1..6 and ZERO duplicates!
            val parsedMeta = com.watchreader.engine.local.TxtBookParser().parseMetadata(finalRes.file)
            val numberedChapters = parsedMeta.chapters.filter { it.title.startsWith("第") }
            assertEquals(
                listOf("第1章 他叫白小纯", "第2章 火灶房张大胖", "第3章 六句真言", "第4章 炼灵", "第5章 火灶房", "第6章 灵尾鸡"),
                numberedChapters.map { it.title }
            )
            val bodyStr = finalRes.file.readText(StandardCharsets.UTF_8)
            assertFalse("Dirty uncommitted bytes must be truncated on resume", bodyStr.contains("未提交脏数据"))
            val divider = "========================================"
            assertTrue("Final TXT must contain header divider", bodyStr.contains(divider))
            val chaptersBodyOnly = bodyStr.substringAfter(divider)
            var prevPos = -1
            for (i in 1..6) {
                val matches = Regex("一念永恒第${i}章完整正文").findAll(chaptersBodyOnly).toList()
                assertEquals("Chapter $i must appear exactly once in body", 1, matches.size)
                val pos = matches.first().range.first
                assertTrue("Chapter $i must appear after chapter ${i - 1}", pos > prevPos)
                prevPos = pos
            }
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            serverThread.join(1_000)
        }
    }

    private fun parseQueryParams(raw: String): Map<String, String> {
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

    private fun startTestHttpServer(
        handler: (
            method: String,
            path: String,
            query: String,
            headers: Map<String, String>,
            bodyText: String,
            send: (status: String, extraHeaders: List<String>, body: String) -> Unit
        ) -> Unit
    ): Triple<ServerSocket, AtomicBoolean, Thread> {
        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val thread = Thread {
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
                        val send: (String, List<String>, String) -> Unit = { status, extraHeaders, body ->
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
                        handler(method, path, query, reqHeaders, bodyText, send)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        return Triple(serverSocket, running, thread)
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
