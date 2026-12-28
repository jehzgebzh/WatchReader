package com.watchreader.engine.cache

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Background Android Service hosting the online book cache queue so queued chapters continue
 * caching smoothly when the user exits ReaderScreen or browses other watch pages.
 */
class OnlineCacheQueueService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START_QUEUE) {
            ACTION_PAUSE_ALL -> {
                OnlineCacheQueueManager.pauseAll()
                stopSelf(startId)
            }
            ACTION_START_QUEUE -> {
                OnlineCacheQueueManager.runWorkerFromService(
                    onFinished = { stopSelf(startId) }
                )
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        const val ACTION_START_QUEUE = "com.watchreader.action.ONLINE_CACHE_START_QUEUE"
        const val ACTION_PAUSE_ALL = "com.watchreader.action.ONLINE_CACHE_PAUSE_ALL"

        fun startQueue(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, OnlineCacheQueueService::class.java).apply {
                action = ACTION_START_QUEUE
            }
            val started = runCatching {
                appCtx.startService(intent) != null
            }.getOrDefault(false)
            if (!started) {
                OnlineCacheQueueManager.runWorkerFromService(onFinished = {})
            }
        }
    }
}
