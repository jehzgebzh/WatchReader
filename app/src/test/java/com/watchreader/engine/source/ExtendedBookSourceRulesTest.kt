package com.watchreader.engine.source

import com.google.gson.JsonParser
import com.watchreader.data.db.BookSourceEntity
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class ExtendedBookSourceRulesTest {

    private var server: MockSiteServer? = null

    private class MockSiteServer : NanoHTTPD("127.0.0.1", 0) {
        var handler: (IHTTPSession) -> Response = { newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found") }
        override fun serve(session: IHTTPSession): Response = handler(session)
    }

    @Before
    fun setUp() {
        SourceCookieStore.resetForTest()
        LegadoCacheJsBinding.clearForTest()
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        SourceCookieStore.resetForTest()
        LegadoCacheJsBinding.clearForTest()
    }

    @Test
    fun xpathEvaluator_handlesPredicatesAttributesPositionsAndUnion() {
        val html = """
            <html><body>
              <div class="list">
                <div class="book-item ad"><a href="/ad">广告</a></div>
                <div class="book-item">
                  <h3><a href="/book/101.html">星辰变</a></h3>
                  <span class="meta author-tag">我吃西红柿</span>
                </div>
                <div class="book-item">
                  <h3><a href="/book/102.html">盘龙</a></h3>
                  <span class="meta author-tag">我吃西红柿</span>
                </div>
              </div>
              <div class="fallback-title"><h2>备用标题</h2></div>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://example.test")

        val items = LegadoRuleEvaluator.selectHtmlElements(doc, "//div[contains(@class,'book-item') and not(contains(@class,'ad'))]")
        assertEquals(2, items.size)
        assertEquals("星辰变", LegadoRuleEvaluator.evalHtmlString(items[0], "./h3/a/text()"))
        assertEquals("/book/101.html", LegadoRuleEvaluator.evalHtmlString(items[0], "./h3/a/@href"))
        assertEquals("我吃西红柿", LegadoRuleEvaluator.evalHtmlString(items[0], "//span[contains(@class,'author')]/text()"))

        val secondOnly = LegadoRuleEvaluator.selectHtmlElements(doc, "//div[@class='list']/div[position()>1]")
        assertEquals(2, secondOnly.size)
        assertEquals("盘龙", LegadoRuleEvaluator.evalHtmlString(doc, "//div[@class='book-item'][last()]/h3/a/text()"))
        assertEquals("备用标题", LegadoRuleEvaluator.evalHtmlString(doc, "//h1/text() | //h2/text()"))
    }

    @Test
    fun regexAllInOneAndTripleHashFirstMatchExtract_workCleanly() {
        val rawScriptHtml = """
            <script>
              var list = [
                {"id": 11, "name": "第一章 初入江湖"},
                {"id": 12, "name": "第二章 拜师学艺"}
              ];
            </script>
        """.trimIndent()

        // Reverse AllInOne regex list (`-:pattern`)
        val reversedMatches = LegadoRuleEvaluator.selectRegexMatches(
            rawScriptHtml,
            """-:"id":\s*(\d+),\s*"name":\s*"([^"]+)""""
        )
        assertEquals(2, reversedMatches.size)
        assertEquals("第二章 拜师学艺", LegadoRuleEvaluator.evalRegexGroupField(reversedMatches[0], "$2"))
        assertEquals("https://site.test/ch/12.html", LegadoRuleEvaluator.evalRegexGroupField(reversedMatches[0], "https://site.test/ch/$1.html"))

        // Triple-hash `##pattern##$1###` returns ONLY the matched capture group (no surrounding HTML noise)
        val doc = Jsoup.parse("""<html><body><div>前缀垃圾 bookId=98765 后缀垃圾</div></body></html>""")
        val extractedId = LegadoRuleEvaluator.evalHtmlString(doc, """div@text##bookId=(\d+)##$1###""")
        assertEquals("98765", extractedId)
    }

    @Test
    fun advancedJsonPath_recursiveSliceFilterQuotedKeyReverseAndPutGet() {
        val json = JsonParser.parseString(
            """
            {
              "payload": {
                "nested": {
                  "books": [
                    {"id": "a1", "book-title": "免费书甲", "free": true},
                    {"id": "a2", "book-title": "付费书乙", "free": false},
                    {"id": "a3", "book-title": "免费书丙", "free": true}
                  ]
                }
              }
            }
            """.trimIndent()
        )

        // Recursive descent + filter predicate + reverse order (`-`)
        val freeReversed = LegadoRuleEvaluator.selectJsonList(json, "-$..books[?(@.free==true)]")
        assertEquals(2, freeReversed.size)
        assertEquals("免费书丙", LegadoRuleEvaluator.evalJsonString(freeReversed[0], "$['book-title']"))

        // Slice [0:2]
        val sliced = LegadoRuleEvaluator.selectJsonList(json, "$.payload.nested.books[0:2]")
        assertEquals(2, sliced.size)

        // @put and @get variable passing
        val vars = mutableMapOf<String, String>()
        val title = LegadoRuleEvaluator.evalJsonString(freeReversed[0], "@put:{bid:$.id}$['book-title']", vars = vars)
        assertEquals("免费书丙", title)
        assertEquals("a3", vars["bid"])
        val builtUrl = LegadoRuleEvaluator.evalJsonString(freeReversed[0], "https://api.test/book/{{@get:{bid}}}", vars = vars)
        assertEquals("https://api.test/book/a3", builtUrl)
    }

    @Test
    fun jsEngine_android7Base64CryptoCacheBookAndConnectBridgeWork() {
        SourceCookieStore.saveLoginCredentials(
            sourceId = 77L,
            urlOrDomain = "https://api.example.test",
            cookieHeader = "sid=token123",
            customHeaders = mapOf("X-Token" to "xyz")
        )
        val ctx = LegadoJsContext(
            result = """{"items":["甲","乙","丙"]}""",
            baseUrl = "https://api.example.test/search",
            sourceUrl = "https://api.example.test",
            sourceName = "测试JS源",
            sourceId = 77L,
            bookName = "测试书名",
            bookUrl = "https://api.example.test/book/1",
            ajaxHandler = { url, _ -> "AJAX_OK:$url" }
        )

        // Pure-Kotlin Android-7-safe Base64 + Web atob/btoa
        val b64RoundTrip = LegadoJsEngine.eval("atob(btoa('腕阅Android7'))", ctx)
        assertEquals("腕阅Android7", b64RoundTrip)

        // AES-CBC roundtrip + SHA-256 + cache + book + connect + getStringList + login header
        val script = """
            var enc = java.aesEncodeToBase64String('密文正文123', '1234567890123456', 'AES/CBC/PKCS5Padding', '6543210987654321');
            var dec = java.aesBase64DecodeToString(enc, '1234567890123456', 'AES/CBC/PKCS5Padding', '6543210987654321');
            cache.put('tk', 'cached_val', 60);
            var list = java.getStringList('$.items[*]');
            var resp = java.connect('/ping').body();
            var loginHdr = source.getLoginHeader();
            dec + '|' + cache.get('tk') + '|' + book.name + '|' + list.length + '|' + resp + '|' + (loginHdr.indexOf('token123') >= 0) + '|' + java.sha256Encode('abc').length;
        """.trimIndent()

        val out = LegadoJsEngine.eval(script, ctx)
        assertEquals("密文正文123|cached_val|测试书名|3|AJAX_OK:https://api.example.test/ping|true|64", out)
    }

    @Test
    fun legado2FlatSourceAndSmartFallbacks_endToEndOverLiveHttp() = runBlocking {
        val srv = MockSiteServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"

        srv.handler = { session ->
            val uri = session.uri
            when {
                uri.startsWith("/search.php") -> {
                    val bodyMap = HashMap<String, String>()
                    if (session.method == NanoHTTPD.Method.POST) {
                        session.parseBody(bodyMap)
                    }
                    val html = """
                        <html><body>
                          <div class="res-item">
                            <a class="t" href="/book/9/">射雕英雄传</a>
                            <span class="a">金庸</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                uri == "/book/9/" -> {
                    // Intentionally use a different CSS class than the broken TOC rule to verify smart HTML fallback!
                    val html = """
                        <html><head><title>射雕英雄传</title></head><body>
                          <div class="redesigned-toc">
                            <a href="/book/9/c1.html">第1章 风雪惊变</a>
                            <a href="/book/9/c2.html">第2章 江南七怪</a>
                          </div>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                uri == "/book/9/c1.html" -> {
                    // Intentionally omit #old-content so smart HTML content fallback activates
                    val html = """
                        <html><head><title>第1章 风雪惊变</title></head><body>
                          <article class="new-reader-body">
                            <p>钱塘江浩浩江水，日日夜夜无穷无尽的从临安牛家村边绕过，东流入海。</p>
                            <p>江畔一排数十株乌柏树，叶子似火烧般红，正是八月天时，微风轻拂。</p>
                            <p>村前村后的野草刚起始变黄，一抹斜阳映照之下，更增了几分萧索凄凉之意。</p>
                          </article>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "404")
            }
        }

        // Legacy Legado 2.0 flat JSON source using `@` POST shorthand & `searchKey`
        val legado2Json = """
            {
              "bookSourceName": "经典2.0书源",
              "bookSourceUrl": "$base",
              "ruleSearchUrl": "$base/search.php@q=searchKey&p=searchPage|char=utf-8",
              "ruleSearchList": "class.res-item",
              "ruleSearchName": "class.t@text",
              "ruleSearchAuthor": "class.a@text",
              "ruleSearchNoteUrl": "class.t@href",
              "ruleChapterList": "div.obsolete-toc-class@tag.a",
              "ruleChapterName": "text",
              "ruleContentUrl": "href",
              "ruleBookContent": "id.obsolete-content"
            }
        """.trimIndent()

        // 1. Archive parser must recognize Legado 2.0 flat format
        val parsedArchive = SourceArchiveParser.parseFromStream(
            ByteArrayInputStream(legado2Json.toByteArray(StandardCharsets.UTF_8)),
            "legacy2.json"
        )
        assertEquals(1, parsedArchive.legadoObjects.size)

        val entity = BookSourceEntity(
            id = 501L,
            name = "经典2.0书源",
            type = SourceType.LEGADO.name,
            baseUrl = base,
            configJson = legado2Json
        )
        val provider = LegadoSourceProvider()

        // 2. Search via Legado 2.0 POST `@` shorthand
        val found = provider.search(entity, "射雕", SearchFilterMode.ALL)
        assertEquals(1, found.size)
        assertEquals("射雕英雄传", found[0].title)
        assertEquals("金庸", found[0].author)

        // 3. TOC smart fallback recovers chapters even though `div.obsolete-toc-class` no longer exists
        val toc = provider.fetchToc(entity, found[0].bookUrl, "")
        assertEquals(2, toc.size)
        assertEquals("第1章 风雪惊变", toc[0].title)

        // 4. Content smart fallback recovers chapter body even though `#obsolete-content` no longer exists
        val body = provider.fetchChapterContent(entity, toc[0].url)
        assertTrue("Smart content fallback should extract chapter paragraphs", body.contains("钱塘江浩浩江水"))
    }

    @Test
    fun genericWebsiteProvider_autoDiscoversSearchFormAndSubmitsQuery() = runBlocking {
        val srv = MockSiteServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"

        srv.handler = { session ->
            when {
                session.uri == "/" -> {
                    val homeHtml = """
                        <html><head><title>某开源书站</title></head><body>
                          <form action="/find" method="get">
                            <input type="hidden" name="type" value="book" />
                            <input type="search" name="keyword" placeholder="搜索书名" />
                            <button type="submit">搜索</button>
                          </form>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", homeHtml)
                }
                session.uri == "/find" -> {
                    val kw = session.parameters["keyword"]?.firstOrNull().orEmpty()
                    val resultHtml = """
                        <html><body>
                          <ul class="results">
                            <li><a href="/novel/88.html">《$kw》全本精校版</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", resultHtml)
                }
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "404")
            }
        }

        val entity = BookSourceEntity(
            id = 601L,
            name = "某开源书站",
            type = SourceType.CUSTOM_WEBSITE.name,
            baseUrl = "$base/",
            configJson = """{"siteUrl":"$base/","searchUrlTemplate":""}"""
        )
        val provider = GenericWebsiteProvider()
        val results = provider.search(entity, "西游记", SearchFilterMode.ALL)
        assertFalse("Auto-discovered search form should return matching books", results.isEmpty())
        assertTrue(results.first().title.contains("西游记"))
        assertTrue(results.first().bookUrl.endsWith("/novel/88.html"))
    }
}
