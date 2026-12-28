package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoNovelSourceProviderTest {

    private fun source(key: String, baseUrl: String) = BookSourceEntity(
        id = 99L,
        name = "测试 go-novel-dl",
        type = SourceType.GO_NOVEL.name,
        baseUrl = baseUrl,
        configJson = """{"siteKey":"$key","source":"go-novel-dl"}"""
    )

    @Test
    fun `catalog exposes first batch as native go-novel sources`() {
        assertEquals(6, GoNovelSourceCatalog.entries.size)
        assertEquals(41, GoNovelSourceCatalog.UPSTREAM_TOTAL)
        assertEquals(6, GoNovelSourceCatalog.entries.map { it.key }.toSet().size)
        assertTrue(GoNovelSourceCatalog.entries.any { it.key == "biquge345" && it.baseUrl.contains("xbiquge345") })
        assertTrue(GoNovelSourceCatalog.entries.any { it.key == "linovel" && it.baseUrl.contains("linovel.net") })

        val seeded = GoNovelSourceCatalog.seededSources()
        assertEquals(6, seeded.size)
        assertTrue(seeded.all { it.type == SourceType.GO_NOVEL.name && it.enabled && !it.hasUnsupportedJs })
        assertTrue(seeded.all { it.configJson.contains("\"source\":\"go-novel-dl\"") })
    }

    @Test
    fun `biquge345 parses search TOC and chapter content`() {
        val provider = GoNovelSourceProvider()
        val src = source("biquge345", "https://www.xbiquge345.com")
        val base = "https://www.xbiquge345.com/s.php"
        val search = """
            <ul class="search">
              <li class="fen"><span class="name">书名</span></li>
              <li><span class="name"><a href="/book/822052/">三体：测试书</a></span>
                  <span class="jie"><a href="/chapter/822052/1.html">第179章 终章</a></span>
                  <span class="zuo"><a href="/author/a">艾斯莉</a></span></li>
            </ul>
        """.trimIndent()
        val found = provider.parseBiquge345Search(search, base, src)
        assertEquals(1, found.size)
        assertEquals("三体：测试书", found[0].title)
        assertEquals("艾斯莉", found[0].author)
        assertEquals("第179章 终章", found[0].lastChapter)
        assertEquals("https://www.xbiquge345.com/book/822052/", found[0].bookUrl)
        assertEquals(SourceType.GO_NOVEL, found[0].sourceType)

        val tocHtml = """
            <div class="right_border"><h1>三体：测试书</h1>
              <span class="x2">最新章节：<a href="/chapter/822052/999.html">第179章 终章</a></span>
            </div>
            <ul class="info">
              <li><a href="/chapter/822052/1.html">第1章 噪声</a></li>
              <li><a href="/chapter/822052/2.html">第2章 新世界</a></li>
              <li><a href="/chapter/999999/3.html">其它书章节</a></li>
            </ul>
        """.trimIndent()
        val toc = provider.parseBiquge345Toc(tocHtml, "https://www.xbiquge345.com/book/822052/")
        assertEquals(listOf("第1章 噪声", "第2章 新世界"), toc.map { it.title })
        assertEquals(0, toc[0].index)
        assertEquals("https://www.xbiquge345.com/chapter/822052/1.html", toc[0].url)

        val body = provider.parseBiquge345Content(
            """<div id="neirong"><h1>第1章 噪声</h1></div><div id="txt" class="txt">
               <p style="font-weight:bold">一秒记住【笔趣阁小说网】xbiquge345.com，更新快，无弹窗！</p><br>
               第一段正文。<br><br>第二段正文。<br>
               （本章未完，请点击下一页继续阅读）
            </div>""",
            "https://www.xbiquge345.com/chapter/822052/1.html"
        )
        assertEquals("第一段正文。\n第二段正文。", body)
    }

    @Test
    fun `biquge paged adapter parses search paged TOC and multi page content`() {
        val provider = GoNovelSourceProvider()
        val src = source("biquge5", "https://www.biquge5.com")
        val search = """
            <dl>
              <dt><a href="/book/88_88723/"><img src="/cover.jpg"></a></dt>
              <dd><h3><a href="/book/88_88723/">[玄幻]重生三千世</a></h3></dd>
              <dd class="book_other">作者：<span>大荒萝卜</span></dd>
              <dd class="book_other">最新章节：<a href="/book/88_88723/c2.html">第二章</a></dd>
            </dl>
        """.trimIndent()
        val found = provider.parseBiqugePagedSearch(search, "https://www.biquge5.com/search.php?q=x", src)
        assertEquals(1, found.size)
        assertEquals("重生三千世", found[0].title)
        assertEquals("大荒萝卜", found[0].author)
        assertEquals("第二章", found[0].lastChapter)

        val tocHtml = """
            <div class="book_list2"><dl><dd><a href="/book/88_88723/c1.html">第一章</a></dd>
              <dd><a href="/book/88_88723/c2.html">第二章</a></dd></dl></div>
        """.trimIndent()
        val toc = provider.parseBiqugePagedTocPage(tocHtml, "https://www.biquge5.com/book/88_88723/index_2.html")
        assertEquals(listOf("第一章", "第二章"), toc.map { it.title })
        assertEquals("https://www.biquge5.com/book/88_88723/c1.html", toc[0].url)

        val page1 = """
            <article>第一页第一段。<br>第一页第二段。<br>一秒记住本站 biquge5.com</article>
            <a href="/book/88_88723/c1_2.html">下一页</a>
        """.trimIndent()
        val page2 = """<article>第二页第一段。<br>（本章未完，请点击下一页继续阅读）</article>"""
        val body = provider.parseBiqugePagedContent(listOf(page1, page2))
        assertEquals("第一页第一段。\n第一页第二段。\n第二页第一段。", body)
    }

    @Test
    fun `aaatxt parses current mobile search TOC and chapter markup`() {
        val provider = GoNovelSourceProvider()
        val src = source("aaatxt", "http://www.aaatxt.com")
        val search = """
            <div class="sortlist"><div class="item mt10">
              <ul class="listtxt"><li class="bookname">书名</li></ul>
              <ul class="listtxt"><li class="bookname"><b><a href="http://www.aaatxt.com/shu/24935.html">三体</a></b></li></ul>
              <details>简介：作者：刘慈欣1.疯狂年代中国，1967年。示例简介。</details>
            </div></div>
        """.trimIndent()
        val found = provider.parseAaatxtSearch(search, "http://www.aaatxt.com/search.php", src)
        assertEquals(1, found.size)
        assertEquals("三体", found[0].title)
        assertEquals("刘慈欣", found[0].author)
        assertEquals("http://www.aaatxt.com/shu/24935.html", found[0].bookUrl)
        assertTrue(found[0].intro.contains("疯狂年代"))

        val tocHtml = """
            <div class="booklist"><ul>
              <li><a href="http://www.aaatxt.com/yuedu/24935_1.html">第<b>1</b>章</a></li>
              <li><a href="http://www.aaatxt.com/yuedu/24935_2.html">第<b>2</b>章</a></li>
            </ul></div>
        """.trimIndent()
        val toc = provider.parseAaatxtToc(tocHtml, "http://www.aaatxt.com/shu/24935.html")
        assertEquals(listOf("第1章", "第2章"), toc.map { it.title })

        val chapter = """
            <div class="read"><div id="content" class="mc"><p class="title">三体-第1章</p>
              <article>第一段。<br><br>第二段。<br>按键盘上方向键 加入书签</article>
            </div></div>
        """.trimIndent()
        val body = provider.parseAaatxtContent(chapter, "http://www.aaatxt.com/yuedu/24935_1.html")
        assertEquals("第一段。\n第二段。", body)
    }

    @Test
    fun `linovel parses current search volume catalog and reader article`() {
        val provider = GoNovelSourceProvider()
        val src = source("linovel", "https://www.linovel.net")
        val search = """
            <a href="/book/115867.html" class="search-book">
              <img src="/cover.jpg" class="book-cover">
              <div class="info"><div class="book-title">用三体的方式打开明日方舟</div>
                <div class="desc"><p><span class="author">叹惜流年 / 著</span></p>
                  <p class="intro">写着玩的</p></div>
              </div>
            </a>
        """.trimIndent()
        val found = provider.parseLinovelSearch(search, "https://www.linovel.net/search/?kw=x", src)
        assertEquals(1, found.size)
        assertEquals("用三体的方式打开明日方舟", found[0].title)
        assertEquals("叹惜流年", found[0].author)
        assertEquals("写着玩的", found[0].intro)

        val tocHtml = """
            <div class="book-recent"><ul class="chapter-list"><li><a href="/book/115867/2.html">最新章</a></li></ul></div>
            <div class="catalog-list"><div class="volume-wrp">
              <div class="volume"><h2 class="title">第一卷</h2></div>
              <ul class="chapter-list">
                <li><a href="/book/115867/1.html">序章</a></li>
                <li><a href="/book/115867/2.html">第一章</a></li>
              </ul>
            </div></div>
        """.trimIndent()
        val toc = provider.parseLinovelToc(tocHtml, "https://www.linovel.net/book/115867.html")
        assertEquals(listOf("序章", "第一章"), toc.map { it.title })

        val chapter = """<h1 class="title">序章</h1><article class="readerArticle"><p>第一段。</p><p>第二段。</p></article>"""
        val body = provider.parseLinovelContent(chapter, "https://www.linovel.net/book/115867/1.html")
        assertEquals("第一段。\n第二段。", body)
    }

    @Test
    fun `shuhaige parses search TOC and multi page content`() {
        val provider = GoNovelSourceProvider()
        val src = source("shuhaige", "https://www.shuhaige.net")
        val search = """
            <div id="sitembox"><dl>
              <dt><a href="/123/"><img src="/cover.jpg" alt="示例书"></a></dt>
              <dd><h3><a href="/123/">示例书</a></h3></dd>
              <dd class="book_other"><span>作者甲</span><a href="/123/2.html">第二章</a></dd>
            </dl></div>
        """.trimIndent()
        val found = provider.parseShuhaigeSearch(search, "https://www.shuhaige.net/search.html", src)
        assertEquals(1, found.size)
        assertEquals("示例书", found[0].title)
        assertEquals("作者甲", found[0].author)
        assertEquals("第二章", found[0].lastChapter)
        assertEquals("https://www.shuhaige.net/123/", found[0].bookUrl)

        val tocHtml = """
            <div id="list"><dl>
              <dt>正文</dt><dd><a href="/123/1.html">第一章</a></dd>
              <dd><a href="/123/2.html">第二章</a></dd>
              <dd><a href="/456/1.html">其它书</a></dd>
            </dl></div>
        """.trimIndent()
        val toc = provider.parseShuhaigeToc(tocHtml, "https://www.shuhaige.net/123/")
        assertEquals(listOf("第一章", "第二章"), toc.map { it.title })

        val pages = listOf(
            """<div id="content"><p>第一段。</p><p>第二段。<br>书海阁小说网(shuhaige.net)</p></div>""",
            """<div id="content"><p>第三段。（本章完）</p></div>"""
        )
        val body = provider.parseShuhaigeContent(pages)
        assertEquals("第一段。\n第二段。\n第三段。", body)
        assertFalse(body.contains("shuhaige.net"))
    }
}
