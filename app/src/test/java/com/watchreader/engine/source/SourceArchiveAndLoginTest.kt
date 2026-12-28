package com.watchreader.engine.source

import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SourceArchiveAndLoginTest {

    @Before
    fun setUp() {
        SourceCookieStore.resetForTest()
    }

    @Test
    fun parseZipArchiveExtractsLegadoAndWebsiteJsonWhileSkippingUnsafePaths() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            // Legado JSON array inside subfolder
            zos.putNextEntry(ZipEntry("sources/legado_sources.json"))
            val legadoJson = """
                [
                  {
                    "bookSourceName": "公版古籍测试源",
                    "bookSourceUrl": "https://classics.example.org",
                    "searchUrl": "/search?q={{key}}",
                    "ruleSearch": {"bookList": "li", "name": "a@text", "bookUrl": "a@href"}
                  }
                ]
            """.trimIndent()
            zos.write(legadoJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // Website JSON list encoded in GB18030
            zos.putNextEntry(ZipEntry("websites.json"))
            val webJson = """
                {"websites": [{"name": "中文公版站点", "siteUrl": "https://books.example.net", "searchUrlTemplate": "https://books.example.net/s?k={key}"}]}
            """.trimIndent()
            zos.write(webJson.toByteArray(Charset.forName("GB18030")))
            zos.closeEntry()

            // Zip-Slip attempt must be safely ignored
            zos.putNextEntry(ZipEntry("../evil.json"))
            zos.write("""[{"bookSourceName":"Evil","bookSourceUrl":"https://evil.test"}]""".toByteArray())
            zos.closeEntry()
        }

        val parsed = SourceArchiveParser.parseFromStream(baos.toByteArray().inputStream(), "my_sources.zip")
        assertEquals(2, parsed.scannedJsonFiles)
        assertEquals(1, parsed.legadoObjects.size)
        assertEquals("公版古籍测试源", parsed.legadoObjects[0].get("bookSourceName").asString)
        assertEquals(1, parsed.websiteEntries.size)
        assertEquals("中文公版站点", parsed.websiteEntries[0].name)
        assertEquals("https://books.example.net", parsed.websiteEntries[0].siteUrl)
    }

    @Test
    fun legadoRuleEvaluatorSupportsExcludeSlicesUnionAndMustacheTemplates() {
        val html = """
            <html><body>
              <table>
                <tr><td>表头</td></tr>
                <tr><td><a href="/book/1">三国演义</a></td></tr>
                <tr><td><a href="/book/2">水浒传</a></td></tr>
                <tr><td><a href="/book/3">西游记</a></td></tr>
              </table>
              <div class="hot"><a href="/h1">热门一</a></div>
              <div class="list"><a href="/l1">列表一</a></div>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://books.example.org")

        // Exclude first header row (`!0`)
        val rows = LegadoRuleEvaluator.selectHtmlElements(doc, "tag.tr!0")
        assertEquals(3, rows.size)
        assertEquals("三国演义", LegadoRuleEvaluator.evalHtmlString(rows[0], "tag.a@text"))

        // Exclude range (`!0:1`) skips indices 0 and 1
        val tailRows = LegadoRuleEvaluator.selectHtmlElements(doc, "tag.tr!0:1")
        assertEquals(2, tailRows.size)
        assertEquals("水浒传", LegadoRuleEvaluator.evalHtmlString(tailRows[0], "tag.a@text"))

        // Bracket slice (`[1:2]`)
        val sliced = LegadoRuleEvaluator.selectHtmlElements(doc, "tag.tr[1:2]")
        assertEquals(2, sliced.size)
        assertEquals("三国演义", LegadoRuleEvaluator.evalHtmlString(sliced[0], "tag.a@text"))

        // `&&` union concatenation
        val union = LegadoRuleEvaluator.selectHtmlElements(doc, "div.hot@a && div.list@a")
        assertEquals(2, union.size)

        // Inline mustache template on JSON node
        val jsonNode = JsonParser.parseString("""{"bookId":"42","title":"红楼梦"}""")
        val builtUrl = LegadoRuleEvaluator.evalJsonString(
            jsonNode,
            "https://books.example.org/book/{{$.bookId}}.html",
            baseUrl = "https://books.example.org"
        )
        assertEquals("https://books.example.org/book/42.html", builtUrl)
    }

    @Test
    fun sourceHttpClientAutoDetectsGb18030WhenMetaCharsetMissing() {
        val gbkText = "<html><body><h1>三国演义 第一回 宴桃园豪杰三结义</h1></body></html>"
        val gbkBytes = gbkText.toByteArray(Charset.forName("GB18030"))
        val detected = SourceHttpClient.resolveCharset(null, "text/html", gbkBytes)
        assertEquals("GB18030", detected.name())
        assertEquals(gbkText, String(gbkBytes, detected))
    }

    @Test
    fun sourceCookieStorePersistsLoginHeadersAbsorbsSetCookiesAndAddsReferer() {
        val config = """
            {
              "bookSourceName": "需登录站点",
              "bookSourceUrl": "https://member.example.org",
              "loginUrl": "/account/login",
              "loginUi": "[{\"name\":\"token\",\"type\":\"text\"}]"
            }
        """.trimIndent()
        val spec = SourceLoginInspector.extractLoginSpec(config, "https://member.example.org")
        assertTrue(spec.requiresLogin)
        assertEquals("https://member.example.org/account/login", spec.loginUrl)
        assertEquals(1, spec.loginUiFields.size)
        assertEquals("token", spec.loginUiFields[0].name)

        SourceCookieStore.saveLoginCredentials(
            sourceId = 99L,
            urlOrDomain = "https://member.example.org",
            cookieHeader = "sid=abc123; theme=dark",
            customHeaders = mapOf("Authorization" to "Bearer secret-token")
        )
        assertTrue(SourceCookieStore.hasSavedLogin(99L))

        SourceCookieStore.absorbSetCookies(
            sourceId = 99L,
            requestUrl = "https://member.example.org/search",
            setCookieHeaders = listOf("csrf=xyz789; Path=/; HttpOnly")
        )

        val headers = SourceCookieStore.buildRequestHeaders(
            sourceId = 99L,
            requestUrl = "https://member.example.org/book/1",
            baseUrl = "https://member.example.org"
        )
        assertEquals("Bearer secret-token", headers["Authorization"])
        assertEquals("https://member.example.org", headers["Referer"])
        val cookie = headers["Cookie"].orEmpty()
        assertTrue(cookie.contains("sid=abc123"))
        assertTrue(cookie.contains("csrf=xyz789"))

        SourceCookieStore.clearLogin(99L)
        assertFalse(SourceCookieStore.hasSavedLogin(99L))
    }
}
