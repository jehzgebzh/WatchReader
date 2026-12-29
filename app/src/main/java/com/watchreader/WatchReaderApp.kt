package com.watchreader

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Process
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.layout.PageSplitter
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.source.SourceHttpClient
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.BookChapterDownloadStore
import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.engine.web.NativeWebEngine
import com.watchreader.engine.web.WebViewHealthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class WatchReaderApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var onlineSearchEngine: OnlineSearchEngine
        private set

    lateinit var sourceRepository: SourceRepository
        private set

    lateinit var bookRepository: BookRepository
        private set

    lateinit var readerPreferences: ReaderPreferences
        private set

    private val appInitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        WatchPerfProfile.init(this)
        database = AppDatabase.getInstance(this)
        onlineSearchEngine = OnlineSearchEngine()
        sourceRepository = SourceRepository(database)
        bookRepository = BookRepository(
            context = this,
            database = database,
            sourceRepository = sourceRepository,
            onlineSearchEngine = onlineSearchEngine
        )
        readerPreferences = ReaderPreferences(this)
        // Background cold-start tasks: zero main-thread SharedPreferences/Gson disk I/O or DB stalls on first frame;
        // stores initialize immediately on IO thread while heavier seed/inspection tasks defer cleanly on low-RAM watches.
        appInitScope.launch {
            runCatching { SourceCookieStore.init(this@WatchReaderApp) }
            runCatching { NativeWebEngine.init(this@WatchReaderApp) }
            runCatching { BrowserDownloadHistoryStore.init(this@WatchReaderApp) }
            runCatching { BookChapterDownloadStore.init(this@WatchReaderApp) }
            val perf = WatchPerfProfile.current
            if (perf.coldStartDeferMs > 0L) {
                delay(perf.coldStartDeferMs)
            }
            val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            try {
                runCatching {
                    OnlineCacheQueueManager.init(
                        this@WatchReaderApp,
                        bookRepository.asOnlineChapterDownloadDelegate()
                    )
                }
                runCatching { WebViewHealthManager.inspect(this@WatchReaderApp) }
                runCatching { WatchUpdateManager.restorePausedStateIfPresent(this@WatchReaderApp) }
            } finally {
                if (prevPriority != null) {
                    runCatching { Process.setThreadPriority(prevPriority) }
                }
            }
            runCatching { readerPreferences.ensureDefaultUpdateSourceMigrated() }
            runCatching { bookRepository.ensureSampleBookInstalled() }
            runCatching { sourceRepository.ensureDefaultPublicOpdsSeeded() }
        }
    }

    private fun evictMemoryCaches() {
        PageSplitter.clearCache()
        if (::bookRepository.isInitialized) {
            runCatching { bookRepository.clearMemoryChapterCache() }
        }
        runCatching { SourceHttpClient.evictIdleConnections() }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val lowSpecTrim = WatchPerfProfile.current.isLowSpecSmoothMode &&
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        if (lowSpecTrim ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            evictMemoryCaches()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        evictMemoryCaches()
    }
}
