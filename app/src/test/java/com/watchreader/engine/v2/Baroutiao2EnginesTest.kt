package com.watchreader.engine.v2

import com.watchreader.data.db.BookSourceEntity
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.layout.PageSplitter
import com.watchreader.engine.local.ChapterRegexMatcher
import com.watchreader.engine.local.EpubBookParser
import com.watchreader.engine.local.PdfBookConverter
import com.watchreader.engine.local.TxtBookParser
import com.watchreader.engine.source.GenericWebsiteProvider
import com.watchreader.engine.source.SearchFilterMode
import com.watchreader.engine.source.SourceType
import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.engine.web.BrowserDownloadPolicy
import com.watchreader.engine.web.BrowserDownloadRecord
import com.watchreader.engine.web.BrowserDownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.Deflater

class Baroutiao2EnginesTest {

    @Test
    fun `smart chapter matcher filters dialogue and narration false positives`() {
        assertTrue(ChapterRegexMatcher.isChapterHeading("第一章 桃园三结义"))
        assertTrue(ChapterRegexMatcher.isChapterHeading("☆、第12章 暗夜来袭"))
        assertTrue(ChapterRegexMatcher.isChapterHeading("【第三回】议温明董卓叱丁原"))
        assertTrue(ChapterRegexMatcher.isChapterHeading("001 初入江湖"))
        assertTrue(ChapterRegexMatcher.isChapterHeading("Chapter 4 The Journey"))

        // Dialogue and narrative sentences must NOT be split as chapters
        assertFalse(ChapterRegexMatcher.isChapterHeading("“第一章你昨天看完了吗？”"))
        assertFalse(ChapterRegexMatcher.isChapterHeading("第一章里其实早就埋下了伏笔，大家当时都没看出来。"))
        assertFalse(ChapterRegexMatcher.isChapterHeading("2026年 腕阅手表版正式发布"))
        assertFalse(ChapterRegexMatcher.isChapterHeading("100 万元奖励"))
    }

    @Test
    fun `TxtBookParser strips printed TOC cluster and sub-splits oversized chapter`() {
        val tmpDir = Files.createTempDirectory("wr_smart_ch").toFile()
        try {
            val file = File(tmpDir, "乱序目录测试.txt")
            file.bufferedWriter(StandardCharsets.UTF_8).use { w ->
                // Printed TOC block at top (6 consecutive heading-only lines)
                for (i in 1..6) {
                    w.write("第${i}章 目录占位标题$i\n")
                }
                w.write("\n")
                // Actual chapter 1 with normal content
                w.write("第1章 真正的开端\n")
                repeat(20) { w.write("这是一段真实的正文内容，用于验证目录块去重和智能分章准确性。\n") }
                // Actual chapter 2 that is oversized (~115KB) -> should auto sub-split cleanly
                w.write("\n第2章 超长章节压测\n")
                repeat(1400) { w.write("超长章节段落内容，确保手表分页和滚动模式切换绝不卡顿，内存平稳可控。\n") }
            }

            val parser = TxtBookParser()
            val meta = parser.parseMetadata(file)

            // Printed 6-line TOC must NOT produce 6 empty stub chapters!
            assertTrue("Expected ch1 heading in TOC, got: ${meta.chapters.map { it.title }}", meta.chapters.any { it.title == "第1章 真正的开端" })
            assertFalse("Phantom TOC stub should be stripped", meta.chapters.any { it.title == "第3章 目录占位标题3" })
            // Oversized chapter 2 (>48KB) should be cleanly split into (1/2) and (2/2)
            assertTrue(meta.chapters.any { it.title.startsWith("第2章 超长章节压测 (1/") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `BrowserDownloadPolicy allows all file formats and BrowserDownloadHistoryStore tracks records`() {
        val okTxt = BrowserDownloadPolicy.evaluateDownload("https://example.com/books/sanguo.txt")
        assertTrue(okTxt.allowed)
        assertEquals("txt", okTxt.extension)
        assertEquals(BrowserDownloadPolicy.DownloadCategory.BOOK, okTxt.category)

        val okEpub = BrowserDownloadPolicy.evaluateDownload(
            url = "https://example.com/dl?id=42",
            contentDisposition = """attachment; filename="三体全集.epub"""",
            mimeType = "application/epub+zip"
        )
        assertTrue(okEpub.allowed)
        assertEquals("epub", okEpub.extension)
        assertEquals("三体全集.epub", okEpub.suggestedFileName)
        assertEquals(BrowserDownloadPolicy.DownloadCategory.BOOK, okEpub.category)

        val okZip = BrowserDownloadPolicy.evaluateDownload("https://example.com/archive/books.zip")
        assertTrue(okZip.allowed)
        assertEquals("zip", okZip.extension)
        assertEquals(BrowserDownloadPolicy.DownloadCategory.SOURCE_ARCHIVE, okZip.category)

        listOf(
            "https://example.com/app/watch.apk",
            "https://example.com/doc/manual.pdf",
            "https://example.com/video/clip.mp4",
            "https://example.com/sources/list.json"
        ).forEach { anyUrl ->
            val dec = BrowserDownloadPolicy.evaluateDownload(anyUrl)
            assertTrue("Expected $anyUrl to be allowed after lifting restriction", dec.allowed)
            assertNull(BrowserDownloadPolicy.detectBlockedDirectFileUrl(anyUrl))
        }

        // Verify download history store upsert, update, remove, and clear
        BrowserDownloadHistoryStore.resetForTest()
        val rec = BrowserDownloadRecord(
            id = "dl-1",
            fileName = "books.zip",
            url = "https://example.com/archive/books.zip",
            extension = "zip",
            sizeBytes = 4096L,
            status = BrowserDownloadStatus.SUCCESS,
            note = "已保存"
        )
        BrowserDownloadHistoryStore.upsert(rec)
        assertEquals(1, BrowserDownloadHistoryStore.recordsFlow.value.size)
        assertEquals("books.zip", BrowserDownloadHistoryStore.recordsFlow.value[0].fileName)

        BrowserDownloadHistoryStore.upsert(rec.copy(note = "已导入书源"))
        assertEquals(1, BrowserDownloadHistoryStore.recordsFlow.value.size)
        assertEquals("已导入书源", BrowserDownloadHistoryStore.recordsFlow.value[0].note)

        BrowserDownloadHistoryStore.remove("dl-1")
        assertTrue(BrowserDownloadHistoryStore.recordsFlow.value.isEmpty())
    }

    @Test
    fun `WatchDeviceDetector accurately identifies OPPO Watch 4 Pro and round Wear OS brands`() {
        val oppo = WatchDeviceDetector.detectRaw(
            manufacturer = "OPPO",
            brand = "OPPO",
            model = "OWW221",
            device = "OWW221",
            systemIsRound = false,
            widthDp = 189,
            heightDp = 248,
            densityDpi = 320
        )
        assertFalse(oppo.detectedIsRound)
        assertEquals(WatchBrandPreset.OPPO_WATCH, oppo.matchedPreset)

        val samsung = WatchDeviceDetector.detectRaw(
            manufacturer = "samsung",
            brand = "samsung",
            model = "SM-R930",
            device = "fresh6",
            systemIsRound = true,
            widthDp = 225,
            heightDp = 225,
            densityDpi = 340
        )
        assertTrue(samsung.detectedIsRound)
        assertEquals(WatchBrandPreset.SAMSUNG_GALAXY, samsung.matchedPreset)

        val xiaomi = WatchDeviceDetector.detectRaw(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "Mi Watch 2 Pro",
            device = "aurora",
            systemIsRound = true,
            widthDp = 233,
            heightDp = 233,
            densityDpi = 320
        )
        assertTrue(xiaomi.detectedIsRound)
        assertEquals(WatchBrandPreset.XIAOMI_WATCH, xiaomi.matchedPreset)
    }

    @Test
    fun `PdfBookConverter converts FlateDecode PDF to both TXT and valid EPUB`() {
        val tmpDir = Files.createTempDirectory("wr_pdf_test").toFile()
        try {
            val streamContent = "BT /F1 12 Tf (Chapter 1 WatchReader PDF) Tj T* (Hello from pure Kotlin PDF engine.) Tj ET"
            val compressed = deflate(streamContent.toByteArray(StandardCharsets.ISO_8859_1))
            val pdfOut = ByteArrayOutputStream()
            pdfOut.write("%PDF-1.4\n1 0 obj\n<< /Length ${compressed.size} /Filter /FlateDecode >>\nstream\n".toByteArray(StandardCharsets.ISO_8859_1))
            pdfOut.write(compressed)
            pdfOut.write("\nendstream\nendobj\n%%EOF\n".toByteArray(StandardCharsets.ISO_8859_1))

            val pdfFile = File(tmpDir, "demo.pdf")
            pdfFile.writeBytes(pdfOut.toByteArray())

            val txtRes = PdfBookConverter.convertPdfFile(pdfFile, tmpDir, PdfBookConverter.TargetFormat.TXT)
            assertTrue(txtRes.outputFile.exists())
            val txt = txtRes.outputFile.readText(StandardCharsets.UTF_8)
            assertTrue(txt.contains("Chapter 1 WatchReader PDF"))
            assertTrue(txt.contains("Hello from pure Kotlin PDF engine."))

            val epubRes = PdfBookConverter.convertPdfFile(pdfFile, tmpDir, PdfBookConverter.TargetFormat.EPUB)
            assertTrue(epubRes.outputFile.exists())
            val epubParser = EpubBookParser()
            val epubMeta = epubParser.parseMetadata(epubRes.outputFile)
            assertTrue(epubMeta.chapters.isNotEmpty())
            val ch0 = epubParser.readChapterContent(
                file = epubRes.outputFile,
                chapterIndex = 0,
                startOffset = 0L,
                endOffset = 0L,
                href = epubMeta.chapters.first().href,
                charsetName = "UTF-8"
            )
            assertTrue(ch0.contains("Hello from pure Kotlin PDF engine."))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `GenericWebsiteProvider extracts direct TXT and EPUB download links and HTML books`() {
        val provider = GenericWebsiteProvider()
        val src = BookSourceEntity(
            id = 99L,
            name = "测试下载站",
            type = SourceType.CUSTOM_WEBSITE.name,
            baseUrl = "https://books.example.org/list",
            enabled = true,
            configJson = """{"siteUrl":"https://books.example.org/list"}"""
        )
        val html = """
            <html><body>
              <a href="/files/三体全集.epub">三体全集.epub</a>
              <a href="/files/明朝那些事儿.txt">明朝那些事儿.txt</a>
              <a href="/novel/sanguo/">三国演义全本在线阅读</a>
              <a href="/login">登录</a>
            </body></html>
        """.trimIndent()

        val all = provider.parseWebsiteLinks(src, html, "https://books.example.org/list", "*", SearchFilterMode.ALL, false)
        assertEquals(3, all.size)
        assertTrue(all[0].isDirectDownload)
        assertEquals("EPUB", all[0].downloadFormat)
        assertTrue(all[1].isDirectDownload)
        assertEquals("TXT", all[1].downloadFormat)
        assertFalse(all[2].isDirectDownload)

        val filtered = provider.parseWebsiteLinks(src, html, "https://books.example.org/list", "三体", SearchFilterMode.TITLE, false)
        assertEquals(1, filtered.size)
        assertEquals("三体全集", filtered.first().title)
    }

    @Test
    fun `PageSplitter splitIntoScrollParagraphs chunks long chapter cleanly without loss`() {
        val huge = buildString {
            repeat(120) { idx ->
                append("第${idx}段：这是用于验证虚拟化滚动段落切分的长文本内容，确保切换模式在手表上瞬间完成不会卡死。\n")
            }
        }
        val paras = PageSplitter.splitIntoScrollParagraphs(huge)
        assertEquals(120, paras.size)
        val idx50 = PageSplitter.findParagraphIndexForOffset(paras, paras[50].startCharOffset + 5)
        assertEquals(50, idx50)
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }
}
