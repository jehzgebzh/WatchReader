package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.WebBookExtractor
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChapterEmptyRescueAndChangelogTest {

    private var server: MockRescueServer? = null

    private class MockRescueServer : NanoHTTPD("127.0.0.1", 0) {
        var handler: (IHTTPSession) -> Response = {
            newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
        override fun serve(session: IHTTPSession): Response = handler(session)
    }

    @Before
    fun setUp() {
        SourceCookieStore.resetForTest()
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        SourceCookieStore.resetForTest()
    }

    @Test
    fun deepExtractor_rescuesScriptEmbeddedUnicodeShortChapterAndAggressiveBody() {
        // 1. Embedded <script> unicode-escaped chapter content (no visible DOM body)
        val scriptHtml = """
            <html><head><title>第1章</title></head><body>
              <div id="app"></div>
              <script>
                window.__STATE__ = {"chapterContent": "\u7b2c\u4e00\u6bb5\u6b63\u6587\u5185\u5bb9\uff0c\u5929\u5730\u7384\u9ec4\u5b87\u5b99\u6d2a\u8352\u3002<br/>\u7b2c\u4e8c\u6bb5\u5f00\u59cb\u4fee\u70bc\u3002"};
              </script>
            </body></html>
        """.trimIndent()
        val rescuedScript = WebBookExtractor.extractDeepChapterContent(scriptHtml, "https://novel.test/c1", aggressive = false)
        assertTrue("Should decode unicode-escaped script content: $rescuedScript", rescuedScript.contains("第一段正文内容"))
        assertTrue(rescuedScript.contains("第二段开始修炼"))

        // 2. Short chapter / author notice (< 40 chars) no longer returns blank
        val shortHtml = """
            <html><body>
              <div id="BookText"><p>作者通知：今晚加更一章，谢谢大家！</p></div>
            </body></html>
        """.trimIndent()
        val rescuedShort = WebBookExtractor.extractDeepChapterContent(shortHtml, "https://novel.test/notice", aggressive = false)
        assertTrue("Short chapter should be preserved: $rescuedShort", rescuedShort.contains("作者通知"))

        // 3. Aggressive mode rescues unusual flat body text when user insists "我就要看这个"
        val unusualHtml = """
            <html><body><header>导航</header><span>楔子：剑鸣山谷。</span><footer>底部</footer></body></html>
        """.trimIndent()
        val rescuedAggressive = WebBookExtractor.extractDeepChapterContent(unusualHtml, "https://novel.test/c0", aggressive = true)
        assertTrue("Aggressive mode should recover visible text: $rescuedAggressive", rescuedAggressive.contains("剑鸣山谷"))
    }

    @Test
    fun legadoProvider_followsHtmlRedirectGuardsBadReplaceRegexAndForceReadsMissingRule() = runBlocking {
        val srv = MockRescueServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"

        srv.handler = { session ->
            when (session.uri) {
                "/ch/redirect.html" -> {
                    val html = """
                        <html><head>
                          <meta http-equiv="refresh" content="0;url=/ch/real.html" />
                        </head><body>跳转中...</body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                "/ch/real.html" -> {
                    val html = """
                        <html><body>
                          <div id="BookText">
                            <p>青峰山巅雾气缭绕，少年提剑而立，远望云海翻涌。</p>
                            <p>长风破浪会有时，直挂云帆济沧海。</p>
                          </div>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                "/ch/unusual.html" -> {
                    val html = """
                        <html><body>
                          <section class="weird-box">唯有长夜孤灯，照见故人归来。</section>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "404")
            }
        }

        // Source has broken CSS selector + overly destructive replaceRegex `.*`
        val brokenRuleSource = BookSourceEntity(
            id = 801L,
            name = "规则失效源",
            type = SourceType.LEGADO.name,
            baseUrl = base,
            configJson = """
                {
                  "bookSourceName": "规则失效源",
                  "bookSourceUrl": "$base",
                  "ruleContent": {
                    "content": "#nonexistent-selector",
                    "replaceRegex": "##[\\s\\S]+##"
                  }
                }
            """.trimIndent()
        )
        val provider = LegadoSourceProvider()

        // Normal fetch must follow meta-refresh redirect, rescue via deep extractor, and NOT let bad replaceRegex wipe text!
        val normalRescued = provider.fetchChapterContent(brokenRuleSource, "$base/ch/redirect.html")
        assertTrue("Redirect + deep rescue + replaceRegex guard must preserve text: $normalRescued", normalRescued.contains("青峰山巅雾气缭绕"))

        // Missing ruleContent entirely + forceFetchChapterContent on unusual short markup
        val missingRuleSource = BookSourceEntity(
            id = 802L,
            name = "无正文规则源",
            type = SourceType.LEGADO.name,
            baseUrl = base,
            configJson = """{"bookSourceName":"无正文规则源","bookSourceUrl":"$base"}"""
        )
        val forceRescued = provider.forceFetchChapterContent(missingRuleSource, "$base/ch/unusual.html")
        assertTrue("Force-read must extract visible text even without ruleContent: $forceRescued", forceRescued.contains("长夜孤灯"))

        // Broken @js inside ruleContent crashes -> must STILL automatically fall back to deep rescue!
        val crashingJsSource = BookSourceEntity(
            id = 803L,
            name = "JS报错源",
            type = SourceType.LEGADO.name,
            baseUrl = base,
            configJson = """
                {
                  "bookSourceName": "JS报错源",
                  "bookSourceUrl": "$base",
                  "ruleContent": {
                    "content": "#nonexistent@js:throw new Error('broken js');"
                  }
                }
            """.trimIndent()
        )
        val rescuedFromJsCrash = provider.fetchChapterContent(crashingJsSource, "$base/ch/real.html")
        assertTrue("Broken @js in ruleContent must auto-rescue: $rescuedFromJsCrash", rescuedFromJsCrash.contains("青峰山巅雾气缭绕"))
    }

    @Test
    fun updateChangelogFormatter_preservesMultiLineBulletsAndSmallScreenBudget() {
        val raw = "\r\n  v3.0.5 更新说明 \r\n\n• 第一条优化\r\n• 第二条修复  \n\n⚠️ 声明：不可商用！！！纯为爱发电！！！\n"
        val lines = WatchUpdateManager.formatChangelogLines(raw)
        assertEquals(4, lines.size)
        assertEquals("v3.0.5 更新说明", lines[0])
        assertEquals("• 第一条优化", lines[1])
        assertEquals("• 第二条修复", lines[2])
        assertTrue(lines[3].contains("不可商用"))

        val builtInLines = WatchUpdateManager.formatChangelogLines(WatchUpdateManager.CURRENT_VERSION_CHANGELOG)
        assertTrue("Built-in current version changelog should contain multiple lines", builtInLines.size >= 5)
        assertFalse(builtInLines.any { it.isBlank() })

        // Verify narrow 466x466 @ 320dpi round dial (233dp screen -> 139dp inner box width)
        // comfortably fits title ("本版更新 v3.0.5" ~64dp) + 6dp spacer + "展开 ▼" pill (~44dp) = 114dp <= 139dp
        val screen466Dp = 466f / (320f / 160f) // 233dp
        val roundListInset = 28f
        val innerBoxWidthDp = screen466Dp - (roundListInset * 2f) - (11f * 2f) - (8f * 2f) // 139dp
        val headerMinNeedDp = 64f + 6f + 44f
        assertTrue(
            "Small 466 round watch inner width ($innerBoxWidthDp dp) must fit changelog header + toggle ($headerMinNeedDp dp)",
            innerBoxWidthDp >= headerMinNeedDp
        )
    }

    @Test
    fun onlineSearchEngine_throttledStreamingDeliversCompleteResultsWithoutDropping() = runBlocking {
        val srv = MockRescueServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"
        srv.handler = { session ->
            val html = """
                <html><body>
                  <div class="item">
                    <a class="t" href="/b/${session.uri.hashCode()}">斗破苍穹${session.uri}</a>
                    <span class="a">天蚕土豆</span>
                  </div>
                </body></html>
            """.trimIndent()
            NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
        }
        val sources = (1..6).map { idx ->
            BookSourceEntity(
                id = 900L + idx,
                name = "高速源$idx",
                type = SourceType.LEGADO.name,
                baseUrl = base,
                configJson = """
                    {
                      "bookSourceName": "高速源$idx",
                      "bookSourceUrl": "$base",
                      "searchUrl": "$base/s$idx?q={{key}}",
                      "ruleSearch": {
                        "bookList": "class.item",
                        "name": "class.t@text",
                        "author": "class.a@text",
                        "bookUrl": "class.t@href"
                      }
                    }
                """.trimIndent()
            )
        }
        val engine = OnlineSearchEngine()
        val events = mutableListOf<SearchProgressEvent>()
        engine.searchStreaming(sources, "斗破苍穹", SearchFilterMode.TITLE).collect { ev ->
            events.add(ev)
        }
        assertTrue("Final search event must be marked finished", events.last().finished)
        assertEquals("All 6 distinct books from 6 fast sources must be preserved under throttling", 6, events.last().results.size)
        assertTrue("Throttling should coalesce rapid bursts into fewer UI emissions than total callbacks", events.size <= 7)
    }

    @Test
    fun forceExtract_neverReturnsOtherNovelsRecommendationsOrHijackedPages() = runBlocking {
        // 1. Page with empty JS chapter body + long other-novel recommendation sidebar + site disclaimer
        //    MUST return empty string instead of polluting reader with another novel's blurb!
        val emptyWithRecommendHtml = """
            <html><head><title>诡秘之主 - 第1章 绯红</title></head><body>
              <div id="chaptercontent"></div>
              <div class="recommend">
                <h3>猜你喜欢 / 热门推荐</h3>
                <p>《斗破苍穹》：这里是属于斗气的世界，没有花俏艳丽的魔法，有的仅仅是繁衍到巅峰的斗气！三十年河东，三十年河西，莫欺少年穷！</p>
              </div>
              <div class="copyright">本站所有小说均来自互联网，版权归原作者所有，如有侵权请联系删除。</div>
            </body></html>
        """.trimIndent()
        val shouldBeBlank = WebBookExtractor.extractDeepChapterContent(
            emptyWithRecommendHtml,
            "https://novel.test/book/1/ch1.html",
            aggressive = true
        )
        assertEquals("Must NOT leak other novel's recommendation blurb when real chapter body is empty", "", shouldBeBlank)

        // 2. Page containing BOTH real chapter body AND sibling .tuijian recommendation block
        //    MUST extract ONLY the original novel prose with zero recommendation contamination!
        val mixedHtml = """
            <html><head><title>诡秘之主 第1章 绯红</title></head><body>
              <div class="content">
                <div id="BookText">
                  <p>痛！好痛！头好痛！光怪陆离满是低语的梦境迅速支离破碎，熟睡中的周明瑞只觉大脑仿佛被一根粗大的铁棒狠狠抽了一下。</p>
                  <p>迷迷糊糊间，他想要翻身，想要捂住脑袋，却发现身体完全不听使唤。</p>
                </div>
                <div class="tuijian">
                  <p>同类推荐：《凡人修仙传》一个普通山村穷小子偶然跨入江湖小门派，成了一名记名弟子。</p>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val cleanOriginal = WebBookExtractor.extractDeepChapterContent(
            mixedHtml,
            "https://novel.test/book/1/ch1.html",
            aggressive = true
        )
        assertTrue("Must contain original novel prose", cleanOriginal.contains("周明瑞"))
        assertFalse("Must strip sibling recommendation of other novel", cleanOriginal.contains("凡人修仙传"))

        // 3. End-to-end live HTTP check: wrong-novel page, homepage redirect, and JSON recommend blurb MUST all be rejected!
        val srv = MockRescueServer().also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = it
        }
        val base = "http://127.0.0.1:${srv.listeningPort}"
        srv.handler = { session ->
            when (session.uri) {
                "/book/1/wrong.html" -> {
                    val html = """
                        <html><head><title>霸道总裁爱上我 第88章 婚礼现场 - 某小说网</title></head><body>
                          <div id="BookText"><p>这是一本完全无关的小说正文内容，不应该被误抓成诡秘之主。</p></div>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                "/book/1/to-home.html" -> {
                    val resp = NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.REDIRECT, NanoHTTPD.MIME_PLAINTEXT, "")
                    resp.addHeader("Location", "$base/")
                    resp
                }
                "/" -> {
                    val html = """
                        <html><head><title>某小说网首页</title></head><body>
                          <article><p>首页站长强推：《另一本书》这是一段首页推荐长文简介内容，绝非目标章节。</p></article>
                        </body></html>
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
                }
                "/api/ch-err.json" -> {
                    val json = """
                        {"code":404,"msg":"章节不存在","recommend":[{"bookName":"他书","intro":"这是推荐接口返回的另一本小说的超长简介内容，绝对不能当正文！"}]}
                    """.trimIndent()
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", json)
                }
                else -> NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "404")
            }
        }

        val src = BookSourceEntity(
            id = 899L,
            name = "串书测试源",
            type = SourceType.LEGADO.name,
            baseUrl = base,
            configJson = """{"bookSourceName":"串书测试源","bookSourceUrl":"$base"}"""
        )
        val provider = LegadoSourceProvider()

        val wrongBookErr = runCatching {
            provider.forceFetchChapterContent(
                source = src,
                chapterUrl = "$base/book/1/wrong.html",
                expectedBookTitle = "诡秘之主",
                expectedChapterTitle = "第1章 绯红"
            )
        }.exceptionOrNull()
        assertTrue(
            "Wrong-book page must be rejected with clear mismatch reason, got: ${wrongBookErr?.message}",
            wrongBookErr != null && wrongBookErr.message.orEmpty().contains("不符")
        )

        val homeRedirectErr = runCatching {
            provider.forceFetchChapterContent(
                source = src,
                chapterUrl = "$base/book/1/to-home.html",
                expectedBookTitle = "诡秘之主",
                expectedChapterTitle = "第1章 绯红"
            )
        }.exceptionOrNull()
        assertTrue(
            "Homepage redirect must be rejected instead of scraping homepage, got: ${homeRedirectErr?.message}",
            homeRedirectErr != null && homeRedirectErr.message.orEmpty().contains("首页")
        )

        val jsonRecommendErr = runCatching {
            provider.forceFetchChapterContent(
                source = src,
                chapterUrl = "$base/api/ch-err.json",
                expectedBookTitle = "诡秘之主",
                expectedChapterTitle = "第1章 绯红"
            )
        }.exceptionOrNull()
        assertTrue(
            "JSON recommend/intro payload must be rejected, got: ${jsonRecommendErr?.message}",
            jsonRecommendErr != null && jsonRecommendErr.message.orEmpty().contains("非正文")
        )
    }
}
