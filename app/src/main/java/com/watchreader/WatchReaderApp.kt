package com.watchreader

import android.app.Application
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.cache.OnlineCacheQueueManager
import com.watchreader.engine.source.OnlineSearchEngine
import com.watchreader.engine.source.SourceCookieStore
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.engine.web.BrowserDownloadHistoryStore
import com.watchreader.engine.web.WebViewHealthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
        SourceCookieStore.init(this)
        BrowserDownloadHistoryStore.init(this)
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
        // Background cold-start tasks: zero main-thread Binder IPC or DB stalls on first frame
        appInitScope.launch {
            runCatching {
                OnlineCacheQueueManager.init(
                    this@WatchReaderApp,
                    bookRepository.asOnlineChapterDownloadDelegate()
                )
            }
            runCatching { readerPreferences.ensureDefaultUpdateSourceMigrated() }
            runCatching { WebViewHealthManager.inspect(this@WatchReaderApp) }
            runCatching { WatchUpdateManager.restorePausedStateIfPresent(this@WatchReaderApp) }
            runCatching { bookRepository.ensureSampleBookInstalled() }
            runCatching { sourceRepository.ensureDefaultPublicOpdsSeeded() }
        }
    }
}
