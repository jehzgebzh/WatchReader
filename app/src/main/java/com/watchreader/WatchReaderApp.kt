package com.watchreader

import android.app.Application
import com.watchreader.data.db.AppDatabase
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.repo.BookRepository
import com.watchreader.data.repo.SourceRepository
import com.watchreader.engine.source.OnlineSearchEngine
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
        // First-launch migration: ensure legacy blank update_manifest_url_v1 receives default GitHub source
        appInitScope.launch {
            runCatching { readerPreferences.ensureDefaultUpdateSourceMigrated() }
        }
        // Non-blocking WebView availability detection at app startup
        WebViewHealthManager.inspect(this)
    }
}
