package com.watchreader.engine.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Phase 4 stress test verifying low-memory streaming chapter indexing & random-access reading
 * on a large (~12 MB, 200-chapter) Chinese TXT novel suitable for constrained smartwatch RAM.
 */
class LargeBookStressTest {

    @Test
    fun `TxtBookParser indexes and random-reads 12MB 200-chapter Chinese novel efficiently`() {
        val tmpDir = Files.createTempDirectory("watchreader_stress").toFile()
        val bigFile = File(tmpDir, "超长篇压测小说.txt")
        try {
            val paragraph = "话说天下大势，分久必合，合久必分。手表阅读器必须在低内存环境下流畅索引并随机跳转长篇章节正文，绝不发生卡顿与内存溢出。\n"
            bigFile.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                for (ch in 1..200) {
                    writer.write("第${ch}章 压测章节标题编号$ch\n\n")
                    // ~60KB per chapter -> ~12MB total
                    repeat(320) {
                        writer.write(paragraph)
                    }
                    writer.write("\n")
                }
            }
            assertTrue("Expected >10MB file, got ${bigFile.length()}", bigFile.length() > 10L * 1024L * 1024L)

            val parser = TxtBookParser()
            val t0 = System.currentTimeMillis()
            val meta = parser.parseMetadata(bigFile)
            val elapsedMs = System.currentTimeMillis() - t0

            assertEquals(200, meta.chapters.size)
            assertEquals("第1章 压测章节标题编号1", meta.chapters.first().title)
            assertEquals("第200章 压测章节标题编号200", meta.chapters.last().title)
            assertTrue("Indexing 12MB took too long: ${elapsedMs}ms", elapsedMs < 8_000L)

            // Random access chapter 150 directly by byte offsets without loading whole file
            val ch150 = meta.chapters[149]
            val content150 = parser.readChapterContent(
                file = bigFile,
                chapterIndex = ch150.chapterIndex,
                startOffset = ch150.startOffset,
                endOffset = ch150.endOffset,
                href = ch150.href,
                charsetName = meta.charset
            )
            assertTrue(content150.contains("第150章 压测章节标题编号150"))
            assertTrue(content150.length in 15_000..40_000)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
