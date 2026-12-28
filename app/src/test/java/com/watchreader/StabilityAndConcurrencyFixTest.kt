package com.watchreader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.watchreader.data.repo.ChapterMemoryLruCache
import com.watchreader.engine.local.TxtBookParser
import com.watchreader.engine.source.LegadoJsEngine
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.ui.navigation.WatchBackStackEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class StabilityAndConcurrencyFixTest {

    @Before
    fun setUp() {
        SourceCookieStore.resetForTest()
    }

    @After
    fun tearDown() {
        SourceCookieStore.resetForTest()
    }

    class TrackingViewModel : ViewModel() {
        val cleared = AtomicBoolean(false)
        override fun onCleared() {
            cleared.set(true)
        }
    }

    @Test
    fun watchBackStackEntry_disposeClearsScopedViewModelImmediately() {
        val entry = WatchBackStackEntry(id = 42L, route = "reader/100")
        val vm = ViewModelProvider(entry)[TrackingViewModel::class.java]
        assertFalse(vm.cleared.get())

        entry.dispose()
        assertTrue("Popped back-stack entry must clear its ViewModel to prevent leaks", vm.cleared.get())
    }

    @Test
    fun sourceCookieStore_concurrentSetCookieAbsorptionHasZeroDropsOrCME() {
        val threads = 8
        val perThread = 10
        val pool = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        for (t in 0 until threads) {
            pool.submit {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 0 until perThread) {
                        val key = "ck_${t}_$i"
                        SourceCookieStore.absorbSetCookies(
                            sourceId = 99L,
                            requestUrl = "https://novel.example.com/search?q=$i",
                            setCookieHeaders = listOf("$key=val_${t}_$i; Path=/; HttpOnly")
                        )
                        // Concurrent reader exercising domain + source merge
                        val headers = SourceCookieStore.buildRequestHeaders(
                            sourceId = 99L,
                            requestUrl = "https://novel.example.com/book/$i",
                            baseUrl = "https://novel.example.com"
                        )
                        assertTrue(headers["Cookie"].orEmpty().isNotBlank())
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                } finally {
                    doneGate.countDown()
                }
            }
        }

        startGate.countDown()
        assertTrue("Concurrent cookie threads timed out", doneGate.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("Unexpected concurrent exception", null, failure.get())

        val finalCreds = SourceCookieStore.getCredentials(99L)
        assertNotNull(finalCreds)
        val pairs = SourceCookieStore.parseCookiePairs(finalCreds!!.cookieHeader)
        assertEquals("All 80 concurrently written cookies must be atomically merged", threads * perThread, pairs.size)
    }

    @Test
    fun legadoJsEngine_lenientJsonParsingWorksWithoutDeprecatedApi() {
        val parsed = LegadoJsEngine.parseLenientJsonObject("{method: 'POST', headers: {token: 'abc'}}")
        assertNotNull(parsed)
        assertEquals("POST", parsed!!.get("method").asString)
        assertEquals("abc", parsed.getAsJsonObject("headers").get("token").asString)
    }

    @Test
    fun onTrimMemoryLruClear_recoversLocalTxtAndOnlineDiskCachedChaptersCleanly() {
        val tmpDir = Files.createTempDirectory("watchreader_trim_mem_test").toFile()
        try {
            // 1. Local TXT book file + parsed chapters
            val txtFile = File(tmpDir, "trim_test.txt")
            txtFile.writeText(
                "第1章 初遇\n清晨的微风拂过表盘。\n\n第2章 启程\n内存释放后重新进入阅读页应完整恢复本章正文。",
                StandardCharsets.UTF_8
            )
            val parser = TxtBookParser()
            val meta = parser.parseMetadata(txtFile)
            val ch2 = meta.chapters.last()
            val originalLocalText = parser.readChapterContent(
                file = txtFile,
                chapterIndex = ch2.chapterIndex,
                startOffset = ch2.startOffset,
                endOffset = ch2.endOffset,
                href = ch2.href,
                charsetName = meta.charset
            )

            // 2. Online chapter persisted on disk cache
            val onlineDiskFile = File(File(tmpDir, "online_cache/88"), "5.txt")
            onlineDiskFile.parentFile?.mkdirs()
            val originalOnlineText = "在线第六章正文：即使内存 LRU 被 onTrimMemory 清空，依然零网络从磁盘秒恢复。"
            onlineDiskFile.writeText(originalOnlineText, StandardCharsets.UTF_8)

            // Populate bounded memory LRU cache (Android 7 capacity = 4)
            val lru = ChapterMemoryLruCache { 4 }
            lru.put("1:${ch2.chapterIndex}", originalLocalText)
            lru.put("88:5", originalOnlineText)
            assertEquals(2, lru.size())

            // Simulate Android onTrimMemory(TRIM_MEMORY_RUNNING_LOW)
            val evicted = lru.clear()
            assertEquals(2, evicted)
            assertEquals(0, lru.size())
            assertNull(lru.get("1:${ch2.chapterIndex}"))
            assertNull(lru.get("88:5"))

            // Re-enter ReaderScreen: cache miss transparently restores from local TXT & online disk file
            val recoveredLocal = lru.get("1:${ch2.chapterIndex}") ?: parser.readChapterContent(
                file = txtFile,
                chapterIndex = ch2.chapterIndex,
                startOffset = ch2.startOffset,
                endOffset = ch2.endOffset,
                href = ch2.href,
                charsetName = meta.charset
            ).also { lru.put("1:${ch2.chapterIndex}", it) }

            val recoveredOnline = lru.get("88:5") ?: onlineDiskFile.readText(StandardCharsets.UTF_8)
                .also { lru.put("88:5", it) }

            assertEquals(originalLocalText, recoveredLocal)
            assertEquals(originalOnlineText, recoveredOnline)
            assertEquals(2, lru.size())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
