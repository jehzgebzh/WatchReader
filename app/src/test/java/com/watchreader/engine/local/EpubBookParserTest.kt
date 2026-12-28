package com.watchreader.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubBookParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses EPUB 2 metadata ncx titles and extracts clean paragraphs`() {
        val epubFile = tempFolder.newFile("sample.epub")
        ZipOutputStream(FileOutputStream(epubFile)).use { zip ->
            fun add(path: String, content: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }

            add(
                "META-INF/container.xml",
                """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent()
            )
            add(
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>手表阅读测试书</dc:title>
                    <dc:creator>测试作者</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="ch1"/>
                  </spine>
                </package>
                """.trimIndent()
            )
            add(
                "OEBPS/toc.ncx",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="np1" playOrder="1">
                      <navLabel><text>序章：星辰大海</text></navLabel>
                      <content src="Text/ch1.xhtml"/>
                    </navPoint>
                  </navMap>
                </ncx>
                """.trimIndent()
            )
            add(
                "OEBPS/Text/ch1.xhtml",
                """
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><title>序章</title><style>body{color:red;}</style></head>
                  <body>
                    <h1>序章：星辰大海</h1>
                    <p>第一段正文内容。</p>
                    <p>第二段正文内容。</p>
                  </body>
                </html>
                """.trimIndent()
            )
        }

        val parser = EpubBookParser()
        val meta = parser.parseMetadata(epubFile)
        assertEquals("手表阅读测试书", meta.title)
        assertEquals("测试作者", meta.author)
        assertEquals(1, meta.chapters.size)
        assertEquals("序章：星辰大海", meta.chapters[0].title)

        val content = parser.readChapterContent(
            file = epubFile,
            chapterIndex = 0,
            startOffset = 0L,
            endOffset = 0L,
            href = meta.chapters[0].href,
            charsetName = "UTF-8"
        )
        assertTrue(content.contains("第一段正文内容。"))
        assertTrue(content.contains("第二段正文内容。"))
        assertTrue(!content.contains("color:red"))
    }
}
