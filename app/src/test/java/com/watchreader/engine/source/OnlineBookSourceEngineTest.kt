package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineBookSourceEngineTest {

    @Test
    fun `LegadoRuleEvaluator parses HTML shorthand, fallback, and regex cleanup`() {
        val html = """
            <div class="result-list">
              <div class="item">
                <h3><a href="/book/101.html">三体（全集）</a></h3>
                <span class="author">作者：刘慈欣</span>
              </div>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://example.com")
        val items = LegadoRuleEvaluator.selectHtmlElements(doc, "class.item")
        assertEquals(1, items.size)

        val title = LegadoRuleEvaluator.evalHtmlString(items[0], "tag.h3.0@tag.a.0@text##（全集）##")
        val author = LegadoRuleEvaluator.evalHtmlString(items[0], "class.missing@text || class.author@text##作者：##")
        val href = LegadoRuleEvaluator.evalHtmlString(items[0], "tag.a.0@href")

        assertEquals("三体", title)
        assertEquals("刘慈欣", author)
        assertEquals("https://example.com/book/101.html", LegadoRuleEvaluator.resolveUrl("https://example.com/s", href))
    }

    @Test
    fun `LegadoRuleEvaluator parses JSONPath lists and detects unsupported JS`() {
        val json = """
            {
              "data": {
                "books": [
                  {"title": "凡人修仙传", "author": "忘语", "url": "/b/1"},
                  {"title": "雪中悍刀行", "author": "烽火戏诸侯", "url": "/b/2"}
                ]
              }
            }
        """.trimIndent()
        val root = LegadoRuleEvaluator.tryParseJson(json)!!
        val list = LegadoRuleEvaluator.selectJsonList(root, "$.data.books[*]")
        assertEquals(2, list.size)
        assertEquals("凡人修仙传", LegadoRuleEvaluator.evalJsonString(list[0], "$.title"))
        assertEquals("忘语", LegadoRuleEvaluator.evalJsonString(list[0], "$.author"))

        assertTrue(LegadoRuleEvaluator.containsJsScript("""{"searchUrl":"@js:return 'a'"}"""))
        assertFalse(LegadoRuleEvaluator.containsUnsupportedJs("""{"searchUrl":"@js:return 'a'"}"""))
        assertTrue(LegadoRuleEvaluator.containsUnsupportedJs("""{"searchUrl":"/?q={{key}},{'webView': true}"}"""))
        assertFalse(LegadoRuleEvaluator.containsJsScript("""{"searchUrl":"https://a.com/?q={{key}}"}"""))
    }

    @Test
    fun `OpdsProvider parses Atom feed and filters by title and author`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Pride and Prejudice</title>
                <author><name>Jane Austen</name></author>
                <summary>Classic novel</summary>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/ebooks/1342.epub"/>
              </entry>
              <entry>
                <title>Moby Dick</title>
                <author><name>Herman Melville</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/ebooks/2701.epub"/>
              </entry>
            </feed>
        """.trimIndent()

        val source = BookSourceEntity(
            id = 1L,
            name = "Test OPDS",
            type = SourceType.OPDS.name,
            baseUrl = "https://catalog.example.org/opds",
            configJson = "{}"
        )
        val provider = OpdsProvider()

        val byAuthor = provider.parseOpdsFeedEntries(
            xml, "https://catalog.example.org/opds", source, "Jane Austen", SearchFilterMode.AUTHOR
        )
        assertEquals(1, byAuthor.size)
        assertEquals("Pride and Prejudice", byAuthor[0].title)
        assertEquals("EPUB", byAuthor[0].downloadFormat)
        assertEquals("https://catalog.example.org/ebooks/1342.epub", byAuthor[0].downloadUrl)

        val byPartialAuthor = provider.parseOpdsFeedEntries(
            xml, "https://catalog.example.org/opds", source, "Austen", SearchFilterMode.AUTHOR
        )
        assertEquals(0, byPartialAuthor.size)

        val byTitle = provider.parseOpdsFeedEntries(
            xml, "https://catalog.example.org/opds", source, "Moby", SearchFilterMode.TITLE
        )
        assertEquals(1, byTitle.size)
        assertEquals("Herman Melville", byTitle[0].author)
    }

    @Test
    fun `OpdsProvider parses Gutenberg two-level subsection entries and extracts acquisition EPUB`() {
        val searchXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Authors</title>
                <content type="text">148 author names match your search.</content>
                <link type="application/atom+xml;profile=opds-catalog" rel="subsection" href="/ebooks/authors/search.opds/?query=alice"/>
              </entry>
              <entry>
                <title>Alice's Adventures in Wonderland</title>
                <content type="text">Lewis Carroll</content>
                <link type="application/atom+xml;profile=opds-catalog" rel="subsection" href="/ebooks/11.opds"/>
              </entry>
              <entry>
                <title>三國志演義 (Chinese)</title>
                <content type="text">Guanzhong Luo</content>
                <link type="application/atom+xml;profile=opds-catalog" rel="subsection" href="/ebooks/23950.opds"/>
              </entry>
            </feed>
        """.trimIndent()

        val source = BookSourceEntity(
            id = 10L,
            name = "Project Gutenberg",
            type = SourceType.OPDS.name,
            baseUrl = "https://www.gutenberg.org/ebooks/search.opds/",
            configJson = "{}"
        )
        val provider = OpdsProvider()
        val results = provider.parseOpdsFeedEntries(
            xml = searchXml,
            baseUrl = "https://www.gutenberg.org/ebooks/search.opds/?query=alice",
            source = source,
            keyword = "alice",
            filterMode = SearchFilterMode.ALL,
            serverFiltered = true
        )
        assertEquals(2, results.size)
        assertEquals("Alice's Adventures in Wonderland", results[0].title)
        assertEquals("Lewis Carroll", results[0].author)
        assertEquals("https://www.gutenberg.org/ebooks/11.opds", results[0].opdsEntryUrl)
        assertTrue(results[0].isDirectDownload)

        val subEntryXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Alice's Adventures in Wonderland</title>
                <link type="application/epub+zip" rel="http://opds-spec.org/acquisition" href="https://www.gutenberg.org/ebooks/11.epub3.images"/>
                <link type="application/epub+zip" rel="http://opds-spec.org/acquisition" href="https://www.gutenberg.org/ebooks/11.epub.noimages"/>
              </entry>
            </feed>
        """.trimIndent()
        val resolved = provider.extractBestAcquisitionLink(subEntryXml, "https://www.gutenberg.org/ebooks/11.opds")
        assertEquals("https://www.gutenberg.org/ebooks/11.epub.noimages" to "EPUB", resolved)
    }

    @Test
    fun `WikisourceProvider parses search results, subpage TOC, and cleans HTML`() {
        val searchJson = """
            {
              "query": {
                "search": [
                  {"title": "三國演義", "snippet": "三國演義 作者：羅貫中 明朝"},
                  {"title": "三國演義/第001回", "snippet": "宴桃園豪傑三結義"}
                ]
              }
            }
        """.trimIndent()
        val source = BookSourceEntity(
            id = 20L,
            name = "中文维基文库",
            type = SourceType.WIKISOURCE.name,
            baseUrl = WikisourceProvider.DEFAULT_API_URL,
            configJson = "{}"
        )
        val provider = WikisourceProvider()
        val found = provider.parseSearchJson(searchJson, source, "三国演义", SearchFilterMode.ALL)
        assertEquals(1, found.size)
        assertEquals("三國演義", found[0].title)
        assertEquals("羅貫中", found[0].author)

        val tocJson = """
            {
              "query": {
                "allpages": [
                  {"title": "三國演義/第10回"},
                  {"title": "三國演義/第2回"},
                  {"title": "三國演義/第1回"}
                ]
              }
            }
        """.trimIndent()
        val toc = provider.parseSubpagesToc(tocJson, "三國演義")
        assertEquals(listOf("第1回", "第2回", "第10回"), toc.map { it.title })

        val html = """
            <table class="ws-header"><tr><td>目录 上一回</td></tr></table>
            <p>话说天下大势，分久必合，合久必分。</p>
            <p>周末七国分争，并入于秦。</p>
        """.trimIndent()
        val cleaned = provider.cleanWikisourceHtml(html)
        assertTrue(cleaned.contains("话说天下大势"))
        assertFalse(cleaned.contains("上一回"))
    }

    @Test
    fun `ArchiveOrgProvider parses search docs and selects EPUB download file`() {
        val json = """
            {
              "response": {
                "docs": [
                  {
                    "identifier": "red-chamber-v-3.13",
                    "title": "《红楼梦》脂评汇校本",
                    "creator": "曹雪芹",
                    "format": ["EPUB", "Metadata"]
                  }
                ]
              }
            }
        """.trimIndent()
        val source = BookSourceEntity(
            id = 21L,
            name = "Internet Archive",
            type = SourceType.ARCHIVE_ORG.name,
            baseUrl = ArchiveOrgProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val provider = ArchiveOrgProvider()
        val found = provider.parseSearchJson(json, source)
        assertEquals(1, found.size)
        assertEquals("《红楼梦》脂评汇校本", found[0].title)
        assertEquals("曹雪芹", found[0].author)
        assertTrue(found[0].isDirectDownload)

        val filesJson = """
            {"result":[
              {"name":"meta.xml"},
              {"name":"红楼梦.epub"},
              {"name":"红楼梦.txt"}
            ]}
        """.trimIndent()
        val best = provider.extractBestFileUrl("red-chamber-v-3.13", filesJson)
        assertEquals("EPUB", best?.second)
        assertTrue(best?.first?.startsWith("https://archive.org/download/red-chamber-v-3.13/") == true)
    }

    @Test
    fun `Zdic Guji Legado rules parse real search card and chapter list`() {
        val searchHtml = """
            <div class="search-result-item">
              <div class="article-details">
                <div class="result-section"><a href="/shibu/109/">三国志</a> · <a href="/shibu/">史部</a></div>
                <div class="result-author">陈寿</div>
              </div>
            </div>
        """.trimIndent()
        val doc = Jsoup.parse(searchHtml, "https://gj.zdic.net/e/search/index.php")
        val items = LegadoRuleEvaluator.selectHtmlElements(doc, "class.search-result-item")
        assertEquals(1, items.size)
        assertEquals("三国志", LegadoRuleEvaluator.evalHtmlString(items[0], "class.result-section@tag.a.0@text"))
        assertEquals("陈寿", LegadoRuleEvaluator.evalHtmlString(items[0], "class.result-author@text"))
        assertEquals("/shibu/109/", LegadoRuleEvaluator.evalHtmlString(items[0], "class.result-section@tag.a.0@href"))
    }

    @Test
    fun `OpenLibraryProvider parses public ebooks and prefers Gutenberg IA identifier`() {
        val json = """
            {
              "docs": [
                {
                  "key": "/works/OL1W",
                  "title": "Alice's Adventures in Wonderland",
                  "author_name": ["Lewis Carroll"],
                  "ebook_access": "public",
                  "public_scan_b": true,
                  "ia": ["isbn_9781533043528", "alicesadventures00011gut"]
                },
                {
                  "key": "/works/OL2W",
                  "title": "No Ebook Book",
                  "author_name": ["Someone"],
                  "ebook_access": "no_ebook",
                  "public_scan_b": false
                }
              ]
            }
        """.trimIndent()
        val source = BookSourceEntity(
            id = 22L,
            name = "Open Library",
            type = SourceType.OPEN_LIBRARY.name,
            baseUrl = OpenLibraryProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val provider = OpenLibraryProvider()
        val found = provider.parseSearchJson(json, source)
        assertEquals(1, found.size)
        assertEquals("Alice's Adventures in Wonderland", found[0].title)
        assertEquals("Lewis Carroll", found[0].author)
        assertEquals("archive://alicesadventures00011gut", found[0].opdsEntryUrl)
        assertTrue(found[0].isDirectDownload)
    }

    @Test
    fun `LegadoWebServiceProvider parses bookshelf, chapter list, and chapter content`() {
        val shelfJson = """
            {
              "isSuccess": true,
              "data": [
                {
                  "name": "哈利·波特与魔法石",
                  "author": "J.K.罗琳",
                  "bookUrl": "local://hp1",
                  "intro": "霍格沃茨魔法学校",
                  "latestChapterTitle": "第17章 双面人"
                },
                {
                  "name": "三体",
                  "author": "刘慈欣",
                  "bookUrl": "local://3body",
                  "intro": "红岸基地与三体文明"
                }
              ]
            }
        """.trimIndent()
        val source = BookSourceEntity(
            id = 30L,
            name = "手机 Legado 书架",
            type = SourceType.LEGADO_WEB.name,
            baseUrl = "http://192.168.1.100:1122",
            configJson = """{"serverUrl":"http://192.168.1.100:1122","accessToken":"abc"}"""
        )
        val provider = LegadoWebServiceProvider()

        val allBooks = provider.parseBookshelfResponse(shelfJson, source, "*", SearchFilterMode.ALL)
        assertEquals(2, allBooks.size)

        val hpOnly = provider.parseBookshelfResponse(shelfJson, source, "哈利", SearchFilterMode.TITLE)
        assertEquals(1, hpOnly.size)
        assertEquals("哈利·波特与魔法石", hpOnly[0].title)

        val tocJson = """{"isSuccess":true,"data":[{"index":0,"title":"第一章 大难不死的男孩"},{"index":1,"title":"第二章 悄悄消失的玻璃"}]}"""
        val chapters = provider.parseChapterListResponse(tocJson, "local://hp1")
        assertEquals(2, chapters.size)
        assertEquals("第一章 大难不死的男孩", chapters[0].title)
        assertEquals("local://hp1" to 1, provider.decodeChapterRef(chapters[1].url))

        val contentJson = """{"isSuccess":true,"data":"女贞路四号的德思礼夫妇总是得意地说他们是非常规矩的人家。\n\n拜托，谢谢你了。"}"""
        val body = provider.parseBookContentResponse(contentJson)
        assertTrue(body.contains("女贞路四号"))
    }

    @Test
    fun `SyosetuProvider parses official public Novel API array`() {
        val json = """
            [
              {"allcount": 1},
              {
                "title": "異世界転生記",
                "ncode": "N1234AB",
                "writer": "テスト作者",
                "story": "魔法の世界での冒険",
                "general_all_no": 42
              }
            ]
        """.trimIndent()
        val source = BookSourceEntity(
            id = 31L,
            name = "Syosetu",
            type = SourceType.SYOSETU.name,
            baseUrl = SyosetuProvider.DEFAULT_API_URL,
            configJson = "{}"
        )
        val found = SyosetuProvider().parseSearchJson(json, source)
        assertEquals(1, found.size)
        assertEquals("異世界転生記", found[0].title)
        assertEquals("https://ncode.syosetu.com/n1234ab/", found[0].bookUrl)
    }

    @Test
    fun `ZonghengFreeProvider parses search JSON and stops TOC strictly at first VIP chapter`() {
        val searchJson = """
            {
              "code": 0,
              "data": {
                "datas": {
                  "list": [
                    {
                      "bookId": 672340,
                      "name": "<font color=\"RED\">剑来</font>",
                      "authorName": "烽火戏诸侯",
                      "catePName": "武侠仙侠",
                      "description": "大千世界，无奇不有。"
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val source = BookSourceEntity(
            id = 40L,
            name = "纵横中文网（免费公众章）",
            type = SourceType.ZONGHENG_FREE.name,
            baseUrl = ZonghengFreeProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val provider = ZonghengFreeProvider()
        val found = provider.parseSearchJson(searchJson, source, "剑来", SearchFilterMode.ALL)
        assertEquals(1, found.size)
        assertEquals("剑来", found[0].title)
        assertEquals("烽火戏诸侯", found[0].author)

        val tocHtml = """
            <ul>
              <li class=" col-4"><a href="https://book.zongheng.com/chapter/672340/1.html">第一章 惊蛰</a></li>
              <li class=" col-4"><a href="https://book.zongheng.com/chapter/672340/2.html">第二章 开门</a></li>
              <li class="vip col-4"><a href="https://book.zongheng.com/chapter/672340/3.html">第三章 VIP收费</a></li>
              <li class=" col-4"><a href="https://book.zongheng.com/chapter/672340/4.html">第四章 后续</a></li>
            </ul>
        """.trimIndent()
        val freeChapters = provider.parseFreeTocHtml(tocHtml, "https://book.zongheng.com/showchapter/672340.html")
        assertEquals(2, freeChapters.size)
        assertEquals("第二章 开门", freeChapters.last().title)
    }

    @Test
    fun `SfacgFreeProvider parses search HTML and stops TOC strictly at first VIP link`() {
        val searchHtml = """
            <ul>
              <li><strong class="F14PX"><a href="https://book.sfacg.com/Novel/95259" class="orange_link2">我才不是魔法少女</a></strong><br/>
              综合信息： 吃土的书语/2020/3/16 17:30:02<br/>魔法少女故事简介</li>
            </ul>
        """.trimIndent()
        val source = BookSourceEntity(
            id = 41L,
            name = "SF轻小说（免费公众章）",
            type = SourceType.SFACG_FREE.name,
            baseUrl = SfacgFreeProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val provider = SfacgFreeProvider()
        val found = provider.parseSearchHtml(searchHtml, "https://s.sfacg.com/", source, "魔法", SearchFilterMode.ALL)
        assertEquals(1, found.size)
        assertEquals("我才不是魔法少女", found[0].title)
        assertEquals("吃土的书语", found[0].author)

        val tocHtml = """
            <div class="catalog-list">
              <a href="/Novel/95259/164583/1405787/" title="第一章 免费正文">第一章 免费正文</a>
              <a href="/Novel/95259/164583/1405788/" title="第二章 免费正文">第二章 免费正文</a>
              <a href="/vip/c/999999/" title="第三章 VIP付费">第三章 VIP付费</a>
              <a href="/Novel/95259/164583/1405790/" title="第四章">第四章</a>
            </div>
        """.trimIndent()
        val freeChapters = provider.parseFreeTocHtml(tocHtml, "https://book.sfacg.com/Novel/95259/MainIndex/")
        assertEquals(2, freeChapters.size)
        assertEquals("第二章 免费正文", freeChapters.last().title)
    }

    @Test
    fun `WebDavProvider parses PROPFIND XML and splits title and author`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/books/</D:href>
              </D:response>
              <D:response>
                <D:href>/dav/books/%E3%80%8A%E4%B8%89%E4%BD%93%E3%80%8B%E5%88%98%E6%85%88%E6%AC%A3.epub</D:href>
              </D:response>
              <D:response>
                <D:href>/dav/books/cover.jpg</D:href>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val source = BookSourceEntity(
            id = 2L,
            name = "My WebDAV",
            type = SourceType.WEBDAV.name,
            baseUrl = "https://dav.example.com/dav/books/",
            configJson = "{}"
        )
        val provider = WebDavProvider()
        val found = provider.parsePropfindResults(
            xml, "https://dav.example.com/dav/books/", source, "刘慈欣", SearchFilterMode.AUTHOR
        )
        assertEquals(1, found.size)
        assertEquals("三体", found[0].title)
        assertEquals("刘慈欣", found[0].author)
        assertEquals("EPUB", found[0].downloadFormat)
    }
}
