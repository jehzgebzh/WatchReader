package com.watchreader.engine.source

import com.watchreader.data.db.BookSourceEntity
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end and per-provider verification that SearchFilterMode.AUTHOR enforces strict exact
 * author matching across every book source search path without leaking lookalike, substring,
 * filename-matched, title-matched, or intro-matched works by other authors.
 */
class AuthorExactSearchSourcePathsTest {

    private class MockBookSourcesServer : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            return when {
                uri.startsWith("/legado-json/search") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    """
                    {
                      "data": [
                        {"title": "射雕英雄传", "author": "金庸", "url": "/b/1", "intro": "经典武侠"},
                        {"title": "神雕侠侣", "author": "作者：金庸 著", "url": "/b/2", "intro": "经典武侠"},
                        {"title": "天龙八部（合校）", "author": "金庸 / 倪匡", "url": "/b/3", "intro": "经典武侠"},
                        {"title": "九阴九阳", "author": "金庸新", "url": "/b/4", "intro": "伪托作品"},
                        {"title": "武侠新编", "author": "小金庸", "url": "/b/5", "intro": "其他作者"},
                        {"title": "多情剑客无情剑", "author": "古龙", "url": "/b/6", "intro": "致敬金庸"},
                        {"title": "金庸全集导读", "author": "", "url": "/b/7", "intro": "评论集"}
                      ]
                    }
                    """.trimIndent()
                )

                uri.startsWith("/legado-html/search") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    """
                    <html><body>
                      <div class="book"><a class="name" href="/h/1">笑傲江湖</a><span class="author">金庸</span></div>
                      <div class="book"><a class="name" href="/h/2">笑傲后传</a><span class="author">金庸新</span></div>
                      <div class="book"><a class="name" href="/h/3">金庸人物志</a><span class="author">新派金庸</span></div>
                    </body></html>
                    """.trimIndent()
                )

                uri.startsWith("/legado-redirect/search") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    """
                    <html><body>
                      <h1 class="detail-title">金庸武侠续集</h1>
                      <div class="detail-author">金庸新</div>
                    </body></html>
                    """.trimIndent()
                )

                uri.startsWith("/opds/search") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/atom+xml; charset=utf-8",
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <feed xmlns="http://www.w3.org/2005/Atom">
                      <entry>
                        <title>倚天屠龙记</title>
                        <author><name>金庸</name></author>
                        <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/opds/yitian.epub"/>
                      </entry>
                      <entry>
                        <title>大侠风清扬</title>
                        <author><name>金庸新</name></author>
                        <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/opds/fake.epub"/>
                      </entry>
                      <entry>
                        <title>金庸传</title>
                        <author><name>金庸传记编者</name></author>
                        <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/opds/bio.epub"/>
                      </entry>
                    </feed>
                    """.trimIndent()
                )

                uri.startsWith("/legado-web/getBookshelf") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    """
                    {
                      "isSuccess": true,
                      "data": [
                        {"name": "鹿鼎记", "author": "金庸", "bookUrl": "https://shelf.test/1", "intro": "封笔之作"},
                        {"name": "昆仑", "author": "凤歌", "bookUrl": "https://shelf.test/2", "intro": "后金庸时代新武侠代表作"},
                        {"name": "雪山飞狐续", "author": "金庸新", "bookUrl": "https://shelf.test/3", "intro": "续写作品"}
                      ]
                    }
                    """.trimIndent()
                )

                uri.startsWith("/website/search") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    """
                    <html>
                      <head><title>金庸新全集下载站</title></head>
                      <body>
                        <a href="/files/jinyongxin.txt">金庸新全集.txt</a>
                        <a href="/books/pingzhuan">金庸武侠评传</a>
                      </body>
                    </html>
                    """.trimIndent()
                )

                uri.startsWith("/wikisource") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    """
                    {"query":{"search":[
                      {"title":"书剑恩仇录","snippet":"作者：金庸，武侠长篇小说"},
                      {"title":"武侠大系","snippet":"作者：金庸新，武侠小说"},
                      {"title":"金庸小说论","snippet":"作者：严家炎，评述金庸武侠"}
                    ]}}
                    """.trimIndent()
                )

                uri.startsWith("/syosetu") -> newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    """
                    [
                      {"allcount":2},
                      {"title":"连城诀（日译校本）","ncode":"n1111aa","writer":"金庸","story":"武侠","general_all_no":12},
                      {"title":"伪作连城","ncode":"n2222bb","writer":"金庸新","story":"武侠","general_all_no":8}
                    ]
                    """.trimIndent()
                )

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
            }
        }
    }

    @Test
    fun onlineSearchEngineEnforcesExactAuthorAcrossLiveSourcesWithoutLeakingOtherAuthors() = runBlocking {
        val server = MockBookSourcesServer()
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try {
            val base = "http://127.0.0.1:${server.listeningPort}"

            val sources = listOf(
                BookSourceEntity(
                    id = 101L,
                    name = "LegadoJSON源",
                    type = SourceType.LEGADO.name,
                    baseUrl = base,
                    configJson = """
                        {
                          "bookSourceUrl": "$base",
                          "searchUrl": "$base/legado-json/search?q={{key}}",
                          "ruleSearch": {
                            "bookList": "${'$'}.data",
                            "name": "${'$'}.title",
                            "author": "${'$'}.author",
                            "bookUrl": "${'$'}.url",
                            "intro": "${'$'}.intro"
                          }
                        }
                    """.trimIndent()
                ),
                BookSourceEntity(
                    id = 102L,
                    name = "LegadoHTML源",
                    type = SourceType.LEGADO.name,
                    baseUrl = base,
                    configJson = """
                        {
                          "bookSourceUrl": "$base",
                          "searchUrl": "$base/legado-html/search?q={{key}}",
                          "ruleSearch": {
                            "bookList": "div.book",
                            "name": "a.name@text",
                            "author": "span.author@text",
                            "bookUrl": "a.name@href"
                          }
                        }
                    """.trimIndent()
                ),
                BookSourceEntity(
                    id = 103L,
                    name = "Legado详情跳转源",
                    type = SourceType.LEGADO.name,
                    baseUrl = base,
                    configJson = """
                        {
                          "bookSourceUrl": "$base",
                          "searchUrl": "$base/legado-redirect/search?q={{key}}",
                          "ruleSearch": {
                            "bookList": "div.nonexistent",
                            "name": "a@text",
                            "author": "span@text",
                            "bookUrl": "a@href"
                          },
                          "ruleBookInfo": {
                            "name": "h1.detail-title@text",
                            "author": "div.detail-author@text"
                          }
                        }
                    """.trimIndent()
                ),
                BookSourceEntity(
                    id = 104L,
                    name = "OPDS源",
                    type = SourceType.OPDS.name,
                    baseUrl = "$base/opds",
                    configJson = """{"catalogUrl":"$base/opds","searchUrlTemplate":"$base/opds/search?q={searchTerms}"}"""
                ),
                BookSourceEntity(
                    id = 105L,
                    name = "LegadoWeb书架",
                    type = SourceType.LEGADO_WEB.name,
                    baseUrl = "$base/legado-web",
                    configJson = """{"serverUrl":"$base/legado-web"}"""
                ),
                BookSourceEntity(
                    id = 106L,
                    name = "金庸",
                    type = SourceType.CUSTOM_WEBSITE.name,
                    baseUrl = "$base/website/search",
                    configJson = """{"siteUrl":"$base/website/search","searchUrlTemplate":"$base/website/search?q={{key}}"}"""
                ),
                BookSourceEntity(
                    id = 107L,
                    name = "维基文库",
                    type = SourceType.WIKISOURCE.name,
                    baseUrl = "$base/wikisource",
                    configJson = "{}"
                ),
                BookSourceEntity(
                    id = 108L,
                    name = "Syosetu",
                    type = SourceType.SYOSETU.name,
                    baseUrl = "$base/syosetu",
                    configJson = "{}"
                )
            )

            val engine = OnlineSearchEngine()
            val results = engine.searchAllBlocking(
                sources = sources,
                keyword = "金庸",
                filterMode = SearchFilterMode.AUTHOR
            )

            val returnedTitles = results.map { it.title }.toSet()
            assertEquals(
                setOf(
                    "射雕英雄传",
                    "神雕侠侣",
                    "天龙八部（合校）",
                    "笑傲江湖",
                    "倚天屠龙记",
                    "鹿鼎记",
                    "书剑恩仇录",
                    "连城诀（日译校本）"
                ),
                returnedTitles
            )
            assertTrue(
                "Every result must satisfy strict exact author matching",
                results.all { SearchResultFilter.matchesAuthorExact(it.author, "金庸") }
            )
            assertTrue(
                "Every result in AUTHOR mode must be tagged as exact author match",
                results.all { it.matchTag == "作者精确命中" }
            )
            val forbiddenTitles = setOf(
                "九阴九阳", "武侠新编", "多情剑客无情剑", "金庸全集导读",
                "笑傲后传", "金庸人物志", "金庸武侠续集", "大侠风清扬",
                "金庸传", "昆仑", "雪山飞狐续", "金庸新全集", "金庸武侠评传",
                "金庸新全集下载站", "武侠大系", "金庸小说论", "伪作连城"
            )
            assertTrue(returnedTitles.intersect(forbiddenTitles).isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun allDirectProviderParsersRejectOtherAuthorsInAuthorMode() {
        // 1. WebDavProvider: filename contains "金庸" for lookalike & commentary works
        val webDavSource = BookSourceEntity(
            id = 201L,
            name = "WebDAV",
            type = SourceType.WEBDAV.name,
            baseUrl = "https://dav.test/books/",
            configJson = "{}"
        )
        val webDavXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/books/%E5%B0%84%E9%9B%95%E8%8B%B1%E9%9B%84%E4%BC%A0%20-%20%E9%87%91%E5%BA%B8.epub</d:href></d:response>
              <d:response><d:href>/books/%E4%B9%9D%E9%98%B4%E4%B9%9D%E9%98%B3%20-%20%E9%87%91%E5%BA%B8%E6%96%B0.epub</d:href></d:response>
              <d:response><d:href>/books/%E9%87%91%E5%BA%B8%E6%AD%A6%E4%BE%A0%E8%AF%84%E4%BC%A0%20-%20%E5%AD%94%E5%BA%86%E4%B8%9C.txt</d:href></d:response>
            </d:multistatus>
        """.trimIndent()
        val davResults = WebDavProvider().parsePropfindResults(
            webDavXml, "https://dav.test/books/", webDavSource, "金庸", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("射雕英雄传"), davResults.map { it.title })

        // 2. LegadoWebServiceProvider: intro mentions author name, plus lookalike author
        val legadoWebSource = BookSourceEntity(
            id = 202L,
            name = "LegadoWeb",
            type = SourceType.LEGADO_WEB.name,
            baseUrl = "http://127.0.0.1:1122",
            configJson = "{}"
        )
        val legadoWebJson = """
            {"data":[
              {"name":"碧血剑","author":"金庸","bookUrl":"u1","intro":"经典"},
              {"name":"沧海","author":"凤歌","bookUrl":"u2","intro":"深受金庸影响"},
              {"name":"大唐双龙续","author":"金庸新","bookUrl":"u3","intro":"续集"}
            ]}
        """.trimIndent()
        val legadoWebResults = LegadoWebServiceProvider().parseBookshelfResponse(
            legadoWebJson, legadoWebSource, "金庸", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("碧血剑"), legadoWebResults.map { it.title })

        // 3. GenericWebsiteProvider: source named after author + page title containing author
        val siteSource = BookSourceEntity(
            id = 203L,
            name = "金庸",
            type = SourceType.CUSTOM_WEBSITE.name,
            baseUrl = "https://site.test/",
            configJson = "{}"
        )
        val siteHtml = """
            <html><head><title>金庸新全集</title></head>
            <body><a href="/a.txt">金庸新全集.txt</a><a href="/b">金庸小说点评</a></body></html>
        """.trimIndent()
        val siteResults = GenericWebsiteProvider().parseWebsiteLinks(
            siteSource, siteHtml, "https://site.test/", "金庸", SearchFilterMode.AUTHOR, serverSearched = true
        )
        assertTrue(siteResults.isEmpty())

        // 4. WikisourceProvider: exact "[明]罗贯中" accepted, "罗贯中评" & snippet-only rejected
        val wikiSource = BookSourceEntity(
            id = 204L,
            name = "维基文库",
            type = SourceType.WIKISOURCE.name,
            baseUrl = WikisourceProvider.DEFAULT_API_URL,
            configJson = "{}"
        )
        val wikiJson = """
            {"query":{"search":[
              {"title":"三国演义","snippet":"作者：罗贯中，明代长篇历史演义小说"},
              {"title":"三国评注","snippet":"作者：罗贯中评，后人增补"},
              {"title":"水浒研究","snippet":"作者：施耐庵，书中提及罗贯中"}
            ]}}
        """.trimIndent()
        val wikiResults = WikisourceProvider().parseSearchJson(
            wikiJson, wikiSource, "罗贯中", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("三国演义"), wikiResults.map { it.title })

        // 5. ZonghengFreeProvider: exact vs substring author
        val zhSource = BookSourceEntity(
            id = 205L,
            name = "纵横",
            type = SourceType.ZONGHENG_FREE.name,
            baseUrl = ZonghengFreeProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val zhJson = """
            {"data":{"datas":{"list":[
              {"bookId":"1","name":"雪中悍刀行","authorName":"烽火戏诸侯","description":"江湖"},
              {"bookId":"2","name":"剑来同人","authorName":"烽火戏诸侯粉丝","description":"同人"}
            ]}}}
        """.trimIndent()
        val zhResults = ZonghengFreeProvider().parseSearchJson(
            zhJson, zhSource, "烽火戏诸侯", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("雪中悍刀行"), zhResults.map { it.title })

        // 6. SfacgFreeProvider: exact vs substring author
        val sfSource = BookSourceEntity(
            id = 206L,
            name = "SF",
            type = SourceType.SFACG_FREE.name,
            baseUrl = SfacgFreeProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val sfHtml = """
            <html><body>
              <ul><a class="orange_link2" href="/Novel/100/">轻小说甲</a>综合信息：白羽 / 2025/01/01</ul>
              <ul><a class="orange_link2" href="/Novel/101/">轻小说乙</a>综合信息：白羽飞 / 2025/01/01</ul>
            </body></html>
        """.trimIndent()
        val sfResults = SfacgFreeProvider().parseSearchHtml(
            sfHtml, SfacgFreeProvider.DEFAULT_BASE_URL, sfSource, "白羽", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("轻小说甲"), sfResults.map { it.title })

        // 7. ArchiveOrgProvider: exact vs lookalike creator
        val archiveSource = BookSourceEntity(
            id = 207L,
            name = "Archive",
            type = SourceType.ARCHIVE_ORG.name,
            baseUrl = ArchiveOrgProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val archiveJson = """
            {"response":{"docs":[
              {"identifier":"id1","title":"呐喊","creator":"鲁迅","format":["EPUB"]},
              {"identifier":"id2","title":"鲁迅研究","creator":"鲁迅研究社","format":["EPUB"]}
            ]}}
        """.trimIndent()
        val archiveResults = ArchiveOrgProvider().parseSearchJson(
            archiveJson, archiveSource, "鲁迅", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("呐喊"), archiveResults.map { it.title })

        // 8. OpenLibraryProvider: exact vs partial author
        val olSource = BookSourceEntity(
            id = 208L,
            name = "OpenLibrary",
            type = SourceType.OPEN_LIBRARY.name,
            baseUrl = OpenLibraryProvider.DEFAULT_BASE_URL,
            configJson = "{}"
        )
        val olJson = """
            {"docs":[
              {"key":"/works/OL1","title":"Sense and Sensibility","author_name":["Jane Austen"],"ia":["sense_gut"],"ebook_access":"public"},
              {"key":"/works/OL2","title":"Other Novel","author_name":["Jane Austen Jr."],"ia":["other_gut"],"ebook_access":"public"}
            ]}
        """.trimIndent()
        val olResults = OpenLibraryProvider().parseSearchJson(
            olJson, olSource, "Jane Austen", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("Sense and Sensibility"), olResults.map { it.title })

        // 9. SyosetuProvider: exact vs substring Japanese writer name
        val syoSource = BookSourceEntity(
            id = 209L,
            name = "Syosetu",
            type = SourceType.SYOSETU.name,
            baseUrl = SyosetuProvider.DEFAULT_API_URL,
            configJson = "{}"
        )
        val syoJson = """
            [
              {"allcount":2},
              {"title":"本編小説","ncode":"n0001aa","writer":"山田太郎","story":"物語","general_all_no":10},
              {"title":"別人小説","ncode":"n0002bb","writer":"山田太郎改","story":"物語","general_all_no":5}
            ]
        """.trimIndent()
        val syoResults = SyosetuProvider().parseSearchJson(
            syoJson, syoSource, "山田太郎", SearchFilterMode.AUTHOR
        )
        assertEquals(listOf("本編小説"), syoResults.map { it.title })
    }
}
