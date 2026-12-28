package com.watchreader.engine.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebBookExtractorTest {

    @Test
    fun `analyzeHtml extracts clean article text, summary, and inline chapters`() {
        val html = """
            <html>
              <head><title>测试小说 - 公开阅读网</title></head>
              <body>
                <header><nav><a href="/">首页</a><a href="/login">登录</a></nav></header>
                <article class="post-content">
                  <h1>山海游记</h1>
                  <p>第1章 初入昆仑</p>
                  <p>清晨的薄雾笼罩着山谷，少年背着竹篓走上石阶，远处隐约传来钟声。这是一段足够长的测试正文段落，用来验证正文提取评分逻辑。</p>
                  <p>第2章 渡河奇遇</p>
                  <p>河面宽阔而平静，船夫撑起长篙，将小舟推入碧波之中，两岸青山连绵不绝。</p>
                </article>
                <footer>版权声明 免责条款</footer>
              </body>
            </html>
        """.trimIndent()

        val analysis = WebBookExtractor.analyzeHtml(html, "https://example.org/book/1")
        assertFalse(analysis.isAccessBlocked)
        assertEquals("山海游记", analysis.title)
        assertEquals(2, analysis.inlineChapterCount)
        assertTrue(analysis.singlePageText.contains("清晨的薄雾笼罩着山谷"))
        assertFalse(analysis.singlePageText.contains("免责条款"))
        assertTrue(analysis.summary.isNotBlank())

        val tmpDir = java.nio.file.Files.createTempDirectory("web_extract_test").toFile()
        try {
            val txt = WebBookExtractor.saveSinglePageAsTxt(analysis, tmpDir)
            assertTrue(txt.exists())
            val content = txt.readText()
            assertTrue(content.contains("《山海游记》"))
            assertTrue(content.contains("内容摘要："))
            assertTrue(content.contains("第1章 初入昆仑"))
            assertTrue(content.contains("第2章 渡河奇遇"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `analyzeHtml detects directory chapter links by regex and container clustering`() {
        val html = """
            <html>
              <head><title>三国志目录 - 汉典古籍</title></head>
              <body>
                <div class="article-bookdata">
                  <ul>
                    <li><a href="/shibu/109/6032.html">吴书 孙破虏讨逆传</a></li>
                    <li><a href="/shibu/109/6034.html">吴书 三嗣主传</a></li>
                    <li><a href="/shibu/109/6036.html">吴书 妃嫔传</a></li>
                    <li><a href="/shibu/109/6038.html">吴书 张顾诸葛步传</a></li>
                    <li><a href="/shibu/109/6040.html">吴书 周瑜鲁肃吕蒙传</a></li>
                  </ul>
                </div>
              </body>
            </html>
        """.trimIndent()

        val analysis = WebBookExtractor.analyzeHtml(html, "https://gj.zdic.net/shibu/109/")
        assertEquals(5, analysis.detectedChapters.size)
        assertEquals("https://gj.zdic.net/shibu/109/6032.html", analysis.detectedChapters[0].url)
        assertEquals("吴书 孙破虏讨逆传", analysis.detectedChapters[0].title)
    }

    @Test
    fun `analyzeHtml flags human verification challenge pages instead of bypassing`() {
        val html = """
            <html>
              <head><title>Just a moment...</title></head>
              <body><div>Checking your browser before accessing. Verify you are human.</div></body>
            </html>
        """.trimIndent()
        val analysis = WebBookExtractor.analyzeHtml(html, "https://blocked.example.com/")
        assertTrue(analysis.isAccessBlocked)
    }

    @Test
    fun `normalizeInputUrl turns keywords into Bing search and preserves URLs`() {
        assertEquals("https://gj.zdic.net", WebBookExtractor.normalizeInputUrl("gj.zdic.net"))
        assertEquals("http://192.168.1.2:8080/a", WebBookExtractor.normalizeInputUrl("http://192.168.1.2:8080/a"))
        assertTrue(WebBookExtractor.normalizeInputUrl("三国演义 全文").startsWith("https://cn.bing.com/search?q="))
    }
}
