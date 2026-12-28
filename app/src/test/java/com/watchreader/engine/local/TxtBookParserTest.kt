package com.watchreader.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class TxtBookParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `detects UTF-8 and GB18030 Chinese encodings accurately`() {
        val utf8Bytes = "第一章 腕上阅读测试".toByteArray(StandardCharsets.UTF_8)
        assertEquals(StandardCharsets.UTF_8, CharsetDetector.detect(utf8Bytes))

        val gbCharset = Charset.forName("GB18030")
        val gbBytes = "第一章 中文传统编码测试内容".toByteArray(gbCharset)
        val detected = CharsetDetector.detect(gbBytes)
        assertTrue(detected.name().startsWith("GB", ignoreCase = true))
    }

    @Test
    fun `parses Chinese chapter headings and slices content accurately`() {
        val file = tempFolder.newFile("demo_gbk.txt")
        val gbCharset = Charset.forName("GB18030")
        val text = """
            第一章 初见
            这是第一章的正文内容。

            第二章 重逢
            这是第二章的正文内容，测试表冠翻页。
        """.trimIndent()
        file.writeBytes(text.toByteArray(gbCharset))

        val parser = TxtBookParser()
        val meta = parser.parseMetadata(file)

        assertEquals(2, meta.chapters.size)
        assertEquals("第一章 初见", meta.chapters[0].title)
        assertEquals("第二章 重逢", meta.chapters[1].title)

        val ch2 = meta.chapters[1]
        val content2 = parser.readChapterContent(
            file = file,
            chapterIndex = ch2.chapterIndex,
            startOffset = ch2.startOffset,
            endOffset = ch2.endOffset,
            href = "",
            charsetName = meta.charset
        )
        assertTrue(content2.contains("这是第二章的正文内容"))
    }
}
